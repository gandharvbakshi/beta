package com.example.beta

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SwiggyPacketReadingPresentationTest {
    @Test fun realFrozenServerReplyRequiresIdentityChoiceWithoutPromotingItToCart() {
        val local = "scripts/fixtures/nov21_packet_reading_wire.json"
        val body = listOf(File(local), File("../$local")).first { it.isFile }.readText()
        val text = "Two packs of chai patti and one sugar packet, please."
        fun parse(enabled: Boolean) = SwiggyBasketReview.parse(body, text, "synthetic-home", "openai",
            SwiggyBasketReview.SCOPED_CONTRACT, packetReadings = enabled)
        assertNull(parse(false))
        val receipt = requireNotNull(parse(true)) { "The negotiated Android client rejected the actual backend reply" }
        val chosen = mutableSetOf<SwiggyBasketReview.PacketReading>()
        val cards = { swiggyServerBasketRows(receipt, null, null, {}, chosen) { chosen.add(it) } }
        assertEquals(0, cards().first().inlinePackChoices.size)
        val sugar = cards().last()
        assertEquals("You asked for: one sugar packet", sugar.title)
        assertTrue(sugar.detail!!.contains("Sugar · 1 kg"))
        assertTrue(sugar.detail.contains("₹52"))
        assertFalse(sugar.inlinePackChoices.single().selected)
        sugar.inlinePackChoices.single().onClick()
        assertTrue(cards().last().inlinePackChoices.single().selected)
        assertEquals("Chosen for preview", cards().last().badge)
        assertTrue(receipt.rows.all { it.selected == null })
        assertEquals(0L, receipt.totalEstimatePaise)
        assertFalse(receipt.complete)
        assertNull(SwiggyCartReviewRequest.buildServer(receipt))
    }
}
