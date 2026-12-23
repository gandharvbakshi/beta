package com.example.beta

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
import com.example.beta.SwiggyMcpClient.SwiggyMcpResult
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.SwiggyAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.hamcrest.CoreMatchers.allOf
import org.hamcrest.CoreMatchers.anyOf
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.not
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real address tap and coordinator; all shopping / provider reads are local test doubles. */
@RunWith(AndroidJUnit4::class)
class SwiggyStandardFirstJourneyTest {
    @Test fun directStandardNeverCallsModel() = exercise("black pepper", Outcome.DIRECT)
    @Test fun optedInPrivateServerReviewDoesNotChooseAPhoneShelfFirst() =
        exercise("  black pepper  ", Outcome.SERVER_ONLY)
    @Test fun emptyShelfNeverCallsModel() = exercise("500 g poha and black pepper", Outcome.EMPTY)
    @Test fun failedOptionalReviewRetainsPricedSibling() = exercise("500 g poha and black pepper", Outcome.FAILED)
    @Test fun changedMerchantPriceRetainsOriginalSibling() = exercise("500 g poha and black pepper", Outcome.DRIFT)
    @Test fun matchingOptionalReviewPricesWholeBasket() = exercise("500 g poha and black pepper", Outcome.MATCHED)
    @Test fun partialOptionalReviewKeepsExactSiblingAndShowsHeldRow() =
        exercise("500 g poha and black pepper and 250 ml dish soap", Outcome.PARTIAL)
    @Test fun ordinaryPrintedChoiceKeepsPricedSiblingWithoutAnOptionalReview() {
        assumeTrue(BuildConfig.DEBUG && BuildConfig.BETA_NAMED_METRIC_PREVIEW &&
            BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED)
        exercise("cucumbers and black pepper", Outcome.PRINTED_CHOICE)
    }
    private enum class Outcome { DIRECT, EMPTY, FAILED, DRIFT, MATCHED, PARTIAL, PRINTED_CHOICE, SERVER_ONLY }

    private fun exercise(source:String, outcome:Outcome) {
        val partial = outcome == Outcome.PARTIAL
        val printedChoice = outcome == Outcome.PRINTED_CHOICE
        val optional = outcome in setOf(Outcome.FAILED,Outcome.DRIFT,Outcome.MATCHED,Outcome.PARTIAL)
        val selection = GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.DEEPSEEK, GroceryIntentContract.INTERPRETED)
        val measuredPohaQuery = swiggyCatalogueLookup(prepareSwiggyMcpItems("500 g poha") { null }.single()).first
        val measuredSoapQuery = swiggyCatalogueLookup(prepareSwiggyMcpItems("250 ml dish soap") { null }.single()).first
        val ready = CountDownLatch(1); val requested = CountDownLatch(1)
        val shelfReads = AtomicInteger(); val modelReads = AtomicInteger(); val commerce = AtomicInteger()
        var reply:SwiggyCallback<SwiggyBasketReview>? = null
        lateinit var coordinator:SwiggyVoiceOrderCoordinator
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        try {
            scenario.onActivity { host ->
                coordinator = SwiggyVoiceOrderCoordinator(host, announce = { message ->
                    // Both existing presenters announce after publishing the screen, not on entering the network step.
                    if (message.contains("pack size",true) || message.contains("Beta could not use that review") || message.contains("preview only", true) ||
                        message.contains("Review everything together.") || message.contains("Verified item subtotal") ||
                        message.contains("Choose a listed product")) ready.countDown()
                }, onReconnectRequired = {}, readIntentSelection = { selection }, standardFirstPrivatePreview = true,
                    standardServerReviewEnabled = outcome == Outcome.SERVER_ONLY,
                    serverBasketReviewEnabled = true, serverBasketContract = SwiggyBasketReview.SCOPED_CONTRACT,
                    planCartRequest = { _,_,_ -> commerce.incrementAndGet() }, beforeApply = { commerce.incrementAndGet(); false },
                    onCheckoutRequested = { commerce.incrementAndGet() }, checkReviewedCart = { _,_ -> commerce.incrementAndGet() },
                    readShelfBatch = SwiggyShelfReader { _,address,queries,_,_,_,_,_,sellerFacts,callback ->
                        assertTrue("Every priced private shelf needs seller evidence, including plain names", sellerFacts)
                        assertEquals("synthetic-home",address); shelfReads.incrementAndGet()
                        val shelves = queries.map { query ->
                            val candidate = when (query) {
                                measuredPohaQuery -> if (outcome == Outcome.EMPTY) null else seller("Poha","G1","bag", "net weight 500 g",4500)
                                measuredSoapQuery -> seller("Dish Soap","E1","bottle","net volume 250 ml",6100)
                                "black pepper" -> seller("Black Pepper","D1","pouch","net weight 100 g",5700)
                                "cucumbers" -> printedCucumber()
                                else -> error("Unexpected synthetic query")
                            }
                            Recommendations(listOfNotNull(candidate), suggested=candidate, query=query)
                        }
                        callback(SwiggyMcpResult.Success(shelves))
                    }, reviewBasketRequest = { flight,cb ->
                        if (outcome == Outcome.SERVER_ONLY) {
                            assertEquals(source, flight.instruction)
                            assertEquals(selection, flight.selection)
                        }
                        modelReads.incrementAndGet(); reply = cb; requested.countDown()
                        if (printedChoice) cb(SwiggyMcpResult.Failure("unexpected optional lookup", httpCode = 422))
                    })
                fun f(name:String) = coordinator.javaClass.getDeclaredField(name).apply { isAccessible=true }
                f("running").setBoolean(coordinator,true); f("hostResumed").setBoolean(coordinator,true)
                f("operationGeneration").setLong(coordinator,1L); f("activeIntentSelection").set(coordinator,selection)
                f("serverInstruction").set(coordinator,source)
                coordinator.javaClass.getDeclaredMethod("presentAddressChoice",Long::class.javaPrimitiveType,List::class.java,
                    AddressNext::class.java,Int::class.javaPrimitiveType,Boolean::class.javaPrimitiveType,Boolean::class.javaPrimitiveType)
                    .apply { isAccessible=true }.invoke(coordinator,1L,listOf(SwiggyAddress("synthetic-home","Fictional address")),
                        AddressNext.Server(source,selection),0,false,false)
            }
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo(),click())
            if (outcome == Outcome.SERVER_ONLY) {
                assertTrue("the already-consented server alone was asked", requested.await(12,TimeUnit.SECONDS))
                assertEquals(0,shelfReads.get()); assertEquals(1,modelReads.get()); assertEquals(0,commerce.get())
                return
            }
            if (optional) {
                assertTrue("optional lookup started",requested.await(12,TimeUnit.SECONDS))
                val callback = requireNotNull(reply)
                if (outcome == Outcome.FAILED) callback(SwiggyMcpResult.Failure("unavailable",httpCode=422))
                else callback(SwiggyMcpResult.Success(receipt(source, if (outcome == Outcome.DRIFT) 5600 else 5700, partial)))
                callback(SwiggyMcpResult.Failure("duplicate callback must not replace the screen"))
            }
            assertTrue("review was rendered",ready.await(12,TimeUnit.SECONDS))
            val accepted = outcome == Outcome.MATCHED || partial
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText(if (accepted) "Check these cart changes" else "Review your basket")))
            val subtotal = if (accepted) "₹102" else "₹57"
            if (accepted) onView(withText(containsString("Verified item subtotal: $subtotal"))).inRoot(isDialog()).check(matches(isDisplayed()))
            else onView(withId(R.id.swiggyStepMessage)).inRoot(isDialog()).check(matches(withText(containsString("Verified item subtotal: $subtotal"))))
            if (outcome != Outcome.DIRECT && !accepted && !printedChoice)
                onView(withText("No match")).inRoot(isDialog()).check(matches(isDisplayed()))
            if (printedChoice) {
                val confirm = onView(withText("Yes, I want Fresh Cucumbers · 500 g bag")).inRoot(isDialog())
                confirm.perform(scrollTo()).check(matches(allOf(isEnabled(), isNotChecked()))).perform(click())
                confirm.check(matches(isChecked()))
                onView(withId(R.id.swiggyStepMessage)).inRoot(isDialog()).check(matches(withText(allOf(
                    containsString("selected."),
                    containsString("Verified item subtotal: ₹105. Items still to review: 0."),
                ))))
                onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).check(matches(not(isEnabled())))
                onView(withText(containsString("Black Pepper · 1 pouch; net weight 100 g — ₹57 each · ₹57 for 1")))
                    .inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
            }
            if (outcome == Outcome.FAILED || outcome == Outcome.DRIFT)
                onView(withId(R.id.swiggyStepMessage)).inRoot(isDialog()).check(matches(withText(containsString("Beta could not use that review"))))
            if (partial) {
                onView(withId(R.id.swiggyStepMessage)).inRoot(isDialog()).check(matches(withText(
                    containsString("Verified item subtotal: ₹102. Items still to review: 1."))))
                for ((name, price) in listOf("Black Pepper" to "₹57", "Poha" to "₹45")) {
                    onView(allOf(withText(containsString("$price each · $price for 1")), hasSibling(hasDescendant(withText(name)))))
                        .inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
                }
                onView(allOf(withText("Not added"), hasSibling(withText("250 ml dish soap"))))
                    .inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
                // No enabled cart or checkout action anywhere in the preview, including off-screen cards.
                onView(allOf(isAssignableFrom(android.widget.Button::class.java), isEnabled(), withEffectiveVisibility(Visibility.VISIBLE),
                    not(anyOf(withId(R.id.swiggyStepClose), withText("Done"), withText("Change address"), withText("Edit your list")))))
                    .inRoot(isDialog()).check(doesNotExist())
                onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).check(matches(withText("Done"))).perform(scrollTo(),click())
            }
            assertEquals(1,shelfReads.get()); assertEquals(if(optional) 1 else 0,modelReads.get()); assertEquals(0,commerce.get())
        } finally {
            scenario.onActivity { coordinator.cancel() }; scenario.close()
        }
    }

    private fun printedCucumber(): RecommendationCandidate {
        val spin = "s-cucumbers"; val sku = "cucumbers-500"; val title = "Fresh Cucumbers"; val size = "500 g bag"
        val fact = "sf1:" + "d".repeat(64)
        val proof = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"displayName":"$title","quantityDescription":"$size"}}"""
        return RecommendationCandidate(spin, "$title · $size", skuId = sku, variant = size,
            merchandiseEvidenceRequested = true, catalogueSellerFact = fact,
            catalogueListingIdentity = SwiggyMcpClient.CatalogueListingIdentity(spin, sku, fact, title, title),
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku,
                CatalogueQuantityFields(quantityDescription = size)),
            catalogueIngredients = requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(proof).parseStrict(), spin, sku, emptySet())),
            catalogueUnitPrice = SwiggyShelfUnitPrice(spin, sku, 4800),
            cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(spin, sku, 4))
    }

    private fun seller(name:String,sku:String,outer:String,net:String,price:Long):RecommendationCandidate {
        val spin="s-$sku"; val echo="1 $outer"; val variant="$echo; $net"
        val proof="""{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"displayName":"$name","variantName":"$variant","quantityDescription":"$echo"}}"""
        return RecommendationCandidate(spin,"$name · $variant",skuId=sku,variant=variant,merchandiseEvidenceRequested=true,
            catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation",spin,sku,CatalogueQuantityFields(variantName=variant,quantityDescription=echo)),
            catalogueIngredients=requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(proof).parseStrict(),spin,sku,emptySet())),
            catalogueUnitPrice=SwiggyShelfUnitPrice(spin,sku,price))
    }
    private fun receipt(source:String,pepper:Int,heldDishSoap:Boolean):SwiggyBasketReview {
        fun span(text:String):String {
            val pos=source.indexOf(text)
            return """{"end_utf16":${pos+text.length},"start_utf16":$pos,"text":"$text"}"""
        }
        fun row(n:Int,text:String,name:String,sku:String,variant:String,price:Int,basis:String):String {
            val offer="""{"cartUnits":1,"linePricePaise":$price,"maxUnits":20,"name":"$name","previouslyBought":false,"quantityBasis":"$basis","quantityMode":"target","skuId":"$sku","spinId":"s-$sku","unitPricePaise":$price,"variant":"$variant"}"""
            return """{"choices":[$offer],"id":"row$n","name":"$text","reason":null,"requirements":[],"selected":$offer,"source":${span(text)}}"""
        }
        val rows=listOfNotNull(row(0,"500 g poha","Poha","G1","1 bag; net weight 500 g",4500,"converted"),
            row(1,"black pepper","Black Pepper","D1","1 pouch; net weight 100 g",pepper,"default_one"),
            if (heldDishSoap) """{"choices":[],"id":"row2","name":"250 ml dish soap","reason":"held","requirements":[],"selected":null,"source":${span("250 ml dish soap")}}""" else null).joinToString(",")
        val disclosures=Regex(" and ").findAll(source).mapIndexed { n, match ->
            """{"disposition":"neutral","id":"u$n","kind":"uncovered","rowIds":[],"source":{"end_utf16":${match.range.last+1},"start_utf16":${match.range.first},"text":" and "}}"""
        }.joinToString(",")
        val wire="""{"actionAllowed":false,"addressId":"synthetic-home","complete":${!heldDishSoap},"contract_version":"swiggy-basket-review-v3","coverageClear":true,"disclosures":[$disclosures],"expiresInSeconds":600,"instruction":"$source","provider":"deepseek","reviewId":"3a71755a-1d3e-461a-9822-342fb2482307","rows":[$rows],"totalEstimatePaise":${4500+pepper},"warnings":[]}"""
        return requireNotNull(SwiggyBasketReview.parse(wire,source,"synthetic-home","deepseek",SwiggyBasketReview.SCOPED_CONTRACT))
    }
}
