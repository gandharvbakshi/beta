package com.example.beta.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InstructionParserTest {
    @Test
    fun parserVersion_tracksLearningContract() {
        assertEquals("2026.09.16.1", InstructionParser.PARSER_VERSION)
    }

    @Test
    fun parse_keepsMaggiMinuteDescriptorOutOfQuantities() {
        for (descriptor in listOf("2 Minute", "2-Minute", "two minute")) {
            val items = InstructionParser.parse("Tata Crystal Salt 1 kg and MAGGI $descriptor Noodles 280 g")
            assertEquals(2, items.size)
            assertEquals(Quantity.Weight(1000), items[0].quantity)
            assertEquals(Quantity.Weight(280), items[1].quantity)
            assertEquals("maggi 2 minute noodles", items[1].query)
        }
    }

    @Test
    fun parse_preservesExplicitCountBeforeMaggiMinuteDescriptor() {
        val items = InstructionParser.parse("2 Maggi 2 Minute noodles and 3 apples")
        assertEquals(2, items.size)
        assertEquals("maggi 2 minute noodles", items[0].query)
        assertEquals(Quantity.Count(2), items[0].quantity)
        assertEquals(Quantity.Count(3), items[1].quantity)
    }

    @Test
    fun parse_stripsLeadingCommandPrefixForSingleItem() {
        val items = InstructionParser.parse("get me apples")

        assertEquals(1, items.size)
        assertEquals(ParsedItem(rawText = "apples", query = "apples"), items[0])
    }

    @Test
    fun parse_splitsCommaSeparatedMultiItemOrders() {
        val items = InstructionParser.parse("order apples, bananas,  milk ")

        assertEquals(3, items.size)
        assertEquals(ParsedItem(rawText = "apples", query = "apples"), items[0])
        assertEquals(ParsedItem(rawText = "bananas", query = "bananas"), items[1])
        assertEquals(ParsedItem(rawText = "milk", query = "milk"), items[2])
    }

    @Test
    fun parse_lowercasesQueriesForSearchButKeepsTrimmedRawText() {
        val items = InstructionParser.parse("Order Butter , Apple , Notebook")

        assertEquals(3, items.size)
        assertEquals("Butter", items[0].rawText)
        assertEquals("butter", items[0].query)
        assertEquals("Apple", items[1].rawText)
        assertEquals("apple", items[1].query)
        assertEquals("Notebook", items[2].rawText)
        assertEquals("notebook", items[2].query)
    }

    @Test
    fun parse_dropsEmptyItemsAndPreservesPlainInput() {
        val items = InstructionParser.parse("  add   bread, ,  eggs ,, ")

        assertEquals(2, items.size)
        assertEquals(ParsedItem(rawText = "bread", query = "bread"), items[0])
        assertEquals(ParsedItem(rawText = "eggs", query = "eggs"), items[1])
    }

    @Test
    fun parse_extractsLeadingCountForSingleItem() {
        val items = InstructionParser.parse("order 2 butter")

        assertEquals(1, items.size)
        assertEquals("butter", items[0].query)
        assertEquals(Quantity.Count(2), items[0].quantity)
        assertEquals("2 butter", items[0].backendInputText())
    }

    @Test
    fun parse_keepsTrailingPieceAndPackCountsInsideProductVariant() {
        val items = InstructionParser.parse(
            "Pampers Premium Care Pant Style Baby Diapers small medium 70 pieces, tissues 2 packs"
        )

        assertEquals(2, items.size)
        assertEquals(
            listOf(
                "pampers premium care pant style baby diapers small medium 70 pieces",
                "tissues 2 packs",
            ),
            items.map { it.query },
        )
        assertEquals(listOf(Quantity.Default, Quantity.Default), items.map { it.quantity })
    }

    @Test
    fun parse_translatesHindiAndKannadaProductTermsToEnglishQueries() {
        val hindiItems = InstructionParser.parse("order दूध, मक्खन और पेंसिल")
        val kannadaItems = InstructionParser.parse("order ಹಾಲು, ಬೆಣ್ಣೆ ಮತ್ತು ಪೆನ್ಸಿಲ್")

        assertEquals(listOf("milk", "butter", "pencil"), hindiItems.map { it.query })
        assertEquals(listOf("milk", "butter", "pencil"), kannadaItems.map { it.query })
    }

    @Test
    fun parse_stripsTrailingCartDirectionPhrases() {
        val singleItem = InstructionParser.parse("add vicks to cart")
        val mixedItems = InstructionParser.parse("please add milk to my cart, butter into the cart")

        assertEquals(listOf("vicks"), singleItem.map { it.query })
        assertEquals(listOf("milk", "butter"), mixedItems.map { it.query })
    }

    @Test
    fun parse_modalShoppingRequestsKeepTheImperativeItemsAndConstraints() {
        val cases = listOf(
            "Can you get cumin powder and 250 g of frozen sweet corn?" to
                "get cumin powder and 250 g of frozen sweet corn?",
            "Could you kindly bring 500 g milk without lactose?" to "bring 500 g milk without lactose?",
            "Would you please add 2 apples and 1 l juice without added sugar?" to
                "add 2 apples and 1 l juice without added sugar?",
            "can YOU kindly pick up 2 bars of soap?" to "pick up 2 bars of soap?",
        )
        for ((spoken, imperative) in cases) {
            val control = InstructionParser.parseShoppingList(imperative)
            assertFalse(imperative, control.isEmpty())
            assertEquals(spoken, control.map(::shoppingMeaning),
                InstructionParser.parseShoppingList(spoken).map(::shoppingMeaning))
        }
        val measured = InstructionParser.parseShoppingList(cases.first().second)
        assertEquals(listOf("cumin powder", "frozen sweet corn"), measured.map { it.query })
        assertEquals(listOf(Quantity.Default, Quantity.Weight(250)), measured.map { it.quantity })
    }

    @Test
    fun parse_doesNotStripCanFromAContainerOrQuotedProduct() {
        val cases = listOf(
            "Can you get a can of beans?" to "get a can of beans?",
            "Could you get a paint can?" to "get a paint can?",
            "Would you kindly get \"Paint Can\"?" to "get \"Paint Can\"?",
        )
        for ((spoken, imperative) in cases) {
            val control = InstructionParser.parseShoppingList(imperative).single()
            val actual = InstructionParser.parseShoppingList(spoken).single()
            assertEquals(spoken, shoppingMeaning(control), shoppingMeaning(actual))
            assertEquals(spoken, control.rawText, actual.rawText)
            assertTrue(spoken, "\\bcan\\b".toRegex(RegexOption.IGNORE_CASE).containsMatchIn(actual.rawText))
        }
    }

    @Test
    fun parse_doesNotTurnModalQuestionsNegationOrConditionsIntoShoppingCommands() {
        val affirmative = InstructionParser.parseShoppingList("get milk?").map(::shoppingMeaning)
        assertEquals(1, affirmative.size)
        for (input in listOf(
            "Can you check if milk is in stock?",
            "Would you please check whether milk is available?",
            "Could you please not get milk?",
            "Can you not get milk?",
            "Could you get milk only if it is unsweetened?",
            "Don't get milk?",
        )) assertNotEquals(input, affirmative, InstructionParser.parseShoppingList(input).map(::shoppingMeaning))
    }

    private fun shoppingMeaning(item: ParsedItem) = item.copy(rawText = "", parserConfidence = 1.0f)
}
