package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SwiggyPrivateShelfShapeTest {
    private fun offer(n: Int, title: String, size: String, edition: String = title,
                      other: String? = null, cap: Int = 6): RecommendationCandidate {
        val spin = "synthetic-spin-secret-$n"
        val sku = "synthetic-sku-secret-$n"
        val fact = "sf1:" + "a".repeat(63) + n.toString(16)
        return RecommendationCandidate(spin, "$title · $size", variant = size, skuId = sku,
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku,
                CatalogueQuantityFields(variantName = other, quantityDescription = size)),
            catalogueListingIdentity = SwiggyMcpClient.CatalogueListingIdentity(spin, sku, fact, title, edition),
            catalogueSellerFact = fact, catalogueUnitPrice = SwiggyShelfUnitPrice(spin, sku, 987_613L),
            cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(spin, sku, cap),
            merchandiseEvidenceRequested = true)
    }

    @Test fun countAndVolumeAloneNeverReportAPrintedOuterOrLeakSourceValues() {
        val item = prepareSwiggyMcpItems("two boxes of facial tissues") { null }.single()
        val choices = listOf(offer(1, "Facial Tissues", "137 pulls"),
            offer(2, "Private Seller Canary", "369 ml", cap = 0))
        val shelf = Recommendations(choices, requiresConfirmation = true, query = swiggyCatalogueLookup(item).first)
        val before = choices.map { it.copy() }
        val counts = privateShelfShapeCounts(item, shelf)
        fun value(key: String) = counts.getOrDefault(key, 0)
        assertEquals(1, value("count_only"))
        assertEquals(1, value("volume_only"))
        assertEquals(2, value("outer_none"))
        assertEquals(0, value("outer_box"))
        assertEquals(1, value("flag_confirm"))
        assertEquals(0, value("rank_receipt"))
        assertEquals(1, value("capped"))
        assertTrue(counts.values.all { it in 0..choices.size })
        val output = counts.toString().lowercase()
        for (canary in listOf("facial", "tissues", "canary", "synthetic", "137", "369", "987613", "sf1:"))
            assertFalse(canary, canary in output)
        assertEquals(before, shelf.candidates)
        assertSame(choices, shelf.candidates)
        assertNull(shelf.suggested)
    }

    @Test fun explicitOuterMayBeInTheBoundTitleOrAnotherBoundField() {
        val item = prepareSwiggyMcpItems("one bottle of dishwashing liquid") { null }.single()
        val title = "Dishwashing Liquid"
        val choices = listOf(
            offer(1, title, "500 ml", edition = "500 ml bottle"),
            offer(2, title, "500 ml", other = "1 bottle"),
            offer(3, title, "500 ml pouch"),
            offer(4, title, "500 ml refill pouch"),
            offer(5, title, "500 ml pouch", edition = "500 ml bottle"))
        val counts = privateShelfShapeCounts(item, Recommendations(choices, query = swiggyCatalogueLookup(item).first))
        assertEquals(2, counts.getOrDefault("outer_bottle", 0))
        assertEquals(1, counts.getOrDefault("outer_pouch", 0))
        assertEquals(1, counts.getOrDefault("outer_refill", 0))
        assertEquals(1, counts.getOrDefault("outer_conflict", 0))
        assertTrue(counts.getOrDefault("outer_title", 0) >= 1)
        assertTrue(counts.getOrDefault("outer_other_field", 0) >= 1)
        assertTrue(counts.getOrDefault("outer_quantity", 0) >= 1)
    }

    @Test fun looseMassRangeAndMultipackAreSeparateFromSingleSaleUnits() {
        val item = prepareSwiggyMcpItems("guavas") { null }.single()
        val choices = listOf(offer(1, "Guavas", "500 g"), offer(2, "Guavas", "400-500 g"),
            offer(3, "Guavas", "2 x 500 g"))
        val counts = privateShelfShapeCounts(item, Recommendations(choices, query = swiggyCatalogueLookup(item).first))
        assertEquals(1, counts.getOrDefault("mass_only", 0))
        assertEquals(1, counts.getOrDefault("range", 0))
        assertEquals(1, counts.getOrDefault("multi", 0))
        assertEquals(3, counts.getOrDefault("title_exact", 0))
    }

    @Test fun diagnosticsCannotBorrowForeignSellerEvidenceAndInspectAtMostEight() {
        val item = prepareSwiggyMcpItems("guavas") { null }.single()
        val base = offer(1, "Private Canary Box", "500 g bottle")
        val foreign = base.copy(catalogueQuantity = base.catalogueQuantity!!.copy(skuId = "foreign"),
            catalogueListingIdentity = base.catalogueListingIdentity!!.copy(skuId = "foreign"),
            cataloguePurchaseLimit = base.cataloguePurchaseLimit!!.copy(skuId = "foreign"))
        val counts = privateShelfShapeCounts(item, Recommendations(List(8) { foreign } + base))
        assertEquals(mapOf("outer_none" to 8, "shape_other" to 8, "title_unknown" to 8,
            "priced_outer_none" to 8, "priced_shape_other" to 8, "priced_title_unknown" to 8),
            counts.filterValues { it != 0 })
    }
}
