package com.example.beta

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class BasketLearningContractTest {
    private val basket = UUID.randomUUID().toString()
    private val review = UUID.randomUUID().toString()
    @Test fun reportsAndVotesNeverUseProductOrOrderIdentifiers() {
        assertEquals("size", BasketEvent.wrong(basket,review,0,"size").fields["reason"])
        assertTrue(runCatching { BasketEvent.wrong(basket,review,25,"size") }.isFailure)
        assertTrue(runCatching { BasketEvent.wrong(basket,review,1,"my private product") }.isFailure)
        assertTrue(runCatching { BasketEvent.vote(basket,"pending_payment","up") }.isFailure)
        assertNotEquals(BasketEvent.vote(basket,"verified_cart","up").key, BasketEvent.vote(basket,"confirmed_order","up").key)
        assertTrue(runCatching { BasketEvent.vote("actual-order-123","confirmed_order","up") }.isFailure)
    }
    @Test fun sameRowReportAndOrderRatingHaveStableActionKeys() {
        assertEquals(BasketEvent.wrong(basket,review,0,"size").key,BasketEvent.wrong(basket,review,0,"size").key)
        assertEquals(BasketEvent.vote(basket,"confirmed_order","up").key,BasketEvent.vote(basket,"confirmed_order","down").key)
        assertNotEquals(BasketEvent.wrong(basket,review,0,"size").key,BasketEvent.wrong(basket,review,1,"size").key)
        val a=UUID.randomUUID().toString();val b=UUID.randomUUID().toString()
        assertNotEquals(BasketEvent.vote(basket,"confirmed_order","up",a).key,BasketEvent.vote(basket,"confirmed_order","up",b).key)
        assertEquals(BasketEvent.vote(basket,"confirmed_order","up",a).fields.keys,setOf("stage","rating"))
    }
    @Test fun revisionsMustBelongToTwoDifferentReviews() {
        assertTrue(runCatching { BasketEvent.review(basket,review,review) }.isFailure)
        val event=BasketEvent.review(basket,UUID.randomUUID().toString(),review)
        assertEquals("revision_applied",event.kind)
        assertEquals(review,event.fields["baseReviewId"])
    }
    @Test fun correctionPreviewDoesNotHighlightUnchangedSiblingsOrCallActions(){
        val first=SwiggyStepRow("curd","regular 500g","To add")
        val sibling=SwiggyStepRow("milk","500 ml","To add")
        val updated=first.copy(detail="usual brand 1kg")
        val changes=changedReviewRows(listOf(first,sibling),listOf(updated,sibling))
        assertEquals(listOf(first.detail,updated.detail),changes.map{it.detail})
        assertEquals(listOf("Before","After · selected"),changes.map{it.badge})
        assertTrue(changedReviewRows(listOf(sibling),listOf(sibling)).isEmpty())
    }
}
