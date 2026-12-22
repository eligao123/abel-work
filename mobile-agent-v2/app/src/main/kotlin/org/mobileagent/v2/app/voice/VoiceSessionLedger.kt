package org.mobileagent.v2.app.voice

import org.mobileagent.v2.app.PromptBudgetPolicy
import org.mobileagent.v2.app.chat.SoulDocumentStore

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.mobileagent.v2.app.voice.plugins.isDashScopeEndpoint
import org.mobileagent.v2.spi.voice.VoiceEngineEndpointConfig
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import java.io.FileNotFoundException
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Per-engine daily voice usage & failover metrics snapshot. */
data class VoiceEngineUsageRecord(
    val engineKind: VoiceEngineKind,
    val durationSeconds: Long = 0L,
    val estimatedInputAudioTokens: Long = 0L,
    val estimatedOutputAudioTokens: Long = 0L,
    val reportedPromptTokens: Long = 0L,
    val reportedCompletionTokens: Long = 0L,
    val failoverCount: Int = 0,
)

/** One chronological transcript entry recorded during real-time voice sessions. */
data class VoiceTranscriptRecord(
    val timestampMs: Long,
    val engineKind: VoiceEngineKind,
    val isUser: Boolean,
    val text: String,
)

/** Immutable summary snapshot exported by [VoiceSessionLedger]. */
data class VoiceLedgerSummary(
    val perEngineUsage: Map<VoiceEngineKind, VoiceEngineUsageRecord>,
    val totalFailoverSwitches: Int,
    val recentTranscripts: List<VoiceTranscriptRecord>,
)

/**
 * Thread-safe pure-Kotlin voice usage & transcript ledger tracking per-engine call duration,
 * estimated PCM audio input/output tokens, failover transitions, and bounded transcript history.
 */
class VoiceSessionLedger(
    private val maxTranscriptEntries: Int = DEFAULT_MAX_TRANSCRIPTS,
) {
    private val lock = Any()
    private val usageByEngine = linkedMapOf<VoiceEngineKind, VoiceEngineUsageRecord>().apply {
        VoiceEngineKind.entries.forEach { put(it, VoiceEngineUsageRecord(it)) }
    }
    private val transcripts = ArrayDeque<VoiceTranscriptRecord>()
    private var totalFailovers: Int = 0

    fun recordDurationSeconds(engineKind: VoiceEngineKind, deltaSeconds: Long) {
        if (deltaSeconds <= 0L) return
        synchronized(lock) {
            val cur = usageByEngine.getValue(engineKind)
            usageByEngine[engineKind] = cur.copy(durationSeconds = cur.durationSeconds + deltaSeconds)
        }
    }

    /** Estimates audio tokens from raw PCM-16 byte counts (~32 tokens/sec audio heuristic). */
    fun recordUplinkAudioBytes(engineKind: VoiceEngineKind, pcmBytes: Int, sampleRateHz: Int = 16_000) {
        if (pcmBytes <= 0 || sampleRateHz <= 0) return
        val estTokens = estimateAudioTokens(pcmBytes, sampleRateHz)
        if (estTokens <= 0L) return
        synchronized(lock) {
            val cur = usageByEngine.getValue(engineKind)
            usageByEngine[engineKind] = cur.copy(
                estimatedInputAudioTokens = cur.estimatedInputAudioTokens + estTokens,
            )
        }
    }

    fun recordDownlinkAudioBytes(engineKind: VoiceEngineKind, pcmBytes: Int, sampleRateHz: Int = 24_000) {
        if (pcmBytes <= 0 || sampleRateHz <= 0) return
        val estTokens = estimateAudioTokens(pcmBytes, sampleRateHz)
        if (estTokens <= 0L) return
        synchronized(lock) {
            val cur = usageByEngine.getValue(engineKind)
            usageByEngine[engineKind] = cur.copy(
                estimatedOutputAudioTokens = cur.estimatedOutputAudioTokens + estTokens,
            )
        }
    }

    fun recordReportedTokens(engineKind: VoiceEngineKind, promptTokens: Long, completionTokens: Long) {
        if (promptTokens <= 0L && completionTokens <= 0L) return
        synchronized(lock) {
            val cur = usageByEngine.getValue(engineKind)
            usageByEngine[engineKind] = cur.copy(
                reportedPromptTokens = cur.reportedPromptTokens + promptTokens.coerceAtLeast(0L),
                reportedCompletionTokens = cur.reportedCompletionTokens + completionTokens.coerceAtLeast(0L),
            )
        }
    }

    fun recordFailoverSwitch(fromEngine: VoiceEngineKind?, toEngine: VoiceEngineKind) {
        synchronized(lock) {
            totalFailovers += 1
            val target = fromEngine ?: toEngine
            val cur = usageByEngine.getValue(target)
            usageByEngine[target] = cur.copy(failoverCount = cur.failoverCount + 1)
        }
    }

    fun recordTranscript(
        engineKind: VoiceEngineKind,
        isUser: Boolean,
        text: String,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        synchronized(lock) {
            if (transcripts.size >= maxTranscriptEntries) {
                transcripts.removeFirst()
            }
            transcripts.addLast(VoiceTranscriptRecord(timestampMs, engineKind, isUser, clean.take(400)))
        }
    }

    fun snapshot(): VoiceLedgerSummary = synchronized(lock) {
        VoiceLedgerSummary(
            perEngineUsage = usageByEngine.toMap(),
            totalFailoverSwitches = totalFailovers,
            recentTranscripts = transcripts.toList(),
        )
    }

    fun formatCompactUsageReport(): String {
        val snap = snapshot()
        return buildString {
            append("当日实时语音统计（降级切换 ").append(snap.totalFailoverSwitches).append(" 次）：\n")
            for (kind in VoiceEngineKind.entries) {
                val rec = snap.perEngineUsage[kind] ?: continue
                append("• ").append(displayNameForEngine(kind))
                    .append("：").append(rec.durationSeconds).append(" 秒")
                    .append(" · 估算入/出 ").append(rec.estimatedInputAudioTokens)
                    .append('/').append(rec.estimatedOutputAudioTokens).append(" tok")
                if (rec.reportedPromptTokens > 0L || rec.reportedCompletionTokens > 0L) {
                    append("（实报 ").append(rec.reportedPromptTokens)
                        .append('/').append(rec.reportedCompletionTokens).append("）")
                }
                append('\n')
            }
        }.trimEnd()
    }

    companion object {
        private const val DEFAULT_MAX_TRANSCRIPTS = 80
        private const val ESTIMATED_AUDIO_TOKENS_PER_SECOND = 32.0

        fun estimateAudioTokens(pcm16Bytes: Int, sampleRateHz: Int): Long {
            if (pcm16Bytes <= 0 || sampleRateHz <= 0) return 0L
            val seconds = pcm16Bytes.toDouble() / (sampleRateHz * 2.0)
            return kotlin.math.ceil(seconds * ESTIMATED_AUDIO_TOKENS_PER_SECOND).toLong().coerceAtLeast(1L)
        }

        fun maskApiKey(rawKey: String?): String {
            val clean = rawKey?.trim().orEmpty()
            if (clean.isEmpty()) return "未配置"
            if (clean.length <= 6) return "••••••（已加密保存）"
            return "${clean.take(3)}••••${clean.takeLast(2)}（已加密保存）"
        }

        fun displayNameForEngine(kind: VoiceEngineKind): String = when (kind) {
            VoiceEngineKind.OPENAI_REALTIME_COMPAT -> "OpenAI/百炼 Realtime"
            VoiceEngineKind.GEMINI_LIVE -> "Gemini Live"
            VoiceEngineKind.CASCADE_FALLBACK -> "级联 0 元兜底"
        }
    }
}

/** User-configurable 3-engine voice settings (redacts API keys in [toString]). */
data class VoiceUserSettings(
    val priorityOrder: List<VoiceEngineKind> = DEFAULT_PRIORITY_ORDER,
    val openAiPresetId: String = PRESET_DASHSCOPE_QWEN_OMNI,
    val openAiWsUrl: String = DASHSCOPE_QWEN_OMNI_URL,
    val openAiModel: String = DASHSCOPE_QWEN_OMNI_MODEL,
    val openAiApiKey: String = "",
    val geminiWsUrl: String = GEMINI_LIVE_DEFAULT_URL,
    val geminiModel: String = GEMINI_LIVE_DEFAULT_MODEL,
    val geminiApiKey: String = "",
    val silenceTimeoutSeconds: Int = DEFAULT_SILENCE_TIMEOUT_SECONDS,
) {
    fun endpointConfigFor(engineKind: VoiceEngineKind): VoiceEngineEndpointConfig = when (engineKind) {
        VoiceEngineKind.OPENAI_REALTIME_COMPAT -> {
            val wsUrl = openAiWsUrl.ifBlank { DASHSCOPE_QWEN_OMNI_URL }
            val dashScope = isDashScopeEndpoint(openAiPresetId, wsUrl)
            val extraHeaders = if (openAiPresetId == PRESET_OPENAI_REALTIME && !dashScope) {
                mapOf("OpenAI-Beta" to "realtime=v1")
            } else {
                emptyMap()
            }
            VoiceEngineEndpointConfig(
                engineKind = VoiceEngineKind.OPENAI_REALTIME_COMPAT,
                presetId = openAiPresetId,
                wsUrl = wsUrl,
                model = openAiModel.ifBlank { DASHSCOPE_QWEN_OMNI_MODEL },
                apiKey = openAiApiKey,
                voiceName = if (dashScope) "" else "alloy",
                systemInstruction = DEFAULT_VOICE_SYSTEM_INSTRUCTION,
                extraHeaders = extraHeaders,
                tools = VoiceToolBridge.toolSpecs(),
            )
        }
        VoiceEngineKind.GEMINI_LIVE -> VoiceEngineEndpointConfig(
            engineKind = VoiceEngineKind.GEMINI_LIVE,
            presetId = PRESET_GEMINI_LIVE,
            wsUrl = geminiWsUrl.ifBlank { GEMINI_LIVE_DEFAULT_URL },
            model = geminiModel.ifBlank { GEMINI_LIVE_DEFAULT_MODEL },
            apiKey = geminiApiKey,
            voiceName = "Aoede",
            systemInstruction = DEFAULT_VOICE_SYSTEM_INSTRUCTION,
            tools = VoiceToolBridge.toolSpecs(),
        )
        VoiceEngineKind.CASCADE_FALLBACK -> VoiceEngineEndpointConfig(
            engineKind = VoiceEngineKind.CASCADE_FALLBACK,
            presetId = PRESET_CASCADE_FREE,
            wsUrl = "",
            model = "android-asr-tts-local",
            apiKey = "",
            systemInstruction = DEFAULT_VOICE_SYSTEM_INSTRUCTION,
            tools = VoiceToolBridge.toolSpecs(),
        )
    }

    override fun toString(): String =
        "VoiceUserSettings(priority=$priorityOrder, openAiPreset=$openAiPresetId, " +
            "openAiKeyPresent=${openAiApiKey.isNotBlank()}, geminiKeyPresent=${geminiApiKey.isNotBlank()}, " +
            "silenceTimeoutSeconds=$silenceTimeoutSeconds)"

    companion object {
        const val PRESET_DASHSCOPE_QWEN_OMNI: String = "dashscope_qwen_omni"
        const val PRESET_OPENAI_REALTIME: String = "openai_realtime"
        internal const val PRESET_OPENAI_REALTIME_GA: String = "openai_realtime_ga"
        const val PRESET_GEMINI_LIVE: String = "gemini_live"
        const val PRESET_CASCADE_FREE: String = "cascade_fallback"

        const val DASHSCOPE_QWEN_OMNI_URL: String = "wss://dashscope.aliyuncs.com/api-ws/v1/realtime"
        const val DASHSCOPE_QWEN_OMNI_MODEL: String = "qwen-omni-turbo-realtime"
        const val OPENAI_REALTIME_URL: String = "wss://api.openai.com/v1/realtime"
        const val OPENAI_REALTIME_MODEL: String = "gpt-4o-realtime-preview"
        const val GEMINI_LIVE_DEFAULT_URL: String =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val GEMINI_LIVE_DEFAULT_MODEL: String = "models/gemini-2.0-flash-live-001"
        const val DEFAULT_SILENCE_TIMEOUT_SECONDS: Int = 60

        val DEFAULT_VOICE_SYSTEM_INSTRUCTION: String =
            SoulDocumentStore.IMMUTABLE_CORE + "\n" + PromptBudgetPolicy.DATA_BOUNDARY +
                "\n若工具返回 REQUIRE_L2_APPROVAL 或 DENIED，切勿重试绕过，提醒用户在屏幕上人工确认。\n" +
                PromptBudgetPolicy.AUTO_MIRROR + "\n你是 Abel 手机助手。用自然短句。控机或查设备状态用已声明工具。" +
                "有比价工具时可查价，不猜实时价格。\n" + VoicePromptPolicy.REALTIME_INSTRUCTION

        val DEFAULT_PRIORITY_ORDER: List<VoiceEngineKind> = listOf(
            VoiceEngineKind.OPENAI_REALTIME_COMPAT,
            VoiceEngineKind.GEMINI_LIVE,
            VoiceEngineKind.CASCADE_FALLBACK,
        )
    }
}

/** Pure-JVM injectable storage abstraction for encrypted local voice configuration. */
interface VoiceConfigStorage {
    fun load(): VoiceUserSettings
    fun save(settings: VoiceUserSettings)
    fun clearApiKeys()
}

/** Pure-JVM in-memory config store for deterministic unit testing. */
class InMemoryVoiceConfigStorage(
    initial: VoiceUserSettings = VoiceUserSettings(),
) : VoiceConfigStorage {
    private val lock = Any()
    private var current: VoiceUserSettings = initial

    override fun load(): VoiceUserSettings = synchronized(lock) { current }

    override fun save(settings: VoiceUserSettings) = synchronized(lock) {
        current = settings
    }

    override fun clearApiKeys() = synchronized(lock) {
        current = current.copy(openAiApiKey = "", geminiApiKey = "")
    }
}

/** Android Keystore AES-256-GCM encrypted local private storage for real-time voice settings & keys. */
class AndroidEncryptedVoiceConfigStore(
    context: Context,
    fileName: String = VOICE_CONFIG_FILE,
) : VoiceConfigStorage {
    private val atomicFile = AtomicFile(context.applicationContext.getFileStreamPath(fileName))
    private val lock = Any()

    override fun load(): VoiceUserSettings = synchronized(lock) {
        val raw = try {
            atomicFile.readFully()
        } catch (_: FileNotFoundException) {
            return VoiceUserSettings()
        } catch (_: Exception) {
            return VoiceUserSettings()
        }
        runCatching { decodeSettings(decrypt(Base64.getDecoder().decode(raw))) }
            .getOrDefault(VoiceUserSettings())
    }

    override fun save(settings: VoiceUserSettings) = synchronized(lock) {
        val normalized = settings.copy(
            silenceTimeoutSeconds = settings.silenceTimeoutSeconds.coerceIn(10, 600),
            priorityOrder = settings.priorityOrder.distinct().ifEmpty { VoiceUserSettings.DEFAULT_PRIORITY_ORDER },
        )
        val encoded = encodeSettings(normalized).toByteArray(StandardCharsets.UTF_8)
        val encrypted = Base64.getEncoder().encode(encrypt(encoded))
        val out = atomicFile.startWrite()
        try {
            out.write(encrypted)
            atomicFile.finishWrite(out)
        } catch (err: Throwable) {
            atomicFile.failWrite(out)
            throw err
        }
    }

    override fun clearApiKeys() {
        val cur = load()
        save(cur.copy(openAiApiKey = "", geminiApiKey = ""))
    }

    private fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey(create = true))
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        return byteArrayOf(iv.size.toByte()) + iv + ciphertext
    }

    private fun decrypt(encoded: ByteArray): String {
        require(encoded.isNotEmpty())
        val ivSize = encoded[0].toInt() and 0xFF
        require(ivSize in 12..16 && encoded.size > ivSize)
        val iv = encoded.copyOfRange(1, ivSize + 1)
        val ciphertext = encoded.copyOfRange(ivSize + 1, encoded.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(create = false), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ciphertext).toString(StandardCharsets.UTF_8)
    }

    private fun secretKey(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        ks.getKey(KEY_ALIAS, null)?.let { return it as SecretKey }
        check(create) { "voice encrypted config key unavailable" }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return gen.generateKey()
    }

    companion object {
        private const val VOICE_CONFIG_FILE = "v2-voice-config.enc"
        private const val KEY_ALIAS = "org.mobileagent.v2.app.voice-config.aes"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128

        private fun b64(s: String): String = Base64.getEncoder().encodeToString(s.toByteArray(StandardCharsets.UTF_8))
        private fun unb64(s: String): String = Base64.getDecoder().decode(s).toString(StandardCharsets.UTF_8)

        internal fun encodeSettings(s: VoiceUserSettings): String = listOf(
            "priority=${s.priorityOrder.joinToString(",") { it.name }}",
            "openAiPresetId=${b64(s.openAiPresetId)}",
            "openAiWsUrl=${b64(s.openAiWsUrl)}",
            "openAiModel=${b64(s.openAiModel)}",
            "openAiApiKey=${b64(s.openAiApiKey)}",
            "geminiWsUrl=${b64(s.geminiWsUrl)}",
            "geminiModel=${b64(s.geminiModel)}",
            "geminiApiKey=${b64(s.geminiApiKey)}",
            "silenceTimeoutSeconds=${s.silenceTimeoutSeconds}",
        ).joinToString("\n")

        internal fun decodeSettings(raw: String): VoiceUserSettings {
            val map = raw.lineSequence()
                .filter { '=' in it }
                .associate {
                    val idx = it.indexOf('=')
                    it.substring(0, idx) to it.substring(idx + 1)
                }
            val parsedOrder = map["priority"]
                ?.split(',')
                ?.mapNotNull { name -> runCatching { VoiceEngineKind.valueOf(name.trim()) }.getOrNull() }
                ?.distinct()
                ?.takeIf { it.isNotEmpty() }
                ?: VoiceUserSettings.DEFAULT_PRIORITY_ORDER
            return VoiceUserSettings(
                priorityOrder = parsedOrder,
                openAiPresetId = map["openAiPresetId"]?.let(::unb64) ?: VoiceUserSettings.PRESET_DASHSCOPE_QWEN_OMNI,
                openAiWsUrl = map["openAiWsUrl"]?.let(::unb64) ?: VoiceUserSettings.DASHSCOPE_QWEN_OMNI_URL,
                openAiModel = map["openAiModel"]?.let(::unb64) ?: VoiceUserSettings.DASHSCOPE_QWEN_OMNI_MODEL,
                openAiApiKey = map["openAiApiKey"]?.let(::unb64).orEmpty(),
                geminiWsUrl = map["geminiWsUrl"]?.let(::unb64) ?: VoiceUserSettings.GEMINI_LIVE_DEFAULT_URL,
                geminiModel = map["geminiModel"]?.let(::unb64) ?: VoiceUserSettings.GEMINI_LIVE_DEFAULT_MODEL,
                geminiApiKey = map["geminiApiKey"]?.let(::unb64).orEmpty(),
                silenceTimeoutSeconds = map["silenceTimeoutSeconds"]?.toIntOrNull()?.coerceIn(10, 600)
                    ?: VoiceUserSettings.DEFAULT_SILENCE_TIMEOUT_SECONDS,
            )
        }
    }
}
