package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SwiggySpokenPackChoiceTest {
    private fun offer(sku: String, variant: String) = RecommendationCandidate(
        spinId = "spin-$sku", skuId = sku, label = "Item · $variant", variant = variant,
        catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "spin-$sku", sku,
            CatalogueQuantityFields(variantName = variant)),
    )
    private val small = offer("rice-500", "500 g pack")
    private val large = offer("rice-5000", "5 kg")
    private val other = offer("coffee-500", "500 g")
    private val lines = mapOf(3 to ("Rice" to listOf(small, large)), 7 to ("Ground coffee" to listOf(other)))

    @Test fun yesChoosesOnlyOneEligibleIdentityAndNeverAnUnpricedOrUnknownQuantity() {
        fun priced(c: RecommendationCandidate) = c.copy(catalogueUnitPrice=SwiggyShelfUnitPrice(c.spinId,requireNotNull(c.skuId),2500))
        val first = priced(small)
        val second = priced(large)
        val row = SwiggyPackReviewLine(3,"Rice",listOf(first),null,true,listOf("Listed"),listOf(1),originalProductRequest="my rice")
        val sibling = row.copy(index=7,label="Coffee",offers=listOf(priced(other)),originalProductRequest="my coffee")
        val names = mapOf(3 to "rice",7 to "coffee")
        fun pick(words: String,vararg rows: SwiggyPackReviewLine) = swiggySpokenReviewChoice(words,rows.toList(),names)
        assertEquals(3 to first,pick("yes",row))
        assertNull(pick("yes",row,sibling))
        assertEquals(7 to sibling.offers.single(),pick("yes for coffee",row,sibling))
        assertNull(pick("yes",row,sibling.copy(originalProductRequest=null,offers=emptyList())))
        val multiple = row.copy(offers=listOf(first,second), optionLabels=listOf("a","b"), quantities=listOf(1,1))
        assertNull(pick("yes for rice",multiple))
        assertEquals(3 to second,pick("yes to item 5 kg",multiple))
        val partlyPriced = multiple.copy(offers=listOf(first,large))
        assertNull(pick("yes", partlyPriced))
        assertNull(pick("yes for rice", partlyPriced))
        assertEquals(3 to first, pick("yes to item 500 g pack", partlyPriced))
        assertEquals(3 to first, pick("yes i want item 500 g pack", partlyPriced))
        assertEquals(3 to first, pick("Yes, I want Item · 500 g pack.", partlyPriced))
        assertNull(pick("yes i want item 5 kg", partlyPriced))
        assertNull(pick("500 g",row))
        for (words in listOf("yes", "yes for rice", "yes to item 500 g pack", "500 grams", "add one as listed")) {
            assertNull(words,pick(words,row.copy(offers=listOf(small))))
            assertNull(words,pick(words,row.copy(quantities=listOf(null))))
        }
        assertNull(pick("yes for rice if cheap",row))
        assertNull(pick("yes to item 5 kg",multiple.copy(offers=listOf(second.copy(skuId="other"),second))))
        assertEquals(3 to null,pick("remove rice",row))
    }

    @Test fun resolvesOnlyAUniqueSizeOrExactLineAndSize() {
        val bare = swiggySpokenPackChoice("five kilo", lines)
        assertEquals(3, bare?.first)
        assertSame(large, bare?.second)
        assertSame(large, swiggySpokenPackChoice("choose 5000 grams", lines)?.second)
        assertNull(swiggySpokenPackChoice("500 grams", lines))
        assertSame(other, swiggySpokenPackChoice("choose 500 grams for ground coffee", lines)?.second)
        assertSame(small, swiggySpokenPackChoice("Rice 0.5 kilograms.", lines)?.second)
        assertSame(other, swiggySpokenPackChoice("500 g ground coffee", lines)?.second)
        assertNull(swiggySpokenPackChoice("coffee 500 g", lines))
        assertNull(swiggySpokenPackChoice("rice 500 ml", lines))
        assertNull(swiggySpokenPackChoice("500 g for rice", lines + (9 to ("RICE" to listOf(large)))))
    }

    @Test fun removesOnlyOneExactlyNamedLineNeverAConditionalOrBasketAction() {
        assertEquals(7 to null, swiggySpokenPackChoice("Remove ground coffee.", lines))
        assertNull(swiggySpokenPackChoice("remove rice", lines + (9 to ("Rice" to emptyList()))))
        for (phrase in listOf("remove coffee", "if expensive remove rice", "remove rice if expensive",
            "do not remove rice", "please remove rice", "choose remove rice", "remove rice and add coffee",
            "add basket", "confirm", "change rice to 5 kg", "five kilo or 500 grams")) {
            assertNull(phrase, swiggySpokenPackChoice(phrase, lines))
        }
    }

    @Test fun twoBoundSizesOfOneFamilyCanBeSelectedByVoice() {
        val sibling = large.copy(spinId = small.spinId,
            catalogueQuantity = requireNotNull(large.catalogueQuantity).copy(spinId = small.spinId))
        assertSame(sibling, swiggySpokenPackChoice("five kilo", mapOf(0 to ("rice" to listOf(small, sibling))))?.second)
    }

    @Test fun unknownContainerCountNeedsAnExplicitSaleUnitChoiceNotJustSize() {
        val row = SwiggyPackReviewLine(3, "One carton of juice", listOf(small), null, true, listOf("500 g"), listOf(1), true)
        val names = mapOf(3 to "juice", 9 to "milk")
        fun pick(command: String, rows: List<SwiggyPackReviewLine> = listOf(row)) = swiggySpokenReviewChoice(command, rows, names)
        assertNull(pick("500 grams"))
        assertNull(pick("add to cart"))
        assertSame(small, pick("add one as listed")?.second)
        assertNull(pick("add one as listed", listOf(row, row.copy(index = 9))))
        assertSame(small, pick("choose one sale unit as listed for juice", listOf(row, row.copy(index = 9)))?.second)
        assertNull(pick("add one as listed for juice", listOf(row.copy(offers = listOf(small, large)))))
        assertEquals(3 to null, pick("remove juice"))
    }

    @Test fun explicitSaleUnitAndSizeChooseOnlyOneBoundOfferWithoutChangingRemoval() {
        val half = offer("half", "500 ml")
        val litre = offer("litre", "1 L")
        val row = SwiggyPackReviewLine(3, "One carton of juice", listOf(half, litre), null, true,
            listOf("500 ml", "1 L"), listOf(1, 1), true)
        val other = row.copy(index = 7, label = "Milk")
        val names = mapOf(3 to "juice", 7 to "milk")
        fun pick(command: String, vararg rows: SwiggyPackReviewLine) = swiggySpokenReviewChoice(command, rows.toList(), names)
        assertSame(half, pick("add one as listed 500 millilitres", row)?.second)
        assertEquals(7 to litre, pick("choose one sale unit as listed one litre for milk", row, other))
        assertSame(half, pick("add one as listed for juice 500 ml", row, other)?.second)
        assertEquals(3 to null, pick("remove juice", row, other))
        assertNull(pick("add one as listed 500 ml", row, other))
        assertNull(pick("add one as listed 500 ml", row.copy(offers = listOf(half, offer("same-size", "0.5 L")))))
        assertNull(pick("add one as listed 500 ml", row.copy(offers = listOf(half.copy(skuId = "stale"), litre))))
        assertNull(pick("500 ml", row, other.copy(saleUnitOnly = false)))
        assertNull(pick("add one as listed 500 ml for milk", row, other.copy(saleUnitOnly = false)))
        for (bad in listOf("500 ml", "500 ml for juice", "add one as listed", "add one as listed if cheap",
            "add one as listed 500 ml for juice unless expensive", "add one as listed remove juice",
            "add one as listed 500 ml or 1 L", "add one as listed\n500 ml", "add one as listed 750 ml"))
            assertNull(bad, pick(bad, row))
    }

    @Test fun displayHintsAndChangedOrDuplicatedSkuCannotSelect() {
        val duplicate = offer("different-rice", "500 g")
        for (invalid in listOf(small.copy(skuId = "changed"), small.copy(spinId = "changed"),
            small.copy(variant = "5 kg"), small.copy(catalogueQuantity = null),
            small.copy(label = "Rice · 1 kg"), offer("bundle", "2 x 500 g"),
            offer("stacked", "500 g packet pack"))) {
            val current = mapOf(0 to ("rice" to listOf(invalid)))
            assertNull(swiggySpokenPackChoice("500 grams", current))
            assertNull(swiggySpokenPackChoice("five kilo", current))
        }
        assertNull(swiggySpokenPackChoice("500 g", mapOf(0 to ("rice" to listOf(small, duplicate)))))
        assertNull(swiggySpokenPackChoice("500 g", mapOf(0 to ("rice" to listOf(small, offer("rice-500", "5 kg"))))))
        assertNull(swiggySpokenPackChoice("choose rice-500", lines))
    }
}
