package com.example.beta

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GroceryIntentRequestRevisionDeviceTest {
    @Test
    fun androidCharacterBoundariesRejectEveryPartialComplexClusterAndAllowWholeCluster() {
        val clusters = listOf(
            "👨‍👩‍👧‍👦", // ZWJ family
            "👍🏽", // skin-tone modifier
            "🇮🇳", // regional-indicator flag
            "✈️", // variation selector
            "\r\n", // CRLF grapheme
            "क्ष", // Indic consonant + virama + consonant
            "e\u0301", // combining accent before the following space
        )

        clusters.forEach { cluster ->
            val instruction = "A${cluster} B"
            val root = GroceryIntentRequestRevision.begin(instruction)
            val start = 1
            for (boundary in 1 until cluster.length) {
                val partial = instruction.substring(start, start + boundary)
                assertNull("partial UTF-16 cluster boundary=$boundary",
                    root.replace(root, GroceryIntentReviewV2Quote(partial, start, start + boundary), "X"))
            }
            val whole = GroceryIntentReviewV2Quote(cluster, start, start + cluster.length)
            assertEquals("AX B", root.replace(root, whole, "X")?.instruction)
        }
    }

    @Test
    fun androidRevisionPreservesAllTwentyRowsAndSurroundingConditions() {
        val rows = (1..20).map { "item$it" }
        val instruction = rows.joinToString(", ") + "; no peanuts; deliver after 6 pm"
        val root = GroceryIntentRequestRevision.begin(instruction)
        val start = instruction.indexOf("item11")
        val revised = requireNotNull(root.replace(root,
            GroceryIntentReviewV2Quote("item11", start, start + "item11".length), "item eleven"))
        val expected = rows.map { if (it == "item11") "item eleven" else it }
            .joinToString(", ") + "; no peanuts; deliver after 6 pm"

        assertEquals(expected, revised.instruction)
        assertEquals(20, revised.instruction.substringBefore(';').split(", ").size)
        assertTrue(revised.instruction.endsWith("; no peanuts; deliver after 6 pm"))
    }

    @Test
    fun androidExpectedBaseRejectsCrossRootAndSiblingBranchSnapshots() {
        val instruction = "rice and milk"
        val root = GroceryIntentRequestRevision.begin(instruction)
        val otherRoot = GroceryIntentRequestRevision.begin(instruction)
        val quote = GroceryIntentReviewV2Quote("rice", 0, 4)

        assertNull(root.replace(otherRoot, quote, "oats"))
        val left = requireNotNull(root.replace(root, quote, "oats"))
        val right = requireNotNull(root.replace(root, quote, "oats"))
        val milkStart = left.instruction.indexOf("milk")
        assertNull(left.replace(right,
            GroceryIntentReviewV2Quote("milk", milkStart, milkStart + "milk".length), "curd"))
    }
}
