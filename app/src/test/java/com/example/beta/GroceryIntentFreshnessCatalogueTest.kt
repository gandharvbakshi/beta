package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import java.math.BigDecimal
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Freshness is owned by original source, not supplied by a catalogue brand token. */
class GroceryIntentFreshnessCatalogueTest {
    @Test fun sharedFixtureMatchesRejectOnlyFormHelperNotFullCatalogueAcceptance() {
        val relativePath = "scripts/fixtures/swiggy_form_gate_cases.json"
        val fixture = listOf(File("../$relativePath"), File(relativePath))
            .firstOrNull(File::isFile)
            ?: error("Cannot find shared form-gate fixture at $relativePath")
        val text = fixture.readText(Charsets.UTF_8).replace("\r\n", "\n")
        val sha256 = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertEquals("8969c7811e22f9216e9aa7e1ef78bced339f1809854799c02786ce230b31ccd6", sha256)
        val document = objectAt(JsonParser(text).parseStrict())
        assertEquals("swiggy-form-contradiction-v1", stringAt(document["schema"]))
        val cases = arrayAt(document["cases"])
        assertEquals(31, cases.size)
        cases.forEach { value ->
            val case = objectAt(value)
            val expected = (case["allowed"] as? JsonValue.Bool)?.value ?: error("Expected boolean allowed")
            assertEquals(stringAt(case["id"]), expected, swiggyProductFormsAllowed(
                arrayAt(case["requests"]).map(::stringAt),
                arrayAt(case["exclusions"]).map(::stringAt),
                arrayAt(case["fields"]).map(::stringAt),
            ))
        }
    }

    @Test fun matchingFreshPhysicalPackRetainsSourceAndResolvesToOneCartUnit() {
        val item = preparedFreshSpinach()
        assertEquals("fresh spinach", item.query)
        // A display title and a number on it are not independent edition/pack evidence.
        for (label in listOf("Fresh Spinach 250 g", "Spinach 250 g"))
            assertFalse(label, isSwiggyCandidateAllowed(item, candidate(label, "display")))
        for (candidate in listOf(formSeller("fresh-title","Fresh Spinach","250 g","Farm"),
                formSeller("fresh-branded","Farm Fresh Spinach","250 g","Farm"))) {
            assertFalse("Unnegotiated fields cannot establish the produce kind",isSwiggyCandidateAllowed(item,
                candidate.copy(merchandiseEvidenceRequested=false)))
            assertTrue(candidate.label, isSwiggyCandidateAllowed(item, candidate))
            val assessed = assessSwiggyIntentQuantity(item, Recommendations(candidates = listOf(candidate)))
            assertEquals(1, swiggyRequestedCartQuantity(assessed, candidate))
            assertEquals(Quantity.Weight(250), assessed.quantity)
            assertEquals(source, assessed.intentQuantityProvenance?.primaryText)
            assertEquals(listOf("dried"), assessed.avoidPhrases)
        }
    }

    @Test fun renderOneLocalPropertyOnlyWhenItAlreadyNamesTheSameCommodity() {
        fun projection(name: String, original: String, vararg required: String) =
            GroceryIntentItem(name, BigDecimal("250"), "g", null, "unspecified", required.toList(),
                listOf("dried"), original, false).toParsedItem(emptySet(), legacySourceProofs=false)
        val local = projection("fresh spinach","250 g fresh spinach, not the dried one","fresh","organic")
        assertEquals("fresh spinach organic",local.query)
        assertEquals(local.query,local.strictMatchPhrase)
        assertEquals("250 g fresh spinach, not the dried one",local.rawText)
        assertEquals(listOf("dried"),local.avoidPhrases)
        // A different requirement, including one inherited from a group, doesn't occur in the name.
        assertEquals("spinach fresh",projection("spinach","250 g spinach","fresh").query)
        assertEquals("fresh spinach frozen",projection("fresh spinach","250 g fresh spinach","fresh","frozen").query)
        // A maker, negative sentence or unquoted model rewrite is not an affirmative local property.
        assertEquals("Fresh Farms Spinach fresh",
            projection("Fresh Farms Spinach","250 g Fresh Farms Spinach","fresh").query)
        assertEquals("fresh spinach fresh",projection("fresh spinach","not fresh spinach","fresh").query)
        assertEquals("fresh spinach fresh",projection("fresh spinach","250 g spinach","fresh").query)
    }

    @Test fun contradictoryPreparationFormsCannotSatisfySourceOwnedFreshness() {
        val item = preparedFreshSpinach()
        val incorrectlyAllowed = listOf(
            "Dried Spinach 250 g",
            "Dry Spinach 250 g",
            "Dehydrated Spinach 250 g",
            "Frozen Spinach 250 g",
        ).filterIndexed { index, label ->
            isSwiggyCandidateAllowed(item, candidate(label, "contradiction-$index"))
        }
        assertEquals(emptyList<String>(), incorrectlyAllowed)
    }

    @Test fun freshBrandLikeTokenCannotOverrideAnExplicitFrozenTitle() {
        val item = preparedFreshSpinach()
        listOf(
            "Fresh Frozen Spinach 250 g", "Fresh Dried Spinach 250 g",
            "Fresho Frozen Spinach 250 g", "Fresho Dried Spinach 250 g",
        ).forEachIndexed { index, label ->
            assertFalse(label, isSwiggyCandidateAllowed(item, candidate(label, "brand-form-$index")))
        }
    }

    @Test fun explicitDriedExclusionAlsoRejectsDryAndDehydratedWithoutFreshRequest() {
        val item = legacyItem("spinach", avoid = listOf("dried"))
        for (title in listOf("Spinach 250 g","Frozen Spinach 250 g")) {
            // The contradiction filter does not invent a frozen ban. Its silence is not an absence claim.
            assertTrue(swiggyProductFormsAllowed(listOf(item.query),item.avoidPhrases,listOf(title)))
            assertFalse(isSwiggyCandidateAllowed(item, candidate(title,"no-edition-or-absence-proof")))
        }
        listOf("Dried", "Dry", "Dehydrated").forEach { form ->
            assertFalse(form, isSwiggyCandidateAllowed(item, candidate("$form Spinach 250 g", form)))
        }
    }

    @Test fun independentlyMeasuredSizeSurvivesOnlyTheCompleteFormDenial() {
        for (noun in listOf("milk", "juice")) {
            val item = ParsedItem("500 ml $noun, not frozen", noun, avoidPhrases = listOf("frozen"),
                quantity = Quantity.Volume(500))
            val good = formSeller("measured-$noun", noun, "500 ml", detail = "Never frozen")
            val exact = resolveSwiggyCartQuantity(item, good)
            assertEquals("$noun: measured=${swiggyMeasuredPackQuantity(item,good)}",
                SwiggyCartQuantityResolution.Exact(1), exact)
            for (damaged in listOf(good.copy(catalogueIngredients = null),
                    formSeller("wrong", noun, "500 ml", detail = "Not 500 ml"),
                    formSeller("large", noun, "1 l", detail = "Never frozen"),
                    formSeller("clause", noun, "500 ml", detail = "Never frozen, not 500 ml"))) {
                assertTrue(resolveSwiggyCartQuantity(item, damaged) is SwiggyCartQuantityResolution.Held)
            }
        }
    }

    @Test fun aSellerStatementMustNotBeReadAsItsOwnOpposite() {
        val failures = mutableListOf<String>()
        for ((noun, excluded, statement) in listOf(
            Triple("peas", "dried", "Not dried"),
            Triple("juice", "frozen", "Never frozen"),
            Triple("spinach", "frozen", "Not frozen"),
        )) {
            val item = legacyItem(noun, avoid = listOf(excluded))
            val same = formSeller("claim-$noun", noun, "250 g", detail = statement)
            val bare = formSeller("claim-$noun", noun, "250 g")
            val conflict = formSeller("claim-$noun", "$excluded $noun", "250 g", detail = statement)
            val other = formSeller("other-$noun", noun, "250 g", detail = statement)
            for (unsafe in listOf(bare, conflict, same.copy(catalogueIngredients = null),
                    same.copy(catalogueIngredients = other.catalogueIngredients),
                    same.copy(merchandiseEvidenceRequested = false), same.copy(catalogueBrandUncertain = true),
                    same.copy(subtitle = "$statement if chilled"),
                    formSeller("clause", noun, "250 g", detail = "$statement for long"),
                    same.copy(catalogueIngredients = sellerTitleFixture(same.spinId, requireNotNull(same.skuId),
                        noun, "250 g", extraTitle = "$excluded $noun", detail = statement)))) {
                assertFalse("Unsupported $noun", isSwiggyCandidateAllowed(item, unsafe))
            }
            val identified = if (noun == "peas") {
                // As with an unrestricted offer, a pulse needs independent fresh vegetable evidence.
                assertEquals(SwiggyContentHold.UNVERIFIED_PRODUCE_KIND, swiggyCatalogueContentHold(item, same))
                formSeller("green", "Fresh Green Peas", "250 g", detail = statement)
            } else same
            if (!isSwiggyCandidateAllowed(item, identified))
                failures += "$noun: ${swiggyCatalogueContentHold(item, identified)}"
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test fun compoundExclusionDoesNotBecomeAnAllDriedProductBan() {
        val item = legacyItem("spinach", avoid = listOf("dried fruit"))
        listOf("Dried Spinach 250 g", "Dry Spinach 250 g", "Dehydrated Spinach 250 g").forEachIndexed { index, label ->
            assertTrue(swiggyProductFormsAllowed(listOf(item.query),item.avoidPhrases,listOf(label)))
            assertFalse(label, isSwiggyCandidateAllowed(item, candidate(label, "compound-$index")))
        }
        // Keep the original end-to-end acceptance visible: form compatibility alone does not
        // prove that the seller receipt can discharge both the crop and the compound exclusion.
        assertTrue(isSwiggyCandidateAllowed(item,formSeller("no-fruit","Dried Spinach","250 g",detail="No dried fruit")))
        assertFalse(isSwiggyCandidateAllowed(item, candidate("Spinach with Dried Fruit 250 g", "literal-compound")))
    }

    @Test fun editionPunctuationCannotTurnARestrictionIntoASkippableProductOrInventAnotherUnit() {
        val offer = formSeller("current","Mint","Fresh")
        for (source in listOf("fresh mint not dried","fresh mint, not dried","fresh mint not the dried one",
                "fresh mint, not the dried one")) {
            val rows = prepareSwiggyMcpItems(source) { null }
            assertEquals(source,1,rows.size)
            assertEquals(source,null,swiggyMcpItemValidationMessage(source,rows))
            assertEquals(source,Quantity.Default,rows.single().quantity)
            val checked = assessSwiggyIntentQuantity(rows.single(), Recommendations(listOf(offer)))
            val requested = SwiggyCartReviewRequest.build(listOf(checked),mapOf(0 to offer),emptySet())
            assertEquals(source,listOf("current" to 1),requested?.requestedItems?.map { it.skuId to it.quantity })
            assertFalse(source,isSwiggyCandidateAllowed(checked,formSeller("neutral","Mint","100 g")))
        }
        for (source in listOf("2 fresh mint not the dried one","2 fresh mint, not the dried one")) {
            val row = prepareSwiggyMcpItems(source) { null }.single()
            assertEquals(source,null,swiggyMcpItemValidationMessage(source,listOf(row)))
            assertEquals(Quantity.Count(2),row.quantity)
            val checked = assessSwiggyIntentQuantity(row, Recommendations(listOf(offer)))
            assertEquals(source,SwiggyCartQuantityResolution.Held("retail_offer_not_proven"),
                resolveSwiggyCartQuantity(checked,offer))
            val sized = formSeller("sized","Farm Fresh Mint","100 g","Farm")
            val sizedRow = assessSwiggyIntentQuantity(row, Recommendations(listOf(sized)))
            val review = SwiggyCartReviewRequest.build(listOf(sizedRow),mapOf(0 to sized),emptySet())
            assertEquals(source,listOf("sized" to 2),review?.requestedItems?.map { it.skuId to it.quantity })
            assertEquals(source,1,review?.quantityProposals?.size)
        }
        for (source in listOf("fresh mint not dried, not previously frozen","fresh mint not dried and never frozen",
            "tea and mint, not dried","fresh mint not dried, without sugar", "fresh mint, not frozen corn",
            "fresh mint, not frozen if possible")) {
            val rows = prepareSwiggyMcpItems(source) { null }
            assertTrue(source,rows.isEmpty() || swiggyMcpItemValidationMessage(source,rows) != null)
            for (i in rows.indices) assertEquals(source,null,SwiggyCartReviewRequest.build(
                rows.map { assessSwiggyIntentQuantity(it, Recommendations(listOf(offer))) },mapOf(i to offer),
                rows.indices.filter { it != i }.toSet()))
        }
    }

    @Test fun queryAndStrictPhraseEachIndependentlyEnforceFreshness() {
        listOf(
            legacyItem("fresh spinach", strict = "spinach"),
            legacyItem("spinach", strict = "fresh spinach"),
        ).forEach { item ->
            assertFalse(isSwiggyCandidateAllowed(item, candidate("Spinach 250 g", "independent-plain")))
            assertTrue(isSwiggyCandidateAllowed(item, formSeller("independent-fresh", "Fresh Spinach", "250 g")))
            listOf("Frozen", "Dried", "Dry", "Dehydrated").forEach { form ->
                assertFalse("query=${item.query}, strict=${item.strictMatchPhrase}, form=$form",
                    isSwiggyCandidateAllowed(item, candidate("$form Spinach 250 g", "independent-$form")))
            }
        }
    }

    @Test fun contradictoryVariantOrSubtitleCannotHideBehindFreshTitle() {
        val item = preparedFreshSpinach()
        for (form in listOf("Frozen", "Dried", "Dry", "Dehydrated")) {
            val label = candidate("Fresh Spinach 250 g", "metadata-$form")
            assertFalse("variant=$form", isSwiggyCandidateAllowed(item, label.copy(variant = form)))
            assertFalse("subtitle=$form", isSwiggyCandidateAllowed(item, label.copy(subtitle = form)))
        }
    }

    @Test fun rawVariantCannotDisappearInsideAnUnrelatedBrandSubstring() {
        val item = preparedFreshSpinach()
        val product = candidate("Dryad Fresh Spinach 250 g", "substring-variant").copy(variant = "Dry")
        assertFalse(isSwiggyCandidateAllowed(item, product))
    }

    @Test fun explicitlyRequestedFrozenFormIsNotRejectedAsAnImplicitFreshRequest() {
        for (request in listOf("frozen spinach", "fresh frozen spinach")) {
            val item = legacyItem(request, strict = request)
            assertTrue(request, isSwiggyCandidateAllowed(item, candidate("Fresh Frozen Spinach 250 g", "requested-frozen")))
            assertTrue(request, isSwiggyCandidateAllowed(item, candidate("Frozen Spinach 250 g", "literal-frozen")))
        }
    }

    @Test fun formCompatibilityDoesNotRelaxExactPhysicalPackQuantity() {
        val item = preparedFreshSpinach()
        val oversized = candidate("Fresh Spinach 500 g", "oversized")
        assertEquals(null, swiggyMeasuredPackQuantity(item, oversized))
        val assessed = assessSwiggyIntentQuantity(item, Recommendations(candidates = listOf(oversized)))
        assertThrows(IllegalArgumentException::class.java) { swiggyRequestedCartQuantity(assessed, oversized) }
    }

    @Test fun sourceBoundFreshMangoRejectsPickleAndPickledCatalogueProducts() {
        val instruction = "250 g fresh mango"
        val compiledItem = GroceryIntentReviewV2Item(
            name = "fresh mango", quantity = BigDecimal("250"), quantityUnit = "g", quantityText = "250",
            packValue = null, packUnit = "unspecified", packText = null, packaging = null,
            required = listOf("fresh"), excluded = emptyList(), sourceText = instruction,
            supportingText = emptyList(), needsClarification = false,
        )
        val row = GroceryIntentReviewV2ReadyRow(
            rowIndex = 0, item = compiledItem,
            evidence = GroceryIntentReviewV2Evidence(
                primary = GroceryIntentReviewV2Quote(instruction, 0, instruction.length), supporting = emptyList(),
            ),
            quantityOrigin = "stated", amountRoleStatus = "matched",
        )
        val prepared = GroceryIntentReviewV2(
            contractVersion = "grocery-intent-v2", requiresReview = true, instruction = instruction,
            sourceItemCount = 1, readyRows = listOf(row), blockedRows = emptyList(), groups = emptyList(),
        ).prepareForReview()
        assertEquals(1, prepared.items.size)
        assertTrue(prepared.unresolvedText.isEmpty() && prepared.excludedText.isEmpty())
        val item = prepared.items.single()
        assertEquals(Quantity.Weight(250), item.quantity)
        assertEquals(instruction, item.intentQuantityProvenance?.primaryText)
        assertEquals("fresh mango",item.query)
        assertFalse(isSwiggyCandidateAllowed(item, candidate("Mango 250 g", "unbound-mango")))
        val plain = formSeller("fresh-mango", "Fresh Mango", "250 g")
        assertTrue(isSwiggyCandidateAllowed(item, plain))
        val assessed = assessSwiggyIntentQuantity(item, Recommendations(candidates = listOf(plain)))
        assertEquals(1, swiggyRequestedCartQuantity(assessed, plain))
        for (label in listOf("Mango Pickle 250 g", "Pickled Mango 250 g")) {
            assertFalse(label, isSwiggyCandidateAllowed(item, candidate(label, "prepared-mango")))
        }
    }

    @Test fun helperFieldsOnlyPlainLabelAndSeparateFrozenFieldRemainContradictory() {
        // Helper-level fields only: this does not invent an Android candidate "name" API field.
        val requests = listOf("fresh mango")
        assertTrue(swiggyProductFormsAllowed(requests, emptyList(), listOf("Mango 250 g")))
        assertFalse(swiggyProductFormsAllowed(requests, emptyList(), listOf("Mango 250 g", "Frozen")))
    }

    private fun legacyItem(query: String, strict: String? = null, avoid: List<String> = emptyList()) = ParsedItem(
        rawText = "250 g $query", query = query, strictMatchPhrase = strict, avoidPhrases = avoid, quantity = Quantity.Weight(250),
    )

    private fun preparedFreshSpinach(): ParsedItem {
        val compiledItem = GroceryIntentReviewV2Item(
            name = "fresh spinach", quantity = BigDecimal("250"), quantityUnit = "g", quantityText = "250",
            packValue = null, packUnit = "unspecified", packText = null, packaging = null,
            required = listOf("fresh"), excluded = listOf("dried"), sourceText = source,
            supportingText = emptyList(), needsClarification = false,
        )
        val row = GroceryIntentReviewV2ReadyRow(
            rowIndex = 0, item = compiledItem,
            evidence = GroceryIntentReviewV2Evidence(
                primary = GroceryIntentReviewV2Quote(source, 0, source.length), supporting = emptyList(),
            ),
            quantityOrigin = "stated", amountRoleStatus = "matched",
        )
        val prepared = GroceryIntentReviewV2(
            contractVersion = "grocery-intent-v2", requiresReview = true, instruction = source,
            sourceItemCount = 1, readyRows = listOf(row), blockedRows = emptyList(), groups = emptyList(),
        ).prepareForReview()
        assertEquals(1, prepared.items.size)
        assertTrue(prepared.unresolvedText.isEmpty() && prepared.excludedText.isEmpty())
        return prepared.items.single().also {
            assertEquals(Quantity.Weight(250), it.quantity)
            assertTrue(it.query.contains("fresh", ignoreCase = true))
            assertEquals(listOf("dried"), it.avoidPhrases)
            assertEquals(source, it.intentQuantityProvenance?.primaryText)
        }
    }

    private fun candidate(label: String, id: String) = RecommendationCandidate(
        spinId = "synthetic-$id", skuId = "synthetic-sku-$id", label = label,
    )

    private fun objectAt(value: JsonValue?): Map<String, JsonValue> =
        (value as? JsonValue.Obj)?.members ?: error("Expected JSON object")

    private fun arrayAt(value: JsonValue?): List<JsonValue> =
        (value as? JsonValue.Arr)?.items ?: error("Expected JSON array")

    private fun stringAt(value: JsonValue?): String =
        (value as? JsonValue.Str)?.value ?: error("Expected JSON string")

    private val source = "250 g fresh spinach, not the dried one"
}
