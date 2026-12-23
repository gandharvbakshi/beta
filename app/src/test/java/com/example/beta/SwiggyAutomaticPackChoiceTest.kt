package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.ParsedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SwiggyAutomaticPackChoiceTest {
    private val item = ParsedItem(rawText = "dark chocolate", query = "dark chocolate")
    private val title = "Dark Chocolate"

    private fun offer(sku: String, size: String?): RecommendationCandidate {
        val spin = "chocolate-family"
        return RecommendationCandidate(
            spinId = spin, skuId = sku, label = size?.let { "$title · $it" } ?: title, variant = size,
            catalogueQuantity = size?.let { CatalogueQuantityEvidence(1, "search_variation", spin, sku,
                CatalogueQuantityFields(variantName = it)) },
            catalogueIngredients = sellerTitleFixture(spin, sku, title, size),
        )
    }

    private fun eligible(row: ParsedItem, vararg offers: RecommendationCandidate): List<RecommendationCandidate> {
        val reply = Recommendations(offers.toList())
        val assessed = assessSwiggyIntentQuantity(row, reply)
        return swiggyUsableCandidates(assessed, reply).also {
            assertEquals(
                "These are eligible offers, not alternatives rejected by an upstream filter\n" + offers.joinToString("\n") { offer ->
                    "fixture sku=${offer.skuId} checked=${swiggyIntentQuantityCandidateChecked(assessed, offer)} hold=${swiggyCatalogueContentHold(assessed, offer)} cart=${resolveSwiggyCartQuantity(assessed, offer)}"
                },
                offers.toList(),
                it)
        }
    }

    @Test fun rankOrListOrderCannotChooseAnUnrequestedSize() {
        val small = offer("small", "100 g")
        val large = offer("large", "500 g")
        val choices = eligible(item, small, large)
        for (ordered in listOf(choices, choices.reversed())) {
            for (ranked in listOf(null, small, large))
                assertNull(swiggyAutomaticPackChoice(item, ordered, ranked))
        }
    }

    @Test fun equivalentCanonicalAmountsAreNotDifferentSizes() {
        fun equalPrice(sku: String, size: String) = offer(sku, size).let {
            it.copy(catalogueUnitPrice = SwiggyShelfUnitPrice(it.spinId, sku, 8000))
        }
        val grams = equalPrice("grams", "500 g")
        val kilos = equalPrice("kilos", "0.5 kg")
        assertSame(kilos, swiggyAutomaticPackChoice(item, eligible(item, grams, kilos), kilos))
    }

    @Test fun differentSizeBeyondPresentationLimitStillPreventsAutoSelection() {
        val small = (1..SWIGGY_MAX_CANDIDATES).map { offer("small-$it", "100 g") }
        val all = small + offer("large", "5 kg")
        val reply = Recommendations(all)
        val assessed = assessSwiggyIntentQuantity(item, reply)
        val eligible = swiggyUsableCandidates(assessed, reply, Int.MAX_VALUE)
        assertEquals(all, eligible)
        assertNull(swiggyAutomaticPackChoice(assessed, eligible, small.first()))
    }

    @Test fun anEligibleUnknownSizeDoesNotDisambiguateAKnownSize() {
        val known = offer("small", "100 g")
        val unknown = offer("unstated", null)
        val choices = eligible(item, known, unknown)
        for (ranked in choices) assertNull(swiggyAutomaticPackChoice(item, choices, ranked))
    }

    @Test fun twoMissingSizeLabelsDoNotProveEqualSizes() {
        val two = eligible(item, offer("a", null), offer("b", null))
        assertNull(swiggyAutomaticPackChoice(item, two, two.first()))
    }

    @Test fun anExplicitSizeStillAllowsItsEligibleOffer() {
        val wanted = offer("wanted", "500 g")
        val row = prepareSwiggyMcpItems("500 g dark chocolate") { null }.single()
        assertSame(wanted, swiggyAutomaticPackChoice(row, eligible(row, wanted), wanted))
    }

    @Test fun sameSizeDifferentOrMissingPriceDoesNotChooseTheRankedOffer() {
        fun priced(id: String, paise: Long) = offer(id, "500 g").let {
            it.copy(catalogueUnitPrice = SwiggyShelfUnitPrice(it.spinId, id, paise))
        }
        val first = priced("a", 8000)
        for (other in listOf(priced("b", 15000), offer("b", "500 g"))) {
            assertNull(swiggyAutomaticPackChoice(item, eligible(item, first, other), first))
        }
    }

    @Test fun sameSizeUnknownPricesCannotDecideBetweenSkusButIdenticalCopiesAreOneOffer() {
        val first = offer("a", "500 g")
        val other = offer("b", "0.5 kg")
        for (ordered in listOf(eligible(item, first, other), eligible(item, other, first)))
            for (ranked in listOf(null, first, other)) assertNull(swiggyAutomaticPackChoice(item, ordered, ranked))
        assertSame(other, swiggyAutomaticPackChoice(item, listOf(first, other), first, other))
        assertEquals(first, swiggyAutomaticPackChoice(item, listOf(first, first.copy()), first))
    }

    @Test fun anExplicitChoiceIsBoundToTheDisplayedOfferNotJustItsSellableKey() {
        val chosen = offer("choice", "100 g")
        val other = offer("other", "500 g")
        assertSame(chosen, swiggyAutomaticPackChoice(item, eligible(item, chosen, other), other, chosen))
        val changed = offer("choice", "250 g")
        assertNull(swiggyAutomaticPackChoice(item, eligible(item, changed, other), changed, chosen))
    }
}
