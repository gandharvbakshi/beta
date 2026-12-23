package com.example.beta

internal enum class FeedbackMoment(val wire: String) {
    ORDER_CONFIRMED("confirmed_order"), CART_VERIFIED("verified_cart"),
    DAY_ONE("retention_1"), DAY_FIVE("retention_5")
}

internal fun nextFeedbackMoment(orderPending: Boolean, cartPending: Boolean, milestone: Int?): FeedbackMoment? {
    if (orderPending) return FeedbackMoment.ORDER_CONFIRMED
    if (cartPending) return FeedbackMoment.CART_VERIFIED
    return when (milestone) {
        1 -> FeedbackMoment.DAY_ONE
        5 -> FeedbackMoment.DAY_FIVE
        else -> null
    }
}

internal enum class ReviewEditKind(val wire: String) {
    LIST("list"), PHRASE("phrase"), PRODUCT("product"), REMOVAL("removal")
}

internal fun confirmedEditKind(kind: ReviewEditKind, didChange: Boolean): ReviewEditKind? =
    if (didChange) kind else null

/** Only an explicit return to "Edit your list" arms this; never observe keyboard events. */
internal class ReviewComposerRevision {
    private var openedWith: String? = null
    fun begin(text: String) { openedWith = text.takeIf { it.isNotBlank() } }
    fun clear() { openedWith = null }
    fun consumeChanged(submitted: String): Boolean {
        val original = openedWith
        clear()
        return original != null && submitted.isNotBlank() && original.trim() != submitted.trim()
    }
}
