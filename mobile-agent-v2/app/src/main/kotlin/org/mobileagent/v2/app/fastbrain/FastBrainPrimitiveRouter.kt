package org.mobileagent.v2.app.fastbrain

import org.mobileagent.v2.app.orchestration.OrchestrationRejection

import org.mobileagent.v2.app.BuildConfig
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.InstalledAppEntry
import org.mobileagent.v2.app.InstalledAppResolver
import org.mobileagent.v2.kernel.FinancialActionRisk
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.fastbrain.AppAliasHint
import org.mobileagent.v2.spi.fastbrain.FastBrainIntentClassifier
import org.mobileagent.v2.spi.fastbrain.FastBrainIntentDecision
import org.mobileagent.v2.spi.fastbrain.FastBrainIntentIds
import org.mobileagent.v2.spi.fastbrain.FastBrainIntentRequest
import org.mobileagent.v2.spi.fastbrain.IntentMatchKind
import org.mobileagent.v2.spi.fastbrain.NoOpSemanticIntentClassifier
import org.mobileagent.v2.app.MultilingualSafetyTerms
import java.text.Normalizer
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** Execution context consulted fail-closed by [FastBrainPrimitiveRouter]. */
data class FastBrainRouteContext(
    val tainted: Boolean = false,
    val taintDetail: String? = null,
    val isFlagSecureWindow: Boolean = false,
    val isSensitiveWindow: Boolean = false,
    val activePackageName: String? = null,
    val locale: String = "zh-CN",
    val guiLeaseToken: GuiExecutionLease.Token? = null,
)

/** Pure-JVM injectable executor port bridging local L0/L1 primitives to Android APIs. */
interface FastBrainActionExecutor {
    fun queryBatterySummary(): String
    fun queryVolumeSummary(): String
    fun queryStorageMemoryThermalSummary(): String
    fun launchApp(packageName: String, activityName: String?): Boolean
    fun setTorchNative(cameraId: String, enabled: Boolean): Boolean
    fun setVolume(directionOrPercent: String): Boolean
    fun setRingerMode(mode: String): Boolean
    fun dispatchMediaKey(command: String): Boolean
    fun performGlobalAction(actionKind: FastBrainActionKind): Boolean
    fun openCameraPreview(targetPackage: String?): Boolean
    fun openRecorderUi(targetPackage: String?): Boolean
    fun openDialerDraft(phoneNumber: String?): Boolean
    fun openSmsDraft(recipient: String?, body: String?): Boolean
    fun openCalendarDraft(title: String?): Boolean
    fun openMapQuery(query: String): Boolean
    fun openHttpsUrl(url: String): Boolean
    fun writeClipboard(text: String): Boolean
    fun openShareSheet(text: String): Boolean
    fun addLocalNote(content: String): Boolean
}

/**
 * 0-Token Fast Brain router cascading:
 *   Hop 1: [DeterministicRuleIntentClassifier] (zero-latency rule + local catalog alias matching)
 *   Hop 2: Optional semantic [FastBrainIntentClassifier] SPI (default [NoOpSemanticIntentClassifier];
 *          future Rust UniFFI backend), strictly gated by `confidence >= 0.85f` and `surpriseScore <= 0.35f`.
 *
 * Security invariants enforced unconditionally by this router (classifiers hold zero risk authority):
 * - Emergency stop (`EmergencyStopBus`) or Gate 1 taint (`tainted == true`) short-circuits BEFORE
 *   calling any classifier or executing any write action.
 * - Financial commits cannot be executed by the fast brain.
 * - URL launch enforces strict `https://` whitelist; screenshots fail-closed on `FLAG_SECURE`.
 * - 3-tier automatic degradation (`NATIVE_API` -> `ACCESSIBILITY_GLOBAL` -> `UNAVAILABLE`).
 */
class FastBrainPrimitiveRouter(
    private val catalogStore: SqliteFastBrainCatalogStore,
    private val executor: FastBrainActionExecutor,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val ruleClassifier: FastBrainIntentClassifier = DeterministicRuleIntentClassifier(),
    private val semanticClassifier: FastBrainIntentClassifier = NoOpSemanticIntentClassifier,
    private val snapshotProvider: () -> DeviceCapabilitySnapshot? = { catalogStore.loadCapabilitySnapshot() },
    private val minSemanticConfidence: Float = DEFAULT_MIN_SEMANTIC_CONFIDENCE,
    private val maxSemanticSurprise: Float = DEFAULT_MAX_SEMANTIC_SURPRISE,
    private val systemProbe: FastBrainSystemProbe? = null,
    private val guiLease: GuiExecutionLease? = null,
    private val appControlRejection: () -> OrchestrationRejection? = { null },
) {
    /** Merges live discovery with the catalog and rechecks cached packages before reporting them. */
    fun buildEnvironmentProfile(extraInstalledEntries: List<InstalledAppEntry> = emptyList()): DeviceEnvironmentProfile {
        val probe = systemProbe
        val fingerprint = snapshotProvider()?.fingerprint ?: probe?.deviceFingerprint()
            ?: DeviceFingerprint("unknown", "unknown", 0)
        val ownPackage = probe?.ownPackageName() ?: BuildConfig.APPLICATION_ID
        val ownPackageKey = ownPackage.lowercase(Locale.ROOT)
        val livePackages = extraInstalledEntries.mapTo(hashSetOf()) { it.packageName.lowercase(Locale.ROOT) }
        val catalogEntries = catalogStore.listApps().mapNotNull { app ->
            val pkg = app.packageName.lowercase(Locale.ROOT)
            if (pkg == ownPackageKey ||
                pkg in livePackages ||
                pkg in InstalledAppResolver.DEFAULT_BLOCKED_PACKAGES ||
                (probe != null && !runCatching { probe.hasLaunchablePackage(app.packageName) }.getOrDefault(false))
            ) {
                null
            } else {
                InstalledAppEntry(app.packageName, app.displayName, app.launchActivity, app.isSystemApp)
            }
        }
        val installedEntries = extraInstalledEntries + catalogEntries
        val locale = Locale.getDefault()
        return DeviceEnvironmentDetector.detect(
            installedEntries = installedEntries,
            ownPackageName = ownPackage,
            fingerprint = fingerprint,
            localeTag = probe?.probeLocaleTag() ?: locale.toLanguageTag(),
            regionCode = probe?.probeRegionCode() ?: locale.country,
            timeZoneId = probe?.probeTimeZoneId() ?: TimeZone.getDefault().id,
            hasPlayStore = probe?.probeHasPlayStore() == true ||
                installedEntries.any { it.packageName == "com.android.vending" },
        )
    }

    /**
     * Generates a single-line compact Tier 0 capability summary suitable for session System Prompt
     * freezing without polluting KV Prefix Cache or dumping hundreds of app names.
     */
    fun buildTier0SummaryLine(): String {
        val snap = snapshotProvider()
        val appCount = catalogStore.countApps().coerceAtLeast(snap?.appCount ?: 0)
        if (snap == null) {
            return "本机快脑初始化中：已缓存 $appCount 个应用直启"
        }
        val caps = buildList {
            when (snap.torchCapability.status) {
                CapabilityStatus.AVAILABLE -> add("手电筒(原生)")
                CapabilityStatus.DEGRADED -> add("手电筒(快捷面板)")
                CapabilityStatus.UNAVAILABLE -> Unit
            }
            if (snap.audioControl.status == CapabilityStatus.AVAILABLE) add("音量/媒体")
            if (snap.dialerDraft.status == CapabilityStatus.AVAILABLE ||
                snap.smsDraft.status == CapabilityStatus.AVAILABLE ||
                snap.calendarDraft.status == CapabilityStatus.AVAILABLE
            ) {
                add("草稿")
            }
            if (snap.globalActions.quickSettings) add("快捷面板")
            if (snap.cameraPreview.status == CapabilityStatus.AVAILABLE ||
                snap.recorderUi.status != CapabilityStatus.UNAVAILABLE
            ) {
                add("预览入口")
            }
        }.joinToString("/").ifEmpty { "基础状态查询" }
        return "本机快脑已就绪：$appCount 个应用直启 + $caps"
    }

    /** Routes and executes clean direct user instructions at 0-Token cost, failing closed on risk/taint. */
    fun routeAndExecute(
        rawInput: String,
        context: FastBrainRouteContext = FastBrainRouteContext(),
    ): FastBrainRouteResult {
        // Pre-classifier fail-closed gate 1: Emergency stop
        if (emergencyStopBus.isKilled()) {
            return FastBrainRouteResult(
                outcome = FastBrainRouteOutcome.DENIED,
                action = null,
                riskLevel = FastBrainRiskLevel.L2,
                usedTier = CapabilityTier.UNAVAILABLE,
                reasonCode = "HALTED_USER_KILL",
                message = "急停已激活，快脑拒绝调用分类器与执行任何操作",
            )
        }

        val input = rawInput.trim()
        if (input.isEmpty()) {
            return FastBrainRouteResult(
                outcome = FastBrainRouteOutcome.NOT_MATCHED,
                action = null,
                riskLevel = null,
                reasonCode = "EMPTY_INPUT",
                message = "空指令",
            )
        }

        // Pre-classifier fail-closed gate 2: Gate 1 taint veto (short-circuits before semantic classifier!)
        if (context.tainted || Gate1TaintScanner.containsTaint(input)) {
            return FastBrainRouteResult(
                outcome = FastBrainRouteOutcome.DENIED,
                action = null,
                riskLevel = FastBrainRiskLevel.L2,
                usedTier = CapabilityTier.UNAVAILABLE,
                reasonCode = "TAINTED_INPUT_VETO",
                message = "检测到外部页面污染标记(${context.taintDetail ?: "GATE1_TAINT"})，快脑一票否决",
            )
        }

        val normalized = Normalizer.normalize(input, Normalizer.Form.NFKC)
        if (blocksFinancialHandoff(normalized, modelGenerated = false)) return financialHandoffBlock()

        val snapshot = snapshotProvider()
        val apps = catalogStore.listApps()
        val request = classifierRequest(input, context, apps, snapshot)

        // Hop 1: Deterministic rule & catalog alias classifier
        val ruleDecision = if (ruleClassifier.isReady()) {
            ruleClassifier.classify(request)
        } else {
            FastBrainIntentDecision(matchKind = IntentMatchKind.NO_MATCH, engineTag = ruleClassifier.engineId)
        }
        if (ruleDecision.matchKind == IntentMatchKind.REJECTED_TAINTED) {
            return taintedDenied("RULE_CLASSIFIER_TAINTED")
        }
        if (ruleDecision.matchKind == IntentMatchKind.DETERMINISTIC_RULE && !ruleDecision.intentId.isNullOrBlank()) {
            return executeProposal(ruleDecision, input, context, snapshot, apps)
        }

        // Hop 2: Optional semantic classifier SPI (default NoOpSemanticIntentClassifier)
        if (semanticClassifier.isReady()) {
            val semDecision = semanticClassifier.classify(request)
            when (semDecision.matchKind) {
                IntentMatchKind.REJECTED_TAINTED -> return taintedDenied("SEMANTIC_CLASSIFIER_TAINTED")
                IntentMatchKind.NO_MATCH -> return notMatched("SEMANTIC_NO_MATCH", semDecision)
                IntentMatchKind.AMBIGUOUS_HANDOFF -> return handoffLowCertainty(
                    semDecision = semDecision,
                    reasonCode = "SEMANTIC_AMBIGUOUS_HANDOFF",
                    message = "语义快脑判定意图存在歧义，交由慢脑决策",
                    fallbackGoal = input,
                )
                IntentMatchKind.SEMANTIC_MODEL,
                IntentMatchKind.DETERMINISTIC_RULE -> {
                    val intentId = semDecision.intentId?.takeIf { it.isNotBlank() }
                        ?: return notMatched("SEMANTIC_EMPTY_INTENT", semDecision)

                    // Strict fail-closed semantic acceptance thresholds: confidence >= 0.85 && surpriseScore <= 0.35
                    if (semDecision.confidence < minSemanticConfidence) {
                        return handoffLowCertainty(
                            semDecision = semDecision,
                            reasonCode = "SEMANTIC_LOW_CONFIDENCE_HANDOFF",
                            message = "语义分类置信度不足(${semDecision.confidence} < $minSemanticConfidence)，禁止盲跑，交由慢脑处理",
                            fallbackGoal = input,
                        )
                    }
                    if (semDecision.surpriseScore > maxSemanticSurprise) {
                        return handoffLowCertainty(
                            semDecision = semDecision,
                            reasonCode = "SEMANTIC_HIGH_SURPRISE_HANDOFF",
                            message = "语义分类惊喜度过高(${semDecision.surpriseScore} > $maxSemanticSurprise)，禁止盲跑，交由慢脑处理",
                            fallbackGoal = input,
                        )
                    }
                    return executeProposal(semDecision, input, context, snapshot, apps)
                }
            }
        }

        return FastBrainRouteResult(
            outcome = FastBrainRouteOutcome.NOT_MATCHED,
            action = null,
            riskLevel = null,
            reasonCode = "NOT_MATCHED",
            message = "未命中本地快脑原语，交由常规慢脑处理",
        )
    }

    internal fun matchesAppLaunch(goal: String, context: FastBrainRouteContext): Boolean {
        if (!APP_REQUEST_PREFIX.containsMatchIn(goal)) return false
        return ruleClassifier.classify(classifierRequest(goal, context, catalogStore.listApps(), null))
            .intentId == FastBrainIntentIds.OPEN_APP
    }

    internal fun requiresAppControl(goal: String, context: FastBrainRouteContext): Boolean {
        val decision = ruleClassifier.classify(classifierRequest(goal, context, catalogStore.listApps(), null))
        return decision.intentId in CROSS_APP_INTENTS ||
            (decision.intentId == FastBrainIntentIds.PLACE_CALL && !decision.slots["phone"].isNullOrBlank())
    }

    /** Checks a handoff without acquiring the GUI lease or executing a classified action. */
    internal fun checkHandoffSafety(
        goal: String,
        context: FastBrainRouteContext,
        modelGenerated: Boolean,
    ): FastBrainRouteResult? {
        if (emergencyStopBus.isKilled()) {
            return FastBrainRouteResult(
                FastBrainRouteOutcome.DENIED, null, FastBrainRiskLevel.L2,
                reasonCode = "HALTED_USER_KILL", message = "急停已激活，任务未派发。",
            )
        }
        if (context.tainted || Gate1TaintScanner.containsTaint(goal)) return taintedDenied("HANDOFF_GOAL_TAINTED")
        val normalized = Normalizer.normalize(goal, Normalizer.Form.NFKC)
        if (blocksFinancialHandoff(normalized, modelGenerated)) return financialHandoffBlock()
        if (!modelGenerated || PurchasePreparation.matches(normalized)) return null
        // Direct actions identified by the existing classifier still need their normal user intent and gates.
        val decision = ruleClassifier.classify(classifierRequest(normalized, context, emptyList(), null))
        if (decision.matchKind == IntentMatchKind.REJECTED_TAINTED) return taintedDenied("RULE_CLASSIFIER_TAINTED")
        if (decision.intentId in FastBrainIntentIds.L2_SENTINEL_INTENTS) {
            return FastBrainRouteResult(
                FastBrainRouteOutcome.REQUIRE_L2_APPROVAL, null, FastBrainRiskLevel.L2,
                reasonCode = "L2_ACTION_REQUIRED", message = "语义路由生成的操作需要 L2 审批，任务未派发。",
            )
        }
        val unsafeUrl = decision.intentId == FastBrainIntentIds.OPEN_HTTPS && decision.slots["unsafe_scheme"] != null
        val protectedScreenshot = decision.intentId == FastBrainIntentIds.TAKE_SCREENSHOT &&
            (context.isFlagSecureWindow || context.isSensitiveWindow)
        return when {
            unsafeUrl -> FastBrainRouteResult(
                FastBrainRouteOutcome.DENIED, null, FastBrainRiskLevel.L2,
                reasonCode = "UNSAFE_URL_SCHEME_DENIED", message = "安全策略硬拒止非 https:// 协议。",
            )
            protectedScreenshot -> FastBrainRouteResult(
                FastBrainRouteOutcome.DENIED, null, FastBrainRiskLevel.L2,
                reasonCode = "SCREENSHOT_BLOCKED_FLAG_SECURE", message = "当前窗口命中敏感保护状态，拒止截屏。",
            )
            else -> null
        }
    }

    private fun classifierRequest(
        input: String,
        context: FastBrainRouteContext,
        apps: List<LocalAppEntry>,
        snapshot: DeviceCapabilitySnapshot?,
    ) = FastBrainIntentRequest(
        utterance = input,
        tainted = false,
        availableAppAliases = apps.map { AppAliasHint(it.packageName, it.displayName, it.normalizedAliases) },
        availableCapabilityIds = snapshot?.allProbes()?.filter { it.status != CapabilityStatus.UNAVAILABLE }?.map { it.key }.orEmpty(),
        locale = context.locale,
    )

    private fun executeProposal(
        decision: FastBrainIntentDecision,
        rawInput: String,
        context: FastBrainRouteContext,
        snapshot: DeviceCapabilitySnapshot?,
        apps: List<LocalAppEntry>,
    ): FastBrainRouteResult {
        val leases = guiLease
        if (leases == null || decision.intentId == FastBrainIntentIds.QUERY_DEVICE_STATUS ||
            decision.intentId in FastBrainIntentIds.L2_SENTINEL_INTENTS
        ) return executeClassifiedProposal(decision, rawInput, context, snapshot, apps)

        val inherited = context.guiLeaseToken
        val token = inherited ?: leases.tryAcquire(GuiExecutionLease.Owner.MODE1_TASK, UUID.randomUUID().toString())
        if (token == null || !leases.isHeld(token)) {
            val stopped = emergencyStopBus.isKilled()
            return FastBrainRouteResult(
                outcome = FastBrainRouteOutcome.DENIED,
                action = null,
                riskLevel = null,
                reasonCode = if (stopped) "HALTED_USER_KILL" else "MODE1_TASK_BUSY",
                message = if (stopped) "急停已激活，拒绝启动快脑" else GuiExecutionLease.BUSY_MESSAGE,
            )
        }
        try {
            return leases.withToken(token) {
                executeClassifiedProposal(decision, rawInput, context, snapshot, apps)
            }
        } finally {
            if (inherited == null) leases.release(token)
        }
    }

    private fun executeClassifiedProposal(
        decision: FastBrainIntentDecision,
        rawInput: String,
        context: FastBrainRouteContext,
        snapshot: DeviceCapabilitySnapshot?,
        apps: List<LocalAppEntry>,
    ): FastBrainRouteResult {
        val proposedIntent = decision.intentId.orEmpty()
        val intentId = if (proposedIntent == FastBrainIntentIds.PLACE_CALL &&
            !decision.slots["phone"].isNullOrBlank()
        ) FastBrainIntentIds.DRAFT_DIAL else proposedIntent
        val baseMeta = mapOf(
            "engine_tag" to decision.engineTag,
            "match_kind" to decision.matchKind.name,
            "intent_id" to intentId,
        )

        if (intentId in FastBrainIntentIds.L2_SENTINEL_INTENTS) {
            // Mode 1 verifies the actual UI target, including payment controls.
            return notMatched("MODE1_ACTION_REQUIRED", decision)
        }

        if (intentId in CROSS_APP_INTENTS) {
            appControlRejection()?.let { rejection ->
                return FastBrainRouteResult(
                    FastBrainRouteOutcome.DENIED, null, FastBrainRiskLevel.L1,
                    reasonCode = rejection.code, message = rejection.message, metadata = baseMeta,
                )
            }
        }

        // 2. Strict URL whitelist (https:// only; hard-deny intent://, file://, javascript:, http://, etc.)
        if (intentId == FastBrainIntentIds.OPEN_HTTPS) {
            val url = decision.slots["url"].orEmpty().trim()
            val unsafeScheme = decision.slots["unsafe_scheme"]?.takeIf { it.isNotBlank() }
                ?: extractUnsafeScheme(url)
            if (unsafeScheme != null || !url.startsWith("https://", ignoreCase = true)) {
                return FastBrainRouteResult(
                    outcome = FastBrainRouteOutcome.DENIED,
                    action = FastBrainAction(FastBrainActionKind.OPEN_HTTPS, FastBrainRiskLevel.L2, mapOf("url" to url)),
                    riskLevel = FastBrainRiskLevel.L2,
                    usedTier = CapabilityTier.UNAVAILABLE,
                    reasonCode = "UNSAFE_URL_SCHEME_DENIED",
                    message = "安全策略硬拒止非 https:// 协议 (${unsafeScheme ?: "invalid"}:)",
                    metadata = baseMeta,
                )
            }
            val action = FastBrainAction(FastBrainActionKind.OPEN_HTTPS, FastBrainRiskLevel.L1, mapOf("url" to url))
            val ok = runCatching { executor.openHttpsUrl(url) }.getOrDefault(false)
            return simpleExecResult(action, CapabilityTier.NATIVE_API, ok, "HTTPS_OPENED", "已通过浏览器打开 $url", "未找到可用浏览器处理 $url", baseMeta)
        }

        // 3. L0 read-only status queries
        if (intentId == FastBrainIntentIds.QUERY_DEVICE_STATUS) {
            return when (decision.slots["query_kind"]) {
                DeterministicRuleIntentClassifier.QUERY_KIND_INSTALLED_APPS -> {
                    val preview = apps.take(8).joinToString("、") { it.displayName }
                    FastBrainRouteResult(
                        outcome = FastBrainRouteOutcome.EXECUTED,
                        action = FastBrainAction(FastBrainActionKind.QUERY_INSTALLED_APPS, FastBrainRiskLevel.L0),
                        riskLevel = FastBrainRiskLevel.L0,
                        usedTier = CapabilityTier.NATIVE_API,
                        reasonCode = "L0_APPS_QUERIED",
                        message = "本地目录已索引 ${apps.size} 个应用${if (preview.isNotEmpty()) "（如：$preview）" else ""}",
                        metadata = baseMeta + mapOf("app_count" to apps.size.toString()),
                    )
                }
                DeterministicRuleIntentClassifier.QUERY_KIND_BATTERY -> FastBrainRouteResult(
                    outcome = FastBrainRouteOutcome.EXECUTED,
                    action = FastBrainAction(FastBrainActionKind.QUERY_BATTERY, FastBrainRiskLevel.L0),
                    riskLevel = FastBrainRiskLevel.L0,
                    usedTier = CapabilityTier.NATIVE_API,
                    reasonCode = "L0_BATTERY_QUERIED",
                    message = executor.queryBatterySummary(),
                    metadata = baseMeta,
                )
                DeterministicRuleIntentClassifier.QUERY_KIND_VOLUME -> FastBrainRouteResult(
                    outcome = FastBrainRouteOutcome.EXECUTED,
                    action = FastBrainAction(FastBrainActionKind.QUERY_VOLUME, FastBrainRiskLevel.L0),
                    riskLevel = FastBrainRiskLevel.L0,
                    usedTier = CapabilityTier.NATIVE_API,
                    reasonCode = "L0_VOLUME_QUERIED",
                    message = executor.queryVolumeSummary(),
                    metadata = baseMeta,
                )
                else -> FastBrainRouteResult(
                    outcome = FastBrainRouteOutcome.EXECUTED,
                    action = FastBrainAction(FastBrainActionKind.QUERY_STORAGE_MEMORY_THERMAL, FastBrainRiskLevel.L0),
                    riskLevel = FastBrainRiskLevel.L0,
                    usedTier = CapabilityTier.NATIVE_API,
                    reasonCode = "L0_DEVICE_HEALTH_QUERIED",
                    message = executor.queryStorageMemoryThermalSummary(),
                    metadata = baseMeta,
                )
            }
        }

        // 4. L1 Torch with 3-tier automatic degradation (NATIVE_API -> ACCESSIBILITY_GLOBAL -> UNAVAILABLE)
        if (intentId == FastBrainIntentIds.TOGGLE_TORCH) {
            val enable = !decision.slots["enabled"].equals("false", ignoreCase = true)
            val action = FastBrainAction(FastBrainActionKind.TOGGLE_TORCH, FastBrainRiskLevel.L1, mapOf("enabled" to enable.toString()))
            val cameraId = snapshot?.torchCameraId
            if (cameraId != null) {
                val nativeOk = runCatching { executor.setTorchNative(cameraId, enable) }.getOrDefault(false)
                if (nativeOk) {
                    return FastBrainRouteResult(
                        outcome = FastBrainRouteOutcome.EXECUTED,
                        action = action,
                        riskLevel = FastBrainRiskLevel.L1,
                        usedTier = CapabilityTier.NATIVE_API,
                        reasonCode = "TORCH_NATIVE_EXECUTED",
                        message = if (enable) "已通过原生硬件接口打开手电筒" else "已通过原生硬件接口关闭手电筒",
                        metadata = baseMeta,
                    )
                }
            }
            val canQuickSettings = snapshot?.globalActions?.quickSettings != false
            if (canQuickSettings && runCatching { executor.performGlobalAction(FastBrainActionKind.GLOBAL_ACTION_QUICK_SETTINGS) }.getOrDefault(false)) {
                val toggleWord = if (enable) "打开" else "关闭"
                val goal = "在快捷设置面板中点击手电筒开关以${toggleWord}手电筒"
                return FastBrainRouteResult(
                    outcome = FastBrainRouteOutcome.HANDOFF_TO_SLOW_BRAIN,
                    action = action.copy(remainingSlowBrainGoal = goal),
                    riskLevel = FastBrainRiskLevel.L1,
                    usedTier = CapabilityTier.ACCESSIBILITY_GLOBAL,
                    reasonCode = "TORCH_DEGRADED_TO_QUICK_SETTINGS",
                    message = "手电筒原生通道不可用或被占用，已降级拉出系统快捷设置面板交由慢脑点击开关",
                    remainingGoal = goal,
                    metadata = baseMeta + mapOf("fallback_action" to FastBrainActionKind.GLOBAL_ACTION_QUICK_SETTINGS.name),
                )
            }
            return FastBrainRouteResult(
                outcome = FastBrainRouteOutcome.DENIED,
                action = action,
                riskLevel = FastBrainRiskLevel.L1,
                usedTier = CapabilityTier.UNAVAILABLE,
                reasonCode = "TORCH_UNAVAILABLE",
                message = "设备无可用闪光灯且无法打开快捷设置面板",
                metadata = baseMeta,
            )
        }

        // 5. Screenshot (strictly hard-denied on FLAG_SECURE or sensitive windows)
        if (intentId == FastBrainIntentIds.TAKE_SCREENSHOT) {
            val action = FastBrainAction(FastBrainActionKind.GLOBAL_ACTION_SCREENSHOT, FastBrainRiskLevel.L1)
            if (context.isFlagSecureWindow || context.isSensitiveWindow) {
                return FastBrainRouteResult(
                    outcome = FastBrainRouteOutcome.DENIED,
                    action = action,
                    riskLevel = FastBrainRiskLevel.L2,
                    usedTier = CapabilityTier.UNAVAILABLE,
                    reasonCode = "SCREENSHOT_BLOCKED_FLAG_SECURE",
                    message = "当前窗口命中 FLAG_SECURE 或敏感保护状态，硬拒止截屏",
                    metadata = baseMeta,
                )
            }
            val ok = runCatching { executor.performGlobalAction(FastBrainActionKind.GLOBAL_ACTION_SCREENSHOT) }.getOrDefault(false)
            return simpleExecResult(action, CapabilityTier.ACCESSIBILITY_GLOBAL, ok, "SCREENSHOT_TAKEN", "已完成截屏", "截屏执行失败", baseMeta)
        }

        // 6. Local App Launch + Compound Instruction Handoff + Payment/Bank Follow-up L2 Gate
        if (intentId == FastBrainIntentIds.OPEN_APP) {
            return executeOpenAppProposal(decision, apps, baseMeta)
        }

        // 7. Remaining L1 Global Actions, Audio/Media, Preview/Draft, Clipboard Write, Share, Local Note
        return when (intentId) {
            FastBrainIntentIds.OPEN_QUICK_SETTINGS ->
                execGlobal(FastBrainActionKind.GLOBAL_ACTION_QUICK_SETTINGS, "已打开系统快捷面板", baseMeta)
            FastBrainIntentIds.LOCK_SCREEN ->
                execGlobal(FastBrainActionKind.GLOBAL_ACTION_LOCK_SCREEN, "已锁屏", baseMeta)
            FastBrainIntentIds.OPEN_NOTIFICATIONS ->
                execGlobal(FastBrainActionKind.GLOBAL_ACTION_NOTIFICATIONS, "已展开通知栏", baseMeta)
            FastBrainIntentIds.TOGGLE_SPLIT_SCREEN ->
                execGlobal(FastBrainActionKind.GLOBAL_ACTION_SPLIT_SCREEN, "已切换分屏", baseMeta)
            FastBrainIntentIds.NAVIGATE_BACK ->
                execGlobal(FastBrainActionKind.GLOBAL_ACTION_BACK, "已返回上一级", baseMeta)
            FastBrainIntentIds.NAVIGATE_HOME ->
                execGlobal(FastBrainActionKind.GLOBAL_ACTION_HOME, "已返回桌面", baseMeta)
            FastBrainIntentIds.OPEN_RECENTS ->
                execGlobal(FastBrainActionKind.GLOBAL_ACTION_RECENTS, "已打开最近任务", baseMeta)
            FastBrainIntentIds.SET_VOLUME -> {
                val arg = decision.slots["value"].orEmpty().ifBlank { "UP" }
                val action = FastBrainAction(FastBrainActionKind.SET_VOLUME, FastBrainRiskLevel.L1, mapOf("value" to arg))
                val ok = runCatching { executor.setVolume(arg) }.getOrDefault(false)
                simpleExecResult(action, CapabilityTier.NATIVE_API, ok, "VOLUME_UPDATED", "已调整媒体音量 ($arg)", "音量调整失败", baseMeta)
            }
            FastBrainIntentIds.SET_RINGER -> {
                val mode = decision.slots["mode"].orEmpty().ifBlank { "NORMAL" }
                val action = FastBrainAction(FastBrainActionKind.SET_RINGER, FastBrainRiskLevel.L1, mapOf("mode" to mode))
                val ok = runCatching { executor.setRingerMode(mode) }.getOrDefault(false)
                simpleExecResult(action, CapabilityTier.NATIVE_API, ok, "RINGER_UPDATED", "已切换响铃模式为 $mode", "响铃模式切换失败", baseMeta)
            }
            FastBrainIntentIds.MEDIA_KEY -> {
                val cmd = decision.slots["command"].orEmpty().ifBlank { "PLAY_PAUSE" }
                val action = FastBrainAction(FastBrainActionKind.MEDIA_KEY, FastBrainRiskLevel.L1, mapOf("command" to cmd))
                val ok = runCatching { executor.dispatchMediaKey(cmd) }.getOrDefault(false)
                simpleExecResult(action, CapabilityTier.NATIVE_API, ok, "MEDIA_KEY_SENT", "已派发媒体控制 ($cmd)", "媒体控制失败", baseMeta)
            }
            FastBrainIntentIds.OPEN_CAMERA -> {
                val action = FastBrainAction(FastBrainActionKind.OPEN_CAMERA, FastBrainRiskLevel.L1)
                val ok = runCatching { executor.openCameraPreview(snapshot?.cameraPreview?.targetPackage) }.getOrDefault(false)
                simpleExecResult(action, CapabilityTier.NATIVE_API, ok, "CAMERA_PREVIEW_OPENED", "已打开相机预览界面（不自动拍照）", "未找到可用相机预览", baseMeta)
            }
            FastBrainIntentIds.OPEN_RECORDER -> {
                val action = FastBrainAction(FastBrainActionKind.OPEN_RECORDER, FastBrainRiskLevel.L1)
                val ok = runCatching { executor.openRecorderUi(snapshot?.recorderUi?.targetPackage) }.getOrDefault(false)
                simpleExecResult(action, CapabilityTier.NATIVE_API, ok, "RECORDER_UI_OPENED", "已打开录音机界面（不自动开始录音）", "未找到可用系统录音机", baseMeta)
            }
            FastBrainIntentIds.DRAFT_DIAL -> {
                val phone = decision.slots["phone"]
                val action = FastBrainAction(FastBrainActionKind.DRAFT_DIAL, FastBrainRiskLevel.L1, buildMap { phone?.let { put("phone", it) } })
                val ok = runCatching { executor.openDialerDraft(phone) }.getOrDefault(false)
                simpleExecResult(action, CapabilityTier.NATIVE_API, ok, "DIAL_DRAFT_OPENED", "已打开拨号盘草稿（不自动拨出）", "无法打开拨号盘", baseMeta)
            }
            FastBrainIntentIds.DRAFT_SMS -> {
                val recipient = decision.slots["recipient"]
                val body = decision.slots["body"]
                val action = FastBrainAction(FastBrainActionKind.DRAFT_SMS, FastBrainRiskLevel.L1, buildMap { body?.let { put("body", it) } })
                val ok = runCatching { executor.openSmsDraft(recipient, body) }.getOrDefault(false)
                simpleExecResult(action, CapabilityTier.NATIVE_API, ok, "SMS_DRAFT_OPENED", "已打开短信草稿（不自动发送）", "无法打开短信草稿", baseMeta)
            }
            FastBrainIntentIds.DRAFT_EVENT -> {
                val title = decision.slots["title"]
                val action = FastBrainAction(FastBrainActionKind.DRAFT_EVENT, FastBrainRiskLevel.L1, buildMap { title?.let { put("title", it) } })
                val ok = runCatching { executor.openCalendarDraft(title) }.getOrDefault(false)
                simpleExecResult(action, CapabilityTier.NATIVE_API, ok, "CALENDAR_DRAFT_OPENED", "已打开日程草稿", "无法打开系统日历", baseMeta)
            }
            FastBrainIntentIds.OPEN_MAP -> {
                val query = decision.slots["query"].orEmpty().ifBlank { rawInput }
                val action = FastBrainAction(FastBrainActionKind.OPEN_MAP, FastBrainRiskLevel.L1, mapOf("query" to query))
                val ok = runCatching { executor.openMapQuery(query) }.getOrDefault(false)
                simpleExecResult(action, CapabilityTier.NATIVE_API, ok, "MAP_OPENED", "已在地图中定位：$query", "未找到可用地图应用", baseMeta)
            }
            FastBrainIntentIds.WRITE_CLIPBOARD -> {
                val text = decision.slots["text"].orEmpty()
                if (text.isEmpty()) {
                    return notMatched("CLIPBOARD_EMPTY_TEXT", decision)
                }
                val action = FastBrainAction(FastBrainActionKind.WRITE_CLIPBOARD, FastBrainRiskLevel.L1, mapOf("length" to text.length.toString()))
                val ok = runCatching { executor.writeClipboard(text) }.getOrDefault(false)
                simpleExecResult(action, CapabilityTier.NATIVE_API, ok, "CLIPBOARD_WRITTEN", "已写入剪贴板（${text.length} 字符）", "写入剪贴板失败", baseMeta)
            }
            FastBrainIntentIds.SHARE_SHEET -> {
                val text = decision.slots["text"].orEmpty().ifBlank { rawInput }
                val action = FastBrainAction(FastBrainActionKind.SHARE_SHEET, FastBrainRiskLevel.L1)
                val ok = runCatching { executor.openShareSheet(text) }.getOrDefault(false)
                simpleExecResult(action, CapabilityTier.NATIVE_API, ok, "SHARE_SHEET_OPENED", "已拉起系统分享面板", "拉起系统分享失败", baseMeta)
            }
            FastBrainIntentIds.ADD_LOCAL_NOTE -> {
                val note = decision.slots["content"].orEmpty()
                if (note.isEmpty()) {
                    return notMatched("LOCAL_NOTE_EMPTY", decision)
                }
                val action = FastBrainAction(FastBrainActionKind.ADD_LOCAL_NOTE, FastBrainRiskLevel.L1, mapOf("content" to note))
                val ok = runCatching { executor.addLocalNote(note) }.getOrDefault(false)
                simpleExecResult(action, CapabilityTier.NATIVE_API, ok, "LOCAL_NOTE_ADDED", "已记录本地备忘", "写入本地备忘失败", baseMeta)
            }
            else -> notMatched("UNSUPPORTED_INTENT", decision)
        }
    }

    private fun executeOpenAppProposal(
        decision: FastBrainIntentDecision,
        apps: List<LocalAppEntry>,
        baseMeta: Map<String, String>,
    ): FastBrainRouteResult {
        val pkgSlot = decision.slots["package_name"]?.trim()?.takeIf { it.isNotEmpty() }
        val appQuery = decision.slots["app_query"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: decision.slots["display_label"]?.trim()?.takeIf { it.isNotEmpty() }
        val targetApp = pkgSlot?.let { pkg -> apps.firstOrNull { it.packageName == pkg } }
            ?: appQuery?.let { q -> catalogStore.findAppsByQuery(q).firstOrNull() }
            ?: return FastBrainRouteResult(
                outcome = FastBrainRouteOutcome.NOT_MATCHED,
                action = null,
                riskLevel = null,
                reasonCode = "APP_NOT_IN_CATALOG",
                message = "本地目录未命中目标应用(${pkgSlot ?: appQuery.orEmpty()})",
                metadata = baseMeta,
            )

        val residual = decision.residualSlowBrainGoal?.trim()?.takeIf { it.isNotEmpty() }
        if (residual != null && (MultilingualSafetyTerms.isDirectFinancialCommand(residual) ||
                (FinancialActionRisk.requiresApproval(residual) && isPaymentOrBankingApp(targetApp)))) {
            return l2Approval(
                kind = FastBrainActionKind.L2_PAYMENT_APP_FOLLOWUP,
                code = "L2_PAYMENT_APP_FOLLOWUP_FORBIDDEN",
                msg = "资金确认需要 L2 审批与硬件签名",
                metadata = baseMeta + mapOf("package_name" to targetApp.packageName),
            )
        }

        val handoffGoal = residual?.let { "在${targetApp.displayName}中$it" }
        val action = FastBrainAction(
            kind = FastBrainActionKind.OPEN_APP,
            riskLevel = FastBrainRiskLevel.L1,
            arguments = mapOf("packageName" to targetApp.packageName, "appName" to targetApp.displayName),
            remainingSlowBrainGoal = handoffGoal,
        )
        val launched = runCatching { executor.launchApp(targetApp.packageName, targetApp.launchActivity) }.getOrDefault(false)
        if (!launched) {
            return FastBrainRouteResult(
                outcome = FastBrainRouteOutcome.DENIED,
                action = action,
                riskLevel = FastBrainRiskLevel.L1,
                usedTier = CapabilityTier.UNAVAILABLE,
                reasonCode = "APP_LAUNCH_FAILED",
                message = "无法拉起 ${targetApp.displayName} (${targetApp.packageName})",
                metadata = baseMeta + mapOf("package_name" to targetApp.packageName),
            )
        }

        if (residual != null) {
            val resolvedHandoffGoal = checkNotNull(handoffGoal)
            return FastBrainRouteResult(
                outcome = FastBrainRouteOutcome.HANDOFF_TO_SLOW_BRAIN,
                action = action,
                riskLevel = FastBrainRiskLevel.L1,
                usedTier = CapabilityTier.NATIVE_API,
                reasonCode = "COMPOUND_LAUNCH_HANDOFF",
                message = "已 0-Token 直启 ${targetApp.displayName}，交接后续任务给慢脑：$resolvedHandoffGoal",
                remainingGoal = resolvedHandoffGoal,
                metadata = baseMeta + mapOf(
                    "package_name" to targetApp.packageName,
                    "app_name" to targetApp.displayName,
                    "residual_goal" to residual,
                ),
            )
        }

        return FastBrainRouteResult(
            outcome = FastBrainRouteOutcome.EXECUTED,
            action = action,
            riskLevel = FastBrainRiskLevel.L1,
            usedTier = CapabilityTier.NATIVE_API,
            reasonCode = "APP_LAUNCHED",
            message = "已 0-Token 直启 ${targetApp.displayName} (${targetApp.packageName})",
            metadata = baseMeta + mapOf("package_name" to targetApp.packageName),
        )
    }

    private fun execGlobal(
        kind: FastBrainActionKind,
        okMsg: String,
        meta: Map<String, String>,
    ): FastBrainRouteResult {
        val action = FastBrainAction(kind, FastBrainRiskLevel.L1)
        val ok = runCatching { executor.performGlobalAction(kind) }.getOrDefault(false)
        return simpleExecResult(action, CapabilityTier.ACCESSIBILITY_GLOBAL, ok, "${kind.name}_EXECUTED", okMsg, "系统全局动作执行失败", meta)
    }

    private fun taintedDenied(code: String): FastBrainRouteResult = FastBrainRouteResult(
        outcome = FastBrainRouteOutcome.DENIED,
        action = null,
        riskLevel = FastBrainRiskLevel.L2,
        usedTier = CapabilityTier.UNAVAILABLE,
        reasonCode = "TAINTED_INPUT_VETO",
        message = "检测到污染输入 ($code)，快脑一票否决",
    )

    private fun handoffLowCertainty(
        semDecision: FastBrainIntentDecision,
        reasonCode: String,
        message: String,
        fallbackGoal: String,
    ): FastBrainRouteResult = FastBrainRouteResult(
        outcome = FastBrainRouteOutcome.HANDOFF_TO_SLOW_BRAIN,
        action = null,
        riskLevel = null,
        usedTier = CapabilityTier.UNAVAILABLE,
        reasonCode = reasonCode,
        message = message,
        remainingGoal = semDecision.residualSlowBrainGoal ?: fallbackGoal,
        metadata = mapOf(
            "engine_tag" to semDecision.engineTag,
            "confidence" to semDecision.confidence.toString(),
            "surprise_score" to semDecision.surpriseScore.toString(),
        ),
    )

    private fun notMatched(code: String, decision: FastBrainIntentDecision): FastBrainRouteResult =
        FastBrainRouteResult(
            outcome = FastBrainRouteOutcome.NOT_MATCHED,
            action = null,
            riskLevel = null,
            reasonCode = code,
            message = "未命中本地快脑原语，交由常规慢脑处理",
            metadata = mapOf("engine_tag" to decision.engineTag),
        )

    private fun extractUnsafeScheme(url: String): String? {
        val idx = url.indexOf(':')
        if (idx <= 0) return null
        val scheme = url.substring(0, idx).lowercase(Locale.ROOT)
        return if (scheme == "https") null else scheme
    }

    private fun isPaymentOrBankingApp(app: LocalAppEntry): Boolean {
        val pkgLower = app.packageName.lowercase(Locale.ROOT)
        val labelLower = app.displayName.lowercase(Locale.ROOT)
        return pkgLower in PAYMENT_BANK_PACKAGES ||
            PAYMENT_BANK_KEYWORDS.any { pkgLower.contains(it) || labelLower.contains(it) }
    }

    private fun l2Approval(
        kind: FastBrainActionKind,
        code: String,
        msg: String,
        metadata: Map<String, String> = emptyMap(),
    ): FastBrainRouteResult = FastBrainRouteResult(
        outcome = FastBrainRouteOutcome.REQUIRE_L2_APPROVAL,
        action = FastBrainAction(kind, FastBrainRiskLevel.L2),
        riskLevel = FastBrainRiskLevel.L2,
        usedTier = CapabilityTier.UNAVAILABLE,
        reasonCode = code,
        message = msg,
        metadata = metadata,
    )

    private fun simpleExecResult(
        action: FastBrainAction,
        tier: CapabilityTier,
        ok: Boolean,
        okCode: String,
        okMsg: String,
        failMsg: String,
        metadata: Map<String, String> = emptyMap(),
    ): FastBrainRouteResult = if (ok) {
        FastBrainRouteResult(
            outcome = FastBrainRouteOutcome.EXECUTED,
            action = action,
            riskLevel = action.riskLevel,
            usedTier = tier,
            reasonCode = okCode,
            message = okMsg,
            metadata = metadata,
        )
    } else {
        FastBrainRouteResult(
            outcome = FastBrainRouteOutcome.DENIED,
            action = action,
            riskLevel = action.riskLevel,
            usedTier = CapabilityTier.UNAVAILABLE,
            reasonCode = "${action.kind.name}_FAILED",
            message = failMsg,
            metadata = metadata,
        )
    }

    private fun financialHandoffBlock() = l2Approval(
        FastBrainActionKind.L2_PAYMENT_APP_FOLLOWUP,
        "L2_PAYMENT_APP_FOLLOWUP_FORBIDDEN",
        "资金操作需要 L2 审批与硬件签名，任务未派发。",
    )

    private fun blocksFinancialHandoff(goal: String, modelGenerated: Boolean): Boolean =
        when (PurchaseIntentClassifier.classify(goal)) {
            PurchaseIntentClassifier.Intent.PURCHASE_PREPARATION -> false
            PurchaseIntentClassifier.Intent.DIRECT_FINANCIAL_ACTION -> true
            PurchaseIntentClassifier.Intent.NON_PURCHASE ->
                FinancialActionRisk.requiresApproval(goal) || DIRECT_FINANCIAL_COMMAND.containsMatchIn(goal) ||
                    (modelGenerated && (FINANCIAL_COMMAND.containsMatchIn(goal) ||
                        MultilingualSafetyTerms.credential.containsMatchIn(MultilingualSafetyTerms.normalize(goal))))
        }

    companion object {
        private val CROSS_APP_INTENTS = setOf(
            FastBrainIntentIds.OPEN_APP, FastBrainIntentIds.OPEN_MAP, FastBrainIntentIds.OPEN_CAMERA,
            FastBrainIntentIds.OPEN_RECORDER, FastBrainIntentIds.DRAFT_DIAL, FastBrainIntentIds.DRAFT_SMS,
            FastBrainIntentIds.DRAFT_EVENT,
        )
        private val APP_REQUEST_PREFIX = Regex(
            """(?i)^(?:(?:请(?:你)?|麻烦(?:你|帮我)?|帮我(?:先|看看)?|给我|我想|我要|现在|马上|立刻|请|先|再|please\b)[\s，,]*)*(?:打开|启动|进入|想用|想去|用|去|到|在|open\s+)""",
        )
        private val DIRECT_FINANCIAL_COMMAND = Regex(
            """^(?:(?:请|帮我|替我|给我|直接|立刻|马上|现在)[\s，,]*)*(?:(?:给|向).{1,16}?)?(?:转[账帳]|汇款|充值|提现|付钱|付款|支付)(?!宝|记录|历史|明细|状态|方式|方法|设置|说明|额度|限额|页面|流程|功能|金额)|(?:转[账帳]|汇款|充值|提现|付款|支付)\s*(?:[¥￥]\s*)?\d+\s*(?:元|块|人民币)|(?:直接|一键|自动|代我|替我)(?:下单|结账|付钱)|免密(?:付款|扣款)""",
        )
        private val FINANCIAL_COMMAND = Regex(
            "(?i)(?:支付(?!宝)|付款|转[账帳]|汇款|充值|提现)(?!记录|历史|明细|状态|方式|方法|设置|说明|额度|限额|页面|流程|功能|金额)|" +
                "(?:输入|填写|提供|提交).{0,8}交易(?:密码|验证码)|" +
                "(?<![a-z0-9])(?:enter|submit)\\s+(?:the\\s+)?(?:payment|transaction)\\s+(?:pin|password|verification code)",
        )
        const val DEFAULT_MIN_SEMANTIC_CONFIDENCE: Float = 0.85f
        const val DEFAULT_MAX_SEMANTIC_SURPRISE: Float = 0.35f

        private val PAYMENT_BANK_PACKAGES = setOf(
            "com.eg.android.alipaygphone",
            "com.unionpay",
            "com.icbc",
            "com.chinamworld.main",
            "cmb.pb",
            "com.chinamworld.bocmbci",
            "com.android.bankabc",
        )
        private val PAYMENT_BANK_KEYWORDS = listOf("alipay", "支付宝", "银行", "bank", "wallet", "钱包", "支付")
    }
}
