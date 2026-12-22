package org.mobileagent.v2.app.order

import java.security.MessageDigest

data class OrderAuditEvent(val sequence: Long, val sessionId: String, val type: String, val fields: Map<String, String>)

class OrderAuditLedger(private val hash: (String) -> String = ::sha256) {
    private val events = mutableListOf<OrderAuditEvent>()
    @Synchronized fun append(sessionId: String, type: String, fields: Map<String, String> = emptyMap(), triggerSource: String? = null): OrderAuditEvent {
        val safe = fields.mapValues { (key, value) ->
            if (key.contains("address", true) || key.contains("phone", true) || key.contains("order", true) || key.contains("nickname", true)) hash(value)
            else value
        }.toMutableMap()
        triggerSource?.let { safe["trigger_source"] = it }
        return OrderAuditEvent(events.size.toLong() + 1, hash(sessionId), type, safe.toMap()).also(events::add)
    }
    @Synchronized fun readAll(): List<OrderAuditEvent> = events.toList()
    @Synchronized fun readForSession(sessionId: String): List<OrderAuditEvent> {
        val hashedSessionId = hash(sessionId)
        return events.filter { it.sessionId == hashedSessionId }
    }

    companion object {
        private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
