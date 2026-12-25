package com.example.beta

import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import com.example.beta.automation.IntentCartQuantityMode

/** An immutable server decision, never a catalogue to sort or a source of alternative items. */
internal class StandardCartReceipt private constructor(
    private val submittedWords: String, private val savedAddress: String, private val requestId: String,
    val rows: List<Row>, val plan: SwiggyMcpClient.CartPlan?, val expiresAt: Long?,
    internal val shopperPlanReviewOnly: Boolean = false,
    internal val shopperCart: Boolean = false,
) {
    internal class ShopperPlanInput(val words: String, val addressId: String, val requestId: String,
                                   val provider: String, val consentVersion: String)
    class Row(val source: String, val status: String, val reason: String, val offer: Offer?)
    class Offer(val name: String, val pack: String, val units: Int, val price: Long, val spin: String?, val sku: String?)
    // Transport capability for preview revisions only. Never persist, display or log.
    var editProof: String? = null
        private set
    fun attachEditProof(value:String?) {
        if (!shopperPlanReviewOnly) editProof=value?.takeIf { it.length in 1..8192 && it.all { ch -> ch.code in 33..126 } }
    }

    val requested = Collections.unmodifiableList(rows.filter { it.status == "selected" }.map {
        val o = requireNotNull(it.offer)
        SwiggyMcpClient.RequestedItem(requireNotNull(o.spin), o.units, o.name, requireNotNull(o.sku),
            if (shopperCart) IntentCartQuantityMode.TARGET else IntentCartQuantityMode.INCREMENT)
    })

    fun fresh(sent: Long, now: Long, epochSeconds: Long): Boolean =
        expiresAt != null && epochSeconds < expiresAt && SwiggyServerBasketBinding.withinTtl(sent, 90, now)

    fun belongsTo(words: String, address: String, id: String): Boolean =
        submittedWords == words && savedAddress == address && requestId == id

    fun permitsApply(words: String, address: String, id: String, token: String, sent: Long, now: Long, epochSeconds: Long): Boolean =
        !shopperPlanReviewOnly && belongsTo(words,address,id) && plan?.cartMutationEnabled == true && plan.confirmationToken == token &&
            fresh(sent,now,epochSeconds)

    companion object {
        const val PATH = "/swiggy/basket/standard-cart-plan"
        internal const val SHOPPER_PLAN_V4 = "shopper-plan-v4"

        /** A recommendation carries no mutation authority. Reconcile it with the public service's
         * signed v2 cart including every retained item. Only that service authenticates and consumes it. */
        fun fromShopperCart(draft: ShopperPreviewReceipt.ShopperCartDraft, plan: SwiggyMcpClient.CartPlan?): StandardCartReceipt {
            val r = draft.request
            val expiry = if (draft.targets.isEmpty()) {
                require(plan == null)
                null
            } else {
                requireNotNull(plan)
                require(isSafeSwiggyCartPlan(plan, draft.targets))
                val snap = requireNotNull(plan.snapshot)
                val token = requireNotNull(plan.confirmationToken)
                require(token.length <= CartReceiptWire.INLINE &&
                    token.matches(Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]{43}")))
                val json = Base64.getUrlDecoder().decode(token.substringBefore('.')).decodeToString(throwOnInvalidSequence = true)
                requireBoundedBasketJson(json)
                val claim = (JsonParser(json).parseStrict() as JsonValue.Obj).members
                require(claim.num("version") == 2L && claim.str("addressId") == r.address &&
                    SwiggyMcpClient.cartSnapshotItems(claim["proposedItems"]) == snap.proposedItems)
                val current = claim.getValue("cartAddressId")
                require(snap.existingItems.isEmpty() || current == JsonValue.Str(r.address) ||
                    current == JsonValue.Str(claim.opaque("expectedCartAddressId")))
                for (target in draft.targets) {
                    require(snap.existingItems.none { if (it.spinId == target.spinId) it.skuId != target.skuId
                        else it.skuId == target.skuId })
                }
                claim.num("expiresAt")
            }
            return StandardCartReceipt(r.words, r.address, r.requestId, draft.lines, plan, expiry, shopperCart = true)
        }
        fun enabledFor(flag: Boolean, selection: GroceryIntentSelection): Boolean =
            flag && selection == GroceryIntentSelection.Disabled
        // Keep the exact typed words (including newlines and Indic joiners), or refuse them
        // before review. Directional overrides and embedded control codes can conceal line text.
        fun reviewableWords(words: String): Boolean = words.length in 1..6000 && words.isNotBlank() &&
            words.codePoints().noneMatch { c -> c in 0xd800..0xdfff || c in 0x202a..0x202e ||
                c in 0x2066..0x2069 || Character.isISOControl(c) && c !in setOf(9,10,13) }
        private val separator = Regex("""(?:[ \t]*,[ \t]*(?:(?:and|aur)[ \t]+)?|[ \t]*\r?\n[ \t]*|[ \t]+(?:and|aur)[ \t]+)""", RegexOption.IGNORE_CASE)
        private val previewSeparator = Regex("""[ \t]+""")
        // v3 preview / v4 detached review only. Match gaps, never split user text.
        private const val pickJoin = "(?:and|aur|और)"
        private val pickSeparator = Regex(
            """(?:[ \t]*(?:[,;](?:[ \t]*\r?\n)?|\r?\n)[ \t]*(?:$pickJoin[ \t]+)?|[ \t]+$pickJoin[ \t]+)""",
            RegexOption.IGNORE_CASE)
        private fun previewSource(source: String): Boolean = source == source.trim() &&
            !source.equals("and", ignoreCase = true) && !source.equals("aur", ignoreCase = true)
        private fun JsonValue.obj(vararg keys: String) = (this as JsonValue.Obj).members.also { require(it.keys == keys.toSet()) }
        private fun Map<String,JsonValue>.str(key: String) = (getValue(key) as JsonValue.Str).value
        private fun Map<String,JsonValue>.num(key: String) = (getValue(key) as JsonValue.Num).raw.toLong()
        private fun Map<String,JsonValue>.label(key: String, max: Int = 512) = str(key).also { s ->
            require(s.isNotBlank() && s == s.trim() && s.length <= max && s.none(Char::isISOControl) &&
                s.codePoints().noneMatch { it in 0xd800..0xdfff || it in 0x202a..0x202e || it in 0x2066..0x2069 })
        }
        private fun Map<String,JsonValue>.opaque(key: String) = label(key,128).also { require(it.none(Char::isWhitespace)) }
        fun decode(raw: String, words: String, address: String, id: String): StandardCartReceipt {
            require(reviewableWords(words) && StandardServerReview.validRequest(words,address,id) &&
                raw.length <= StandardServerReview.MAX_BYTES)
            requireBoundedBasketJson(raw)
            return decodeTree(JsonParser(raw).parseStrict(),words,address,id)
        }
        // Isolated review consumer. The expected provider/grant comes from the caller, not the receipt.
        @JvmName("decodeShopperPlan")
        internal fun decodeShopperPlan(raw: String, input: ShopperPlanInput): StandardCartReceipt {
            require(input.consentVersion == SHOPPER_PLAN_V4 && ShopperPreviewSession.permitted(input.provider))
            require(reviewableWords(input.words) && StandardServerReview.validRequest(input.words,input.addressId,input.requestId) &&
                raw.length <= StandardServerReview.MAX_BYTES)
            requireBoundedBasketJson(raw)
            return decodeTree(JsonParser(raw).parseStrict(),input.words,input.addressId,input.requestId,shopper = input)
        }
        fun decodeRevision(raw:String,address:String,previous:String,id:String):Pair<String,StandardCartReceipt>{
            require(raw.length<=StandardServerReview.MAX_BYTES && previous!=id)
            requireBoundedBasketJson(raw)
            val f=JsonParser(raw).parseStrict().obj("version","previousRequestId","requestId","instruction","receipt")
            require(f.str("version")=="standard-cart-revision-v1" && f.str("previousRequestId")==previous && f.str("requestId")==id)
            val words=f.str("instruction")
            require(reviewableWords(words) && StandardServerReview.validRequest(words,address,id))
            return words to decodeTree(f.getValue("receipt"),words,address,id)
        }
        internal fun checkedRows(entriesValue: JsonValue, words: String): List<Row> =
            checkedRows(entriesValue, words, shopperPreview = false, allowPickSuggestions = false)

        internal fun checkedShopperPreviewRows(entriesValue: JsonValue, words: String, allowPickSuggestions: Boolean): List<Row> =
            checkedRows(entriesValue, words, shopperPreview = true, allowPickSuggestions = allowPickSuggestions)

        private fun checkedRows(entriesValue: JsonValue, words: String, shopperPreview: Boolean,
                                allowPickSuggestions: Boolean): List<Row> {
            val entries = (entriesValue as JsonValue.Arr).items
            require(entries.size in 1..25)
            var end = 0
            var previousSource = ""
            val rows = entries.mapIndexed { i, entry ->
                val f = entry.obj("source","status","reason","offer")
                val source = f.str("source")
                val start = words.indexOf(source,end)
                require(source.isNotBlank() && start >= end)
                val gap = words.substring(end,start)
                if (allowPickSuggestions) require(previewSource(source) && source != "और")
                val boundary = if (allowPickSuggestions) pickSeparator else separator
                require(if (i == 0) gap.isBlank() else boundary.matches(gap) ||
                    (shopperPreview && previewSeparator.matches(gap) &&
                        previewSource(previousSource) && previewSource(source)))
                end = start + source.length
                previousSource = source
                val status = f.str("status")
                val reason = f.str("reason")
                val value = f.getValue("offer")
                val offer = when (status) {
                    "selected","suggested" -> {
                        val selected = status == "selected"
                        require(if (selected) reason == "matched" else reason == "flavour_unconfirmed" ||
                            (allowPickSuggestions && (reason == "check_product" || reason == "closest_size")))
                        val o = if (selected) value.obj("name","pack","cartUnits","unitPricePaise","spinId","skuId")
                            else value.obj("name","pack","cartUnits","unitPricePaise")
                        Offer(o.label("name"),o.label("pack"),o.num("cartUnits").also { require(it in 1..20) }.toInt(),
                            o.num("unitPricePaise").also { require(it in 1..100_000_000) },
                            if (selected) o.opaque("spinId") else null, if (selected) o.opaque("skuId") else null)
                    }
                    "not_matched" -> { require(value === JsonValue.Null && reason in setOf("no_verified_match","wrong_form","insufficient_evidence","unsupported_request")); null }
                    else -> error("Unknown row")
                }
                Row(source,status,reason,offer)
            }
            require(words.substring(end).isBlank())
            val selected = rows.filter { it.status == "selected" }
            require(selected.distinctBy { it.offer!!.spin }.size == selected.size &&
                selected.distinctBy { it.offer!!.sku }.size == selected.size &&
                selected.all { s -> rows.count { it.source == s.source } == 1 } &&
                selected.sumOf { it.offer!!.units } <= 100 &&
                selected.sumOf { it.offer!!.units * it.offer.price } <= 100_000_000L)
            return Collections.unmodifiableList(rows)
        }

        private fun decodeTree(tree:JsonValue,words:String,address:String,id:String,
                               shopper: ShopperPlanInput? = null):StandardCartReceipt{
            val root = if (shopper == null) tree.obj("version","requestId","addressId","rows","plan")
                else tree.obj("version","mode","provider","consentVersion","requestId","addressId","rows","plan").also {
                    require(it.str("mode") == "shopper" && it.str("provider") == shopper.provider &&
                        it.str("consentVersion") == shopper.consentVersion)
                }
            require(root.str("version") == (if (shopper == null) "standard-cart-plan-v1" else SHOPPER_PLAN_V4) &&
                root.str("requestId") == id && root.str("addressId") == address)
            val rows = if (shopper != null) checkedShopperPreviewRows(root.getValue("rows"),words,allowPickSuggestions = true)
                else checkedRows(root.getValue("rows"),words)
            val selected = rows.filter { it.status == "selected" }
            val value = root.getValue("plan")
            if (selected.isEmpty()) {
                require(value === JsonValue.Null)
                return StandardCartReceipt(words,address,id,rows,null,null,shopperPlanReviewOnly = shopper != null)
            }
            val fields = (value as JsonValue.Obj).members
            val p = value.obj("existingItems","proposedItems","changes","confirmationToken","reviewBasis",
                "expiresAt","cartMutationEnabled","standardSelectionDigest",
                *if ("confirmationPayload" in fields) arrayOf("confirmationPayload") else emptyArray())
            val plan = SwiggyMcpClient.parseCartPlan(value as JsonValue.Obj)
            val expiry = p.num("expiresAt").also { require(it > 0) }
            val digest = if (shopper == null) selectionDigest(words,address,id,selected)
                else selectionDigest(listOf(SHOPPER_PLAN_V4,shopper.provider,id,address,words),selected)
            if (shopper != null) require(p.getValue("cartMutationEnabled") == JsonValue.Bool(false))
            require(p.str("standardSelectionDigest") == digest)
            // Compare the signed payload with the sibling response before showing it. Only the
            // backend verifies the HMAC and can consume the nonce. No local signature authority.
            val token = requireNotNull(plan.confirmationToken)
            require(token.length <= CartReceiptWire.MAX_COMPLETE &&
                token.matches(Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]{43}")))
            val tokenJson = Base64.getUrlDecoder().decode(token.substringBefore('.')).decodeToString(throwOnInvalidSequence = true)
            requireBoundedBasketJson(tokenJson)
            val claim = (JsonParser(tokenJson).parseStrict() as JsonValue.Obj).members
            require(claim.num("version") == (if (shopper == null) 2L else 4L) && claim.str("standardSelectionDigest") == digest &&
                claim.str("addressId") == address && claim.num("expiresAt") == expiry &&
                claim.getValue("proposedItems") == p.getValue("proposedItems"))
            val snap = requireNotNull(plan.snapshot)
            if (shopper != null) {
                require(claim.keys == setOf("version","mode","provider","consentVersion","installationId","addressId",
                    "expectedCartAddressId","cartAddressId","currentFingerprint","proposedItems","standardSelectionDigest","nonce","expiresAt"))
                require(claim.str("mode") == "shopper" && claim.str("provider") == shopper.provider &&
                    claim.str("consentVersion") == shopper.consentVersion)
                claim.opaque("installationId")
                val expectedAddress = claim.opaque("expectedCartAddressId")
                val cartAddress = claim.getValue("cartAddressId").let {
                    if (it === JsonValue.Null) null else claim.opaque("cartAddressId")
                }
                require(snap.existingItems.isEmpty() || cartAddress == address || cartAddress == expectedAddress)
                require(claim.str("currentFingerprint").matches(Regex("[0-9a-f]{64}")) &&
                    claim.str("nonce").matches(Regex("[A-Za-z0-9_-]{32}")))
            }
            val before = snap.existingItems.associateBy { it.spinId }
            val expected = before.toMutableMap()
            val selectedSpins = selected.map { it.offer!!.spin }.toSet()
            fun snapshotRows(key: String) = (p.getValue(key) as JsonValue.Arr).items
                .map { (it as JsonValue.Obj).members }.associateBy { it.str("spinId") }
            val beforeRows = snapshotRows("existingItems")
            val afterRows = snapshotRows("proposedItems")
            val rawChanges = (p.getValue("changes") as JsonValue.Arr).items.map {
                it.obj("spinId","displayName","fromQuantity","toQuantity")
            }.associateBy { it.str("spinId") }
            require(beforeRows.filterKeys { it !in selectedSpins } == afterRows.filterKeys { it !in selectedSpins })
            require(selectedSpins.none { "providerManagedFree" in beforeRows[it].orEmpty() ||
                "providerManagedFree" in afterRows[it].orEmpty() })
            require(snap.reviewBasis != null && before.size == snap.existingItems.size &&
                plan.changes.size == selected.size && plan.changes.distinctBy { it.spinId }.size == selected.size)
            selected.forEach { row ->
                val o = row.offer!!
                val previous = before[o.spin]
                if (shopper != null) require(before.values.none { it.spinId != o.spin && it.skuId == o.sku })
                require(previous == null || previous.skuId == o.sku)
                val from = previous?.quantity ?: 0
                val to = from + o.units
                require(to <= 20)
                val change = plan.changes.single { it.spinId == o.spin }
                val codepoints = o.name.codePoints().limit(200).toArray()
                val nativeDisplay = String(codepoints,0,codepoints.size)
                require(change.fromQuantity == from && change.toQuantity == to &&
                    rawChanges[o.spin]?.str("displayName") == nativeDisplay)
                expected[o.spin!!] = SwiggyMcpClient.CartPlanItem(o.spin,to,o.sku)
            }
            require(snap.proposedItems.size == expected.size && snap.proposedItems.associateBy { it.spinId } == expected)
            // The v4 consumer has no confirmation or revision capability, even in process.
            return StandardCartReceipt(words,address,id,Collections.unmodifiableList(rows),
                if (shopper == null) plan else plan.copy(confirmationToken = null,
                    changes = Collections.unmodifiableList(plan.changes),
                    snapshot = snap.copy(existingItems = Collections.unmodifiableList(snap.existingItems),
                        proposedItems = Collections.unmodifiableList(snap.proposedItems))),
                expiry,shopperPlanReviewOnly = shopper != null)
        }

        internal fun selectionDigest(words: String, address: String, id: String, selected: List<Row>): String =
            selectionDigest(listOf("standard-cart-selection-v1",id,address,words),selected)

        private fun selectionDigest(prefix: List<String>, selected: List<Row>): String {
            val sha = MessageDigest.getInstance("SHA-256")
            fun field(s: String) {
                val bytes = s.toByteArray(Charsets.UTF_8)
                sha.update((bytes.size.toString()+":").toByteArray(Charsets.US_ASCII))
                sha.update(bytes)
            }
            (prefix + selected.size.toString()).forEach(::field)
            for (row in selected) {
                val o = requireNotNull(row.offer)
                listOf(row.source,requireNotNull(o.spin),requireNotNull(o.sku),o.name,o.pack,o.units.toString(),o.price.toString()).forEach(::field)
            }
            return sha.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT,it) }
        }
    }
}
