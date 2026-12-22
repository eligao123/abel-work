package org.mobileagent.v2.kernel

import java.util.Locale

/** Redacts sensitive text before it is retained, displayed, or spoken. */
object SensitiveTextRedactor {
    data class Policy(
        val secretReplacement: String = "[REDACTED]",
        val bareKeyReplacement: String = secretReplacement,
        val credentialLabel: CredentialLabel = CredentialLabel.OMIT,
        val pii: PiiPlaceholders = PiiPlaceholders(),
        val surfaceReplacement: String? = null,
        val legacyVoiceKeyPrefixes: Boolean = false,
    )

    data class PiiPlaceholders(
        val otp: String = "[REDACTED_OTP]",
        val id: String = "[REDACTED_ID]",
        val card: String = "[REDACTED_CARD]",
        val phone: String = "[REDACTED_PHONE]",
    )

    enum class CredentialLabel {
        OMIT,
        PRESERVE,
        NORMALIZE_EXCEPT_API_KEY,
        LOWERCASE_KEY,
    }

    private val defaultPolicy = Policy()
    private val otp = Regex("(?i)(?<![A-Za-z0-9])(?:otp|code|验证码(?:是|为)?|verification\\s*code)\\s*[:=：]?\\s*\\d{4,8}(?!\\d)")
    private val idCard = Regex("(?<!\\d)(?:\\d{18}|\\d{17}[\\dXx]|\\d{15})(?!\\d)")
    private val bankCard = Regex("(?<!\\d)(?:(?:\\d[ -]?){13,19})(?!\\d)")
    private val phone = Regex("(?<!\\d)(?:\\+?\\d[\\d .()\\-]{5,11}\\d)(?!\\d)")
    private val dateOrVersion = Regex("^(?:(?:19|20)\\d{2}[-/.](?:0?[1-9]|1[0-2])[-/.](?:0?[1-9]|[12]\\d|3[01])|\\d+(?:\\.\\d+){2,3})$")

    private const val API_KEY = "api[_ -]?key"
    private const val QUOTED_VALUE =
        """"(?:[^"\\]++|\\[\s\S])*+(?:"|\\?\z)|'(?:[^'\\]++|\\[\s\S])*+(?:'|\\?\z)"""
    private const val CREDENTIAL_VALUE = """(?:$QUOTED_VALUE|[^\s,;&"'<>]+)"""
    private val apiKey = Regex(API_KEY, RegexOption.IGNORE_CASE)
    // Keep the whole label, including prefixes such as in access_token and client-secret.
    private const val CREDENTIAL_LABEL =
        "[A-Za-z0-9_.-]*?(?:x-goog-api-key|$API_KEY|authorization|password|passcode|token|secret|cvv|ssn)|key(?==)"
    private val credentialAssignment = Regex(
        """(?i)(?<![A-Za-z0-9_.-])((["']?)($CREDENTIAL_LABEL)\2\s*[:=：]\s*)(?:(?:bearer|basic)\s+)?$CREDENTIAL_VALUE""",
    )
    private val bearer = Regex("""(?i)(bearer\s+)$CREDENTIAL_VALUE""")
    private val bareKey = Regex("""(?i)(?:sk-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{16,}|(?:gh[pousr]_|github_pat_|glpat-)[A-Za-z0-9_-]+)""")
    private val legacyVoiceKey = Regex("""(?i)\b(?:sk|AIza)[A-Za-z0-9_-]{8,}""")

    private val surfaceBlock = Regex("""<SURFACE_DATA_([^<>]*)>[\s\S]*?(?:</SURFACE_DATA_\1>|\z)""", RegexOption.IGNORE_CASE)
    private val xmlTag = Regex("""(?:</?[A-Za-z_][A-Za-z0-9_.:-]*(?=[\s/>])|<\?xml\b)(?:[^'"<>]++|"[^"]*"|'[^']*')*+>""")

    fun redact(text: String, policy: Policy = defaultPolicy): String {
        val plain = policy.surfaceReplacement?.let { stripSurfaceMarkup(text, it) } ?: text
        return redactPii(redactSecrets(plain, policy), policy.pii)
    }

    fun redactSecrets(text: String, policy: Policy = defaultPolicy): String {
        val assignmentsMasked = credentialAssignment.replace(text) { match ->
            val key = match.groupValues[3]
            val prefix = when (policy.credentialLabel) {
                CredentialLabel.OMIT -> ""
                CredentialLabel.PRESERVE -> match.groupValues[1]
                CredentialLabel.NORMALIZE_EXCEPT_API_KEY ->
                    if (apiKey.matches(key)) match.groupValues[1] else "$key="
                CredentialLabel.LOWERCASE_KEY -> key.lowercase(Locale.ROOT) + "="
            }
            prefix + policy.secretReplacement
        }
        val bearerMasked = bearer.replace(assignmentsMasked) { match ->
            val prefix = if (policy.credentialLabel == CredentialLabel.OMIT) "" else match.groupValues[1]
            prefix + policy.secretReplacement
        }
        val keysMasked = bareKey.replace(bearerMasked) { policy.bareKeyReplacement }
        return if (policy.legacyVoiceKeyPrefixes) {
            legacyVoiceKey.replace(keysMasked) { policy.bareKeyReplacement }
        } else {
            keysMasked
        }
    }

    fun redactPii(text: String, placeholders: PiiPlaceholders = defaultPolicy.pii): String {
        val otpMasked = otp.replace(text) { placeholders.otp }
        val idsMasked = idCard.replace(otpMasked) { placeholders.id }
        val cardsMasked = bankCard.replace(idsMasked) { placeholders.card }
        return phone.replace(cardsMasked) { match ->
            if (isNonPhoneDateOrVersion(match.value)) match.value else placeholders.phone
        }
    }

    fun stripSurfaceMarkup(text: String, surfaceReplacement: String = "[REDACTED_SURFACE]"): String {
        val blocksMasked = surfaceBlock.replace(text) { " $surfaceReplacement " }
        return xmlTag.replace(blocksMasked, " ")
    }

    internal fun isNonPhoneDateOrVersion(candidate: String): Boolean = dateOrVersion.matches(candidate)
}
