package com.example.beta

import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only selects the first read-only route. Passing this check proves nothing about a seller or cart. */
class SwiggyBasicFastLaneTest {
    private fun parse(text: String) = prepareSwiggyMcpItems(text) { null }
    private fun fast(text: String, items: List<ParsedItem> = parse(text)) =
        SwiggyStandardFirstPreview.canStartWithCatalogue(text, items)

    @Test fun basicNamesAndOwnedMeasuresKeepTheirQuickPath() {
        for (text in listOf(
            "black pepper",
            "bread, butter and milk",
            "500 g poha and black pepper",
            "500 g poha and black pepper and 250 ml dish soap",
        )) assertTrue("Expected catalogue-first: $text", fast(text))
    }

    @Test fun aCountedUnitStillInsideTheProductNameNeedsWholeSourceInterpretation() {
        for (text in listOf("2 bars bathing soap, 1 toothpaste", "3 tubes tomato paste", "2 cans baked beans")) {
            val row = parse(text).first()
            assertTrue("Fixture needs a counted product: $text", row.quantity is Quantity.Count)
            assertFalse("Don't search for an unbound selling unit as part of the name: $text", fast(text))
        }
        // This path exists only after provider consent. A plain list need not use it at all.
        assertTrue(fast("bread, butter and milk"))
        assertTrue(fast("Two boxes of tissues and a bottle of shampoo."))
    }

    @Test fun listIntroductionsAndSeparateConstraintsAreNotProducts() {
        for (text in listOf(
            "For the kids, get alphabet pasta, tomato puree and basil.",
            "From the spice shelf, a packet of black peppercorns, hing and ajwain please.",
            "For tomorrow's picnic, get apples, lemonade and buns.",
            "From the cleaning cupboard, washing powder and a sponge please.",
            "Milk and biscuits; the milk must be low fat.",
            "Get butter and paneer only if both are available.",
            "Replace rice with oats and leave the salt out.",
        )) assertFalse("Expected whole-source review: $text", fast(text))
    }

    @Test fun nonEmptyRowsMustBelongToThisInstructionInThisOrder() {
        val text = "bread, butter and milk"
        val rows = parse(text)
        assertTrue(fast(text, rows))
        assertFalse(fast(text, rows.reversed()))
        assertFalse(fast(text, rows.dropLast(1)))
        assertFalse(fast(text, rows + rows.last()))
        assertFalse(fast(text, listOf(rows.first().copy(rawText = "rice")) + rows.drop(1)))
        assertFalse(fast(text, listOf(rows.first().copy(query = "rice")) + rows.drop(1)))
        assertFalse(fast("bread, butter and milk without sugar", rows))
        assertFalse(fast(text, emptyList()))
    }

    @Test fun plausibleNumericSignalsCannotOverrideTheAmountsOriginalOwner() {
        val text = "500 g poha and black pepper"
        val rows = parse(text)
        assertTrue(fast(text, rows))
        assertFalse(fast(text, listOf(rows.first().copy(quantity = Quantity.Count(5), quantitySignal = "500 g")) + rows.drop(1)))
        assertFalse(fast(text, rows.dropLast(1) + rows.last().copy(quantity = Quantity.Count(2), quantitySignal = "two")))
        assertFalse(fast("250 g poha and black pepper", rows))
    }

    @Test fun anExplicitPacketProposalIsNotAnUnboundSiblingCount() {
        val text = "Four bottles of water and one packet of glucose biscuits, please."
        val rows = parse(text)
        assertTrue(fast(text, rows))
        assertFalse(fast(text, rows.dropLast(1) + rows.last().copy(quantity = Quantity.Count(9))))
        assertFalse(fast(text, rows.dropLast(1) + rows.last().copy(query = "biscuits")))
        assertFalse(fast("Four bottles of water and one packet of glucose biscuits only if both are available."))
    }

    @Test fun catalogueCanUseFullyOwnedRetailCountsButNotDamagedCountsOrConditions() {
        for (text in listOf("Two 100 g bars of bathing soap and a tube of toothpaste, please.",
                "Two boxes of tissues and a bottle of shampoo.")) {
            val rows = parse(text)
            assertTrue(text, fast(text,rows))
            assertFalse(fast(text,listOf(rows.first().copy(quantity=Quantity.Count(9))) + rows.drop(1)))
            assertFalse(fast(text,listOf(rows.first().copy(query="other goods")) + rows.drop(1)))
            assertFalse(fast(text, rows.dropLast(1)))
        }
        assertFalse(fast("Two bars of bathing soap and a tube of toothpaste only if both are available."))
        assertFalse(fast("A bottle of dishwashing liquid, two scrub pads and paper napkins."))
        assertFalse(fast("A tube of toothpaste and three lemons."))
    }

    @Test fun privateCatalogueCanSearchNamedRetailAndIndependentlyProvenPieceSiblings() {
        val prefix = "Two 500 g packs of Sunfield whole wheat atta and "
        for (produce in listOf("cucumber", "apple")) {
            val instruction = "${prefix}one $produce"
            val rows = parse(instruction)
            assertEquals(instruction, 2, rows.size)
            val retail = rows.first()
            val single = rows.last()
            assertEquals(Quantity.Count(2), retail.quantity)
            assertNotNull(retail.validNamedRetailReceipt())
            assertEquals("one $produce", single.rawText)
            assertEquals(produce, single.query)
            assertEquals(Quantity.Count(1), single.quantity)
            assertTrue(single.logicalPieceCount)
            assertNotNull(standardSingletonProduce(single.rawText))
            assertFalse("The explicit conservative gate still holds: $instruction",
                SwiggyStandardFirstPreview.canStartWithCatalogue(instruction, rows, allowProvenPieceSiblings = false))
            assertTrue(instruction, SwiggyStandardFirstPreview.canStartWithCatalogue(instruction, rows,
                allowProvenPieceSiblings = true))
        }
    }

    @Test fun privateCatalogueDoesNotUseDamagedOrUnownedPieceOrRetailEvidence() {
        val prefix = "Two 500 g packs of Sunfield whole wheat atta and "
        val instruction = "${prefix}one cucumber"
        val rows = parse(instruction)
        assertEquals(2, rows.size)
        val (retail, single) = rows
        fun privateRoute(text: String, candidates: List<ParsedItem> = parse(text)) =
            SwiggyStandardFirstPreview.canStartWithCatalogue(text, candidates, allowProvenPieceSiblings = true)

        for ((reason, damaged) in listOf(
            "different piece count" to single.copy(quantity = Quantity.Count(2)),
            "weight substituted for the source count" to single.copy(quantity = Quantity.Weight(250)),
            "piece provenance removed" to single.copy(intentQuantityProvenance = null),
            "foreign noun read into the same source" to single.copy(query = "apple"),
            "raw part not owned by source" to single.copy(rawText = "one apple"),
            "identity scope unproven" to single.copy(unprovenIdentityScope = true),
        )) assertFalse(reason, privateRoute(instruction, listOf(retail, damaged)))

        assertFalse("broken retail count", privateRoute(instruction, listOf(retail.copy(quantity = Quantity.Count(3)), single)))
        assertFalse("broken retail identity", privateRoute(instruction, listOf(retail.copy(query = "other goods"), single)))
        assertFalse("foreign source", privateRoute("${prefix}one apple", rows))
        assertFalse("unowned condition", privateRoute("$instruction only if both are available", rows))
        assertFalse("reordered source", privateRoute(instruction, rows.reversed()))
        assertFalse("unproven pad count", privateRoute("A bottle of dishwashing liquid, two scrub pads and paper napkins."))
        assertFalse("malformed piece count", privateRoute("${prefix}one two cucumber"))
    }
}
