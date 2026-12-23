package com.example.beta

/** Read-only wire adapter for the private shelf preview. This type deliberately
 * exposes no cart, quantity, or execution conversion. It is not wired into the
 * normal request flow; callers must explicitly opt in to using this endpoint. */
internal object ShelfPreviewTransport {
    const val PATH = "/swiggy/intent/shelf-preview"
    const val CONTRACT = "grocery-shelf-preview-v1"
    const val PACK_CONTRACT = "grocery-shelf-pack-preview-v2"

    data class Request(val instruction: String, val provider: String, val addressId: String, val view: String? = null)

    data class Segment(
        val startUtf16: Int,
        val endUtf16: Int,
        val kind: String,
        val query: String,
        val shelf: Shelf?,
        val requested: Requested? = null,
    )

    data class Shelf(val status: String, val candidateCount: Int?, val offers: List<Offer>)

    data class Offer(
        val kind: String,
        val status: String,
        val label: String?,
        val observedPrice: String?,
        val sizeRelation: String? = null,
    )

    data class Measure(val ref: String, val value: Double, val unit: String)

    data class Requested(val state: String, val quantity: Measure?, val perPack: Measure?)

    data class Preview(val contractVersion: String, val segments: List<Segment>)

    fun requestBody(request: Request): String {
        require(request.view == null || request.view == "pack") { "Invalid preview view" }
        return encode(request,request.view)
    }

    /** The counted route owns both the requested view and the one acceptable response contract. */
    class CountedPost(source:String,provider:String,addressId:String,private val expected:CountedShelfReview.Contract) {
        private val instruction = source
        private val body = encode(Request(source,provider,addressId),expected.view)

        fun readOnce(post:(String,String)->String):List<CountedShelfReview.Row> =
            CountedShelfReview.parse(post(CountedShelfReview.PATH,body),instruction,expected)
    }

    private fun encode(request:Request,view:String?):String {
        require(request.instruction.isNotBlank()) { "Instruction must not be blank" }
        require(request.provider.isNotBlank()) { "Provider must not be blank" }
        require(request.addressId.isNotBlank()) { "Address ID must not be blank" }
        require(validUnicode(request.instruction) && validUnicode(request.provider) && validUnicode(request.addressId)) {
            "Invalid request Unicode"
        }
        return "{\"instruction\":${request.instruction.jsonString()}," +
            "\"provider\":${request.provider.jsonString()},\"addressId\":${request.addressId.jsonString()}" +
            (if (view != null) ",\"view\":${view.jsonString()}}" else "}")
    }

    fun parse(body: String, originalInstruction: String): Preview {
        return parseInternal(body, originalInstruction, pack = false)
    }

    /** Parses only the explicitly opted-in v2 pack-review contract. */
    fun parsePack(body: String, originalInstruction: String): Preview =
        parseInternal(body, originalInstruction, pack = true)

    private fun parseInternal(body: String, originalInstruction: String, pack: Boolean): Preview {
        require(originalInstruction.isNotBlank()) { "Instruction must not be blank" }
        require(validUnicode(originalInstruction)) { "Invalid instruction Unicode" }
        val root = JsonParser(body).parseStrict().asObject("response")
        root.requireKeys(setOf("contract_version", "segments"))
        val expectedContract = if (pack) PACK_CONTRACT else CONTRACT
        require(root.string("contract_version") == expectedContract) { "Wrong shelf preview contract" }
        val rows = (root["segments"] as? JsonValue.Arr)?.items ?: error("Segments must be an array")
        require(rows.isNotEmpty() && rows.size <= 251) { "Invalid segment count" }
        var cursor = 0
        val seenRefs = mutableListOf<Triple<String, Int, Int>>()
        val segments = rows.map { value ->
            val row = value.asObject("segment")
            val kind = row.string("kind")
            require(kind in setOf("product", "context", "unclear")) { "Invalid segment kind" }
            row.requireKeys(if (kind == "product") setOf("start_utf16", "end_utf16", "kind", "query", "shelf") +
                if (pack) setOf("requested") else emptySet()
                else setOf("start_utf16", "end_utf16", "kind", "query"))
            val start = row.integer("start_utf16")
            val end = row.integer("end_utf16")
            require(start == cursor && start < end && end <= originalInstruction.length) {
                "Segments must cover the instruction exactly and in order"
            }
            require(!splitsSurrogate(originalInstruction, start) && !splitsSurrogate(originalInstruction, end)) {
                "Segment splits a Unicode character"
            }
            val query = row.requiredString("query")
            val shelf = if (kind == "product") {
                require(query.isNotBlank() && query == query.trim() && query.codePointCount(0, query.length) <= 160) {
                    "Invalid product query"
                }
                val shelfValue = row["shelf"]
                require(shelfValue != null && shelfValue !is JsonValue.Null) { "Product segment is missing shelf data" }
                parseShelf(shelfValue, pack)
            } else {
                require(query.isEmpty()) { "Non-product query must be empty" }
                null
            }
            cursor = end
            val requested = if (pack && kind == "product")
                parseRequested(row["requested"] ?: error("Product is missing requested review"), originalInstruction, start, end, seenRefs)
            else null
            if (pack && shelf != null) {
                val hasProposedPackSize = requested?.state == "proposed" && requested.perPack?.unit in setOf("g", "kg", "ml", "l")
                require(shelf.offers.none { it.sizeRelation in setOf("equal", "different") } || hasProposedPackSize) {
                    "Positive size relation requires a proposed mass or volume pack size"
                }
            }
            Segment(start, end, kind, query, shelf, requested)
        }
        require(cursor == originalInstruction.length) { "Segments do not cover the instruction" }
        return Preview(expectedContract, segments)
    }

    private fun parseShelf(value: JsonValue, pack: Boolean): Shelf {
        val shelf = value.asObject("shelf")
        shelf.requireKeys(setOf("status", "candidate_count", "offers"))
        val status = shelf.string("status")
        require(status in setOf("returned", "no_candidates", "search_limit")) { "Invalid shelf status" }
        val countValue = shelf["candidate_count"] ?: error("Missing candidate count")
        val count = when (countValue) {
            JsonValue.Null -> null
            is JsonValue.Num -> countValue.raw.toIntOrNull()?.also { require(it >= 0) }
                ?: error("Invalid candidate count")
            else -> error("Invalid candidate count")
        }
        val offersValue = (shelf["offers"] as? JsonValue.Arr)?.items ?: error("Offers must be an array")
        require(offersValue.size <= 8) { "Too many offers" }
        val offers = offersValue.map { offerValue ->
            val offer = offerValue.asObject("offer")
            val allowed = setOf("kind", "status", "label", "observed_price") + if (pack) setOf("size_relation") else emptySet()
            require(offer.keys.all { it in allowed } &&
                offer.keys.containsAll(setOf("kind", "status"))) { "Unexpected offer fields" }
            val kind = offer.string("kind")
            val offerStatus = offer.string("status")
            val relation = if (pack) offer.string("size_relation").also {
                require(it in setOf("equal", "different", "unknown", "not_requested")) { "Invalid size relation" }
            } else null
            require(kind in setOf("same", "different", "unknown")) { "Invalid offer kind" }
            require(offerStatus in setOf("unverified_offer", "not_observed", "observed")) { "Invalid offer status" }
            require(relation !in setOf("equal", "different") || (offerStatus == "observed" && kind == "same")) {
                "Edition comparison requires an observed same-kind offer"
            }
            val (label, price) = when (offerStatus) {
                "unverified_offer" -> {
                    require(kind == "unknown" && !offer.containsKey("label") && !offer.containsKey("observed_price") &&
                        (!pack || relation !in setOf("equal", "different"))) {
                        "Unverified offer must be unknown without metadata"
                    }
                    null to null
                }
                "not_observed" -> {
                    require(kind == "unknown") { "Not-observed offer must be unknown" }
                    offer.requiredLabel() to offer.requiredPrice()
                }
                else -> offer.requiredLabel() to offer.requiredPrice()
            }
            Offer(kind, offerStatus, label, price, relation)
        }
        when (status) {
            "returned" -> require(count != null && count in 1..8 && offers.size == count) { "Inconsistent returned shelf" }
            "no_candidates" -> require(count == 0 && offers.isEmpty()) { "Inconsistent empty shelf" }
            "search_limit" -> require(count == null && offers.isEmpty()) { "Inconsistent limited shelf" }
        }
        return Shelf(status, count, offers)
    }

    private fun parseRequested(value: JsonValue, instruction: String, rowStart: Int, rowEnd: Int,
                               seen: MutableList<Triple<String, Int, Int>>): Requested {
        val obj = value.asObject("requested")
        obj.requireKeys(setOf("state", "quantity", "per_pack"))
        val state = obj.string("state")
        require(state in setOf("proposed", "not_stated", "needs_review")) { "Invalid requested state" }
        val quantity = parseMeasure(obj["quantity"] ?: error("Missing quantity"), setOf("count", "piece", "g", "kg", "ml", "l"), instruction, rowStart, rowEnd, seen)
        val perPack = parseMeasure(obj["per_pack"] ?: error("Missing per_pack"), setOf("g", "kg", "ml", "l", "piece"), instruction, rowStart, rowEnd, seen)
        if (state == "proposed") require(quantity != null || perPack != null) { "Proposed request needs a quantity or pack size" }
        else require(quantity == null && perPack == null) { "Non-proposed request cannot contain measures" }
        val phrase = instruction.substring(rowStart, rowEnd)
        val uncertainAbsence = state == "not_stated" &&
            (phrase.any(Char::isDigit) || ScopedInterpretedCardinal.hasUnboundWord(phrase))
        return Requested(if (uncertainAbsence) "needs_review" else state, quantity, perPack)
    }

    private fun parseMeasure(value: JsonValue, units: Set<String>, instruction: String, rowStart: Int, rowEnd: Int,
                             seen: MutableList<Triple<String, Int, Int>>): Measure? {
        if (value == JsonValue.Null) return null
        val obj = value.asObject("measure")
        obj.requireKeys(setOf("ref", "value", "unit"))
        val ref = obj.string("ref")
        val match = Regex("n(\\d+):(\\d+)").matchEntire(ref) ?: error("Invalid source reference")
        val start = match.groupValues[1].toIntOrNull() ?: error("Invalid source reference")
        val end = match.groupValues[2].toIntOrNull() ?: error("Invalid source reference")
        require(start >= rowStart && end <= rowEnd && start < end &&
            !splitsSurrogate(instruction, start) && !splitsSurrogate(instruction, end)) { "Reference outside product row or splits Unicode" }
        require(seen.none { (id, oldStart, oldEnd) -> id == ref || start < oldEnd && oldStart < end }) { "Duplicate or overlapping references" }
        seen += Triple(ref, start, end)
        val num = (obj["value"] as? JsonValue.Num)?.raw?.toDoubleOrNull() ?: error("Invalid measure value")
        require(num.isFinite() && num > 0 && num <= 1_000_000_000) { "Invalid measure value" }
        val unit = obj.string("unit")
        require(unit in units) { "Invalid measure unit" }
        val text = instruction.substring(start, end)
        val bound = parseIntentCorrectionAmount(text) ?: ScopedInterpretedCardinal.value(text)
        val wireNumber = (obj["value"] as JsonValue.Num).raw.toBigDecimal()
        require(bound != null && bound.compareTo(wireNumber) == 0 &&
            physicalUnitFollowsAt(instruction.substring(rowStart, rowEnd), start - rowStart, text, unit)) {
            "Measure must match its original number and unit"
        }
        if (unit in setOf("count", "piece")) require(num % 1.0 == 0.0 && num <= 999.0) { "Invalid count" }
        return Measure(ref, num, unit)
    }

    private fun splitsSurrogate(text: String, offset: Int): Boolean =
        offset in 1 until text.length && text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()

    private fun JsonValue.asObject(where: String): Map<String, JsonValue> =
        (this as? JsonValue.Obj)?.also { require(it.duplicateKeys.isEmpty()) { "Duplicate $where fields" } }?.members
            ?: error("$where must be an object")

    private fun Map<String, JsonValue>.string(name: String): String =
        (this[name] as? JsonValue.Str)?.value?.also { require(it.isNotBlank()) { "Invalid $name" } }
            ?: error("Missing or invalid $name")

    private fun Map<String, JsonValue>.requiredString(name: String): String =
        (this[name] as? JsonValue.Str)?.value ?: error("Missing or invalid $name")

    private fun Map<String, JsonValue>.integer(name: String): Int =
        ((this[name] as? JsonValue.Num)?.raw?.toIntOrNull()) ?: error("Missing or invalid $name")

    private fun Map<String, JsonValue>.requiredLabel(): String =
        (this["label"] as? JsonValue.Str)?.value?.also { require(it.isNotBlank()) { "Invalid label" } }
            ?: error("Missing or invalid label")

    private fun Map<String, JsonValue>.requiredPrice(): String {
        val raw = requireNotNull((this["observed_price"] as? JsonValue.Num)?.raw) { "Expected numeric observed price" }
        val price = raw.toBigDecimal()
        require(price.signum() > 0 && price <= 10_000_000.toBigDecimal()) { "Invalid observed price" }
        return raw
    }

    private fun Map<String, JsonValue>.requireKeys(expected: Set<String>) {
        require(keys == expected) { "Unexpected object fields" }
    }

    private fun validUnicode(value: String): Boolean = value.codePoints().noneMatch { it in 0xD800..0xDFFF }

    private fun String.jsonString(): String = buildString(length + 2) {
        append('"')
        for (char in this@jsonString) when (char) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000c' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (char.code < 0x20) append("\\u%04x".format(char.code)) else append(char)
        }
        append('"')
    }
}
