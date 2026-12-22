package org.mobileagent.v2.app.chat

import org.mobileagent.v2.app.MarsLanguageSupport
import org.mobileagent.v2.app.voice.VoicePromptPolicy
import org.mobileagent.v2.app.voice.plugins.AsrCandidateSelector
import org.mobileagent.v2.app.voice.plugins.CascadeAsrBridge
import org.mobileagent.v2.app.voice.plugins.SherpaOnnxAsrEngine
import java.text.Normalizer
import java.util.Locale

/** Playback and recognition callbacks are serialized by the UI dispatcher. */
internal class ChatReadAloud(
    private val canSpeak: () -> Boolean,
    private val speak: (String, () -> Boolean, (Int) -> Unit, () -> Unit) -> Unit,
    private val stopSpeech: () -> Unit,
    private val onChanged: () -> Unit,
    private val asr: CascadeAsrBridge,
    private val dictationAsr: CascadeAsrBridge,
    private val canListen: (String) -> Boolean,
    private val canDictate: (String) -> Boolean,
    private val schedule: (Long, () -> Unit) -> Unit,
    private val nowMs: () -> Long,
    private val onDictated: (String, String) -> Unit,
    private val onDictationError: (String) -> Unit,
    private val summaryGenerator: SpeechSummaryGenerator? = null,
    private val summaryExecutor: (() -> Unit) -> Unit = { it() },
    private val deliverToMain: (() -> Unit) -> Unit = { it() },
    private val isEmergencyKilled: () -> Boolean = { false },
    private val localeFor: (String) -> Locale = { MarsLanguageSupport.detect(it, Locale.CHINA) },
) {
    data class Item(val sessionId: String, val messageId: String, val text: String)

    private class Playback(val item: Item, var speech: String, val directDictation: Boolean = false) {
        var speechStarted = false
        var fragment: String? = null
        var previousFragment: String? = null
        var fragmentChangedAt = 0L
        var endedAt: Long? = null
        var dictating = false
        var latestPartialTranscript: String? = null
        var statusHint: String? = null
        var round: Any? = null
    }

    @Volatile private var active: Playback? = null
    private var lastSpeechEndedAt: Long? = null
    val playing: Item? get() = active?.takeIf { it.endedAt == null }?.item
    val dictating: Boolean get() = active?.dictating == true
    val dictationStatusHint: String? get() = active?.takeIf { it.dictating }?.statusHint
    val sessionId: String? get() = active?.item?.sessionId

    fun toggle(item: Item) {
        if (item == playing) return stop()
        if (!canSpeak()) return
        val localSpeech = VoicePromptPolicy.readAloud(item.text)
        val generator = summaryGenerator
        val needsSummary = generator != null && generator.shouldSummarize(item.text)
        if (!needsSummary && localSpeech == null) return

        stop()
        if (needsSummary) {
            val activeGenerator = checkNotNull(generator)
            val playback = Playback(item, "")
            active = playback
            onChanged()
            val locale = localeFor(item.text)
            summaryExecutor {
                val summary = runCatching {
                    activeGenerator.summarize(
                        messageId = item.messageId,
                        body = item.text,
                        locale = locale,
                        isCancelled = { active !== playback || isEmergencyKilled() },
                    )
                }.getOrNull()
                deliverToMain {
                    if (active !== playback || playback.endedAt != null) return@deliverToMain
                    if (isEmergencyKilled() || !canSpeak()) return@deliverToMain stop()
                    val speech = SpeechSummaryGenerator.sanitizeSpeechSummary(summary)
                        ?: localSpeech
                        ?: VoicePromptPolicy.readAloud(item.text)
                        ?: return@deliverToMain stop()
                    startSpeech(playback, speech)
                }
            }
            return
        }
        val playback = Playback(item, checkNotNull(localSpeech))
        active = playback
        onChanged()
        startSpeech(playback, playback.speech)
    }

    private fun startSpeech(playback: Playback, speech: String) {
        if (active !== playback || playback.endedAt != null) return
        if (!canSpeak()) return stop()
        playback.speech = speech
        playback.speechStarted = true
        speak(
            speech,
            { active === playback && playback.endedAt == null && canSpeak() },
            { offset -> updateFragment(playback, offset) },
            { finishSpeech(playback) },
        )
        listen(playback)
    }

    fun toggleDictation(sessionId: String): Boolean {
        if (active?.dictating == true) {
            val current = checkNotNull(active)
            stop(commitPartial = current.item.sessionId == sessionId && canCapture(current))
            return false
        }
        if (!canDictate(sessionId)) return false
        stop(commitPartial = false)
        val playback = Playback(Item(sessionId, "", ""), "", directDictation = true).apply {
            endedAt = nowMs()
            dictating = true
        }
        active = playback
        onChanged()
        val delay = lastSpeechEndedAt?.let { (ECHO_GUARD_MS - (nowMs() - it)).coerceAtLeast(0) } ?: 0L
        val start = {
            if (active === playback) {
                if (canCapture(playback)) {
                    listen(playback)
                    schedule(DICTATION_TIMEOUT_MS) {
                        if (active === playback) stop(commitPartial = canCapture(playback))
                    }
                } else {
                    stop(commitPartial = false)
                }
            }
        }
        if (delay == 0L) start() else schedule(delay, start)
        return active === playback
    }

    fun stop() = stop(commitPartial = false)

    private fun stop(commitPartial: Boolean) {
        val playback = active ?: return
        active = null
        val partialToCommit = playback.latestPartialTranscript?.takeIf { commitPartial && playback.dictating && it.isNotBlank() }
        val wasNotifying = playback.endedAt == null || playback.dictating
        if (playback.endedAt == null && playback.speechStarted) {
            stopSpeech()
            lastSpeechEndedAt = nowMs()
        }
        if (playback.round != null) recognizer(playback).stopListening()
        if (wasNotifying) onChanged()
        if (partialToCommit != null) onDictated(playback.item.sessionId, partialToCommit)
    }

    private fun finishSpeech(playback: Playback) {
        if (active !== playback || playback.endedAt != null) return
        playback.endedAt = nowMs()
        lastSpeechEndedAt = playback.endedAt
        onChanged()
        schedule(ECHO_GUARD_MS) {
            if (active === playback && !playback.dictating) stop()
        }
    }

    private fun updateFragment(playback: Playback, offset: Int) {
        if (active !== playback || playback.endedAt != null || offset !in playback.speech.indices) return
        val start = playback.speech.lastIndexOfAny(SENTENCE_END, offset - 1) + 1
        val end = playback.speech.indexOfAny(SENTENCE_END, offset).takeIf { it >= 0 } ?: playback.speech.length
        val fragment = compact(playback.speech.substring(start, end))
        if (fragment.isEmpty() || fragment == playback.fragment) return
        playback.previousFragment = playback.fragment
        playback.fragment = fragment
        playback.fragmentChangedAt = nowMs()
    }

    private fun listen(playback: Playback) {
        if (!canCapture(playback)) return
        val round = Any().also { playback.round = it }
        val allowed = { playback.round === round && canCapture(playback) }
        val started = recognizer(playback).startListeningWithResult(
            canListen = allowed,
            onPartial = { text ->
                if (!allowed()) return@startListeningWithResult
                if (!playback.dictating) {
                    tryBargeIn(playback, text)
                } else {
                    val clean = text.trim()
                    if (clean.isNotBlank() && AsrCandidateSelector.hasSpeech(clean) &&
                        !isStatusHint(clean) && !isEcho(playback, clean)
                    ) {
                        playback.latestPartialTranscript = clean
                        if (playback.statusHint != null) {
                            playback.statusHint = null
                            onChanged()
                        }
                    }
                }
            },
            onFinal = { recognition ->
                val text = recognition.text
                if (allowed()) {
                    if (playback.dictating && !isEcho(playback, text)) {
                        val finalText = text.trim()
                        stop(commitPartial = false)
                        if (finalText.isNotBlank() && !isStatusHint(finalText)) onDictated(playback.item.sessionId, finalText)
                    } else if (playback.dictating || !tryBargeIn(playback, text)) {
                        retryRecognition(playback)
                    }
                }
            },
            onError = { error ->
                if (allowed()) {
                    if (playback.directDictation) {
                        stop(commitPartial = false)
                        onDictationError(error)
                    } else if (playback.dictating) {
                        stop(commitPartial = true)
                    } else {
                        playback.round = null
                        if (error in IDLE_ASR_ERRORS) retryRecognition(playback)
                    }
                }
            },
            onStatusHint = { hint ->
                if (allowed() && playback.dictating) {
                    val clean = hint.trim().takeIf { it.isNotEmpty() }
                    if (playback.statusHint != clean) {
                        playback.statusHint = clean
                        onChanged()
                    }
                }
            },
        )
        if (!started && playback.round === round) {
            playback.round = null
            if (playback.dictating) stop(commitPartial = false)
        }
    }

    private fun canCapture(playback: Playback): Boolean {
        val endedAt = playback.endedAt
        val allowed = if (playback.directDictation) canDictate else canListen
        return active === playback && allowed(playback.item.sessionId) &&
            (playback.dictating || endedAt == null || nowMs() - endedAt < ECHO_GUARD_MS)
    }

    private fun recognizer(playback: Playback) = if (playback.directDictation) dictationAsr else asr

    private fun retryRecognition(playback: Playback) {
        playback.round = null
        schedule(RECOGNITION_RETRY_MS) { listen(playback) }
    }

    private fun tryBargeIn(playback: Playback, text: String): Boolean {
        if (!KEYWORD.containsMatchIn(normalize(text)) || isEcho(playback, text)) return false
        val wasPlaying = playback.endedAt == null
        if (wasPlaying) playback.endedAt = nowMs()
        playback.dictating = true
        playback.round = null
        if (wasPlaying) {
            stopSpeech()
            lastSpeechEndedAt = nowMs()
        }
        asr.stopListening()
        onChanged()
        listen(playback)
        schedule(DICTATION_TIMEOUT_MS) {
            if (active === playback) stop(commitPartial = true)
        }
        return true
    }

    private fun isStatusHint(text: String): Boolean =
        text == SherpaOnnxAsrEngine.LOCAL_RECOGNIZING_STATUS_HINT

    private fun isEcho(playback: Playback, text: String): Boolean {
        val now = nowMs()
        if (playback.endedAt?.let { now - it >= ECHO_GUARD_MS } == true) return false
        val recognized = compact(text)
        if (recognized.isEmpty()) return false
        val fragment = playback.fragment ?: compact(playback.speech)
        val previous = playback.previousFragment?.takeIf { now - playback.fragmentChangedAt < ECHO_GUARD_MS }
        return overlaps(recognized, fragment) || (previous != null && overlaps(recognized, previous))
    }

    private fun overlaps(recognized: String, spoken: String): Boolean {
        if (recognized in spoken) return true
        if (recognized.length < 6) return false
        val bigrams = recognized.windowed(2).toSet()
        return bigrams.count { it in spoken } * 4 >= bigrams.size * 3
    }

    companion object {
        private const val ECHO_GUARD_MS = 400L
        private const val RECOGNITION_RETRY_MS = 200L
        private const val DICTATION_TIMEOUT_MS = 10_000L
        private val SENTENCE_END = charArrayOf('。', '！', '？', '.', '!', '?')
        private val KEYWORD = Regex("(?<![a-z0-9])(?:abel|mars)(?![a-z0-9])|停一下|别念了|停止")
        private val IDLE_ASR_ERRORS = setOf("ASR_ERR_6", "ASR_ERR_7")

        private fun normalize(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

        private fun compact(text: String) = normalize(text).filter(Char::isLetterOrDigit)

        fun itemFor(message: ChatMessage): Item? {
            val readable = when (message.kind) {
                ChatMessageKind.TEXT, ChatMessageKind.VOICE_TRANSCRIPT -> message.role == ChatRole.ASSISTANT
                ChatMessageKind.VOICE_CALL_SUMMARY -> true
                else -> false
            }
            if (!readable || message.isStreaming) return null
            val body = ChatCopySanitizer.plainText(message.content).takeIf(String::isNotBlank) ?: return null
            if (VoicePromptPolicy.readAloud(body) == null) return null
            return Item(message.sessionId, message.messageId, body)
        }
    }
}
