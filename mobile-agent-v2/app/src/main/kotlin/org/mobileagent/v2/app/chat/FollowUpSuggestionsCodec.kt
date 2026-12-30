package org.mobileagent.v2.app.chat

import org.mobileagent.v2.app.chat.UserWellnessProfileStore.WellnessProposal
import org.mobileagent.v2.app.chat.UserWellnessProfileStore.WellnessSeverity
import org.mobileagent.v2.kernel.StrictJsonCodec

/**
 * Stores follow-up suggestion pills and 1-tap wellness proposals inside `chat_messages.card_json`.
 * Never read by `conversationHistory(...)`, so it adds zero context pollution to future turns.
 */
internal object FollowUpSuggestionsCodec {
    private const val KEY_SUGGESTIONS = "followUpSuggestions"
    private const val KEY_WELLNESS_PROPOSAL = "wellnessProposal"
    private val json = StrictJsonCodec()

    fun encodeSuggestions(existingCardJson: String?, suggestions: List<String>): String? {
        if (suggestions.isEmpty()) return existingCardJson
        val map = parseObject(existingCardJson).toMutableMap()
        map[KEY_SUGGESTIONS] = suggestions
        return StrictJsonCodec.encode(map)
    }

    fun decodeSuggestions(cardJson: String?): List<String> {
        val list = parseObject(cardJson)[KEY_SUGGESTIONS] as? List<*> ?: return emptyList()
        return list.mapNotNull { (it as? String)?.trim()?.takeIf(String::isNotEmpty) }.take(3)
    }

    fun encodeWellnessProposal(existingCardJson: String?, proposal: WellnessProposal?): String? {
        if (proposal == null) return existingCardJson
        val map = parseObject(existingCardJson).toMutableMap()
        val node = LinkedHashMap<String, Any?>().apply {
            put("severity", proposal.severity.name)
            put("text", proposal.constraintText)
            proposal.ttlDays?.let { put("ttlDays", it) }
            put("accepted", proposal.accepted)
        }
        map[KEY_WELLNESS_PROPOSAL] = node
        return StrictJsonCodec.encode(map)
    }

    fun decodeWellnessProposal(cardJson: String?): WellnessProposal? {
        val raw = parseObject(cardJson)[KEY_WELLNESS_PROPOSAL] as? Map<*, *> ?: return null
        val text = (raw["text"] as? String)?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val severity = runCatching { WellnessSeverity.valueOf(raw["severity"] as String) }
            .getOrDefault(WellnessSeverity.SOFT_PREFER)
        val ttl = (raw["ttlDays"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull()?.toInt()?.takeIf { it > 0 }
        val accepted = raw["accepted"] as? Boolean ?: false
        return WellnessProposal(severity = severity, constraintText = text, ttlDays = ttl, accepted = accepted)
    }

    fun markWellnessProposalAccepted(existingCardJson: String?): String? {
        val existing = decodeWellnessProposal(existingCardJson) ?: return existingCardJson
        return encodeWellnessProposal(existingCardJson, existing.copy(accepted = true))
    }

    private fun parseObject(raw: String?): Map<String, Any?> =
        raw?.takeIf { it.isNotBlank() }?.let { runCatching { json.parseObject(it) }.getOrNull() }.orEmpty()
}
