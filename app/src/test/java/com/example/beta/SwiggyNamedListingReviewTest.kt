package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SwiggyNamedListingReviewTest {
    @Test fun printedSellerEditionIsIndependentOfHowManyTheShopperAskedFor() {
        for ((noun, form, size) in listOf(Triple("peanut butter", "jar", "350 g"), Triple("coconut water", "bottle", "200 ml"),
            Triple("shaving cream", "tube", "100 g"))) {
            val named = listing(noun, "$size $form", quantityDetail = size)
            val sizeOnly = listing(noun, size, quantityDetail = size)
            fun sourceFor(count: Int) = source("$count ${if (count == 1) form else "${form}s"} of $noun")
            for (count in listOf(1, 2, 3)) {
                val item = sourceFor(count)
                val receipt = requireNotNull(item.validNamedRetailReceipt())
                val edition = requireNotNull(named.printedSellingEditionFor(receipt)) { "Same seller edition for $count" }
                assertEquals("$size $form", edition.variant)
                assertSame(named.catalogueQuantity, edition.catalogue)
                assertNull("A bare size doesn't name a form", sizeOnly.printedSellingEditionFor(receipt))
                assertNull("A different count declaration isn't the same edition",
                    listing(noun, "$size $form", quantityDetail = "4 ${form}s").printedSellingEditionFor(receipt))
                assertTrue(resolveSwiggyCartQuantity(item, named) is SwiggyCartQuantityResolution.Held)
                assertNull(SwiggyCartReviewRequest.build(listOf(item), mapOf(0 to named), emptySet()))
            }
        }
    }

    @Test fun explicitSpokenSaleUnitChoosesOnlyOneMatchingDisplayedSize() {
        val small = listing("Toothpaste")
        val large = listing("Toothpaste", "150 g tube", spin = "large-spin", sku = "large-sku")
        val otherLarge = listing("Toothpaste", "150 g tube", spin = "other-spin", sku = "other-sku")
        fun choose(text: String, offers: List<RecommendationCandidate>): Pair<Int, RecommendationCandidate?>? {
            val recommendations = Recommendations(offers)
            val item = assessSwiggyIntentQuantity(source("one tube of toothpaste"), recommendations)
            val listed = swiggySaleUnitReviewOffers(item, recommendations)
            assertEquals(offers, listed)
            val line = SwiggyPackReviewLine(0, "One tube of toothpaste", listed, null, true,
                listed.map { it.label }, listed.map { 1 }, saleUnitOnly = true)
            val displayed = privateStandardReviewLines(listOf(item), listOf(line))
            assertEquals(offers, displayed.single().offers)
            return swiggySpokenReviewChoice(text, displayed, mapOf(0 to "toothpaste"))
        }

        val (row, selected) = requireNotNull(choose("add one as listed 150 g", listOf(small, large)))
        assertEquals(0, row)
        assertSame(large, selected)
        assertNull(choose("150 g", listOf(small, large)))
        assertNull(choose("add one as listed 150 g", listOf(small, large, otherLarge)))
    }

    @Test fun warningAndSplitRankedIdsSuppressNewAndLegacySaleUnits() {
        for (offer in listOf(listing("Toothpaste"), listing("Toothpaste tube", "100 g"))) {
            val clear = Recommendations(listOf(offer), suggested = offer)
            val item = assessSwiggyIntentQuantity(source("one tube of toothpaste"), clear)
            assertEquals(listOf(offer), swiggySaleUnitReviewOffers(item, clear))
            val cases = listOf(
                "unverified catalogue match" to clear.copy(catalogueMatchUnverified = true),
                "products unavailable" to clear.copy(searchProductsUnavailable = true),
                "usual product unavailable" to clear.copy(usualProductUnavailable = true),
                "suggested SKU with different spin" to clear.copy(suggested = offer.copy(spinId = "other-spin")),
                "suggested spin with different SKU" to clear.copy(suggested = offer.copy(skuId = "other-sku")),
            )
            for ((reason, recommendation) in cases) {
                // Reusing a previously assessed row must still honor new catalogue warnings.
                assertEquals(reason, emptyList<RecommendationCandidate>(), swiggySaleUnitReviewOffers(item, recommendation))
            }
        }
    }

    @Test fun privateReviewDisclosesTubeWithoutCountingItInTheVerifiedSubtotal() {
        val offer = listing("Toothpaste")
        val recommendations = Recommendations(listOf(offer), suggested = offer)
        val item = assessSwiggyIntentQuantity(source("one tube of toothpaste"), recommendations)
        val listed = swiggySaleUnitReviewOffers(item, recommendations)
        val line = SwiggyPackReviewLine(0, "One tube of toothpaste", listed, null, false,
            listOf("Toothpaste"), listOf(1), saleUnitOnly = true)
        val projected = privateStandardReviewLines(listOf(item), listOf(line)).single()
        assertTrue(projected.needsChoice)
        assertNull(projected.selected)
        val clicks = mutableListOf<Pair<Int, RecommendationCandidate?>>()
        fun render(current: SwiggyPackReviewLine) = swiggyInlinePackReviewScreen(
            privateStandardReviewLines(listOf(item), listOf(current)),
            { index, candidate -> clicks.add(index to candidate) }, {}, {}, showPricedSubtotal = true,
        )
        fun assertPreviewOnly(screen: SwiggyStepScreen) {
            assertNull(screen.primary)
            assertEquals("Add to cart", screen.blockedPrimaryLabel)
            assertTrue(screen.message.contains("Verified item subtotal: not available yet. Items still to review: 1."))
        }

        val initial = render(line)
        assertTrue(clicks.isEmpty())
        assertPreviewOnly(initial)
        val choice = initial.rows.single().inlinePackChoices.single()
        assertFalse(choice.selected)
        assertTrue(choice.label.contains("Choose one sale unit as listed"))
        assertTrue(choice.label.contains("100 g tube"))
        assertTrue(choice.label.contains("₹88 each"))
        assertTrue(choice.label.contains("does not confirm how many individual containers"))

        choice.onClick()
        val (index, picked) = clicks.single()
        assertEquals(0, index)
        assertSame(offer, picked)
        val after = render(line.copy(selected = picked))
        assertEquals("Sale unit selected", after.rows.single().badge)
        assertTrue(after.rows.single().inlinePackChoices.single().selected)
        assertTrue(after.message.contains("has not confirmed the physical container count"))
        assertPreviewOnly(after)

        val wrongQuote = offer.copy(catalogueUnitPrice = SwiggyShelfUnitPrice("other-spin", requireNotNull(offer.skuId), 8_800))
        for (invalid in listOf(line.copy(quantities = listOf(2)), line.copy(offers = listOf(wrongQuote)))) {
            val rejected = render(invalid)
            assertTrue(rejected.rows.single().inlinePackChoices.isEmpty())
            assertPreviewOnly(rejected)
        }
        assertEquals(1, clicks.size)
    }

    @Test fun sameSkuTubeListingsAreVisibleButNeverAuthorizePhysicalCount() {
        for ((noun, title) in listOf("toothpaste" to "Toothpaste", "shaving cream" to "Shaving Cream")) {
            val offer = listing(title)
            val recommendations = Recommendations(listOf(offer), suggested = offer)
            val item = assessSwiggyIntentQuantity(source("one tube of $noun"), recommendations)

            assertEquals(8_800L, offer.catalogueUnitPrice?.takeIf { it.belongsTo(offer) }?.amountPaise)
            assertEquals(noun, listOf(offer), swiggySaleUnitReviewOffers(item, recommendations))
            assertTrue(noun, resolveSwiggyCartQuantity(item, offer) is SwiggyCartQuantityResolution.Held)
            val usable = swiggyUsableCandidates(item, recommendations)
            assertTrue(noun, usable.isEmpty())
            assertNull(swiggyAutomaticPackChoice(item, usable, offer))
            assertNull(swiggyQuantityProposalBinding(0, item, offer))
            assertNull(SwiggyCartReviewRequest.build(listOf(item), mapOf(0 to offer), emptySet()))
        }
    }

    @Test fun contradictoryOrUnboundTubeEvidenceDoesNotBecomeAListing() {
        val tube = listing("Toothpaste")
        val cases = listOf(
            "wrong product" to listOf(listing("Shaving Cream")),
            "related product" to listOf(listing("Toothpaste Dispenser")),
            "wrong outer form" to listOf(listing("Toothpaste", "100 g jar")),
            "empty container" to listOf(listing("Empty Toothpaste Tube")),
            "multipack" to listOf(listing("Toothpaste", "2 x 100 g tubes")),
            "conflicting seller quantity" to listOf(listing("Toothpaste", quantityDetail = "2 tubes")),
            "seller title does not match visible title" to listOf(listing("Toothpaste", sellerTitle = "Shaving Cream")),
            "unbound seller title" to listOf(tube.copy(catalogueIngredients = listing("Toothpaste", sku = "other").catalogueIngredients)),
            "missing seller title" to listOf(tube.copy(catalogueIngredients = null)),
            "missing seller quantity" to listOf(tube.copy(catalogueQuantity = null)),
            "duplicate SKU" to listOf(tube, listing("Toothpaste", spin = "another-spin")),
            "duplicate spin" to listOf(tube, listing("Toothpaste", sku = "another-sku")),
        )
        for ((reason, offers) in cases) {
            assertNoListedOffer(reason, "one tube of toothpaste", offers)
        }
        assertNoListedOffer("two requested containers", "two tubes of toothpaste", listOf(tube))
        assertNoListedOffer("incompatible requested size", "one 150 g tube of toothpaste", listOf(tube))
    }

    private fun assertNoListedOffer(reason: String, instruction: String, offers: List<RecommendationCandidate>) {
        val recommendations = Recommendations(offers)
        val item = assessSwiggyIntentQuantity(source(instruction), recommendations)
        assertEquals(reason, emptyList<RecommendationCandidate>(), swiggySaleUnitReviewOffers(item, recommendations))
    }

    private fun source(instruction: String) = prepareSwiggyMcpItems(instruction) { null }.single()

    private fun listing(
        title: String,
        size: String = "100 g tube",
        spin: String = "spin",
        sku: String = "sku",
        sellerTitle: String = title,
        quantityDetail: String? = null,
    ): RecommendationCandidate {
        val ids = "\"spinId\":\"$spin\",\"skuId\":\"$sku\""
        val fields = "\"variantName\":\"$size\"" +
            (quantityDetail?.let { ",\"quantityDescription\":\"$it\"" } ?: "")
        return SwiggyMcpClient.parseRecommendations("""{"candidates":[{
            $ids,"label":"$title · $size","name":"$title","variant":"$size","price":88,
            "catalogueQuantity":{"version":1,"source":"search_variation",$ids,"fields":{$fields}},
            "catalogueIngredients":{"version":1,"source":"search_variation",$ids,"fields":{"title":"$sellerTitle",$fields}},
            "catalogueUnitPrice":{"version":1,"source":"search_variation_explicit_unit_rate",$ids,"amountPaise":8800,"currency":"INR"}
        }]}""").candidates.single()
    }
}
