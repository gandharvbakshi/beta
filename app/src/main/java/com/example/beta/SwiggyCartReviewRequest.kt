package com.example.beta

import com.example.beta.SwiggyMcpClient.CataloguePurchaseLimit
import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.RequestedItem
import com.example.beta.automation.IntentCartQuantityMode
import com.example.beta.automation.ParsedItem
import java.util.Collections

/** Keep wording categories separate: exclusion and acknowledgement are not interchangeable. */
internal data class SwiggyQuantityReviewText(
    val unresolved: List<String> = emptyList(),
    val excluded: List<String> = emptyList(),
    val sharedGroups: List<String> = emptyList(),
    val fulfillment: List<String> = emptyList(),
) {
    internal fun detached(): SwiggyQuantityReviewText = SwiggyQuantityReviewText(
        Collections.unmodifiableList(ArrayList(unresolved)), Collections.unmodifiableList(ArrayList(excluded)),
        Collections.unmodifiableList(ArrayList(sharedGroups)), Collections.unmodifiableList(ArrayList(fulfillment)),
    )
    override fun toString(): String = "SwiggyQuantityReviewText(<redacted>)"
}

/** Complete, immutable review facts. Optional row ticks are deliberately NOT
 * facts: changing a tick requires a fresh plan, but need not repeat an unchanged
 * grouped-quantity acknowledgement. This context alone grants no consent. */
internal class SwiggyQuantityReviewContext private constructor(
    private val instruction: String,
    val address: SwiggyMcpClient.SwiggyAddress,
    private val items: List<ParsedItem>,
    private val candidates: Map<Int, RecommendationCandidate>,
    private val skipped: Set<Int>,
    private val reviewText: SwiggyQuantityReviewText,
    private val existingItems: List<SwiggyMcpClient.CartPlanItem>,
    private val reviewBasis: String,
) {
    internal fun contains(proposal: SwiggyQuantityProposalBinding): Boolean {
        // Server evidence has no parsed source row, so it cannot join legacy consent carry.
        val evidence = proposal.evidence as? SwiggyQuantityProposalEvidence.Parsed ?: return false
        return proposal.rowIndex !in skipped && items.getOrNull(proposal.rowIndex) == evidence.sourceItem &&
            candidates[proposal.rowIndex] == evidence.candidate
    }

    internal fun binds(snapshot: SwiggyMcpClient.CartPlanSnapshot?): Boolean =
        snapshot != null && snapshot.reviewBasis == reviewBasis && snapshot.existingItems == existingItems

    override fun equals(other: Any?): Boolean = other is SwiggyQuantityReviewContext &&
        instruction == other.instruction && address == other.address && items == other.items &&
        candidates == other.candidates && skipped == other.skipped && reviewText == other.reviewText &&
        existingItems == other.existingItems && reviewBasis == other.reviewBasis
    override fun hashCode(): Int =
        listOf(instruction, address, items, candidates, skipped, reviewText, existingItems, reviewBasis).hashCode()
    override fun toString(): String = "SwiggyQuantityReviewContext(<redacted>)"

    companion object {
        fun create(
            instruction: String,
            address: SwiggyMcpClient.SwiggyAddress,
            items: List<ParsedItem>,
            candidates: Map<Int, RecommendationCandidate>,
            skipped: Set<Int>,
            reviewText: SwiggyQuantityReviewText,
            snapshot: SwiggyMcpClient.CartReviewSnapshot,
        ): SwiggyQuantityReviewContext {
            require(instruction.isNotBlank() && address.id.isNotBlank())
            require(auditedIntentBasketMatches(items, instruction)) { "Interpreted basket changed" }
            require(candidates.keys.all { it in items.indices } && skipped.all { it in items.indices })
            require(items.indices.filterNot { it in skipped }.all { it in candidates })
            require(Regex("cart-basis-v1:[0-9a-f]{64}").matches(snapshot.reviewBasis))
            require(snapshot.existingItems.all { it.spinId.isNotBlank() && it.quantity in 1..100 &&
                (it.skuId == null || it.skuId.isNotBlank()) })
            require(snapshot.existingItems.map { it.spinId }.distinct().size == snapshot.existingItems.size)
            return SwiggyQuantityReviewContext(
                instruction, address, Collections.unmodifiableList(items.map { it.detachedForSwiggyReview() }),
                Collections.unmodifiableMap(LinkedHashMap(candidates)), Collections.unmodifiableSet(HashSet(skipped)),
                reviewText.detached(),
                Collections.unmodifiableList(ArrayList(snapshot.existingItems)), snapshot.reviewBasis,
            )
        }
    }
}

/** Where a review request came from. Parsed holds the detached local basket.
 * Server holds one receipt instance. Context stays on Parsed. */
internal sealed class SwiggyCartReviewOrigin {
    internal class Parsed(
        val items: List<ParsedItem>,
        val candidates: Map<Int, RecommendationCandidate>,
        val skipped: Set<Int>,
        val contextBasket: GroceryIntentContextBasket? = null,
    ) : SwiggyCartReviewOrigin()

    internal class Server(val review: SwiggyBasketReview) : SwiggyCartReviewOrigin()
    internal class StandardPlan(val receipt: StandardCartReceipt) : SwiggyCartReviewOrigin()
}

/** One owned request snapshot for planning, review, and the final pre-write check.
 * Empty selection is valid but does not authorize a request or a cart mutation. */
internal class SwiggyCartReviewRequest private constructor(
    val origin: SwiggyCartReviewOrigin,
    val requestedItems: List<RequestedItem>,
    val quantityProposals: List<SwiggyQuantityProposalBinding>,
) {
    override fun equals(other: Any?): Boolean {
        if (other !is SwiggyCartReviewRequest) return false
        return when (val current = origin) {
            is SwiggyCartReviewOrigin.StandardPlan -> (other.origin as? SwiggyCartReviewOrigin.StandardPlan)?.receipt === current.receipt
            is SwiggyCartReviewOrigin.Parsed -> {
                val parsed = other.origin as? SwiggyCartReviewOrigin.Parsed ?: return false
                current.items == parsed.items && current.candidates == parsed.candidates &&
                    current.skipped == parsed.skipped && requestedItems == other.requestedItems &&
                    quantityProposals == other.quantityProposals && current.contextBasket === parsed.contextBasket
            }
            is SwiggyCartReviewOrigin.Server -> {
                val server = other.origin as? SwiggyCartReviewOrigin.Server ?: return false
                current.review === server.review && requestedItems == other.requestedItems &&
                    quantityProposals == other.quantityProposals
            }
        }
    }

    override fun hashCode(): Int = when (val current = origin) {
        is SwiggyCartReviewOrigin.StandardPlan -> System.identityHashCode(current.receipt)
        is SwiggyCartReviewOrigin.Parsed -> listOf(
            current.items, current.candidates, current.skipped, requestedItems, quantityProposals, current.contextBasket,
        ).hashCode()
        is SwiggyCartReviewOrigin.Server -> listOf(
            System.identityHashCode(current.review), requestedItems, quantityProposals,
        ).hashCode()
    }

    override fun toString(): String = "SwiggyCartReviewRequest(<redacted>)"

    companion object {
        fun fromStandardPlan(receipt: StandardCartReceipt) = SwiggyCartReviewRequest(
            SwiggyCartReviewOrigin.StandardPlan(receipt),receipt.requested,emptyList())

        fun build(
            items: List<ParsedItem>,
            candidates: Map<Int, RecommendationCandidate>,
            skipped: Set<Int>,
            auditedBasket: AuditedIntentBasket? = null,
        ): SwiggyCartReviewRequest? = if (!auditedIntentBasketMatches(items, expected = auditedBasket)) null
        else buildOwned(items, candidates, skipped, null) { index, item, candidate ->
            if (!isSwiggyCandidateAllowed(item, candidate)) null else {
                val requested = runCatching { swiggyPreviewItemFromParsedItem(candidate, item) }.getOrNull()
                requested?.let { it to swiggyQuantityProposalBinding(index, item, candidate) }
            }
        }

        fun buildContext(
            basket: GroceryIntentContextBasket,
            candidates: Map<Int, RecommendationCandidate>,
            skipped: Set<Int>,
        ): SwiggyCartReviewRequest? = buildOwned(basket.items, candidates, skipped, basket) { index, _, candidate ->
            basket.preview(index, candidate)?.let { it to basket.binding(index, candidate) }
        }

        /** Selected rows only. An empty selection is a valid request and authorizes nothing. */
        fun buildServer(review: SwiggyBasketReview): SwiggyCartReviewRequest? {
            // Scoped receipts are transport-only until their owner-linked review UI is qualified.
            if (review.contractVersion != SwiggyBasketReview.CONTRACT) return null
            val sharedSpins = review.rows.mapNotNull { it.selected?.spinId }
                .groupingBy { it }.eachCount().filterValues { it > 1 }.keys
            val requests = mutableListOf<RequestedItem>()
            val proposals = mutableListOf<SwiggyQuantityProposalBinding>()
            for (index in review.rows.indices) {
                val row = review.rows[index]
                val offer = row.selected ?: continue
                requests += RequestedItem(
                    spinId = offer.spinId,
                    quantity = offer.cartUnits,
                    displayName = offer.name,
                    skuId = offer.skuId,
                    quantityMode = IntentCartQuantityMode.TARGET,
                    cataloguePurchaseLimit = CataloguePurchaseLimit(
                        spinId = offer.spinId, skuId = offer.skuId, maxUnits = offer.maxUnits,
                    ),
                )
                val needsProposal = when (offer.quantityBasis) {
                    SwiggyBasketReview.QuantityBasis.CONVERTED,
                    SwiggyBasketReview.QuantityBasis.DEFAULT_ONE -> true
                    SwiggyBasketReview.QuantityBasis.STATED -> offer.spinId in sharedSpins
                }
                if (!needsProposal) continue
                proposals += SwiggyQuantityProposalBinding(
                    rowIndex = index,
                    source = row.source.text,
                    quantity = offer.cartUnits,
                    spinId = offer.spinId,
                    skuId = offer.skuId,
                    evidence = SwiggyQuantityProposalEvidence.Server.bind(review, index),
                )
            }
            val combined = consolidateSwiggyRequestedItems(requests)
            if (requests.isNotEmpty() && combined.isEmpty()) return null
            return SwiggyCartReviewRequest(
                SwiggyCartReviewOrigin.Server(review),
                Collections.unmodifiableList(ArrayList(combined)),
                Collections.unmodifiableList(ArrayList(proposals)),
            )
        }

        private fun buildOwned(
            items: List<ParsedItem>, candidates: Map<Int, RecommendationCandidate>, skipped: Set<Int>,
            contextBasket: GroceryIntentContextBasket?,
            resolve: (Int, ParsedItem, RecommendationCandidate) -> Pair<RequestedItem, SwiggyQuantityProposalBinding?>?,
        ): SwiggyCartReviewRequest? {
            if (!auditedIntentBasketMatches(items)) return null
            // Check all original rows, including skipped rows: an item checkbox cannot
            // waive a qualifier whose ownership Standard was unable to establish.
            if (contextBasket == null && items.none { it.hasAuditedIntent() } &&
                standardListHasUnownedRequirement(items)) return null
            if (candidates.keys.any { it !in items.indices } || skipped.any { it !in items.indices }) return null
            val source = items.map { it.detachedForSwiggyReview() }
            val candidateCopy = LinkedHashMap(candidates)
            val skippedCopy = HashSet(skipped)
            val requests = mutableListOf<RequestedItem>()
            val proposals = mutableListOf<SwiggyQuantityProposalBinding>()
            for (index in source.indices) {
                if (index in skippedCopy) continue
                val item = source[index]
                val candidate = candidateCopy[index] ?: return null
                val (requested, proposal) = resolve(index, item, candidate) ?: return null
                requests += requested
                proposal?.let(proposals::add)
            }
            val combined = consolidateSwiggyRequestedItems(requests)
            if (requests.isNotEmpty() && combined.isEmpty()) return null
            return SwiggyCartReviewRequest(
                SwiggyCartReviewOrigin.Parsed(
                    Collections.unmodifiableList(source),
                    Collections.unmodifiableMap(candidateCopy),
                    Collections.unmodifiableSet(skippedCopy),
                    contextBasket,
                ),
                Collections.unmodifiableList(combined),
                Collections.unmodifiableList(proposals),
            )
        }
    }
}
