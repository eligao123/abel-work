package org.mobileagent.v2.app.voice.plugins

import android.content.Context
import android.content.Intent
import android.icu.text.Transliterator
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import org.mobileagent.v2.app.LanguageMode
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.MarsLanguageSupport
import org.mobileagent.v2.app.ui.composer.VoiceAudioRmsMath
import org.mobileagent.v2.app.ui.composer.VoiceLevelThrottler
import org.mobileagent.v2.app.ui.input.OfflineAsrRoutingMode
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean

class AndroidSpeechRecognizerAsrBridge(
    context: Context,
    private val preferOnDevice: Boolean = false,
    private val locale: () -> Locale = Locale::getDefault,
    private val onRecognized: (String) -> Unit = {},
    private val knownAppAliases: () -> Set<String> = { emptySet() },
    private val elderCare: () -> Boolean = { false },
    private val dialectRanking: Boolean = false,
    private val familyTerms: List<String> = emptyList(),
    private val networkAvailableProbe: () -> Boolean? = { probeAndroidNetworkAvailable(context.applicationContext) },
    private val offlineCapabilityProvider: OfflineVoiceCapabilityProvider = ZeroFootprintOfflineVoiceCapabilityProvider(context),
    private val localOfflineEngine: LocalOfflineAsrEngine? = null,
    private val routingMode: () -> OfflineAsrRoutingMode = { OfflineAsrRoutingMode.AUTO_FALLBACK },
    private val customCorrectionsProvider: () -> String = { "" },
    private val sherpaOnly: Boolean = false,
    private val onAudioLevel: (Float) -> Unit = {},
) : CascadeAsrBridge {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var pendingStart: Runnable? = null
    private var ownsLocalRecognition = false
    private val levelThrottler = VoiceLevelThrottler(VoiceAudioRmsMath.THROTTLE_MS)
    private val toPinyin: (String) -> String by lazy {
        val hanLatin = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { Transliterator.getInstance("Han-Latin") }.getOrNull()
        } else null
        if (hanLatin != null) hanLatin::transliterate else {
            val fallback = appContext.assets.open("voice/han-pinyin.txt").bufferedReader().use(HanPinyin::load)
            fallback::transliterate
        }
    }
    private val dialectReranker by lazy {
        DialectCandidateReranker(familyTerms, toPinyin)
    }

    private fun applyPhoneticCorrection(result: CascadeRecognition, care: Boolean): CascadeRecognition {
        if (result.text.isBlank()) return result
        val explicitTerms = buildList {
            if (care && dialectRanking) addAll(familyTerms)
            val customRaw = runCatching(customCorrectionsProvider).getOrDefault("")
            if (customRaw.isNotBlank()) {
                addAll(AsrTextPostProcessor.extractTargetTerms(AsrTextPostProcessor.parseCorrectionRules(customRaw)))
            }
        }
        val appAndCommonTerms = runCatching(knownAppAliases).getOrDefault(emptySet()).toList() +
            AsrTextPostProcessor.COMMON_COMMAND_TERMS
        val phonetic = AsrTextPostProcessor.applyPhoneticTerms(
            text = result.text,
            explicitTerms = explicitTerms,
            appAndCommonTerms = appAndCommonTerms,
        ) { chunk ->
            DialectCandidateReranker.normalizeFuzzySyllables(chunk, toPinyin)
        }
        return if (phonetic.corrected) {
            result.copy(text = phonetic.text, requiresConfirmation = result.requiresConfirmation || care)
        } else {
            result
        }
    }

    override fun startListening(
        canListen: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ): Boolean = startListeningWithConfidence(canListen, onPartial, { text, _ -> onFinal(text) }, onError)

    override fun startListeningWithConfidence(
        canListen: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (String, Float?) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
    ): Boolean = startListeningWithResult(
        canListen, onPartial, { onFinal(it.text, it.confidence) }, onError, onSpeechStarted,
    )

    override fun startListeningWithResult(
        canListen: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
    ): Boolean = startListeningWithResult(canListen, onPartial, onFinal, onError, onSpeechStarted) {}

    override fun startListeningWithResult(
        canListen: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
        onStatusHint: (String) -> Unit,
    ): Boolean {
        fun startLocalSherpa(reason: String, care: Boolean): Boolean {
            val engine = localOfflineEngine ?: return false
            if (!engine.isReady() || !canListen()) return false
            releaseRecognizer()
            MarsDiagLog.asrLocalTakeover(
                reason = reason,
                packId = engine.activePackId() ?: "unknown",
                routingMode = routingMode().name,
            )
            val started = engine.startListening(
                canListen = canListen,
                elderCare = care,
                onPartial = onPartial,
                onFinal = { rawResult ->
                    val result = applyPhoneticCorrection(rawResult, care)
                    if (canListen()) {
                        if (result.text.isNotEmpty() && !result.requiresConfirmation) onRecognized(result.text)
                        onFinal(result)
                    }
                },
                onError = onError,
                onSpeechStarted = onSpeechStarted,
                onStatusHint = onStatusHint,
                onAudioLevel = onAudioLevel,
            )
            ownsLocalRecognition = started
            return started
        }

        fun startRecognizer(useOnDevice: Boolean, allowOnlineFallback: Boolean, allowLocalRouting: Boolean = true) {
            if (!canListen()) return
            val care = elderCare()
            val rerank = care && dialectRanking
            releaseRecognizer()
            val onDevice = useOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
            val systemAvailable = onDevice || SpeechRecognizer.isRecognitionAvailable(appContext)
            if (allowLocalRouting) {
                val mode = routingMode()
                val choice = AsrEngineRoutingPolicy.chooseInitialEngine(
                    routingMode = mode,
                    localReady = localOfflineEngine?.isReady() == true,
                    networkAvailable = isNetworkAvailable(),
                    systemRecognitionAvailable = systemAvailable,
                )
                if (choice == AsrEngineRoutingPolicy.InitialChoice.LOCAL_SHERPA) {
                    val reason = when {
                        mode == OfflineAsrRoutingMode.LOCAL_FIRST -> "LOCAL_FIRST"
                        !systemAvailable -> "SYSTEM_UNAVAILABLE"
                        else -> "OFFLINE_AUTO_FALLBACK"
                    }
                    if (startLocalSherpa(reason, care)) return
                }
            }
            if (!systemAvailable) {
                if (canListen()) onError("ASR_SERVICE_UNAVAILABLE")
                return
            }
            runCatching {
                val sr = if (onDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(appContext)
                }
                recognizer = sr
                var lastPartial: String? = null
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() {
                        if (recognizer === sr && canListen()) onSpeechStarted()
                    }
                    override fun onRmsChanged(rmsdB: Float) {
                        if (recognizer !== sr || !canListen()) return
                        val level = VoiceAudioRmsMath.speechRecognizerRmsDbToLevel(rmsdB)
                        levelThrottler.tryEmit(level, System.currentTimeMillis(), isTerminal = level == 0f)?.let(onAudioLevel)
                    }
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit

                    override fun onError(error: Int) = finish(cancelBeforeDestroy = true) {
                        val rescued = if (
                            error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                        ) {
                            lastPartial?.trim()?.takeIf(AsrCandidateSelector::hasSpeech)
                        } else null
                        if (rescued != null) {
                            val result = CascadeRecognition(
                                text = rescued,
                                confidence = null,
                                requiresConfirmation = care,
                            )
                            MarsDiagLog.asrCallback(
                                event = "ERROR_RESCUED",
                                candidateCount = 0,
                                resultLen = result.text.length,
                                partialLen = rescued.length,
                                usedFallback = true,
                                errorCode = error,
                            )
                            if (canListen()) {
                                if (!result.requiresConfirmation) onRecognized(result.text)
                                onFinal(result)
                            }
                            return@finish
                        }
                        MarsDiagLog.asrCallback(
                            event = "ERROR",
                            candidateCount = 0,
                            resultLen = 0,
                            partialLen = lastPartial?.length ?: 0,
                            usedFallback = false,
                            errorCode = error,
                        )
                        if (AsrEngineRoutingPolicy.shouldFallbackToLocalOnSystemError(
                                errorCode = error,
                                localReady = localOfflineEngine?.isReady() == true,
                                alreadyUsingLocal = false,
                            ) && startLocalSherpa(reason = "FALLBACK_ERR_$error", care = care)
                        ) {
                            return@finish
                        }
                        val isMissingOfflinePack = error == 12 || error == 13
                        if (onDevice && allowOnlineFallback && isMissingOfflinePack &&
                            isNetworkAvailable() == true && SpeechRecognizer.isRecognitionAvailable(appContext)
                        ) {
                            MarsDiagLog.asrDegraded(
                                errorCode = "ASR_ERR_$error",
                                firstNotice = true,
                                kind = AsrDegradationKind.OFFLINE_PACK_MISSING_ONLINE_AVAILABLE.name,
                                networkAvailable = true,
                                fallbackOnline = true,
                            )
                            startRecognizer(useOnDevice = false, allowOnlineFallback = false, allowLocalRouting = false)
                        } else {
                            onError("ASR_ERR_$error")
                        }
                    }

                    override fun onResults(results: Bundle?) = finish(cancelBeforeDestroy = false) {
                        val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val unstable = results?.getStringArrayList(AsrCandidateSelector.EXTRA_UNSTABLE_TEXT).orEmpty()
                        val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                        val rawResult = if (rerank) {
                            dialectReranker.select(candidates, scores)
                        } else {
                            val aliases = if (candidates.size > 1) {
                                runCatching(knownAppAliases).getOrDefault(emptySet())
                            } else emptySet()
                            val best = AsrCandidateSelector.selectRecognition(candidates, scores, aliases)
                            CascadeRecognition(best.text, best.confidence)
                        }
                        val (resolved, usedFallback) = AsrCandidateSelector.resolveFinalWithPartialFallback(
                            primary = rawResult,
                            unstableCandidates = unstable,
                            lastPartial = lastPartial,
                            elderCare = care,
                        )
                        val result = applyPhoneticCorrection(resolved, care)
                        MarsDiagLog.asrCallback(
                            event = "RESULTS",
                            candidateCount = candidates.size,
                            resultLen = result.text.length,
                            partialLen = lastPartial?.length ?: 0,
                            usedFallback = usedFallback,
                        )
                        if (canListen()) {
                            if (result.text.isNotEmpty() && !result.requiresConfirmation) onRecognized(result.text)
                            onFinal(result)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        if (recognizer === sr && canListen()) {
                            val stable = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                            val unstable = partialResults?.getStringArrayList(AsrCandidateSelector.EXTRA_UNSTABLE_TEXT).orEmpty()
                            val partial = AsrCandidateSelector.extractPartialText(stable, unstable)
                            if (partial != null) {
                                lastPartial = partial
                                onPartial(partial)
                            }
                        }
                    }

                    private fun finish(cancelBeforeDestroy: Boolean, callback: () -> Unit) {
                        if (recognizer !== sr) return
                        recognizer = null
                        levelThrottler.tryEmit(0f, System.currentTimeMillis(), isTerminal = true)?.let(onAudioLevel)
                        if (cancelBeforeDestroy) runCatching { sr.cancel() }
                        runCatching { sr.destroy() }
                        if (canListen()) callback()
                    }
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
                    CascadeAsrConfig.languageExtras(locale()).forEach { (key, value) -> putExtra(key, value) }
                    putExtra(
                        RecognizerIntent.EXTRA_MAX_RESULTS,
                        if (rerank) DialectCandidateReranker.TOP_N else CascadeAsrConfig.MAX_RESULTS,
                    )
                    CascadeAsrConfig.silenceTimeoutExtras(care).forEach { (key, value) -> putExtra(key, value) }
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    if (onDevice) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
                if (canListen()) sr.startListening(intent) else releaseRecognizer()
            }.onFailure {
                releaseRecognizer()
                if (canListen()) onError("ASR_INIT_FAILED")
            }
        }
        val startTask = object : Runnable {
            override fun run() {
                if (pendingStart === this) pendingStart = null
                if (!sherpaOnly) {
                    startRecognizer(useOnDevice = preferOnDevice, allowOnlineFallback = true)
                } else if (canListen() && !startLocalSherpa("CHAT_DICTATION", elderCare()) && canListen()) {
                    onError("ASR_LOCAL_UNAVAILABLE")
                }
            }
        }
        return main.post {
            pendingStart?.let(main::removeCallbacks)
            pendingStart = startTask
            startTask.run()
        }
    }

    override fun stopListening() = main.runSynchronously(::releaseRecognizer)

    override fun isNetworkAvailable(): Boolean? = runCatching(networkAvailableProbe).getOrNull()

    override fun offlineCapability(locale: Locale): OfflineVoiceCapabilitySnapshot =
        offlineCapabilityProvider.probe(locale)

    private fun releaseRecognizer() {
        pendingStart?.let(main::removeCallbacks)
        pendingStart = null
        val old = recognizer
        recognizer = null
        levelThrottler.tryEmit(0f, System.currentTimeMillis(), isTerminal = true)?.let(onAudioLevel)
        runCatching { old?.cancel() }
        runCatching { old?.destroy() }
        if (!sherpaOnly || ownsLocalRecognition) {
            ownsLocalRecognition = false
            runCatching { localOfflineEngine?.stopListening() }
        }
    }
}

class AndroidTextToSpeechBridge(
    context: Context,
    private val fallbackLocale: () -> Locale = Locale::getDefault,
    private val languageMode: () -> LanguageMode = { LanguageMode.AUTO },
    private val voiceBinding: () -> TtsVoiceBinding = { TtsVoiceBinding() },
    private val externalProvider: () -> ExternalTtsProvider? = { null },
    private val handsFreeByDefault: Boolean = false,
    private val onPlaybackActiveChanged: (Boolean) -> Unit = {},
) : CascadeTtsBridge {
    private class Speech(
        val text: String,
        val canSpeak: () -> Boolean,
        val onFinished: (Boolean) -> Unit,
        val onRangeStarted: ((Int) -> Unit)?,
        val localeHint: Locale?,
        val onlyIfIdle: Boolean = false,
        val handsFree: Boolean = false,
        val immediateLocal: Boolean = false,
        val overrideBinding: TtsVoiceBinding? = null,
    ) {
        val id = UUID.randomUUID().toString()
        lateinit var binding: TtsVoiceBinding
        var external: ExternalTtsAttempt? = null
        var chunks: Iterator<TtsVoiceRouting.Chunk>? = null
        var chunkId: String? = null
        var timeout: Runnable? = null
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var initialization: Any? = null
    private var ready = false
    private var closed = false
    private var pending: Speech? = null
    private val voiceQueries = mutableListOf<(TextToSpeech?) -> Unit>()
    private val playbackActiveReported = AtomicBoolean(false)

    private fun reportPlaybackActive(active: Boolean) {
        if (playbackActiveReported.getAndSet(active) != active) {
            runCatching { onPlaybackActiveChanged(active) }
        }
    }

    override fun speak(text: String, canSpeak: () -> Boolean, onDone: () -> Unit) {
        speakWithCompletion(text, canSpeak) { onDone() }
    }

    override fun speakWithCompletion(text: String, canSpeak: () -> Boolean, onFinished: (Boolean) -> Unit) =
        speakWithCompletion(text, null, canSpeak, onFinished)

    override fun speakWithCompletion(text: String, locale: Locale?, canSpeak: () -> Boolean, onFinished: (Boolean) -> Unit) {
        enqueue(Speech(text, canSpeak, onFinished, onRangeStarted = null, localeHint = locale))
    }

    internal fun speakHandsFree(
        text: String, locale: Locale, canSpeak: () -> Boolean, onlyIfIdle: Boolean = false,
        immediateLocal: Boolean = false, onFinished: (Boolean) -> Unit = {},
    ) {
        enqueue(Speech(text, canSpeak, onFinished, null, locale, onlyIfIdle, handsFree = true, immediateLocal = immediateLocal))
    }

    internal fun preview(text: String, locale: Locale, binding: TtsVoiceBinding, canSpeak: () -> Boolean, onFinished: () -> Unit) {
        enqueue(Speech(text, canSpeak, { onFinished() }, null, locale, handsFree = true, overrideBinding = binding))
    }

    internal fun prepareLocal() {
        main.post { if (!ready && initialization == null && !closed) initialize() }
    }

    internal fun stopIdleSpeech() {
        main.post {
            if (pending?.onlyIfIdle == true) clearSpeech()
        }
    }

    internal fun speakBubble(
        text: String,
        canSpeak: () -> Boolean,
        onRangeStarted: (Int) -> Unit,
        onDone: () -> Unit,
    ) {
        enqueue(Speech(text, canSpeak, { onDone() }, onRangeStarted, localeHint = null))
    }

    internal fun listSystemVoices(locale: Locale, onResult: (List<SystemTtsVoice>) -> Unit) {
        main.post {
            if (closed) return@post onResult(emptyList())
            val query: (TextToSpeech?) -> Unit = { engine ->
                val installed = engine?.installedVoices()?.map(Voice::asSystemVoice).orEmpty()
                val matched = TtsVoiceRouting.locales(locale, Locale.getDefault()).firstNotNullOfOrNull { candidate ->
                    TtsVoiceRouting.systemVoices(installed, candidate).takeIf { it.isNotEmpty() }
                }
                onResult(matched.orEmpty())
            }
            if (ready) query(tts) else {
                voiceQueries += query
                if (initialization == null) initialize()
            }
        }
    }

    private fun enqueue(speech: Speech) {
        main.post {
            if (!speech.canSpeak()) return@post
            if (closed) return@post speech.onFinished(false)
            if (speech.onlyIfIdle && pending != null) return@post
            clearSpeech()
            pending = speech
            val binding = speech.overrideBinding ?: if (speech.immediateLocal) TtsVoiceBinding() else voiceBinding()
            speech.binding = binding
            if (!TtsVoiceRouting.canTryExternal(binding, speech.immediateLocal)) {
                playLocally(speech)
                return@post
            }
            val locale = localeHint(speech) ?: MarsLanguageSupport.detect(speech.text, fallbackLocale())
            val attempt = ExternalTtsAttempt(dispatch = { callback -> main.post { callback() } }) { played ->
                speech.external = null
                clearTimeout(speech)
                if (pending === speech) {
                    if (played) finish(speech, true) else playLocally(speech)
                }
            }
            speech.external = attempt
            val playbackBudget = EXTERNAL_TIMEOUT_MS + estimatedSpeechMillis(speech.text, binding)
            val handsFree = speech.handsFree || handsFreeByDefault
            setTimeout(speech, if (handsFree) TtsVoiceRouting.HANDS_FREE_START_TIMEOUT_MS else playbackBudget) {
                attempt.timeout()
            }
            val request = ExternalTtsRequest(speech.text, locale, binding) {
                main.post {
                    if (pending === speech && speech.external === attempt) {
                        reportPlaybackActive(true)
                        if (handsFree) {
                            setTimeout(speech, estimatedSpeechMillis(speech.text, binding) + 600L) { attempt.timeout() }
                        }
                    }
                }
            }
            val provider = runCatching(externalProvider).getOrNull()?.onWorker(externalStarts, externalStops)
            attempt.start(provider, request, speech.canSpeak)
        }
    }

    private fun playLocally(speech: Speech) {
        if (!speech.canSpeak()) return finish(speech, false)
        when {
            ready -> playNextChunk(speech)
            initialization == null -> initialize()
        }
    }

    private fun initialize() {
        val attempt = Any().also { initialization = it }
        val initTimeout = Runnable { if (initialization === attempt) completeInit(TextToSpeech.ERROR) }
        tts = runCatching {
            TextToSpeech(appContext) { status ->
                main.post {
                    main.removeCallbacks(initTimeout)
                    if (initialization === attempt) completeInit(status)
                }
            }
        }.getOrNull()
        if (tts == null) completeInit(TextToSpeech.ERROR) else main.postDelayed(initTimeout, 5_000L)
    }

    private fun completeInit(status: Int) {
        initialization = null
        if (closed) return
        val engine = tts
        ready = status == TextToSpeech.SUCCESS && engine != null && runCatching {
            selectLanguage(engine, fallbackLocale(), TtsVoiceBinding())
            engine.setOnUtteranceProgressListener(listener) == TextToSpeech.SUCCESS
        }.getOrDefault(false)
        if (!ready) {
            runCatching { engine?.shutdown() }
            tts = null
        }
        val queries = voiceQueries.toList()
        voiceQueries.clear()
        queries.forEach { it(tts) }
        pending?.takeIf { it.external == null }?.let {
            if (ready) playNextChunk(it) else finish(it, completed = false)
        }
    }

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            main.post {
                if (pending?.takeIf { utteranceId != null && it.chunkId == utteranceId } != null) {
                    reportPlaybackActive(true)
                }
            }
        }

        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
            val offset = utteranceId?.substringAfterLast('/')?.toIntOrNull() ?: return
            main.post {
                val speech = pending?.takeIf { utteranceId == it.chunkId } ?: return@post
                if (speech.canSpeak()) speech.onRangeStarted?.invoke(offset + start)
            }
        }

        override fun onDone(utteranceId: String?) {
            main.post {
                pending?.takeIf { utteranceId != null && it.chunkId == utteranceId }?.let(::playNextChunk)
            }
        }

        @Deprecated("Android dispatches both utterance error callbacks")
        override fun onError(utteranceId: String?) = onError(utteranceId, TextToSpeech.ERROR)

        override fun onError(utteranceId: String?, errorCode: Int) = finishInterruptedSpeech(utteranceId)

        override fun onStop(utteranceId: String?, interrupted: Boolean) = finishInterruptedSpeech(utteranceId)

        private fun finishInterruptedSpeech(utteranceId: String?) {
            main.post {
                pending?.takeIf { utteranceId != null && it.chunkId == utteranceId }?.let { finish(it, false) }
            }
        }
    }

    private fun playNextChunk(speech: Speech) {
        clearTimeout(speech)
        if (!speech.canSpeak()) return finish(speech, false)
        val engine = tts ?: return finish(speech, false)
        val chunks = speech.chunks ?: TtsVoiceRouting.chunks(
            speech.text, fallbackLocale(), localeHint(speech), TextToSpeech.getMaxSpeechInputLength(),
        ).iterator().also { speech.chunks = it }
        if (!chunks.hasNext()) return finish(speech, completed = speech.chunkId != null)

        val chunk = chunks.next()
        val binding = speech.binding.localFallback()
        if (selectLanguage(engine, chunk.locale, binding) == null) return finish(speech, false)
        val id = "${speech.id}/${chunk.start}"
        speech.chunkId = id
        val queued = runCatching {
            engine.setSpeechRate(binding.speechRate)
            engine.setPitch(binding.pitch)
            if (speech.canSpeak()) engine.speak(chunk.text, TextToSpeech.QUEUE_FLUSH, null, id) else TextToSpeech.ERROR
        }.getOrDefault(TextToSpeech.ERROR)
        if (queued != TextToSpeech.SUCCESS) return finish(speech, false)
        setTimeout(speech, 12_000L + estimatedSpeechMillis(chunk.text, binding)) {
            finish(speech, false)
        }
    }

    private fun estimatedSpeechMillis(text: String, binding: TtsVoiceBinding): Long =
        (350.0 * text.length / binding.speechRate).toLong()

    private fun localeHint(speech: Speech): Locale? =
        speech.localeHint ?: (languageMode() as? LanguageMode.Fixed)?.locale

    private fun selectLanguage(engine: TextToSpeech, target: Locale, binding: TtsVoiceBinding): Locale? =
        TtsVoiceRouting.selectLocale(target, Locale.getDefault(),
            available = { engine.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE },
            select = select@{ locale ->
                if (engine.setLanguage(locale) < TextToSpeech.LANG_AVAILABLE) return@select false
                val installed = engine.installedVoices()
                val options = installed.map(Voice::asSystemVoice)
                val preferred = TtsVoiceRouting.boundSystemVoice(binding, options, locale)
                val current = runCatching { engine.voice }.getOrNull()
                val selected = preferred ?: if (current?.isNetworkConnectionRequired == true ||
                    current?.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
                ) TtsVoiceRouting.systemVoices(options, locale).firstOrNull() else null
                if (selected == null) {
                    current?.isNetworkConnectionRequired != true &&
                        current?.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true
                } else {
                    val voice = installed.first { it.name == selected.id }
                    engine.setVoice(voice) == TextToSpeech.SUCCESS ||
                        (current?.isNetworkConnectionRequired != true &&
                            current?.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true)
                }
            },
        )

    private fun setTimeout(speech: Speech, delay: Long, action: () -> Unit) {
        clearTimeout(speech)
        speech.timeout = Runnable(action).also { main.postDelayed(it, delay) }
    }

    private fun clearTimeout(speech: Speech) {
        speech.timeout?.let(main::removeCallbacks)
        speech.timeout = null
    }

    private fun clearSpeech() {
        val speech = pending ?: return
        pending = null
        reportPlaybackActive(false)
        clearTimeout(speech)
        speech.external?.cancel()
        if (speech.chunkId != null) runCatching { tts?.stop() }
    }

    private fun finish(speech: Speech, completed: Boolean) {
        if (pending !== speech) return
        if (completed) speech.chunkId = null
        clearSpeech()
        if (speech.canSpeak()) speech.onFinished(completed)
    }

    override fun stopImmediately() = main.runSynchronously(::clearSpeech)

    override fun shutdown() = main.runSynchronously {
        closed = true
        clearSpeech()
        reportPlaybackActive(false)
        initialization = null
        ready = false
        runCatching { tts?.shutdown() }
        tts = null
        val queries = voiceQueries.toList()
        voiceQueries.clear()
        queries.forEach { it(null) }
    }

    private companion object {
        val externalStarts = ThreadPoolExecutor(0, 2, 15, TimeUnit.SECONDS, SynchronousQueue()) {
            Thread(it, "v2-external-tts-start").apply { isDaemon = true }
        }
        val externalStops = Executors.newSingleThreadExecutor {
            Thread(it, "v2-external-tts-stop").apply { isDaemon = true }
        }

        const val EXTERNAL_TIMEOUT_MS = 8_000L
    }
}

internal fun probeAndroidNetworkAvailable(context: Context): Boolean? {
    val cmResult = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching null
        val active = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(active) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrNull()
    if (cmResult != null) return cmResult
    return probeNetworkInterfacesOnline()
}

/**
 * Permission-free fallback when ACCESS_NETWORK_STATE is not declared in AndroidManifest.xml.
 * Distinguishes active internet interfaces (wlan/eth/tun or cellular data with IPv4) from
 * loopback, dummy, hotspot, and carrier IMS-only IPv6 interfaces (e.g., rmnet_data1).
 */
internal fun probeNetworkInterfacesOnline(): Boolean? = runCatching {
    val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching false
    var anyInternetAddress = false
    while (ifaces.hasMoreElements()) {
        val nif = ifaces.nextElement()
        val name = nif.name.orEmpty().lowercase(Locale.ROOT)
        if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
        if (name == "lo" || name.startsWith("dummy") || name.startsWith("p2p") ||
            name.startsWith("ap") || name.startsWith("swlan")
        ) {
            continue
        }
        val allowGlobalIpv6 = name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("tun")
        val addrs = nif.inetAddresses
        while (addrs.hasMoreElements()) {
            val addr = addrs.nextElement()
            if (isUsableInternetAddress(addr, allowGlobalIpv6)) {
                anyInternetAddress = true
                break
            }
        }
        if (anyInternetAddress) break
    }
    anyInternetAddress
}.getOrNull()

internal fun isUsableInternetAddress(addr: InetAddress, allowGlobalIpv6: Boolean): Boolean {
    if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress || addr.isMulticastAddress) {
        return false
    }
    if (addr is Inet4Address) return true
    return allowGlobalIpv6
}

private fun TextToSpeech.installedVoices(): List<Voice> = runCatching {
    voices.orEmpty().filterNot { TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in it.features.orEmpty() }
}.getOrDefault(emptyList())

private fun Voice.asSystemVoice(): SystemTtsVoice = SystemTtsVoice(name, locale, isNetworkConnectionRequired)

/** Android speech teardown runs on the main Looper, including during emergency stops. */
internal fun Handler.runSynchronously(block: () -> Unit) {
    if (Looper.myLooper() == looper) {
        block()
        return
    }
    val task = FutureTask<Unit>(block)
    check(postAtFrontOfQueue(task)) { "voice main dispatcher is unavailable" }
    var interrupted = false
    try {
        while (true) {
            try {
                task.get()
                return
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}
