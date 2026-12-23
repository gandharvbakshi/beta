package com.example.beta

import org.junit.Assert.*
import org.junit.Test

/** Scripted receipt projection, not merchant/model correctness or cart qualification. */
class SwiggyScopedBasketPresentationTest {
    private fun source(instruction: String, text: String): String {
        val start = instruction.indexOf(text)
        require(start >= 0)
        return """{"text":"$text","start_utf16":$start,"end_utf16":${start + text.length}}"""
    }

    private fun requirement(instruction: String, text: String, operator: String, operand: String): String {
        val start = instruction.indexOf(text)
        return """{"id":"r$start:${start + text.length}","source":${source(instruction, text)},
            "kind":"ingredient","ingredient_predicates":[{"operator":"$operator","operand":"$operand"}]}"""
    }

    internal fun receipt(heldFirst: Boolean = false, applied: Boolean = true,
                         condition: Boolean = false, sameTextBackground: Boolean = false,
                         looseScope: Boolean = false, anchorOverride: String? = null,
                         extraBackgrounds: Int = 0): SwiggyBasketReview {
        val first = "two yogurts without added sugar"
        val second = "one bread"
        val shared = if (condition) "only if fresh" else if (looseScope)
            "The yogurt and bread must be salt-free." else "both salt-free"
        val instruction = "$first; $second; $shared"
        val inline = requirement(instruction, "without added sugar", "no_addition", "sugar")
        val sharedRequirement = if (condition) "" else requirement(instruction, "salt-free", "absent", "salt")
        val scopedAttachment = if (!condition && applied)
            sharedRequirement.replaceFirst("{", """{"origin":"context","elementId":"c0",""") else null
        val inlineAttachment = inline.replaceFirst("{", """{"origin":"inline","elementId":null,""")
        val held = listOf(heldFirst || !applied || condition, !applied || condition)
        val rowTexts = listOf(first, second)
        val rows = rowTexts.mapIndexed { index, text ->
            val units = if (index == 0) 2 else 1
            val price = if (index == 0) 6500 else 4000
            val name = if (index == 0) "Yogurt" else "Bread"
            val offer = """{"spinId":"spin-$index","skuId":"sku-$index","name":"$name","variant":"100 g",
                "cartUnits":$units,"unitPricePaise":$price,"linePricePaise":${price * units},
                "previouslyBought":false,"maxUnits":20,"quantityMode":"target","quantityBasis":"stated"}"""
            val requirements = listOfNotNull(inlineAttachment.takeIf { index == 0 }, scopedAttachment).joinToString(",")
            """{"id":"row$index","source":${source(instruction, text)},"name":"$name",
                "selected":${if (held[index]) "null" else offer},"choices":[$offer],
                "reason":${if (held[index]) "\"held\"" else "null"},"requirements":[$requirements]}"""
        }.joinToString(",")
        val anchor = anchorOverride ?: if (looseScope) "yogurt and bread" else "both"
        val scope = if (condition) "" else """, "scope":{"applied":$applied,
            "anchor":${source(instruction, anchor)},"requirements":[$sharedRequirement]}"""
        val kind = if (condition) "unresolved" else "row_restriction"
        val disposition = if (condition) "condition" else "row_restriction"
        val total = (if (held[0]) 0 else 13000) + (if (held[1]) 0 else 4000)
        val extra = if (!sameTextBackground) "" else """,{"id":"c1","kind":"background",
            "disposition":"background","source":${source(instruction, shared)},"rowIds":["row1"]}"""
        val backgrounds = (0 until extraBackgrounds).joinToString("") { index ->
            """,{"id":"background-$index","kind":"background","disposition":"neutral",
                "source":${source(instruction, shared)},"rowIds":[]}"""
        }
        val wire = """{"contract_version":"swiggy-basket-review-v3",
            "reviewId":"12345678-1234-4234-8234-123456789012","addressId":"synthetic-home",
            "instruction":"$instruction","provider":"openai","expiresInSeconds":600,
            "actionAllowed":false,"coverageClear":${applied && !condition},"complete":${held.none { it }},
            "totalEstimatePaise":$total,"warnings":[],"rows":[$rows],
            "disclosures":[{"id":"c0","kind":"$kind","disposition":"$disposition",
            "source":${source(instruction, shared)},"rowIds":["row0","row1"]$scope}$extra$backgrounds]}"""
        return requireNotNull(SwiggyBasketReview.parse(wire, instruction, "synthetic-home", "openai",
            expectedContract = SwiggyBasketReview.SCOPED_CONTRACT))
    }

    @Test fun selectedRowsShowExactAttachedSharedAndInlineWording() {
        val review = receipt()
        assertEquals("Verified item subtotal: not available yet. Items still to review: 2.",
            swiggyScopedPreviewSubtotal(receipt(applied = false)))
        val rows = swiggyServerBasketRows(review, null, null) {}
        assertEquals(2, rows.size)
        assertTrue(rows[0].detail.orEmpty().contains("without added sugar"))
        assertFalse(rows[1].detail.orEmpty().contains("without added sugar"))
        for (row in rows) assertTrue(row.detail.orEmpty().contains("salt-free"))
        assertTrue(rows[0].detail.orEmpty().contains("Selected amount: 2 packs"))
        assertTrue(rows[0].detail.orEmpty().contains("₹65 each · ₹130 for 2"))
        assertEquals("Verified item subtotal: ₹170. Items still to review: 0.", swiggyScopedPreviewSubtotal(review))
        assertFalse(review.actionAllowed)
        assertNull(SwiggyCartReviewRequest.buildServer(review))
    }

    @Test fun retainedEnvelopePreservesExactEdgesAndNeverEnablesCartActions() {
        val review = receipt(looseScope = true)
        val disclosure = review.disclosures.single()
        val scope = requireNotNull(disclosure.scope)
        assertEquals("The yogurt and bread must be salt-free.", disclosure.source.text)
        assertEquals("yogurt and bread", scope.anchor.text)
        assertTrue(disclosure.source.startUtf16 < scope.anchor.startUtf16)
        assertTrue(disclosure.source.endUtf16 > scope.requirements.single().source.endUtf16)
        assertEquals(listOf("row0", "row1"), disclosure.rowIds)
        assertNull(SwiggyCartReviewRequest.buildServer(review))
        assertFalse(review.actionAllowed)
    }

    @Test fun overlappingScopeComponentsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            receipt(looseScope = true, anchorOverride = "yogurt and bread must be salt-free")
        }
    }

    @Test fun scopeAnchorOutsideItsEnvelopeIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            receipt(looseScope = true, anchorOverride = "two yogurts without added sugar")
        }
    }

    @Test fun envelopeDoesNotExpandTheExistingDisclosureBudget() {
        val maximal = receipt(looseScope = true, extraBackgrounds = 199)
        assertEquals(200, maximal.disclosures.size)
        assertNull(SwiggyCartReviewRequest.buildServer(maximal))
        assertThrows(IllegalArgumentException::class.java) {
            receipt(looseScope = true, extraBackgrounds = 200)
        }
    }

    @Test fun heldRowKeepsItsExactRequirementsWithoutPromisingAConfirmationThatDoesNotExist() {
        val review = receipt(heldFirst = true)
        var edits = 0
        val rows = swiggyServerBasketRows(review, null, null) { edits++ }
        val held = rows[0]
        assertEquals(review.rows[0].source.text, held.title)
        assertTrue(held.detail.orEmpty().contains("without added sugar"))
        assertTrue(held.detail.orEmpty().contains("salt-free"))
        assertFalse(held.detail.orEmpty().contains("confirm below", ignoreCase = true))
        assertEquals("Not added", held.badge)
        assertEquals(SwiggyStepTone.AMBER, held.tone)
        requireNotNull(held.action).onClick()
        assertEquals(1, edits)
        assertEquals(2, rows.size)
        assertNull(SwiggyCartReviewRequest.buildServer(review))
    }

    @Test fun renderingNeverChangesTheReceiptOrEnablesActions() {
        for (review in listOf(receipt(), receipt(true), receipt(applied = false), receipt(condition = true))) {
            val before = review.rows.map { it.requirements to it.selected }
            repeat(2) { swiggyServerBasketRows(review, null, null) {} }
            assertEquals(before, review.rows.map { it.requirements to it.selected })
            assertFalse(review.actionAllowed)
            assertNull(SwiggyCartReviewRequest.buildServer(review))
        }
    }

    @Test fun sharedNoteIncludesEveryDeclaredOwnerEvenWhenAnOwnerHasNoSelectedProduct() {
        val review = receipt(heldFirst = true)
        var edits = 0
        val note = swiggyScopedDisclosureRows(review) { edits++ }.single()
        assertTrue(note.title.startsWith("This part covers more than one item: 'both salt-free'"))
        review.rows.forEach { assertTrue(note.title.contains(it.source.text)) }
        assertEquals(SwiggyStepTone.AMBER, note.tone)
        requireNotNull(note.action).onClick()
        assertEquals(1, edits)
    }

    @Test fun unappliedScopeAndConditionKeepAllDeclaredOwnersWithoutClaimingSuccess() {
        for (review in listOf(receipt(applied = false), receipt(condition = true))) {
            val note = swiggyScopedDisclosureRows(review) {}.single()
            assertTrue(note.title.startsWith("Beta can't follow this yet:"))
            assertTrue(note.title.contains(review.disclosures.single().source.text))
            review.rows.forEach { assertTrue(note.title.contains(it.source.text)) }
            assertEquals(SwiggyStepTone.AMBER, note.tone)
            assertFalse(review.actionAllowed)
        }
    }

    @Test fun scopedSuppressionDoesNotHideADifferentDisclosureWithIdenticalText() {
        val review = receipt(applied = false, sameTextBackground = true)
        val text = review.disclosures.first().source.text
        assertNotNull(swiggyScopedDisclosureKey(review, review.disclosures[0]))
        assertNull(swiggyScopedDisclosureKey(review, review.disclosures[1]))
        assertEquals(listOf(text), swiggyNoteTextsOutsideScopedDisclosures(review, listOf(text)))
        assertEquals(1, swiggyScopedDisclosureRows(review) {}.size)
    }

    @Test fun oneOwnedScopedNoteReplacesOnlyItsGenericDuplicate() {
        val review = receipt(applied = false)
        val text = review.disclosures.single().source.text
        assertEquals(listOf("unrelated wording"),
            swiggyNoteTextsOutsideScopedDisclosures(review, listOf(text, "unrelated wording")))
    }

    @Test fun previewGuardDoesNotBlameQuantitiesOrClaimCartPlanningSucceeded() {
        val review = receipt()
        val message = swiggyServerRequestBlockedDetail(review, null).orEmpty()
        assertFalse(message.contains("quantity", ignoreCase = true))
        assertFalse(message.contains("cart preview is ready", ignoreCase = true))
        assertTrue(message.contains("Nothing has been added"))
        assertNull(SwiggyCartReviewRequest.buildServer(review))
    }
}
