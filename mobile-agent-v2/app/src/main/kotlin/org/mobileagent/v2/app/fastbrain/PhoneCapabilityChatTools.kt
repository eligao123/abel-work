package org.mobileagent.v2.app.fastbrain

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.chat.tool.ChatToolCall
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.chat.tool.ChatToolSpec
import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec

/**
 * Autonomous text-model tools that let Abel discover what native settings/features/apps
 * the user's phone actually supports and open them directly via allowlisted Android Intents
 * (no accessibility loop, <100ms, Fail-Closed).
 */
internal object PhoneCapabilityChatTools {
    const val TOOL_DISCOVER = VariantToolPolicy.TOOL_PHONE_CAPABILITY_DISCOVER
    const val TOOL_OPEN = VariantToolPolicy.TOOL_PHONE_CAPABILITY_OPEN

    private val JSON = StrictJsonCodec(maxDepth = 8, rejectDuplicateKeys = true)
    private val PACKAGE_REGEX = Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$")

    val DISCOVER_SPEC = ChatToolSpec(
        name = TOOL_DISCOVER,
        description = "只读探测本机真实支持的系统设置页、原生工具（NFC/蓝牙/Wi-Fi/投屏/电池优化/存储/字体/无障碍/相机/录音/闹钟/日历/拨号草稿/地图）和已安装应用，避免猜菜单路径。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "query" to mapOf("type" to "string", "description" to "用户想找的功能关键词，如 门禁卡、后台省电、字太小、投屏", "maxLength" to 80),
                "category" to mapOf(
                    "type" to "string",
                    "description" to "可选分类过滤",
                    "enum" to PhoneCapabilityCategory.entries.map { it.wire },
                ),
                "limit" to mapOf("type" to "integer", "minimum" to 1, "maximum" to 20, "description" to "最多返回条数，默认 8"),
            ),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "当用户问某项手机功能在哪、怎么开、打不开设置项或想快速使用手机原生工具时，优先调用 $TOOL_DISCOVER 探测本机真实支持项，再决定是否调用 $TOOL_OPEN 直达。",
    )

    val OPEN_SPEC = ChatToolSpec(
        name = TOOL_OPEN,
        description = "安全直达白名单内的系统设置页、原生工具或已安装应用（无需无障碍、1 步直达）；仅做页面跳转或草稿预填，绝不自动拨号/付款/改系统开关。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "capability_id" to mapOf("type" to "string", "description" to "来自 $TOOL_DISCOVER 返回的 capability_id", "maxLength" to 64),
                "app_package" to mapOf("type" to "string", "description" to "可选：与 capability_id 二选一，已安装应用的包名", "maxLength" to 128),
                "query" to mapOf("type" to "string", "description" to "可选：仅用于日历草稿标题、拨号盘预填号码或地图搜索关键词", "maxLength" to 80),
            ),
            "additionalProperties" to false,
        ),
        readOnly = false,
        guidance = "需要帮用户直接打开某个系统设置页、相机、录音机、闹钟或已安装应用时调用 $TOOL_OPEN，替代冗长口头指路或多步控机。",
    )

    fun registerAll(
        registry: ChatToolRegistry,
        probe: PhoneCapabilityProbe,
        launcher: PhoneCapabilityLauncher,
        emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
        elderCareProvider: () -> Boolean = { false },
    ) {
        registry.register(
            spec = DISCOVER_SPEC,
            availabilityCheck = { true },
            executor = { call, _ -> executeDiscover(call, probe, elderCareProvider()) },
        )
        registry.register(
            spec = OPEN_SPEC,
            availabilityCheck = { !emergencyStopBus.isKilled() },
            executor = { call, ctx -> executeOpen(call, ctx, launcher, emergencyStopBus, elderCareProvider()) },
        )
    }

    private fun executeDiscover(
        call: ChatToolCall,
        probe: PhoneCapabilityProbe,
        elderCare: Boolean,
    ): ChatToolExecutionResult {
        val args = parseObject(call.arguments)
            ?: return error("invalid_arguments", "INVALID_JSON", "参数不是有效 JSON 对象。")
        val query = (args["query"] as? String)?.trim().orEmpty()
        if (query.isNotEmpty() && (Gate1TaintScanner.containsTaint(query) || VariantSecretGuard.containsSecret(query))) {
            return error("blocked_taint", "TAINTED_QUERY", "查询包含敏感内容或提示注入样式。")
        }
        val category = (args["category"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val limit = jsonLong(args["limit"])?.toInt() ?: 8
        val result = PhoneCapabilityCatalog.search(query, category, probe, elderCare, limit)
        val caps = result.matches.map { match ->
            linkedMapOf(
                "capability_id" to match.spec.id,
                "category" to match.spec.category.wire,
                "label" to match.spec.labelZh,
                "description" to match.spec.descriptionZh,
                "supported_on_device" to match.supportedOnDevice,
                "effective_supported" to match.effectiveSupported,
                "fallback_id" to match.fallbackIdUsed,
            )
        }
        val apps = result.matchedApps.map { app ->
            linkedMapOf("label" to app.label, "package_name" to app.packageName)
        }
        return ok(
            linkedMapOf(
                "ok" to true,
                "query" to result.query,
                "capabilities" to caps,
                "installed_apps" to apps,
                "note" to "supported_on_device=false 时请告知机型不支持直达，或通过 fallback_id 打开上级页。",
            ),
        )
    }

    private fun executeOpen(
        call: ChatToolCall,
        context: ChatToolExecutionContext,
        launcher: PhoneCapabilityLauncher,
        emergencyStopBus: EmergencyStopBus,
        elderCare: Boolean,
    ): ChatToolExecutionResult {
        if (emergencyStopBus.isKilled() || !context.isCurrent()) {
            return error("blocked_estop", "EMERGENCY_STOPPED", "当前处于急停状态，已取消跳转。")
        }
        val args = parseObject(call.arguments)
            ?: return error("invalid_arguments", "INVALID_JSON", "参数不是有效 JSON 对象。")
        val capId = (args["capability_id"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val appPkg = (args["app_package"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val query = (args["query"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        if (query != null && (Gate1TaintScanner.containsTaint(query) || VariantSecretGuard.containsSecret(query))) {
            return error("blocked_taint", "TAINTED_QUERY", "附加参数包含敏感内容。")
        }
        if ((capId == null) == (appPkg == null)) {
            return error("invalid_arguments", "INVALID_TARGET", "请且仅请提供 capability_id 或 app_package 之一。")
        }
        if (capId != null) {
            val spec = PhoneCapabilityCatalog.findById(capId)
                ?: return error("invalid_arguments", "UNKNOWN_CAPABILITY", "未知或不在白名单内的能力：$capId")
            if (elderCare && spec.elderCareBlocked) {
                return error("blocked_elder_care", "ELDER_CARE_BLOCKED", "关怀模式下已隐藏「${spec.labelZh}」。")
            }
            val res = launcher.openCapability(spec, query)
            return if (res.opened) {
                ok(
                    linkedMapOf(
                        "ok" to true,
                        "opened_id" to res.openedId,
                        "used_fallback" to res.usedFallback,
                        "message" to res.message,
                    ),
                )
            } else {
                error("unavailable", "OPEN_FAILED", res.message)
            }
        } else {
            val pkg = checkNotNull(appPkg)
            if (!PACKAGE_REGEX.matches(pkg)) {
                return error("invalid_arguments", "INVALID_PACKAGE", "无效的应用包名：$pkg")
            }
            val res = launcher.openInstalledApp(pkg)
            return if (res.opened) {
                ok(linkedMapOf("ok" to true, "opened_id" to res.openedId, "message" to res.message))
            } else {
                error("unavailable", "APP_OPEN_FAILED", res.message)
            }
        }
    }

    private fun parseObject(raw: String): Map<String, Any?>? = runCatching { JSON.parseObject(raw) }.getOrNull()

    private fun jsonLong(raw: Any?): Long? = when (raw) {
        is StrictJsonCodec.JsonNumber -> raw.asLongOrNull()
        is Number -> raw.toLong()
        else -> null
    }

    private fun ok(body: Map<String, Any?>): ChatToolExecutionResult.Immediate =
        ChatToolExecutionResult.Immediate("ok", StrictJsonCodec.encode(body))

    private fun error(status: String, code: String, message: String): ChatToolExecutionResult.Immediate =
        ChatToolExecutionResult.Immediate(
            status,
            StrictJsonCodec.encode(linkedMapOf("ok" to false, "error_code" to code, "message" to message)),
        )
}
