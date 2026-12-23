package com.example.beta

import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.io.File

class SwiggyBasketReviewTest {
    private fun namedMetricFlight(named: Boolean = true, packet: Boolean = false,
                                  contract: String = SwiggyBasketReview.SCOPED_CONTRACT, edition: Boolean = false) =
        SwiggyServerBasketFlight(1, 1, "500 ml milk", "saved-home",
            GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.INTERPRETED, 1),
            1000, contract, packetReadings = packet, namedMetrics = named, editionMetrics = edition)

    private fun namedMetricWire(basis: String = "converted", units: Int = 1): String {
        val total = 4200 * units
        val option = """{"spinId":"s1","skuId":"sku1","name":"Toned Milk","variant":"500 ml","cartUnits":$units,
            "maxUnits":4,"unitPricePaise":4200,"linePricePaise":$total,"previouslyBought":false,"quantityMode":"target",
            "quantityBasis":"$basis"}"""
        return """{"contract_version":"swiggy-basket-review-v3","reviewId":"00000000-0000-4000-8000-000000000001",
            "addressId":"saved-home","instruction":"500 ml milk","provider":"openai","expiresInSeconds":90,"warnings":[],"disclosures":[],
            "complete":true,"coverageClear":true,"actionAllowed":false,"totalEstimatePaise":$total,
            "rows":[{"id":"row0","source":{"text":"500 ml milk","start_utf16":0,"end_utf16":11},
            "name":"500 ml milk","selected":$option,"choices":[$option],"reason":null,"requirements":[],"namedMetricSku":"sku1"}]}"""
    }

    @Test fun namedMetricReceiptIsStrictlyNegotiatedAndNeverCarriesActionAuthority() {
        val named = namedMetricFlight()
        val ordinary = namedMetricFlight(named = false)
        val packet = namedMetricFlight(named = false, packet = true)
        val wire = namedMetricWire()
        assertEquals("named-metric-v1", named.requestPayload()["previewChoices"])
        assertFalse("previewChoices" in ordinary.requestPayload())
        assertNull(ordinary.decodeResponse(wire)); assertNull(packet.decodeResponse(wire))
        assertNull(SwiggyBasketReview.parse(wire, named.instruction, named.addressId, "openai", named.contractVersion))
        val review = requireNotNull(named.decodeResponse(wire))
        assertEquals("sku1", review.rows.single().namedMetricSku)
        assertEquals(review.rows.single().selected?.skuId, review.rows.single().namedMetricSku)
        assertFalse(review.actionAllowed); assertNull(SwiggyCartReviewRequest.buildServer(review))
        assertTrue(SwiggyServerBasketBinding.responseMatches(named, review))
        assertFalse(SwiggyServerBasketBinding.responseMatches(ordinary, review))
        assertFalse(SwiggyServerBasketBinding.responseMatches(packet, review))
        val base = change(wire, "rows.0.namedMetricSku", null)
        assertNull(requireNotNull(named.decodeResponse(base)).rows.single().namedMetricSku)
        assertNotNull(ordinary.decodeResponse(base)); assertNotNull(packet.decodeResponse(base))
        assertThrows(IllegalArgumentException::class.java) { namedMetricFlight(packet = true) }
        assertThrows(IllegalArgumentException::class.java) { namedMetricFlight(contract = SwiggyBasketReview.CONTRACT) }
    }

    @Test fun malformedNamedMetricReceiptCannotFallBackToItsSelectedBaseOffer() {
        val named = namedMetricFlight()
        val good = namedMetricWire()
        val extra = JsonParser(encode(at(good,"rows.0.selected")).replace("sku1", "sku2").replace("s1", "s2")).parseStrict()
        val requirement = JsonParser("""{"id":"r7:11","kind":"seller","source":{"text":"milk","start_utf16":7,"end_utf16":11},
            "ingredient_predicates":[],"origin":"inline","elementId":null}""").parseStrict()
        for (bad in listOf(
            change(good, "rows.0.namedMetricSku", JsonValue.Str("sku2")),
            change(good, "rows.0.namedMetricSku", JsonValue.Null),
            change(good, "rows.0.namedMetricSku", JsonValue.Num("1")),
            change(good, "rows.0.choices", JsonValue.Arr(listOf(at(good, "rows.0.selected"), extra))),
            change(good, "rows.0.requirements", JsonValue.Arr(listOf(requirement))),
            change(good, "actionAllowed", JsonValue.Bool(true)),
            namedMetricWire(basis = "stated"), namedMetricWire(units = 2),
            good.replace("\"namedMetricSku\":\"sku1\"", "\"namedMetricSku\":\"sku1\",\"namedMetricSku\":\"sku1\""),
        )) assertNull(bad, named.decodeResponse(bad))
        val held = """{"id":"row0","source":{"text":"500 ml milk","start_utf16":0,"end_utf16":11},
            "name":"500 ml milk","selected":null,"choices":[],"reason":"held","requirements":[],"namedMetricSku":"sku1"}"""
        val heldWire = change(change(change(good, "rows.0", JsonParser(held).parseStrict()),
            "complete", JsonValue.Bool(false)), "totalEstimatePaise", JsonValue.Num("0"))
        assertNotNull(named.decodeResponse(change(heldWire, "rows.0.namedMetricSku", null)))
        assertNull(named.decodeResponse(heldWire))
    }

    private val editionFact = "sf1:" + "a".repeat(64)
    private fun editionMetricWire(basis: String = "converted", units: Int = 1) =
        change(change(namedMetricWire(basis, units), "rows.0.namedMetricSku", null), "rows.0.sellerFact",
            JsonValue.Str(editionFact))

    @Test fun editionMetricReceiptRequiresV2FlightAndKeepsV1Compatible() {
        val edition = namedMetricFlight(edition = true)
        val old = namedMetricFlight()
        val ordinary = namedMetricFlight(named = false)
        val packet = namedMetricFlight(named = false, packet = true)
        val wire = editionMetricWire()
        assertEquals("named-metric-v2", edition.requestPayload()["previewChoices"])
        assertEquals("named-metric-v1", old.requestPayload()["previewChoices"])
        assertThrows(IllegalArgumentException::class.java) { namedMetricFlight(named = false, edition = true) }
        assertThrows(IllegalArgumentException::class.java) { namedMetricFlight(packet = true, edition = true) }
        assertThrows(IllegalArgumentException::class.java) {
            namedMetricFlight(contract = SwiggyBasketReview.CONTRACT, edition = true)
        }
        val review = requireNotNull(edition.decodeResponse(wire))
        assertEquals(editionFact, review.rows.single().sellerFact)
        assertNull(review.rows.single().namedMetricSku)
        assertTrue(SwiggyServerBasketBinding.responseMatches(edition, review))
        assertFalse(review.actionAllowed)
        assertNull(SwiggyCartReviewRequest.buildServer(review))
        for (unnegotiated in listOf(old, ordinary, packet)) {
            assertNull(unnegotiated.decodeResponse(wire))
            assertFalse(SwiggyServerBasketBinding.responseMatches(unnegotiated, review))
        }
        val legacy = requireNotNull(edition.decodeResponse(namedMetricWire()))
        assertEquals("sku1", legacy.rows.single().namedMetricSku)
        assertNull(legacy.rows.single().sellerFact)
        assertTrue(SwiggyServerBasketBinding.responseMatches(old, legacy))
        assertNull(requireNotNull(edition.decodeResponse(change(wire, "rows.0.sellerFact", null))).rows.single().sellerFact)
    }

    @Test fun malformedOrConflictingEditionFactCannotFallBackToSelectedOffer() {
        val flight = namedMetricFlight(edition = true)
        val good = editionMetricWire()
        val extra = JsonParser(encode(at(good, "rows.0.selected")).replace("sku1", "sku2").replace("s1", "s2")).parseStrict()
        val requirement = JsonParser("""{"id":"r7:11","kind":"seller","source":{"text":"milk","start_utf16":7,"end_utf16":11},
            "ingredient_predicates":[],"origin":"inline","elementId":null}""").parseStrict()
        val held = change(change(change(change(change(good, "rows.0.selected", JsonValue.Null),
            "rows.0.choices", JsonValue.Arr(emptyList())), "rows.0.reason", JsonValue.Str("held")),
            "totalEstimatePaise", JsonValue.Num("0")), "complete", JsonValue.Bool(false))
        assertNotNull(flight.decodeResponse(change(held, "rows.0.sellerFact", null)))
        for (bad in listOf(
            change(good, "rows.0.sellerFact", JsonValue.Null),
            change(good, "rows.0.sellerFact", JsonValue.Num("1")),
            change(good, "rows.0.sellerFact", JsonValue.Str(editionFact.uppercase())),
            change(good, "rows.0.sellerFact", JsonValue.Str("sf1:" + "a".repeat(63))),
            change(good, "rows.0.sellerFact", JsonValue.Str("sf2:" + "a".repeat(64))),
            change(good, "rows.0.sellerFact", JsonValue.Str(editionFact + " ")),
            change(good, "rows.0.namedMetricSku", JsonValue.Str("sku1")),
            change(good, "rows.0.packetReading", JsonValue.Null),
            change(good, "rows.0.choices", JsonValue.Arr(listOf(at(good, "rows.0.selected"), extra))),
            change(good, "rows.0.requirements", JsonValue.Arr(listOf(requirement))),
            change(good, "rows.0.reason", JsonValue.Str("held")),
            change(good, "actionAllowed", JsonValue.Bool(true)),
            good.replace("\"sellerFact\":\"$editionFact\"", "\"sellerFact\":\"$editionFact\",\"sellerFact\":\"$editionFact\""),
            editionMetricWire(basis = "stated"), editionMetricWire(units = 2), held,
        )) assertNull(bad, flight.decodeResponse(bad))
    }

    private val inlineSellerRequirement = JsonParser("""{"id":"r7:11","kind":"seller","source":
        {"text":"milk","start_utf16":7,"end_utf16":11},"ingredient_predicates":[],"origin":"inline","elementId":null}""").parseStrict()

    private fun heldChoiceWire(): String {
        val selected = change(namedMetricWire(), "rows.0.namedMetricSku", null)
        val held = change(change(change(change(change(selected, "rows.0.selected", JsonValue.Null),
            "rows.0.choices", JsonValue.Arr(emptyList())), "rows.0.reason", JsonValue.Str("held")),
            "totalEstimatePaise", JsonValue.Num("0")), "complete", JsonValue.Bool(false))
        return change(change(held, "rows.0.requirements", JsonValue.Arr(listOf(inlineSellerRequirement))),
            "rows.0.heldChoiceFact", JsonValue.Str(editionFact))
    }

    @Test fun heldChoiceFactNeedsEditionFlightAndDoesNotSelectOrPriceARow() {
        val edition = namedMetricFlight(edition = true)
        val wire = heldChoiceWire()
        val review = requireNotNull(edition.decodeResponse(wire))
        val row = review.rows.single()
        assertEquals(editionFact, row.heldChoiceFact)
        assertEquals("held", row.reason)
        assertNull(row.sellerFact)
        assertNull(row.namedMetricSku)
        assertNull(row.packetReading)
        assertNull(row.selected)
        assertTrue(row.choices.isEmpty())
        assertEquals(0L, review.totalEstimatePaise)
        assertFalse(review.complete)
        assertFalse(review.actionAllowed)
        assertNull(SwiggyCartReviewRequest.buildServer(review))
        assertTrue(SwiggyServerBasketBinding.responseMatches(edition, review))
        for (old in listOf(namedMetricFlight(), namedMetricFlight(named = false),
            namedMetricFlight(named = false, packet = true))) {
            assertNull(old.decodeResponse(wire))
            assertFalse(SwiggyServerBasketBinding.responseMatches(old, review))
            assertNotNull(old.decodeResponse(change(wire, "rows.0.heldChoiceFact", null)))
        }
    }

    @Test fun heldChoiceFactRejectsSelectionsOtherSidecarsAndUnownedOrNonSellerRequirements() {
        val edition = namedMetricFlight(edition = true)
        val good = heldChoiceWire()
        val selected = change(namedMetricWire(), "rows.0.namedMetricSku", null)
        val ingredient = change(change(good, "rows.0.requirements.0.kind", JsonValue.Str("ingredient")),
            "rows.0.requirements.0.ingredient_predicates", JsonParser("""[{"operator":"no_addition","operand":"milk"}]""").parseStrict())
        val unrelated = JsonParser("""{"id":"r13:18","kind":"seller","source":
            {"text":"fresh","start_utf16":13,"end_utf16":18},"ingredient_predicates":[],"origin":"inline","elementId":null}""").parseStrict()
        val text = "500 ml milk; fresh"
        val other = SwiggyServerBasketFlight(1, 1, text, "saved-home", edition.selection, 1000,
            SwiggyBasketReview.SCOPED_CONTRACT, namedMetrics = true, editionMetrics = true)
        assertNull(other.decodeResponse(change(change(good, "instruction", JsonValue.Str(text)),
            "rows.0.requirements", JsonValue.Arr(listOf(unrelated)))))
        for (bad in listOf(
            change(selected, "rows.0.heldChoiceFact", JsonValue.Str(editionFact)),
            change(good, "rows.0.choices", at(selected, "rows.0.choices")),
            change(good, "rows.0.reason", JsonValue.Str("needs_clarification")),
            change(good, "rows.0.heldChoiceFact", JsonValue.Str("sf1:" + "A".repeat(64))),
            change(good, "rows.0.heldChoiceFact", JsonValue.Null),
            change(good, "rows.0.unknown", JsonValue.Bool(true)),
            change(good, "rows.0.sellerFact", JsonValue.Str(editionFact)),
            change(good, "rows.0.namedMetricSku", JsonValue.Str("sku1")),
            change(good, "rows.0.packetReading", JsonValue.Null),
            change(good, "rows.0.requirements", JsonValue.Arr(emptyList())),
            change(good, "rows.0.requirements.0.elementId", JsonValue.Str("unrelated")),
            change(good, "rows.0.requirements.0.origin", JsonValue.Str("context")),
            change(good, "rows.0.requirements.0.source.start_utf16", JsonValue.Num("6")),
            change(good, "rows.0.requirements.0.kind", JsonValue.Str("unsupported")),
            ingredient,
        )) assertNull(bad, edition.decodeResponse(bad))
    }

    private fun packetReceipt(clause: String = "2 brown sugar packs", units: Int = 2): String {
        val span = """{"text":"$clause","start_utf16":0,"end_utf16":${clause.length}}"""
        return """{"contract_version":"swiggy-basket-review-v3","reviewId":"00000000-0000-4000-8000-000000000001",
            "addressId":"saved-home","instruction":"$clause","provider":"openai","expiresInSeconds":90,
            "coverageClear":true,"complete":false,"actionAllowed":false,"totalEstimatePaise":0,"warnings":[],"disclosures":[],
            "rows":[{"id":"row0","source":$span,"name":"$clause","selected":null,"choices":[],"reason":"held","requirements":[],
            "packetReading":{"rowId":"row0","source":$span,"spinId":"s1","skuId":"sku1","name":"Brown Sugar","variant":"500 g",
            "listingUnits":$units,"maxUnits":4,"unitPricePaise":3300,"linePricePaise":${3300*units}}}]}"""
    }

    @Test fun packetReadingIsASeparateOptInDisplayOnlyFact() {
        fun flight(text: String, opt: Boolean, contract: String = SwiggyBasketReview.SCOPED_CONTRACT) =
            SwiggyServerBasketFlight(1, 1, text, "saved-home",
                GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.INTERPRETED, 1),
                1000, contract, packetReadings = opt)
        for ((clause, qty) in listOf("2 brown sugar packs" to 2, "one brown sugar packet" to 1)) {
            val off = flight(clause, false)
            val on = flight(clause, true)
            val wire = packetReceipt(clause, qty)
            assertFalse("previewChoices" in off.requestPayload())
            assertEquals("packet-reading-v1", on.requestPayload()["previewChoices"])
            assertNull(off.decodeResponse(wire))
            val review = requireNotNull(on.decodeResponse(wire))
            val row = review.rows.single()
            assertEquals(qty, row.packetReading?.listingUnits)
            assertEquals(row.source, row.packetReading?.source)
            assertNull(row.selected)
            assertTrue(row.choices.isEmpty())
            assertEquals(0L, review.totalEstimatePaise)
            assertFalse(review.complete)
            assertFalse(review.actionAllowed)
            assertTrue(review.requiresAcknowledgement)
            assertNull(SwiggyCartReviewRequest.buildServer(review))
            assertFalse(SwiggyServerBasketBinding.responseMatches(off, review))
            assertTrue(SwiggyServerBasketBinding.responseMatches(on, review))
            val old = change(wire, "rows.0.packetReading", null)
            assertNotNull(on.decodeResponse(old))
            assertNotNull(off.decodeResponse(old))
        }
        assertThrows(IllegalArgumentException::class.java) { flight("one sugar packet", true, SwiggyBasketReview.CONTRACT) }
    }

    @Test fun packetReadingCannotBorrowMerchandiseQuantityScopeOrASelectedPrice() {
        fun read(body: String) = SwiggyBasketReview.parse(body, (at(body, "instruction") as JsonValue.Str).value,
            "saved-home", "openai", SwiggyBasketReview.SCOPED_CONTRACT, packetReadings = true)
        val wire = packetReceipt()
        val p = "rows.0.packetReading"
        for ((path, value) in listOf(
            "$p.rowId" to JsonValue.Str("row1"), "$p.name" to JsonValue.Str("Sugar"),
            "$p.variant" to JsonValue.Str(""), "$p.maxUnits" to JsonValue.Num("1"),
            "$p.linePricePaise" to JsonValue.Num("3300"), "$p.extra" to JsonValue.Bool(false),
            "$p.source.end_utf16" to JsonValue.Num("8"), "$p.source.text" to JsonValue.Str("sugar"),
            "rows.0.reason" to JsonValue.Str("search_unavailable"), "totalEstimatePaise" to JsonValue.Num("6600"),
            "complete" to JsonValue.Bool(true), "actionAllowed" to JsonValue.Bool(true),
            "warnings" to JsonValue.Arr(listOf(JsonValue.Str("page_incomplete")))
        )) assertNull(path, read(change(wire, path, value)))
        for ((source, n) in listOf("2 brown sugar packs" to 1, "2 brown sugar packs if cheap" to 2,
            "2 brown sugar packs." to 2, "2 brown sugar 4 packs" to 2)) assertNull(source, read(packetReceipt(source, n)))
        val withCondition = change(wire, "disclosures", JsonParser("""[{"id":"e0","kind":"background",
            "source":{"text":"brown sugar","start_utf16":2,"end_utf16":13},"disposition":"neutral","rowIds":[]}]""").parseStrict())
        assertNull(read(withCondition))
    }

    private fun packetSiblingReceipt(gap: String, duplicate: Boolean): String {
        val wire = packetReceipt()
        val clause = "2 brown sugar packs"
        val item = at(wire, "rows.0")
        val skuPrice = """{"spinId":"sibling","skuId":"sibling-sku","name":"Milk","variant":"500 ml",
            "cartUnits":1,"maxUnits":4,"unitPricePaise":2600,"linePricePaise":2600,"previouslyBought":false,
            "quantityMode":"target","quantityBasis":"default_one"}"""
            val text = clause + gap + "milk"
            val span = """{"text":"milk","start_utf16":${text.length-4},"end_utf16":${text.length}}"""
            val offer = if (duplicate) skuPrice.replace("sibling-sku", "sku1") else skuPrice
            val second = JsonParser("""{"id":"row1","name":"milk","source":$span,"selected":$offer,
                "choices":[$offer],"reason":null,"requirements":[]}""").parseStrict()
            val delta = """{"id":"e0","kind":"uncovered","source":{"text":"$gap","start_utf16":${clause.length},
                "end_utf16":${clause.length + gap.length}},"disposition":"neutral","rowIds":[]}"""
            var result = change(wire, "instruction", JsonValue.Str(text))
            result = change(result, "rows", JsonValue.Arr(listOf(item, second)))
            result = change(result, "totalEstimatePaise", JsonValue.Num("2600"))
            return change(result, "disclosures", JsonValue.Arr(listOf(JsonParser(delta).parseStrict())))
    }

    @Test fun packetReadingCannotReuseASiblingSkuOrHideASharedConditionInASupposedNeutralGap() {
        fun read(body: String) = SwiggyBasketReview.parse(body, (at(body, "instruction") as JsonValue.Str).value,
            "saved-home", "openai", SwiggyBasketReview.SCOPED_CONTRACT, packetReadings = true)
        val valid = requireNotNull(read(packetSiblingReceipt(" and ", false)))
        assertEquals(2600L, valid.totalEstimatePaise)
        assertNull(valid.rows.first().selected)
        assertNotNull(valid.rows.first().packetReading)
        assertNull(read(packetSiblingReceipt(" and ", true)))
        assertNull(read(packetSiblingReceipt(" only if cheap and ", false)))
    }

    @Test fun packetReadingFlightDiscardsAllReadingsButNeverRepairsAnInvalidBase() {
        val good = packetSiblingReceipt(" and ", false)
        fun flight(body: String, use: Boolean, v: String = SwiggyBasketReview.SCOPED_CONTRACT) =
            SwiggyServerBasketFlight(1, 1, (at(body,"instruction") as JsonValue.Str).value, "saved-home",
                GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.INTERPRETED, 1),
                1000, v, packetReadings = use)
        val baseline = requireNotNull(flight(good, false).decodeResponse(change(good, "rows.0.packetReading", null)))
        val badQuantity = change(good, "rows.0.packetReading.listingUnits", JsonValue.Num("3"))
        for (body in listOf(badQuantity, change(good, "rows.0.packetReading.variant", JsonValue.Str("")),
            change(good, "rows.0.packetReading.variant", JsonValue.Str("\uD800")),
            packetSiblingReceipt(" only if cheap and ", false),
            // A second reading on the *selected* row is invalid. Do not retain the first, otherwise-valid one.
            change(good, "rows.1.packetReading", at(good, "rows.0.packetReading")))) {
            val f = flight(body, true)
            assertNull(SwiggyBasketReview.parse(body,f.instruction,f.addressId,"openai",f.contractVersion,packetReadings = true))
            assertNull(flight(body, false).decodeResponse(body))
            val recovered = requireNotNull(f.decodeResponse(body))
            assertEquals(f.instruction, recovered.instruction)
            assertTrue(recovered.rows.all { it.packetReading == null })
            assertNull(recovered.rows[0].selected)
            assertEquals(baseline.rows[1].selected, recovered.rows[1].selected)
            assertEquals(baseline.totalEstimatePaise, recovered.totalEstimatePaise)
            assertEquals(baseline.complete, recovered.complete)
            assertFalse(recovered.actionAllowed)
            assertNull(SwiggyCartReviewRequest.buildServer(recovered))
        }
        for (badBase in listOf(change(badQuantity, "rows.1.selected.linePricePaise",JsonValue.Num("1")),
            change(badQuantity, "rows.0.added",JsonValue.Bool(false)),
            change(badQuantity, "rows.1.choices.0.packetReading",JsonValue.Null),
            change(badQuantity, "actionAllowed",JsonValue.Bool(true)),
            change(badQuantity, "totalEstimatePaise",JsonValue.Num("0")))) {
            assertNull(flight(badBase, true).decodeResponse(badBase))
        }
        var v2 = change(badQuantity,"contract_version",JsonValue.Str(SwiggyBasketReview.CONTRACT))
        for (i in 0..1) v2 = change(v2,"rows.$i.requirements",null)
        assertNull(flight(v2,false,SwiggyBasketReview.CONTRACT).decodeResponse(v2))
    }

    @Test fun packetReadingBindsTheCompleteCountAndMerchandiseAcrossOrdinarySpaces() {
        fun read(body: String) = SwiggyBasketReview.parse(body, (at(body, "instruction") as JsonValue.Str).value,
            "saved-home","openai", SwiggyBasketReview.SCOPED_CONTRACT,packetReadings = true)
        for (source in listOf("2  brown sugar  packs","two  brown  sugar  packets")) {
            assertEquals(2,requireNotNull(read(packetReceipt(source))).rows.single().packetReading?.listingUnits)
            assertNull(read(change(packetReceipt(source), "rows.0.packetReading.name", JsonValue.Str("Sugar"))))
            assertNull(read(packetReceipt(source,1)))
        }
    }

    @Test fun packetReadingKeepsBothOriginalSourceSpansWithACompleteCourtesyTailOnly() {
        val first = """{"start_utf16":0,"end_utf16":23,"text":"Two packs of chai patti"}"""
        val second = """{"start_utf16":28,"end_utf16":44,"text":"one sugar packet"}"""
        fun read(tail: String): SwiggyBasketReview? {
            val original = "Two packs of chai patti and one sugar packet$tail"
            val wire = """{"contract_version":"swiggy-basket-review-v3","reviewId":"00000000-0000-4000-8000-000000000001",
                "addressId":"saved-home","instruction":"$original","provider":"openai","expiresInSeconds":90,"coverageClear":true,
                "complete":false,"actionAllowed":false,"totalEstimatePaise":0,"warnings":[],"disclosures":[
                {"id":"e0","kind":"uncovered","source":{"start_utf16":23,"end_utf16":28,"text":" and "},"disposition":"neutral","rowIds":[]},
                {"id":"e1","kind":"uncovered","source":{"start_utf16":44,"end_utf16":${original.length},"text":"$tail"},"disposition":"neutral","rowIds":[]}],
                "rows":[{"id":"row0","source":$first,"name":"Two packs of chai patti","selected":null,"choices":[],"reason":"held","requirements":[]},
                {"id":"row1","source":$second,"name":"one sugar packet","selected":null,"choices":[],"reason":"held","requirements":[],
                "packetReading":{"rowId":"row1","source":$second,"spinId":"s1","skuId":"sku1","name":"Sugar","variant":"1 kg",
                "listingUnits":1,"maxUnits":4,"unitPricePaise":4700,"linePricePaise":4700}}]}"""
            return SwiggyBasketReview.parse(wire, original, "saved-home", "openai", SwiggyBasketReview.SCOPED_CONTRACT,
                packetReadings = true)
        }
        val review = requireNotNull(read(", please."))
        assertEquals(listOf(SwiggyBasketReview.Source("Two packs of chai patti", 0, 23),
            SwiggyBasketReview.Source("one sugar packet", 28, 44)), review.rows.map { it.source })
        assertEquals(review.rows.last().source, review.rows.last().packetReading?.source)
        assertTrue(review.rows.all { it.selected == null })
        assertEquals(0L, review.totalEstimatePaise)
        assertNull(SwiggyCartReviewRequest.buildServer(review))
        assertNull(read(", please only if cheap."))
    }

    @Test fun genuineMetricPreviewReceiptsShowOnlyThePricedLinesAndNeverAuthorizeACart() {
        val fixture = "scripts/fixtures/nov20_owned_metric_android_receipts.json"
        val cases = (at(listOf(File(fixture), File("../$fixture")).first { it.isFile }.readText(), "cases") as JsonValue.Arr).items
        val expected = mapOf("P07" to "Poha", "scale-only-net" to "500 g kitchen scale", "mix-yield" to "500 g mix")
        assertEquals(expected.keys, cases.map { ((it as JsonValue.Obj).members.getValue("id") as JsonValue.Str).value }.toSet())
        for (record in cases) {
            val values = (record as JsonValue.Obj).members
            val id = (values.getValue("id") as JsonValue.Str).value
            val wire = encode(values.getValue("receipt"))
            val source = (at(wire, "instruction") as JsonValue.Str).value
            fun decode(body: String, original: String = source, address: String = "synthetic-home") =
                SwiggyBasketReview.parse(body, original, address, "deepseek", expectedContract = SwiggyBasketReview.SCOPED_CONTRACT)
            val review = requireNotNull(decode(wire))
            val full = id == "P07"
            assertEquals(full, review.complete)
            assertEquals(if (full) 16_300L else 11_800L, review.totalEstimatePaise)
            assertEquals(if (full) "Verified item subtotal: ₹163. Items still to review: 0."
                else "Verified item subtotal: ₹118. Items still to review: 1.", swiggyScopedPreviewSubtotal(review))
            assertFalse(review.actionAllowed)
            assertNull(SwiggyCartReviewRequest.buildServer(review))
            val rows = swiggyServerBasketRows(review, null, null) {}
            assertEquals(listOf(expected.getValue(id), "Black Pepper", "Dish Soap"), rows.map { it.title })
            val prices = listOf(if (full) 45 else null, 57, 61)
            rows.zip(prices).forEach { (row, price) ->
                val detail = row.detail.orEmpty()
                if (price == null) {
                    assertEquals("Not added", row.badge)
                    assertFalse(detail.contains("₹"))
                } else {
                    assertTrue("$id/${row.title}: missing selected pack and line price",
                        detail.contains("₹$price each · ₹$price for 1"))
                }
            }
            assertNull(decode(change(wire, "rows.1.selected.linePricePaise", JsonValue.Num("5701"))))
            assertNull(decode(change(wire, "totalEstimatePaise", JsonValue.Num("0"))))
            assertNull(decode(change(wire, "actionAllowed", JsonValue.Bool(true))))
            assertNull(decode(wire, original = "$source edited"))
            assertNull(decode(wire, address = "synthetic-other"))
        }
    }

    @Test fun savedPrivateResponsesReceiptsPreserveHeldRowsWithoutGrantingCartAuthority() {
        // Compatibility evidence only: these are SPENT synthetic model outcomes,
        // including failed baskets, not product-matching gold or live-phone proof.
        val path = listOf(File("../scripts/fixtures/nov18_responses_android_receipts.json"),
            File("scripts/fixtures/nov18_responses_android_receipts.json")).first { it.isFile }
        val cases = (at(path.readText(), "cases") as JsonValue.Arr).items
        assertEquals(5, cases.size)
        for (value in cases) {
            val case = (value as JsonValue.Obj).members
            val id = (case.getValue("id") as JsonValue.Str).value
            val wire = encode(case.getValue("receipt"))
            val source = (at(wire, "instruction") as JsonValue.Str).value
            val review = SwiggyBasketReview.parse(wire, source, "synthetic-home", "deepseek",
                expectedContract = SwiggyBasketReview.SCOPED_CONTRACT)
            assertNotNull(id, review)
            val parsed = requireNotNull(review)
            assertEquals(id, (case.getValue("expectedRows") as JsonValue.Num).raw.toInt(), parsed.rows.size)
            assertEquals(id, (case.getValue("expectedSelected") as JsonValue.Num).raw.toInt(),
                parsed.rows.count { it.selected != null })
            assertEquals(id, (case.getValue("expectedComplete") as JsonValue.Bool).value, parsed.complete)
            val savedRows = (at(wire, "rows") as JsonValue.Arr).items
            parsed.rows.zip(savedRows).forEach { (row, saved) ->
                val original = (saved as JsonValue.Obj).members
                assertEquals(id, (original.getValue("id") as JsonValue.Str).value, row.id)
                val sourceFields = (original.getValue("source") as JsonValue.Obj).members
                assertEquals(id, (sourceFields.getValue("text") as JsonValue.Str).value, row.source.text)
                assertEquals(id, (sourceFields.getValue("start_utf16") as JsonValue.Num).raw.toInt(), row.source.startUtf16)
                assertEquals(id, (sourceFields.getValue("end_utf16") as JsonValue.Num).raw.toInt(), row.source.endUtf16)
                val selected = original.getValue("selected")
                assertEquals(id, selected == JsonValue.Null, row.selected == null)
                if (selected is JsonValue.Obj) {
                    assertEquals(id, (selected.members.getValue("skuId") as JsonValue.Str).value, row.selected!!.skuId)
                    assertEquals(id, (selected.members.getValue("cartUnits") as JsonValue.Num).raw.toInt(), row.selected.cartUnits)
                }
            }
            assertEquals(id, parsed.rows.sumOf { it.selected?.linePricePaise ?: 0L }, parsed.totalEstimatePaise)
            assertFalse(id, parsed.actionAllowed)
            if (parsed.rows.any { it.selected == null }) assertTrue(id, parsed.requiresAcknowledgement)
            assertNull(id, SwiggyCartReviewRequest.buildServer(parsed))
            assertNull(id, SwiggyBasketReview.parse(wire, source, "other-address", "deepseek",
                expectedContract = SwiggyBasketReview.SCOPED_CONTRACT))
            assertNull(id, SwiggyBasketReview.parse(wire, source, "synthetic-home", "openai",
                expectedContract = SwiggyBasketReview.SCOPED_CONTRACT))
        }
    }

    private fun scopedWire(): String {
        val path = listOf(File("../scripts/fixtures/nov16_basket_scope_v3.json"),
            File("scripts/fixtures/nov16_basket_scope_v3.json")).first { it.isFile }
        return encode(JsonParser(path.readText()).parseStrict())
    }

    @Test fun actualBackendEnvelopesRetainResidualsAndHeldOwnersAcrossTheAndroidBoundary() {
        val path = listOf(File("../scripts/fixtures/nov19_scope_envelope_receipts.json"),
            File("scripts/fixtures/nov19_scope_envelope_receipts.json")).first { it.isFile }
        val root = (JsonParser(path.readText()).parseStrict() as JsonValue.Obj).members
        assertEquals("nov19-scope-envelope-receipts-v1", (root.getValue("schema") as JsonValue.Str).value)
        for (value in (root.getValue("cases") as JsonValue.Arr).items) {
            val case = (value as JsonValue.Obj).members
            val id = (case.getValue("id") as JsonValue.Str).value
            val wire = encode(case.getValue("receipt"))
            val instruction = (at(wire, "instruction") as JsonValue.Str).value
            val review = requireNotNull(SwiggyBasketReview.parse(wire, instruction, "saved-home", "openai",
                expectedContract = SwiggyBasketReview.SCOPED_CONTRACT))
            val complete = (case.getValue("expectedComplete") as JsonValue.Bool).value
            assertEquals(id, (case.getValue("expectedRows") as JsonValue.Num).raw.toInt(), review.rows.size)
            assertEquals(id, (case.getValue("expectedSelected") as JsonValue.Num).raw.toInt(),
                review.rows.count { it.selected != null })
            assertEquals(id, complete, review.complete)
            assertEquals(id, complete, review.coverageClear)
            assertEquals(id, instruction, review.instruction)
            assertTrue(id, review.disclosures.any { it.kind == "uncovered" && "must be" in it.source.text })
            val shared = review.disclosures.single { it.kind == "row_restriction" }
            assertTrue(id, shared.source.text.startsWith("The "))
            assertEquals(id, "milk and bread", requireNotNull(shared.scope).anchor.text)
            assertEquals(id, listOf("row0", "row1"), shared.rowIds)
            if (!complete) {
                val residual = review.disclosures.single { it.kind == "uncovered" && it.disposition == "unknown" }
                assertEquals(id, listOf("row0", "row1", "row2"), residual.rowIds)
                assertTrue(id, review.rows.all { it.selected == null })
                assertEquals(id, 0L, review.totalEstimatePaise)
            } else {
                assertEquals(id, 2, requireNotNull(review.rows.first().selected).cartUnits)
            }
            assertFalse(id, review.actionAllowed)
            assertNull(id, SwiggyCartReviewRequest.buildServer(review))
        }
    }

    private fun at(json: String, path: String): JsonValue = path.split('.').fold(JsonParser(json).parseStrict()) { node, key ->
        when (node) {
            is JsonValue.Obj -> node.members.getValue(key)
            is JsonValue.Arr -> node.items[key.toInt()]
            else -> error("Invalid fixture path")
        }
    }

    private fun change(json: String, path: String, replacement: JsonValue?): String {
        fun visit(node: JsonValue, keys: List<String>): JsonValue {
            val key = keys.first()
            return when (node) {
                is JsonValue.Obj -> {
                    val members = node.members.toMutableMap()
                    if (keys.size == 1) {
                        if (replacement == null) members.remove(key) else members[key] = replacement
                    } else members[key] = visit(members.getValue(key), keys.drop(1))
                    JsonValue.Obj(members)
                }
                is JsonValue.Arr -> {
                    val items = node.items.toMutableList()
                    val index = key.toInt()
                    if (keys.size == 1) {
                        if (replacement == null) items.removeAt(index) else items[index] = replacement
                    } else items[index] = visit(items[index], keys.drop(1))
                    JsonValue.Arr(items)
                }
                else -> error("Invalid fixture path")
            }
        }
        return encode(visit(JsonParser(json).parseStrict(), path.split('.')))
    }

    private fun readScoped(json: String = scopedWire(), contract: String = SwiggyBasketReview.SCOPED_CONTRACT): SwiggyBasketReview? =
        SwiggyBasketReview.parse(json, (at(json, "instruction") as JsonValue.Str).value,
            "saved-home", "openai", expectedContract = contract)

    private fun holdScoped(json: String, index: Int): String {
        val previous = at(json, "rows.$index.selected.linePricePaise") as JsonValue.Num
        val total = at(json, "totalEstimatePaise") as JsonValue.Num
        var result = change(json, "rows.$index.selected", JsonValue.Null)
        result = change(result, "rows.$index.choices", JsonValue.Arr(emptyList()))
        result = change(result, "rows.$index.reason", JsonValue.Str("held"))
        result = change(result, "complete", JsonValue.Bool(false))
        return change(result, "totalEstimatePaise", JsonValue.Num((total.raw.toLong() - previous.raw.toLong()).toString()))
    }

    private fun sharedScoped(): String {
        var result = scopedWire().replace("milk low fat", "both low fat")
        result = change(result, "disclosures.0.scope.anchor.text", JsonValue.Str("both"))
        result = change(result, "disclosures.0.rowIds", JsonValue.Arr(listOf(JsonValue.Str("row0"), JsonValue.Str("row1"))))
        result = change(result, "rows.1.requirements", at(result, "rows.0.requirements"))
        return result
    }

    @Test fun scopeVersionRequiresExplicitNegotiationAndDoesNotDowngrade() {
        val wire = scopedWire()
        val instruction = (at(wire, "instruction") as JsonValue.Str).value
        assertNull(SwiggyBasketReview.parse(wire, instruction, "saved-home", "openai"))
        assertNotNull(readScoped())
        assertNull(readScoped(contract = "unknown"))
        assertNull(readScoped(contract = SwiggyBasketReview.CONTRACT))
        assertNull(readScoped(wire.replace("swiggy-basket-review-v3", "swiggy-basket-review-v2")))
        assertNotNull(read())
    }

    @Test fun uncoveredSeparatorsUseTheSharedCodePointContractWithoutHidingWords() {
        val path = listOf(File("../scripts/fixtures/nov17_basket_separator_contract.json"),
            File("scripts/fixtures/nov17_basket_separator_contract.json")).first { it.isFile }
        val contract = JsonParser(path.readText()).parseStrict() as JsonValue.Obj
        val base = scopedWire()
        val instruction = (at(base, "instruction") as JsonValue.Str).value
        for (value in (contract.members.getValue("cases") as JsonValue.Arr).items) {
            val case = value as JsonValue.Obj
            val name = (case.members.getValue("name") as JsonValue.Str).value
            val gap = (case.members.getValue("text") as JsonValue.Str).value
            val expected = (case.members.getValue("droppable") as JsonValue.Bool).value
            val wire = change(base, "instruction", JsonValue.Str(instruction + gap))
            assertEquals(name, expected, readScoped(wire) != null)
        }
    }

    @Test fun actualBackendScopeReceiptPreservesExactRequirementOwnership() {
        val review = requireNotNull(readScoped())
        assertEquals(SwiggyBasketReview.SCOPED_CONTRACT, review.contractVersion)
        assertFalse(review.actionAllowed)
        assertTrue(review.complete)
        assertEquals(9400L, review.totalEstimatePaise)
        assertEquals(listOf(2, 1), review.rows.map { it.selected!!.cartUnits })
        assertTrue(review.rows[1].requirements.isEmpty())
        val attached = review.rows[0].requirements.single()
        val scope = review.disclosures.first().scope!!
        assertEquals("context", attached.origin)
        assertEquals("c0", attached.elementId)
        assertEquals(scope.requirements.single(), attached.requirement)
        assertEquals("low fat", attached.requirement.source.text)
        assertFalse(attached.toString().contains("low fat"))
        assertFalse(scope.toString().contains("low fat"))
        assertThrows(UnsupportedOperationException::class.java) { (review.rows[0].requirements as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (scope.requirements as MutableList<*>).clear() }
    }

    @Test fun scopedReceiptCannotEnterUnqualifiedCurrentUiOrCartRequest() {
        val review = requireNotNull(readScoped())
        val flight = SwiggyServerBasketFlight(1, 1, review.instruction, review.addressId,
            GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.INTERPRETED), 1000)
        assertFalse(SwiggyServerBasketBinding.responseMatches(flight, review))
        assertNull(SwiggyCartReviewRequest.buildServer(review))
        assertNotNull(SwiggyCartReviewRequest.buildServer(requireNotNull(read())))
    }

    @Test fun scopedAttachmentsCannotDisappearDuplicateOrMoveToAnotherOwner() {
        val wire = scopedWire()
        val attached = at(wire, "rows.0.requirements.0")
        val cases = listOf(
            change(wire, "rows.0.requirements", JsonValue.Arr(emptyList())),
            change(wire, "rows.0.requirements", JsonValue.Arr(listOf(attached, attached))),
            change(wire, "rows.1.requirements", JsonValue.Arr(listOf(attached))),
            change(wire, "rows.0.requirements.0.elementId", JsonValue.Str("missing")),
            change(wire, "rows.0.requirements.0.origin", JsonValue.Str("inline")),
            change(wire, "rows.0.requirements.0.id", JsonValue.Str("r26:32")),
            change(wire, "disclosures.0.rowIds", JsonValue.Arr(emptyList())),
            change(wire, "disclosures.0.rowIds", JsonValue.Arr(listOf(JsonValue.Str("row1")))),
            change(wire, "disclosures.0.scope.requirements", JsonValue.Arr(emptyList())),
            change(wire, "disclosures.0.scope", null),
            change(wire, "disclosures.0.kind", JsonValue.Str("background")),
            change(wire, "rows.0.requirements.0.extra", JsonValue.Bool(true)),
            change(wire, "disclosures.0.scope.applied", JsonValue.Str("true")),
        )
        cases.forEachIndexed { index, json -> assertNull("Scope mutation $index accepted", readScoped(json)) }
    }

    @Test fun detachedScopeAnchorAndQuotesMustBeExactAndContained() {
        val wire = scopedWire()
        val cases = listOf(
            change(wire, "disclosures.0.scope.anchor", at(wire, "rows.0.source")),
            change(wire, "disclosures.0.scope.anchor.text", JsonValue.Str("bread")),
            change(wire, "disclosures.0.scope.anchor.start_utf16", JsonValue.Num("22")),
            change(wire, "disclosures.0.source", at(wire, "rows.0.source")),
            change(wire, "rows.0.requirements.0.source.text", JsonValue.Str("fat free")),
            change(wire, "rows.0.requirements.0.source.end_utf16", JsonValue.Num("32")),
        )
        cases.forEachIndexed { index, json -> assertNull("Quote mutation $index accepted", readScoped(json)) }
    }

    @Test fun removingBothSidesOfADetachedRestrictionDoesNotHideOriginalWords() {
        var wire = change(scopedWire(), "disclosures.0", null)
        wire = change(wire, "rows.0.requirements", JsonValue.Arr(emptyList()))
        assertNull(readScoped(wire))
    }

    @Test fun scopedQuotesRespectUtf16WithoutParsingTheirLanguage() {
        // Same-width surrogate replacement keeps every later offset unchanged.
        val source = scopedWire().replace("two milk", "🍎o milk")
        assertNotNull(readScoped(source))
        val invalid = JsonParser("""{"origin":"inline","elementId":null,"id":"r0:1","source":{"text":"\ud83c","start_utf16":0,"end_utf16":1},"kind":"seller","ingredient_predicates":[]}""").parseStrict()
        val attached = at(source, "rows.0.requirements.0")
        assertNull(readScoped(change(source, "rows.0.requirements", JsonValue.Arr(listOf(invalid, attached)))))
    }

    @Test fun unsupportedInlineRequirementCannotAccompanyASelectedOffer() {
        val unsupported = JsonParser("""{"origin":"inline","elementId":null,"id":"r4:8","source":{"text":"milk","start_utf16":4,"end_utf16":8},"kind":"unsupported","ingredient_predicates":[]}""").parseStrict()
        var wire = change(scopedWire(), "rows.0.requirements", JsonValue.Arr(listOf(unsupported, at(scopedWire(), "rows.0.requirements.0"))))
        assertNull(readScoped(wire))
        wire = holdScoped(wire, 0)
        assertNotNull(readScoped(wire))
    }

    @Test fun inlineAndDetachedRequirementsHaveDifferentOwnership() {
        val base = JsonParser("""{"origin":"inline","elementId":null,"id":"r4:8","source":{"text":"milk","start_utf16":4,"end_utf16":8},"kind":"seller","ingredient_predicates":[]}""").parseStrict()
        val wire = change(scopedWire(), "rows.0.requirements", JsonValue.Arr(listOf(base, at(scopedWire(), "rows.0.requirements.0"))))
        assertNotNull(readScoped(wire))
        assertNull(readScoped(change(wire, "rows.0.requirements.0.elementId", JsonValue.Str("c0"))))
        assertNull(readScoped(change(wire, "rows.1.requirements", JsonValue.Arr(listOf(base)))))
    }

    @Test fun anUnappliedScopeCannotBecomeAnApprovedConditionOrAnAttachment() {
        var wire = holdScoped(scopedWire(), 0)
        wire = change(wire, "disclosures.0.scope.applied", JsonValue.Bool(false))
        wire = change(wire, "disclosures.0.disposition", JsonValue.Str("unknown"))
        wire = change(wire, "coverageClear", JsonValue.Bool(false))
        assertNull(readScoped(wire))
        wire = change(wire, "rows.0.requirements", JsonValue.Arr(emptyList()))
        assertNotNull(readScoped(wire))
        assertNotNull(readScoped(wire)!!.rows[1].selected)
        val understoodButUnapplied = change(wire, "disclosures.0.disposition", JsonValue.Str("row_restriction"))
        val held = requireNotNull(readScoped(understoodButUnapplied))
        assertFalse(held.coverageClear)
        assertNull(held.rows[0].selected)
        assertTrue(held.rows[0].requirements.isEmpty())
        var unresolved = change(understoodButUnapplied, "disclosures.0.kind", JsonValue.Str("unresolved"))
        unresolved = change(unresolved, "disclosures.0.scope", null)
        assertFalse(requireNotNull(readScoped(unresolved)).coverageClear)
        assertNull(readScoped(change(wire, "coverageClear", JsonValue.Bool(true))))
    }

    @Test fun sharedPropertyKeepsValidSiblingAfterStockPriceOrQuantityFailure() {
        val shared = sharedScoped()
        assertNotNull(readScoped(shared))
        val partial = holdScoped(shared, 1)
        val review = requireNotNull(readScoped(partial))
        assertNotNull(review.rows[0].selected)
        assertNull(review.rows[1].selected)
        assertEquals(1, review.rows[0].requirements.size)
        assertEquals(1, review.rows[1].requirements.size)
        val held = holdScoped(partial, 0)
        assertNotNull(readScoped(held))
        assertNotNull(readScoped(change(held, "rows.0.choices", at(shared, "rows.0.choices"))))
        assertNotNull(readScoped(holdScoped(scopedWire(), 1)))
    }

    @Test fun overlappingSharedPropertiesRemainAttachedWithoutSpreadingUnavailability() {
        var wire = sharedScoped()
        val instruction = "two milk; one bread; both low fat; one cheese; bread and cheese low fat"
        wire = change(wire, "instruction", JsonValue.Str(instruction))
        val restriction = """{"id":"r64:71","source":{"text":"low fat","start_utf16":64,"end_utf16":71},"kind":"seller","ingredient_predicates":[]}"""
        val attachment = JsonParser(restriction.replaceFirst("{", "{\"origin\":\"context\",\"elementId\":\"c1\"," )).parseStrict()
        var third = encode(at(wire, "rows.1")).replace("row1", "row2").replace("one bread", "one cheese")
            .replace("spin-bread", "spin-cheese").replace("sku-bread", "sku-cheese")
        third = change(third, "source.start_utf16", JsonValue.Num("35"))
        third = change(third, "source.end_utf16", JsonValue.Num("45"))
        third = change(third, "requirements", JsonValue.Arr(listOf(attachment)))
        wire = change(wire, "rows", JsonValue.Arr((at(wire, "rows") as JsonValue.Arr).items + JsonParser(third).parseStrict()))
        wire = change(wire, "rows.1.requirements", JsonValue.Arr((at(wire, "rows.1.requirements") as JsonValue.Arr).items + attachment))
        val disclosure = JsonParser("""{"id":"c1","kind":"row_restriction","source":{"text":"bread and cheese low fat","start_utf16":47,"end_utf16":71},"disposition":"row_restriction","rowIds":["row1","row2"],"scope":{"applied":true,"anchor":{"text":"bread and cheese","start_utf16":47,"end_utf16":63},"requirements":[$restriction]}}""").parseStrict()
        val separators = listOf(33, 45).map { start -> JsonParser("""{"id":"gap$start","kind":"uncovered","source":{"text":"; ","start_utf16":$start,"end_utf16":${start + 2}},"disposition":"neutral","rowIds":[]}""").parseStrict() }
        wire = change(wire, "disclosures", JsonValue.Arr((at(wire, "disclosures") as JsonValue.Arr).items + disclosure + separators))
        wire = change(wire, "totalEstimatePaise", JsonValue.Num("13400"))
        assertNotNull(readScoped(wire))
        wire = holdScoped(wire, 2)
        val partial = requireNotNull(readScoped(wire))
        assertNotNull(partial.rows[0].selected)
        assertNotNull(partial.rows[1].selected)
        assertNull(partial.rows[2].selected)
        assertEquals(2, partial.rows[1].requirements.size)
        wire = holdScoped(wire, 1)
        assertNotNull(readScoped(wire))
        wire = holdScoped(wire, 0)
        assertNotNull(readScoped(wire))
    }

    @Test fun ingredientOperatorsSurviveTransportWithoutWeakeningOrReinterpretation() {
        var wire = scopedWire().replace("low fat", "without added sugar").replace("r26:33", "r26:45")
            .replace("\"end_utf16\":33", "\"end_utf16\":45").replace("\"kind\":\"seller\"", "\"kind\":\"ingredient\"")
        val predicate = JsonParser("""[{"operator":"no_addition","operand":"sugar"}]""").parseStrict()
        wire = change(wire, "disclosures.0.scope.requirements.0.ingredient_predicates", predicate)
        wire = change(wire, "rows.0.requirements.0.ingredient_predicates", predicate)
        val received = requireNotNull(readScoped(wire)).rows[0].requirements.single().requirement.ingredientPredicates.single()
        assertEquals(IngredientPredicateOperator.NO_ADDITION, received.operator)
        assertEquals("sugar", received.operand)
        assertNull(readScoped(change(wire, "rows.0.requirements.0.ingredient_predicates.0.operator", JsonValue.Str("absent"))))
        assertNull(readScoped(change(wire, "rows.0.requirements.0.ingredient_predicates", JsonValue.Arr(emptyList()))))
        assertNull(readScoped(wire.replace("no_addition", "contains")))
        assertNull(readScoped(wire.replace("\"operand\":\"sugar\"", "\"operand\":\"not sugar\"")))
        assertThrows(UnsupportedOperationException::class.java) {
            (requireNotNull(readScoped(wire)).rows[0].requirements[0].requirement.ingredientPredicates as MutableList<*>).clear()
        }
    }

    @Test fun scopeWireStillRejectsDuplicateKeysAndIncorrectCommerceTotals() {
        val wire = scopedWire()
        assertNull(SwiggyBasketReview.parse(wire.replace("\"applied\":true", "\"applied\":false,\"applied\":true"),
            (at(wire, "instruction") as JsonValue.Str).value, "saved-home", "openai", SwiggyBasketReview.SCOPED_CONTRACT))
        assertNull(readScoped(change(wire, "totalEstimatePaise", JsonValue.Num("1"))))
        assertNull(readScoped(change(wire, "rows.0.selected.cartUnits", JsonValue.Num("1"))))
        assertNull(readScoped(change(wire, "actionAllowed", JsonValue.Bool(true))))
    }

    @Test fun optInStoredScopePanelReceiptsReachTheActualAndroidIntegrityConsumer() {
        val paths = System.getenv("BETA_BASKET_SCOPE_REPORTS").orEmpty()
        assumeTrue("Explicit stored scope panel reports required", paths.isNotBlank())
        var receipts = 0
        for (path in paths.split(File.pathSeparator).filter { it.isNotBlank() }) {
            for (line in File(path).readLines().filter { it.isNotBlank() }) {
                val record = JsonParser(line).parseStrict() as JsonValue.Obj
                if (record.members["kind"] != JsonValue.Str("case")) continue
                val wire = record.members["receipt"] as? JsonValue.Obj ?: continue
                if (wire.members["contract_version"] != JsonValue.Str(SwiggyBasketReview.SCOPED_CONTRACT)) continue
                fun text(key: String) = (wire.members.getValue(key) as JsonValue.Str).value
                val review = SwiggyBasketReview.parse(encode(wire), text("instruction"), text("addressId"), text("provider"),
                    expectedContract = SwiggyBasketReview.SCOPED_CONTRACT)
                if (review == null) {
                    val decoder = SwiggyBasketReview.Companion::class.java.declaredMethods.single { it.name == "decode" }
                    decoder.isAccessible = true
                    try {
                        decoder.invoke(SwiggyBasketReview.Companion, encode(wire), text("instruction"), text("addressId"), text("provider"), SwiggyBasketReview.SCOPED_CONTRACT)
                    } catch (failure: java.lang.reflect.InvocationTargetException) {
                        throw AssertionError("Stored scope receipt integrity failed: ${record.members["id"]}", failure.targetException)
                    }
                }
                assertNotNull("Stored backend scope receipt rejected: ${record.members["id"]}", review)
                assertFalse(review!!.actionAllowed)
                receipts++
            }
        }
        assertTrue("No actual v3 receipts were checked", receipts > 0)
        println("Stored scope receipts accepted=$receipts; transport replay, not fresh accuracy or phone qualification")
    }

    @Test fun backendIsolatedEvidenceReceiptKeepsTheValidSiblingOnAndroid() {
        val path = listOf(File("../scripts/fixtures/nov14_basket_isolation_v2.json"),
            File("scripts/fixtures/nov14_basket_isolation_v2.json")).first { it.isFile }
        val review = requireNotNull(SwiggyBasketReview.parse(path.readText(),
            "two packs oats; one pack milk", "saved-home", "openai"))
        assertFalse(review.complete)
        assertNull(review.rows[0].selected)
        assertEquals("held", review.rows[0].reason)
        assertEquals("sku-milk", review.rows[1].selected!!.skuId)
        val request = requireNotNull(SwiggyCartReviewRequest.buildServer(review))
        assertEquals(1, request.requestedItems.size)
        assertEquals(1, request.requestedItems.single().quantity)
        assertSame(review, (request.origin as SwiggyCartReviewOrigin.Server).review)
    }

    @Test fun optInActualIntegratedPanelReceiptsReachTheRealAndroidRequestBuilder() {
        val paths = System.getenv("BETA_BASKET_PANEL_REPORTS").orEmpty()
        assumeTrue("Explicit synthetic panel reports required", paths.isNotBlank())
        var receipts = 0
        var selected = 0
        for (path in paths.split(File.pathSeparator).filter { it.isNotBlank() }) {
            val records = File(path).readLines().filter { it.isNotBlank() }
            for (line in records) {
                val record = JsonParser(line).parseStrict() as JsonValue.Obj
                if (record.members["kind"] != JsonValue.Str("case")) continue
                val wire = record.members["receipt"] as? JsonValue.Obj ?: continue
                fun text(key: String) = (wire.members.getValue(key) as JsonValue.Str).value
                val review = SwiggyBasketReview.parse(encode(wire), text("instruction"), text("addressId"), text("provider"))
                assertNotNull("Actual server receipt rejected by Android", review)
                val request = SwiggyCartReviewRequest.buildServer(requireNotNull(review))
                assertNotNull("Actual server receipt cannot build a request", request)
                assertSame(review, (request!!.origin as SwiggyCartReviewOrigin.Server).review)
                assertFalse(review.actionAllowed)
                assertEquals(review.rows.mapNotNull { it.selected }.sumOf { it.cartUnits }, request.requestedItems.sumOf { it.quantity })
                receipts++
                selected += review.rows.count { it.selected != null }
            }
        }
        assertTrue("No actual receipts were checked", receipts > 0)
        println("Integrated synthetic wire receipts accepted=$receipts selectedRows=$selected; not a phone or live-stock test")
    }

    private fun encode(value: JsonValue): String = when (value) {
        JsonValue.Null -> "null"
        is JsonValue.Bool -> value.value.toString()
        is JsonValue.Num -> value.raw
        is JsonValue.Str -> quote(value.value)
        is JsonValue.Arr -> value.items.joinToString(",", "[", "]", transform = ::encode)
        is JsonValue.Obj -> value.members.entries.joinToString(",", "{", "}") { (key, child) ->
            "${quote(key)}:${encode(child)}"
        }
    }

    private fun quote(value: String): String = buildString {
        append('"')
        for (ch in value) when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            else -> if (ch.code < 0x20) append("\\u${ch.code.toString(16).padStart(4, '0')}") else append(ch)
        }
        append('"')
    }

    private val instruction = "two packs oats"
    private val offer = """{"spinId":"spin-a","skuId":"sku-a","name":"Oats","variant":"500 g","cartUnits":2,"unitPricePaise":7000,"linePricePaise":14000,"previouslyBought":true,"maxUnits":20,"quantityMode":"target","quantityBasis":"stated"}"""
    private fun wire(disclosures: String = "[]") = """{"contract_version":"swiggy-basket-review-v2","reviewId":"12345678-1234-4234-8234-123456789012","addressId":"saved-home","instruction":"$instruction","provider":"openai","expiresInSeconds":600,"actionAllowed":false,"coverageClear":true,"complete":true,"totalEstimatePaise":14000,"warnings":[],"disclosures":$disclosures,"rows":[{"id":"row0","source":{"text":"$instruction","start_utf16":0,"end_utf16":14},"name":"oats","selected":$offer,"choices":[$offer],"reason":null}]}"""
    private fun read(json: String = wire(), expectedInstruction: String = instruction, expectedAddress: String = "saved-home", expectedProvider: String = "openai") =
        SwiggyBasketReview.parse(json, expectedInstruction, expectedAddress, expectedProvider)

    @Test fun validReceiptIsNonActionableImmutableAndIdentityBound() {
        val a = requireNotNull(read())
        val b = requireNotNull(read())
        assertNotSame(a, b)
        assertNotEquals(a, b)
        assertEquals(14000L, a.totalEstimatePaise)
        assertEquals(2, a.rows.single().selected!!.cartUnits)
        assertEquals("STATED", a.rows.single().selected!!.quantityBasis.name)
        assertFalse(a.requiresAcknowledgement)
        assertFalse(a.toString().contains("sku-a"))
        assertFalse(a.rows.single().toString().contains(instruction))
        assertThrows(UnsupportedOperationException::class.java) { (a.rows as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (a.rows.single().choices as MutableList<*>).clear() }
    }

    @Test fun expectedSourceAddressAndProviderMustMatch() {
        assertNull(read(expectedInstruction = "three packs oats"))
        assertNull(read(expectedAddress = "another-home"))
        assertNull(read(expectedProvider = "gemini"))
        assertNotNull(read(expectedProvider = "auto"))
    }

    @Test fun malformedVersionConsentNumbersOrDimensionsAreRejected() {
        val mutations = listOf(
            "swiggy-basket-review-v2" to "swiggy-basket-review-v1",
            "\"actionAllowed\":false" to "\"actionAllowed\":true",
            "\"cartUnits\":2" to "\"cartUnits\":0",
            "\"cartUnits\":2" to "\"cartUnits\":21",
            "\"cartUnits\":2" to "\"cartUnits\":2.0",
            "\"maxUnits\":20" to "\"maxUnits\":1",
            "\"unitPricePaise\":7000" to "\"unitPricePaise\":0",
            "\"linePricePaise\":14000" to "\"linePricePaise\":7000",
            "\"totalEstimatePaise\":14000" to "\"totalEstimatePaise\":13999",
            "\"quantityMode\":\"target\"" to "\"quantityMode\":\"increment\"",
            "\"quantityBasis\":\"stated\"" to "\"quantityBasis\":\"invented\"",
            "\"quantityBasis\":\"stated\"" to "\"quantityBasis\":\"default_one\"",
            "\"expiresInSeconds\":600" to "\"expiresInSeconds\":0",
            "12345678-1234-4234-8234-123456789012" to "not-a-review-id",
            "\"end_utf16\":14" to "\"end_utf16\":13",
            "\"provider\":\"openai\"" to "\"provider\":\"unknown\"",
            "\"complete\":true" to "\"complete\":false",
            "\"reason\":null" to "\"reason\":\"held\"",
        )
        for ((from, to) in mutations) assertNull("Accepted: $to", read(wire().replace(from, to)))
    }

    @Test fun duplicateOrUnknownKeysNeverGetLastValueWinsSemantics() {
        assertNull(read(wire().replace("\"cartUnits\":2", "\"cartUnits\":1,\"cartUnits\":2")))
        assertNull(read(wire().replace("\"rows\":[", "\"unexpected\":1,\"rows\":[")))
        assertNull(read(wire() + "{}"))
    }

    @Test fun heldRowsRemainVisibleAndRequireOneReviewAcknowledgement() {
        val json = wire().replace("\"selected\":$offer", "\"selected\":null")
            .replace("\"reason\":null", "\"reason\":\"held\"")
            .replace("\"complete\":true", "\"complete\":false")
            .replace("\"totalEstimatePaise\":14000", "\"totalEstimatePaise\":0")
        val review = requireNotNull(read(json))
        assertEquals(1, review.rows.size)
        assertNull(review.rows.single().selected)
        assertTrue(review.requiresAcknowledgement)
    }

    @Test fun realTimingReceiptsKeepTheOriginalWordsVisibleInOneReview() {
        val fixture = "scripts/fixtures/dec05_timing_review_v3.json"
        val pair = listOf(File("../$fixture"), File(fixture)).first { it.isFile }.readText()
        fun receipt(key: String) = requireNotNull(readScoped(encode(at(pair, key))))
        val held = receipt("held")
        val disclosed = receipt("passive")
        val words = listOf("Subah ke liye")
        assertFalse(held.coverageClear)
        assertEquals(0, held.rows.count { it.selected != null })
        assertEquals(words, held.toReviewText().unresolved)
        assertTrue(held.toReviewText().fulfillment.isEmpty())
        assertTrue(disclosed.coverageClear)
        assertEquals(2, disclosed.rows.count { it.selected != null })
        assertEquals(words, disclosed.toReviewText().fulfillment)
        assertTrue(disclosed.toReviewText().unresolved.isEmpty())
        assertTrue(held.requiresAcknowledgement && disclosed.requiresAcknowledgement)
    }

    @Test fun originalFulfillmentSurvivesANeutralDisposition() {
        val full = "$instruction; deliver tomorrow"
        val disclosure = """[{"id":"c0","kind":"fulfillment","source":{"text":"deliver tomorrow","start_utf16":16,"end_utf16":32},"disposition":"neutral","rowIds":[]}]"""
        val json = wire(disclosure).replace("\"instruction\":\"$instruction\"", "\"instruction\":\"$full\"")
        val review = requireNotNull(read(json, expectedInstruction = full))
        assertEquals(listOf("deliver tomorrow"), review.toReviewText().fulfillment)
        assertTrue(review.requiresAcknowledgement)
    }

    @Test fun conditionsCannotPointAtASelectedRow() {
        val disclosure = """[{"id":"u0","kind":"uncovered","source":{"text":"two packs oats","start_utf16":0,"end_utf16":14},"disposition":"condition","rowIds":["row0"]}]"""
        assertNull(read(wire(disclosure)))
    }

    @Test fun conditionWithOneListedOwnerStillBlocksEveryBasketRow() {
        var wire = holdScoped(scopedWire(), 0)
        wire = change(wire, "disclosures.0.scope", null)
        wire = change(wire, "disclosures.0.kind", JsonValue.Str("unresolved"))
        wire = change(wire, "disclosures.0.disposition", JsonValue.Str("condition"))
        wire = change(wire, "rows.0.requirements", JsonValue.Arr(emptyList()))
        wire = change(wire, "coverageClear", JsonValue.Bool(false))
        assertNull(readScoped(wire))
        assertNotNull(readScoped(holdScoped(wire, 1)))
    }

    @Test fun wholeResponseRejectsAnUnknownDisclosureRatherThanHidingIt() {
        val disclosure = """[{"id":"u0","kind":"mystery","source":{"text":"two packs oats","start_utf16":0,"end_utf16":14},"disposition":"neutral","rowIds":[]}]"""
        assertNull(read(wire(disclosure)))
    }

    @Test fun everyUnselectedRowNeedsReviewNotOnlyTheGenericHeldReason() {
        val json = wire().replace("\"selected\":$offer", "\"selected\":null")
            .replace("\"reason\":null", "\"reason\":\"search_unavailable\"")
            .replace("\"complete\":true", "\"complete\":false")
            .replace("\"totalEstimatePaise\":14000", "\"totalEstimatePaise\":0")
        assertTrue(requireNotNull(read(json)).requiresAcknowledgement)
    }

    @Test fun neutralUnassignedAmountOverlappingARowStillHasUnclearCoverage() {
        val disclosure = """[{"id":"a0","kind":"unassignedAmount","source":{"text":"two","start_utf16":0,"end_utf16":3},"disposition":"neutral","rowIds":["row0"]}]"""
        val json = wire(disclosure).replace("\"selected\":$offer", "\"selected\":null")
            .replace("\"reason\":null", "\"reason\":\"held\"")
            .replace("\"complete\":true", "\"complete\":false")
            .replace("\"coverageClear\":true", "\"coverageClear\":false")
            .replace("\"totalEstimatePaise\":14000", "\"totalEstimatePaise\":0")
        assertNotNull(read(json))
        assertNull(read(json.replace("\"coverageClear\":false", "\"coverageClear\":true")))
    }

    @Test fun aPaidBasketReviewNeverGetsAnAutomaticConnectionRetry() {
        assertFalse(SwiggyMcpClient.permitsConnectionRetry("/swiggy/basket/review"))
        assertTrue(SwiggyMcpClient.permitsConnectionRetry("/swiggy/addresses"))
    }
}
