package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.IntentLocalAmount
import com.example.beta.automation.IntentQuantityOrigin
import com.example.beta.automation.Quantity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Synthetic wire fixtures only: this exercises the OFF-default interpreted-review boundary. */
class GroceryIntentInterpretedReviewTest {

    // Frozen synthetic DeepSeek p01 result + its two actual returned candidates, not reconstructed retailer responses.
    // Unlike the other two arms, this source did not introduce an "idli" seller obligation.
    private fun spentP01Source(): GroceryIntentPreparation = prepare("""{
"contract_version":"grocery-intent-interpreted-v2",
"requires_review":true,
"instruction":"Would you get me a kilo of idli rice and 250 g of raisins, please?",
"source_item_count":2,
"claims":[{"name":"idli rice","quantity":1,"quantity_unit":"kg","pack_value":null,"pack_unit":"unspecified","required":[],"excluded":[],"source_text":"a kilo of idli rice","needs_clarification":false},{"name":"raisins","quantity":250,"quantity_unit":"g","pack_value":null,"pack_unit":"unspecified","required":[],"excluded":[],"source_text":"250 g of raisins","needs_clarification":false}],
"rows":[{"row_index":0,"item":{"name":"idli rice","quantity":1,"quantity_unit":"kg","pack_value":null,"pack_unit":"unspecified","packaging":null,"required":[],"excluded":[],"source_text":"a kilo of idli rice","supporting_text":[],"needs_clarification":false,"quantity_text":"a","pack_text":null},"evidence":{"primary":{"text":"a kilo of idli rice","start_utf16":17,"end_utf16":36},"supporting":[]},"quantity_atom":{"text":"a","start_utf16":17,"end_utf16":18},"pack_atom":null,"requirements":[],"unassigned_numeric":[]},{"row_index":1,"item":{"name":"raisins","quantity":250,"quantity_unit":"g","pack_value":null,"pack_unit":"unspecified","packaging":null,"required":[],"excluded":[],"source_text":"250 g of raisins","supporting_text":[],"needs_clarification":false,"quantity_text":"250","pack_text":null},"evidence":{"primary":{"text":"250 g of raisins","start_utf16":41,"end_utf16":57},"supporting":[]},"quantity_atom":{"text":"250","start_utf16":41,"end_utf16":44},"pack_atom":null,"requirements":[],"unassigned_numeric":[]}],
"requirements":[[],[]],
"blocked_rows":[],
"context":[{"kind":"background","source":{"text":"Would you get me","start_utf16":0,"end_utf16":16}},{"kind":"background","source":{"text":"and","start_utf16":37,"end_utf16":40}},{"kind":"background","source":{"text":"please?","start_utf16":59,"end_utf16":66}}],
"audit":{"version":"value-audit-v3","request_fingerprint":"91b2e8ceb450dce28fb5e726bfadae002a7b2b111f1a2d369ec22b43310f5872","rows":[{"row_index":0,"issues":[],"quantity_role":"physical_total","package_size_role":"unstated","packaging":null,"requirements":[]},{"row_index":1,"issues":[],"quantity_role":"physical_total","package_size_role":"unstated","packaging":null,"requirements":[]}],"source":[{"source":{"text":"Would you get me","start_utf16":0,"end_utf16":16},"role":"background","row_indices":[]},{"source":{"text":"a kilo of idli rice","start_utf16":17,"end_utf16":36},"role":"item","row_indices":[0]},{"source":{"text":"and","start_utf16":37,"end_utf16":40},"role":"background","row_indices":[]},{"source":{"text":"250 g of raisins","start_utf16":41,"end_utf16":57},"role":"item","row_indices":[1]},{"source":{"text":", ","start_utf16":57,"end_utf16":59},"role":"background","row_indices":[]},{"source":{"text":"please?","start_utf16":59,"end_utf16":66},"role":"background","row_indices":[]}]}
    }""".trimIndent())
    private val spentP01Cards = listOf(
"""{"catalogueIngredients":{"fields":{"quantityDescription":"1 bag","title":"Idli rice","variantName":"1 kg bag"},"skuId":"idli_rice_1kg","source":"search_variation","spinId":"dev-spin-idli_rice_1kg","version":1},"catalogueQuantity":{"fields":{"quantityDescription":"1 bag","variantName":"1 kg bag"},"skuId":"idli_rice_1kg","source":"search_variation","spinId":"dev-spin-idli_rice_1kg","version":1},"catalogueUnitPrice":{"amountPaise":8800,"currency":"INR","skuId":"idli_rice_1kg","source":"search_variation_explicit_unit_rate","spinId":"dev-spin-idli_rice_1kg","version":1},"label":"Idli rice · 1 kg bag","name":"Idli rice","occurrences":1,"price":88,"score":80,"skuId":"idli_rice_1kg","sources":["search"],"spinId":"dev-spin-idli_rice_1kg","variant":"1 kg bag"}""",
"""{"catalogueIngredients":{"fields":{"quantityDescription":"1 pack","title":"Raisins","variantName":"250 g pack"},"skuId":"raisins_250g","source":"search_variation","spinId":"dev-spin-raisins_250g","version":1},"catalogueQuantity":{"fields":{"quantityDescription":"1 pack","variantName":"250 g pack"},"skuId":"raisins_250g","source":"search_variation","spinId":"dev-spin-raisins_250g","version":1},"catalogueUnitPrice":{"amountPaise":9200,"currency":"INR","skuId":"raisins_250g","source":"search_variation_explicit_unit_rate","spinId":"dev-spin-raisins_250g","version":1},"label":"Raisins · 250 g pack","name":"Raisins","occurrences":1,"price":92,"score":80,"skuId":"raisins_250g","sources":["search"],"spinId":"dev-spin-raisins_250g","variant":"250 g pack"}"""
    )
    private fun readP01Card(json: String) = SwiggyMcpClient.parseRecommendationBatch(
        """{"results":[{"candidates":[$json]}]}""").single().candidates.single()

    @Test fun spentP01ExactTitleAndMetricOuterOwnMerchandiseIndependentlyOfPhysicalQuantity() {
        val items = spentP01Source().items
        assertEquals(listOf(Quantity.Weight(1000),Quantity.Weight(250)),items.map { it.quantity })
        val offers = spentP01Cards.map(::readP01Card)
        for ((i,item) in items.withIndex()) {
            val proof = requireNotNull(item.auditedIntent())
            val offer = offers[i]
            assertEquals("physical_total",proof.role)
            assertNull(proof.packaging)
            assertNull(proof.packAtom)
            assertEquals(listOf("1 kg bag","250 g pack")[i],offer.variant)
            assertEquals(listOf("1 bag","1 pack")[i],offer.catalogueQuantity?.fields?.quantityDescription)
            assertTrue("Exact SKU merchandise, irrespective of the quantity verdict",swiggyOwnsMerchandise(proof,offer))
        }
    }

    @Test fun spentP01QualificationAndCurrentSkuCannotBeBorrowedForIdentityOrListing() {
        val items = spentP01Source().items
        val offers = spentP01Cards.map(::readP01Card)
        for ((i,item) in items.withIndex()) {
            val original = offers[i]
            val raw = spentP01Cards[i]
            val title = listOf("Idli rice","Raisins")[i]
            val other = listOf("Idli rice flour","Chocolate-coated raisins")[i]
            val count = listOf("1 bag","1 pack")[i]
            val metric = listOf("1 kg bag","250 g pack")[i]
            val conflicts = listOf(
                readP01Card(raw.replace(title,other)),
                // Matching display/name on the parent cannot cure a different active variation title.
                readP01Card(raw.replace("\"title\":\"$title\"","\"title\":\"$other\"")),
                original.copy(skuId = "different-sku"),
                original.copy(catalogueIngredients = offers[1-i].catalogueIngredients),
                original.copy(catalogueQuantity = offers[1-i].catalogueQuantity),
                readP01Card(raw.replace("\"quantityDescription\":\"$count\"","\"quantityDescription\":\"1 bottle\"")),
                readP01Card(raw.replace("\"quantityDescription\":\"$count\"","\"quantityDescription\":\"2 packs\"")),
                readP01Card(raw.replace("\"quantityDescription\":\"$count\"","\"quantityDescription\":\"Net weight: 750 g\"")),
                original.copy(variant = metric.replaceFirst(if (i == 0) "1" else "250","750")),
            )
            conflicts.forEachIndexed { n,c ->
                assertFalse("conflicting packet $i/$n",swiggyOwnsMerchandise(requireNotNull(item.auditedIntent()),c))
                assertTrue("no unselected substitute from conflict $i/$n",swiggyProductReadingReviewOffers(item,Recommendations(listOf(c))).isEmpty())
            }
        }
    }

    @Test fun spentP01PackageReadingOffersOneListedUnitUntickedWithoutOrdinaryCartAuthority() {
        val prep = spentP01Source()
        val cards = spentP01Cards.map(::readP01Card)
        val checked = prep.items.mapIndexed { i,item -> assessSwiggyIntentQuantity(item,Recommendations(listOf(cards[i]))) }
        val lines = checked.mapIndexed { i,item ->
            val c = cards[i]
            val shelf = Recommendations(listOf(c))
            assertTrue(resolveSwiggyCartQuantity(item,c) is SwiggyCartQuantityResolution.Held)
            assertTrue(swiggyUsableCandidates(item,shelf).isEmpty())
            val reading = swiggyProductReadingReviewOffers(item,shelf).single()
            assertTrue(reading.belongsTo(item,c))
            assertEquals(1,reading.units)
            assertEquals(listOf(8800L,9200L)[i],c.catalogueUnitPrice?.takeIf { it.belongsTo(c) }?.amountPaise)
            SwiggyPackReviewLine(i,swiggyDisplayItem(item),listOf(reading.candidate),null,true,
                listOf(swiggyIdentityListing(c) + " — " + swiggyPackPriceLine(1,c,null)),listOf(reading.units),
                originalProductRequest=item.rawText,productReadings=listOf(reading))
        }
        val model = swiggyInlinePackReviewScreen(lines,{ _,_ -> error("This test does not choose anything") },{}, {})
        assertTrue(model.rows.all { !it.inlinePackChoices.single().selected })
        assertNull(model.primary)
        assertEquals("Add to cart",model.blockedPrimaryLabel)
        assertNull(SwiggyCartReviewRequest.build(checked,cards.indices.associateWith { cards[it] },emptySet(),prep.auditedBasket))
        // New synthetic sibling: two smaller packs are not the one same-size listed SKU.
        val small = readP01Card(spentP01Cards[1].replace("raisins_250g","small-raisins").replace("250 g pack","125 g pack"))
        assertTrue(swiggyProductReadingReviewOffers(checked[1],Recommendations(listOf(small))).isEmpty())
    }

    @Test fun explicitSameSkuNetMetricIsSeparateFromSpentP01PackageOnlyObservation() {
        val item = spentP01Source().items[1]
        // Separate positive control, not an observation on the saved reply.
        val net = readP01Card(spentP01Cards[1].replace("250 g pack","250 g").replace("1 pack","Net weight: 250 g"))
        assertTrue(net.hasExplicitNetMetric(GroceryPackMeasure.of(250.toBigDecimal(),"g")))
        val checked = assessSwiggyIntentQuantity(item,Recommendations(listOf(net)))
        assertTrue(swiggyOwnsMerchandise(requireNotNull(checked.auditedIntent()),net))
        assertEquals(SwiggyCartQuantityResolution.Exact(1),resolveSwiggyCartQuantity(checked,net))
    }

    @Test fun measuredPackNetStatementCannotDisagreeAcrossTwoViewsOfOneSellerField() {
        val source = "250 g of oats"
        val item = prepare(wireRows(source,listOf(Row("oats",250,"g","physical_total",
            source=source,quantityText="250")))).items.single()
        val key = "\"quantityDescription\":\"1 pack\""
        fun pack(field: String) = readP01Card(spentP01Cards[1].replace("Raisins","Oats").replace(key,"$key,\"packSize\":\"$field\""))
        val net = pack("Net weight: 250 g")
        val bare = pack("250 g")
        fun selected(c: RecommendationCandidate): Int? {
            val bound = assessSwiggyIntentQuantity(item, Recommendations(listOf(c)))
            return (resolveSwiggyCartQuantity(bound,c) as? SwiggyCartQuantityResolution.Exact)?.cartUnits
        }
        assertEquals(1,selected(net))
        for (conflict in listOf(net.copy(catalogueIngredients=bare.catalogueIngredients),
            bare.copy(catalogueIngredients=net.catalogueIngredients))) {
            assertNull("Copies of one seller field cannot disagree about its role",selected(conflict))
            assertTrue(swiggyProductReadingReviewOffers(assessSwiggyIntentQuantity(item,Recommendations(listOf(conflict))),
                Recommendations(listOf(conflict))).isEmpty())
        }
        for (outer in listOf("bottle","bag")) {
            val phrase = "500 ml porcelain jug"
            val jug = prepare(wireRows(phrase,listOf(Row("porcelain jug",500,"ml","physical_total",
                source=phrase,quantityText="500"))))
            val c = readP01Card(spentP01Cards[1].replace("Raisins","Porcelain Jug").replace("250 g pack","500 ml $outer")
                .replace(key,"\"quantityDescription\":\"1 $outer\",\"packSize\":\"Net volume: 500 ml\""))
            val bound = assessSwiggyIntentQuantity(jug.items.single(),Recommendations(listOf(c)))
            assertNull("The outer must not certify the product's own measurement",
                SwiggyCartReviewRequest.build(listOf(bound),mapOf(0 to c),emptySet(),jug.auditedBasket))
            if (outer == "bottle") assertTrue(swiggyProductReadingReviewOffers(bound,Recommendations(listOf(c))).isEmpty())
        }
    }
    @Test fun measuredUnbrandedNamesSurviveWholeReviewWithoutLosingPackCountsOrQualifiers() {
        val sources = listOf("two packs of plain dahi 250 g each", "three packs of gud 100 g each")
        val names = listOf("plain dahi", "gud")
        val counts = listOf(2, 3)
        val sizes = listOf(250, 100)
        val original = sources.joinToString(" and ")
        val wire = wireRows(original, sources.mapIndexed { i, source ->
            Row(names[i], counts[i], "pack", "retail_units", "pack", source = source,
                quantityText = source.substringBefore(' '), packValue = sizes[i], packUnit = "g", packText = sizes[i].toString())
        })
        val interpreted = GroceryIntentInterpretedReview.parse(wire, original)
        assertTrue("source holds: ${interpreted.holdReasons}", interpreted.holdReasons.isEmpty())
        val prep = interpreted.prepareForReview()
        prep.items.forEachIndexed { i, item ->
            val pack = requireNotNull(item.auditedIntent()?.packAtom)
            assertEquals(sources[i], pack.source)
            assertEquals(sizes[i].toString(), pack.source.substring(pack.startUtf16, pack.endUtf16))
        }
        fun sale(i: Int, sku: String, title: String, variant: String = "1 pack · ${sizes[i]} g") =
            candidate("shop-$i", title, variant, sku, CatalogueQuantityFields(variantName = variant))
        val right = listOf(sale(0, "curd", "Plain Curd"), sale(1, "jaggery", "Jaggery"))
        val lookalikes = listOf(listOf(sale(0, "dish", "Plain Curd Rice"), sale(0, "missing-modifier", "Curd"),
            sale(0, "wrong-size", "Plain Curd", "1 pack · 200 g"),
            sale(0, "uncertain", "Plain Curd").copy(catalogueBrandUncertain = true)), listOf(sale(1, "sweet", "Jaggery Candy"),
            sale(1, "multipack", "Jaggery", "2 packs · 100 g")))
        val shelves = right.indices.map { i -> SwiggyMcpClient.Recommendations(lookalikes[i] + right[i]) }
        val checked = prep.items.mapIndexed { i, item -> assessSwiggyIntentQuantity(item, shelves[i]) }
        val selected = checked.indices.associateWith { i ->
            val usable = swiggyUsableCandidates(checked[i], shelves[i])
            assertEquals("eligible row $i", listOf(right[i]), usable)
            usable.single()
        }
        val review = requireNotNull(SwiggyCartReviewRequest.build(checked, selected, emptySet(), prep.auditedBasket))
        assertEquals(listOf("curd" to 2, "jaggery" to 3), review.requestedItems.map { it.skuId to it.quantity })
        for (i in checked.indices) for (wrong in lookalikes[i]) {
            assertNull("direct review cannot substitute ${wrong.skuId}",
                SwiggyCartReviewRequest.build(checked, selected + (i to wrong), emptySet(), prep.auditedBasket))
        }
    }

    @Test fun aSingleTrailingEachStillCannotAssignOneSizeAcrossAJoinedList() {
        val a = "two packs of plain dahi"
        val b = "three packs of gud 100 g each"
        val first = Row("plain dahi", 2, "pack", "retail_units", "pack", source = a, quantityText = "two")
        val last = Row("gud", 3, "pack", "retail_units", "pack", source = b, quantityText = "three",
            packValue = 100, packUnit = "g", packText = "100")
        for (rows in listOf(listOf(first, last),
            listOf(first, last, last.copy(name = "atta", source = "four packs of atta 500 g each",
                quantity = 4, quantityText = "four", packValue = 500, packText = "500")))) {
            val original = rows.joinToString(" and ") { it.source }
            val parsed = GroceryIntentInterpretedReview.parse(wireRows(original, rows), original)
            assertTrue(parsed.holdReasons.any { it.rowIndex == 1 && it.code == GroceryIntentInterpretedHoldCode.UNSUPPORTED_CONTEXT })
            assertThrows(IntentNeedsReviewException::class.java) { parsed.prepareForReview() }
        }
    }
    @Test fun attributedPieceIdentityCannotDischargeAnIngredientObligation() {
        val original = "two 6-piece boxes of sugar-free mints"
        val sugar = IngredientPredicate(IngredientPredicateOperator.ABSENT, "sugar")
        val diet = Requirement("sugar-free", "ingredient", listOf(sugar))
        val seller = Requirement("boxes", "seller")
        val base = Row("sugar-free mints", 2, "count", "retail_units", "box", source = original, quantityText = "two",
            packValue = 6, packUnit = "piece", packText = "6")
        for ((claims, expected) in listOf(
            listOf(diet) to GroceryIntentInterpretedHoldCode.UNSUPPORTED_CONTEXT,
            listOf(seller, diet) to GroceryIntentInterpretedHoldCode.UNSUPPORTED_CONTEXT,
            listOf(seller) to GroceryIntentInterpretedHoldCode.UNSUPPORTED_PROPERTY,
            emptyList<Requirement>() to GroceryIntentInterpretedHoldCode.UNSUPPORTED_PROPERTY)) {
            val parsed = GroceryIntentInterpretedReview.parse(wireRows(original, listOf(base.copy(requirements = claims))), original)
            assertEquals(setOf(GroceryIntentInterpretedHoldReason(expected, 0)), parsed.holdReasons)
            assertThrows(IntentNeedsReviewException::class.java) { parsed.prepareForReview() }
        }
        for (name in listOf("mints", "sugar-free mints", "sugar free mints")) {
            for (claims in listOf(listOf(diet), listOf(seller, diet), listOf(seller), emptyList(),
                    listOf(Requirement("sugar-free", "seller")), listOf(diet.copy(predicates = listOf(
                        IngredientPredicate(IngredientPredicateOperator.NO_ADDITION, "sugar")))))) {
                // The attributed-pieces arm only owns seller spans, never ingredient claims.
                // A malformed wire may stop earlier, but cannot yield a preparation or any review request.
                val outcome = runCatching { prepare(wireRows(original, listOf(base.copy(name = name, requirements = claims)))) }
                assertTrue("$name /${claims.map { it.kind }}", outcome.exceptionOrNull().let {
                    it is IntentNeedsReviewException || it is IllegalArgumentException })
            }
        }
        val companion = "sugar-free gum"
        val list = "$original and $companion"
        val sparse = GroceryIntentInterpretedReview.parse(wireRows(list, listOf(base.copy(requirements = listOf(seller)),
            Row("gum", null, "unspecified", "unstated", source = companion, requirements = listOf(diet)))), list)
        assertTrue(GroceryIntentInterpretedHoldReason(GroceryIntentInterpretedHoldCode.UNSUPPORTED_PROPERTY, 0) in sparse.holdReasons)
        assertThrows(IntentNeedsReviewException::class.java) { sparse.prepareForReview() }
    }

    @Test fun mintReviewRequiresSourceBoundAbsenceAndFreshSameSkuIngredientProof() {
        val source = "sugar-free mints"
        val sugar = IngredientPredicate(IngredientPredicateOperator.ABSENT, "sugar")
        val typed = Requirement("sugar-free", "ingredient", listOf(sugar))
        val prep = prepare(wireRows(source, listOf(Row("mints", null, "unspecified", "unstated", requirements = listOf(typed)))))
        val item = prep.items.single()
        assertEquals(listOf(sugar), validatedIngredientPredicates(item))
        val good = candidate("mints", "Mints", sku = "sku").copy(
            catalogueIngredients = sellerTitleFixture("spin-mints", "sku", "Mints", detail = "Sugar-free"))
        val assessed = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(good)))
        assertTrue(isSwiggyCandidateAllowed(item, good))
        assertTrue(resolveSwiggyCartQuantity(assessed, good) is SwiggyCartQuantityResolution.Exact)
        assertTrue(SwiggyCartReviewRequest.build(listOf(assessed), mapOf(0 to good), emptySet(), prep.auditedBasket) != null)
        val noDiet = sellerTitleFixture("spin-mints", "sku", "Mints")
        val sizeOnly = candidate("mints", "Mints", "Box of 6 Pieces", "sku",
            CatalogueQuantityFields(variantName = "Box of 6 Pieces")).copy(subtitle = "₹20", suggested = true)
        for ((why, offer) in listOf(
            "price and verified count" to sizeOnly, "wrong ingredient on same SKU" to good.copy(
                catalogueIngredients = sellerTitleFixture("spin-mints","sku","Mints",detail = "No added sugar")),
            "conflicting field" to good.copy(subtitle = "contains sugar"), "missing evidence" to good.copy(catalogueIngredients = null),
            "false display claim" to good.copy(label = "Sugar-free Mints", catalogueIngredients = noDiet),
            "another SKU" to good.copy(skuId = "other"), "invalidated" to good.copy(catalogueIngredientsInvalid = true))) {
            assertFalse(why, isSwiggyCandidateAllowed(item, offer))
            val fresh = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(offer)))
            for (snapshot in listOf(assessed, fresh)) {
                assertTrue(why, resolveSwiggyCartQuantity(snapshot, offer) is SwiggyCartQuantityResolution.Held)
                assertNull(why, SwiggyCartReviewRequest.build(listOf(snapshot), mapOf(0 to offer), emptySet(), prep.auditedBasket))
            }
        }
        val altered = assessed.copy(rawText = "two 6-piece boxes of sugar-free mints")
        assertFalse(isSwiggyCandidateAllowed(altered, good))
        assertTrue(resolveSwiggyCartQuantity(altered, good) is SwiggyCartQuantityResolution.Held)
        assertNull(SwiggyCartReviewRequest.build(listOf(altered), mapOf(0 to good), emptySet(), prep.auditedBasket))
    }

    @Test fun catalogueBrandCannotReplaceDietaryEvidenceOnAnAcceptedSource() {
        val source = "sugar-free mints"
        val predicate = IngredientPredicate(IngredientPredicateOperator.ABSENT, "sugar")
        val requirement = Requirement("sugar-free", "ingredient", listOf(predicate))
        val prep = prepare(wireRows(source, listOf(Row("mints", null, "unspecified", "unstated",
            requirements = listOf(requirement)))))
        val item = prep.items.single()
        for (brandName in listOf("Northwind", "Other Foods")) {
            val brandOnly = candidate("mints", "Mints", sku = "sku-mints").copy(
                catalogueBrand = SwiggyMcpClient.CatalogueBrandEvidence(
                    brandName, "spin-mints", "sku-mints", "search_variation"))
            assertFalse("$brandName identity cannot assert absent sugar", isSwiggyCandidateAllowed(item, brandOnly))
            val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(brandOnly)))
            assertTrue(resolveSwiggyCartQuantity(checked, brandOnly) is SwiggyCartQuantityResolution.Held)
        }
    }

    @Test fun standardWeightsApplyToOneExactSourceGoodNotAnIngredientOrAnotherSize() {
        for (name in listOf("black tea", "brown rice", "white sugar")) {
            val source = "500 g $name"
            val item = prepare(wireRows(source, listOf(Row(name, 500, "g", "physical_total",
                source = source, quantityText = "500")))).items.single()
            fun accepted(title: String, size: String, note: String? = null): Boolean {
                val offer = candidate(name, title, size, "sku", CatalogueQuantityFields(variantName = size))
                    .copy(catalogueIngredients = sellerTitleFixture("spin-$name", "sku", title, size, detail = note))
                val row = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(offer)))
                return isSwiggyCandidateAllowed(row, offer) &&
                    resolveSwiggyCartQuantity(row, offer) is SwiggyCartQuantityResolution.Exact
            }
            assertTrue(name, accepted(name, "500 g"))
            assertFalse(name, accepted("$name scrub", "500 g"))
            assertFalse(name, accepted("snack with $name", "500 g"))
            assertFalse(name, accepted(name, "500 ml"))
            assertFalse(name, accepted(name, "300 g"))
            for (note in listOf("Yields 500 g", "Capacity: 500 g", "Per serving: 500 g", "Net weight: 250 g"))
                assertFalse("$name $note", accepted(name, "500 g", note))
        }
    }

    @Test fun sellerDisplayDividerOnlySeparatesAnIndependentlyBoundMakerFromTheWholeRequestedNoun() {
        for ((name, maker) in listOf("black tea" to "Hill Grove", "chana dal" to "Tata Sampann")) {
            val source = "500 g $name"
            val item = prepare(wireRows(source, listOf(Row(name, 500, "g", "physical_total",
                source = source, quantityText = "500")))).items.single()
            val spin = "spin-$name"
            fun listing(title: String, bound: String? = maker, sku: String = "sku", size: String = "500 g") =
                candidate(name, title, size, "sku", CatalogueQuantityFields(variantName = size)).copy(
                    catalogueBrand = bound?.let { SwiggyMcpClient.CatalogueBrandEvidence(it, spin, sku, "search_variation") })
            fun admitted(offer: RecommendationCandidate): Boolean {
                val assessed = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(offer)))
                return isSwiggyCandidateAllowed(assessed, offer) &&
                    resolveSwiggyCartQuantity(assessed, offer) == SwiggyCartQuantityResolution.Exact(1)
            }
            val title = "$maker - $name"
            val valid = listing(title)
            for (offer in listOf(listing(name, bound = null), listing("$maker $name"), valid))
                assertTrue(offer.label, admitted(offer))
            for (offer in listOf(listing(title, bound = null), listing(title, bound = "Different"),
                    listing(title, sku = "sibling"), valid.copy(catalogueBrandUncertain = true),
                    listing("$maker - - $name"), listing("$maker-$name"), listing("$maker - organic $name"),
                    listing("$maker - snack with $name"), listing("$maker - snack without $name"),
                    listing(title, size = "750 g"), valid.copy(catalogueIngredients = sellerTitleFixture(
                        spin, "sku", title, "500 g", extraTitle = "$maker - $name flour")),
                    valid.copy(catalogueIngredients = sellerTitleFixture(spin, "sku", title, "snack with $name"))))
                assertFalse(offer.label, admitted(offer))
        }
    }

    @Test fun sellerDisplayDividerCannotMakeAnIngredientClaimInTheMakerEvidenceForTheFood() {
        val source = "gluten-free mints"
        val predicate = IngredientPredicate(IngredientPredicateOperator.ABSENT, "gluten")
        val item = prepare(wireRows(source, listOf(Row("mints", null, "unspecified", "unstated",
            requirements = listOf(Requirement("gluten-free", "ingredient", listOf(predicate))))))).items.single()
        val brand = SwiggyMcpClient.CatalogueBrandEvidence("Gluten Free", "spin-mints", "sku-mints", "search_variation")
        for (title in listOf("Gluten Free Mints", "Gluten Free - Mints")) {
            val offer = candidate("mints", title, sku = "sku-mints").copy(catalogueBrand = brand)
            assertFalse(title, isSwiggyCandidateAllowed(item, offer))
            // The same maker may be compact in its isolated brand field and spaced on the title.
            assertFalse(swiggyTypedIngredientsMatch(item, offer.copy(catalogueBrand = brand.copy(name = "GlutenFree"))))
            val independent = offer.copy(catalogueIngredients = sellerTitleFixture(offer.spinId, brand.skuId, title, detail = "without gluten"))
            assertTrue("independent same-SKU claim: $title", isSwiggyCandidateAllowed(item, independent))
            assertFalse(swiggyTypedIngredientsMatch(item, independent.copy(catalogueBrand = brand.copy(skuId = "another-sku"))))
            assertFalse(swiggyTypedIngredientsMatch(item, independent.copy(catalogueBrandUncertain = true)))
            for (fields in listOf("without gluten" to "contains gluten", "contains gluten" to "without gluten")) {
                val conflict = independent.copy(catalogueIngredients =
                    sellerTitleFixture(offer.spinId, brand.skuId, title, variant = fields.first, detail = fields.second))
                assertFalse(swiggyTypedIngredientsMatch(item, conflict))
                assertFalse(isSwiggyCandidateAllowed(item, conflict))
            }
        }
    }

    @Test fun anItemSizeIsNotPermissionToSumSeveralSmallerItemsIntoAPhysicalTotal() {
        fun result(source: String, noun: String, amount: Int, unit: String, title: String, size: String,
                   label: String?, alter: (RecommendationCandidate) -> RecommendationCandidate = { it }):
                Pair<SwiggyCartQuantityResolution, Int?> {
            val prep = prepare(wireRows(source, listOf(Row(noun, amount, unit, "physical_total",
                source = source, quantityText = amount.toString()))))
            val sku = "unit"
            val fields = CatalogueQuantityFields(variantName = size, quantityDescription = label)
            val pick = alter(candidate(noun, title, size, sku, fields).copy(catalogueIngredients =
                sellerTitleFixture("spin-$noun", sku, title, size, detail = label)))
            val checked = assessSwiggyIntentQuantity(prep.items.single(), SwiggyMcpClient.Recommendations(listOf(pick)))
            return resolveSwiggyCartQuantity(checked, pick) to SwiggyCartReviewRequest.build(
                listOf(checked), mapOf(0 to pick), emptySet(), prep.auditedBasket)?.requestedItems?.single()?.quantity
        }
        // The bare source can mean a product of that size. Two smaller vessels do not meet it.
        for (amount in listOf(250, 500)) {
            val noSaleSize = result("$amount g of oats", "oats", amount, "g", "Oats", "250 g", null) { pick ->
                pick.copy(label = "Oats", variant = null, subtitle = "250 g",
                    catalogueQuantity = pick.catalogueQuantity!!.copy(fields = CatalogueQuantityFields(subTitle = "250 g")),
                    catalogueIngredients = sellerTitleFixture(pick.spinId, "unit", "Oats", detail = "250 g"))
            }
            assertTrue(noSaleSize.first is SwiggyCartQuantityResolution.Held)
            assertNull(noSaleSize.second)
        }
        fun jug(amount: Int, size: String = "1 l", detail: String = "Net volume: $size") =
            result("$amount litre porcelain jug", "porcelain jug", amount, "l", "Porcelain Jug", size, detail)
        fun dal(change: (RecommendationCandidate) -> RecommendationCandidate = { it }) =
            result("2 kg chana dal", "chana dal", 2, "kg", "Chana Dal", "1 kg", "Net weight: 1 kg", change)
        // The *same* scalar can be net contents, prepared yield, dose, or strength.
        // Repeating the variant does not create an independent statement about its role.
        for ((name, n, unit) in listOf(Triple("soup concentrate", 500, "ml"),
            Triple("liquid antacid", 5, "ml"), Triple("effervescent tablets", 1, "g"))) {
            val scalar = "$n $unit"
            val text = "$scalar of $name"
            val kind = if (unit == "g") "weight" else "volume"
            val wrongKind = if (unit == "g") "volume" else "weight"
            for (detail in listOf(null, scalar, "Prepared yield: $scalar", "Net $wrongKind: $scalar")) {
                val (resolution, requested) = result(text, name, n, unit, name, scalar, detail)
                assertTrue("$name: bare metric $detail: $resolution", resolution is SwiggyCartQuantityResolution.Held)
                assertNull("Ambiguous sale amount reached final request for $name", requested)
            }
            assertEquals("explicit same-SKU net contents: $name", 1,
                result(text, name, n, unit, name, scalar, "Net $kind: $scalar").second)
        }
        val held = listOf(jug(2), jug(2, detail = "Capacity: 1 l"), jug(2, size = "500 g"),
            result("1000 g stoneware bowl", "stoneware bowl", 1000, "g", "Stoneware Bowl", "500 g", "Net weight: 500 g"),
            result("1000 g stoneware bowl", "stoneware bowl", 1000, "g", "Stoneware Bowl", "500 g", "Tare weight: 500 g"),
            dal { it.copy(skuId = "stale") },
            dal { it.copy(catalogueIngredients = sellerTitleFixture(it.spinId, "unit", "Chana Dal", "1 kg",
                extraTitle = "Chana Dal Storage Canister")) },
            dal { it.copy(subtitle = "Capacity: 1 kg") })
        for ((resolution, count) in held) {
            assertTrue("the printed number is not a sale-contents basis: $resolution", resolution is SwiggyCartQuantityResolution.Held)
            assertNull(count)
        }
        assertEquals(SwiggyCartQuantityResolution.Exact(1) to 1, jug(1))
        assertEquals(SwiggyCartQuantityResolution.Exact(2) to 2, dal())
        assertEquals(SwiggyCartQuantityResolution.Exact(2) to 2,
            result("2 litre apple juice", "apple juice", 2, "l", "Apple Juice", "1 l", "Net volume: 1 l"))

        val halves = listOf("2 litre porcelain jug", "2 kg chana dal")
        val basket = prepare(wireRows(halves.joinToString(" and "), listOf(
            Row("porcelain jug", 2, "l", "physical_total", source = halves[0], quantityText = "2"),
            Row("chana dal", 2, "kg", "physical_total", source = halves[1], quantityText = "2"))))
        val offers = listOf(candidate("jug", "Porcelain Jug", "1 l", "vessel", CatalogueQuantityFields(variantName = "1 l")),
            candidate("dal", "Chana Dal", "1 kg", "pulse", CatalogueQuantityFields(variantName = "1 kg")))
        val checked = basket.items.mapIndexed { i, row -> assessSwiggyIntentQuantity(row, SwiggyMcpClient.Recommendations(listOf(offers[i]))) }
        assertEquals(SwiggyCartQuantityResolution.Exact(2), resolveSwiggyCartQuantity(checked[1], offers[1]))
        assertNull(SwiggyCartReviewRequest.build(checked, mapOf(0 to offers[0], 1 to offers[1]), emptySet(), basket.auditedBasket))
    }

    @Test fun aSingleAlphabeticNounSeparatorCannotRemoveOrReorderMerchandiseWords() {
        val source = "500 ml Nandini toned-milk"
        val row = Row("Nandini toned milk", 500, "ml", "physical_total", source = source, quantityText = "500")
        val item = prepare(wireRows(source, listOf(row))).items.single()
        assertEquals(source, item.rawText)
        val proof = requireNotNull(item.auditedIntent())
        assertEquals("Nandini toned-milk", proof.merchandise.merchantNoun)
        val offer = candidate(row.name, "Nandini toned milk", "500 ml", "sku",
            CatalogueQuantityFields(variantName = "500 ml"))
        val resolved = resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(item,
            SwiggyMcpClient.Recommendations(listOf(offer))), offer)
        assertEquals(SwiggyCartQuantityResolution.Exact(1), resolved)
        for (bad in listOf("Nandini milk", "Nandini tonedmilk", "Nandini milk toned", "Nandini-toned milk",
                "Nandini toned–milk", "Nandini toned--milk", "Nandini toned - milk", "Nandini toned-milk 2")) {
            assertFalse(bad, proof.merchandise.matchesSourceName(bad))
            assertTrue(bad, runCatching { prepare(wireRows(source, listOf(row.copy(name = bad)))) }.isFailure)
        }
        val diet = "500 ml unsweetened oat-milk"
        assertTrue(runCatching { prepare(wireRows(diet, listOf(row.copy(source = diet, name = "oat milk")))) }.isFailure)
    }

    @Test fun attributedPieceSizeOwnsTheNamedOuterButNeverManufacturesItsContents() {
        for ((text, row, seller) in listOf(
            Triple("one 8-count pack of candles", Row("candles", 1, "pack", "retail_units", "pack",
                quantityText = "one", packValue = 8, packUnit = "piece", packText = "8"), "Pack of 8 Pieces"),
            Triple("two 6-piece boxes of crayons", Row("crayons", 2, "pack", "retail_units", "box",
                quantityText = "two", packValue = 6, packUnit = "piece", packText = "6"), "Box of 6 Pieces"),
            Triple("a 6-count bunch of robusta bananas", Row("robusta bananas", 1, "pack", "retail_units", "bunch",
                quantityText = "a", packValue = 6, packUnit = "piece", packText = "6"), "Bunch of 6 Pieces"),
        )) {
            val item = prepare(wireRows(text, listOf(row))).items.single()
            fun offer(size: String?) = candidate(row.name, row.name, variant = size, sku = "sku",
                quantityFields = size?.let { CatalogueQuantityFields(variantName = it) })
            fun result(c: RecommendationCandidate) = resolveSwiggyCartQuantity(
                assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(c))), c)
            val good = offer(seller)
            val proposal = result(good)
            assertTrue("$text: $proposal", proposal is SwiggyCartQuantityResolution.RetailProposal)
            assertEquals(row.quantity!!.toInt(), (proposal as SwiggyCartQuantityResolution.RetailProposal).cartUnits)
            for (bad in listOf(offer(seller.replace(row.packText!!, "7")), good.copy(catalogueQuantity = null),
                good.copy(skuId = "sibling"), good.copy(variant = "7 pieces"),
                offer("${row.packText} pieces"), offer(seller.replaceBefore(" of ", "Tin")),
                good.copy(label = "unrelated accessory"), good.copy(subtitle = "bonus 1 piece"))) {
                assertTrue(text, result(bad) is SwiggyCartQuantityResolution.Held)
            }
        }
    }

    @Test fun attributedPieceRowsKeepSeparateOriginalAmountsAndCannotSaveAHeldSibling() {
        val first = Row("crayons", 2, "pack", "retail_units", "box", source = "two 6-piece boxes of crayons",
            quantityText = "two", packValue = 6, packUnit = "piece", packText = "6")
        val second = Row("candles", 1, "pack", "retail_units", "pack", source = "one 8-count pack of candles",
            quantityText = "one", packValue = 8, packUnit = "piece", packText = "8")
        val original = first.source + " and " + second.source
        val prepared = prepare(wireRows(original, listOf(first, second)))
        assertEquals(listOf(first.source, second.source), prepared.items.map { it.rawText })
        assertEquals(listOf("6", "8"), prepared.items.map { it.auditedIntent()?.packAtom?.atom })
        for (bad in listOf(first.copy(name = "candles"), first.copy(packValue = 8, packText = "6"),
            first.copy(auditIssues = listOf("shared_allocation")))) {
            assertTrue(runCatching { prepare(wireRows(original, listOf(bad, second))) }.isFailure)
        }
    }

    @Test fun attributedPiecesRetainBothLiteralSellerObligationsThroughReview() {
        val source = "a 6-count bunch of robusta bananas"
        val row = Row("robusta bananas", 1, "count", "retail_units", "bunch", source = source, quantityText = "a",
            packValue = 6, packUnit = "piece", packText = "6", requirements = listOf(Requirement("bunch","seller"), Requirement("robusta","seller")))
        val item = prepare(wireRows(source, listOf(row))).items.single()
        val req = requireNotNull(validatedSellerPropertyRequirement(item))
        assertEquals(listOf("bunch", "robusta"), req.requirements.map { it.text })
        val size = "Bunch of 6 Pieces"
        val offer = candidate("bananas", row.name, size, "sku", CatalogueQuantityFields(variantName = size))
        fun resolve(c: RecommendationCandidate) = resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(item,
            SwiggyMcpClient.Recommendations(listOf(c))), c)
        assertTrue(resolve(offer) is SwiggyCartQuantityResolution.Held)
        val ingredients = """{"version":1,"source":"search_variation","spinId":"spin-bananas","skuId":"sku","fields":{"title":"robusta bananas","variantName":"Bunch of 6 Pieces"}}"""
        val projection = """{"spinId":"spin-bananas","skuId":"sku","label":"robusta bananas","variant":"Bunch of 6 Pieces","subtitle":null,"catalogueIngredients":$ingredients}"""
        val ids = req.properties.joinToString(prefix="[", postfix="]") { JSONObject.quote(it) }
        val receipt = """{"policy":"seller-assessment-v3","snapshotFingerprint":"${"a".repeat(64)}","requirement":${payloadJson(req)},"candidate":$projection,"properties":$ids}"""
        val checked = offer.copy(sellerAssessment = SwiggySellerAssessment.parse(JsonParser(receipt).parseStrict(),
            JsonParser(projection).parseStrict() as JsonValue.Obj, req, offer))
        assertTrue(resolve(checked) is SwiggyCartQuantityResolution.RetailProposal)
        assertTrue(resolve(checked.copy(subtitle = "changed")) is SwiggyCartQuantityResolution.Held)
        for (bad in listOf("6-count","count bunch","of robusta","robust")) {
            assertTrue(bad, runCatching { prepare(wireRows(source, listOf(row.copy(requirements =
                listOf(Requirement(bad,"seller")))))) }.isFailure)
        }
    }

    @Test fun attributedPieceSizeRejectsSwappedCroppedOrUnownedAmountsAndNouns() {
        val row = Row("candles", 1, "pack", "retail_units", "pack", quantityText = "one",
            packValue = 8, packUnit = "piece", packText = "8")
        val valid = "one 8-count pack of candles"
        for ((text, claim) in listOf(
            valid to row.copy(quantity = 8, quantityText = "8", packValue = 1, packText = "one"),
            valid to row.copy(name = "matches"), valid to row.copy(role = "requested_pieces", unit = "piece"),
            valid to row.copy(packaging = "box"), valid to row.copy(packValue = null, packText = null, packUnit = "unspecified"),
            "one 8-9-count pack of candles" to row, "one 8-count packs of candles" to row,
            "one 8-count pack of candles or matches" to row, "one 8-count pack of scented candles" to row,
            "one 8-count pack of candles each" to row, "one 8-count pack of candles plus 8 more" to row,
            "one 8-count pack of candles if available" to row.copy(source = valid),
            "one 1-count pack of candles" to row.copy(packValue = 1, packText = "1"),
            "one 12-count tray of regular eggs" to row.copy(name = "regular eggs", packaging = null, packValue = 12, packText = "12"),
            "one 8-count cup of candles" to row.copy(packaging = "cup"),
            "one 8-count spray of candles" to row.copy(packaging = "spray"),
            "one 8-count pack of candle boxes" to row.copy(name = "candle boxes"),
            "one 8-count pack of candles" to row.copy(quantity = null, quantityText = null, unit = "unspecified", role = "unstated"),
            "one 8+2-count pack of candles" to row, "one 8–count pack of candles" to row,
        )) assertTrue("$text / ${claim.name}", runCatching { prepare(wireRows(text, listOf(claim))) }.isFailure)
    }

    @Test fun originalTamilAndKannadaMetricUnitsBindOneNounNotAnOrderOrPackRole() {
        for ((source, number) in listOf("250 ಗ್ರಾಂ oats" to "250", "௨௫௦ கிராம் oats" to "௨௫௦")) {
            val row = Row("oats", 250, "g", "physical_total", source = source, quantityText = number)
            val prepared = prepare(wireRows(source, listOf(row)))
            val item = prepared.items.single()
            val proof = requireNotNull(item.auditedIntent())
            assertEquals(Quantity.Weight(250), item.quantity)
            assertEquals("oats", proof.merchandise.merchantNoun)
            assertEquals(number, proof.amountAtoms().single().atom)
            assertEquals(source, proof.amountAtoms().single().source)
            for ((title, pack, expectedUnits) in listOf(Triple("Oats", "250 g", 1),
                Triple("Soap", "250 g", null), Triple("Oats", "400 g", null))) {
                val sku = candidate("shelf", title, sku = "item", variant = pack,
                    quantityFields = CatalogueQuantityFields(variantName = pack))
                val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(sku)))
                val cart = SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to sku), emptySet(), prepared.auditedBasket)
                assertEquals("$source; $title; $pack", expectedUnits, cart?.requestedItems?.single()?.quantity)
            }
            fun blocked(instruction: String, claim: Row = row) = assertTrue(instruction,
                runCatching { prepare(wireRows(instruction, listOf(claim))).items.isNotEmpty() }.getOrDefault(false).not())
            blocked(source, row.copy(name = "soap"))
            blocked(source, row.copy(quantity = 500))
            blocked(source, row.copy(unit = "ml"))
            for (condition in listOf("ಬೇಡ", "இல்லை", "ಇದ್ದರೆ", "இருந்தால்")) {
                blocked("$condition $source")
                blocked("$source $condition")
            }
            val perPack = "2 packs of oats, $number " + source.substringAfter(' ').substringBefore(' ') + " each"
            blocked(perPack, row.copy(source = perPack))
            blocked(perPack, row.copy(source = "$number " + source.substringAfter(' ').substringBefore(' ')))
            blocked("2 packs: $source each")
        }
    }

    @Test
    fun plainInterpretedRowsRequestKeyedMerchandiseAndNeverReuseALegacyResponse() {
        val rows = listOf("pears", "oats").map { Row(it, null, "unspecified", "unstated", source = it) }
        val items = prepare(wireRows("pears; oats", rows)).items
        fun fields(source: List<com.example.beta.automation.ParsedItem>? = items, offset: Int? = null,
                   window: List<com.example.beta.automation.ParsedItem> = source ?: items) =
            SwiggyMcpClient.recommendationBatchFields("store", window.map(::swiggyRecommendationQuery),
                window.map { it.strictMatchPhrase }, window.map { it.ingredientProvenance }, source, sourceOffset = offset)
        val strict = fields()
        assertEquals(true, strict.body["includeMerchandiseEvidence"])
        assertFalse(strict.body.containsKey("sellerProperties"))
        assertEquals(listOf(emptyList<Any>(), emptyList<Any>()), strict.body["ingredientPredicates"])
        val window = fields(offset = 1, window = items.takeLast(1))
        assertEquals(true, window.body["includeMerchandiseEvidence"])
        val plain = fields(source = null)
        assertFalse(plain.body.containsKey("includeMerchandiseEvidence"))
        val native = items.map { com.example.beta.automation.ParsedItem(it.rawText, it.query, strictMatchPhrase = it.strictMatchPhrase) }
        assertFalse(fields(native).body.containsKey("includeMerchandiseEvidence"))
        for (invalid in listOf(items.reversed(), items.take(1), listOf(items[0], native[1]),
            listOf(items[0], items[1].copy(query = "nuts")))) assertThrows(IllegalArgumentException::class.java) { fields(invalid) }
        assertThrows(IllegalArgumentException::class.java) { fields(offset = 1, window = items.take(1)) }
        val row = """{"query":"oats","ingredientPredicates":[],"candidates":[]}"""
        val old = """{"ingredientPredicateVersion":1,"results":[$row]}"""
        assertTrue(plain.parse(old).single().candidates.isEmpty())
        val prefix = """"merchandiseEvidenceVersion":"""
        fun reply(value: String) = old.replaceFirst("{", "{$prefix$value,")
        assertTrue(window.parse(reply("1")).single().candidates.isEmpty())
        for (bad in listOf(old, reply("true"), reply("\"1\""), reply("1.0"), reply("1e0"), reply("null"),
            reply("2"), reply("1,${prefix}1"), old.replace("\"candidates\":[]", "${prefix}1,\"candidates\":[]")))
            assertThrows(IllegalArgumentException::class.java) { window.parse(bad) }
        // Empty batches cannot simulate a supported server either.
        assertThrows(IllegalArgumentException::class.java) {
            SwiggyMcpClient.parseRecommendationBatch("""{"results":[]}""", expectMerchandiseEvidence = true)
        }
        assertTrue(SwiggyMcpClient.parseRecommendationBatch("""{"merchandiseEvidenceVersion":1,"results":[]}""",
            expectMerchandiseEvidence = true).isEmpty())
        // Even a correct version is not SKU authority.
        val unproved = window.parse(reply("1").replace("\"candidates\":[]",
            """"candidates":[{"spinId":"spin","skuId":"sku","label":"Oats","price":50,"available":true}]""")).single()
        assertEquals(1, unproved.candidates.size)
        assertTrue(swiggyUsableCandidates(assessSwiggyIntentQuantity(items.last(), unproved), unproved).isEmpty())
    }

    @Test
    fun merchandiseAuthorityCannotUseArbitraryPropertyRangesCropTheSourceOrDiscardAnEnforcedRestriction() {
        fun quote(text: String) = GroceryIntentReviewV2Quote(text, 0, text.length)
        fun source(raw: String, noun: String, end: Int = raw.length, obligations: List<SourceMerchandiseProperty> = emptyList()) =
            SourceMerchandise.compile(raw, quote(raw), end, noun, "unstated", null, null, null,
                GroceryIntentInterpretedAmounts(raw), obligations)
        val raw = quote("unsalted butter")
        val word = quote("unsalted")
        val seller = requireNotNull(SellerPropertyRequirement.fromSource("butter", raw, listOf(word)))
        val property = requireNotNull(SourceMerchandiseProperty.fromSource(raw, word, "seller", emptySet(), seller))
        val bound = requireNotNull(source(raw.text, "butter", obligations = listOf(property)))
        assertTrue(bound.belongsTo(raw.text, emptyList(), seller))
        assertFalse(bound.belongsTo(raw.text, emptyList(), null))
        assertNull(source("green butter", "butter", obligations = listOf(property)))
        assertNull(source("butter soap", "butter", end = "butter".length))
        val green = quote("green butter")
        val unsupported = requireNotNull(SellerPropertyRequirement.fromSource("butter", green, listOf(quote("green"))))
        assertNull(SourceMerchandiseProperty.fromSource(green, quote("green"), "seller", emptySet(), unsupported))
    }

    private fun dry(original: String, name: String, label: String, rowText: String = original,
                    form: String? = "packet", size: Int? = null, offeredSize: Int = size ?: 250,
                    count: Int = 2, token: String = "2", role: String = "retail_units"): String? {
        val prep = try {
            prepare(wireRows(original, listOf(Row(name, count, "count", role, form,
                source = rowText, quantityText = token, packValue = size, packText = size?.toString(),
                packUnit = if (size == null) "unspecified" else "g"))))
        } catch (_: IllegalArgumentException) { return null }
        val offer = candidate("stock", label, sku = "sku-$label", quantityFields =
            if (role == "requested_pieces") CatalogueQuantityFields(variantName = "1 piece")
            else CatalogueQuantityFields(variantName = "$offeredSize g", quantityDescription = form?.let { "1 $it" }))
        val rec = SwiggyMcpClient.Recommendations(listOf(offer))
        val item = assessSwiggyIntentQuantity(prep.items.single(), rec)
        val selected = swiggyUsableCandidates(item, rec).takeIf { it.isNotEmpty() }?.let {
            swiggyDefaultSuggestion(item, it, rec.suggested)
        } ?: return null
        return SwiggyCartReviewRequest.build(listOf(item), mapOf(0 to selected), emptySet(), prep.auditedBasket)
            ?.requestedItems?.single()?.takeIf { it.quantity == count }?.skuId
    }

    @Test
    fun unmarkedPurchaseCountCannotAuthorizeAnUnrelatedPartialOrExtendedSubject() {
        for (role in listOf("requested_pieces", "retail_units")) {
            for ((text, proposed, seller) in listOf(Triple("2 apples", "oranges", "oranges"),
                Triple("2 green apples", "apples", "apples"), Triple("two green apples", "green apples soap", "green apples soap"),
                Triple("one nutmeg", "nutmeg powder", "nutmeg powder"), Triple("green apples 2", "apples", "apples"),
                Triple("bottle openers 2", "openers", "openers"))) {
                val word = when { text.startsWith("one") -> "one"; text.startsWith("two") -> "two"; else -> "2" }
                assertNull(text, dry(text, proposed, seller, form = null, count = if (word == "one") 1 else 2,
                    token = word, role = role))
            }
            for ((text, noun) in listOf("2 green apples" to "green apples", "green apples 2" to "green apples",
                "2 aloo" to "potato", "2 red aloo" to "red potato")) {
                assertEquals(text, "sku-$noun", dry(text, noun, noun, form = null, role = role))
            }
            for (tail in listOf(" and kumquats", ", 3 garlic", " if cheap", " flour")) {
                assertNull(tail, dry("2 green apples$tail", "green apples", "green apples", "2 green apples",
                    form = null, role = role))
            }
        }
        assertNull(dry("2 green apples", "green apples", "green apples", form = "packet"))
        assertThrows(IllegalArgumentException::class.java) { prepare(wireRows("2 green apples", listOf(
            Row("oranges", null, "unspecified", "unstated", source = "2 green apples", packText = "2",
                packValue = 2, packUnit = "piece")))) }
    }

    @Test
    fun markedRequestQuoteCutDoesNotChangeTheOriginalSubjectOrAmounts() {
        fun row(quote: String, name: String = "green apples") =
            if ("500" in quote) Row(name, 500, "g", "physical_total", source = quote, quantityText = "500")
            else Row(name, null, "unspecified", "unstated", source = quote)
        for (frame in listOf("please get ", "Kindly buy ", "Could you please bring ", "Would you pick up ")) {
            for (item in listOf("green apples", "500 g green apples", "green apples 500 g")) {
                val original = frame + item
                for (quoted in listOf(original, original.substringAfter(' '), item)) {
                    val parsed = prepare(wireRows(original, listOf(row(quoted)))).items.single()
                    assertEquals(original, "green apples", parsed.query)
                    assertEquals(quoted, parsed.rawText)
                    assertEquals(if ("500" in quoted) 1 else 0, requireNotNull(parsed.auditedIntent()).amountAtoms().size)
                }
            }
        }
        for ((original, quote, proposed) in listOf(
            Triple("please get green apples", "please get green apples", "apples"),
            Triple("please get green apples", "please get green apples", "oranges"),
            Triple("please get green apples", "please get green apples", "green apples soap"),
            Triple("please get green apples and barley", "please get green apples", "green apples"),
            Triple("if cheap, please get green apples", "please get green apples", "green apples"),
            Triple("please do not get green apples", "please do not get green apples", "green apples"),
            Triple("please get buy green apples", "please get buy green apples", "green apples"),
            Triple("please get green apples without salt", "please get green apples without salt", "green apples"),
            Triple("please get green apples 500 g each", "please get green apples 500 g each", "green apples"),
            Triple("please get green apples", "lease get green apples", "green apples"),
        )) assertThrows(original, IllegalArgumentException::class.java) { prepare(wireRows(original, listOf(row(quote, proposed)))) }
        val overlap = "Please Get green apples"
        for (property in listOf("Please Get", "Get", "Get green")) {
            val uncertainMaker = row(overlap).copy(requirements = listOf(Requirement(property, "seller")))
            assertThrows(property, IllegalArgumentException::class.java) { prepare(wireRows(overlap, listOf(uncertainMaker))) }
        }
    }

    @Test
    fun everyProjectedNameRequiresOriginalMerchandiseEvenWithoutAnOrdinaryCount() {
        fun bare(name: String, quote: String, vararg requirements: Requirement) =
            Row(name, null, "unspecified", "unstated", source = quote, requirements = requirements.toList())
        fun assertHeld(source: String, row: Row) {
            assertThrows(source, IllegalArgumentException::class.java) { prepare(wireRows(source, listOf(row))) }
        }
        assertHeld("dark chocolate", bare("oranges", "dark chocolate"))
        assertHeld("green apples", bare("apples", "green apples"))
        assertHeld("nutmeg", bare("nutmeg powder", "nutmeg"))
        assertHeld("please green apples", bare("oranges", "green apples"))
        assertHeld("two green apples", bare("apples", "apples"))
        assertHeld("two green apples", bare("green apples", "green apples"))
        assertHeld("green apples", bare("apples", "green apples", Requirement("green", "seller")))
        assertHeld("barley flour", bare("barley", "barley"))
        assertHeld("green apples", bare("apples", "apples"))
        assertHeld("500 g green lentils", Row("oranges", 500, "g", "physical_total", quantityText = "500"))
        assertHeld("500 g green lentils", Row("lentils", 500, "g", "physical_total", quantityText = "500"))
        for (noun in listOf("green apples", "dark chocolate", "nutmeg")) {
            val projected = prepare(wireRows(noun, listOf(bare(noun, noun)))).items.single()
            assertEquals(noun, projected.query)
        }
    }

    @Test
    fun leadingMetricPartitiveProvesTotalNotPackSizeAndPreservesTheFullNoun() {
        data class Case(val source: String, val noun: String, val amount: Int, val unit: String, val total: Quantity)
        for ((source, noun, amount, unit, total) in listOf(
            Case("a kilo of atta", "atta", 1, "kg", Quantity.Weight(1000)),
            Case("250 grams of green lentils", "green lentils", 250, "g", Quantity.Weight(250)),
            Case("a litre of plain lassi", "plain lassi", 1, "l", Quantity.Volume(1000)),
            Case("500 ml of oat milk", "oat milk", 500, "ml", Quantity.Volume(500)),
        )) {
            val atom = source.substringBefore(' ')
            val row = Row(noun, amount, unit, "physical_total", quantityText = atom)
            val prep = prepare(wireRows(source, listOf(row)))
            assertEquals(source, total, prep.items.single().quantity)
            assertNull(SwiggyCartReviewRequest.build(prep.items, emptyMap(), emptySet(), prep.auditedBasket))
            for (switched in listOf(
                row.copy(name = "oranges"),
                Row(noun, null, "unspecified", "unstated", packValue = amount, packUnit = unit, packText = atom),
            )) assertThrows(source, IllegalArgumentException::class.java) { prepare(wireRows(source, listOf(switched))) }
        }
        val protected = "500 ml of sugar free syrup"
        assertThrows(IllegalArgumentException::class.java) {
            prepare(wireRows(protected, listOf(Row("syrup", 500, "ml", "physical_total", quantityText = "500"))))
        }
    }

    @Test
    fun countedRetailCannotShopAnotherNounOrDropAnOrderedQualifierEvenWhenBothModelsAgree() {
        assertNull(dry("2 packet barley", "doodh", "Doodh"))
        assertNull(dry("2 packet plain barley", "barley", "Barley"))
        for ((body, noun) in listOf("2 packets of barley" to "barley", "2 packets of plain barley" to "plain barley",
            "plain barley 2 packets" to "plain barley", "2 packet doodh" to "milk")) {
            val sku = "sku-$noun"
            assertEquals(body, sku, dry(body, noun, noun))
            assertEquals(body, sku, dry("$body chahiye", noun, noun))
            assertEquals(body, sku, dry("$body chahiye", noun, noun, body))
        }
        for (body in listOf("2 packets of plain barley", "plain barley 2 packets")) {
            assertNull(dry(body, "barley", "Barley"))
            assertNull(dry("$body chahiye", "barley", "Barley"))
        }
        assertNull(dry("2 packets of barley flour", "barley", "Barley", "2 packets of barley"))
        assertNull(dry("2 bottle openers", "openers", "Openers", form = "bottle"))
        assertNull(dry("2 red bottle openers", "openers", "Openers", form = "bottle"))
        val owned = "2 packets of barley"
        for (extra in listOf(" Rare herb.", " Murtava kernels.", " If cheap.", " Only 3.", " Try those.", " By dinner.")) {
            assertNull(dry("$owned.$extra", "barley", "Barley", owned))
        }
    }

    @Test
    fun measuredOuterReceiptMustStillOwnItsCompleteMerchandiseAtDryCart() {
        for (noun in listOf("plain barley", "green lentils")) {
            val head = noun.substringAfter(' ')
            for (source in listOf("2 200 g packets of $noun", "2 packets of 200 g $noun", "2 packets 200 g $noun")) {
                assertNull(source, dry(source, "doodh", "Doodh", size = 200))
                assertNull(source, dry(source, head, head, size = 200))
            }
            val exact = "2 200 g packets of $noun"
            assertEquals(exact, "sku-$noun", dry(exact, noun, noun, size = 200))
            assertNull(exact, dry(exact, noun, noun, size = 200, offeredSize = 250))
        }
    }

    @Test
    fun verifiedGreetingAndTerminalRequestComposeIndependentlyOfModelBoundaries() {
        val first = Row("lentils", 300, "g", "physical_total", source = "300 g lentils", quantityText = "300")
        val second = Row("barley", 2, "kg", "physical_total", source = "2 kg barley", quantityText = "2")
        for (greeting in listOf("Bhai, ", "Didi, ")) {
            val source = greeting + first.source + " aur " + second.source + " chahiye."
            for (last in listOf(second, second.copy(source = second.source + " chahiye."))) {
                val items = prepare(wireRows(source, listOf(first, last))).items
                assertEquals(listOf(Quantity.Weight(300), Quantity.Weight(2000)), items.map { it.quantity })
                assertEquals(listOf(first.source, last.source), items.map { it.rawText })
            }
            for (unsafe in listOf(
                source.replace(greeting, greeting + "only if available, "),
                source.replace(greeting, greeting + "nahi, "),
                source.replace(greeting, greeting + "sirf "),
                source.replace(" aur ", ", flour aur "),
                source.replace(" aur ", " aur Bhai, "),
                source.replace(" chahiye.", " nahi chahiye."),
                source.replace(" chahiye.", " aur tea chahiye."),
                source + " Tomorrow only.",
            )) assertThrows(unsafe, IllegalArgumentException::class.java) { prepare(wireRows(unsafe, listOf(first, second))) }
        }
    }

    @Test
    fun completePositiveRequestAtListEndKeepsTheOriginalRowsAndCannotHideAnotherItem() {
        val first = Row("coriander", 50, "g", "physical_total", source = "pachaas g coriander", quantityText = "pachaas")
        val last = Row("tea", 1, "kg", "physical_total", source = "one kg tea", quantityText = "one")
        fun prepared(join: String, tail: String, lastRow: Row = last) =
            prepare(wireRows(first.source + join + lastRow.source + tail, listOf(first, lastRow)))
        for ((join, tail) in listOf(" aur " to " chahiye.", ", " to " chaahiye!", " and " to " please.")) {
            val basket = prepared(join, tail)
            assertEquals(listOf(first.source, last.source), basket.items.map { it.rawText })
            assertEquals(listOf(Quantity.Weight(50), Quantity.Weight(1000)), basket.items.map { it.quantity })
        }
        val inside = prepared(" aur ", "", last.copy(source = "one kg tea chahiye."))
        assertEquals("one kg tea chahiye.", inside.items.last().rawText)
        assertEquals(Quantity.Weight(1000), inside.items.last().quantity)
        for (tail in listOf(" nahi chahiye.", " aur filter chahiye.", " if cheap chahiye.", "bags chahiye.")) {
            assertThrows(tail, IllegalArgumentException::class.java) { prepared(" aur ", tail) }
        }
        for (crop in listOf("one kg tea nahi", "one kg tea aur filter", "one kg tea only if cheap", "one kg tea filter")) {
            assertThrows(crop, IllegalArgumentException::class.java) { prepared(" aur ", " chahiye.", last.copy(source = crop)) }
            assertThrows(crop, IllegalArgumentException::class.java) { prepared(" aur ", "", last.copy(source = "$crop chahiye.")) }
        }
        assertThrows(IllegalArgumentException::class.java) { prepared(", mystery item, ", " chahiye.") }
        assertThrows(IllegalArgumentException::class.java) { prepared(" aur ", " chahiye.", last.copy(auditIssues = listOf("binding"))) }
    }

    @Test
    fun pluralOuterSizeCannotBorrowAuthorityFromPunctuationOrWordOrder() {
        val row = Row("milk", 2, "count", "retail_units", "bottle",
            quantityText = "2", packText = "100", packValue = 100, packUnit = "ml")
        for (source in listOf("2 bottles of milk 100 ml", "2 bottles of milk; 100 ml",
            "2 bottles of milk (100 ml)", "milk 100 ml, 2 bottles", "milk 100 ml 2 bottles",
            "2 bottles of milk per 100 ml", "milk 2 bottles 100 ml altogether",
            "2 bottles of 100 ml milk", "2 bottles of milk of 100 ml",
            "2 bottles of milk, up to 100 ml per bottle")) {
            assertThrows(source, IllegalArgumentException::class.java) { prepare(wireRows(source, listOf(row))) }
        }
        for (source in listOf("2 bottles of milk, 100 ml each", "2 bottles of milk 100 ml each",
            "milk 2 bottles 100 ml per bottle", "2 milk bottles 100 ml each", "2 100 ml bottles of milk")) {
            assertEquals(source, Quantity.Count(2), prepare(wireRows(source, listOf(row))).items.single().quantity)
        }
        val conventional = Row("paneer", 2, "count", "retail_units", "block", quantityText = "two",
            packText = "200", packValue = 200, packUnit = "g")
        assertEquals(Quantity.Count(2),
            prepare(wireRows("two 200g blocks of paneer", listOf(conventional))).items.single().quantity)
    }

    @Test
    fun repeatedDisplayContainerAndSeparateFormDescribeTheSameMeasuredOrder() {
        for ((noun, plural, form) in listOf(Triple("flour", "bags", "bag"), Triple("yogurt", "tubs", "tub"),
            Triple("tea", "packets", "packet"), Triple("plain curd", "tubs", "tub"))) {
            val source = "two 100 g $noun $plural"
            val row = Row(noun, 2, "count", "retail_units", form, quantityText = "two",
                packValue = 100, packUnit = "g", packText = "100")
            fun item(name: String) = prepare(wireRows(source, listOf(row.copy(name = name)))).items.single()
            val base = item(noun)
            val repeated = item("$noun $plural")
            assertEquals(base.query, repeated.query)
            assertEquals(base.strictMatchPhrase, repeated.strictMatchPhrase)
            assertEquals(base.quantity, repeated.quantity)
            assertEquals(form, repeated.auditedIntent()!!.packaging)
            assertEquals(noun, repeated.auditedIntent()!!.merchandise.merchantNoun)
            assertEquals(listOf("two", "100"), repeated.auditedIntent()!!.amountAtoms().map { it.atom })
            for (bad in listOf("$noun cartons", "$noun $plural $plural", "other $plural", "$noun $plural of syrup")) {
                assertThrows(bad, IllegalArgumentException::class.java) { item(bad) }
            }
            assertThrows(IllegalArgumentException::class.java) {
                prepare(wireRows(source, listOf(row.copy(name = "$noun $plural", packaging = "box"))))
            }
            if (noun == "plain curd") assertThrows(IllegalArgumentException::class.java) { item("curd tubs") }
        }
    }

    @Test
    fun terminalNamedRetailMeasureKeepsBothOriginalAmountsAndThePurchasedOuter() {
        fun check(text: String, name: String, word: String, count: Int, form: String, amount: Int, unit: String) {
            val row = Row(name, count, "count", "retail_units", form,
                quantityText = word, packValue = amount, packUnit = unit, packText = amount.toString())
            val item = prepare(wireRows(text, listOf(row))).items.single()
            assertEquals(text, Quantity.Count(count), item.quantity)
            assertTrue(text, item.retailPackCount)
            val receipt = item.auditedIntent()!!
            assertEquals(text, form, receipt.packaging)
            assertEquals(text, listOf(word, amount.toString()), receipt.amountAtoms().map { it.atom })
            for (atom in receipt.amountAtoms()) assertEquals(text.indexOf(atom.atom), atom.startUtf16)
            assertEquals(text, unit, receipt.packAtom!!.unit)
        }
        check("rice flour ondu packet, 500 g.", "rice flour", "ondu", 1, "packet", 500, "g")
        check("Rose water eradu bottles, 100 ml each.", "Rose water", "eradu", 2, "bottle", 100, "ml")
        check("tamarind ondu packet, 200 g.", "tamarind", "ondu", 1, "packet", 200, "g")
        check("one jar of jam, 200 g", "jam", "one", 1, "jar", 200, "g")
        check("two bottles of rose water, 100 ml each", "rose water", "two", 2, "bottle", 100, "ml")
        check("dish soap two pouches, 125 ml per pouch", "dish soap", "two", 2, "pouch", 125, "ml")
    }

    @Test
    fun terminalNamedRetailMeasureDoesNotInventEachOrBorrowAnotherItemsSize() {
        val row = Row("rose water", 2, "count", "retail_units", "bottle", quantityText = "two",
            packValue = 100, packUnit = "ml", packText = "100")
        fun reject(text: String, proposed: Row = row) {
            assertThrows(text, IllegalArgumentException::class.java) { prepare(wireRows(text, listOf(proposed))) }
        }
        for (text in listOf("rose water two bottles, 100 ml", "two bottles of rose water, 100 ml",
            "two bottles of rose water, 100 ml total", "rose water two bottles, 100 ml between both",
            "rose water two bottles, 100 ml per serving", "rose water two bottles, 100 ml per carton",
            "rose water two bottles, 100 ml per bottles", "rose water two bottles, 100 ml each or 125 ml",
            "rose water two bottles, under 100 ml each", "rose water two bottles, 100 ml protein each",
            "rose water two bottles, 100 ml each for 3 people")) reject(text)
        val good = "rose water two bottles, 100 ml each"
        reject(good, row.copy(packaging = "jar"))
        reject(good, row.copy(role = "requested_pieces"))
        reject(good, row.copy(name = "perfume"))
        reject("$good only if available", row.copy(source = good))
        val previous = Row("jam", 1, "count", "retail_units", "jar", source = "one jar of jam", quantityText = "one")
        val shared = "one jar of jam and $good"
        assertThrows(shared, IllegalArgumentException::class.java) {
            prepare(wireRows(shared, listOf(previous, row.copy(source = good))))
        }
    }

    @Test
    fun scopedCardinalsKeepLiteralAmountDimensionsAndNamedOuterRole() {
        fun check(source: String, row: Row, expected: Quantity) {
            val item = prepare(wireRows(source, listOf(row))).items.single()
            assertEquals(source, expected, item.quantity)
            val bound = item.auditedIntent()!!.amountAtoms().first()
            assertEquals(row.quantityText, bound.atom)
            assertEquals(source.indexOf(bound.atom), bound.startUtf16)
            assertEquals(row.role == "retail_units", item.retailPackCount)
        }
        for ((word, value) in mapOf("bees" to 20, "tees" to 30, "chalis" to 40, "chaalis" to 40,
            "pachas" to 50, "pachaas" to 50, "assi" to 80, "nabbe" to 90)) {
            check("Daalchini powder $word gram", Row("Daalchini powder", value, "g", "physical_total", quantityText = word), Quantity.Weight(value))
            assertNull(parseIntentCorrectionAmount(word)) // never a global fallback for pieces or packs
        }
        check("pachaas gram turmeric", Row("turmeric", 50, "g", "physical_total", quantityText = "pachaas"), Quantity.Weight(50))
        check("ondu litre milk", Row("milk", 1, "l", "physical_total", quantityText = "ondu"), Quantity.Volume(1000))
        check("eradu bottles of milk", Row("milk", 2, "count", "retail_units", "bottle", quantityText = "eradu"), Quantity.Count(2))
        check("juice eradu bottles", Row("juice", 2, "pack", "retail_units", "bottle", quantityText = "eradu"), Quantity.Count(2))
        check("salt crackers 150 g ond packet", Row("salt crackers", 1, "count", "retail_units", "packet",
            quantityText = "ond", packValue = 150, packUnit = "g", packText = "150"), Quantity.Count(1))
    }

    @Test
    fun scopedCardinalsCannotBeDroppedConvertedOrBorrowed() {
        fun rejected(original: String, row: Row) {
            assertThrows(original, IllegalArgumentException::class.java) { prepare(wireRows(original, listOf(row))) }
        }
        val metric = Row("rice", 50, "g", "physical_total", quantityText = "pachaas")
        for (source in listOf("rice with pachaas g protein", "pachaas g per serving rice", "rice under pachaas g",
            "rice pachaas grams per litre", "rice sawa pachaas g", "rice pachaas-gram", "rice pachaas a gram",
            "rice pachaas\ngram", "rice pachaas ml", "rice pachaas g to nabbe g")) rejected(source, metric)
        rejected("under pachaas g rice", metric.copy(source = "pachaas g rice"))
        rejected("pachaas g rice with protein", metric.copy(source = "pachaas g rice"))
        rejected("rice pachaas g", metric.copy(quantity = 5))
        rejected("rice pachaas g", metric.copy(quantity = null, unit = "unspecified", role = "unstated",
            quantityText = null, packValue = 50, packUnit = "g", packText = "pachaas"))
        val retail = Row("milk", 2, "count", "retail_units", "bottle", quantityText = "eradu")
        rejected("eradu bottles of milk", retail.copy(role = "requested_pieces"))
        rejected("eradu bottles of milk", retail.copy(packaging = "jar"))
        rejected("eradu bottle caps", retail.copy(name = "caps"))
        rejected("milk eradu kilograms", retail)
        rejected("milk eradu metres", retail)
        rejected("milk eradu bottles", retail.copy(quantity = null, unit = "unspecified", role = "unstated", quantityText = null))
        rejected("eradu bottles of milk", Row("milk", null, "unspecified", "unstated", source = "milk"))
        rejected("bees wax", Row("wax", 20, "piece", "requested_pieces", quantityText = "bees"))
        rejected("pachaas bottles of milk", retail.copy(quantity = 50, quantityText = "pachaas"))
        assertFalse(ScopedInterpretedCardinal.hasUnboundWord("pond condenser"))
    }

    @Test fun nativeCardinalsKeepTheirExactSourceNounFormPositionAndMetric() {
        fun proof(source:String, row:Row) = prepare(wireRows(source,listOf(row))).items.single()
        for ((word,value) in listOf("ஒரு" to 1,"ஒன்று" to 1,"இரண்டு" to 2,"மூன்று" to 3,"நான்கு" to 4,
            "ஐந்து" to 5,"ஆறு" to 6,"ஏழு" to 7,"எட்டு" to 8,"ஒன்பது" to 9,"பத்து" to 10,
            "ಒಂದು" to 1,"ಎರಡು" to 2,"ಮೂರು" to 3,"ನಾಲ್ಕು" to 4,"ಐದು" to 5,"ಆರು" to 6,
            "ಏಳು" to 7,"ಎಂಟು" to 8,"ಒಂಬತ್ತು" to 9,"ಹತ್ತು" to 10)) {
            val unit = if (word.first().code in 0x0c80..0x0cff) "ಕಿಲೋ" else "கிலோ"
            val item = proof("$word $unit oats",Row("oats",value,"kg","physical_total",quantityText=word))
            assertEquals(Quantity.Weight(value*1000),item.quantity)
            assertEquals("oats",item.auditedIntent()?.merchandise?.merchantNoun)
            assertNull(parseIntentCorrectionAmount(word))
        }
        for ((source,word,form) in listOf(Triple("oats 500 கிராம் ஒரு pack","ஒரு","pack"),
            Triple("oats 500 ಗ್ರಾಂ ಪ್ಯಾಕ್ ಒಂದು","ಒಂದು","pack"), Triple("oats 500 ಗ್ರಾಂ ಒಂದು ಪೌಚ್","ಒಂದು","pouch"),
            Triple("oats 500 ಗ್ರಾಂ ಚೀಲ ಒಂದು","ಒಂದು","bag"),
            Triple("oats 500 ಗ್ರಾಂ ಕಪ್ ಒಂದು","ಒಂದು","cup"), Triple("oats 500 கிராம் பாக்கெட் ஒன்று","ஒன்று","packet"),
            Triple("oats 500 கிராம் ஒரு பை","ஒரு","bag"), Triple("oats 500 g packet ஒன்று","ஒன்று","packet"))) {
            val item=proof(source,Row("oats",1,"pack","retail_units",form,quantityText=word,packValue=500,packUnit="g",packText="500"))
            assertEquals(source,Quantity.Count(1),item.quantity)
            assertEquals(source,"oats",item.auditedIntent()?.merchandise?.merchantNoun)
        }
        val nakedHolds = mutableListOf<String>()
        for ((source,word,form) in listOf(Triple("oats packets இரண்டு","இரண்டு","packet"),
            Triple("oats ಎರಡು packets","ಎರಡು","packet"), Triple("oats ಪ್ಯಾಕ್ ಎರಡು","ಎರಡು","pack"),
            Triple("oats ಎರಡು ಪ್ಯಾಕ್","ಎರಡು","pack"))) {
            val prepared=GroceryIntentInterpretedReview.parse(wireRows(source,listOf(
                Row("oats",2,"pack","retail_units",form,quantityText=word))),source)
            if (prepared.holdReasons.isNotEmpty()) nakedHolds += "$source: ${prepared.holdReasons.map { it.code }}"
            else assertEquals(source,Quantity.Count(2),prepared.prepareForReview().items.single().quantity)
        }
        val physical=prepare(wireRows("ಎರಡು ಕಿಲೋ oats",listOf(
            Row("oats",2,"kg","physical_total",quantityText="ಎರಡು"))))
        assertSkuReview(physical,variation("Oats","500 g"),4)
        assertSkuReview(physical,variation("Oats","750 g"),null)
        assertTrue(nakedHolds.joinToString("\n"),nakedHolds.isEmpty())
    }

    @Test fun sourceValidatedNativePackCountsSurviveCatalogueTitleCheckAndPriceTheCorrectTwoSkuReview() {
        val rows = listOf("Toor dal" to 500, "green beans" to 250).map { (name, grams) ->
            Row(name, 1, "count", "retail_units", "pack", source = "$name $grams ಗ್ರಾಂ ಒಂದು ಪ್ಯಾಕ್",
                quantityText = "ಒಂದು", packValue = grams, packUnit = "g", packText = "$grams")
        }
        val prep = prepare(wireRows(rows.joinToString(", ") { it.source }, rows))
        // The synthetic merchant supplies both facts on the identical variation. The price
        // lookup below uses the selected variation's keys, never the shopper's query/name.
        val stock = rows.mapIndexed { i, r ->
            val size = "${r.packValue} g"
            val variant = "1 pack · $size"
            candidate("native-$i", r.name, variant = variant, sku = "stock-$i",
                quantityFields = CatalogueQuantityFields(variantName = variant, packSize = size))
        }
        val unitPrices = mapOf((stock[0].spinId to stock[0].skuId) to 88, (stock[1].spinId to stock[1].skuId) to 34)
        val recs = stock.map { SwiggyMcpClient.Recommendations(listOf(it)) }
        val checked = prep.items.mapIndexed { i, item -> assessSwiggyIntentQuantity(item, recs[i]) }
        val selected = checked.mapIndexed { i, item ->
            val usable = swiggyUsableCandidates(item, recs[i])
            assertEquals("Expected one quantity-checked seller variation for row $i", 1, usable.size)
            i to usable.single()
        }.toMap()
        val basket = requireNotNull(SwiggyCartReviewRequest.build(checked, selected, emptySet(), prep.auditedBasket))
        assertEquals(listOf("stock-0" to 1, "stock-1" to 1), basket.requestedItems.map { it.skuId to it.quantity })
        assertEquals(122, basket.requestedItems.sumOf { it.quantity * unitPrices.getValue(it.spinId to it.skuId) })

        // Comparison-only path: a native word as an actual adjacent number in a *product title*
        // still vetoes a forced selection. It cannot be treated as another spelling of "buy one".
        val conflicted = candidate("brand", "ಒಂದು ಪ್ಯಾಕ್ Toor dal", sku = "numeric-title",
            quantityFields = CatalogueQuantityFields(packSize = "500 g", quantityDescription = "1 pack"))
        val wrong = assessSwiggyIntentQuantity(prep.items[0], SwiggyMcpClient.Recommendations(listOf(conflicted)))
        assertEquals("numeric_product_quantity_ambiguous", wrong.intentQuantityCatalogueCheck?.issue)
        assertNull(SwiggyCartReviewRequest.build(listOf(wrong, checked[1]), mapOf(0 to conflicted, 1 to stock[1]),
            emptySet(), prep.auditedBasket))
    }

    @Test fun privateNativeAtomCannotBeForgedCroppedOrHandedToTheLegacyQuantityPath() {
        val source = "Toor dal 500 ಗ್ರಾಂ ಒಂದು ಪ್ಯಾಕ್"
        val row = Row("Toor dal", 1, "count", "retail_units", "pack", source = source, quantityText = "ಒಂದು",
            packValue = 500, packUnit = "g", packText = "500")
        val prep = prepare(wireRows(source, listOf(row)))
        val item = prep.items.single()
        val p = requireNotNull(item.intentQuantityProvenance)
        val atom = requireNotNull(item.auditedIntent()).amountAtoms().first()
        val offer = candidate("native", row.name, sku = "sku",
            quantityFields = CatalogueQuantityFields(packSize = "500 g", quantityDescription = "1 pack"))
        for (invalid in listOf(p.copy(local = atom.copy(startUtf16 = atom.startUtf16 + 1)),
            p.copy(local = atom.copy(value = java.math.BigDecimal.TEN)), p.copy(audited = null))) {
            val changed = item.copy(intentQuantityProvenance = invalid)
            val rec = SwiggyMcpClient.Recommendations(listOf(offer))
            val checked = assessSwiggyIntentQuantity(changed, rec)
            assertTrue(swiggyUsableCandidates(checked, rec).isEmpty())
            assertNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to offer), emptySet(), prep.auditedBasket))
        }
        assertThrows(IllegalArgumentException::class.java) {
            intentQuantityIdentityConflict(source, atom.startUtf16, atom.endUtf16, atom.value, atom.unit, row.name)
        }
    }

    @Test fun packedFoodCutIsARequiredPartOfTheNameNeverThePurchaseCount() {
        fun row(name: String, literal: String = name, suffix: String = "100 கிராம் ஒரு pack",
                properties: List<String> = listOf(literal.substringAfterLast(' '))) =
            Row(name, 1, "count", "retail_units", "pack", source="$literal $suffix", quantityText="ஒரு",
                packValue=100, packUnit="g", packText="100", requirements=properties.map { Requirement(it,"seller") })
        fun project(r: Row) = prepare(wireRows(r.source,listOf(r)))
        for (full in listOf("cheese slices", "mango pieces")) {
            val p = project(row(full))
            val item = p.items.single()
            assertEquals(Quantity.Count(1), item.quantity)
            assertEquals(full, item.auditedIntent()!!.merchandise.merchantNoun)
            assertEquals(listOf(full.substringAfterLast(' ')), validatedSellerPropertyRequirement(item)!!.requirements.map { it.text })
            // An accepted source is not an accepted SKU: no independent seller attestation.
            assertSkuReview(p, variation(full, "1 pack · 100 g"), null)
            assertSkuReview(p, variation(full.substringBeforeLast(' '), "1 pack · 100 g"), null)
        }
        for (bad in listOf(row("cheese slices", properties=emptyList()), row("cheese", literal="cheese slices"),
            row("cheese slices", properties=listOf("pack")), row("protein pieces"),
            row("cheese slices", suffix="100 கிராம் per serving ஒரு pack"),
            row("mango pieces", suffix="100 கிராம் each ஒரு pack"))) {
            val accepted = runCatching { project(bad).items.isNotEmpty() }.getOrDefault(false)
            assertFalse(bad.source, accepted)
        }
    }

    @Test fun privateNativeCardinalsNeverLicenseCroppedCompoundsOmittedAmountsOrChangedForm() {
        fun denied(source:String,row:Row) = assertThrows(source,IllegalArgumentException::class.java) {
            prepare(wireRows(source,listOf(row)))
        }
        for ((prefix,word,unit) in listOf(Triple("இருபத்து ","ஐந்து","கிராம்"),Triple("ಇಪ್ಪತ್ತು ","ಐದು","ಗ್ರಾಂ"))) {
            val short = "$word $unit oats"
            val row = Row("oats",5,"g","physical_total",quantityText=word)
            denied(prefix+short,row.copy(source=short)); denied(prefix+short,row)
            for (bad in listOf("x$short","x\u200d$short",word+"\u0301 $unit oats",word+"\u200c $unit oats"))
                denied(bad,row)
            denied("if fresh, $short",row.copy(source=short))
        }
        val source="oats 500 ಗ್ರಾಂ ಪ್ಯಾಕ್ ಒಂದು"
        val row=Row("oats",1,"pack","retail_units","pack",quantityText="ಒಂದು",packValue=500,packUnit="g",packText="500")
        denied(source,row.copy(name="rice")); denied(source,row.copy(packaging="cup"))
        denied(source,row.copy(packValue=null,packUnit="unspecified",packText=null))
        denied(source+" rice",row); denied(source+" ಮಾತ್ರ",row.copy(source=source))
        denied(source.replace("ಪ್ಯಾಕ್","ಕಪ್"),row)
        denied(source.replace("ಪ್ಯಾಕ್","ಪ್ಯಾಕ್\u200d"),row)
        denied(source.replace("ಒಂದು","ಒಂದೇ"),row)
        denied(source.replace("oats","ಓಟ್ಸ್"),row) // no unproved translation
        denied("oats 500 ಗ್ರಾಂ ಎರಡು packs",row.copy(quantity=2,quantityText="ಎರಡು"))
        denied("ಎರಡು ಕಿಲೋ rice bowl",Row("rice",2,"kg","physical_total",quantityText="ಎರಡು"))
        denied("ಎರಡು ಕಿಲೋ water bottle",Row("water bottle",2,"kg","physical_total",quantityText="ಎರಡು"))
        denied("ಎರಡು ಕಿಲೋ unsalted oats",Row("oats",2,"kg","physical_total",quantityText="ಎರಡು"))
        denied("oats ನಾಲ್ಕು apples in bag",Row("oats",4,"count","retail_units","bag",quantityText="ನಾಲ್ಕು"))
    }

    @Test fun wholeGroceryNounCanBeMeasuredButNotBorrowedFromNutritionOrDietText() {
        val failures = mutableListOf<String>()
        for (noun in listOf("sugar","salt")) {
            val source="$noun 500 கிராம் ஒரு pack"
            val row=Row(noun,1,"pack","retail_units","pack",quantityText="ஒரு",packValue=500,packUnit="g",packText="500")
            val parsed=GroceryIntentInterpretedReview.parse(wireRows(source,listOf(row)),source)
            if (parsed.holdReasons.isNotEmpty()) failures += "$source: ${parsed.holdReasons.map { it.code }}"
            else assertEquals(noun,parsed.prepareForReview().items.single().auditedIntent()?.merchandise?.merchantNoun)
            for (invalid in listOf("without $source","oats contains $source","no added $source",
                "per serving $source","$source each serving","$source with milk")) {
                assertThrows(invalid,IllegalArgumentException::class.java) { prepare(wireRows(invalid,listOf(row))) }
            }
            assertThrows(IllegalArgumentException::class.java) { prepare(wireRows(source,listOf(row.copy(name="oats")))) }
        }
        assertTrue(failures.joinToString("\n"),failures.isEmpty())
    }

    @Test
    fun neutralCountPackagingMustBeOwnedByCompleteOriginalSource() {
        data class Case(val source: String, val product: String, val canonical: String)
        val cases = listOf(
            Case("two boxes of tissues", "tissues", "box"),
            Case("three loaves of bread", "bread", "loaf"),
            Case("two bars of sandalwood soap", "sandalwood soap", "bar"),
        )
        fun row(case: Case, role: String, packaging: String?) = Row(
            case.product, if (case.source.startsWith("three")) 3 else 2, "count", role, packaging,
            source = case.source, quantityText = case.source.substringBefore(' '),
        )
        fun rejected(case: Case, role: String, packaging: String?) {
            val failure = assertThrows(IntentNeedsReviewException::class.java) {
                prepare(wireRows(case.source, listOf(row(case, role, packaging))))
            }
            assertTrue(failure.affectedSourceText.contains(case.source))
        }

        for (case in cases) {
            // A boxed/loaf/bar count is a requested retail unit, not loose pieces.
            rejected(case, "requested_pieces", case.canonical)
            rejected(case, "retail_units", null)
            rejected(case, "retail_units", when (case.canonical) {
                "box" -> "bar"
                "loaf" -> "box"
                else -> "loaf"
            })

            val prepared = prepare(wireRows(case.source, listOf(row(case, "retail_units", case.canonical))))
            val item = prepared.items.single()
            assertEquals(case.source, item.rawText)
            assertTrue(item.retailPackCount)
            assertEquals(Quantity.Count(if (case.source.startsWith("three")) 3 else 2), item.quantity)
            val amount = item.auditedIntent()!!.amountAtoms().single()
            val amountStart = case.source.indexOf(case.source.substringBefore(' '))
            assertEquals(case.source.substringBefore(' '), amount.atom)
            assertEquals(amountStart, amount.startUtf16)
            assertEquals(amountStart + amount.atom.length, amount.endUtf16)
        }

        // Without a named selling unit the ordinary individual count still works.
        val pears = prepare(wireRows("two pears", listOf(
            Row("pears", 2, "count", "requested_pieces", source = "two pears", quantityText = "two"),
        )))
        assertEquals("two pears", pears.items.single().rawText)
        assertEquals(Quantity.Count(2), pears.items.single().quantity)
        assertFalse(pears.items.single().retailPackCount)
    }

    @Test
    fun decimalDigitScriptsRetainOriginalAtomsAndExactPhysicalTotals() {
        for ((source, value, unit) in listOf(
            Triple("१ किलो चावल", 1, "kg"), Triple("२०० ग्राम पनीर", 200, "g"),
            Triple("২০০ g flour", 200, "g"), Triple("٢٠٠ g rice", 200, "g"),
            Triple("𝟚 g flour", 2, "g"),
        )) {
            val noun = source.substringAfterLast(' ')
            val preparation = prepare(wireRows(source, listOf(Row(noun, value, unit, "physical_total"))))
            if (noun != "flour") assertThrows(IllegalArgumentException::class.java) {
                prepare(wireRows(source, listOf(Row("flour", value, unit, "physical_total"))))
            }
            assertEquals(source, preparation.items.single().rawText)
            val atom = preparation.items.single().auditedIntent()!!.amountAtoms().single()
            assertEquals(source.substringBefore(' '), atom.atom)
            assertEquals(0, atom.startUtf16)
            assertEquals(source.substringBefore(' ').length, atom.endUtf16)
        }
    }

    @Test
    fun decimalDigitsCannotHideUnownedRangeCorrectionOrAmountComponents() {
        for ((source, atom, value) in listOf(
            Triple("१-२ kg rice", "२", 2), Triple("१ and २ kg rice", "२", 2),
            Triple("१ १/२ kg rice", "२", 2), Triple("१२.५ g rice", "५", 5),
            Triple("१,२०० g rice", "२००", 200), Triple("१ kg rice, actually २ kg", "२", 2),
        )) {
            assertTrue(source, runCatching { prepare(wireRows(source,
                listOf(Row("rice", value, if (source.contains("kg")) "kg" else "g", "physical_total", quantityText = atom)))) }.isFailure)
        }
    }

    @Test
    fun nativeMultiplierBeforePhysicalAmountKeepsTheAmountUnbound() {
        for (prefix in listOf("हजार", "हज़ार", "लाख", "करोड़", "दर्जन")) {
            val source = "$prefix एक किलो चावल"
            assertNull(prefix, GroceryIntentInterpretedAmounts(source).bind(java.math.BigDecimal.ONE, "kg"))
            assertTrue(prefix, runCatching {
                prepare(wireRows(source, listOf(Row(
                    "चावल", 1, "kg", "physical_total", source = source, quantityText = "एक",
                ))))
            }.isFailure)
        }
    }

    @Test
    fun retailCountAndPackSizeBindToExactAmountsWithoutParsingComplexProductNames() {
        val cases = listOf(
            Triple("a 250 g Haldiram's bhujia", "Haldiram's bhujia", "a" to "250"),
            Triple("एक २०० ग्राम मक्खन का पैक", "मक्खन", "एक" to "२००"),
            Triple("one 200 g cafe\u0301 crème pack", "cafe\u0301 crème", "one" to "200"),
        )
        for ((source, name, atoms) in cases) {
            val (quantityText, packText) = atoms
            val packValue = if (packText == "250") 250 else 200
            val item = runCatching { prepare(wireRows(source, listOf(Row(
                name, 1, "count", "retail_units", source = source, quantityText = quantityText,
                packValue = packValue, packUnit = "g", packText = packText,
            )))).items.single() }.getOrElse { throw AssertionError(source, it) }

            assertEquals(source, item.rawText)
            assertEquals(Quantity.Count(1), item.quantity)
            assertTrue(item.retailPackCount)
            assertEquals(listOf(quantityText, packText), item.auditedIntent()!!.amountAtoms().map { it.atom })
            val quantityStart = source.indexOf(quantityText)
            val packStart = source.indexOf(packText, quantityStart + quantityText.length)
            val boundAtoms = item.auditedIntent()!!.amountAtoms()
            assertEquals(quantityStart, boundAtoms[0].startUtf16)
            assertEquals(quantityStart + quantityText.length, boundAtoms[0].endUtf16)
            assertEquals(packStart, boundAtoms[1].startUtf16)
            assertEquals(packStart + packText.length, boundAtoms[1].endUtf16)
            assertEquals(quantityText, source.substring(boundAtoms[0].startUtf16, boundAtoms[0].endUtf16))
            assertEquals(packText, source.substring(boundAtoms[1].startUtf16, boundAtoms[1].endUtf16))
        }
    }

    @Test
    fun sameNumericCountAndPhysicalSizeBindToDifferentOriginalOccurrences() {
        data class Case(
            val source: String,
            val product: String,
            val packageForm: String,
            val quantityOccurrence: Int,
            val packOccurrence: Int,
        )
        val cases = listOf(
            Case("1 bottle 1 litre milk", "milk", "bottle", 0, 1),
            Case("one bottle one litre milk", "milk", "bottle", 0, 1),
            Case("1 bag 1 kg rice", "rice", "bag", 0, 1),
            Case("1 litre milk packed in 1 bottle", "milk", "bottle", 1, 0),
            Case("🧺 1 bottle 1 litre milk", "milk", "bottle", 0, 1),
        )
        for (case in cases) {
            val positions = Regex("(?:one|1)").findAll(case.source).map { it.range.first }.toList()
            val quantityStart = positions[case.quantityOccurrence]
            val packStart = positions[case.packOccurrence]
            val quantityText = case.source.substring(quantityStart, quantityStart + if (case.source.startsWith("one", quantityStart)) 3 else 1)
            val packText = case.source.substring(packStart, packStart + if (case.source.startsWith("one", packStart)) 3 else 1)
            val row = Row(
                case.product, 1, "count", "retail_units", case.packageForm, source = case.source,
                quantityText = quantityText, quantityOccurrence = case.quantityOccurrence,
                packValue = 1, packUnit = if (case.packageForm == "bag") "kg" else "l", packText = packText,
                packOccurrence = case.packOccurrence,
            )

            val inventory = GroceryIntentInterpretedAmounts(case.source)
            val count = inventory.bind(java.math.BigDecimal.ONE, "count")
            val physical = inventory.bind(java.math.BigDecimal.ONE, row.packUnit)
            assertEquals("count source position: ${case.source}", quantityStart, count?.startUtf16)
            assertEquals("physical source position: ${case.source}", packStart, physical?.startUtf16)

            val prepared = runCatching { prepare(wireRows(case.source, listOf(row))).items.single() }
                .getOrElse { throw AssertionError(case.source, it) }
            val intent = prepared.auditedIntent()!!
            assertEquals(case.source, prepared.rawText)
            assertEquals(Quantity.Count(1), prepared.quantity)
            assertEquals(quantityStart, intent.amountAtoms().single { it.unit == "count" }.startUtf16)
            assertEquals(packStart, intent.amountAtoms().single { it.unit == row.packUnit }.startUtf16)
            assertEquals(java.math.BigDecimal.ONE, intent.amountAtoms().single { it.unit == row.packUnit }.value)
        }
    }

    @Test
    fun sameDimensionAlternativesAndRepeatedCountsStayHeldAndExactValuesAreNotRounded() {
        val equivalentMass = "500 g or 0.5 kg rice"
        assertTrue(runCatching { prepare(wireRows(equivalentMass, listOf(Row(
            "rice", 0.5, "kg", "physical_total", source = equivalentMass, quantityText = "0.5",
        )))) }.isFailure)

        val equivalentCount = "2 packs of 2 eggs"
        assertTrue(runCatching { prepare(wireRows(equivalentCount, listOf(Row(
            "eggs", 2, "count", "retail_units", "pack", source = equivalentCount,
            quantityText = "2", packValue = 2, packUnit = "piece", packText = "2", packOccurrence = 1,
        )))) }.isFailure)

        val exactSource = "0.333 kg rice"
        val exact = prepare(wireRows(exactSource, listOf(Row(
            "rice", 0.333, "kg", "physical_total", source = exactSource, quantityText = "0.333",
        )))).items.single().auditedIntent()!!.amountAtoms().single()
        assertEquals(java.math.BigDecimal("0.333"), exact.value)
        assertTrue("Rounded claim must not bind to the unrounded source atom", runCatching {
            prepare(wireRows(exactSource, listOf(Row(
                "rice", 0.33, "kg", "physical_total", source = exactSource, quantityText = "0.333",
            ))))
        }.isFailure)
    }

    @Test
    fun swappedOriginalCountAndPackOffsetsAreRejected() {
        val source = "1 bottle 1 litre milk"
        val body = wireRows(source, listOf(Row(
            "milk", 1, "count", "retail_units", "bottle", source = source,
            quantityText = "1", quantityOccurrence = 0,
            packValue = 1, packUnit = "l", packText = "1", packOccurrence = 1,
        )))
        val tampered = body
            .replace("\"quantity_atom\":{\"text\":\"1\",\"start_utf16\":0,\"end_utf16\":1}",
                "\"quantity_atom\":{\"text\":\"1\",\"start_utf16\":9,\"end_utf16\":10}")
            .replace("\"pack_atom\":{\"text\":\"1\",\"start_utf16\":9,\"end_utf16\":10}",
                "\"pack_atom\":{\"text\":\"1\",\"start_utf16\":0,\"end_utf16\":1}")
        assertTrue("Both numeric roles must stay tied to their exact original occurrence",
            runCatching { prepare(tampered) }.isFailure)
    }

    @Test
    fun gluedArticleCannotActAsAnImmediatePhysicalUnit() {
        assertNull(GroceryIntentInterpretedAmounts("1a litre milk").bind(java.math.BigDecimal.ONE, "l"))
    }

    @Test
    fun croppedCompoundAndDuplicateEquivalentAmountsRemainHeld() {
        val cases = listOf(
            "a dozen eggs" to listOf(Row(
                "eggs", 1, "count", "requested_pieces", source = "a dozen eggs", quantityText = "a",
            )),
            "one and a half litre milk" to listOf(Row(
                "milk", 1, "count", "retail_units", source = "one and a half litre milk", quantityText = "one",
                packValue = 0.5, packUnit = "l", packText = "half",
            )),
            "one half litre milk" to listOf(Row(
                "milk", 1, "count", "retail_units", source = "one half litre milk", quantityText = "one",
                packValue = 0.5, packUnit = "l", packText = "half",
            )),
            "one-half litre milk" to listOf(Row(
                "milk", 1, "count", "retail_units", source = "one-half litre milk", quantityText = "one",
                packValue = 0.5, packUnit = "l", packText = "half",
            )),
            "two-three kg rice" to listOf(Row(
                "rice", 2, "count", "retail_units", source = "two-three kg rice", quantityText = "two",
                packValue = 3, packUnit = "kg", packText = "three",
            )),
            "500 g rice and 0.5 kg rice" to listOf(Row(
                "rice", 0.5, "kg", "physical_total", source = "500 g rice and 0.5 kg rice", quantityText = "0.5",
            )),
            "500 g or 0.5 kg rice" to listOf(Row(
                "rice", 0.5, "kg", "physical_total", source = "500 g or 0.5 kg rice", quantityText = "0.5",
            )),
            "2 packs of 2 eggs" to listOf(Row(
                "eggs", 2, "count", "retail_units", "pack", source = "2 packs of 2 eggs",
                quantityText = "2", packValue = 2, packUnit = "piece", packText = "2", packOccurrence = 1,
            )),
            "x𝟙L milk" to listOf(Row(
                "milk", 1, "l", "physical_total", source = "x𝟙L milk", quantityText = "𝟙",
            )),
            "two times three apples" to listOf(Row(
                "apples", 2, "count", "retail_units", source = "two times three apples", quantityText = "two",
                packValue = 3, packUnit = "piece", packText = "three",
            )),
            "one 200 g butter pack and one 200 g butter pack" to listOf(Row(
                "butter", 1, "count", "retail_units", source = "one 200 g butter pack and one 200 g butter pack",
                quantityText = "one", packValue = 200, packUnit = "g", packText = "200",
            )),
        )
        for ((source, rows) in cases) {
            assertTrue(source, runCatching { prepare(wireRows(source, rows)) }.isFailure)
        }
    }

    @Test
    fun astralDigitHasAWholeTokenBoundaryAndValidLitreAmountStillBinds() {
        val source = "𝟙L milk"
        val item = prepare(wireRows(source, listOf(Row(
            "milk", 1, "l", "physical_total", source = source, quantityText = "𝟙",
        )))).items.single()
        val atom = item.auditedIntent()!!.amountAtoms().single()
        val start = source.indexOf("𝟙")
        assertEquals("𝟙", atom.atom)
        assertEquals(start, atom.startUtf16)
        assertEquals(start + "𝟙".length, atom.endUtf16)
        assertEquals("𝟙", source.substring(atom.startUtf16, atom.endUtf16))
    }

    @Test
    fun arithmeticConnectorsCannotConsumeProductNamePrefixes() {
        for (name in listOf("Andhra pickle", "Anderson milk", "PlusCare soap", "Timesaver tissues")) {
            val source = "one $name"
            val prepared = prepare(wireRows(source, listOf(Row(name, 1, "count", "retail_units", quantityText = "one"))))
            assertEquals(source, prepared.items.single().rawText)
        }
    }

    @Test
    fun completeAmountGuardFamilyMatchesHostWithoutLosingMeasuredContainers() {
        for (suffix in listOf("halves", "quarters", "lakhs", "crores", "thousand", "dozens")) {
            assertNull(suffix, GroceryIntentInterpretedAmounts("one $suffix rice").bind(java.math.BigDecimal.ONE, "count"))
        }
        val ambiguous = GroceryIntentInterpretedAmounts("one half-litre milk")
        assertNull(ambiguous.bind(java.math.BigDecimal("0.5"), "l"))
        for ((amount, value) in listOf("half" to "0.5", "one" to "1")) {
            val source = "two $amount-litre bottles"
            val inventory = GroceryIntentInterpretedAmounts(source)
            assertEquals("two", inventory.bind(java.math.BigDecimal(2), "count")?.atom)
            assertEquals(amount, inventory.bind(java.math.BigDecimal(value), "l")?.atom)
        }
    }

    @Test
    fun unicodeWhitespaceAndNumericJoinersCannotHideAnIncompleteAmount() {
        for (space in listOf("\u00a0", "\u2003", "\u202f")) {
            assertNull(GroceryIntentInterpretedAmounts("one${space}half litre milk").bind(java.math.BigDecimal("0.5"), "l"))
            assertNull(GroceryIntentInterpretedAmounts("one${space}+ half litre milk").bind(java.math.BigDecimal("0.5"), "l"))
            assertNull(GroceryIntentInterpretedAmounts("one${space}thousand ml milk").bind(java.math.BigDecimal.ONE, "count"))
            assertNull(GroceryIntentInterpretedAmounts("250${space}g rice").bind(java.math.BigDecimal(250), "count"))
            assertEquals("250", GroceryIntentInterpretedAmounts("250${space}g rice").bind(java.math.BigDecimal(250), "g")?.atom)
            val fraction = "one${space}and${space}a${space}half"
            assertEquals(fraction, GroceryIntentInterpretedAmounts("$fraction kg rice").bind(java.math.BigDecimal("1.5"), "kg")?.atom)
            val competitors = GroceryIntentInterpretedAmounts("500${space}g or 0.5 kg rice")
            assertNull(competitors.bind(java.math.BigDecimal(500), "count"))
            assertNull(competitors.bind(java.math.BigDecimal(500), "g"))
        }
        for (joiner in listOf("–", "—", "⁄", "∕", "/", "\u00a0+\u00a0")) {
            assertNull(joiner, GroceryIntentInterpretedAmounts("two${joiner}three kg rice").bind(java.math.BigDecimal(3), "kg"))
        }
    }

    @Test
    fun auditedRetailUnitsReachReviewAsProposalButNeverAsExactQuantity() {
        val instruction = "one milk packet"
        val preparation = GroceryIntentInterpretedReview.parse(wire(instruction, "milk", 1, "pack", "retail_units", "pack"), instruction)
            .prepareForReview()
        val item = preparation.items.single()
        assertEquals(instruction, item.rawText)
        assertTrue(isSwiggyCandidateAllowed(item, offer("milk", "Milk Packet", "500 ml")))
        val offer = offer("milk", "Milk Packet", "500 ml")
        val assessed = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(offer)))
        assertTrue(resolveSwiggyCartQuantity(assessed, offer) is SwiggyCartQuantityResolution.RetailProposal)
        assertTrue(SwiggyCartReviewRequest.build(listOf(assessed), mapOf(0 to offer), emptySet(), preparation.auditedBasket) != null)
    }

    @Test
    fun explicitlyNamedOrdinaryRetailUnitsResolveOnlyAsAcknowledgementBoundSaleGeometry() {
        data class Case(val source: String, val noun: String, val count: Int, val unit: String,
                        val direct: String, val multipack: String, val packUnits: Int)
        for (case in listOf(
            Case("3 bars of bathing soap", "bathing soap", 3, "bar", "1 bar", "3 bars per pack", 1),
            Case("6 bottles of juice", "juice", 6, "bottle", "1 bottle", "3 bottles per pack", 2),
        )) {
            val row = Row(case.noun, case.count, "count", "retail_units", case.unit,
                source = case.source, quantityText = case.count.toString())
            val prep = prepare(wireRows(case.source, listOf(row)))
            val item = prep.items.single()
            assertEquals("source is retained", case.source, item.rawText)

            fun sale(title: String = case.noun, variant: String, sku: String = "sku-good") =
                candidate(case.noun, title, variant, sku,
                    CatalogueQuantityFields(variantName = variant))
            val direct = sale(variant = case.direct)
            val multi = sale(variant = case.multipack)
            for ((offer, cartUnits) in listOf(direct to case.count, multi to case.packUnits)) {
                val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(offer)))
                val resolution = resolveSwiggyCartQuantity(checked, offer)
                assertTrue("must remain an explicit proposal: $resolution", resolution is SwiggyCartQuantityResolution.RetailProposal)
                assertEquals(cartUnits, (resolution as SwiggyCartQuantityResolution.RetailProposal).cartUnits)
                val request = requireNotNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to offer), emptySet(), prep.auditedBasket))
                assertEquals(case.source, (request.origin as SwiggyCartReviewOrigin.Parsed).items.single().rawText)
                assertEquals(offer.skuId to cartUnits, request.requestedItems.single().let { it.skuId to it.quantity })
                assertEquals("proposal is still visible for acknowledgement", listOf(offer.skuId), request.quantityProposals.map { it.skuId })
            }

            val wrong = listOf(
                "wrong noun" to sale(title = if (case.noun == "juice") "Apple Drink" else "Bathing Soap Holder", variant = case.direct),
                "wrong container" to sale(variant = if (case.unit == "bottle") "3 pouches per pack" else "3 packets per pack"),
                "raw contents without SKU geometry" to sale(variant = "${case.count} ${case.unit}s"),
                "title-only sale geometry" to direct.copy(catalogueQuantity = null),
                "ambiguous nested count and size" to sale(variant = "${case.multipack} + 250 ml"),
                "extra title scope" to sale(title = "${case.noun} holder", variant = case.direct),
                "ambiguous plural" to sale(variant = "${case.unit}s"),
                "stale SKU evidence" to direct.copy(skuId = "changed-sku"),
                "promo geometry" to sale(variant = "${case.direct} + free ${case.unit}"),
                "wrong seller qualifier" to sale(title = "Premium ${case.noun}", variant = case.direct),
            )
            for ((reason, offer) in wrong) {
                val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(offer)))
                assertTrue("$reason: ${offer.label} ${offer.variant}",
                    resolveSwiggyCartQuantity(checked, offer) is SwiggyCartQuantityResolution.Held)
                assertNull("$reason cannot enter cart review", SwiggyCartReviewRequest.build(
                    listOf(checked), mapOf(0 to offer), emptySet(), prep.auditedBasket))
            }

            if (case.count == 3) {
                val twoBar = sale(variant = "2 bars per pack")
                val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(twoBar)))
                assertTrue("3 requested bars cannot round to two-bar packs",
                    resolveSwiggyCartQuantity(checked, twoBar) is SwiggyCartQuantityResolution.Held)
                assertNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to twoBar), emptySet(), prep.auditedBasket))
            }
            val changed = item.copy(quantity = Quantity.Count(case.count + 1))
            val changedCheck = assessSwiggyIntentQuantity(changed, SwiggyMcpClient.Recommendations(listOf(direct)))
            assertTrue("edited quantity is not source-bound",
                resolveSwiggyCartQuantity(changedCheck, direct) is SwiggyCartQuantityResolution.Held)
            assertNull(SwiggyCartReviewRequest.build(listOf(changedCheck), mapOf(0 to direct), emptySet(), prep.auditedBasket))
        }
    }

    @Test
    fun requestedPiecesConvertOnlyByExactSameSkuDivisorAndUnstatedDefaultsToOneSku() {
        val instruction = "twelve bananas"
        val preparation = prepare(wireRows(instruction, listOf(Row("bananas", 12, "piece", "requested_pieces"))))
        val bananas = preparation.items.single()
        assertEquals(IntentQuantityOrigin.INTERPRETED, bananas.intentQuantityProvenance?.origin)
        val sixPack = candidate("bananas", "Bananas", "6 pieces", sku = "sku-bananas",
            quantityFields = CatalogueQuantityFields(variantName = "6 pieces"))
        val mismatched = sixPack.copy(catalogueIngredients = sellerTitleFixture(sixPack.spinId, "sku-bananas", "Bananas", "Banana pack"))
        assertTrue(resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(bananas,
            SwiggyMcpClient.Recommendations(listOf(mismatched))), mismatched) is SwiggyCartQuantityResolution.Held)
        val checked = assessSwiggyIntentQuantity(bananas, SwiggyMcpClient.Recommendations(listOf(sixPack)))
        assertTrue(resolveSwiggyCartQuantity(checked, sixPack) is SwiggyCartQuantityResolution.Exact)
        assertEquals(2, (resolveSwiggyCartQuantity(checked, sixPack) as SwiggyCartQuantityResolution.Exact).cartUnits)
        val request = SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to sixPack), emptySet(), preparation.auditedBasket)
        assertEquals(2, requireNotNull(request).requestedItems.single().quantity)

        val indivisible = prepare(wireRows("thirteen bananas", listOf(Row("bananas", 13, "piece", "requested_pieces")))).items.single()
        val held = resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(indivisible,
            SwiggyMcpClient.Recommendations(listOf(sixPack))), sixPack)
        assertTrue(held is SwiggyCartQuantityResolution.Held)
        assertNull(SwiggyCartReviewRequest.build(listOf(indivisible), mapOf(0 to sixPack), emptySet()))
        val swappedAmountRole = wireRows(instruction, listOf(Row("bananas", 12, "piece", "retail_units")))
        assertThrows(IllegalArgumentException::class.java) { GroceryIntentInterpretedReview.parse(swappedAmountRole, instruction) }

        val defaultPreparation = prepare(wireRows("milk", listOf(Row("milk", null, "unspecified", "unstated"))))
        val milk = defaultPreparation.items.single()
        val concreteSku = RecommendationCandidate("single-milk", "Milk", skuId = "sku-single-milk",
            catalogueIngredients = sellerTitleFixture("single-milk", "sku-single-milk", "Milk"))
        val defaultResolution = resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(milk,
            SwiggyMcpClient.Recommendations(listOf(concreteSku))), concreteSku)
        assertEquals(SwiggyCartQuantityResolution.Exact(1), defaultResolution)
        val defaultRequest = SwiggyCartReviewRequest.build(listOf(assessSwiggyIntentQuantity(milk,
            SwiggyMcpClient.Recommendations(listOf(concreteSku)))), mapOf(0 to concreteSku), emptySet(), defaultPreparation.auditedBasket)
        assertEquals(1, requireNotNull(defaultRequest).requestedItems.single().quantity)
        assertTrue(defaultRequest.quantityProposals.isEmpty())
    }

    private fun assertSkuReview(prep: GroceryIntentPreparation, offer: RecommendationCandidate, units: Int?) {
        val recs = SwiggyMcpClient.Recommendations(listOf(offer), suggested = offer)
        val item = assessSwiggyIntentQuantity(prep.items.single(), recs)
        val usable = swiggyUsableCandidates(item, recs)
        val proof = item.auditedIntent()
        val msg = "${item.rawText} / ${offer.label}: resolution=${resolveSwiggyCartQuantity(item,offer)}, " +
            "content=${swiggyCatalogueContentHold(item,offer)}, signedSize=${proof?.let { offer.auditedVariantNetContents(it)?.size }}, " +
            "sourceIssue=${item.intentQuantityCatalogueCheck?.issue}"
        assertEquals(msg, units != null, usable.isNotEmpty())
        if (units != null) assertEquals(msg, offer, swiggyDefaultSuggestion(item, usable, recs.suggested))
        // Direct submission deliberately bypasses selection; the final boundary must agree.
        val request = SwiggyCartReviewRequest.build(listOf(item), mapOf(0 to offer), emptySet(), prep.auditedBasket)
        assertEquals(msg, units, request?.requestedItems?.single()?.quantity)
        if (units != null) assertEquals(msg, offer.skuId, request!!.requestedItems.single().skuId)
    }
    private fun exercise(name: String, total: Int, unit: String, offer: RecommendationCandidate, units: Int?) {
        val source = "$total $unit $name"
        val prep = prepare(wireRows(source, listOf(Row(name, total, unit, "physical_total",
            source = source, quantityText = total.toString()))))
        assertSkuReview(prep,offer,units)
    }
    private fun variation(title: String, variant: String) = candidate("shop",title,variant,sku="sku",
        quantityFields=CatalogueQuantityFields(variantName=variant)).copy(label="$title · $variant")

    private fun editionPacks(name: String, count: Int, value: Int, unit: String,
                             form: String = "pack", sellerProperties: List<String> = emptyList()): GroceryIntentPreparation {
        val source = "$count ${form}s of $name $value $unit each"
        val row = Row(name, count, "count", "retail_units", form, source = source,
            quantityText = count.toString(), packValue = value, packUnit = unit, packText = value.toString(),
            requirements = sellerProperties.map { Requirement(it, "seller") })
        return prepare(wireRows(source, listOf(row)))
    }

    @Test fun splitEditionAndNetSizeReachTheSameCountedReviewAsAWholeTitle() {
        data class Case(val edition: String, val base: String, val count: Int, val value: Int, val unit: String)
        for ((edition, base, count, value, unit) in listOf(
            Case("rolled", "oats", 3, 400, "g"), Case("roasted", "cumin seeds", 2, 250, "g")
        )) {
            val name = "$edition $base"
            val prepared = editionPacks(name, count, value, unit)
            for (offer in listOf(variation(name, "1 pack · $value $unit"),
                variation(base, "$edition, pack, $value $unit"))) {
                assertSkuReview(prepared, offer, count)
                val request = resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(prepared.items.single(),
                    SwiggyMcpClient.Recommendations(listOf(offer))), offer)
                assertTrue("Preview count, not inferred pieces: $request", request is SwiggyCartQuantityResolution.RetailProposal)
                val contents = (request as SwiggyCartQuantityResolution.RetailProposal).contents as SwiggyRetailOfferContents.Proven
                assertEquals("Net contents of each SKU, not the whole order", GroceryPackMeasure.of(value.toBigDecimal(), unit), contents.measure)
            }
        }
    }

    @Test fun splitEditionDoesNotTurnAMetricIntoNewGoodsContainersOrPieces() {
        val name = "rolled oats"
        val prep = editionPacks(name, 2, 400, "g")
        val original = variation("oats", "rolled, pack, 400 g")
        val quantity = requireNotNull(original.catalogueQuantity)
        for (bad in listOf(variation("oats", "instant, pack, 400 g"),
            variation("oats", "rolled premium, pack, 400 g"), variation("oats", "pack, 400 g"),
            variation("oats", "pack, rolled, 400 g"), variation("oats", "rolled, 2 packs, 400 g"),
            variation("oats", "rolled rolled, pack, 400 g"), variation("oats", "rolled, packet, 400 g"),
            variation("oats bowl", "rolled, pack, 400 g"), variation("oats", "rolled, pack, 200 g"),
            variation("oats", "rolled, pack, 400 ml"), variation("oats", "rolled, pack, 400 g + free scoop"),
            original.copy(catalogueQuantity = quantity.copy(skuId = "sibling")),
            original.copy(catalogueQuantity = quantity.copy(fields = quantity.fields.copy(packSize = "500 g"))),
            original.copy(catalogueIngredients = sellerTitleFixture("spin-shop", "sku", "oat flour", original.variant)),
            original.copy(catalogueIngredients = null)))
            assertSkuReview(prep, bad, null)
        val organic = editionPacks("organic oats", 2, 400, "g", sellerProperties = listOf("organic"))
        assertEquals(listOf("organic"), requireNotNull(validatedSellerPropertyRequirement(organic.items.single())).requirements.map { it.text })
        assertSkuReview(organic, variation("oats", "organic, pack, 400 g"), null)
        val literal = editionPacks("unsweetened oats", 2, 400, "g", sellerProperties = listOf("unsweetened"))
        val literalProof = requireNotNull(literal.items.single().auditedIntent())
        val literalOffer = variation("oats", "unsweetened, pack, 400 g")
        assertTrue(literalProof.predicates().isEmpty())
        assertNull(literalOffer.auditedVariantNetContents(literalProof))
        assertSkuReview(literal, literalOffer, null)
        // Independently check the seller-identity boundary on a known shopping-ready dietary source.
        val source = "one cereal no added sugar"
        val predicate = IngredientPredicate(IngredientPredicateOperator.NO_ADDITION, "sugar")
        val dietary = prepare(wireRows(source, listOf(Row("cereal", 1, "count", "requested_pieces",
            requirements = listOf(Requirement("no added sugar", "ingredient", listOf(predicate)))))))
        val dietProof = requireNotNull(dietary.items.single().auditedIntent())
        val dietOffer = variation("cereal", "unsweetened, pack, 400 g")
        assertEquals(setOf(predicate), dietProof.predicates().toSet())
        assertTrue(isSwiggyCandidateAllowed(dietary.items.single(), candidate("cereal", "Cereal", sku = "control", ingredientField = "No added sugar")))
        assertFalse(isSwiggyCandidateAllowed(dietary.items.single(), dietOffer))
        assertSkuReview(dietary, dietOffer, null)
        exercise("water bottle", 1, "l", variation("bottle", "water, pack, 500 ml"), null)
        assertSkuReview(editionPacks(name, 2, 400, "g", form = "carton"), original, null)
        val pieces = prepare(wireRows("2 pieces of $name", listOf(Row(name, 2, "piece", "requested_pieces", quantityText = "2"))))
        assertSkuReview(pieces, original, null)
        val noSize = prepare(wireRows("2 packs of $name", listOf(Row(name, 2, "count", "retail_units", "pack", quantityText = "2"))))
        assertSkuReview(noSize, original, null)
    }

    @Test fun assessedSplitEditionRemainsBoundToTheUnchangedSellerSnapshot() {
        val prep = editionPacks("sona masoori rice", 2, 1, "kg", sellerProperties = listOf("sona masoori"))
        val req = requireNotNull(validatedSellerPropertyRequirement(prep.items.single()))
        val offer = variation("rice", "sona masoori, pack, 1 kg")
        assertSkuReview(prep, offer, null)
        // This static synthetic seller response applies to the original offer only.
        val ingredients = """{"version":1,"source":"search_variation","spinId":"spin-shop","skuId":"sku","fields":{"title":"rice","variantName":"sona masoori, pack, 1 kg"}}"""
        val snapshot = """{"spinId":"spin-shop","skuId":"sku","label":"rice · sona masoori, pack, 1 kg","variant":"sona masoori, pack, 1 kg","subtitle":null,"catalogueIngredients":$ingredients}"""
        val ids = req.properties.joinToString(prefix="[", postfix="]") { JSONObject.quote(it) }
        val receipt = """{"policy":"seller-assessment-v3","snapshotFingerprint":"${"a".repeat(64)}","requirement":${payloadJson(req)},"candidate":$snapshot,"properties":$ids}"""
        val checked = offer.copy(sellerAssessment = SwiggySellerAssessment.parse(JsonParser(receipt).parseStrict(),
            JsonParser(snapshot).parseStrict() as JsonValue.Obj, req, offer))
        assertSkuReview(prep, checked, 2)
        for (stale in listOf(checked.copy(subtitle = "Plastic storage box"), checked.copy(skuId = "sibling"),
            checked.copy(label = "rice flour · sona masoori, pack, 1 kg"), checked.copy(variant = "basmati, pack, 1 kg")))
            assertSkuReview(prep, stale, null)
    }

    @Test fun namedOuterPerUnitSizeNeedsWholeTitleAndPositiveSameSkuQualifierReceipt() {
        val source = "two 1 kg bags of sona masoori rice"
        val prep = prepare(wireRows(source, listOf(Row("sona masoori rice", 2, "count", "retail_units", "bag",
            source = source, quantityText = "two", packValue = 1, packUnit = "kg", packText = "1",
            requirements = listOf(Requirement("sona masoori", "seller"))))))
        val item = prep.items.single()
        val requirement = requireNotNull(validatedSellerPropertyRequirement(item))
        val spin = "spin-sona-rice"

        fun offer(title: String = "Sona Masoori Rice", variant: String = "1 kg bag", sku: String = "sku-sona-rice"):
            RecommendationCandidate {
            val ingredientsJson = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"title":${JSONObject.quote(title)},"variantName":${JSONObject.quote(variant)}}}"""
            val evidence = requireNotNull(CatalogueIngredientEvidence.parse(
                JsonParser(ingredientsJson).parseStrict(), spin, sku, emptySet()))
            val candidate = RecommendationCandidate(spinId = spin, skuId = sku,
                label = "$title · $variant", variant = variant,
                catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku,
                    CatalogueQuantityFields(variantName = variant)), catalogueIngredients = evidence)
            val projection = """{"spinId":"$spin","skuId":${JSONObject.quote(sku)},"label":${JSONObject.quote(candidate.label)},"variant":${JSONObject.quote(variant)},"subtitle":null,"catalogueIngredients":$ingredientsJson}"""
            val receipt = """{"policy":"seller-assessment-v3","snapshotFingerprint":"${"a".repeat(64)}","requirement":${payloadJson(requirement)},"candidate":$projection,"properties":${requirement.properties.joinToString(prefix = "[", postfix = "]", transform = JSONObject::quote)}}"""
            return candidate.copy(sellerAssessment = SwiggySellerAssessment.parse(
                JsonParser(receipt).parseStrict(), JsonParser(projection).parseStrict() as JsonValue.Obj,
                requirement, candidate))
        }

        val good = offer()
        val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(good)))
        val resolution = resolveSwiggyCartQuantity(checked, good)
        assertTrue("named outer and exact per-unit size: $resolution", resolution is SwiggyCartQuantityResolution.RetailProposal)
        assertEquals(2, (resolution as SwiggyCartQuantityResolution.RetailProposal).cartUnits)
        val request = requireNotNull(SwiggyCartReviewRequest.build(
            listOf(checked), mapOf(0 to good), emptySet(), prep.auditedBasket))
        assertEquals("sku-sona-rice", request.requestedItems.single().skuId)
        assertEquals(2, request.requestedItems.single().quantity)

        val badOffers = listOf(
            offer().copy(sellerAssessment = null),
            offer().copy(skuId = "changed-sku"),
            offer(title = "Sona Masoori Rice Flour"),
            offer(title = "Sona Masoori Rice", variant = "500 g bag"),
            offer(title = "Sona Masoori Rice", variant = "2 kg bag"),
            offer(title = "Sona Masoori Rice", variant = "1 kg pouch"),
            offer(title = "Sona Masoori Rice", variant = "1 kg bag without sona masoori"),
        )
        for (bad in badOffers) {
            val assessed = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(bad)))
            assertTrue("must not qualify: ${bad.label}", resolveSwiggyCartQuantity(assessed, bad) is SwiggyCartQuantityResolution.Held)
            assertNull("must not enter cart review: ${bad.label}", SwiggyCartReviewRequest.build(
                listOf(assessed), mapOf(0 to bad), emptySet(), prep.auditedBasket))
        }
    }

    @Test fun projectedPlainSizeNeedsTheSameFirstOwnedFieldInBothViewsAndCannotProveAContainer() {
        fun evidence(fields: Map<String,String>, sku: String = "sku"): JsonValue {
            val json = fields.entries.joinToString(",") { (k,v) -> "${JSONObject.quote(k)}:${JSONObject.quote(v)}" }
            return JsonParser("""{"version":1,"source":"search_variation","spinId":"spin","skuId":${JSONObject.quote(sku)},"fields":{$json}}""").parseStrict()
        }
        fun offer(title: String, descriptor: String, quantity: Map<String,String>, identity: Map<String,String> = quantity,
                  merchantTitle: String? = title): RecommendationCandidate {
            val titles = merchantTitle?.let { mapOf("displayName" to it) }.orEmpty()
            return RecommendationCandidate("spin", "$title · $descriptor", skuId="sku", variant=descriptor,
                merchandiseEvidenceRequested=true,
                catalogueIngredients=CatalogueIngredientEvidence.parse(evidence(titles+identity),"spin","sku",emptySet()),
                catalogueQuantity=parseCatalogueQuantityEvidence(evidence(quantity),"spin","sku"))
        }
        val size = mapOf("quantityDescription" to "250 g")
        fun counted(name: String, form: String, measure: Int): GroceryIntentPreparation {
            val source = "one $measure g $form of $name"
            return prepare(wireRows(source, listOf(Row(name, 1, "count", "retail_units", form,
                source=source, quantityText="one", packText=measure.toString(), packValue=measure, packUnit="g"))))
        }
        for ((name, form, measure) in listOf(Triple("potatoes", "bag", 500), Triple("barley", "pack", 250))) {
            val wanted = counted(name, form, measure)
            val declared = "1 $form · $measure g"
            fun listed(title: String, description: String) =
                offer(title, description, mapOf("quantityDescription" to description))
            assertSkuReview(wanted, listed(name, declared), 1)
            for (wrong in listOf(listed(name, "$form, $measure g"), listed(name, "$measure g"),
                listed(name, "2 $form · $measure g"), listed(name, "1 $form · 375 g"),
                listed("$name storage container", declared), listed("other goods", declared),
                offer(name, declared, mapOf("quantityDescription" to declared), mapOf("subTitle" to declared))))
                assertSkuReview(wanted, wrong, null)
        }
        // Documented Instamart direct variation: no variantName is required.
        // Both bounded evidence views must agree on the very same source key.
        val packaged = mapOf("quantityDescription" to "bag, 1 kg")
        exercise("potatoes", 2, "kg", offer("Potatoes", "bag, 1 kg", packaged), 2)
        exercise("toor dal", 500, "g", offer("Toor Dal", "pack, 500 g",
            mapOf("quantityDescription" to "pack, 500 g")), 1)
        for (bad in listOf(
            offer("Potatoes", "bag, 1 kg", packaged, mapOf("subTitle" to "bag, 1 kg")),
            offer("Potatoes", "bag, 1 kg", packaged, packaged + ("variantName" to "bag, 2 kg")),
            offer("Potatoes", "bag, 1 kg", mapOf("subTitle" to "bag, 1 kg")),
            offer("Potatoes", "bag, 1 kg", packaged, merchantTitle="Potato Printed Bag"),
            offer("Potatoes", "bag, 1 kg", packaged + ("packSize" to "500 g")),
            offer("Potatoes", "bag, 1 kg", packaged, packaged + ("subTitle" to "Empty Sack"))
        )) exercise("potatoes", 2, "kg", bad, null)
        val plain = offer("Oats","250 g",size)
        exercise("oats",250,"g",plain,1)
        exercise("oats",750,"g",plain,3)
        exercise("milk",1,"l",offer("Milk","500 ml",mapOf("packSize" to "500 ml")),2)
        exercise("oats",275,"g",plain,null)

        val objections = listOf(
            offer("Oats","250 g",size+("variantName" to "500 g")),
            offer("Oats","250 g",size+("variant" to "250 g + bowl")),
            offer("Oats","250 g",size+("packSize" to "200 g")),
            offer("Oats","250 g",size,emptyMap()),
            offer("Oats","250 g",emptyMap(),size),
            offer("Oats","250 g",size,mapOf("packSize" to "250 g")),
            offer("Oats","250 g",mapOf("subTitle" to "250 g")),
            offer("Oats","250 g",size,merchantTitle=null), // display or parent title alone
            offer("Oats","250 g",size,merchantTitle="Oats Bowl"),
            offer("Oats","250 g",size,size+("subTitle" to "Empty packet")),
            offer("Oats","250 g",size,size+("subTitle" to "500 g")),
            offer("Oats","250 g free",mapOf("quantityDescription" to "250 g free")),
            offer("Oats","250 g x 2",mapOf("quantityDescription" to "250 g x 2")),
            plain.copy(skuId="sibling"), plain.copy(catalogueQuantity=plain.catalogueQuantity?.copy(skuId="sibling")),
            plain.copy(catalogueIngredients=CatalogueIngredientEvidence.parse(
                evidence(size+("displayName" to "Oats"),"sibling"),"spin","sibling",emptySet())),
        )
        for (bad in objections) exercise("oats",250,"g",bad,null)
        for (title in listOf("Measuring Cup","Water Bottle")) {
            exercise(title.lowercase(),1,"l",offer(title,"500 ml",mapOf("quantityDescription" to "500 ml")),null)
        }
        for ((form,noun,descriptor) in listOf(Triple("carton","milk","500 ml"),Triple("packet","oats","250 g"))) {
            val source = "2 ${form}s of $noun"
            val preparation = prepare(wireRows(source,listOf(Row(noun,2,"count","retail_units",form,
                quantityText="2"))))
            assertSkuReview(preparation,offer(noun,descriptor,mapOf("quantityDescription" to descriptor)),null)
        }
    }

    @Test fun completeNamedEditionAndMetricMustBelongToTheRequestedSourceAndPrimary() {
        val oats = variation("Oats", "Plain Rolled Oats, 400 g")
        exercise("plain rolled oats", 800, "g", oats, 2)
        exercise("roasted cumin seeds", 250, "g", variation("Cumin Seeds", "Roasted Cumin Seeds, 250 g"), 1)
        exercise("oats", 800, "g", oats, null)
        exercise("rolled oats", 800, "g", oats, null)
        exercise("plain rolled oats", 750, "g", oats, null)
        for (bad in listOf(
            variation("Granola", "Plain Rolled Oats, 400 g"),
            variation("Oats Bowl", "Plain Rolled Oats, 400 g"),
            variation("Oats", "Plain Rolled, 400 g"),
            variation("Oats", "Plain Rolled Oats for Baking, 400 g"),
            oats.copy(subtitle="Instant Oats"),
            oats.copy(skuId="other"),
            oats.copy(cataloguePurchaseLimit=SwiggyMcpClient.CataloguePurchaseLimit("spin-shop","sku",1)),
        )) exercise("plain rolled oats", 800, "g", bad, null)
    }

    @Test
    fun repeatedWholeTitleAndMeasuredSizeCanReachExactlySizedCartReviewOnlyOnTheSelectedSku() {
        exercise("rolled oats",800,"g",variation("Rolled Oats","Rolled Oats, 400 g"),2)
        exercise("cumin seeds",250,"g",variation("Cumin Seeds","Cumin Seeds, 250 g"),1)
        exercise("apple juice",1,"l",variation("Apple Juice","Apple Juice, 500 ml"),2)
        // The established pure-size path is separate; it does not grant an edition new authority.
        exercise("rolled oats",800,"g",variation("Rolled Oats","400 g"),2)

        val real = variation("Rolled Oats","Rolled Oats, 400 g")
        val qty = requireNotNull(real.catalogueQuantity)
        for (bad in listOf(
            real.copy(catalogueQuantity=null), real.copy(catalogueIngredients=null),
            real.copy(catalogueQuantity=qty.copy(skuId="other")),
            real.copy(catalogueIngredients=sellerTitleFixture("spin-shop","other","Rolled Oats",real.variant)),
            real.copy(catalogueIngredients=sellerTitleFixture("spin-shop","sku","Rolled Oats")),
            real.copy(catalogueQuantity=qty.copy(fields=CatalogueQuantityFields(packSize="400 g"))),
            real.copy(catalogueQuantity=qty.copy(fields=qty.fields.copy(packSize="250 g"))),
            real.copy(catalogueQuantity=qty.copy(fields=qty.fields.copy(variant="Whole Oats, 400 g"))),
            real.copy(catalogueIngredients=sellerTitleFixture("spin-shop","sku","Rolled Oats",real.variant,"Rolled Oats Printed Lunch Boxes")),
            real.copy(catalogueIngredients=sellerTitleFixture("spin-shop","sku","Rolled Oats",real.variant,detail="Scented Soap")),
            real.copy(label="Rolled Oats Printed Lunch Boxes · ${real.variant}"),
            real.copy(skuId="other"), real.copy(cataloguePurchaseLimit=SwiggyMcpClient.CataloguePurchaseLimit("spin-shop","sku",1)),
            variation("Rolled Oats Printed Lunch Boxes","Rolled Oats, 400 g"),
            variation("Rolled Oats","Oats, 400 g"),variation("Rolled Oats","whole, 400 g"),
            variation("Rolled Oats","Rolled Oats Scented Soap, 400 g"),
            variation("Rolled Oats","Rolled Oats, 2 × 200 g"),variation("Rolled Oats","Rolled Oats, 400 g + 250 g free"),
            variation("Rolled Oats","Rolled Oats, per 100 g"),variation("Rolled Oats","Rolled Oats, 0 g"),
            variation("Rolled Oats","Rolled Oats, 400 ml"),variation("Rolled Oats","Rolled Oats, 450 g"),
        )) exercise("rolled oats",800,"g",bad,null)
        exercise("oats",400,"g",variation("Oats","plain rolled oats, 400 g"),null)
        exercise("cumin seeds",250,"g",variation("Cumin Seeds","whole, 250 g"),null)
    }

    @Test fun wholeContainerThenMetricDescribesContentsButNotAnOuterCount() {
        val pack = variation("Potatoes", "bag, 1 kg")
        exercise("potatoes", 2, "kg", pack, 2)
        exercise("toned milk", 1, "l", variation("Toned Milk", "pouch, 500 ml"), 2)
        exercise("potatoes", 1500, "g", pack, null)
        for (descriptor in listOf("bags, 1 kg", "bag, per 1 kg", "bag or pack, 1 kg",
            "bag, 1 kg + free scoop", "bag, 1 kg, 2 pieces", "empty bag, 1 kg",
            "bag, 2 × 500 g", "roll, 1 kg", "bag, 1 l")) {
            exercise("potatoes", 2, "kg", variation("Potatoes", descriptor), null)
        }
        exercise("water bottle", 1, "l", variation("Water Bottle", "bottle, 500 ml"), null)
        exercise("potatoes", 2, "kg", pack.copy(subtitle="Potato Printed Bag"), null)
        exercise("potatoes", 2, "kg", pack.copy(skuId="sibling"), null)
        val counted = prepare(wireRows("2 bags of potatoes", listOf(
            Row("potatoes", 2, "count", "retail_units", "bag", quantityText="2"))))
        assertSkuReview(counted, pack, null)
    }

    @Test fun documentedStapleNamesExplainWeightButNeverEquateDifferentGoods() {
        for (noun in listOf("toor dal", "moong dal", "masoor dal", "red sticky rice", "soya chunks")) {
            exercise(noun, 1, "kg", variation(noun, "pack, 500 g"), 2)
        }
        exercise("toor dal", 1, "kg", variation("moong dal", "pack, 500 g"), null)
        exercise("toor dal", 1, "kg", variation("toor dal soap", "pack, 500 g"), null)
        exercise("toor dal soap", 1, "kg", variation("toor dal soap", "pack, 500 g"), null)
        exercise("toor dal", 1, "l", variation("toor dal", "bag, 500 ml"), null)
        exercise("red sticky rice", 1, "kg", variation("rice", "pack, 500 g"), null)
    }

    @Test fun metricThenSingleContainerNeverInfersNumberOfContainersOrProductIdentity() {
        val real = variation("Toned Milk","500 ml pouch")
        exercise("toned milk",1,"l",real,2)
        exercise("oil",1,"l",variation("Oil","500 ml pouch"),2)
        exercise("sunflower oil",1,"l",variation("Sunflower Oil","500 ml pouch"),2)
        exercise("mango drink",200,"ml",variation("Mango Drink","200 ml tetra pack"),1)
        exercise("apple juice",1,"l",variation("Apple Juice","500 ml bottle"),2)
        exercise("cheese",300,"g",variation("Cheese","150 g pack"),2)
        exercise("cheese slices",300,"g",variation("Cheese Slices","150 g pack"),2)
        exercise("toned milk",750,"ml",real,null)
    }

    @Test fun sourcedPerPackMeasureAndEnclosureDescribeAnOfferNotAnInnerCount() {
        for ((noun, outer) in listOf("rice" to "bag", "oats" to "pack", "juice" to "bottle")) {
            val unit = if (outer == "bottle") "ml" else "g"
            val source = "two 500 $unit ${outer}s of $noun"
            val prep = prepare(wireRows(source, listOf(Row(noun,2,"count","retail_units",outer,
                quantityText="two",packValue=500,packUnit=unit,packText="500"))))
            val raw = "500 $unit $outer"
            val good = variation(noun,raw)
            assertSkuReview(prep,good,2)
            val checked = assessSwiggyIntentQuantity(prep.items.single(),SwiggyMcpClient.Recommendations(listOf(good)))
            assertTrue(resolveSwiggyCartQuantity(checked,good) is SwiggyCartQuantityResolution.RetailProposal)
            val review = requireNotNull(SwiggyCartReviewRequest.build(listOf(checked),mapOf(0 to good),emptySet(),prep.auditedBasket))
            assertEquals(1,review.quantityProposals.size)
            val q = requireNotNull(good.catalogueQuantity)
            for (bad in listOf(variation(noun,"500 $unit ${outer}s"), variation(noun,"500 $unit tub"),
                    variation(noun,"250 $unit $outer"), variation("$noun holder",raw), good.copy(skuId="sibling"),
                    good.copy(catalogueQuantity=q.copy(fields=q.fields.copy(quantityDescription="2 x 250 $unit"))),
                    good.copy(variant="1 $outer · 500 $unit"), good.copy(label="different goods · $raw")))
                assertSkuReview(prep,bad,null)
        }
    }

    @Test fun metricThenContainerNeverConfirmsConflictsOrPartialSellerLegends() {
        val real = variation("Toned Milk","500 ml pouch")
        val qty = requireNotNull(real.catalogueQuantity)
        val wrongForms = listOf("2 × 500 ml pouch","500 ml bottle cap","500 ml per pouch","2 pouches",
            "500 ml pouch + free sample","500 ml refill","500 ml sleeve","offer: 500 ml pouch","0 ml pouch",
            "500 ml / 250 ml pouch", "500 ml pouches", "500 ml pouch, when diluted","500 g pouch",
            "500 ml bar","500 ml block","500 ml roll","500 ml loaf","500 ml bunch")
        val objections = wrongForms.map { variation("Toned Milk",it) } + listOf(
            variation("Printed Milk Pouch","500 ml pouch"), real.copy(variant="200 ml pouch"),
            real.copy(catalogueBrand=SwiggyMcpClient.CatalogueBrandEvidence("Dairy","spin-shop","other","search_variation")),
            real.copy(catalogueQuantity=qty.copy(spinId="sibling")), real.copy(catalogueIngredients=null),
            real.copy(catalogueIngredients=sellerTitleFixture("spin-shop","other","Toned Milk",real.variant)),
            real.copy(catalogueIngredients=sellerTitleFixture("spin-shop","sku","Toned Milk")),
            real.copy(catalogueIngredients=sellerTitleFixture("spin-shop","sku","Toned Milk",real.variant,detail="Empty pouch")),
            real.copy(catalogueQuantity=qty.copy(fields=qty.fields.copy(packSize="250 ml"))),
            real.copy(catalogueQuantity=qty.copy(fields=qty.fields.copy(quantityDescription="2 pouches"))),
            real.copy(catalogueQuantity=qty.copy(fields=CatalogueQuantityFields(packSize="500 ml"))),
            real.copy(cataloguePurchaseLimit=SwiggyMcpClient.CataloguePurchaseLimit("spin-shop","sku",1))
        )
        val admitted = objections.mapIndexedNotNull { i, bad ->
            try { exercise("toned milk",1,"l",bad,null); null }
            catch (e: AssertionError) { "case $i: ${e.message}" }
        }
        assertTrue(admitted.joinToString("\n"), admitted.isEmpty())
    }

    @Test fun metricThenContainerIsNotAnOuterCountOrVesselCapacity() {
        for ((source, row, selected) in listOf(
            Triple("2 pouches of juice", Row("juice",2,"count","retail_units","pouch",quantityText="2"),variation("Juice","500 ml pouch")),
            Triple("2 bottles of juice", Row("juice",2,"count","retail_units","bottle",quantityText="2"),variation("Juice","500 ml pouch")),
            Triple("2 apples",Row("apples",2,"count","requested_pieces",quantityText="2"),variation("Apples","250 g pack"))
        )) assertSkuReview(prepare(wireRows(source,listOf(row))),selected,null)
        // A vessel's nominal capacity is not the amount of merchandise in the request.
        for (title in listOf("Measuring Cup","Water Bottle","Plastic Jar"))
            for (descriptor in listOf("500 ml bottle","$title, 500 ml"))
                exercise(title.lowercase(),1,"l",variation(title,descriptor),null)
    }

    @Test
    fun qualifiedSaleUnitNeedsWholeSkuDescriptorAndIndependentSize() {
        data class Case(val product: String, val container: String, val size: String,
                        val descriptor: String, val subtitleConflict: String)
        val cases = listOf(
            Case("paneer block", "block", "200 g", "1 sealed block", "2 blocks · 200 g"),
            Case("mixed fruit jam jar", "jar", "500 g", "1 glass jar", "1 jar · 250 g"),
            Case("laundry detergent bottle", "bottle", "1 L", "1 plastic bottle", "2 bottles · 1 L"),
        )

        fun titleEvidence(
            spin: String, sku: String, title: String, extraFields: Map<String, String> = emptyMap(),
        ): CatalogueIngredientEvidence {
            val fields = (listOf("title" to title) + extraFields.entries.map { it.key to it.value })
                .joinToString(",") { (key, value) -> "${JSONObject.quote(key)}:${JSONObject.quote(value)}" }
            val payload = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{$fields}}"""
            return requireNotNull(CatalogueIngredientEvidence.parse(
                JsonParser(payload).parseStrict(), spin, sku, emptySet(),
            ))
        }

        val qualifiedFailures = mutableListOf<String>()
        for ((index, c) in cases.withIndex()) {
            val source = "one ${c.product}"
            val preparation = prepare(wireRows(source, listOf(Row(
                c.product, 1, "count", "retail_units", c.container,
                source = source, quantityText = "one",
            ))))
            val item = preparation.items.single()
            val sku = "qualified-unit-$index"
            val spin = "qualified-spin-$index"
            fun offer(
                productTitle: String = c.product,
                variantName: String? = c.size,
                quantityDescription: String? = c.descriptor,
                subtitle: String? = null,
                displayVariant: String? = null,
                titleEvidenceSku: String = sku,
                quantityEvidenceSku: String = sku,
                catalogueFields: Map<String, String> = emptyMap(),
                quantityFields: CatalogueQuantityFields? = CatalogueQuantityFields(
                    variantName = variantName, quantityDescription = quantityDescription, subTitle = subtitle,
                ),
            ): RecommendationCandidate = RecommendationCandidate(
                spinId = spin, label = c.product, variant = displayVariant, subtitle = null,
                skuId = sku,
                catalogueQuantity = quantityFields?.let {
                    CatalogueQuantityEvidence(1, "search_variation", spin, quantityEvidenceSku, it)
                },
                catalogueIngredients = titleEvidence(spin, titleEvidenceSku, productTitle, catalogueFields),
            ).copy(subtitle = subtitle)

            // The undecorated, exact single-unit description remains a valid
            // baseline; separate typed metadata establishes both size and unit.
            val baseline = offer(quantityDescription = "1 ${c.container}")
            val baselineChecked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(baseline)))
            assertTrue("undecorated ${c.container} baseline",
                resolveSwiggyCartQuantity(baselineChecked, baseline) is SwiggyCartQuantityResolution.RetailProposal)
            assertTrue("baseline cart review", SwiggyCartReviewRequest.build(
                listOf(baselineChecked), mapOf(0 to baseline), emptySet(), preparation.auditedBasket,
            ) != null)

            val badOffers = listOf(
                "qualified as free" to offer(quantityDescription = "1 free ${c.container}"),
                "claims an inner unit" to offer(quantityDescription = "1 inner ${c.container}"),
                "claims two outer units" to offer(quantityDescription = "2 glass ${c.container}s"),
                "wrong whole product title" to offer(productTitle = "${c.product}s"),
                "title evidence belongs to another SKU" to offer(titleEvidenceSku = "different-sku"),
                "container lid is not the product" to offer(productTitle = "${c.product} lid"),
                "contradictory typed subtitle" to offer(subtitle = c.subtitleConflict),
                "display-only count and size" to offer(
                    variantName = null, quantityDescription = null,
                    displayVariant = "1 ${c.container}, ${c.size}", quantityFields = null,
                ),
                "size evidence belongs to another SKU" to offer(quantityEvidenceSku = "different-sku"),
                "unknown qualifying word" to offer(quantityDescription = "1 mystery ${c.container}"),
                "same-SKU ingredient snapshot contradicts typed size" to offer(
                    catalogueFields = mapOf("packSize" to "1 kg"),
                ),
                "same-SKU secondary snapshot names inner carton" to offer(
                    catalogueFields = mapOf("subTitle" to "inner carton"),
                ),
            )
            for ((reason, bad) in badOffers) {
                val assessed = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(bad)))
                assertTrue("$reason: ${c.product}", resolveSwiggyCartQuantity(assessed, bad) is SwiggyCartQuantityResolution.Held)
                assertNull(reason, SwiggyCartReviewRequest.build(
                    listOf(assessed), mapOf(0 to bad), emptySet(), preparation.auditedBasket,
                ))
            }
            if (c.container == "jar") {
                val pouchSubtitle = offer(subtitle = "1 pouch")
                val pouchChecked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(pouchSubtitle)))
                assertTrue("subtitle names pouch, not jar",
                    resolveSwiggyCartQuantity(pouchChecked, pouchSubtitle) is SwiggyCartQuantityResolution.Held)
                assertNull(SwiggyCartReviewRequest.build(
                    listOf(pouchChecked), mapOf(0 to pouchSubtitle), emptySet(), preparation.auditedBasket,
                ))
                val holder = offer(productTitle = "mixed fruit jam holder for jar")
                val holderChecked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(holder)))
                assertTrue("holder for jar is not jam", resolveSwiggyCartQuantity(holderChecked, holder) is SwiggyCartQuantityResolution.Held)
                assertNull(SwiggyCartReviewRequest.build(
                    listOf(holderChecked), mapOf(0 to holder), emptySet(), preparation.auditedBasket,
                ))
            }

            // Qualified natural descriptions are the positive regression target:
            // title identity, independent physical size, and named count all bind
            // to this same sellable SKU.
            val qualified = offer()
            val qualifiedChecked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(qualified)))
            val qualifiedResolution = resolveSwiggyCartQuantity(qualifiedChecked, qualified)
            val qualifiedRequest = SwiggyCartReviewRequest.build(
                listOf(qualifiedChecked), mapOf(0 to qualified), emptySet(), preparation.auditedBasket,
            )
            if (qualifiedResolution !is SwiggyCartQuantityResolution.RetailProposal || qualifiedRequest == null) {
                qualifiedFailures += "${c.product}: resolution=$qualifiedResolution, cart=${qualifiedRequest != null}"
            } else {
                assertEquals(qualified.skuId, qualifiedRequest.requestedItems.single().skuId)
                assertEquals(1, qualifiedRequest.requestedItems.single().quantity)
            }

            val explicitSource = when (c.container) {
                "block" -> "4 paneer blocks 200 g each"
                "jar" -> "2 mixed fruit jam jars 500 g each"
                else -> null
            }
            if (explicitSource != null) {
                val sourceCount = if (c.container == "block") 4 else 2
                val mass = if (c.container == "block") 200 else 500
                val explicitPreparation = prepare(wireRows(explicitSource, listOf(Row(
                    c.product, sourceCount, "count", "retail_units", c.container,
                    source = explicitSource, quantityText = sourceCount.toString(),
                    packValue = mass, packUnit = "g", packText = mass.toString(),
                ))))
                val explicitItem = explicitPreparation.items.single()
                val exactOffer = offer()
                val exactChecked = assessSwiggyIntentQuantity(explicitItem, SwiggyMcpClient.Recommendations(listOf(exactOffer)))
                val exactResolution = resolveSwiggyCartQuantity(exactChecked, exactOffer)
                val exactCart = SwiggyCartReviewRequest.build(
                    listOf(exactChecked), mapOf(0 to exactOffer), emptySet(), explicitPreparation.auditedBasket,
                )
                if (exactResolution !is SwiggyCartQuantityResolution.RetailProposal || exactCart == null) {
                    qualifiedFailures += "$explicitSource: resolution=$exactResolution, cart=${exactCart != null}"
                } else {
                    assertEquals(exactOffer.skuId, exactCart.requestedItems.single().skuId)
                    assertEquals(sourceCount, exactCart.requestedItems.single().quantity)
                }
                val wrongSize = offer(variantName = if (mass == 200) "250 g" else "750 g")
                val wrongSizeChecked = assessSwiggyIntentQuantity(explicitItem,
                    SwiggyMcpClient.Recommendations(listOf(wrongSize)))
                assertTrue("wrong per-unit size $explicitSource",
                    resolveSwiggyCartQuantity(wrongSizeChecked, wrongSize) is SwiggyCartQuantityResolution.Held)
                assertNull(SwiggyCartReviewRequest.build(
                    listOf(wrongSizeChecked), mapOf(0 to wrongSize), emptySet(), explicitPreparation.auditedBasket,
                ))
            }
        }
        assertTrue("qualified sale-unit positives: ${qualifiedFailures.joinToString()}", qualifiedFailures.isEmpty())
    }

    @Test
    fun highSourcePiecesReachReviewOnlyAsTheExactSkuCartQuotient() {
        data class Case(val source: String, val name: String, val pieces: Int, val perSku: Int, val cartUnits: Int)
        val cases = listOf(
            Case("50 pieces of cotton wicks", "cotton wicks", 50, 10, 5),
            Case("100 paper filters", "paper filters", 100, 5, 20),
            Case("24 limes", "limes", 24, 6, 4),
        )
        for ((index, c) in cases.withIndex()) {
            val prep = prepare(wireRows(c.source, listOf(Row(c.name, c.pieces, "piece", "requested_pieces",
                quantityText = c.pieces.toString()))))
            val item = prep.items.single()
            assertEquals(Quantity.Count(c.pieces), item.quantity)
            assertTrue(item.logicalPieceCount)
            assertEquals(c.source, item.rawText)
            val offer = candidate("piece-$index", c.name, sku = "sku-piece-$index",
                quantityFields = CatalogueQuantityFields(variantName = "${c.perSku} pieces"))
            val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(offer)))
            assertEquals(c.source, SwiggyCartQuantityResolution.Exact(c.cartUnits), resolveSwiggyCartQuantity(checked, offer))
            val request = requireNotNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to offer), emptySet(), prep.auditedBasket))
            assertEquals(offer.skuId, request.requestedItems.single().skuId)
            assertEquals(c.cartUnits, request.requestedItems.single().quantity)
            assertTrue(request.quantityProposals.isEmpty())
        }
    }

    @Test
    fun highBarePiecesRequireCompleteMatchingSellerNamesForTheCurrentSku() {
        val prep = prepare(wireRows("100 paper filters", listOf(Row("paper filters", 100, "piece",
            "requested_pieces", quantityText = "100"))))
        val sku = "sku-filters"
        fun names(boundSku: String, vararg fields: Pair<String, String>): CatalogueIngredientEvidence {
            val raw = fields.joinToString(",") { (k, v) -> "${JSONObject.quote(k)}:${JSONObject.quote(v)}" }
            return requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(
                """{"version":1,"source":"search_variation","spinId":"spin-filters","skuId":"$boundSku","fields":{$raw}}"""
            ).parseStrict(), "spin-filters", boundSku, emptySet()))
        }
        val decorated = candidate("filters", "Paper Filters · 5 pieces", variant = "5 pieces", sku = sku,
            quantityFields = CatalogueQuantityFields(variantName = "5 pieces")).copy(
                catalogueIngredients = names(sku, "productName" to "Paper Filters"))
        fun check(offer: RecommendationCandidate) =
            assessSwiggyIntentQuantity(prep.items.single(), SwiggyMcpClient.Recommendations(listOf(offer)))
        val checked = check(decorated)
        assertEquals(SwiggyCartQuantityResolution.Exact(20), resolveSwiggyCartQuantity(checked, decorated))
        val request = requireNotNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to decorated), emptySet(), prep.auditedBasket))
        assertEquals(sku, request.requestedItems.single().skuId)
        assertEquals(20, request.requestedItems.single().quantity)

        for ((reason, bad) in mapOf(
            "modified display label despite exact typed name" to decorated.copy(label = "Reusable Paper Filters · 5 pieces"),
            "substring display label despite exact typed name" to decorated.copy(label = "Paper Filters Holder"),
            "modified typed name despite exact display label" to decorated.copy(label = "Paper Filters",
                catalogueIngredients = names(sku, "productName" to "Reusable Paper Filters")),
            "second typed title disagrees" to decorated.copy(catalogueIngredients = names(sku,
                "productName" to "Paper Filters", "itemName" to "Paper Filters Holder")),
            "exact title transplanted from another SKU" to decorated.copy(
                catalogueIngredients = names("stale-sku", "title" to "Paper Filters")),
            "exact noun occurs only in a subtitle" to decorated.copy(label = "Filter Holder", subtitle = "Paper Filters",
                catalogueIngredients = names(sku, "subTitle" to "Paper Filters")),
            "display variant not corroborated by typed quantity fields" to decorated.copy(
                label = "Paper Filters · standard", variant = "standard"),
        )) {
            val assessed = check(bad)
            assertTrue(reason, resolveSwiggyCartQuantity(assessed, bad) is SwiggyCartQuantityResolution.Held)
            assertNull(reason, SwiggyCartReviewRequest.build(listOf(assessed), mapOf(0 to bad), emptySet(), prep.auditedBasket))
        }
    }

    @Test
    fun highSourcePiecesCannotRoundOrBypassCartCapSellerCapOrSkuEvidence() {
        val source = "100 paper filters"
        val prep = prepare(wireRows(source, listOf(Row("paper filters", 100, "piece", "requested_pieces", quantityText = "100"))))
        fun offer(size: Int) = candidate("filters", "Paper Filters", sku = "sku-filters",
            quantityFields = CatalogueQuantityFields(packSize = "$size pieces"))
        val exact = offer(5)
        val capped = exact.copy(cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(exact.spinId,
            requireNotNull(exact.skuId), 19))
        for ((reason, bad) in mapOf(
            "one-piece SKU would exceed twenty cart units" to offer(1),
            "inexact quotient" to offer(6),
            "divisor belongs to a different SKU" to exact.copy(skuId = "changed-sku"),
            "display-only divisor" to exact.copy(variant = "5 pieces", catalogueQuantity = null),
            "seller permits only nineteen" to capped,
        )) {
            val checked = assessSwiggyIntentQuantity(prep.items.single(), SwiggyMcpClient.Recommendations(listOf(bad)))
            val resolution = resolveSwiggyCartQuantity(checked, bad)
            assertTrue(reason, resolution is SwiggyCartQuantityResolution.Held)
            if (bad === capped) assertEquals(SwiggyCartQuantityResolution.Held("seller_limit_exceeded"), resolution)
            assertNull(reason, SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to bad), emptySet(), prep.auditedBasket))
        }
    }

    @Test
    fun highPiecesUseOnlyACompleteConjunctionBetweenBoundItems() {
        val left = "36 tealight candles"
        val right = "2 kilo rice"
        val rows = listOf(Row("tealight candles", 36, "piece", "requested_pieces", source = left, quantityText = "36"),
            Row("rice", 2, "kg", "physical_total", source = right, quantityText = "2"))
        for (gap in listOf(" and ", " aur ", ", ")) {
            assertEquals(2, prepare(wireRows(left + gap + right, rows)).items.size)
        }
        for (source in listOf("aur $left and $right", "$left and $right aur", "$left aur nahi $right",
                "$left aur 3 $right", "$left aur if available $right")) {
            assertThrows(source, IllegalArgumentException::class.java) { prepare(wireRows(source, rows)) }
        }
    }

    @Test
    fun highPieceAuditCannotPromoteRetailDoseModelOrIncompleteSourceToPieces() {
        fun high(name: String, span: String) =
            Row(name, 50, "piece", "requested_pieces", source = span, quantityText = "50")
        val cases = listOf(
            "50 packets of cotton wicks" to high("cotton wicks", "50 packets of cotton wicks"),
            "50 dabba chai" to high("dabba chai", "50 dabba chai"),
            "50 mg iron" to high("mg iron", "50 mg iron"),
            "50 doses of mouthwash" to high("doses of mouthwash", "50 doses of mouthwash"),
            "Model 50 paper filters" to high("paper filters", "Model 50 paper filters"),
            "50 unbleached paper filters" to high("paper filters", "50 unbleached paper filters"),
            "50 kagaz ke filter" to high("paper filters", "50 kagaz ke filter"),
            "50 paper filters if unbleached" to high("paper filters", "50 paper filters"),
            "don't get the 50-pack of paper filters" to high("paper filters", "50-pack of paper filters"),
        )
        for ((instruction, row) in cases) {
            val body = wireRows(instruction, listOf(row))
            assertThrows(instruction, IllegalArgumentException::class.java) { prepare(body) }
        }
        val instruction = "50 cotton wicks and 100 paper filters"
        val swapped = wireRows(instruction, listOf(
            Row("paper filters", 100, "piece", "requested_pieces", source = "100 paper filters", quantityText = "100"),
            high("cotton wicks", "50 cotton wicks"),
        ))
        assertThrows("Audit indices reversed against original source order", IllegalArgumentException::class.java) { prepare(swapped) }
        val valid = wireRows("50 paper filters", listOf(high("paper filters", "50 paper filters")))
        val wrongClaim = valid.replaceFirst("\"quantity_unit\":\"piece\"", "\"quantity_unit\":\"count\"")
        assertTrue(valid != wrongClaim)
        assertThrows("A count claim cannot be projected as high pieces", IllegalArgumentException::class.java) { prepare(wrongClaim) }
        assertThrows("An unprojected high count cannot bypass the discrete count cap", IllegalArgumentException::class.java) {
            prepare(wireRows("50 paper filters", listOf(high("paper filters", "50 paper filters").copy(unit = "count"))))
        }
    }

    @Test
    fun typedAbsenceAndNoAdditionStayDistinctThroughRecommendationWireAndSameSkuEvidence() {
        val cases = listOf(
            Triple("one soap without fragrance", "soap", IngredientPredicate(IngredientPredicateOperator.ABSENT, "fragrance")),
            Triple("one cereal no added sugar", "cereal", IngredientPredicate(IngredientPredicateOperator.NO_ADDITION, "sugar")),
        )
        for ((instruction, name, predicate) in cases) {
            val item = prepare(wireRows(instruction, listOf(Row(
                name, 1, "count", "requested_pieces",
                requirements = listOf(Requirement(
                    if (predicate.operator == IngredientPredicateOperator.ABSENT) "without fragrance" else "no added sugar",
                    "ingredient", listOf(predicate),
                )),
            )))).items.single()
            val goodFields = if (predicate.operator == IngredientPredicateOperator.ABSENT) "Soap no fragrance" else "No added sugar"
            val good = candidate(name, name.replaceFirstChar(Char::uppercase), sku = "sku-$name",
                ingredientField = goodFields)
            assertTrue(isSwiggyCandidateAllowed(item, good))
            assertEquals(listOf(predicate), SwiggyMcpClient.recommendationPredicates(
                listOf(swiggyRecommendationQuery(item)), listOf(item.strictMatchPhrase),
                listOf(item.ingredientProvenance), listOf(item))?.single())
            val wrongStrength = if (predicate.operator == IngredientPredicateOperator.ABSENT) "Soap no added fragrance" else "No sugar"
            assertFalse(isSwiggyCandidateAllowed(item, candidate(name, name, sku = "sku-$name", ingredientField = wrongStrength)))
            assertFalse(isSwiggyCandidateAllowed(item, good.copy(skuId = "other-sku")))
        }
    }

    @Test
    fun familiarLiteralIngredientAlarmsHoldSellerDowngradesAndMissingOrWrongTypedClaims() {
        val cases = listOf(
            Triple("sugar-free cereal", "sugar-free", IngredientPredicate(IngredientPredicateOperator.ABSENT, "sugar")),
            Triple("no added salt chips", "no added salt", IngredientPredicate(IngredientPredicateOperator.NO_ADDITION, "salt")),
        )
        for ((source, literal, expected) in cases) {
            val downgraded = wireRows(source, listOf(Row("item", null, "unspecified", "unstated",
                requirements = listOf(Requirement(literal, "seller")))))
            val review = GroceryIntentInterpretedReview.parse(downgraded, source)
            assertTrue(source, review.holdReasons.contains(
                GroceryIntentInterpretedHoldReason(GroceryIntentInterpretedHoldCode.UNSUPPORTED_PROPERTY, 0)))
            assertThrows(IntentNeedsReviewException::class.java) { review.prepareForReview() }

            val wrongOperator = if (expected.operator == IngredientPredicateOperator.NO_ADDITION) {
                IngredientPredicate(IngredientPredicateOperator.ABSENT, expected.operand)
            } else {
                IngredientPredicate(IngredientPredicateOperator.NO_ADDITION, expected.operand)
            }
            val wrong = GroceryIntentInterpretedReview.parse(wireRows(source, listOf(Row(
                "item", null, "unspecified", "unstated", requirements = listOf(
                    Requirement(literal, "ingredient", listOf(wrongOperator)),
                ),
            ))), source)
            assertTrue("wrong operator: $source", wrong.holdReasons.contains(
                GroceryIntentInterpretedHoldReason(GroceryIntentInterpretedHoldCode.UNSUPPORTED_PROPERTY, 0)))

            assertThrows(IllegalArgumentException::class.java) { prepare(wireRows(source, listOf(Row("item",
                null, "unspecified", "unstated", requirements = listOf(Requirement(literal, "ingredient", listOf(expected))))))) }
            val faithful = prepare(wireRows(source, listOf(Row(source.substringAfterLast(' '), null, "unspecified", "unstated",
                requirements = listOf(Requirement(literal, "ingredient", listOf(expected))))))).items.single()
            assertEquals(listOf(expected), faithful.auditedIntent()!!.predicates())
        }

        val omittedSource = "gluten-free oats"
        val omitted = GroceryIntentInterpretedReview.parse(wireRows(omittedSource,
            listOf(Row("oats", null, "unspecified", "unstated"))), omittedSource)
        assertTrue(omitted.holdReasons.contains(
            GroceryIntentInterpretedHoldReason(GroceryIntentInterpretedHoldCode.UNSUPPORTED_PROPERTY, 0)))
    }

    @Test
    fun unsaltedIsStillAConservativeAlarmButCannotBeInterpretedAsSaltAbsence() {
        val source = "unsalted cashews"
        val omitted = GroceryIntentInterpretedReview.parse(wireRows(source,
            listOf(Row("cashews", null, "unspecified", "unstated"))), source)
        assertTrue(omitted.holdReasons.contains(
            GroceryIntentInterpretedHoldReason(GroceryIntentInterpretedHoldCode.UNSUPPORTED_PROPERTY, 0)))

        val falseTypedAbsence = GroceryIntentInterpretedReview.parse(wireRows(source, listOf(Row(
            "cashews", null, "unspecified", "unstated",
            requirements = listOf(Requirement("unsalted", "ingredient", listOf(
                IngredientPredicate(IngredientPredicateOperator.ABSENT, "salt"),
            ))),
        ))), source)
        assertTrue(falseTypedAbsence.holdReasons.contains(
            GroceryIntentInterpretedHoldReason(GroceryIntentInterpretedHoldCode.UNSUPPORTED_PROPERTY, 0)))
        for (word in listOf("unsalted", "unsweetened", "unflavoured")) {
            val row = Row("cashews", null, "unspecified", "unstated", requirements = listOf(Requirement(word, "seller")))
            val faithful = prepare(wireRows("$word cashews", listOf(row))).items.single()
            assertTrue(faithful.auditedIntent()!!.predicates().isEmpty())
            for (scoped in listOf("not $word cashews", "biscuits made with $word cashews", "$word* cashews")) {
                val review = GroceryIntentInterpretedReview.parse(wireRows(scoped, listOf(row)), scoped)
                assertTrue(scoped, review.holdReasons.isNotEmpty())
            }
        }
        for (other in listOf("biscuits coated in unsalted butter", "biscuits (unsalted butter filling)")) {
            val row = Row("biscuits", null, "unspecified", "unstated", requirements = listOf(Requirement("unsalted", "seller")))
            assertTrue(GroceryIntentInterpretedReview.parse(wireRows(other, listOf(row)), other).holdReasons.isNotEmpty())
        }
    }

    @Test
    fun conservativeIngredientAlarmDocumentsBrandAndScopeFalsePositivesWithoutChangingOtherSellerClaims() {
        // This may be a brand or scoped wording, not the shopper's ingredient
        // intent. The generic alarm still holds; it never infers or rewrites meaning.
        for ((source, requirement) in listOf(
            "Sugar Free gum" to "Sugar Free",
            "gluten-free oats for breakfast" to "gluten-free",
        )) {
            val review = GroceryIntentInterpretedReview.parse(wireRows(source, listOf(Row(
                if (source.startsWith("Sugar")) "gum" else "oats", null, "unspecified", "unstated",
                requirements = listOf(Requirement(requirement, "seller")),
            ))), source)
            assertTrue(source, review.holdReasons.contains(
                GroceryIntentInterpretedHoldReason(GroceryIntentInterpretedHoldCode.UNSUPPORTED_PROPERTY, 0)))
        }

        val unsweetened = "unsweetened cocoa"
        val unchangedSeller = prepare(wireRows(unsweetened, listOf(Row("cocoa", null, "unspecified", "unstated",
            requirements = listOf(Requirement("unsweetened", "seller")))))).items.single()
        assertEquals("cocoa", unchangedSeller.query)
        assertTrue(unchangedSeller.auditedIntent()!!.predicates().isEmpty())
    }

    @Test
    fun expectedBasketRejectsRemovalReorderingAndCrossBasketTransplant() {
        val instruction = "one milk packet, two bananas"
        val first = prepare(wireRows(instruction, listOf(
            Row("milk", 1, "pack", "retail_units", "pack", source = "one milk packet"),
            Row("bananas", 2, "count", "requested_pieces", source = "two bananas"),
        )))
        val second = prepare(wireRows(instruction, listOf(
            Row("milk", 1, "pack", "retail_units", "pack", source = "one milk packet"),
            Row("bananas", 2, "count", "requested_pieces", source = "two bananas"),
        )))
        val milkOffer = offer("milk", "Milk Packet", "500 ml")
        val bananaOffer = candidate("bananas", "Bananas", sku = "sku-bananas",
            quantityFields = CatalogueQuantityFields(variantName = "1 piece"))
        val candidates = mapOf(0 to milkOffer, 1 to bananaOffer)
        assertNull(SwiggyCartReviewRequest.build(emptyList(), emptyMap(), emptySet(), first.auditedBasket))
        assertNull(SwiggyCartReviewRequest.build(first.items.dropLast(1), mapOf(0 to milkOffer), emptySet(), first.auditedBasket))
        assertNull(SwiggyCartReviewRequest.build(first.items.reversed(), mapOf(0 to bananaOffer, 1 to milkOffer), emptySet(), first.auditedBasket))
        val transplanted = listOf(first.items.first(), second.items.last())
        assertNull(SwiggyCartReviewRequest.build(transplanted, candidates, emptySet(), first.auditedBasket))
        val assessed = first.items.mapIndexed { index, item -> assessSwiggyIntentQuantity(item,
            SwiggyMcpClient.Recommendations(listOf(candidates.getValue(index)))) }
        assertTrue(SwiggyCartReviewRequest.build(assessed, candidates, emptySet(), first.auditedBasket) != null)
    }

    @Test
    fun enforcedDietaryPropertyNeedNotBeRepeatedInTheTitle() {
        val predicate = IngredientPredicate(IngredientPredicateOperator.ABSENT, "gluten")
        val item = prepare(wireRows("gluten free oats", listOf(Row("oats", null, "unspecified", "unstated",
            requirements = listOf(Requirement("gluten free", "ingredient", listOf(predicate))))))).items.single()
        assertEquals("oats", item.query)
        val good = candidate("oats", "Oats", sku = "sku-oats", ingredientField = "Gluten free")
        assertTrue(isSwiggyCandidateAllowed(item, good))
        assertEquals(SwiggyCartQuantityResolution.Exact(1), resolveSwiggyCartQuantity(
            assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(good))), good))
        assertFalse(isSwiggyCandidateAllowed(item, good.copy(catalogueIngredients = null)))
        val faithful = wireRows("gluten free oats", listOf(Row("oats", null, "unspecified", "unstated",
            requirements = listOf(Requirement("gluten free", "ingredient", listOf(predicate))))))
        val omitted = faithful.replaceAfter("\"audit\":", faithful.substringAfter("\"audit\":")
            .replace(predicatesJson(listOf(predicate)), "[]"))
        assertThrows(IllegalArgumentException::class.java) { prepare(omitted) }
    }

    @Test
    fun combinedIngredientRequirementsCannotExceedRecommendationRowCapacity() {
        val predicates = (0 until 17).map {
            IngredientPredicate(IngredientPredicateOperator.ABSENT, "ingredient " + ('a' + it))
        }
        fun body(size: Int) = wireRows("oats without first group and second group", listOf(
            Row("oats", null, "unspecified", "unstated", requirements = listOf(
                Requirement("without first group", "ingredient", predicates.take(8)),
                Requirement("second group", "ingredient", predicates.drop(8).take(size - 8)),
            ))))
        val source = "oats without first group and second group"
        val withinCapacity = GroceryIntentInterpretedReview.parse(body(16), source)
        assertThrows(IntentNeedsReviewException::class.java) { withinCapacity.prepareForReview() }
        assertThrows(IllegalArgumentException::class.java) { GroceryIntentInterpretedReview.parse(body(17), source) }
    }

    @Test
    fun unsupportedPropertyTypesStayVisibleInsteadOfTrustingSellerTokenOverlap() {
        for (property in listOf("vegetarian", "low sodium", "unsweetened")) {
            val instruction = "$property biscuits"
            val hold = assertThrows(IntentNeedsReviewException::class.java) {
                prepare(wireRows(instruction, listOf(Row("biscuits", null, "unspecified", "unstated",
                    requirements = listOf(Requirement(property, "unsupported")), auditIssues = listOf("unknown")))))
            }
            assertEquals(listOf(instruction), hold.affectedSourceText)
        }
    }

    @Test
    fun completeSellerPropertySubjectCannotLoseItsRequirement() {
        val instruction = "organic organic milk"
        val prepared = prepare(wireRows(instruction, listOf(Row(instruction, null, "unspecified", "unstated",
            requirements = listOf(Requirement("organic organic", "seller"))))))
        assertEquals(instruction, requireNotNull(validatedSellerPropertyRequirement(prepared.items.single())).subject)
    }

    @Test
    fun sellerPropertiesStayAuditedAndRequireSameSkuEvidenceForFinalReview() {
        val lowFat = wireRows("low fat milk", listOf(Row(
            "milk", null, "unspecified", "unstated", requirements = listOf(Requirement("low fat", "seller")))))
        val preparation = prepare(lowFat)
        val item = preparation.items.single()
        val requirement = requireNotNull(validatedSellerPropertyRequirement(item))
        assertEquals("milk", requirement.subject)
        assertEquals(listOf("r0:7"), requirement.properties)
        assertEquals(listOf(requirement), SwiggyMcpClient.recommendationSellerProperties(
            listOf(swiggyRecommendationQuery(item)), listOf(item.strictMatchPhrase), listOf(item)))

        val unassessed = candidate("milk", "Milk low fat", sku = "sku-milk", ingredientField = "Milk low fat")
        assertFalse(isSwiggyCandidateAllowed(item, unassessed))
        val ingredients = """{"version":1,"source":"search_variation","spinId":"spin-milk","skuId":"sku-milk","fields":{"title":"Milk low fat","variantName":"Milk low fat"}}"""
        val projection = """{"spinId":"spin-milk","skuId":"sku-milk","label":"Milk low fat","variant":null,"subtitle":null,"catalogueIngredients":$ingredients}"""
        val receipt = """{"policy":"seller-assessment-v3","snapshotFingerprint":"${"a".repeat(64)}","requirement":${payloadJson(requirement)},"candidate":$projection,"properties":["r0:7"]}"""
        val rawCandidate = JsonParser(projection).parseStrict() as JsonValue.Obj
        val clean = unassessed.copy(sellerAssessment = SwiggySellerAssessment.parse(
            JsonParser(receipt).parseStrict(), rawCandidate, requirement, unassessed))
        assertTrue(isSwiggyCandidateAllowed(item, clean))
        assertFalse(isSwiggyCandidateAllowed(item, clean.copy(label = "Full cream milk")))
        assertFalse(isSwiggyCandidateAllowed(item, clean.copy(catalogueIngredients = null)))
        assertFalse(isSwiggyCandidateAllowed(item, clean.copy(catalogueIngredientsInvalid = true)))

        val tampered = item.copy(query = "full cream milk")
        assertThrows(IllegalArgumentException::class.java) { validatedSellerPropertyRequirement(tampered) }
        val downgraded = item.copy(intentQuantityProvenance = item.intentQuantityProvenance!!.copy(audited = null))
        assertThrows(IllegalArgumentException::class.java) { validatedSellerPropertyRequirement(downgraded) }

        val assessed = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(clean)))
        assertTrue(SwiggyCartReviewRequest.build(listOf(assessed), mapOf(0 to clean), emptySet(), preparation.auditedBasket) != null)
        assertNull(SwiggyCartReviewRequest.build(listOf(assessed), mapOf(0 to clean.copy(catalogueIngredients = null)),
            emptySet(), preparation.auditedBasket))

        val conflicting = candidate("milk", "Milk", sku = "sku-milk", ingredientField = "Milk full cream")
        val reconciled = SwiggyMcpClient.reconcileCatalogueVetoes(listOf(
            SwiggyMcpClient.Recommendations(listOf(clean)), SwiggyMcpClient.Recommendations(listOf(conflicting)),
        ))
        assertTrue(reconciled.all { it.candidates.single().catalogueIngredientsInvalid })
        assertFalse(isSwiggyCandidateAllowed(item, reconciled.first().candidates.single()))
    }

    @Test
    fun holdDiagnosticsCannotBeClearedToAuthorizeAnUnsupportedReview() {
        val instruction = "freshly prepared biscuits"
        val review = GroceryIntentInterpretedReview.parse(wireRows(instruction,
            listOf(Row("biscuits", null, "unspecified", "unstated",
                requirements = listOf(Requirement("freshly prepared", "unsupported")), auditIssues = listOf("unknown")))), instruction)
        assertTrue(review.holdReasons.contains(GroceryIntentInterpretedHoldReason(GroceryIntentInterpretedHoldCode.UNSUPPORTED_PROPERTY, 0)))
        assertThrows(UnsupportedOperationException::class.java) {
            (review.holdReasons as MutableSet<GroceryIntentInterpretedHoldReason>).clear()
        }
        assertThrows(IntentNeedsReviewException::class.java) { review.prepareForReview() }
    }

    @Test
    fun literalRequirementBindingAndIndependentAuditMustAgree() {
        val source = "low fat milk"
        val valid = wireRows(source, listOf(Row("milk", null, "unspecified", "unstated",
            requirements = listOf(Requirement("low fat", "seller")))))
        for (tampered in listOf(
            valid.replace("\"requirements\":[[{\"source_text\":\"low fat\",\"kind\":\"seller\",\"ingredient_predicates\":[]}]]", "\"requirements\":[[]]"),
            valid.replace("\"id\":\"r0:7\"", "\"id\":\"r1:8\""),
            valid.replace("\"kind\":\"seller\"", "\"kind\":\"ingredient\""),
            valid.replace("\"source_text\":\"low fat\"", "\"source_text\":\"low\""),
            valid.replace("\"requirements\":[{\"id\":\"r0:7\",\"kind\":\"seller\",\"ingredient_predicates\":[]}]}],\"source\"",
                "\"requirements\":[]}],\"source\""),
            valid.replaceFirst("\"ingredient_predicates\":[]", "\"ingredient_predicates\":[{\"operator\":\"absent\",\"operand\":\"sugar\"}]") ,
            valid.replace("\"package_size_role\":\"unstated\"", "\"package_size_role\":\"per_unit_mass\""),
        )) assertTrue("Must reject altered source/audit requirements", runCatching {
            GroceryIntentInterpretedReview.parse(tampered, source)
        }.isFailure)
    }

    @Test
    fun physicalTotalsAndPerUnitSizesRemainDifferentDimensions() {
        val total = prepare(wireRows("half kilo rice", listOf(Row("rice", 0.5, "kg", "physical_total")))).items.single()
        val rice = offer("rice", "Rice", "250 g")
        assertEquals(SwiggyCartQuantityResolution.Exact(2), resolveSwiggyCartQuantity(
            assessSwiggyIntentQuantity(total, SwiggyMcpClient.Recommendations(listOf(rice))), rice))
        val wrongDivisor = offer("rice", "Rice", "300 g")
        assertTrue(resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(total,
            SwiggyMcpClient.Recommendations(listOf(wrongDivisor))), wrongDivisor) is SwiggyCartQuantityResolution.Held)

        val source = "two milk packets 500 ml each"
        val pack = prepare(wireRows(source, listOf(Row("milk", 2, "pack", "retail_units", "packet",
            packValue = 500, packUnit = "ml", packText = "500")))).items.single()
        val correct = offer("milk", "Milk", "500 ml")
        val checked = assessSwiggyIntentQuantity(pack, SwiggyMcpClient.Recommendations(listOf(correct)))
        assertEquals(2, (resolveSwiggyCartQuantity(checked, correct) as SwiggyCartQuantityResolution.RetailProposal).cartUnits)
        val wrongSize = offer("milk", "Milk", "750 ml")
        assertTrue(resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(pack,
            SwiggyMcpClient.Recommendations(listOf(wrongSize))), wrongSize) is SwiggyCartQuantityResolution.Held)
        assertThrows(IntentNeedsReviewException::class.java) {
            prepare(wireRows(source, listOf(Row("milk", 2, "pack", "retail_units", "packet"))))
        }
    }

    @Test
    fun interpretedPhysicalTotalUsesSameSkuPackSizeForExactDivisor() {
        val source = "1000 ml juice in 250 ml packs"
        val preparation = prepare(wireRows(source, listOf(Row(
            "juice", 1000, "ml", "physical_total", source = source, quantityText = "1000",
            packValue = 250, packUnit = "ml", packText = "250",
        ))))
        val item = preparation.items.single()

        assertEquals("juice 250 ml", item.query)
        assertEquals(item.query, item.strictMatchPhrase)
        assertEquals("1000 ml juice 250 ml", swiggyRecommendationQuery(item))
        val exact = candidate("juice", "Juice", sku = "sku-juice-250",
            quantityFields = CatalogueQuantityFields(variantName = "standard", packSize = "250 ml"))
        assertTrue(isSwiggyCandidateAllowed(item, exact))
        assertEquals(SwiggyCartQuantityResolution.Exact(4), resolveSwiggyCartQuantity(
            assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(exact))), exact))
        val request = SwiggyCartReviewRequest.build(
            listOf(assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(exact)))),
            mapOf(0 to exact), emptySet(), preparation.auditedBasket,
        )
        assertEquals(4, requireNotNull(request).requestedItems.single().quantity)

        for (fields in listOf(
            CatalogueQuantityFields(variantName = "standard", packSize = "300 ml"),
            CatalogueQuantityFields(variantName = "standard", packSize = "250 g"),
            CatalogueQuantityFields(variantName = "standard"),
        )) {
            val wrong = candidate("juice", "Juice", sku = "sku-juice-wrong-${fields.packSize}", quantityFields = fields)
            assertTrue(resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(item,
                SwiggyMcpClient.Recommendations(listOf(wrong))), wrong) is SwiggyCartQuantityResolution.Held)
        }
    }

    @Test
    fun interpretedPhysicalTotalTreatsTypedSingleOuterAsOneSkuNotAnExtraMeasure() {
        val source = "1 litre juice"
        val prep = prepare(wireRows(source, listOf(Row("juice", 1, "l", "physical_total", quantityText = "1"))))
        val item = prep.items.single()
        for ((fields, cartUnits) in listOf(
            CatalogueQuantityFields(packSize = "250 ml") to 4,
            CatalogueQuantityFields(packSize = "250 ml", quantityDescription = "1 bottle") to 4,
            CatalogueQuantityFields(variantName = "250 ml", quantityDescription = "1 bottle") to 4,
            CatalogueQuantityFields(variantName = "1 L", packSize = "1000 ml", quantityDescription = "1 bottle") to 1,
        )) {
            val offer = candidate("juice", "Juice", sku = "sku-juice", quantityFields = fields)
            val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(offer)))
            assertEquals("Typed seller facts: $fields", SwiggyCartQuantityResolution.Exact(cartUnits),
                resolveSwiggyCartQuantity(checked, offer))
            val request = requireNotNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to offer),
                emptySet(), prep.auditedBasket))
            assertEquals(cartUnits, request.requestedItems.single().quantity)
            assertEquals(offer.skuId, request.requestedItems.single().skuId)
            assertTrue(request.quantityProposals.isEmpty())
        }
        val conflicting = candidate("juice", "Juice", sku = "sku-juice", quantityFields =
            CatalogueQuantityFields(variantName = "1 L", packSize = "500 ml", quantityDescription = "1 bottle"))
        val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(conflicting)))
        assertTrue(resolveSwiggyCartQuantity(checked, conflicting) is SwiggyCartQuantityResolution.Held)
        assertNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to conflicting), emptySet(), prep.auditedBasket))
    }

    @Test
    fun finalHarEkUnitClausePreservesBothBoundAmountsAtOriginalWireOffsets() {
        val dahi = "Plain dahi ki do dibbi, 200 gram har ek."
        val chocolate = "dark chocolate ke do bar, har ek 100 g"
        val juice = "juice ke do carton, har ek 250 ml"
        fun retail(source: String, name: String, outer: String, amount: Int, unit: String, vararg seller: String) =
            Row(name, 2, "count", "retail_units", outer, source = source, quantityText = "do",
                packValue = amount, packUnit = unit, packText = amount.toString(),
                requirements = seller.map { Requirement(it, "seller") })
        val originals = listOf(retail(dahi, "Plain dahi", "tub", 200, "g", "Plain", "dibbi"),
            retail(chocolate, "Dark chocolate bar", "bar", 100, "g", "dark", "bar"),
            retail(juice, "juice", "carton", 250, "ml"))
        for (includeDibbiSellerClaims in listOf(true, false)) {
            val rows = originals.mapIndexed { i, row ->
                if (i == 0 && !includeDibbiSellerClaims) row.copy(requirements = emptyList()) else row
            }
            val source = rows.joinToString("; ") { it.source }
            val wire = wireRows(source, rows.map { row ->
                val ek = source.indexOf(row.source) + row.source.indexOf("har ek") + 4
                row.copy(unassigned = listOf(GroceryIntentReviewV2Quote("ek", ek, ek + 2)))
            })
            val projected = prepare(wire).items
            assertEquals(rows.size, projected.size)
            rows.zip(projected).forEach { (row, item) ->
                assertEquals(Quantity.Count(2), item.quantity)
                val audited = requireNotNull(item.auditedIntent())
                assertEquals("retail_units", audited.role)
                if (row.source == dahi) {
                    assertNull("dibbi is a generic household container; tub was the provider's interpretation", audited.packaging)
                    assertFalse(Regex("\\b(?:tub|cup|packet|pack)\\b", RegexOption.IGNORE_CASE).containsMatchIn(item.query))
                } else assertEquals(row.packaging, audited.packaging)
                assertEquals(row.requirements.map { it.source }, audited.sellerProperties()?.requirements.orEmpty().map { it.text })
                val atom = requireNotNull(audited.packAtom)
                assertEquals(row.packText, atom.atom)
                assertEquals(row.packUnit, atom.unit)
                assertEquals(0, atom.value.compareTo(row.packValue.toString().toBigDecimal()))
                assertEquals(row.source.indexOf(row.packText!!), atom.startUtf16) // receipt is local; wire quotes above are absolute.
                assertEquals(listOf("do", row.packText), audited.amountAtoms().map { it.atom })
            }
            if (!includeDibbiSellerClaims) {
                val item = projected.first()
                for ((variant, hasOuter) in listOf("200 g" to false, "1 tub · 200 g" to true)) {
                    val sku = candidate("dahi", "Plain dahi", variant = variant, sku = "review-dahi",
                        quantityFields = CatalogueQuantityFields(variantName = variant))
                    val offers = SwiggyMcpClient.Recommendations(listOf(sku))
                    val checked = assessSwiggyIntentQuantity(item, offers)
                    val resolution = resolveSwiggyCartQuantity(checked, sku)
                    assertEquals(hasOuter, sku in swiggyUsableCandidates(checked, offers))
                    if (hasOuter) {
                        assertTrue("requires review rather than silently binding an exact purchase",
                            resolution is SwiggyCartQuantityResolution.RetailProposal)
                        assertEquals(2, (resolution as SwiggyCartQuantityResolution.RetailProposal).cartUnits)
                        assertTrue(swiggyQuantityProposalBinding(0, checked, sku) != null)
                    } else assertTrue("a net mass alone says nothing about the sellable outer", resolution is SwiggyCartQuantityResolution.Held)
                }
            }
        }
    }

    @Test
    fun distributiveSizeCannotSilentlyApplyOnlyToLastOfTwoCoordinatedProducts() {
        val first = Row("peanut butter", 2, "count", "retail_units", "jar", source = "peanut butter ke do jar", quantityText = "do")
        val lastSource = "honey ke do jar, har ek 500 g"
        for (join in listOf(" aur ", ", ", "; ", ". ")) {
            val source = first.source + join + lastSource
            val marker = source.indexOf("har ek") + 4
            val last = Row("honey", 2, "count", "retail_units", "jar", source = lastSource, quantityText = "do",
                packValue = 500, packUnit = "g", packText = "500", unassigned = listOf(GroceryIntentReviewV2Quote("ek", marker, marker + 2)))
            val prepared = runCatching { prepare(wireRows(source, listOf(first, last))).items }.getOrNull()
            if (join == "; " || join == ". ") assertEquals(join, 2, prepared?.size) else assertNull(join, prepared)
        }
    }

    @Test
    fun harEkCannotDiscardRecipientComparisonOrOrphanAmountsAndRequiresTheExactReportedEk() {
        val prefix = "dark chocolate ke do bar, "
        val good = prefix + "har ek 100 g"
        fun raw(source: String, leftovers: List<String>, change: (Row) -> Row = { it }): String {
            val row = Row("Dark chocolate bar", 2, "count", "retail_units", "bar", source = source,
                quantityText = "do", packValue = 100, packUnit = "g", packText = "100")
            return wireRows(source, listOf(change(row).copy(unassigned = leftovers.map { token ->
                val at = Regex("(?<![\\p{L}\\p{N}_])" + Regex.escape(token) + "(?![\\p{L}\\p{N}_])")
                    .findAll(source).last().range.first
                GroceryIntentReviewV2Quote(token, at, at + token.length)
            })))
        }
        fun cannotShop(message: String, body: String) {
            val items = try { prepare(body).items } catch (_: IllegalArgumentException) { emptyList() }
            assertTrue(message, items.isEmpty())
        }
        for ((source, leftovers) in listOf(
            prefix + "har ek bacche ko 100 g" to listOf("ek"),    // each recipient is not each bar
            prefix + "100 g har ek se zyada" to listOf("ek"),   // comparison
            prefix + "har 1 100 g" to listOf("1"),              // a digit is not the word ek
            prefix + "100 g; har ek" to listOf("ek"),           // detached from its size
            prefix + "har ek 100 g, 50 g" to listOf("ek", "50"),
            prefix + "har ek 100 g, 50 g" to listOf("ek"),      // omitted leftover still exists in source
            "har ek customer ke liye do bar, har ek 100 g" to listOf("ek"), // reports only the last ek
            "dark chocolate ke do customers bar, har ek 100 g" to listOf("ek"),
            "dark chocolate ke do bar aur carton, har ek 100 g" to listOf("ek"),
            good to emptyList(), good to listOf("do"), good to listOf("ek", "ek"),
        )) cannotShop(source, raw(source, leftovers))
        cannotShop("the purchase count must exceed one", raw("dark chocolate ke 1 bar, har ek 100 g", listOf("ek")) {
            it.copy(quantity = 1, quantityText = "1")
        })
        cannotShop("an inner piece is not a sellable outer", raw(good, listOf("ek")) { it.copy(role = "requested_pieces") })
        cannotShop("wrong claimed package", raw(good, listOf("ek")) { it.copy(packaging = "carton") })
        cannotShop("wrong pack amount", raw(good, listOf("ek")) { it.copy(packValue = 150) })
        cannotShop("a seller requirement cannot own the distributive marker too", raw(good, listOf("ek")) {
            it.copy(requirements = listOf(Requirement("har ek", "seller")))
        })
        cannotShop("a number glued to a nominal is not a purchase count", raw("dark chocolate2bar, har ek 100 g", listOf("ek")) {
            it.copy(quantityText = "2")
        })
        cannotShop("a proposed loaf is not a source-backed household container", raw("dark chocolate ke do dibbi, har ek 100 g", listOf("ek")) {
            it.copy(name = "dark chocolate", packaging = "loaf")
        })
        cannotShop("wrong physical dimension", raw(good, listOf("ek")) { it.copy(packUnit = "ml") })
        cannotShop("orphan 100 unbound", raw(good, listOf("ek")) {
            it.copy(packValue = null, packUnit = "unspecified", packText = null)
        })
        val first = "filter coffee ke do bag, har ek 250 g"
        val both = "$first; $good"
        val firstEk = first.indexOf("har ek") + 4
        val wrongRow = GroceryIntentReviewV2Quote("ek", firstEk, firstEk + 2)
        cannotShop("both occurrences spell ek, but belong to different primaries", wireRows(both, listOf(
            Row("filter coffee", 2, "count", "retail_units", "bag", source = first, quantityText = "do",
                packValue = 250, packUnit = "g", packText = "250", unassigned = listOf(wrongRow)),
            Row("Dark chocolate bar", 2, "count", "retail_units", "bar", source = good, quantityText = "do",
                packValue = 100, packUnit = "g", packText = "100", unassigned = listOf(wrongRow)),
        )))
    }

    @Test
    fun oneOuterAndMetricFromTheSameSkuReachesAnExactOrExplicitlyProposedCartReview() {
        for ((name, outer, amount) in listOf(Triple("quinoa seeds", "packet", "250 g"),
            Triple("juice", "carton", "250 ml"), Triple("peanut butter", "jar", "100 g"))) {
            val (magnitude, unit) = amount.split(' ')
            val n = magnitude.toInt()
            val fields = CatalogueQuantityFields(variantName = "1 $outer · $amount")
            val exactSku = candidate(name, name, variant = fields.variantName, sku = "live-$outer", quantityFields = fields)
            val total = "500 $unit $name in $n $unit packs"
            val count = "two ${outer}s of $name $n $unit each"
            for ((source, row, expected) in listOf(
                Triple(total, Row(name, 500, unit, "physical_total", quantityText = "500",
                    packValue = n, packUnit = unit, packText = magnitude), 500 / n),
                Triple(count, Row(name, 2, "pack", "retail_units", outer, quantityText = "two",
                    packValue = n, packUnit = unit, packText = magnitude), 2),
            )) {
                val prep = prepare(wireRows(source, listOf(row)))
                val offers = SwiggyMcpClient.Recommendations(listOf(exactSku))
                val checked = assessSwiggyIntentQuantity(prep.items.single(), offers)
                assertEquals("$source: eligible offer", listOf(exactSku), swiggyUsableCandidates(checked, offers))
                val review = requireNotNull(SwiggyCartReviewRequest.build(listOf(checked),
                    mapOf(0 to exactSku), emptySet(), prep.auditedBasket)) { "$source: no dry cart review" }
                assertEquals(expected, review.requestedItems.single().quantity)
                assertEquals(exactSku.skuId, review.requestedItems.single().skuId)
                assertEquals(row.role == "retail_units", review.quantityProposals.isNotEmpty())
            }
        }
    }

    @Test
    fun auditedRetailGenericPackNeedsExactPerUnitMetricAndSameSkuSellerReceipt() {
        val source = "two packs of oats 100 g each"
        val prep = prepare(wireRows(source, listOf(Row("oats", 2, "pack", "retail_units", "pack",
            source = source, quantityText = "two", packValue = 100, packUnit = "g", packText = "100",
            requirements = listOf(Requirement("packs", "seller"))))))
        val item = prep.items.single()
        val requirement = requireNotNull(validatedSellerPropertyRequirement(item))
        val spin = "spin-oats"

        // Parse a seller receipt against the exact candidate instead of attaching a hand-built
        // assessment object. The raw quantity and ingredient projections are SKU-scoped too.
        fun assessed(title: String = "Oats", variant: String = "pack, 100 g", sku: String = "sku-oats"):
            RecommendationCandidate {
            val ingredientsJson = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"title":${JSONObject.quote(title)},"variantName":${JSONObject.quote(variant)}}}"""
            val ingredientEvidence = requireNotNull(CatalogueIngredientEvidence.parse(
                JsonParser(ingredientsJson).parseStrict(), spin, sku, emptySet()))
            val candidate = RecommendationCandidate(spinId = spin, skuId = sku,
                label = "$title · $variant", variant = variant,
                catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku,
                    CatalogueQuantityFields(variantName = variant)), catalogueIngredients = ingredientEvidence)
            val projection = """{"spinId":"$spin","skuId":${JSONObject.quote(sku)},"label":${JSONObject.quote(candidate.label)},"variant":${JSONObject.quote(variant)},"subtitle":null,"catalogueIngredients":$ingredientsJson}"""
            val receipt = """{"policy":"seller-assessment-v3","snapshotFingerprint":"${"a".repeat(64)}","requirement":${payloadJson(requirement)},"candidate":$projection,"properties":${requirement.properties.joinToString(prefix = "[", postfix = "]", transform = JSONObject::quote)}}"""
            return candidate.copy(sellerAssessment = SwiggySellerAssessment.parse(
                JsonParser(receipt).parseStrict(), JsonParser(projection).parseStrict() as JsonValue.Obj,
                requirement, candidate))
        }

        val good = assessed()
        val goodResolution = resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(item,
            SwiggyMcpClient.Recommendations(listOf(good))), good)
        assertTrue("exact pack / 100 g same-SKU geometry: $goodResolution",
            goodResolution is SwiggyCartQuantityResolution.RetailProposal)
        assertEquals(2, (goodResolution as SwiggyCartQuantityResolution.RetailProposal).cartUnits)
        val review = requireNotNull(SwiggyCartReviewRequest.build(
            listOf(assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(good)))),
            mapOf(0 to good), emptySet(), prep.auditedBasket))
        assertEquals("sku-oats", review.requestedItems.single().skuId)
        assertEquals(2, review.requestedItems.single().quantity)

        val badOffers = listOf(
            assessed(variant = "pack, 200 g"),
            assessed(variant = "pouch, 100 g"),
            assessed(variant = "pack, 100 g, 200 g"),
            good.copy(skuId = "changed-sku"),
            assessed(title = "Barley"),
        )
        for (bad in badOffers) {
            val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(bad)))
            assertTrue("must hold: ${bad.label} / ${bad.skuId}",
                resolveSwiggyCartQuantity(checked, bad) is SwiggyCartQuantityResolution.Held)
            assertNull("must not reach review: ${bad.label} / ${bad.skuId}",
                SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to bad), emptySet(), prep.auditedBasket))
        }
    }

    @Test
    fun parsedMakerV5ReceiptConfirmsOnlyNorthwindOatsForExactPackGeometry() {
        val source = "Northwind oats two packs 100 g each"
        val prep = prepare(wireRows(source, listOf(Row("Northwind oats", 2, "pack", "retail_units", "pack",
            source = source, quantityText = "two", packValue = 100, packUnit = "g", packText = "100",
            requirements = listOf(Requirement("Northwind", "seller"))))))
        val item = prep.items.single()
        val requirement = requireNotNull(validatedSellerPropertyRequirement(item))
        val spin = "spin-northwind-oats"
        val sku = "sku-northwind-oats"
        val brand = SwiggyMcpClient.CatalogueBrandEvidence("Northwind", spin, sku, "search_variation")

        fun assessed(title: String = "Oats", variant: String = "pack, 100 g", brandName: String = "Northwind",
                     candidateSku: String = sku): RecommendationCandidate {
            val ingredientsJson = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":${JSONObject.quote(candidateSku)},"fields":{"title":${JSONObject.quote(title)},"variantName":${JSONObject.quote(variant)}}}"""
            val ingredientEvidence = requireNotNull(CatalogueIngredientEvidence.parse(
                JsonParser(ingredientsJson).parseStrict(), spin, candidateSku, emptySet()))
            val candidateBrand = SwiggyMcpClient.CatalogueBrandEvidence(
                brandName, spin, candidateSku, "search_variation")
            val candidate = RecommendationCandidate(spinId = spin, skuId = candidateSku,
                label = "$title · $variant", variant = variant, catalogueBrand = candidateBrand,
                catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, candidateSku,
                    CatalogueQuantityFields(variantName = variant)), catalogueIngredients = ingredientEvidence)
            val brandJson = """{"name":${JSONObject.quote(brandName)},"spinId":"$spin","skuId":${JSONObject.quote(candidateSku)},"source":"search_variation"}"""
            val projection = """{"spinId":"$spin","skuId":${JSONObject.quote(candidateSku)},"label":${JSONObject.quote(candidate.label)},"variant":${JSONObject.quote(variant)},"subtitle":null,"catalogueIngredients":$ingredientsJson,"catalogueBrand":$brandJson}"""
            val receipt = """{"policy":"seller-assessment-v5-maker","snapshotFingerprint":"${"b".repeat(64)}","requirement":${payloadJson(requirement)},"candidate":$projection,"properties":${requirement.properties.joinToString(prefix = "[", postfix = "]", transform = JSONObject::quote)}}"""
            val parsedReceipt = SwiggySellerAssessment.parse(JsonParser(receipt).parseStrict(),
                JsonParser(projection).parseStrict() as JsonValue.Obj, requirement, candidate)
            return candidate.copy(sellerAssessment = parsedReceipt)
        }

        val good = assessed()
        val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(good)))
        assertTrue("parsed V5 same-maker receipt: ${resolveSwiggyCartQuantity(checked, good)}",
            resolveSwiggyCartQuantity(checked, good) is SwiggyCartQuantityResolution.RetailProposal)
        val request = requireNotNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to good),
            emptySet(), prep.auditedBasket))
        assertEquals(sku, request.requestedItems.single().skuId)
        assertEquals(2, request.requestedItems.single().quantity)

        val wrongBrand = good.copy(catalogueBrand = brand.copy(name = "Other Foods"))
        val sibling = good.copy(skuId = "sku-sibling", catalogueBrand = brand.copy(skuId = "sku-sibling"))
        val badOffers = listOf(
            assessed(title = "Barley"), // Same maker, different goods; this receipt is parsed independently.
            wrongBrand,
            sibling,
            assessed(variant = "pack, 200 g"),
            assessed(variant = "pouch, 100 g"),
            assessed(variant = "pack, 100 g, 200 g"),
        )
        for (bad in badOffers) {
            val snapshot = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(bad)))
            assertTrue("must hold: ${bad.label} / ${bad.catalogueBrand}",
                resolveSwiggyCartQuantity(snapshot, bad) is SwiggyCartQuantityResolution.Held)
            assertNull("must not reach review: ${bad.label} / ${bad.catalogueBrand}",
                SwiggyCartReviewRequest.build(listOf(snapshot), mapOf(0 to bad), emptySet(), prep.auditedBasket))
        }
    }

    @Test
    fun northwindOatsWithoutSugarTwoPacksRemainsAnExplicitlyHeldSourceRegression() {
        val source = "Northwind oats without sugar two packs 100 g each"
        val row = Row("Northwind oats", 2, "pack", "retail_units", "pack", source = source,
            quantityText = "two", packValue = 100, packUnit = "g", packText = "100",
            requirements = listOf(Requirement("Northwind", "seller"), Requirement("without sugar", "ingredient",
                listOf(IngredientPredicate(IngredientPredicateOperator.ABSENT, "sugar")))))

        val held = assertThrows(IntentNeedsReviewException::class.java) {
            prepare(wireRows(source, listOf(row)))
        }
        assertEquals(listOf(source), held.affectedSourceText)
    }

    @Test
    fun joinedMetricCannotLaunderAChangedProductAnUnboundOrConflictingSizeOrAMultipack() {
        val source = "two packets of quinoa seeds 250 g each"
        val prep = prepare(wireRows(source, listOf(Row("quinoa seeds", 2, "pack", "retail_units", "packet",
            quantityText = "two", packValue = 250, packUnit = "g", packText = "250"))))
        val wanted = "1 packet · 250 g"
        fun offer(joined: String = wanted, title: String = "quinoa seeds", otherSize: String? = null) =
            candidate("seeds", title, variant = joined, sku = "seed-unit", quantityFields =
                CatalogueQuantityFields(variantName = joined, packSize = otherSize))
        val real = offer()
        val unrelated = offer(title = "quinoa flour")
        val wrongId = real.copy(skuId = "other-variation")
        val borrowedField = real.copy(catalogueQuantity = real.catalogueQuantity!!.copy(spinId = "sibling"))
        val noOwnFact = real.copy(catalogueQuantity = null)
        val duplicateReceipt = """{"version":1,"source":"search_variation","spinId":"spin-seeds","skuId":"seed-unit","fields":{"variantName":"$wanted","variantName":"1 packet · 500 g"}}"""
        assertThrows(IllegalArgumentException::class.java) { JsonParser(duplicateReceipt).parseStrict() }
        assertNull(parseCatalogueQuantityEvidence(JsonParser(duplicateReceipt).parse(), "spin-seeds", "seed-unit"))
        for (bad in listOf(unrelated, wrongId, borrowedField, noOwnFact,
            offer(otherSize = "500 g"), offer(otherSize = "250 ml"), offer("1 packet · 500 g"),
            offer("2 packets · 250 g"), offer("1 packet · 2 × 125 g"), offer("1 packet · 250 g · 500 g"),
            offer("1 packet · about 250 g"), offer("250 g · 1 packet"), offer("1 packet · 0 g"),
            real.copy(catalogueQuantity = null, catalogueQuantityInvalid = true))) {
            val offers = SwiggyMcpClient.Recommendations(listOf(bad), suggested = bad)
            val checked = assessSwiggyIntentQuantity(prep.items.single(), offers)
            assertTrue(bad.label, swiggyUsableCandidates(checked, offers).isEmpty())
            assertNull(bad.label, SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to bad), emptySet(), prep.auditedBasket))
        }
        val conflictingCopy = offer(otherSize = "500 g")
        for ((a, b) in listOf(real to conflictingCopy, conflictingCopy to real)) {
            val reconciled = SwiggyMcpClient.reconcileCatalogueVetoes(listOf(
                SwiggyMcpClient.Recommendations(listOf(a)), SwiggyMcpClient.Recommendations(listOf(b))))
            for (offers in reconciled) {
                val checked = assessSwiggyIntentQuantity(prep.items.single(), offers)
                assertTrue("same SKU's other observation vetoes both", swiggyUsableCandidates(checked, offers).isEmpty())
                assertNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to offers.candidates.single()), emptySet(), prep.auditedBasket))
            }
        }
    }

    @Test
    fun sourceCountedNamedOuterWithoutSizeShowsSameSkuOfferedSizeForAcknowledgement() {
        data class Case(val name: String, val outer: String, val units: Int, val size: String, val other: String)
        for ((name, outer, units, size, other) in listOf(
            Case("peanut butter", "jar", 2, "350 g", "almond butter"),
            Case("lime juice", "bottle", 3, "600 ml", "orange juice"),
            Case("rolled oats", "pack", 2, "400 g", "rolled barley"),
        )) {
            val source = "$units ${outer}s of $name"
            val prep = prepare(wireRows(source, listOf(Row(name, units, "count", "retail_units", outer,
                source = source, quantityText = units.toString()))))
            fun offer(title: String = name, variant: String = "$size $outer",
                      fields: CatalogueQuantityFields = CatalogueQuantityFields(variantName = variant)) =
                candidate(outer, title, variant, "selected-$outer", fields)
            val sizeOnly = offer()
            val good = if (outer == "pack") sizeOnly else {
                assertSkuReview(prep, sizeOnly, null)
                offer(fields = requireNotNull(sizeOnly.catalogueQuantity).fields.copy(quantityDescription = "1 $outer"))
            }
            val options = SwiggyMcpClient.Recommendations(listOf(good), suggested = good)
            val checked = assessSwiggyIntentQuantity(prep.items.single(), options)
            assertEquals(listOf(good), swiggyUsableCandidates(checked, options))
            val review = requireNotNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to good),
                emptySet(), prep.auditedBasket)) { "No retail acknowledgement for $source" }
            assertEquals(good.skuId to units, review.requestedItems.single().let { it.skuId to it.quantity })
            val ack = review.quantityProposals.single()
            assertEquals(good.skuId to units, ack.skuId to ack.quantity)
            assertEquals(source, ack.source)
            assertTrue("offered measure must remain bound to the acknowledgement", size in ack.evidence.packSize)
            val proposal = resolveSwiggyCartQuantity(checked, good) as SwiggyCartQuantityResolution.RetailProposal
            val display = swiggyQuantityProposalReviewRow(checked, good, proposal, "Review only")
            assertTrue("source is displayed without claiming the shopper requested the size", source in display.title && size !in display.title)
            assertTrue("the acknowledgement explains the offered size outside of the candidate label",
                display.detail.orEmpty().lineSequence().drop(1).any { size in it })

            val evidence = requireNotNull(good.catalogueQuantity)
            for (bad in listOf(offer(title = other), offer(title = "$name dispenser"),
                good.copy(skuId = "substituted-$outer"), offer(variant = "$size pouch"),
                offer(fields = evidence.fields.copy(packSize = "900 g")),
                offer(fields = evidence.fields.copy(quantityDescription = "2 ${outer}s")))) {
                assertSkuReview(prep, bad, null)
            }
        }
    }

    @Test
    fun omittedSourceSizeCannotBecomeAnUnrequestedSellingSize() {
        val source = "2 jars of peanut butter 500 g each"
        val tooSmall = variation("peanut butter", "350 g jar")
        // Correctly interpreted explicit sizes retain their old behavior.
        val sized = editionPacks("peanut butter", 2, 500, "g", "jar")
        assertSkuReview(sized, variation("peanut butter", "500 g jar"), 2)
        assertSkuReview(sized, tooSmall, null)
        // Simulate an interpretation dropping both the explicit amount and its source atom.
        val dropped = wireRows(source, listOf(Row("peanut butter", 2, "count", "retail_units", "jar",
            source = source, quantityText = "2")))
        val prepared = try { prepare(dropped) } catch (_: IllegalArgumentException) { null }
        if (prepared != null) assertSkuReview(prepared, tooSmall, null)
    }

    @Test
    fun sellingSizeUsesTheSameCompleteSourceNameAsProductIdentity() {
        val phrases = listOf("two 200 g packs of craft clay", "three 100 g packs of dark chocolate")
        val source = phrases.joinToString(" and ")
        val rows = listOf(
            Row("craft clay", 2, "count", "retail_units", "pack", source = phrases[0], quantityText = "two",
                packValue = 200, packUnit = "g", packText = "200"),
            Row("dark chocolate", 3, "count", "retail_units", "pack", source = phrases[1], quantityText = "three",
                packValue = 100, packUnit = "g", packText = "100"))
        val prep = prepare(wireRows(source,rows))
        fun offer(title: String, size: String, id: String) =
            candidate(title, title, size, id, CatalogueQuantityFields(variantName = size))
        val good = listOf(offer("craft-clay","200 g pack","alpha"), offer("dark-chocolate","100 g pack","beta"))
        fun review(offers: List<RecommendationCandidate>): SwiggyCartReviewRequest? {
            val assessed = offers.mapIndexed { i,c ->
                assessSwiggyIntentQuantity(prep.items[i], SwiggyMcpClient.Recommendations(listOf(c))) }
            return SwiggyCartReviewRequest.build(assessed, offers.indices.associateWith { offers[it] }, emptySet(), prep.auditedBasket)
        }
        for (bad in listOf(offer("chocolate","100 g pack","beta"), offer("dark-chocolate biscuits","100 g pack","beta"),
            offer("milk chocolate","100 g pack","beta"), offer("dark-chocolate","200 g pack","beta"))) {
            assertNull("No weaker identity or other selling size", review(listOf(good[0],bad)))
        }
        val result = requireNotNull(review(good)) { "Same products and seller pack sizes should reach full review" }
        assertEquals(listOf("alpha" to 2,"beta" to 3), result.requestedItems.map { it.skuId to it.quantity })
        assertEquals(listOf("alpha" to 2,"beta" to 3), result.quantityProposals.map { it.skuId to it.quantity })
    }

    @Test
    fun sellingSizeAllowsAnEstablishedNounTranslationButNeverDropsTheEdition() {
        val source = "two 400 g tubs of plain dahi"
        val row = Row("plain dahi", 2, "count", "retail_units", "tub", source = source, quantityText = "two",
            packValue = 400, packUnit = "g", packText = "400")
        val prep = prepare(wireRows(source, listOf(row)))
        fun check(title: String, size: String = "400 g tub"): SwiggyCartReviewRequest? {
            val c = candidate(title, title, size, "curd-fixture", CatalogueQuantityFields(variantName = size))
            val x = assessSwiggyIntentQuantity(prep.items.single(), SwiggyMcpClient.Recommendations(listOf(c)))
            return SwiggyCartReviewRequest.build(listOf(x), mapOf(0 to c), emptySet(), prep.auditedBasket)
        }
        for (wrong in listOf("curd", "sweetened curd", "plain curd seasoning", "plain-curd-flavour"))
            assertNull(wrong, check(wrong))
        assertNull(check("plain curd", "200 g tub"))
        val full = requireNotNull(check("plain curd"))
        assertEquals(2, full.requestedItems.single().quantity)
        assertEquals(2, full.quantityProposals.single().quantity)
    }

    @Test
    fun plainRegionalNounDoesNotGrantAQualifiedVarietyOrSaltClaim() {
        val source = "one 1 kg packet of namak"
        val row = Row("namak", 1, "count", "retail_units", "packet", source = source, quantityText = "one",
            packValue = 1, packUnit = "kg", packText = "1")
        val prep = prepare(wireRows(source, listOf(row)))
        fun review(title: String): SwiggyCartReviewRequest? {
            val size = "1 kg packet"
            val c = candidate(title, title, size, "salt-fixture", CatalogueQuantityFields(variantName = size))
            val x = assessSwiggyIntentQuantity(prep.items.single(), SwiggyMcpClient.Recommendations(listOf(c)))
            return SwiggyCartReviewRequest.build(listOf(x), mapOf(0 to c), emptySet(), prep.auditedBasket)
        }
        for (edition in listOf("Rock Salt", "Sendha Namak", "Salt Substitute", "Low Sodium Salt")) {
            assertNull(edition,review(edition))
        }
        assertEquals(1,requireNotNull(review("Salt")).quantityProposals.single().quantity)
    }

    @Test
    fun sourceProvenProductsAndExplicitSkuPacksRemainAcknowledgementBound() {
        val papadSource = "3 200 g packs of urad papad"
        val saltSource = "1 1 kg pack of iodised salt"
        val claySource = "2 250 g packs of craft clay"
        val source = listOf(papadSource, saltSource, claySource).joinToString(" and ")
        val rows = listOf(
            Row("urad papad", 3, "count", "retail_units", "pack", source = papadSource,
                quantityText = "3", packValue = 200, packUnit = "g", packText = "200"),
            Row("iodised salt", 1, "count", "retail_units", "pack", source = saltSource,
                quantityText = "1", packValue = 1, packUnit = "kg", packText = "1", packOccurrence = 1),
            Row("craft clay", 2, "count", "retail_units", "pack", source = claySource,
                quantityText = "2", packValue = 250, packUnit = "g", packText = "250"),
        )
        val prep = prepare(wireRows(source, rows))
        assertEquals(listOf(papadSource, saltSource, claySource), prep.items.map { it.rawText })
        val expected = listOf(
            Triple("urad papad", "200 g pack", 3),
            Triple("iodised salt", "1 kg pack", 1),
            Triple("craft clay", "250 g pack", 2),
        )
        val offers = expected.mapIndexed { index, (noun, variant, _) ->
            val quantity = CatalogueQuantityFields(variantName = variant)
            candidate(noun, noun, variant, "named-pack-$index", quantity)
        }
        val checked = prep.items.indices.map { index ->
            assessSwiggyIntentQuantity(prep.items[index], SwiggyMcpClient.Recommendations(listOf(offers[index])))
        }
        for (index in offers.indices) {
            val resolution = resolveSwiggyCartQuantity(checked[index], offers[index])
            assertTrue("source-proven SKU should be proposal for ${rows[index].source}: $resolution",
                resolution is SwiggyCartQuantityResolution.RetailProposal)
        }
        val review = requireNotNull(SwiggyCartReviewRequest.build(
            checked, offers.indices.associateWith { offers[it] }, emptySet(), prep.auditedBasket,
        ))
        assertEquals(listOf("named-pack-0" to 3, "named-pack-1" to 1, "named-pack-2" to 2),
            review.requestedItems.map { it.skuId to it.quantity })
        assertEquals("all source-counted retail offers remain proposals, not net-weight Exact quantities",
            listOf("named-pack-0" to 3, "named-pack-1" to 1, "named-pack-2" to 2),
            review.quantityProposals.map { it.skuId to it.quantity })
        for (index in offers.indices) {
            val resolution = resolveSwiggyCartQuantity(checked[index], offers[index])
            assertTrue("${rows[index].source}: $resolution", resolution is SwiggyCartQuantityResolution.RetailProposal)
            val size = (resolution as SwiggyCartQuantityResolution.RetailProposal).contents as
                SwiggyRetailOfferContents.SellingSizeLabel
            assertEquals(expected[index].second, size.variant)
            assertEquals(expected[index].second.removeSuffix(" pack"), size.display)
            assertEquals(offers[index].catalogueQuantity, size.catalogue)
        }
        val directPapad = offers[0].copy(catalogueQuantity = requireNotNull(offers[0].catalogueQuantity).copy(
            fields = requireNotNull(offers[0].catalogueQuantity).fields.copy(quantityDescription = "1 pack"),
        ))
        val directPapadChecked = assessSwiggyIntentQuantity(prep.items[0], SwiggyMcpClient.Recommendations(listOf(directPapad)))
        val directPapadResolution = resolveSwiggyCartQuantity(directPapadChecked, directPapad)
        assertTrue("literal direct-SKU 1 pack: $directPapadResolution, field=" +
            (directPapad.requestedSellingSize(requireNotNull(directPapadChecked.auditedIntent())) != null) +
            ", identity=" + swiggyCatalogueContentHold(directPapadChecked, directPapad),
            directPapadResolution is SwiggyCartQuantityResolution.RetailProposal)
        val directPapadSize = (directPapadResolution as SwiggyCartQuantityResolution.RetailProposal).contents as
            SwiggyRetailOfferContents.SellingSizeLabel
        assertEquals("200 g", directPapadSize.display)
        assertEquals(directPapad.catalogueQuantity, directPapadSize.catalogue)
        val directPapadReview = requireNotNull(SwiggyCartReviewRequest.build(
            listOf(directPapadChecked) + checked.drop(1),
            offers.indices.associateWith { if (it == 0) directPapad else offers[it] }, emptySet(), prep.auditedBasket,
        ))
        assertEquals(review.requestedItems.first().copy(displayName = swiggyCandidateLabel(directPapad)),
            directPapadReview.requestedItems.first())
        assertEquals(review.requestedItems.drop(1), directPapadReview.requestedItems.drop(1))
        assertEquals("named-pack-0" to 3, directPapadReview.quantityProposals.first().let { it.skuId to it.quantity })
        // The request holds a snapshot of the exact sellable SKU and retail count.
        assertEquals(offers.map { it.skuId }, review.quantityProposals.map { it.skuId })
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (review.requestedItems as MutableList<Any?>).clear()
        }

        fun checkedOffer(index: Int, offer: RecommendationCandidate): SwiggyCartQuantityResolution {
            val snapshot = assessSwiggyIntentQuantity(prep.items[index], SwiggyMcpClient.Recommendations(listOf(offer)))
            val basketItems = checked.toMutableList().also { it[index] = snapshot }
            val basketCandidates = offers.toMutableList().also { it[index] = offer }
            assertNull("negative offer cannot enter review: ${offer.skuId}", SwiggyCartReviewRequest.build(
                basketItems, basketCandidates.indices.associateWith { basketCandidates[it] }, emptySet(), prep.auditedBasket,
            ))
            return resolveSwiggyCartQuantity(snapshot, offer)
        }
        for (index in offers.indices) {
            val good = offers[index]
            val noun = rows[index].name
            val fields = requireNotNull(good.catalogueQuantity).fields
            val wrongSize = if (index == 1) "2 kg pack" else "500 g pack"
            val bad = listOf(
                "different title" to candidate(noun, "$noun storage box", good.variant, "bad-title-$index", fields),
                "accessory title" to candidate(noun, "$noun holder", good.variant, "bad-accessory-$index", fields),
                "conflicting same-SKU size" to good.copy(catalogueQuantity = good.catalogueQuantity!!.copy(
                    fields = fields.copy(packSize = wrongSize))),
                "size evidence from another SKU" to good.copy(catalogueQuantity = good.catalogueQuantity!!.copy(skuId = "other-size-sku")),
                "2 packs contradiction" to candidate(noun, noun, expected[index].second, "bad-multipack-$index",
                    CatalogueQuantityFields(variantName = expected[index].second, quantityDescription = "2 packs")),
                "wrong size" to candidate(noun, noun, wrongSize, "bad-size-$index",
                    CatalogueQuantityFields(variantName = wrongSize, quantityDescription = "1 pack")),
            )
            for ((reason, offer) in bad) {
                val outcome = checkedOffer(index, offer)
                assertTrue("$reason for ${rows[index].source}: $outcome", outcome is SwiggyCartQuantityResolution.Held)
            }
            // A measured sellable SKU can still use the existing generic unit-size
            // proposal. It must never get a receipt for an explicitly labelled outer.
            val metric = expected[index].second.removeSuffix(" pack")
            val noOuter = candidate(noun, noun, metric, "generic-size-$index", CatalogueQuantityFields(variantName = metric))
            assertNull(noOuter.requestedSellingSize(requireNotNull(prep.items[index].auditedIntent())))
        }

        val glutenFree = Requirement("gluten-free", "ingredient", listOf(
            IngredientPredicate(IngredientPredicateOperator.ABSENT, "gluten"),
        ))
        val dietSource = "3 200 g packs of gluten-free urad papad"
        val dietWire = wireRows(dietSource, listOf(rows[0].copy(source = dietSource, requirements = listOf(glutenFree))))
        val diet = GroceryIntentInterpretedReview.parse(dietWire, dietSource)
        if (diet.holdReasons.isNotEmpty()) {
            assertThrows(IntentNeedsReviewException::class.java) { diet.prepareForReview() }
        } else {
            val dietPrep = diet.prepareForReview()
            val dietChecked = assessSwiggyIntentQuantity(dietPrep.items.single(), SwiggyMcpClient.Recommendations(listOf(offers[0])))
            assertTrue(resolveSwiggyCartQuantity(dietChecked, offers[0]) is SwiggyCartQuantityResolution.Held)
            assertNull(SwiggyCartReviewRequest.build(listOf(dietChecked), mapOf(0 to offers[0]), emptySet(), dietPrep.auditedBasket))
        }

        data class PhysicalCase(val text: String, val itemName: String, val title: String,
                                val display: String, val unit: String, val amount: String)
        for (case in listOf(
            PhysicalCase("250 g electric kettle", "electric kettle", "Electric kettle", "250 g", "g", "250"),
            PhysicalCase("500 ml measuring cup", "measuring cup", "Measuring cup", "500 ml", "ml", "500"),
        )) {
            val physical = prepare(wireRows(case.text, listOf(Row(case.itemName, case.amount.toInt(), case.unit, "physical_total",
                source = case.text, quantityText = case.amount))))
            val offer = variation(case.title, case.display)
            val snapshot = assessSwiggyIntentQuantity(physical.items.single(), SwiggyMcpClient.Recommendations(listOf(offer)))
            val resolution = resolveSwiggyCartQuantity(snapshot, offer)
            assertFalse("physical total / vessel capacity cannot use named-retail conversion: ${case.text} / $resolution",
                resolution is SwiggyCartQuantityResolution.RetailProposal)
            val request = SwiggyCartReviewRequest.build(listOf(snapshot), mapOf(0 to offer), emptySet(), physical.auditedBasket)
            assertTrue("physical total must not create retail acknowledgement", request?.quantityProposals.isNullOrEmpty())
            val named = variation(case.title, case.display + if (case.unit == "ml") " bottle" else " pack")
            val namedItem = assessSwiggyIntentQuantity(physical.items.single(), SwiggyMcpClient.Recommendations(listOf(named)))
            assertNull(named.requestedSellingSize(requireNotNull(namedItem.auditedIntent())))
            assertTrue(resolveSwiggyCartQuantity(namedItem, named) is SwiggyCartQuantityResolution.Held)
            assertNull(SwiggyCartReviewRequest.build(listOf(namedItem), mapOf(0 to named), emptySet(), physical.auditedBasket))
        }

        for ((sourceText, noun, outer, shortTitle) in listOf(
            listOf("2 glass jars", "glass jars", "jar", "Jar"),
            listOf("2 ice packs", "ice packs", "pack", "Ice"),
        )) {
            val row = Row(noun, 2, "count", "retail_units", outer, source = sourceText, quantityText = "2")
            val compound = prepare(wireRows(sourceText, listOf(row)))
            val short = candidate(noun.replace(' ', '-'), shortTitle, "1 $outer", "short-compound-${noun.replace(' ', '-')}",
                CatalogueQuantityFields(variantName = "1 $outer", quantityDescription = "1 $outer"))
            val snapshot = assessSwiggyIntentQuantity(compound.items.single(), SwiggyMcpClient.Recommendations(listOf(short)))
            assertTrue("source compound target cannot be shortened: $sourceText",
                resolveSwiggyCartQuantity(snapshot, short) is SwiggyCartQuantityResolution.Held)
            assertNull(SwiggyCartReviewRequest.build(listOf(snapshot), mapOf(0 to short), emptySet(), compound.auditedBasket))
        }
    }

    @Test
    fun anAcknowledgedGenericSizeCannotProveANamedBottle() {
        // Hold identity and volume constant: otherwise a wrong noun alone would
        // reject every negative and never exercise the container boundary.
        for (noun in listOf("juice", "varnish")) {
            val prep = editionPacks(noun, 2, 250, "ml", form = "bottle")
            val confirmed = variation(noun, "250 ml bottle")
            assertSkuReview(prep, confirmed, 2)
            for (other in listOf(variation(noun, "250 ml"), variation(noun, "250 ml pack"))) {
                assertSkuReview(prep, other, null)
            }
        }
    }

    @Test
    fun interpretedRetailUnitsWithPackAtomAndTypedSingleOuterStillRequireProposal() {
        val source = "two flour packets 250 g each"
        val prep = prepare(wireRows(source, listOf(Row("flour", 2, "pack", "retail_units", "packet",
            quantityText = "two", packValue = 250, packUnit = "g", packText = "250"))))
        val item = prep.items.single()
        for (fields in listOf(
            CatalogueQuantityFields(variantName = "250 g"),
            CatalogueQuantityFields(variantName = "250 g", quantityDescription = "1 packet"),
            CatalogueQuantityFields(packSize = "250 g", quantityDescription = "1 packet"),
        )) {
            val offer = candidate("flour", "Flour", sku = "sku-flour", quantityFields = fields)
            val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(offer)))
            val resolution = resolveSwiggyCartQuantity(checked, offer)
            assertTrue("Expected proposal for $fields: $resolution", resolution is SwiggyCartQuantityResolution.RetailProposal)
            assertEquals(2, (resolution as SwiggyCartQuantityResolution.RetailProposal).cartUnits)
            val request = requireNotNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to offer),
                emptySet(), prep.auditedBasket))
            assertEquals(2, request.requestedItems.single().quantity)
            assertEquals(offer.skuId, request.quantityProposals.single().skuId)
        }
    }

    @Test
    fun interpretedSingleOuterDoesNotRescueUnboundConflictingOrDisplayOnlySizes() {
        val source = "two flour packets 250 g each"
        val retail = prepare(wireRows(source, listOf(Row("flour", 2, "pack", "retail_units", "packet",
            quantityText = "two", packValue = 250, packUnit = "g", packText = "250"))))
        val total = prepare(wireRows("1 kg flour", listOf(Row("flour", 1, "kg", "physical_total", quantityText = "1"))))
        val fields = CatalogueQuantityFields(packSize = "250 g", quantityDescription = "1 packet")
        fun offer(raw: CatalogueQuantityFields, label: String = "Flour") =
            candidate("flour", label, sku = "sku-flour", quantityFields = raw)
        val invalid = mapOf(
            "stale SKU" to offer(fields).copy(skuId = "changed-sku"),
            "multiple outers" to offer(fields.copy(quantityDescription = "2 bottles")),
            "bundle count" to offer(fields.copy(variantName = "pack of 2")),
            "composite mass" to offer(fields.copy(variantName = "4 x 125 g")),
            "inner count" to offer(fields.copy(quantityDescription = "1 tablet")),
            "extras" to offer(fields.copy(quantityDescription = "1 packet + extra")),
            "display-only size" to offer(fields.copy(packSize = null), "Flour 250 g"),
            "wrong dimension" to offer(fields.copy(packSize = "250 ml")),
            "conflicting mass" to offer(fields.copy(variantName = "500 g")),
            "unowned title numeral" to offer(fields, "Flour 7"),
            "title container contradicts typed outer" to offer(fields, "Flour Bottle"),
        )
        for (prep in listOf(retail, total)) for ((reason, bad) in invalid) {
            val checked = assessSwiggyIntentQuantity(prep.items.single(), SwiggyMcpClient.Recommendations(listOf(bad)))
            assertTrue(reason, resolveSwiggyCartQuantity(checked, bad) is SwiggyCartQuantityResolution.Held)
            assertNull(reason, SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to bad), emptySet(), prep.auditedBasket))
        }
        val genericPack = offer(fields.copy(quantityDescription = "1 pack"))
        val packetCheck = assessSwiggyIntentQuantity(retail.items.single(), SwiggyMcpClient.Recommendations(listOf(genericPack)))
        assertTrue("Generic pack cannot establish an explicitly requested packet", resolveSwiggyCartQuantity(packetCheck,
            genericPack) is SwiggyCartQuantityResolution.Held)
        assertNull(SwiggyCartReviewRequest.build(listOf(packetCheck), mapOf(0 to genericPack), emptySet(), retail.auditedBasket))
        val named = prepare(wireRows("two bottles of juice 250 ml each", listOf(Row("juice", 2, "count",
            "retail_units", "bottle", quantityText = "two", packValue = 250, packUnit = "ml", packText = "250"))))
        val wrongContainer = candidate("juice", "Juice Bottle", sku = "sku-juice",
            quantityFields = CatalogueQuantityFields(packSize = "250 ml", quantityDescription = "1 packet"))
        val checked = assessSwiggyIntentQuantity(named.items.single(), SwiggyMcpClient.Recommendations(listOf(wrongContainer)))
        assertTrue(resolveSwiggyCartQuantity(checked, wrongContainer) is SwiggyCartQuantityResolution.Held)
        assertNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to wrongContainer), emptySet(), named.auditedBasket))
    }

    @Test
    fun standardVariantDoesNotMaskBoundPackSizeOrConflictingSizeClaims() {
        val source = "1000 ml juice in 250 ml packs"
        val item = prepare(wireRows(source, listOf(Row(
            "juice", 1000, "ml", "physical_total", source = source, quantityText = "1000",
            packValue = 250, packUnit = "ml", packText = "250",
        )))).items.single()
        val good = candidate("juice", "Juice", sku = "sku-standard-250",
            quantityFields = CatalogueQuantityFields(variantName = "standard", packSize = "250 ml"))
        assertTrue(isSwiggyCandidateAllowed(item, good))
        assertEquals(SwiggyCartQuantityResolution.Exact(4), resolveSwiggyCartQuantity(
            assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(good))), good))

        val cases = listOf(
            CatalogueQuantityFields(variantName = "250 ml", packSize = "300 ml"),
            CatalogueQuantityFields(variantName = "standard", packSize = "250 ml / 300 ml"),
            CatalogueQuantityFields(variantName = "standard", packSize = "250-300 ml"),
            CatalogueQuantityFields(variantName = "standard", packSize = "250 ml", quantityDescription = "300 ml"),
        )
        for ((index, fields) in cases.withIndex()) {
            val conflicting = candidate("juice", "Juice", sku = "sku-conflict-$index", quantityFields = fields)
            assertTrue("conflicting/repeated/ranged pack evidence $fields", resolveSwiggyCartQuantity(
                assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(conflicting))), conflicting)
                is SwiggyCartQuantityResolution.Held)
        }
        val staleSku = good.copy(skuId = "sku-renamed")
        assertTrue(resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(item,
            SwiggyMcpClient.Recommendations(listOf(staleSku))), staleSku) is SwiggyCartQuantityResolution.Held)
    }

    @Test
    fun standardParserAndInterpretedFixtureReachTheSameOfflineCandidateBoundary() {
        val source = "1000 ml juice in 250 ml packs"
        val standardItems = prepareSwiggyMcpItems(source) { null }
        val interpretedPreparation = prepare(wireRows(source, listOf(Row(
            "juice", 1000, "ml", "physical_total", source = source, quantityText = "1000",
            packValue = 250, packUnit = "ml", packText = "250",
        ))))
        val interpretedItem = interpretedPreparation.items.single()
        val exact = candidate("juice", "Juice", sku = "sku-juice-250",
            quantityFields = CatalogueQuantityFields(variantName = "standard", packSize = "250 ml"))
        val wrongSize = candidate("juice", "Juice", sku = "sku-juice-300",
            quantityFields = CatalogueQuantityFields(variantName = "standard", packSize = "300 ml"))
        val wrongDimension = candidate("juice", "Juice", sku = "sku-juice-250-g",
            quantityFields = CatalogueQuantityFields(variantName = "standard", packSize = "250 g"))

        fun selectedReview(item: com.example.beta.automation.ParsedItem,
                           basket: AuditedIntentBasket?,
                           offer: RecommendationCandidate): Pair<RecommendationCandidate, SwiggyCartReviewRequest>? {
            val recommendations = SwiggyMcpClient.Recommendations(listOf(offer))
            val checked = assessSwiggyIntentQuantity(item, recommendations)
            val usable = swiggyUsableCandidates(checked, recommendations)
            val selected = usable.takeIf { it.isNotEmpty() }?.let {
                swiggyDefaultSuggestion(item, it, recommendations.suggested)
            } ?: return null
            val request = SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to selected), emptySet(), basket)
                ?: return null
            return selected to request
        }

        // Interpreted fixture is the positive control for this same source and offer.
        val interpretedReview = requireNotNull(selectedReview(interpretedItem, interpretedPreparation.auditedBasket, exact))
        assertEquals("sku-juice-250", interpretedReview.first.skuId)
        assertEquals(4, interpretedReview.second.requestedItems.single().quantity)

        // Measure Standard parser capability separately: a missing or held result is reported,
        // never converted into an expected success. Any selected result must still be exact.
        val standardOutcome = when {
            standardItems.size != 1 -> "not_single_row"
            else -> {
                val standard = standardItems.single()
                val checked = assessSwiggyIntentQuantity(standard, SwiggyMcpClient.Recommendations(listOf(exact)))
                val result = selectedReview(standard, null, exact)
                if (result == null) {
                    when {
                        standard.quantity != Quantity.Volume(1000) -> "total_not_retained"
                        standard.strictMatchPhrase != "juice 250 ml" -> "unit_identity_not_retained"
                        !isSwiggyCandidateAllowed(checked, exact) -> "candidate_not_verified"
                        else -> "quantity_or_review_held"
                    }
                } else {
                    assertEquals(SwiggyCartQuantityResolution.Exact(4), resolveSwiggyCartQuantity(checked, exact))
                    assertEquals("sku-juice-250", result.first.skuId)
                    assertEquals(4, result.second.requestedItems.single().quantity)
                    "exact_four"
                }
            }
        }
        System.out.println("standard_parser_characterization=$standardOutcome")

        // Wrong-size and wrong-dimension offers must remain unusable on either route.
        val safetyCases: List<Pair<com.example.beta.automation.ParsedItem, AuditedIntentBasket?>> = standardItems.map { it to null } +
            listOf(interpretedItem to interpretedPreparation.auditedBasket)
        for ((item, basket) in safetyCases) {
            // Both offers could meet the TOTAL exactly, but neither has the requested pack size.
            for (size in listOf(500, 1000)) {
                val visible = candidate("juice", "Juice", variant = "$size ml", sku = "sku-divisor-$size",
                    quantityFields = CatalogueQuantityFields(variantName = "$size ml"))
                assertNull("A divisible total cannot substitute a different pack size",
                    selectedReview(item, basket, visible))
            }
            for (wrong in listOf(wrongSize, wrongDimension)) {
                val recommendations = SwiggyMcpClient.Recommendations(listOf(wrong))
                val checked = assessSwiggyIntentQuantity(item, recommendations)
                assertTrue(swiggyUsableCandidates(checked, recommendations).isEmpty())
                assertTrue(resolveSwiggyCartQuantity(checked, wrong) is SwiggyCartQuantityResolution.Held)
                assertNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to wrong), emptySet(), basket))
            }
        }
    }

    @Test
    fun syntheticBackendPackBatchDecodesIntoOnlyVerifiedOfflineCartReview() {
        val fixture = System.getenv("BETA_SYNTHETIC_PACK_BATCH")
        assumeTrue("BETA_SYNTHETIC_PACK_BATCH is not set", fixture != null)
        val groups = (JsonParser(requireNotNull(fixture)).parseStrict() as JsonValue.Arr).items
        assertEquals(4, groups.size)
        for ((idx, title) in listOf("Juice", "Arbor Juice").withIndex()) {
            val batchValues = (groups[idx] as JsonValue.Arr).items
            assertEquals(if (idx == 0) 3 else 5, batchValues.size)
            checkSyntheticPackGroup(title, batchValues, if (idx == 0) null else "Arbor")
        }
        for ((idx, subject) in listOf("oats" to "g", "juice" to "ml").withIndex()) {
            checkSyntheticCapGroup(subject.first, subject.second, (groups[idx + 2] as JsonValue.Arr).items)
        }
    }

    private fun checkSyntheticCapGroup(name: String, unit: String, wires: List<JsonValue>) {
        val source = "1000 $unit $name"
        val prep = prepare(wireRows(source, listOf(Row(name, 1000, unit, "physical_total", source = source, quantityText = "1000"))))
        val item = prep.items.single()
        val queries = listOf(swiggyRecommendationQuery(item))
        val strict = listOf(item.strictMatchPhrase)
        val ingredients = SwiggyMcpClient.recommendationPredicates(queries, strict, listOf(item.ingredientProvenance), listOf(item))
        val sellers = SwiggyMcpClient.recommendationSellerProperties(queries, strict, listOf(item))
        assertEquals(3, wires.size)
        val parsed = wires.map {
            val batch = SwiggyMcpClient.parseRecommendationBatch((it as JsonValue.Str).value, ingredients, sellers)
            assertTrue(areSwiggyRecommendationsOrdered(batch, queries))
            batch.single()
        }
        val base = parsed.first()
        val all = base.candidates.associateBy { it.skuId }
        assertEquals(setOf("sku-one", "sku-two", "sku-valid", "sku-unknown"), all.keys)
        assertNull(all.getValue("sku-unknown").cataloguePurchaseLimit)
        val checkedBase = assessSwiggyIntentQuantity(item, base)
        for (typed in parsed.drop(1)) {
            val remaining = typed.candidates.map { it.skuId }.toSet()
            assertEquals(setOf("sku-valid", "sku-unknown"), remaining)
            for (removed in all.keys - remaining) {
                assertEquals(SwiggyCartQuantityResolution.Held("seller_limit_exceeded"),
                    resolveSwiggyCartQuantity(checkedBase, all.getValue(removed)))
            }
            val viable = typed.candidates.single { it.skuId == "sku-valid" }
            val checked = assessSwiggyIntentQuantity(item, typed)
            assertEquals(SwiggyCartQuantityResolution.Exact(4), resolveSwiggyCartQuantity(checked, viable))
            val review = requireNotNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to viable),
                emptySet(), prep.auditedBasket)).requestedItems.single()
            assertEquals(viable.skuId, review.skuId)
            assertEquals(4, review.quantity)
        }
    }

    private fun checkSyntheticPackGroup(title: String, batchValues: List<JsonValue>, expectedBrand: String?) {
        val responseBodies = batchValues.map { (it as JsonValue.Str).value }

        val name = title.lowercase(java.util.Locale.ROOT)
        val source = "1000 ml $name in 250 ml packs"
        val preparation = prepare(wireRows(source, listOf(Row(
            name, 1000, "ml", "physical_total", source = source, quantityText = "1000",
            packValue = 250, packUnit = "ml", packText = "250",
        ))))
        val item = preparation.items.single()
        val queries = listOf(swiggyRecommendationQuery(item))
        val strict = listOf(item.strictMatchPhrase)
        val ingredients = SwiggyMcpClient.recommendationPredicates(queries, strict,
            listOf(item.ingredientProvenance), listOf(item))
        val sellers = SwiggyMcpClient.recommendationSellerProperties(queries, strict, listOf(item))
        val parsed = responseBodies.map { body ->
            val envelope = JsonParser(body).parseStrict() as JsonValue.Obj
            assertEquals(JsonValue.Num("2"), envelope.members["sellerPropertyVersion"])
            assertEquals(JsonValue.Str(SwiggySellerAssessment.POLICY), envelope.members["sellerAssessmentPolicy"])
            val batch = SwiggyMcpClient.parseRecommendationBatch(body, ingredients, sellers)
            assertTrue(areSwiggyRecommendationsOrdered(batch, queries))
            batch.single()
        }

        val exactOffers = parsed[0].candidates
        assertEquals(1, exactOffers.size)
        val exact = exactOffers.single()
        assertEquals("juice-250-sku", exact.skuId)
        assertEquals("$title · standard", exact.label)
        assertEquals(expectedBrand, exact.catalogueBrand?.name)
        assertEquals("250 ml", exact.catalogueQuantity?.fields?.packSize)
        val checked = assessSwiggyIntentQuantity(item, parsed[0])
        assertEquals(SwiggyCartQuantityResolution.Exact(4), resolveSwiggyCartQuantity(checked, exact))
        val readyReview = SwiggyCartReviewRequest.build(
            listOf(checked), mapOf(0 to exact), emptySet(), preparation.auditedBasket,
        )
        assertEquals(4, requireNotNull(readyReview).requestedItems.single().quantity)
        assertEquals("juice-250-sku", readyReview.requestedItems.single().skuId)

        for ((index, response) in parsed.drop(1).withIndex()) {
            assertTrue("Response ${index + 2} must not expose a selectable candidate", response.candidates.isEmpty())
            val noReview = SwiggyCartReviewRequest.build(
                listOf(assessSwiggyIntentQuantity(item, response)), emptyMap(), emptySet(), preparation.auditedBasket,
            )
            assertNull("Response ${index + 2} must not reach a ready cart review", noReview)
        }
    }

    @Test
    fun completeReviewRetainsBackgroundMissingRowsAndInvalidatesOldConsent() {
        val source = "please, one milk packet"
        val body = wireRows(source, listOf(Row("milk", 1, "pack", "retail_units", "packet", source = "one milk packet")))
        val preparation = prepare(body)
        assertTrue(preparation.excludedText.isEmpty())
        val basket = requireNotNull(preparation.auditedBasket)
        assertEquals("please, ", basket.backgroundProposals.single().source.text)
        val display = groceryIntentContextReviewRows(basket.backgroundProposals, {}, {})
        assertTrue(display.any { it.title == "please, " && it.detail == "Used as background, not as an item" })
        assertEquals(1, swiggyOrderedCartReviewRows(preparation.items, emptyMap(), emptySet(), emptyList(), onChange = {}).size)
        val candidate = offer("milk", "Milk", "500 ml")
        fun binding(prep: GroceryIntentPreparation) = requireNotNull(swiggyQuantityProposalBinding(0,
            assessSwiggyIntentQuantity(prep.items.single(), SwiggyMcpClient.Recommendations(listOf(candidate))), candidate))
        val old = binding(preparation)
        val gate = SwiggyQuantityProposalGate()
        gate.prepare(1L, "address", "plan", listOf(old))
        assertTrue(gate.acknowledge(1L, "address", "plan", listOf(old), true))
        assertTrue(gate.canApply(1L, "address", "plan", listOf(old)))
        val newRevision = binding(prepare(body))
        assertFalse(gate.canApply(1L, "address", "plan", listOf(newRevision)))
        assertFalse(auditedIntentBasketMatches(preparation.items, "another request", basket))
    }

    @Test
    fun detachedDietaryClausesHoldTheEntireOriginalInstruction() {
        val cases = listOf(
            "one green tea. I’m trying to avoid green tea today." to "one green tea",
            "one glass. Not drinking glasses, please." to "one glass",
            "one milk. Regular nahi." to "one milk",
            "Without peanuts. one milk" to "one milk",
            "Sugar-free only. one milk" to "one milk",
            "I am allergic to peanuts. one milk" to "one milk",
            "one milk. No worries, I can’t have regular milk." to "one milk",
            "one milk. Dont send the other brand." to "one milk",
            "one milk. Except the flavoured one." to "one milk",
            "one milk. Also two bread rolls." to "one milk",
            "one milk. Regular नहीं." to "one milk",
        )
        for ((instruction, itemSource) in cases) {
            val body = wireRows(instruction, listOf(Row(
                itemSource.substringAfter("one "), 1, "count", "retail_units", source = itemSource,
            )))
            val parsed = GroceryIntentInterpretedReview.parse(body, instruction)
            assertEquals(instruction, setOf(GroceryIntentInterpretedHoldCode.UNSUPPORTED_CONTEXT),
                parsed.holdReasons.map { it.code }.toSet())
            val hold = assertThrows(IntentNeedsReviewException::class.java) {
                parsed.prepareForReview()
            }
            assertEquals(instruction, hold.affectedSourceText.single())
        }
    }

    @Test
    fun croppedOriginalCannotTurnAFractionIntoAnIntegerOrAMeasureIntoPieces() {
        val packets = "do milk packets"
        val quantity = Row("milk", 2, "count", "retail_units", "packet", source = packets, quantityText = "do")
        for (prefix in listOf("sawa ", "saadhe ", "paune ", "सवा ", "minus ", "−", "🙂 sawa ")) {
            val original = prefix + packets
            assertTrue(original, runCatching { prepare(wireRows(original, listOf(quantity))) }.isFailure)
        }
        val cropped = "milk two"
        for (tail in listOf(" litres", " dozen", " cartons", " + 1")) {
            val original = cropped + tail
            val wrong = Row("milk", 2, "count", "requested_pieces", source = cropped, quantityText = "two")
            assertTrue(original, runCatching { prepare(wireRows(original, listOf(wrong))) }.isFailure)
        }
        val pears = Row("pears", 2, "count", "requested_pieces", source = "two pears", quantityText = "two")
        for (prefix in listOf("please ", "🙂 please ")) {
            assertEquals(Quantity.Count(2), prepare(wireRows(prefix + pears.source, listOf(pears))).items.single().quantity)
        }
        val apples = pears.copy(name = "apples", source = "two apples")
        assertEquals(listOf(Quantity.Count(2), Quantity.Count(2)),
            prepare(wireRows("two pears and two apples", listOf(pears, apples))).items.map { it.quantity })
    }

    @Test
    fun discreteCountCannotDiscardItsUnitInsideOrOutsideTheRow() {
        fun row(name: String, source: String, form: String? = null) = Row(name, 2, "count",
            if (form == null) "requested_pieces" else "retail_units", form, source = source, quantityText = "two")
        val held = listOf("foil two metres" to row("foil", "foil two"),
            "foil two metres" to row("foil", "foil two metres"),
            "two metres of foil" to row("foil", "two metres of foil"),
            "milk two servings" to row("milk", "milk two servings"),
            "juice two flarps" to row("juice", "juice two flarps"),
            "two foil rolls" to row("foil", "two foil rolls"),
            "foil two, metres" to row("foil", "foil two"),
            "doodh two din ke liye" to row("doodh", "doodh two"),
            "doodh two din ke liye" to row("milk", "doodh two din ke liye"),
            "more than two milk packets" to row("milk", "two milk packets", "packet"),
            "more than two milk packets" to row("milk", "more than two milk packets", "packet"),
            "lagbhag two milk packets" to row("milk", "two milk packets", "packet"))
        for ((original, claim) in held) assertTrue(original, runCatching { prepare(wireRows(original, listOf(claim))) }.isFailure)
        for (extra in listOf(" -3.75", ", ३", " + 2")) assertTrue(extra, runCatching {
            prepare(wireRows("foil" + extra, listOf(Row("foil", null, "unspecified", "unstated", source = "foil"))))
        }.isFailure)
        for (claim in listOf(row("foil", "foil two"), row("foil", "foil two please"),
                row("foil", "two foil rolls", "roll"), row("bottle openers", "two bottle openers"))) {
            assertEquals(claim.source, Quantity.Count(2), prepare(wireRows(claim.source, listOf(claim))).items.single().quantity)
        }
        assertEquals(2, prepare(wireRows("foil two and milk two", listOf(row("foil", "foil two"), row("milk", "milk two")))).items.size)
    }

    @Test
    fun amountEdgesSeparateListIntroductionsFromQuantityConditions() {
        val claim = Row("pears", 2, "piece", "requested_pieces", source = "two pears", quantityText = "two")
        for (frame in listOf("Could I have ", "May we please order ", "Weekly list please: ", "Our monthly shopping list: ",
                "For dinner, ", "For breakfast: ")) {
            val original = frame + claim.source
            val quantity = runCatching { prepare(wireRows(original, listOf(claim))).items.single().quantity }
                .getOrElse { throw AssertionError(original, it) }
            assertEquals(original, Quantity.Count(2), quantity)
        }
        for (frame in listOf("Could I have at least ", "Only if available: ", "By dinner, ", "For diabetics, ",
                "For two dinners: ", "Weekly list without salt: ", "Rice and milk: ")) {
            val original = frame + claim.source
            assertTrue(original, runCatching { prepare(wireRows(original, listOf(claim))) }.isFailure)
        }
    }

    @Test
    fun aLooseProductInABagDoesNotProveTheRequestedTeaBags() {
        val source = "two 50 g green tea bags"
        val base = candidate("green tea", "green tea", sku = "sku", quantityFields = CatalogueQuantityFields())
        fun offer(name: String, otherTitle: String = name): RecommendationCandidate {
            val names = CatalogueIngredientEvidence.parse(JsonParser("""{"version":1,"source":"search_variation","spinId":"${base.spinId}","skuId":"sku","fields":{"name":"$name","title":"$otherTitle"}}""").parseStrict(),
                base.spinId, "sku", emptySet()) ?: error("Invalid test seller evidence")
            return base.copy(label = "$name · 1 bag · 50 g", variant = "1 bag · 50 g",
                catalogueIngredients = names, catalogueQuantity = base.catalogueQuantity!!.copy(
                    fields = CatalogueQuantityFields(variantName = "1 bag · 50 g")))
        }
        val loose = offer("Green Tea")
        for (display in listOf("green tea bags", "green tea")) {
            val proposed = Row(display, 2, "count", "retail_units", "bag", quantityText = "two",
                packValue = 50, packUnit = "g", packText = "50")
            val prepared = prepare(wireRows(source, listOf(proposed)))
            val item = prepared.items.single()
            assertFalse(display, isSwiggyCandidateAllowed(item, loose))
            assertFalse(display, isSwiggyCandidateAllowed(item, offer("Green Tea Bags", "Green Tea")))
            assertTrue(display, isSwiggyCandidateAllowed(item, offer("Green Tea Bags")))
            val right = offer("Green Tea Bags")
            // A primary seller title may display its own typed pack field. It remains
            // a positive merchandise claim, not permission to strip arbitrary text.
            val packedTitle = "Green Tea Bags · 1 bag · 50 g"
            val decorated = offer(packedTitle).copy(label = packedTitle)
            val plainJoined = offer("Green Tea Bags 1 bag · 50 g").copy(label = "Green Tea Bags 1 bag · 50 g")
            for (valid in listOf(decorated, plainJoined, offer(packedTitle))) {
                assertTrue("Affirmative same-SKU title with its owned size: ${valid.label}", isSwiggyCandidateAllowed(item, valid))
                val choice = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(valid)))
                assertEquals(2, requireNotNull(SwiggyCartReviewRequest.build(listOf(choice), mapOf(0 to valid),
                    emptySet(), prepared.auditedBasket)).requestedItems.single().quantity)
            }
            for (wrong in listOf(offer("Green Tea · 1 bag · 50 g"), offer(packedTitle, "Loose Green Tea"),
                offer("Green Tea Bags · 1 bag · 500 g"), offer("Green Tea Bags · loose leaves"),
                decorated.copy(label = "Loose Green Tea · 1 bag · 50 g"))) {
                assertFalse(wrong.label, isSwiggyCandidateAllowed(item, wrong))
            }
            val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(right)))
            assertNull("Wrong merchandise cannot enter a direct final review",
                SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to loose), emptySet(), prepared.auditedBasket))
            val review = requireNotNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to right),
                emptySet(), prepared.auditedBasket))
            assertEquals(2, review.requestedItems.single().quantity)
            val explicit = "two 50 g bags of green tea"
            val ordinary = prepare(wireRows(explicit, listOf(proposed.copy(name = "green tea")))).items.single()
            assertTrue("Explicit bag of tea", isSwiggyCandidateAllowed(ordinary, loose))
        }
    }

    @Test
    fun rigidCompoundReadingIsAnUnselectedSizeBoundPreviewNotAnExceptionToCartIdentity() {
        fun original(source: String, noun: String, form: String, count: Int = 1, number: String = "one") =
            prepare(wireRows(source, listOf(Row(noun, count, "count", "retail_units", form, source = source,
                quantityText = number, packValue = 300, packUnit = "g", packText = "300"))))
        fun market(title: String = "Mango pickle", raw: String = "300 g jar", sku: String = "pickle") =
            candidate("test", title, raw, sku, CatalogueQuantityFields(variantName = raw))
                .copy(label = "$title · $raw")
        val basket = original("one 300 g mango pickle jar", "mango pickle jar", "jar")
        val item = basket.items.single()
        val regular = market()
        fun choices(vararg offers: RecommendationCandidate) = swiggyProductReadingReviewOffers(item, Recommendations(offers.toList()))
        for (offer in listOf(regular, market(raw = "1 jar · 300 g"),
            regular.copy(catalogueUnitPrice = SwiggyShelfUnitPrice("wrong-spin", "pickle", 9600)))) {
            val reading = choices(offer).single()
            assertEquals(1, reading.units)
            assertTrue(reading.candidate === offer)
            assertTrue(reading.belongsTo(item, offer))
            assertFalse(reading.belongsTo(item, offer.copy(label = "new observation")))
            assertFalse(reading.belongsTo(original(item.rawText, "mango pickle jar", "jar").items.single(), offer))
            assertFalse(isSwiggyCandidateAllowed(item, offer))
            val assessed = assessSwiggyIntentQuantity(item, Recommendations(listOf(offer)))
            assertNull(SwiggyCartReviewRequest.build(listOf(assessed), mapOf(0 to offer), emptySet(), basket.auditedBasket))
        }
        for (wrong in listOf(market(raw = "300 g pouch"), market(raw = "200 g jar"),
            market("Empty Mango Pickle Storage Jar"), market("Snack with Mango Pickle"), market("Spicy Mango Pickle"),
            regular.copy(catalogueVesselRole = "vessel"), regular.copy(catalogueIngredients = null),
            regular.copy(catalogueQuantity = null), regular.copy(skuId = "sibling"),
            regular.copy(subtitle = "refill pouch only"), regular.copy(label = "Coffee · 300 g jar"),
            regular.copy(cataloguePurchaseLimitInvalid = true))) {
            assertTrue(wrong.label, choices(wrong).isEmpty())
        }
        assertTrue(choices(regular, regular).isEmpty())
        assertTrue(choices(regular, market(sku = "another-pickle")).isEmpty())
        assertTrue(swiggyProductReadingReviewOffers(item,
            Recommendations(listOf(regular), suggested = regular.copy(variant = "3 jars"))).isEmpty())
        val twice = original("two 300 g mango pickle jars", "mango pickle jars", "jar", 2, "two").items.single()
        assertTrue(swiggyProductReadingReviewOffers(twice, Recommendations(listOf(regular))).isEmpty())
        val whole = market(raw = "1 jar · 300 g")
        assertEquals(2, swiggyProductReadingReviewOffers(twice, Recommendations(listOf(whole))).single().units)
        val limited = whole.copy(cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(regular.spinId, "pickle", 1))
        assertTrue(swiggyProductReadingReviewOffers(twice, Recommendations(listOf(limited))).isEmpty())
        val bags = original("one 300 g green tea bag", "green tea bag", "bag").items.single()
        assertTrue(swiggyProductReadingReviewOffers(bags, Recommendations(listOf(market("Green tea", "300 g bag")))).isEmpty())
        val notCompound = original("one 300 g jar of mango pickle", "mango pickle", "jar").items.single()
        assertTrue(swiggyProductReadingReviewOffers(notCompound, Recommendations(listOf(regular))).isEmpty())
        assertTrue(swiggyProductReadingReviewOffers(item.copy(avoidPhrases = listOf("salt")), Recommendations(listOf(regular))).isEmpty())
    }

    @Test
    fun pluralMeasuredOuterNeedsOneExactSkuFormAndTheWholeSellerTitle() {
        for ((noun, forms) in listOf("tofu" to ("blocks" to "block"), "soap" to ("bars" to "bar"))) {
            val (plural, form) = forms
            val original = "two 200 g $plural of $noun"
            val item = prepare(wireRows(original, listOf(Row("$noun $plural", 2, "count", "retail_units",
                form, quantityText = "two", packValue = 200, packUnit = "g", packText = "200")))).items.single()
            val base = candidate(noun, noun, sku = "sku", quantityFields = CatalogueQuantityFields())
            fun offered(title: String, variant: String, second: String = title): RecommendationCandidate {
                val names = CatalogueIngredientEvidence.parse(JsonParser("""{"version":1,"source":"search_variation","spinId":"${base.spinId}","skuId":"sku","fields":{"name":"$title","title":"$second"}}""").parseStrict(),
                    base.spinId, "sku", emptySet())
                return base.copy(label = "$title · $variant", variant = variant, catalogueIngredients = names,
                    catalogueQuantity = base.catalogueQuantity!!.copy(fields = CatalogueQuantityFields(variantName = variant)))
            }
            fun matches(offer: RecommendationCandidate) = swiggyMatchesProductIdentity(item, offer.label,
                listOf(offer.label.substringBefore(" · "), offer.variant!!), offer)
            val correct = offered(noun, "1 $form · 200 g")
            assertTrue(noun, matches(correct))
            for (bad in listOf(offered(noun, "1 $form · 400 g"), offered(noun, "2 $plural · 200 g"),
                    offered("spiced $noun", "1 $form · 200 g"), offered(noun, "1 $form · 200 g", "spiced $noun"),
                    correct.copy(skuId = "wrong-sku"), correct.copy(catalogueIngredients = null))) {
                assertFalse("$noun ${bad.label}", isSwiggyCandidateAllowed(item, bad))
            }
        }
    }

    @Test
    fun enclosingAnUnboundExclusionInTheProductQuoteDoesNotProveIt() {
        val source = "one green tea, avoid the lemon brand"
        val body = wireRows(source, listOf(Row("green tea", 1, "count", "retail_units", source = source)))
        val parsed = GroceryIntentInterpretedReview.parse(body, source)
        assertTrue(parsed.holdReasons.any { it.code == GroceryIntentInterpretedHoldCode.UNSUPPORTED_PROPERTY })
        assertThrows(IntentNeedsReviewException::class.java) { parsed.prepareForReview() }
    }

    @Test
    fun cleanAuditsCannotEraseConditionsTimingOrCorrectionsInsideOrOutsideAnItemQuote() {
        val pears = Row("pears", 2, "piece", "requested_pieces", quantityText = "two")
        val tea = Row("tea", 2, "pack", "retail_units", "pack", quantityText = "two")
        val cases = listOf(
            Triple("two pears, only if ripe", pears, "two pears"),
            Triple("two, unless bruised, pears", pears, null),
            Triple("two tea packets, after lunch", tea, "two tea packets"),
            Triple("two, tomorrow morning, tea packets", tea, null),
            Triple("two pears, actually apples instead", pears, "two pears"),
            Triple("two pears, actually make it apples", pears, "two pears"),
            Triple("two pears, no wait, apples", pears, null),
            Triple("two pears provided that the shop can deliver", pears, "two pears"),
            Triple("two pears agar fresh ho toh", pears, "two pears"),
            Triple("two pears agar fresh ho", pears, null),
            Triple("two tea packets before breakfast", tea, null),
        )
        for ((instruction, row, narrowPrimary) in cases) {
            // Both models agree on the unqualified purchase. Test both hiding
            // the clause inside the row and attributing its suffix to background.
            for (primary in listOfNotNull(instruction, narrowPrimary)) {
                val body = wireRows(instruction, listOf(row.copy(source = primary)))
                val held = assertThrows("$instruction; primary=$primary", IntentNeedsReviewException::class.java) {
                    prepare(body)
                }
                assertEquals(instruction, held.affectedSourceText.single())
            }
        }
    }

    @Test
    fun cleanAuditsStillReviewSpokenFillersAndProductWordsThatResembleConditions() {
        val pears = Row("pears", 2, "piece", "requested_pieces", quantityText = "two")
        val cases = listOf(
            Triple("two, please, pears", pears, offer("pears", "Pears", "1 piece")),
            Triple("two, you know, pears", pears, offer("pears", "Pears", "1 piece")),
            Triple("two agar agar packets", Row("agar agar", 2, "pack", "retail_units", "pack"),
                offer("agar", "Agar Agar Packet", "50 g")),
        )
        for ((instruction, row, candidate) in cases) {
            val prep = prepare(wireRows(instruction, listOf(row.copy(source = instruction))))
            val checked = assessSwiggyIntentQuantity(prep.items.single(), SwiggyMcpClient.Recommendations(listOf(candidate)))
            val cart = SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to candidate), emptySet(), prep.auditedBasket)
            val requested = requireNotNull(cart) { instruction }.requestedItems.single()
            assertEquals(instruction, candidate.skuId to 2, requested.skuId to requested.quantity)
        }
    }

    @Test
    fun aDietaryClaimCannotBecomeChatterBySplittingItsAuditSpans() {
        val primary = "one milk packet"
        val source = "$primary. Sugar-free only."
        val spans = listOf(primary.length, source.indexOf("Sugar"), source.indexOf("-free"), source.length)
        fun quote(start: Int, end: Int) = quotePayload(GroceryIntentReviewV2Quote(source.substring(start, end), start, end))
        fun background(q: String) = """{"source":$q,"role":"background","row_indices":[]}"""
        val split = spans.zipWithNext().map { (start, end) -> quote(start, end) }
        val body = wireRows(source, listOf(Row("milk", 1, "pack", "retail_units", "packet", source = primary)))
            .replace(background(quote(primary.length, source.length)), split.joinToString(",") { background(it) })
            .replace("\"context\":[]", "\"context\":[" + split.joinToString(",") { """{"kind":"background","source":$it}""" } + "]")
        assertEquals(setOf(GroceryIntentInterpretedHoldCode.UNSUPPORTED_CONTEXT), GroceryIntentInterpretedReview
            .parse(body, source).holdReasons.map { it.code }.toSet())
    }

    @Test
    fun politeAndNonActionableBackgroundStillProduceReview() {
        for (instruction in listOf(
            "No worries. one milk packet",
            "one milk packet, please. Thanks for your help.",
            "Just chatting today. one milk packet",
        )) {
            val itemSource = "one milk packet"
            val preparation = prepare(wireRows(instruction, listOf(Row(
                "milk", 1, "pack", "retail_units", "packet", source = itemSource,
            ))))
            assertEquals(instruction, itemSource, preparation.items.single().rawText)
            assertEquals(1, preparation.items.size)
        }
    }

    @Test
    fun sourceMismatchAndAnyUnresolvedOrBlockedCoverageHoldTheCompleteOriginal() {
        val original = "one milk packet"
        val body = wire(original, "milk", 1, "pack", "retail_units", "pack")
        assertThrows(IllegalArgumentException::class.java) {
            GroceryIntentInterpretedReview.parse(body.replace(original, "one oat milk packet"), original)
        }
        val omittedSource = body.replace("\"role\":\"item\",\"row_indices\":[0]", "\"role\":\"background\",\"row_indices\":[]")
        assertThrows(IllegalArgumentException::class.java) { GroceryIntentInterpretedReview.parse(omittedSource, original) }

        val blocked = body.replace("\"blocked_rows\":[]", "\"blocked_rows\":[{\"row_index\":0,\"source\":{\"text\":\"one milk packet\",\"start_utf16\":0,\"end_utf16\":15},\"issue_codes\":[\"binding\"]}]")
        assertThrows(IllegalArgumentException::class.java) { GroceryIntentInterpretedReview.parse(blocked, original) }

        val unresolved = wireRows("one milk packet maybe", listOf(Row(
            "milk", 1, "pack", "retail_units", "pack", source = original,
        ))).replace("\"role\":\"background\"", "\"role\":\"unresolved\"")
        val unresolvedHold = assertThrows(IntentNeedsReviewException::class.java) {
            GroceryIntentInterpretedReview.parse(unresolved, "one milk packet maybe").prepareForReview()
        }
        assertEquals(listOf("one milk packet maybe"), unresolvedHold.affectedSourceText)

        val heldReview = GroceryIntentInterpretedReview.parse(body.replace("\"issues\":[]", "\"issues\":[\"diet\"]"), original)
        val hold = assertThrows(IntentNeedsReviewException::class.java) { heldReview.prepareForReview() }
        assertEquals(listOf(original), hold.affectedSourceText)
    }

    @Test
    fun localEditHoldHighlightsOnlyOneAuditedRowAndReReadKeepsItsUnchangedSibling() {
        val original = "oats; pears"
        val rows = listOf(
            Row("oats", null, "unspecified", "unstated", source = "oats", auditIssues = listOf("quantity")),
            Row("pears", null, "unspecified", "unstated", source = "pears"),
        )
        val parsed = GroceryIntentInterpretedReview.parse(wireRows(original, rows), original)

        val wholeBasketHold = assertThrows(IntentNeedsReviewException::class.java) { parsed.prepareForReview() }
        assertEquals(listOf(original), wholeBasketHold.affectedSourceText)
        val local = assertThrows(GroceryLocalEditHold::class.java) { parsed.prepareOrRequestEdit() }
        assertEquals(listOf(0 until "oats".length), local.ranges)

        // Simulate an actual wording repair, then parse and prepare the complete new basket.
        val edited = "one packet of oats; pears"
        val repaired = prepare(wireRows(edited, listOf(
            Row("oats", 1, "pack", "retail_units", "packet", source = "one packet of oats", quantityText = "one"),
            Row("pears", null, "unspecified", "unstated", source = "pears"),
        )))
        assertEquals(2, repaired.items.size)
        assertEquals("one packet of oats", repaired.items[0].rawText)
        assertEquals("pears", repaired.items[1].rawText)
        assertEquals("pears", repaired.items[1].query)
    }

    @Test
    fun localEditHintsSupportTwoIsolatedRowsButNotUnknownOrAllAffectedBaskets() {
        val source = "oats; pears; tea"
        val rows = listOf("oats", "pears", "tea").mapIndexed { index, name ->
            Row(name, null, "unspecified", "unstated", source = name,
                auditIssues = if (index == 0 || index == 2) listOf("quantity") else emptyList())
        }
        val twoRows = GroceryIntentInterpretedReview.parse(wireRows(source, rows), source)
        val twoLocal = assertThrows(GroceryLocalEditHold::class.java) { twoRows.prepareOrRequestEdit() }
        assertEquals(listOf(0 until 4, 13 until 16), twoLocal.ranges)

        val unknownRows = listOf(
            Row("oats", null, "unspecified", "unstated", source = "oats", auditIssues = listOf("unknown")),
            Row("pears", null, "unspecified", "unstated", source = "pears"),
        )
        val unknown = GroceryIntentInterpretedReview.parse(wireRows("oats; pears", unknownRows), "oats; pears")
        assertThrows(IntentNeedsReviewException::class.java) { unknown.prepareOrRequestEdit() }

        val allAffected = GroceryIntentInterpretedReview.parse(wireRows("oats; pears", listOf(
            Row("oats", null, "unspecified", "unstated", source = "oats", auditIssues = listOf("quantity")),
            Row("pears", null, "unspecified", "unstated", source = "pears", auditIssues = listOf("quantity")),
        )), "oats; pears")
        assertThrows(IntentNeedsReviewException::class.java) { allAffected.prepareOrRequestEdit() }
    }

    @Test fun localEditCannotNarrowAConjoinedDietaryRequestToTheLastRow() {
        val text = "sugar-free biscuits and juice"
        val rows = listOf(
            Row("biscuits", null, "unspecified", "unstated", source = "sugar-free biscuits",
                requirements = listOf(Requirement("sugar-free", "ingredient",
                    listOf(IngredientPredicate(IngredientPredicateOperator.ABSENT, "sugar"))))),
            Row("juice", null, "unspecified", "unstated", source = "juice", auditIssues = listOf("quantity")))
        val review = GroceryIntentInterpretedReview.parse(wireRows(text, rows), text)
        assertThrows(IntentNeedsReviewException::class.java) { review.prepareOrRequestEdit() }
    }

    @Test
    fun duplicateOrMalformedLocalEditRangesFailClosed() {
        val source = "oats; pears"
        assertTrue(GroceryIntentEditHints.fromRanges(source, listOf(0 until 4, 0 until 4)).isEmpty())
        assertTrue(GroceryIntentEditHints.fromRanges(source, listOf((-1) until 4)).isEmpty())
    }

    @Test
    fun editedQueryAndQuantityCannotUseAnAuditedProvenance() {
        val original = "one milk packet"
        val prepared = GroceryIntentInterpretedReview.parse(
            wire(original, "milk", 1, "pack", "retail_units", "pack"), original,
        ).prepareForReview()
        val item = prepared.items.single()
        val offer = offer("milk", "Milk Packet", "500 ml")
        val changedQuery = item.copy(query = "oat milk")
        val changedQuantity = item.copy(quantity = com.example.beta.automation.Quantity.Count(2))
        val changedExclusion = item.copy(avoidPhrases = listOf("synthetic allergen"))
        val changedPack = item.copy(intentQuantityProvenance = item.intentQuantityProvenance!!.copy(
            unitSize = IntentLocalAmount("750 ml", 0, 3, "750", java.math.BigDecimal("750"), "ml"),
        ))
        val changedOrigin = item.copy(intentQuantityProvenance = item.intentQuantityProvenance!!.copy(
            origin = com.example.beta.automation.IntentQuantityOrigin.LOCAL,
        ))
        assertFalse(isSwiggyCandidateAllowed(changedQuery, offer))
        assertFalse(isSwiggyCandidateAllowed(changedQuantity, offer))
        assertFalse(isSwiggyCandidateAllowed(changedExclusion, offer))
        assertFalse(isSwiggyCandidateAllowed(changedPack, offer))
        assertFalse(isSwiggyCandidateAllowed(changedOrigin, offer))
        assertFalse(auditedIntentBasketMatches(listOf(changedQuery), original))
        assertFalse(auditedIntentBasketMatches(listOf(changedQuantity), original))
    }

    @Test
    fun dietaryRemovalDowngradePackChangeAndSellerEvidenceMutationInvalidateAuditedItem() {
        val instruction = "one soap without fragrance"
        val predicate = IngredientPredicate(IngredientPredicateOperator.ABSENT, "fragrance")
        val prep = prepare(wireRows(instruction, listOf(Row("soap", 1, "count", "requested_pieces",
            requirements = listOf(Requirement("without fragrance", "ingredient", listOf(predicate)))))))
        val original = prep.items.single()
        val offer = candidate("soap", "Soap no fragrance", sku = "sku-soap", ingredientField = "Soap no fragrance",
            quantityFields = CatalogueQuantityFields(variantName = "Pack"))
        val dietaryRemoved = original.copy(avoidPhrases = emptyList())
        val predicateDowngraded = original.copy(intentQuantityProvenance = original.intentQuantityProvenance!!.copy(audited = null))
        val packChanged = original.copy(intentQuantityProvenance = original.intentQuantityProvenance!!.copy(
            unitSize = IntentLocalAmount("2 pieces", 0, 1, "2", java.math.BigDecimal("2"), "piece"),
        ))
        assertFalse(isSwiggyCandidateAllowed(dietaryRemoved, offer))
        assertFalse(isSwiggyCandidateAllowed(predicateDowngraded, offer))
        assertFalse(isSwiggyCandidateAllowed(packChanged, offer))

        val poisonedQuantity = offer.copy(catalogueQuantity = offer.catalogueQuantity!!.copy(skuId = "different-sku"))
        assertTrue(resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(original,
            SwiggyMcpClient.Recommendations(listOf(poisonedQuantity))), poisonedQuantity) is SwiggyCartQuantityResolution.Held)
        val transplantedIngredient = offer.copy(skuId = "other-sku")
        assertFalse(isSwiggyCandidateAllowed(original, transplantedIngredient))
    }

    @Test fun measuredContentsAssessmentHandlesOrdinaryNounsWithoutAnEdibleWordList() {
        for (noun in listOf("black tea", "basmati rice", "white sugar", "laundry liquid")) {
            val unit = if (noun == "laundry liquid") "ml" else "g"
            val source = "500 $unit $noun"
            val item = prepare(wireRows(source, listOf(Row(noun, 500, unit, "physical_total", quantityText = "500")))).items.single()
            val request = requireNotNull(SwiggyQuantityRequirement.from(item))
            val body = quantityResponse(request, noun, "250 $unit")
            val result = SwiggyMcpClient.parseRecommendationBatch(body, expectMerchandiseEvidence = true,
                expectedQuantities = listOf(request)).single()
            val candidate = result.candidates.single()
            val checked = assessSwiggyIntentQuantity(item, result)
            assertEquals(noun, SwiggyCartQuantityResolution.Exact(2), resolveSwiggyCartQuantity(checked, candidate))
            val receipt = requireNotNull(candidate.quantityAssessment)
            assertNull(receipt.physicalMeasure(item.copy(rawText = "other request"), candidate))
            assertNull(receipt.physicalMeasure(item, candidate.copy(skuId = "other-sku")))
            assertNull(receipt.physicalMeasure(item, candidate.copy(variant = "125 $unit")))
        }
    }

    @Test fun measurementRoleKeepsExactDivisionCapsAndTheDefaultOffWire() {
        val source = "500 g black tea"
        val item = prepare(wireRows(source, listOf(Row("black tea", 500, "g", "physical_total", quantityText = "500")))).items.single()
        val req = requireNotNull(SwiggyQuantityRequirement.from(item))
        for (size in listOf("300 g", "1 g")) {
            val response = SwiggyMcpClient.parseRecommendationBatch(quantityResponse(req, "black tea", size),
                expectMerchandiseEvidence = true, expectedQuantities = listOf(req)).single()
            assertTrue(resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(item,response),response.candidates.single())
                is SwiggyCartQuantityResolution.Held)
        }
        val (query, phrase) = swiggyCatalogueLookup(item)
        fun fields(enabled: Boolean) = SwiggyMcpClient.recommendationBatchFields("synthetic-home", listOf(query),
            listOf(phrase), listOf(item.ingredientProvenance), listOf(item), quantityRolesEnabled = enabled).body
        assertFalse(fields(false).containsKey("quantityRequirements"))
        assertEquals(listOf(req.toPayload()), fields(true)["quantityRequirements"])
    }

    @Test fun measurementRoleReceiptCannotLoseSourceFieldOrCandidateBinding() {
        val source = "500 g black tea"
        val item = prepare(wireRows(source, listOf(Row("black tea", 500, "g", "physical_total", quantityText = "500")))).items.single()
        val req = requireNotNull(SwiggyQuantityRequirement.from(item))
        val body = quantityResponse(req, "black tea", "250 g")
        for (bad in listOf(body.replace("\"quantityRoleVersion\":1", "\"quantityRoleVersion\":2"),
            body.replace("\"sourceText\":\"500 g black tea\"", "\"sourceText\":\"500 g milk\""),
            body.replace("\"field\":\"quantityDescription\"", "\"field\":\"title\""),
            body.replace("\"value\":\"250 g\"", "\"value\":\"125 g\""),
            body.replace("\"policy\":\"quantity-role-v1\"", "\"policy\":\"other\""))) {
            assertThrows(IllegalArgumentException::class.java) {
                SwiggyMcpClient.parseRecommendationBatch(bad, expectMerchandiseEvidence = true, expectedQuantities = listOf(req))
            }
        }
    }

    @Test fun quantityAndPropertyReceiptsCannotComeFromDifferentSnapshots() {
        val source = "500 g black tea"
        val item = prepare(wireRows(source, listOf(Row("black tea", 500, "g", "physical_total", quantityText = "500")))).items.single()
        val q = requireNotNull(SwiggyQuantityRequirement.from(item))
        // Decoder-only conjunction fixture, not evidence that a source interpreter creates this property.
        val prop = SellerPropertyRequirement.fromPayload(JsonParser("""{"version":2,"subject":"black tea","source":{"text":"500 g black tea","start_utf16":0,"end_utf16":15},"requirements":[{"id":"r6:11","source":{"text":"black","start_utf16":6,"end_utf16":11}}]}""").parseStrict())
        fun read(fingerprint: String) = SwiggyMcpClient.parseRecommendationBatch(
            quantityResponse(q, "black tea", "250 g", prop, fingerprint), expectedSellerProperties = listOf(prop),
            expectMerchandiseEvidence = true, expectedQuantities = listOf(q))
        assertEquals(1, read("c".repeat(64)).single().candidates.size)
        assertThrows(IllegalArgumentException::class.java) { read("d".repeat(64)) }
    }

    @Test fun quantityRoleSeparatesSingularSellingContextFromPhysicalArithmetic() {
        for ((noun, unit, contexts) in listOf(
            Triple("black tea", "g", listOf("1 pack", "1 bag")),
            Triple("white sugar", "g", listOf("1 pack", "1 pouch")),
            Triple("laundry liquid", "ml", listOf("1 pack", "1 bottle")),
        )) {
            val source = "500 $unit $noun"
            val item = prepare(wireRows(source, listOf(Row(noun, 500, unit, "physical_total", quantityText = "500")))).items.single()
            val req = requireNotNull(SwiggyQuantityRequirement.from(item))
            for (context in contexts) {
                val rec = SwiggyMcpClient.parseRecommendationBatch(
                    quantityResponse(req, noun, "250 $unit", context = context),
                    expectMerchandiseEvidence = true, expectedQuantities = listOf(req)).single()
                val candidate = rec.candidates.single()
                assertEquals("$noun / $context", GroceryPackMeasure.of(250.toBigDecimal(), unit),
                    candidate.quantityAssessment?.physicalMeasure(item, candidate))
                val checked = assessSwiggyIntentQuantity(item, rec)
                assertEquals("$noun / $context", SwiggyCartQuantityResolution.Exact(2), resolveSwiggyCartQuantity(checked, candidate))
            }
        }
    }

    @Test fun invalidRequiredQuantityReceiptCannotUseLegacyContentsAsFallback() {
        val source = "500 g chana dal"
        val item = prepare(wireRows(source, listOf(Row("chana dal", 500, "g", "physical_total", quantityText = "500")))).items.single()
        val req = requireNotNull(SwiggyQuantityRequirement.from(item))
        val rec = SwiggyMcpClient.parseRecommendationBatch(
            quantityResponse(req, "chana dal", "250 g", context = "1 pack", citeMetric = false),
            expectMerchandiseEvidence = true, expectedQuantities = listOf(req)).single()
        val candidate = rec.candidates.single()
        assertNull(candidate.quantityAssessment?.physicalMeasure(item, candidate))
        val checked = assessSwiggyIntentQuantity(item, rec)
        assertTrue(resolveSwiggyCartQuantity(checked, candidate) is SwiggyCartQuantityResolution.Held)
    }

    @Test fun quantityRoleRetainsUncitedSizeMultiplicityAndRoleVetoes() {
        val source = "500 g black tea"
        val item = prepare(wireRows(source, listOf(Row("black tea", 500, "g", "physical_total", quantityText = "500")))).items.single()
        val req = requireNotNull(SwiggyQuantityRequirement.from(item))
        fun denied(body: String, reason: String, mustReachReceipt: Boolean = false) {
            fun parse() = SwiggyMcpClient.parseRecommendationBatch(body,
                expectMerchandiseEvidence = true, expectedQuantities = listOf(req)).single()
            val rec = if (mustReachReceipt) parse() else runCatching(::parse).getOrNull() ?: return
            if (mustReachReceipt) {
                assertEquals(reason, 1, rec.candidates.size)
                assertTrue(reason, rec.candidates.single().quantityAssessment != null)
            }
            for (candidate in rec.candidates) {
                assertNull(reason, candidate.quantityAssessment?.physicalMeasure(item, candidate))
                val checked = assessSwiggyIntentQuantity(item, rec)
                assertTrue(reason, resolveSwiggyCartQuantity(checked, candidate) is SwiggyCartQuantityResolution.Held)
            }
        }
        for (context in listOf("2 packs", "1 pack of 2 pieces", "1 pack plus 1 free", "2 x 250 g", "one item"))
            denied(quantityResponse(req, "black tea", "250 g", context = context), context)
        denied(quantityResponse(req, "black tea", "250 g", context = "1 pack", extraField = "packSize" to "500 g"), "uncited conflicting size")
        for (role in listOf("Prepared yield: 250 g", "Adult dose: 250 g", "Capacity: 250 g",
            "Prepared yield after dilution", "Adult dose"))
            denied(quantityResponse(req, "black tea", "250 g", context = "1 pack", extraField = "subTitle" to role), role, true)
        denied(quantityResponse(req, "black tea", "250 g", context = "1 pack", citeMetric = false), "no cited physical measurement")
    }

    private fun quantityResponse(req: SwiggyQuantityRequirement, title: String, size: String,
        seller: SellerPropertyRequirement? = null, sellerFingerprint: String = "c".repeat(64),
        context: String? = null, citeMetric: Boolean = true, extraField: Pair<String, String>? = null): String {
        val payload = req.toPayload().entries.joinToString(prefix="{", postfix="}") { (k,v) ->
            JSONObject.quote(k) + ":" + if (v is String) JSONObject.quote(v) else v.toString() }
        val metricKey = if (context == null) "quantityDescription" else "variantName"
        val rawFields = listOfNotNull(metricKey to size, context?.let { "quantityDescription" to it }, extraField)
        val rawJson = rawFields.joinToString(",") { (k, v) -> JSONObject.quote(k) + ":" + JSONObject.quote(v) }
        val cited = listOfNotNull(context?.let { "quantityDescription" to it }, (metricKey to size).takeIf { citeMetric })
        val evidence = cited.joinToString(",") { (k, v) -> """{"field":${JSONObject.quote(k)},"value":${JSONObject.quote(v)}}""" }
        val ingredients = """{"version":1,"source":"search_variation","spinId":"synthetic-spin","skuId":"synthetic-sku","fields":{"title":"$title",$rawJson}}"""
        val mirror = """{"spinId":"synthetic-spin","skuId":"synthetic-sku","label":"$title","variant":"$size","subtitle":null,"catalogueIngredients":$ingredients}"""
        val quantity = """{"version":1,"source":"search_variation","spinId":"synthetic-spin","skuId":"synthetic-sku","fields":{$rawJson}}"""
        val receipt = """{"policy":"quantity-role-v1","snapshotFingerprint":"${"c".repeat(64)}","requirement":$payload,"candidate":$mirror,"fields":[$evidence]}"""
        val sellerExtra = seller?.let { """, "sellerAssessment":{"policy":"${SwiggySellerAssessment.policyFor(it)}","snapshotFingerprint":"$sellerFingerprint","requirement":${payloadJson(it)},"candidate":$mirror,"properties":${strings(it.properties)}}""" }.orEmpty()
        val candidate = mirror.dropLast(1) + """, "catalogueQuantity":$quantity,"quantityAssessment":$receipt$sellerExtra}"""
        val envelopeExtra = seller?.let { """, "sellerPropertyVersion":2,"sellerAssessmentPolicy":"${SwiggySellerAssessment.policyFor(it)}"""" }.orEmpty()
        val rowExtra = seller?.let { """, "sellerProperties":${payloadJson(it)}""" }.orEmpty()
        return """{"quantityRoleVersion":1,"merchandiseEvidenceVersion":1$envelopeExtra,"results":[{"query":"$title","quantityRequirement":$payload$rowExtra,"candidates":[$candidate],"suggested":$candidate}]}"""
    }

    private fun offer(query: String, title: String, size: String) = RecommendationCandidate(
        spinId = "synthetic-$query", label = title, skuId = "synthetic-sku-$query",
        merchandiseEvidenceRequested = true,
        catalogueIngredients = sellerTitleFixture("synthetic-$query", "synthetic-sku-$query", title, size),
        catalogueQuantity = CatalogueQuantityEvidence(
            1, "search_variation", "synthetic-$query", "synthetic-sku-$query",
            CatalogueQuantityFields(variantName = size),
        ),
    )

    private fun candidate(
        query: String, title: String, variant: String? = null, sku: String,
        quantityFields: CatalogueQuantityFields? = null, ingredientField: String? = null,
    ): RecommendationCandidate {
        val spin = "spin-$query"
        return RecommendationCandidate(
            spinId = spin, label = title, variant = variant, skuId = sku,
            merchandiseEvidenceRequested = true,
            catalogueQuantity = quantityFields?.let { CatalogueQuantityEvidence(1, "search_variation", spin, sku, it) },
            catalogueIngredients = sellerTitleFixture(spin, sku, title, ingredientField ?: variant),
        )
    }

    private fun wire(
        instruction: String, name: String, quantity: Int, unit: String, role: String, packaging: String?,
    ): String = wireRows(instruction, listOf(Row(name, quantity, unit, role, packaging, source = instruction)))

    private fun prepare(body: String): GroceryIntentPreparation {
        val root = JsonParser(body).parseStrict() as JsonValue.Obj
        return GroceryIntentInterpretedReview.parse(body, (root.members.getValue("instruction") as JsonValue.Str).value).prepareForReview()
    }

    // JVM fixtures use no Android org.json stub. Production wire construction
    // requires separate device verification; the predicate mapper is shared.
    private object JSONObject {
        fun quote(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
    }

    private fun wireRows(instruction: String, inputRows: List<Row>): String {
        val rows = inputRows.map { if (it.source.isEmpty()) it.copy(source = instruction) else it }
        val starts = rows.map { row -> instruction.indexOf(row.source).also { require(it >= 0 && instruction.indexOf(row.source, it + 1) < 0) } }
        val ranges = rows.indices.map { starts[it] until (starts[it] + rows[it].source.length) }
        val boundaries = (listOf(0, instruction.length) + ranges.flatMap { listOf(it.first, it.last + 1) }).distinct().sorted()
        val claims = rows.joinToString(",") { row -> claimJson(row) }
        val requirementClaims = rows.joinToString(",") { row ->
            row.requirements.joinToString(prefix = "[", postfix = "]") { requirement ->
                """{"source_text":${JSONObject.quote(requirement.source)},"kind":${JSONObject.quote(requirement.kind)},"ingredient_predicates":${predicatesJson(requirement.predicates)}}"""
            }
        }
        val rowJson = rows.mapIndexed { index, row ->
            val start = starts[index]
            val end = start + row.source.length
            val amount = row.quantity?.let { row.quantityText ?: row.source.substringBefore(' ') }
            val amountStart = amount?.let { start + nthIndexOf(row.source, it, row.quantityOccurrence) }
            val quantityAtom = amount?.let { "{\"text\":${JSONObject.quote(it)},\"start_utf16\":$amountStart,\"end_utf16\":${amountStart!! + it.length}}" } ?: "null"
            val packStart = row.packText?.let { start + nthIndexOf(row.source, it, row.packOccurrence) }
            val packAtom = row.packText?.let { "{\"text\":${JSONObject.quote(it)},\"start_utf16\":$packStart,\"end_utf16\":${packStart!! + it.length}}" } ?: "null"
            val projected = claimJson(row).dropLast(1) + """, "packaging":null,"supporting_text":[],"quantity_text":${amount?.let { JSONObject.quote(it) } ?: "null"},"pack_text":${row.packText?.let { JSONObject.quote(it) } ?: "null"}}"""
            val boundRequirements = row.requirements.joinToString(prefix = "[", postfix = "]") { requirement ->
                val reqStart = start + nthIndexOf(row.source, requirement.source, 0)
                val reqEnd = reqStart + requirement.source.length
                val id = "r$reqStart:$reqEnd"
                """{"id":${JSONObject.quote(id)},"source":{"text":${JSONObject.quote(requirement.source)},"start_utf16":$reqStart,"end_utf16":$reqEnd},"kind":${JSONObject.quote(requirement.kind)},"ingredient_predicates":${predicatesJson(requirement.predicates)}}"""
            }
            val unassigned = row.unassigned.joinToString(prefix = "[", postfix = "]", transform = ::quotePayload)
            """{"row_index":$index,"item":$projected,"evidence":{"primary":{"text":${JSONObject.quote(row.source)},"start_utf16":$start,"end_utf16":$end},"supporting":[]},"quantity_atom":$quantityAtom,"pack_atom":$packAtom,"unassigned_numeric":$unassigned,"requirements":$boundRequirements}"""
        }.joinToString(",")
        val auditRows = rows.mapIndexed { index, row ->
            val auditRequirements = row.requirements.joinToString(prefix = "[", postfix = "]") { requirement ->
                val reqStart = starts[index] + nthIndexOf(row.source, requirement.source, 0)
                val id = "r$reqStart:${reqStart + requirement.source.length}"
                """{"id":${JSONObject.quote(id)},"kind":${JSONObject.quote(requirement.kind)},"ingredient_predicates":${predicatesJson(requirement.predicates)}}"""
            }
            val packageRole = when {
                row.packValue == null -> "unstated"
                row.packUnit in setOf("g", "kg") -> "per_unit_mass"
                row.packUnit in setOf("ml", "l") -> "per_unit_volume"
                else -> "per_unit_pieces"
            }
            """{"row_index":$index,"issues":${strings(row.auditIssues)},"quantity_role":${JSONObject.quote(row.role)},"package_size_role":${JSONObject.quote(packageRole)},"packaging":${row.packaging?.let { JSONObject.quote(it) } ?: "null"},"requirements":$auditRequirements}"""
        }.joinToString(",")
        val sourceAudit = boundaries.zipWithNext().mapNotNull { (start, end) ->
            val text = instruction.substring(start, end).takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val owners = ranges.indices.filter { start >= ranges[it].first && end <= ranges[it].last + 1 }
            val role = if (owners.isEmpty()) "background" else "item"
            """{"source":{"text":${JSONObject.quote(text)},"start_utf16":$start,"end_utf16":$end},"role":"$role","row_indices":${owners.joinToString(prefix = "[", postfix = "]")}}"""
        }.joinToString(",")
        return """{"contract_version":"grocery-intent-interpreted-v2","requires_review":true,"instruction":${JSONObject.quote(instruction)},"source_item_count":${rows.size},"claims":[$claims],"requirements":[$requirementClaims],"rows":[$rowJson],"blocked_rows":[],"context":[],"audit":{"version":"value-audit-v3","request_fingerprint":"${"a".repeat(64)}","rows":[$auditRows],"source":[$sourceAudit]}}"""
    }

    private fun claimJson(row: Row) =
        """{"name":${JSONObject.quote(row.name)},"quantity":${row.quantity ?: "null"},"quantity_unit":${JSONObject.quote(row.unit)},"pack_value":${row.packValue ?: "null"},"pack_unit":${JSONObject.quote(row.packUnit)},"required":[],"excluded":[],"source_text":${JSONObject.quote(row.source)},"needs_clarification":false}"""

    private fun strings(values: List<String>) = values.joinToString(prefix = "[", postfix = "]") { JSONObject.quote(it) }
    private fun nthIndexOf(source: String, value: String, occurrence: Int): Int {
        var from = 0
        repeat(occurrence) {
            val previous = source.indexOf(value, from)
            require(previous >= 0)
            from = previous + value.length
        }
        return source.indexOf(value, from).also { require(it >= 0) }
    }
    private fun predicatesJson(values: List<IngredientPredicate>) = values.joinToString(prefix = "[", postfix = "]") {
        val op = if (it.operator == IngredientPredicateOperator.ABSENT) "absent" else "no_addition"
        """{"operator":"$op","operand":${JSONObject.quote(it.operand)}}"""
    }

    private fun payloadJson(requirement: SellerPropertyRequirement): String {
        val entries = requirement.requirements.joinToString(prefix = "[", postfix = "]") { quote ->
            """{"id":"r${quote.startUtf16}:${quote.endUtf16}","source":${quotePayload(quote)}}"""
        }
        return """{"version":2,"subject":${JSONObject.quote(requirement.subject)},"source":${quotePayload(requirement.source)},"requirements":$entries}"""
    }

    private fun quotePayload(quote: GroceryIntentReviewV2Quote) =
        """{"text":${JSONObject.quote(quote.text)},"start_utf16":${quote.startUtf16},"end_utf16":${quote.endUtf16}}"""

    private data class Requirement(val source: String, val kind: String, val predicates: List<IngredientPredicate> = emptyList())

    private data class Row(
        val name: String, val quantity: Number?, val unit: String, val role: String, val packaging: String? = null,
        val requirements: List<Requirement> = emptyList(),
        val auditIssues: List<String> = emptyList(), val source: String = "", val quantityText: String? = null,
        val packValue: Number? = null, val packUnit: String = "unspecified", val packText: String? = null,
        val quantityOccurrence: Int = 0, val packOccurrence: Int = 0,
        val unassigned: List<GroceryIntentReviewV2Quote> = emptyList(),
    )
}
