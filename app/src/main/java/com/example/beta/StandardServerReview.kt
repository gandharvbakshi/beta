package com.example.beta

/** A display-only result. There are deliberately no identifiers that a cart endpoint accepts. */
internal class StandardServerReview private constructor(val rows: List<Row>) {
    class Row internal constructor(val source: String, val status: String, val reason: String, val offer: Offer?)
    class Offer internal constructor(val name: String, val pack: String, val cartUnits: Int, val unitPricePaise: Long)

    companion object {
        /** Project validated choices to the existing display-only list; discard seller IDs. */
        fun fromPreview(receipt: ShopperPreviewReceipt) = StandardServerReview(receipt.rows.map { row ->
            Row(row.source, row.status, row.reason, row.offer?.let { Offer(it.name,it.pack,it.units,it.price) })
        })

        const val PATH = "/swiggy/basket/standard-review"
        const val MAX_BYTES = 128 * 1024
        const val OPTIONS_HEADER = "X-Beta-Review-Options"
        const val ORDINARY_SUGGESTIONS = "ordinary-suggestions-v1"
        fun canRequestSuggestions(method: String, path: String, privateReview: Boolean) =
            privateReview && method == "POST" && path == PATH
        private val uuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
        // Transport coverage only: every non-separator character in the submitted list must
        // occur in exactly one displayed source slice. Do not interpret nouns, packs or intent.
        private val separator = Regex("""(?:[ \t]*,[ \t]*(?:(?:and|aur)[ \t]+)?|[ \t]*\r?\n[ \t]*|[ \t]+(?:and|aur)[ \t]+)""", RegexOption.IGNORE_CASE)
        private val holdReasons = setOf("no_verified_match", "wrong_form", "insufficient_evidence", "unsupported_request")

        fun validRequest(instruction: String, address: String, id: String): Boolean =
            instruction.length in 1..6000 && instruction.isNotBlank() &&
                instruction.codePoints().noneMatch { it in 0xD800..0xDFFF } &&
                address.length in 1..128 && address.none { it.isWhitespace() || it.isISOControl() } && uuid.matches(id)

        private fun JsonValue.obj(vararg keys: String) =
            (this as JsonValue.Obj).members.also { require(it.keys == keys.toSet()) }
        private fun Map<String, JsonValue>.str(key: String) = (getValue(key) as JsonValue.Str).value
        private fun Map<String, JsonValue>.positive(key: String, max: Long) =
            (getValue(key) as JsonValue.Num).raw.toLong().also { require(it in 1..max) }
        private fun Map<String, JsonValue>.label(key: String) = str(key).also { text ->
            require(text.length in 1..512 && text.isNotBlank() && text.none { it.isISOControl() } &&
                text.codePoints().noneMatch { it in 0xD800..0xDFFF || it in 0x202A..0x202E || it in 0x2066..0x2069 })
        }

        fun decode(body: String, instruction: String, address: String, id: String,
                   allowOrdinarySuggestions: Boolean = false): StandardServerReview {
            require(validRequest(instruction, address, id) && body.length <= MAX_BYTES)
            requireBoundedBasketJson(body)
            val root = JsonParser(body).parseStrict().obj("version", "requestId", "addressId", "rows")
            require(root.str("version") == "standard-review-v1" && root.str("requestId") == id && root.str("addressId") == address)
            val entries = (root.getValue("rows") as JsonValue.Arr).items
            require(entries.size in 1..25)
            var end = 0
            val rows = entries.mapIndexed { index, entry ->
                val row = entry.obj("source", "status", "reason", "offer")
                val source = row.str("source")
                val start = instruction.indexOf(source, end)
                require(source.isNotBlank() && start >= end)
                val gap = instruction.substring(end, start)
                require(if (index == 0) gap.isBlank() else separator.matches(gap))
                end = start + source.length
                val reason = row.str("reason")
                val status = row.str("status")
                val rawOffer = row.getValue("offer")
                val offer = when (status) {
                    "selected", "suggested" -> {
                        require(if (status == "selected") reason == "matched"
                                else allowOrdinarySuggestions && reason == "flavour_unconfirmed")
                        val fields = rawOffer.obj("name", "pack", "cartUnits", "unitPricePaise")
                        Offer(fields.label("name"), fields.label("pack"), fields.positive("cartUnits", 999).toInt(),
                            fields.positive("unitPricePaise", 1_000_000_000))
                    }
                    "not_matched" -> { require(reason in holdReasons && rawOffer === JsonValue.Null); null }
                    else -> error("Unknown review status")
                }
                Row(source, status, reason, offer)
            }
            require(instruction.substring(end).isBlank())
            return StandardServerReview(java.util.Collections.unmodifiableList(rows))
        }
    }
}
