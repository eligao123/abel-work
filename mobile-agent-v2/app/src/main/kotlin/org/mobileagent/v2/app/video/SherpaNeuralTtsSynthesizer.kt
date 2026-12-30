package org.mobileagent.v2.app.video

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/** Local offline neural TTS model families supported by [SherpaNeuralTtsSynthesizer]. */
enum class SherpaTtsModelFamily(val labelZh: String) {
    KOKORO("Kokoro 多音色"),
    VITS("VITS 端侧神经音色"),
    MATCHA("Matcha 声码器"),
}

/**
 * Pure-Kotlin description of a discovered local sherpa-onnx offline TTS model layout.
 * All paths are absolute strings so discovery has zero Android/native dependency and is JVM-testable.
 */
data class SherpaTtsModelSpec(
    val family: SherpaTtsModelFamily,
    val modelPath: String,
    val tokensPath: String,
    val voicesPath: String? = null,
    val vocoderPath: String? = null,
    val lexiconPath: String? = null,
    val dataDirPath: String? = null,
    val dictDirPath: String? = null,
    val lang: String = "",
)

/**
 * Local offline neural TTS synthesizer backed by the in-repo `sherpa-onnx-2.0.3.aar`
 * (`com.k2fsa.sherpa.onnx.OfflineTts`). Discovers Kokoro / VITS / Matcha model layouts under
 * `filesDir/models/tts` (or a caller supplied [modelRootDir]) and degrades silently (all-null
 * results) whenever the model is missing or native loading fails, so callers fall back to
 * [AndroidTtsNarrationSynthesizer]. Honors [EmergencyStopBus.isKilled] and `isCancelled`, and
 * always releases native resources in `finally`.
 */
class SherpaNeuralTtsSynthesizer(
    context: Context,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val modelRootDir: File = File(context.filesDir, "models/tts"),
    private val numThreads: Int = 2,
    private val appContext: Context = context.applicationContext,
) : NarrationSynthesizer {

    override fun synthesizeSlides(
        narrations: List<String>,
        isCancelled: () -> Boolean,
    ): List<ShortArray?> = synthesizeSlides(narrations, VideoVoiceStyle.WARM_NARRATOR, localOnly = true, isCancelled = isCancelled)

    override fun synthesizeSlides(
        narrations: List<String>,
        voiceStyle: VideoVoiceStyle,
        localOnly: Boolean,
        isCancelled: () -> Boolean,
    ): List<ShortArray?> {
        if (voiceStyle == VideoVoiceStyle.SILENT || narrations.all { it.isBlank() } ||
            isCancelled() || emergencyStopBus.isKilled()
        ) {
            return narrations.map { null }
        }
        val preferredModelId = runCatching {
            MarsControlPrefsStore.load(appContext).offlineAsr.activeTtsModelId
        }.getOrNull()
        val spec = runCatching { discoverModelSpec(modelRootDir, preferredModelId) }.getOrNull()
            ?: return narrations.map { null }
        var tts: OfflineTts? = null
        return try {
            val engine = OfflineTts(
                assetManager = null,
                config = buildOfflineTtsConfig(spec, numThreads),
            )
            tts = engine
            val speakerCount = runCatching { engine.numSpeakers() }.getOrDefault(1).coerceAtLeast(1)
            val speakerId = (voiceStyle.ordinal % speakerCount).coerceIn(0, speakerCount - 1)
            val speed = voiceStyle.localSpeechRate.coerceIn(0.6f, 1.6f)
            narrations.map { raw ->
                val text = raw.trim().take(MAX_TEXT_CHARS)
                if (text.isEmpty() || isCancelled() || emergencyStopBus.isKilled()) {
                    null
                } else {
                    runCatching { synthesizeOne(engine, text, speakerId, speed) }.getOrNull()
                }
            }
        } catch (_: Throwable) {
            narrations.map { null }
        } finally {
            runCatching { tts?.release() }
        }
    }

    private fun synthesizeOne(
        engine: OfflineTts,
        text: String,
        speakerId: Int,
        speed: Float,
    ): ShortArray? {
        if (emergencyStopBus.isKilled()) return null
        val generated = engine.generate(text, speakerId, speed) ?: return null
        val samples = generated.samples ?: return null
        if (samples.isEmpty()) return null
        val srcRate = generated.sampleRate.takeIf { it > 0 }
            ?: runCatching { engine.sampleRate() }.getOrDefault(0)
        if (srcRate <= 0) return null
        val mono = ShortArray(samples.size)
        for (i in samples.indices) {
            val raw = samples[i]
            val safe = if (raw.isFinite()) raw.coerceIn(-1f, 1f) else 0f
            mono[i] = (safe * 32_000f).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        if (mono.isEmpty()) return null
        return if (srcRate == WavPcmParser.TARGET_SAMPLE_RATE) {
            mono
        } else {
            WavPcmParser.resampleLinear(mono, srcRate, WavPcmParser.TARGET_SAMPLE_RATE)
        }
    }

    companion object {
        const val MAX_TEXT_CHARS = 600

        /**
         * Pure-Kotlin directory layout discovery (no Android/native dependency).
         * Recognizes:
         * - Matcha: `model-*.onnx` + `vocos-*.onnx` + `tokens.txt`
         * - Kokoro: `model.onnx` + `voices.bin` + `tokens.txt`
         * - VITS: any other `*.onnx` + `tokens.txt` (+ optional `lexicon.txt`)
         * Returns null for an empty / unrecognized directory. Also scans direct child directories
         * in a deterministic order so a model root such as `filesDir/models/tts/kokoro-zh` works.
         * When [preferredModelId] is a plain directory name (no path separators or `..`), that child
         * directory is probed first so the user-selected local TTS package wins over fallback order.
         */
        fun discoverModelSpec(modelDir: File, preferredModelId: String? = null): SherpaTtsModelSpec? {
            if (!modelDir.isDirectory) return null
            val preferred = preferredModelId?.trim()?.takeIf { name ->
                name.isNotEmpty() && !name.contains('/') && !name.contains('\\') && !name.contains("..")
            }
            if (preferred != null) {
                discoverInDirectory(File(modelDir, preferred))?.let { return it }
            }
            discoverInDirectory(modelDir)?.let { return it }
            val children = runCatching { modelDir.listFiles() }.getOrNull().orEmpty()
                .filter { it.isDirectory }
                .sortedWith(
                    compareByDescending<File> { looksChinese(it.name) }
                        .thenBy { it.name.lowercase(Locale.ROOT) },
                )
            for (child in children) {
                discoverInDirectory(child)?.let { return it }
            }
            return null
        }

        private fun discoverInDirectory(dir: File): SherpaTtsModelSpec? {
            if (!dir.isDirectory) return null
            val files = runCatching { dir.listFiles() }.getOrNull()
                ?.filter { it.isFile }
                ?.sortedBy { it.name.lowercase(Locale.ROOT) }
                .orEmpty()
            if (files.isEmpty()) return null

            val tokens = files.firstOrNull { it.name.equals("tokens.txt", ignoreCase = true) } ?: return null
            val lexicon = files.firstOrNull { it.name.equals("lexicon.txt", ignoreCase = true) }
            val dataDir = File(dir, "espeak-ng-data").takeIf { it.isDirectory }
            val dictDir = listOf("dict", "jieba-dict", "dict-jieba")
                .map { File(dir, it) }
                .firstOrNull { it.isDirectory }
            val lang = if (looksChinese(dir.name)) "zh" else ""

            val onnxFiles = files.filter { it.name.endsWith(".onnx", ignoreCase = true) }

            // 1. Matcha: acoustic `model-*.onnx` + vocoder `vocos-*.onnx` + tokens.txt.
            val vocoder = onnxFiles.firstOrNull { it.name.startsWith("vocos-", ignoreCase = true) }
            val acoustic = onnxFiles.firstOrNull { it.name.startsWith("model-", ignoreCase = true) }
            if (vocoder != null && acoustic != null) {
                return SherpaTtsModelSpec(
                    family = SherpaTtsModelFamily.MATCHA,
                    modelPath = acoustic.absolutePath,
                    tokensPath = tokens.absolutePath,
                    vocoderPath = vocoder.absolutePath,
                    lexiconPath = lexicon?.absolutePath,
                    dataDirPath = dataDir?.absolutePath,
                    dictDirPath = dictDir?.absolutePath,
                )
            }

            // 2. Kokoro: model.onnx + voices.bin + tokens.txt.
            val baseModel = onnxFiles.firstOrNull { it.name.equals("model.onnx", ignoreCase = true) }
            val voices = files.firstOrNull { f ->
                f.name.equals("voices.bin", ignoreCase = true) ||
                    (f.name.startsWith("voices-", ignoreCase = true) && f.name.endsWith(".bin", ignoreCase = true))
            }
            if (baseModel != null && voices != null) {
                return SherpaTtsModelSpec(
                    family = SherpaTtsModelFamily.KOKORO,
                    modelPath = baseModel.absolutePath,
                    tokensPath = tokens.absolutePath,
                    voicesPath = voices.absolutePath,
                    lexiconPath = lexicon?.absolutePath,
                    dataDirPath = dataDir?.absolutePath,
                    dictDirPath = dictDir?.absolutePath,
                    lang = lang,
                )
            }

            // 3. VITS: any remaining *.onnx (excluding vocos vocoder) + tokens.txt (+ optional lexicon.txt).
            val vitsModel = onnxFiles.firstOrNull { !it.name.startsWith("vocos-", ignoreCase = true) }
            if (vitsModel != null) {
                return SherpaTtsModelSpec(
                    family = SherpaTtsModelFamily.VITS,
                    modelPath = vitsModel.absolutePath,
                    tokensPath = tokens.absolutePath,
                    lexiconPath = lexicon?.absolutePath,
                    dataDirPath = dataDir?.absolutePath,
                    dictDirPath = dictDir?.absolutePath,
                )
            }
            return null
        }

        private fun looksChinese(name: String): Boolean {
            val lower = name.lowercase(Locale.ROOT)
            return lower.contains("zh") || lower.contains("cn") || lower.contains("chinese") || lower.contains("cmn")
        }

        private fun buildOfflineTtsConfig(spec: SherpaTtsModelSpec, numThreads: Int): OfflineTtsConfig {
            val threads = numThreads.coerceIn(1, 4)
            val modelConfig = OfflineTtsModelConfig().apply {
                this.numThreads = threads
                debug = false
                provider = "cpu"
                when (spec.family) {
                    SherpaTtsModelFamily.KOKORO -> kokoro = OfflineTtsKokoroModelConfig().apply {
                        model = spec.modelPath
                        voices = spec.voicesPath.orEmpty()
                        tokens = spec.tokensPath
                        dataDir = spec.dataDirPath.orEmpty()
                        lexicon = spec.lexiconPath.orEmpty()
                        lang = spec.lang
                        dictDir = spec.dictDirPath.orEmpty()
                        lengthScale = 1.0f
                    }
                    SherpaTtsModelFamily.VITS -> vits = OfflineTtsVitsModelConfig().apply {
                        model = spec.modelPath
                        lexicon = spec.lexiconPath.orEmpty()
                        tokens = spec.tokensPath
                        dataDir = spec.dataDirPath.orEmpty()
                        dictDir = spec.dictDirPath.orEmpty()
                        noiseScale = 0.667f
                        noiseScaleW = 0.8f
                        lengthScale = 1.0f
                    }
                    SherpaTtsModelFamily.MATCHA -> matcha = OfflineTtsMatchaModelConfig().apply {
                        acousticModel = spec.modelPath
                        vocoder = spec.vocoderPath.orEmpty()
                        lexicon = spec.lexiconPath.orEmpty()
                        tokens = spec.tokensPath
                        dataDir = spec.dataDirPath.orEmpty()
                        dictDir = spec.dictDirPath.orEmpty()
                        noiseScale = 0.667f
                        lengthScale = 1.0f
                    }
                }
            }
            return OfflineTtsConfig().apply {
                model = modelConfig
                ruleFsts = ""
                ruleFars = ""
                maxNumSentences = 1
                silenceScale = 0.2f
            }
        }
    }
}