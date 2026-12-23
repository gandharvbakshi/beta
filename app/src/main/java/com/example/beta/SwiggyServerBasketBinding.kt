package com.example.beta

/** One fresh private shelf. A catalogue-only shelf has no model request or provider permission. */
internal class SwiggyPrivateShelfWindow(
    val next: AddressNext.Server?, val address: String, val addressTime: Long, val startedAt: Long,
) {
    private var sent = false
    private var supplementExpiry: Pair<Long, Int>? = null
    fun remainingMillis(now: Long): Long {
        val shelf = SwiggyServerBasketBinding.remainingMillis(startedAt, 90, now)
        return supplementExpiry?.let { (sentAt, ttl) -> minOf(shelf,
            SwiggyServerBasketBinding.remainingMillis(sentAt, ttl, now)) } ?: shelf
    }
    fun fresh(now: Long) = remainingMillis(now) > 0

    /** Every subsequent tap/voice callback must still own both original read windows. */
    fun bindSupplement(sentAt: Long, ttl: Int, now: Long): Boolean {
        if (!sent || supplementExpiry != null || sentAt < startedAt || !fresh(now) ||
            !SwiggyServerBasketBinding.withinTtl(sentAt, ttl, now)) return false
        supplementExpiry = sentAt to ttl
        return true
    }
    fun takeLookup(now: Long): Boolean {
        if (next == null || sent || !fresh(now)) return false
        sent = true
        return true
    }
    companion object {
        fun enabled(debug: Boolean, checkout: Boolean, endpoint: String?, contract: String) =
            debug && !checkout && contract == SwiggyBasketReview.SCOPED_CONTRACT &&
                endpoint == "https://basket-review-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
    }
}

/** Process-local authority for one server basket read. Not stored, restored, or logged. */
internal class SwiggyServerBasketFlight @JvmOverloads constructor(
    val id: Long,
    val operationId: Long,
    val instruction: String,
    val addressId: String,
    val selection: GroceryIntentSelection.Enabled,
    val sentAtElapsedRealtime: Long,
    val contractVersion: String = SwiggyBasketReview.CONTRACT,
    val packetReadings: Boolean = false,
    val namedMetrics: Boolean = false,
    val editionMetrics: Boolean = false,
) {
    init {
        require(id > 0L && operationId > 0L)
        require(instruction.isNotBlank() && addressId.isNotBlank())
        require(selection.contract == GroceryIntentContract.INTERPRETED)
        require(selection.provider.requestValue in SWIGGY_SERVER_BASKET_PROVIDERS)
        require(contractVersion == SwiggyBasketReview.CONTRACT || contractVersion == SwiggyBasketReview.SCOPED_CONTRACT)
        require(!(packetReadings && namedMetrics) && (!(packetReadings || namedMetrics) ||
            contractVersion == SwiggyBasketReview.SCOPED_CONTRACT))
        require(!editionMetrics || namedMetrics)
    }

    fun requestPayload(): Map<String, String> =
        java.util.Collections.unmodifiableMap(
            linkedMapOf(
                "contract_version" to contractVersion,
                "instruction" to instruction,
                "addressId" to addressId,
                "provider" to selection.provider.requestValue
            ).apply {
                if (packetReadings) put("previewChoices", "packet-reading-v1")
                if (namedMetrics) put("previewChoices", if (editionMetrics) "named-metric-v2" else "named-metric-v1")
            }
        )

    fun decodeResponse(body: String): SwiggyBasketReview? =
        when {
            packetReadings -> SwiggyBasketReview.parsePacketReadingFlight(body, instruction, addressId, selection.provider.requestValue)
            editionMetrics -> SwiggyBasketReview.parseEditionMetricFlight(body, instruction, addressId, selection.provider.requestValue)
            namedMetrics -> SwiggyBasketReview.parseNamedMetricFlight(body, instruction, addressId, selection.provider.requestValue)
            else -> SwiggyBasketReview.parse(body, instruction, addressId, selection.provider.requestValue, expectedContract = contractVersion)
        }

    override fun toString(): String = "SwiggyServerBasketFlight(<redacted>)"
}

/** One retained receipt. Identity is the review instance plus the flight that fetched it. */
internal class SwiggyServerBasketReceipt(
    val flight: SwiggyServerBasketFlight,
    val review: SwiggyBasketReview,
) {
    override fun toString(): String = "SwiggyServerBasketReceipt(<redacted>)"
}

/**
 * Pure TTL and response checks. The usable window starts at send time on the
 * caller's monotonic clock, never at a wall-clock timestamp from the body.
 * Receipts that cannot spare the margin are refused whole.
 */
internal object SwiggyServerBasketBinding {
    const val MAX_TTL_SECONDS = 600
    const val EXPIRY_MARGIN_MILLIS = 15_000L

    fun callStillTimely(sentAtElapsedRealtime: Long, nowElapsedRealtime: Long): Boolean {
        val elapsed = elapsedMillis(sentAtElapsedRealtime, nowElapsedRealtime) ?: return false
        return elapsed < MAX_TTL_SECONDS * 1000L - EXPIRY_MARGIN_MILLIS
    }

    fun withinTtl(sentAtElapsedRealtime: Long, expiresInSeconds: Int, nowElapsedRealtime: Long) =
        remainingMillis(sentAtElapsedRealtime, expiresInSeconds, nowElapsedRealtime) > 0

    fun remainingMillis(sentAtElapsedRealtime: Long, expiresInSeconds: Int, nowElapsedRealtime: Long): Long {
        if (expiresInSeconds !in 1..MAX_TTL_SECONDS) return 0
        val elapsed = elapsedMillis(sentAtElapsedRealtime, nowElapsedRealtime) ?: return 0
        val limit = expiresInSeconds.toLong() * 1000L - EXPIRY_MARGIN_MILLIS
        return if (elapsed >= limit) 0 else limit - elapsed
    }

    fun responseMatches(flight: SwiggyServerBasketFlight, review: SwiggyBasketReview): Boolean =
        review.contractVersion == flight.contractVersion &&
            (flight.packetReadings || review.rows.none { it.packetReading != null }) &&
            (flight.namedMetrics || review.rows.none { it.namedMetricSku != null }) &&
            (flight.editionMetrics || review.rows.none { it.sellerFact != null || it.heldChoiceFact != null }) &&
            review.instruction == flight.instruction &&
            review.addressId == flight.addressId &&
            review.provider == flight.selection.provider.requestValue &&
            review.provider in SWIGGY_SERVER_BASKET_PROVIDERS &&
            review.expiresInSeconds in 1..MAX_TTL_SECONDS

    private fun elapsedMillis(sentAtElapsedRealtime: Long, nowElapsedRealtime: Long): Long? = try {
        val elapsed = Math.subtractExact(nowElapsedRealtime, sentAtElapsedRealtime)
        if (elapsed < 0) null else elapsed
    } catch (_: ArithmeticException) {
        null
    }
}

internal val SWIGGY_SERVER_BASKET_PROVIDERS = setOf("openai", "gemini", "deepseek")
