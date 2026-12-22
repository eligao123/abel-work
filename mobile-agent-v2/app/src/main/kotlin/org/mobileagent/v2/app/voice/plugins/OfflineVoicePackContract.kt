package org.mobileagent.v2.app.voice.plugins

import android.content.Context
import android.os.Build
import android.speech.SpeechRecognizer
import java.util.Locale

/**
 * Decoupled non-red-line capability contract reserving integration points for future
 * optional China-mirror offline voice packs (e.g., sherpa-onnx ASR + llama.cpp local LLM,
 * default 0 MB opt-in download) without introducing heavy dependencies or manifest changes.
 */
enum class OfflineVoicePackEngine {
    SYSTEM_SODA,
    SHERPA_ONNX_ASR,
    LLAMA_CPP_LOCAL_LLM,
}

enum class OfflinePackAvailability {
    NOT_INSTALLED_ZERO_MB,
    INSTALLED_READY,
    LANGUAGE_PACK_MISSING,
    UNSUPPORTED_DEVICE,
}

enum class OfflineAsrModelType {
    /** True streaming bilingual (Mandarin + English) Paraformer via sherpa-onnx OnlineRecognizer. */
    STREAMING_PARAFORMER,
    /** High-accuracy multilingual (Zh/En/Yue/Ja/Ko + ITN punctuation) SenseVoice-Small + Silero-VAD via OfflineRecognizer. */
    OFFLINE_SENSE_VOICE,
    /** Single-pass streaming bilingual Zipformer with native hotwords + CT-Transformer INT8 punctuation. */
    STREAMING_ZIPFORMER_PUNCT,
}

data class OfflineVoicePackFile(
    val fileName: String,
    val sha256: String,
    val expectedBytes: Long,
    val urls: List<String>,
    val alternateSha256s: Set<String> = emptySet(),
) {
    fun matchesDigest(actualSha256: String): Boolean {
        val normalized = actualSha256.lowercase(Locale.ROOT)
        return normalized == sha256.lowercase(Locale.ROOT) ||
            alternateSha256s.any { it.lowercase(Locale.ROOT) == normalized }
    }
}

data class OfflineVoicePackDescriptor(
    val id: String,
    val displayName: String,
    val badge: String,
    val summary: String,
    val modelType: OfflineAsrModelType,
    val approxDiskMb: Int,
    val approxRamMb: String,
    val files: List<OfflineVoicePackFile>,
) {
    val totalExpectedBytes: Long get() = files.sumOf { it.expectedBytes }
}

sealed interface OfflineVoicePackInstallState {
    data object NotInstalled : OfflineVoicePackInstallState
    data class Downloading(
        val fileIndex: Int,
        val fileCount: Int,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : OfflineVoicePackInstallState {
        val percent: Int
            get() = if (totalBytes > 0L) ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
    }
    data object Verifying : OfflineVoicePackInstallState
    data class Installed(val installedBytes: Long) : OfflineVoicePackInstallState
    data class Error(val message: String) : OfflineVoicePackInstallState
}

object OfflineVoicePackCatalog {
    const val PACK_STREAMING_PARAFORMER = "paraformer-zh-en-int8"
    const val PACK_SENSE_VOICE_SMALL = "sensevoice-small-int8"
    const val PACK_STREAMING_ZIPFORMER = "zipformer-zh-en-punct-int8"

    val STREAMING_PARAFORMER = OfflineVoicePackDescriptor(
        id = PACK_STREAMING_PARAFORMER,
        displayName = "Streaming Paraformer（流式轻量中英）",
        badge = "真流式逐字上屏 · 低内存",
        summary = "中英双语实时边说边出字，推理内存约 150–250 MB，响应快。",
        modelType = OfflineAsrModelType.STREAMING_PARAFORMER,
        approxDiskMb = 226,
        approxRamMb = "150–250 MB",
        files = listOf(
            OfflineVoicePackFile(
                fileName = "encoder.int8.onnx",
                sha256 = "81a70226a8934e6ed92aa1d4fc486b428b5398e2f2619ed4897b7294cab90e9a",
                expectedBytes = 165_462_184L,
                urls = listOf(
                    "https://hf-mirror.com/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/main/encoder.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/main/encoder.int8.onnx",
                ),
            ),
            OfflineVoicePackFile(
                fileName = "decoder.int8.onnx",
                sha256 = "f3cca9f77bb9d93c8fcbfb63ae617b6b1ee96818df3aa3b151c40658fe38594f",
                expectedBytes = 71_664_561L,
                urls = listOf(
                    "https://hf-mirror.com/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/main/decoder.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/main/decoder.int8.onnx",
                ),
            ),
            OfflineVoicePackFile(
                fileName = "tokens.txt",
                sha256 = "59aba8873a2ed1e122c25fee421e25f283b63290efbde85c1f01a853d83cb6e6",
                expectedBytes = 75_756L,
                urls = listOf(
                    "https://hf-mirror.com/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/main/tokens.txt",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/main/tokens.txt",
                ),
            ),
        ),
    )

    val SENSE_VOICE_SMALL = OfflineVoicePackDescriptor(
        id = PACK_SENSE_VOICE_SMALL,
        displayName = "SenseVoice-Small（多语种高精度 + 标点）",
        badge = "中英粤日韩 · 自动标点",
        summary = "配合 Silero-VAD 停顿后整句高精度识别并补标点，推理内存约 400–600 MB。",
        modelType = OfflineAsrModelType.OFFLINE_SENSE_VOICE,
        approxDiskMb = 231,
        approxRamMb = "400–600 MB",
        files = listOf(
            OfflineVoicePackFile(
                fileName = "model.int8.onnx",
                sha256 = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
                expectedBytes = 239_233_841L,
                urls = listOf(
                    "https://modelscope.cn/models/pengzhendong/sherpa-onnx-sense-voice-zh-en-ja-ko-yue/resolve/master/model.int8.onnx",
                    "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx",
                ),
            ),
            OfflineVoicePackFile(
                fileName = "tokens.txt",
                sha256 = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
                expectedBytes = 315_894L,
                urls = listOf(
                    "https://modelscope.cn/models/pengzhendong/sherpa-onnx-sense-voice-zh-en-ja-ko-yue/resolve/master/tokens.txt",
                    "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt",
                ),
            ),
            OfflineVoicePackFile(
                fileName = "silero_vad.onnx",
                sha256 = "2623a2953f6ff3d2c1e61740c6cdb7168133479b267dfef114a4a3cc5bdd788f",
                expectedBytes = 2_327_524L,
                urls = listOf(
                    "https://modelscope.cn/models/pengzhendong/silero-vad/resolve/master/silero_vad.onnx",
                    "https://gh-proxy.com/https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
                    "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
                ),
                alternateSha256s = setOf(
                    "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6",
                ),
            ),
        ),
    )

    val STREAMING_ZIPFORMER_PUNCT = OfflineVoicePackDescriptor(
        id = PACK_STREAMING_ZIPFORMER,
        displayName = "Streaming Zipformer（流式轻量 + 标点 + 原生热词）",
        badge = "低内存单遍 · 原生热词 + 标点",
        summary = "中英双语单遍流式识别，自动接入家庭字典/App 别名/自定义词表原生热词并补标点，峰值内存约 250–380 MB。",
        modelType = OfflineAsrModelType.STREAMING_ZIPFORMER_PUNCT,
        approxDiskMb = 262,
        approxRamMb = "250–380 MB",
        files = listOf(
            OfflineVoicePackFile(
                fileName = "encoder-epoch-99-avg-1.int8.onnx",
                sha256 = "8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b",
                expectedBytes = 181_895_032L,
                urls = listOf(
                    "https://hf-mirror.com/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/encoder-epoch-99-avg-1.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/encoder-epoch-99-avg-1.int8.onnx",
                ),
            ),
            OfflineVoicePackFile(
                fileName = "decoder-epoch-99-avg-1.onnx",
                sha256 = "2e3b5ec371f8899ee6acd829fd753ba45772df57a91bdf37cde3136354e7db7d",
                expectedBytes = 13_876_452L,
                urls = listOf(
                    "https://hf-mirror.com/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/decoder-epoch-99-avg-1.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/decoder-epoch-99-avg-1.onnx",
                ),
            ),
            OfflineVoicePackFile(
                fileName = "joiner-epoch-99-avg-1.int8.onnx",
                sha256 = "1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0",
                expectedBytes = 3_228_404L,
                urls = listOf(
                    "https://hf-mirror.com/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/joiner-epoch-99-avg-1.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/joiner-epoch-99-avg-1.int8.onnx",
                ),
            ),
            OfflineVoicePackFile(
                fileName = "tokens.txt",
                sha256 = "a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3",
                expectedBytes = 56_317L,
                urls = listOf(
                    "https://hf-mirror.com/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/tokens.txt",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/tokens.txt",
                ),
            ),
            OfflineVoicePackFile(
                fileName = "punct.int8.onnx",
                sha256 = "65a3fb9f5ad7bfb96bf69e0dc4481df97f6ee60513c1d94ce981ba6effd524b1",
                expectedBytes = 75_519_198L,
                urls = listOf(
                    "https://hf-mirror.com/lorneluo/sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12-int8/resolve/main/model.int8.onnx",
                    "https://huggingface.co/lorneluo/sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12-int8/resolve/main/model.int8.onnx",
                ),
            ),
        ),
    )

    val ALL: List<OfflineVoicePackDescriptor> = listOf(STREAMING_PARAFORMER, SENSE_VOICE_SMALL, STREAMING_ZIPFORMER_PUNCT)

    fun byId(packId: String?): OfflineVoicePackDescriptor? = ALL.firstOrNull { it.id == packId }
}

/** Approval-only CAM++ package. It is deliberately outside the ASR catalog and routing surface. */
object ApprovalVoicePackContract {
    const val PACK_CAMPLUS_ZH_16K: String = "campplus-zh-16k-v1"
    const val MODEL_FILE: String = "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx"
    const val MODEL_SHA256: String = "e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25"
    const val MODEL_BYTES: Long = 28_281_139L

    val CAMPLUS_DESCRIPTOR: OfflineVoicePackDescriptor = OfflineVoicePackDescriptor(
        id = PACK_CAMPLUS_ZH_16K,
        displayName = "CAM++ 中文声纹模型",
        badge = "审批专用",
        summary = "审批声纹提取模型，不参与 ASR 路由。",
        modelType = OfflineAsrModelType.OFFLINE_SENSE_VOICE,
        approxDiskMb = 27,
        approxRamMb = "按需加载",
        files = listOf(
            OfflineVoicePackFile(
                fileName = MODEL_FILE,
                sha256 = MODEL_SHA256,
                expectedBytes = MODEL_BYTES,
                urls = emptyList(),
            ),
        ),
    )
}

data class OfflineVoiceCapabilitySnapshot(
    val localeTag: String,
    val systemOnDeviceAvailable: Boolean,
    val sherpaOnnxAsr: OfflinePackAvailability = OfflinePackAvailability.NOT_INSTALLED_ZERO_MB,
    val llamaCppLocalLlm: OfflinePackAvailability = OfflinePackAvailability.NOT_INSTALLED_ZERO_MB,
    val installedBytes: Long = 0L,
    val optInDownloadSupported: Boolean = true,
) {
    val hasReadyOfflineAsr: Boolean
        get() = sherpaOnnxAsr == OfflinePackAvailability.INSTALLED_READY || systemOnDeviceAvailable
}

fun interface OfflineVoiceCapabilityProvider {
    fun probe(locale: Locale): OfflineVoiceCapabilitySnapshot
}

/**
 * Default zero-footprint provider (0 MB installed). Reports system on-device ASR availability
 * while reserving opt-in status hooks for future sherpa-onnx / llama.cpp offline packs.
 */
internal class ZeroFootprintOfflineVoiceCapabilityProvider(
    private val systemOnDeviceProbe: () -> Boolean,
) : OfflineVoiceCapabilityProvider {
    constructor(context: Context) : this(
        systemOnDeviceProbe = {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                kotlin.runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context.applicationContext) }
                    .getOrDefault(false)
        },
    )

    override fun probe(locale: Locale): OfflineVoiceCapabilitySnapshot = OfflineVoiceCapabilitySnapshot(
        localeTag = locale.toLanguageTag(),
        systemOnDeviceAvailable = runCatching(systemOnDeviceProbe).getOrDefault(false),
        sherpaOnnxAsr = OfflinePackAvailability.NOT_INSTALLED_ZERO_MB,
        llamaCppLocalLlm = OfflinePackAvailability.NOT_INSTALLED_ZERO_MB,
        installedBytes = 0L,
        optInDownloadSupported = true,
    )
}

internal enum class AsrDegradationKind {
    NONE,
    OFFLINE_PACK_MISSING_NO_NETWORK,
    OFFLINE_PACK_MISSING_ONLINE_AVAILABLE,
    ONLINE_ASR_UNREACHABLE_NO_OFFLINE_PACK,
    NETWORK_ERROR_WITH_OFFLINE_PACK,
}

internal data class AsrDegradationDecision(
    val kind: AsrDegradationKind,
    val userMessage: String,
    val compactFollowUpMessage: String,
    val canFallbackToOnlineRecognizer: Boolean = false,
)

internal object AsrDegradationPolicy {
    private val LANGUAGE_PACK_MISSING_CODES = setOf("ASR_ERR_12", "ASR_ERR_13")
    private val NETWORK_ERROR_CODES = setOf("ASR_ERR_1", "ASR_ERR_2")

    fun isDegradationError(errorCode: String): Boolean =
        errorCode in LANGUAGE_PACK_MISSING_CODES || errorCode in NETWORK_ERROR_CODES

    fun classify(
        errorCode: String,
        isNetworkAvailable: Boolean?,
        capability: OfflineVoiceCapabilitySnapshot?,
    ): AsrDegradationDecision? = when {
        errorCode in LANGUAGE_PACK_MISSING_CODES -> {
            if (isNetworkAvailable == true) {
                AsrDegradationDecision(
                    kind = AsrDegradationKind.OFFLINE_PACK_MISSING_ONLINE_AVAILABLE,
                    userMessage = "本机缺少当前语言的离线语音包（$errorCode），当前可联网使用语音，后续可按需下载离线包",
                    compactFollowUpMessage = "缺少离线语音包，可联网使用语音（$errorCode）",
                    canFallbackToOnlineRecognizer = true,
                )
            } else {
                AsrDegradationDecision(
                    kind = AsrDegradationKind.OFFLINE_PACK_MISSING_NO_NETWORK,
                    userMessage = "未检测到离线语音包且当前无网络（$errorCode），请恢复网络后重试、按需下载离线包，或改用文字输入",
                    compactFollowUpMessage = "无离线语音包且无网络，请联网或改用文字（$errorCode）",
                    canFallbackToOnlineRecognizer = false,
                )
            }
        }
        errorCode in NETWORK_ERROR_CODES -> {
            val hasSherpaReady = capability?.sherpaOnnxAsr == OfflinePackAvailability.INSTALLED_READY
            when {
                hasSherpaReady -> AsrDegradationDecision(
                    kind = AsrDegradationKind.NETWORK_ERROR_WITH_OFFLINE_PACK,
                    userMessage = "当前网络不可用（$errorCode），请检查网络或切换本机离线语音后重试",
                    compactFollowUpMessage = "网络不可用，可改用离线语音或文字（$errorCode）",
                    canFallbackToOnlineRecognizer = false,
                )
                isNetworkAvailable == true -> AsrDegradationDecision(
                    kind = AsrDegradationKind.ONLINE_ASR_UNREACHABLE_NO_OFFLINE_PACK,
                    userMessage = "当前设备已联网，但系统在线语音识别服务连接超时或不可达（$errorCode），且未安装本机离线语音包；可按需下载离线包或改用文字输入",
                    compactFollowUpMessage = "在线语音服务不可达且无离线包，请改用文字或按需下载离线包（$errorCode）",
                    canFallbackToOnlineRecognizer = false,
                )
                else -> AsrDegradationDecision(
                    kind = AsrDegradationKind.OFFLINE_PACK_MISSING_NO_NETWORK,
                    userMessage = "未检测到离线语音包且当前无网络（$errorCode），请恢复网络后重试、按需下载离线包，或改用文字输入",
                    compactFollowUpMessage = "无离线语音包且无网络，请联网或改用文字（$errorCode）",
                    canFallbackToOnlineRecognizer = false,
                )
            }
        }
        else -> null
    }
}
