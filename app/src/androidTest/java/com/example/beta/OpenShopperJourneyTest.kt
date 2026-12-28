package com.example.beta

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.hamcrest.CoreMatchers.allOf
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.Matcher
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/** Run on a fresh disposable AVD with -PtestOpenShopperRelease=true. No request reaches a network. */
class OpenShopperJourneyTest {
    @Test fun listToWholeCartConfirmation() {
        assumeTrue(BuildConfig.BETA_OPEN_TEST_SHOPPER && android.os.Build.MODEL.contains("sdk"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val reviewOnly = args.getString("reviewOnly") == "true"
        val reviewExample = args.getString("reviewExample") == "true"
        require(!reviewExample || reviewOnly) { "reviewExample requires reviewOnly=true" }
        val calls = CopyOnWriteArrayList<String>()
        val previews = CopyOnWriteArrayList<String>()
        val plannedItems = CopyOnWriteArrayList<List<String>>()
        val planTokens = CopyOnWriteArrayList<String>()
        val appliedTokens = CopyOnWriteArrayList<String>()
        val expiry = System.currentTimeMillis()/1000 + 600
        val existing = """{"spinId":"E","skuId":"X","quantity":1}"""
        data class Pick(val words: String, val spin: String, val sku: String, val name: String, val pack: String,
                        val quantity: Int, val paise: Int) {
            val planLine = "$spin:$sku:$quantity:$name"
            val detail = "$name · $pack · $quantity × ₹${paise / 100}"
            val preview = """{"source":"$words","status":"selected","reason":"matched","offer":{"spinId":"$spin","skuId":"$sku",
                "name":"$name","pack":"$pack","cartUnits":$quantity,"unitPricePaise":$paise}}"""
        }
        val sibling = if (reviewExample) Pick("Order chicken sausages", "A", "S", "Chicken Breakfast Sausages", "500 g", 1, 29000)
            else Pick("two packs of tea", "A", "S", "Tea", "250 g", 2, 5000)
        val wrong = if (reviewExample) Pick("chicken salami to home", "B", "R", "Chicken Chilli Salami", "200 g", 1, 15500)
            else Pick("one pack of rice", "B", "R", "Rice", "500 g", 1, 2300)
        val corrected = if (reviewExample) Pick("the plain one", "C", "O", "Chicken Salami", "200 g", 1, 14900)
            else Pick("two packs of oats", "C", "O", "Oats", "300 g", 2, 2000)
        val originalWords = "${sibling.words}, ${wrong.words}"
        val replacementWords = corrected.words
        val originalPlan = listOf(sibling.planLine, wrong.planLine)
        val revisedPlan = listOf(sibling.planLine, corrected.planLine)
        val fake = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            calls.add(path)
            val body = req.body?.let { okio.Buffer().apply { it.writeTo(this) }.readUtf8() } ?: "{}"
            val input = JSONObject(body)
            val data = when (path) {
                "/swiggy/status" -> """{"connected":true}"""
                "/swiggy/orders" -> """{"orders":[]}"""
                "/swiggy/addresses" -> """{"addresses":[{"id":"home","label":"Home, Flat 18, Garden Apartments"}]}"""
                "/swiggy/basket/shopper-preview" -> {
                    check(req.url.host.startsWith("basket-review-qa---"))
                    if (req.method == "GET") """{"provider":"deepseek","consentVersion":"shopper-pick-v3"}"""
                    else {
                        check(input.getString("addressId") == "home")
                        val words = input.getString("instruction")
                        previews.add(words)
                        val rows = when (words) {
                            originalWords -> {
                                check(!input.has("replacing") && !input.has("priorUnits"))
                                listOf(sibling.preview, wrong.preview)
                            }
                            replacementWords -> {
                                check(input.getString("replacing") == wrong.words && input.getInt("priorUnits") == wrong.quantity)
                                listOf(corrected.preview)
                            }
                            else -> error("Unexpected fixture preview: $words")
                        }
                        """{"version":"shopper-preview-v1","provider":"deepseek","consentVersion":"shopper-pick-v3",
                            "requestId":"${input.getString("requestId")}","addressId":"home","rows":[${rows.joinToString()}]}"""
                    }
                }
                "/swiggy/cart/plan" -> {
                    check(!req.url.host.startsWith("basket-review-qa---"))
                    check(input.getString("addressId") == "home")
                    val items = input.getJSONArray("requestedItems")
                    val rows = List(items.length()) { items.getJSONObject(it) }
                    val actual = rows.map { row -> listOf("spinId", "skuId", "quantity", "displayName")
                        .joinToString(":") { key -> row.get(key).toString() } }
                    check(actual == if (plannedItems.isEmpty()) originalPlan else revisedPlan)
                    plannedItems.add(actual)
                    val after = rows.map { row -> JSONObject().put("spinId", row.getString("spinId"))
                        .put("skuId", row.getString("skuId")).put("quantity", row.getInt("quantity")).toString() }
                        .plus(existing).joinToString(prefix = "[", postfix = "]")
                    val changes = rows.map { row -> JSONObject().put("spinId", row.getString("spinId"))
                        .put("displayName", row.getString("displayName")).put("fromQuantity", 0)
                        .put("toQuantity", row.getInt("quantity")).toString() }.joinToString(prefix = "[", postfix = "]")
                    val planExpiry = expiry + plannedItems.size
                    val claim = """{"version":2,"addressId":"home","cartAddressId":"home","proposedItems":$after,"expiresAt":$planExpiry}"""
                    val token = Base64.getUrlEncoder().withoutPadding().encodeToString(claim.toByteArray()) + "." + "x".repeat(43)
                    planTokens.add(token)
                    """{"existingItems":[$existing],"proposedItems":$after,"confirmationToken":"$token","cartMutationEnabled":true,
                        "changes":$changes,"expiresAt":$planExpiry}"""
                }
                "/swiggy/cart/apply" -> {
                    val token = input.getString("confirmationToken")
                    check(!req.url.host.startsWith("basket-review-qa---") && token == planTokens.last() &&
                        input.getBoolean("persistenceCheck"))
                    appliedTokens.add(token)
                    """{"verified":true,"persistenceVerified":true}"""
                }
                "/swiggy/checkout/status" -> """{"state":"none","message":"No earlier attempt"}"""
                "/swiggy/checkout/review" -> {
                    check(input.getString("addressId") == "home")
                    """{"quoteToken":"quote","expiresAt":$expiry,"addressId":"home","addressLabel":"Home",
                         "addressFull":"Flat 18, Garden Apartments","amount":"175.00","charges":[{"label":"Delivery","amount":"5.00"}],
                         "items":[{"name":"Tea","quantity":2,"variant":"250 g","unitPrice":"50.00"},
                         {"name":"Oats","quantity":2,"variant":"300 g","unitPrice":"20.00"},
                         {"name":"Existing bread","quantity":1,"variant":"400 g","unitPrice":"30.00"}],
                         "methods":[{"id":"COD","paymentMethod":"COD","label":"Cash on delivery"}]}"""
                }
                else -> throw java.io.IOException("Unexpected path: $path")
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                .body(data.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val originals = listOf("safeRequestClient","cartMutationClient").associate { name ->
            val f = SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
            f to f.get(SwiggyMcpClient)
        }
        fun awaitText(text: Matcher<String>) {
            val until = android.os.SystemClock.elapsedRealtime() + 9000
            while (true) {
                inst.waitForIdleSync()
                try {
                    onView(withText(text)).check(matches(isAssignableFrom(android.widget.TextView::class.java)))
                    return
                } catch (e: androidx.test.espresso.NoMatchingViewException) {
                    if (android.os.SystemClock.elapsedRealtime() >= until)
                        throw AssertionError("Waiting for $text, calls: $calls",e)
                }
            }
        }
        fun await(label: String) = awaitText(org.hamcrest.CoreMatchers.`is`(label))
        fun checkSelections(second: String) {
            awaitText(containsString(second))
            onView(withText(containsString(sibling.detail))).inRoot(isDialog())
                .check(matches(isAssignableFrom(android.widget.TextView::class.java)))
        }
        fun button(label:String) {
            await(label)
            onView(withText(label)).perform(scrollTo(), click())
        }
        try {
            originals.keys.forEach { it.set(SwiggyMcpClient, fake) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                onView(withText("Not now")).inRoot(isDialog()).perform(click())
                onView(withId(R.id.swiggyConnectionStatus)).check(matches(withText(R.string.swiggy_connection_ready)))
                onView(withId(R.id.orderCommandInput)).perform(scrollTo(),replaceText(originalWords),closeSoftKeyboard())
                onView(withId(R.id.orderSubmitButton)).perform(scrollTo(),click())
                button("Use AI shopping")
                await(inst.targetContext.getString(R.string.swiggy_location_prompt_skip))
                onView(withText(R.string.swiggy_location_prompt_skip)).perform(click())
                button("Deliver here")
                await("Check your groceries")
                checkSelections(wrong.detail)
                assertEquals(listOf(originalPlan), plannedItems.toList())
                onView(allOf(withText("Change item"), withParent(hasDescendant(withText(wrong.words)))))
                    .inRoot(isDialog()).perform(scrollTo(),click())
                await("${wrong.name} · ${wrong.pack} × ${wrong.quantity}")
                onView(withId(R.id.basketChangeInstruction)).inRoot(isDialog())
                    .perform(scrollTo(),replaceText(replacementWords),closeSoftKeyboard())
                assertEquals(listOf(originalWords), previews.toList())
                button("Find replacement")
                checkSelections(corrected.detail)
                onView(withText(containsString(wrong.detail))).inRoot(isDialog()).check(doesNotExist())
                assertEquals(listOf(originalPlan, revisedPlan), plannedItems.toList())
                assertFalse("/swiggy/cart/apply" in calls)

                scenario.moveToState(Lifecycle.State.CREATED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                checkSelections(corrected.detail)
                assertEquals(listOf(originalWords, replacementWords), previews.toList())
                assertEquals(listOf(originalPlan, revisedPlan, revisedPlan), plannedItems.toList())
                assertEquals(3, planTokens.distinct().size)
                assertFalse("/swiggy/cart/apply" in calls)
                assertFalse("/swiggy/checkout/review" in calls)
                assertFalse("/swiggy/checkout/place" in calls)
                if (reviewOnly) {
                    assertTrue(appliedTokens.isEmpty())
                    if (reviewExample) onView(withText("Review and pay in Beta")).inRoot(isDialog()).check(doesNotExist())
                    return@use
                }
                button("Add 2 items to cart")
                button("Review and pay in Beta")
                await("How would you like to pay?")
                onView(withText(containsString("Cash on delivery"))).inRoot(isDialog()).perform(scrollTo(),click())
                await("Place this order for ₹175.00?")
                onView(withText("Existing bread")).inRoot(isDialog()).perform(scrollTo())
                assertEquals(1,calls.count { it == "/swiggy/cart/apply" })
                assertEquals(listOf(planTokens.last()), appliedTokens.toList())
                assertEquals(1,calls.count { it == "/swiggy/checkout/review" })
                assertEquals(1,calls.count { it == "/swiggy/checkout/status" })
                assertFalse("/swiggy/checkout/place" in calls)
            }
        } finally {
            originals.forEach { (field, value) -> field.set(SwiggyMcpClient,value) }
        }
    }
}
