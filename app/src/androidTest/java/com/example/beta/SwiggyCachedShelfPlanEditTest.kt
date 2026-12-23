package com.example.beta

import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.beta.SwiggyMcpClient.CartPlan
import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.SwiggyMcpClient.RequestedItem
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.hamcrest.CoreMatchers.startsWith
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Inert host and a manually completed synthetic plan transport; no real shopper/account/cart. */
@RunWith(AndroidJUnit4::class)
class SwiggyCachedShelfPlanEditTest {
    private data class Read(val address: String, val rows: List<RequestedItem>, val callback: SwiggyCallback<CartPlan>) {
        fun reply(token: String) {
            val plan = CartPlan(rows.map {
                SwiggyMcpClient.CartPlanChange(it.spinId, "add", it.displayName, 0, it.quantity)
            }, existingItemCount = 0, confirmationToken = token, cartMutationEnabled = false,
                snapshot = SwiggyMcpClient.CartPlanSnapshot(emptyList(), rows.map {
                    SwiggyMcpClient.CartPlanItem(it.spinId, it.quantity, it.skuId)
                }))
            assertTrue("fixture is a safe same-SKU plan", isSafeSwiggyCartPlan(plan, rows))
            callback(SwiggyMcpClient.SwiggyMcpResult.Success(plan))
        }
    }

    private fun candidate(id: String, label: String) = RecommendationCandidate(
        spinId = "spin-$id", skuId = "sku-$id", label = label, variant = "100 g",
        catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "spin-$id", "sku-$id",
            CatalogueQuantityFields(variantName = "100 g")),
        catalogueUnitPrice = SwiggyShelfUnitPrice("spin-$id", "sku-$id", 5000L))

    @Test fun replacementAndKeepUseCachedOffersAndIndependentReadOnlyPlans() = exercise(revokeAddress = false)

    @Test fun addressRevokedInPostPlanPickerCannotReuseCachedOffersOrOldPlan() = exercise(revokeAddress = true)

    private fun exercise(revokeAddress: Boolean) {
        val first = candidate("first", "Morning Coffee")
        val other = candidate("other", "Evening Coffee")
        val oats = candidate("oats", "Oats")
        val observeAccess = AtomicBoolean(false)
        val rawSiblingReads = AtomicInteger()
        // This raw list remains readable: the test records a traversal that a fresh full-shelf
        // eligibility scan would make. Access to the detached, already-projected offers is fine.
        val rawSibling = object : AbstractList<RecommendationCandidate>() {
            override val size get() = 1
            override fun get(index: Int): RecommendationCandidate {
                require(index == 0)
                if (observeAccess.get()) rawSiblingReads.incrementAndGet()
                return oats
            }
        }
        val address = SwiggyMcpClient.SwiggyAddress("synthetic-edit-address", "Synthetic")
        val items = prepareSwiggyMcpItems("coffee and oats") { null }
        assertEquals(listOf("coffee", "oats"), items.map { it.query })
        val shelf = listOf(Recommendations(listOf(first, other), suggested = first, query = "coffee"),
            Recommendations(rawSibling, suggested = oats, query = "oats"))
        val requests = mutableListOf<Read>()
        val started = CountDownLatch(1)
        val projections = AtomicInteger()
        val commerce = AtomicInteger()
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        var owner: SwiggyVoiceOrderCoordinator? = null
        var restoreTelemetry: () -> Unit = {}
        fun field(name: String) = SwiggyVoiceOrderCoordinator::class.java.getDeclaredField(name).apply { isAccessible = true }
        fun title(value: String) = onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText(value)))
        fun changeCoffee() {
            onView(withContentDescription("Change coffee")).inRoot(isDialog()).perform(scrollTo(), click())
            title("Which coffee do you want?")
        }
        fun assertRead(index: Int, choice: RecommendationCandidate) {
            assertEquals(index+1, requests.size)
            val call = requests[index]
            assertEquals(address.id, call.address)
            assertEquals(listOf(choice, oats).map { Triple(it.spinId, it.skuId, 1) },
                call.rows.map { Triple(it.spinId, it.skuId, it.quantity) })
        }
        try {
            scenario.onActivity { host ->
                // A fake review must not become a real analytics event, even on an opted-in device.
                val priorTelemetry = BetaTelemetry.instance
                restoreTelemetry = { BetaTelemetry.instance = priorTelemetry }
                BetaTelemetry.instance = null
                val coordinator = SwiggyVoiceOrderCoordinator(host, announce = {}, onReconnectRequired = {},
                    listedSaleUnitPreview = false, readIntentSelection = { GroceryIntentSelection.Disabled },
                    planCartRequest = { id, rows, callback -> requests += Read(id, rows.toList(), callback); started.countDown() },
                    checkReviewedCart = { _, _ -> commerce.incrementAndGet(); error("No cart readback") },
                    beforeApply = { commerce.incrementAndGet(); false },
                    onCheckoutRequested = { commerce.incrementAndGet(); error("No checkout") },
                    beforeStandardShelfProjection = { projections.incrementAndGet(); Unit })
                owner = coordinator
                // planCart reads a constraints store even for an empty list. Never read the
                // owner's store; a synthetic unique basename remains absent throughout the test.
                field("fulfillmentStore").set(coordinator, GroceryIntentConstraintStore(host, "edit-test-${UUID.randomUUID()}"))
                field("running").setBoolean(coordinator, true)
                field("hostResumed").setBoolean(coordinator, true)
                field("operationGeneration").setLong(coordinator, 7L)
                field("selectedAddressId").set(coordinator, address.id)
                field("selectedAddressAtElapsedRealtime").setLong(coordinator, android.os.SystemClock.elapsedRealtime())
                field("draftRecommendations").set(coordinator, shelf)
                coordinator.javaClass.getDeclaredMethod("prepareStandardShelf", Long::class.javaPrimitiveType,
                    SwiggyMcpClient.SwiggyAddress::class.java, List::class.java, List::class.java,
                    GroceryIntentSelection.Enabled::class.java).apply { isAccessible = true }
                    .invoke(coordinator, 7L, address, items, shelf, null)
            }
            assertTrue("initial worker reached fake plan", started.await(15, TimeUnit.SECONDS))
            scenario.onActivity {
                assertRead(0, first)
                requests[0].reply("synthetic-initial")
                val cached = field("standardShelf").get(owner)
                val projectedRows = cached.javaClass.getDeclaredField("rows").apply { isAccessible = true }.get(cached)
                val detached = ((field("reviewedRequest").get(owner) as SwiggyCartReviewRequest).origin as SwiggyCartReviewOrigin.Parsed).items
                assertEquals(projectedRows, detached)
                assertNotSame("real plan callback copied the source list", projectedRows, detached)
                observeAccess.set(true)
            }
            title("Check these cart changes")
            changeCoffee()
            if (revokeAddress) {
                scenario.onActivity { assertTrue(owner!!.clearRememberedAddress()) }
            }
            onView(withText(startsWith("Evening Coffee"))).inRoot(isDialog()).perform(scrollTo(), click())
            if (revokeAddress) {
                scenario.onActivity {
                    requests[0].reply("synthetic-obsolete")
                    assertRead(0, first)
                    assertNull(field("reviewedRequest").get(owner))
                    assertFalse(owner!!.isActive())
                }
            } else {
                scenario.onActivity {
                    assertRead(1, other)
                    // The first plan must not become review authority again while its replacement is pending.
                    requests[0].reply("synthetic-obsolete")
                    assertNull(field("reviewedRequest").get(owner))
                    requests[1].reply("synthetic-replacement")
                }
                title("Check these cart changes")
                changeCoffee()
                onView(withText("Keep the suggestion")).inRoot(isDialog()).perform(scrollTo(), click())
                scenario.onActivity { assertRead(2, first); requests[2].reply("synthetic-kept") }
                title("Check these cart changes")
                onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).check(matches(withText("Done")))
            }
            assertEquals("unchanged raw sibling was never scanned after plan", 0, rawSiblingReads.get())
            assertEquals("only initial worker projection", 1, projections.get())
            assertEquals(0, commerce.get())
        } finally {
            try {
                scenario.onActivity { try { owner?.cancel() } finally { restoreTelemetry() } }
            } finally { scenario.close() }
        }
    }
}
