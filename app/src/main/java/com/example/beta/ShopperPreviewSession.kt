package com.example.beta

import java.util.UUID

internal fun shopperConsentForBuild(shopperPick: Boolean): String =
    if (shopperPick) ShopperPreviewSession.PICK_CONSENT else ShopperPreviewSession.CONSENT

internal class ShopperPreviewSession {
    class Request internal constructor(
        val words: String, val address: String, val requestId: String,
        val provider: String, val consentRevision: Long, val sentMs: Long,
        val consentVersion: String = CONSENT,
        val replacing: String? = null, val priorUnits: Int? = null,
    )

    private var pending: Request? = null

    fun begin(words: String, address: String, provider: String, consentVersion: String, consentRevision: Long, nowMs: Long,
              original: StandardCartReceipt.Row? = null): Request? {
        pending = null
        if ((consentVersion != CONSENT && consentVersion != PICK_CONSENT) ||
            consentRevision <= 0L || nowMs < 0L || !permitted(provider)) return null
        if (!StandardCartReceipt.reviewableWords(words)) return null
        val id = UUID.randomUUID().toString()
        if (!StandardServerReview.validRequest(words, address, id)) return null
        val request = Request(words, address, id, provider, consentRevision, nowMs, consentVersion,
            original?.source, original?.offer?.units)
        pending = request
        return request
    }

    fun invalidate() { pending = null }

    fun take(request: Request, words: String, address: String, provider: String?, consentVersion: String?, consentRevision: Long, nowMs: Long): Boolean {
        if (pending !== request) return false
        pending = null
        val fresh = request.sentMs >= 0L && nowMs >= request.sentMs && nowMs - request.sentMs < 90_000L
        return fresh && consentVersion == request.consentVersion && consentRevision == request.consentRevision &&
            provider == request.provider && words == request.words && address == request.address
    }

    companion object {
        const val CONSENT = "shopper-text-v2"
        const val PICK_CONSENT = "shopper-pick-v3"
        const val PATH = "/swiggy/basket/shopper-preview"
        fun permitted(provider: String) = provider == "openai" || provider == "gemini" || provider == "deepseek"
    }
}

/** A display-only list. No cart command, editing proof, or confirmation capability. */
internal class ShopperPreviewReceipt private constructor(
    val rows: List<StandardCartReceipt.Row>, private val source: ShopperPreviewSession.Request,
) {
    /** A shopping opt-in can request a NEW native plan, not reuse a preview as a cart token. */
    fun cartDraft(request: ShopperPreviewSession.Request, grant: GroceryIntentSelection.Enabled): ShopperCartDraft {
        require(source === request && grant.shopperCart && grant.revision == request.consentRevision &&
            grant.revision > 0 && request.provider == grant.provider.requestValue &&
            request.consentVersion == ShopperPreviewSession.PICK_CONSENT)
        return ShopperCartDraft(request, rows)
    }

    class ShopperCartDraft internal constructor(
        val request: ShopperPreviewSession.Request, val lines: List<StandardCartReceipt.Row>,
        private val revised: Set<StandardCartReceipt.Row> = emptySet(),
    ) {
        // A second relative change may refer to a line now called "the plain one".
        // Carry only that line's current listing, never the other rows or cart.
        fun editContext(index: Int): StandardCartReceipt.Row {
            val row = lines[index]
            val offer = row.offer ?: return row
            return if (row in revised && StandardCartReceipt.reviewableWords(offer.name))
                StandardCartReceipt.Row(offer.name, row.status, row.reason, offer) else row
        }
        init {
            require(lines.size in 1..25)
            val offers = lines.filter { it.status == "selected" }.map { requireNotNull(it.offer) }
            require(offers.map { it.spin }.distinct().size == offers.size &&
                    offers.map { it.sku }.distinct().size == offers.size)
            require(offers.sumOf { it.units } <= 100 && offers.sumOf { it.price * it.units } <= 100_000_000L)
        }

        // This is a display snapshot, never an authorization. A revision changes
        // one indexed line only; the server still signs a new whole-cart plan.
        fun revise(index: Int, replacement: ShopperCartDraft?): ShopperCartDraft {
            require(index in lines.indices)
            val updated = lines.toMutableList()
            if (replacement == null) updated.removeAt(index) else {
                val r = replacement.request
                require(r.address == request.address && r.provider == request.provider &&
                        r.consentVersion == request.consentVersion && r.consentRevision == request.consentRevision)
                val changed = replacement.lines.single()
                require(changed.status == "selected" && changed.offer != null)
                updated[index] = changed
            }
            val current = revised - lines[index]
            return ShopperCartDraft(request, updated.toList(), if (replacement == null) current else current + updated[index])
        }

        fun forNewPlan(now: Long): ShopperCartDraft = ShopperCartDraft(
            ShopperPreviewSession.Request(request.words, request.address, UUID.randomUUID().toString(),
                request.provider, request.consentRevision, now, request.consentVersion), lines, revised)

        // The public cart endpoint takes desired totals, not increments. Keep items already present.
        val targets = lines.filter { it.status == "selected" }.map { row ->
            val offer = requireNotNull(row.offer)
            val name = offer.name.codePoints().limit(200).toArray()
            SwiggyMcpClient.RequestedItem(requireNotNull(offer.spin), offer.units, String(name, 0, name.size),
                requireNotNull(offer.sku))
        }
    }

    companion object {
        fun decode(raw: String, request: ShopperPreviewSession.Request): ShopperPreviewReceipt {
            require(raw.length <= StandardServerReview.MAX_BYTES)
            requireBoundedBasketJson(raw)
            val root = (JsonParser(raw).parseStrict() as JsonValue.Obj).members
            require(root.keys == setOf("version", "provider", "consentVersion", "requestId", "addressId", "rows"))
            fun field(name: String) = (root.getValue(name) as JsonValue.Str).value
            require(field("version") == "shopper-preview-v1" && field("provider") == request.provider &&
                field("consentVersion") == request.consentVersion &&
                field("requestId") == request.requestId && field("addressId") == request.address)
            return ShopperPreviewReceipt(StandardCartReceipt.checkedShopperPreviewRows(root.getValue("rows"), request.words,
                allowPickSuggestions = request.consentVersion == ShopperPreviewSession.PICK_CONSENT), request)
        }
    }
}
