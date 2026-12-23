package com.example.beta

/** Private display contract only: no seller IDs, selected offers, cart items, or executable actions. */
internal object CountedShelfReview {
    const val BASE = "https://counted-shelf-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
    const val PATH = "/swiggy/intent/counted-shelf-preview"
    fun enabled(debug: Boolean, checkout: Boolean, endpoint: String?) = debug && !checkout && endpoint == BASE
    fun explicitProvider(selection: GroceryIntentSelection): GroceryIntentProvider? =
        (selection as? GroceryIntentSelection.Enabled)?.takeIf { it.contract == GroceryIntentContract.INTERPRETED }
            ?.provider?.takeIf { it != GroceryIntentProvider.AUTO }

    fun localScreen(readings: List<String>, close: () -> Unit) = SwiggyStepScreen("Swiggy Instamart",
        "Review your list", if (readings.isEmpty()) "Standard matching could not verify this wording. Please edit your list."
        else "Standard matching read your list on this device. These items have not been checked against the shop.",
        "No AI provider, shop search or cart was contacted.",
        rows=readings.map { SwiggyStepRow(it, badge="Not checked", tone=SwiggyStepTone.AMBER) },
        blockedPrimaryLabel="Add to cart", tertiary=SwiggyStepAction("Close preview",close), cancel=close)

    enum class State { HELD, LISTING_ONLY, UNPRICED, PRICED }
    enum class Contract(val version:String,val view:String?) {
        LEGACY("counted-shelf-preview-v1",null),
        INDIVIDUALS("counted-shelf-individuals-v1","individuals"),
    }
    fun privateContract(debug:Boolean,checkout:Boolean,endpoint:String?,individuals:Boolean):Contract? = when {
        !enabled(debug,checkout,endpoint) -> null
        individuals -> Contract.INDIVIDUALS
        else -> Contract.LEGACY
    }
    class Row(val source: String, val count: Int, val outer: String?, val state: State, val listing: String?, val paise: Long?)

    private val forms = setOf("pack","packet","bag","bottle","carton","can","tin","tub","jar","box","bar",
        "block","loaf","bunch","roll","refill","pouch","sachet","tube")
    private val rowKeys = setOf("start_utf16","end_utf16","count","outer","state","listing","unit_paise")
    private fun JsonValue.obj(keys: Set<String>) = (this as JsonValue.Obj).members.also { require(it.keys == keys) }
    private fun Map<String,JsonValue>.text(k: String) = (getValue(k) as JsonValue.Str).value
    private fun Map<String,JsonValue>.int(k: String) = (getValue(k) as JsonValue.Num).raw.toInt()
    private fun safeLabel(s: String): Boolean = s.isNotBlank() && s == s.trim() && s.codePoints().noneMatch {
        Character.isISOControl(it) || Character.getType(it) in setOf(Character.FORMAT.toInt(), Character.SURROGATE.toInt(),
            Character.LINE_SEPARATOR.toInt(),Character.PARAGRAPH_SEPARATOR.toInt()) }

    fun parse(body: String, source: String): List<Row> = parse(body,source,Contract.LEGACY)

    fun parse(body: String, source: String, expected: Contract): List<Row> {
        require(body.length in 1..65536 && source.isNotBlank() && source.codePoints().noneMatch { it in 0xd800..0xdfff })
        val individuals = expected == Contract.INDIVIDUALS
        val rootKeys = if (individuals) setOf("contract_version","source_product_spans","rows") else setOf("contract_version","rows")
        val root = JsonParser(body).parseStrict().obj(rootKeys)
        require(root.text("contract_version") == expected.version)
        val rows = (root.getValue("rows") as JsonValue.Arr).items
        require(rows.size in 1..20)
        // The reader's pre-seller projection must survive every downstream stage, in order.
        // This witnesses row transport, not whether the reader understood every product.
        val spans = if (individuals) (root.getValue("source_product_spans") as JsonValue.Arr).items
            .also { require(it.size == rows.size) } else null
        var previousEnd = 0
        fun boundary(i: Int) = i !in 1 until source.length || !(source[i-1].isHighSurrogate() && source[i].isLowSurrogate())
        return rows.mapIndexed { index,row ->
            val fields = row.obj(rowKeys)
            val start = fields.int("start_utf16")
            val end = fields.int("end_utf16")
            require(start >= previousEnd && end > start && end <= source.length && boundary(start) && boundary(end))
            if (spans != null) {
                val pair = (spans[index] as JsonValue.Arr).items
                require(pair.size == 2 && (pair[0] as? JsonValue.Num)?.raw == start.toString() &&
                    (pair[1] as? JsonValue.Num)?.raw == end.toString())
            }
            previousEnd = end
            val quote = source.substring(start,end).also { s -> require(s.isNotBlank()) }
            val count = fields.int("count").also { n -> require(n in 1..999) }
            val outer = if (fields["outer"] == JsonValue.Null) null else fields.text("outer").also { f ->
                require(f in forms || expected == Contract.INDIVIDUALS && f == "piece")
            }
            val state = when (fields.text("state")) {
                "held" -> State.HELD
                "listing_only" -> State.LISTING_ONLY
                "unpriced" -> State.UNPRICED
                "priced" -> State.PRICED
                else -> error("Unknown preview state")
            }
            val listing = if (fields["listing"] == JsonValue.Null) null else fields.text("listing").also { label ->
                require(label.codePointCount(0,label.length) <= 345 && safeLabel(label))
            }
            val paise = if (fields["unit_paise"] == JsonValue.Null) null else fields.int("unit_paise").also { n ->
                require(n in 1..100_000_000)
            }.toLong()
            require((state != State.HELD) == (listing != null) && (state == State.PRICED) == (paise != null))
            require(state == State.HELD || count <= 20 && outer != null)
            Row(quote,count,outer,state,listing,paise)
        }
    }

    fun screen(rows: List<Row>, close: () -> Unit): SwiggyStepScreen {
        val cards = rows.map { row ->
            val request = "Requested count: ${row.count}" + (row.outer?.let { " · $it" } ?: "")
            val price = row.paise
            val detail = listOfNotNull(request, row.listing?.let { "Shop sells: $it" }, when (row.state) {
                State.HELD -> "No matching pack was confirmed."
                State.LISTING_ONLY -> "The shop listing does not confirm the requested sale unit or quantity."
                State.UNPRICED -> "Price not shown by shop."
                State.PRICED -> swiggyUnitAndLinePrice(requireNotNull(price), price * row.count, row.count)
            }).joinToString("\n")
            SwiggyStepRow(title = "You asked for: ${row.source}", detail = detail, badge = when (row.state) {
                State.HELD -> "No match confirmed"
                State.LISTING_ONLY -> "Sale unit not confirmed"
                State.UNPRICED -> "Price unavailable"
                State.PRICED -> "Priced listing"
            }, tone = if (price == null) SwiggyStepTone.AMBER else SwiggyStepTone.NEUTRAL)
        }
        val subtotal = rows.filter { it.paise != null }
        val amount = if (subtotal.isEmpty()) "not available" else showSwiggyRupees(subtotal.sumOf { requireNotNull(it.paise) * it.count })
        return SwiggyStepScreen(eyebrow="Swiggy Instamart", title="Review your basket",
            message="Priced item subtotal: $amount. Priced items: ${subtotal.size} of ${rows.size}.",
            caption="This is a read-only preview. No product is selected or added to your cart.",
            rows=cards, blockedPrimaryLabel="Add to cart", tertiary=SwiggyStepAction("Close preview", close), cancel=close)
    }
}
