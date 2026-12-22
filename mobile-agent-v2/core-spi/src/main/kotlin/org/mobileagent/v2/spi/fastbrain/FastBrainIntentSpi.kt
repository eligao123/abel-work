package org.mobileagent.v2.spi.fastbrain

/**
 * Standard abstract FastBrain intent identifiers shared across deterministic rule engines
 * and future on-device semantic classifiers (e.g. Rust UniFFI embedding/SLM backends).
 *
 * All identifiers are pure strings for flat UniFFI FFI compatibility.
 */
object FastBrainIntentIds {
    const val SCHEMA_VERSION_1_0: String = "1.0"

    // L0 read-only local queries
    const val QUERY_DEVICE_STATUS: String = "fast.query_device_status"

    // L1 local reversible / preview / draft primitives
    const val OPEN_APP: String = "fast.open_app"
    const val TOGGLE_TORCH: String = "fast.toggle_torch"
    const val SET_VOLUME: String = "fast.set_volume"
    const val SET_RINGER: String = "fast.set_ringer"
    const val MEDIA_KEY: String = "fast.media_key"
    const val OPEN_QUICK_SETTINGS: String = "fast.open_quick_settings"
    const val TAKE_SCREENSHOT: String = "fast.take_screenshot"
    const val LOCK_SCREEN: String = "fast.lock_screen"
    const val OPEN_NOTIFICATIONS: String = "fast.open_notifications"
    const val TOGGLE_SPLIT_SCREEN: String = "fast.toggle_split_screen"
    const val NAVIGATE_BACK: String = "fast.navigate_back"
    const val NAVIGATE_HOME: String = "fast.navigate_home"
    const val OPEN_RECENTS: String = "fast.open_recents"
    const val OPEN_CAMERA: String = "fast.open_camera"
    const val OPEN_RECORDER: String = "fast.open_recorder"
    const val DRAFT_DIAL: String = "fast.draft_dial"
    const val DRAFT_SMS: String = "fast.draft_sms"
    const val DRAFT_EVENT: String = "fast.draft_event"
    const val OPEN_MAP: String = "fast.open_map"
    const val OPEN_HTTPS: String = "fast.open_https"
    const val WRITE_CLIPBOARD: String = "fast.write_clipboard"
    const val SHARE_SHEET: String = "fast.share_sheet"
    const val ADD_LOCAL_NOTE: String = "fast.add_local_note"

    // L2 high-sensitivity sentinel intents (MUST ALWAYS be intercepted by the router; never auto-executed)
    const val CAPTURE_PHOTO: String = "fast.capture_photo"
    const val START_RECORDING: String = "fast.start_recording"
    const val PLACE_CALL: String = "fast.place_call"
    const val SEND_SMS: String = "fast.send_sms"
    const val READ_CLIPBOARD: String = "fast.read_clipboard"
    const val TOGGLE_AIRPLANE_MODE: String = "fast.toggle_airplane_mode"
    const val TOGGLE_MOBILE_DATA: String = "fast.toggle_mobile_data"
    const val PAYMENT_APP_FOLLOWUP: String = "fast.payment_app_followup"

    val L2_SENTINEL_INTENTS: Set<String> = setOf(
        CAPTURE_PHOTO,
        START_RECORDING,
        PLACE_CALL,
        SEND_SMS,
        READ_CLIPBOARD,
        TOGGLE_AIRPLANE_MODE,
        TOGGLE_MOBILE_DATA,
        PAYMENT_APP_FOLLOWUP,
    )
}

/** Flat UniFFI-friendly descriptor of one locally installed app and its normalized aliases. */
data class AppAliasHint(
    val packageName: String,
    val displayLabel: String,
    val normalizedAliases: List<String> = emptyList(),
)

/** Flat UniFFI-friendly classification input passed to a [FastBrainIntentClassifier]. */
data class FastBrainIntentRequest(
    val schemaVersion: String = FastBrainIntentIds.SCHEMA_VERSION_1_0,
    val utterance: String,
    val tainted: Boolean = false,
    val availableAppAliases: List<AppAliasHint> = emptyList(),
    val availableCapabilityIds: List<String> = emptyList(),
    val locale: String = "zh-CN",
)

/** Origin & disposition of an intent classification decision. */
enum class IntentMatchKind {
    DETERMINISTIC_RULE,
    SEMANTIC_MODEL,
    AMBIGUOUS_HANDOFF,
    NO_MATCH,
    REJECTED_TAINTED,
}

/**
 * Pure proposal emitted by a [FastBrainIntentClassifier].
 *
 * Intentionally carries NO `riskLevel`, approval-bypass, or execution authority fields:
 * risk grading (L0/L1/L2), emergency stop, FLAG_SECURE, scheme whitelisting, and taint
 * enforcement belong exclusively to the deterministic router.
 */
data class FastBrainIntentDecision(
    val schemaVersion: String = FastBrainIntentIds.SCHEMA_VERSION_1_0,
    val matchKind: IntentMatchKind,
    val intentId: String? = null,
    val slots: Map<String, String> = emptyMap(),
    val residualSlowBrainGoal: String? = null,
    val confidence: Float = 0f,
    val surpriseScore: Float = 1f,
    val engineTag: String,
    val latencyMs: Long = 0L,
) {
    init {
        require(!confidence.isNaN() && confidence in 0f..1f) {
            "confidence must be within [0.0, 1.0], got $confidence"
        }
        require(!surpriseScore.isNaN() && surpriseScore in 0f..1f) {
            "surpriseScore must be within [0.0, 1.0], got $surpriseScore"
        }
        require(latencyMs >= 0L) {
            "latencyMs must be non-negative, got $latencyMs"
        }
    }
}

/**
 * Pluggable FastBrain intent classifier SPI (pure Kotlin, zero Android dependencies, UniFFI ready).
 * Implementations output structured intent proposals only and may never escalate risk authority.
 */
interface FastBrainIntentClassifier {
    val engineId: String
    val supportsSemanticGeneralization: Boolean
    fun isReady(): Boolean
    fun classify(request: FastBrainIntentRequest): FastBrainIntentDecision
}

/** Default no-op semantic classifier used until an on-device Rust UniFFI semantic backend is mounted. */
object NoOpSemanticIntentClassifier : FastBrainIntentClassifier {
    override val engineId: String = "noop-semantic-v0"
    override val supportsSemanticGeneralization: Boolean = false
    override fun isReady(): Boolean = false

    override fun classify(request: FastBrainIntentRequest): FastBrainIntentDecision =
        FastBrainIntentDecision(
            schemaVersion = request.schemaVersion,
            matchKind = if (request.tainted) IntentMatchKind.REJECTED_TAINTED else IntentMatchKind.NO_MATCH,
            intentId = null,
            slots = emptyMap(),
            residualSlowBrainGoal = null,
            confidence = 0f,
            surpriseScore = 1f,
            engineTag = engineId,
            latencyMs = 0L,
        )
}
