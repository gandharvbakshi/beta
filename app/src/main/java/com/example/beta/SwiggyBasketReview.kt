package com.example.beta

import java.util.Collections
import java.util.UUID

/** Immutable negotiated basket receipt. Identity equality; invalid wire is rejected whole.
 * This object grants no cart, checkout, or persistence authority. */
internal class SwiggyBasketReview private constructor(
    val contractVersion: String,
    val reviewId: String,
    val addressId: String,
    val instruction: String,
    val provider: String,
    val expiresInSeconds: Int,
    val coverageClear: Boolean,
    val complete: Boolean,
    val totalEstimatePaise: Long,
    val warnings: List<String>,
    val disclosures: List<Disclosure>,
    val rows: List<Row>,
) {
    val actionAllowed: Boolean = false
    private val reviewText: SwiggyQuantityReviewText
    val requiresAcknowledgement: Boolean

    init {
        val fulfillment = freeze(disclosures.filter { it.fulfillmentNote() }.map { it.source.text })
        val unresolved = freeze(disclosures.filter { it.unresolvedNote() }.map { it.source.text })
        reviewText = SwiggyQuantityReviewText(unresolved = unresolved, fulfillment = fulfillment)
        requiresAcknowledgement = rows.any { it.selected == null } ||
            fulfillment.isNotEmpty() || unresolved.isNotEmpty()
    }

    fun toReviewText(): SwiggyQuantityReviewText = reviewText

    override fun toString(): String = "SwiggyBasketReview(<redacted>)"

    internal data class Source(val text: String, val startUtf16: Int, val endUtf16: Int) {
        fun overlaps(other: Source): Boolean = startUtf16 < other.endUtf16 && other.startUtf16 < endUtf16
        override fun toString(): String = "SwiggyBasketReview.Source(<redacted>)"
    }

    internal enum class QuantityBasis { DEFAULT_ONE, STATED, CONVERTED }

    internal data class Offer(
        val spinId: String,
        val skuId: String,
        val name: String,
        val variant: String,
        val cartUnits: Int,
        val unitPricePaise: Long,
        val linePricePaise: Long,
        val previouslyBought: Boolean,
        val maxUnits: Int,
        val quantityMode: String,
        val quantityBasis: QuantityBasis,
    ) {
        override fun toString(): String = "SwiggyBasketReview.Offer(<redacted>)"
    }

    /** A possible reading of this original clause, never a selected offer or a payable line. */
    internal data class PacketReading(
        val rowId: String, val source: Source, val spinId: String, val skuId: String, val name: String,
        val variant: String, val listingUnits: Int, val maxUnits: Int, val unitPricePaise: Long, val linePricePaise: Long,
    ) {
        override fun toString(): String = "SwiggyBasketReview.PacketReading(<redacted>)"
    }

    internal data class Row @JvmOverloads constructor(
        val id: String,
        val source: Source,
        val name: String,
        val selected: Offer?,
        val choices: List<Offer>,
        val reason: String?,
        val requirements: List<AttachedRequirement> = emptyList(),
        val packetReading: PacketReading? = null,
        val namedMetricSku: String? = null,
        val sellerFact: String? = null,
        val heldChoiceFact: String? = null,
    ) {
        override fun toString(): String = "SwiggyBasketReview.Row(<redacted>)"
    }

    internal data class Disclosure(
        val id: String,
        val kind: String,
        val source: Source,
        val disposition: String,
        val rowIds: List<String>,
        val scope: Scope? = null,
    ) {
        override fun toString(): String = "SwiggyBasketReview.Disclosure(<redacted>)"
    }

    internal data class Requirement(
        val id: String,
        val source: Source,
        val kind: String,
        val ingredientPredicates: List<IngredientPredicate>,
    ) {
        override fun toString(): String = "SwiggyBasketReview.Requirement(<redacted>)"
    }

    internal data class AttachedRequirement(
        val origin: String,
        val elementId: String?,
        val requirement: Requirement,
    ) {
        override fun toString(): String = "SwiggyBasketReview.AttachedRequirement(<redacted>)"
    }

    internal data class Scope(val applied: Boolean, val anchor: Source, val requirements: List<Requirement>) {
        override fun toString(): String = "SwiggyBasketReview.Scope(<redacted>)"
    }

    companion object {
        internal const val CONTRACT = "swiggy-basket-review-v2"
        internal const val SCOPED_CONTRACT = "swiggy-basket-review-v3"

        @JvmOverloads fun parse(
            body: String,
            expectedInstruction: String,
            expectedAddress: String,
            expectedProvider: String,
            expectedContract: String = CONTRACT,
            packetReadings: Boolean = false,
        ): SwiggyBasketReview? = try {
            decode(body, expectedInstruction, expectedAddress, expectedProvider, expectedContract, packetReadings)
        } catch (_: RuntimeException) {
            null
        }

        internal fun parseNamedMetricFlight(body: String, instruction: String, address: String, provider: String): SwiggyBasketReview? = try {
            decode(body, instruction, address, provider, SCOPED_CONTRACT, packetReadings = false, namedMetrics = true)
        } catch (_: RuntimeException) {
            null
        }

        internal fun parseEditionMetricFlight(body: String, instruction: String, address: String, provider: String): SwiggyBasketReview? = try {
            decode(body, instruction, address, provider, SCOPED_CONTRACT,
                packetReadings = false, namedMetrics = true, editionMetrics = true)
        } catch (_: RuntimeException) {
            null
        }

        /** Negotiated reads retain a valid base receipt even if no optional reading can be used. */
        internal fun parsePacketReadingFlight(body: String, instruction: String, address: String, provider: String): SwiggyBasketReview? = try {
            requireBoundedBasketJson(body)
            val root = JsonParser(body).parseStrict().fields(ROOT_KEYS)
            try {
                decodeRoot(root, instruction, address, provider, SCOPED_CONTRACT, packetReadings = true)
            } catch (invalid: RuntimeException) {
                // Discard the whole optional channel. Preserve every root/base fact and every other row key.
                val rows = root.array("rows")
                if (rows.none { it is JsonValue.Obj && "packetReading" in it.members }) throw invalid
                val baseRows = rows.map { row ->
                    if (row is JsonValue.Obj && "packetReading" in row.members)
                        row.copy(members = row.members - "packetReading") else row
                }
                decodeRoot(root + ("rows" to JsonValue.Arr(baseRows)), instruction, address, provider, SCOPED_CONTRACT,
                    packetReadings = false)
            }
        } catch (_: RuntimeException) {
            null
        }

        private fun decode(
            body: String,
            expectedInstruction: String,
            expectedAddress: String,
            expectedProvider: String,
            expectedContract: String,
            packetReadings: Boolean,
            namedMetrics: Boolean = false,
            editionMetrics: Boolean = false,
        ): SwiggyBasketReview {
            requireBoundedBasketJson(body)
            val root = JsonParser(body).parseStrict().fields(ROOT_KEYS)
            return decodeRoot(root, expectedInstruction, expectedAddress, expectedProvider, expectedContract,
                packetReadings, namedMetrics, editionMetrics)
        }

        private fun decodeRoot(
            root: Map<String, JsonValue>, expectedInstruction: String, expectedAddress: String,
            expectedProvider: String, expectedContract: String, packetReadings: Boolean, namedMetrics: Boolean = false,
            editionMetrics: Boolean = false,
        ): SwiggyBasketReview {
            require(expectedContract == CONTRACT || expectedContract == SCOPED_CONTRACT)
            val scoped = expectedContract == SCOPED_CONTRACT
            require(!(packetReadings && namedMetrics) && (!(packetReadings || namedMetrics) || scoped))
            require(!editionMetrics || namedMetrics)
            require(root.text("contract_version") == expectedContract)
            val instruction = root.text("instruction")
            require(instruction.isNotBlank() && instruction == expectedInstruction &&
                instruction.length <= MAX_INSTRUCTION && instruction.wellFormed())
            val addressId = root.text("addressId")
            require(addressId == expectedAddress && addressId.length in 1..MAX_ADDRESS &&
                addressId.wellFormed() && addressId.none { it.isISOControl() })
            val provider = root.text("provider")
            require(provider in PROVIDERS && (expectedProvider == "auto" || provider == expectedProvider))
            val reviewId = root.text("reviewId")
            require(runCatching { UUID.fromString(reviewId).toString() == reviewId }.getOrDefault(false))
            val ttl = root.long("expiresInSeconds")
            require(ttl >= 1L)
            val coverageClear = root.bool("coverageClear")
            val complete = root.bool("complete")
            require(!root.bool("actionAllowed"))
            val totalEstimatePaise = root.long("totalEstimatePaise")
            val warnings = root.array("warnings").map { (it as? JsonValue.Str)?.value ?: fail() }
            require(warnings.size <= WARNINGS.size && warnings.distinct().size == warnings.size &&
                warnings.all { it in WARNINGS })
            val rows = parseRows(root.array("rows"), instruction, scoped, packetReadings, namedMetrics, editionMetrics)
            val disclosures = parseDisclosures(root.array("disclosures"), instruction, rows.map { it.id }.toSet(), scoped)
            if (scoped) requireScopeBindings(rows, disclosures, instruction)
            requireConsistent(rows)
            val blocking = disclosures.filter { it.blocksCoverage() }
            val blocked = blockedRows(rows, disclosures, blocking)
            require(rows.none { it.selected != null && it.id in blocked })
            require(coverageClear == blocked.isEmpty())
            if (rows.any { it.packetReading != null }) {
                require(coverageClear && warnings.isEmpty() && rows.all { it.requirements.isEmpty() })
                require(disclosures.all { d -> d.kind == "uncovered" && d.disposition == "neutral" &&
                    d.rowIds.isEmpty() && d.scope == null && rows.none { it.source.overlaps(d.source) } })
                // Do not take a producer's "neutral" vote as proof about withheld source text.
                require(instruction.substring(0, rows.first().source.startUtf16).isBlank())
                require(rows.zipWithNext().all { (a, b) ->
                    PACKET_LIST_LINK.matches(instruction.substring(a.source.endUtf16, b.source.startUtf16))
                })
                require(PACKET_LIST_END.matches(instruction.substring(rows.last().source.endUtf16)))
                require(groceryIntentParserClauseScopeProven(instruction, rows.map { it.source.text }))
                requirePacketFactsConsistent(rows)
            }
            require(complete == (coverageClear && rows.all { it.selected != null }))
            require(selectedTotal(rows) == totalEstimatePaise)
            return SwiggyBasketReview(
                expectedContract, reviewId, addressId, instruction, provider, minOf(ttl, MAX_TTL).toInt(), coverageClear, complete,
                totalEstimatePaise, freeze(warnings), freeze(disclosures), freeze(rows),
            )
        }

        private fun parseRows(values: List<JsonValue>, instruction: String, scoped: Boolean,
                              packetReadings: Boolean, namedMetrics: Boolean, editionMetrics: Boolean): List<Row> {
            require(values.size in 1..MAX_ROWS)
            var previousEnd = 0
            return values.mapIndexed { index, value ->
                val row = parseRow(value, index, instruction, previousEnd, scoped, packetReadings, namedMetrics, editionMetrics)
                previousEnd = row.source.endUtf16
                row
            }
        }

        private fun parseRow(value: JsonValue, index: Int, instruction: String, previousEnd: Int, scoped: Boolean,
                             packetReadings: Boolean, namedMetrics: Boolean, editionMetrics: Boolean): Row {
            val baseKeys = if (scoped) ROW_KEYS + "requirements" else ROW_KEYS
            val members = (value as? JsonValue.Obj)?.members
            val hasReading = packetReadings && members?.containsKey("packetReading") == true
            val hasNamedMetric = namedMetrics && members?.containsKey("namedMetricSku") == true
            val hasSellerFact = editionMetrics && members?.containsKey("sellerFact") == true
            val hasHeldChoiceFact = editionMetrics && members?.containsKey("heldChoiceFact") == true
            val fields = value.fields(when {
                hasReading -> baseKeys + "packetReading"
                hasNamedMetric -> baseKeys + "namedMetricSku"
                hasSellerFact -> baseKeys + "sellerFact"
                hasHeldChoiceFact -> baseKeys + "heldChoiceFact"
                else -> baseKeys
            })
            val id = fields.text("id")
            require(id == "row$index")
            val source = parseSource(fields.getValue("source"), instruction)
            require(source.startUtf16 >= previousEnd)
            val name = fields.text("name").also { it.requireLabel(MAX_LABEL) }
            val choiceValues = fields.array("choices")
            require(choiceValues.size <= MAX_CHOICES)
            val choices = choiceValues.map { parseOffer(it) }
            require(choices.distinctBy { it.spinId to it.skuId }.size == choices.size)
            val selected = when (val raw = fields.getValue("selected")) {
                JsonValue.Null -> null
                is JsonValue.Obj -> parseOffer(raw)
                else -> fail()
            }
            require(selected == null || choices.any { it == selected })
            val reason = when (val raw = fields.getValue("reason")) {
                JsonValue.Null -> null
                is JsonValue.Str -> raw.value.also { require(it in REASONS) }
                else -> fail()
            }
            require((selected == null) == (reason != null))
            val requirements = if (scoped) fields.array("requirements").also { require(it.size <= MAX_REQUIREMENTS) }.map {
                val attached = it.fields(REQUIREMENT_KEYS + setOf("origin", "elementId"))
                val origin = attached.text("origin")
                val elementId = when (val raw = attached.getValue("elementId")) {
                    JsonValue.Null -> null
                    is JsonValue.Str -> raw.value
                    else -> fail()
                }
                val requirement = parseRequirement(attached.filterKeys { it in REQUIREMENT_KEYS }, instruction)
                require(origin == "context" && !elementId.isNullOrBlank() ||
                    origin == "inline" && elementId == null && source.contains(requirement.source))
                AttachedRequirement(origin, elementId, requirement)
            } else emptyList()
            require(requirements.distinctBy { it.requirement.id }.size == requirements.size)
            require(selected == null || requirements.none { it.requirement.kind == "unsupported" })
            val reading = if (hasReading) {
                require(selected == null && choices.isEmpty() && reason == "held" && requirements.isEmpty())
                parsePacketReading(fields.getValue("packetReading"), instruction, id, source)
            } else null
            val namedMetricSku = if (hasNamedMetric) {
                val sku = fields.text("namedMetricSku")
                require(selected != null && sku == selected.skuId && choices.singleOrNull() == selected &&
                    reason == null && requirements.isEmpty() && selected.quantityBasis == QuantityBasis.CONVERTED &&
                    selected.cartUnits == 1)
                sku
            } else null
            val sellerFact = if (hasSellerFact) {
                require(selected != null && choices.singleOrNull() == selected && reason == null && requirements.isEmpty() &&
                    selected.quantityMode == "target" && selected.quantityBasis == QuantityBasis.CONVERTED && selected.cartUnits == 1)
                fields.text("sellerFact").also { require(isSwiggySellerFactToken(it)) }
            } else null
            val heldChoiceFact = if (hasHeldChoiceFact) {
                require(selected == null && choices.isEmpty() && reason == "held" && requirements.isNotEmpty())
                require(requirements.all {
                    it.origin == "inline" && it.elementId == null && it.requirement.kind == "seller" &&
                        it.requirement.ingredientPredicates.isEmpty() && source.contains(it.requirement.source)
                })
                fields.text("heldChoiceFact").also { require(isSwiggySellerFactToken(it)) }
            } else null
            return Row(id, source, name, selected, freeze(choices), reason, freeze(requirements), reading, namedMetricSku,
                sellerFact, heldChoiceFact)
        }

        private fun parsePacketReading(value: JsonValue, instruction: String, id: String, source: Source): PacketReading {
            val f = value.fields(PACKET_KEYS)
            require(f.text("rowId") == id && parseSource(f.getValue("source"), instruction) == source)
            val name = f.text("name").also { it.requireLabel(MAX_LABEL) }
            val variant = f.text("variant").also { it.requireLabel(MAX_LABEL) }
            val words = source.text.split(PACKET_SPACES)
            require(words.size >= 3 && PACKET_END.matches(words.last()))
            val count = words.first()
            require(PACKET_COUNT_TOKEN.matches(count))
            val noun = words.subList(1, words.lastIndex)
            require(noun.all { PACKET_WORD.matches(it) })
            val merchandise = noun.joinToString(" ")
            require(PACKET_SPACES.replace(name, " ").equals(merchandise, true) &&
                groceryIntentRetailNominalValid(merchandise) &&
                !groceryIntentContainsNumericAtom(merchandise) && !sourceNominalHasRelation(merchandise))
            val units = f.int("listingUnits")
            val maximum = f.int("maxUnits")
            require(units in 1..MAX_UNITS && maximum in units..MAX_UNITS)
            val bound = sourceQuotedLocalAmount(source.text, count, "count") ?: fail()
            require(bound.startUtf16 == 0 && bound.endUtf16 == count.length && bound.value.intValueExact() == units)
            val price = f.long("unitPricePaise")
            val total = f.long("linePricePaise")
            require(price in 1..MAX_PRICE && total == Math.multiplyExact(price, units.toLong()))
            val spin = f.text("spinId")
            val sku = f.text("skuId")
            require(PRODUCT_ID.matches(spin) && PRODUCT_ID.matches(sku))
            return PacketReading(id, source, spin, sku, name, variant, units, maximum, price, total)
        }

        private fun requirePacketFactsConsistent(rows: List<Row>) {
            val readings = rows.mapNotNull { it.packetReading }
            val offers = rows.flatMap { it.choices }
            for (r in readings) {
                // Don't offer two interpretations for the same SKU across independently owned rows.
                require(readings.count { it.skuId == r.skuId || it.spinId == r.spinId } == 1)
                require(offers.none { it.skuId == r.skuId || it.spinId == r.spinId })
            }
        }

        private fun parseOffer(value: JsonValue): Offer {
            val fields = value.fields(OFFER_KEYS)
            val spinId = fields.text("spinId")
            val skuId = fields.text("skuId")
            require(PRODUCT_ID.matches(spinId) && PRODUCT_ID.matches(skuId))
            val name = fields.text("name").also { it.requireLabel(MAX_LABEL) }
            val variant = fields.text("variant").also { it.requireLabel(MAX_LABEL, allowEmpty = true) }
            val cartUnits = fields.int("cartUnits")
            val maxUnits = fields.int("maxUnits")
            require(cartUnits in 1..MAX_UNITS && maxUnits in 1..MAX_UNITS && cartUnits <= maxUnits)
            val unitPricePaise = fields.long("unitPricePaise")
            require(unitPricePaise in 1L..MAX_PRICE)
            val linePricePaise = fields.long("linePricePaise")
            require(linePricePaise == Math.multiplyExact(unitPricePaise, cartUnits.toLong()))
            val quantityMode = fields.text("quantityMode")
            require(quantityMode == "target")
            val quantityBasis = when (fields.text("quantityBasis")) {
                "default_one" -> QuantityBasis.DEFAULT_ONE
                "stated" -> QuantityBasis.STATED
                "converted" -> QuantityBasis.CONVERTED
                else -> fail()
            }
            require(quantityBasis != QuantityBasis.DEFAULT_ONE || cartUnits == 1)
            return Offer(
                spinId, skuId, name, variant, cartUnits, unitPricePaise, linePricePaise, fields.bool("previouslyBought"),
                maxUnits, quantityMode, quantityBasis,
            )
        }

        private fun parseDisclosures(values: List<JsonValue>, instruction: String, rowIds: Set<String>, scoped: Boolean): List<Disclosure> {
            require(values.size <= MAX_DISCLOSURES)
            val seen = HashSet<String>()
            return values.map { value ->
                val hasScope = scoped && (value as? JsonValue.Obj)?.members?.get("kind") == JsonValue.Str("row_restriction")
                val fields = value.fields(if (hasScope) DISCLOSURE_KEYS + "scope" else DISCLOSURE_KEYS)
                val id = fields.text("id")
                require(id.length in 1..MAX_ADDRESS && id.wellFormed() && id.none { it.isISOControl() || it.isWhitespace() })
                require(seen.add(id))
                val kind = fields.text("kind")
                val disposition = fields.text("disposition")
                require((kind in KINDS || hasScope) &&
                    (disposition in DISPOSITIONS || scoped && disposition == "row_restriction"))
                val linked = fields.array("rowIds").map { (it as? JsonValue.Str)?.value ?: fail() }
                require(linked.size <= rowIds.size && linked.distinct().size == linked.size && linked.all { it in rowIds })
                val source = parseSource(fields.getValue("source"), instruction)
                val scope = if (hasScope) {
                    val scopeFields = fields.getValue("scope").fields(setOf("applied", "anchor", "requirements"))
                    val applied = scopeFields.bool("applied")
                    // A reading is not authority: an unconfirmed scope may still be read as a restriction.
                    require(!applied || disposition == "row_restriction")
                    require(!applied || linked.isNotEmpty())
                    val anchor = parseSource(scopeFields.getValue("anchor"), instruction)
                    val requirements = scopeFields.array("requirements").also { require(it.size in 1..16) }
                        .map { parseRequirement(it.fields(REQUIREMENT_KEYS), instruction) }
                    require(source.contains(anchor) && requirements.all { source.contains(it.source) && it.kind != "unsupported" })
                    require(requirements.distinctBy { it.id }.size == requirements.size)
                    val ordered = (listOf(anchor) + requirements.map { it.source }).sortedBy { it.startUtf16 }
                    require((0 until ordered.lastIndex).all { ordered[it].endUtf16 <= ordered[it + 1].startUtf16 })
                    Scope(applied, anchor, freeze(requirements))
                } else null
                Disclosure(id, kind, source, disposition, freeze(linked), scope)
            }
        }

        private fun parseRequirement(fields: Map<String, JsonValue>, instruction: String): Requirement {
            val source = parseSource(fields.getValue("source"), instruction)
            require(source.text.isNotBlank() && source.text.codePointCount(0, source.text.length) <= 320)
            val id = fields.text("id")
            require(id == "r${source.startUtf16}:${source.endUtf16}")
            val kind = fields.text("kind")
            require(kind in setOf("seller", "ingredient", "unsupported"))
            val predicates = fields.array("ingredient_predicates").also { require(it.size <= 16) }.map {
                val predicate = it.fields(setOf("operator", "operand"))
                IngredientPredicate.fromPayload(mapOf("operator" to predicate.text("operator"), "operand" to predicate.text("operand")))
            }
            require(predicates.distinct().size == predicates.size && (kind == "ingredient") == predicates.isNotEmpty())
            return Requirement(id, source, kind, freeze(predicates))
        }

        /** Structural conservation only. Source meaning and seller support stay on the server. */
        private fun requireScopeBindings(rows: List<Row>, disclosures: List<Disclosure>, instruction: String) {
            val scopes = disclosures.filter { it.scope != null }
            for ((index, disclosure) in scopes.withIndex()) {
                require(rows.none { it.source.overlaps(disclosure.source) } &&
                    scopes.take(index).none { it.source.overlaps(disclosure.source) })
            }
            val allRequirements = rows.flatMap { row -> row.requirements.map { it.requirement } } +
                scopes.flatMap { requireNotNull(it.scope).requirements }
            val unique = LinkedHashMap<String, Requirement>()
            for (requirement in allRequirements) {
                val previous = unique.put(requirement.id, requirement)
                require(previous == null || previous == requirement)
            }
            require(unique.size <= MAX_REQUIREMENTS && unique.values.sumOf { it.ingredientPredicates.size } <= MAX_REQUIREMENTS)
            for (row in rows) {
                val expected = scopes.filter { it.scope!!.applied && row.id in it.rowIds }.flatMap { disclosure ->
                    disclosure.scope!!.requirements.map { AttachedRequirement("context", disclosure.id, it) }
                }
                require(row.requirements.filter { it.origin == "context" }.toSet() == expected.toSet())
            }
            // Distributed properties apply independently; condition disclosures retain their holds.
            // Dropping both a scope and its row links must not hide the source words.
            val covered = BooleanArray(instruction.length)
            for (span in rows.map { it.source } + disclosures.map { it.source }) {
                for (index in span.startUtf16 until span.endUtf16) covered[index] = true
            }
            var unit = 0
            while (unit < instruction.length) {
                val point = instruction.codePointAt(unit)
                val count = Character.charCount(point)
                require((0 until count).all { covered[unit + it] } || droppableSeparator(point))
                unit += count
            }
        }

        private fun droppableSeparator(codePoint: Int): Boolean {
            if (codePoint == 0x002F || codePoint == 0xFF0F) return false
            if (codePoint in 0x0009..0x000D || codePoint == 0x0020 || codePoint == 0x0085 ||
                codePoint == 0x00A0 || codePoint == 0x1680 || codePoint in 0x2000..0x200A ||
                codePoint == 0x2028 || codePoint == 0x2029 || codePoint == 0x202F ||
                codePoint == 0x205F || codePoint == 0x3000
            ) return true
            return when (Character.getType(codePoint)) {
                Character.CONNECTOR_PUNCTUATION.toInt(),
                Character.START_PUNCTUATION.toInt(),
                Character.END_PUNCTUATION.toInt(),
                Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
                Character.FINAL_QUOTE_PUNCTUATION.toInt(),
                Character.OTHER_PUNCTUATION.toInt() -> true
                else -> false
            }
        }

        private fun parseSource(value: JsonValue, instruction: String): Source {
            val fields = value.fields(SOURCE_KEYS)
            val text = fields.text("text")
            val start = fields.int("start_utf16")
            val end = fields.int("end_utf16")
            require(start < end && end <= instruction.length)
            require(!splitsSurrogate(instruction, start) && !splitsSurrogate(instruction, end))
            require(instruction.substring(start, end) == text)
            return Source(text, start, end)
        }

        private fun requireConsistent(rows: List<Row>) {
            val facts = HashMap<Pair<String, String>, Triple<String, String, Long>>()
            val selectedBySpin = LinkedHashMap<String, MutableList<Offer>>()
            for (row in rows) {
                for (offer in row.choices) {
                    val key = offer.spinId to offer.skuId
                    val fact = Triple(offer.name, offer.variant, offer.unitPricePaise)
                    val prior = facts.put(key, fact)
                    require(prior == null || prior == fact)
                }
                val selected = row.selected ?: continue
                val group = selectedBySpin.getOrPut(selected.spinId) { mutableListOf() }
                require(group.all { it.skuId == selected.skuId })
                group.add(selected)
            }
            for (group in selectedBySpin.values) {
                if (group.size < 2) continue
                var units = 0L
                for (offer in group) units = Math.addExact(units, offer.cartUnits.toLong())
                require(units <= group.minOf { it.maxUnits }.toLong())
            }
        }

        private fun blockedRows(rows: List<Row>, disclosures: List<Disclosure>, blocking: List<Disclosure>): Set<String> {
            val blocked = HashSet<String>()
            val ids = rows.map { it.id }
            for (disclosure in blocking) {
                if (disclosure.disposition == "condition" || disclosure.rowIds.isEmpty()) blocked.addAll(ids)
                else blocked.addAll(disclosure.rowIds)
            }
            for (disclosure in disclosures) {
                if (disclosure.kind != "unassignedAmount") continue
                for (row in rows) if (row.source.overlaps(disclosure.source)) blocked.add(row.id)
            }
            return blocked
        }

        private fun selectedTotal(rows: List<Row>): Long {
            var total = 0L
            for (row in rows) row.selected?.let { total = Math.addExact(total, it.linePricePaise) }
            return total
        }
    }
}

private const val MAX_BODY = 2_000_000
private const val MAX_DEPTH = 16
private const val MAX_INSTRUCTION = 6_000
private const val MAX_LABEL = 512
private const val MAX_ROWS = 20
private const val MAX_UNITS = 20
private const val MAX_CHOICES = 4
private const val MAX_DISCLOSURES = 200
private const val MAX_ADDRESS = 128
private const val MAX_PRICE = 100_000_000L
private const val MAX_TTL = 600L
private const val MAX_REQUIREMENTS = 64
private val WHOLE = Regex("0|[1-9][0-9]*")
private val PRODUCT_ID = Regex("[A-Za-z0-9_-]{1,128}")
private val SELLER_FACT_TOKEN = Regex("sf1:[0-9a-f]{64}")
internal fun isSwiggySellerFactToken(value: String): Boolean = SELLER_FACT_TOKEN.matches(value)
private val PROVIDERS = setOf("openai", "gemini", "deepseek")
private val PASSIVE = setOf("neutral", "background", "fulfillment")
private val REASONS = setOf(
    "malformed_name", "needs_clarification", "search_unavailable", "search_timed_out",
    "search_budget_exhausted", "page_incomplete", "conflict", "held", "quantity_limit",
    "cart_relative", "cart_unsupported", "sku_conflict",
)
private val WARNINGS = setOf(
    "history_unavailable", "search_unavailable", "search_timed_out", "search_budget_exhausted", "page_incomplete",
)
private val KINDS = setOf("background", "fulfillment", "unresolved", "uncovered", "unassignedAmount")
private val DISPOSITIONS = setOf(
    "neutral", "background", "fulfillment", "condition", "item_omitted", "quantity_of_row", "unknown",
)
private val ROOT_KEYS = setOf(
    "contract_version", "reviewId", "addressId", "instruction", "provider", "expiresInSeconds", "actionAllowed",
    "coverageClear", "complete", "totalEstimatePaise", "warnings", "disclosures", "rows",
)
private val ROW_KEYS = setOf("id", "source", "name", "selected", "choices", "reason")
private val PACKET_KEYS = setOf("rowId", "source", "spinId", "skuId", "name", "variant", "listingUnits",
    "maxUnits", "unitPricePaise", "linePricePaise")
// Only locate the original count token here: the existing numeric owner validates its meaning and span.
private val PACKET_COUNT_TOKEN = Regex("""[\p{L}\p{Nd}][\p{L}\p{M}\p{Nd}]*""")
private val PACKET_WORD = Regex("""\p{L}[\p{L}\p{M}]*""")
private val PACKET_END = Regex("packets?|packs?", RegexOption.IGNORE_CASE)
private val PACKET_SPACES = Regex(" +")
private val PACKET_LIST_LINK = Regex("""(?:[ \t]*[,;][ \t]*(?:(?:and|aur)[ \t]+)?|[ \t]+(?:and|aur)[ \t]+)""", RegexOption.IGNORE_CASE)
// The entire tail must be punctuation/whitespace, or one comma-separated courtesy.
private val PACKET_LIST_END = Regex("""[ \t]*(?:,[ \t]*(?:${countCourtesy.pattern})[ \t]*)?[.!]?[ \t]*""", RegexOption.IGNORE_CASE)
private val OFFER_KEYS = setOf(
    "spinId", "skuId", "name", "variant", "cartUnits", "unitPricePaise", "linePricePaise", "previouslyBought",
    "maxUnits", "quantityMode", "quantityBasis",
)
private val SOURCE_KEYS = setOf("text", "start_utf16", "end_utf16")
private val DISCLOSURE_KEYS = setOf("id", "kind", "source", "disposition", "rowIds")
private val REQUIREMENT_KEYS = setOf("id", "source", "kind", "ingredient_predicates")

private fun SwiggyBasketReview.Disclosure.blocksCoverage(): Boolean =
    if (scope != null) !scope.applied else kind == "unresolved" || disposition !in PASSIVE
private fun SwiggyBasketReview.Source.contains(other: SwiggyBasketReview.Source): Boolean =
    startUtf16 <= other.startUtf16 && endUtf16 >= other.endUtf16
private fun SwiggyBasketReview.Disclosure.fulfillmentNote(): Boolean = kind == "fulfillment" || disposition == "fulfillment"
private fun SwiggyBasketReview.Disclosure.unresolvedNote(): Boolean = blocksCoverage() || kind == "unassignedAmount"

private fun fail(): Nothing = throw IllegalArgumentException("invalid basket review")

private fun <T> freeze(values: Collection<T>): List<T> = Collections.unmodifiableList(ArrayList(values))

private fun JsonValue.fields(expected: Set<String>): Map<String, JsonValue> {
    val obj = this as? JsonValue.Obj ?: fail()
    require(obj.duplicateKeys.isEmpty() && obj.members.keys == expected)
    return obj.members
}

private fun Map<String, JsonValue>.text(key: String): String = (this[key] as? JsonValue.Str)?.value ?: fail()
private fun Map<String, JsonValue>.bool(key: String): Boolean = (this[key] as? JsonValue.Bool)?.value ?: fail()
private fun Map<String, JsonValue>.array(key: String): List<JsonValue> = (this[key] as? JsonValue.Arr)?.items ?: fail()

private fun Map<String, JsonValue>.long(key: String): Long {
    val raw = (this[key] as? JsonValue.Num)?.raw ?: fail()
    require(WHOLE.matches(raw))
    return raw.toLongOrNull() ?: fail()
}

private fun Map<String, JsonValue>.int(key: String): Int {
    val value = long(key)
    require(value <= Int.MAX_VALUE)
    return value.toInt()
}

private fun String.wellFormed(): Boolean = codePoints().noneMatch { it in 0xD800..0xDFFF }

private fun String.requireLabel(max: Int, allowEmpty: Boolean = false) {
    require(length <= max && wellFormed() && none { it.isISOControl() })
    require(allowEmpty || isNotBlank())
}

private fun splitsSurrogate(text: String, index: Int): Boolean =
    index in 1 until text.length && text[index - 1].isHighSurrogate() && text[index].isLowSurrogate()

internal fun requireBoundedBasketJson(body: String) {
    require(body.length in 1..MAX_BODY)
    var depth = 0
    var index = 0
    while (index < body.length) {
        val ch = body[index]
        if (ch == '"') {
            index++
            while (index < body.length) {
                val escaped = body[index]
                index++
                if (escaped == '\\') {
                    if (index >= body.length) fail()
                    index++
                } else if (escaped == '"') break
            }
        } else {
            index++
            when (ch) {
                '{', '[' -> if (++depth > MAX_DEPTH) fail()
                '}', ']' -> if (depth > 0) depth--
            }
        }
    }
}
