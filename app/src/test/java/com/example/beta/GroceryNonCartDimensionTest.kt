package com.example.beta

import com.example.beta.automation.Quantity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Length and area are not shopper-selectable cart quantities without explicit seller proof. */
class GroceryNonCartDimensionTest {
    @Test
    fun length_and_area_requests_remain_visible_and_blocked_at_the_shopper_entry_gate() {
        listOf(
            "a 10 m aluminium foil roll",
            "10 m aluminium foil roll",
            "two 20 m foil rolls",
            "3 cm cotton tape",
            "4 square feet shelf liner",
            "10m aluminium foil roll",
            "20-m foil roll",
            "4 sq ft shelf liner",
            "दस मीटर cotton tape",
            "१० मीटर cotton tape",
            "4 m² shelf liner",
            "a 10 mtr ribbon",
            "12 in parchment sheet",
            "12\" baking paper",
            "10x20 cm gift wrap",
            "10 फुट रस्सी",
            "10 মিটার দড়ি",
            "10 మీటర్లు తాడు",
        ).forEach { source -> assertHeldDimension(source) }
    }

    @Test
    fun unrelated_numbers_and_supported_cart_measures_are_not_misclassified_as_dimensions() {
        val controls = listOf(
            "7 Up, 5 Star chocolate, 24 Mantra atta",
            "500 g rice",
            "1 litre milk",
            "2 apples",
        )
        controls.forEach { source ->
            val items = prepareSwiggyMcpItems(source, lookup = { null })
            assertTrue("Expected parsed items for $source", items.isNotEmpty())
            assertEquals("Unexpected hold for $source", null, swiggyMcpItemValidationMessage(source, items))
        }
    }

    @Test
    fun dimensions_in_mixed_lists_and_spoken_mixed_language_stay_in_review() {
        listOf(
            "2 apples, 10 m foil roll, 500 g rice",
            "2 apples; 4 square feet shelf liner",
            "das metre aluminium foil roll",
        ).forEach { source -> assertHeldDimension(source) }
    }

    @Test fun safe_siblings_keep_their_own_quantities() {
        val items = prepareSwiggyMcpItems("2 apples, a 10 m ribbon, 500 g rice") { null }
        assertEquals(3, items.size)
        assertEquals(Quantity.Count(2), items[0].quantity)
        assertEquals("a 10 m ribbon", items[1].rawText)
        assertNotNull(items[1].quantitySignal)
        assertEquals(Quantity.Weight(500), items[2].quantity)
        assertEquals(null, items[0].quantitySignal)
        assertEquals(null, items[2].quantitySignal)
    }

    private fun assertHeldDimension(source: String) {
        val items = prepareSwiggyMcpItems(source, lookup = { null })
        assertTrue("Expected a visible parsed/review row for: $source", items.isNotEmpty())
        val expectedClause = source.split(',', ';').map { it.trim() }.single { it !in setOf("2 apples", "500 g rice") }
        val retained = items.singleOrNull { it.rawText == expectedClause }
        assertNotNull("Exact dimension clause was lost or split: $source", retained)
        assertNotNull("Dimension clause itself needs review: $source", retained!!.quantitySignal)
        assertFalse("Dimension number became a count for: $source", items.any {
            (it.quantity as? Quantity.Count)?.n?.let { count -> count in setOf(3, 4, 10, 20) } == true
        })
        assertNotNull("Unsupported dimension must require shopper review: $source",
            swiggyMcpItemValidationMessage(source, items))
    }
}
