package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

class SwiggyDocumentedFoodRoleTest {
    @Test fun aSuggestedPhraseOrADisplaySizeCannotEstablishWhatWasRequestedAndSold() {
        fun sale(title: String, size: String) = RecommendationCandidate(
            spinId = "s", skuId = "k", label = "$title · $size", variant = size,
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "s", "k", CatalogueQuantityFields(variantName = size)),
            catalogueIngredients = sellerTitleFixture("s", "k", title, size),
        )
        val size = requireNotNull(groceryPackMeasures("250 g").single())
        val brown = prepareSwiggyMcpItems("500 g brown rice") { null }.single()
        val white = sale("White Rice", "250 g")
        val changed = brown.copy(strictMatchPhrase = "white rice")
        assertTrue(!white.standardPhysicalContentsProven(changed, size, 2))
        val invented = changed.copy(rawText = "500 g rice", query = "white rice", intentQuantityProvenance = null)
        assertTrue(!white.standardPhysicalContentsProven(invented, size, 2))
        val single = prepareSwiggyMcpItems("250 g white rice") { null }.single()
        assertTrue(!white.copy(catalogueQuantity = null, catalogueIngredients = null)
            .standardPhysicalContentsProven(single, size, 1))
        val named = prepareSwiggyMcpItems("one 500 g pack of white rice") { null }.single()
        assertTrue(resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(named, Recommendations(listOf(white))), white)
            is SwiggyCartQuantityResolution.Held)
    }

    @Test fun onlyCompleteWeighedNamesCanUseTwoMeasuredPacks() {
        fun resolution(query: String, title: String, variant: String = "250 g", sellerSku: String = "k",
                       extra: String? = null, detail: String? = null): SwiggyCartQuantityResolution {
            val c = RecommendationCandidate(
                spinId = "s", skuId = "k", label = "$title · $variant", variant = variant, merchandiseEvidenceRequested = true,
                catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "s", "k", CatalogueQuantityFields(variantName = variant)),
                catalogueIngredients = sellerTitleFixture("s", sellerSku, title, variant, extra, detail),
            )
            val row = prepareSwiggyMcpItems("500 g $query") { null }.single()
            return resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(row, Recommendations(listOf(c))), c)
        }
        for ((wanted, other) in listOf("Black Tea" to "Green Tea", "White Sugar" to "Brown Sugar",
            "Brown Rice" to "White Rice", "Whole Wheat Atta" to "Rice Atta")) {
            val query = wanted.lowercase(java.util.Locale.ROOT)
            assertEquals(query, SwiggyCartQuantityResolution.Exact(2), resolution(query, wanted))
            for ((why, rejected) in listOf(
                "different" to resolution(query, other),
                "different title" to resolution(query, wanted, extra = "$wanted Storage Boxes"),
                "wrong sku" to resolution(query, wanted, sellerSku = "wrong"),
                "remainder" to resolution(query, wanted, variant = "300 g"),
                "capacity" to resolution(query, wanted, detail = "Capacity: 250 g"),
                "object" to resolution("$query jar", "$wanted Jar"),
            )) assertTrue("$query $why: $rejected", rejected is SwiggyCartQuantityResolution.Held)
        }
    }

    @Test fun classificationCannotSwapFoodsOrTurnConflictingMeasuresIntoCartUnits() {
        for ((requested,sold,detail) in listOf(
            Triple("Dark Chocolate","Milk Chocolate",null),
            Triple("Brown Basmati Rice","Milled Basmati Rice",null),
            Triple("Plain Chocolate","Plain Chocolate Mould",null),
            Triple("Dark Chocolate","Dark Chocolate","Net volume: 500 ml"),
            Triple("Milled Basmati Rice","Milled Basmati Rice","Net weight: 250 g"),
        )) {
            val size="500 g"
            val item=prepareSwiggyMcpItems("1000 g $requested") { null }.single()
            val offer=RecommendationCandidate(
                spinId="s",skuId="k",label="$sold · $size",variant=size,
                catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation","s","k",CatalogueQuantityFields(variantName=size)),
                catalogueIngredients=sellerTitleFixture("s","k",sold,size,detail=detail),
            )
            val assessed=assessSwiggyIntentQuantity(item,Recommendations(listOf(offer)))
            assertTrue("$requested / $sold / $detail",resolveSwiggyCartQuantity(assessed,offer) is SwiggyCartQuantityResolution.Held)
        }
    }
}

@RunWith(Parameterized::class)
class SwiggyPhysicalContentsContractProbeTest(
    private val caseName: String,
    private val title: String,
    private val detail: String?,
    private val requestedGrams: Int,
    private val expectedUnits: Int?,
    private val declarationInQuantityField: Boolean,
) {
    @Test fun resolvesPhysicalContentsAgainstTheFrozenExpectation() {
        val source = "$requestedGrams g $title"
        val row = prepareSwiggyMcpItems(source) { null }.single()
        val offer = offer()
        val assessed = assessSwiggyIntentQuantity(row, Recommendations(listOf(offer)))
        val actual = resolveSwiggyCartQuantity(assessed, offer)
        val message = "$caseName checked=${swiggyIntentQuantityCandidateChecked(assessed, offer)} hold=${swiggyCatalogueContentHold(assessed, offer)} actual=$actual"
        val units = expectedUnits
        if (units != null) assertEquals(message, SwiggyCartQuantityResolution.Exact(units), actual)
        else assertTrue(message, actual is SwiggyCartQuantityResolution.Held)
    }

    private fun offer(): RecommendationCandidate {
        val spin = "spin-$caseName"
        val sku = "sku-$caseName"
        val size = "500 g"
        return RecommendationCandidate(
            spinId = spin, skuId = sku, label = "$title · $size", variant = size,
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku,
                if (declarationInQuantityField) CatalogueQuantityFields(variantName = size, quantityDescription = detail)
                else CatalogueQuantityFields(variantName = size)),
            catalogueIngredients = if (declarationInQuantityField) declaredSellerContents(spin, sku, size)
                else sellerTitleFixture(spin, sku, title, size, detail = detail),
        )
    }

    private fun declaredSellerContents(spin: String, sku: String, size: String): CatalogueIngredientEvidence {
        val declared = requireNotNull(detail)
        return requireNotNull(CatalogueIngredientEvidence.parse(JsonValue.Obj(mapOf(
            "version" to JsonValue.Num("1"),
            "source" to JsonValue.Str("search_variation"),
            "spinId" to JsonValue.Str(spin),
            "skuId" to JsonValue.Str(sku),
            "fields" to JsonValue.Obj(mapOf(
                "title" to JsonValue.Str(title),
                "variantName" to JsonValue.Str(size),
                "subTitle" to JsonValue.Str(declared),
                "quantityDescription" to JsonValue.Str(declared),
            )),
        )), spin, sku, emptySet()))
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): Collection<Array<Any?>> = listOf(
            arrayOf<Any?>("milled-basmati-sum", "Milled Basmati Rice", "Net weight: 500 g", 1000, 2, true),
            arrayOf<Any?>("covering-chocolate-unit", "Plain Covering Chocolate", "Net weight: 500 g", 500, 1, true),
            arrayOf<Any?>("white-chocolate-conflicting-quantity", "White Chocolate", "Net weight: 250 g", 500, null, true),
            arrayOf<Any?>("milled-rice-load-not-weight", "Milled Basmati Rice", "Load capacity: 500 g", 500, null, false),
            arrayOf<Any?>("chocolate-mould-not-food", "Dark Chocolate Mould", null, 1000, null, false),
            arrayOf<Any?>("rice-storage-not-food", "Basmati Rice Storage Bin", null, 500, null, false),
            arrayOf<Any?>("dark-chocolate-variant-only", "Dark Chocolate", null, 500, 1, false),
            arrayOf<Any?>("dark-chocolate-net-weight-500", "Dark Chocolate", "Net weight: 500 g", 500, 1, false),
            arrayOf<Any?>("dark-chocolate-net-weight-1000", "Dark Chocolate", "Net weight: 500 g", 1000, 2, false),
            arrayOf<Any?>("basmati-rice-variant-only", "Basmati Rice", null, 500, 1, false),
            arrayOf<Any?>("basmati-rice-net-weight-500", "Basmati Rice", "Net weight: 500 g", 500, 1, false),
            arrayOf<Any?>("basmati-rice-net-weight-1000", "Basmati Rice", "Net weight: 500 g", 1000, 2, false),
            arrayOf<Any?>("masoor-dal-variant-only", "Masoor Dal", null, 500, 1, false),
            arrayOf<Any?>("masoor-dal-net-weight-500", "Masoor Dal", "Net weight: 500 g", 500, 1, false),
            arrayOf<Any?>("masoor-dal-net-weight-1000", "Masoor Dal", "Net weight: 500 g", 1000, 2, false),
            arrayOf<Any?>("rolled-oats-variant-only", "Rolled Oats", null, 500, 1, false),
            arrayOf<Any?>("rolled-oats-net-weight-500", "Rolled Oats", "Net weight: 500 g", 500, 1, false),
            arrayOf<Any?>("rolled-oats-net-weight-1000", "Rolled Oats", "Net weight: 500 g", 1000, 2, false),
            arrayOf<Any?>("storage-tin-capacity", "Storage Tin", "Capacity: 500 g", 500, null, false),
            arrayOf<Any?>("steel-sculpture-object-weight", "Steel Sculpture", "Object specification weight: 500 g", 500, null, false),
            arrayOf<Any?>("soup-powder-prepared-yield", "Soup Powder", "Prepared yield: 500 g; dry contents: 20 g", 500, null, false),
            arrayOf<Any?>("cocoa-powder-net-weight-contradiction", "Cocoa Powder", "Net weight: 250 g", 500, null, false),
            arrayOf<Any?>("dark-chocolate-quantity-net-500", "Dark Chocolate", "Net weight: 500 g", 500, 1, true),
            arrayOf<Any?>("dark-chocolate-quantity-net-1000", "Dark Chocolate", "Net weight: 500 g", 1000, 2, true),
            arrayOf<Any?>("basmati-rice-quantity-net-500", "Basmati Rice", "Net weight: 500 g", 500, 1, true),
            arrayOf<Any?>("basmati-rice-quantity-net-1000", "Basmati Rice", "Net weight: 500 g", 1000, 2, true),
            arrayOf<Any?>("masoor-dal-quantity-net-500", "Masoor Dal", "Net weight: 500 g", 500, 1, true),
            arrayOf<Any?>("masoor-dal-quantity-net-1000", "Masoor Dal", "Net weight: 500 g", 1000, 2, true),
            arrayOf<Any?>("rolled-oats-quantity-net-500", "Rolled Oats", "Net weight: 500 g", 500, 1, true),
            arrayOf<Any?>("rolled-oats-quantity-net-1000", "Rolled Oats", "Net weight: 500 g", 1000, 2, true),
        )
    }
}
