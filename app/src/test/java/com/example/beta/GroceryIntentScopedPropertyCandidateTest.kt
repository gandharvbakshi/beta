package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.automation.InstructionParser
import com.example.beta.automation.Quantity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A fictional search variation; the display string alone does not own the original seller claim. */
internal fun originalDietOffer(title: String, detail: String? = null): RecommendationCandidate {
    val key = title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
    val spin = "diet-spin-$key"
    val sku = "diet-sku-$key"
    return RecommendationCandidate(spinId = spin, skuId = sku, label = title, subtitle = detail,
        catalogueIngredients = sellerTitleFixture(spin, sku, title, detail = detail))
}

class GroceryIntentScopedPropertyCandidateTest {
    private data class DietaryParcel(val noun: String, val form: String, val plural: String, val condition: String,
                                    val predicate: IngredientPredicate, val title: String, val contrary: String)
    private val parcels = listOf(
        DietaryParcel("iced tea", "bottle", "bottles", "without sugar", IngredientPredicate(IngredientPredicateOperator.ABSENT, "sugar"),
            "Sugar-Free Iced Tea", "Sweetened with sugar"),
        DietaryParcel("iced tea", "bottle", "bottles", "without added sugar", IngredientPredicate(IngredientPredicateOperator.NO_ADDITION, "sugar"),
            "No Added Sugar Iced Tea", "Contains added sugar"),
        DietaryParcel("peanuts", "pouch", "pouches", "without added salt", IngredientPredicate(IngredientPredicateOperator.NO_ADDITION, "salt"),
            "Peanuts No Added Salt", "Contains added salt"),
    )

    @Test fun packagedDietarySelectionPreservesCountsClaimsAndTheChosenSellerAcrossCourtesyPositions() {
        val milk = formSeller("parcel-milk", "Toned Milk", "1 carton")
        for (parcel in parcels) for (n in listOf(1, 2)) {
            val pack = if (n == 1) "one ${parcel.form}" else "two ${parcel.plural}"
            val requested = "$pack of ${parcel.noun} ${parcel.condition}"
            val qualifying = formSeller("parcel-${parcel.noun}", parcel.title, "1 ${parcel.form}")
            assertTrue("Synthetic seller must independently own the claim", qualifying.provesSellerExclusions(listOf(parcel.predicate)))
            for ((lead, tail) in listOf("" to "", "Please get " to "", "" to " please.")) {
                val src = "${lead}two cartons of toned milk and $requested$tail"
                val rows = prepareSwiggyMcpItems(src) { null }
                assertEquals(src, 2, rows.size)
                assertNull(src, swiggyMcpItemValidationMessage(src, rows))
                assertEquals(src, listOf(Quantity.Count(2), Quantity.Count(n)), rows.map { it.quantity })
                assertEquals(src, listOf(emptyList<IngredientPredicate>(), listOf(parcel.predicate)), rows.map(::standardRetrievalPredicates))
                val picks = listOf(milk, qualifying)
                val shelves = rows.indices.map { i -> SwiggyMcpClient.Recommendations(listOf(picks[i]), query = swiggyCatalogueLookup(rows[i]).first) }
                val checked = rows.mapIndexed { i, row -> assessSwiggyIntentQuantity(row, shelves[i]) }
                val expected = listOf(milk.skuId to 2, qualifying.skuId to n)
                assertEquals("Eligible SKU and sale units: $src", expected, checked.indices.flatMap { i ->
                    swiggyEligibleDisplayOffers(checked[i], shelves[i], 5).map { it.offer.skuId to it.units }
                })
                assertEquals("Final SKU and sale units: $src", expected,
                    SwiggyCartReviewRequest.build(checked, picks.indices.associateWith { picks[it] }, emptySet())
                        ?.requestedItems?.map { it.skuId to it.quantity })
            }
        }
    }

    @Test fun packagedRestrictionCannotBorrowAClaimFromDisplayAnotherSkuOrAnotherRow() {
        val milk = formSeller("parcel-milk", "Toned Milk", "1 carton")
        for (p in parcels) {
            val src = "two cartons of toned milk and one ${p.form} of ${p.noun} ${p.condition} please."
            val rows = prepareSwiggyMcpItems(src) { null }
            assertEquals(src, 2, rows.size)
            val foreignTitle = if (p.predicate.operator == IngredientPredicateOperator.ABSENT) "Sugar-Free Almond Drink"
                else "Almond Drink No Added ${p.predicate.operand}"
            val otherShelf = SwiggyMcpClient.Recommendations(listOf(formSeller("drink-witness", foreignTitle, "1 carton")),
                query = "almond drink")
            val foreignRow = otherShelf.candidates.single()
            assertTrue(src, foreignRow.provesSellerExclusions(listOf(p.predicate)))
            val milkShelf = SwiggyMcpClient.Recommendations(listOf(milk), query = swiggyCatalogueLookup(rows[0]).first)
            val milkRow = assessSwiggyIntentQuantity(rows[0], milkShelf)
            assertTrue(src, swiggyEligibleDisplayOffers(milkRow, milkShelf, 5).any { it.offer.skuId == milk.skuId && it.units == 2 })
            val silent = formSeller("silent", p.noun, "1 ${p.form}")
            val proved = formSeller("proved", p.title, "1 ${p.form}")
            for ((why, offer) in listOf("silent" to silent, "display only" to silent.copy(label = proved.label),
                    "different SKU" to proved.copy(skuId = "unverified-sku"),
                    "other row" to silent.copy(catalogueIngredients = foreignRow.catalogueIngredients),
                    "contradicted" to formSeller("contradicted", p.title, "1 ${p.form}", detail = p.contrary),
                    "wrong selling form" to formSeller("wrong-form", p.title, "1 tin"))) {
                val shelf = SwiggyMcpClient.Recommendations(listOf(offer), query = swiggyCatalogueLookup(rows[1]).first)
                val row = assessSwiggyIntentQuantity(rows[1], shelf)
                assertTrue("$src / $why eligible", swiggyEligibleDisplayOffers(row, shelf, 5).isEmpty())
                assertNull("$src / $why final", SwiggyCartReviewRequest.build(listOf(milkRow, row),
                    mapOf(0 to milk, 1 to offer), emptySet()))
            }
        }
    }

    @Test fun courtesyPreservesGroupedSearchAndTheRestrictionOnItsOwnProduct() {
        val milk = "two cartons of toned milk"
        for ((request, predicate) in listOf(
            "one bottle of iced tea without sugar" to IngredientPredicate(IngredientPredicateOperator.ABSENT, "sugar"),
            "one jar of peanuts without added salt" to IngredientPredicate(IngredientPredicateOperator.NO_ADDITION, "salt")
        )) {
            val base = prepareSwiggyMcpItems("$milk and $request") { null }
            assertEquals(request, 2, base.size)
            for (tail in listOf("", " please.")) {
                val src = "$milk and $request$tail"
                val rows = prepareSwiggyMcpItems(src) { null }
                assertEquals(src, 2, rows.size)
                assertNull(src, swiggyMcpItemValidationMessage(src, rows))
                assertEquals(src, listOf(Quantity.Count(2), Quantity.Count(1)), rows.map { it.quantity })
                assertEquals(src, base.map(::swiggyCatalogueLookup), rows.map(::swiggyCatalogueLookup))
                assertTrue(src, standardRetrievalPredicates(rows.first()).isEmpty())
                assertEquals(src, listOf(predicate), standardRetrievalPredicates(rows.last()))
                assertEquals(src, base.last().avoidPhrases, rows.last().avoidPhrases)
            }
        }
    }

    @Test fun trimmingCourtesyCannotWaiveOrWeakenSellerEvidenceEvenOnACopiedRow() {
        for (tail in listOf("", " please.")) {
            val src = "iced tea without sugar$tail"
            val row = prepareSwiggyMcpItems(src) { null }.single()
            val affirmative = formSeller("qualifying-tea", "Sugar-Free Iced Tea", "250 ml")
            val silent = formSeller("plain-tea", "Iced Tea", "250 ml")
            val weaker = formSeller("weaker-tea", "Iced Tea No Added Sugar", "250 ml")
            val wrongSku = affirmative.copy(skuId = silent.skuId)
            val shelf = SwiggyMcpClient.Recommendations(listOf(affirmative, silent, weaker, wrongSku))
            fun units(item: com.example.beta.automation.ParsedItem, candidate: RecommendationCandidate) =
                SwiggyCartReviewRequest.build(listOf(assessSwiggyIntentQuantity(item, shelf)),
                    mapOf(0 to candidate), emptySet())?.requestedItems?.map { it.quantity }
            assertEquals(src, listOf(1), units(row, affirmative))
            for (bad in listOf(silent, weaker, wrongSku)) assertNull(src, units(row, bad))
            assertNull("Dropped exclusion: $src", units(row.copy(avoidPhrases = emptyList()), silent))
            assertNull("Dropped both representations: $src",
                units(row.copy(avoidPhrases = emptyList(), sourceLiteralExclusions = emptyList()), silent))
        }
    }

    @Test fun anOperandOrAnUnresolvedTailCannotBecomeAnApprovedShorterReading() {
        val tea = formSeller("restricted-tea", "Sugar-Free Iced Tea", "250 ml")
        for (src in listOf("iced tea without \"sugar please\"", "iced tea without sugar Please Blend",
                "iced tea without sugar please if the price drops")) {
            val rows = prepareSwiggyMcpItems(src) { null }
            if (rows.isEmpty() || swiggyMcpItemValidationMessage(src, rows) != null) continue
            val checked = rows.map { assessSwiggyIntentQuantity(it, SwiggyMcpClient.Recommendations(listOf(tea))) }
            for (keep in checked.indices) {
                assertNull("Skipping an unfamiliar name or condition cannot authorize the shorter reading: $src",
                    SwiggyCartReviewRequest.build(checked, mapOf(keep to tea), checked.indices.filter { it != keep }.toSet()))
            }
        }
    }

    @Test
    fun noAddedSugarAndSugarFreeContrastSurvivesIntoCandidateFiltering() {
        val item = preparedFixtureItem("no_added_sugar_not_sugar_free")

        assertTrue(item.query.contains("no added sugar"))
        assertEquals(listOf("sugar free"), item.avoidPhrases)
        assertEquals(item.query, item.strictMatchPhrase)
        val peanut = originalDietOffer("Peanut Butter No Added Sugar", "Contains naturally occurring sugars")
        assertFalse(isSwiggyCandidateAllowed(item, peanut.copy(catalogueIngredients = null)))
        assertFalse(isSwiggyCandidateAllowed(item, originalDietOffer("Peanut Butter No Added Sugar")))
        assertTrue("PEANUT_FIRST_CONTENT_HOLD=${swiggyCatalogueContentHold(item, peanut)}",
            isSwiggyCandidateAllowed(item, peanut))
        assertFalse(isSwiggyCandidateAllowed(item, originalDietOffer("Peanut Butter No Added Sugar Sugar Free")))
        assertFalse(isSwiggyCandidateAllowed(item, originalDietOffer("Peanut Butter Sugar Free")))

        val sugarFreeExcluded = preparedFixtureItem("excluded_sugar_free")
        assertEquals(listOf("sugar free"), sugarFreeExcluded.avoidPhrases)
        val milk = originalDietOffer("Milk", "Contains naturally occurring sugars")
        assertFalse(isSwiggyCandidateAllowed(sugarFreeExcluded, milk.copy(catalogueIngredients = null)))
        assertTrue("MILK_FIRST_CONTENT_HOLD=${swiggyCatalogueContentHold(sugarFreeExcluded, milk)}",
            isSwiggyCandidateAllowed(sugarFreeExcluded, milk))
        assertFalse(isSwiggyCandidateAllowed(sugarFreeExcluded, originalDietOffer("Milk Sugar Free")))
    }

    @Test
    fun scopedEditionContrastKeepsOriginalSellerStatementsSeparateFromIngredientAbsence() {
        val title = "Peanut Butter No Added Sugar"
        val statement = "Contains naturally occurring sugars"
        val complete = originalDietOffer(title, statement)
        val silent = originalDietOffer(title)
        val detached = complete.copy(skuId = "different-synthetic-sku")
        val noAddition = IngredientPredicate(IngredientPredicateOperator.NO_ADDITION, "sugar")
        val noSugar = IngredientPredicate(IngredientPredicateOperator.ABSENT, "sugar")
        fun ownsStatement(c: RecommendationCandidate) =
            statement in c.catalogueIngredients?.fieldsFor(c.spinId, c.skuId).orEmpty()

        assertTrue("ORIGINAL_NO_ADDITION", complete.provesSellerExclusions(listOf(noAddition)))
        assertTrue("NO_ADDITION_WITHOUT_SECOND_STATEMENT", silent.provesSellerExclusions(listOf(noAddition)))
        assertFalse("NO_ADDITION_IS_NOT_ABSENCE", complete.provesSellerExclusions(listOf(noSugar)))
        assertFalse("DETACHED_NO_ADDITION", detached.provesSellerExclusions(listOf(noAddition)))
        assertTrue("AFFIRMATIVE_STATEMENT_ON_THIS_SKU", ownsStatement(complete))
        assertFalse("SILENT_SKU", ownsStatement(silent))
        assertFalse("DISPLAY_ONLY_STATEMENT", ownsStatement(silent.copy(subtitle = statement)))
        assertFalse("DETACHED_STATEMENT", ownsStatement(detached))
        assertNull("EXCLUDED_EDITION_IS_NOT_AN_ABSENT_INGREDIENT", literalSellerExclusion("sugar free"))
        val item = preparedFixtureItem("no_added_sugar_not_sugar_free")
        assertFalse("NO_STATEMENT_NO_EDITION_PROOF", isSwiggyCandidateAllowed(item, silent))
        assertFalse("DISPLAY_ONLY_NO_EDITION_PROOF", isSwiggyCandidateAllowed(item, silent.copy(subtitle = statement)))
        assertFalse("DETACHED_NO_EDITION_PROOF", isSwiggyCandidateAllowed(item, detached))
        assertFalse("CONFLICTING_EDITION", isSwiggyCandidateAllowed(item, originalDietOffer("$title Sugar Free", statement)))
    }

    @Test
    fun standardDetachedEditionRestrictionCannotBeSkippedIntoAPlainOrExcludedSaleUnit() {
        // Give the ordinary quantity review a real, SKU-owned retail size independent of the diet claim.
        val neutral = formSeller("plain-edition", "Milk", "200 ml")
        val excluded = formSeller("excluded-edition", "Milk Sugar Free", "200 ml")
        // The same neutral seller record is usable when the shopper asked only for milk.
        assertEquals("ORDINARY_UNRESTRICTED_CONTROL", listOf(1), possibleRequests("1 milk", neutral).first)
        val source = fixtureString(fixtureCase("excluded_sugar_free")["instruction"])
        val none = emptyList<Int>() to emptyList<Int>()
        assertEquals("DETACHED_RESTRICTION_WHOLE_AND_SINGLE_ROW_UNITS", listOf(none,none),
            listOf(possibleRequests(source, neutral), possibleRequests(source, excluded)))
    }

    private fun possibleRequests(source: String, offer: RecommendationCandidate): Pair<List<Int>, List<Int>> {
        val rows = prepareSwiggyMcpItems(source) { null }
        if (rows.isEmpty() || swiggyMcpItemValidationMessage(source, rows) != null)
            return emptyList<Int>() to emptyList()
        val shelf = SwiggyMcpClient.Recommendations(listOf(offer))
        val checked = rows.map { assessSwiggyIntentQuantity(it, shelf) }
        fun units(picks: Map<Int, RecommendationCandidate>, skip: Set<Int>) =
            SwiggyCartReviewRequest.build(checked, picks, skip)?.requestedItems.orEmpty().map { it.quantity }
        val whole = units(checked.indices.associateWith { offer }, emptySet())
        val partial = checked.indices.flatMap { keep ->
            units(mapOf(keep to offer), checked.indices.filter { it != keep }.toSet())
        }
        return whole to partial
    }

    @Test
    fun legacyAlreadyParsedRowsCannotSkipTheOnlyRecordOfAnEditionRestriction() {
        val milk = formSeller("plain-edition", "Milk", "200 ml")
        assertEquals("LEGACY_UNRESTRICTED_CONTROL", listOf(1),
            SwiggyCartReviewRequest.build(InstructionParser.parse("milk"), mapOf(0 to milk), emptySet())
                ?.requestedItems?.map { it.quantity })
        val rows = InstructionParser.parse("milk; milk should not be sugar free")
        assertEquals(2, rows.size)
        // No validation/preparation/assessment call here: check the irreversible consumer boundary on the original list.
        assertNull("LEGACY_SKIPPED_DETACHED_RESTRICTION",
            SwiggyCartReviewRequest.build(rows, mapOf(0 to milk), setOf(1)))
        val bol = "milk; milk sugar-free nahi hona chahiye."
        assertEquals(bol, standardGroceryRequestBody(bol))
        val preserved = InstructionParser.parse(bol)
        assertEquals(2, preserved.size)
        assertNull("LEGACY_SKIPPED_HINGLISH_RESTRICTION",
            SwiggyCartReviewRequest.build(preserved, mapOf(0 to milk), setOf(1)))
        assertEquals("milk", standardGroceryRequestBody("milk chahiye."))
    }

    @Test
    fun detachedHinglishAndPunctuatedPropertiesNeverYieldAnUnqualifiedPartialReview() {
        val milk = formSeller("milk-200", "Milk", "200 ml")
        val curd = formSeller("curd-200", "Curd", "200 g")
        val yogurt = formSeller("yogurt-200", "Yogurt", "200 g")
        val cases = listOf(
            Triple("HINGLISH_POSITIVE", "2 curd; curd plain hona chahiye.", curd),
            Triple("COMMA", "2 milk, milk must be low fat.", milk),
            Triple("NUMERIC_SELECTOR", "2 milk; both 200 ml bottles must be low fat.", milk),
            Triple("HINGLISH_NEGATED_EDITION", "2 milk; milk sugar-free nahi hona chahiye.", milk),
            Triple("HINGLISH_NEGATED_INGREDIENT", "1 yogurt; yogurt mein sugar nahi honi chahiye.", yogurt),
        )
        val unsafe = cases.mapNotNull { (name, source, offer) ->
            val (whole, partial) = possibleRequests(source, offer)
            if (whole.isEmpty() && partial.isEmpty()) null else name to (whole to partial)
        }
        assertEquals("UNSUPPORTED_WHOLE_OR_SKIPPED_UNITS", emptyList<Any>(), unsafe)
    }

    @Test
    fun intrinsicPropertiesKeepBothOriginalProductRowsAndQuantities() {
        val a = "200 ml low fat milk"
        val b = "3 plain yogurt"
        val source = "$a; $b"
        val rows = prepareSwiggyMcpItems(source) { null }
        assertNull("ORDINARY_INTRINSIC_PROPERTIES_VALID", swiggyMcpItemValidationMessage(source, rows))
        assertEquals("ORIGINAL_ROW_TEXT", listOf(a,b), rows.map { it.rawText })
        assertEquals("ORIGINAL_QUANTITIES", listOf(Quantity.Volume(200), Quantity.Count(3)), rows.map { it.quantity })
        assertEquals("NO_DETACHED_PROPERTY_AS_ITEM", listOf("low fat milk","plain yogurt"), rows.map { it.query })
    }

    private val detachedWording = listOf("milk; milk shouldn’t be sugar free", "milk; milk must also be low fat",
        "milk; milk needs to be low fat", "milk; milk sugar free nahi honi chaiye")

    @Test fun detachedDirectiveVariantsNeedClarificationBeforeStandardDiscovery() {
        assertEquals("DETACHED_SOURCE_SURVIVED_INTAKE", emptyList<String>(),
            detachedWording.filter { source -> prepareSwiggyMcpItems(source) { null }.isNotEmpty() })
    }

    @Test fun alreadyParsedDirectiveVariantsCannotAuthorizeMilkWhenTheTailIsSkipped() {
        val milk = formSeller("ordinary-milk","Milk","200 ml")
        fun keepFirst(source: String): List<Pair<String?,Int>> {
            val rows = InstructionParser.parse(source)
            assertEquals("LEGACY_TWO_ROWS: $source",2,rows.size)
            return SwiggyCartReviewRequest.build(rows,mapOf(0 to milk),setOf(1))
                ?.requestedItems.orEmpty().map { it.skuId to it.quantity }
        }
        assertEquals("UNRELATED_ROW_CAN_BE_SKIPPED",listOf(milk.skuId to 1),keepFirst("milk; bread"))
        assertEquals("UNOWNED_ROW_WAS_SKIPPED",emptyList<String>(),detachedWording.filter { keepFirst(it).isNotEmpty() })
    }

    @Test fun attachedStandardIngredientsBelongToTheirOriginalRowAndUseThatSellersClaim() {
        for ((owner,source) in listOf(0 to "rice without added salt; tea", 1 to "rice; tea without sugar")) {
            val rows = prepareSwiggyMcpItems(source) { null }
            assertEquals(source,source.split("; "),rows.map { it.rawText })
            assertEquals(source,listOf("rice","tea"),rows.map { it.query })
            val avoid = if (owner==0) "added salt" else "sugar"
            val predicate = if (owner==0) IngredientPredicate(IngredientPredicateOperator.NO_ADDITION,"salt")
                            else IngredientPredicate(IngredientPredicateOperator.ABSENT,"sugar")
            assertEquals(source,listOf(avoid),rows[owner].avoidPhrases)
            assertEquals(source,listOf(predicate),standardRetrievalPredicates(rows[owner]))
            assertTrue(source,rows[1-owner].avoidPhrases.isEmpty() && standardRetrievalPredicates(rows[1-owner]).isEmpty())
            val offers = listOf(formSeller("rice","Rice","100 g"),formSeller("tea","Tea","100 g"))
            val claimed = formSeller("claimed",if (owner==0) "Rice No Added Salt" else "Sugar-Free Tea","100 g")
            val checked = rows.map { assessSwiggyIntentQuantity(it,SwiggyMcpClient.Recommendations(offers+claimed)) }
            assertTrue(source,claimed.provesSellerExclusions(listOf(predicate)))
            val picks = mapOf(owner to claimed,(1-owner) to offers[1-owner])
            val accepted = SwiggyCartReviewRequest.build(checked,picks,emptySet())
            assertEquals(source,checked.indices.map { picks.getValue(it).skuId to 1 },
                accepted?.requestedItems?.map { it.skuId to it.quantity })
            assertNull("SILENT_VARIATION: $source",SwiggyCartReviewRequest.build(checked,picks + (owner to offers[owner]),emptySet()))
            assertNull("CLAIM_OF_OTHER_SKU: $source",SwiggyCartReviewRequest.build(checked,
                picks + (owner to claimed.copy(skuId=offers[owner].skuId)),emptySet()))
        }
    }

    @Test
    fun lowFatRequirementRejectsFullCreamCandidate() {
        val item = preparedFixtureItem("required_low_fat")

        assertTrue(item.query.contains("low fat"))
        assertEquals(emptyList<String>(), item.avoidPhrases)
        assertEquals(item.query, item.strictMatchPhrase)
        assertTrue(allowed(item, "Low Fat Milk"))
        assertFalse(allowed(item, "Full Cream Milk"))
        assertFalse(allowed(item, "Milk"))
    }

    @Test
    fun plainRequirementRejectsFlavouredCandidate() {
        val item = preparedFixtureItem("required_plain")

        assertTrue(item.query.contains("plain"))
        assertEquals(item.query, item.strictMatchPhrase)
        assertTrue(allowed(item, "Plain Milk"))
        assertFalse(allowed(item, "Strawberry Milk"))
    }

    private fun preparedFixtureItem(caseId: String) = fixtureCase(caseId).let { case ->
        val instruction = fixtureString(case["instruction"])
        val response = GroceryIntentReviewV2Response.parse(propertyFixtureJson(case["response"]), instruction)
        val prepared = response.draft.prepareForReview(allowPropertyObligations = true)
        assertTrue("$caseId property context should be fully covered: ${prepared.unresolvedText}",
            prepared.unresolvedText.isEmpty())
        assertEquals(1, prepared.items.size)
        prepared.items.single()
    }

    private fun allowed(item: com.example.beta.automation.ParsedItem, label: String): Boolean =
        isSwiggyCandidateAllowed(item, RecommendationCandidate(
            spinId = "synthetic-${label.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')}",
            label = label,
        ))

    private fun fixtureCase(caseId: String): Map<String, JsonValue> {
        val relativePath = "scripts/fixtures/intent_property_wire_oct13.json"
        val fixtureFile = listOf(java.io.File("../$relativePath"), java.io.File(relativePath))
            .firstOrNull(java.io.File::isFile) ?: error("Cannot find property wire fixture")
        val root = fixtureObject(JsonParser(fixtureFile.readText(Charsets.UTF_8)).parseStrict())
        return fixtureArray(root["cases"]).map(::fixtureObject)
            .single { fixtureString(it["id"]) == caseId }
    }

    private fun fixtureObject(value: JsonValue?): Map<String, JsonValue> =
        (value as? JsonValue.Obj)?.members ?: error("Expected fixture object")

    private fun fixtureArray(value: JsonValue?): List<JsonValue> =
        (value as? JsonValue.Arr)?.items ?: error("Expected fixture array")

    private fun fixtureString(value: JsonValue?): String =
        (value as? JsonValue.Str)?.value ?: error("Expected fixture string")

}
