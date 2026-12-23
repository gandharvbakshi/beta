package com.example.beta

import org.junit.Assert.*
import org.junit.Test

class SwiggySaleDeclarationTest {
    private val ids = """"spinId":"s","skuId":"k""""
    private fun offer(title: String, label: String, paise: Int = 4500) =
        """{$ids,"label":"$title · $label","variant":"$label","catalogueUnitPrice":{"version":1,"source":"search_variation_inr_contract_v1",$ids,"currency":"INR","amountPaise":$paise},"catalogueQuantity":{"version":1,"source":"search_variation",$ids,"fields":{"quantityDescription":"$label"}},"catalogueSaleDeclaration":{"version":1,"source":"search_variation_declared_count",$ids,"title":"$title","quantityDescription":"$label","amountPaise":$paise}}"""
    private fun row(json: String) = SwiggyMcpClient.parseRecommendationBatch("""{"results":[{"candidates":[$json]}]}""").single()
    private fun checked(text: String, rec: SwiggyMcpClient.Recommendations) =
        assessSwiggyIntentQuantity(prepareSwiggyMcpItems(text) { null }.single(),rec)

    @Test fun unqualifiedRequestMeansOneSkuAndNeverAnInnerCount() {
        val r = row(offer("Garbage Bags","30 bags")); val c = r.candidates.single()
        val i = checked("garbage bags",r)
        assertEquals(SwiggyCartQuantityResolution.Exact(1),resolveSwiggyCartQuantity(i,c))
        assertTrue(resolveSwiggyCartQuantity(i,c.copy(saleDeclaration=null)) is SwiggyCartQuantityResolution.Held)
        assertNotNull(swiggyDefaultSaleUnitIssue(checked("30 garbage bags",r),c))
        for (bad in listOf(c.copy(subtitle="10 bags"), c.copy(catalogueIngredientsInvalid=true),
            c.copy(catalogueQuantity=null), c.copy(catalogueUnitPrice=null), c.copy(variant="60 bags"))) {
            assertFalse(bad.saleDeclaration!!.matches(bad))
        }
    }
    @Test fun packetIsAReviewedOuterNotAnExactCountAndConsentDoesNotSurviveAChangedPrice() {
        val r = row(offer("Wheat Rusks","1 packet")); val c = r.candidates.single()
        for ((text,n) in listOf("a packet of rusks" to 1,"two packets of rusks" to 2)) {
            val i = checked(text,r)
            val proposal = resolveSwiggyCartQuantity(i,c) as SwiggyCartQuantityResolution.RetailProposal
            assertEquals(n,proposal.cartUnits); assertEquals("1 packet",proposal.packSize)
            val binding = requireNotNull(swiggyQuantityProposalBinding(0,i,c))
            assertNotEquals(binding,swiggyQuantityProposalBinding(0,i,row(offer("Wheat Rusks","1 packet",4600)).candidates.single()))
            assertNull(swiggyQuantityProposalBinding(0,i,c.copy(saleDeclaration=null)))
            assertNull(swiggyQuantityProposalBinding(0,i,c.copy(skuId="other")))
            assertNull(swiggyQuantityProposalBinding(0,i,row(offer("Wheat Rusks","1 box")).candidates.single()))
        }
    }
    @Test fun missingMalformedOrDisagreeingObservationVetoesEveryCopyInEitherOrder() {
        val raw=offer("Paper Napkins","40 napkins")
        val first=row(raw)
        for (other in listOf(raw.replace("catalogueSaleDeclaration","ignoredField"), raw.replace("declared_count","wrong"),
            raw.replace("\"title\":", "\"title\":\"Extra title\",\"title\":"), raw.replace("\"k\"","\"different\""),
            raw.replace("\"s\"","\"another\""), raw.replace("4500","4600"),raw.replace("40 napkins","60 napkins"))) {
            val second=row(other)
            for (group in listOf(listOf(first,second),listOf(second,first))) {
                val result=SwiggyMcpClient.reconcileCatalogueVetoes(group)
                assertTrue(result.flatMap { it.candidates }.all { it.saleDeclaration == null })
            }
        }
    }
}
