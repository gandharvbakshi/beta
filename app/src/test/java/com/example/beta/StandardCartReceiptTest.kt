package com.example.beta

import java.util.Base64
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test

class StandardCartReceiptTest {
    private val id = "1e81af21-6e46-495d-8e86-a687081a34b2"
    private val words = " oats, tea "
    private val address = "test-address"
    @Test fun correctedReceiptBindsBothIdsAddressAndRevisedWordingWithoutRetokenizing() {
        val previous="3a1a2538-732c-4c70-928c-cadc1909ff37"
        val wire="""{"version":"standard-cart-revision-v1","previousRequestId":"$previous","requestId":"$id","instruction":"$words","receipt":${wire()}}"""
        val (revised,receipt)=StandardCartReceipt.decodeRevision(wire,address,previous,id)
        assertEquals(words,revised);assertTrue(receipt.belongsTo(words,address,id))
        for(bad in listOf(wire.replace(previous,id),wire.replace("test-address","other-address"),
            wire.replace("\"instruction\":\"$words\"","\"instruction\":\"rice\""),
            wire.replace("\"cartUnits\":2","\"cartUnits\":2.0"),wire.replace("\"receipt\":","\"extra\":null,\"receipt\":"))) {
            assertTrue(runCatching { StandardCartReceipt.decodeRevision(bad,address,previous,id) }.isFailure)
        }
        assertTrue(runCatching{StandardCartReceipt.decodeRevision(wire,address,id,id)}.isFailure)
    }
    // Independent Python hashlib fixture; the accented name occupies two bytes for é.
    private val digest = "e69f0d821918e4273ed18fe4cad22adc4006dcdd7ef9b24470a8e78366ffed6a"
    private val held = """{"source":"tea","status":"not_matched","reason":"no_verified_match","offer":null}"""
    private val selected = """{"source":"oats","status":"selected","reason":"matched","offer":{"spinId":"s","skuId":"k","name":"Café Oats","pack":"250 g","cartUnits":2,"unitPricePaise":3050}}"""
    private val existing = """[{"spinId":"old","quantity":1,"skuId":"y","providerManagedFree":true},{"spinId":"s","quantity":3,"skuId":"k"}]"""
    private val after = existing.replace("quantity\":3","quantity\":5")
    private val claim = """{"version":2,"addressId":"$address","expiresAt":2000,"proposedItems":$after,"standardSelectionDigest":"$digest"}"""
    private fun token(body: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(body.toByteArray()) + "." + "x".repeat(43)
    private fun plan(signed: String = claim) =
        """{"existingItems":$existing,"proposedItems":$after,"changes":[{"spinId":"s","displayName":"Café Oats","fromQuantity":3,"toQuantity":5}],"confirmationToken":"${token(signed)}","reviewBasis":"cart-basis-v1:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","expiresAt":2000,"cartMutationEnabled":true,"standardSelectionDigest":"$digest"}"""
    private fun wire(p: String = plan(), rows: String = "$selected,$held") =
        """{"version":"standard-cart-plan-v1","addressId":"$address","requestId":"$id","rows":[$rows],"plan":$p}"""
    private fun parse(raw: String) = StandardCartReceipt.decode(raw,words,address,id)
    private fun rejects(raw: String) { assertTrue(runCatching { parse(raw) }.isFailure) }

    @Test fun signed_cart_and_default_row_validation_do_not_allow_preview_whitespace() {
        assertNotNull(parse(wire()).plan)
        val entries = JsonParser("[$selected,$held]").parseStrict()
        assertEquals(2, StandardCartReceipt.checkedRows(entries, words).size)
        for (gap in listOf(" ", "\t", " \t ")) {
            val unpunctuated = " oats${gap}tea "
            assertTrue(runCatching { StandardCartReceipt.checkedRows(entries, unpunctuated) }.isFailure)
            assertTrue(runCatching { StandardCartReceipt.decode(wire(), unpunctuated, address, id) }.isFailure)
        }
    }

    @Test fun signed_cart_does_not_allow_new_private_preview_suggestion_reasons() {
        for (reason in listOf("check_product", "closest_size", "flavour_unconfirmed")) {
            val suggested = """{"source":"oats","status":"suggested","reason":"$reason","offer":{"name":"Oats","pack":"250 g","cartUnits":1,"unitPricePaise":3050}}"""
            val body = wire("null", "$suggested,$held")
            if (reason == "flavour_unconfirmed") assertNull(parse(body).plan) else rejects(body)
        }
    }

    private val shopperWords = " oats \t600 g tea \trice "
    private val closestSize = """{"source":"600 g tea","status":"suggested","reason":"closest_size","offer":{"name":"Tea","pack":"500 g","cartUnits":1,"unitPricePaise":2050}}"""
    private val checkProduct = """{"source":"rice","status":"suggested","reason":"check_product","offer":{"name":"Rice","pack":"1 kg","cartUnits":4,"unitPricePaise":4050}}"""
    // Independent SHA-256 fixture for the v4 domain, deepseek, exact tabs and accented name.
    private val shopperDigest = "c70532abdbc068ee871d70c5b5fcf9abffd4f86d3c94095ef51f1352aaa212d9"
    private fun shopperClaim(proposed: String = after) =
        """{"version":4,"mode":"shopper","provider":"deepseek","consentVersion":"shopper-plan-v4","installationId":"synthetic","addressId":"$address","expectedCartAddressId":"$address","cartAddressId":"$address","currentFingerprint":"${"a".repeat(64)}","proposedItems":$proposed,"standardSelectionDigest":"$shopperDigest","nonce":"${"n".repeat(32)}","expiresAt":2000}"""

    private fun shopperPlan(proposed: String = after, signed: String = shopperClaim(proposed)): String =
        plan(signed).replace(digest, shopperDigest).replace(after, proposed)
            .replace("\"cartMutationEnabled\":true", "\"cartMutationEnabled\":false")

    private fun shopperWire(p: String = shopperPlan(), rows: String = "$selected,$closestSize,$checkProduct") =
        """{"version":"shopper-plan-v4","mode":"shopper","provider":"deepseek","consentVersion":"shopper-plan-v4","addressId":"$address","requestId":"$id","rows":[$rows],"plan":$p}"""

    private fun decodeShopper(raw: String, original: String = shopperWords, provider: String = "deepseek",
                              consent: String = "shopper-plan-v4") =
        StandardCartReceipt.decodeShopperPlan(raw, StandardCartReceipt.ShopperPlanInput(original,address,id,provider,consent))

    @Test fun shopper_plan_groups_only_selected_rows_but_never_confirms() {
        val body = shopperWire()
        val receipt = decodeShopper(body)
        assertTrue(receipt.belongsTo(shopperWords, address, id))
        assertEquals(listOf("oats", "600 g tea", "rice"), receipt.rows.map { it.source })
        assertEquals(listOf("matched", "closest_size", "check_product"), receipt.rows.map { it.reason })
        assertTrue(receipt.rows.drop(1).all { it.offer != null && it.offer.spin == null && it.offer.sku == null })
        assertEquals("s", receipt.requested.single().spinId)
        assertEquals(2, receipt.requested.single().quantity)
        val plan = receipt.plan!!
        assertNull(plan.confirmationToken)
        assertFalse(plan.cartMutationEnabled)
        assertFalse(receipt.permitsApply(shopperWords,address,id,token(shopperClaim()),0,1,1999))
        receipt.attachEditProof("unusable")
        assertNull(receipt.editProof)
        assertTrue(runCatching { (receipt.rows as MutableList<StandardCartReceipt.Row>).clear() }.isFailure)
        assertEquals("s", plan.changes.single().spinId)
        assertEquals(5, plan.changes.single().toQuantity)
        assertEquals(mapOf("s" to 5, "old" to 1), plan.snapshot!!.proposedItems.associate { it.spinId to it.quantity })
        val screen = receipt.shopperPlanGroupedReview()
        assertEquals(listOf("oats", "600 g tea", "rice"), screen.rows.map { it.title })
        assertEquals(listOf("To add", "Closest size · Not selected", "Check product · Not selected"), screen.rows.map { it.badge })
        assertTrue(screen.rows.first().detail!!.contains("Cart: 3 → 5"))
        assertTrue(screen.caption.contains("₹61"))
        assertInertShopperScreen(screen)
        assertTrue(runCatching { StandardCartReceipt.decode(body, shopperWords, address, id) }.isFailure)
        val suggestions = decodeShopper(shopperWire("null", "$closestSize,$checkProduct"), "600 g tea \trice")
        assertTrue(suggestions.requested.isEmpty())
        assertNull(suggestions.plan)
        assertInertShopperScreen(suggestions.shopperPlanGroupedReview())
        assertTrue(runCatching { parse(wire()).shopperPlanGroupedReview() }.isFailure)
    }

    @Test fun shopper_plan_rejects_bad_grants_gaps_and_changes_outside_the_selected_row() {
        val body = shopperWire()
        for (provider in listOf("", "auto", "Deepseek", "deepseek ", "gemini", "openai")) {
            assertTrue(runCatching { decodeShopper(body, provider = provider) }.isFailure)
        }
        for (consent in listOf("", "shopper-text-v2", "shopper-pick-v3", "shopper-plan-v4 ")) {
            assertTrue(runCatching { decodeShopper(body, consent = consent) }.isFailure)
        }
        // Use plan-less suggestions so rejection identifies coverage rather than a digest mismatch.
        val suggestionBody = shopperWire("null", "$closestSize,$checkProduct")
        for (invalid in listOf("rice 600 g tea", "600 g tea omitted rice", "600 g tea\u00a0rice", "600 g tearice")) {
            assertTrue(runCatching { decodeShopper(suggestionBody, invalid) }.isFailure)
        }
        // All three cart views agree, but an unrelated spin already owns the selected SKU.
        val reusedSku = shopperPlan(after.replace("\"skuId\":\"y\"", "\"skuId\":\"k\""))
            .replace("\"skuId\":\"y\"", "\"skuId\":\"k\"")
        for (invalid in listOf(
            shopperWire(reusedSku),
            body.replace("\"name\":\"Tea\"", "\"spinId\":\"tea-spin\",\"name\":\"Tea\""),
            body.replace("\"name\":\"Rice\"", "\"skuId\":\"rice-sku\",\"name\":\"Rice\""),
            body.replace("\"toQuantity\":5", "\"toQuantity\":6"),
            body.replace("\"displayName\":\"Café Oats\"", "\"displayName\":\"Rice\""),
            body.replace(shopperDigest, digest),
            shopperWire(shopperPlan(after.dropLast(1) + """,{"spinId":"rice-spin","quantity":4,"skuId":"rice-sku"}]""")),
            shopperWire(shopperPlan(signed = shopperClaim().replace("\"version\":4", "\"version\":2"))),
            shopperWire(shopperPlan(signed = shopperClaim().replace("\"mode\":\"shopper\"", "\"mode\":\"standard\""))),
            shopperWire(shopperPlan(signed = shopperClaim().replace("deepseek", "openai"))),
            shopperWire(shopperPlan(signed = shopperClaim().replace("shopper-plan-v4", "shopper-pick-v3"))),
            shopperWire(shopperPlan(signed = shopperClaim().replace("\"nonce\"", "\"unknown\""))),
            body.replace("\"cartMutationEnabled\":false", "\"cartMutationEnabled\":true"),
            body.replace("\"mode\":\"shopper\"", "\"mode\":\"standard\""),
            body.replace("\"expiresAt\":2000", "\"expiry_unexpected\":2000"),
            wire(),
        )) {
            assertTrue(runCatching { decodeShopper(invalid) }.isFailure)
        }
        assertTrue(runCatching { decodeShopper(shopperWire(rows = "$closestSize,$checkProduct"), "600 g tea \trice") }.isFailure)
    }

    private fun assertInertShopperScreen(screen: SwiggyStepScreen) {
        assertTrue(listOf(screen.primary,screen.secondary,screen.tertiary,screen.cancel,
            screen.acknowledgement,screen.quantityAcknowledgement).all { it == null })
        assertTrue(screen.choices.isEmpty() && screen.rows.all { row -> row.action == null &&
            row.secondaryAction == null && row.changeField == null && row.reportField == null && row.inlinePackChoices.isEmpty() })
    }

    @Test fun python_synthetic_shopper_plan_renders_as_one_grouped_review() {
        val source = System.getenv("BETA_TEST_SHOPPER_RECEIPT_JSON")
        assumeNotNull(source)
        val raw = requireNotNull(source)
        require(raw.length <= StandardServerReview.MAX_BYTES)
        requireBoundedBasketJson(raw)
        val wrapper = (JsonParser(raw).parseStrict() as JsonValue.Obj).members
        require(wrapper.keys == setOf("instruction","addressId","requestId","provider","receipt"))
        fun str(name: String) = (wrapper.getValue(name) as JsonValue.Str).value
        require(str("provider") == "deepseek" && str("instruction") == "1 kg rice \t500 g oats, my usual tea, soap") {
            "Expected the designated synthetic DeepSeek fixture"
        }
        val input = StandardCartReceipt.ShopperPlanInput(str("instruction"),str("addressId"),str("requestId"),
            str("provider"),"shopper-plan-v4")
        val receipt = StandardCartReceipt.decodeShopperPlan(wrapper.getValue("receipt").fixtureJson(),input)
        val plan = receipt.plan!!
        assertFalse(plan.cartMutationEnabled)
        assertNull(plan.confirmationToken)
        assertTrue(receipt.belongsTo(input.words,input.addressId,input.requestId))
        assertEquals(2, receipt.requested.single().quantity)
        assertEquals(1, plan.changes.single().fromQuantity)
        assertEquals(3, plan.changes.single().toQuantity)
        val snapshot = plan.snapshot!!
        val touched = plan.changes.single().spinId
        assertEquals(2, snapshot.existingItems.single { it.spinId != touched }.quantity)
        assertEquals(snapshot.existingItems.filter { it.spinId != touched }, snapshot.proposedItems.filter { it.spinId != touched })
        val screen = receipt.shopperPlanGroupedReview()
        assertEquals(listOf("1 kg rice", "500 g oats", "my usual tea", "soap"), screen.rows.map { it.title })
        assertEquals(listOf("To add", "Closest size · Not selected", "Check product · Not selected", "Not selected"),
            screen.rows.map { it.badge })
        assertTrue(screen.rows[0].detail!!.contains("500 g · 2 ×"))
        assertTrue(screen.rows[0].detail!!.contains("Cart: 1 → 3"))
        assertTrue(screen.rows[1].detail!!.contains("450 g"))
        assertInertShopperScreen(screen)
    }

    private fun JsonValue.fixtureJson(): String = when (this) {
        JsonValue.Null -> "null"
        is JsonValue.Bool -> value.toString()
        is JsonValue.Num -> raw
        is JsonValue.Str -> buildString {
            append('"')
            value.forEach { c ->
                if (c == '"' || c == '\\') append('\\').append(c)
                else if (c.code < 32) append("\\u").append(c.code.toString(16).padStart(4,'0'))
                else append(c)
            }
            append('"')
        }
        is JsonValue.Arr -> items.joinToString(",","[","]") { it.fixtureJson() }
        is JsonValue.Obj -> members.entries.joinToString(",","{","}") { (key,value) ->
            "${JsonValue.Str(key).fixtureJson()}:${value.fixtureJson()}"
        }
    }

    @Test fun combinedSellerLabelMustMatchTheBackendDigest() {
        // Generated with Python selection_digest for the same two-row fixture.
        val joined = "1 packet · 250 g"
        val expected = "b4697dcddb366b0a8a371f3de70e543c265bfd0f3fad58e2a44d06eb1894896a"
        val proof = plan(claim.replace(digest, expected)).replace(digest, expected)
        val raw = wire(proof, selected.replace("250 g", joined) + "," + held)
        assertEquals(joined, parse(raw).rows.first().offer?.pack)
        rejects(raw.replace(joined, "250 g"))
        rejects(raw.replace(joined, "1 packet · 500 g"))
    }

    @Test fun portableReceiptBoundariesDoNotTruncateAndNeverMixFormats() {
        for (n in listOf(4096,4097,CartReceiptWire.MAX_COMPLETE)) {
            val token="p".repeat(n-44)+"."+"s".repeat(43)
            val (proof,body)=CartReceiptWire.split(token)
            assertEquals(n>4096,body!=null)
            assertEquals(token,CartReceiptWire.join(proof,body))
            if (body!=null) assertTrue(runCatching { CartReceiptWire.join(proof,null) }.isFailure)
            else assertTrue(runCatching { CartReceiptWire.join(proof,"x") }.isFailure)
        }
        for (bad in listOf("a".repeat(61441),"x".repeat(4100),"=not-valid"+"p".repeat(4100)+"."+"x".repeat(43)))
            assertTrue(runCatching { CartReceiptWire.split(bad) }.isFailure)
    }

    @Test fun largeCartReviewUsesTheEntireNativeClaimIncludingUntouchedGifts() {
        val extra=(1..45).joinToString(",") { """{"spinId":"other-$it","skuId":"abcdefghijklmnopqrstuvwxyz0123456789-$it","quantity":1}""" }
        val largeBefore=existing.dropLast(1)+","+extra+"]"
        val largeAfter=after.dropLast(1)+","+extra+"]"
        val largeToken=token(claim.replace(after,largeAfter))
        val (proof,body)=CartReceiptWire.split(largeToken)
        assertNotNull(body)
        val encoded=plan().replace(existing,largeBefore).replace(after,largeAfter)
            .replace(token(claim),"""$proof","confirmationPayload":"$body""")
        val review=parse(wire(encoded))
        assertEquals(largeToken,review.plan!!.confirmationToken)
        assertEquals(47,review.plan!!.snapshot!!.proposedItems.size)
        rejects(wire(encoded.replace(largeAfter,largeAfter.replace("quantity\":1","quantity\":2"))))
        rejects(wire(encoded.replace("\"confirmationPayload\":\"$body\"","\"confirmationPayload\":null")))
        rejects(wire(encoded.replace(proof,largeToken)))
    }

    @Test fun standardReleaseFlagNeverOptsAnEnhancedOrUnknownSessionIntoThisPath() {
        assertEquals(" tea ", submittedSwiggyWords(" tea ", true))
        assertEquals("tea", submittedSwiggyWords(" tea ", false))
        val enhanced = GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.GEMINI, GroceryIntentContract.INTERPRETED)
        for (flag in listOf(true,false)) {
            assertFalse(StandardCartReceipt.enabledFor(flag, enhanced))
            assertFalse(StandardCartReceipt.enabledFor(flag, GroceryIntentSelection.Unavailable))
            assertEquals(flag, StandardCartReceipt.enabledFor(flag, GroceryIntentSelection.Disabled))
        }
    }

    @Test fun automaticStandardPlanRequiresOffAndExplicitDowngradeBindsToOffAtOfferTime() {
        val off = GroceryIntentSelection.Disabled
        val unknown = GroceryIntentSelection.Unavailable
        val enhanced = GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.GEMINI, GroceryIntentContract.V1, 3L)
        assertNull(AddressNext.Plan.start(words, true, enhanced))
        assertNull(AddressNext.Plan.start(words, true, unknown))
        assertNull(AddressNext.Plan.start(words, true, unknown, unknown))
        for (choice in listOf(null, off)) {
            assertNull(AddressNext.Plan.start(words, false, off, choice))
            val plan = requireNotNull(AddressNext.Plan.start(words, true, off, choice))
            assertEquals(words, plan.words)
            assertTrue(plan.isCurrent(off))
            assertFalse(plan.isCurrent(enhanced))
            assertFalse(plan.isCurrent(unknown))
        }
        assertNull(AddressNext.Plan.start(words, true, enhanced, off))
    }

    @Test fun explicitStandardChoiceAndRevisedWordsStayBoundToTheExactSelectionAtOfferTime() {
        val modes = listOf(GroceryIntentPreferences.Mode.GEMINI, GroceryIntentPreferences.Mode.OPENAI,
            GroceryIntentPreferences.Mode.DEEPSEEK)
        for ((index, mode) in modes.withIndex()) {
            val offered = GroceryIntentSelection.Enabled(mode, GroceryIntentContract.INTERPRETED, 7L)
            assertNull(AddressNext.Plan.start(words, false, offered, offered))
            val plan = requireNotNull(AddressNext.Plan.start(words, true, offered.copy(), offered))
            val edited = plan.revised(" tea, rice ")
            assertNotSame(plan, edited)
            assertEquals(words, plan.words)
            assertEquals(" tea, rice ", edited.words)
            assertTrue(plan.isCurrent(offered))
            assertTrue(edited.isCurrent(offered.copy()))
            for (changed in listOf(offered.copy(mode = modes[(index + 1) % modes.size]),
                offered.copy(contract = GroceryIntentContract.V1), offered.copy(revision = 8L),
                GroceryIntentSelection.Disabled, GroceryIntentSelection.Unavailable)) {
                assertNull(AddressNext.Plan.start(words, true, changed, offered))
                assertFalse(plan.isCurrent(changed))
                assertFalse(edited.isCurrent(changed))
            }
        }
    }

    @Test fun exactUserWordsMustBeReviewableWithoutStrippingLegitimateWritingOrSilentlyRepairingIt() {
        assertTrue(StandardCartReceipt.reviewableWords(" चाय,\n\tಸಕ್ಕರೆ "))
        assertTrue(StandardCartReceipt.reviewableWords("क्\u200dष"))
        for (s in listOf("oats\u202e rice","\u2066 tea","milk\u0000","\uD800"," ", "a".repeat(6001)))
            assertFalse(StandardCartReceipt.reviewableWords(s))
    }

    @Test fun decodesRealBackendPlanIssuerOverSyntheticGroceriesWithoutProviderOrCartCalls() {
        val raw = requireNotNull(javaClass.getResource("/standard-cart-plan-synthetic.json")).readText()
        val receipt = StandardCartReceipt.decode(raw,"Guavas, two boxes of facial tissues, and one bottle of dishwashing liquid","home","38c9dac1-9a1f-472c-9999-1be742783f98")
        assertEquals(listOf("selected","not_matched","selected"),receipt.rows.map { it.status })
        assertEquals(listOf("k1","k3"),receipt.requested.map { it.skuId })
        assertEquals(3,receipt.plan!!.snapshot!!.proposedItems.single { it.spinId == "s1" }.quantity)
        val displayed = receipt.itemReviewRows()
        assertEquals(receipt.rows.map { it.source }, displayed.map { it.title })
        assertEquals(listOf("To add","Not selected","To add"), displayed.map { it.badge })
        assertTrue(displayed[0].detail!!.startsWith("Pink Guavas · 500 g bag · 1 × ₹43"))
        assertEquals("The listing did not confirm the details you asked for.", displayed[1].detail)
        assertTrue(displayed[2].detail!!.startsWith("Lemon Dishwashing Liquid · 500 ml bottle · 1 × ₹43"))
        assertTrue(displayed.all { it.action == null && it.secondaryAction == null })
    }

    @Test fun decodesLargePlanFromRealPythonIssuerAndEchoesIdenticalProofAndPayload() {
        // Frozen TestClient response from the native plan issuer, with 32 pre-existing fake items.
        // This lives only in JVM test resources. No phone, actual shopper or retailer was used.
        val packed=requireNotNull(javaClass.getResource("/standard-cart-plan-large-synthetic.json.gz.b64")).readText().trim()
        val raw=java.util.zip.GZIPInputStream(Base64.getDecoder().decode(packed).inputStream()).bufferedReader().use { it.readText() }
        val words="Guavas, two boxes of facial tissues, and one bottle of dishwashing liquid"
        val r=StandardCartReceipt.decode(raw,words,"home","38c9dac1-9a1f-472c-9999-1be742783f98")
        val p=requireNotNull(r.plan)
        assertEquals(32,p.snapshot!!.existingItems.size)
        assertEquals(34,p.snapshot!!.proposedItems.size)
        assertEquals(listOf("selected","not_matched","selected"),r.rows.map { it.status })
        val (proof,attachment)=CartReceiptWire.split(requireNotNull(p.confirmationToken))
        val response=((JsonParser(raw).parseStrict() as JsonValue.Obj).members.getValue("plan") as JsonValue.Obj).members
        assertEquals(response.getValue("confirmationToken"),JsonValue.Str(proof))
        assertEquals(response.getValue("confirmationPayload"),JsonValue.Str(requireNotNull(attachment)))
    }

    @Test fun heldRowExplainsTheBackendDecisionButNeverBecomesACartRequest() {
        for ((reason, explanation) in mapOf(
            "wrong_form" to "The product or pack was different from what you asked for.",
            "unsupported_request" to "Beta could not safely understand this part of your list.",
            "no_verified_match" to "Beta could not verify a suitable match.")) {
            val receipt = parse(wire(rows=selected + "," + held.replace("no_verified_match",reason)))
            assertEquals(explanation,receipt.itemReviewRows().last().detail)
            assertEquals(listOf("k"),receipt.requested.map { it.skuId })
        }
        rejects(wire(rows=selected + "," + held.replace("no_verified_match","untrusted_reason")))
    }

    @Test fun serverIncrementAndExactQuotedNonAsciiNameAreBound() {
        val r = parse(wire())
        assertEquals(1,r.requested.size)
        assertEquals("k",r.requested.single().skuId)
        assertEquals("increment",r.requested.single().quantityMode.name.lowercase())
        assertEquals(5,r.plan!!.changes.single().toQuantity)
        assertTrue(r.fresh(500,600,1999))
        assertFalse(r.fresh(500,600,2000))
        assertFalse(r.fresh(500,100000,1999))
        assertFalse(r.fresh(500,499,1999))
        assertFalse(SwiggyMcpClient.permitsConnectionRetry(StandardCartReceipt.PATH))
    }

    @Test fun evenAnAlreadyDecodedReceiptCannotBeMovedToADifferentReviewOrUsedAfterItsGateCloses() {
        val r = parse(wire())
        val token = requireNotNull(r.plan?.confirmationToken)
        assertTrue(r.permitsApply(words,address,id,token,500,600,1999))
        assertFalse(r.permitsApply(words.trim(),address,id,token,500,600,1999))
        assertFalse(r.permitsApply(words,"different-address",id,token,500,600,1999))
        assertFalse(r.permitsApply(words,address,id.reversed(),token,500,600,1999))
        assertFalse(r.permitsApply(words,address,id,token.reversed(),500,600,1999))
        assertFalse(r.permitsApply(words,address,id,token,500,600,2000))
        assertFalse(r.permitsApply(words,address,id,token,500,100000,1999))
        val disabled = parse(wire().replace("\"cartMutationEnabled\":true","\"cartMutationEnabled\":false"))
        assertFalse(disabled.permitsApply(words,address,id,token,500,600,1999))
    }

    @Test fun invalidReceiptsAndSwappedTokensFailClosed() {
        listOf(wire().replace("\"skuId\":\"k\",\"name\"","\"name\""),wire().replace("\"spinId\":\"s\",\"skuId\":\"k\",\"name\"","\"spinId\":\"other\",\"skuId\":\"k\",\"name\""),
            wire().replace("unitPricePaise\":3050","unitPricePaise\":30"),
            wire().replace("cartUnits\":2","cartUnits\":1"),wire().replace("source\":\"oats","source\":\"at"),
            wire().replace(address,"wrong"),wire().replace(id,id.reversed()),
            wire().replace("toQuantity\":5","toQuantity\":4"),wire().replace("fromQuantity\":3","fromQuantity\":2"),
            wire().replace("displayName\":\"Café Oats","displayName\":\"Other"),
            wire(plan(claim.replace(address,"other-address"))),wire(plan(claim.replace("2000","3000"))),
            wire(plan(claim.replace(digest,"e".repeat(64)))),wire(plan(claim.replace("quantity\":5","quantity\":4"))),
            wire().replace("cartUnits\":2","cartUnits\":1,\"cartUnits\":2"),
            wire("null"),wire(rows="$selected,$selected"),wire(rows=held),
            wire().replace("\"proposedItems\":$after","\"proposedItems\":" + after.replace(",\"providerManagedFree\":true",""))
        ).forEach(::rejects)
    }

    @Test fun noSelectedRowsCarryNoAuthorityAndDisabledCartRemainsPreview() {
        val suggestion = """{"source":"oats","status":"suggested","reason":"flavour_unconfirmed","offer":{"name":"Oats","pack":"100 g","cartUnits":1,"unitPricePaise":100}}"""
        val r = parse(wire("null","$suggestion,$held"))
        assertNull(r.plan)
        assertTrue(r.requested.isEmpty())
        rejects(wire(rows="$suggestion,$held"))
        rejects(wire("null",suggestion.replace("\"name\"","\"skuId\":\"k\",\"name\"") + "," + held))
        assertFalse(parse(wire().replace("cartMutationEnabled\":true","cartMutationEnabled\":false")).plan!!.cartMutationEnabled)
    }
}
