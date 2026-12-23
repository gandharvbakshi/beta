package com.example.beta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fictional wire from the real interpreted-v2 serializer with a simulated audit; no seller or device data. */
class GroceryIntentStandaloneHeldClauseTest {
    private val marker = "separate_unresolved_sale_unit"
    private data class Fixture(val source: String, val body: String, val held: List<IntRange>) {
        fun parse() = GroceryIntentInterpretedReview.parse(body, source)
    }

    private fun wire(
        third: Boolean = false, separator: String = "; ", first: String = "ek pack dark cocoa",
        reason: String = marker, owner: String = "[0]", crop: Boolean = false, overlap: Boolean = false,
        omitBindingIssue: Boolean = false, measured: Boolean = false,
    ): Fixture {
        val atom = if (measured) "500" else "one"
        val name = if (measured) "plain milk" else "bottle opener"
        val phrases = listOf(first, if (measured) "500 ml $name" else "$atom $name") + if (third) listOf("do packet rolled oats") else emptyList()
        val source = phrases.joinToString(separator)
        val starts = phrases.map { source.indexOf(it) }
        fun quote(a: Int, b: Int) = """{"text":"${source.substring(a,b)}","start_utf16":$a,"end_utf16":$b}"""
        val bounds = phrases.indices.map { i ->
            val start = starts[i] + if (i == 0 && crop) 3 else 0
            val end = if (i == 0 && overlap) starts[1] + 3 else starts[i] + phrases[i].length
            start until end
        }
        fun q(i: Int) = quote(bounds[i].first, bounds[i].last + 1)
        fun claim(i: Int): String {
            val names = listOf("dark cocoa", name, "rolled oats")
            return """"name":"${names[i]}","quantity":${if (measured && i == 1) 500 else if (i == 2) 2 else 1},"quantity_unit":"${if (measured && i == 1) "ml" else "count"}","pack_value":null,"pack_unit":"unspecified","required":[],"excluded":[],"source_text":"${source.substring(bounds[i])}","needs_clarification":false"""
        }
        val clean = """{"row_index":1,"item":{${claim(1)},"packaging":null,"supporting_text":[],"quantity_text":"$atom","pack_text":null},"evidence":{"primary":${q(1)},"supporting":[]},"quantity_atom":${quote(starts[1],starts[1]+atom.length)},"pack_atom":null,"requirements":[],"unassigned_numeric":[]}"""
        val held = phrases.indices.filter { it != 1 }
        val blocked = held.joinToString(",") { """{"row_index":$it,"source":${q(it)},"issue_codes":["$reason"]}""" }
        val audit = phrases.indices.joinToString(",") {
            val issues = if (it in held && !(it == 0 && omitBindingIssue)) """["binding"]""" else "[]"
            """{"row_index":$it,"issues":$issues,"quantity_role":"${if (it == 1 && measured) "physical_total" else "requested_pieces"}","package_size_role":"unstated","packaging":null,"requirements":[]}"""
        }
        fun edge(q: String, owners: String) =
            """{"source":$q,"role":"${if (owners == "[]") "background" else "item"}","row_indices":$owners}"""
        val coverage = mutableListOf<String>()
        if (crop) coverage += edge(quote(0,3), "[]")
        phrases.indices.forEach { i ->
            // Keep the audit segmentation nonoverlapping in the overlap attack.
            val owned = if (i == 0 && overlap) quote(0,first.length) else q(i)
            coverage += edge(owned, if (i == 0) owner else "[$i]")
            if (i + 1 < phrases.size) coverage += edge(quote(starts[i]+phrases[i].length, starts[i+1]), "[]")
        }
        val fp = if (third) "6fca266a2c93ccafb62d278bf943e93609f3e0542d7157966f280e398d7323a4"
            else "13b796acfff1ebc74ddecf3e31b70f7820a638c73216652c55ef1e8229e15db5"
        val body = """{"contract_version":"grocery-intent-interpreted-v2","requires_review":true,"instruction":"$source","source_item_count":${phrases.size},"claims":[${phrases.indices.joinToString(",") { "{${claim(it)}}" }}],"rows":[$clean],"requirements":[${phrases.joinToString(",") { "[]" }}],"blocked_rows":[$blocked],"context":[],"audit":{"version":"value-audit-v3","request_fingerprint":"$fp","rows":[$audit],"source":[${coverage.joinToString(",")}]}}"""
        return Fixture(source, body, held.map(bounds::get))
    }

    @Test fun separatelyOwnedMetricIsReadBackAsStatedWithoutAnyShoppingItem() {
        val f = wire(measured = true)
        val edit = assertThrows(GroceryLocalEditHold::class.java) { f.parse().prepareOrRequestEdit() }
        assertEquals(listOf("500 ml plain milk"), edit.readBackRanges.map(f.source::substring))
        assertThrows(IntentNeedsReviewException::class.java) { f.parse().prepareForReview() }
    }

    @Test fun onlyTheExactHeldClausesOpenForEditAndNoSiblingCanProceedToShopping() {
        for (f in listOf(wire(), wire(third = true))) {
            val review = f.parse()
            val whole = assertThrows(IntentNeedsReviewException::class.java) { review.prepareForReview() }
            assertEquals(listOf(f.source), whole.affectedSourceText)
            val edit = assertThrows(GroceryLocalEditHold::class.java) { review.prepareOrRequestEdit() }
            assertEquals(f.held, edit.ranges)
            assertEquals(listOf("one bottle opener"), edit.readBackRanges.map(f.source::substring))
            assertEquals(listOf("ek pack dark cocoa", "do packet rolled oats").take(f.held.size),
                edit.ranges.map { f.source.substring(it) })
        }
    }

    @Test fun cleanAuditCannotDisplayAnUnprovedSiblingOrAnUnboundCount() {
        val f = wire()
        for ((before, after) in listOf(
            "\"name\":\"bottle opener\"" to "\"name\":\"opener\"",
            "\"quantity\":1,\"quantity_unit\":\"count\"" to "\"quantity\":7,\"quantity_unit\":\"count\"",
        )) {
            val forged = f.body.replace(before, after)
            assertFalse(forged == f.body)
            val failure = runCatching { GroceryIntentInterpretedReview.parse(forged, f.source).prepareOrRequestEdit() }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertTrue(failure !is GroceryLocalEditHold || failure.readBackRanges.isEmpty())
        }
    }

    @Test fun incorrectScopeOrOwnershipNeverReturnsALocalEditOrAnActionableBasket() {
        val bad = listOf("unknown issue" to wire(reason = "unrecognized_local_reason"),
            "weak conjunction" to wire(separator = " and "), "alternative" to wire(separator = " or "),
            "conditional" to wire(first = "ek pack dark cocoa if available"), "erased owner" to wire(owner = "[]"),
            "wrong owner" to wire(owner = "[1]"), "shared owner" to wire(owner = "[0,1]"),
            "erased binding issue" to wire(omitBindingIssue = true), "overlap" to wire(overlap = true),
            "cropped held source" to wire(crop = true))
        for ((name,f) in bad) {
            val failure = runCatching { f.parse().prepareOrRequestEdit() }.exceptionOrNull()
            assertTrue("$name produced a shopping basket or unexpected failure", failure is IllegalArgumentException)
            assertFalse("$name granted a local edit", failure is GroceryLocalEditHold)
            if (failure is IntentNeedsReviewException) assertEquals(name, listOf(f.source), failure.affectedSourceText)
        }
    }
}
