package com.example.beta

import java.math.BigDecimal
import java.util.Locale

internal enum class GroceryPackDimension { WEIGHT, VOLUME, PIECES, PACKS }

// Spatial specifications are not supported cart units. Keep this vocabulary OUT
// of groceryPackMeasures: existing callers use that function as positive proof.
private const val spatialUnit =
    "(?:sq(?:uare)?\\.?[\\s-]*)?(?:[cmk]?m|mtrs?|(?:centi|milli|kilo)?met(?:re|er)s?|ft|feet|foot|" +
        "in(?:ch(?:es)?)?|yds?|yards?|[\"″′]|मीटर|सेंटीमीटर|फुट|फ़ीट|மீட்டர்|ಮೀಟರ್|মিটার|మీటర్|మీటర్లు)(?:²|2)?"
private val sourceSpatialMeasure = unicodeEvidenceRegex(
    """(?:(?<![\p{L}\p{M}\p{N}_])|(?<=\p{Nd}x))(\p{Nd}+(?:[.,/]\p{Nd}+)*|[\p{L}\p{M}]+|[½¼¾])[\s\p{Pd}]*(?:$spatialUnit)(?![\p{L}\p{M}\p{N}_])""",
)

/** Deny-only, on original words before a splitter can detach a number from its unit. */
internal fun hasNonCartSpatialMeasure(source: String): Boolean = sourceSpatialMeasure.findAll(source).any {
    val atom = it.groupValues[1]
    Character.isDigit(atom.codePointAt(0)) || atom in listOf("½", "¼", "¾") || atom.lowercase(Locale.ROOT) in GROUP_NUMERIC_WORDS ||
        ScopedInterpretedCardinal.value(atom) != null
}

/** Canonical comparison value, separate from product identity and purchase quantity. */
internal data class GroceryPackMeasure private constructor(
    val dimension: GroceryPackDimension,
    val baseValue: BigDecimal,
) {
    companion object {
        fun dimensionOf(unit: String): GroceryPackDimension? = when (unit.lowercase(Locale.ROOT)) {
            "kg", "kgs", "g", "gm", "gms", "gram", "grams" -> GroceryPackDimension.WEIGHT
            "ml", "l", "ltr", "liter", "litre", "liters", "litres" -> GroceryPackDimension.VOLUME
            "pack", "packs" -> GroceryPackDimension.PACKS
            "piece", "pieces", "pc", "pcs", "count", "lozenge", "lozenges", "tablet", "tablets",
            "capsule", "capsules", "sachet", "sachets", "pellet", "pellets", "egg", "eggs",
            "battery", "batteries" -> GroceryPackDimension.PIECES
            else -> null
        }

        fun of(value: BigDecimal, unit: String): GroceryPackMeasure {
            val normalizedUnit = unit.lowercase(Locale.ROOT)
            val dimension = dimensionOf(normalizedUnit) ?: error("Unsupported pack dimension")
            val factor = if (normalizedUnit in setOf("kg", "kgs", "l", "ltr", "liter", "litre", "liters", "litres"))
                BigDecimal(1000) else BigDecimal.ONE
            return GroceryPackMeasure(dimension, value.multiply(factor).stripTrailingZeros())
        }
    }
}

internal val groceryPackMeasurePattern = Regex(
    "\\b(\\d+(?:\\.\\d+)?)\\s*(kg|kgs|g|gm|gms|grams?|ml|l|ltr|lit(?:er|re)s?|pcs?|pieces?|count|packs?|lozenges?|tablets?|capsules?|sachets?|pellets?|eggs?|battery|batteries)\\b",
    RegexOption.IGNORE_CASE,
)

/** Supported nutrient claims are masked; callers must reject unsupported nutrition evidence first. */
internal fun groceryPackMeasures(text: String): Set<GroceryPackMeasure> = groceryPackMeasurePattern
    .findAll(nutritionMeasureEvidence(text).physicalText)
    .map { GroceryPackMeasure.of(it.groupValues[1].toBigDecimal(), it.groupValues[2]) }.toSet()

/** Check the only typed-to-text boundary; source validation still precedes it. */
internal fun GroceryIntentItem.hasExactPackProjection(parsed: com.example.beta.automation.ParsedItem): Boolean {
    if (nutritionMeasureEvidence(parsed.query).unsupported || parsed.strictMatchPhrase == null ||
        nutritionMeasureEvidence(parsed.strictMatchPhrase).unsupported) return false
    val expected = packValue?.let { setOf(GroceryPackMeasure.of(it, packUnit)) }.orEmpty()
    return groceryPackMeasures(parsed.query) == expected &&
        groceryPackMeasures(parsed.strictMatchPhrase) == expected
}
