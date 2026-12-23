package com.example.beta

import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.math.BigDecimal
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CountedShelfPhoneTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    // A revision, gate, marker and entire independent oracle are one immutable choice.
    // The caller cannot supply a source, expected answer, address ID, provider or endpoint.
    private class Expected(val source: String, val count: Int, val outer: String, val noun: Regex,
                           private val wrongVariant: Regex? = null) {
        fun matchesListing(label: String) = noun.containsMatchIn(label) && wrongVariant?.containsMatchIn(label) != true
    }
    private enum class Case(val gate: String, val revision: String, val marker: String, val source: String,
                            val expected: List<Expected>) {
        V67("betaCountedShelfOnce","beta-backend-staging-intent-nov13-reviewed-v67",
            "nov13-reviewed-v67-counted-shelf.spent","One packet of cashews and two bottles of coconut oil.",
            listOf(Expected("one packet of cashews",1,"packet",Regex("(?i)\\bcashews?\\b")),
                   Expected("two bottles of coconut oil",2,"bottle",Regex("(?i)(?=.*\\bcoconut\\b)(?=.*\\boil\\b)")))),
        V68("betaCountedFunnelOnce","beta-backend-staging-intent-nov13-funnel-v68",
            "nov13-funnel-v68-counted-shelf.spent","One bottle of apple cider vinegar and two packets of raisins.",
            listOf(Expected("one bottle of apple cider vinegar",1,"bottle",Regex("(?i)\\bapple[\\s-]+cider[\\s-]+vinegar\\b")),
                   Expected("two packets of raisins",2,"packet",Regex("(?i)\\braisins?\\b")))),
        V69("betaCountedOptionsOnce","beta-backend-staging-intent-nov13-options-v69",
            "nov13-options-v69-counted-shelf.spent","One carton of toned milk and two bars of dark chocolate.",
            listOf(Expected("one carton of toned milk",1,"carton",Regex("(?i)\\btoned[\\s-]+milk\\b"),
                Regex("(?i)\\b(?:flavou?r(?:s|ed|ing)?|chocolates?|strawberr(?:y|ies)|banana|vanilla|mango|rose|badam|almond|kesar|saffron|elaichi|cardamom|pista|pistachio|butterscotch|coffee|double[\\s-]+toned)\\b")),
                Expected("two bars of dark chocolate",2,"bar",Regex("(?i)\\bdark[\\s-]+chocolates?\\b"))))
    }
    private fun status(value: String) = inst.sendStatus(0,Bundle().apply { putString("counted_shelf",value) })

    // Never use matchers that dump a view hierarchy containing saved addresses or private listings.
    private fun root(): View? = WindowInspector.getGlobalWindowViews().singleOrNull {
        it.isShown && it.findViewById<TextView>(R.id.swiggyStepTitle)?.isShown == true }
    // Propagate an invariant failure to JUnit; never throw from Android's main looper.
    private fun onMain(action: () -> Unit) {
        var failure: Throwable? = null
        inst.runOnMainSync { try { action() } catch (t: Throwable) { failure=t } }
        failure?.let { throw it }
    }
    private fun waitMain(reason: String, seconds: Int, check: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + seconds * 1000L
        do {
            var ok = false
            var failed = false
            onMain {
                failed = root()?.findViewById<TextView>(R.id.swiggyStepTitle)?.text == "Preview unavailable"
                ok = check()
            }
            if (ok) return
            check(!failed) { "Private preview was unavailable: $reason" }
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < until)
        error("Private preview did not reach: $reason")
    }
    private fun texts(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }
    private fun visible(v: View) = v.isShown && v.getGlobalVisibleRect(Rect())
    private fun reveal(v: View) { v.requestRectangleOnScreen(Rect(0,0,v.width,v.height),true) }

    @Test fun ownerHomeStockReviewOnce() = stockReviewOnce(Case.V67)
    @Test fun ownerHomeFunnelReviewOnce() = stockReviewOnce(Case.V68)
    @Test fun ownerHomeOptionsReviewOnce() = stockReviewOnce(Case.V69)

    @Test fun optionsCaseOfflineRejectsWrongOrFlavouredListings() {
        val (milk,bar) = Case.V69.expected
        check(milk.matchesListing("Brand Toned Milk · 1 litre"))
        for (other in listOf("Full Cream Milk", "Chocolate Toned Milk", "Toned Milk · Strawberry",
                "Double-toned milk", "Toned Milk, flavoured", "Toned milk – flavored")) check(!milk.matchesListing(other))
        check(bar.matchesListing("Brand Dark Chocolate Bar · 50 g"))
        for (other in listOf("Dark roast coffee", "Milk Chocolate Bar", "Dark wrapper · milk chocolate"))
            check(!bar.matchesListing(other))
    }

    private fun stockReviewOnce(case: Case) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString(case.gate) == "true")
        check(args.keySet().filter { it.startsWith("beta",true) }.toSet() == setOf(case.gate,
            "betaVerifiedRevision","betaPreviewSalt","betaPreviewAnchors") &&
            args.getString("betaVerifiedRevision") == case.revision)
        val context = inst.targetContext
        check(context.packageName == "live.betaapp.android" && BuildConfig.BETA_INTENT_INTERPRETED_ENABLED &&
            !BuildConfig.BETA_INTENT_PUBLIC_OPENAI_ENABLED && AppConfig.backendApiKey.isNotBlank() &&
            CountedShelfReview.enabled(BuildConfig.DEBUG, BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED,AppConfig.backendBaseUrl) &&
            !SwiggyCartMutationGuard.isInFlight() && !SwiggyPendingCartStore(context).isPending() && !SwiggyCheckoutStore(context).isPending())
        val scope = GroceryAddressIsolationOnceTest()
        val token = scope.existingToken(context)
        val salt = args.getString("betaPreviewSalt").orEmpty()
        val anchors = args.getString("betaPreviewAnchors").orEmpty()
        val groups = anchors.split(':').map { it.split('.') }
        check(salt.matches(Regex("[0-9a-f]{32}")) && anchors.length <= 800 && groups.size == 3 &&
            groups.all { it.size in 1..4 && it.all(Regex("[a-f0-9]{64}")::matches) } &&
            groups.flatten().distinct().size == groups.sumOf { it.size })
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val gateway = CountedShelfGateway({ token }) { requests.add(it) }
        val observed = AtomicReference<List<CountedShelfReview.Row>>()
        check(context.getFileStreamPath(case.marker).createNewFile()) { "Private preview already attempted" }
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        var flow: CountedShelfFlow? = null
        var dialog: SwiggyOrderStepDialog? = null
        var displayed = 0; var held = 0; var only = 0; var unpriced = 0; var priced = 0
        var correctSource = 0; var listingRows = 0; var matchedNoun = 0; var matchedBoth = 0; var sourceOnly = 0
        var subtotal = BigDecimal.ZERO
        fun report(stage: String) = status("stage=$stage requests=${requests.size} rows=$displayed held=$held listing_only=$only unpriced=$unpriced priced=$priced " +
            "source_counts_correct=$correctSource source_only=$sourceOnly listing_rows=$listingRows listing_noun_matched=$matchedNoun source_and_listing_correct=$matchedBoth cart=0")
        try {
            scenario.onActivity { host ->
                val screen = SwiggyOrderStepDialog(host)
                dialog = screen
                flow = CountedShelfFlow(host,screen,GroceryIntentProvider.OPENAI, getAddresses={
                    val raw = gateway.addresses()
                    val home = scope.ownerApprovedHomes(raw,SwiggyMcpClient.parseAddressesResponse(raw),salt,anchors,
                        uniqueMatchingHomePreview=true).single()
                    listOf(home)
                }, getPreview={ source, id ->
                    check(source == case.source)
                    gateway.preview(source,id,GroceryIntentProvider.OPENAI).also(observed::set)
                }, currentConsent={host.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)},
                    close={flow?.invalidate(); screen.dismiss()}).also { it.start(case.source) }
            }
            waitMain("one authorised saved Home",75) {
                val window = root() ?: return@waitMain false
                if (window.findViewById<TextView>(R.id.swiggyStepTitle).text != "Choose a saved address") return@waitMain false
                val items = window.findViewById<ViewGroup>(R.id.swiggyStepItems)
                check(items.childCount == 1 && requests.toList() == listOf("GET"))
                val home = items.getChildAt(0) as Button
                reveal(home)
                visible(home) && home.performClick()
            }
            waitMain("review screen",75) {root()?.findViewById<TextView>(R.id.swiggyStepTitle)?.text == "Review your basket"}
            check(requests.toList() == listOf("GET","POST"))
            val reply = requireNotNull(observed.get())
            for ((i,row) in reply.withIndex()) {
                var fields: List<TextView> = emptyList()
                waitMain("review row",3) {
                    val cards = requireNotNull(root()).findViewById<ViewGroup>(R.id.swiggyStepItems)
                    check(cards.childCount == reply.size)
                    fields = texts(cards.getChildAt(i))
                    check(fields.size == 3 && fields.none { it is Button })
                    reveal(fields.last()); fields.all(::visible)
                }
                onMain {
                    val (title, badge, detail) = fields.map { it.text.toString() }
                    check(title == "You asked for: ${row.source}")
                    val lines = detail.lines()
                    check(lines.first() == "Requested count: ${row.count}" + (row.outer?.let { " · $it" } ?: ""))
                    val listing = row.listing
                    if (listing != null) check(lines.size == 3 && lines[1] == "Shop sells: $listing")
                    else check(lines.size == 2)
                    when (badge) {
                        "No match confirmed" -> { check(row.state == CountedShelfReview.State.HELD && lines.last() == "No matching pack was confirmed."); held++ }
                        "Sale unit not confirmed" -> { check(row.state == CountedShelfReview.State.LISTING_ONLY &&
                            lines.last() == "The shop listing does not confirm the requested sale unit or quantity."); only++ }
                        "Price unavailable" -> { check(row.state == CountedShelfReview.State.UNPRICED && lines.last() == "Price not shown by shop."); unpriced++ }
                        "Priced listing" -> {
                            check(row.state == CountedShelfReview.State.PRICED)
                            val match = requireNotNull(Regex("₹(\\d+(?:\\.\\d{1,2})?) each · ₹(\\d+(?:\\.\\d{1,2})?) for (\\d+)").matchEntire(lines.last()))
                            val unit = match.groupValues[1].toBigDecimal()
                            val line = match.groupValues[2].toBigDecimal()
                            check(unit.movePointRight(2).longValueExact() == row.paise && match.groupValues[3].toInt() == row.count &&
                                line.compareTo(unit * row.count.toBigDecimal()) == 0)
                            subtotal += line
                            priced++
                        }
                        else -> error("Unexpected displayed shelf state")
                    }
                    val sourceKey = row.source.trim().trimEnd('.').lowercase(java.util.Locale.ROOT)
                        .let { if (i == 1) it.removePrefix("and ") else it }
                    val expected = case.expected.getOrNull(i)
                    val sourceFits = expected != null && sourceKey == expected.source && row.count == expected.count && row.outer == expected.outer
                    val listingFits = listing != null && expected?.matchesListing(listing) == true
                    if (sourceFits) correctSource++
                    if (sourceFits && listing == null) sourceOnly++
                    if (listing != null) listingRows++
                    if (listingFits) matchedNoun++
                    if (sourceFits && listingFits) matchedBoth++
                    displayed++
                }
            }
            waitMain("disabled add control",3) {
                val v = requireNotNull(root()).findViewById<Button>(R.id.swiggyStepPrimary)
                reveal(v); visible(v) && !v.isEnabled && !v.isClickable && v.text == "Add to cart"
            }
            waitMain("priced item subtotal",3) {
                val message = requireNotNull(root()).findViewById<TextView>(R.id.swiggyStepMessage)
                reveal(message)
                val amount = if (priced == 0) "not available" else "₹" + subtotal.stripTrailingZeros().toPlainString()
                visible(message) && message.text == "Priced item subtotal: $amount. Priced items: $priced of $displayed."
            }
            report("display_verified")
            check(displayed == 2 && matchedBoth == 2 && priced == 2) { "Full two-row priced qualification not met" }
        } finally {
            report("finished")
            scenario.onActivity { flow?.invalidate(); dialog?.dismiss() }
            scenario.close()
        }
    }
}
