package com.example.beta

import java.util.UUID

internal fun shopperConsentForBuild(shopperPick: Boolean): String =
    if (shopperPick) ShopperPreviewSession.PICK_CONSENT else ShopperPreviewSession.CONSENT

internal class ShopperPreviewSession {
    class Request internal constructor(
        val words: String, val address: String, val requestId: String,
        val provider: String, val consentRevision: Long, val sentMs: Long,
        val consentVersion: String = CONSENT,
    )

    private var pending: Request? = null

    fun begin(words: String, address: String, provider: String, consentVersion: String, consentRevision: Long, nowMs: Long): Request? {
        pending = null
        if ((consentVersion != CONSENT && consentVersion != PICK_CONSENT) ||
            consentRevision <= 0L || nowMs < 0L || !permitted(provider)) return null
        if (!StandardCartReceipt.reviewableWords(words)) return null
        val id = UUID.randomUUID().toString()
        if (!StandardServerReview.validRequest(words, address, id)) return null
        val request = Request(words, address, id, provider, consentRevision, nowMs, consentVersion)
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
internal class ShopperPreviewReceipt private constructor(val rows: List<StandardCartReceipt.Row>) {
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
                allowPickSuggestions = request.consentVersion == ShopperPreviewSession.PICK_CONSENT))
        }
    }
}
