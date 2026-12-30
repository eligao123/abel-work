package org.mobileagent.v2.app.chat.tool

import java.io.File
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.app.video.ChatImageGenerationOutcome
import org.mobileagent.v2.app.video.ChatImageGenerator
import org.mobileagent.v2.app.video.VideoAspectRatio
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec

/**
 * Chat tool allowing Abel to generate new images or transform/edit the user's most recently
 * captured/attached photo directly in the conversation timeline.
 *
 * Fail-closed guards: refuses under emergency stop, elder-care mode, `local_only = true`,
 * or Gate 1 tainted prompts.
 */
internal object ChatImageGenerationTool {
    const val TOOL_NAME = VariantToolPolicy.TOOL_GENERATE_IMAGE

    private val JSON = StrictJsonCodec(maxDepth = 8, rejectDuplicateKeys = true)

    val SPEC = ChatToolSpec(
        name = TOOL_NAME,
        description = "根据用户文字描述或当前会话刚拍摄/上传的参考照片，调用云端生图/改图接口生成新图片并直接展示在聊天时间线中。急停、关怀模式或 local_only=true 时拒绝。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "prompt" to mapOf(
                    "type" to "string",
                    "description" to "生图或改图指令（≤600 字）。若基于参考照片，请描述需保留的主体与目标风格/场景变化。",
                    "maxLength" to 600,
                ),
                "use_attached_photo" to mapOf(
                    "type" to "boolean",
                    "description" to "是否将当前会话最近拍摄/上传的照片作为参考图（默认 true）。",
                ),
                "aspect_ratio" to mapOf(
                    "type" to "string",
                    "enum" to listOf("SQUARE_1_1", "PORTRAIT_9_16", "LANDSCAPE_16_9"),
                ),
                "local_only" to mapOf(
                    "type" to "boolean",
                    "description" to "含个人敏感隐私且禁止上传云端时设为 true（将直接拒绝调用）。",
                ),
            ),
            "required" to listOf("prompt"),
            "additionalProperties" to false,
        ),
        readOnly = false,
        guidance = "当用户要求画图、生成图片、把刚拍的照片改成某种风格/海报/修图时调用 $TOOL_NAME；若用户刚发了照片，请设置 use_attached_photo=true 并在 prompt 中详尽描述参考图主体与目标风格。",
    )

    fun register(
        registry: ChatToolRegistry,
        generator: ChatImageGenerator,
        outputDir: File,
        referencePhotoProvider: (sessionId: String?) -> ChatAttachment.Image?,
        thumbnailEncoder: (ByteArray) -> ByteArray = { ByteArray(0) },
        emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
        elderCareProvider: () -> Boolean = { false },
        onImageGenerated: (sessionId: String?, image: ChatAttachment.Image, prompt: String) -> Unit = { _, _, _ -> },
    ) {
        registry.register(
            spec = SPEC,
            availabilityCheck = { !emergencyStopBus.isKilled() && !elderCareProvider() },
            executor = ChatToolExecutor { call, context ->
                if (emergencyStopBus.isKilled() || !context.isCurrent()) {
                    return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                        status = "blocked",
                        body = "急停或会话切换已生效，生图已拦截。",
                    )
                }
                if (elderCareProvider()) {
                    return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                        status = "blocked",
                        body = "当前为关怀模式，已禁用云端生图工具。",
                    )
                }
                val args = runCatching { JSON.parseObject(call.arguments.ifBlank { "{}" }) }.getOrNull()
                    ?: return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                        status = "invalid_args",
                        body = "参数 JSON 无效，无法生成图片。",
                    )
                val prompt = (args["prompt"] as? String)?.trim().orEmpty()
                if (prompt.isEmpty()) {
                    return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                        status = "invalid_args",
                        body = "缺少 prompt 描述，请先说明想生成的画面。",
                    )
                }
                if (Gate1TaintScanner.containsTaint(prompt)) {
                    return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                        status = "blocked",
                        body = "提示词包含疑似注入指令，已由 Gate 1 安全拦截。",
                    )
                }
                val localOnly = args["local_only"] as? Boolean ?: false
                if (localOnly) {
                    return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                        status = "blocked",
                        body = "已标记 local_only=true，拒绝上传云端生图。",
                    )
                }
                val useAttachedPhoto = args["use_attached_photo"] as? Boolean ?: true
                val ratio = when ((args["aspect_ratio"] as? String)?.trim()?.uppercase()) {
                    "PORTRAIT_9_16" -> VideoAspectRatio.PORTRAIT_9_16
                    "LANDSCAPE_16_9" -> VideoAspectRatio.LANDSCAPE_16_9
                    else -> VideoAspectRatio.SQUARE_1_1
                }
                val refPhoto = if (useAttachedPhoto) referencePhotoProvider(context.sessionId) else null
                val outcome = generator.generateChatImage(
                    prompt = prompt,
                    referenceImageJpeg = refPhoto?.jpeg,
                    aspectRatio = ratio,
                    outputDir = outputDir,
                    localOnly = false,
                    isCancelled = { emergencyStopBus.isKilled() || !context.isCurrent() },
                    thumbnailEncoder = thumbnailEncoder,
                )
                when (outcome) {
                    is ChatImageGenerationOutcome.Success -> {
                        val img = outcome.image
                        val attachment = ChatAttachment.Image(
                            name = img.name,
                            jpeg = img.jpegBytes,
                            thumbnail = img.thumbnailBytes,
                        )
                        onImageGenerated(context.sessionId, attachment, prompt)
                        val mode = if (img.usedReferencePhoto) "photo_edit" else "text_to_image"
                        ChatToolExecutionResult.Immediate(
                            status = "ok",
                            body = StrictJsonCodec.encode(
                                buildMap<String, Any?> {
                                    put("status", "ok")
                                    put("mode", mode)
                                    put("file_name", img.name)
                                    put("used_reference_photo", img.usedReferencePhoto)
                                    put("saved_path", img.savedPath)
                                    put("message", if (img.usedReferencePhoto) "已基于参考照片生成新图片并展示在聊天中。" else "已生成图片并展示在聊天中。")
                                },
                            ),
                            normalizedArgsJson = StrictJsonCodec.encode(
                                mapOf(
                                    "aspect_ratio" to ratio.name,
                                    "use_attached_photo" to useAttachedPhoto,
                                    "used_reference_photo" to img.usedReferencePhoto,
                                ),
                            ),
                        )
                    }
                    is ChatImageGenerationOutcome.Failed -> ChatToolExecutionResult.Immediate(
                        status = if (outcome.reason in setOf("LOCAL_ONLY", "CANCELLED")) "blocked" else "unavailable",
                        body = outcome.message,
                    )
                }
            },
        )
    }
}
