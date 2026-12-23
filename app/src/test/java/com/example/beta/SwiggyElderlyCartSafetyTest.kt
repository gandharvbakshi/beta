package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.SwiggyMcpClient.RequestedItem
import com.example.beta.automation.IntentCartQuantityMode
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Preference
import com.example.beta.automation.Quantity
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SwiggyElderlyCartSafetyTest {
    @Test
    fun weightAndPiecesWithoutIndependentTotalCannotAuthorizeTheBasket() {
        val parsed = prepareSwiggyMcpItems("500 g bhindi\n1 kg potatoes") { null }
        assertEquals("Baseline parsed item count", 2, parsed.size)

        fun offer(id: String, title: String, variant: String) =
            formSeller(id, title, variant)

        fun checkOffer(
            index: Int,
            offer: SwiggyMcpClient.RecommendationCandidate,
            admissible: Boolean,
            exact: Boolean?
        ) = SwiggyMcpClient.Recommendations(listOf(offer), suggested = offer).let { rec ->
            val checked = assessSwiggyIntentQuantity(parsed[index], rec)
            val usable = offer in swiggyUsableCandidates(checked, rec)
            val hold = swiggyCatalogueContentHold(checked, offer)
            val quantity = resolveSwiggyCartQuantity(checked, offer)
            val context = "Item ${index + 1}: ${offer.label}"
            assertEquals("$context admissibility (content hold=$hold; quantity=$quantity)", admissible, usable)
            when (exact) {
                true -> assertEquals(
                    "$context quantity", SwiggyCartQuantityResolution.Exact(1), quantity
                )
                false -> assertFalse(
                    "$context must not resolve exactly: $quantity",
                    quantity is SwiggyCartQuantityResolution.Exact
                )
                null -> Unit
            }
            checked
        }

        val okra = offer("s1", "Fresh Bhindi", "500 g 6 pieces")
        val potatoes = offer("s2", "Fresh Potatoes", "1 kg")
        checkOffer(0, offer("s6", "Fresh Bhindi", "500 g 25–35 pcs"), false, false)
        checkOffer(0, RecommendationCandidate("unbound", "Fresh Bhindi · 500 g", "500 g"), false, false)
        val checked = listOf(checkOffer(0, okra, false, false), checkOffer(1, potatoes, true, true))
        assertNull(SwiggyCartReviewRequest.build(checked, mapOf(0 to okra, 1 to potatoes), emptySet()))

        checkOffer(0, offer("s3", "Fresh Bhindi", "500 g"), true, true)
        checkOffer(0, offer("s4", "Fresh Bhindi", "30 pieces"), false, false)
        checkOffer(0, offer("s5", "Bhindi Chips", "500 g"), false, null)
        for (variant in listOf("30 x 500 g", "500 g x 30 pcs", "500 g each, 30 pcs",
                "500 g 30 tablets", "500 g 30.5 pcs", "500 g 30 pcs 200 g", "approx 500 g 30 pcs")) {
            checkOffer(0, offer("ambiguous", "Fresh Bhindi", variant), false, false)
        }
        checkOffer(0, okra.copy(skuId = "stale"), false, false)
        checkOffer(0, offer("contradiction", "Fresh Bhindi 1 kg", "500 g 30 pcs"), false, false)
    }

    @Test fun nutrition_claim_never_supplies_cart_weight_or_volume() {
        val weight = ParsedItem(rawText = "100g protein bar", query = "protein bar", quantity = Quantity.Weight(100))
        assertEquals(2, swiggyMeasuredPackQuantity(weight, candidate("Protein Bar 50g · 20g protein per serving")))
        assertEquals(2, swiggyMeasuredPackQuantity(weight, candidate("Protein Bar 50g · 20g protein per 100g")))
        assertNull(swiggyMeasuredPackQuantity(weight, candidate("Protein Bar 20g protein per serving")))
        assertNull(swiggyMeasuredPackQuantity(weight, candidate("Protein Bar 20g protein per 100g")))
        assertNull(swiggyMeasuredPackQuantity(weight, candidate("Protein Bar 20g protein per serving of 50g")))
        assertNull(swiggyMeasuredPackQuantity(weight, candidate("Protein Bar 20g protein per serving (about 50g)")))
        assertNull(swiggyMeasuredPackQuantity(weight,
            candidate("Protein Bar 20g").copy(variant = "protein", subtitle = "per serving")))
        assertNull(swiggyMeasuredPackQuantity(weight,
            candidate("Protein Bar 50g · 20g protein per serving").copy(subtitle = "15g protein per serving")))
        assertNull(swiggyMeasuredPackQuantity(weight, candidate("20g sugar Chocolate")))
        assertNull(swiggyMeasuredPackQuantity(weight, candidate("Protein Bar low fat 20g per bar")))
        assertNull(swiggyMeasuredPackQuantity(weight, candidate("Protein Bar 20g protein")))
        assertNull(swiggyMeasuredPackQuantity(weight, candidate("Protein Bar 30g · 20g protein per serving")))
        assertNull(swiggyMeasuredPackQuantity(weight, candidate("Protein Bar 2x50g · 20g protein per serving")))
        assertEquals(2, swiggyMeasuredPackQuantity(weight,
            candidate("Protein Bar 20g protein per serving").copy(variant = "50g")))
        val volume = ParsedItem(rawText = "1l protein drink", query = "protein drink", quantity = Quantity.Volume(1000))
        assertEquals(2, swiggyMeasuredPackQuantity(volume,
            candidate("Protein Drink 500ml · 10g protein per 100ml")))
        assertNull(swiggyMeasuredPackQuantity(volume, candidate("Protein Drink 10g protein per 100ml")))
        assertNull(swiggyMeasuredPackQuantity(volume, candidate("Milk 500").copy(variant = "ml")))
    }

    @Test
    fun invalid_counts_are_rejected_before_any_provider_request() {
        listOf("twenty one milk and bread", "Twenty-one milk, bread", "hundred eggs", "zero milk", "0 milk", "-2 milk", "12 milk, 12 milk").forEach { instruction ->
            val items = prepareSwiggyMcpItems(instruction, lookup = { null })
            assertTrue("Must reject $instruction", swiggyMcpItemValidationMessage(instruction, items) != null)
        }
    }

    @Test
    fun spoken_counts_are_case_insensitive_and_preserved_after_conjunctions() {
        val items = prepareSwiggyMcpItems("Two milk and Three bread", lookup = { null })
        assertEquals(listOf("milk", "bread"), items.map { it.query })
        assertEquals(listOf(Quantity.Count(2), Quantity.Count(3)), items.map { it.quantity })
    }

    @Test
    fun phonetic_food_aliases_need_review_without_corrupting_brands() {
        val items = prepareSwiggyMcpItems("keen waa, mozz a rela, One Plus charger, vitamin E", lookup = { null })
        assertEquals(listOf("quinoa", "mozzarella", "oneplus charger", "vitamin e"), items.map { it.query })
        assertTrue(items.take(2).all { it.parserConfidence < 1f })
    }

    @Test
    fun unknown_or_different_area_never_claims_nearby() {
        val unknown = swiggyAddressLocationNotice(SwiggyLocationAssessment.UNKNOWN)
        val different = swiggyAddressLocationNotice(SwiggyLocationAssessment.NOT_MATCHED)
        assertTrue(unknown.contains("still use a saved address"))
        assertTrue(different.contains("confirm"))
        assertTrue(different.contains("different address"))
        assertFalse(unknown.contains("nearby"))
        assertFalse(different.contains("nearby"))
    }

    @Test
    fun measuredPackQuantity_supports_divisible_rice_and_milk_pack_sizes() {
        val rice = ParsedItem(rawText = "1kg rice", query = "rice", quantity = Quantity.Weight(1000))
        val milk = ParsedItem(rawText = "1l milk", query = "milk", quantity = Quantity.Volume(1000))

        for ((item,title,size) in listOf(Triple(rice,"Rice","500 g"),Triple(milk,"Milk","500 ml"))) {
            val display=candidate("$title · $size")
            assertEquals(2, swiggyMeasuredPackQuantity(item, display))
            assertThrows(IllegalArgumentException::class.java) { swiggyRequestedCartQuantity(item, display) }
            val identified=display.copy(skuId="current-${item.query}")
            assertTrue(resolveSwiggyCartQuantity(item, identified) is SwiggyCartQuantityResolution.Held)
            val proven=identified.withTestSaleReceipts(title,size)
            assertEquals(2, swiggyRequestedCartQuantity(item, proven))
            assertTrue(resolveSwiggyCartQuantity(item, proven.copy(skuId="other-sku")) is SwiggyCartQuantityResolution.Held)
        }
    }

    @Test
    fun measuredPackQuantity_rejects_undividable_or_unknown_pack_measures() {
        val halfKiloRice = ParsedItem(rawText = "500g rice", query = "rice", quantity = Quantity.Weight(500))
        val unknownMeasure = ParsedItem(rawText = "500g rice", query = "rice", quantity = Quantity.Weight(500))
        val mixedMeasures = ParsedItem(rawText = "500g rice", query = "rice", quantity = Quantity.Weight(500))
        val multipack = ParsedItem(rawText = "500g rice", query = "rice", quantity = Quantity.Weight(500))

        assertNull(swiggyMeasuredPackQuantity(halfKiloRice, candidate("Rice · 1 kg")))
        assertNull(swiggyMeasuredPackQuantity(unknownMeasure, candidate("Rice · 500 oz")))
        assertNull(swiggyMeasuredPackQuantity(mixedMeasures, candidate("Rice · 500 g · 1 kg")))
        assertNull(swiggyMeasuredPackQuantity(multipack, candidate("2x500 g Rice")))
    }

    @Test
    fun explicitOuterPackageCountsCannotBecomeWholeUnitPhysicalSizes() {
        val soapWeight = ParsedItem(rawText = "250 g soap bar", query = "soap bar", quantity = Quantity.Weight(250))
        assertNull(swiggyMeasuredPackQuantity(soapWeight, candidate("Soap Bar 4 bars 125 g")))

        val cleanerVolume = ParsedItem(rawText = "2 L cleaner", query = "cleaner", quantity = Quantity.Volume(2000))
        assertNull(swiggyMeasuredPackQuantity(cleanerVolume, candidate("Cleaner 4 bottles 500 ml")))

        val singleBarMeasure = ParsedItem(rawText = "250 g soap bar", query = "soap bar", quantity = Quantity.Weight(250))
        assertEquals(2, swiggyMeasuredPackQuantity(singleBarMeasure, candidate("Soap Bar 1 bar 125 g")))
    }

    @Test
    fun measuredPackQuantity_accepts_branding_prefixes_but_rejects_true_multipacks() {
        val litreCleaner = ParsedItem(rawText = "1l cleaner", query = "cleaner", quantity = Quantity.Volume(1000))

        assertEquals(1, swiggyMeasuredPackQuantity(litreCleaner, candidate("Harpic 10X Advanced 1 L")))
        assertEquals(2, swiggyMeasuredPackQuantity(litreCleaner, candidate("Harpic 10X Advanced 500 ml")))
        assertEquals(1, swiggyMeasuredPackQuantity(litreCleaner, candidate("Harpic Original Toilet Cleaner, 5 Min Action, 10X Advanced, Disinfectant · 1 ltr")))
        // Without a separating descriptor, 10X 1L could mean ten bottles.
        assertNull(swiggyMeasuredPackQuantity(litreCleaner, candidate("Harpic 10X 1L")))
        assertNull(swiggyMeasuredPackQuantity(litreCleaner, candidate("Harpic 2x500 ml")))
        assertNull(swiggyMeasuredPackQuantity(litreCleaner, candidate("Harpic 1 Lx2")))
        assertNull(swiggyMeasuredPackQuantity(litreCleaner, candidate("Harpic pack of 2 1 L")))
        assertNull(swiggyMeasuredPackQuantity(litreCleaner, candidate("Harpic pack of 10 1 L")))
        assertNull(swiggyMeasuredPackQuantity(litreCleaner, candidate("Harpic 500 ml combo 1 L")))
    }

    @Test
    fun retailMultipackCountsBlockUndividedBarsAndAllowExactOuterCounts() {
        val oneBar = retailCountItem("soap bar", 1, "soap bar")
        listOf("Soap Bar pack of 4", "Soap Bar 4 bars", "Soap Bar 4x125 g").forEach { label ->
            val candidate = candidate(label)
            assertFalse(label, isSwiggyCandidateCountCompatible(oneBar, candidate))
            assertThrows(IllegalArgumentException::class.java) { swiggyRequestedCartQuantity(oneBar, candidate) }
        }

        // Model conversion keeps quantity separate from its strict identity.
        val fourBars = retailCountItem("soap bar", 4, "soap bar")
        listOf("Soap Bar pack of 4", "Soap Bar 4 bars", "Soap Bar 4x125 g").forEach { label ->
            val candidate = candidate(label)
            assertTrue(label, isSwiggyCandidateAllowed(fourBars, candidate))
            assertUnqualifiedCountNeedsReview(fourBars, candidate, 4)
        }

        val explicitlyRequestedBundle = retailCountItem("soap bar", 1, "soap bar pack of 4")
        val requestedFour = candidate("Soap Bar pack of 4")
        assertLegacyRetailCountHeld(explicitlyRequestedBundle, requestedFour)
        val explicitlyRequestedLargeBundle = retailCountItem("soap bar", 1, "soap bar pack of 100")
        val requestedHundred = candidate("Soap Bar pack of 100")
        assertLegacyRetailCountHeld(explicitlyRequestedLargeBundle, requestedHundred)
        val conflictingBundle = candidate("Soap Bar Pack of 4, 3 bars")
        assertFalse(isSwiggyCandidateCountCompatible(explicitlyRequestedBundle, conflictingBundle))
        assertThrows(IllegalArgumentException::class.java) {
            swiggyRequestedCartQuantity(explicitlyRequestedBundle, conflictingBundle)
        }

        assertUnqualifiedCountNeedsReview(fourBars, candidate("Soap Bar pack of 4, 125 g"), 4)

        for (inner in listOf(4, 100)) {
            val reviewed = reviewedSoapContentsItem(inner)
            assertTrue("one pack of $inner pieces soap bar must retain source proof",
                reviewed.validContainerContentsProof() != null)
            val spinId = "soap-source-pack-$inner"
            val skuId = "soap-source-sku-$inner"
            val typed = RecommendationCandidate(
                spinId = spinId,
                label = "Soap Bar $inner Pieces",
                skuId = skuId,
                catalogueQuantity = CatalogueQuantityEvidence(
                    version = 1,
                    source = "search_variation",
                    spinId = spinId,
                    skuId = skuId,
                    fields = CatalogueQuantityFields(packSize = "$inner pieces"),
                ),
            )
            val checked = assessSwiggyIntentQuantity(reviewed, Recommendations(candidates = listOf(typed)))
            assertReviewedRetailProposal(checked, typed, 1)
        }
    }

    @Test
    fun retailMultipackCountRecognizesOnlyCompleteOuterContainerWords() {
        val one = retailCountItem("product", 1, "product")
        val four = retailCountItem("products", 4, "4 products")
        listOf("4 bars", "4 boxes", "4 bottles", "4 cartons", "4 rolls", "4 tubes", "4 loaves", "4 matchboxes")
            .forEach { outerCount ->
                assertFalse(outerCount, isSwiggyCandidateCountCompatible(one, candidate("Product $outerCount")))
                assertUnqualifiedCountNeedsReview(four, candidate("Product $outerCount"), 4)
            }
    }

    @Test
    fun retailMultipackCountsRecognizeOuterContainersButNotContainedMatches() {
        val oneMatchbox = retailCountItem("matchbox", 1, "matchbox")
        listOf("Matchbox 10 matchboxes", "Matchbox 10 boxes").forEach { label ->
            val candidate = candidate(label)
            assertFalse(label, isSwiggyCandidateCountCompatible(oneMatchbox, candidate))
            assertThrows(IllegalArgumentException::class.java) { swiggyRequestedCartQuantity(oneMatchbox, candidate) }
        }

        val tenMatchboxes = retailCountItem("matchboxes", 10, "10 matchboxes")
        listOf("Matchbox 10 matchboxes", "Matchbox 10 boxes").forEach { label ->
            assertLegacyRetailCountHeld(tenMatchboxes, candidate(label))
        }
        assertFalse(isSwiggyCandidateCountCompatible(tenMatchboxes, candidate("Matchbox 1matchbox 10 boxes")))

        val fourLoaves = retailCountItem("loaves", 4, "4 loaves")
        assertFalse(isSwiggyCandidateCountCompatible(fourLoaves, candidate("Bread 1loaf 4 loaves")))

        val containedMatches = candidate("Matches 50 matches")
        assertLegacyRetailCountHeld(oneMatchbox, containedMatches)
    }

    @Test
    fun malformedConflictingAndOutOfRangeMultipackCountsFailClosed() {
        val twoBarItem = retailCountItem("soap bars", 2, "2 soap bars")
        val conflict = candidate("Soap Bar 2 boxes · 10 bars")
        assertFalse(isSwiggyCandidateCountCompatible(twoBarItem, conflict))
        assertThrows(IllegalArgumentException::class.java) { swiggyRequestedCartQuantity(twoBarItem, conflict) }

        val oneBar = retailCountItem("soap bar", 1, "soap bar")
        listOf(
            "Soap Bar 100 bars",
            "Soap Bar pack of 100",
            "Soap Bar 1000 bars",
            "Soap Bar pack of 999999999999999999999999",
            "Soap Bar 0 bars",
            "Soap Bar -2 bars",
            "Soap Bar +2 boxes",
            "Soap Bar 1.5 bars",
            "Soap Bar 1e3 bars",
            "Soap Bar 1/2 boxes",
            "Soap Bar 1.5.2 bars",
            "Soap Bar 1-2 bars",
            "Soap Bar 1/2/3 bars",
            "Soap Bar 2+3 bars",
            "Soap Bar pack of four",
            "Soap Bar 3 x 1e3 g",
            "Soap Bar pack of 1, pack of four",
        ).forEach { label ->
            assertFalse(label, isSwiggyCandidateCountCompatible(oneBar, candidate(label)))
        }
    }

    @Test
    fun hyphenatedAndPostfixedOuterCountsCannotBecomeSingleUnits() {
        val oneBar = retailCountItem("soap bar", 1, "soap bar")
        listOf("Soap Bar 4-bar pack", "Soap Bar bars x4", "Soap Bar 4-bars", "Soap Bar 4×125g").forEach { label ->
            assertFalse(label, isSwiggyCandidateCountCompatible(oneBar, candidate(label)))
        }
        val soapWeight = ParsedItem(rawText = "250 g soap bar", query = "soap bar", quantity = Quantity.Weight(250))
        assertNull(swiggyMeasuredPackQuantity(soapWeight, candidate("Soap Bars x4 125 g")))
    }

    @Test
    fun bonusCountsCannotHideBehindAnOuterCountOfOne() {
        val oneBar = retailCountItem("soap bar", 1, "soap bar")
        listOf("Soap Bar 1 bar + 3 free", "Buy 1 Get 1 Free Soap Bar 125 g", "Soap Bar 1 bar + 1 bar").forEach { label ->
            assertFalse(label, isSwiggyCandidateCountCompatible(oneBar, candidate(label)))
            assertFalse(label, isSwiggyCandidateCountCompatible(oneBar.copy(quantity = Quantity.Default), candidate(label)))
            assertThrows(IllegalArgumentException::class.java) {
                swiggyRequestedCartQuantity(oneBar.copy(quantity = Quantity.Default), candidate(label))
            }
        }
        val soapWeight = ParsedItem(rawText = "250 g soap bar", query = "soap bar", quantity = Quantity.Weight(250))
        assertNull(swiggyMeasuredPackQuantity(soapWeight, candidate("Soap Bar 1 bar + 3 free 125 g")))
    }

    @Test
    fun doubledNumericSeparatorsCannotFallBackToSingleUnits() {
        val oneBar = retailCountItem("soap bar", 1, "soap bar")
        listOf("Soap Bar 1..2 bars", "Soap Bar 1,,2 boxes").forEach { label ->
            assertFalse(label, isSwiggyCandidateCountCompatible(oneBar, candidate(label)))
        }
    }

    @Test
    fun defaultQuantityCannotSilentlyChooseAnOuterMultipack() {
        val unspecified = ParsedItem(rawText = "soap bar", query = "soap bar", quantity = Quantity.Default,
            strictMatchPhrase = "soap bar")
        listOf("Soap Bar pack of 4", "Soap Bar 4 bars", "Soap Bar bars x4").forEach { label ->
            assertFalse(label, isSwiggyCandidateCountCompatible(unspecified, candidate(label)))
            assertThrows(IllegalArgumentException::class.java) {
                swiggyRequestedCartQuantity(unspecified, candidate(label))
            }
        }
        assertTrue(isSwiggyCandidateCountCompatible(unspecified, candidate("Soap Bar 1 bar 125 g")))
        assertEquals(1, swiggyRequestedCartQuantity(unspecified, candidate("Soap Bar 1 bar 125 g")))

        // A retrieval-only edit cannot manufacture a source-requested bundle.
        val inventedBundle = unspecified.copy(strictMatchPhrase = "soap bar pack of 4")
        assertFalse(isSwiggyCandidateCountCompatible(inventedBundle, candidate("Soap Bar pack of 4")))
        assertThrows(IllegalArgumentException::class.java) {
            swiggyRequestedCartQuantity(inventedBundle, candidate("Soap Bar pack of 4"))
        }
    }

    @Test
    fun bare_count_with_weighted_offer_requires_pack_confirmation() {
        val item = ParsedItem(rawText = "2 milk", query = "milk", quantity = Quantity.Count(2))
        val candidate = candidate("Milk · 500 ml")

        val resolution = resolveSwiggyCartQuantity(item, candidate)
        assertTrue(resolution is SwiggyCartQuantityResolution.RetailProposal)
        assertEquals(2, (resolution as SwiggyCartQuantityResolution.RetailProposal).cartUnits)
        assertEquals("500 ml", resolution.packSize)
        assertFalse(isSwiggyCandidateCountCompatible(item, candidate))
        assertThrows(IllegalArgumentException::class.java) { swiggyRequestedCartQuantity(item, candidate) }
    }

    @Test
    fun low_parser_confidence_is_marked_for_basket_review() {
        val item = ParsedItem(rawText = "milk", query = "milk", parserConfidence = 0.75f)
        val recommendation = Recommendations(candidates = listOf(candidate("Milk")), requiresConfirmation = false)

        assertTrue(swiggySuggestionNeedsReview(item, recommendation, hasPreferred = true))
    }

    @Test
    fun generic_milk_is_marked_for_review_even_when_history_is_confident() {
        val item = ParsedItem("milk", "milk")
        val flavored = candidate("Chocolate Milk 200 ml")
        val recommendation = Recommendations(listOf(flavored), suggested = flavored, requiresConfirmation = false)
        assertTrue(swiggySuggestionNeedsReview(item, recommendation, hasPreferred = true))
    }

    @Test
    fun negative_preferences_force_review_and_require_matching_seller_evidence() {
        val items = prepareSwiggyMcpItems("ice cream without vanilla", lookup = { null })
        val item = items.single()
        val recommendation = Recommendations(candidates = listOf(candidate("Vanilla Ice Cream"), candidate("Chocolate Ice Cream")))

        assertTrue(item.avoidPhrases.contains("vanilla"))
        assertTrue(swiggySuggestionNeedsReview(item, recommendation, hasPreferred = true))
        assertFalse(isSwiggyCandidateAllowed(item, candidate("Vanilla Ice Cream")))
        fun seller(title: String, detail: String? = null) = RecommendationCandidate(
            spinId = "ice", skuId = "tub", label = title,
            catalogueIngredients = sellerTitleFixture("ice", "tub", title, detail = detail),
        )
        assertFalse(isSwiggyCandidateAllowed(item, seller("Chocolate Ice Cream")))
        assertFalse(isSwiggyCandidateAllowed(item, candidate("Chocolate Ice Cream no vanilla")))
        assertTrue(isSwiggyCandidateAllowed(item, seller("Chocolate Ice Cream no vanilla")))
        assertFalse(isSwiggyCandidateAllowed(item, seller("Chocolate Ice Cream no vanilla", "Contains vanilla")))
    }

    @Test
    fun default_suggestion_respects_verified_history_without_category_override() {
        val item = ParsedItem(rawText = "milk", query = "milk")
        val ordinary = candidate("Ordinary Cow Milk")
        val chocolate = candidate("Chocolate Milk 200 ml")

        assertEquals(chocolate, swiggyDefaultSuggestion(item, listOf(chocolate, ordinary), preferred = chocolate))
    }

    @Test
    fun history_first_default_is_consistent_across_product_categories() {
        listOf("dark chocolate", "butter", "rice", "soap", "battery", "tea").forEach { query ->
            val item = ParsedItem(rawText = query, query = query)
            val usual = candidate("Usual $query")
            val alternative = candidate("Alternative $query")
            assertEquals(usual, swiggyDefaultSuggestion(item, listOf(alternative, usual), preferred = usual))
            assertEquals(alternative, swiggyDefaultSuggestion(item, listOf(alternative), preferred = usual))
        }
    }

    @Test
    fun default_suggestion_preserves_provider_preferred_plain_milk_variant_between_plain_choices() {
        val item = ParsedItem(rawText = "milk", query = "milk")
        val preferred = candidate("Daily Fresh Cow Milk")
        val backup = candidate("Toned Cow Milk")

        assertEquals(preferred, swiggyDefaultSuggestion(item, listOf(preferred, backup), preferred = preferred))
    }

    @Test
    fun wirePreferredPackReachesDryReviewRegardlessOfSiblingOrder() {
        for ((product, unit) in listOf("rice" to "g", "milk" to "ml")) {
            val item = prepareSwiggyMcpItems("1000 $unit $product") { null }.single()
            val query = swiggyRecommendationQuery(item)
            val spin = "$product-family"
            fun legacy(size: Int) =
                """{"spinId":"$spin","skuId":"$product-$size","label":"$product","variant":"$size $unit"}"""
            fun bound(size: Int, quantitySku: String? = "$product-$size", titleSku: String = "$product-$size"): String {
                val measure = "$size $unit"
                val receipt = """"version":1,"source":"search_variation","spinId":"$spin""""
                val title = ""","catalogueIngredients":{$receipt,"skuId":"$titleSku","fields":{"displayName":"$product","variantName":"$measure"}}"""
                val quantity = quantitySku?.let {
                    ""","catalogueQuantity":{$receipt,"skuId":"$it","fields":{"variantName":"$measure","packSize":"$measure"}}"""
                }.orEmpty()
                return legacy(size).dropLast(1) + title + quantity + "}"
            }
            for (sizes in listOf(listOf(250, 500), listOf(500, 250))) {
                for (preferred in sizes) {
                    fun decode(negotiated: Boolean, offer: (Int) -> String): Recommendations {
                        val merchandiseVersion = if (negotiated) """"merchandiseEvidenceVersion":1,""" else ""
                        val body = """{$merchandiseVersion"ingredientPredicateVersion":1,"sellerPropertyVersion":2,
                        "sellerAssessmentPolicy":"${SwiggySellerAssessment.POLICY}","results":[{
                        "query":"$query","ingredientPredicates":[],"sellerProperties":null,
                        "candidates":[${sizes.joinToString(",") { offer(it) }}],"suggested":${offer(preferred)}}]}"""
                        return SwiggyMcpClient.parseRecommendationBatch(body, expectedIngredientPredicates = listOf(emptyList()),
                            expectedSellerProperties = listOf(null), expectMerchandiseEvidence = negotiated).single()
                    }
                    fun rejected(r: Recommendations) {
                        val checked = assessSwiggyIntentQuantity(item,r)
                        assertEquals(sizes.map { "$product-$it" }, r.candidates.map { it.skuId })
                        assertTrue(swiggyUsableCandidates(checked,r).isEmpty())
                        for (c in r.candidates + requireNotNull(r.suggested)) {
                            assertTrue(resolveSwiggyCartQuantity(checked,c) is SwiggyCartQuantityResolution.Held)
                            assertNull(SwiggyCartReviewRequest.build(listOf(checked),mapOf(0 to c),emptySet()))
                        }
                    }
                    // An ID, a display size and a rank do not prove what is sold, even on the old wire.
                    rejected(decode(false,::legacy))
                    rejected(decode(true) { bound(it, quantitySku=null) })
                    rejected(decode(true) { bound(it, quantitySku="$product-${750-it}") })
                    rejected(decode(true) { bound(it, titleSku="$product-${750-it}") })
                    val recommendation = decode(true) { bound(it) }
                    val checked = assessSwiggyIntentQuantity(item, recommendation)
                    val usable = swiggyUsableCandidates(checked, recommendation)
                    assertEquals("Both packs must be eligible", sizes.map { "$product-$it" }, usable.map { it.skuId })
                    for ((index,c) in usable.withIndex()) {
                        assertTrue(c.merchandiseEvidenceRequested)
                        assertEquals(listOf(product), c.catalogueIngredients?.titlesFor(c.spinId,c.skuId))
                        assertEquals("${sizes[index]} $unit", c.catalogueQuantity?.fields?.packSize)
                        assertEquals(SwiggyCartQuantityResolution.Exact(1000 / sizes[index]),resolveSwiggyCartQuantity(checked,c))
                    }
                    assertEquals("$product-$preferred", recommendation.suggested?.skuId)
                    val selected = swiggyDefaultSuggestion(checked, usable, recommendation.suggested)
                    val preview = requireNotNull(SwiggyCartReviewRequest.build(
                        listOf(checked), mapOf(0 to selected), emptySet(),
                    )).requestedItems.single()
                    assertEquals("$product-$preferred", preview.skuId)
                    assertEquals(spin, preview.spinId)
                    assertEquals(1000 / preferred, preview.quantity)
                    assertTrue(preview.displayName.contains("$preferred $unit"))
                }
            }
        }
    }

    @Test
    fun currentChoiceReturnsCurrentDetailsOnlyForOneMatchingSellableKey() {
        val hint = RecommendationCandidate("rice-family", "Rice", "500 g", "₹40", skuId = "sku-500")
        val refreshed = hint.copy(subtitle = "₹45")
        val sibling = hint.copy(skuId = "sku-250", variant = "250 g")
        val otherFamily = hint.copy(spinId = "other-family")
        val current = listOf(sibling, otherFamily, refreshed)
        assertSame(refreshed, swiggyCurrentChoice(current, hint))
        assertNull(swiggyCurrentChoice(current, null))
        assertNull(swiggyCurrentChoice(listOf(sibling, otherFamily), hint))
        assertNull(swiggyCurrentChoice(listOf(hint, refreshed), hint))
        assertNull(swiggyCurrentChoice(listOf(refreshed, refreshed.copy()), hint))
    }

    @Test
    fun legacyChoiceRequiresOneUnchangedRowAndCannotIdentifyASkuBearingSibling() {
        val legacy = RecommendationCandidate("milk-family", "Milk", "500 ml")
        val current = legacy.copy()
        val withSku = legacy.copy(skuId = "sku-500")
        assertNull(swiggyCurrentChoice(listOf(withSku), legacy))
        assertNull(swiggyCurrentChoice(listOf(current), withSku))
        assertNull(swiggyCurrentChoice(listOf(legacy.copy(variant = "250 ml")), legacy))
        assertNull(swiggyCurrentChoice(listOf(current, current.copy()), legacy))
        assertSame(current, swiggyCurrentChoice(listOf(candidate("Rice"), current), legacy))
    }

    @Test
    fun default_suggestion_honors_strict_match_phrase_for_explicit_chocolate_milk() {
        val item = ParsedItem(
            rawText = "chocolate milk",
            query = "milk",
            strictMatchPhrase = "chocolate milk",
        )
        val ordinary = candidate("Ordinary Cow Milk")
        val chocolate = candidate("Chocolate Milk 200 ml")

        assertEquals(chocolate, swiggyDefaultSuggestion(item, listOf(ordinary, chocolate), preferred = chocolate))
    }

    @Test
    fun default_suggestion_falls_back_to_flavored_only_option_for_full_basket_review() {
        val item = ParsedItem(rawText = "milk", query = "milk")
        val flavoredOnly = candidate("Chocolate Milk 200 ml")

        assertEquals(flavoredOnly, swiggyDefaultSuggestion(item, listOf(flavoredOnly), preferred = null))
    }

    @Test
    fun prepareSwiggyMcpItems_preserves_newline_separated_lists_in_order() {
        val items = prepareSwiggyMcpItems("milk\nbread\nbanana", lookup = { null })

        assertEquals(listOf("milk", "bread", "banana"), items.map { it.query })
    }

    @Test
    fun validationMessage_blocks_duplicate_conflicting_preferences() {
        val items = listOf(
            ParsedItem(
                rawText = "milk without vanilla",
                query = "milk",
                avoidPhrases = listOf("vanilla"),
            ),
            ParsedItem(
                rawText = "milk without chocolate",
                query = "milk",
                avoidPhrases = listOf("chocolate"),
            ),
        )

        assertEquals(
            "One product appears with different quantities or preferences. Please combine it into one clear line; nothing was changed.",
            swiggyMcpItemValidationMessage("milk without vanilla, milk without chocolate", items),
        )
    }

    @Test
    fun needs_exact_health_product_for_vague_symptoms_but_not_for_explicit_medicine_or_regular_grocery() {
        assertTrue(swiggyNeedsExactHealthProduct(ParsedItem(rawText = "woh cough wali goli", query = "woh cough wali goli")))
        assertFalse(swiggyNeedsExactHealthProduct(ParsedItem(rawText = "Vicks cough drops", query = "vicks cough drops")))
        assertFalse(swiggyNeedsExactHealthProduct(ParsedItem(rawText = "milk", query = "milk")))
    }

    @Test
    fun consolidate_requested_items_sums_same_sku_and_rejects_over_twenty() {
        val consolidated = consolidateSwiggyRequestedItems(
            listOf(
                RequestedItem(spinId = "milk-spin", quantity = 2, displayName = "Milk"),
                RequestedItem(spinId = "milk-spin", quantity = 3, displayName = "Milk"),
                RequestedItem(spinId = "bread-spin", quantity = 1, displayName = "Bread"),
                RequestedItem(spinId = "bread-spin", quantity = 19, displayName = "Bread"),
            )
        )

        assertEquals(2, consolidated.size)
        assertEquals(5, consolidated.first { it.spinId == "milk-spin" }.quantity)
        assertEquals(20, consolidated.first { it.spinId == "bread-spin" }.quantity)
        assertTrue(consolidateSwiggyRequestedItems(listOf(
            RequestedItem(spinId = "juice-spin", quantity = 21, displayName = "Juice"),
        )).isEmpty())
    }

    @Test
    fun consolidationPreservesHomogeneousIncrementModeAndRejectsAmbiguousOrInvalidTotals() {
        val increments = consolidateSwiggyRequestedItems(listOf(
            RequestedItem("milk-spin", 1, "Milk", skuId = "milk-sku", quantityMode = IntentCartQuantityMode.INCREMENT),
            RequestedItem("milk-spin", 2, "Milk", quantityMode = IntentCartQuantityMode.INCREMENT),
        ))
        assertEquals(1, increments.size)
        assertEquals(3, increments.single().quantity)
        assertEquals("milk-sku", increments.single().skuId)
        assertEquals(IntentCartQuantityMode.INCREMENT, increments.single().quantityMode)

        assertTrue(consolidateSwiggyRequestedItems(listOf(
            RequestedItem("milk-spin", 1, "Milk"),
            RequestedItem("milk-spin", 1, "Milk", quantityMode = IntentCartQuantityMode.INCREMENT),
        )).isEmpty())
        assertTrue(consolidateSwiggyRequestedItems(listOf(
            RequestedItem("milk-spin", 1, "Milk", skuId = "sku-a"),
            RequestedItem("milk-spin", 1, "Milk", skuId = "sku-b"),
        )).isEmpty())
        assertTrue(consolidateSwiggyRequestedItems(listOf(
            RequestedItem("milk-spin", Int.MAX_VALUE, "Milk"),
            RequestedItem("milk-spin", 1, "Milk"),
        )).isEmpty())
        for (invalid in listOf(0, -1)) {
            assertTrue(consolidateSwiggyRequestedItems(listOf(
                RequestedItem("milk-spin", invalid, "Milk"),
            )).isEmpty())
        }
    }

    @Test
    fun raw_quantity_validation_rejects_over_twenty_before_provider_discovery() {
        val items = prepareSwiggyMcpItems("21 juice", lookup = { null })

        assertEquals(1, items.size)
        assertEquals(
            "Swiggy supports up to quantity 20 per item. Please reduce the quantity for juice; nothing was changed.",
            swiggyMcpItemValidationMessage("21 juice", items),
        )
    }

    private fun candidate(label: String): RecommendationCandidate {
        return RecommendationCandidate(
            spinId = label.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-'),
            label = label,
        )
    }

    private fun retailCountItem(name: String, count: Int, strict: String) = ParsedItem(
        rawText = "$count $name",
        query = name,
        quantity = Quantity.Count(count),
        strictMatchPhrase = strict,
        retailPackCount = true,
    )

    private fun assertLegacyRetailCountHeld(item: ParsedItem, candidate: RecommendationCandidate) {
        assertFalse(swiggyCountResolutionDiagnostic(item, candidate),
            isSwiggyCandidateCountCompatible(item, candidate))
        assertTrue(swiggyCountResolutionDiagnostic(item, candidate),
            resolveSwiggyCartQuantity(item, candidate) is SwiggyCartQuantityResolution.Held)
        assertThrows(IllegalArgumentException::class.java) {
            swiggyRequestedCartQuantity(item, candidate)
        }
    }

    private fun reviewedSoapContentsItem(inner: Int): ParsedItem {
        val source = "one pack of $inner pieces soap bar"
        return GroceryIntentDraft(
            contractVersion = "grocery-intent-v1",
            requiresReview = true,
            instruction = source,
            items = listOf(GroceryIntentItem(
                name = "soap bar",
                quantity = BigDecimal.ONE,
                quantityUnit = "pack",
                packValue = BigDecimal(inner),
                packUnit = "piece",
                required = emptyList(),
                excluded = emptyList(),
                sourceText = source,
                needsClarification = false,
            )),
            modelNeedsClarification = false,
        ).prepareForReview().items.single()
    }
}
