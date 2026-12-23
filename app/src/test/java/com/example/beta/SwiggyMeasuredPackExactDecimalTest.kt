package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** An unsupported same-dimension measurement must not vanish when a second field looks valid. */
class SwiggyMeasuredPackExactDecimalTest {
    private fun checkOffer(pack: String, variant: String?, expectedDivisor: Int?, liquid: Boolean = false,
                           expectedCart: Int? = null, netContents: String? = null,
                           product: String = if (liquid) "sunflower oil" else "wheat flour") {
        val item = ParsedItem(if (liquid) "1 L $product" else "1 kg $product", product,
            if (liquid) Quantity.Volume(1_000) else Quantity.Weight(1_000))
        val spin = "test-spin"
        val sku = "test-sku"
        val offer = if (netContents == null) RecommendationCandidate(spin, "$product $pack", variant, skuId = sku)
        else RecommendationCandidate(spin, product, variant, skuId = sku,
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku,
                CatalogueQuantityFields(variantName = variant, packSize = pack, subTitle = netContents)),
            catalogueIngredients = sellerTitleFixture(spin, sku, product, variant, detail = netContents))
        val divisor = swiggyMeasuredPackQuantity(item, offer)
        val resolved = resolveSwiggyCartQuantity(item, offer)
        val request = SwiggyCartReviewRequest.build(listOf(item), mapOf(0 to offer), emptySet())
        assertEquals("measure / resolution / final review for $pack and $variant",
            listOf(expectedDivisor, expectedCart, expectedCart), listOf(divisor,
                (resolved as? SwiggyCartQuantityResolution.Exact)?.cartUnits,
                request?.requestedItems?.single()?.quantity))
        if (expectedCart == null) {
            assertEquals("not a retail proposal", true, resolved is SwiggyCartQuantityResolution.Held)
            assertNull(request)
        } else assertEquals(sku, request?.requestedItems?.single()?.skuId)
    }

    @Test fun extraPrecisionCannotRoundToAnExactGramOrMillilitre() {
        checkOffer("1.00000000000000000001 kg", null, null)
        checkOffer("0.99999999999999999999 L", null, null, liquid = true)
    }

    @Test fun disagreementCannotBeRoundedAwayOrDroppedAsUnrepresentable() {
        checkOffer("1 kg", "1.00000000000000000001 kg", null)
        checkOffer("500.4 g", "1 kg", null)
        checkOffer("2147483648 g", "1 kg", null)
        checkOffer("1 L", "500.4 ml", null, liquid = true)
    }

    @Test fun ordinaryDisagreementAndOutOfRangeOrNonintegralSolePackStillHold() {
        checkOffer("1 kg", "500 g", null)
        checkOffer("2147483648 g", null, null)
        checkOffer("0.3333333333333333 kg", null, null)
    }

    @Test fun equivalentFractionalKilogramDisplayMeasuresCannotAuthorizeCartUnits() {
        checkOffer("0.25 kg", "250 g", 4)
    }
    @Test fun equivalentFractionalLitreDisplayMeasuresCannotAuthorizeCartUnits() {
        checkOffer("0.5 L", "500 ml", 2, liquid = true)
    }

    @Test fun equivalentFractionalKilogramsStillGiveFourUnitsWithSameSkuNetWeight() {
        checkOffer("0.25 kg", "250 g", 4, expectedCart = 4, netContents = "Net weight: 250 g")
    }
    @Test fun equivalentFractionalLitresStillGiveTwoUnitsWithSameSkuNetVolume() {
        checkOffer("0.5 L", "500 ml", 2, liquid = true, expectedCart = 2, netContents = "Net volume: 500 ml")
    }

    @Test fun documentedFoodCategoryIsNotPurchaseEvidenceByItself() {
        for (food in listOf("barley flour","bajra flour","pearl millet flour","jowar flour","sorghum flour","ragi flour")) {
            checkOffer("0.25 kg","250 g",4,expectedCart=4,netContents="Net weight: 250 g",product=food)
            checkOffer("0.25 kg","250 g",4,product=food)
        }
        for (nonfood in listOf("wheat flour storage tin","ragi flour scoop","barley flour mill")) {
            checkOffer("0.25 kg","250 g",4,netContents="Net weight: 250 g",product=nonfood)
        }
    }
}
