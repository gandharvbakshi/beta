package com.example.beta

import com.example.beta.SwiggyMcpClient.CartPlan
import com.example.beta.SwiggyMcpClient.CartPlanChange
import com.example.beta.SwiggyMcpClient.CartPlanItem

/** Render the server's rows in source order. Rendering cannot select or substitute a SKU. */
internal fun changedReviewRows(before:List<SwiggyStepRow>,after:List<SwiggyStepRow>):List<SwiggyStepRow> {
    // Match exact displayed facts, including retained quantity and price. No inference or SKU substitution.
    val remaining=before.toMutableList()
    val added=after.filter { row -> !remaining.remove(row) }
    return remaining.map { it.copy(badge="Before",tone=SwiggyStepTone.NEUTRAL) } +
        added.map { it.copy(badge=if(it.badge=="To add")"After · selected" else "After · not selected") }
}

internal fun StandardCartReceipt.itemReviewRows(): List<SwiggyStepRow> = receiptRows(showShopperSuggestions = shopperCart)

/** One grouped, inert review of the v4 server decision. No actions or confirmation callbacks. */
internal fun StandardCartReceipt.shopperPlanGroupedReview(): SwiggyStepScreen {
    require(shopperPlanReviewOnly)
    val selected = rows.filter { it.status == "selected" }
    val estimate = selected.sumOf { row -> row.offer!!.let { it.price * it.units } }
    return SwiggyStepScreen(
        eyebrow = "Swiggy preview",
        title = "Review your groceries together",
        message = "${selected.size} of ${rows.size} matched. Nothing has been added to your cart.",
        caption = if (selected.isEmpty()) "No cart changes are proposed."
            else "Estimated price for matched items: ${showSwiggyRupees(estimate)}. This is not a checkout total.",
        rows = java.util.Collections.unmodifiableList(receiptRows(showShopperSuggestions = true)),
    )
}

private fun StandardCartReceipt.receiptRows(showShopperSuggestions: Boolean): List<SwiggyStepRow> = rows.map { row ->
    val o = row.offer
    val offerText = if (o == null) standardHeldDetail(row.reason) else
        o.name + " · " + o.pack + " · " + o.units + " × " + showSwiggyRupees(o.price) +
            if (o.units > 1) " = " + showSwiggyRupees(o.units * o.price) else ""
    val change = if (row.status == "selected") plan?.changes?.singleOrNull { it.spinId == o?.spin } else null
    val retained = if (shopperCart && row.status == "selected" && change == null)
        plan?.snapshot?.existingItems?.find { it.spinId == o?.spin } else null
    val suggestion = when (if (showShopperSuggestions) row.reason else "flavour_unconfirmed") {
        "closest_size" -> "Closest size" to "This listing comes in a different pack size from the one you asked for."
        "check_product" -> "Check product" to "Swiggy’s listing doesn’t confirm all the product details you asked for."
        else -> "Possible option" to "The listing doesn’t confirm the flavour."
    }
    SwiggyStepRow(title=row.source, detail=offerText + when {
        change != null -> "\nCart: " + change.fromQuantity + " → " + change.toQuantity
        retained != null -> "\nAlready in cart: ${retained.quantity}. No more will be added."
        row.status == "suggested" -> "\n${suggestion.second} This option won’t be added."
        else -> ""
    }, badge=when {
        change != null -> "To add"
        retained != null -> "Already in cart"
        showShopperSuggestions && row.status == "suggested" -> "${suggestion.first} · Not selected"
        else -> "Not selected"
    },
        tone=if (change == null) SwiggyStepTone.AMBER else SwiggyStepTone.SUCCESS)
}

/** Plan text for one spin. Missing quantities stay unverified; they are not rewritten as zero. */
internal fun swiggyCartLineChange(
    spinId: String,
    changes: List<CartPlanChange>,
    shared: Boolean,
    existingItems: List<CartPlanItem>? = null,
): String {
    val matches = changes.filter { it.spinId == spinId }
    if (matches.size > 1) return SWIGGY_CART_LINE_UNVERIFIED
    val change = matches.singleOrNull()
    if (change != null) {
        val from = change.fromQuantity
        val to = change.toQuantity
        if (from == null || to == null || from < 0 || to <= from) return SWIGGY_CART_LINE_UNVERIFIED
        val label = if (shared) "Combined cart line" else "Cart line"
        return "$label: $from → $to packs"
    }
    if (existingItems == null) return "No quantity change shown in this plan"
    if (spinId.isBlank() || spinId != spinId.trim()) return SWIGGY_CART_LINE_UNVERIFIED
    val row = existingItems.filter { it.spinId == spinId }.singleOrNull() ?: return SWIGGY_CART_LINE_UNVERIFIED
    if (row.quantity <= 0 || row.spinId != row.spinId.trim() ||
        row.skuId?.let { it.isBlank() || it != it.trim() } == true) return SWIGGY_CART_LINE_UNVERIFIED
    return "Already in your cart: ${row.quantity}; no change"
}

/**
 * Paise for units this plan actually adds, once per spin, using the receipt's selected unit price.
 * Null when the receipt and plan do not agree. Never a guessed or checkout total.
 */
internal fun swiggyAddedItemEstimatePaise(review: SwiggyBasketReview, plan: CartPlan): Long? {
    // The legacy plan validator accepts older responses without a snapshot.
    // A displayed cost for this new receipt needs the exact cart/SKU binding.
    if (plan.snapshot == null) return null
    val request = try {
        SwiggyCartReviewRequest.buildServer(review)
    } catch (_: IllegalArgumentException) {
        null
    } ?: return null
    if (!isSafeSwiggyCartPlan(plan, request.requestedItems) || plan.changes.isEmpty()) return null
    val selected = review.rows.mapNotNull { it.selected }
    var total = 0L
    val seen = HashSet<String>()
    for (change in plan.changes) {
        val spinId = change.spinId ?: return null
        if (spinId.isBlank() || spinId != spinId.trim() || !seen.add(spinId)) return null
        val offers = selected.filter { it.spinId == spinId }
        if (offers.isEmpty()) return null
        val sku = offers.map { it.skuId }.distinct().singleOrNull() ?: return null
        val price = offers.map { it.unitPricePaise }.distinct().singleOrNull() ?: return null
        if (price <= 0L) return null
        val requested = request.requestedItems.filter { it.spinId == spinId }
        if (requested.isEmpty() || requested.any { it.skuId != sku }) return null
        for (offer in offers) {
            val line = try {
                Math.multiplyExact(price, offer.cartUnits.toLong())
            } catch (_: ArithmeticException) {
                return null
            }
            if (offer.linePricePaise != line) return null
        }
        val from = change.fromQuantity
        val to = change.toQuantity
        if (from == null || to == null || from < 0 || to <= from) return null
        val added = try {
            Math.multiplyExact(to.toLong() - from.toLong(), price)
        } catch (_: ArithmeticException) {
            return null
        }
        if (added <= 0L) return null
        total = try {
            Math.addExact(total, added)
        } catch (_: ArithmeticException) {
            return null
        }
    }
    return total.takeIf { it > 0L }
}

internal fun swiggyShownQuantityChange(line: String): String? =
    Regex("""(?:Combined cart line|Cart line): (\d+ → \d+ packs)""").matchEntire(line)?.groupValues?.get(1)

internal fun swiggyServerBasketRows(
    review: SwiggyBasketReview,
    request: SwiggyCartReviewRequest?,
    plan: SwiggyMcpClient.CartPlan?,
    edit: () -> Unit,
): List<SwiggyStepRow> = swiggyServerBasketRows(review, request, plan, edit, emptySet(), null)

internal fun swiggyServerBasketRows(
    review: SwiggyBasketReview, request: SwiggyCartReviewRequest?, plan: SwiggyMcpClient.CartPlan?,
    edit: () -> Unit, acknowledged: Set<SwiggyBasketReview.PacketReading>,
    chooseReading: ((SwiggyBasketReview.PacketReading) -> Unit)?,
): List<SwiggyStepRow> {
    val proposals = request?.quantityProposals.orEmpty()
    val proposed = proposals.associateBy { it.rowIndex }
    val selectedCounts = review.rows.mapNotNull { it.selected?.spinId }.groupingBy { it }.eachCount()
    val changes = plan?.changes.orEmpty()
    val existingItems = plan?.snapshot?.existingItems
    val verified = plan != null && plan.cartMutationEnabled && request != null &&
        isSafeSwiggyCartPlan(plan, request.requestedItems)
    return review.rows.mapIndexed { index, row ->
        val offer = row.selected
        val reading = row.packetReading
        if (offer == null && chooseReading != null && reading != null && request == null && plan == null &&
            review.contractVersion == SwiggyBasketReview.SCOPED_CONTRACT) {
            val listing = listOf(reading.name, reading.variant).filter { it.isNotBlank() }.joinToString(" · ")
            val quantityAndPrice = swiggyUnitAndLinePrice(reading.unitPricePaise, reading.linePricePaise, reading.listingUnits)
            val chosen = reading in acknowledged
            return@mapIndexed SwiggyStepRow(
                title = "You asked for: ${row.source.text}",
                detail = "Shop sells: $listing — $quantityAndPrice.\nThe shop doesn’t say how it’s packed. " +
                    if (chosen) "Your choice is noted for this preview only. It is not in your cart or subtotal."
                    else "Is this the item you meant? Nothing will be added.",
                badge = if (chosen) "Chosen for preview" else "Please check",
                tone = if (chosen) SwiggyStepTone.NEUTRAL else SwiggyStepTone.AMBER,
                action = SwiggyStepAction("Edit your list", edit),
                inlinePackChoices = listOf(SwiggyInlinePackChoice("Yes, I want ${reading.listingUnits} × $listing", chosen) {
                    chooseReading(reading)
                }),
            )
        }
        if (offer == null) {
            SwiggyStepRow(
                title = row.source.text,
                detail = buildString {
                    append(if (review.contractVersion == SwiggyBasketReview.SCOPED_CONTRACT) {
                        "Beta could not safely match this part of your list. It will NOT be added. Edit your list to include it."
                    } else {
                        "Beta could not safely match this part of your list. It will NOT be added. Edit your list to include it, or confirm below to leave it out."
                    })
                    appendAttachedRequirementWording(review, row)
                },
                badge = "Not added",
                tone = SwiggyStepTone.AMBER,
                action = SwiggyStepAction("Edit your list", edit),
            )
        } else {
            val proposal = proposed[index]
            val shared = (selectedCounts[offer.spinId] ?: 0) > 1
            val cartChange = swiggyCartLineChange(offer.spinId, changes, shared, existingItems)
            val shownChange = swiggyShownQuantityChange(cartChange)
            val alreadyThere = cartChange.startsWith("Already in your cart: ") && cartChange.endsWith("; no change")
            val asked = if (offer.cartUnits == 1) "1 pack" else "${offer.cartUnits} packs"
            val together = request?.requestedItems?.singleOrNull { it.spinId == offer.spinId }
            SwiggyStepRow(
                title = offer.name,
                detail = buildString {
                    if (offer.variant.isNotBlank()) append(offer.variant).append('\n')
                    append(if (proposal != null) "Suggested amount: " else "Selected amount: ")
                        .append(asked).append('\n')
                    if (review.contractVersion == SwiggyBasketReview.SCOPED_CONTRACT) {
                        append(swiggyUnitAndLinePrice(offer.unitPricePaise, offer.linePricePaise, offer.cartUnits)).append('\n')
                    }
                    if (shared && together != null && together.quantity != offer.cartUnits) {
                        val combined = if (together.quantity == 1) "1 pack" else "${together.quantity} packs"
                        append("Requested together: ").append(combined).append('\n')
                    }
                    append(cartChange)
                    if (offer.previouslyBought && proposal == null) append("\nPreviously bought")
                    if (proposal != null) append("\nSuggested pack amount. Check it before adding.")
                    append("\nYou said: ").append(row.source.text)
                    appendAttachedRequirementWording(review, row)
                },
                badge = when {
                    proposal != null && offer.previouslyBought -> "Previously bought · Suggested pack amount"
                    proposal != null -> "Suggested pack amount"
                    shownChange != null -> shownChange
                    alreadyThere -> "No change"
                    cartChange == "No quantity change shown in this plan" -> "No change shown"
                    else -> "Not verified"
                },
                tone = when {
                    proposal != null -> SwiggyStepTone.AMBER
                    shownChange != null && verified -> SwiggyStepTone.SUCCESS
                    alreadyThere -> SwiggyStepTone.NEUTRAL
                    else -> SwiggyStepTone.AMBER
                },
            )
        }
    }
}

/** A priced selection is not a change in the existing cart, a fee quote or a payable total. */
internal fun swiggyScopedPreviewSubtotal(review: SwiggyBasketReview): String? =
    if (review.contractVersion == SwiggyBasketReview.SCOPED_CONTRACT)
        swiggyPricedItemsSummary(review.totalEstimatePaise, review.rows.count { it.selected != null }, review.rows.size)
    else null

/**
 * A null v3 request is the existing preview guard. It is not a repeated-product quantity failure.
 * An empty v2 selection keeps the caller's current no-detail path.
 */
internal fun swiggyServerRequestBlockedDetail(
    review: SwiggyBasketReview,
    request: SwiggyCartReviewRequest?,
): String? = when {
    request != null -> null
    review.contractVersion == SwiggyBasketReview.SCOPED_CONTRACT ->
        "Review everything together. Nothing has been added yet."
    else -> "Please reduce or clarify the combined quantity for repeated products. Nothing was changed."
}

/** One note per decoded disclosure id and its declared row ids. Same wording stays separate. */
internal fun swiggyScopedDisclosureRows(
    review: SwiggyBasketReview,
    edit: () -> Unit,
): List<SwiggyStepRow> = review.disclosures.mapNotNull { disclosure ->
    val sentence = swiggyScopedDisclosureSentence(review, disclosure) ?: return@mapNotNull null
    SwiggyStepRow(
        title = sentence,
        badge = "Please check",
        tone = SwiggyStepTone.AMBER,
        action = SwiggyStepAction("Edit your list", edit),
    )
}

internal fun swiggyScopedDisclosureKey(
    review: SwiggyBasketReview,
    disclosure: SwiggyBasketReview.Disclosure,
): String? {
    if (swiggyScopedDisclosureSentence(review, disclosure) == null) return null
    return disclosure.id + "\u0000" + disclosure.rowIds.joinToString("\u0000")
}

/**
 * The review gate only retains source strings. Remove one when every disclosure using it is
 * already presented by id and row ids, so a different disclosure with the same words remains.
 */
internal fun swiggyNoteTextsOutsideScopedDisclosures(
    review: SwiggyBasketReview,
    texts: List<String>,
): List<String> {
    val presented = review.disclosures.mapNotNull { disclosure ->
        if (swiggyScopedDisclosureKey(review, disclosure) == null) null else disclosure.source.text
    }
    if (presented.isEmpty()) return texts
    val presentedCounts = presented.groupingBy { it }.eachCount()
    val disclosureCounts = review.disclosures.groupingBy { it.source.text }.eachCount()
    return texts.filter { text ->
        val count = presentedCounts[text] ?: return@filter true
        count != disclosureCounts[text]
    }
}

private fun swiggyScopedDisclosureSentence(
    review: SwiggyBasketReview,
    disclosure: SwiggyBasketReview.Disclosure,
): String? {
    if (review.contractVersion != SwiggyBasketReview.SCOPED_CONTRACT) return null
    val unsupported = disclosure.disposition == "condition" || disclosure.scope?.applied == false
    val shared = disclosure.scope?.applied == true && disclosure.rowIds.size > 1
    if (!unsupported && !shared) return null
    val items = disclosure.rowIds.mapNotNull { id ->
        review.rows.firstOrNull { it.id == id }?.source?.text
    }
    val quote = disclosure.source.text
    val prefix = if (unsupported) "Beta can't follow this yet" else "This part covers more than one item"
    return if (items.isEmpty()) "$prefix: '$quote'" else "$prefix: '$quote' — ${items.joinToString(", ")}"
}

/** Receipt order and exact source text. Predicate kind is not a display rewrite. */
private fun StringBuilder.appendAttachedRequirementWording(
    review: SwiggyBasketReview,
    row: SwiggyBasketReview.Row,
) {
    if (review.contractVersion != SwiggyBasketReview.SCOPED_CONTRACT) return
    for (attached in row.requirements) {
        append("\nYou said: ").append(attached.requirement.source.text)
    }
}

private const val SWIGGY_CART_LINE_UNVERIFIED = "No quantity change shown; not verified"
