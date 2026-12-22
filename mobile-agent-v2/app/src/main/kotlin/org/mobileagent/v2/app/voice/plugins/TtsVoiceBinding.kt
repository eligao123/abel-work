package org.mobileagent.v2.app.voice.plugins

import org.mobileagent.v2.app.MarsLanguageSupport
import java.text.BreakIterator
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

interface CascadeTtsBridge {
    fun speak(
        text: String,
        canSpeak: () -> Boolean,
        onDone: () -> Unit,
    )

    /** Reports whether the utterance played to completion. */
    fun speakWithCompletion(text: String, canSpeak: () -> Boolean, onFinished: (Boolean) -> Unit) =
        speak(text, canSpeak) { onFinished(true) }

    fun speakWithCompletion(text: String, locale: Locale?, canSpeak: () -> Boolean, onFinished: (Boolean) -> Unit) =
        speakWithCompletion(text, canSpeak, onFinished)

    fun stopImmediately()
    fun shutdown()
}

class TtsVoiceBinding(
    val provider: Provider = Provider.SYSTEM_LOCAL,
    voiceId: String? = null,
    speechRate: Float = 1f,
    pitch: Float = 1f,
    personaId: String? = null,
) {
    enum class Provider { SYSTEM_LOCAL, BYOK_EXTERNAL }

    val voiceId: String? = voiceId?.takeIf(::isValidId)
    val speechRate: Float = if (speechRate.isNaN()) 1f else speechRate.coerceIn(0.6f, 1.5f)
    val pitch: Float = if (pitch.isNaN()) 1f else pitch.coerceIn(0.7f, 1.3f)
    val personaId: String? = personaId?.takeIf(::isValidId)

    internal fun forPersona(id: String) = TtsVoiceBinding(provider, voiceId, speechRate, pitch, id)

    internal fun withProsody(rate: Float, tone: Float) = TtsVoiceBinding(provider, voiceId, rate, tone, personaId)

    internal fun localFallback() =
        if (provider == Provider.SYSTEM_LOCAL) this
        else TtsVoiceBinding(speechRate = speechRate, pitch = pitch, personaId = personaId)

    companion object {
        private val idPattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

        internal fun isValidId(value: String): Boolean = idPattern.matches(value)

        internal fun fromStoredValues(
            provider: String?, voiceId: String?, speechRate: Float, pitch: Float, personaId: String?,
        ) = TtsVoiceBinding(Provider.entries.firstOrNull { it.name == provider } ?: Provider.SYSTEM_LOCAL,
            voiceId, speechRate, pitch, personaId)
    }
}

data class SystemTtsVoice(val id: String, val locale: Locale, val requiresNetwork: Boolean)

data class ExternalTtsRequest(
    val text: String,
    val locale: Locale,
    val binding: TtsVoiceBinding,
    /** Report the start of actual playback, not the beginning of synthesis. */
    val onPlaybackStarted: () -> Unit = {},
)

fun interface ExternalTtsPlayback {
    /** Stop audio and cancel any pending work for this utterance. */
    fun cancel()
}

fun interface ExternalTtsProvider {
    /** Start asynchronously and return a cancellation handle, or return null if unavailable. */
    fun speak(request: ExternalTtsRequest, canSpeak: () -> Boolean, onFinished: (Boolean) -> Unit): ExternalTtsPlayback?
    fun isReady(): Boolean = true
}

internal object TtsVoiceRouting {
    const val HANDS_FREE_START_TIMEOUT_MS = 150L

    fun canTryExternal(binding: TtsVoiceBinding, immediateLocal: Boolean): Boolean =
        !immediateLocal && binding.provider == TtsVoiceBinding.Provider.BYOK_EXTERNAL && binding.voiceId != null

    data class Chunk(val start: Int, val text: String, val locale: Locale)

    fun chunks(text: String, fallback: Locale, hint: Locale?, limit: Int): List<Chunk> {
        require(limit >= 2)
        if (text.isBlank()) return emptyList()
        val sentences = BreakIterator.getSentenceInstance(Locale.ROOT).apply { setText(text) }
        var locale = hint ?: MarsLanguageSupport.detect(text, fallback)
        return buildList {
            var start = sentences.first()
            var end = sentences.next()
            while (end != BreakIterator.DONE) {
                val sentence = text.substring(start, end)
                if (sentence.isNotBlank()) {
                    locale = hint ?: MarsLanguageSupport.detect(sentence, locale)
                    while (start < end) {
                        var boundary = minOf(start + limit, end)
                        if (boundary < end && text[boundary - 1].isHighSurrogate()) boundary--
                        add(Chunk(start, text.substring(start, boundary), locale))
                        start = boundary
                    }
                }
                start = end
                end = sentences.next()
            }
        }
    }

    fun locales(target: Locale, device: Locale): List<Locale> =
        (listOf(target) + listOfNotNull(target.language.takeIf(String::isNotEmpty)?.let(Locale::forLanguageTag)) +
            listOf(device, Locale.US)).distinct()

    fun selectLocale(
        target: Locale,
        device: Locale,
        available: (Locale) -> Boolean,
        select: (Locale) -> Boolean,
    ): Locale? = locales(target, device).firstOrNull {
        runCatching { available(it) && select(it) }.getOrDefault(false)
    }

    fun systemVoices(voices: Iterable<SystemTtsVoice>, locale: Locale): List<SystemTtsVoice> = voices
        .filter { !it.requiresNetwork && TtsVoiceBinding.isValidId(it.id) && it.locale.language == locale.language &&
            (locale.script.isEmpty() || it.locale.script.isEmpty() || it.locale.script == locale.script) }
        .sortedWith(compareByDescending<SystemTtsVoice> { it.locale == locale }.thenBy { it.id })
        .distinctBy(SystemTtsVoice::id)

    fun boundSystemVoice(binding: TtsVoiceBinding, voices: Iterable<SystemTtsVoice>, locale: Locale): SystemTtsVoice? =
        binding.takeIf { it.provider == TtsVoiceBinding.Provider.SYSTEM_LOCAL }?.voiceId?.let { id ->
            systemVoices(voices, locale).firstOrNull { it.id == id }
        }
}

/** Each attempt completes once. The bridge serializes callbacks and cancellation on its audio dispatcher. */
internal class ExternalTtsAttempt(
    private val dispatch: (() -> Unit) -> Unit,
    private val onFinished: (Boolean) -> Unit,
) {
    private var playback: ExternalTtsPlayback? = null
    private var active = true
    private var completed = false

    fun start(provider: ExternalTtsProvider?, request: ExternalTtsRequest, canSpeak: () -> Boolean) {
        val binding = request.binding
        if (!canSpeak()) return resolve(false)
        if (TtsVoiceRouting.canTryExternal(binding, immediateLocal = false)) {
            val handle = runCatching {
                provider?.takeIf { it.isReady() }?.speak(request, canSpeak) { played -> dispatch { resolve(played) } }
            }.getOrNull()
            if (active) playback = handle else if (!completed) runCatching { handle?.cancel() }
        }
        if (playback == null) resolve(false)
    }

    fun timeout() = resolve(false)

    fun cancel() {
        active = false
        runCatching { playback?.cancel() }
        playback = null
    }

    private fun resolve(played: Boolean) {
        if (!active) return
        completed = played
        if (played) playback = null
        cancel()
        onFinished(played)
    }
}

/** Provider startup and teardown cannot block the Android audio dispatcher. */
internal fun ExternalTtsProvider.onWorker(start: Executor, stop: Executor): ExternalTtsProvider =
    ExternalTtsProvider { request, canSpeak, onFinished ->
        val active = AtomicBoolean(true)
        val playback = AtomicReference<ExternalTtsPlayback?>()
        val allowed = { active.get() && canSpeak() }
        try {
            start.execute {
                if (!allowed()) return@execute
                val handle = runCatching { if (isReady()) speak(request, allowed, onFinished) else null }.getOrNull()
                playback.set(handle)
                if (!allowed()) {
                    runCatching { playback.getAndSet(null)?.cancel() }
                } else if (handle == null) {
                    onFinished(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            return@ExternalTtsProvider null
        }
        ExternalTtsPlayback {
            active.set(false)
            playback.getAndSet(null)?.let { handle -> stop.execute { runCatching { handle.cancel() } } }
        }
    }
