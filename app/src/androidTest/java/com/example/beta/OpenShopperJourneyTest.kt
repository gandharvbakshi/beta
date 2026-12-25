package com.example.beta

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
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
        val calls = CopyOnWriteArrayList<String>()
        val expiry = System.currentTimeMillis()/1000 + 600
        val existing = """{"spinId":"E","skuId":"X","quantity":1}"""
        val after = """[{"spinId":"A","skuId":"S","quantity":2},$existing]"""
        val claim = """{"version":2,"addressId":"home","cartAddressId":"home","proposedItems":$after,"expiresAt":$expiry}"""
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(claim.toByteArray()) + "." + "x".repeat(43)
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
                        check(input.getString("instruction") == "two packs of tea")
                        """{"version":"shopper-preview-v1","provider":"deepseek","consentVersion":"shopper-pick-v3",
                            "requestId":"${input.getString("requestId")}","addressId":"home","rows":[
                            {"source":"two packs of tea","status":"selected","reason":"matched",
                             "offer":{"spinId":"A","skuId":"S","name":"Tea","pack":"250 g","cartUnits":2,"unitPricePaise":5000}}]}"""
                    }
                }
                "/swiggy/cart/plan" -> {
                    check(!req.url.host.startsWith("basket-review-qa---"))
                    val line = input.getJSONArray("requestedItems").getJSONObject(0)
                    check(line.getInt("quantity") == 2 && line.getString("skuId") == "S")
                    """{"existingItems":[$existing],"proposedItems":$after,"confirmationToken":"$token","cartMutationEnabled":true,
                        "changes":[{"spinId":"A","displayName":"Tea","fromQuantity":0,"toQuantity":2}],"expiresAt":$expiry}"""
                }
                "/swiggy/cart/apply" -> {
                    check(!req.url.host.startsWith("basket-review-qa---") && input.getString("confirmationToken") == token &&
                        input.getBoolean("persistenceCheck"))
                    """{"verified":true,"persistenceVerified":true}"""
                }
                "/swiggy/checkout/status" -> """{"state":"none","message":"No earlier attempt"}"""
                "/swiggy/checkout/review" -> {
                    check(input.getString("addressId") == "home")
                    """{"quoteToken":"quote","expiresAt":$expiry,"addressId":"home","addressLabel":"Home",
                         "addressFull":"Flat 18, Garden Apartments","amount":"135.00","charges":[{"label":"Delivery","amount":"5.00"}],
                         "items":[{"name":"Tea","quantity":2,"variant":"250 g","unitPrice":"50.00"},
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
        fun await(label:String) {
            val until = android.os.SystemClock.elapsedRealtime() + 9000
            while (true) {
                inst.waitForIdleSync()
                try {
                    onView(withText(label)).check(matches(isAssignableFrom(android.widget.TextView::class.java)))
                    return
                } catch (e: androidx.test.espresso.NoMatchingViewException) {
                    if (android.os.SystemClock.elapsedRealtime() >= until)
                        throw AssertionError("Waiting for $label, calls: $calls",e)
                }
            }
        }
        fun button(label:String) {
            await(label)
            onView(withText(label)).perform(scrollTo(), click())
        }
        try {
            originals.keys.forEach { it.set(SwiggyMcpClient, fake) }
            ActivityScenario.launch(MainActivity::class.java).use {
                onView(withText("Not now")).inRoot(isDialog()).perform(click())
                onView(withId(R.id.swiggyConnectionStatus)).check(matches(withText(R.string.swiggy_connection_ready)))
                onView(withId(R.id.orderCommandInput)).perform(scrollTo(),replaceText("two packs of tea"),closeSoftKeyboard())
                onView(withId(R.id.orderSubmitButton)).perform(scrollTo(),click())
                button("Use AI shopping")
                await(inst.targetContext.getString(R.string.swiggy_location_prompt_skip))
                onView(withText(R.string.swiggy_location_prompt_skip)).perform(click())
                button("Deliver here")
                await("Check your groceries")
                assertFalse("/swiggy/cart/apply" in calls)
                button("Add 1 item to cart")
                button("Review and pay in Beta")
                await("How would you like to pay?")
                onView(withText(org.hamcrest.CoreMatchers.containsString("Cash on delivery"))).inRoot(isDialog()).perform(scrollTo(),click())
                await("Place this order for ₹135.00?")
                onView(withText("Existing bread")).inRoot(isDialog()).perform(scrollTo())
                assertEquals(1,calls.count { it == "/swiggy/cart/apply" })
                assertEquals(1,calls.count { it == "/swiggy/checkout/review" })
                assertEquals(1,calls.count { it == "/swiggy/checkout/status" })
                assertFalse("/swiggy/checkout/place" in calls)
            }
        } finally {
            originals.forEach { (field, value) -> field.set(SwiggyMcpClient,value) }
        }
    }
}
