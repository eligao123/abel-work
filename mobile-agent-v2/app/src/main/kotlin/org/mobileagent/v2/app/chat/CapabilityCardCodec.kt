package org.mobileagent.v2.app.chat

import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.kernel.StrictJsonCodec

internal object CapabilityCardCodec {
    const val CAPABILITY_REQUESTED_FIELD = "capabilityExplicitlyRequested"

    fun encodeTimelineCapabilityCards(cards: List<MarsCapabilityCard>, explicitlyRequested: Boolean): String =
        StrictJsonCodec.encode(mapOf(
            "capabilities" to cards.map { it.id },
            CAPABILITY_REQUESTED_FIELD to explicitlyRequested,
        ))
}