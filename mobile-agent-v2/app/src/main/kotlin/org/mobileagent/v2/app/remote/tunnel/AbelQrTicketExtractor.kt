package org.mobileagent.v2.app.remote.tunnel

/** Pure-Kotlin validation and display extraction for scanned Abel pairing tickets. */
internal sealed class AbelQrTicketResult {
    data class Success(
        val rawTicket: String,
        val hostLabel: String,
        val fingerprint: String,
    ) : AbelQrTicketResult()

    object Invalid : AbelQrTicketResult()
}

internal object AbelQrTicketExtractor {
    const val MAX_QR_TICKET_CHARS = 8192

    fun extract(raw: String): AbelQrTicketResult {
        if (raw.isBlank() || raw.length > MAX_QR_TICKET_CHARS) return AbelQrTicketResult.Invalid
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_QR_TICKET_CHARS) return AbelQrTicketResult.Invalid
        val normalized = try {
            normalizeTicketInput(trimmed)
        } catch (_: Exception) {
            return AbelQrTicketResult.Invalid
        }
        if (normalized.length > MAX_QR_TICKET_CHARS) return AbelQrTicketResult.Invalid
        val ticket = try {
            AbelPairingTicket.parse(normalized)
        } catch (_: Exception) {
            return AbelQrTicketResult.Invalid
        }
        val hostLabel = AbelWorkTunnelCopy.sanitizeDisplayText(ticket.hostLabel.orEmpty(), 32)
            .ifBlank { AbelWorkTunnelCopy.SCAN_UNKNOWN_HOST }
        return AbelQrTicketResult.Success(
            rawTicket = trimmed,
            hostLabel = hostLabel,
            fingerprint = ticket.fingerprint.take(8),
        )
    }
}
