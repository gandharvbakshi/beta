package com.example.beta

import com.example.beta.SwiggyMcpClient.SwiggyMcpResult
import java.util.UUID

/** Only presentation and request lifetime live here. No catalogue, history or cart dependencies. */
internal class StandardServerReviewFlow(
    val words: String,
    private val clock: () -> Long,
    private val current: () -> Boolean,
    private val addressCurrent: (String) -> Boolean,
    private val fetch: (String, String, String, SwiggyCallback<StandardServerReview>) -> Unit,
    private val show: (SwiggyStepScreen) -> Unit,
    private val edit: () -> Unit,
    private val close: () -> Unit,
    private val reconnect: () -> Unit,
) {
    private var activeId: String? = null
    private var retryId: String? = null
    private var addressConfirmed = false

    fun choose(address: String, addressSummary: String = "") {
        if (addressConfirmed || !current() || !addressCurrent(address)) return
        addressConfirmed = true
        request(address, addressSummary)
    }

    private fun request(address: String, addressSummary: String) {
        if (!current()) return
        if (!addressCurrent(address)) { close(); return }
        val requestId = UUID.randomUUID().toString()
        retryId = null
        activeId = requestId
        val sentAt = clock()
        show(SwiggyStepScreen("Your list", "Finding your groceries", "Checking what Swiggy can offer.", "",
            cancel = close))
        fetch(words, address, requestId) { result ->
            if (!current() || activeId != requestId) return@fetch
            activeId = null // Duplicate or previous callbacks cannot replace the screen.
            if (!addressCurrent(address) || !SwiggyServerBasketBinding.withinTtl(sentAt, 90, clock())) {
                close()
                return@fetch
            }
            when (result) {
                is SwiggyMcpResult.Success -> show(standardServerReviewScreen(result.value, edit, close)
                    .copy(caption = addressSummary))
                is SwiggyMcpResult.Failure -> if (result.reconnectRequired) reconnect() else {
                    retryId = requestId
                    show(SwiggyStepScreen("Your list", "Could not check your groceries",
                        "Your list is saved. Nothing was added.", "",
                        primary = SwiggyStepAction("Try again") { if (retryId == requestId) request(address, addressSummary) },
                        secondary = SwiggyStepAction("Edit your list", edit), cancel = close))
                }
            }
        }
    }
}

internal fun preserveStandardComposerWords(context: android.content.Context): Boolean {
    if (BuildConfig.BETA_OPEN_TEST_SHOPPER)
        return (GroceryIntentPreferences.getSelection(context) as? GroceryIntentSelection.Enabled)?.shopperPick == true
    return BuildConfig.BETA_SHOPPER_PREVIEW_ENABLED || BuildConfig.BETA_STANDARD_SERVER_REVIEW ||
        BuildConfig.BETA_STANDARD_CART_PLAN_ENABLED &&
        StandardCartReceipt.enabledFor(BuildConfig.BETA_STANDARD_CART_PLAN_ENABLED, GroceryIntentPreferences.getSelection(context))
}

internal fun submittedSwiggyWords(raw: String, preserve: Boolean): String = if (preserve) raw else raw.trim()

/** Only the earlier private flight may attempt local selection before an opted-in v3 request. */
internal fun useLegacyShelfBeforeConsentedReview(privateShelf: Boolean, ownerIsServer: Boolean, contract: String) =
    privateShelf && !ownerIsServer && contract == SwiggyBasketReview.SCOPED_CONTRACT

internal fun SwiggyStepScreen.standardReviewAnnouncement(): String =
    (listOf(message, caption).filter(String::isNotBlank) + rows.map { row ->
        listOfNotNull(row.title, row.detail, row.badge).joinToString(". ")
    }).joinToString(". ")

internal fun standardHeldDetail(reason: String): String = when (reason) {
    "wrong_form" -> "The product or pack was different from what you asked for."
    "insufficient_evidence" -> "The listing did not confirm the details you asked for."
    "unsupported_request" -> "Beta could not safely understand this part of your list."
    else -> "Beta could not verify a suitable match."
}

internal fun shopperPreviewScreen(receipt: ShopperPreviewReceipt, address: String, close: () -> Unit): SwiggyStepScreen {
    val display = serverReviewScreen(StandardServerReview.fromPreview(receipt), close, close, shopperPreview = true)
    return display.copy(caption = address, primary = display.secondary, secondary = null)
}

internal fun standardServerReviewScreen(review: StandardServerReview, edit: () -> Unit, close: () -> Unit): SwiggyStepScreen =
    serverReviewScreen(review, edit, close, shopperPreview = false)

private fun serverReviewScreen(review: StandardServerReview, edit: () -> Unit, close: () -> Unit,
                               shopperPreview: Boolean): SwiggyStepScreen {
    val rows = review.rows.map { row ->
        val offer = row.offer
        if (offer != null) {
            val description = "${offer.name} · ${offer.pack} · ${offer.cartUnits} × ${showSwiggyRupees(offer.unitPricePaise)}"
            if (row.status == "suggested") {
                val (label, explanation) = when (if (shopperPreview) row.reason else "flavour_unconfirmed") {
                    "check_product" -> "Check product" to "Swiggy’s listing doesn’t confirm all the product details you asked for."
                    "closest_size" -> "Closest size" to "This listing comes in a different pack size from the one you asked for."
                    else -> "Possible option" to "Swiggy doesn’t say whether this milk is flavoured."
                }
                SwiggyStepRow(title = row.source, detail = "$description\n$explanation",
                    badge = "$label · Not selected", tone = SwiggyStepTone.AMBER)
            }
            else SwiggyStepRow(title = row.source, detail = description, badge = "Suggested", tone = SwiggyStepTone.SUCCESS)
        } else SwiggyStepRow(title = row.source, detail = standardHeldDetail(row.reason),
            badge = "Not selected", tone = SwiggyStepTone.AMBER)
    }
    val selected = review.rows.count { it.status == "selected" }
    return SwiggyStepScreen("Swiggy preview", "Your grocery list",
        "$selected of ${rows.size} matched. Nothing has been added to your cart.", "",
        rows = rows, primary = SwiggyStepAction("Edit your list", edit),
        secondary = SwiggyStepAction("Done", close), cancel = close)
}
