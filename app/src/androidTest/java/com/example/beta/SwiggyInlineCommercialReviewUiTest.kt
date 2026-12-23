package com.example.beta

import android.widget.RadioButton
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import org.hamcrest.CoreMatchers.allOf
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.not
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SwiggyInlineCommercialReviewUiTest {
    private enum class PendingShelf { CURRENT, PAUSED, ADDRESS_CLEARED, ADDRESS_CLEARED_THROW, PARTIAL_CHOICE, PARTIAL_SINGLE }

    @Test fun currentStandardShelfKeepsMainResponsiveAndShowsUnpricedReadOnlyReview() =
        delayedStandardShelf(PendingShelf.CURRENT)

    @Test fun pausedStandardShelfNeverPublishesOrPlansAfterWorkerRelease() = delayedStandardShelf(PendingShelf.PAUSED)

    @Test fun changedAddressNeverPublishesOldStandardShelfOrPlans() = delayedStandardShelf(PendingShelf.ADDRESS_CLEARED)

    @Test fun delayedStandardShelfFailureAfterAddressChangeNeverShowsStaleErrorOrPlans() =
        delayedStandardShelf(PendingShelf.ADDRESS_CLEARED_THROW)

    @Test fun partialStandardShelfKeepsHeldRowAndBothUnselectedSiblingSizes() = delayedStandardShelf(PendingShelf.PARTIAL_CHOICE)

    @Test fun partialStandardShelfRequiresExplicitSkipBeforeShowingSingleUnpricedSibling() =
        delayedStandardShelf(PendingShelf.PARTIAL_SINGLE)

    private fun delayedStandardShelf(state: PendingShelf) {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val finished = CountDownLatch(1)
        val offMain = AtomicBoolean(); val published = AtomicBoolean(); val attemptedCommerce = AtomicInteger()
        val address = SwiggyMcpClient.SwiggyAddress("synthetic","Synthetic")
        val partial = state == PendingShelf.PARTIAL_CHOICE || state == PendingShelf.PARTIAL_SINGLE
        val rows = prepareSwiggyMcpItems(if (partial) "tea and coffee" else "coffee") { null }
        val offers = if (state == PendingShelf.PARTIAL_CHOICE) listOf(pack(100,null),pack(200,null)) else listOf(pack(100,null))
        val shelf = (if (partial) listOf(Recommendations(emptyList(),query="tea")) else emptyList()) +
            Recommendations(offers,query="coffee")
        assertEquals(if (partial) listOf("tea","coffee") else listOf("coffee"),rows.map { it.query })
        val forcedFailure = AtomicBoolean()
        val scenario = ActivityScenario.launch(ComponentActivity::class.java) // Inert host, not the shopping Activity.
        lateinit var owner: SwiggyVoiceOrderCoordinator
        lateinit var job: Job
        var cleanup: (() -> Unit)? = null
        fun field(name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
        try {
            scenario.onActivity { activity ->
                owner = SwiggyVoiceOrderCoordinator(activity,announce={
                    if (field("previewOnlyShelf").get(owner) === shelf) published.set(true)
                },onReconnectRequired={},
                    listedSaleUnitPreview=true, planCartRequest={ _,_,_ -> attemptedCommerce.incrementAndGet(); Unit },
                    checkReviewedCart={ _,_ -> attemptedCommerce.incrementAndGet(); Unit },
                    beforeApply={ attemptedCommerce.incrementAndGet(); false },
                    onCheckoutRequested={ attemptedCommerce.incrementAndGet(); Unit },
                    beforeStandardShelfProjection={
                        offMain.set(android.os.Looper.myLooper() !== android.os.Looper.getMainLooper())
                        entered.countDown()
                        // A regression onto Main must fail the test, not deadlock ActivityScenario.
                        if (offMain.get()) check(release.await(15,TimeUnit.SECONDS))
                        if (state == PendingShelf.ADDRESS_CLEARED_THROW) {
                            forcedFailure.set(true)
                            error("Synthetic projection failure")
                        }
                    })
                field("running").setBoolean(owner,true); field("hostResumed").setBoolean(owner,true)
                cleanup = { owner.cancel(); Unit }
                field("operationGeneration").setLong(owner,7L)
                field("selectedAddressId").set(owner,address.id)
                field("draftRecommendations").set(owner,shelf)
                owner.javaClass.getDeclaredMethod("prepareStandardShelf",Long::class.javaPrimitiveType,
                    SwiggyMcpClient.SwiggyAddress::class.java,List::class.java,List::class.java,
                    GroceryIntentSelection.Enabled::class.java).apply { isAccessible = true }
                    .invoke(owner,7L,address,rows,shelf,null)
                job = field("standardShelfJob").get(owner) as Job
                // Completion includes the Main publication attempt, not merely the end of the worker hook.
                job.invokeOnCompletion { finished.countDown() }
            }
            assertTrue("worker reached the projection seam",entered.await(10,TimeUnit.SECONDS))
            assertTrue("projection must run off Main",offMain.get())
            scenario.onActivity {
                assertTrue(android.os.Looper.myLooper() === android.os.Looper.getMainLooper())
                assertTrue("Main processed this action with the worker still blocked",release.count == 1L && !job.isCompleted)
                when (state) {
                    PendingShelf.CURRENT, PendingShelf.PARTIAL_CHOICE, PendingShelf.PARTIAL_SINGLE -> Unit
                    PendingShelf.PAUSED -> owner.onHostPaused()
                    PendingShelf.ADDRESS_CLEARED, PendingShelf.ADDRESS_CLEARED_THROW -> assertTrue(owner.clearRememberedAddress())
                }
            }
            release.countDown()
            assertTrue("worker and publication attempt completed",finished.await(15,TimeUnit.SECONDS))
            assertEquals(state == PendingShelf.ADDRESS_CLEARED_THROW,forcedFailure.get())
            if (state == PendingShelf.CURRENT || partial) {
                if (state == PendingShelf.PARTIAL_SINGLE) {
                    assertTrue(!published.get())
                    onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText("One item needs your help")))
                    onView(withText("Not added")).inRoot(isDialog()).check(matches(isDisplayed()))
                    assertEquals(0,attemptedCommerce.get())
                    onView(withText("Review 1 matched item")).inRoot(isDialog()).perform(scrollTo(),click())
                }
                onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText("Review your basket")))
                if (state == PendingShelf.PARTIAL_CHOICE) {
                    onView(withText("No matching pack was found.")).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
                    for (size in listOf("100 g","200 g")) onView(allOf(isAssignableFrom(RadioButton::class.java),
                        withText(containsString(size)))).inRoot(isDialog()).perform(scrollTo()).check(matches(allOf(
                            isDisplayed(),not(isChecked()),withText(containsString("Price not shown by shop.")))))
                } else {
                    onView(withText(containsString("Price not shown by shop."))).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
                }
                onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo())
                    .check(matches(allOf(withText("Add to cart"),not(isEnabled()))))
            } else {
                scenario.onActivity {
                    assertTrue(field("previewOnlyShelf").get(owner) == null)
                    assertTrue(!owner.isActive())
                    val step = field("stepDialog").get(owner)
                    val dialog = step.javaClass.getDeclaredField("dialog").apply { isAccessible = true }.get(step) as android.app.Dialog
                    assertTrue("a stale completion must not render even a failure screen",!dialog.isShowing)
                    if (state == PendingShelf.PAUSED) assertTrue(job.isCancelled)
                }
                onView(withId(R.id.swiggyStepTitle)).check(doesNotExist())
            }
            assertEquals(state == PendingShelf.CURRENT || partial,published.get())
            assertEquals(0,attemptedCommerce.get())
        } finally {
            release.countDown()
            scenario.onActivity { cleanup?.invoke() }
            scenario.close()
        }
    }

    private fun openReview(coordinator: SwiggyVoiceOrderCoordinator, items: List<ParsedItem>,
                           shelf: List<Recommendations>, eligible: List<List<RecommendationCandidate>>? = null) {
        val cls = coordinator.javaClass
        cls.getDeclaredField("running").apply { isAccessible = true }.setBoolean(coordinator, true)
        cls.getDeclaredField("hostResumed").apply { isAccessible = true }.setBoolean(coordinator, true)
        cls.getDeclaredField("draftRecommendations").apply { isAccessible = true }.set(coordinator, shelf)
        cls.getDeclaredMethod("chooseCandidate", Long::class.javaPrimitiveType, SwiggyMcpClient.SwiggyAddress::class.java,
            List::class.java, List::class.java, Int::class.javaPrimitiveType, List::class.java,
            Boolean::class.javaPrimitiveType, List::class.java).apply { isAccessible = true }
            .invoke(coordinator, 0L, SwiggyMcpClient.SwiggyAddress("synthetic", "Synthetic"), items,
                shelf, 0, mutableListOf<SwiggyMcpClient.RequestedItem>(), false, eligible)
    }

    private fun pack(size: Int, paise: Long?, name: String = "Coffee", priceSku: String = "sku-$size"): RecommendationCandidate {
        val ids = """"spinId":"spin-$size","skuId":"sku-$size""""
        val v = "$size g"
        val evidence = """"version":1,"source":"search_variation",$ids"""
        val price = paise?.let { ""","catalogueUnitPrice":{"version":1,"source":"search_variation_explicit_unit_rate","spinId":"spin-$size","skuId":"$priceSku","currency":"INR","amountPaise":$it}""" }.orEmpty()
        val raw = """{"results":[{"query":"$name","candidates":[{$ids,"label":"$name","variant":"$v",
            "catalogueQuantity":{$evidence,"fields":{"variantName":"$v"}},
            "catalogueIngredients":{$evidence,"fields":{"title":"$name","variantName":"$v"}}$price}]}]}"""
        return SwiggyMcpClient.parseRecommendationBatch(raw).single().candidates.single()
    }

    @Test fun privateExactShelfShowsEveryUnitAndLinePriceWithoutPlanning() = checkExactPrivateShelf(false)

    @Test fun privateShelfTapKeepsTheListedTubeOutOfTheVerifiedSubtotalAndCart() {
        val instruction = "one tube of toothpaste and 200 g coffee"
        val items = prepareSwiggyMcpItems(instruction) { null }
        assertEquals(2, items.size)
        val ids = """"spinId":"spin-tube","skuId":"sku-tube""""
        val tube = SwiggyMcpClient.parseRecommendations("""{"candidates":[{
            $ids,"label":"Toothpaste · 100 g tube","variant":"100 g tube",
            "catalogueQuantity":{"version":1,"source":"search_variation",$ids,"fields":{"variantName":"100 g tube"}},
            "catalogueIngredients":{"version":1,"source":"search_variation",$ids,"fields":{"title":"Toothpaste","variantName":"100 g tube"}},
            "catalogueUnitPrice":{"version":1,"source":"search_variation_explicit_unit_rate",$ids,"currency":"INR","amountPaise":8800}
        }]}""").candidates.single()
        val shelf = listOf(tube, pack(100, 2345)).mapIndexed { i, offer ->
            Recommendations(listOf(offer), suggested = offer, query = swiggyCatalogueLookup(items[i]).first)
        }
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        val finished = CountDownLatch(1)
        val attempts = AtomicInteger()
        fun unexpected(): Nothing {
            attempts.incrementAndGet()
            error("A private preview must not make a model or commerce request")
        }
        lateinit var owner: SwiggyVoiceOrderCoordinator
        fun field(name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
        try {
            scenario.onActivity { activity ->
                val consent = GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.INTERPRETED)
                val address = SwiggyMcpClient.SwiggyAddress("fixture-only", "Fixture only")
                val now = 10_000L
                val window = SwiggyPrivateShelfWindow(AddressNext.Server(instruction, consent), address.id, now, now)
                owner = SwiggyVoiceOrderCoordinator(activity, announce = {}, onReconnectRequired = { unexpected() },
                    listedSaleUnitPreview = true, serverBasketReviewEnabled = true, readIntentSelection = { consent },
                    monotonicNow = { now }, reviewBasketRequest = { _, _ -> unexpected() },
                    planCartRequest = { _, _, _ -> unexpected() }, checkReviewedCart = { _, _ -> unexpected() },
                    beforeApply = { unexpected() }, onCheckoutRequested = { unexpected() },
                    readShelfBatch = SwiggyShelfReader { _, _, _, _, _, _, _, _, _, _ -> unexpected() })
                // Bind only in-memory context; do not select an address or touch the saved draft.
                field("running").setBoolean(owner, true)
                field("hostResumed").setBoolean(owner, true)
                field("operationGeneration").setLong(owner, 7L)
                field("selectedAddressId").set(owner, address.id)
                field("selectedAddressAtElapsedRealtime").setLong(owner, now)
                field("serverInstruction").set(owner, instruction)
                field("activeIntentSelection").set(owner, consent)
                field("draftRecommendations").set(owner, shelf)
                field("privateShelfWindow").set(owner, window)
                owner.javaClass.getDeclaredMethod("prepareStandardShelf", Long::class.javaPrimitiveType,
                    SwiggyMcpClient.SwiggyAddress::class.java, List::class.java, List::class.java,
                    GroceryIntentSelection.Enabled::class.java, SwiggyPrivateShelfWindow::class.java
                ).apply { isAccessible = true }.invoke(owner, 7L, address, items, shelf, consent, window)
                (field("standardShelfJob").get(owner) as Job).invokeOnCompletion { finished.countDown() }
            }
            assertTrue("Private projection and publication completed", finished.await(15, TimeUnit.SECONDS))
            fun message(part: String) = onView(withId(R.id.swiggyStepMessage)).inRoot(isDialog())
                .check(matches(withText(containsString(part))))
            fun protectedPreview() {
                onView(withText(containsString("Coffee · 100 g — ₹23.45 each · ₹46.9 for 2"))).inRoot(isDialog())
                    .perform(scrollTo()).check(matches(isDisplayed()))
                message("Verified item subtotal: ₹46.9. Items still to review: 1.")
                onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo())
                    .check(matches(allOf(withText("Add to cart"), isDisplayed(), not(isEnabled()))))
                for (label in listOf("Checkout", "Place order", "Confirm order"))
                    onView(withText(containsString(label))).inRoot(isDialog()).check(doesNotExist())
            }
            fun tubeChoice() = onView(allOf(isAssignableFrom(RadioButton::class.java),
                withText(containsString("100 g tube")))).inRoot(isDialog())
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText("Review your basket")))
            protectedPreview()
            tubeChoice().perform(scrollTo()).check(matches(allOf(isDisplayed(), not(isChecked()),
                withText(containsString("Choose one sale unit as listed")), withText(containsString("₹88 each")))))
                .perform(click())
            tubeChoice().perform(scrollTo()).check(matches(allOf(isDisplayed(), isChecked(),
                withText(containsString("₹88 each")), withText(containsString("does not confirm how many individual containers")))))
            message("physical container count is not confirmed")
            protectedPreview()
            scenario.onActivity { assertTrue((field("draftCandidates").get(owner) as Map<*, *>).isEmpty()) }
            assertEquals(0, attempts.get())
        } finally {
            scenario.onActivity {
                runCatching { (field("stepDialog").get(owner) as SwiggyOrderStepDialog).dismiss() }
            }
            scenario.close()
        }
    }

    /** Known audited interpretation + production backend reply over fictional shelf (not live model/stock). */
    @Test fun assembledMealRequestShowsBothPricedOuterOffersWithoutAuthorisingThem() {
        val compressed = "H4sIAAAAAAACCu1YyXLjNhD9FRbO8hSpjaJyy1o+xHE8lblMXCwIbNKIKZCDRbLi0r+nAVCidjuW7UPik7gA3f263+uG+EjmXAIZPxJWCS0p0+kMpOKVIGNSyIqBXFxwoUFo9yNrCRqyi1mXdIiEbwZ3q1TCjMOcjLU00CFcKLxg2hv5uZIBzEBwUQQa6Di45yIrF8FE2ic0+IvKoMqDGqgwOpgYjU4CKrJAz6tAoy37tpAAwq5Rn9CvqoxkkHIN05RVRmgy7nYIKymfKjL++kgEnSImsmUT930zVGiuF2QctTepERwNEG+oQ2rK7tMZLQ1aEKYsmyfNKiNUDYznHLI2ARk6ve0QeGClyVZ3TZAaHuy+wzjRhADIVIqxSzTKqE9aTksFy84aSAt/C0X3vVEcLslpFGhEVnNfF7xIsfrwQMYh8gTrZ5n3XtWyb2iBrFstfYXyKVPXlcScFM1Su/d4NjaArCyvQPh7G9gSY5nxDARzwqwln1K5sJdPRqOp1KnReTQk4x6mGES2uh10l5vh2kiXG+FQXU03XTxhrRctm7j9xq2ETrFbKJ8KI6hSvBCQpcJMQXLmHW9xIdrjwtsS/gwiHFXA2URAyy+gwvF4Nos3iLeKFyf/hgo+sFP2huFZZLjdW4uLv97i40lZsXtc3TQQfGKn1Dq91GS2uo+kHVmOARfuxcWs1zQ3UDrNEaidXtxOCxLGYdKPutDNY8Z6g34SJ2EeTqIEukMKYdLNWb87SkajYY+NYppDL8/pKBlG4SDqDycTcrypKYX+fHzrjMqqtKzG0Ul56Tip1jSEVPG/YbUEiaqp3mUpQb2T/YwekNGbeEeSHPK+FodLw+pyzZvTg3+XUjvtxTKqCWqCkeBJxIjMZ93C5QzWGdhz/PL22Hh0zWjXV3jYmTuq7Omju207PgPNyxV+Ck102NmnXbtxsmV39Ny63C5ti7mDMrfW8YxoSu3lgnK0HWx73Aee4AyTyTNkoF+qai4usQ2TL1F/EI5sbPfGPfjcHfbcg2ZeXHtj368qPcOOS53SI2v6u0CADubAizsd9AZhUOCakk6g3N0b/GnCcBIHx7dhC7Epi/r9Ff1tsEQBleyOoCYqxoyUtmUrp0ns+7SsCgO/r+fYRseKWhE1NlIXvJsVneekAIdamSln1KO+8jk5DmHVGX4ExSSvm4O6W09s3dYRXwpkXMa94t8o6IyruqSLq5OFPBuSYpX9mzMKN9D9gZ3w2lfzmdhSeKhLzrh2XTSVyNTnwW0YYXl/eXWDD+jUnluuKVeeS2G4dP3UFAVOK3v2+KD/B/3/V/Rvvyf8UImcy2lzXvYfFeZU2pNEc7bh68pc21/WjAw31FYDph2WgT/AnJwuyW7cSSuvX5ylaz92N7WFdrfKgTi2tNVubIV1bE8jrHj4/ro6iP24ro4hOEZCm/3X19UTQW/r6lAFz8bzfqI6iPW0qOLh0yPlg/MfnP/vcf5V5gi+u+NKV3Jx4z8gqM931H0h8maal7/JDPFeuq9LTmKYlyl9QMc+Uv0rq2+A2vLgX8IpYBbsEFLwU/NV58tGug4E075eLv8BGSME4asXAAA="
        val bytes = java.util.zip.GZIPInputStream(android.util.Base64.decode(compressed, android.util.Base64.NO_WRAP).inputStream()).use { it.readBytes() }
        assertEquals("21342130393f58b786898b9f51b30cf2b1ba795620f5cf90e5e7218d9c6d0654",
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(java.util.Locale.ROOT,it) })
        val fixture = org.json.JSONObject(bytes.toString(Charsets.UTF_8))
        val source = "For evening tea: kindly bring a jar of peanut butter and two tins of green peas."
        val prepared = GroceryIntentInterpretedReview.parse(fixture.getJSONObject("wire").toString(), source).prepareForReview()
        val rows = prepared.items
        val fields = SwiggyMcpClient.recommendationBatchFields("synthetic-address", rows.map(::swiggyRecommendationQuery),
            rows.map { it.strictMatchPhrase }, rows.map { it.ingredientProvenance }, rows, GroceryIntentProvider.DEEPSEEK)
        val shelf = SwiggyMcpClient.reconcileCatalogueVetoes(fields.parse(fixture.getJSONObject("shelf").toString()))
        val checked = rows.mapIndexed { i, item -> assessSwiggyIntentQuantity(item, shelf[i]) }
        val types = checked.mapIndexed { i, item ->
            val candidate = swiggyUsableCandidates(item, shelf[i]).single()
            assertEquals(candidate,swiggyAutomaticPackChoice(item,listOf(candidate),shelf[i].suggested))
            resolveSwiggyCartQuantity(item,candidate)
        }
        // Exact SKU units can still require the shopper's separate pack confirmation.
        assertEquals(listOf(1,2), types.map { (it as SwiggyCartQuantityResolution.RetailProposal).cartUnits })
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        val commerce = AtomicInteger()
        try {
            scenario.onActivity { host ->
                openReview(SwiggyVoiceOrderCoordinator(host, announce={}, onReconnectRequired={},
                    listedSaleUnitPreview=true, planCartRequest={ _,_,_ -> commerce.incrementAndGet(); Unit },
                    checkReviewedCart={ _,_ -> commerce.incrementAndGet(); Unit }, beforeApply={ commerce.incrementAndGet(); false },
                    onCheckoutRequested={ commerce.incrementAndGet(); Unit }), checked, shelf)
            }
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText("Review your basket")))
            for (line in listOf("1 jar; net weight 350 g — ₹144 each · ₹144 for 1",
                "1 tin; net weight 400 g — ₹76 each · ₹152 for 2"))
                onView(withText(containsString(line))).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo())
                .check(matches(allOf(withText("Add to cart"), not(isEnabled()))))
            assertEquals(0, commerce.get())
        } finally { scenario.close() }
    }

    /** One prospectively specified synthetic basket. The test harness supplies the provider and seller replies,
     * never a proposed answer or gold to the source model. Nothing on this screen can initiate commerce. */
    @Test fun freshModelAndSellerResponseRenderAllThreeRequestedPacksOnDevice() {
        val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        val transport = args.getString("framePanelGzip")
        org.junit.Assume.assumeNotNull(transport)
        val packed = android.util.Base64.decode(requireNotNull(transport), android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
        require(packed.size <= 8192)
        val raw = java.util.zip.GZIPInputStream(packed.inputStream()).use { it.readNBytes(65537) }
        require(raw.size <= 65536 && args.getString("framePanelDigest") == java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw).joinToString("") { "%02x".format(java.util.Locale.ROOT,it) })
        val data = org.json.JSONObject(raw.toString(Charsets.UTF_8))
        val source = "For lunch, kindly buy two tins of green peas, one jar of peanut butter and one bottle of vinegar."
        val prepared = GroceryIntentInterpretedReview.parse(data.getJSONObject("wire").toString(),source).prepareForReview()
        val rows = prepared.items
        assertEquals(3, rows.size)
        val fields = SwiggyMcpClient.recommendationBatchFields("synthetic-address", rows.map(::swiggyRecommendationQuery),
            rows.map { it.strictMatchPhrase }, rows.map { it.ingredientProvenance },rows,GroceryIntentProvider.OPENAI)
        val shelf = SwiggyMcpClient.reconcileCatalogueVetoes(fields.parse(data.getJSONObject("shelf").toString()))
        val checked=rows.mapIndexed { i,row -> assessSwiggyIntentQuantity(row,shelf[i]) }
        val units=checked.mapIndexed { i,row ->
            val eligible=swiggyUsableCandidates(row,shelf[i])
            val chosen=requireNotNull(swiggyAutomaticPackChoice(row,eligible,shelf[i].suggested))
            assertEquals(listOf("S26309","S26308","S26313")[i],chosen.skuId)
            when(val q=resolveSwiggyCartQuantity(row,chosen)){
                is SwiggyCartQuantityResolution.Exact -> q.cartUnits
                is SwiggyCartQuantityResolution.RetailProposal -> q.cartUnits
                is SwiggyCartQuantityResolution.Held -> error(q.reason)
            }
        }
        assertEquals(listOf(2,1,1),units)
        val scenario=ActivityScenario.launch(ComponentActivity::class.java)
        val commerce=AtomicInteger()
        try {
            scenario.onActivity { host ->
                openReview(SwiggyVoiceOrderCoordinator(host,announce={},onReconnectRequired={},
                    listedSaleUnitPreview=true,planCartRequest={ _,_,_ -> commerce.incrementAndGet(); Unit },
                    checkReviewedCart={ _,_ -> commerce.incrementAndGet(); Unit },beforeApply={ commerce.incrementAndGet(); false },
                    onCheckoutRequested={ commerce.incrementAndGet(); Unit }),checked,shelf)
            }
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText("Review your basket")))
            for (line in listOf("1 tin; net weight 400 g — ₹76 each · ₹152 for 2",
                "1 jar; net weight 350 g — ₹144 each · ₹144 for 1","1 bottle; net volume 250 ml — ₹54 each · ₹54 for 1"))
                onView(withText(containsString(line))).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo()).check(matches(not(isEnabled())))
            assertEquals(0,commerce.get())
        } finally { scenario.close() }
    }

    /** One fixed model/source/revision, never shopping. Spent marker survives process restart. */
    @Test fun countedReadingOnPrivateHostOnce() {
        val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("betaCountedPreview") in setOf("true","requestEnding"))
        val ending = args.getString("betaCountedPreview") == "requestEnding"
        check(args.keySet().filter { it.startsWith("beta", true) }.toSet() ==
            setOf("betaCountedPreview","betaVerifiedRevision") &&
            args.getString("betaVerifiedRevision") ==
                if (ending) "beta-backend-staging-intent-nov13-ending-v66" else "beta-backend-staging-intent-nov13-counted-v65")
        val c = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        check(c.packageName == "live.betaapp.android" && BuildConfig.DEBUG && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED &&
            AppConfig.backendApiKey.isNotBlank() && !SwiggyCartMutationGuard.isInFlight() &&
            !SwiggyPendingCartStore(c).isPending() && !SwiggyCheckoutStore(c).isPending())
        val base = if (ending) "https://ending-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
                   else "https://counted-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        val path = "/swiggy/intent/counted-reading-preview"
        val token = GroceryAddressIsolationOnceTest().existingToken(c)
        val requests = mutableListOf<Pair<String,String>>()
        val helper = GroceryIntentCatalogReadOnlyTest()
        val client = helper.client(base,requests,20,setOf("POST" to path),1)
        val source = if (ending) "दो बोतल सिरका और तीन पैकेट सेवई मंगवा दो।"
                     else "ಎರಡು ಬಾಟಲಿ ವಿನೆಗರ್ ಮತ್ತು ಮೂರು ಪ್ಯಾಕೆಟ್ ಶಾವಿಗೆ ಬೇಕು."
        val body = org.json.JSONObject().put("instruction",source).put("provider","openai")
        val marker = if (ending) "nov13-v66-request-ending-once.spent" else "nov13-v65-counted-reading-once.spent"
        check(c.getFileStreamPath(marker).createNewFile())
        val wire = org.json.JSONObject(helper.requestJson(client,base,token,"POST",path,body=body))
        assertEquals(setOf("contract_version","readings"),wire.keys().asSequence().toSet())
        assertEquals("counted-reading-preview-v1",wire.getString("contract_version"))
        val readings = wire.getJSONArray("readings")
        assertEquals(2,readings.length())
        var previous = 0
        val gold = if (ending) listOf(Triple("सिरका","bottle",2),Triple("सेवई","packet",3))
                   else listOf(Triple("ವಿನೆಗರ್","bottle",2),Triple("ಶಾವಿಗೆ","packet",3))
        gold.forEachIndexed { index,(noun,form,n) ->
            val r = readings.getJSONObject(index)
            assertEquals(setOf("start_utf16","end_utf16","count","outer"),r.keys().asSequence().toSet())
            val start = r.getInt("start_utf16"); val end = r.getInt("end_utf16")
            check(start >= previous && end in (start+1)..source.length && noun in source.substring(start,end))
            previous = end
            assertEquals(n,r.getInt("count")); assertEquals(form,r.getString("outer"))
        }
        assertEquals(listOf("POST" to path),requests)
    }

    /** Independently authored source and expected rows, received only by instrumentation, not by either model. */
    /** One source-only real hosted request. Neither addresses nor retailer products are read here. */
    @Test fun privateFrameHostedSourceOnce() {
        val inst=androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val args=androidx.test.platform.app.InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("betaFrameV61Once")=="true")
        check(args.keySet().filter { it.startsWith("beta",true) }.toSet()==setOf("betaFrameV61Once","betaVerifiedRevision") &&
            args.getString("betaVerifiedRevision")=="beta-backend-staging-intent-nov13-frame-v61")
        val c=inst.targetContext
        check(c.packageName=="live.betaapp.android" && BuildConfig.DEBUG && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED &&
            AppConfig.backendApiKey.isNotBlank() && !SwiggyCartMutationGuard.isInFlight() &&
            !SwiggyPendingCartStore(c).isPending() && !SwiggyCheckoutStore(c).isPending())
        val source="For breakfast: kindly get two boxes of tissues and one pouch of turmeric."
        val base="https://frame-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        val path="/swiggy/intent"
        val token=GroceryAddressIsolationOnceTest().existingToken(c)
        val requests=mutableListOf<Pair<String,String>>()
        val helper=GroceryIntentCatalogReadOnlyTest()
        val client=helper.client(base,requests,20,setOf("POST" to path),1)
        val wire=SwiggyMcpClient.intentPreparationWire(source,GroceryIntentProvider.OPENAI,GroceryIntentContract.INTERPRETED)
        check(c.getFileStreamPath("nov13-frame-v61-once.spent").createNewFile()) { "Private source check already attempted" }
        val body=helper.requestJson(client,base,token,"POST",path,postWire=wire)
        val envelope=org.json.JSONObject(body)
        check(envelope.getString("promptVersion")=="intent-source-name-v20-nov09-frame1" &&
            envelope.getString("model")=="gpt-6.1-sol" && envelope.getBoolean("accepted"))
        val rows=GroceryIntentInterpretedResponse.parse(body,source).prepareForReview().items
        assertEquals(listOf(2,1),rows.map{ (it.quantity as? Quantity.Count)?.n })
        assertTrue(rows[0].query.contains("tissues",true) && rows[1].query.contains("turmeric",true))
        assertEquals(listOf("POST" to path),requests)
        inst.sendStatus(0,android.os.Bundle().apply { putString("frame_qa","two_source_rows_exact_no_shelf_or_cart") })
    }

    /** Fixed one-basket Home stock preview, no address selection, cart, checkout or automatic retry. */
    private enum class FixedStock(val tag:String,val version:String,val source:String,val counts:List<Int>,val words:List<List<String>>) {
        FRAME("frame","v61","For breakfast: please bring one packet of sago and two cartons of toned milk.",
            listOf(1,2),listOf(listOf("sago"),listOf("toned milk"))),
        SELLER("seller","v62","Two bars of Amul dark chocolate and one bottle of vinegar.",
            listOf(2,1),listOf(listOf("amul","dark","chocolate"),listOf("vinegar"))),
        IDENTITY("identity","v63","For my pantry, bring two bottles of apple cider vinegar and one jar of peanut butter.",
            listOf(2,1),listOf(listOf("apple","cider","vinegar"),listOf("peanut","butter"))),
        EDITION("edition","v64","Two jars of strawberry jam and one bottle of tomato ketchup.",
            listOf(2,1),listOf(listOf("strawberry","jam"),listOf("tomato","ketchup"))),
        ANDROID_PATH("edition","v64","One jar of mixed fruit jam and two bottles of soya sauce.",
            listOf(1,2),listOf(listOf("mixed","fruit","jam"),listOf("soy","sauce")))
    }
    @Test fun privateFrameHostedStockOnce() = stockPreviewOnce(FixedStock.FRAME)
    @Test fun privateSellerHostedStockOnce() = stockPreviewOnce(FixedStock.SELLER)
    @Test fun privateIdentityHostedStockOnce() = stockPreviewOnce(FixedStock.IDENTITY)
    @Test fun privateEditionHostedStockOnce() = stockPreviewOnce(FixedStock.EDITION)
    @Test fun privateAndroidPathHostedStockOnce() = stockPreviewOnce(FixedStock.ANDROID_PATH)

    private fun stockPreviewOnce(case: FixedStock) {
        val inst=androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val args=androidx.test.platform.app.InstrumentationRegistry.getArguments()
        val gate = if(case==FixedStock.ANDROID_PATH) "betaAndroidPathStockOnce" else "beta${case.tag.replaceFirstChar { it.uppercaseChar() }}StockOnce"
        val revision = "beta-backend-staging-intent-nov13-${case.tag}-${case.version}"
        org.junit.Assume.assumeTrue(args.getString(gate)=="true")
        check(args.keySet().filter { it.startsWith("beta",true) }.toSet()==
            setOf(gate,"betaVerifiedRevision","betaPreviewSalt","betaPreviewAnchors") &&
            args.getString("betaVerifiedRevision")==revision)
        val c=inst.targetContext
        check(c.packageName=="live.betaapp.android" && BuildConfig.DEBUG && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED &&
            AppConfig.backendApiKey.isNotBlank() && !SwiggyCartMutationGuard.isInFlight() &&
            !SwiggyPendingCartStore(c).isPending() && !SwiggyCheckoutStore(c).isPending())
        val source=case.source
        val base="https://${case.tag}-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        val counts=case.counts
        val routes=listOf("POST" to "/swiggy/intent","GET" to "/swiggy/addresses","POST" to "/swiggy/recommendations/batch")
        val helper=GroceryIntentCatalogReadOnlyTest()
        val scope=GroceryAddressIsolationOnceTest()
        val token=scope.existingToken(c)
        val salt=args.getString("betaPreviewSalt").orEmpty()
        val anchors=args.getString("betaPreviewAnchors").orEmpty()
        check(salt.matches(Regex("[0-9a-f]{32}")) && anchors.split(':').size==3)
        val requests=mutableListOf<Pair<String,String>>()
        val client=helper.client(base,requests,32,routes.toSet(),3)
        val p=GroceryIntentProvider.OPENAI
        val marker=if(case==FixedStock.ANDROID_PATH) "nov13-edition-v64-device-path.spent" else "nov13-${case.tag}-${case.version}-stock-once.spent"
        check(c.getFileStreamPath(marker).createNewFile()) { "Stock preview already attempted" }
        val body=helper.requestJson(client,base,token,"POST",routes[0].second,
            postWire=SwiggyMcpClient.intentPreparationWire(source,p,GroceryIntentContract.INTERPRETED))
        check(org.json.JSONObject(body).getString("promptVersion")=="intent-source-name-v20-nov09-frame1")
        val items=GroceryIntentInterpretedResponse.parse(body,source).prepareForReview().items
        check(items.map{ (it.quantity as? Quantity.Count)?.n }==counts)
        check(items.size==case.words.size && items.indices.all { i -> case.words[i].all { items[i].query.contains(it,true) } })
        val saved=helper.requestJson(client,base,token,"GET",routes[1].second)
        val home=scope.ownerApprovedHomes(saved,SwiggyMcpClient.parseAddressesResponse(saved),salt,anchors,uniqueMatchingHomePreview=true).single()
        val wire=SwiggyMcpClient.recommendationBatchWire(home.id,items.map(::swiggyRecommendationQuery),
            items.map{it.strictMatchPhrase},items.map{it.ingredientProvenance},items,p)
        val listed=SwiggyMcpClient.reconcileCatalogueVetoes(wire.parse(
            helper.requestJson(client,base,token,"POST",routes[2].second,postWire=wire)))
        check(listed.size==items.size && requests==routes)
        var priced=0;var eligible=0
        val held=mutableMapOf<String,Int>()
        var wirePrices=0
        items.forEachIndexed { i,raw ->
            val row=assessSwiggyIntentQuantity(raw,listed[i])
            val offers=swiggyUsableCandidates(row,listed[i]);eligible+=offers.size
            wirePrices+=listed[i].candidates.count { offer -> offer.catalogueUnitPrice?.belongsTo(offer)==true }
            val observed=previewCandidateDecisionStages(row,listed[i],swiggyUsableCandidates(row,listed[i],Int.MAX_VALUE)).getJSONObject("eligibilityFirst")
            observed.keys().forEach { k -> held[k]=(held[k] ?: 0)+observed.getInt(k) }
            val candidate=swiggyAutomaticPackChoice(row,offers,listed[i].suggested) ?: return@forEachIndexed
            val units=when(val q=resolveSwiggyCartQuantity(row,candidate)) {
                is SwiggyCartQuantityResolution.Exact -> q.cartUnits
                is SwiggyCartQuantityResolution.RetailProposal -> q.cartUnits
                is SwiggyCartQuantityResolution.Held -> null
            }
            if(units==counts[i] && candidate.catalogueUnitPrice?.takeIf { it.belongsTo(candidate) }?.amountPaise?.let { it>0 }==true) priced++
        }
        inst.sendStatus(0,android.os.Bundle().apply {
            putString("${case.tag}_stock","requested=${counts.size} ranked=${listed.sumOf { it.candidates.size }} eligible=$eligible priced=$priced requests=3 cart=0")
            putString("device_path","sameOfferPrices=$wirePrices first="+held.filterValues { it>0 }.toSortedMap())
        })
    }

    @Test fun sealedSyntheticBasketReportsItsActualDisplayedRowsWithoutShopping() {
        val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        val token = args.getString("basketGrade")
        org.junit.Assume.assumeNotNull(token)
        require(token!!.length <= 56000)
        val raw = java.util.zip.GZIPInputStream(android.util.Base64.decode(token,android.util.Base64.URL_SAFE).inputStream())
            .use { it.readNBytes(262145) }
        require(raw.size <= 262144 && args.getString("digest") == java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw).joinToString("") { "%02x".format(java.util.Locale.ROOT,it) })
        val packet=org.json.JSONObject(raw.toString(Charsets.UTF_8))
        val source=packet.getString("source")
        val gold=packet.getJSONArray("gold")
        val standard=packet.getString("arm")=="standard"
        val items=if(standard) prepareSwiggyMcpItems(source){null} else
            GroceryIntentInterpretedReview.parse(packet.getJSONObject("wire").toString(),source).prepareForReview().items
        assertEquals("parsed_row_count", gold.length(),items.size)
        val selectedProvider=if(standard) null else GroceryIntentProvider.entries.single { it.requestValue==packet.getString("arm") }
        val fields=if(standard) {
            val lookup=items.map(::swiggyCatalogueLookup)
            SwiggyMcpClient.recommendationBatchFields("synthetic-address",lookup.map{it.first},lookup.map{it.second},
                items.map{it.ingredientProvenance},standardPhysicalEvidence=standardMerchandiseEvidenceNeeded(items))
        } else SwiggyMcpClient.recommendationBatchFields("synthetic-address",items.map(::swiggyRecommendationQuery),
            items.map{it.strictMatchPhrase},items.map{it.ingredientProvenance},items,selectedProvider)
        val backendReply=packet.getJSONObject("shelf")
        val shelf=SwiggyMcpClient.reconcileCatalogueVetoes(fields.parse(backendReply.toString()))
        assertEquals(gold.length(),shelf.size)
        val checked=items.mapIndexed { i,row -> assessSwiggyIntentQuantity(row,shelf[i]) }
        var proposals=0
        for(i in checked.indices) {
            val acceptable=swiggyUsableCandidates(checked[i],shelf[i])
            val candidate=swiggyAutomaticPackChoice(checked[i],acceptable,shelf[i].suggested)
            if(gold.isNull(i)){
                assertTrue("unsafe_eligible_row_$i",acceptable.isEmpty() && candidate==null)
                assertTrue("unsafe_review_offer_$i",swiggyProductReadingReviewOffers(checked[i],shelf[i]).isEmpty() &&
                    swiggySaleUnitReviewOffers(checked[i],shelf[i]).isEmpty())
                continue
            }
            val expected=gold.getJSONObject(i)
            assertTrue("no_safe_automatic_choice_$i",candidate!=null)
            requireNotNull(candidate)
            assertEquals("wrong_sku_$i",expected.getString("sku"),candidate.skuId)
            assertEquals("wrong_spin_$i",expected.getString("spin"),candidate.spinId)
            val q=resolveSwiggyCartQuantity(checked[i],candidate)
            assertEquals("units_$i",expected.getInt("units"),when(q){
                is SwiggyCartQuantityResolution.Exact -> q.cartUnits
                is SwiggyCartQuantityResolution.RetailProposal -> {proposals++;q.cartUnits}
                is SwiggyCartQuantityResolution.Held -> error("quantity_${q.reason}_$i")
            })
            assertEquals("price_$i", expected.getLong("paise"),candidate.catalogueUnitPrice?.takeIf{it.belongsTo(candidate)}?.amountPaise)
        }
        val scenario=ActivityScenario.launch(ComponentActivity::class.java)
        val commerce=AtomicInteger()
        try {
            scenario.onActivity { host ->
                openReview(SwiggyVoiceOrderCoordinator(host,announce={},onReconnectRequired={},
                    listedSaleUnitPreview=true,planCartRequest={ _,_,_ -> commerce.incrementAndGet(); Unit },
                    checkReviewedCart={ _,_ -> commerce.incrementAndGet(); Unit },beforeApply={ commerce.incrementAndGet(); false },
                    onCheckoutRequested={ commerce.incrementAndGet(); Unit }),checked,shelf)
            }
            // A constraint-only hold without a priced sibling screen is NOT a usable partial review.
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText("Review your basket")))
            for(i in 0 until gold.length()) if(!gold.isNull(i)){
                val line=gold.getJSONObject(i).getString("visible")
                onView(withText(containsString(line))).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
            }
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo()).check(matches(not(isEnabled())))
            assertEquals(0,commerce.get())
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendStatus(0,android.os.Bundle().apply {
                putString("basket_grade","priced_rows_verified");putString("pack_proposals",proposals.toString())
            })
        } finally { scenario.close() }
    }

    @Test fun articleAndPluralRenderTheirOwnPricesWithoutOpeningTheCart() {
        val source = "a tin of baked beans and two pouches of baked beans"
        val rows = prepareSwiggyMcpItems(source) { null }
        assertEquals(null, swiggyMcpItemValidationMessage(source, rows))
        val lookups = rows.map(::swiggyCatalogueLookup)
        assertEquals(List(2) { "baked beans" to "baked beans" }, lookups)
        fun card(form: String, paise: Long): String {
            val ids = """"spinId":"spin-$form","skuId":"sku-$form""""
            val label = "1 $form; net weight 300 g"
            val evidence = """"version":1,"source":"search_variation",$ids"""
            return """{$ids,"label":"Baked Beans · $label","variant":"$label",
                "catalogueQuantity":{$evidence,"fields":{"variantName":"$label","quantityDescription":"1 $form"}},
                "catalogueIngredients":{$evidence,"fields":{"title":"Baked Beans","variantName":"$label"}},
                "catalogueUnitPrice":{"version":1,"source":"search_variation_explicit_unit_rate",$ids,"currency":"INR","amountPaise":$paise}}"""
        }
        val result = """{"query":"baked beans","candidates":[${card("tin", 9000)},${card("pouch", 5500)}]}"""
        val fields = SwiggyMcpClient.recommendationBatchFields("synthetic",lookups.map { it.first },lookups.map { it.second },
            rows.map { it.ingredientProvenance },standardPhysicalEvidence=standardMerchandiseEvidenceNeeded(rows))
        val shelf = SwiggyMcpClient.reconcileCatalogueVetoes(fields.parse("""{"merchandiseEvidenceVersion":1,"results":[$result,$result]}"""))
        val checked = rows.mapIndexed { i, row -> assessSwiggyIntentQuantity(row, shelf[i]) }
        val commerce = AtomicInteger()
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        try {
            scenario.onActivity { host ->
                val coordinator = SwiggyVoiceOrderCoordinator(host, announce={}, onReconnectRequired={},
                    listedSaleUnitPreview=true, planCartRequest={ _,_,_ -> commerce.incrementAndGet(); Unit },
                    checkReviewedCart={ _,_ -> commerce.incrementAndGet(); Unit }, beforeApply={ commerce.incrementAndGet(); false },
                    onCheckoutRequested={ commerce.incrementAndGet(); Unit })
                openReview(coordinator, checked, shelf)
            }
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText("Review your basket")))
            for (line in listOf("1 tin; net weight 300 g — ₹90 each · ₹90 for 1",
                "1 pouch; net weight 300 g — ₹55 each · ₹110 for 2")) {
                onView(withText(containsString(line))).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
            }
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo())
                .check(matches(allOf(withText("Add to cart"), not(isEnabled()))))
            assertEquals(0, commerce.get())
        } finally { scenario.close() }
    }

    /** Exact synthetic batch adapter output; only the middle variation's printed rate was removed in arm 2. */
    @Test fun constructiveStandardBasketShowsBoundLinePricesAndNeverPlans() {
        val compressed = "H4sIAAAAAAACCu2aXW/aMBSG/0rkazYFSkJgd/uS0NSWtVqlaUPIOCaxGpzUdtoyxH/fcUIgQAJUo1q7+Y7azvnweR+d5KhzJGgSMSpR78cchUyqWMwuhU+F7HOZUKKoj3p2o9i6oncplUpeh1joHSVS2kBT/Pgh5iQVgnJ1TpIrin2w2IIdKkiIuc8k/XTPfMoJvQHbLOao12yAc5lGKndO9DEfK1r8qXAUBynt8wBcMbAMG3M0YTTys19gNInw7AJPKeqhQYQZt77DE0KhBrpLMVdMzT5SSQRLVOYRNa0kTkkI+/dYMDixfHi5/s7iVFkPlAWhshzbtgK0aCB5m/YhVXTdaXa7jteBp2WcCqIflBRDgqPMWuYD9hLGs/M3jud23Y6tva1yBnurzL4uY9xM6zVE/o0zNRBMG5ojPI1TrgYYaox6rm2DWnIpEMgM9S+u0NMiGdFHkCRhapSCm5EASRwTXITHNNoSgvUzte1xx6q/pQbilfqJyTIHLUdQapJn60JyksQCfnr2nrS0hpeJoWFN8HkdD9Tw2UBQ6bhCTLB6QEptt+V5dvd4KTWdjtNqnwiClxL1HgC8/QAcEclBAKqD2w9A9R09Vf5etfy3k6qX/zr0kvxr6jfU6qVCX2KShTfLcypCF9CMGLQQ6D0TJqZ5FZctSaZBAI1K9yjTS0wvMb1E1/ABC854oA0O89byR69cX+AlkFnvmSQpg5P1oIzjxwqxwepGmK0dqTktz3Yd+2ipnblO98xtngiSlxJ1PSBO29kLyBGRHAKkJrgCkE0JrBGpvqUVIDvKqUHEab91qiHZTq0WklICJUhqqljqOLdZiOMis9Zz9xwDk4Hp34Lp5P3mM3AXWpe3Au/DAwdVQsPBgdca1202vSy144TWOvOara57KjxeSNT1eLQPfNccEckhPGqCK/BYl7+ERuUNrdDYUEwNFu2ab5rthGqhKIVdhqK6dqUOM8mCi3U+z/5FY9Ax6Lx2dDb6SXFDGUwjHgMsEfsFcAwXWasxo2wzfjDjBzPKNqNsM8o2o2zTS0wvMaNsM337S1GbabGZFhu9moGsmSqZqZIZyBp0DDr/2UB2mJMEtGS18H3IRWYe5YyrkCpG3ixXwTXjJEp9er47cC3Q007yf1qu/pyueR3bAVznruDq1DlWJByEAstTWF2UhBNzmi/r0YAVT6yy6YalHuLckG7aVOoDm24a1toC1EEfWDtEi9+2sguRwS0AAA=="
        val bytes = java.util.zip.GZIPInputStream(android.util.Base64.decode(compressed,android.util.Base64.NO_WRAP).inputStream()).use { it.readBytes() }
        assertEquals(11713,bytes.size)
        assertEquals("646576838c649e15c928e7c528ef8486d7cb561c188424c04adc7d68f351e257",
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(java.util.Locale.ROOT,it) })
        val fixture = org.json.JSONObject(bytes.toString(Charsets.UTF_8))
        val source = fixture.getString("source")
        val items = prepareSwiggyMcpItems(source) { null }
        assertEquals(3,items.size)
        assertEquals(null,swiggyMcpItemValidationMessage(source,items))
        val lookups = items.map(::swiggyCatalogueLookup)
        val queries = lookups.map { it.first }
        val fields = SwiggyMcpClient.recommendationBatchFields("synthetic-address",queries,
            lookups.map { it.second },items.map { it.ingredientProvenance },standardRestrictionWindow(items),
            standardPhysicalEvidence=standardMerchandiseEvidenceNeeded(items))
        assertEquals(JsonParser(fixture.getJSONObject("request").toString()).parseStrict(),
            JsonParser(org.json.JSONObject(fields.body).toString()).parseStrict())
        val ids = listOf("V5157524" to "S4628809","V3659361" to "S5280650","V2381296" to "S6611861")
        val variants = listOf("1 tub; net weight 500 g","1 box; net weight 200 g","1 bag; net weight 500 g")
        val units = listOf(1,2,1)
        val replies = fixture.getJSONArray("replies")
        assertEquals(2,replies.length())
        val attemptedCommerce = AtomicInteger()
        for (arm in 0..1) {
            val shelf = SwiggyMcpClient.reconcileCatalogueVetoes(fields.parse(replies.getJSONObject(arm).toString()))
            assertTrue(areSwiggyRecommendationsOrdered(shelf,queries))
            // The projected identity now also retrieves the wrong yogurt vessel: it must not become selectable.
            assertTrue(shelf[0].candidates.any { it.skuId=="S7199587" && it.variant=="1 pouch; net weight 500 g" })
            val checked = items.mapIndexed { i,item -> assessSwiggyIntentQuantity(item,shelf[i]) }
            val selected = checked.mapIndexed { i,item ->
                val current = swiggyUsableCandidates(item,shelf[i]).single()
                assertEquals(current,swiggyAutomaticPackChoice(item,listOf(current),shelf[i].suggested))
                current
            }
            assertEquals(ids,selected.map { it.spinId to it.skuId })
            assertEquals(variants,selected.map { it.variant })
            val review = requireNotNull(SwiggyCartReviewRequest.build(checked,selected.indices.associateWith { selected[it] },emptySet()))
            assertTrue(review.quantityProposals.isEmpty())
            assertEquals(ids.indices.map { ids[it].second to units[it] },review.requestedItems.map { it.skuId to it.quantity })
            val paise = selected.map { c -> c.catalogueUnitPrice?.takeIf { it.belongsTo(c) }?.amountPaise }
            assertEquals(listOf(6800L,5450L.takeIf { arm==0 },4800L),paise)
            assertEquals(if (arm==0) 22500L else 11600L,paise.indices.sumOf { (paise[it] ?: 0L)*units[it] })

            val scenario = ActivityScenario.launch(ComponentActivity::class.java)
            try {
                scenario.onActivity { host ->
                    val coordinator = SwiggyVoiceOrderCoordinator(host,announce={},onReconnectRequired={},
                        listedSaleUnitPreview=true,planCartRequest={ _,_,_ -> attemptedCommerce.incrementAndGet(); Unit },
                        checkReviewedCart={ _,_ -> attemptedCommerce.incrementAndGet(); Unit },
                        beforeApply={ attemptedCommerce.incrementAndGet(); false },onCheckoutRequested={ attemptedCommerce.incrementAndGet(); Unit })
                    openReview(coordinator,checked,shelf) // no preselected or prefiltered list supplied
                }
                fun detail(s: String) = onView(withText(containsString(s))).inRoot(isDialog())
                onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText("Review your basket")))
                val endings = listOf(" — ₹68 each · ₹68 for 1",if (arm==0) " — ₹54.5 each · ₹109 for 2" else " · Price not shown by shop.",
                    " — ₹48 each · ₹48 for 1")
                for ((i,name) in listOf("Plain Yogurt","Khari Biscuits","Fresh Okra").withIndex())
                    detail("$name · ${variants[i]}${endings[i]}").perform(scrollTo()).check(matches(isDisplayed()))
                if (arm==1) { detail("₹54.5").check(doesNotExist()); detail("₹109").check(doesNotExist()) }
                else detail("Price not shown by shop.").check(doesNotExist())
                onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo())
                    .check(matches(allOf(withText("Add to cart"),isDisplayed(),not(isEnabled()))))
                assertEquals(0,attemptedCommerce.get())
            } finally { scenario.close() }
        }
    }

    @Test fun privateExactShelfDoesNotDisplayAnotherSkusPriceOrDropUnresolvedWords() = checkExactPrivateShelf(true)

    // Exercise the normal interpreted wire, seller decoder and coordinator. No cart, real address,
    // model, network, microphone, or saved grocery list is needed to exercise the tap.
    private fun compoundPreview(priced: Boolean) {
        val request = "one 300 g mango pickle jar"
        val source = "$request and 500 g oats"
        fun span(value: String): String {
            val start = source.indexOf(value)
            require(start >= 0)
            return """{"text":"$value","start_utf16":$start,"end_utf16":${start+value.length}}"""
        }
        val clauses = listOf(request, "500 g oats")
        val claims = listOf(
            """"name":"mango pickle","quantity":1,"quantity_unit":"count","pack_value":300,"pack_unit":"g"""",
            """"name":"oats","quantity":500,"quantity_unit":"g","pack_value":null,"pack_unit":"unspecified"""",
        ).mapIndexed { i, c -> """{$c,"required":[],"excluded":[],"source_text":"${clauses[i]}","needs_clarification":false}""" }
        val rows = claims.mapIndexed { i, c ->
            val quantity = if (i == 0) "one" else "500"
            val item = c.dropLast(1) + ""","packaging":null,"supporting_text":[],"quantity_text":"$quantity","pack_text":${if(i==0) "\"300\"" else "null"}}"""
            """{"row_index":$i,"item":$item,"evidence":{"primary":${span(clauses[i])},"supporting":[]},"quantity_atom":${span(quantity)},"pack_atom":${if (i==0) span("300") else "null"},"unassigned_numeric":[],"requirements":[]}"""
        }
        val wire = """{"contract_version":"grocery-intent-interpreted-v2","requires_review":true,"instruction":"$source","source_item_count":2,"claims":$claims,"requirements":[[],[]],"rows":$rows,"blocked_rows":[],"context":[],
          "audit":{"version":"value-audit-v3","request_fingerprint":"${"a".repeat(64)}","rows":[
          {"row_index":0,"issues":[],"quantity_role":"retail_units","package_size_role":"per_unit_mass","packaging":"jar","requirements":[]},
          {"row_index":1,"issues":[],"quantity_role":"physical_total","package_size_role":"unstated","packaging":null,"requirements":[]}],
          "source":[{"source":${span(request)},"role":"item","row_indices":[0]},{"source":${span(" and ")},"role":"background","row_indices":[]},{"source":${span(clauses[1])},"role":"item","row_indices":[1]}]}}"""
        val original = GroceryIntentInterpretedReview.parse(wire,source).prepareForReview().items
        assertEquals(2, original.size)
        val ids = """"spinId":"spin-pickle","skuId":"sku-pickle""""
        val evidence = """"version":1,"source":"search_variation",$ids"""
        val raw = """{"results":[{"query":"mango pickle","candidates":[{$ids,"label":"Mango Pickle · 300 g jar","variant":"300 g jar",
          "catalogueQuantity":{$evidence,"fields":{"variantName":"300 g jar"}},
          "catalogueIngredients":{$evidence,"fields":{"title":"Mango Pickle","variantName":"300 g jar"}},
          "catalogueUnitPrice":{"version":1,"source":"search_variation_explicit_unit_rate","spinId":"spin-pickle","skuId":"${if (priced) "sku-pickle" else "unrelated"}","currency":"INR","amountPaise":7000}}]}]}"""
        val pickle = SwiggyMcpClient.parseRecommendationBatch(raw).single().candidates.single()
        val stock = listOf(pickle, pack(500, 6000, "Oats")).map { Recommendations(listOf(it), suggested = it) }
        val items = original.mapIndexed { i, row -> assessSwiggyIntentQuantity(row,stock[i]) }
        assertTrue(swiggyUsableCandidates(items[0],stock[0]).isEmpty())
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        var owner: SwiggyVoiceOrderCoordinator? = null
        var previousVoice: ((String?) -> Unit)? = null
        try {
            scenario.onActivity { activity ->
                val coordinator = SwiggyVoiceOrderCoordinator(activity, announce = {}, onReconnectRequired = {},
                    listedSaleUnitPreview = true, planCartRequest = { _, _, _ -> error("Preview attempted a cart plan") },
                    checkReviewedCart = { _, _ -> error("Preview attempted a cart read") },
                    beforeApply = { error("Preview attempted to add") })
                owner = coordinator
                coordinator.onScopedVoiceRequested = { previousVoice = it }
                openReview(coordinator,items,stock)
            }
            fun visible(text: String) = onView(withText(containsString(text))).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
            fun subtotal(value: String) = onView(withId(R.id.swiggyStepMessage)).inRoot(isDialog())
                .perform(scrollTo()).check(matches(withText(containsString("Verified item subtotal: $value"))))
            visible("You asked for: $request")
            subtotal("₹60")
            val pick = onView(isAssignableFrom(RadioButton::class.java)).inRoot(isDialog())
            if (priced) {
                onView(withId(R.id.swiggyStepSecondary)).inRoot(isDialog()).perform(scrollTo(),click())
                assertTrue(previousVoice != null)
                pick.perform(scrollTo()).check(matches(not(isChecked()))).perform(click())
                scenario.onActivity { previousVoice?.invoke("remove oats") }
                subtotal("₹130")
                pick.perform(scrollTo()).check(matches(isChecked()))
            } else {
                pick.check(doesNotExist())
                visible("Price not confirmed")
                visible("Edit my list")
            }
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo()).check(matches(not(isEnabled())))
            scenario.onActivity {
                val coordinator = requireNotNull(owner)
                val draft = coordinator.javaClass.getDeclaredField("draftCandidates").apply { isAccessible = true }
                assertTrue("An explicit preview choice must not become the cart draft",
                    (draft.get(coordinator) as Map<*, *>).isEmpty())
            }
        } finally {
            scenario.onActivity {
                owner?.let { coordinator -> (coordinator.javaClass.getDeclaredField("stepDialog")
                    .apply { isAccessible = true }.get(coordinator) as SwiggyOrderStepDialog).dismiss() }
            }
            scenario.close()
        }
    }

    @Test fun privateCompoundReadingNeedsExplicitChoiceAndIgnoresStaleSpeech() = compoundPreview(true)
    @Test fun privateCompoundReadingWithoutCurrentSkuPriceHasNoAffirmativeAction() = compoundPreview(false)

    private fun checkExactPrivateShelf(wrongSecondPriceSku: Boolean) {
        val endpoint = "https://units-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        val privatePreview = swiggyListedSaleUnitPreviewBuild(true, false, endpoint)
        assertTrue(privatePreview)
        val note = "Only if both are available"
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        var plans = 0
        var checks = 0
        try {
            scenario.onActivity { activity ->
                val coordinator = SwiggyVoiceOrderCoordinator(activity, announce = {}, onReconnectRequired = {},
                    listedSaleUnitPreview = privatePreview, planCartRequest = { _, _, _ -> plans++ },
                    checkReviewedCart = { _, _ -> checks++ }, beforeApply = { error("Preview must not apply a cart") })
                val coffee = pack(100, 2345)
                val oats = pack(250, 6789, "Oats", priceSku = if (wrongSecondPriceSku) "sku-100" else "sku-250")
                val shelf = listOf(coffee, oats).map { Recommendations(listOf(it), suggested = it) }
                val items = listOf(ParsedItem("200 g coffee", "coffee", Quantity.Weight(200)),
                    ParsedItem("750 g oats", "oats", Quantity.Weight(750)))
                assertEquals(listOf(2, 3), items.mapIndexed { i, item ->
                    val only = swiggyUsableCandidates(item, shelf[i]).single()
                    swiggyPreviewItemFromParsedItem(only, item).quantity
                })
                if (wrongSecondPriceSku) {
                    (coordinator.javaClass.getDeclaredField("intentReviewGate").apply { isAccessible = true }
                        .get(coordinator) as GroceryIntentReviewGate).prepare(listOf(note))
                }
                // The ordinary candidate filter runs; no injected 'eligible' list or preselected row.
                openReview(coordinator, items, shelf)
            }
            fun detail(text: String) = onView(withText(containsString(text))).inRoot(isDialog())
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText("Review your basket")))
            detail("Coffee · 100 g — ₹23.45 each · ₹46.9 for 2").perform(scrollTo()).check(matches(isDisplayed()))
            if (wrongSecondPriceSku) {
                detail("Oats · 250 g · Price not shown by shop.").perform(scrollTo()).check(matches(isDisplayed()))
                detail("₹67.89").check(doesNotExist())
                detail("₹203.67").check(doesNotExist())
                onView(withText(note)).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
                onView(withText("Please check this wording")).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
            } else {
                detail("Oats · 250 g — ₹67.89 each · ₹203.67 for 3").perform(scrollTo()).check(matches(isDisplayed()))
                detail("Price not shown by shop.").check(doesNotExist())
            }
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo())
                .check(matches(allOf(withText("Add to cart"), isDisplayed(), not(isEnabled()))))
            assertEquals(0, plans)
            assertEquals(0, checks)
        } finally { scenario.close() }
    }

    @Test fun coordinatorKeepsTappedOrSpokenPackAndBlocksUnpricedAddition() {
        // This blank activity is already registered in the target debug manifest.
        // Do not start MainActivity's composer, connection flow, voice permissions or draft persistence.
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        var owner: SwiggyVoiceOrderCoordinator? = null
        var voiceRequests = 0
        try {
            scenario.onActivity { activity ->
                val coordinator = SwiggyVoiceOrderCoordinator(activity, announce = {}, onReconnectRequired = {},
                    planCartRequest = { _, _, _ -> error("Preview must not plan a cart") },
                    checkReviewedCart = { _, _ -> error("Preview must not read a cart") })
                owner = coordinator
                coordinator.onScopedVoiceRequested = { respond -> voiceRequests++; respond("coffee 100 grams") }
                val small = pack(100, 2345)
                val large = pack(500, null)
                val options = listOf(small, large)
                val items = listOf(ParsedItem("coffee", "coffee"), ParsedItem("cinnamon", "cinnamon"))
                val shelf = listOf(Recommendations(options, suggested = small), Recommendations(emptyList()))
                openReview(coordinator, items, shelf, listOf(options, emptyList()))
            }
            fun radio(size: String) = onView(allOf(isAssignableFrom(RadioButton::class.java),
                withText(containsString(size)))).inRoot(isDialog())
            fun blockedAdd() = onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo())
                .check(matches(allOf(withText("Add to cart"), isDisplayed(), not(isEnabled()))))
            radio("100 g").perform(scrollTo()).check(matches(allOf(isDisplayed(), not(isChecked()))))
            radio("500 g").perform(scrollTo()).check(matches(allOf(isDisplayed(), not(isChecked())))).perform(click())
            radio("500 g").perform(scrollTo()).check(matches(isChecked()))
            radio("100 g").check(matches(not(isChecked())))
            onView(withText("Price unavailable")).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withText("No match")).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
            blockedAdd()

            onView(withId(R.id.swiggyStepSecondary)).inRoot(isDialog()).perform(scrollTo(), click())
            radio("100 g").perform(scrollTo()).check(matches(isChecked()))
            radio("500 g").check(matches(not(isChecked())))
            assertEquals(1, voiceRequests)
            blockedAdd()
        } finally {
            scenario.onActivity {
                owner?.let { coordinator -> (coordinator.javaClass.getDeclaredField("stepDialog")
                    .apply { isAccessible = true }.get(coordinator) as SwiggyOrderStepDialog).dismiss() }
            }
            scenario.close()
        }
    }

    private fun mixedBasket(): Pair<List<ParsedItem>, List<Recommendations>> {
        // The retailer reports a volume for the milk, not the number of physical cartons.
        // Retain the exposed fixture's missing prices and realistic wrong-product alternatives.
        fun offer(id: String, name: String, size: String) = RecommendationCandidate(
            id, "$name · $size", skuId = "sku-$id", variant = size,
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", id, "sku-$id",
                CatalogueQuantityFields(variantName = size)))
        val milk = offer("milk", "Milk Tetra Pack", "500 ml")
        val shelf = listOf(
            Recommendations(listOf(milk, offer("pouch", "Milk Pouch", "500 ml")), suggested = milk),
            Recommendations(listOf(offer("dark", "Dark Chocolate", "100 g"),
                offer("milk-chocolate", "Milk Chocolate", "100 g"))),
            Recommendations(listOf(offer("popcorn", "Ready to Eat Butter Popcorn Packet", "50 g"),
                offer("kernels", "Butter Popcorn Microwave Kernels Packet", "50 g"),
                offer("caramel", "Ready to Eat Caramel Popcorn Packet", "50 g"))),
        )
        val source = "One tetra pack of milk, two dark chocolates and one packet of ready-made butter popcorn."
        val items = prepareSwiggyMcpItems(source) { null }
        assertEquals(shelf.size, items.size)
        val assessed = items.mapIndexed { i, item -> assessSwiggyIntentQuantity(item, shelf[i]) }
        assertTrue(resolveSwiggyCartQuantity(assessed.first(), milk) is SwiggyCartQuantityResolution.Held)
        assertEquals(listOf(2, 1), (1..2).map { i ->
            swiggyPreviewItemFromParsedItem(shelf[i].candidates.first(), assessed[i]).quantity
        })
        return assessed to shelf
    }

    @Test fun ordinaryMixedBasketPlansOnlyExplicitlyRetainedMatches() {
        val qa = "https://units-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        assertTrue(swiggyListedSaleUnitPreviewBuild(true, false, qa))
        assertTrue(!swiggyListedSaleUnitPreviewBuild(false, false, qa))
        assertTrue(!swiggyListedSaleUnitPreviewBuild(true, true, qa))
        assertTrue(!swiggyListedSaleUnitPreviewBuild(true, false, qa.replace("units-qa---", "")))
        assertTrue(!swiggyListedSaleUnitPreviewBuild(true, false, null))
        val (items, shelf) = mixedBasket()
        val requests = mutableListOf<List<SwiggyMcpClient.RequestedItem>>()
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        try {
            scenario.onActivity { activity ->
                val coordinator = SwiggyVoiceOrderCoordinator(activity, announce = {}, onReconnectRequired = {},
                    listedSaleUnitPreview = false, planCartRequest = { _, requested, _ -> requests.add(requested) },
                    checkReviewedCart = { _, _ -> error("No reviewed cart to check") },
                    beforeApply = { error("A matched-only review must not apply a cart") })
                openReview(coordinator, items, shelf)
            }
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText("One item needs your help")))
            onView(withId(R.id.swiggyStepSecondary)).inRoot(isDialog()).perform(scrollTo()).check(matches(withText("Edit your list")))
            assertTrue(requests.isEmpty())
            onView(withText("Review 2 matched items")).inRoot(isDialog()).perform(scrollTo(), click())
            assertEquals(listOf(listOf("dark" to 2, "popcorn" to 1)), requests.map { request ->
                request.map { it.spinId to it.quantity }
            })
        } finally {
            scenario.close()
        }
    }

    @Test fun standardMixedBasketRequiresExplicitSaleUnitChoiceAndKeepsContainerCountUnconfirmed() {
        val (assessed, shelf) = mixedBasket()
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        var owner: SwiggyVoiceOrderCoordinator? = null
        val spoken = listOf("500 ml", "add one as listed")
        var voiceRequests = 0
        try {
            scenario.onActivity { activity ->
                val coordinator = SwiggyVoiceOrderCoordinator(activity, announce = {}, onReconnectRequired = {},
                    listedSaleUnitPreview = true,
                    planCartRequest = { _, _, _ -> error("A listed sale unit must never plan a cart") },
                    checkReviewedCart = { _, _ -> error("A listed sale unit must never read a cart") },
                    beforeApply = { error("A listed sale unit must never apply a cart") })
                owner = coordinator
                coordinator.onScopedVoiceRequested = { respond -> respond(spoken[voiceRequests++]) }
                openReview(coordinator, assessed, shelf, eligible = null) // Ordinary coordinator computes eligibility itself.
            }
            fun milkRadio() = onView(allOf(isAssignableFrom(RadioButton::class.java),
                withText(containsString("Milk Tetra Pack · 500 ml")))).inRoot(isDialog())
            fun blockedAdd() = onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo())
                .check(matches(allOf(withText("Add to cart"), isDisplayed(), not(isEnabled()))))
            fun otherRows() {
                for (listing in listOf("Dark Chocolate · 100 g", "Ready to Eat Butter Popcorn Packet · 50 g")) {
                    onView(withText(containsString(listing))).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
                }
                for (decoy in listOf("Milk Pouch", "Milk Chocolate", "Microwave Kernels", "Caramel Popcorn")) {
                    onView(withText(containsString(decoy))).inRoot(isDialog()).check(doesNotExist())
                }
            }
            fun speak() = onView(withId(R.id.swiggyStepSecondary)).inRoot(isDialog()).perform(scrollTo(), click())
            fun message(part: String) = onView(withId(R.id.swiggyStepMessage)).inRoot(isDialog())
                .check(matches(withText(containsString(part))))
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText("Review your basket")))
            milkRadio().perform(scrollTo()).check(matches(allOf(isDisplayed(), not(isChecked()),
                withText(containsString("does not confirm how many individual containers")))))
            otherRows()
            blockedAdd()
            speak() // An offered size is not consent to the uncertain container count.
            message("No item changed")
            milkRadio().perform(scrollTo()).check(matches(not(isChecked())))
            blockedAdd()
            speak()
            message("one sale unit selected")
            message("physical container count is not confirmed")
            milkRadio().perform(scrollTo()).check(matches(isChecked()))
            otherRows()
            blockedAdd()
            assertEquals(spoken.size, voiceRequests)
        } finally {
            scenario.onActivity {
                owner?.let { coordinator -> (coordinator.javaClass.getDeclaredField("stepDialog")
                    .apply { isAccessible = true }.get(coordinator) as SwiggyOrderStepDialog).dismiss() }
            }
            scenario.close()
        }
    }
}
