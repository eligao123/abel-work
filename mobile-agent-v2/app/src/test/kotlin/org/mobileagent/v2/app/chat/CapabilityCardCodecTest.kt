package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.CAPABILITY_REQUESTED_FIELD
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.encodeTimelineCapabilityCards
import org.mobileagent.v2.kernel.StrictJsonCodec

class CapabilityCardCodecTest {
    @Test
    fun `round trips capability cards and preserves explicit request flag`() {
        val cards = listOf(MarsCapabilityCard.QUANT_RECONCILE, MarsCapabilityCard.WORKSTATION_TERMINAL)
        val json = CapabilityCardCodec.encodeTimelineCapabilityCards(cards, explicitlyRequested = true)
        assertEquals(cards, MarsCapabilityCard.decode(json))
        val parsed = StrictJsonCodec().parseObject(json)
        assertEquals(listOf("quant_reconcile", "workstation_terminal"), parsed["capabilities"])
        assertEquals(true, parsed[CapabilityCardCodec.CAPABILITY_REQUESTED_FIELD])

        val passive = CapabilityCardCodec.encodeTimelineCapabilityCards(cards, explicitlyRequested = false)
        assertEquals(false, StrictJsonCodec().parseObject(passive)[CapabilityCardCodec.CAPABILITY_REQUESTED_FIELD])
        assertEquals(cards, MarsCapabilityCard.decode(passive))
    }

    @Test
    fun `root package compatibility constants and encoder delegate to codec`() {
        assertEquals("capabilityExplicitlyRequested", CapabilityCardCodec.CAPABILITY_REQUESTED_FIELD)
        assertEquals(CapabilityCardCodec.CAPABILITY_REQUESTED_FIELD, CAPABILITY_REQUESTED_FIELD)
        val cards = listOf(MarsCapabilityCard.HASH_AUDIT)
        assertEquals(
            CapabilityCardCodec.encodeTimelineCapabilityCards(cards, explicitlyRequested = false),
            encodeTimelineCapabilityCards(cards, explicitlyRequested = false),
        )
    }

    @Test
    fun `empty duplicate and oversized card lists decode with bounded distinct semantics`() {
        val empty = CapabilityCardCodec.encodeTimelineCapabilityCards(emptyList(), explicitlyRequested = false)
        assertEquals(emptyList<MarsCapabilityCard>(), MarsCapabilityCard.decode(empty))
        assertEquals(emptyList<Any>(), StrictJsonCodec().parseObject(empty)["capabilities"])

        val duplicated = CapabilityCardCodec.encodeTimelineCapabilityCards(
            listOf(
                MarsCapabilityCard.QUANT_RECONCILE,
                MarsCapabilityCard.QUANT_RECONCILE,
                MarsCapabilityCard.HASH_AUDIT,
            ),
            explicitlyRequested = true,
        )
        assertEquals(
            listOf(MarsCapabilityCard.QUANT_RECONCILE, MarsCapabilityCard.HASH_AUDIT),
            MarsCapabilityCard.decode(duplicated),
        )

        val all = CapabilityCardCodec.encodeTimelineCapabilityCards(MarsCapabilityCard.entries, explicitlyRequested = true)
        assertEquals(3, MarsCapabilityCard.decode(all).size)
        assertEquals(MarsCapabilityCard.entries.take(3), MarsCapabilityCard.decode(all))
    }

    @Test
    fun `malformed or missing payloads fail closed to an empty list`() {
        for (raw in listOf(null, "", "not-json", "[]", """{"capabilities":"quant_reconcile"}""", "{}")) {
            assertEquals(emptyList<MarsCapabilityCard>(), MarsCapabilityCard.decode(raw), "raw=$raw")
        }
        val mixed = """{"capabilities":["unknown","quant_reconcile",123,null,"hash_audit"],"capabilityExplicitlyRequested":true}"""
        assertEquals(listOf(MarsCapabilityCard.QUANT_RECONCILE, MarsCapabilityCard.HASH_AUDIT), MarsCapabilityCard.decode(mixed))
        assertTrue(mixed.contains(CapabilityCardCodec.CAPABILITY_REQUESTED_FIELD))
        assertFalse(CapabilityCardCodec.encodeTimelineCapabilityCards(emptyList(), false).contains("capabilities\":null"))
    }
}