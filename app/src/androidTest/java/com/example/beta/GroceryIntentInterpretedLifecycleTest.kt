package com.example.beta

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic in-process checks only. No start/discovery/cart/address/permission
 * actions are invoked; changing catalogue selection must retain interpretation. */
@RunWith(AndroidJUnit4::class)
class GroceryIntentInterpretedLifecycleTest {
    @Test fun consentReplacementPersistsWithoutTouchingUserPreferences() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val isolatedName = "intent_consent_fixture_${java.util.UUID.randomUUID()}"
        val isolated = app.getSharedPreferences(isolatedName, Context.MODE_PRIVATE)
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                check(name == "grocery_intent_preferences")
                return isolated
            }
        }
        try {
            val receipt = GroceryIntentPreferences.encodeInterpretedDevelopmentChoice(GroceryIntentPreferences.Mode.OPENAI)
            assertTrue(isolated.edit().putString("provider_mode", receipt).commit())
            assertTrue(GroceryIntentPreferences.setMode(context, GroceryIntentPreferences.Mode.GEMINI))
            assertEquals("gemini", isolated.getString("provider_mode", null))
            assertFalse((GroceryIntentPreferences.getSelection(context) as GroceryIntentSelection.Enabled)
                .contract == GroceryIntentContract.INTERPRETED)
            assertTrue(isolated.edit().putString("provider_mode", receipt).commit())
            assertTrue(GroceryIntentPreferences.setMode(context, GroceryIntentPreferences.Mode.OFF))
            assertEquals("off", isolated.getString("provider_mode", null))
            assertEquals(GroceryIntentSelection.Disabled, GroceryIntentPreferences.getSelection(context))
        } finally {
            // Only this test-created preference file is removed; no user state.
            app.deleteSharedPreferences(isolatedName)
        }
    }

    @Test fun changedProviderContractOrRevocationCancelsCapturedConsent() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val initial = GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.INTERPRETED)
                for (replacement in listOf(
                    GroceryIntentSelection.Disabled,
                    GroceryIntentSelection.Unavailable,
                    GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.GEMINI, GroceryIntentContract.INTERPRETED),
                    GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.V1),
                )) {
                    var current: GroceryIntentSelection = initial
                    val owner = SwiggyVoiceOrderCoordinator(activity, {}, {},
                        planCartRequest = { _, _, _ -> error("No cart planning allowed") },
                        checkReviewedCart = { _, _ -> error("No cart access allowed") },
                        readIntentSelection = { current })
                    val type = SwiggyVoiceOrderCoordinator::class.java
                    val captured = type.getDeclaredField("activeIntentSelection").apply { isAccessible = true }
                    captured.set(owner, initial)
                    type.getDeclaredField("running").apply { isAccessible = true }.setBoolean(owner, true)
                    type.getDeclaredField("operationGeneration").apply { isAccessible = true }.setLong(owner, 7L)
                    val checkConsent = type.getDeclaredMethod("hasCurrentIntentConsent", Long::class.javaPrimitiveType,
                        GroceryIntentSelection.Enabled::class.java)
                        .apply { isAccessible = true }
                    assertEquals(true, checkConsent.invoke(owner, 7L, initial))
                    current = replacement
                    assertEquals(false, checkConsent.invoke(owner, 7L, initial))
                    assertNull(captured.get(owner))
                    assertFalse(owner.isActive())
                }
            }
        }
    }

    @Test fun catalogueRefreshResetRetainsOriginalBasketButInterpretationResetClearsIt() {
        val preparation = GroceryIntentInterpretedReview.parse(wire, instruction).prepareForReview()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val owner = SwiggyVoiceOrderCoordinator(activity, {}, {},
                    planCartRequest = { _, _, _ -> error("No cart planning allowed") },
                    checkReviewedCart = { _, _ -> error("No cart access allowed") })
                val type = SwiggyVoiceOrderCoordinator::class.java
                val basket = type.getDeclaredField("auditedBasket").apply { isAccessible = true }
                basket.set(owner, preparation.auditedBasket)
                val resetCatalogue = type.getDeclaredMethod("clearDraft").apply { isAccessible = true }
                repeat(2) {
                    // Shared reset called by discovery and address reselection.
                    resetCatalogue.invoke(owner)
                    assertSame(preparation.auditedBasket, basket.get(owner))
                }
                type.getDeclaredMethod("clearInterpretation").apply { isAccessible = true }.invoke(owner)
                assertNull(basket.get(owner))
            }
        }
    }

    @Test fun actualRecommendationJsonCarriesTheAuditedDietOperator() {
        val item = GroceryIntentInterpretedReview.parse(wire, instruction).prepareForReview().items.single()
        val request = SwiggyMcpClient.recommendationBatchWire("synthetic-address", listOf(swiggyRecommendationQuery(item)),
            listOf(item.strictMatchPhrase), listOf(item.ingredientProvenance), listOf(item))
        val json = JSONObject(request.body)
        assertEquals("oats without gluten", json.getJSONArray("queries").getString(0))
        val predicate = json.getJSONArray("ingredientPredicates").getJSONArray(0).getJSONObject(0)
        assertEquals("absent", predicate.getString("operator"))
        assertEquals("gluten", predicate.getString("operand"))
        assertTrue(item.auditedIntent() != null)
    }

    @Test fun plainPrivateBasketRequestsMerchandiseEvidenceInActualAndroidJson() {
        val raw = JSONObject(literalWire("oats", "oats", "seller", "[]"))
        raw.getJSONArray("requirements").put(0, org.json.JSONArray())
        raw.getJSONArray("rows").getJSONObject(0).put("requirements", org.json.JSONArray())
        raw.getJSONObject("audit").getJSONArray("rows").getJSONObject(0).put("requirements", org.json.JSONArray())
        val items = GroceryIntentInterpretedReview.parse(raw.toString(), "oats").prepareForReview().items
        val request = SwiggyMcpClient.recommendationBatchWire("synthetic-address", items.map(::swiggyRecommendationQuery),
            items.map { it.strictMatchPhrase }, items.map { it.ingredientProvenance }, items)
        val body = JSONObject(request.body)
        assertEquals(true, body.get("includeMerchandiseEvidence"))
        assertFalse(body.has("sellerProperties"))
        val legacy = """{"ingredientPredicateVersion":1,"results":[{"query":"oats","ingredientPredicates":[],"candidates":[]}]}"""
        assertTrue(runCatching { request.parse(legacy) }.isFailure)
        assertEquals(1, request.parse(legacy.replaceFirst("{", "{\"merchandiseEvidenceVersion\":1,")).size)
    }

    @Test fun correlatedSellerDowngradeCannotReachPreparationOnDevice() {
        for (literal in listOf("without salt", "sugar free", "no added salt")) {
            val text = "$literal oats"
            // Both model observations agree in this synthetic wire. Their
            // agreement still cannot bypass the independent deny-only floor.
            val review = GroceryIntentInterpretedReview.parse(
                literalWire(text, literal, "seller", "[]"), text)
            assertTrue(literal, review.holdReasons.any {
                it.code == GroceryIntentInterpretedHoldCode.UNSUPPORTED_PROPERTY && it.rowIndex == 0
            })
            assertTrue(runCatching { review.prepareForReview() }.exceptionOrNull() is IntentNeedsReviewException)
        }
    }

    @Test fun unsaltedIsASellerDescriptionNotAPromiseOfSaltAbsenceOnDevice() {
        val source = "unsalted oats"
        val item = GroceryIntentInterpretedReview.parse(literalWire(source, "unsalted", "seller", "[]"), source)
            .prepareForReview().items.single()
        assertTrue(requireNotNull(item.auditedIntent()).predicates().isEmpty())
        assertEquals(listOf("unsalted"), requireNotNull(validatedSellerPropertyRequirement(item)).requirements.map { it.text })
        assertFalse(isSwiggyCandidateAllowed(item, SwiggyMcpClient.RecommendationCandidate("example", "Ordinary oats", skuId = "example-oats")))
        val stronger = literalWire(source, "unsalted", "ingredient", """[{"operator":"absent","operand":"salt"}]""")
        val held = GroceryIntentInterpretedReview.parse(stronger, source)
        assertTrue(held.holdReasons.contains(GroceryIntentInterpretedHoldReason(GroceryIntentInterpretedHoldCode.UNSUPPORTED_PROPERTY, 0)))
        assertTrue(runCatching { held.prepareForReview() }.exceptionOrNull() is IntentNeedsReviewException)
    }

    @Test fun interpretedStrictEnvelopeEditHintReplacesOnlyItsApprovedSiblingRange() {
        val original = "oats; pears"
        val envelope = JSONObject().put("accepted", true).put("model", "synthetic").put("promptVersion", "fixture")
            .put("latencyMs", 0).put("usage", JSONObject()).put("draft", JSONObject(twoRowHeldWire(original)))
        val parsed = GroceryIntentInterpretedResponse.parse(envelope.toString(), original)
        val held = runCatching { parsed.prepareOrRequestEdit() }.exceptionOrNull()
        assertTrue(held is GroceryLocalEditHold)
        val ranges = (held as GroceryLocalEditHold).ranges
        assertEquals(listOf(0 until 4), ranges)

        val quote = GroceryIntentEditHints.fromRanges(original, ranges).single()
        assertEquals("oats", quote.text)
        assertEquals(0, quote.startUtf16)
        assertEquals(4, quote.endUtf16)
        val recovery = GroceryIntentRecoveryRecord.begin(original)
        var saved: GroceryIntentRecoveryRecord? = null
        val editor = GroceryIntentScopedRecoverySession(recovery, quote,
            isCurrent = { true }, persist = { _, _ -> true },
            commit = { _, updated -> saved = updated; true })
        assertTrue(editor.edit("one packet of oats"))
        assertTrue(editor.save() != null)
        assertEquals("one packet of oats; pears", saved?.instruction)
    }

    @Test fun actualSellerPropertyJsonCarriesCapturedProviderAndBoundCandidate() {
        val source = "organic oats"
        // Preserve the full original name; the separate seller requirement is not permission to erase "organic".
        val propertyWire = literalWire(source, "organic", "seller", "[]").replace("\"name\":\"oats\"", "\"name\":\"organic oats\"")
        val item = GroceryIntentInterpretedReview.parse(propertyWire, source).prepareForReview().items.single()
        val request = SwiggyMcpClient.recommendationBatchWire("synthetic-address", listOf(swiggyRecommendationQuery(item)),
            listOf(item.strictMatchPhrase), listOf(item.ingredientProvenance), listOf(item), GroceryIntentProvider.DEEPSEEK)
        val body = JSONObject(request.body)
        assertEquals("deepseek", body.getString("sellerAssessmentProvider"))
        val requirement = body.getJSONArray("sellerProperties").getJSONObject(0)
        assertEquals(2, requirement.getInt("version"))
        assertEquals("organic oats", requirement.getString("subject"))
        val sourceQuote = requirement.getJSONObject("source")
        assertEquals("organic oats", sourceQuote.getString("text"))
        assertEquals(0, sourceQuote.getInt("start_utf16"))
        assertEquals(12, sourceQuote.getInt("end_utf16"))
        val literal = requirement.getJSONArray("requirements").getJSONObject(0)
        assertEquals("r0:7", literal.getString("id"))
        assertEquals("organic", literal.getJSONObject("source").getString("text"))
        assertEquals(0, literal.getJSONObject("source").getInt("start_utf16"))
        assertEquals(7, literal.getJSONObject("source").getInt("end_utf16"))
        val ingredients = """{"version":1,"source":"search_variation","spinId":"synthetic-oats","skuId":"synthetic-sku-oats","fields":{"displayName":"Organic Oats"}}"""
        val projection = """{"spinId":"synthetic-oats","skuId":"synthetic-sku-oats","label":"Organic Oats","variant":null,"subtitle":null,"catalogueIngredients":$ingredients}"""
        val receipt = """{"policy":"seller-assessment-v3","snapshotFingerprint":"${"a".repeat(64)}","requirement":$requirement,"candidate":$projection,"properties":["r0:7"]}"""
        val candidateWire = projection.dropLast(1) + ",\"sellerAssessment\":$receipt}"
        val response = """{"merchandiseEvidenceVersion":1,"ingredientPredicateVersion":1,"sellerPropertyVersion":2,"sellerAssessmentPolicy":"seller-assessment-v3","results":[{"ingredientPredicates":[],"sellerProperties":$requirement,"candidates":[$candidateWire]}]}"""
        val candidate = request.parse(response).single().candidates.single()
        assertTrue(isSwiggyCandidateAllowed(item, candidate))
        assertFalse(isSwiggyCandidateAllowed(item, candidate.copy(skuId = "changed")))
        assertFalse(isSwiggyCandidateAllowed(item, candidate.copy(label = "Ordinary Oats")))
    }

    companion object {
        private const val instruction = "gluten free oats"
        private val wire = literalWire(instruction, "gluten free", "ingredient", """[{"operator":"absent","operand":"gluten"}]""")
        private fun literalWire(text: String, literal: String, kind: String, predicates: String): String {
            val source = """{"text":${JSONObject.quote(text)},"start_utf16":0,"end_utf16":${text.length}}"""
            val requirementSource = """{"text":${JSONObject.quote(literal)},"start_utf16":0,"end_utf16":${literal.length}}"""
            val meaning = """"kind":"$kind","ingredient_predicates":$predicates"""
            val bound = """{"id":"r0:${literal.length}","source":$requirementSource,$meaning}"""
            val claim = """{"name":"oats","quantity":null,"quantity_unit":"unspecified","pack_value":null,"pack_unit":"unspecified","required":[],"excluded":[],"source_text":${JSONObject.quote(text)},"needs_clarification":false}"""
            val item = claim.dropLast(1) + """, "packaging":null,"supporting_text":[],"quantity_text":null,"pack_text":null}"""
            return """{"contract_version":"grocery-intent-interpreted-v2","requires_review":true,"instruction":${JSONObject.quote(text)},"source_item_count":1,
              "claims":[$claim],"requirements":[[{"source_text":${JSONObject.quote(literal)},$meaning}]],
              "rows":[{"row_index":0,"item":$item,"evidence":{"primary":$source,"supporting":[]},"quantity_atom":null,"pack_atom":null,"unassigned_numeric":[],"requirements":[$bound]}],"blocked_rows":[],"context":[],
              "audit":{"version":"value-audit-v3","request_fingerprint":"${"a".repeat(64)}","rows":[{"row_index":0,"issues":[],"quantity_role":"unstated","package_size_role":"unstated","packaging":null,"requirements":[{"id":"r0:${literal.length}",$meaning}]}],"source":[{"source":$source,"role":"item","row_indices":[0]}]}}"""
        }

        private fun twoRowHeldWire(instruction: String): String {
            require(instruction == "oats; pears")
            val root = JSONObject(literalWire("oats", "oats", "seller", "[]"))
            root.put("instruction", instruction).put("source_item_count", 2)

            val firstClaim = root.getJSONArray("claims").getJSONObject(0)
                .put("source_text", "oats")
            val secondClaim = JSONObject(firstClaim.toString()).put("name", "pears").put("source_text", "pears")
            root.getJSONArray("claims").put(secondClaim)

            val emptyRequirements = org.json.JSONArray()
            root.getJSONArray("requirements").put(0, emptyRequirements).put(org.json.JSONArray())

            val rows = root.getJSONArray("rows")
            val first = rows.getJSONObject(0)
            first.getJSONObject("item").put("source_text", "oats")
            first.getJSONObject("evidence").put("primary", JSONObject()
                .put("text", "oats").put("start_utf16", 0).put("end_utf16", 4))
            first.put("requirements", org.json.JSONArray())
            val second = JSONObject(first.toString()).put("row_index", 1)
            second.getJSONObject("item").put("name", "pears").put("source_text", "pears")
            second.getJSONObject("evidence").put("primary", JSONObject()
                .put("text", "pears").put("start_utf16", 6).put("end_utf16", 11))
            rows.put(second)

            val audit = root.getJSONObject("audit")
            val auditRows = audit.getJSONArray("rows")
            val firstAudit = auditRows.getJSONObject(0)
                .put("issues", org.json.JSONArray().put("quantity"))
            firstAudit.put("requirements", org.json.JSONArray())
            val secondAudit = JSONObject(firstAudit.toString()).put("row_index", 1)
                .put("issues", org.json.JSONArray())
            auditRows.put(secondAudit)

            val sourceRows = audit.getJSONArray("source")
            sourceRows.put(JSONObject()
                .put("source", JSONObject().put("text", "; ").put("start_utf16", 4).put("end_utf16", 6))
                .put("role", "background").put("row_indices", org.json.JSONArray()))
            sourceRows.put(JSONObject()
                .put("source", JSONObject().put("text", "pears").put("start_utf16", 6).put("end_utf16", 11))
                .put("role", "item").put("row_indices", org.json.JSONArray().put(1)))
            return root.toString()
        }
    }
}
