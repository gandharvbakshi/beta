package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.IntentLocalAmount
import com.example.beta.automation.IntentQuantityOrigin
import com.example.beta.automation.IntentQuantityProvenance
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwiggyCatalogueQuantityEvidenceTest {
    @Test fun trailingNetSizeBindsOriginalCountContainerNounAndMeasure() {
        data class Case(val source: String, val outer: String, val noun: String, val atom: String,
                        val unit: String, val search: String)
        for (c in listOf(
            Case("1 bag of millet (5 kg)", "bag", "millet", "5", "kg", "millet 5000 g"),
            Case("2 bottles of lime juice (250 ml per bottle)", "bottles", "lime juice", "250", "ml", "lime juice 250 ml"),
        )) {
            val receipt = requireNotNull(standardRetailSlots(c.source)) { c.source }
            assertEquals(c.source, receipt.source)
            assertEquals(c.source, receipt.count.source)
            assertEquals(0 until 1, receipt.count.startUtf16 until receipt.count.endUtf16)
            assertEquals(c.source.take(1), receipt.count.atom)
            assertEquals(c.outer, c.source.substring(receipt.container))
            assertEquals(c.noun, c.source.substring(receipt.identity))
            val size = requireNotNull(receipt.size)
            assertEquals(c.source, size.source)
            assertEquals(c.source.indexOf('(') + 1, size.startUtf16)
            assertEquals(c.atom, c.source.substring(size.startUtf16, size.endUtf16))
            assertEquals(c.atom, size.atom)
            assertEquals(c.unit, size.unit)
            val unitSpan = requireNotNull(GroceryIntentPhysicalUnitMatcher.after(c.source, size.endUtf16, c.unit))
            assertEquals(c.unit, c.source.substring(unitSpan.start, unitSpan.end))
            val row = prepareSwiggyMcpItems(c.source) { null }.single()
            assertEquals(receipt, row.validNamedRetailReceipt())
            assertEquals(Quantity.Count(c.source.take(1).toInt()), row.quantity)
            assertEquals(c.search to c.search, swiggyCatalogueLookup(row))
        }
    }

    @Test fun trailingNoteCannotBorrowAQuantityFromNutritionYieldConditionsOrAnotherRow() {
        for (source in listOf(
            "2 bottles of lime juice (250 ml)",
            "1 bag of apples (150 g each)",
            "2 boxes of juice bottles (250 ml each)",
            "2 boxes of juice bottles (250 ml per bottle)",
            "1 bag of millet (5 g protein)",
            "1 bag of millet (5 kg cooked)",
            "1 bag of millet (5 kg) (1 kg)",
            "1 bag of millet without salt (5 kg)",
            "1 bag of millet (5 kg) if cheap",
            "1 bag of millet (5 kg) plus a spoon",
            "1 bag of millet; lime juice (250 ml)",
        )) assertNull(source, standardRetailSlots(source))
    }

    @Test fun annotatedBottleSizeMustMatchTheChosenVariationNotJustItsOuter() {
        val source = "2 bottles of lime juice (250 ml per bottle)"
        val row = prepareSwiggyMcpItems(source) { null }.single()
        assertNotNull(row.validNamedRetailReceipt()?.size)
        val correct = splitOuterOffer("250 ml", "1 bottle", "Lime Juice")
        val wrong = splitOuterOffer("125 ml", "1 bottle", "Lime Juice")
        assertTrue(swiggyNamedRetailSizeConfirmed(row, correct))
        assertFalse(swiggyNamedRetailSizeConfirmed(row, wrong))
    }

    @Test fun unrepresentableAttachedMeasureAndUnownedEachCannotGrantCartUnits() {
        val duplicate = "1 jar of saffron (0.5 g), 1 jar of saffron (0.5 g)"
        val held = prepareSwiggyMcpItems(duplicate) { null }
        assertNotNull(swiggyMcpItemValidationMessage(duplicate, held))
        for ((source, name) in listOf(
            "1 bag of apples (150 g each)" to "Apples",
            "2 boxes of juice bottles (250 ml each)" to "Juice Bottles",
        )) {
            val (outer, size) = if (name == "Apples") "1 bag" to "150 g" else "1 box" to "250 ml"
            val item = prepareSwiggyMcpItems(source) { null }.single()
            val edition = "$outer; net ${if (size.endsWith("ml")) "volume" else "weight"} $size"
            val candidate = splitOuterOffer(edition, outer, name, display = edition)
            assertTrue(source, swiggyMcpItemValidationMessage(source, listOf(item)) != null ||
                resolveSwiggyCartQuantity(item, candidate) is SwiggyCartQuantityResolution.Held)
        }
    }

    private fun splitOuterOffer(size: String, outer: String, name: String = "Masoor Dal", display: String = outer,
                                secondTitle: String? = null, sellerSize: String = size, sellerOuter: String = outer,
                                negotiated: Boolean = false): RecommendationCandidate {
        val ids = "\"spinId\":\"spin-test\",\"skuId\":\"sku-test\""
        val proof = "\"version\":1,\"source\":\"search_variation\",$ids"
        val secondary = secondTitle?.let { ",\"productName\":\"$it\"" }.orEmpty()
        val wire = """{$ids,"label":"$name · $display","variant":"$display",
            "catalogueQuantity":{$proof,"fields":{"variantName":"$size","quantityDescription":"$outer"}},
            "catalogueIngredients":{$proof,"fields":{"title":"$name","variantName":"$sellerSize","quantityDescription":"$sellerOuter"$secondary}}}"""
        if (!negotiated) return parseCandidate(wire)
        return SwiggyMcpClient.parseRecommendationBatch(
            """{"merchandiseEvidenceVersion":1,"results":[{"candidates":[$wire]}]}""",
            expectMerchandiseEvidence = true).single().candidates.single()
    }

    @Test fun explicitSellingOuterAndPrintedNetWeightAreOneSkuReceipt() {
        val statement = "1 bag; net weight 500 g"
        val offer = splitOuterOffer(statement,"1 bag","Fresh Okra",display=statement)
        val expected = SingleOuterNetSize("bag", GroceryPackMeasure.of(BigDecimal(500),"g"))
        assertEquals("legacy dot form", expected, directVariationOffer("Fresh Okra","spin-dry","sku-dry","1 bag · 500 g").ownedOuterAndNetSize())
        assertEquals("same variation, corroborating quantity description", expected, offer.ownedOuterAndNetSize())
        assertEquals(expected.size, swiggyCatalogueSourcePhysicalMeasure(offer, "bag"))
        assertNull("the seller did not claim a jar", swiggyCatalogueSourcePhysicalMeasure(offer, "jar"))
    }

    @Test fun explicitSellingOuterAndPrintedNetVolumeAreOneSkuReceipt() {
        val statement = "1 bottle; net volume 250 ml"
        val offer = splitOuterOffer(statement,"1 bottle","Lime Juice",display=statement)
        val expected = SingleOuterNetSize("bottle", GroceryPackMeasure.of(BigDecimal(250),"ml"))
        assertEquals("net contents, not bottle capacity", expected, offer.ownedOuterAndNetSize())
        assertEquals(expected.size, swiggyCatalogueSourcePhysicalMeasure(offer,"bottle"))
    }

    @Test fun printedNetReceiptRejectsOtherRolesKeysAndConflictingSkuObservations() {
        val full = "1 bag; net weight 500 g"
        fun bag(variant: String, description: String = "1 bag", sellerOuter: String = description) =
            splitOuterOffer(variant,description,"Fresh Okra",display=variant,sellerOuter=sellerOuter)
        val valid = bag(full)
        val evidence = requireNotNull(valid.catalogueQuantity)
        val invalid = mapOf(
            "weight with a volume unit" to bag("1 bag; net weight 500 ml"),
            "volume with a mass unit" to bag("1 bag; net volume 500 g"),
            "other named unit" to bag(full,"1 box"),
            "conflicting seller snapshot" to bag(full,sellerOuter="2 bags"),
            "wrong corroboration key" to valid.copy(catalogueQuantity=evidence.copy(
                fields=CatalogueQuantityFields(variantName=full,subTitle="1 bag"))),
            "net claim only in unbound subtitle" to bag("Fresh Okra").copy(subtitle=full),
            "other SKU" to valid.copy(skuId="different-synthetic-sku"),
            "promotion" to bag("$full + free jar"),
            "competing bundle" to bag("2 x 1 bag; net weight 250 g each"),
            "capacity rating" to bag("1 bag; load capacity 500 g"),
            "yield after dilution" to bag("$full after adding water"),
        )
        for ((reason,offer) in invalid) {
            assertNull(reason, offer.ownedOuterAndNetSize())
        }
        val small = bag("1 bag; net weight 250 g")
        val wanted = prepareSwiggyMcpItems("one 500 g bag of fresh okra") { null }.single()
        val checked = assessSwiggyIntentQuantity(wanted,Recommendations(listOf(small)))
        assertFalse("Cannot use two half-size sale units as one individually sized bag", swiggyNamedRetailSizeConfirmed(checked,small))
        assertNull(SwiggyCartReviewRequest.build(listOf(checked),mapOf(0 to small),emptySet()))
    }

    private fun auditCrop(noun: String, source: String, quantity: Quantity, unit: String, role: String): ParsedItem {
        val token = source.substringBefore(' ')
        val atom = IntentLocalAmount(source, 0, token.length, token, token.toBigDecimal(), unit)
        val parsed = ParsedItem(source, noun, quantity, strictMatchPhrase = noun, requiresIntentQuantityProof = true)
        val subject = requireNotNull(SourceMerchandise.compile(source, GroceryIntentReviewV2Quote(source, 0, source.length),
            source.length, parsed.query, role, null, atom, null, GroceryIntentInterpretedAmounts(source), emptyList()))
        val basket = AuditedIntentBasket(source, "synthetic", 1, "synthetic", emptyList())
        return AuditedIntentProvenance.create(basket, 0, parsed, role, null, subject, atom, null, emptyList(), null, null).project()
    }

    @Test fun sameBananaOfferFulfilsOneKilogramButNotTwoIndividualBananas() {
        val unsolicited = splitOuterOffer("500 g", "1 pack", "Bananas")
        val offer = splitOuterOffer("500 g", "1 pack", "Bananas", negotiated = true)
        fun resolve(source: String, quantity: Quantity, unit: String, role: String): SwiggyCartQuantityResolution {
            val row = auditCrop("bananas", source, quantity, unit, role)
            assertFalse("Unrequested seller fields cannot identify produce", isSwiggyCandidateAllowed(row, unsolicited))
            assertTrue("quantity matrix must run after seller identity has passed", isSwiggyCandidateAllowed(row, offer))
            return resolveAuditedSwiggyQuantity(row, offer)
        }
        assertEquals(SwiggyCartQuantityResolution.Exact(2),
            resolve("1 kg bananas", Quantity.Weight(1000), "kg", "physical_total"))
        assertEquals(SwiggyCartQuantityResolution.Held("interpreted_quantity_not_exact"),
            resolve("2 bananas", Quantity.Count(2), "count", "requested_pieces"))
    }

    @Test fun splitWeightAndOneOuterAreNotAPieceCountOrAnIdentityOverride() {
        for ((name, outer) in listOf("Oranges" to "1 bag", "Tomatoes" to "1 packet", "Apples" to "1 pack")) {
            val noun = name.lowercase(java.util.Locale.ROOT)
            val total = auditCrop(noun, "1 kg $noun", Quantity.Weight(1000), "kg", "physical_total")
            val count = auditCrop(noun, "2 $noun", Quantity.Count(2), "count", "requested_pieces")
            val good = splitOuterOffer("250 g", outer, name, negotiated = true)
            assertEquals(name, SwiggyCartQuantityResolution.Exact(4), resolveAuditedSwiggyQuantity(total, good))
            assertTrue(name, resolveAuditedSwiggyQuantity(count, good) is SwiggyCartQuantityResolution.Held)
            for (bad in listOf(
                good.copy(skuId = "elsewhere"),
                splitOuterOffer("250 g", outer, name, sellerSize = "500 g", negotiated = true),
                splitOuterOffer("250 g", outer, name, secondTitle = "Dried $name", negotiated = true),
                splitOuterOffer("250 ml", outer, name, negotiated = true),
                splitOuterOffer("250 g", "2 packs", name, negotiated = true),
                splitOuterOffer("300 g", outer, name, negotiated = true),
            )) assertTrue(name, resolveAuditedSwiggyQuantity(total, bad) is SwiggyCartQuantityResolution.Held)
        }
    }

    @Test fun approvedSingularOuterAndSeparateSizeProveNetContentsButNotIndividualPieces() {
        // The display may repeat either owned fact. Which one is displayed does not alter the physical amount.
        for ((size, outer, form, measure) in listOf(
            listOf("500 g", "1 pack", "pack", "g"),
            listOf("750 ml", "1 bottle", "bottle", "ml"),
        )) {
            for (display in listOf(size, outer)) {
                val name = if (measure == "g") "Masoor Dal" else "Lime Juice"
                val offer = splitOuterOffer(size, outer, name, display)
                val expected = GroceryPackMeasure.of(size.substringBefore(' ').toBigDecimal(), measure)
                assertEquals("$size / $outer / display $display", expected,
                    swiggyCatalogueSourcePhysicalMeasure(offer, defaultVariant = true) { it == form })
                assertNull("Size or sale pack must not imply a piece count: $display",
                    swiggyCatalogueSourcePieceCount(offer, name))
                assertNull("One declared form is not another form",
                    swiggyCatalogueSourcePhysicalMeasure(offer, defaultVariant = true) { it == "jar" })
            }
        }
    }

    @Test fun splitSizeCannotBeBorrowedOrOverruleNestedPromotedOrConflictingContents() {
        val base = splitOuterOffer("500 g", "1 pack")
        val proof = requireNotNull(base.catalogueQuantity)
        val invalid = listOf(
            "two packs" to splitOuterOffer("500 g", "2 packs"),
            "nested display" to splitOuterOffer("500 g", "1 pack", "Masoor Dal 2 boxes"),
            "promotional title" to splitOuterOffer("500 g", "1 pack", "Masoor Dal Bonus Spoon"),
            "contradictory second size" to base.copy(catalogueQuantity = proof.copy(
                fields = proof.fields.copy(packSize = "750 g"))),
            "size only in display" to base.copy(label = "Masoor Dal · 500 g", variant = "500 g",
                catalogueQuantity = proof.copy(fields = CatalogueQuantityFields(quantityDescription = "1 pack"))),
            "missing typed outer on outer display" to base.copy(catalogueQuantity = proof.copy(
                fields = CatalogueQuantityFields(variantName = "500 g"))),
            "no owned fields" to base.copy(catalogueQuantity = null),
            "other SKU" to base.copy(skuId = "other-sku"),
            "other spin" to base.copy(spinId = "other-spin"),
            "unbound titles" to base.copy(catalogueIngredients = null),
            "seller keys exchanged, same words" to splitOuterOffer("500 g", "1 pack", sellerSize = "1 pack", sellerOuter = "500 g"),
            "seller keys exchanged with size display" to splitOuterOffer("500 g", "1 pack", display = "500 g", sellerSize = "1 pack", sellerOuter = "500 g"),
            "nested hidden seller title" to splitOuterOffer("500 g", "1 pack", secondTitle = "Masoor Dal Plus 2 Boxes"),
        )
        for ((reason, offer) in invalid) {
            assertNull(reason, swiggyCatalogueSourcePhysicalMeasure(offer, defaultVariant = true) { it == "pack" })
        }
    }

    @Test
    fun directQuantityDescriptionAndSeparateDisplayNameProveOneOuterAndNetSize() {
        val offer = directVariationOffer("Masoor Dal", "spin-dal", "sku-dal", "1 bag · 500 g")

        assertEquals(listOf("quantityDescription" to "1 bag · 500 g"), offer.catalogueQuantityFields())
        assertEquals("Masoor Dal", offer.catalogueIngredients?.titlesFor("spin-dal", "sku-dal")?.single())
        assertEquals(SingleOuterNetSize("bag", GroceryPackMeasure.of(BigDecimal(500), "g")),
            offer.ownedOuterAndNetSize())
        assertEquals(GroceryPackMeasure.of(BigDecimal(500), "g"), swiggyCatalogueSourcePhysicalMeasure(offer))
    }

    @Test
    fun directQuantityDescriptionSupportsExactTwoLinePhysicalReviewRequest() {
        val dal = directVariationOffer("Masoor Dal", "spin-dal", "sku-dal", "1 bag · 500 g")
        val rice = directVariationOffer("Basmati Rice", "spin-rice", "sku-rice", "1 bag · 500 g")
        val items = listOf(
            measuredItem("500 g masoor dal", "masoor dal", "500", "g", 500),
            measuredItem("1 kg basmati rice", "basmati rice", "1", "kg", 1000),
        )
        val offers = listOf(dal, rice)
        val assessed = items.mapIndexed { index, item ->
            assessSwiggyIntentQuantity(item, Recommendations(listOf(offers[index])))
        }

        assessed.zip(offers).forEachIndexed { index, (item, offer) ->
            assertTrue("${offer.label} must pass source and merchandise identity", isSwiggyCandidateAllowed(item, offer))
            assertTrue("${offer.label} must pass final quantity proof", swiggyIntentQuantityCandidateChecked(item, offer))
            assertEquals("row=$index must resolve its exact pack count before basket assembly",
                SwiggyCartQuantityResolution.Exact(listOf(1, 2)[index]), resolveSwiggyCartQuantity(item, offer))
        }
        val request = requireNotNull(SwiggyCartReviewRequest.build(
            assessed, mapOf(0 to dal, 1 to rice), emptySet(),
        ))
        assertEquals(listOf("sku-dal", "sku-rice"), request.requestedItems.map { it.skuId })
        assertEquals(listOf(1, 2), request.requestedItems.map { it.quantity })
        assertTrue(request.quantityProposals.isEmpty())
    }

    @Test
    fun quantityDescriptionOnlyEvidenceRejectsIncompleteOrConflictingShapes() {
        val baseline = directVariationOffer("Masoor Dal", "spin-dal", "sku-dal", "1 bag · 500 g")
        val invalid = listOf(
            baseline.copy(catalogueQuantity = baseline.catalogueQuantity!!.copy(
                fields = CatalogueQuantityFields(quantityDescription = "bag · 500 g"))),
            baseline.copy(catalogueQuantity = baseline.catalogueQuantity!!.copy(
                fields = CatalogueQuantityFields(quantityDescription = "500 g"))),
            baseline.copy(catalogueQuantity = baseline.catalogueQuantity!!.copy(
                fields = CatalogueQuantityFields(quantityDescription = "1 bag"))),
            baseline.copy(skuId = "sku-alternate"),
            baseline.copy(catalogueIngredients = null),
            baseline.copy(catalogueQuantity = baseline.catalogueQuantity!!.copy(fields = CatalogueQuantityFields())),
            baseline.copy(catalogueQuantity = baseline.catalogueQuantity!!.copy(fields = CatalogueQuantityFields(
                quantityDescription = "1 bag · 500 g", variantName = "1 bag · 300 g",
            ))),
            RecommendationCandidate("spin-dal", "Masoor Dal · 1 bag · 500 g", variant = "1 bag · 500 g", skuId = "sku-dal"),
            directVariationOffer("Masoor Dal Promo", "spin-dal", "sku-dal", "1 bag · 500 g"),
            directVariationOffer("Masoor Dal", "spin-dal", "sku-dal", "2 bags · 500 g"),
            directVariationOffer("Masoor Dal", "spin-dal", "sku-dal", "1 bag · 500 g + extra"),
        )
        invalid.forEachIndexed { index, offer ->
            assertNull("shape $index must not prove an outer-and-net offer: ${offer.label}", offer.ownedOuterAndNetSize())
        }

        val item = measuredItem("500 g masoor dal", "masoor dal", "500", "g", 500)
        assertFalse("wrong seller title cannot establish the requested merchandise identity",
            isSwiggyCandidateAllowed(item, directVariationOffer("Other Dal", "spin-dal", "sku-dal", "1 bag · 500 g")))
        val salted = baseline.copy(subtitle = "salted")
        assertFalse("dietary conflict remains a veto", isSwiggyCandidateAllowed(item.copy(avoidPhrases = listOf("salt")), salted))
    }

    @Test
    fun joinedSizeDoesNotTurnAPromotionIntoSingleSkuContentsOrMistakeDietaryFreeForAGift() {
        val size = "1 carton · 250 ml"
        val base = candidateWithEvidence()
        fun offer(title: String) = base.copy(label = "$title · $size", variant = size,
            catalogueQuantity = base.catalogueQuantity!!.copy(fields = CatalogueQuantityFields(variantName = size)))
        val expected = GroceryPackMeasure.of(BigDecimal(250), "ml")
        for (title in listOf("Oat Drink", "Sugar-Free Oat Drink", "Lactose Free Milk", "Gluten-Free Cocoa")) {
            val candidate = offer(title)
            assertEquals(title, SingleOuterNetSize("carton", expected), candidate.ownedOuterAndNetSize())
            assertEquals(title, expected, swiggyCatalogueSourcePhysicalMeasure(candidate))
        }
        for (title in listOf("Oat Drink Gift", "Oat Drink Promo", "Cocoa Free Spoon", "Cocoa Bonus Sample",
            "Oat Drink + Extra", "Sugar-Free Oat Drink Free Spoon", "Oat Drink Complimentary Cup")) {
            val candidate = offer(title)
            assertNull(title, candidate.ownedOuterAndNetSize())
            assertNull(title, swiggyCatalogueSourcePhysicalMeasure(candidate))
        }
    }

    @Test
    fun absentEvidenceRemainsLegacyAndValidWirePreservesRawFields() {
        val absent = parseCandidate("""{"spinId":"spin-1","skuId":"sku-1","label":"Milk"}""")
        assertNull(absent.catalogueQuantity)
        assertFalse(absent.catalogueQuantityInvalid)
        assertNull(absent.catalogueQuantityIssue())
        assertNull(absent.catalogueQuantityFields())
        assertNull(absent.catalogueQuantityIdentityKey())

        val valid = parseCandidate(candidateJson(fields = """{"variantName":" Full cream ","packSize":"500 ml"}"""))
        assertEquals(listOf("variantName" to " Full cream ", "packSize" to "500 ml"),
            valid.catalogueQuantityFields())
        assertNull(valid.catalogueQuantityIssue())
        assertNotNull(valid.catalogueQuantityIdentityKey())
        assertEquals(valid.catalogueQuantityIdentityKey(), valid.catalogueQuantityIdentityKey())
    }

    @Test
    fun invalidPresentEvidenceIsRetainedAsInvalidAcrossWireShapes() {
        val invalidCandidates = listOf(
            candidateJson(version = "2"),
            candidateJson(source = "history"),
            candidateJson(evidenceSpinId = "another-spin"),
            candidateJson(evidenceSkuId = "another-sku"),
            candidateJson(fields = """{"variant":"Milk","unknown":"x"}"""),
            candidateJson(fields = """{"variant":500}"""),
            candidateJson(fields = """{"variant":"   "}"""),
            candidateJson(fields = """{"variant":"bad\u0001text"}"""),
            candidateJson(fields = "{}"),
            """{"spinId":"spin-1","skuId":"sku-1","label":"Milk","catalogueQuantity":null}""",
            """{"id":"spin-1","skuId":"sku-1","label":"Milk","catalogueQuantity":{"version":1,"source":"search_variation","spinId":"spin-1","skuId":"sku-1","fields":{"packSize":"500 ml"}}}""",
            """{"spinId":"spin-1","skuId":"sku-1","label":"Milk","catalogueQuantity":{"version":1,"source":"search_variation","spinId":"spin-1","skuId":"sku-1","fields":{"packSize":"500 ml","packSize":"1 L"}}}""",
            """{"spinId":"spin-1","skuId":"sku-1","skuId":"sku-2","label":"Milk","catalogueQuantity":{"version":1,"source":"search_variation","spinId":"spin-1","skuId":"sku-2","fields":{"packSize":"500 ml"}}}""",
        )
        invalidCandidates.forEachIndexed { index, json ->
            val candidate = parseCandidate(json)
            assertTrue("case $index", candidate.catalogueQuantityInvalid)
            assertNotNull("case $index", candidate.catalogueQuantityIssue())
            assertNull("case $index", candidate.catalogueQuantityFields())
            assertNull("case $index", candidate.catalogueQuantityIdentityKey())
        }
    }

    @Test
    fun recursiveFieldLookupCannotUseNestedEvidenceAsCandidateVariant() {
        val candidate = parseCandidate(candidateJson(fields = """{"variant":"500 ml"}"""))
        assertEquals("Milk", candidate.label)
        assertNull(candidate.variant)
        assertEquals(listOf("variant" to "500 ml"), candidate.catalogueQuantityFields())
    }

    @Test
    fun directDtoEvidenceMustStillBindToExactCandidateIdsAndValues() {
        val valid = candidateWithEvidence()
        assertNull(valid.catalogueQuantityIssue())
        assertEquals(listOf("packSize" to "500 ml"), valid.catalogueQuantityFields())
        assertTrue(valid.catalogueQuantityIdentityKey()!!.contains("search_variation"))
        assertNotNull(valid.copy(skuId = "sku-other").catalogueQuantityIssue())
        assertNull(valid.copy(catalogueQuantity = valid.catalogueQuantity!!.copy(spinId = "spin-other"))
            .catalogueQuantityIdentityKey())
        assertNotNull(valid.copy(catalogueQuantityInvalid = true).catalogueQuantityIssue())
    }

    @Test
    fun changedQuantityEvidenceInvalidatesPreviouslyAssessedCandidate() {
        val source = "two milk"
        val item = ParsedItem(
            rawText = source,
            query = "milk",
            quantity = Quantity.Count(2),
            strictMatchPhrase = "milk",
            requiresIntentQuantityProof = true,
            intentQuantityProvenance = com.example.beta.automation.IntentQuantityProvenance(
                origin = IntentQuantityOrigin.LOCAL,
                primaryText = source,
                rawText = source,
                resolvedQuantity = Quantity.Count(2),
                local = IntentLocalAmount(source, 0, 3, "two", BigDecimal("2"), "count"),
                query = "milk",
                strictMatchPhrase = "milk",
                retailPackCount = false,
                logicalPieceCount = false,
            ),
        )
        val original = candidateWithEvidence()
        val assessed = assessSwiggyIntentQuantity(item, Recommendations(listOf(original), original))
        assertTrue(swiggyIntentQuantityCandidateChecked(assessed, original))

        val changed = original.copy(catalogueQuantity = original.catalogueQuantity!!.copy(
            fields = CatalogueQuantityFields(packSize = "1 L"),
        ))
        assertFalse(swiggyIntentQuantityCandidateChecked(assessed, changed))
        assertFalse(swiggyIntentQuantityCandidateChecked(assessed, original.copy(catalogueQuantityInvalid = true)))
    }

    private fun parseCandidate(candidate: String): RecommendationCandidate =
        SwiggyMcpClient.parseRecommendations("""{"candidates":[$candidate]}""").candidates.single()

    private fun directVariationOffer(displayName: String, spin: String, sku: String,
                                     quantityDescription: String): RecommendationCandidate = parseCandidate(
        """{"spinId":"$spin","skuId":"$sku","label":"$displayName · $quantityDescription","variant":"$quantityDescription","catalogueQuantity":{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"quantityDescription":"$quantityDescription"}},"catalogueIngredients":{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"displayName":"$displayName","quantityDescription":"$quantityDescription"}}}""",
    )

    private fun measuredItem(source: String, identity: String, amount: String, unit: String, grams: Int): ParsedItem {
        val start = source.indexOf(amount)
        require(start >= 0 && source.indexOf(amount, start + amount.length) < 0)
        val local = IntentLocalAmount(source, start, start + amount.length, amount, BigDecimal(amount), unit)
        val quantity = Quantity.Weight(grams)
        return ParsedItem(
            rawText = source,
            query = identity,
            quantity = quantity,
            strictMatchPhrase = identity,
            requiresIntentQuantityProof = true,
            intentQuantityProvenance = IntentQuantityProvenance(
                origin = IntentQuantityOrigin.LOCAL,
                primaryText = source,
                rawText = source,
                resolvedQuantity = quantity,
                local = local,
                query = identity,
                strictMatchPhrase = identity,
                retailPackCount = false,
                logicalPieceCount = false,
            ),
        )
    }

    private fun candidateJson(
        version: String = "1",
        source: String = "search_variation",
        evidenceSpinId: String = "spin-1",
        evidenceSkuId: String = "sku-1",
        fields: String = """{"packSize":"500 ml"}""",
    ): String = """{"spinId":"spin-1","skuId":"sku-1","label":"Milk","catalogueQuantity":{"version":$version,"source":"$source","spinId":"$evidenceSpinId","skuId":"$evidenceSkuId","fields":$fields}}"""

    private fun candidateWithEvidence() = RecommendationCandidate(
        spinId = "spin-1",
        skuId = "sku-1",
        label = "Milk",
        catalogueQuantity = CatalogueQuantityEvidence(
            version = 1,
            source = "search_variation",
            spinId = "spin-1",
            skuId = "sku-1",
            fields = CatalogueQuantityFields(packSize = "500 ml"),
        ),
    )
}
