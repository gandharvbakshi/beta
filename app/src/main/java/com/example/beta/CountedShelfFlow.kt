package com.example.beta

import android.app.Activity
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.example.beta.SwiggyMcpClient.SwiggyAddress
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Only these two reads exist on this client. Each logical call may leave the device at most once,
 * including OkHttp protocol follow-ups. No public-host fallback or commerce client is accepted. */
internal class CountedShelfGateway(private val token: () -> String, private val sent: (String) -> Unit = {}) {
    private val client = OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false)
        .followSslRedirects(false).callTimeout(70,TimeUnit.SECONDS).readTimeout(65,TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val req = chain.request()
            if (req.tag(AtomicBoolean::class.java)?.compareAndSet(false,true) != true) throw IOException("Preview already attempted")
            sent(req.method)
            chain.proceed(req)
        }.build()

    fun addresses() = read("/swiggy/addresses",null)
    fun preview(source: String, addressId: String, provider: GroceryIntentProvider): List<CountedShelfReview.Row> {
        require(provider != GroceryIntentProvider.AUTO)
        val expected=checkNotNull(CountedShelfReview.privateContract(BuildConfig.DEBUG,BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED,
            AppConfig.backendBaseUrl,BuildConfig.BETA_COUNTED_INDIVIDUALS_ENABLED))
        return ShelfPreviewTransport.CountedPost(source,provider.requestValue,addressId,expected).readOnce(::read)
    }
    private fun read(path: String, body: String?): String {
        check(CountedShelfReview.enabled(BuildConfig.DEBUG, BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED,AppConfig.backendBaseUrl))
        val builder = Request.Builder().url(CountedShelfReview.BASE + path)
            .header("x-beta-backend-key",AppConfig.backendApiKey).header("x-beta-installation-token",token())
            .tag(AtomicBoolean::class.java,AtomicBoolean())
        if (body != null) builder.post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        return client.newCall(builder.build()).execute().use { response ->
            check(response.isSuccessful) { "Private shelf unavailable (HTTP ${response.code})" }
            val source = requireNotNull(response.body).source()
            val max = if (body == null) 2_000_000L else 65_536L
            require(!source.request(max+1))
            source.readUtf8()
        }
    }
}

/** One transient read session. Called on Main. A fresh saved-address tap is required per basket. */
internal class CountedShelfFlow(
    private val activity: Activity,
    private val dialog: SwiggyOrderStepDialog,
    private val provider: GroceryIntentProvider,
    private val getAddresses: () -> List<SwiggyAddress>,
    private val getPreview: (String,String) -> List<CountedShelfReview.Row>,
    private val currentConsent: () -> Boolean,
    private val close: () -> Unit,
) {
    private var active = true
    private var job: Job? = null
    private var submitted = false
    private var started = false
    fun invalidate() { active = false; job?.cancel() }
    private fun current() = active && !activity.isDestroyed && !activity.isFinishing
    private fun permitted(): Boolean {
        if (!current()) return false
        if (currentConsent()) return true
        close()
        return false
    }
    private fun waitScreen(message: String) = SwiggyStepScreen("Swiggy Instamart","Checking your list",
        message,"Nothing is being added to your cart.", cancel=close)
    private fun <T> read(message: String, get: () -> T, show: (T) -> Unit) {
        if (!permitted()) return
        dialog.show(waitScreen(message))
        job = (activity as LifecycleOwner).lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { get() }
                if (permitted()) show(result)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (permitted()) dialog.show(SwiggyStepScreen("Swiggy Instamart","Preview unavailable",
                    "The shop preview could not be verified.","Nothing was added to your cart.",
                    tertiary=SwiggyStepAction("Close preview", close),cancel=close))
            }
        }
    }
    fun start(source: String) {
        if (started) return
        started = true
        read("Checking your saved delivery addresses.", {
            getAddresses().also { rows ->
                require(rows.size in 1..50 && rows.none { it.id.isBlank() } && rows.distinctBy { it.id }.size == rows.size)
            }
        }) { addresses ->
            dialog.show(SwiggyStepScreen("Swiggy Instamart","Choose a saved address",
                "Choose the address to check local listings. Beta will send your list to ${provider.displayName} and use the saved address for the shop search.",
                "This preview cannot add anything to your cart.",
                choices=addresses.map { address ->
                    val p = swiggyAddressPresentation(address)
                    SwiggyStepChoice(p.title,p.detail) {
                        if (!submitted && permitted()) {
                            submitted = true
                            read("Checking the shop’s listings.", { getPreview(source,address.id) }) { rows ->
                                dialog.show(CountedShelfReview.screen(rows,close))
                            }
                        }
                    }
                }, cancel=close))
        }
    }
}
