package com.example.beta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Synthetic seller packets are decoded and ranked before inspecting the actual first-review screen. */
class SwiggyPrivateEligibleSubsetTest {
    @Before fun privatePreviewEnabled() {
        assumeTrue(BuildConfig.DEBUG && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED &&
            BuildConfig.BETA_NAMED_METRIC_PREVIEW && BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW)
    }

    private data class Offer(val title: String, val size: String, val field: String? = null,
                             val price: Int? = 6700, val cap: Int = 6, val key: Char? = null,
                             val edition: String = title) {
        fun json(ordinal: Int): String {
            val id = key ?: ('a' + ordinal)
            val ref = """"spinId":"s-$id","skuId":"k-$id""""
            val fact = "sf1:" + id.toString().repeat(64)
            val proof = """"version":1,"source":"search_variation",$ref"""
            val extra = field?.let { ""","variantName":"$it"""" }.orEmpty()
            val qty = """"quantityDescription":"$size"$extra"""
            // The private identity is issued only beside a seller fact and current INR proof.
            val priced = price?.let { ""","catalogueUnitPrice":{"version":1,"source":"search_variation_inr_contract_v1",
                $ref,"currency":"INR","amountPaise":$it},"catalogueSellerFact":"$fact",
                "catalogueListingIdentity":{"version":1,"source":"search_parent_display_v1",$ref,
                "sellerFact":"$fact","productTitle":"$title","editionTitle":"$edition"}""" }.orEmpty()
            return """{$ref,"name":"$title","label":"$title · $size","variant":"$size","sources":["search"],
                "occurrences":1,"score":80,"catalogueQuantity":{$proof,"fields":{$qty}},
                "catalogueIngredients":{$proof,"fields":{"displayName":"$edition",$qty}},
                "cataloguePurchaseLimit":{"source":"live_search_variation",$ref,"maxUnits":$cap}$priced}"""
        }
    }

    private data class Shown(val row: SwiggyPackReviewLine, val shelf: SwiggyMcpClient.Recommendations,
                             val screen: SwiggyStepScreen)

    private fun first(source: String, offers: List<Offer>, warning: String? = null): Shown {
        val parsed = prepareSwiggyMcpItems(source) { null }.single()
        val query = swiggyCatalogueLookup(parsed).first
        val wire = offers.mapIndexed { i, offer -> offer.json(i) }
        val warnings = warning?.let { """["$it"]""" } ?: "[]"
        val body = """{"merchandiseEvidenceVersion":1,"results":[{"query":"$query","requiresConfirmation":true,
            "warnings":$warnings,"candidates":[${wire.joinToString(",")}],"suggested":${wire.first()}}]}"""
        val shelf = SwiggyMcpClient.parseRecommendationBatch(body, expectMerchandiseEvidence = true).single()
        val item = assessSwiggyIntentQuantity(parsed, shelf)
        val eligible = swiggyEligibleDisplayOffers(item, shelf, Int.MAX_VALUE)
        val listed = eligible.map { it.offer }
        val initial = SwiggyPackReviewLine(0, swiggyDisplayItem(item), listed,
            swiggyAutomaticPackChoice(item, listed, shelf.suggested), listed.size > 1,
            listed.map { it.label }, eligible.map { it.units })
        val prior = privateStandardReviewLines(listOf(item), listOf(initial))
        val row = privateListedAlternatives(listOf(item), listOf(shelf), prior).single()
        val screen = swiggyInlinePackReviewScreen(listOf(row), { _, _ -> error("unexpected choice on initial render") },
            {}, {}, showPricedSubtotal = true)
        return Shown(row, shelf, screen)
    }

    private fun picked(shown: Shown, units: Int, printed: String, at: Int = 0) {
        assertTrue(shown.shelf.requiresConfirmation)
        assertSame(shown.shelf.candidates[at], shown.row.selected)
        val i = shown.row.offers.indexOfFirst { it === shown.row.selected }
        assertEquals(units, shown.row.quantities[i])
        assertTrue(shown.row.optionLabels[i], printed in shown.row.optionLabels[i])
        assertTrue(shown.screen.message, "Verified item subtotal: ₹${67 * units}. Items still to review: 0." in shown.screen.message)
        assertNull(shown.screen.primary)
        assertEquals("Add to cart", shown.screen.blockedPrimaryLabel)
    }

    @Test fun onlyPrivateOrdinaryNamedRowsAttachHintsWithoutChangingTheRequest() {
        fun request(source: String, privateStandard: Boolean): Map<String, Any?> {
            val rows = prepareSwiggyMcpItems(source) { null }
            require(rows.isNotEmpty())
            val lookups = rows.map(::swiggyCatalogueLookup)
            return SwiggyMcpClient.recommendationBatchFields("synthetic-home",lookups.map { it.first },
                lookups.map { it.second }, rows.map { it.ingredientProvenance },
                sourceItems = standardShelfSourceWindow(rows, privateStandard), standardPhysicalEvidence = true).body
        }
        val original = "guavas and two boxes of facial tissues and one bottle of dishwashing liquid"
        val ordinaryWire = request(original, false)
        val privateWire = request(original, true)
        val lookups = prepareSwiggyMcpItems(original) { null }.map(::swiggyCatalogueLookup)
        assertEquals(3, lookups.size)
        assertEquals(lookups.map { it.first }, privateWire["queries"])
        assertEquals(lookups.map { it.second }, privateWire["strictMatchPhrases"])
        assertFalse(ordinaryWire.containsKey("standardOuterHints"))
        assertFalse(privateWire.containsKey("ingredientPredicates"))
        assertEquals(ordinaryWire + ("standardOuterHints" to listOf(null, "box", "bottle")), privateWire)
        for (source in listOf("guavas and pears", "one 500 ml bottle of floor cleaner",
                "two boxes of tissues without fragrance", "one bottle of lactose-free milk")) {
            val withoutHint = request(source, true)
            assertFalse(source, withoutHint.containsKey("standardOuterHints"))
            assertEquals(source, request(source, false), withoutHint)
        }
    }

    @Test fun printedPiecesAreOneSaleUnitOnlyForBareProduceWithinOrdinaryBounds() {
        val pair = Offer("White Guavas","2 pcs")
        val four = Offer("Pink Guavas","4 pcs")
        val shown = first("guavas", listOf(pair,four), "generic_product_choice")
        picked(shown, 1, "2 pcs")
        assertTrue(shown.row.offers.containsAll(shown.shelf.candidates))
        assertNull(first("one guava", listOf(pair,four)).row.selected)
        for (size in listOf("2 x 2 pcs", "36 pcs"))
            assertNull(size, first("guavas", listOf(pair.copy(size=size)), "generic_product_choice").row.selected)
    }

    @Test fun pricedBoxMayBeChosenBehindAnUnpricedLooseHitButNeverReplacesAnUnavailableUsual() {
        val source = "two boxes of facial tissues"
        val offers = listOf(Offer("Facial Tissues","100 pulls",price=null),Offer("Facial Tissues","100 pulls box"))
        val shown = first(source, offers)
        picked(shown, 2, "100 pulls box", at=1)
        assertFalse(shown.row.offers.contains(shown.shelf.candidates.first()))
        assertNull(first(source, offers, "usual_product_unavailable").row.selected)
    }

    @Test fun genericProduceShowsTheRankedPrintedWeightOrRangeWithoutInventingAnAmount() {
        for ((source, ranked, second) in listOf(
            Triple("guavas", Offer("White Guavas","500 g"), Offer("Pink Guavas","1 kg",price=5100)),
            Triple("pears", Offer("Pears","400–500 g"), Offer("Pears","1 kg",price=5100)))) {
            val shown = first(source, listOf(ranked, second), "generic_product_choice")
            picked(shown, 1, ranked.size)
            assertTrue(shown.row.offers.containsAll(shown.shelf.candidates))
            assertFalse(shown.row.optionLabels.first().contains("450 g"))
        }
    }

    @Test fun boundParentAndEditionMayIndependentlyNameTheSameCropInTwoLanguages() {
        for ((source, offer) in listOf(
            "guavas" to Offer("Amrood (Guava)","500 g",edition="White Guava (Amrood)"),
            "potatoes" to Offer("Aloo (Potato)","250 g",edition="Fresh Potato (Aloo)"))) {
            val unrelated = Offer("Pear (Guava)", offer.size)
            val shown = first(source, listOf(offer, unrelated), "generic_product_choice")
            picked(shown, 1, offer.size)
            assertEquals(listOf(shown.shelf.candidates.first()), shown.row.offers)
            assertEquals("${offer.title} · ${offer.size}", shown.row.selected?.label)
            assertEquals(offer.edition, shown.row.selected?.catalogueListingIdentity?.editionTitle)
        }
    }

    @Test fun parentheticalAliasesCannotEraseTheCropVariantContentsOrRequestedQuantity() {
        fun nomination(source: String, offer: Offer): PrivateRankedListings? {
            val shelf = first(source, listOf(offer)).shelf
            val parsed = prepareSwiggyMcpItems(source) { null }.single()
            return privateRankedListings(assessSwiggyIntentQuantity(parsed,shelf),shelf) { true }
        }
        val good = Offer("Amrood (Guava)", "500 g", edition="White Guava (Amrood)")
        for (bad in listOf(good.copy(title="Amrood (Pear)"), good.copy(edition="Guava Juice (Amrood)"),
                good.copy(edition="Guava Holder (Amrood)"), good.copy(edition="Guava (Zeloria)"),
                good.copy(edition="Zeloria Guava (Amrood)"), good.copy(edition="Pear (Guava)"),
                good.copy(edition="Sugar-Free Guava (Amrood)"), good.copy(edition="Guava (Amrood) and Pear"),
                good.copy(title="Pink Guava (Amrood)"), good.copy(price=null))) {
            assertNull(bad.toString(), nomination("guavas", bad))
        }
        // An existing explicit-quantity review path can still assess the SKU separately.
        for (request in listOf("one guava","1 kg guavas","pink guavas"))
            assertNull(request, nomination(request,good))
    }

    @Test fun explicitNamedOuterMayComeFromTheBoundCandidateNotItsLooseCountOrVolume() {
        val tissues = Offer("Facial Tissues","100 pulls",field="1 box")
        picked(first("two boxes of facial tissues", listOf(tissues,Offer("Facial Tissues","120 pulls box"))),2,"100 pulls")
        picked(first("two boxes of facial tissues", listOf(Offer("Facial Tissues","100 pulls box"),tissues)),2,"100 pulls box")
        picked(first("two boxes of napkins", listOf(Offer("1 Box of Napkins","100 sheets"))),2,"100 sheets")
        picked(first("two boxes of raisins", listOf(Offer("Raisins","250 g",field="1 box"))),2,"250 g")
        picked(first("one bottle of floor cleaner", listOf(Offer("Floor Cleaner","500 ml",field="1 bottle"))),1,"500 ml")
    }

    @Test fun exactTitleCanNameTheOuterButAnAccessoryRefillOrConflictCannot() {
        val tissues = "two boxes of facial tissues"
        val cleaner = "one bottle of floor cleaner"
        for (title in listOf("Facial Tissues Box", "Facial Tissues (Box)"))
            picked(first(tissues, listOf(Offer(title, "100 sheets"))), 2, "100 sheets")
        picked(first(cleaner, listOf(Offer("Floor Cleaner Bottle", "500 ml"))), 1, "500 ml")
        for ((source, offer) in listOf(
                tissues to Offer("Facial Tissues Box Holder", "100 sheets"),
                cleaner to Offer("Bottle for Floor Cleaner", "500 ml"),
                cleaner to Offer("Floor Cleaner (Refill Bottle)", "500 ml"),
                tissues to Offer("1 Box of Facial Tissues", "100 sheets pouch"))) {
            assertNull(offer.title, first(source, listOf(offer)).row.selected)
        }
    }

    @Test fun unpricedUnrelatedNeighbourDoesNotOutvoteCurrentPricedEligibleSuggestion() {
        val chosen = Offer("White Guavas","500 g")
        val neighbour = Offer("Guava Nectar","500 ml bottle",price=null)
        val shown = first("guavas", listOf(chosen,neighbour), "generic_product_choice")
        picked(shown, 1, "500 g")
        assertFalse(shown.row.offers.contains(shown.shelf.candidates.last()))
        assertNull(first("guavas", listOf(neighbour,chosen), "generic_product_choice").row.selected)
    }

    @Test fun rankCannotRepairMissingOrContradictoryOuterStockIdentityOrUsual() {
        val bottle = "one bottle of floor cleaner"
        val box = "two boxes of facial tissues"
        val normal = Offer("Facial Tissues","100 pulls",field="1 box")
        for ((source, bad) in listOf(
            "guavas" to Offer("White Guavas","5 kg"), "pears" to Offer("Pears","800–1500 g"),
            box to normal.copy(field=null), box to normal.copy(cap=0), box to normal.copy(cap=1),
            box to normal.copy(size="100 pulls pouch"), box to normal.copy(size="2 x 100 pulls box"),
            bottle to Offer("Floor Cleaner","500 ml"), bottle to Offer("Floor Cleaner","500 ml refill pouch",field="1 bottle"),
            bottle to Offer("Floor Cleaner Dispenser","500 ml",field="1 bottle"),
            bottle to Offer("Floor Cleaner","2 x 500 ml bottle"))) {
            assertNull("$source / $bad", first(source, listOf(bad)).row.selected)
        }
        for (warning in listOf("usual_product_unavailable","get_orders_unavailable","unknown_warning"))
            assertNull(warning, first(box, listOf(normal,normal.copy(size="120 pulls")), warning).row.selected)
        // Another variation's explicit box is not evidence about the first, even on the same page.
        assertNull(first(box, listOf(normal.copy(field=null),Offer("Cleaning Wipes","120 sheets",field="1 box"))).row.selected)
        val alias = normal.copy(key='b')
        assertNull(first(box, listOf(alias,alias.copy(size="120 pulls"))).row.selected)
    }

    @Test fun contradictoryPrintedPouchesAreNeverEvenManualOptionsOrPartOfTheSubtotal() {
        for ((source, bad, good) in listOf(
            Triple("one bottle of floor cleaner", Offer("Floor Cleaner","500 ml refill pouch",field="1 bottle",price=99300),
                Offer("Floor Cleaner","500 ml",field="1 bottle")),
            Triple("two boxes of facial tissues", Offer("Facial Tissues","100 sheets pouch",field="1 box",price=99300),
                Offer("Facial Tissues","120 sheets box")))) {
            for (options in listOf(listOf(bad),listOf(good,bad),listOf(bad,good))) {
                val shown = first(source, options)
                val forbidden = shown.shelf.candidates[options.indexOf(bad)].skuId
                assertFalse(source, shown.row.offers.any { it.skuId == forbidden })
                assertFalse(source, shown.row.productReadings.any { it.candidate.skuId == forbidden })
                assertFalse(source, shown.row.selected?.skuId == forbidden)
                assertFalse(source, shown.row.optionLabels.any { bad.size in it })
                assertFalse(source, shown.screen.rows.flatMap { it.inlinePackChoices }.any { bad.size in it.label })
                assertNull(shown.screen.primary)
                if (good in options) {
                    val valid = shown.shelf.candidates[options.indexOf(good)]
                    assertEquals(source, listOf(valid.skuId), shown.row.offers.map { it.skuId })
                } else {
                    assertNull(shown.row.selected)
                    assertTrue(shown.screen.rows.all { it.inlinePackChoices.isEmpty() })
                }
                val expected = if (shown.row.selected == null) "not available yet. Items still to review: 1."
                    else "₹${if (source.startsWith("two")) 134 else 67}. Items still to review: 0."
                assertTrue(shown.screen.message, "Verified item subtotal: $expected" in shown.screen.message)
            }
        }
    }
}
