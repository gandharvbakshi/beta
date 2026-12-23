package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.ParsedItem
import org.junit.Assert.*
import org.junit.Test

/** A held identity may get a second, read-only opinion, never a local authorization to order. */
class SwiggyProducePrivateFallbackTest {
    private data class Sku(val sku: String, val name: String, val size: String, val price: Long, val spin: String = "s-$sku") {
        fun candidate(): RecommendationCandidate {
            val facts = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"title":"$name","variantName":"$size"}}"""
            return RecommendationCandidate(spin, name, skuId = sku, variant = size,
                catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku, CatalogueQuantityFields(variantName = size)),
                catalogueIngredients = requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(facts).parseStrict(), spin, sku, emptySet())),
                catalogueUnitPrice = SwiggyShelfUnitPrice(spin, sku, price), merchandiseEvidenceRequested = true)
        }
        fun json() = """{"spinId":"$spin","skuId":"$sku","name":"$name","variant":"$size","cartUnits":1,"unitPricePaise":$price,"linePricePaise":$price,"previouslyBought":false,"maxUnits":20,"quantityMode":"target","quantityBasis":"default_one"}"""
    }
    // Deliberately unfamiliar: a documented crop is now eligible on this exact shelf.
    private val variety = Sku("hill-valley", "Hill Valley Banana", "500 g", 7400)
    private val pepper = Sku("pepper", "Black Pepper", "100 g", 5700)
    private val rings = Sku("fried", "Crispy Fried Onion Rings", "120 g", 6300)
    private val policy = SwiggyStandardFirstPreview

    private data class Shelf(val items: List<ParsedItem>, val recs: List<Recommendations>, val lines: List<SwiggyPackReviewLine>)

    // Construct the specified *already held* review boundary, not a claim that the
    // released ranker currently holds this case. Each prior sibling is actually eligible.
    private fun shelf(text: String, vararg stock: Sku): Shelf {
        val parsed = prepareSwiggyMcpItems(text) { null }
        assertEquals(stock.size, parsed.size)
        val recs = parsed.zip(stock.toList()).map { (item, sku) ->
            val c = sku.candidate(); Recommendations(listOf(c), c, query = swiggyCatalogueLookup(item).first)
        }
        val checked = parsed.indices.map { i -> assessSwiggyIntentQuantity(parsed[i], recs[i]) }
        val lines = checked.mapIndexed { i, item ->
            if (i == 0) SwiggyPackReviewLine(i, swiggyDisplayItem(item), emptyList(), null, false, emptyList(), emptyList())
            else {
                val e = swiggyEligibleDisplayOffers(item, recs[i], 5).single()
                SwiggyPackReviewLine(i, swiggyDisplayItem(item), listOf(e.offer), e.offer, false, listOf(e.offer.label), listOf(e.units))
            }
        }
        return Shelf(checked, recs, lines)
    }

    // Full synthetic, wire-validated receipt. Price and subtotal mutations stay self-consistent;
    // they cannot be rejected merely because the JSON is malformed or the arithmetic fails.
    private fun read(text: String, vararg selected: Sku?): SwiggyBasketReview {
        val tokens = text.split(" and "); require(tokens.size == selected.size && tokens.size in 1..2)
        val rows = tokens.mapIndexed { i, token ->
            val from = text.indexOf(token); val offer = selected[i]?.json()
            """{"id":"row$i","name":"$token","source":{"text":"$token","start_utf16":$from,"end_utf16":${from + token.length}},"choices":[${offer.orEmpty()}],"selected":${offer ?: "null"},"reason":${if (offer == null) "\"held\"" else "null"},"requirements":[]}"""
        }
        val end = tokens[0].length
        val bridge = if (tokens.size == 1) "" else """{"id":"u0","kind":"uncovered","source":{"text":" and ","start_utf16":$end,"end_utf16":${end+5}},"disposition":"neutral","rowIds":[]}"""
        val wire = """{"contract_version":"swiggy-basket-review-v3","instruction":"$text","addressId":"synthetic-home","provider":"openai","reviewId":"e5d19e29-8f82-4545-add7-30f00abb8f45","expiresInSeconds":600,"coverageClear":true,"complete":${selected.all { it != null }},"actionAllowed":false,"totalEstimatePaise":${selected.sumOf { it?.price ?: 0L }},"warnings":[],"disclosures":[$bridge],"rows":[${rows.joinToString(",")}]}"""
        return requireNotNull(SwiggyBasketReview.parse(wire, text, "synthetic-home", "openai", SwiggyBasketReview.SCOPED_CONTRACT))
    }

    private fun accepts(s: Shelf, review: SwiggyBasketReview) = policy.accepts(s.items, s.recs, s.lines, review)

    @Test fun anEligibleVarietyCannotBeHiddenToTriggerASecondOpinion() {
        val documented = Sku("yelakki", "Yelakki Banana", "500 g", 7400)
        for (items in listOf(listOf(documented), listOf(documented, pepper))) {
            val text = if (items.size == 1) "bananas" else "bananas and black pepper"
            val s = shelf(text, *items.toTypedArray())
            val eligible = swiggyEligibleDisplayOffers(s.items.first(), s.recs.first(), 5).single()
            assertEquals(documented.sku, eligible.offer.skuId)
            assertEquals(1, eligible.units)
            val receipt = read(text, *items.toTypedArray())
            assertFalse(policy.shouldRequest(s.items, s.recs, s.lines))
            assertFalse(accepts(s, receipt))
            assertFalse(receipt.actionAllowed)
            assertNull(SwiggyCartReviewRequest.buildServer(receipt))
        }
    }

    @Test fun matchingNamedVarietyCanRescueAHeldPlainRequestForPreviewOnly() {
        val s = shelf("bananas", variety); val r = read("bananas", variety)
        assertTrue(swiggyEligibleDisplayOffers(s.items.single(), s.recs.single(), 5).isEmpty())
        assertFalse(r.actionAllowed); assertNull(SwiggyCartReviewRequest.buildServer(r))
        assertTrue("A priced, owned named variety may need a semantic opinion", policy.shouldRequest(s.items,s.recs,s.lines))
        assertTrue("A matching scoped review gains one priced row, not a cart authorization", accepts(s,r))
    }

    @Test fun secondOpinionCannotInventSellerIdentityPackOrPrice() {
        val s = shelf("bananas", variety)
        for (changed in listOf(variety.copy(sku="other"), variety.copy(spin="s-other"), variety.copy(name="Robusta Banana"),
                variety.copy(size="1 kg"), variety.copy(price=7500)))
            assertFalse("Changed seller evidence: $changed", accepts(s,read("bananas", changed)))
    }

    private fun nonNeutralEditionCannotBeRescued(size: String) {
        val c = variety.copy(size = size)
        val s = shelf("bananas", c)
        val wire = read("bananas", c)  // same ID, title, edition, amount and price as the actual shelf
        assertFalse(wire.actionAllowed)
        assertNull(SwiggyCartReviewRequest.buildServer(wire))
        assertEquals("A model cannot override the seller's non-neutral edition: $size", false to false,
            policy.shouldRequest(s.items, s.recs, s.lines) to accepts(s, wire))
    }

    @Test fun measuredTabletsAreNotAFreshFruitVariety() = nonNeutralEditionCannotBeRescued("2 tablets")

    @Test fun metricPackWithChocolateCoatingIsNotANeutralVariant() =
        nonNeutralEditionCannotBeRescued("500 g, chocolate-coated")

    @Test fun exactPreviouslySelectedSiblingMustSurviveTheWholePreview() {
        val text = "bananas and black pepper"; val s = shelf(text,variety,pepper)
        val prior = s.lines[1].selected
        assertEquals("pepper", prior?.skuId)
        for (other in listOf(null, pepper.copy(sku="replacement"), pepper.copy(price=6000)))
            assertFalse(accepts(s,read(text,variety,other)))
        assertFalse("Keeping the sibling with no gain is not a replacement", accepts(s,read(text,null,pepper)))
        assertEquals(prior,s.lines[1].selected)
        assertTrue("Same SKU, name, size and price for both rows", accepts(s,read(text,variety,pepper)))
    }

    @Test fun upstreamFailureOrDifferentOfferCannotReplaceHeldUnsafeOnlyShelf() {
        val text = "onions and black pepper"; val s = shelf(text,rings,pepper)
        val failed = s.copy(recs = listOf(s.recs[0].copy(searchProductsUnavailable = true), s.recs[1]))
        assertFalse(policy.shouldRequest(failed.items,failed.recs,failed.lines))
        assertFalse(accepts(failed,read(text,rings,pepper)))
        assertFalse(accepts(s,read(text,rings.copy(sku="other"),pepper)))
        assertFalse(accepts(s,read(text,rings.copy(price=6400),pepper)))
        assertNull(s.lines[0].selected); assertEquals("pepper",s.lines[1].selected?.skuId)
        // Even a structurally valid but semantically wrong affirmative receipt cannot authorize a cart.
        val fabricated = read(text,rings,pepper)
        assertFalse(fabricated.actionAllowed); assertNull(SwiggyCartReviewRequest.buildServer(fabricated))
    }
}
