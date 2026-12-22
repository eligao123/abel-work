package org.mobileagent.v2.app.tool.approval.voice

import java.security.SecureRandom

interface ApprovalVoiceRandom {
    fun nextInt(bound: Int): Int
    fun nextLong(): Long
}

private object SecureApprovalVoiceRandom : ApprovalVoiceRandom {
    private val random: SecureRandom = SecureRandom()

    override fun nextInt(bound: Int): Int = random.nextInt(bound)
    override fun nextLong(): Long = random.nextLong()
}

data class ApprovalVoiceRandomId(val high: Long, val low: Long) {
    override fun toString(): String = "ApprovalVoiceRandomId"
}

data class ApprovalVoiceChallengeBinding(
    val approvalRequestId: ApprovalVoiceRandomId,
    val payloadSha256: String,
    val emergencyStopGeneration: Any,
    val templateRevision: Long,
    val attemptIndex: Int,
    val nonce: ApprovalVoiceRandomId,
    val issuedAtNanos: Long,
    val deadlineNanos: Long,
) {
    internal fun matches(other: ApprovalVoiceChallengeBinding): Boolean =
        emergencyStopGeneration === other.emergencyStopGeneration && this == other

    override fun toString(): String = "ApprovalVoiceChallengeBinding"
}

class ApprovalVoiceChallenge internal constructor(
    val binding: ApprovalVoiceChallengeBinding,
    internal val code: Int,
) {
    /** Dedicated display value. The host can clear this copy when removing the challenge. */
    fun displayDigits(): CharArray {
        var remaining = code
        val digits = CharArray(ApprovalVoiceText.DIGIT_COUNT)
        for (index in digits.indices.reversed()) {
            digits[index] = ('0'.code + remaining % 10).toChar()
            remaining /= 10
        }
        return digits
    }

    override fun toString(): String = "ApprovalVoiceChallenge"
}

/** Share one registry across production requests using the same monotonic clock. */
class RecentApprovalVoiceCodes {
    private val issuedAt = LinkedHashMap<Int, Long>()

    @Synchronized
    internal fun reserve(code: Int, nowNanos: Long): Boolean {
        issuedAt.entries.removeAll { nowNanos - it.value >= REUSE_WINDOW_NANOS }
        if (code in issuedAt || issuedAt.size >= MAX_RECENT_CODES) return false
        issuedAt[code] = nowNanos
        return true
    }

    companion object {
        internal const val REUSE_WINDOW_NANOS: Long = 120_000_000_000L
        private const val MAX_RECENT_CODES: Int = 4_096
    }
}

class ApprovalVoiceChallengeGenerator(
    private val random: ApprovalVoiceRandom = SecureApprovalVoiceRandom,
    private val recentCodes: RecentApprovalVoiceCodes = processRecentCodes,
) {
    fun newRequestId(): ApprovalVoiceRandomId = ApprovalVoiceRandomId(random.nextLong(), random.nextLong())

    fun issue(
        approvalRequestId: ApprovalVoiceRandomId,
        payloadSha256: String,
        emergencyStopGeneration: Any,
        templateRevision: Long,
        attemptIndex: Int,
        issuedAtNanos: Long,
        approvalDeadlineNanos: Long,
        previous: ApprovalVoiceChallenge? = null,
    ): ApprovalVoiceChallenge? {
        val remaining = approvalDeadlineNanos - issuedAtNanos
        if (remaining <= 0L || !payloadSha256.isVoiceSha256() || templateRevision <= 0L) return null
        when (attemptIndex) {
            0 -> if (previous != null) return null
            1 -> {
                val old = previous?.binding ?: return null
                if (old.attemptIndex != 0 || old.approvalRequestId != approvalRequestId ||
                    old.payloadSha256 != payloadSha256 || old.emergencyStopGeneration !== emergencyStopGeneration ||
                    old.templateRevision != templateRevision
                ) return null
            }
            else -> return null
        }
        val nonce = generateSequence(::newRequestId).take(MAX_DRAWS)
            .firstOrNull { it != approvalRequestId && it != previous?.binding?.nonce } ?: return null
        repeat(MAX_DRAWS) {
            val candidate = random.nextInt(CODE_COUNT)
            if (candidate in 0 until CODE_COUNT && candidate != previous?.code &&
                recentCodes.reserve(candidate, issuedAtNanos)
            ) {
                return ApprovalVoiceChallenge(
                    ApprovalVoiceChallengeBinding(
                        approvalRequestId, payloadSha256, emergencyStopGeneration, templateRevision,
                        attemptIndex, nonce, issuedAtNanos, issuedAtNanos + minOf(WINDOW_NANOS, remaining),
                    ),
                    candidate,
                )
            }
        }
        return null
    }

    companion object {
        const val WINDOW_NANOS: Long = 18_000_000_000L
        private const val CODE_COUNT: Int = 1_000_000
        private const val MAX_DRAWS: Int = 32
        private val processRecentCodes: RecentApprovalVoiceCodes = RecentApprovalVoiceCodes()
    }
}

object ApprovalVoiceText {
    internal const val DIGIT_COUNT: Int = 6
    private const val MAX_TRANSCRIPT_LENGTH: Int = 256
    private val controlTags: Set<String> = setOf(
        "zh", "en", "yue", "ja", "ko",
        "NEUTRAL", "HAPPY", "ANGRY", "SAD", "FEAR", "DISGUST", "SURPRISED", "EMO_UNKNOWN",
        "Speech", "withitn", "woitn",
    )
    private val terminalPunctuation: Set<Char> = setOf('。', '.', '！', '!', '？', '?')

    fun matches(challenge: ApprovalVoiceChallenge, transcript: CharSequence): Boolean {
        if (transcript.length > MAX_TRANSCRIPT_LENGTH) return false
        var index = contentStart(transcript) ?: return false
        var count = 0
        var value = 0
        while (index < transcript.length) {
            val character = transcript[index++]
            if (character.isWhitespace()) continue
            if (character in terminalPunctuation && count == DIGIT_COUNT &&
                skipWhitespace(transcript, index) == transcript.length
            ) break
            val digit = decimalDigit(character)
            if (digit < 0 || count == DIGIT_COUNT) return false
            value = value * 10 + digit
            count++
        }
        return count == DIGIT_COUNT && value == challenge.code
    }

    internal fun contentStart(transcript: CharSequence): Int? {
        var index = skipWhitespace(transcript, 0)
        while (transcript.startsWith("<|", index)) {
            val end = transcript.indexOf("|>", index + 2)
            if (end < 0 || controlTags.none { it.length == end - index - 2 && transcript.startsWith(it, index + 2) }) {
                return null
            }
            index = skipWhitespace(transcript, end + 2)
        }
        return index
    }

    private fun skipWhitespace(text: CharSequence, start: Int): Int {
        var index = start
        while (index < text.length && text[index].isWhitespace()) index++
        return index
    }

    private fun decimalDigit(character: Char): Int = when (character) {
        in '0'..'9' -> character - '0'
        in '０'..'９' -> character - '０'
        '〇', '零' -> 0
        '一', '幺' -> 1
        '二', '两' -> 2
        '三' -> 3
        '四' -> 4
        '五' -> 5
        '六' -> 6
        '七' -> 7
        '八' -> 8
        '九' -> 9
        else -> -1
    }
}

internal fun String.isVoiceSha256(): Boolean = length == 64 && all { it in '0'..'9' || it in 'a'..'f' }
