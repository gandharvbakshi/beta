package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import org.junit.Assert.*
import org.junit.Test

class SwiggySingleSaleNetTest {
    @Test fun realSugarEditionCanBeProposedButNotContradictoryOrNutritionalAmounts() {
        val title="Sugar"; val size="1 kg"; val spin="s1"; val sku="sku1"
        val original=RecommendationCandidate(spin,"$title · $size",skuId=sku,variant=size,
            catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation",spin,sku,CatalogueQuantityFields(variantName=size)),
            catalogueIngredients=sellerTitleFixture(spin,sku,title,size),merchandiseEvidenceRequested=true,
            catalogueUnitPrice=SwiggyShelfUnitPrice(spin,sku,5000))
        val item=prepareSwiggyMcpItems("1 kg sugar") { null }.single()
        val packet=prepareSwiggyMcpItems("one packet of sugar") { null }.single()
        fun proposal(c: RecommendationCandidate): Boolean {
            val row=assessSwiggyIntentQuantity(packet, Recommendations(listOf(c), query=packet.query))
            return resolveSwiggyCartQuantity(row,c) is SwiggyCartQuantityResolution.RetailProposal
        }
        // Divisibility is NOT proof of product contents. The packet is only a proposal.
        assertEquals(1,swiggyMeasuredPackQuantity(item,original))
        assertTrue(proposal(original))
        val quantity=requireNotNull(original.catalogueQuantity)
        // A scalar may be mathematically divisible and still belong to the wrong SKU.
        assertFalse(proposal(original.copy(catalogueQuantity=quantity.copy(skuId="another"))))
        for (bad in listOf(
            original.copy(subtitle="per serving"),
            original.copy(catalogueQuantity=quantity.copy(fields=quantity.fields.copy(quantityDescription="2 kg"))),
            original.copy(label="Protein",variant="20 g",catalogueIngredients=sellerTitleFixture(spin,sku,"Protein","20 g"),
                catalogueQuantity=quantity.copy(fields=CatalogueQuantityFields(variantName="20 g"))),
            original.copy(variant="2 × 1 kg",catalogueQuantity=quantity.copy(fields=CatalogueQuantityFields(variantName="2 × 1 kg"))),
        )) {
            assertNull(swiggyMeasuredPackQuantity(item,bad))
            assertFalse(proposal(bad))
        }
    }

    // Exercise the same checked SKU at final review, not just the measurement parser.
    private fun reviewedCartUnits(source: String, title: String, variant: String, description: String? = null,
                                  sellerNote: String? = null): List<Int>? {
        val item = prepareSwiggyMcpItems(source) { null }.single()
        val spin = "test-spin"; val sku = "test-sku"
        val fields = CatalogueQuantityFields(variantName = variant, quantityDescription = description)
        val offer = RecommendationCandidate(spinId = spin, skuId = sku, label = title, variant = variant,
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku, fields),
            catalogueIngredients = sellerTitleFixture(spin, sku, title, variant, detail = sellerNote),
            merchandiseEvidenceRequested = true)
        val checked = assessSwiggyIntentQuantity(item, Recommendations(listOf(offer), query = item.query))
        return SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to offer), emptySet())
            ?.requestedItems?.map { it.quantity }
    }

    @Test fun netDeclarationLayoutDoesNotConvertAnObjectSpecificationIntoACartTotal() {
        val scalar = "500 g"; val net = "net weight: 500 g"
        val layouts = listOf("1 box; net weight 500 g" to null, scalar to null, net to null,
            scalar to net, net to scalar)
        val accepted = listOf("Kitchen Scale", "Countertop Balance").flatMap { title ->
            layouts.mapNotNull { (variant, desc) ->
                reviewedCartUnits("500 g ${title.lowercase(java.util.Locale.ROOT)}", title, variant, desc)
                    ?.let { "$title: $variant / $desc -> $it" }
            }
        }
        assertEquals("Object specifications must not authorize a cart quantity", emptyList<String>(), accepted)
    }

    @Test fun printedNetFieldSeparatorDoesNotChangeItsRoleOrItsQuantity() {
        val weight = GroceryPackMeasure.of(350.toBigDecimal(), "g")
        val volume = GroceryPackMeasure.of(225.toBigDecimal(), "ml")
        for (separator in listOf(":", ": ", " : ", " ", "\t")) {
            for ((key, scalar, expected) in listOf(Triple("weight", "350 g", weight),
                Triple("volume", "225 ml", volume), Triple("contents", "225 ml", volume),
                Triple("quantity", "350 g", weight))) {
                val label = "Net $key$separator$scalar"
                assertEquals(label, expected, literalNetMetric(label))
            }
            val reviewed = reviewedCartUnits("350 g of kelp flakes", "Kelp Flakes", "350 g", "Net weight${separator}350 g")
            if (separator == "\t") assertNull("Control characters invalidate the original seller field", reviewed)
            else assertEquals("One seller unit of an explicitly requested total: [$separator]", listOf(1), reviewed)
            assertNull("The seller's other field contradicts the quantity",
                reviewedCartUnits("350 g of kelp flakes", "Kelp Flakes", "350 g", "Net weight${separator}350 g", "Net weight 250 g"))
            assertNull("A device's weight is not its working range",
                reviewedCartUnits("350 g kitchen scale", "Kitchen Scale", "350 g", "Net weight${separator}350 g"))
        }
        for (field in listOf("Net weight350 g", "Net weight::350 g", "Net weight\n350 g",
            "Net weight ~350 g", "Net volume 350 g", "Net weight 350 ml", "Not net weight 350 g",
            "Net weight 350 g after dilution", "Net weight 350 g or 250 g", "Net contents 0 g"))
            assertNull(field, literalNetMetric(field))
    }

    @Test fun conflictingPrintedNetDeclarationsCannotHideInAnAlternateTitle() {
        val size = GroceryPackMeasure.of(350.toBigDecimal(), "g")
        val declared = "Net weight 350 g"
        val offer = RecommendationCandidate("spin", "Kelp Flakes", variant = "350 g", skuId = "sku",
            catalogueQuantity = CatalogueQuantityEvidence(1,"search_variation","spin","sku",
                CatalogueQuantityFields(variantName = "350 g", quantityDescription = declared)))
        fun withTitle(extra: String?) = offer.copy(catalogueIngredients =
            sellerTitleFixture("spin","sku","Kelp Flakes", "350 g", extraTitle = extra))
        assertTrue(withTitle(null).hasExplicitNetMetric(size))
        for (extra in listOf("Net weight 250 g", "Net volume: 350 g", "Net weight::350 g"))
            assertFalse(extra, withTitle(extra).hasExplicitNetMetric(size))
    }

    @Test fun aStatedPurchaseTotalMayOwnOneDeclaredNetUnitButNotPreparationYieldOrAnUnprovenDivisor() {
        val scalar = "500 g"; val net = "net weight: 500 g"
        for ((variant, desc) in listOf(scalar to net, net to scalar)) {
            assertEquals("The matching 500 g parcel is one sale unit", listOf(1),
                reviewedCartUnits("500 g of kelp flakes", "Kelp Flakes", variant, desc))
            assertNull("A preparation yield cannot prove the amount of product sold",
                reviewedCartUnits("500 g of pudding mix", "Pudding Mix", variant, desc, "Yields 500 g when prepared"))
            assertNull("Do not round a smaller purchase up to the available parcel",
                reviewedCartUnits("250 g of kelp flakes", "Kelp Flakes", variant, desc))
            assertNull("A matching numeral does not establish that the goods are additive",
                reviewedCartUnits("1 kg of kelp flakes", "Kelp Flakes", variant, desc))
        }
    }

    @Test fun piecesInAPricedOuterNeverBecomeCartUnits() {
        val spin = "s-box"; val sku = "sku-box"
        val noun = "Paper Clips"; val edition = "1 box; 50 pieces"
        val fields = CatalogueQuantityFields(variantName = edition, quantityDescription = "1 box")
        val raw = CatalogueQuantityEvidence(1, "search_variation", spin, sku, fields)
        val offer = RecommendationCandidate(spinId = spin, skuId = sku, label = "$noun · $edition", variant = edition,
            catalogueQuantity = raw, catalogueIngredients = sellerTitleFixture(spin, sku, noun, edition),
            catalogueUnitPrice = SwiggyShelfUnitPrice(spin, sku, 9000), merchandiseEvidenceRequested = true,
            explicitUnitRate = SwiggyShelfUnitPrice(spin, sku, 9000))
        fun resolved(source: String, c: RecommendationCandidate = offer): SwiggyCartQuantityResolution {
            val item = prepareSwiggyMcpItems(source) { null }.single()
            return resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(item, Recommendations(listOf(c))), c)
        }
        val source = "one box of paper clips"
        assertEquals(SwiggyCartQuantityResolution.Exact(1), resolved(source))
        val checked = assessSwiggyIntentQuantity(prepareSwiggyMcpItems(source) { null }.single(), Recommendations(listOf(offer)))
        val repriced = SwiggyShelfUnitPrice(spin, sku, 8200)
        assertFalse(swiggyIntentQuantityCandidateChecked(checked, offer.copy(catalogueUnitPrice = repriced, explicitUnitRate = repriced)))
        for (changed in listOf(offer.copy(catalogueUnitPrice = null), offer.copy(explicitUnitRate = null),
            offer.copy(catalogueUnitPrice = SwiggyShelfUnitPrice(spin, sku, 8000)),
            offer.copy(catalogueUnitPrice = SwiggyShelfUnitPrice(spin, "other", 9000)),
            offer.copy(catalogueQuantity = raw.copy(fields = fields.copy(quantityDescription = "50 pieces"))),
            offer.copy(catalogueQuantity = raw.copy(fields = fields.copy(packSize = "1 box; 51 pieces"))),
            offer.copy(catalogueIngredients = sellerTitleFixture(spin, sku, noun, edition, extraTitle = "Clip Organiser")),
            offer.copy(catalogueIngredients = sellerTitleFixture(spin, sku, noun, edition, detail = "capacity 50 pieces")),
            offer.copy(label = "Paper Clips Dispenser"), offer.copy(catalogueIngredients = null))) {
            assertFalse(resolved(source, changed) is SwiggyCartQuantityResolution.Exact)
        }
        for (other in listOf("50 boxes of paper clips", "50 pieces of paper clips", "a jar of paper clips"))
            assertFalse(other, resolved(other) is SwiggyCartQuantityResolution.Exact)
    }

    private data class Case(val source: String, val title: String, val variant: String,
                            val extra: String? = null, val exact: Boolean = false)

    @Test fun onlyAnExplicitPurchaseAmountAndOneConsistentNetDeclarationEstablishOneUnit() {
        for (c in listOf(
            Case("225 g of kelp flakes", "Kelp Flakes", "1 pouch; net weight 225 g", exact = true),
            Case("330 ml of plum nectar", "Plum Nectar", "1 carton; net volume 330 ml", exact = true),
            Case("225 g of kelp flakes", "Kelp Flakes", "1 pouch; net weight 225 g", "net volume: 225 ml"),
            Case("750 ml of birch syrup", "Birch Syrup", "1 jar; capacity 750 ml", "contents 500 ml"),
            Case("1 litre of barley broth mix", "Barley Broth Mix", "1 packet; prepared yield 1 litre"),
            Case("225 g of kelp flakes", "Kelp Flakes", "1 pouch · 225 g"),
            Case("225 g of cocoa nibs", "Cocoa Nibs", "1 pouch; net weight 250 g"),
            Case("450 g of kelp flakes", "Kelp Flakes", "2 pouches; net weight 225 g each"),
            Case("450 g of kelp flakes", "Kelp Flakes", "1 pouch; net weight 225 g"),
            Case("225 g of kelp flakes", "Kelp Flour", "1 pouch; net weight 225 g"),
            Case("500 g kitchen scale", "Kitchen Scale", "1 box; net weight 500 g"),
            Case("250 ml measuring jug", "Measuring Jug", "1 box; net volume 250 ml"),
        )) {
            val item = prepareSwiggyMcpItems(c.source) { null }.single()
            val offer = RecommendationCandidate(spinId = "s", skuId = "k", label = "${c.title} · ${c.variant}",
                variant = c.variant, catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "s", "k",
                    CatalogueQuantityFields(variantName = c.variant)),
                catalogueIngredients = sellerTitleFixture("s", "k", c.title, c.variant, detail = c.extra))
            val offers = Recommendations(listOf(offer))
            val actual = resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(item, offers), offer)
            val clue = "${c.source} against ${c.variant}: query=${item.query} local=${item.intentQuantityProvenance?.local?.unit} result=$actual"
            if (c.exact) assertEquals(clue, SwiggyCartQuantityResolution.Exact(1), actual)
            else assertFalse(clue, actual is SwiggyCartQuantityResolution.Exact)
        }
    }
}
