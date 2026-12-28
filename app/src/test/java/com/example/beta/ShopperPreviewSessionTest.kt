package com.example.beta

import org.junit.Assert.*
import org.junit.Test

class ShopperPreviewSessionTest {
    @Test fun offer_is_not_an_approval_and_cannot_switch_an_existing_consent() {
        val offer = SwiggyMcpClient.parseShopperOffer("""{"provider":"deepseek","consentVersion":"shopper-pick-v3"}""")
        assertEquals(GroceryIntentPreferences.Mode.DEEPSEEK, offer)
        val approved = GroceryIntentSelection.Enabled(requireNotNull(offer), GroceryIntentContract.INTERPRETED,
            shopperPreview = true, shopperPick = true, shopperCart = true)
        assertFalse(canContinueShopping(approved.copy(shopperCart = false), offer))
        assertTrue(canContinueShopping(approved, offer))
        assertFalse(canContinueShopping(approved, null))
        assertFalse(canContinueShopping(approved, GroceryIntentPreferences.Mode.GEMINI))
        assertFalse(canContinueShopping(GroceryIntentSelection.Disabled, offer))
        assertFalse(canContinueShopping(GroceryIntentSelection.Unavailable, offer))
        assertTrue(canContinueShopping(GroceryIntentSelection.Disabled,
            SwiggyMcpClient.parseShopperOffer("""{"provider":null}""")))
        for (bad in listOf("""{"provider":"deepseek"}""",
            """{"provider":"auto","consentVersion":"shopper-pick-v3"}""",
            """{"provider":"deepseek","consentVersion":"old"}""",
            """{"provider":"openai","provider":"deepseek","consentVersion":"shopper-pick-v3"}""")) {
            assertTrue(runCatching { SwiggyMcpClient.parseShopperOffer(bad) }.isFailure)
        }
    }

    @Test fun failed_preview_gives_a_useful_next_step() {
        val failure = SwiggyMcpClient.SwiggyMcpResult.Failure("Technical details", httpCode = 409)
        assertTrue(shopperFailureHint(failure).contains("Shop without AI"))
        assertTrue(shopperFailureHint(failure.copy(reconnectRequired = true)).contains("reconnect"))
        assertFalse(shopperFailureHint(failure.copy(httpCode = 503)).contains("Technical"))
        assertTrue(shopperFailureHint(failure.copy(httpCode = 429)).contains("wait"))
    }

    private fun raw(id: String, extra: String = "", provider: String = "openai", units: Int = 2) = """
        {"version":"shopper-preview-v1","consentVersion":"shopper-text-v2","provider":"$provider","addressId":"home","requestId":"$id","rows":[{"source":"rice","status":"selected","reason":"matched","offer":{"name":"Rice","pack":"500 g","cartUnits":$units,"unitPricePaise":4300,"spinId":"spin-1","skuId":"sku-1"}}]$extra}
    """.trimIndent()

    @Test fun preview_address_effects_are_isolated_but_standard_and_legacy_still_remember() {
        val visits = mutableListOf<String>()
        fun choose(next: AddressNext) {
            next.updateDeliveryChoice { visits += "notify" }
            next.updateDeliveryChoice { visits += "clear" }
            next.updateDeliveryChoice { visits += "remember" }
        }
        for (pick in listOf(false, true)) {
            val grant = GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI,
                GroceryIntentContract.INTERPRETED, revision = 3, shopperPreview = true, shopperPick = pick)
            choose(requireNotNull(AddressNext.Plan.preview("rice", grant)))
            assertTrue(visits.isEmpty())
        }
        choose(requireNotNull(AddressNext.Plan.start("rice", true, GroceryIntentSelection.Disabled)))
        assertEquals(listOf("notify", "clear", "remember"), visits)
        visits.clear()
        choose(AddressNext.Parsed(emptyList()))
        assertEquals(listOf("notify", "clear", "remember"), visits)
    }

    @Test fun preview_accepts_only_its_own_pending_address_once_within_ninety_seconds() {
        val session = ShopperPreviewSession()
        val consent = ShopperPreviewSession.PICK_CONSENT
        fun begin() = session.begin("rice", "office", "openai", consent, 3, 100)!!
        fun take(request: ShopperPreviewSession.Request, address: String, now: Long) =
            session.take(request, "rice", address, "openai", consent, 3, now)
        val mismatch = begin()
        assertFalse(take(mismatch, "home", 101))
        assertFalse(take(mismatch, "office", 102))
        assertFalse(take(begin(), "", 101))
        assertFalse(take(begin(), "office", 90_100))
        val fresh = begin()
        assertTrue(take(fresh, "office", 90_099))
        assertFalse(take(fresh, "office", 90_099))
    }

    @Test fun replacing_or_removing_a_line_preserves_the_exact_siblings() {
        val request = pickRequest("rice, tea, curd")
        val rice = selected("rice", "500 g", 3, 4300, "rice")
        val tea = selected("tea", "250 g", 2, 3250, "tea")
        val curd = selected("curd", "1 kg", 1, 9700, "curd")
        val original = ShopperPreviewReceipt.ShopperCartDraft(request, listOf(rice, tea, curd))
        val oats = selected("oats", "750 g", 4, 6200, "oats")
        val revised = original.revise(1, ShopperPreviewReceipt.ShopperCartDraft(pickRequest("oats"), listOf(oats)))

        assertEquals(listOf(rice, oats, curd), revised.lines)
        assertSame(rice, revised.editContext(0))
        assertEquals(oats.offer!!.name, revised.forNewPlan(200).editContext(1).source)
        assertEquals(oats.offer!!.name, revised.revise(0, null).editContext(0).source)
        assertEquals(listOf(rice, tea, curd), original.lines)
        assertSame(request, revised.request)
        assertEquals(listOf("500 g", "750 g", "1 kg"), revised.lines.map { it.offer!!.pack })
        assertEquals(listOf(4300L, 6200L, 9700L), revised.lines.map { it.offer!!.price })
        assertEquals(listOf(
            SwiggyMcpClient.RequestedItem("spin-rice", 3, "rice", "sku-rice"),
            SwiggyMcpClient.RequestedItem("spin-oats", 4, "oats", "sku-oats"),
            SwiggyMcpClient.RequestedItem("spin-curd", 1, "curd", "sku-curd"),
        ), revised.targets)

        val removed = revised.revise(1, null)
        assertEquals(listOf(rice, curd), removed.lines)
        assertEquals(listOf(revised.targets.first(), revised.targets.last()), removed.targets)
        assertEquals(listOf(rice, oats, curd), revised.lines)
    }

    @Test fun revision_rejects_duplicate_products_and_unresolved_or_multiple_replacements() {
        val original = ShopperPreviewReceipt.ShopperCartDraft(pickRequest("rice, tea"), listOf(
            selected("rice", "500 g", 3, 4300, "rice"), selected("tea", "250 g", 2, 3250, "tea"),
        ))
        val replacementRequest = pickRequest("oats")
        val oats = selected("oats", "750 g", 4, 6200, "oats")
        fun draft(vararg rows: StandardCartReceipt.Row) =
            ShopperPreviewReceipt.ShopperCartDraft(replacementRequest, rows.toList())
        for (invalid in listOf(
            draft(selected("oats", "750 g", 4, 6200, "oats", spin = "spin-rice")),
            draft(selected("oats", "750 g", 4, 6200, "oats", sku = "sku-rice")),
            draft(StandardCartReceipt.Row("oats", "suggested", "check_product",
                StandardCartReceipt.Offer("oats", "750 g", 4, 6200, null, null))),
            draft(StandardCartReceipt.Row("oats", "not_matched", "no_verified_match", null)),
            draft(oats, selected("curd", "1 kg", 1, 9700, "curd")),
        )) assertThrows(IllegalArgumentException::class.java) { original.revise(1, invalid) }
        assertThrows(IllegalArgumentException::class.java) { original.revise(-1, draft(oats)) }
        assertThrows(IllegalArgumentException::class.java) { original.revise(2, null) }
        assertEquals(listOf("sku-rice", "sku-tea"), original.targets.map { it.skuId })
    }

    @Test fun replacements_and_cart_drafts_cannot_cross_address_or_grant_boundaries() {
        val request = pickRequest("rice")
        val preview = ShopperPreviewReceipt.decode(raw(request.requestId)
            .replace(ShopperPreviewSession.CONSENT, ShopperPreviewSession.PICK_CONSENT), request)
        val grant = GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI,
            GroceryIntentContract.INTERPRETED, revision = 3, shopperPreview = true, shopperPick = true, shopperCart = true)
        val original = preview.cartDraft(request, grant)
        val oats = selected("oats", "750 g", 4, 6200, "oats")
        for (mismatched in listOf(
            pickRequest("oats", address = "office"),
            pickRequest("oats", provider = "gemini"),
            pickRequest("oats", revision = 4),
            pickRequest("oats", consent = ShopperPreviewSession.CONSENT),
        )) assertThrows(IllegalArgumentException::class.java) {
            original.revise(0, ShopperPreviewReceipt.ShopperCartDraft(mismatched, listOf(oats)))
        }
        assertThrows(IllegalArgumentException::class.java) { preview.cartDraft(pickRequest("rice", address = "office"), grant) }
        assertThrows(IllegalArgumentException::class.java) { preview.cartDraft(request, grant.copy(revision = 4)) }
        assertThrows(IllegalArgumentException::class.java) { preview.cartDraft(request, grant.copy(shopperCart = false)) }
    }

    @Test fun resumed_review_requests_a_fresh_plan_flight_without_reusing_preview_or_previous_plan() {
        val session = ShopperPreviewSession()
        val request = session.begin("rice", "home", "openai", ShopperPreviewSession.PICK_CONSENT, 3, 100)!!
        val original = ShopperPreviewReceipt.ShopperCartDraft(request, listOf(selected("rice", "500 g", 3, 4300, "rice")))
        val firstFlight = original.forNewPlan(200)
        session.invalidate()
        val resumedFlight = firstFlight.forNewPlan(300)
        assertEquals(3, setOf(request.requestId, firstFlight.request.requestId, resumedFlight.request.requestId).size)
        assertEquals(200L, firstFlight.request.sentMs)
        val resumed = resumedFlight.request
        assertEquals(300L, resumed.sentMs)
        assertEquals(request.words, resumed.words)
        assertEquals(request.address, resumed.address)
        assertEquals(request.provider, resumed.provider)
        assertEquals(request.consentVersion, resumed.consentVersion)
        assertEquals(request.consentRevision, resumed.consentRevision)
        assertEquals(original.lines, resumedFlight.lines)
        assertEquals(original.targets, resumedFlight.targets)
        assertFalse(session.take(request, request.words, request.address, request.provider, request.consentVersion, 3, 300))
        assertFalse(session.take(resumed, resumed.words, resumed.address, resumed.provider, resumed.consentVersion, 3, 300))
    }

    private fun pickRequest(words: String, address: String = "home", provider: String = "openai", revision: Long = 3,
                            consent: String = ShopperPreviewSession.PICK_CONSENT): ShopperPreviewSession.Request =
        requireNotNull(ShopperPreviewSession().begin(words, address, provider, consent, revision, 100))

    private fun selected(name: String, pack: String, units: Int, price: Long, identity: String,
                         spin: String = "spin-$identity", sku: String = "sku-$identity") =
        StandardCartReceipt.Row(name, "selected", "matched", StandardCartReceipt.Offer(name, pack, units, price, spin, sku))

    @Test fun session_rules_and_retry() {
        val s = ShopperPreviewSession()
        assertNull(s.begin("rice", "home", "bad", ShopperPreviewSession.CONSENT, 1, 1))
        assertNull(s.begin("rice", "home", "openai", "legacy", 1, 1))
        assertNull(s.begin("rice", "home", "openai", "shopper-v1", 1, 1))
        val r = s.begin("rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 10)!!
        assertTrue(s.take(r, "rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 10))
        assertFalse(s.take(r, "rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 10))
        val a = s.begin("rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 10)!!
        assertFalse(s.take(a, "rice", "home", "gemini", ShopperPreviewSession.CONSENT, 7, 10))
        assertFalse(s.take(a, "rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 10))
        val b = s.begin("rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 10)!!
        assertFalse(s.take(b, "rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 100000))
        val c = s.begin("rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 10)!!
        val d = s.begin("rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 11)!!
        assertFalse(s.take(c, "rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 11))
        assertTrue(s.take(d, "rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 11))
        val e = s.begin("rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 10)!!
        assertFalse(s.take(e, "rice", "home", "openai", ShopperPreviewSession.CONSENT, 8, 10))
        val f = s.begin("rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 10)!!
        s.invalidate()
        assertFalse(s.take(f, "rice", "home", "openai", ShopperPreviewSession.CONSENT, 7, 10))
        assertFalse(SwiggyMcpClient.permitsConnectionRetry(ShopperPreviewSession.PATH))
    }

    @Test fun preview_receipt_decode_and_bindings() {
        val r = ShopperPreviewSession().begin("rice", "home", "openai", ShopperPreviewSession.CONSENT, 3, 1)!!
        assertEquals(1, ShopperPreviewReceipt.decode(raw(r.requestId), r).rows.size)
        assertTrue(runCatching { ShopperPreviewReceipt.decode(raw(r.requestId).replace("shopper-text-v2", "shopper-v1"), r) }.isFailure)
        assertTrue(runCatching { ShopperPreviewReceipt.decode(raw(r.requestId, provider = "gemini"), r) }.isFailure)
        assertTrue(runCatching { StandardCartReceipt.decode(raw(r.requestId), "rice", "home", r.requestId) }.isFailure)
    }

    @Test fun preview_receipt_rejects_token_plan_signed() {
        val r = ShopperPreviewSession().begin("rice", "home", "openai", ShopperPreviewSession.CONSENT, 3, 1)!!
        assertTrue(runCatching { ShopperPreviewReceipt.decode(raw(r.requestId, ""","token":null"""), r) }.isFailure)
        assertTrue(runCatching { ShopperPreviewReceipt.decode(raw(r.requestId, ""","plan":null"""), r) }.isFailure)
        assertTrue(runCatching { ShopperPreviewReceipt.decode(raw(r.requestId, ""","confirmationToken":null"""), r) }.isFailure)
    }

    @Test fun preview_accepts_horizontal_row_boundaries_only_when_unambiguous() {
        fun decode(words: String, first: String = "rice", second: String = "tea",
                   spin: String = "spin-2", sku: String = "sku-2"): List<String> {
            val request = ShopperPreviewSession().begin(words, "home", "openai", ShopperPreviewSession.CONSENT, 3, 1)!!
            val extra = """{"source":"$second","status":"selected","reason":"matched","offer":{"name":"Tea","pack":"250 g","cartUnits":1,"unitPricePaise":3000,"spinId":"$spin","skuId":"$sku"}}"""
            val body = raw(request.requestId).replace("\"source\":\"rice\"", "\"source\":\"$first\"")
                .replace("]}", ",$extra]}")
            return ShopperPreviewReceipt.decode(body, request).rows.map { it.source }
        }
        for (gap in listOf(" ", "\t", " \t ", ", and ", "\n")) {
            assertEquals(listOf("rice", "tea"), decode("rice${gap}tea"))
        }
        for (words in listOf("ricetea", "rice black tea", "rice , , tea", "rice\u00a0tea", "rice tea now")) {
            assertTrue(words, runCatching { decode(words) }.isFailure)
        }
        assertTrue(runCatching { decode("ric e tea", "ric", "c e tea") }.isFailure)
        assertTrue(runCatching { decode("rice  tea", "rice ") }.isFailure)
        assertTrue(runCatching { decode("and tea", "and") }.isFailure)
        assertTrue(runCatching { decode("rice aur", second = "aur") }.isFailure)
        assertTrue(runCatching { decode("rice rice", second = "rice") }.isFailure)
        assertTrue(runCatching { decode("rice tea", spin = "spin-1") }.isFailure)
        assertTrue(runCatching { decode("rice tea", sku = "sku-1") }.isFailure)
    }

    @Test fun only_pick_preview_accepts_complete_rows_across_native_and_multiline_separators() {
        val pick = ShopperPreviewSession.PICK_CONSENT
        val text = ShopperPreviewSession.CONSENT
        fun decode(words: String, consent: String, first: String = "rice", second: String = "tea"): List<String> {
            val request = requireNotNull(ShopperPreviewSession().begin(words, "home", "openai", consent, 3, 1))
            val extra = """{"source":"$second","status":"selected","reason":"matched","offer":{"name":"Tea","pack":"250 g","cartUnits":1,"unitPricePaise":3000,"spinId":"spin-2","skuId":"sku-2"}}"""
            val body = raw(request.requestId).replace(text, consent)
                .replace("\"source\":\"rice\"", "\"source\":\"$first\"").replace("]}", ",$extra]}")
            return ShopperPreviewReceipt.decode(body, request).rows.map { it.source }
        }
        val expected = listOf("rice", "tea")
        for (tail in listOf(" ", "   ", "\t", "\r\n", "\u00a0")) {
            val words = "Order rice, tea to home" + tail
            assertEquals(listOf("Order rice", "tea to home"),
                decode(words, pick, first = "Order rice", second = "tea to home"))
            assertTrue(runCatching { decode(words, pick, first = "Order rice", second = "tea") }.isFailure)
        }
        for ((wire, suffix) in listOf("\\tto home" to "\tto home", " to\\tmy home" to " to\tmy home",
                "\\r\\nto home" to "\r\nto home")) {
            assertEquals(listOf("rice", "tea$suffix"), decode("rice, tea$suffix", pick, second = "tea$wire"))
        }
        for (gap in listOf(" और ", ", और ", "; ", "; and ", ",\n", "\r\naur ", "\nand ")) {
            val words = expected.joinToString(gap)
            assertEquals(expected, decode(words, pick))
            assertTrue(words, runCatching { decode(words, text) }.isFailure)
        }
        for (consent in listOf(text, pick)) {
            assertEquals(expected, decode("rice, tea", consent))
            for (words in listOf("rice without tea", "rice; not tea", "rice 2 tea", "rice or tea",
                    "rice या tea", "rice,; tea", "rice, tea\u200B", "tea, rice")) {
                assertTrue(words, runCatching { decode(words, consent) }.isFailure)
            }
        }
        assertTrue(runCatching { decode("और, tea", pick, first = "और") }.isFailure)
        assertTrue(runCatching { decode("rice, और", pick, second = "और") }.isFailure)
    }

    @Test fun fresh_consent_only_and_standard_retry_cannot_activate_shopper() {
        fun read(raw: String?, pilot: Boolean = true) =
            GroceryIntentPreferences.resolveSelection(raw, debug=true, v2Enabled=false, contextEnabled=false,
                interpretedEnabled=true, shopperPreview=pilot)
        assertEquals(GroceryIntentSelection.Disabled, read(null))
        assertEquals(GroceryIntentSelection.Unavailable, read("gemini"))
        assertEquals(GroceryIntentSelection.Unavailable, read("private|shopper-v1|openai|qa-disclosure-nov07-v2"))
        assertEquals(GroceryIntentSelection.Unavailable, read(GroceryIntentPreferences.encodePublicOpenAiReceipt()))
        for (mode in listOf(GroceryIntentPreferences.Mode.GEMINI, GroceryIntentPreferences.Mode.OPENAI,
                GroceryIntentPreferences.Mode.DEEPSEEK)) {
            assertEquals(GroceryIntentSelection.Unavailable, read(GroceryIntentPreferences.encodeInterpretedDevelopmentChoice(mode)))
            val raw = GroceryIntentPreferences.encodeShopperChoice(mode)
            assertEquals(GroceryIntentSelection.Unavailable, read(raw, false))
            val choice = GroceryIntentPreferenceAuthority().selection({ raw }) { read(it) } as GroceryIntentSelection.Enabled
            assertEquals(mode, choice.mode)
            val preview = requireNotNull(AddressNext.Plan.preview("rice",choice))
            assertTrue(preview.isCurrent(choice))
            assertFalse(preview.isCurrent(choice.copy(revision = choice.revision+1)))
            assertTrue(runCatching { preview.revised("flour") }.isFailure)
            assertNull(AddressNext.Plan.start("rice",true,choice,choice)?.shopper)
        }
    }

    @Test fun only_private_shopper_uses_text_only_disclosure() {
        assertEquals(R.string.matching_shopper_text_disclosure, matchingDisclosureResource(false, true))
        assertEquals(R.string.matching_openai_disclosure, matchingDisclosureResource(false, false))
        assertEquals(R.string.matching_openai_disclosure, matchingDisclosureResource(true, false))
        assertEquals(R.string.matching_openai_disclosure, matchingDisclosureResource(true, true))
        assertEquals(R.string.matching_shopper_pick_disclosure, matchingDisclosureResource(false, true, true))
        assertEquals(R.string.matching_openai_disclosure, matchingDisclosureResource(true, true, true))
    }

    @Test fun listing_sharing_requires_new_provider_specific_private_grant() {
        fun read(raw: String?, pick: Boolean, debug: Boolean = true, preview: Boolean = true,
                 public: Boolean = false) = GroceryIntentPreferences.resolveSelection(raw, debug, false, false,
            interpretedEnabled = true, publicOpenAiEnabled = public, shopperPreview = preview, shopperPick = pick)
        for (mode in listOf(GroceryIntentPreferences.Mode.GEMINI, GroceryIntentPreferences.Mode.OPENAI,
                GroceryIntentPreferences.Mode.DEEPSEEK)) {
            val old = GroceryIntentPreferences.encodeShopperChoice(mode)
            val fresh = GroceryIntentPreferences.encodeShopperChoice(mode, shopperPick = true)
            assertEquals("private|shopper-pick-v3|${mode.storedValue}", fresh)
            assertEquals(ShopperPreviewSession.CONSENT, (read(old, false) as GroceryIntentSelection.Enabled).shopperConsentVersion)
            assertEquals(GroceryIntentSelection.Unavailable, read(old, true))
            assertEquals(GroceryIntentSelection.Unavailable, read(fresh, false))
            assertEquals(GroceryIntentSelection.Unavailable, read(fresh, true, debug = false))
            assertEquals(GroceryIntentSelection.Unavailable, read(fresh, true, preview = false))
            assertEquals(GroceryIntentSelection.Unavailable, read(fresh, true, public = true))
            val actual = read(fresh, true) as GroceryIntentSelection.Enabled
            assertEquals(mode, actual.mode)
            assertEquals(ShopperPreviewSession.PICK_CONSENT, actual.shopperConsentVersion)
        }
        assertEquals(GroceryIntentSelection.Disabled, read(null, true))
        assertEquals(GroceryIntentSelection.Unavailable, read("private|shopper-pick-v3|auto", true))
    }

    @Test fun open_testing_requires_a_fresh_provider_specific_pick_grant() {
        fun read(raw: String?) = GroceryIntentPreferences.resolveSelection(
            raw, debug = false, v2Enabled = false, contextEnabled = false, interpretedEnabled = true,
            shopperPreview = true, shopperPick = true, openTesting = true,
        )
        assertEquals(GroceryIntentSelection.Disabled, read(null))
        assertEquals(GroceryIntentSelection.Disabled, read(GroceryIntentPreferences.Mode.OFF.storedValue))
        assertFalse(read("auto") is GroceryIntentSelection.Enabled)
        assertFalse(read(GroceryIntentPreferences.encodePublicOpenAiReceipt()) is GroceryIntentSelection.Enabled)
        for (mode in listOf(GroceryIntentPreferences.Mode.GEMINI, GroceryIntentPreferences.Mode.OPENAI,
                GroceryIntentPreferences.Mode.DEEPSEEK)) {
            for (old in listOf(
                "open-test|shopper-pick-v3|${mode.storedValue}",
                mode.storedValue,
                GroceryIntentPreferences.encodeInterpretedDevelopmentChoice(mode),
                GroceryIntentPreferences.encodeShopperChoice(mode),
                GroceryIntentPreferences.encodeShopperChoice(mode, shopperPick = true),
            )) assertFalse(old, read(old) is GroceryIntentSelection.Enabled)
            val grant = read(GroceryIntentPreferences.encodeOpenTestingChoice(mode)) as GroceryIntentSelection.Enabled
            assertEquals(mode, grant.mode)
            assertEquals(mode.storedValue, grant.provider.requestValue)
            assertEquals(GroceryIntentContract.INTERPRETED, grant.contract)
            assertTrue(grant.shopperPreview && grant.shopperPick)
            assertTrue(grant.shopperCart)
            assertEquals(ShopperPreviewSession.PICK_CONSENT, grant.shopperConsentVersion)
        }
    }

    @Test fun open_testing_grant_cannot_enable_review_in_another_build_or_contract() {
        val receipt = GroceryIntentPreferences.encodeOpenTestingChoice(GroceryIntentPreferences.Mode.OPENAI)
        fun read(debug: Boolean = false, interpreted: Boolean = true, public: Boolean = false,
                 preview: Boolean = true, pick: Boolean = true, serverOnly: Boolean = false,
                 openTesting: Boolean = true) = GroceryIntentPreferences.resolveSelection(
            receipt, debug, v2Enabled = false, contextEnabled = false, interpretedEnabled = interpreted,
            publicOpenAiEnabled = public, shopperPreview = preview, serverOnly = serverOnly,
            shopperPick = pick, openTesting = openTesting,
        )
        assertFalse(read(debug = true) is GroceryIntentSelection.Enabled)
        assertFalse(read(interpreted = false) is GroceryIntentSelection.Enabled)
        assertFalse(read(public = true) is GroceryIntentSelection.Enabled)
        assertFalse(read(preview = false) is GroceryIntentSelection.Enabled)
        assertFalse(read(pick = false) is GroceryIntentSelection.Enabled)
        assertFalse(read(serverOnly = true) is GroceryIntentSelection.Enabled)
        assertFalse(read(openTesting = false) is GroceryIntentSelection.Enabled)
    }

    @Test fun enrollment_code_matches_backend_fixture_and_rejects_short_identities() {
        val identity = ByteArray(32) { it.toByte() }
        assertEquals("a265e71ef5aa165961daf18f", SwiggyInstallationIdentity.enrollmentCode(identity))
        assertThrows(IllegalArgumentException::class.java) {
            SwiggyInstallationIdentity.enrollmentCode(identity.copyOf(31))
        }
    }

    @Test fun open_testing_routes_only_the_exact_hosted_shopper_preview_to_review_qa() {
        val hosted = "https://beta-backend-staging-kvuem5t7mq-el.a.run.app"
        val review = "https://basket-review-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        val path = ShopperPreviewSession.PATH
        assertEquals(review, shopperReviewBaseUrl(hosted, path, openTesting = true))
        assertEquals(hosted, shopperReviewBaseUrl(hosted, path, openTesting = false))
        for (other in listOf(StandardServerReview.PATH, "/swiggy/cart", "$path/", "$path?retry=true")) {
            assertEquals(hosted, shopperReviewBaseUrl(hosted, other, openTesting = true))
        }
        for (other in listOf("https://backend.example.invalid", "$hosted.example.invalid", "http://127.0.0.1:8080")) {
            assertEquals(other, shopperReviewBaseUrl(other, path, openTesting = true))
        }
    }

    @Test fun listing_sharing_response_cannot_be_rebound_to_text_only_or_another_provider() {
        val session = ShopperPreviewSession()
        fun begin(consent: String) = session.begin("rice", "home", "openai", consent, 3, 1)!!
        val textRequest = begin(ShopperPreviewSession.CONSENT)
        val pickRequest = begin(ShopperPreviewSession.PICK_CONSENT)
        val pickReply = suggestion(pickRequest.requestId, "rice", "check_product")
        assertTrue(runCatching { ShopperPreviewReceipt.decode(raw(pickRequest.requestId), pickRequest) }.isFailure)
        assertTrue(runCatching { ShopperPreviewReceipt.decode(pickReply.replace(pickRequest.requestId, textRequest.requestId), textRequest) }.isFailure)
        val invalidTextReply = suggestion(textRequest.requestId, "rice", "check_product")
            .replace(ShopperPreviewSession.PICK_CONSENT, ShopperPreviewSession.CONSENT)
        assertTrue(runCatching { ShopperPreviewReceipt.decode(invalidTextReply, textRequest) }.isFailure)
        assertFalse(session.take(pickRequest, "rice", "home", "openai", ShopperPreviewSession.CONSENT, 3, 2))
        assertFalse(session.take(begin(ShopperPreviewSession.PICK_CONSENT), "rice", "home", "gemini", ShopperPreviewSession.PICK_CONSENT, 3, 2))
        assertTrue(session.take(begin(ShopperPreviewSession.PICK_CONSENT), "rice", "home", "openai", ShopperPreviewSession.PICK_CONSENT, 3, 2))
    }

    @Test fun one_spoken_review_without_edit_or_cart_actions() {
        val request = ShopperPreviewSession().begin("rice", "home", "openai", ShopperPreviewSession.CONSENT, 3, 1)!!
        val reply = ShopperPreviewReceipt.decode(raw(request.requestId), request)
        var closed = false
        val screen = shopperPreviewScreen(reply, "Home") { closed = true }
        assertEquals("Done",screen.primary?.label)
        assertNull(screen.secondary)
        assertNull(screen.tertiary)
        assertTrue(screen.choices.isEmpty())
        assertEquals("Suggested", screen.rows.single().badge)
        assertTrue(screen.rows.all { it.action == null && it.changeField == null && it.reportField == null })
        val spoken = screen.standardReviewAnnouncement()
        assertTrue(listOf("Home", "Rice", "500 g", "2 ×", "Nothing has been added").all { it in spoken })
        screen.primary!!.onClick()
        assertTrue(closed)
    }

    @Test fun provider_failure_does_not_blame_the_list_or_retry() {
        val path = ShopperPreviewSession.PATH
        val body = """{"detail":{"reason":"intent_provider_unavailable","reconnectRequired":false}}"""
        assertFalse(SwiggyMcpClient.swiggyRetryable(path,503))
        assertFalse(SwiggyMcpClient.swiggyRetryable(path,429))
        assertEquals("Matching is temporarily unavailable. Your list is saved. Nothing was added.",
            SwiggyMcpClient.swiggyUserMessageForHttpCode(path,503,body))
    }

    @Test fun preview_receipt_rejects_invalid_quantity() {
        val r = ShopperPreviewSession().begin("rice", "home", "openai", ShopperPreviewSession.CONSENT, 3, 1)!!
        assertTrue(runCatching { ShopperPreviewReceipt.decode(raw(r.requestId, units = 0), r) }.isFailure)
    }

    @Test fun private_suggestions_show_actual_offer_and_reason_without_selection_or_actions() {
        val original = "two 600 g packs of basmati rice"
        val request = ShopperPreviewSession().begin(original, "home", "openai", ShopperPreviewSession.PICK_CONSENT, 3, 1)!!
        for ((reason, label, explanation) in listOf(
            Triple("check_product", "Check product", "doesn’t confirm all the product details"),
            Triple("closest_size", "Closest size", "a different pack size"),
            Triple("flavour_unconfirmed", "Possible option", "whether this milk is flavoured"),
        )) {
            val body = suggestion(request.requestId, original, reason)
            val receipt = ShopperPreviewReceipt.decode(body, request)
            val offer = receipt.rows.single().offer!!
            assertNull(offer.spin)
            assertNull(offer.sku)
            val screen = shopperPreviewScreen(receipt, "Home") {}
            val row = screen.rows.single()
            assertEquals(original, row.title)
            assertEquals("$label · Not selected", row.badge)
            assertTrue(row.detail!!.contains("Basmati Rice · 500 g · 2 × ₹43"))
            assertTrue(row.detail.contains(explanation))
            assertTrue(screen.message.startsWith("0 of 1 matched"))
            assertEquals("Done", screen.primary?.label)
            assertTrue(row.action == null && row.secondaryAction == null && row.inlinePackChoices.isEmpty())
            val spoken = screen.standardReviewAnnouncement()
            assertTrue(listOf(original, "Basmati Rice", "500 g", "2 × ₹43", label, explanation, "Not selected").all { it in spoken })
        }
    }

    @Test fun private_suggestions_reject_ids_wrong_shapes_and_wrong_status_reason_pairs() {
        val request = ShopperPreviewSession().begin("rice", "home", "openai", ShopperPreviewSession.PICK_CONSENT, 3, 1)!!
        fun rejects(body: String) = assertTrue(runCatching { ShopperPreviewReceipt.decode(body, request) }.isFailure)
        for (reason in listOf("check_product", "closest_size")) {
            val body = suggestion(request.requestId, request.words, reason)
            for (id in listOf("spinId", "skuId", "productId")) {
                rejects(body.replace("\"cartUnits\":2", "\"$id\":null,\"cartUnits\":2"))
            }
            rejects(body.replace("\"cartUnits\":2", "\"cartUnits\":\"2\""))
            rejects(body.replace("\"unitPricePaise\":4300", "\"unitPricePaise\":null"))
            rejects(body.replace("\"suggested\"", "\"selected\""))
            rejects(body.replace("\"suggested\"", "\"not_matched\""))
            rejects(body.replace("\"$reason\"", "\"matched\""))
            rejects(body.replace("\"$reason\"", "\"unknown_suggestion\""))
        }
    }

    private fun suggestion(id: String, source: String, reason: String) = raw(id)
        .replace(ShopperPreviewSession.CONSENT, ShopperPreviewSession.PICK_CONSENT)
        .replace("\"source\":\"rice\"", "\"source\":\"$source\"")
        .replace("\"status\":\"selected\",\"reason\":\"matched\"", "\"status\":\"suggested\",\"reason\":\"$reason\"")
        .replace("\"name\":\"Rice\"", "\"name\":\"Basmati Rice\"")
        .replace(",\"spinId\":\"spin-1\",\"skuId\":\"sku-1\"", "")
}
