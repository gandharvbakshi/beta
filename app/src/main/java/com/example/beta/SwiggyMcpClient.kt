package com.example.beta

import android.content.Context
import android.util.Log
import com.example.beta.automation.IntentCartQuantityMode
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.io.IOException
import java.util.concurrent.TimeUnit

// Only the consented preview goes to the no-write revision. OAuth, Standard, and
// cart requests keep their normal host; never fall back or retry a preview.
internal fun shopperReviewBaseUrl(defaultUrl: String, path: String, openTesting: Boolean): String =
    if (openTesting && path == ShopperPreviewSession.PATH &&
        defaultUrl == "https://beta-backend-staging-kvuem5t7mq-el.a.run.app")
        "https://basket-review-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
    else defaultUrl

internal sealed class JsonValue {
    data object Null : JsonValue()
    data class Bool(val value: Boolean) : JsonValue()
    data class Num(val raw: String) : JsonValue()
    data class Str(val value: String) : JsonValue()
    data class Obj(val members: Map<String, JsonValue>, val duplicateKeys: Set<String> = emptySet()) : JsonValue()
    data class Arr(val items: List<JsonValue>) : JsonValue()
}

internal class JsonParser(private val text: String) {
    private var index = 0
    private var strict = false

    fun parse(): JsonValue? {
        skipWhitespace()
        if (index >= text.length) return null
        val value = parseValue()
        skipWhitespace()
        return value
    }

    fun parseStrict(): JsonValue {
        strict = true
        val value = parse() ?: error("Empty JSON")
        skipWhitespace()
        require(index == text.length) { "Trailing JSON content" }
        return value
    }

    private fun parseValue(): JsonValue {
        skipWhitespace()
        return when (peek()) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> JsonValue.Str(parseString())
            't' -> {
                consumeLiteral("true")
                JsonValue.Bool(true)
            }
            'f' -> {
                consumeLiteral("false")
                JsonValue.Bool(false)
            }
            'n' -> {
                consumeLiteral("null")
                JsonValue.Null
            }
            else -> JsonValue.Num(parseNumber())
        }
    }

    private fun parseObject(): JsonValue.Obj {
        expect('{')
        skipWhitespace()
        val members = linkedMapOf<String, JsonValue>()
        val duplicateKeys = mutableSetOf<String>()
        if (peek() == '}') {
            index++
            return JsonValue.Obj(members, duplicateKeys)
        }
        while (index < text.length) {
            skipWhitespace()
            val key = parseString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            if (key in members) {
                require(!strict) { "Duplicate JSON field" }
                duplicateKeys += key
            }
            members[key] = parseValue()
            skipWhitespace()
            when (peek()) {
                ',' -> {
                    index++
                    continue
                }
                '}' -> {
                    index++
                    return JsonValue.Obj(members, duplicateKeys)
                }
                else -> error("Invalid JSON object")
            }
        }
        error("Unterminated JSON object")
    }

    private fun parseArray(): JsonValue.Arr {
        expect('[')
        skipWhitespace()
        val items = mutableListOf<JsonValue>()
        if (peek() == ']') {
            index++
            return JsonValue.Arr(items)
        }
        while (index < text.length) {
            items += parseValue()
            skipWhitespace()
            when (peek()) {
                ',' -> {
                    index++
                    continue
                }
                ']' -> {
                    index++
                    return JsonValue.Arr(items)
                }
                else -> error("Invalid JSON array")
            }
        }
        error("Unterminated JSON array")
    }

    private fun parseString(): String {
        expect('"')
        val out = StringBuilder()
        while (index < text.length) {
            val ch = text[index++]
            when (ch) {
                '"' -> return out.toString()
                '\\' -> {
                    val escaped = text.getOrNull(index++) ?: error("Invalid escape")
                    out.append(
                        when (escaped) {
                            '"', '\\', '/' -> escaped
                            'b' -> '\b'
                            'f' -> '\u000C'
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            'u' -> {
                                val hex = text.substring(index, index + 4)
                                index += 4
                                hex.toInt(16).toChar()
                            }
                            else -> {
                                require(!strict) { "Invalid JSON escape" }
                                escaped
                            }
                        }
                    )
                }
                else -> {
                    require(!strict || ch.code >= 0x20) { "Unescaped JSON control" }
                    out.append(ch)
                }
            }
        }
        error("Unterminated JSON string")
    }

    private fun parseNumber(): String {
        val start = index
        while (index < text.length) {
            val ch = text[index]
            if (ch.isDigit() || ch == '-' || ch == '+' || ch == '.' || ch == 'e' || ch == 'E') {
                index++
            } else {
                break
            }
        }
        if (start == index) error("Expected JSON value")
        return text.substring(start, index).also {
            require(!strict || Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?").matches(it)) {
                "Invalid JSON number"
            }
        }
    }

    private fun consumeLiteral(expected: String) {
        if (!text.regionMatches(index, expected, 0, expected.length, ignoreCase = false)) {
            error("Invalid JSON literal")
        }
        index += expected.length
    }

    private fun skipWhitespace() {
        while (index < text.length && if (strict) text[index] in " \t\r\n" else text[index].isWhitespace()) {
            index++
        }
    }

    private fun peek(): Char {
        return text.getOrNull(index) ?: error("Unexpected end of JSON")
    }

    private fun expect(ch: Char) {
        if (peek() != ch) error("Expected '$ch'")
        index++
    }
}

typealias SwiggyCallback<T> = (SwiggyMcpClient.SwiggyMcpResult<T>) -> Unit

internal fun shopperFailureHint(error: SwiggyMcpClient.SwiggyMcpResult.Failure): String = when {
    error.reconnectRequired -> "Please reconnect Swiggy, then try your list again."
    error.httpCode == 422 -> "I couldn’t read the list. Please check the wording and try again."
    error.httpCode == 429 -> "Shopping is temporarily busy. Your list is saved. Please wait a few minutes, then try again."
    error.httpCode == 404 || error.httpCode == 409 ->
        "AI shopping isn’t available right now. To continue, choose Shop without AI in Settings → Help finding items."
    else -> "I couldn’t get suggestions. Check your connection and try again."
}

object SwiggyMcpClient {
    sealed class SwiggyMcpResult<out T> {
        data class Success<T>(val value: T) : SwiggyMcpResult<T>()
        data class Failure(
            val userMessage: String,
            val httpCode: Int? = null,
            val reconnectRequired: Boolean = false,
            val retryable: Boolean = false,
            val orderNotSubmitted: Boolean = false,
            val intentNeedsReview: Boolean = false,
            val intentUnavailable: Boolean = false,
            // A plan-only outcome, not evidence of a purchase or verified cart success.
            val cartPlanUnchanged: Boolean = false,
            // Edit-only offsets. No rejected draft, inferred product or raw source travels here.
            val intentEditRanges: List<IntRange> = emptyList(),
            // Local interpreted-parser evidence only; an HTTP edit hint cannot populate this field.
            val intentReadBackRanges: List<IntRange> = emptyList(),
        ) : SwiggyMcpResult<Nothing>()
    }

    private const val HEADER_BACKEND_KEY = "x-beta-backend-key"
    private const val HEADER_INSTALLATION_TOKEN = "x-beta-installation-token"
    private val jsonMediaType = "application/json; charset=utf-8".toMediaTypeOrNull()
    private val safeRequestClient = provideClient(retryOnConnectionFailure = true)
    private val cartMutationClient = provideClient(retryOnConnectionFailure = false)

    enum class ConnectionState {
        DISCONNECTED,
        READY,
        RECONNECT_REQUIRED
    }

    data class Capabilities(
        val supported: List<String>,
        val reconnectRequired: Boolean = false,
        val message: String? = null
    )

    data class Status(
        val state: ConnectionState,
        val authorizationUrl: String? = null,
        val message: String? = null
    )

    data class ConnectResponse(
        val authorizationUrl: String? = null,
        val message: String? = null,
        val reconnectRequired: Boolean = false
    )

    data class SwiggyAddress(
        val id: String,
        val label: String,
        val normalizedLabel: String = label,
        val shortLabel: String = normalizedLabel,
        val categoryLabel: String = shortLabel.substringBefore(" —").trim(),
        val confirmationDetail: String? = null,
        val hasCurrentCart: Boolean = false,
    )

    data class CatalogueBrandEvidence(
        val name: String,
        val spinId: String,
        val skuId: String,
        val source: String,
    )

    /** Private parent display beside the current price and seller fact. Not a cart title. */
    data class CatalogueListingIdentity(
        val spinId: String,
        val skuId: String,
        val sellerFact: String,
        val productTitle: String,
        val editionTitle: String,
    ) {
        override fun toString(): String = "CatalogueListingIdentity(<redacted>)"
    }

    internal data class CatalogueListingIdentityRead(
        val identity: CatalogueListingIdentity?,
        val invalid: Boolean,
    )

    /** Negative evidence only, expressed in sellable units of this exact live variation. */
    data class CataloguePurchaseLimit(val spinId: String, val skuId: String, val maxUnits: Int) {
        fun validFor(spin: String, sku: String?) = spinId == spin && skuId == sku && maxUnits in 1..999 &&
            opaqueId.matches(spinId) && opaqueId.matches(skuId)
        private companion object { val opaqueId = Regex("[A-Za-z0-9_-]{1,128}") }
    }

    data class RecommendationCandidate(
        val spinId: String,
        val label: String,
        val variant: String? = null,
        val subtitle: String? = null,
        val suggested: Boolean = false,
        val skuId: String? = null,
        val catalogueBrand: CatalogueBrandEvidence? = null,
        val catalogueQuantity: CatalogueQuantityEvidence? = null,
        val catalogueQuantityInvalid: Boolean = false,
        val catalogueIngredients: CatalogueIngredientEvidence? = null,
        val catalogueIngredientsInvalid: Boolean = false,
        val cataloguePurchaseLimit: CataloguePurchaseLimit? = null,
        val cataloguePurchaseLimitInvalid: Boolean = false,
        // Derived locally from another observation of the same sellable SKU; deny only.
        val catalogueVesselRole: String? = null,
        val sellerAssessment: SwiggySellerAssessment? = null,
        val quantityAssessment: SwiggyQuantityAssessment? = null,
        val catalogueBrandUncertain: Boolean = false,
        val catalogueUnitPrice: SwiggyShelfUnitPrice? = null,
        // A negotiated response cannot fall back to an older display-only sale label.
        val merchandiseEvidenceRequested: Boolean = false,
        // A normalized SKU price does not assert an independently printed per-outer rate.
        val explicitUnitRate: SwiggyShelfUnitPrice? = null,
        val saleDeclaration: SwiggySaleDeclaration? = null,
        // A private cross-read witness only. It does not authorize a cart operation.
        val catalogueSellerFact: String? = null,
        // Parent title for the private checkout-disabled projection. Absent on older shelves.
        val catalogueListingIdentity: CatalogueListingIdentity? = null,
        // Supplied observation could not be kept. Distinct from an old shelf that omitted it.
        val catalogueListingIdentityInvalid: Boolean = false,
    )

    /** Exact search-only rank evidence for the private multi-option preview. Not a cart authority. */
    class PreviewShelfRank private constructor(private val query: String, private val ranked: List<RecommendationCandidate>,
                                              private val confirmation: Boolean, internal val hasHistory: Boolean) {
        internal fun belongsTo(row: Recommendations) = row.query == query && row.requiresConfirmation == confirmation &&
            !row.usualProductUnavailable && !row.catalogueMatchUnverified && !row.searchProductsUnavailable &&
            row.heldOnlySearchQuery == null && row.candidates == ranked && row.suggested == ranked.first()
        override fun toString() = "PreviewShelfRank(<redacted>)"

        companion object {
            private val ordinaryOfferKeys = setOf("spinId","skuId","name","variant","label","price","sources","occurrences",
                "catalogueBrand","catalogueQuantity","catalogueIngredients","score","cataloguePurchaseLimit","catalogueUnitPrice",
                "catalogueSellerFact","catalogueListingIdentity")
            internal fun read(value: JsonValue, row: Recommendations, eligibleSubset: Boolean = false): PreviewShelfRank? {
                val raw = value as? JsonValue.Obj ?: return null
                val m = raw.members
                val query = (m["query"] as? JsonValue.Str)?.value?.takeIf { it.isNotBlank() && it == row.query } ?: return null
                if (raw.duplicateKeys.isNotEmpty() || m.keys != setOf("query","candidates","suggested","requiresConfirmation","warnings") ||
                    m["requiresConfirmation"] != JsonValue.Bool(row.requiresConfirmation) ||
                    row.usualProductUnavailable || row.catalogueMatchUnverified || row.searchProductsUnavailable) return null
                val warnings = (m["warnings"] as? JsonValue.Arr)?.items ?: return null
                if (warnings.isNotEmpty() && (warnings != listOf(JsonValue.Str("generic_product_choice")) ||
                        !Regex("[\\p{L}\\p{M}]+").matches(query))) return null
                val entries = (m["candidates"] as? JsonValue.Arr)?.items ?: return null
                if (entries.size !in (if (eligibleSubset) 1 else 2)..8 || entries.size != row.candidates.size || m["suggested"] != entries.first() ||
                    row.suggested != row.candidates.first()) return null
                // Backend requests confirmation for warnings, empty shelf, weak top score or a narrow gap.
                // Keep only an actual positive tie or a consistent strong lead with no warnings.
                var history = false
                val scores = entries.mapIndexed { i, entry ->
                    val c = row.candidates[i]
                    val offer = entry as? JsonValue.Obj ?: return null
                    val f = offer.members
                    val sources = (f["sources"] as? JsonValue.Arr)?.items ?: return null
                    if (sources != listOf(JsonValue.Str("search"))) {
                        if (!eligibleSubset || sources.firstOrNull() != JsonValue.Str("search") ||
                            sources.distinct() != sources || sources.drop(1).any { it !in listOf(JsonValue.Str("orders"),JsonValue.Str("go_to")) }) return null
                        history = true
                    }
                    if (offer.duplicateKeys.isNotEmpty() || f.keys.any { it !in ordinaryOfferKeys &&
                            !(eligibleSubset && it in setOf("historyOccurrences","historyOrderIndex") && sources.contains(JsonValue.Str("orders")) &&
                                (f[it] as? JsonValue.Num)?.raw?.toIntOrNull()?.let { n -> n >= 0 } == true) } ||
                        (f["occurrences"] as? JsonValue.Num)?.raw?.toIntOrNull()?.let { it > 0 } != true ||
                        f["spinId"] != JsonValue.Str(c.spinId) || c.skuId.isNullOrBlank() ||
                        f["skuId"] != JsonValue.Str(c.skuId) ||
                        eligibleSubset && (c.catalogueListingIdentityInvalid || c.catalogueQuantityInvalid || c.catalogueBrandUncertain ||
                            c.catalogueIngredientsInvalid || f["catalogueUnitPrice"]?.let { it != JsonValue.Null && c.catalogueUnitPrice == null } == true) ||
                        (!eligibleSubset && (c.catalogueUnitPrice?.belongsTo(c) != true ||
                            c.catalogueSellerFact?.let(::isSwiggySellerFactToken) != true || c.catalogueListingIdentity == null))) return null
                    (f["score"] as? JsonValue.Num)?.raw?.toIntOrNull()?.takeIf { it in 1..1075 } ?: return null
                }
                val safeRank = if (eligibleSubset) scores.zipWithNext().all { (a,b) -> a >= b } &&
                    row.requiresConfirmation == (warnings.isNotEmpty() || scores.first() < 90 || scores.first() - scores.getOrElse(1){0} < 12)
                else if (row.requiresConfirmation) scores.distinct().size == 1 else
                    warnings.isEmpty() && scores.first() >= 90 && scores.first() - scores[1] >= 12 &&
                        scores.zipWithNext().all { (a, b) -> a >= b }
                return if (safeRank) PreviewShelfRank(query, row.candidates.toList(), row.requiresConfirmation, history) else null
            }
        }
    }

    data class Recommendations @JvmOverloads constructor(
        val candidates: List<RecommendationCandidate>,
        val suggested: RecommendationCandidate? = null,
        val requiresConfirmation: Boolean = false,
        val query: String? = null,
        val usualProductUnavailable: Boolean = false,
        val catalogueMatchUnverified: Boolean = false,
        val searchProductsUnavailable: Boolean = false,
        // Exact, query-bound negative evidence about inspected pages, never catalogue uniqueness.
        val clearedLiteralName: String? = null,
        // Witness only that this exact negotiated query explicitly returned zero suggestions.
        // Not stock evidence, not a substitute, and not a cart recommendation.
        val heldOnlySearchQuery: String? = null,
        internal val previewShelfRank: PreviewShelfRank? = null,
        internal val fromSellerReply: Boolean = false,
        internal val subsetRank: PreviewShelfRank? = null,
    ) {
        /** Diagnostic only: absence of extractable offers is NOT proof about seller inventory. */
        val emptyCatalogueDisposition: String
            get() = when {
                candidates.isNotEmpty() -> "not_empty"
                catalogueMatchUnverified && searchProductsUnavailable -> "server_match_filtered_and_upstream_search_unavailable"
                catalogueMatchUnverified -> "server_match_filtered"
                searchProductsUnavailable -> "upstream_search_unavailable"
                else -> "no_extractable_or_unclassified"
            }
    }

    data class CartPlanChange(
        val spinId: String? = null,
        val kind: String,
        val displayName: String,
        val fromQuantity: Int? = null,
        val toQuantity: Int? = null,
        val description: String? = null
    )

    data class RequestedItem(
        val spinId: String,
        val quantity: Int,
        val displayName: String,
        val skuId: String? = null,
        val quantityMode: IntentCartQuantityMode = IntentCartQuantityMode.TARGET,
        // Local veto for merged rows / incremental plans. Never trust or send it as cart authority.
        val cataloguePurchaseLimit: CataloguePurchaseLimit? = null,
    )

    data class CartPlan(
        val changes: List<CartPlanChange>,
        val existingItemCount: Int? = null,
        val confirmationToken: String? = null,
        val cartMutationEnabled: Boolean = false,
        val message: String? = null,
        val snapshot: CartPlanSnapshot? = null,
    ) {
        override fun toString(): String = "CartPlan(changes=<redacted>, token=<redacted>, snapshot=<redacted>)"
    }

    data class CartPlanItem(val spinId: String, val quantity: Int, val skuId: String? = null) {
        override fun toString(): String = "CartPlanItem(<redacted>)"
    }

    data class CartPlanSnapshot(
        val existingItems: List<CartPlanItem>,
        val proposedItems: List<CartPlanItem>,
        // Equality only; this receipt is never an apply token or source proof.
        val reviewBasis: String? = null,
    ) {
        override fun toString(): String = "CartPlanSnapshot(<redacted>)"
    }

    /** Equality-only baseline. Deliberately has no token or mutation capability. */
    data class CartReviewSnapshot(val existingItems: List<CartPlanItem>, val reviewBasis: String) {
        override fun toString(): String = "CartReviewSnapshot(<redacted>)"
    }

    data class ApplyResult(
        val verified: Boolean,
        val message: String? = null,
        val reconnectRequired: Boolean = false,
        val persistenceVerified: Boolean = false,
    )

    fun fetchCapabilities(context: Context, callback: SwiggyCallback<Capabilities>) {
        executeJsonRequest(
            context = context,
            method = "GET",
            path = "/swiggy/capabilities",
            callback = callback,
            parser = ::parseCapabilities
        )
    }

    // No shopping list is sent while deciding whether to offer AI help.
    internal fun fetchShopperOffer(context: Context, callback: SwiggyCallback<GroceryIntentPreferences.Mode?>) {
        check(BuildConfig.BETA_OPEN_TEST_SHOPPER)
        executeJsonRequest(context, "GET", ShopperPreviewSession.PATH, callback = callback,
            // The opted-in shopper runs separately and may be cold on first use.
            timeoutSeconds = 25, parser = ::parseShopperOffer)
    }

    internal fun parseShopperOffer(body: String): GroceryIntentPreferences.Mode? {
        val root = JsonParser(body).parseStrict() as JsonValue.Obj
        require(root.duplicateKeys.isEmpty())
        if (root.members == mapOf("provider" to JsonValue.Null)) return null
        require(root.members.keys == setOf("provider", "consentVersion") &&
            root.members["consentVersion"] == JsonValue.Str(ShopperPreviewSession.PICK_CONSENT))
        return GroceryIntentPreferences.Mode.entries.single {
            it != GroceryIntentPreferences.Mode.OFF && it != GroceryIntentPreferences.Mode.AUTO &&
                root.members["provider"] == JsonValue.Str(it.storedValue)
        }
    }

    fun fetchStatus(context: Context, callback: SwiggyCallback<Status>) {
        executeJsonRequest(
            context = context,
            method = "GET",
            path = "/swiggy/status",
            callback = callback,
            parser = ::parseStatus
        )
    }

    fun connect(context: Context, callback: SwiggyCallback<ConnectResponse>) {
        executeJsonRequest(
            context = context,
            method = "POST",
            path = "/swiggy/connect",
            body = JSONObject().toString(),
            callback = callback,
            parser = ::parseConnect
        )
    }

    fun disconnect(context: Context, callback: SwiggyCallback<Status>) {
        executeJsonRequest(
            context = context,
            method = "POST",
            path = "/swiggy/disconnect",
            body = JSONObject().toString(),
            callback = callback,
            parser = ::parseStatus
        )
    }

    fun fetchAddresses(context: Context, callback: SwiggyCallback<List<SwiggyAddress>>) {
        executeJsonRequest(
            context = context,
            method = "GET",
            path = "/swiggy/addresses",
            callback = callback,
            parser = { body ->
                parseAddresses(body).also { parsed ->
                    Log.i(
                        "BetaAgent",
                        "SWIGGY_MCP_ADDRESSES_PARSED count=${parsed.size} ${describeAddressSchema(body)}",
                    )
                }
            }
        )
    }

    fun fetchRecentAddressIds(context: Context, callback: SwiggyCallback<List<String>>) {
        executeJsonRequest(
            context = context,
            method = "GET",
            path = "/swiggy/orders",
            callback = callback,
            parser = { body ->
                parseRecentAddressIds(body).also { ids ->
                    Log.i("BetaAgent", "SWIGGY_MCP_RECENT_ADDRESS_IDS_PARSED count=${ids.size}")
                }
            },
        )
    }

    fun fetchRecommendations(
        context: Context,
        addressId: String,
        query: String,
        callback: SwiggyCallback<Recommendations>
    ) {
        val path = buildString {
            append("/swiggy/recommendations?addressId=")
            append(java.net.URLEncoder.encode(addressId, "UTF-8"))
            append("&query=")
            append(java.net.URLEncoder.encode(query, "UTF-8"))
        }
        executeJsonRequest(
            context = context,
            method = "GET",
            path = path,
            callback = callback,
            parser = ::parseRecommendations
        )
    }

    fun fetchRecommendationBatch(
        context: Context,
        addressId: String,
        queries: List<String>,
        strictMatchPhrases: List<String?> = List(queries.size) { null },
        ingredientProofs: List<IntentIngredientProvenance?> = List(queries.size) { null },
        sourceItems: List<com.example.beta.automation.ParsedItem>? = null,
        sellerAssessmentProvider: GroceryIntentProvider? = null,
        sourceOffset: Int? = null,
        standardPhysicalEvidence: Boolean = false,
        callback: SwiggyCallback<List<Recommendations>>,
    ) {
        val wire = recommendationBatchWire(addressId, queries, strictMatchPhrases, ingredientProofs, sourceItems,
            sellerAssessmentProvider, sourceOffset, standardPhysicalEvidence)
        executeJsonRequest(
            context = context,
            method = "POST",
            path = "/swiggy/recommendations/batch",
            postWire = wire,
            callback = callback,
            parser = wire::parse,
            timeoutSeconds = 120,
        )
    }

    /** Keep the expected ingredient evidence paired with the exact request that asked for it. */
    internal class RecommendationBatchFields(
        val body: Map<String, Any?>,
        private val expectedPredicates: List<List<IngredientPredicate>>?,
        private val expectedSellerProperties: List<SellerPropertyRequirement?>?,
        private val expectMerchandiseEvidence: Boolean,
        private val expectedQuantities: List<SwiggyQuantityRequirement?>? = null,
    ) {
        fun parse(responseBody: String): List<Recommendations> =
            parseRecommendationBatch(responseBody, expectedPredicates, expectedSellerProperties,
                expectMerchandiseEvidence = expectMerchandiseEvidence, expectedQuantities = expectedQuantities)
    }

    internal class RecommendationBatchWire(private val projection: RecommendationBatchFields) :
        ProfiledPost("/swiggy/recommendations/batch", JSONObject(projection.body).toString(), "X-Beta-Catalog-Profile" to "validated-window-1") {
        fun parse(responseBody: String) = projection.parse(responseBody)
    }

    internal fun recommendationBatchWire(
        addressId: String,
        queries: List<String>,
        strictMatchPhrases: List<String?>,
        ingredientProofs: List<IntentIngredientProvenance?>,
        sourceItems: List<com.example.beta.automation.ParsedItem>? = null,
        sellerAssessmentProvider: GroceryIntentProvider? = null,
        sourceOffset: Int? = null,
        standardPhysicalEvidence: Boolean = false,
    ) = RecommendationBatchWire(recommendationBatchFields(addressId, queries, strictMatchPhrases, ingredientProofs,
        sourceItems, sellerAssessmentProvider, sourceOffset, standardPhysicalEvidence))

    internal fun recommendationBatchFields(addressId: String, queries: List<String>, strictMatchPhrases: List<String?>,
        ingredientProofs: List<IntentIngredientProvenance?>, sourceItems: List<com.example.beta.automation.ParsedItem>? = null,
        sellerAssessmentProvider: GroceryIntentProvider? = null, sourceOffset: Int? = null,
        standardPhysicalEvidence: Boolean = false,
        quantityRolesEnabled: Boolean = BuildConfig.BETA_QUANTITY_ROLE_ENABLED): RecommendationBatchFields {
        // A window may borrow authority only from its complete unchanged source basket, not other rows or a mode flag.
        val interpreted = sourceItems?.any { it.hasAuditedIntent() } == true
        require(!interpreted || auditedIntentBasketMatches(requireNotNull(sourceItems))) { "Incomplete interpreted basket" }
        val window = if (sourceOffset == null) sourceItems else {
            require(interpreted && sourceItems != null && queries.isNotEmpty() && sourceOffset in 0..(sourceItems.size - queries.size))
            sourceItems.subList(sourceOffset, sourceOffset + queries.size)
        }
        val privateStandard = window as? PrivateStandardSourceWindow
        val restrictionWindow = if (privateStandard != null) standardRestrictionWindow(privateStandard) else window
        val predicates = recommendationPredicates(queries, strictMatchPhrases, ingredientProofs, restrictionWindow)
        val sellers = recommendationSellerProperties(queries, strictMatchPhrases, restrictionWindow)?.takeIf { rows -> rows.any { it != null } }
        val fields = linkedMapOf<String, Any?>("addressId" to addressId, "queries" to queries.toList(),
            "strictMatchPhrases" to strictMatchPhrases.toList())
        predicates?.let { fields["ingredientPredicates"] = it.map { row -> row.map(IngredientPredicate::toPayload) } }
        sellers?.let { fields["sellerProperties"] = it.map { row -> row?.toPayload() }
            sellerAssessmentProvider?.let { provider -> fields["sellerAssessmentProvider"] = provider.requestValue } }
        val totals = sourceItems?.let(::auditedPhysicalTotals)?.let {
            if (sourceOffset == null) it else it.subList(sourceOffset, sourceOffset + queries.size) }
        totals?.let { fields["auditedPhysicalTotals"] =
            it.map { total -> total?.let { (amount, unit) -> mapOf("amount" to amount, "unit" to unit) } } }
        val quantities = if (quantityRolesEnabled && interpreted) window?.map(SwiggyQuantityRequirement::from)
            ?.takeIf { rows -> rows.any { it != null } } else null
        quantities?.let { fields["quantityRequirements"] = it.map { q -> q?.toPayload() }
            sellerAssessmentProvider?.let { provider -> fields["sellerAssessmentProvider"] = provider.requestValue } }
        val merchandiseEvidence = interpreted || standardPhysicalEvidence
        if (merchandiseEvidence) fields["includeMerchandiseEvidence"] = true
        if (standardPhysicalEvidence && !interpreted && sourceOffset == null && BuildConfig.DEBUG &&
            BuildConfig.BETA_NAMED_METRIC_PREVIEW && BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED)
            privateStandard?.outerHints(queries,strictMatchPhrases)?.let { fields["standardOuterHints"] = it }
        if (merchandiseEvidence && !interpreted) window?.map { it.alternateSellerName() }
            ?.takeIf { list -> list.any { it != null } }?.let { fields["catalogueNameAlternatives"] = it }
        return RecommendationBatchFields(fields, predicates, sellers, merchandiseEvidence, quantities)
    }

    /** Optional read-only evidence for the backend: source-audited physical totals only.
     * A null row means this aligned basket row is not independently eligible for this contract. */
    internal fun auditedPhysicalTotals(items: List<com.example.beta.automation.ParsedItem>): List<Pair<Int, String>?>? {
        if (items.none { it.hasAuditedIntent() } || !auditedIntentBasketMatches(items)) return null
        return items.map { item ->
            val proof = item.auditedIntent() ?: return@map null
            val atom = proof.amountAtoms().singleOrNull() ?: return@map null
            if (proof.role != "physical_total" || proof.packAtom != null ||
                atom.source != item.rawText || atom.source.length !in 1..640) return@map null
            val (amount, unit) = when (val q = item.quantity) {
                is com.example.beta.automation.Quantity.Weight -> q.grams to "g"
                is com.example.beta.automation.Quantity.Volume -> q.ml to "ml"
                else -> return@map null
            }
            if (amount !in 1..999_999_999 ||
                GroceryIntentInterpretedAmounts(atom.source).bind(amount.toBigDecimal(), unit) != atom) null
            else amount to unit
        }.takeIf { rows -> rows.any { it != null } }
    }

    /** Same pure mapping for production requests and offline contract tests. */
    internal fun recommendationPredicates(
        queries: List<String>, strictMatchPhrases: List<String?>,
        ingredientProofs: List<IntentIngredientProvenance?>,
        sourceItems: List<com.example.beta.automation.ParsedItem>? = null,
    ): List<List<IngredientPredicate>>? {
        require(strictMatchPhrases.size == queries.size) {
            "Strict match phrases must align with recommendation queries."
        }
        require(ingredientProofs.size == queries.size)
        return if (sourceItems != null) {
            require(sourceItems.size == queries.size && sourceItems.map(::swiggyCatalogueLookup) == queries.zip(strictMatchPhrases) &&
                sourceItems.map { it.ingredientProvenance } == ingredientProofs)
            sourceItems.map {
                val verified = requireNotNull(validatedIngredientPredicates(it)) { "Ingredient provenance changed" }
                (verified + standardRetrievalPredicates(it)).distinct()
            }
        } else ingredientProofs.takeIf { it.any { proof -> proof != null } }?.map { it?.predicates().orEmpty() }
    }

    /** Source-bound seller qualifiers share the exact query/source alignment. */
    internal fun recommendationSellerProperties(
        queries: List<String>, strictMatchPhrases: List<String?>,
        sourceItems: List<com.example.beta.automation.ParsedItem>? = null,
    ): List<SellerPropertyRequirement?>? {
        require(strictMatchPhrases.size == queries.size) {
            "Strict match phrases must align with recommendation queries."
        }
        return sourceItems?.also { items ->
            require(items.size == queries.size && items.map(::swiggyCatalogueLookup) == queries.zip(strictMatchPhrases))
        }?.map(::validatedSellerPropertyRequirement)
    }

    fun fetchCartReviewSnapshot(context: Context, addressId: String, callback: SwiggyCallback<CartReviewSnapshot>) {
        executeJsonRequest(
            context = context,
            method = "POST",
            path = "/swiggy/cart/snapshot",
            body = JSONObject().put("addressId", addressId).toString(),
            callback = callback,
            parser = ::parseCartReviewSnapshot,
            timeoutSeconds = 30L,
        )
    }

    /** Deterministic read-only review. No parsed hints, provider, cart IDs or client verdicts cross this boundary. */
    internal fun standardServerReview(
        context: Context, instruction: String, addressId: String, requestId: String,
        callback: SwiggyCallback<StandardServerReview>,
    ) {
        if (!StandardServerReview.validRequest(instruction, addressId, requestId)) {
            callback(SwiggyMcpResult.Failure(userMessage = "This list could not be reviewed. Nothing was added."))
            return
        }
        executeJsonRequest(context, "POST", StandardServerReview.PATH,
            body = JSONObject().put("instruction", instruction).put("addressId", addressId)
                .put("requestId", requestId).toString(), callback = callback,
            parser = { StandardServerReview.decode(it, instruction, addressId, requestId,
                allowOrdinarySuggestions = BuildConfig.BETA_STANDARD_SERVER_REVIEW) }, timeoutSeconds = 65L)
    }

    internal fun shopperPreview(context: Context, request: ShopperPreviewSession.Request,
                                callback: SwiggyCallback<ShopperPreviewReceipt>) {
        val grant = GroceryIntentPreferences.getSelection(context) as? GroceryIntentSelection.Enabled
        if (!BuildConfig.BETA_SHOPPER_PREVIEW_ENABLED || grant?.shopperPreview != true ||
            grant.shopperConsentVersion != request.consentVersion ||
            grant.revision != request.consentRevision || grant.provider.requestValue != request.provider) {
            callback(SwiggyMcpResult.Failure(userMessage = "Matching settings changed. Nothing was sent."))
            return
        }
        val body = JSONObject().put("instruction",request.words).put("addressId",request.address)
            .put("requestId",request.requestId).put("provider",request.provider)
            .put("consentVersion",request.consentVersion)
        request.replacing?.let { body.put("replacing", it).put("priorUnits", request.priorUnits) }
        executeJsonRequest(context, "POST", ShopperPreviewSession.PATH, body.toString(), callback,
            parser = { ShopperPreviewReceipt.decode(it, request) }, timeoutSeconds = 75)
    }

    internal fun standardCartPlan(context: Context, instruction: String, addressId: String, requestId: String,
                                 callback: SwiggyCallback<StandardCartReceipt>, learningBasket:String?=null) {
        if (!BuildConfig.BETA_STANDARD_CART_PLAN_ENABLED || !StandardCartReceipt.reviewableWords(instruction) ||
            !StandardServerReview.validRequest(instruction, addressId, requestId)) {
            callback(SwiggyMcpResult.Failure(userMessage = "This list could not be reviewed. Nothing was added."))
            return
        }
        executeJsonRequest(context, "POST", StandardCartReceipt.PATH,
            body = JSONObject().put("instruction", instruction).put("addressId", addressId)
                .put("requestId", requestId).toString(), callback = callback,
            parser = { StandardCartReceipt.decode(it, instruction, addressId, requestId) }, timeoutSeconds = 75,
            learningBasket=learningBasket, acceptProof={ receipt,proof -> receipt.attachEditProof(proof) })
    }

    internal const val STANDARD_REVISE="/swiggy/basket/standard-cart-plan/revise"
    internal fun reviseStandardCart(context:Context,words:String,address:String,previous:String,
        receipt:StandardCartReceipt,edit:String,id:String,basket:String?, callback:SwiggyCallback<Pair<String,StandardCartReceipt>>) {
        val proof=receipt.editProof
        if(!BuildConfig.BETA_STANDARD_CART_PLAN_ENABLED || !receipt.belongsTo(words,address,previous) ||
            proof==null || !StandardCartReceipt.reviewableWords(edit) || edit.length>320 ||
            !StandardServerReview.validRequest(words,address,id) || id==previous) {
            callback(SwiggyMcpResult.Failure(userMessage="Please edit your list instead. Nothing changed."));return
        }
        val body=JSONObject().put("previousInstruction",words).put("previousRequestId",previous)
            .put("addressId",address).put("editInstruction",edit).put("requestId",id).put("reviewProof",proof)
            .put("previousSources",org.json.JSONArray(receipt.rows.map{it.source}))
        executeJsonRequest(context,"POST",STANDARD_REVISE,body.toString(),callback,parser={raw->
            StandardCartReceipt.decodeRevision(raw,address,previous,id)
        },timeoutSeconds=75,learningBasket=basket,acceptProof={ result,p -> result.second.attachEditProof(p) })
    }

    internal fun sendBasketFeedback(context:Context,body:JSONObject,callback:SwiggyCallback<Boolean>) {
        executeJsonRequest(context,"POST","/swiggy/basket/learning",body.toString(),callback,parser={ raw->
            val o=(JsonParser(raw).parseStrict() as JsonValue.Obj).members
            o.keys==setOf("accepted","duplicate") && (o["accepted"] as? JsonValue.Bool)?.value==true && o["duplicate"] is JsonValue.Bool
        },timeoutSeconds=8)
    }
    internal class LearningAccess(val eligible:Boolean,val enabled:Boolean,val expires:Long)
    internal fun learningAccess(context:Context,enable:Boolean,callback:SwiggyCallback<LearningAccess>){
        executeJsonRequest(context,if(enable)"PUT" else "GET","/swiggy/basket/learning/"+if(enable)"consent" else "status",
            if(enable) JSONObject().put("consent",true).toString() else null,callback,parser={ raw->
                val f=(JsonParser(raw).parseStrict() as JsonValue.Obj).members
                require(f.keys==setOf("eligible","enabled","expiresAt"))
                LearningAccess((f.getValue("eligible") as JsonValue.Bool).value,(f.getValue("enabled") as JsonValue.Bool).value,
                    (f.getValue("expiresAt") as JsonValue.Num).raw.toLong())
            },timeoutSeconds=8)
    }
    internal fun stopLearning(context:Context,callback:SwiggyCallback<Boolean>){
        executeJsonRequest(context,"DELETE","/swiggy/basket/learning/consent",callback=callback,parser={ raw->
            val f=(JsonParser(raw).parseStrict() as JsonValue.Obj).members
            f.keys==setOf("accepted") && (f["accepted"] as? JsonValue.Bool)?.value==true
        },timeoutSeconds=8)
    }

    /** Billable read-only review. A null receipt is a fixed read failure, not a partial basket. */
    internal fun reviewBasket(
        context: Context,
        flight: SwiggyServerBasketFlight,
        callback: SwiggyCallback<SwiggyBasketReview>,
    ) {
        val instruction = flight.instruction
        val addressId = flight.addressId
        val provider = flight.selection.provider.requestValue
        require(instruction.isNotBlank() && instruction.length <= 6000 &&
            instruction.codePoints().noneMatch { it in 0xD800..0xDFFF } &&
            addressId.isNotBlank() && provider.isNotBlank())
        executeJsonRequest(
            context = context,
            method = "POST",
            path = "/swiggy/basket/review",
            body = JSONObject(flight.requestPayload()).toString(),
            callback = callback,
            parser = { response ->
                flight.decodeResponse(response)
                    ?: error("Unreadable basket review")
            },
            timeoutSeconds = 70L,
        )
    }

    fun planCart(
        context: Context,
        addressId: String,
        requestedItems: List<RequestedItem>,
        callback: SwiggyCallback<CartPlan>
    ) {
        val body = JSONObject()
            .put("addressId", addressId)
            .put("requestedItems", requestedItemsJson(requestedItems))
            .toString()
        executeJsonRequest(
            context = context,
            method = "POST",
            path = "/swiggy/cart/plan",
            body = body,
            callback = callback,
            parser = ::parseCartPlan,
            // Bound the whole read, including retries/body consumption. Its
            // terminal callback releases the single-flight review scheduler.
            timeoutSeconds = 30L,
        )
    }

    internal fun requestedItemsJson(requestedItems: List<RequestedItem>): JSONArray = JSONArray().apply {
        requestedItems.forEach { item ->
            put(JSONObject(requestedItemPayload(item)))
        }
    }

    internal fun requestedItemPayload(item: RequestedItem): Map<String, Any> = linkedMapOf<String, Any>(
        "spinId" to item.spinId,
    ).apply {
        item.skuId?.takeIf { it.isNotBlank() }?.let { put("skuId", it) }
        put("quantity", item.quantity)
        put("displayName", item.displayName)
        if (item.quantityMode == IntentCartQuantityMode.INCREMENT) put("quantityMode", "increment")
    }

    fun applyCartPlan(
        context: Context,
        confirmationToken: String,
        callback: SwiggyCallback<ApplyResult>
    ) {
        val body = cartConfirmationBody(confirmationToken, true) ?: run {
            callback(SwiggyMcpResult.Failure(userMessage = "This cart review could not be used. Please review the cart again."))
            return
        }
        executeJsonRequest(
            context = context,
            method = "POST",
            path = "/swiggy/cart/apply",
            body = body,
            callback = callback,
            parser = ::parseApplyResult,
            timeoutSeconds = 120L,
        )
    }

    fun checkCartPlan(context: Context, confirmationToken: String, callback: SwiggyCallback<Boolean>) {
        val body = cartConfirmationBody(confirmationToken, false) ?: run {
            callback(SwiggyMcpResult.Failure(userMessage = "This cart review could not be checked."))
            return
        }
        executeJsonRequest(
            context = context,
            method = "POST",
            path = "/swiggy/cart/check",
            body = body,
            callback = callback,
            parser = { body ->
                val root = parseRoot(body) as? JsonValue.Obj
                root?.members?.get("verified") == JsonValue.Bool(true)
            },
        )
    }

    private fun cartConfirmationBody(token: String, persistence: Boolean): String? = runCatching {
        val (proof, payload) = CartReceiptWire.split(token)
        JSONObject().put("confirmationToken",proof).apply {
            if (payload != null) put("confirmationPayload",payload)
            if (persistence) put("persistenceCheck",true)
        }.toString()
    }.getOrNull()

    internal fun parseCapabilities(body: String): Capabilities {
        val root = parseRoot(body)
        val supported = firstArray(root, "supported", "capabilities", "features", "readOnlyTools", "read_only_tools", "mutatingTools", "mutating_tools")
            ?.let { jsonArrayToStringList(it) }
            ?: emptyList()
        return Capabilities(
            supported = supported,
            reconnectRequired = containsReconnectRequired(root),
            message = firstString(root, "message", "statusMessage", "status_message")
        )
    }

    internal fun parseStatus(body: String): Status {
        val root = parseRoot(body)
        val state = when {
            containsReconnectRequired(root) -> ConnectionState.RECONNECT_REQUIRED
            isTruthy(root, "ready", "isReady", "connected", "isConnected") -> ConnectionState.READY
            else -> parseConnectionState(firstString(root, "state", "status", "connectionState", "connection_state"))
        }
        return Status(
            state = state,
            authorizationUrl = firstString(root, "authorizationUrl", "authorization_url", "connectUrl", "connect_url"),
            message = firstString(root, "message", "statusMessage", "status_message")
        )
    }

    internal fun parseConnect(body: String): ConnectResponse {
        val root = parseRoot(body)
        return ConnectResponse(
            authorizationUrl = firstString(root, "authorizationUrl", "authorization_url", "connectUrl", "connect_url"),
            message = firstString(root, "message", "statusMessage", "status_message"),
            reconnectRequired = containsReconnectRequired(root)
        )
    }

    internal fun parseAddresses(body: String): List<SwiggyAddress> {
        return parseAddressesResponse(body).addresses
    }

    fun reviewCheckout(context: Context, addressId: String, callback: SwiggyCallback<SwiggyCheckoutReview>) {
        executeJsonRequest(context, "POST", "/swiggy/checkout/review",
            JSONObject().put("addressId", addressId).toString(), callback, ::parseCheckoutReview, 60)
    }

    fun placeCheckout(context: Context, quoteToken: String, methodId: String, attemptId: String,
                      callback: SwiggyCallback<SwiggyCheckoutAttempt>) {
        executeJsonRequest(context, "POST", "/swiggy/checkout/place",
            JSONObject().put("quoteToken", quoteToken).put("methodId", methodId)
                .put("attemptId", attemptId).put("confirmed", true).toString(), callback, ::parseCheckoutAttempt, 110)
    }

    fun checkoutStatus(context: Context, attemptId: String?, callback: SwiggyCallback<SwiggyCheckoutAttempt>) {
        executeJsonRequest(context, "POST", "/swiggy/checkout/status",
            JSONObject().apply { if (attemptId != null) put("attemptId", attemptId) }.toString(),
            callback, ::parseCheckoutAttempt, 60)
    }

    private fun checkoutObject(value: JsonValue?): JsonValue.Obj = value as? JsonValue.Obj ?: error("Invalid checkout object")
    private fun checkoutText(root: JsonValue.Obj, key: String, max: Int = 2000): String =
        (root.members[key] as? JsonValue.Str)?.value?.takeIf { it.isNotBlank() && it.length <= max }
            ?: error("Invalid checkout field")
    private fun checkoutLong(root: JsonValue.Obj, key: String): Long =
        (root.members[key] as? JsonValue.Num)?.raw?.toLongOrNull()?.takeIf { it > 0 }
            ?: error("Invalid checkout number")
    private fun checkoutMoney(root: JsonValue.Obj, key: String, signed: Boolean = false): String {
        val amount = checkoutText(root, key, 20)
        require(amount.matches(Regex(if (signed) "-?[0-9]+\\.[0-9]{2}" else "[0-9]+\\.[0-9]{2}")))
        require(java.math.BigDecimal(amount).abs() <= java.math.BigDecimal("100000"))
        return amount
    }
    private fun checkoutArray(root: JsonValue.Obj, key: String): List<JsonValue> =
        (root.members[key] as? JsonValue.Arr)?.items ?: error("Missing checkout list")

    internal fun parseCheckoutReview(body: String): SwiggyCheckoutReview {
        val root = checkoutObject(JsonParser(body).parse())
        val items = checkoutArray(root, "items").map {
            val item = checkoutObject(it)
            val quantity = checkoutLong(item, "quantity").also { n -> require(n <= 100) }.toInt()
            SwiggyCheckoutLine(checkoutText(item, "name", 500), quantity,
                (item.members["variant"] as? JsonValue.Str)?.value.orEmpty(), checkoutMoney(item, "unitPrice"))
        }.also { require(it.size in 1..100) }
        val charges = checkoutArray(root, "charges").map {
            val charge = checkoutObject(it)
            SwiggyCheckoutCharge(checkoutText(charge, "label", 200), checkoutMoney(charge, "amount", signed = true))
        }.also { require(it.size <= 100) }
        val methods = checkoutArray(root, "methods").map {
            val method = checkoutObject(it)
            val type = checkoutText(method, "paymentMethod", 10).also { t -> require(t in setOf("UPI", "Cash", "COD")) }
            val intent = (method.members["intentApp"] as? JsonValue.Str)?.value
            val qr = method.members["generateUPIQR"] == JsonValue.Bool(true)
            if (type == "UPI") require(!intent.isNullOrBlank() xor qr) else require(intent == null && !qr)
            val id = checkoutText(method, "id", 200)
            if (intent != null) require(intent == id)
            if (type != "UPI") require(id == type)
            SwiggyCheckoutMethod(id, checkoutText(method, "label", 200), type, intent, qr)
        }.also { list -> require(list.size in 1..30 && list.map { it.id }.distinct().size == list.size) }
        val amount = checkoutMoney(root, "amount").also { require(java.math.BigDecimal(it).signum() > 0) }
        return SwiggyCheckoutReview(checkoutText(root, "quoteToken", 4096), checkoutLong(root, "expiresAt"),
            checkoutText(root, "addressId", 128), checkoutText(root, "addressLabel", 200),
            checkoutText(root, "addressFull", 2500), amount, items, charges, methods)
    }

    internal fun parseCheckoutAttempt(body: String): SwiggyCheckoutAttempt {
        val root = checkoutObject(JsonParser(body).parse())
        val state = checkoutText(root, "state", 40).also { require(it in setOf("none", "not_submitted", "dispatching", "pending_payment", "confirming",
            "placed", "failed", "cancelled", "cart_changed", "refund_initiated", "partial", "unknown")) }
        if (state == "none") {
            require(root.members["attemptId"] == null && root.members["paymentUrl"] == null)
            return SwiggyCheckoutAttempt(null, state, checkoutText(root, "message"))
        }
        val id = checkoutText(root, "attemptId", 36).also { require(java.util.UUID.fromString(it).toString() == it) }
        val ids = checkoutArray(root, "orderIds").map { (it as? JsonValue.Str)?.value?.takeIf { s -> s.isNotBlank() && s.length <= 200 } ?: error("Invalid order id") }
        require(ids.size <= 100 && ids.distinct().size == ids.size)
        if (state == "placed" || state == "pending_payment") require(ids.isNotEmpty())
        val link = (root.members["paymentUrl"] as? JsonValue.Str)?.value
        if (link != null) require(state == "pending_payment" && isSafeCheckoutPaymentUrl(link))
        val interval = if (root.members["pollAfterMs"] != null) checkoutLong(root, "pollAfterMs").also { require(it <= 120000) } else null
        val deadline = if (root.members["pollUntilEpochMs"] != null) checkoutLong(root, "pollUntilEpochMs") else null
        if (state == "pending_payment") require(interval != null && deadline != null)
        return SwiggyCheckoutAttempt(id, state, checkoutText(root, "message", 12000), ids, link, interval, deadline)
    }

    internal fun checkoutOrderNotSubmittedFlag(path: String, code: Int, body: String): Boolean {
        if (path != "/swiggy/checkout/place" || code !in setOf(400, 403, 409, 422)) return false
        val root = JsonParser(body).parse() as? JsonValue.Obj ?: return false
        val detail = root.members["detail"] as? JsonValue.Obj ?: return false
        return detail.members["orderNotSubmitted"] == JsonValue.Bool(true)
    }

    internal fun parseAddressesResponse(body: String): AddressResponse {
        val root = parseRoot(body)
        val array = firstArray(root, "addresses", "data", "items", "results")
            ?: JsonValue.Arr(emptyList())
        val currentCartAddressId = firstString(root, "currentCartAddressId", "current_cart_address_id")
        val addresses = array.items.mapIndexed { index, value ->
            when (value) {
                is JsonValue.Obj -> parseAddressObject(value, index, currentCartAddressId)
                else -> null
            }
        }.filterNotNull().filter { it.id.isNotBlank() && it.normalizedLabel.isNotBlank() }
        return AddressResponse(addresses = addresses, currentCartAddressId = currentCartAddressId)
    }

    internal fun parseRecommendations(body: String): Recommendations {
        return parseRecommendationsValue(parseRoot(body))
    }

    internal fun parseRecentAddressIds(body: String): List<String> {
        val root = parseRoot(body)
        val orders = firstArray(root, "orders", "results") ?: return emptyList()
        return orders.items.mapNotNull { value ->
            val order = value as? JsonValue.Obj ?: return@mapNotNull null
            firstString(order, "deliveryAddressId", "delivery_address_id")
                ?: firstObject(order, "deliveryAddress", "delivery_address")?.let { address ->
                    firstString(address, "addressId", "address_id", "id")
                }
        }.filter(String::isNotBlank).distinct()
    }

    internal fun parseRecommendationBatch(body: String,
        expectedIngredientPredicates: List<List<IngredientPredicate>>? = null,
        expectedSellerProperties: List<SellerPropertyRequirement?>? = null,
        expectedBrands: List<String?>? = null,
    ): List<Recommendations> = parseRecommendationBatch(body, expectedIngredientPredicates, expectedSellerProperties, expectedBrands, false)

    internal fun parseRecommendationBatch(body: String,
        expectedIngredientPredicates: List<List<IngredientPredicate>>? = null,
        expectedSellerProperties: List<SellerPropertyRequirement?>? = null,
        expectedBrands: List<String?>? = null,
        expectMerchandiseEvidence: Boolean,
        expectedQuantities: List<SwiggyQuantityRequirement?>? = null,
        checkoutDisabledProjection: Boolean = !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED,
    ): List<Recommendations> {
        val root = if (expectMerchandiseEvidence || expectedSellerProperties != null || expectedBrands != null)
            JsonParser(body).parseStrict() else parseRoot(body)
        val results = firstArray(root, "results")
            ?: throw IllegalArgumentException("Swiggy recommendation batch has no results")
        if (expectMerchandiseEvidence) {
            require(root is JsonValue.Obj && root.members["results"] === results &&
                (root.members["merchandiseEvidenceVersion"] as? JsonValue.Num)?.raw == "1") { "Missing merchandise evidence version" }
        }
        if (expectedBrands != null) {
            val envelope = root as? JsonValue.Obj ?: error("Missing brand receipt")
            require(envelope.duplicateKeys.isEmpty() && envelope.members["results"] === results &&
                (envelope.members["requiredBrandVersion"] as? JsonValue.Num)?.raw == "1" &&
                results.items.size == expectedBrands.size)
            results.items.forEachIndexed { i, value ->
                val row = value as? JsonValue.Obj ?: error("Missing brand receipt")
                val expected = expectedBrands[i]
                require(row.duplicateKeys.isEmpty() && row.members["candidates"] is JsonValue.Arr &&
                    row.members["requiredBrand"] == (expected?.let(JsonValue::Str) ?: JsonValue.Null))
                if (expected != null) {
                    require(expected.isNotBlank() && expected.length <= 120 && expected.none(Char::isISOControl))
                    val offers = (row.members.getValue("candidates") as JsonValue.Arr).items
                    val preferred = row.members["suggested"]
                    require(preferred == null || preferred == JsonValue.Null || preferred in offers)
                    require(offers.all { offer -> offer is JsonValue.Obj &&
                        parseCatalogueBrandEvidence(offer)?.let { sameCatalogueMaker(it.name, expected) } == true })
                }
            }
        }
        if (expectedIngredientPredicates != null) {
            val envelope = root as? JsonValue.Obj ?: error("Missing ingredient contract")
            require(envelope.duplicateKeys.isEmpty() &&
                (envelope.members["ingredientPredicateVersion"] as? JsonValue.Num)?.raw == "1" &&
                envelope.members["results"] === results && results.items.size == expectedIngredientPredicates.size)
            results.items.forEachIndexed { index, result ->
                val row = result as? JsonValue.Obj ?: error("Missing ingredient receipt")
                require(row.duplicateKeys.isEmpty())
                val predicates = row.members["ingredientPredicates"] as? JsonValue.Arr ?: error("Missing ingredient receipt")
                require(predicates.items.size <= 16)
                val parsed = predicates.items.map { value ->
                    val predicate = value as? JsonValue.Obj ?: error("Invalid ingredient receipt")
                    require(predicate.duplicateKeys.isEmpty() && predicate.members.keys == setOf("operator", "operand"))
                    IngredientPredicate.fromPayload(mapOf("operator" to
                        ((predicate.members["operator"] as? JsonValue.Str)?.value ?: error("Invalid operator")),
                        "operand" to ((predicate.members["operand"] as? JsonValue.Str)?.value ?: error("Invalid operand"))))
                }
                require(parsed == expectedIngredientPredicates[index]) { "Changed ingredient receipt" }
            }
        }
        if (expectedSellerProperties != null) {
            val envelope = root as? JsonValue.Obj ?: error("Missing seller-property contract")
            require(envelope.duplicateKeys.isEmpty() &&
                (envelope.members["sellerPropertyVersion"] as? JsonValue.Num)?.raw == "2" &&
                (envelope.members["sellerAssessmentPolicy"] as? JsonValue.Str)?.value == SwiggySellerAssessment.batchPolicy(expectedSellerProperties) &&
                envelope.members["results"] === results && results.items.size == expectedSellerProperties.size)
            results.items.forEachIndexed { index, result ->
                val row = result as? JsonValue.Obj ?: error("Missing seller-property receipt")
                require(row.duplicateKeys.isEmpty())
                val raw = row.members["sellerProperties"] ?: error("Missing seller-property receipt")
                val parsed = when (raw) {
                    JsonValue.Null -> null
                    else -> SellerPropertyRequirement.fromPayload(raw)
                }
                require(parsed == expectedSellerProperties[index]) { "Changed seller-property receipt" }
            }
        }
        if (expectedQuantities != null) {
            val envelope = root as? JsonValue.Obj ?: error("Missing quantity contract")
            require(envelope.duplicateKeys.isEmpty() && envelope.members["results"] === results &&
                envelope.members["quantityRoleVersion"] == JsonValue.Num("1") && results.items.size == expectedQuantities.size)
            results.items.forEachIndexed { i, value ->
                val row = value as? JsonValue.Obj ?: error("Missing quantity row")
                val expected = expectedQuantities[i]
                require(row.duplicateKeys.isEmpty() && if (expected == null) row.members["quantityRequirement"] == JsonValue.Null
                    else expected.matchesPayload(row.members["quantityRequirement"]))
            }
        }
        val decoded = reconcileCatalogueVetoes(results.items.mapIndexed { index, value ->
            val row = decodeRecommendations(value, expectedSellerProperties?.getOrNull(index), expectedQuantities?.getOrNull(index),
                sellerFactsRequested = expectMerchandiseEvidence && (root as? JsonValue.Obj)?.duplicateKeys?.isEmpty() == true,
                checkoutDisabledProjection = checkoutDisabledProjection)
            if (!expectMerchandiseEvidence) row else row.copy(
                heldOnlySearchQuery = if ((root as? JsonValue.Obj)?.duplicateKeys?.isEmpty() == true)
                    heldOnlySearchQuery(value) else null,
                clearedLiteralName = (value as? JsonValue.Obj)?.takeIf { it.duplicateKeys.isEmpty() }?.members
                    ?.get("catalogueNameCheck")?.let { raw ->
                        val check = raw as? JsonValue.Obj ?: return@let null
                        val m = check.members
                        (m["literal"] as? JsonValue.Str)?.value?.takeIf { literal -> row.query != null &&
                            check.duplicateKeys.isEmpty() && m.keys == setOf("version", "query", "literal", "status") &&
                            m["version"] == JsonValue.Num("1") && m["query"] == JsonValue.Str(row.query) &&
                            m["status"] == JsonValue.Str("clear") && literal.length in 1..160 }
                    },
                candidates = row.candidates.map { it.copy(merchandiseEvidenceRequested = true) },
                suggested = row.suggested?.copy(merchandiseEvidenceRequested = true))
        })
        if (expectedBrands != null) {
            val all = decoded.flatMap { it.candidates + listOfNotNull(it.suggested) }.groupBy { it.spinId to it.skuId }
            decoded.forEachIndexed { i, row -> expectedBrands[i]?.let { expected ->
                for (offer in row.candidates + listOfNotNull(row.suggested))
                    require(all.getValue(offer.spinId to offer.skuId).all { other ->
                        other.catalogueBrand?.let { it.spinId == other.spinId && it.skuId == other.skuId &&
                            it.source == "search_variation" && sameCatalogueMaker(it.name, expected) } == true
                    }) { "Changed catalogue maker evidence" }
            } }
        }
        val envelope = root as? JsonValue.Obj
        return if (!expectMerchandiseEvidence || !checkoutDisabledProjection || !BuildConfig.DEBUG ||
            BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED || !BuildConfig.BETA_NAMED_METRIC_PREVIEW ||
            !BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW || expectedSellerProperties != null || expectedQuantities != null ||
            expectedBrands != null || expectedIngredientPredicates != null || envelope == null ||
            envelope.duplicateKeys.isNotEmpty() || envelope.members.keys.any {
                it !in setOf("results","merchandiseEvidenceVersion","historyOrdersInspected","historyRequestsShared","maxConcurrentMcpReads")
            }) decoded else decoded.mapIndexed { i, row ->
                row.copy(previewShelfRank = PreviewShelfRank.read(results.items[i], row),
                    subsetRank = PreviewShelfRank.read(results.items[i], row, eligibleSubset = true))
            }
    }

    // Do not remove punctuation, accents or product words. ASCII case folding
    // is intentionally no more permissive than the backend.
    private fun sameCatalogueMaker(a: String, b: String): Boolean {
        fun key(name: String) = name.trim().split(Regex("[ \\t]+")).joinToString(" ").map {
            if (it in 'A'..'Z') it.lowercaseChar() else it
        }.joinToString("")
        return key(a) == key(b)
    }

    private fun hasRecommendationWarning(root: JsonValue?, expected: String): Boolean =
        firstArray(root, "warnings")?.items?.any { (it as? JsonValue.Str)?.value == expected } == true

    private fun heldOnlySearchQuery(value: JsonValue): String? {
        val row = value as? JsonValue.Obj ?: return null
        val m = row.members
        if (row.duplicateKeys.isNotEmpty() || m["candidates"] != JsonValue.Arr(emptyList()) ||
            m["suggested"] != JsonValue.Null || m["requiresConfirmation"] != JsonValue.Bool(true)) return null
        // Unknown response shapes (including alternate offer fields) and outages are not an empty slot.
        if (m.keys.any { it !in setOf("query", "candidates", "suggested", "requiresConfirmation", "warnings",
                "ingredientPredicates", "requiredBrand", "sellerProperties", "quantityRequirement", "catalogueNameCheck") }) return null
        val warnings = (m["warnings"] as? JsonValue.Arr)?.items ?: return null
        if (warnings.any { it !is JsonValue.Str || it.value !in setOf("catalogue_match_unverified", "search_query_broadened") }) return null
        return (m["query"] as? JsonValue.Str)?.value?.takeIf(String::isNotBlank)
    }

    internal fun parseRecommendationsValue(root: JsonValue?): Recommendations =
        reconcileCatalogueVetoes(listOf(decodeRecommendations(root))).single()

    // A preferred copy or a second query can repeat the same SKU with a looser
    // or missing limit. A previously observed veto cannot be erased by list order.
    internal fun reconcileCatalogueVetoes(inputRows: List<Recommendations>): List<Recommendations> {
        // One server witness covers one batch only; don't spend it across independent search windows.
        val rows = if (inputRows.size <= SWIGGY_RECOMMENDATION_BATCH_SIZE || inputRows.none { it.clearedLiteralName != null }) inputRows
            else inputRows.map { if (it.clearedLiteralName == null) it else it.copy(clearedLiteralName = null) }
        val observations = rows.flatMap { it.candidates + listOfNotNull(it.suggested) }
        // A second description may reveal that the matching product words refer
        // to intended contents of empty hardware. Keep it across query/batch boundaries.
        val vesselRoles = observations.filter { !it.skuId.isNullOrBlank() }.mapNotNull { candidate ->
            sellerVesselRole(candidate)?.let { (candidate.spinId to candidate.skuId) to it }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, roles) -> roles.distinct().singleOrNull() ?: "conflict" }
        // A second query cannot launder a clean copy of a SKU when another
        // observation carries invalid or conflicting variation evidence.
        val bySku = observations.filter { !it.skuId.isNullOrBlank() }.groupBy { it.spinId to it.skuId }
        val conflictingPrices = bySku.filterValues { group ->
            group.map { it.catalogueUnitPrice }.distinct().size > 1
        }.keys
        val conflictingRates = bySku.filterValues { group -> group.any { it.explicitUnitRate != group.first().explicitUnitRate } }.keys
        // Either reused identifier (including a preferred copy without the proof) vetoes only this new evidence.
        val conflictingDeclarations = if (observations.none { it.saleDeclaration != null }) emptySet() else
            (observations.groupBy { it.spinId }.values + observations.groupBy { it.skuId }.values)
            .filter { group -> group.any { it.saleDeclaration != group.first().saleDeclaration ||
                it.saleDeclaration?.matches(it) == false } }
            .flatMap { group -> group.map { it.spinId to it.skuId } }.toSet()
        val conflictingSellerFacts = if (observations.none { it.catalogueSellerFact != null }) emptySet() else
            (observations.groupBy { it.spinId }.values + observations.groupBy { it.skuId }.values)
                .filter { group ->
                    group.any { it.catalogueSellerFact != null } && group.any {
                        val first = group.first()
                        it.spinId != first.spinId || it.skuId != first.skuId ||
                            it.catalogueSellerFact != first.catalogueSellerFact ||
                            it.cataloguePurchaseLimit != first.cataloguePurchaseLimit ||
                            !it.merchandiseEvidenceRequested || it.catalogueUnitPrice?.belongsTo(it) != true ||
                            it.cataloguePurchaseLimitInvalid
                    }
                }.flatMap { group -> group.map { it.spinId to it.skuId } }.toSet()
        val conflictingListingIdentities = if (observations.none {
                it.catalogueListingIdentity != null || it.catalogueListingIdentityInvalid
            }) emptySet() else
            (observations.groupBy { it.spinId }.values + observations.groupBy { it.skuId }.values)
                .filter { group ->
                    group.any { it.catalogueListingIdentity != null || it.catalogueListingIdentityInvalid } && group.any {
                        val first = group.first()
                        val identity = it.catalogueListingIdentity
                        it.catalogueListingIdentityInvalid || first.catalogueListingIdentityInvalid ||
                            identity != first.catalogueListingIdentity ||
                            it.catalogueSellerFact != first.catalogueSellerFact ||
                            it.spinId != first.spinId || it.skuId != first.skuId ||
                            identity != null && (identity.sellerFact != it.catalogueSellerFact ||
                                identity.spinId != it.spinId || identity.skuId != it.skuId) ||
                            !it.merchandiseEvidenceRequested || it.catalogueUnitPrice?.belongsTo(it) != true
                    }
                }.flatMap { group -> group.map { it.spinId to it.skuId } }.toSet()
        val uncertainMakers = bySku.filterValues { group -> group.any { it.catalogueBrandUncertain } ||
            group.map { it.catalogueBrand }.distinct().size > 1 }.keys
        val sellerPropertyConflicts = bySku.mapValues { (_, group) ->
                group.any { it.catalogueIngredientsInvalid } ||
                    group.mapNotNull { it.catalogueIngredients?.identityKey() }.distinct().size > 1 ||
                    group.map { listOf(it.label, it.variant, it.subtitle) }.distinct().size > 1
            }
        val sizeConflicts = bySku.filterValues { group -> group.size > 1 &&
            (group.any { it.catalogueQuantityIssue() != null || swiggyCatalogueQuantityConflict(it) } ||
                group.mapNotNull { it.catalogueQuantityIdentityKey() }.distinct().size > 1 ||
                group.any { it.variant?.let(::parseSingleOuterNetSize) != null } &&
                group.map { Triple(it.label, it.variant, it.catalogueQuantityIdentityKey()) }.distinct().size > 1)
        }.keys
        val evidence = observations
            .filter { it.cataloguePurchaseLimit != null || it.cataloguePurchaseLimitInvalid }
            .groupBy { it.spinId to it.skuId }
            .mapValues { (_, group) -> group.any { it.cataloguePurchaseLimitInvalid } to
                group.mapNotNull { it.cataloguePurchaseLimit }.minByOrNull { it.maxUnits } }
        if (evidence.isEmpty() && vesselRoles.isEmpty() && sellerPropertyConflicts.values.none { it } && sizeConflicts.isEmpty() && uncertainMakers.isEmpty() && conflictingPrices.isEmpty() && conflictingRates.isEmpty() && conflictingDeclarations.isEmpty() &&
            observations.none { it.catalogueSellerFact != null || it.catalogueListingIdentity != null || it.catalogueListingIdentityInvalid }) return rows
        fun listingAuthority(candidate: RecommendationCandidate, fact: String?): CatalogueListingIdentityRead {
            val supplied = candidate.catalogueListingIdentity
            val conflict = (candidate.spinId to candidate.skuId) in conflictingListingIdentities
            val retained = supplied?.takeIf {
                fact != null && !candidate.catalogueListingIdentityInvalid && !conflict &&
                    it.sellerFact == fact && it.spinId == candidate.spinId && it.skuId == candidate.skuId &&
                    candidate.merchandiseEvidenceRequested && candidate.catalogueUnitPrice?.belongsTo(candidate) == true
            }
            // A supplied title that cannot stay with the retained fact is not an old omission.
            val invalid = candidate.catalogueListingIdentityInvalid || conflict || supplied != null && retained == null
            return CatalogueListingIdentityRead(retained, invalid)
        }
        fun bound(candidate: RecommendationCandidate): RecommendationCandidate {
            val id = candidate.spinId to candidate.skuId
            val observation = evidence[id]
            val sellerConflict = sellerPropertyConflicts[id] == true
            val fact = candidate.catalogueSellerFact?.takeIf {
                isSwiggySellerFactToken(it) && id !in conflictingSellerFacts && id !in conflictingPrices &&
                    id !in sizeConflicts && !sellerConflict && id !in uncertainMakers && id !in vesselRoles &&
                    candidate.merchandiseEvidenceRequested && candidate.catalogueUnitPrice?.belongsTo(candidate) == true &&
                    sellerFactIdentifier.matches(candidate.spinId) && candidate.skuId?.let(sellerFactIdentifier::matches) == true
            }
            val authority = listingAuthority(candidate, fact)
            if (observation == null && id !in vesselRoles && !sellerConflict && id !in sizeConflicts && id !in uncertainMakers && id !in conflictingPrices && id !in conflictingRates && id !in conflictingDeclarations)
                return if (fact == candidate.catalogueSellerFact && authority.identity == candidate.catalogueListingIdentity &&
                    authority.invalid == candidate.catalogueListingIdentityInvalid) candidate
                else candidate.copy(catalogueSellerFact = fact, catalogueListingIdentity = authority.identity,
                    catalogueListingIdentityInvalid = authority.invalid)
            return candidate.copy(cataloguePurchaseLimit = observation?.second,
                catalogueUnitPrice = candidate.catalogueUnitPrice?.takeUnless { id in conflictingPrices || id in sizeConflicts || sellerConflict },
                explicitUnitRate = candidate.explicitUnitRate?.takeUnless { id in conflictingRates || id in conflictingPrices || id in sizeConflicts || sellerConflict },
                catalogueSellerFact = fact,
                catalogueListingIdentity = authority.identity,
                catalogueListingIdentityInvalid = authority.invalid,
                saleDeclaration = candidate.saleDeclaration?.takeUnless { id in conflictingDeclarations || sellerConflict ||
                    id in sizeConflicts || id in uncertainMakers || id in conflictingPrices },
                catalogueBrandUncertain = candidate.catalogueBrandUncertain || id in uncertainMakers,
                catalogueQuantityInvalid = candidate.catalogueQuantityInvalid || id in sizeConflicts,
                cataloguePurchaseLimitInvalid = observation?.first == true, catalogueVesselRole = vesselRoles[id],
                catalogueIngredientsInvalid = candidate.catalogueIngredientsInvalid || sellerConflict)
        }
        return rows.map { it.copy(candidates = it.candidates.map(::bound), suggested = it.suggested?.let(::bound)) }
    }

    private fun decodeRecommendations(
        root: JsonValue?,
        requiredSellerAssessment: SellerPropertyRequirement? = null,
        requiredQuantity: SwiggyQuantityRequirement? = null,
        sellerFactsRequested: Boolean = false,
        checkoutDisabledProjection: Boolean = false,
    ): Recommendations {
        val sellerFactsAllowed = sellerFactsRequested && (root as? JsonValue.Obj)?.let {
            it.duplicateKeys.isEmpty() && it.members["candidates"] is JsonValue.Arr &&
                listOf("recommendations", "items", "results", "recommended", "default", "primaryCandidate").none { alias ->
                    alias in it.members
                }
        } == true
        if (requiredSellerAssessment != null || requiredQuantity != null) {
            val strictRoot = root as? JsonValue.Obj ?: error("Missing seller-assessed recommendation row")
            require(strictRoot.duplicateKeys.isEmpty())
            require(listOf("recommendations", "items", "results").none { it in strictRoot.members })
            val strictArray = strictRoot.members["candidates"] as? JsonValue.Arr
                ?: error("Missing seller-assessed candidate list")
            val strictCandidates = strictArray.items.mapIndexed { index, item ->
                val candidate = item as? JsonValue.Obj ?: error("Malformed seller-assessed candidate")
                parseRecommendationCandidate(candidate, index, requiredSellerAssessment, requiredQuantity, sellerFactsAllowed,
                    checkoutDisabledProjection)
            }
            require(listOf("recommended", "default", "primaryCandidate").none { it in strictRoot.members })
            val strictSuggested = when (val raw = strictRoot.members["suggested"]) {
                null, JsonValue.Null -> null
                is JsonValue.Obj -> {
                    val suggestion = parseRecommendationCandidate(raw, -1, requiredSellerAssessment, requiredQuantity, sellerFactsAllowed,
                        checkoutDisabledProjection)
                    // A receipt has reference identity. Share it only for an exact repeat of
                    // one unique SKU, after independently validating both complete packets.
                    val index = strictCandidates.indices.singleOrNull { strictCandidates[it].skuId == suggestion.skuId }
                    if (index != null && strictArray.items[index] == raw &&
                        strictCandidates[index].copy(sellerAssessment = suggestion.sellerAssessment,
                            quantityAssessment = suggestion.quantityAssessment) == suggestion)
                        strictCandidates[index] else suggestion
                }
                else -> error("Malformed seller-assessed suggestion")
            } ?: strictCandidates.firstOrNull { it.suggested }
            val confirmationValue = findField(strictRoot, "requiresConfirmation", "requires_confirmation", "confirmationRequired")
            return Recommendations(
                candidates = strictCandidates,
                suggested = strictSuggested,
                requiresConfirmation = confirmationValue == null || isTruthy(
                    strictRoot, "requiresConfirmation", "requires_confirmation", "confirmationRequired"),
                query = firstString(strictRoot, "query"),
                usualProductUnavailable = hasRecommendationWarning(strictRoot, "usual_product_unavailable"),
                catalogueMatchUnverified = hasRecommendationWarning(strictRoot, "catalogue_match_unverified"),
                searchProductsUnavailable = hasRecommendationWarning(strictRoot, "search_products_unavailable"),
                fromSellerReply = true,
            )
        }
        val array = firstArray(root, "candidates", "recommendations", "items", "results")
            ?: JsonValue.Arr(emptyList())
        val candidates = array.items.mapIndexedNotNull { index, value ->
            when (value) {
                is JsonValue.Obj -> {
                    val spinId = firstString(value, "spinId", "spin_id", "id", "productId", "product_id")
                    val label = firstString(value, "label", "name", "title", "productName", "product_name")
                    if (spinId.isNullOrBlank() || label.isNullOrBlank()) null
                    else parseRecommendationCandidate(value, index, sellerFactsAllowed = sellerFactsAllowed,
                        checkoutDisabledProjection = checkoutDisabledProjection)
                }
                else -> null
            }
        }
        val suggested = firstObject(root, "suggested", "recommended", "default", "primaryCandidate")?.let {
            val spinId = firstString(it, "spinId", "spin_id", "id", "productId", "product_id")
            val label = firstString(it, "label", "name", "title", "productName", "product_name")
            if (spinId.isNullOrBlank() || label.isNullOrBlank()) null
            else parseRecommendationCandidate(it, -1, sellerFactsAllowed = sellerFactsAllowed,
                checkoutDisabledProjection = checkoutDisabledProjection)
        } ?: candidates.firstOrNull { it.suggested }
        val confirmationValue = findField(
            root,
            "requiresConfirmation",
            "requires_confirmation",
            "confirmationRequired",
        )
        return Recommendations(
            candidates = candidates,
            suggested = suggested,
            requiresConfirmation = confirmationValue == null || isTruthy(
                root,
                "requiresConfirmation",
                "requires_confirmation",
                "confirmationRequired",
            ),
            query = firstString(root, "query"),
            usualProductUnavailable = hasRecommendationWarning(root, "usual_product_unavailable"),
            catalogueMatchUnverified = hasRecommendationWarning(root, "catalogue_match_unverified"),
            searchProductsUnavailable = hasRecommendationWarning(root, "search_products_unavailable"),
            fromSellerReply = true,
        )
    }

    internal fun parseCartPlan(body: String): CartPlan {
        val envelope = JsonParser(body.trim()).parseStrict() as? JsonValue.Obj
            ?: error("Invalid cart plan response")
        return parseCartPlan(envelope)
    }

    internal fun parseCartPlan(envelope: JsonValue.Obj): CartPlan {
        val changeKeys = arrayOf("changes", "cartChanges", "cart_changes", "operations")
        val root = if ("data" in envelope.members) {
            require(envelope.members.keys.none { it in changeKeys || it in setOf(
                "confirmationToken", "confirmation_token", "token", "confirmationPayload", "existingItems", "existing_items",
                "proposedItems", "reviewBasis", "cartMutationEnabled", "cart_mutation_enabled", "mutationEnabled",
            ) }) { "Conflicting cart plan envelopes" }
            envelope.members["data"] as? JsonValue.Obj ?: error("Invalid cart plan envelope")
        } else envelope
        val snapshot = parseCartPlanSnapshot(root)
        val proof = if (snapshot != null) directCartPlanString(root,"confirmationToken","confirmation_token","token")
            else firstString(root,"confirmationToken","confirmation_token","token")
        require("confirmationPayload" !in root.members || (snapshot != null && proof != null))
        val receipt = proof?.let { CartReceiptWire.join(it,directCartPlanString(root,"confirmationPayload")) }
        val array = if (snapshot != null) {
            directCartPlanField(root, *changeKeys) as? JsonValue.Arr ?: error("Invalid cart plan changes")
        } else firstArray(root, *changeKeys) ?: JsonValue.Arr(emptyList())
        val changes = array.items.mapIndexed { index, value ->
            if (snapshot != null) require(value is JsonValue.Obj) { "Invalid cart plan change" }
            when (value) {
                is JsonValue.Obj -> if (snapshot == null) parseCartPlanChange(value, index)
                    else CartPlanChange(
                        spinId = cartSnapshotId(directCartPlanField(value, "spinId", "spin_id", "productId", "product_id")),
                        kind = directCartPlanString(value, "kind", "type", "action", "operation") ?: "change",
                        displayName = normalizeLabel(directCartPlanString(value,
                            "displayName", "display_name", "label", "name", "title", "item")
                            ?: directCartPlanString(value, "description") ?: "Change ${index + 1}"),
                        fromQuantity = cartSnapshotQuantity(directCartPlanField(value,
                            "fromQuantity", "from_quantity", "quantityBefore", "quantity_before"), allowZero = true),
                        toQuantity = cartSnapshotQuantity(directCartPlanField(value,
                            "toQuantity", "to_quantity", "quantityAfter", "quantity_after", "quantity"), allowZero = true),
                        description = directCartPlanString(value, "description", "details", "notes"),
                    )
                is JsonValue.Str -> CartPlanChange(
                    kind = "note",
                    displayName = normalizeLabel(value.value),
                    description = normalizeLabel(value.value)
                )
                else -> CartPlanChange(
                    kind = "note",
                    displayName = "Change ${index + 1}",
                    description = "Change ${index + 1}"
                )
            }
        }
        return CartPlan(
            changes = changes,
            existingItemCount = snapshot?.existingItems?.size ?: firstArray(root, "existingItems", "existing_items")?.items?.size,
            confirmationToken = receipt,
            cartMutationEnabled = if (snapshot != null) {
                optionalDirectCartPlanField(root, "cartMutationEnabled", "cart_mutation_enabled", "mutationEnabled")?.let {
                    (it as? JsonValue.Bool)?.value ?: error("Invalid cart mutation flag")
                } ?: false
            } else isTruthy(root, "cartMutationEnabled", "cart_mutation_enabled", "mutationEnabled"),
            message = if (snapshot != null) directCartPlanString(root, "message", "statusMessage", "status_message")
                else firstString(root, "message", "statusMessage", "status_message"),
            snapshot = snapshot,
        )
    }

    private fun directCartPlanField(root: JsonValue.Obj, vararg keys: String): JsonValue =
        optionalDirectCartPlanField(root, *keys) ?: error("Missing cart plan field")

    private fun optionalDirectCartPlanField(root: JsonValue.Obj, vararg keys: String): JsonValue? {
        val present = keys.filter { it in root.members }
        require(present.size <= 1) { "Ambiguous cart plan field" }
        return present.singleOrNull()?.let { root.members.getValue(it) }
    }

    private fun directCartPlanString(root: JsonValue.Obj, vararg keys: String): String? {
        val value = optionalDirectCartPlanField(root, *keys) ?: return null
        return (value as? JsonValue.Str)?.value ?: error("Invalid cart plan text")
    }

    /** Decode one complete server snapshot; malformed evidence never downgrades to legacy. */
    private fun parseCartPlanSnapshot(root: JsonValue.Obj): CartPlanSnapshot? {
        if ("proposedItems" !in root.members && "reviewBasis" !in root.members) return null
        val basis = if ("reviewBasis" in root.members) cartReviewBasis(root.members["reviewBasis"]) else null
        return CartPlanSnapshot(
            cartSnapshotItems(directCartPlanField(root, "existingItems", "existing_items")),
            cartSnapshotItems(directCartPlanField(root, "proposedItems")), basis,
        )
    }

    internal fun parseCartReviewSnapshot(body: String): CartReviewSnapshot {
        val root = JsonParser(body.trim()).parseStrict() as? JsonValue.Obj ?: error("Invalid cart review snapshot")
        require(root.members.keys == setOf("existingItems", "reviewBasis")) { "Invalid cart review fields" }
        val items = root.members["existingItems"] as? JsonValue.Arr ?: error("Invalid cart review items")
        require(items.items.all { item -> item is JsonValue.Obj &&
            item.members.keys.all { it in setOf("spinId", "skuId", "quantity") }
        }) { "Invalid cart review item fields" }
        return CartReviewSnapshot(cartSnapshotItems(items), cartReviewBasis(root.members["reviewBasis"]))
    }

    private fun cartReviewBasis(value: JsonValue?): String {
        val basis = (value as? JsonValue.Str)?.value
        require(basis != null && Regex("cart-basis-v1:[0-9a-f]{64}").matches(basis)) { "Invalid cart review basis" }
        return basis
    }

    internal fun cartSnapshotItems(value: JsonValue?): List<CartPlanItem> {
        val array = value as? JsonValue.Arr ?: error("Incomplete cart snapshot")
        val rows = array.items.map { item ->
            val row = item as? JsonValue.Obj ?: error("Invalid cart snapshot item")
            require(row.members.keys.all { it in setOf("spinId", "skuId", "quantity", "providerManagedFree") }) {
                "Unknown cart snapshot fields"
            }
            if ("providerManagedFree" in row.members) require(row.members["providerManagedFree"] == JsonValue.Bool(true))
            CartPlanItem(
                spinId = cartSnapshotId(row.members["spinId"]),
                quantity = cartSnapshotQuantity(row.members["quantity"]),
                skuId = if ("skuId" in row.members) cartSnapshotId(row.members["skuId"]) else null,
            )
        }
        require(rows.map { it.spinId }.distinct().size == rows.size) { "Duplicate cart snapshot item" }
        return java.util.Collections.unmodifiableList(rows)
    }

    private fun cartSnapshotId(value: JsonValue?): String {
        val id = (value as? JsonValue.Str)?.value
        require(id != null && id.isNotBlank() && id == id.trim()) { "Invalid cart snapshot identity" }
        return id
    }

    private fun cartSnapshotQuantity(value: JsonValue?, allowZero: Boolean = false): Int {
        val raw = (value as? JsonValue.Num)?.raw
        val quantity = raw?.takeIf { it.matches(Regex("0|[1-9][0-9]*")) }?.toIntOrNull()
        // Match the backend's existing checkout/readback contract; user edits
        // remain subject to the separate, stricter 20-unit planning limit.
        require(quantity != null && quantity in (if (allowZero) 0 else 1)..100) { "Invalid cart snapshot quantity" }
        return quantity
    }

    internal fun parseApplyResult(body: String): ApplyResult {
        val root = parseRoot(body)
        return ApplyResult(
            verified = isTruthy(root, "verified", "applied", "success", "cartVerified", "cart_verified"),
            message = firstString(root, "message", "statusMessage", "status_message"),
            reconnectRequired = containsReconnectRequired(root),
            persistenceVerified = (root as? JsonValue.Obj)?.members?.get("persistenceVerified") == JsonValue.Bool(true),
        )
    }

    internal fun normalizeLabel(value: String): String {
        return value
            .replace(Regex("\\s+"), " ")
            .replace(Regex("\\s*,\\s*"), ", ")
            .trim()
    }

    private fun provideClient(retryOnConnectionFailure: Boolean): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(retryOnConnectionFailure)
            .followRedirects(false)
            .followSslRedirects(false)

        return builder.build()
    }

    private fun <T> executeJsonRequest(
        context: Context,
        method: String,
        path: String,
        body: String? = null,
        callback: SwiggyCallback<T>,
        parser: (String) -> T,
        timeoutSeconds: Long? = null,
        postWire: ProfiledPost? = null,
        editHintInstruction: String? = null,
        learningBasket: String? = null,
        acceptProof: ((T,String?)->Unit)? = null,
    ) {
        require((postWire != null) == (path == "/swiggy/intent" || path == "/swiggy/recommendations/batch"))
        require(postWire == null || (method == "POST" && body == null && path == postWire.path))
        val backendBaseUrl = try {
            AppConfig.backendBaseUrl
        } catch (_: BackendConfigurationUnavailableException) {
            callback(SwiggyMcpResult.Failure(userMessage =
                "This Beta build could not connect to its service. Please update the app. Nothing was sent."))
            return
        }
        val installationToken = runCatching {
            SwiggyInstallationIdentity.installationToken(context)
        }.getOrElse {
            callback(
                SwiggyMcpResult.Failure(
                    userMessage = "Beta could not open secure storage for the Swiggy connection.",
                )
            )
            return
        }
        val requestHost = shopperReviewBaseUrl(backendBaseUrl, path, BuildConfig.BETA_OPEN_TEST_SHOPPER)
        val requestBuilder = Request.Builder()
            .url("$requestHost$path")
            .header(HEADER_BACKEND_KEY, AppConfig.backendApiKey)
            .header(HEADER_INSTALLATION_TOKEN, installationToken)
        if (method == "POST" && path in setOf(StandardCartReceipt.PATH,STANDARD_REVISE,"/swiggy/cart/plan")) {
            requestBuilder.header(CartReceiptWire.HEADER, CartReceiptWire.MODE)
        }
        if(method=="POST" && path in setOf(StandardCartReceipt.PATH,STANDARD_REVISE)){
            requestBuilder.header("X-Beta-Review-Edits","v1")
            if(learningBasket!=null && BasketEvent.uuid4(learningBasket) && BasketLearning.enabled(context)) {
                requestBuilder.header("X-Beta-Learning-Basket",learningBasket)
                requestBuilder.header("X-Beta-Learning-Consent","1")
            }
        }
        if (StandardServerReview.canRequestSuggestions(method, path, BuildConfig.BETA_STANDARD_SERVER_REVIEW)) {
            requestBuilder.header(StandardServerReview.OPTIONS_HEADER, StandardServerReview.ORDINARY_SUGGESTIONS)
        }
        if (editHintInstruction != null) {
            require(path == "/swiggy/intent" && postWire is IntentPreparationWire)
            requestBuilder.header("X-Beta-Intent-Edit-Hints", "1")
        }

        val request = postWire?.applyTo(requestBuilder)?.build() ?: when (method) {
            "POST" -> requestBuilder
                .post((body ?: JSONObject().toString()).toRequestBody(jsonMediaType))
                .build()
            "PUT" -> requestBuilder.put(requireNotNull(body).toRequestBody(jsonMediaType)).build()
            "DELETE" -> requestBuilder.delete().build()
            else -> requestBuilder.build()
        }

        // Intent inference is read-only but billable; never replay it automatically.
        val baseClient = if (permitsConnectionRetry(path)) safeRequestClient else cartMutationClient
        val requestClient = timeoutSeconds?.let { seconds ->
            baseClient.newBuilder().readTimeout(seconds, TimeUnit.SECONDS).build()
        } ?: baseClient
        val call = requestClient.newCall(request)
        timeoutSeconds?.let { call.timeout().timeout(it, TimeUnit.SECONDS) }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                callback(SwiggyMcpResult.Failure(userMessage = swiggyNetworkFailureMessage(path)))
            }

            override fun onResponse(call: Call, response: Response) {
                // Consume/read failures must also reach the owner, especially after an apply.
                // Keep the owner's callback outside parser catches to prevent double delivery.
                val proof=if(acceptProof!=null) response.headers.values("X-Beta-Review-Proof").singleOrNull() else null
                val result=readSwiggyHttpResponse(path, response, editHintInstruction, parser)
                if(result is SwiggyMcpResult.Success)acceptProof?.invoke(result.value,proof)
                callback(result)
            }
        })
    }

    internal fun <T> readSwiggyHttpResponse(
        path: String,
        response: Response,
        parser: (String) -> T,
    ): SwiggyMcpResult<T> = readSwiggyHttpResponse(path, response, null, parser)

    private fun <T> readSwiggyHttpResponse(
        path: String,
        response: Response,
        editHintInstruction: String?,
        parser: (String) -> T,
    ): SwiggyMcpResult<T> = response.use {
        val body = try {
            if (path in setOf(ShopperPreviewSession.PATH,StandardServerReview.PATH,StandardCartReceipt.PATH,STANDARD_REVISE,"/swiggy/basket/learning")) {
                // Bound bytes before decoding, including unsuccessful and chunked replies.
                val source = it.body?.source() ?: throw IOException("Missing review")
                if (source.request(StandardServerReview.MAX_BYTES + 1L)) throw IOException("Oversized review")
                source.readUtf8()
            } else it.body?.string().orEmpty()
        } catch (_: IOException) {
            return SwiggyMcpResult.Failure(userMessage = swiggyNetworkFailureMessage(path))
        }
        if (!it.isSuccessful) {
            return SwiggyMcpResult.Failure(
                userMessage = swiggyUserMessageForHttpCode(path, it.code, body),
                httpCode = it.code,
                reconnectRequired = swiggyReconnectRequired(body),
                retryable = swiggyRetryable(path, it.code),
                orderNotSubmitted = checkoutOrderNotSubmittedFlag(path, it.code, body),
                intentNeedsReview = path == "/swiggy/intent" && it.code == 422,
                intentEditRanges = if (path == "/swiggy/intent" && it.code == 422 && editHintInstruction != null)
                    GroceryIntentEditHints.fromRejection(editHintInstruction, body).map { q -> q.startUtf16 until q.endUtf16 }
                    else emptyList(),
                intentUnavailable = path == "/swiggy/intent" && it.code == 404 &&
                    swiggyHttpErrorReason(body) in setOf("intent_unavailable", "intent_version_unavailable"),
                cartPlanUnchanged = isCartPlanUnchanged(path, it.code, body),
            )
        }
        val parsed = try {
            parser(body)
        } catch (hold: GroceryLocalEditHold) {
            return SwiggyMcpResult.Failure(userMessage = "Beta needs help with your wording.",
                intentNeedsReview = path == "/swiggy/intent",
                // Only a validated local parser can throw this typed offset-only hold.
                // Remote 422 hints remain separately negotiated above.
                intentEditRanges = if (path == "/swiggy/intent") hold.ranges else emptyList(),
                intentReadBackRanges = if (path == "/swiggy/intent") hold.readBackRanges else emptyList())
        } catch (_: Exception) {
            return SwiggyMcpResult.Failure(intentNeedsReview = path == "/swiggy/intent", userMessage = if (path.startsWith("/swiggy/checkout/")) {
                "Beta could not read the order result. Check the existing attempt; do not place or pay again."
            } else if (isCartMutationPath(path)) {
                "Swiggy may have changed the cart, but Beta could not read the result. Open Swiggy and review the cart before trying again."
            } else {
                "Swiggy backend returned an unreadable response."
            })
        }
        SwiggyMcpResult.Success(parsed)
    }

    internal fun describeAddressSchema(body: String): String {
        val root = parseRoot(body)
        val rootKeys = (root as? JsonValue.Obj)?.members?.keys.orEmpty().take(12)
        val addressArray = firstArray(root, "addresses", "items", "results")
        val firstAddressKeys = (addressArray?.items?.firstOrNull() as? JsonValue.Obj)
            ?.members
            ?.keys
            .orEmpty()
            .take(16)
        return "rootKeys=${rootKeys.joinToString("|")} addressEntries=${addressArray?.items?.size ?: -1} firstAddressKeys=${firstAddressKeys.joinToString("|")}"
    }

    internal fun swiggyNetworkFailureMessage(path: String): String {
        if (path in setOf("/swiggy/checkout/place", "/swiggy/checkout/status"))
            return "The order outcome is not confirmed. Check the existing attempt; do not place or pay again."
        return if (path == "/swiggy/cart/apply") {
            "Swiggy may have changed the cart, but Beta lost the connection before it could verify it. Please open Swiggy and review the cart before trying again."
        } else {
            "Unable to reach Swiggy backend right now."
        }
    }

    internal fun isCartMutationPath(path: String): Boolean = path in setOf(
        "/swiggy/cart/apply", "/swiggy/checkout/place", "/swiggy/checkout/status")

    // Recommendation batches can contain paid assessment work. A transport
    // retry cannot know whether the first request already consumed its quota.
    internal fun permitsConnectionRetry(path: String): Boolean =
        !isCartMutationPath(path) && path !in setOf("/swiggy/intent", "/swiggy/recommendations/batch",
            "/swiggy/basket/review", ShopperPreviewSession.PATH, StandardServerReview.PATH, StandardCartReceipt.PATH, STANDARD_REVISE, "/swiggy/basket/learning")

    internal fun swiggyHttpErrorReason(body: String): String? {
        val root = parseRoot(body)
        return firstString(root, "reason")
            ?: firstObject(root, "detail")?.let { detail ->
                firstString(detail, "reason", "error", "message", "detail")
            }
    }

    private fun isCartPlanUnchanged(path: String, code: Int, body: String): Boolean {
        if (path != "/swiggy/cart/plan" || code != 409) return false
        val envelope = runCatching { JsonParser(body).parseStrict() }.getOrNull() as? JsonValue.Obj ?: return false
        val root = if ("detail" in envelope.members) {
            if ("reason" in envelope.members) return false
            envelope.members["detail"] as? JsonValue.Obj ?: return false
        } else envelope
        return root.members["reason"] == JsonValue.Str("cart_no_changes") && !containsReconnectRequired(envelope)
    }

    internal fun swiggyReconnectRequired(body: String): Boolean {
        return containsReconnectRequired(parseRoot(body))
    }

    internal fun swiggyRetryable(path: String, code: Int): Boolean {
        if (path == ShopperPreviewSession.PATH) return false
        return when {
            code == 429 -> !isCartMutationPath(path)
            code in 500..599 -> !isCartMutationPath(path)
            else -> false
        }
    }

    internal fun swiggyUserMessageForHttpCode(path: String, code: Int, body: String): String {
        val reason = swiggyHttpErrorReason(body)
        if (path == ShopperPreviewSession.PATH && code == 404)
            return "AI preview is not active on this phone. Find your tester code in Help finding items or switch to Standard matching. Nothing was added."
        if (path == ShopperPreviewSession.PATH && code == 503 && reason == "intent_provider_unavailable")
            return "Matching is temporarily unavailable. Your list is saved. Nothing was added."
        if (path.startsWith("/swiggy/checkout/")) {
            if (path == "/swiggy/checkout/review") return when (reason) {
                "checkout_disabled" -> "Checkout in Beta is not enabled yet. No order was sent."
                "checkout_unresolved" -> "An earlier order needs checking before you can order again."
                else -> "Beta could not verify the cart, address, total or payment options. No order was sent."
            }
            return if (checkoutOrderNotSubmittedFlag(path, code, body)) {
                "The review changed or could not be verified. Please review the current cart again."
            } else "The order outcome is not confirmed. Check the existing attempt; do not place or pay again."
        }
        val waitMinutes = swiggyRateLimitWaitMinutes(body)
        return when {
            swiggyReconnectRequired(body) -> "Swiggy connection needs to be reconnected."
            code == 429 || reason == "swiggy_rate_limited" -> {
                val waitText = waitMinutes?.let { minute ->
                    if (minute <= 1) "a minute" else "$minute minutes"
                } ?: "a minute"
                "Swiggy needs a short pause. Please wait $waitText, then try again."
            }
            reason == "cart_changed_replan_required" -> "Your Swiggy cart changed. Please repeat the voice order so Beta can check it again."
            reason == "cart_confirmation_already_used" -> "That cart confirmation was already used. Please repeat the voice order."
            reason == "cart_confirmation_expired" -> "That cart review expired. Please repeat the voice order so Beta can check the cart again."
            reason == "cart_update_in_progress" -> "Another Swiggy cart update is still finishing. Please wait a moment, then repeat the voice order."
            reason == "cart_update_outcome_unknown" -> "Swiggy may have changed the cart, but Beta could not verify it. Please open Swiggy and review the cart before trying again."
            reason == "cart_update_not_verified" -> "Swiggy did not match the reviewed cart change. Please open Swiggy and review the cart before trying again."
            reason == "cart_changed_after_update" -> "The cart changed after Beta's update. Please review your Swiggy cart. Beta will not add anything again automatically."
            reason == "cart_persistence_unknown" -> "Beta could not finish the later cart check. Please review your Swiggy cart. Beta will not repeat the update."
            reason == "cart_address_unverified" -> "Beta could not verify the current Swiggy delivery address for this cart. Please reopen Swiggy and choose the right address again."
            reason == "cart_address_mismatch" -> "Swiggy's current cart address does not match the selected delivery address. Please choose the right address again."
            reason == "cart_schema_unrecognized" -> "Beta could not safely read this Swiggy cart. Nothing was changed."
            reason == "cart_mutation_disabled" -> "Swiggy cart updates are not enabled yet. Nothing was changed."
            reason == "cart_no_changes" -> "Beta could not verify this cart review. Please review your list again."
            code == 401 || code == 403 -> "Swiggy authorization is no longer valid."
            code == 404 -> "Swiggy setup is not ready yet. Please try again later."
            code in 500..599 -> if (isCartMutationPath(path)) {
                "Swiggy returned an error after the cart request. Beta cannot confirm whether the cart changed. Open Swiggy and review the cart before trying again."
            } else "Swiggy backend is temporarily unavailable."
            else -> "Swiggy backend request failed."
        }
    }

    internal fun swiggyRateLimitWaitMinutes(body: String): Int? {
        val retryAfterSeconds = swiggyRetryAfterSeconds(body) ?: return null
        return ((retryAfterSeconds.toLong() + 59) / 60).toInt()
    }

    internal fun swiggyRetryAfterSeconds(body: String): Int? {
        val root = parseRoot(body)
        val candidates = sequenceOf(
            firstString(root, "retryAfterSeconds", "retry_after_seconds"),
            firstObject(root, "detail")?.let { detail ->
                firstString(detail, "retryAfterSeconds", "retry_after_seconds")
            },
        )
        return candidates.firstNotNullOfOrNull { value ->
            value?.toLongOrNull()?.takeIf { it in 1L..1_000_000L }?.toInt()
        }
    }

    private fun parseConnectionState(raw: String?): ConnectionState {
        val normalized = raw?.trim()?.lowercase().orEmpty()
        return when {
            normalized.contains("reconnect") || normalized.contains("reauth") -> ConnectionState.RECONNECT_REQUIRED
            normalized in setOf("ready", "connected", "active") -> ConnectionState.READY
            else -> ConnectionState.DISCONNECTED
        }
    }

    private fun parseAddressObject(value: JsonValue.Obj, index: Int, currentCartAddressId: String?): SwiggyAddress {
        val label = normalizeLabel(
            firstString(
                value,
                "label",
                "name",
                "title",
                "displayText",
                "display_text",
                "address",
                "formattedAddress",
                "formatted_address",
                "text",
                "addressLine"
            ) ?: buildAddressLabel(value)
        )
        val providerId = firstString(value, "id", "addressId", "address_id", "value", "placeId", "place_id")
            ?.trim()
            .orEmpty()
        val category = firstString(value, "addressCategory", "address_category", "category", "type")
        val tag = firstString(value, "addressTag", "address_tag", "tag")
        val categoryLabel = conciseAddressCategory(category, tag, index)
        return SwiggyAddress(
            id = providerId,
            label = label,
            normalizedLabel = label,
            shortLabel = conciseAddressLabel(
                fullLabel = label,
                category = category,
                tag = tag,
                index = index,
            ),
            categoryLabel = categoryLabel,
            confirmationDetail = conciseAddressConfirmationDetail(label, categoryLabel),
            hasCurrentCart = currentCartAddressId?.isNotBlank() == true && currentCartAddressId == providerId,
        )
    }

    internal data class AddressResponse(
        val addresses: List<SwiggyAddress>,
        val currentCartAddressId: String?,
    )

    internal fun conciseAddressLabel(
        fullLabel: String,
        category: String?,
        tag: String?,
        index: Int,
    ): String {
        val name = conciseAddressCategory(category, tag, index)
        val locality = deriveAddressLocality(fullLabel)
            ?.takeUnless { it.equals(name, ignoreCase = true) }
        return listOfNotNull(name, locality).joinToString(" — ").take(64)
    }

    private fun conciseAddressCategory(category: String?, tag: String?, index: Int): String {
        val categoryLabel = readableAddressName(category).takeIf(::isUsefulAddressName)
        val tagLabel = readableAddressName(tag).takeIf(::isUsefulAddressName)
        return categoryLabel ?: tagLabel ?: "Saved address ${index + 1}"
    }

    internal fun conciseAddressConfirmationDetail(
        fullLabel: String,
        categoryLabel: String,
    ): String? {
        val segments = normalizeLabel(fullLabel)
            .split(',')
            .map(String::trim)
            .filter(String::isNotBlank)
            .filterNot { it.equals(categoryLabel, ignoreCase = true) }
            .filterNot { segment ->
                val normalized = segment.lowercase()
                normalized in setOf("india", "bharat") ||
                    normalized in INDIAN_STATE_NAMES ||
                    Regex("^\\d{6}$").matches(normalized)
            }
        if (segments.isEmpty()) return null

        val first = segments[0].take(32)
        if (segments.size == 1) return first
        val second = segments[1].take(40)
        val structuralSecond = Regex(
            "\\b(block|floor|wing|tower|building|apartment|flat)\\b",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(second)
        val detail = if (structuralSecond && segments.size >= 3) {
            "$first, $second in ${segments[2].take(48)}"
        } else {
            "$first in $second"
        }
        return detail.take(96)
    }

    private fun isUsefulAddressName(value: String): Boolean {
        return value.isNotBlank() &&
            value.length <= 32 &&
            value.lowercase() !in setOf("address", "saved address", "other")
    }

    private fun readableAddressName(value: String?): String {
        val normalized = normalizeLabel(value.orEmpty())
        return if (normalized.length > 1 && normalized.all { !it.isLetter() || it.isUpperCase() }) {
            normalized.lowercase().replaceFirstChar { it.uppercase() }
        } else {
            normalized
        }
    }

    private fun deriveAddressLocality(fullLabel: String): String? {
        val segments = normalizeLabel(fullLabel)
            .split(',')
            .map(String::trim)
            .filter(String::isNotBlank)
            .toMutableList()
        if (segments.size < 2) return null
        while (segments.isNotEmpty()) {
            val last = segments.last()
            val normalized = last.lowercase()
            val isCountry = normalized in setOf("india", "bharat")
            val isStateOrPostcode = Regex("\\b\\d{6}\\b").containsMatchIn(last) ||
                normalized in INDIAN_STATE_NAMES
            if (!isCountry && !isStateOrPostcode) break
            segments.removeAt(segments.lastIndex)
        }
        return segments.lastOrNull()
            ?.takeIf { it.length in 2..40 && !Regex("\\b\\d{6}\\b").containsMatchIn(it) }
    }

    fun fetchIntentDraft(
        context: Context,
        instruction: String,
        provider: GroceryIntentProvider,
        callback: SwiggyCallback<GroceryIntentResponse>,
    ) {
        require(instruction.isNotBlank()) { "Instruction must not be blank" }
        executeJsonRequest(
            context = context,
            method = "POST",
            path = "/swiggy/intent",
            postWire = intentPreparationWire(instruction, provider, GroceryIntentContract.V1),
            callback = callback,
            parser = { body -> GroceryIntentResponse.parse(body, instruction) },
            timeoutSeconds = 15,
        )
    }

    /** Version is captured by the coordinator at operation start; no retry or downgrade. */
    internal fun fetchIntentPreparation(
        context: Context,
        instruction: String,
        provider: GroceryIntentProvider,
        contract: GroceryIntentContract,
        callback: SwiggyCallback<GroceryIntentPreparation>,
    ) {
        require(contract != GroceryIntentContract.CONTEXT) {
            "The context contract requires fetchIntentContextPreparation"
        }
        require(instruction.isNotBlank()) { "Instruction must not be blank" }
        executeJsonRequest(
            context = context,
            method = "POST",
            path = "/swiggy/intent",
            postWire = intentPreparationWire(instruction, provider, contract),
            editHintInstruction = instruction.takeIf {
                contract == GroceryIntentContract.V1 || contract == GroceryIntentContract.INTERPRETED
            },
            callback = callback,
            parser = { body ->
                when (contract) {
                    GroceryIntentContract.V1 -> prepareV1WithEditHints(body, instruction)
                    GroceryIntentContract.V2 -> GroceryIntentReviewV2Response.parse(body, instruction).let { response ->
                        if (response.inputRepairRejected) Log.w("BetaAgent", "INTENT_INPUT_REPAIR_REJECTED")
                        response.draft.prepareForReview(allowPropertyObligations = true, allowIngredientPredicates = true,
                            allowTypedIngredientPredicates = true)
                            .copy(inputRepair = response.inputRepair?.takeIf { it.isOnlyIssueIn(response.draft) })
                    }
                    GroceryIntentContract.CONTEXT -> error("The context contract requires fetchIntentContextPreparation")
                    GroceryIntentContract.INTERPRETED -> GroceryIntentInterpretedResponse.parse(body, instruction)
                        .prepareOrRequestEdit()
                }
            },
            timeoutSeconds = 15,
        )
    }

    /** Separate strict adapter. Context responses never enter the V1/V2 callback path. */
    internal fun fetchIntentContextPreparation(
        context: Context,
        instruction: String,
        provider: GroceryIntentProvider,
        callback: SwiggyCallback<GroceryIntentContextAssessment>,
    ) {
        require(instruction.isNotBlank()) { "Instruction must not be blank" }
        executeJsonRequest(
            context = context,
            method = "POST",
            path = "/swiggy/intent",
            postWire = intentPreparationWire(instruction, provider, GroceryIntentContract.CONTEXT),
            callback = callback,
            parser = { body -> GroceryIntentContextResponse.parse(body, instruction).assessForReview() },
            timeoutSeconds = 15,
        )
    }

    internal fun prepareV1WithEditHints(body: String, instruction: String): GroceryIntentPreparation {
        val draft = GroceryIntentResponse.parse(body, instruction).draft
        try { return draft.prepareForReview() } catch (hold: IntentNeedsReviewException) {
            if (!hold.localEditOnly) throw hold
            val hints = GroceryIntentEditHints.fromLocal(instruction, draft.items, hold.affectedSourceText)
            if (hints.isEmpty()) throw hold
            throw GroceryLocalEditHold(hints.map { it.startUtf16 until it.endUtf16 })
        }
    }

    internal sealed class ProfiledPost(val path: String, val body: String, private val header: Pair<String, String>?) {
        fun applyTo(builder: Request.Builder): Request.Builder {
            header?.let { (name, value) -> builder.header(name, value) }
            return builder.post(body.toRequestBody(jsonMediaType))
        }
    }

    internal class IntentPreparationWire(body: String, profile: String?) :
        ProfiledPost("/swiggy/intent", body, profile?.let { "X-Beta-Intent-Profile" to it })

    internal fun intentPreparationWire(
        instruction: String,
        provider: GroceryIntentProvider,
        contract: GroceryIntentContract,
    ): IntentPreparationWire {
        // Strict legacy V1 servers accept just these two keys. An additive header, unlike
        // unknown JSON fields, can cross a rolling deployment without a second inference.
        val body = JSONObject().put("instruction", instruction).put("provider", provider.requestValue)
        if (contract == GroceryIntentContract.V1) return IntentPreparationWire(body.toString(), "v1-source-offers-1")
        body.put("contract_version", contract.requestValue)
        intentPreparationCapabilities(contract).forEach { (name, enabled) -> body.put(name, enabled) }
        return IntentPreparationWire(body.toString(), null)
    }

    internal fun intentPreparationCapabilities(contract: GroceryIntentContract): Map<String, Boolean> = when (contract) {
        GroceryIntentContract.V2 -> mapOf(
                "supports_headless_groups" to true,
                "supports_variant_cardinality" to true,
                "supports_postfix_identity" to true,
                "supports_input_repair" to true,
                "supports_property_obligations" to true,
                "supports_ingredient_predicates" to true,
                "supports_typed_ingredient_predicates" to true,
                "supports_group_corrections" to true,
                "supports_list_purpose" to true,
                "supports_purpose_groups" to true,
                "supports_named_piece_corrections" to true,
                "supports_restatement_receipts" to true,
                "supports_quantity_exclusion_receipts" to true,
                "supports_trailing_fulfillment" to true,
                "supports_same_count_refinements" to true,
                "supports_product_operations" to true,
            )
        GroceryIntentContract.INTERPRETED -> emptyMap()
        GroceryIntentContract.V1, GroceryIntentContract.CONTEXT ->
            mapOf("supports_source_piece_counts" to true, "supports_generic_container_offers" to true)
    }

    internal val INDIAN_STATE_NAMES = setOf(
        "andhra pradesh", "assam", "bihar", "chhattisgarh", "delhi", "goa", "gujarat",
        "haryana", "himachal pradesh", "jharkhand", "karnataka", "kerala", "madhya pradesh",
        "maharashtra", "odisha", "punjab", "rajasthan", "tamil nadu", "telangana",
        "uttar pradesh", "uttarakhand", "west bengal",
    )

    private fun buildAddressLabel(value: JsonValue.Obj): String {
        val parts = listOf(
            firstString(value, "line1", "addressLine1", "address_line_1"),
            firstString(value, "addressLine"),
            firstString(value, "line2", "addressLine2", "address_line_2"),
            firstString(value, "area", "locality", "neighborhood"),
            firstString(value, "city", "town"),
            firstString(value, "state"),
            firstString(value, "pincode", "pinCode", "postalCode")
        ).filterNotNull().map { normalizeLabel(it) }.filter { it.isNotBlank() }
        return parts.joinToString(", ")
    }

    private val sellerFactIdentifier = Regex("[A-Za-z0-9_-]{1,128}")

    private fun parseRecommendationCandidate(
        value: JsonValue.Obj,
        index: Int,
        requiredSellerAssessment: SellerPropertyRequirement? = null,
        requiredQuantity: SwiggyQuantityRequirement? = null,
        sellerFactsAllowed: Boolean = false,
        checkoutDisabledProjection: Boolean = false,
    ): RecommendationCandidate {
        val label = normalizeLabel(
            firstString(
                value,
                "label",
                "name",
                "title",
                "displayText",
                "display_text",
                "query",
                "text"
            ) ?: "Suggestion ${index + 1}"
        )
        val catalogueQuantity = parseCatalogueQuantityEvidence(
            raw = value.members["catalogueQuantity"],
            candidateSpinId = (value.members["spinId"] as? JsonValue.Str)?.value,
            candidateSkuId = (value.members["skuId"] as? JsonValue.Str)?.value,
            duplicatedCandidateKeys = value.duplicateKeys,
        )
        val catalogueIngredients = CatalogueIngredientEvidence.parse(value.members["catalogueIngredients"],
            (value.members["spinId"] as? JsonValue.Str)?.value,
            (value.members["skuId"] as? JsonValue.Str)?.value, value.duplicateKeys)
        val limit = parseCataloguePurchaseLimit(value)
        val brand = parseCatalogueBrandEvidence(value)
        val money = SwiggyShelfUnitPrice.read(value)
        val sellerFact = (value.members["catalogueSellerFact"] as? JsonValue.Str)?.value?.takeIf {
            sellerFactsAllowed && money != null && isSwiggySellerFactToken(it) &&
                listOf("spin_id", "sku_id", "id", "candidateId", "candidate_id", "value", "slug").none { alias ->
                    alias in value.members
                }
        }
        val listingIdentity = readCatalogueListingIdentity(value, sellerFact, money,
            sellerFactsAllowed && checkoutDisabledProjection)
        val candidate = RecommendationCandidate(
            spinId = firstString(value, "spinId", "spin_id", "id", "candidateId", "candidate_id", "value", "slug")
                ?: label.ifBlank { index.toString() },
            skuId = firstString(value, "skuId", "sku_id"),
            label = label,
            variant = firstString(value, "variant", "pack", "packSize", "pack_size", "size", "quantityLabel"),
            subtitle = firstString(value, "subtitle", "description", "details"),
            suggested = isTruthy(value, "suggested", "isSuggested", "is_suggested", "recommended"),
            catalogueBrand = brand,
            catalogueBrandUncertain = "catalogueBrand" in value.members && brand == null,
            catalogueQuantity = catalogueQuantity,
            catalogueQuantityInvalid = "catalogueQuantity" in value.members && catalogueQuantity == null,
            catalogueIngredients = catalogueIngredients,
            catalogueIngredientsInvalid = "catalogueIngredients" in value.members && catalogueIngredients == null,
            cataloguePurchaseLimit = limit,
            cataloguePurchaseLimitInvalid = "cataloguePurchaseLimit" in value.members && limit == null,
            catalogueUnitPrice = money,
            catalogueSellerFact = sellerFact,
            catalogueListingIdentity = listingIdentity.identity,
            catalogueListingIdentityInvalid = listingIdentity.invalid,
            saleDeclaration = SwiggySaleDeclaration.read(value, money),
            explicitUnitRate = money?.takeIf { (value.members["catalogueUnitPrice"] as? JsonValue.Obj)
                ?.members?.get("source") == JsonValue.Str("search_variation_explicit_unit_rate") },
        )
        if (requiredSellerAssessment == null && requiredQuantity == null) return candidate
        require(value.duplicateKeys.isEmpty())
        require(value.members.keys.containsAll(setOf("spinId", "skuId", "label")))
        require(value.members.keys.none { it in setOf(
            "spin_id", "id", "candidateId", "candidate_id", "productId", "product_id", "name", "title",
            "value", "slug", "displayText", "display_text", "query", "text",
            "sku_id", "pack", "packSize", "pack_size", "size", "quantityLabel",
            "description", "details",
        ) })
        return candidate.copy(sellerAssessment = requiredSellerAssessment?.let { SwiggySellerAssessment.parse(
            raw = value.members["sellerAssessment"],
            rawCandidate = value,
            expected = requiredSellerAssessment,
            normalizedCandidate = candidate,
        ) }, quantityAssessment = requiredQuantity?.let { SwiggyQuantityAssessment.parse(
            value.members["quantityAssessment"], value, it, candidate) }).also { checked ->
            if (checked.sellerAssessment != null && checked.quantityAssessment != null)
                require(checked.sellerAssessment.snapshotFingerprint == checked.quantityAssessment.snapshotFingerprint)
        }
    }

    private val listingIdentityKeys = setOf(
        "version", "source", "spinId", "skuId", "sellerFact", "productTitle", "editionTitle",
    )
    private val listingIdentityCandidateKeys = setOf(
        "catalogueListingIdentity", "spinId", "skuId", "catalogueSellerFact", "catalogueUnitPrice",
    )

    /** Direct object only. A flattened label is not an original parent title. */
    internal fun readCatalogueListingIdentity(
        offer: JsonValue.Obj,
        sellerFact: String?,
        price: SwiggyShelfUnitPrice?,
        allowed: Boolean,
    ): CatalogueListingIdentityRead {
        if (!allowed || "catalogueListingIdentity" !in offer.members) return CatalogueListingIdentityRead(null, false)
        val raw = offer.members["catalogueListingIdentity"]
        if (raw == JsonValue.Null) return CatalogueListingIdentityRead(null, false)
        fun reject() = CatalogueListingIdentityRead(null, true)
        val body = raw as? JsonValue.Obj ?: return reject()
        if (sellerFact == null || !isSwiggySellerFactToken(sellerFact) || price == null ||
            offer.duplicateKeys.any { it in listingIdentityCandidateKeys } || body.duplicateKeys.isNotEmpty() ||
            body.members.keys != listingIdentityKeys ||
            (body.members["version"] as? JsonValue.Num)?.raw != "1" ||
            (body.members["source"] as? JsonValue.Str)?.value != "search_parent_display_v1") return reject()
        fun text(key: String) = (body.members[key] as? JsonValue.Str)?.value
        val spin = text("spinId") ?: return reject()
        val sku = text("skuId") ?: return reject()
        val fact = text("sellerFact") ?: return reject()
        val product = text("productTitle") ?: return reject()
        val edition = text("editionTitle") ?: return reject()
        val suppliedSpin = (offer.members["spinId"] as? JsonValue.Str)?.value ?: return reject()
        val suppliedSku = (offer.members["skuId"] as? JsonValue.Str)?.value ?: return reject()
        if (spin != suppliedSpin || sku != suppliedSku || spin != price.spinId || sku != price.skuId || fact != sellerFact ||
            listOf("spin_id", "sku_id", "id", "candidateId", "candidate_id", "value", "slug").any { it in offer.members } ||
            !privateParentText(product) || !privateParentText(edition)) return reject()
        return CatalogueListingIdentityRead(CatalogueListingIdentity(spin, sku, fact, product, edition), false)
    }

    private fun privateParentText(value: String): Boolean {
        if (value.isBlank() || value != value.trim() || '·' in value) return false
        val count = value.codePointCount(0, value.length)
        if (count !in 1..160) return false
        return value.codePoints().noneMatch { cp ->
            val type = Character.getType(cp)
            Character.isISOControl(cp) || type in privateParentHidden || Character.isWhitespace(cp) && cp != ' '.code
        }
    }

    private val privateParentHidden = setOf(
        Character.FORMAT.toInt(), Character.SURROGATE.toInt(), Character.LINE_SEPARATOR.toInt(),
        Character.PARAGRAPH_SEPARATOR.toInt(), Character.PRIVATE_USE.toInt(), Character.UNASSIGNED.toInt(),
        Character.CONTROL.toInt(),
    )

    private fun parseCataloguePurchaseLimit(candidate: JsonValue.Obj): CataloguePurchaseLimit? {
        val obj = candidate.members["cataloguePurchaseLimit"] as? JsonValue.Obj ?: return null
        if (candidate.duplicateKeys.any { it in setOf("cataloguePurchaseLimit", "spinId", "skuId") } ||
            obj.duplicateKeys.isNotEmpty() || obj.members.keys != setOf("source", "spinId", "skuId", "maxUnits")) return null
        fun text(row: JsonValue.Obj, key: String) = (row.members[key] as? JsonValue.Str)?.value
        if (text(obj, "source") != "live_search_variation") return null
        val units = (obj.members["maxUnits"] as? JsonValue.Num)?.raw?.toIntOrNull() ?: return null
        val limit = CataloguePurchaseLimit(text(obj, "spinId") ?: return null, text(obj, "skuId") ?: return null, units)
        return limit.takeIf { it.validFor(text(candidate, "spinId") ?: return null, text(candidate, "skuId")) }
    }

    private fun parseCatalogueBrandEvidence(candidate: JsonValue.Obj): CatalogueBrandEvidence? {
        val evidence = candidate.members["catalogueBrand"] as? JsonValue.Obj ?: return null
        if (candidate.duplicateKeys.any { it in setOf("catalogueBrand", "spinId", "skuId") } || evidence.duplicateKeys.isNotEmpty()) return null
        val fields = evidence.members
        if (fields.keys != setOf("name", "spinId", "skuId", "source")) return null
        val name = (fields["name"] as? JsonValue.Str)?.value ?: return null
        val spinId = (fields["spinId"] as? JsonValue.Str)?.value ?: return null
        val skuId = (fields["skuId"] as? JsonValue.Str)?.value ?: return null
        val source = (fields["source"] as? JsonValue.Str)?.value ?: return null
        // Brand evidence is bound only to explicit backend IDs, never to the
        // parser's synthetic label-based fallback or a loose alias field.
        val suppliedSpinId = (candidate.members["spinId"] as? JsonValue.Str)?.value ?: return null
        val suppliedSkuId = (candidate.members["skuId"] as? JsonValue.Str)?.value ?: return null
        if (name.isBlank() || name.length > 120 || name != name.trim() || name.any(Char::isISOControl)) return null
        if (spinId.isBlank() || spinId != spinId.trim() || spinId != suppliedSpinId) return null
        if (skuId.isBlank() || skuId != skuId.trim() || skuId != suppliedSkuId) return null
        if (source != "search_variation") return null
        return CatalogueBrandEvidence(name, spinId, skuId, source)
    }

    private fun parseCartPlanChange(value: JsonValue.Obj, index: Int): CartPlanChange {
        val kind = firstString(value, "kind", "type", "action", "operation") ?: "change"
        val label = normalizeLabel(
            firstString(value, "displayName", "display_name", "label", "name", "title", "item", "description")
                ?: "Change ${index + 1}"
        )
        return CartPlanChange(
            spinId = firstString(value, "spinId", "spin_id", "productId", "product_id"),
            kind = kind,
            displayName = label,
            fromQuantity = firstInt(value, "fromQuantity", "from_quantity", "quantityBefore", "quantity_before"),
            toQuantity = firstInt(value, "toQuantity", "to_quantity", "quantityAfter", "quantity_after", "quantity"),
            description = firstString(value, "description", "details", "notes")
        )
    }

    private fun parseRoot(body: String): JsonValue? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        return runCatching { JsonParser(trimmed).parse() }.getOrNull()
    }

    private fun containsReconnectRequired(root: JsonValue?): Boolean {
        return when (root) {
            is JsonValue.Obj -> isTruthy(root, "reconnectRequired", "reconnect_required", "reauthRequired", "reauth_required") ||
                firstString(root, "reason", "error", "code", "detail")?.equals("swiggy_reconnect_required", ignoreCase = true) == true
            is JsonValue.Arr -> root.items.any { containsReconnectRequired(it) }
            else -> false
        }
    }

    private fun isTruthy(root: JsonValue?, vararg keys: String): Boolean {
        return when (root) {
            is JsonValue.Obj -> keys.any { key ->
                when (val value = findField(root, key)) {
                    is JsonValue.Bool -> value.value
                    is JsonValue.Num -> value.raw.toDoubleOrNull()?.let { it != 0.0 } ?: false
                    is JsonValue.Str -> value.value.equals("true", ignoreCase = true) ||
                        value.value.equals("yes", ignoreCase = true) ||
                        value.value.equals("1", ignoreCase = true) ||
                        value.value.equals("ready", ignoreCase = true) ||
                        value.value.equals("connected", ignoreCase = true)
                    else -> false
                }
            }
            else -> false
        }
    }

    private fun firstString(root: JsonValue?, vararg keys: String): String? {
        return when (val value = findField(root, *keys)) {
            is JsonValue.Str -> value.value.takeIf { it.isNotBlank() }
            is JsonValue.Num -> value.raw.takeIf { it.isNotBlank() }
            is JsonValue.Bool -> value.value.toString()
            else -> null
        }
    }

    private fun firstString(root: JsonValue.Obj): String? {
        return firstString(root, "value", "label", "name", "title", "text", "message")
    }

    private fun firstInt(root: JsonValue?, vararg keys: String): Int? {
        return when (val value = findField(root, *keys)) {
            is JsonValue.Num -> value.raw.toIntOrNull()
            is JsonValue.Str -> value.value.toIntOrNull()
            is JsonValue.Bool -> if (value.value) 1 else 0
            else -> null
        }
    }

    private fun firstArray(root: JsonValue?, vararg keys: String): JsonValue.Arr? {
        return when (val value = findField(root, *keys)) {
            is JsonValue.Arr -> value
            else -> null
        }
    }

    private fun firstObject(root: JsonValue?, vararg keys: String): JsonValue.Obj? {
        return when (val value = findField(root, *keys)) {
            is JsonValue.Obj -> value
            else -> null
        }
    }

    private fun jsonArrayToStringList(array: JsonValue.Arr): List<String> {
        return array.items.mapNotNull { value ->
            when (value) {
                is JsonValue.Str -> value.value.takeIf { it.isNotBlank() }?.let(::normalizeLabel)
                is JsonValue.Num -> value.raw.takeIf { it.isNotBlank() }?.let(::normalizeLabel)
                is JsonValue.Bool -> value.value.toString()
                is JsonValue.Obj -> firstString(value) ?: firstString(value, "value", "id", "key")
                else -> null
            }
        }
    }

    private fun findField(root: JsonValue?, vararg keys: String): JsonValue? {
        // Preserve caller priority. A hash set made response parsing depend on
        // iteration order (for example, selecting `data` before `addresses`).
        for (key in keys) {
            val value = findFieldRecursive(root, setOf(key))
            if (value != null) return value
        }
        return null
    }

    private fun findFieldRecursive(root: JsonValue?, keys: Set<String>): JsonValue? {
        return when (root) {
            is JsonValue.Obj -> {
                for (key in keys) {
                    root.members[key]?.let { return it }
                }
                for ((field, child) in root.members) {
                    // Optional evidence has its own strict decoder. Its name,
                    // IDs or unexpected keys cannot fill ordinary response
                    // fields, even when the evidence is rejected as malformed.
                    if (field in setOf("catalogueBrand", "catalogueQuantity", "catalogueIngredients", "cataloguePurchaseLimit")) continue
                    val nested = findFieldRecursive(child, keys)
                    if (nested != null) return nested
                }
                null
            }
            is JsonValue.Arr -> {
                for (child in root.items) {
                    val nested = findFieldRecursive(child, keys)
                    if (nested != null) return nested
                }
                null
            }
            else -> null
        }
    }
}
