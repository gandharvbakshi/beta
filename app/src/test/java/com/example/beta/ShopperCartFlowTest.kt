package com.example.beta

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class ShopperCartFlowTest {
    private val grant = GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.DEEPSEEK,
        GroceryIntentContract.INTERPRETED, 42, shopperPreview = true, shopperPick = true, shopperCart = true)
    private val request = ShopperPreviewSession().begin("tea, rice, soap", "home", "deepseek",
        ShopperPreviewSession.PICK_CONSENT, 42, 1000)!!
    private val picks = ShopperPreviewReceipt.decode("""
        {"version":"shopper-preview-v1","provider":"deepseek","consentVersion":"shopper-pick-v3",
         "requestId":"${request.requestId}","addressId":"home","rows":[
         {"source":"tea","status":"selected","reason":"matched","offer":{"spinId":"A","skuId":"S","name":"Tea","pack":"250 g","cartUnits":2,"unitPricePaise":5000}},
         {"source":"rice","status":"selected","reason":"matched","offer":{"spinId":"B","skuId":"T","name":"Rice","pack":"1 kg","cartUnits":1,"unitPricePaise":7000}},
         {"source":"soap","status":"suggested","reason":"check_product","offer":{"name":"Soap","pack":"100 g","cartUnits":1,"unitPricePaise":3000}}]}
    """.trimIndent(), request)
    private val draft = picks.cartDraft(request, grant)
    private val before = """[{"spinId":"A","skuId":"S","quantity":1},{"spinId":"B","skuId":"T","quantity":1},{"spinId":"C","skuId":"U","quantity":3}]"""
    private val after = before.replaceFirst("quantity\":1", "quantity\":2")
    private fun plan(address: String = "home", signed: String = after, shown: String = after): SwiggyMcpClient.CartPlan {
        val claim = """{"version":2,"addressId":"$address","cartAddressId":"alternate","expectedCartAddressId":"alternate","proposedItems":$signed,"expiresAt":5000}"""
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(claim.toByteArray()) + "." + "x".repeat(43)
        return SwiggyMcpClient.parseCartPlan("""{"existingItems":$before,"proposedItems":$shown,
            "changes":[{"spinId":"A","displayName":"Tea","fromQuantity":1,"toQuantity":2}],
            "confirmationToken":"$token","expiresAt":5000,"cartMutationEnabled":true}""")
    }
    @Test fun singleNativePlanPreservesEarlierLinesAndOmitsUnverifiedSuggestions() {
        assertEquals(listOf("S","T"), draft.targets.map { it.skuId })
        assertEquals(listOf(2,1), draft.targets.map { it.quantity })
        assertTrue(draft.targets.none { "quantityMode" in SwiggyMcpClient.requestedItemPayload(it) })
        val plan = plan()
        val receipt = StandardCartReceipt.fromShopperCart(draft, plan)
        val token = plan.confirmationToken!!
        assertEquals(listOf("To add","Already in cart","Check product · Not selected"), receipt.itemReviewRows().map { it.badge })
        assertEquals(true, receipt.itemReviewRows().first().detail?.contains("Cart: 1 → 2"))
        assertFalse(AddressNext.Plan.preview(request.words,grant)!!.isCurrent(GroceryIntentSelection.Disabled))
        assertEquals(3, receipt.plan!!.snapshot!!.proposedItems.last().quantity)
        assertTrue(receipt.permitsApply(request.words,"home",request.requestId,token,1000,2000,4999))
        assertFalse(receipt.permitsApply(request.words,"work",request.requestId,token,1000,2000,4999))
        assertFalse(receipt.permitsApply(request.words,"home",request.requestId,token,1000,2000,5000))
        assertFalse(receipt.permitsApply(request.words,"home",request.requestId,token,1000,91000,4999))
        assertFalse(receipt.permitsApply("changed","home",request.requestId,token,1000,2000,4999))
        assertFalse(receipt.permitsApply(request.words,"home",request.requestId,"other",1000,2000,4999))
    }
    @Test fun cartCannotComeFromOldPreviewOrStaleChoices() {
        for (old in listOf(grant.copy(shopperCart=false),grant.copy(revision=41),grant.copy(mode=GroceryIntentPreferences.Mode.GEMINI)))
            assertTrue(runCatching { picks.cartDraft(request, old) }.isFailure)
        var recorded = 0
        val next = AddressNext.Plan.preview(request.words, grant)!!
        next.updateDeliveryChoice { recorded++ }
        assertEquals(1, recorded)
        assertEquals(grant, next.revised(request.words).shopper)
        assertFalse(next.isCurrent(grant.copy(revision=43)))
    }
    @Test fun planCannotChangeItemsOrUseUnverifiedSnapshot() {
        val swap = after.replace("\"S\"","\"Z\"")
        val extra = after.replace("quantity\":3","quantity\":4")
        val more = after.replace("quantity\":2","quantity\":3")
        for (bad in listOf(null, plan(address="other"), plan(signed=swap), plan(signed=swap,shown=swap),
            plan(signed=extra,shown=extra),plan(signed=more,shown=more),plan().copy(snapshot=null),
            plan().copy(confirmationToken=null))) {
            assertTrue(runCatching { StandardCartReceipt.fromShopperCart(draft,bad) }.isFailure)
        }
        val disabled = StandardCartReceipt.fromShopperCart(draft,plan().copy(cartMutationEnabled=false))
        assertFalse(disabled.permitsApply(request.words,"home",request.requestId,plan().confirmationToken!!,1000,2000,4999))
    }
}
