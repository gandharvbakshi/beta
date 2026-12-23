package com.example.beta

import android.os.Bundle
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.beta.automation.IntentCartQuantityMode
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** One exposed synthetic shelf, offline on Android. No Activity, client instance,
 * network, identity, preferences, permissions, cart/address APIs or provider calls.
 * Bounded instrumentation argument/status only, no device files. NOT fresh qualification.
 */
@RunWith(AndroidJUnit4::class)
class GroceryNative05HandsetDryReviewTest {
    @Test
    fun frozenNative05BuildsFifteenRowReviewOnHandset() {
        val argument = InstrumentationRegistry.getArguments().getString("native05FrozenPayload")
        assumeTrue("Requires pinned offline shelf", argument != null)
        val receipt = JSONObject().put("scope", "exposed_native05_synthetic_offline_android")
            .put("wholeBasketExact", false).put("exactRows", 0).put("stage", "input")
        try {
            requireNotNull(argument)
            require(argument.length == 8136 && argument.length <= 20000)
            val bytes = GZIPInputStream(Base64.decode(argument, Base64.NO_WRAP).inputStream()).use { gzip ->
                val bounded = ByteArray(85001)
                var total = 0
                while (total < bounded.size) {
                    val count = gzip.read(bounded, total, bounded.size - total)
                    if (count == -1) break
                    total += count
                }
                require(total == 84147) { "Unexpected expanded payload length" }
                bounded.copyOf(total)
            }
            val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            assertEquals(PAYLOAD_SHA, sha)
            receipt.put("payloadSha256", sha)
            val input = JSONObject(bytes.toString(Charsets.UTF_8))
            receipt.put("archivePins", input.getJSONObject("pins"))
            receipt.put("stage", "production_preparation")
            val prepared = GroceryIntentInterpretedReview.parse(input.getJSONObject("wire").toString(),
                input.getString("instruction")).prepareForReview()
            assertEquals(15, prepared.items.size)
            val queries = prepared.items.map(::swiggyRecommendationQuery)
            val fields = SwiggyMcpClient.recommendationBatchFields("synthetic-address", queries,
                prepared.items.map { it.strictMatchPhrase }, prepared.items.map { it.ingredientProvenance },
                prepared.items, GroceryIntentProvider.entries.single { it.requestValue == "openai" })
            // Compare the real outgoing projection before consuming frozen response bytes.
            assertEquals(JsonParser(input.getJSONObject("request").toString()).parseStrict(),
                JsonParser(JSONObject(fields.body).toString()).parseStrict())
            receipt.put("stage", "production_selection")
            val batch = input.getJSONObject("batch")
            val recs = fields.parse(batch.toString())
            assertEquals(15, batch.getJSONArray("results").length())
            assertEquals(15, recs.size)
            assertTrue(areSwiggyRecommendationsOrdered(recs, queries))
            val checked = prepared.items.mapIndexed { i, item -> assessSwiggyIntentQuantity(item, recs[i]) }
            val picked = checked.mapIndexedNotNull { i, item ->
                swiggyUsableCandidates(item, recs[i]).takeIf { it.isNotEmpty() }?.let { usable ->
                    i to swiggyDefaultSuggestion(item, usable, recs[i].suggested)
                }
            }.toMap()
            assertEquals(15, picked.size)
            val review = requireNotNull(SwiggyCartReviewRequest.build(checked, picked, emptySet(), prepared.auditedBasket))
            val proposalRows = review.quantityProposals.map { it.rowIndex }.toSet()
            assertTrue(proposalRows.all { it in checked.indices })
            assertEquals(proposalRows.size, review.quantityProposals.size)
            receipt.put("quantityProposalRows", proposalRows.size)
            assertEquals(15, review.requestedItems.size)
            assertEquals(15, review.requestedItems.map { it.skuId }.distinct().size)
            // Gold is first accessed AFTER production selection and dry-review construction.
            receipt.put("stage", "independent_exact_scoring")
            val gold = input.getJSONArray("gold")
            assertEquals(15, gold.length())
            var exactRows = 0
            var withoutProposal = 0
            var mismatchedMode = 0
            checked.indices.forEach { i ->
                val candidate = requireNotNull(picked[i])
                // Request order is the complete source-basket order, not an unordered SKU lookup.
                val requested = review.requestedItems[i]
                assertEquals(candidate.spinId, requested.spinId)
                assertEquals(candidate.skuId, requested.skuId)
                val candidates = batch.getJSONArray("results").getJSONObject(i).getJSONArray("candidates")
                val original = (0 until candidates.length()).map(candidates::getJSONObject).single {
                    it.getString("spinId") == candidate.spinId && it.getString("skuId") == candidate.skuId
                }
                val want = gold.getJSONObject(i)
                if (requested.quantityMode != IntentCartQuantityMode.TARGET) mismatchedMode++
                val exact = requested.skuId == want.getString("sku") &&
                    requested.quantity == want.getInt("units") &&
                    BigDecimal(original.get("price").toString()).compareTo(BigDecimal(want.get("price").toString())) == 0
                if (exact) { exactRows++; if (i !in proposalRows) withoutProposal++ }
            }
            receipt.put("exactRows", withoutProposal).put("matchingReviewTriples", exactRows)
                .put("nonTargetModeRows", mismatchedMode)
                .put("wholeBasketExact", withoutProposal == 15 && mismatchedMode == 0)
                .put("stage", "completed")
            assertEquals(15, exactRows)
            assertEquals(0, mismatchedMode)
            if (proposalRows.isNotEmpty()) {
                // This exercises the quantity gate *only*; no plan, cart or user approval is created.
                val gate = SwiggyQuantityProposalGate()
                val proposals = review.quantityProposals
                gate.prepare(1L, "fixture-address", "fixture-plan", proposals)
                assertFalse(gate.canApply(1L, "fixture-address", "fixture-plan", proposals))
                assertTrue(gate.acknowledge(1L, "fixture-address", "fixture-plan", proposals, true))
                assertTrue(gate.canApply(1L, "fixture-address", "fixture-plan", proposals))
                assertFalse(gate.canApply(1L, "fixture-address", "different-plan", proposals))
                receipt.put("groupedConsentTested", true)
            }
            if (InstrumentationRegistry.getArguments().getString("requireNoProposals") == "true")
                assertEquals("Dry proposal is not a proven exact purchase", 15, withoutProposal)
        } finally {
            InstrumentationRegistry.getInstrumentation().sendStatus(0,
                Bundle().apply { putString("native05Receipt", receipt.toString()) })
        }
    }

    private companion object {
        const val PAYLOAD_SHA = "f19636eb1bd1546b9a9c1d28a3e0c41d6203f2854a742ccf3b40c607c6039c13"
    }
}
