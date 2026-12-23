package com.example.beta

import com.example.beta.SwiggyMcpClient.CatalogueBrandEvidence
import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.ParsedItem
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Independent Standard-path cases: the original adjective is a requirement even
 * when no exclusion was separately emitted. A maker is not a nutrition claim. */
@RunWith(Parameterized::class)
class SwiggyNamedDietaryPropertyTest(
    private val caseName: String,
    private val request: String,
    private val title: String,
    private val subtitle: String?,
    private val maker: String?,
    private val allowed: Boolean,
) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun cases(): List<Array<Any?>> = listOf(
            arrayOf("frozen conflict", "sugar-free drinking chocolate", "Sugar-Free Drinking Chocolate", "Contains added cane sugar", null, false),
            arrayOf("spaced adjective", "sugar free lemon tea", "Sugar Free Lemon Tea", "Ingredients: tea, lemon, sugar", null, false),
            arrayOf("joined adjective", "sugarfree biscuits", "Sugarfree Biscuits", "Ingredients: wheat flour, sugar, milk", null, false),
            arrayOf("zero sugar", "zero sugar cola", "Zero Sugar Cola", "Contains added sugar", null, false),
            arrayOf("weaker claim only", "sugar-free jam", "Jam - No Added Sugar", null, null, false),
            arrayOf("maker alone", "sugar-free cookies", "Sugar Free Cookies", null, "Sugar Free", false),
            arrayOf("clean named drink", "sugar-free drinking chocolate", "Sugar-Free Drinking Chocolate", null, null, true),
            arrayOf("clean zero claim", "zero sugar cola", "Zero Sugar Cola", null, null, true),
            arrayOf("sweetener brand as product", "sugar free", "Sugar Free Gold", null, "Sugar Free", true),
            arrayOf("ordinary product", "chocolate cookies", "Chocolate Cookies", "Ingredients: cocoa, wheat flour, sugar", null, true),
        )
    }

    @Test fun originalPropertyAppliesToEligibilityAndTheActualReviewOfferList() {
        val item = ParsedItem(rawText = request, query = request)
        assertEquals(emptyList<String>(), item.avoidPhrases)
        val fields = mutableMapOf("title" to JsonValue.Str(title))
        if (subtitle != null) fields["subTitle"] = JsonValue.Str(subtitle)
        val spin = "s"
        val sku = "k"
        val original = JsonValue.Obj(mapOf(
            "version" to JsonValue.Num("1"), "source" to JsonValue.Str("search_variation"),
            "spinId" to JsonValue.Str(spin), "skuId" to JsonValue.Str(sku), "fields" to JsonValue.Obj(fields),
        ))
        val candidate = RecommendationCandidate(spinId = spin, skuId = sku, label = title,
            catalogueIngredients = requireNotNull(CatalogueIngredientEvidence.parse(original, spin, sku, emptySet())),
            catalogueBrand = maker?.let { CatalogueBrandEvidence(it, spin, sku, "search_variation") })
        assertEquals(caseName, allowed, isSwiggyCandidateAllowed(item, candidate))
        val ranked = Recommendations(candidates = listOf(candidate), suggested = candidate)
        assertEquals(caseName, if (allowed) listOf(candidate) else emptyList(),
            swiggyEligibleDisplayOffers(item, ranked, 5).map { it.offer })
    }
}
