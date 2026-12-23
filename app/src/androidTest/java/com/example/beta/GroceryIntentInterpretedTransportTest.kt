package com.example.beta

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.Request
import com.example.beta.automation.ProductLexicon
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import java.math.BigDecimal
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.json.JSONArray
import java.io.File
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class GroceryIntentInterpretedTransportTest {
    /** A real source proof even when a test deliberately damages the later rendered query or amount. */
    private fun fixtureSubject(raw: String, noun: String, amount: com.example.beta.automation.IntentLocalAmount,
                               pack: com.example.beta.automation.IntentLocalAmount? = null) =
        requireNotNull(SourceMerchandise.compile(raw, GroceryIntentReviewV2Quote(raw, 0, raw.length),
            raw.length, noun, "physical_total", null, amount, pack, GroceryIntentInterpretedAmounts(raw), emptyList()))
    private companion object {
        const val PROBE_MARKER_STEM = "nov07-interpreted-v14"
        private const val LEGACY_PROBE_BASE = "https://context-canary---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        private const val SOURCE_QA_V44_BASE = "https://source-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        private const val SOURCE_QA_V44_MARKER_STEM = "nov09-source-qa-v44"
        private const val SHELF_QA_V45_BASE = "https://shelf-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        private const val UNITS_QA_V46_BASE = "https://units-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        private const val LEGACY_PROBE_MODEL = "gpt-6.1-sol"
        private const val LEGACY_PROBE_PROMPT = "intent-context-occurrence-v14-nov06"
        private const val SOURCE_QA_V44_MODEL = "gpt-6.1-sol"
        private const val SOURCE_QA_V44_PROMPT = "intent-source-name-v20-nov09"
        private const val PANTRY_FOUR = "nov11-pantry-four-v1"
        private const val FRESH_BASIC = "nov11-first-kitchen-two-v1"
        private const val FRESH_REVISION = "beta-backend-staging-intent-nov11-envelope-v57"
        private const val FRESH_SOURCE = "Please bring 500 g ragi flour and 1 litre apple juice."
        // Preregistered before any hosted call. Physical totals, not specified pack counts or pack sizes.
        private val freshQuotes = listOf("500 g ragi flour", "1 litre apple juice")
        private val freshNames = listOf(setOf("ragi flour", "finger millet flour"), setOf("apple juice"))
        private val freshTotals = listOf(Quantity.Weight(500), Quantity.Volume(1000))
        private const val PANTRY_PRICE_REPEAT = "betaPantryV54PriceRepeatOnce"
        private const val PANTRY_PRICE_CONFIRM = "betaPantryPriceRepeatConfirmed"
        private const val PANTRY_PRICE_ACK = "v54-and-same-owner-approved-stock-scope"
        private const val PANTRY_SOURCE = "Get me two 200 g packs of salted peanuts, 500 g thick poha, 1 kg fine sooji and 250 g seedless tamarind, please."
        // Independently frozen source, variant and quantity gold; not used to construct a request or rank offers.
        private val pantryQuotes = listOf("two 200 g packs of salted peanuts", "500 g thick poha", "1 kg fine sooji", "250 g seedless tamarind")
        private val pantryNames = listOf(setOf("salted peanuts"), setOf("thick poha", "thick flattened rice"),
            setOf("fine sooji", "fine suji", "fine rava", "fine semolina"), setOf("seedless tamarind"))
        private val pantryGrams = listOf(200, 500, 1000, 250)

        private data class InterpretedProbeTarget(
            val baseUrl: String,
            val model: String,
            val promptVersion: String,
            val markerStem: String,
        ) {
            fun marker(caseId: String, matchingHomePreview: Boolean): String =
                markerStem + (if (matchingHomePreview) "-matching-home" else "") + "-$caseId"
        }

        private val legacyProbeTarget = InterpretedProbeTarget(
            LEGACY_PROBE_BASE, LEGACY_PROBE_MODEL, LEGACY_PROBE_PROMPT, PROBE_MARKER_STEM,
        )
        private val sourceQaV44ProbeTarget = InterpretedProbeTarget(
            SOURCE_QA_V44_BASE, SOURCE_QA_V44_MODEL, SOURCE_QA_V44_PROMPT, SOURCE_QA_V44_MARKER_STEM,
        )
        private val shelfQaV45ProbeTarget = sourceQaV44ProbeTarget.copy(baseUrl = SHELF_QA_V45_BASE, markerStem = "nov10-shelf-qa-v45")
        private val unitsQaV46ProbeTarget = sourceQaV44ProbeTarget.copy(baseUrl = UNITS_QA_V46_BASE, markerStem = "nov10-units-qa-v46")
        private val unitsQaV47StaplesProbe = unitsQaV46ProbeTarget.copy(markerStem = "nov10-units-qa-v47")

        /** Exact compiled endpoint mapping. Only the two fixed wording controls use source QA. */
        private fun interpretedProbeTarget(
            compiledBaseUrl: String,
            caseId: String,
            matchingHomePreview: Boolean,
            checkoutEnabled: Boolean,
            interpretedEnabled: Boolean,
            publicOpenAiEnabled: Boolean,
        ): InterpretedProbeTarget? {
            if (checkoutEnabled) return null
            if (caseId in setOf(PANTRY_FOUR, FRESH_BASIC)) return unitsQaV46ProbeTarget.copy(markerStem = "nov11-ordinary-first")
                .takeIf { compiledBaseUrl == UNITS_QA_V46_BASE && matchingHomePreview && interpretedEnabled && !publicOpenAiEnabled }
            if (compiledBaseUrl == LEGACY_PROBE_BASE) return legacyProbeTarget.takeUnless { caseId == "plainDahiGudUnitsNov10" }
            if (!matchingHomePreview || !interpretedEnabled || publicOpenAiEnabled) return null
            return when (compiledBaseUrl) {
                SOURCE_QA_V44_BASE -> sourceQaV44ProbeTarget.takeIf { caseId in setOf("basicHinglish2", "plainTeaDalNov10") }
                SHELF_QA_V45_BASE -> shelfQaV45ProbeTarget.takeIf { caseId in setOf("plainTeaDalNov10", "basic2") }
                UNITS_QA_V46_BASE -> when (caseId) {
                    "basic2" -> unitsQaV47StaplesProbe // Existing exposed two-staple oracle; not an unseen result.
                    "plainDahiGudUnitsNov10" -> unitsQaV46ProbeTarget // Preserve the original spent marker.
                    else -> null
                }
                else -> null
            }
        }

        // Fixed buckets only. Exception messages can contain addresses, URLs or provider content.
        private fun diagnosticFailureBucket(error: Throwable): String = when (error) {
            is java.net.SocketTimeoutException, is java.io.InterruptedIOException -> "transport_timeout_or_interrupt"
            is java.io.IOException -> "transport_io"
            is org.json.JSONException -> "json_shape"
            is AssertionError -> "assertion"
            is IllegalArgumentException -> "illegal_argument"
            is IllegalStateException -> "illegal_state"
            else -> "other"
        }

        private data class DiagnosticCase(
            val instruction: String?,
            val expectedRows: Int,
            val matchingHomeAllowed: Boolean,
            val rolePackExpectations: List<RolePackExpectation> = emptyList(),
            val physicalTotalExpectations: List<PhysicalTotalExpectation> = emptyList(),
            val requiresAuditedPhysicalTotals: Boolean = false,
        )

        private data class RolePackExpectation(
            val identity: String,
            val form: String,
            val quantity: Quantity,
            val packAmount: Int,
            val packUnit: String,
        )

        private data class RolePackPreparationCheck(
            val sourceBound: Boolean,
            val identityInQueryAndRequirements: Boolean,
            val physicalRoleAndTotal: Boolean,
            val separatePackAtom: Boolean,
        ) {
            val passed: Boolean get() = sourceBound && identityInQueryAndRequirements &&
                physicalRoleAndTotal && separatePackAtom
        }

        private data class PhysicalTotalExpectation(
            val identity: String,
            val noun: String,
            val qualification: String,
            val sourceQuote: String,
            val total: Quantity,
            val terminalRequestFrame: String? = null,
        ) {
            /** An independently annotated fixture boundary, not a runtime suffix grammar.
             * A product, condition or amount outside the gold row cannot become optional. */
            fun ownsPrimary(instruction: String, primary: String?): Boolean {
                val start = instruction.indexOf(sourceQuote)
                if (start < 0 || instruction.lastIndexOf(sourceQuote) != start || primary == null) return false
                if (primary == sourceQuote) return true
                return terminalRequestFrame != null && primary == sourceQuote + terminalRequestFrame &&
                    instruction.substring(start) == primary
            }
        }

        private data class PhysicalTotalPreparationCheck(
            val sourceBound: Boolean,
            val identityAndRequirement: Boolean,
            val physicalTotal: Boolean,
            val ownedAuditRow: Boolean = false,
            val literalPrimaryMatches: Boolean = false,
            val quantityValueMatches: Boolean = false,
            val identityInQuery: Boolean = false,
        ) {
            val passed: Boolean get() = sourceBound && identityAndRequirement && physicalTotal
        }

        private data class PhysicalPreviewSubscore(
            val identity: Boolean,
            val exactPhysicalAmount: Boolean,
            val sellerRequirementSatisfiedOrNotApplicable: Boolean,
            val positiveWirePrice: Boolean,
        ) {
            val passed: Boolean get() = identity && exactPhysicalAmount && sellerRequirementSatisfiedOrNotApplicable
        }

        private data class UnitsExpectation(
            val sourceQuote: String, val sourceName: String, val interpretedName: String,
            val count: Int, val packGrams: Int,
        )

        private val unitsExpectations = listOf(
            UnitsExpectation("two packs of plain dahi 250 g each", "plain dahi", "plain curd", 2, 250),
            UnitsExpectation("three packs of gud 100 g each", "gud", "jaggery", 3, 100),
        )

        private fun unitsSourceMatches(item: ParsedItem, expectation: UnitsExpectation,
            instruction: String, rowIndex: Int): Boolean {
            val proof = item.auditedIntent() ?: return false
            val provenance = item.intentQuantityProvenance ?: return false
            val countAtoms = proof.amountAtoms().filter { it.unit in setOf("count", "pack") }
            val pack = proof.packAtom ?: return false
            val queryNamesExpectedItem = listOf(expectation.sourceName, expectation.interpretedName).any {
                item.query.equals("$it ${expectation.packGrams} g", ignoreCase = true)
            }
            return proof.bindsInstruction(instruction) && proof.rowIndex == rowIndex && proof.rowCount() == unitsExpectations.size &&
                proof.role == "retail_units" && proof.packaging == "pack" && proof.merchandise.matchesSourceName(expectation.sourceName) &&
                queryNamesExpectedItem &&
                item.rawText == expectation.sourceQuote && provenance.primaryText == expectation.sourceQuote &&
                countAtoms.singleOrNull()?.let { it.source == expectation.sourceQuote && it.value.compareTo(expectation.count.toBigDecimal()) == 0 } == true &&
                pack.source == expectation.sourceQuote && pack.unit == "g" &&
                pack.value.compareTo(expectation.packGrams.toBigDecimal()) == 0 && item.retailPackCount
        }

        private data class PhysicalMeasure(val dimension: String, val base: BigDecimal)

        private fun physicalPreviewSubscoreCounts(checks: List<PhysicalPreviewSubscore>): JSONObject = JSONObject()
            .put("rowCount", checks.size)
            .put("identityCount", checks.count { it.identity })
            .put("exactPhysicalAmountCount", checks.count { it.exactPhysicalAmount })
            .put("sellerRequirementSatisfiedOrNotApplicableCount", checks.count { it.sellerRequirementSatisfiedOrNotApplicable })
            .put("positiveWirePriceCount", checks.count { it.positiveWirePrice })
            .put("subscorePassedCount", checks.count { it.passed })

        private val basicHinglish2Case = DiagnosticCase(
            "Bhai, 500 g black tea aur 2 kg chana dal chahiye.", 2, true,
            physicalTotalExpectations = listOf(
                PhysicalTotalExpectation("black tea", "tea", "black", "500 g black tea", Quantity.Weight(500)),
                PhysicalTotalExpectation("chana dal", "dal", "chana", "2 kg chana dal", Quantity.Weight(2000),
                    terminalRequestFrame = " chahiye."),
            ),
        )

        private val diagnosticCases = mapOf(
            FRESH_BASIC to DiagnosticCase(FRESH_SOURCE, 2, true),
            PANTRY_FOUR to DiagnosticCase(PANTRY_SOURCE, 4, true),
            "address" to DiagnosticCase(null, 0, false),
            "address_detail" to DiagnosticCase(null, 0, false),
            "address_roles" to DiagnosticCase(null, 0, false),
            "basic" to DiagnosticCase("One tetra pack of milk, two dark chocolates and one packet of ready-made butter popcorn.", 3, true),
            "basic2" to DiagnosticCase(
                "Please get 1 kg basmati rice and 500 g white sugar.", 2, true,
                physicalTotalExpectations = listOf(
                    PhysicalTotalExpectation("basmati rice", "rice", "basmati", "1 kg basmati rice", Quantity.Weight(1000)),
                    PhysicalTotalExpectation("white sugar", "sugar", "white", "500 g white sugar", Quantity.Weight(500)),
                ),
            ),
            // Exposed positive row from basic2: one new price-regression measurement only.
            // Never include this in an unseen cohort or extrapolate catalogue units to a bill.
            "priceRice1" to DiagnosticCase("Please get 1 kg basmati rice.", 1, true, physicalTotalExpectations = listOf(
                PhysicalTotalExpectation("basmati rice", "rice", "basmati", "1 kg basmati rice", Quantity.Weight(1000)),
            )),
            "whiteSugar500" to DiagnosticCase("Please get 500 g white sugar.", 1, true, physicalTotalExpectations = listOf(
                PhysicalTotalExpectation("white sugar", "sugar", "white", "500 g white sugar", Quantity.Weight(500)),
            )),
            // Reuses the already exposed sugar row solely to collect v39 backend counters.
            // Its distinct case ID gives it a separate one-shot marker; it is not a new basket.
            "sugarEvidence39" to DiagnosticCase("Please get 500 g white sugar.", 1, true, physicalTotalExpectations = listOf(
                PhysicalTotalExpectation("white sugar", "sugar", "white", "500 g white sugar", Quantity.Weight(500)),
            )),
            "basicHinglish2" to basicHinglish2Case,
            "plainTeaDalNov10" to basicHinglish2Case.copy(
                instruction = "500 g black tea aur 2 kg chana dal",
                physicalTotalExpectations = basicHinglish2Case.physicalTotalExpectations.map { it.copy(terminalRequestFrame = null) },
                requiresAuditedPhysicalTotals = true,
            ),
            "plainDahiGudUnitsNov10" to DiagnosticCase(
                "two packs of plain dahi 250 g each and three packs of gud 100 g each", 2, true,
            ),
            // Separate preregistered identifier only; it reuses the already exposed synthetic two-row oracle.
            "capTeaRegression40" to basicHinglish2Case.copy(requiresAuditedPhysicalTotals = true),
            "intent" to DiagnosticCase("One tetra pack of milk, two dark chocolates and one packet of ready-made butter popcorn.", 3, false),
            "measures4" to DiagnosticCase("I need one kilo of basmati rice, 500 grams of white sugar, one pack of dark chocolate and one carton of toned milk.", 4, true),
            "diagnostic5" to DiagnosticCase("Please get a kilo of basmati rice, two cartons of toned milk, " +
                "half a kilo of white sugar, one pack of dark chocolate and one bag of ready-to-eat salted popcorn.", 5, true),
            "diagnostic12" to DiagnosticCase("For the kitchen please get 1 kg basmati rice, half a kilo of chana dal, " +
                "1 kg whole wheat atta, 500 g white sugar, 1 litre sunflower oil, 200 g turmeric powder, " +
                "one carton of toned milk, two bars of dark chocolate, one packet of butter popcorn ready to eat, " +
                "one pack of unsalted peanuts, 250 g black tea and a 100 g jar of instant coffee.", 12, true),
            "long" to DiagnosticCase("Please get 1 kilo rice, 1 kilo atta, 500 g sugar, 1 packet of salt, " +
                "one litre sunflower oil, 2 tetra packs of milk, 1 pack of dark chocolate, " +
                "one packet of ready-made butter popcorn, 1 pack of tea, 1 pack of coffee, " +
                "500 g toor dal, 500 g moong dal, 1 pack of organic oats, 1 pack of turmeric powder " +
                "and 1 pack of cumin seeds.", 15, true),
            "forms3" to DiagnosticCase("Please get 500 g of rolled oats, 200 g of unsalted peanuts, and tea (ready to drink, no added sugar).", 3, true),
            "rolePacks2" to DiagnosticCase(
                "Please get 1 kg of basmati rice in 500 g packs and 1 litre of toned milk in 500 ml packs.",
                2, true, listOf(
                    RolePackExpectation("basmati rice", "pack", Quantity.Weight(1000), 500, "g"),
                    RolePackExpectation("toned milk", "pack", Quantity.Volume(1000), 500, "ml"),
                ),
            ),
            "retailHinglish2" to DiagnosticCase(
                "Bhaiya, 2 kg masoor dal in 1 kg packs aur 2 litre sunflower oil in 1 litre packs dena.",
                2, true, listOf(
                    RolePackExpectation("masoor dal", "pack", Quantity.Weight(2000), 1, "kg"),
                    RolePackExpectation("sunflower oil", "pack", Quantity.Volume(2000), 1, "l"),
                ),
            ),
            "smallPantryPacks2" to DiagnosticCase(
                "Please get 500 g chana dal in 250 g packs and 1 kg wheat flour in 500 g packs.",
                2, true, listOf(
                    RolePackExpectation("chana dal", "pack", Quantity.Weight(500), 250, "g"),
                    RolePackExpectation("wheat flour", "pack", Quantity.Weight(1000), 500, "g"),
                ),
            ),
        )
        val catalogueWarnings = setOf("search_products_unavailable", "catalogue_match_unverified",
            "usual_product_unavailable", "seller_property_evidence_incomplete",
            "seller_property_assessment_limited", "seller_property_unverified")
        val quantityHolds = setOf("catalogue_evidence_not_proven", "interpreted_provenance_changed",
            "interpreted_product_not_proven", "interpreted_container_not_proven", "interpreted_unit_size_not_proven",
            "interpreted_piece_count_missing", "prepared_piece_not_proven", "interpreted_seller_measure_missing",
            "interpreted_physical_total_missing", "interpreted_measure_dimension_changed", "interpreted_quantity_not_exact",
            "interpreted_default_bundle_unproven", "interpreted_retail_count_missing", "interpreted_retail_contents_missing",
            "interpreted_retail_count_limit", "interpreted_quantity_role_unresolved", "seller_limit_invalid",
            "seller_limit_exceeded", "measured_produce_offer_unproven")
    }

    // Diagnostics only. Never attribute a warning by fuzzy query, map iteration or a second network read.
    private fun diagnosticRows(raw: String, parsed: List<SwiggyMcpClient.Recommendations>,
                               queries: List<String>): List<JsonValue.Obj> {
        try {
            require(areSwiggyRecommendationsOrdered(parsed, queries))
            val root = JsonParser(raw).parseStrict() as JsonValue.Obj
            val rows = (root.members["results"] as JsonValue.Arr).items
            require(root.duplicateKeys.isEmpty() && rows.size == queries.size)
            return rows.mapIndexed { index, node ->
                val row = node as JsonValue.Obj
                require(row.duplicateKeys.isEmpty() && (row.members["query"] as JsonValue.Str).value == parsed[index].query)
                row
            }
        } catch (_: Exception) {
            throw IllegalArgumentException("Catalogue diagnostic rows could not be aligned")
        }
    }

    private fun warningCounts(row: JsonValue.Obj): JSONObject {
        val warnings = row.members["warnings"] as? JsonValue.Arr
        if (warnings == null || warnings.items.any { it !is JsonValue.Str })
            return JSONObject().put("warning_data_unavailable", 1)
        val codes = warnings.items.map { (it as JsonValue.Str).value }.toSet()
        return JSONObject().apply {
            catalogueWarnings.filter { it in codes }.forEach { put(it, 1) }
            if (codes.any { it !in catalogueWarnings }) put("other_warning_present", 1)
        }
    }

    private fun warningCountsByRow(raw: String, parsed: List<SwiggyMcpClient.Recommendations>, queries: List<String>) =
        diagnosticRows(raw, parsed, queries).map(::warningCounts)

    // Presence in the selected wire row only: not a displayed price or proof of currency/units.
    private fun selectedWirePricePresent(row: JsonValue.Obj, chosen: SwiggyMcpClient.RecommendationCandidate?): Boolean {
        if (chosen == null || chosen.skuId.isNullOrBlank()) return false
        val candidates = (row.members["candidates"] as? JsonValue.Arr)?.items ?: return false
        val offer = candidates.filterIsInstance<JsonValue.Obj>().singleOrNull {
            (it.members["spinId"] as? JsonValue.Str)?.value == chosen.spinId &&
                (it.members["skuId"] as? JsonValue.Str)?.value == chosen.skuId
        } ?: return false
        val price = (offer.members["price"] as? JsonValue.Num)?.raw ?: return false
        return offer.duplicateKeys.isEmpty() && price.length <= 18 &&
            price.toBigDecimalOrNull()?.signum() == 1
    }

    private data class CandidateGate(val identity: Boolean, val seller: Boolean, val quantity: SwiggyCartQuantityResolution)

    private fun quantityHoldCounts(reasons: List<String>): JSONObject = JSONObject().apply {
        for (reason in reasons) {
            val bucket = if (reason in quantityHolds) reason else "other_quantity_hold"
            put(bucket, optInt(bucket) + 1)
        }
    }

    private fun intentHoldCounts(reasons: Collection<GroceryIntentInterpretedHoldReason>): JSONObject = JSONObject().apply {
        GroceryIntentInterpretedHoldCode.entries.forEach { code ->
            put(code.wireValue, reasons.count { it.code == code })
        }
    }

    private fun catalogueQuantityEvidenceCounts(
        candidates: List<SwiggyMcpClient.RecommendationCandidate>,
    ): JSONObject {
        val bound = candidates.count { it.catalogueQuantityFields() != null }
        val absent = candidates.count { it.catalogueQuantity == null && !it.catalogueQuantityInvalid }
        return JSONObject().put("candidateCount", candidates.size)
            .put("boundCatalogueQuantityCount", bound)
            .put("missingCatalogueQuantityCount", absent)
            .put("invalidCatalogueQuantityCount", candidates.size - bound - absent)
    }

    private fun rolePackPreparationCheck(
        item: ParsedItem,
        expected: RolePackExpectation,
        instruction: String,
        rowIndex: Int,
        rowCount: Int,
    ): RolePackPreparationCheck {
        val proof = item.auditedIntent()
        val provenance = item.intentQuantityProvenance
        val bound = proof != null && proof.bindsInstruction(instruction) &&
            proof.rowIndex == rowIndex && proof.rowCount() == rowCount && provenance?.primaryText == item.rawText
        val noun = expected.identity.substringAfterLast(' ')
        val qualifier = expected.identity.substringBeforeLast(' ')
        // Production renders a litre/kilo as ml/g. Still require a whole, final, dimension-correct atom;
        // a number appearing anywhere in the name is not independent evidence of the required size.
        val literal = "${expected.packAmount} ${expected.packUnit}"
        val base = when (expected.packUnit) {
            "kg" -> "${expected.packAmount * 1000} g"
            "l" -> "${expected.packAmount * 1000} ml"
            else -> literal
        }
        val suffix = listOf(literal, base).firstOrNull { item.query.endsWith(" $it") }
        val queryIdentity = suffix?.let { item.query.removeSuffix(" $it").trim() }
        val identity = bound && item.strictMatchPhrase == item.query && provenance?.query == item.query &&
            provenance.strictMatchPhrase == item.query && (queryIdentity.equals(expected.identity, true) ||
            queryIdentity.equals(noun, true) && proof?.sellerProperties()?.requirements.orEmpty().any {
                it.text.equals(qualifier, true) || it.text.equals(expected.identity, true)
            })
        // A generic "pack" is proven by the distinct per-SKU pack atom, not by a
        // particular spelling of an optional packaging label. Reject a different container.
        val physical = bound && proof != null && proof.role == "physical_total" && proof.packaging in setOf(null, expected.form, "packet") &&
            item.quantity == expected.quantity
        val pack = proof?.packAtom
        val separatePack = bound && pack != null && pack.unit == expected.packUnit &&
            pack.value.compareTo(expected.packAmount.toBigDecimal()) == 0 &&
            pack.source == provenance?.primaryText && suffix != null
        return RolePackPreparationCheck(bound, identity, physical, separatePack)
    }

    private fun rolePackPreparationCounts(checks: List<RolePackPreparationCheck>): JSONObject = JSONObject()
        .put("rowCount", checks.size)
        .put("sourceBoundCount", checks.count { it.sourceBound })
        .put("identityInQueryAndRequirementsCount", checks.count { it.identityInQueryAndRequirements })
        .put("physicalRoleAndTotalCount", checks.count { it.physicalRoleAndTotal })
        .put("separatePackAtomCount", checks.count { it.separatePackAtom })

    /** Independent diagnostic only: never the production Exact bit or release qualification. */
    private fun physicalPreviewSubscore(
        item: ParsedItem,
        expected: PhysicalTotalExpectation,
        instruction: String,
        rowIndex: Int,
        rowCount: Int,
        candidate: SwiggyMcpClient.RecommendationCandidate,
        rawRow: JsonValue.Obj,
        preview: SwiggyMcpClient.RequestedItem?,
        cartUnits: Int?,
        sellerReceiptBound: Boolean,
    ): PhysicalPreviewSubscore {
        val preparation = physicalTotalPreparationCheck(item, expected, instruction, rowIndex, rowCount)
        val sku = candidate.skuId?.takeIf { it.isNotBlank() }
        val measureToken = Regex("(?i)(?<![\\p{L}\\p{N}])\\d+(?:\\.\\d+)?\\s*(?:kg|kgs|g|gm|gms|ml|l|ltr)(?![\\p{L}\\p{N}])")
        fun identityText(value: String): String = value.replace(measureToken, " ")
            .lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim().replace(Regex("\\s+"), " ")
        val offers = (rawRow.members["candidates"] as? JsonValue.Arr)?.items
            ?.filterIsInstance<JsonValue.Obj>().orEmpty()
        val candidateNodes = (rawRow.members["candidates"] as? JsonValue.Arr)?.items.orEmpty()
        val duplicateFree = rawRow.duplicateKeys.isEmpty() && candidateNodes.all {
            it is JsonValue.Obj && it.duplicateKeys.isEmpty()
        }
        val matchingOffer = offers.singleOrNull {
            (it.members["spinId"] as? JsonValue.Str)?.value == candidate.spinId &&
                (it.members["skuId"] as? JsonValue.Str)?.value == sku
        }
        val rawLabel = (matchingOffer?.members?.get("label") as? JsonValue.Str)?.value
        val rawTitles = listOf("label", "name", "title", "displayText", "display_text", "query", "text")
            .filter { matchingOffer?.members?.containsKey(it) == true }
            .map { key -> (matchingOffer?.members?.get(key) as? JsonValue.Str)?.value }
        val rawTitlesConsistent = rawTitles.isNotEmpty() && rawTitles.all {
            it != null && identityText(it) == identityText(candidate.label) && identityText(it) == identityText(expected.identity)
        }
        fun sameNullableText(key: String, parsed: String?): Boolean = when (val raw = matchingOffer?.members?.get(key)) {
            null, JsonValue.Null -> parsed == null
            is JsonValue.Str -> raw.value == parsed
            else -> false
        }
        val wireQuantity = matchingOffer?.let {
            parseCatalogueQuantityEvidence(it.members["catalogueQuantity"], candidate.spinId, sku, it.duplicateKeys)
        }
        val quantityBound = when {
            candidate.catalogueQuantity == null -> matchingOffer?.members?.get("catalogueQuantity") == null ||
                matchingOffer.members["catalogueQuantity"] == JsonValue.Null
            else -> wireQuantity == candidate.catalogueQuantity
        }
        val wireMatch = duplicateFree && sku != null && rawLabel == candidate.label && rawTitlesConsistent &&
            sameNullableText("variant", candidate.variant) && sameNullableText("subtitle", candidate.subtitle) &&
            quantityBound && offers.count {
            it.duplicateKeys.isEmpty() && (it.members["spinId"] as? JsonValue.Str)?.value == candidate.spinId &&
                (it.members["skuId"] as? JsonValue.Str)?.value == sku
        } == 1 && offers.count { (it.members["spinId"] as? JsonValue.Str)?.value == candidate.spinId } == 1 &&
            offers.count { (it.members["skuId"] as? JsonValue.Str)?.value == sku } == 1

        // Exact whole normalized title after removing only an explicit mass/volume token.
        // No aliases, token subsets, fuzzy matching, or guessed brand removal.
        val titleIdentity = identityText(listOfNotNull(candidate.label, candidate.variant, candidate.subtitle).joinToString(" "))
        val identity = preparation.passed && wireMatch && titleIdentity == identityText(expected.identity)

        fun parseMeasure(value: String): List<PhysicalMeasure>? {
            if (Regex("(?i)\\d\\s*(?:-|/|to|x|×)\\s*\\d").containsMatchIn(value)) return null
            val matches = measureToken.findAll(value).toList()
            if (matches.isEmpty()) return emptyList()
            val measures = matches.map { match ->
                val parsed = Regex("(?i)(\\d+(?:\\.\\d+)?)\\s*(kg|kgs|g|gm|gms|ml|l|ltr)")
                    .matchEntire(match.value.trim()) ?: return null
                val number = parsed.groupValues[1].toBigDecimalOrNull() ?: return null
                val unit = parsed.groupValues[2].lowercase()
                when (unit) {
                    "kg", "kgs" -> PhysicalMeasure("weight", number.multiply(BigDecimal(1000)).stripTrailingZeros())
                    "g", "gm", "gms" -> PhysicalMeasure("weight", number.stripTrailingZeros())
                    "l", "ltr" -> PhysicalMeasure("volume", number.multiply(BigDecimal(1000)).stripTrailingZeros())
                    "ml" -> PhysicalMeasure("volume", number.stripTrailingZeros())
                    else -> return null
                }
            }
            // Reject ranges/compound descriptions instead of silently selecting a number.
            return measures
        }
        val visibleFields = buildList {
            add(candidate.label)
            candidate.variant?.let(::add)
            candidate.subtitle?.let(::add)
            candidate.catalogueQuantityFields()?.forEach { (_, value) -> add(value) }
        }
        val parsedFields = visibleFields.map { parseMeasure(it) }
        if (parsedFields.any { it == null }) return PhysicalPreviewSubscore(identity, false, sellerReceiptBound, false)
        val allMeasures = parsedFields.filterNotNull().flatten()
        val uniqueMeasures = allMeasures.distinct()
        val expectedMeasure = when (val total = expected.total) {
            is Quantity.Weight -> PhysicalMeasure("weight", total.grams.toBigDecimal())
            is Quantity.Volume -> PhysicalMeasure("volume", total.ml.toBigDecimal())
            else -> null
        }
        val exactPhysicalAmount = identity && expectedMeasure != null && uniqueMeasures.size == 1 &&
            preview != null && preview.spinId == candidate.spinId && preview.skuId == sku &&
            cartUnits != null && cartUnits == preview.quantity && cartUnits > 0 &&
            uniqueMeasures.single().dimension == expectedMeasure.dimension &&
            uniqueMeasures.single().base.multiply(BigDecimal(cartUnits)).compareTo(expectedMeasure.base) == 0
        val requirement = validatedSellerPropertyRequirement(item)
        val receipt = if (requirement == null) sellerReceiptBound else sellerReceiptBound &&
            candidate.sellerAssessment?.matches(requirement, candidate) == true
        val price = selectedWirePricePresent(rawRow, candidate)
        return PhysicalPreviewSubscore(identity, exactPhysicalAmount, receipt, price)
    }

    private fun physicalTotalPreparationCheck(
        item: ParsedItem,
        expected: PhysicalTotalExpectation,
        instruction: String,
        rowIndex: Int,
        rowCount: Int,
    ): PhysicalTotalPreparationCheck {
        val proof = item.auditedIntent()
        val provenance = item.intentQuantityProvenance
        val ownedAuditRow = proof != null && proof.bindsInstruction(instruction) && proof.rowIndex == rowIndex &&
            proof.rowCount() == rowCount
        val literalPrimaryMatches = provenance?.primaryText == expected.sourceQuote &&
            item.rawText == expected.sourceQuote && instruction.contains(expected.sourceQuote)
        val sourceBound = ownedAuditRow && provenance?.primaryText == item.rawText &&
            expected.ownsPrimary(instruction, item.rawText)
        val requirementQuotes = proof?.sellerProperties()?.requirements.orEmpty().map { it.text }
        val identityInQuery = item.query.trim().equals(expected.identity, true) ||
            item.query.trim().equals(expected.noun, true) && requirementQuotes.any {
                it.equals(expected.qualification, true) || it.equals(expected.identity, true)
            }
        val identityAndRequirement = sourceBound && identityInQuery && item.strictMatchPhrase == item.query &&
            provenance?.query == item.query && provenance.strictMatchPhrase == item.query
        val physicalTotal = sourceBound && proof?.role == "physical_total" && item.quantity == expected.total &&
            proof?.packAtom == null
        return PhysicalTotalPreparationCheck(sourceBound, identityAndRequirement, physicalTotal, ownedAuditRow,
            literalPrimaryMatches, item.quantity == expected.total, identityInQuery)
    }

    private fun physicalTotalPreparationCounts(checks: List<PhysicalTotalPreparationCheck>): JSONObject = JSONObject()
        .put("rowCount", checks.size)
        .put("sourceBoundCount", checks.count { it.sourceBound })
        .put("identityAndRequirementCount", checks.count { it.identityAndRequirement })
        .put("physicalTotalCount", checks.count { it.physicalTotal })
        // Diagnostic facts only: failure of source scope must not mask a correctly
        // decoded weight, or let that weight pass the unchanged combined check.
        .put("ownedAuditRowCount", checks.count { it.ownedAuditRow })
        .put("literalPrimaryMatchesCount", checks.count { it.literalPrimaryMatches })
        .put("quantityValueMatchesCount", checks.count { it.quantityValueMatches })
        .put("identityInQueryCount", checks.count { it.identityInQuery })

    @Test fun exactAmountObservationCannotBypassAnUnprovenSource() {
        val againstWrongQuote = PhysicalTotalPreparationCheck(false, false, false,
            ownedAuditRow = true, literalPrimaryMatches = false, quantityValueMatches = true, identityInQuery = true)
        assertFalse(againstWrongQuote.passed)
        val evidence = physicalTotalPreparationCounts(listOf(againstWrongQuote))
        assertEquals(1, evidence.getInt("quantityValueMatchesCount"))
        assertEquals(0, evidence.getInt("physicalTotalCount"))
        assertEquals(0, evidence.getInt("sourceBoundCount"))
    }

    @Test fun goldPrimaryAllowsOnlyItsAnnotatedTerminalRequestFrame() {
        val fixture = basicHinglish2Case
        val expected = fixture.physicalTotalExpectations.last()
        val instruction = requireNotNull(fixture.instruction)
        val core = expected.sourceQuote
        assertTrue(expected.ownsPrimary(instruction, core))
        assertTrue(expected.ownsPrimary(instruction, "$core chahiye."))
        for (bad in listOf("kg chana dal", "chana dal", "2 kg dal", "$core only if plain", "$core aur sugar",
            "500 g black tea aur $core chahiye.", "$core chahiye. 1 bag")) {
            assertFalse(expected.ownsPrimary(instruction, bad))
        }
        assertFalse(expected.ownsPrimary("$core aur $core chahiye.", core))
        assertFalse(expected.ownsPrimary("$instruction Only if available.", "$core chahiye."))
        assertFalse(expected.copy(terminalRequestFrame = null).ownsPrimary(instruction, "$core chahiye."))
    }

    /** Saved current-source producer + audit responses for this fixed synthetic
     * request. No Activity, network, address selection, preferences or cart. */
    @Test fun framedPhysicalTotalsOnExposedProviderResponseOffline() {
        val encoded = InstrumentationRegistry.getArguments().getString("spentTeaDal")
        assumeTrue("Requires the exposed diagnostic response", encoded != null)
        requireNotNull(encoded)
        require(encoded.length in 1..4096)
        val bytes = android.util.Base64.decode(encoded, android.util.Base64.NO_WRAP)
        val id = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        require(id in setOf("9de515a04eacde969062b1db5cb41d09b15393ef4e3cb1641aa0ebe003170e96",
            "1f1c5cccec7ea690ef1a51f9f2eae042be036fe158a43a6a0c6e90a1dc918cc6",
            "c4ac788a554e6b5f914c2ff2b5166567f0c5ee4f13553090a9cd391f979b9926"))
        val fixture = basicHinglish2Case
        val source = requireNotNull(fixture.instruction)
        val items = GroceryIntentInterpretedReview.parse(bytes.toString(Charsets.UTF_8), source).prepareForReview().items
        assertEquals(2, items.size)
        val checks = fixture.physicalTotalExpectations.mapIndexed { i, expected ->
            physicalTotalPreparationCheck(items[i], expected, source, i, items.size)
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("spentSourceEvidence", physicalTotalPreparationCounts(checks).toString())
        })
        assertTrue(checks.all { it.passed })
    }

    private fun sellerPropertyRequestMatches(
        request: JSONObject,
        expected: List<SellerPropertyRequirement?>,
        provider: String,
    ): Boolean {
        val hasProperties = request.has("sellerProperties")
        val hasProvider = request.has("sellerAssessmentProvider")
        if (expected.none { it != null }) return !hasProperties && !hasProvider
        if (!hasProperties || !hasProvider || request.optString("sellerAssessmentProvider") != provider) return false
        return runCatching {
            val root = JsonParser(request.toString()).parseStrict() as JsonValue.Obj
            require(root.duplicateKeys.isEmpty())
            val rows = (root.members["sellerProperties"] as JsonValue.Arr).items
            require(rows.size == expected.size)
            rows.map { value -> if (value == JsonValue.Null) null else requireNotNull(SellerPropertyRequirement.fromPayload(value)) } == expected
        }.getOrDefault(false)
    }

    /** Real hosted client/decoder/catalogue path, not UI or cart qualification.
     * Explicit one-shot opt-in; original app state and existing identity only. */
    private data class PantrySourceChecks(val owner: Boolean, val literal: Boolean, val boundedSpan: Boolean,
        val merchandise: Boolean, val role: Boolean, val amount: Boolean, val pack: Boolean,
        val obligations: Boolean, val search: Boolean) {
        val mayInspectStock get() = owner && boundedSpan && role && amount && pack && obligations && search
        val strict get() = mayInspectStock && literal && merchandise
        fun counts() = JSONObject().put("owner", owner).put("literal", literal).put("boundedSpan", boundedSpan)
            .put("merchandise", merchandise).put("role", role).put("amount", amount).put("pack", pack)
            .put("obligations", obligations).put("search", search)
    }

    /** This frozen oracle grades the ordinary wire; it cannot create a shopper or catalogue request. */
    private fun freshSourceHold(i: Int, item: ParsedItem): String? {
        val proof = item.auditedIntent() ?: return "SOURCE_OWNER"
        val primary = item.intentQuantityProvenance?.primaryText ?: return "SOURCE_OWNER"
        val quote = freshQuotes[i]
        val allowed = if (i == 0) setOf(quote, "Please bring $quote") else
            setOf(quote, "$quote.", "and $quote", "and $quote.")
        if (!proof.bindsInstruction(FRESH_SOURCE) || proof.rowIndex != i || proof.rowCount() != freshQuotes.size ||
            primary != item.rawText || primary !in allowed || !FRESH_SOURCE.contains(primary)) return "SOURCE_OWNER"
        if (proof.role != "physical_total" || proof.packAtom != null || proof.packaging != null || item.retailPackCount ||
            item.quantity != freshTotals[i] || proof.amountAtoms().singleOrNull()?.source != primary) return "SOURCE_AMOUNT"
        val literal = freshNames[i].first()
        val modifier = literal.substringBefore(' ')
        val noun = literal.substringAfter(' ')
        val properties = proof.sellerProperties()?.requirements.orEmpty().map { it.text.lowercase() }
        if (proof.predicates().isNotEmpty() || item.avoidPhrases.isNotEmpty() || item.ingredientProvenance != null ||
            properties.any { it !in setOf(modifier, literal, noun) }) return "SOURCE_EXTRA_REQUIREMENT"
        val qualifies = modifier in properties || literal in properties
        if (!proof.merchandise.matchesSourceName(literal) && !(qualifies && proof.merchandise.matchesSourceName(noun)))
            return "SOURCE_IDENTITY"
        val query = item.query.lowercase()
        val prefix = if (i == 0) "500 g " else "1000 ml "
        if ((query !in freshNames[i] && !(qualifies && query == noun)) || item.strictMatchPhrase != item.query ||
            swiggyRecommendationQuery(item).lowercase() != prefix + query) return "SOURCE_SEARCH"
        return null
    }

    private fun freshWireGold(body: JSONObject): Boolean {
        val totals = body.optJSONArray("auditedPhysicalTotals") ?: return false
        return body.opt("includeMerchandiseEvidence") == true && totals.length() == 2 &&
            listOf(500 to "g", 1000 to "ml").withIndex().all { (i, total) ->
                totals.optJSONObject(i)?.let { it.length() == 2 && it.opt("amount") == total.first &&
                    it.opt("unit") == total.second } == true
            }
    }

    @Test fun freshBasicFrozenGoldAndPrivateTargetOffline() {
        val case = diagnosticCases.getValue(FRESH_BASIC)
        assertEquals("Please bring 500 g ragi flour and 1 litre apple juice.", case.instruction)
        assertEquals(2, case.expectedRows)
        fun target(base: String, preview: Boolean = true, checkout: Boolean = false) =
            interpretedProbeTarget(base, FRESH_BASIC, preview, checkout, true, false)
        assertEquals("nov11-ordinary-first-matching-home-$FRESH_BASIC",
            requireNotNull(target(UNITS_QA_V46_BASE)).marker(FRESH_BASIC,true))
        assertNull(target(UNITS_QA_V46_BASE,preview = false))
        assertNull(target(UNITS_QA_V46_BASE,checkout = true))
        assertNull(target(LEGACY_PROBE_BASE))
        val body = JSONObject().put("includeMerchandiseEvidence",true).put("auditedPhysicalTotals",JSONArray()
            .put(JSONObject().put("amount",500).put("unit","g")).put(JSONObject().put("amount",1000).put("unit","ml")))
        assertTrue(freshWireGold(body))
        body.getJSONArray("auditedPhysicalTotals").getJSONObject(1).put("unit","g")
        assertFalse(freshWireGold(body))
        body.getJSONArray("auditedPhysicalTotals").getJSONObject(1).put("unit","ml").put("amount","1000")
        assertFalse(freshWireGold(body))
    }

    private fun pantrySourceChecks(i: Int, item: ParsedItem): PantrySourceChecks {
        val audit = item.auditedIntent()
        val primary = item.intentQuantityProvenance?.primaryText.orEmpty()
        val quote = pantryQuotes[i]
        val frames = when (i) {
            0 -> setOf(quote, "Get me $quote")
            3 -> setOf(quote, "$quote, please", "$quote, please.")
            else -> setOf(quote)
        }
        val owner = audit != null && audit.bindsInstruction(PANTRY_SOURCE) && audit.rowIndex == i &&
            audit.rowCount() == pantryQuotes.size && primary == item.rawText
        // Never discard an amount or borrowed noun to obtain a match. Only the frozen clause's
        // adjacent separator / request frame may differ; the COMPLETE product clause must remain.
        val bounded = PANTRY_SOURCE.contains(primary) && primary.contains(quote) &&
            primary.substringBefore(quote).trim() in when (i) {
                0 -> setOf("", "Get me"); 3 -> setOf("", "and"); else -> setOf("", ",")
            } && primary.substringAfter(quote).trim() in
                (if (i == 3) setOf("", ",", ", please", ", please.") else setOf("", ","))
        val fullName = pantryNames[i].first()
        val modifier = fullName.substringBefore(' ')
        val properties = audit?.sellerProperties()?.requirements.orEmpty()
        val qualifierRetained = properties.any { it.text.equals(modifier, true) || it.text.equals(fullName, true) }
        val merchandise = audit != null && (audit.merchandise.matchesSourceName(fullName) ||
            audit.merchandise.matchesSourceName(fullName.substringAfter(' ')) && qualifierRetained)
        val clean = audit != null && audit.predicates().isEmpty() && item.avoidPhrases.isEmpty() &&
            item.ingredientProvenance == null && properties.all { it.text.equals(modifier, true) || it.text.equals(fullName, true) }
        val names = pantryNames[i] + if (qualifierRetained) setOf(fullName.substringAfter(' ')) else emptySet()
        val queries = if (i == 0) names.map { "$it 200 g" }.toSet() else names
        val transport = if (i == 0) queries else queries.map { "${pantryGrams[i]} g $it" }.toSet()
        val search = item.query in queries && item.strictMatchPhrase == item.query && swiggyRecommendationQuery(item) in transport
        val perPack = audit?.packAtom
        val quantity = audit?.amountAtoms()?.singleOrNull { it != perPack }
        val role = if (i == 0) audit?.role == "retail_units" && item.retailPackCount && audit.packaging in setOf("pack", "packet")
            else audit?.role == "physical_total" && !item.retailPackCount && audit.packaging == null
        val amount = quantity != null && quantity.source == primary && if (i == 0) {
            item.quantity == Quantity.Count(2) && quantity.unit in setOf("count", "pack") && quantity.value.compareTo(2.toBigDecimal()) == 0
        } else {
            val multiplier = when (quantity.unit) { "g" -> 1; "kg" -> 1000; else -> 0 }
            item.quantity == Quantity.Weight(pantryGrams[i]) && quantity.value.multiply(multiplier.toBigDecimal()).compareTo(pantryGrams[i].toBigDecimal()) == 0
        }
        val pack = if (i == 0) perPack != null && perPack.source == primary && perPack.unit == "g" &&
            perPack.value.compareTo(200.toBigDecimal()) == 0 else perPack == null
        return PantrySourceChecks(owner, primary in frames, bounded, merchandise, role, amount, pack, clean, search)
    }

    /** Closed synthetic oracle. A non-comparable title/measure is unverified, never upgraded by ranking. */
    private fun pantryCommercialOutcome(i: Int, c: SwiggyMcpClient.RecommendationCandidate?,
        preview: SwiggyMcpClient.RequestedItem?, units: Int?, fresh: Boolean = false): String {
        if (c == null) return "HELD_OR_UNAVAILABLE"
        if (preview == null || units == null || units !in 1..100 || c.skuId.isNullOrBlank() ||
            preview.skuId != c.skuId || preview.spinId != c.spinId || units != preview.quantity) return "HELD_OR_UNVERIFIED"
        val rawTitles = c.catalogueIngredients?.titlesFor(c.spinId, c.skuId).orEmpty()
        val brand = c.catalogueBrand?.takeIf { it.source == "search_variation" && it.spinId == c.spinId && it.skuId == c.skuId && !c.catalogueBrandUncertain }?.name
        val names = if (fresh) freshNames[i] else pantryNames[i]
        val display = c.variant?.let { c.label.removeSuffix(" · $it") } ?: c.label
        if (rawTitles.isEmpty() || (rawTitles + display).any { t ->
                names.none { n -> t.equals(n, true) || brand != null && t.equals("$brand $n", true) }
            }) return "SELECTED_IDENTITY_UNVERIFIED"
        val composite = swiggyCatalogueCompositeShape(c)?.shape
        val measure = composite?.inner ?: swiggyCatalogueSourcePhysicalMeasure(c, defaultVariant = true)
            ?: c.ownedOuterAndNetSize()?.size ?: return "SELECTED_QUANTITY_UNVERIFIED"
        val dimension = if (fresh && i == 1) GroceryPackDimension.VOLUME else GroceryPackDimension.WEIGHT
        val expectedBase = if (fresh) (if (i == 0) 500 else 1000) else pantryGrams[i]
        val exact = measure.dimension == dimension && if (!fresh && i == 0) {
            units * (composite?.factor ?: 1) == 2 && measure.baseValue.compareTo(200.toBigDecimal()) == 0
        } else {
            measure.baseValue.multiply((units * (composite?.factor ?: 1)).toBigDecimal()).compareTo(expectedBase.toBigDecimal()) == 0
        }
        return if (exact) "EXACT" else "WRONG_QUANTITY"
    }

    @Test fun hostedInterpretedCatalogueOnceWithoutMutationWhenOptedIn() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val priceRepeat = args.getString(PANTRY_PRICE_REPEAT) == "true"
        val inventory = priceRepeat || args.getString("betaPantryInventoryOnlyOnce") == "true"
        assumeTrue(inventory || args.getString("betaInterpretedCatalogueOnce") == "true")
        val caseId = args.getString("betaInterpretedProbeCase") ?: "basic"
        val pantry = caseId == PANTRY_FOUR
        val fresh = caseId == FRESH_BASIC
        require(!args.containsKey("betaFreshBasicVerifiedRevision") || fresh)
        if (pantry || fresh) require(BuildConfig.DEBUG)
        val diagnostic = diagnosticCases[caseId] ?: error("Unknown fixed synthetic probe")
        val instruction = diagnostic.instruction
        require(args.getString("betaSoleHomePreview") == null) { "Obsolete preview scope" }
        val matchingHomePreview = args.getString("betaMatchingHomePreview") == "true"
        if (fresh) {
            val keys = setOf("betaInterpretedCatalogueOnce", "betaInterpretedProbeCase", "betaMatchingHomePreview",
                "betaFreshBasicVerifiedRevision", "betaPreviewSalt", "betaPreviewAnchors")
            require(!inventory && matchingHomePreview && args.getString("betaFreshBasicVerifiedRevision") == FRESH_REVISION &&
                args.keySet().filter { it.startsWith("beta", true) }.toSet() == keys)
            val anchors = args.getString("betaPreviewAnchors").orEmpty()
            val groups = anchors.split(':').map { it.split('.') }
            require(Regex("[a-f0-9]{32}").matches(args.getString("betaPreviewSalt").orEmpty()) && anchors.length <= 800 &&
                groups.size == 3 && groups.all { it.size in 1..4 && it.all(Regex("[a-f0-9]{64}")::matches) } &&
                groups.flatten().distinct().size == groups.flatten().size)
        }
        if (inventory) {
            val keys = setOf("betaInterpretedProbeCase", "betaMatchingHomePreview", "betaPreviewSalt", "betaPreviewAnchors") +
                if (priceRepeat) setOf(PANTRY_PRICE_REPEAT, PANTRY_PRICE_CONFIRM) else setOf("betaPantryInventoryOnlyOnce")
            require(pantry && matchingHomePreview && args.keySet().filter { it.startsWith("beta", true) }.toSet() == keys)
            if (priceRepeat) require(args.getString(PANTRY_PRICE_CONFIRM) == PANTRY_PRICE_ACK) {
                "Operator must confirm the tagged revision, same installation and previously approved stock scope"
            }
        } else require(listOf("betaPantryInventoryOnlyOnce", PANTRY_PRICE_REPEAT, PANTRY_PRICE_CONFIRM).none(args::containsKey))
        require(!matchingHomePreview || diagnostic.matchingHomeAllowed) {
            "Matching-Home preview is limited to fixed read-only cases"
        }
        if (diagnostic.requiresAuditedPhysicalTotals) assertProductionWireMapsAuditedPhysicalTotal()
        val intentOnly = caseId == "intent"
        val expectedRows = diagnostic.expectedRows
        val target = interpretedProbeTarget(
            compiledBaseUrl = AppConfig.backendBaseUrl,
            caseId = caseId,
            matchingHomePreview = matchingHomePreview,
            checkoutEnabled = BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED,
            interpretedEnabled = BuildConfig.BETA_INTENT_INTERPRETED_ENABLED,
            publicOpenAiEnabled = BuildConfig.BETA_INTENT_PUBLIC_OPENAI_ENABLED,
        ) ?: error("Compiled endpoint is not authorized for this fixed interpreted probe")
        val base = target.baseUrl
        require(AppConfig.backendBaseUrl == base && !AppConfig.isLocalBackend &&
            args.getString("betaIntentBaseUrl") == null)
        val context = inst.targetContext
        require(context.packageName == "live.betaapp.android" && AppConfig.backendApiKey.isNotBlank())
        require(!SwiggyPendingCartStore(context).isPending() && !SwiggyCheckoutStore(context).isPending() &&
            !SwiggyCartMutationGuard.isInFlight()) { "Pending user action must be reviewed first" }
        val stateRoots = listOf(File(context.applicationInfo.dataDir, "shared_prefs"), context.noBackupFilesDir)
        fun stateHashes(): Map<String, String> = stateRoots.flatMap { root ->
            root.walkTopDown().filter { it.isFile }.map { file ->
                file.absolutePath to MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                    .joinToString("") { "%02x".format(it) }
            }.toList()
        }.toMap()
        val before = stateHashes()
        val addressHelper = GroceryAddressIsolationOnceTest()
        val token = runCatching { addressHelper.existingToken(context) }.getOrNull()
            ?: error("Existing QA identity unavailable; sign in manually")
        // This separately scoped diagnostic is not a new unseen basket. Preserve every prior first attempt.
        val first = target.marker(caseId, matchingHomePreview)
        if (fresh) {
            // Require the same installed QA app data that already spent the prior approved Home preview.
            val prior = "nov11-ordinary-first-matching-home-$PANTRY_FOUR-$PANTRY_FOUR"
            val file = File(context.filesDir, "$prior-catalogue.json")
            require(File(context.filesDir, "$prior-spent.lock").isFile && file.isFile && file.length() in 1..65536L)
            require(JSONObject(file.readText()).let { it.opt("caseId") == PANTRY_FOUR &&
                it.opt("uniqueFlatBlockMatchVerified") == true && it.opt("protectedAppStateUnchanged") == true &&
                it.opt("cartAuthority") == false })
        }
        if (inventory) {
            val saved = File(context.filesDir, "$first-$caseId-catalogue.json")
            require(saved.isFile && saved.length() in 1L..65536L && File(context.filesDir, "$first-$caseId-spent.lock").isFile)
            val prev = JSONObject(saved.readText())
            val gates = prev.getJSONArray("sourceSubgates")
            val keys = setOf("owner","literal","boundedSpan","merchandise","role","amount","pack","obligations","search")
            require(prev.opt("caseId") == PANTRY_FOUR && prev.opt("outcome") == "FROZEN_SOURCE_NOT_PROVEN" &&
                prev.opt("expectedRows") == 4 && prev.opt("preparedRows") == 4 && prev.opt("boundedBasketScope") == false &&
                prev.opt("protectedAppStateUnchanged") == true && prev.opt("uniqueFlatBlockMatchVerified") == true &&
                prev.opt("requestCount") == 3 && prev.opt("catalogueTransportDecoded") == false && !prev.has("rows") &&
                prev.opt("cartAuthority") == false && prev.opt("wholeBasketQualified") == false &&
                prev.getJSONArray("receivedHeaderStatuses").toString() == "[200,200,200]" &&
                prev.getJSONArray("commercialRowOutcomes").let { it.length() == 4 && (0..3).all { i -> it.get(i) == "NOT_REACHED" } } &&
                gates.length() == 4 && (0..3).all { i -> gates.getJSONObject(i).let { g ->
                    g.keys().asSequence().toSet() == keys && keys.all { k -> g.get(k) == (i != 0 || k != "obligations") }
                } }) { "Inventory control requires the unchanged original first attempt" }
        }
        val inventoryMarker = "$first-inventory-control"
        val spentReceipts = if (priceRepeat) listOf(first, inventoryMarker).flatMap { prefix ->
            listOf("catalogue.json", "spent.lock").map { suffix -> File(context.filesDir, "$prefix-$caseId-$suffix") }
        } else emptyList()
        fun baselineDigests() = spentReceipts.map { file ->
            require(file.isFile && file.length() in 0L..65536L) { "Both original spent receipts are required" }
            MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()
        }
        val originalDigests = baselineDigests()
        if (priceRepeat) {
            val prior = JSONObject(File(context.filesDir, "$inventoryMarker-$caseId-catalogue.json").readText())
            require(isSpentPantryInventoryBaseline(prior)) { "The independent inventory control is not the frozen comparison" }
        }
        val marker = when {
            priceRepeat -> "$first-v54-paired-price-control"
            inventory -> inventoryMarker
            else -> first
        }
        val resultFile = File(context.filesDir, "$marker-$caseId-catalogue.json")
        require(!resultFile.exists() && File(context.filesDir, "$marker-$caseId-spent.lock").createNewFile()) {
            "First attempt already consumed; do not retry or overwrite"
        }
        val statusPath = "/swiggy/status"
        val addressPath = "/swiggy/addresses"
        val intentPath = "/swiggy/intent"
        val cataloguePath = "/swiggy/recommendations/batch"
        val inventoryRoute = listOf("GET" to statusPath, "GET" to addressPath, "POST" to cataloguePath)
        val sequence = if (inventory) inventoryRoute else if (instruction == null) listOf("GET" to statusPath, "GET" to addressPath)
            else if (intentOnly) listOf("GET" to statusPath, "POST" to intentPath)
            else listOf("GET" to statusPath, "GET" to addressPath, "POST" to intentPath, "POST" to cataloguePath)
        if (matchingHomePreview) {
            val fixedPreviewSequence = listOf("GET" to statusPath, "GET" to addressPath,
                "POST" to intentPath, "POST" to cataloguePath)
            require(sequence == (if (inventory) inventoryRoute else fixedPreviewSequence) && sequence.none { (_, path) ->
                path.startsWith("/swiggy/cart/") || path.startsWith("/swiggy/checkout") || path.startsWith("/swiggy/payment")
            }) { "Matching-Home preview route is not read-only" }
        }
        val log = mutableListOf<Pair<String, String>>()
        val responseStatuses = mutableListOf<Int>()
        val helper = GroceryIntentCatalogReadOnlyTest()
        val client = helper.client(base, log, if (intentOnly) 15 else 90, sequence.toSet(), sequence.size).newBuilder()
            .addNetworkInterceptor { chain ->
                // The shared guard has already appended this attempt. Enforce order too.
                require(log.toList() == sequence.take(log.size)) { "Unexpected read-only request sequence" }
                chain.proceed(chain.request()).also { responseStatuses += it.code }
            }.build()
        val observation = JSONObject().put("caseId", caseId).put("expectedRows", expectedRows)
            .put("catalogueTransportDecoded", false).put("wholeBasketQualified", false).put("cartAuthority", false)
            .put("homeMatchCount", -1).put("homeScopeVerified", false).put("outcome", "PREFLIGHT")
        val pantryOutcomes = JSONArray(List(expectedRows) { "NOT_REACHED" })
        if ((pantry || fresh) && !inventory) observation.put("commercialRowOutcomes", pantryOutcomes)
        if (fresh) observation.put("customerUiObserved", false).put("wholePricedPreviewModel", false)
        if (inventory) observation.put("inventoryOnly", true)
        if (priceRepeat) observation.put("spentPriceContractRepeat", true).put("tagAndScopeOperatorConfirmed", true)
        val power = requireNotNull(context.getSystemService(android.os.PowerManager::class.java))
        val powerSamples = JSONObject()
        fun samplePower(stage: String) { powerSamples.put(stage, JSONObject()
            .put("interactive", power.isInteractive).put("idle", power.isDeviceIdleMode)) }
        samplePower("start")
        try {
            val status = SwiggyMcpClient.parseStatus(helper.requestJson(client, base, token, "GET", statusPath))
            assertEquals(SwiggyMcpClient.ConnectionState.READY, status.state)
            val home = if (!intentOnly) {
                val rawAddress = helper.requestJson(client, base, token, "GET", addressPath)
                val addresses = SwiggyMcpClient.parseAddressesResponse(rawAddress)
                observation.put("outcome", "ADDRESS_READ")
                val homeCounts = mutableMapOf<String, Int>()
                val homes = addressHelper.ownerApprovedHomes(rawAddress, addresses,
                    args.getString("betaPreviewSalt").orEmpty(), args.getString("betaPreviewAnchors").orEmpty(), homeCounts,
                    diagnoseDirectAddressFields = caseId in setOf("address_detail", "address_roles"),
                    uniqueMatchingHomePreview = matchingHomePreview)
                observation.put("homeMatchCount", homes.size)
                if (!fresh) observation.put("homeScopeCounts", JSONObject().apply {
                    homeCounts.forEach { (key, value) -> put(key, value) }
                })
                if (caseId == "address_roles") {
                    observation.put("outcome", "ADDRESS_ROLE_COUNTS_ONLY")
                    assertEquals(listOf("GET" to statusPath, "GET" to addressPath), log)
                    return
                }
                require(homes.size == 1) { "home_scope_not_unique" }
                val home = homes.single()
                if (matchingHomePreview) {
                    observation.put("homeScopeVerified", false).put("uniqueFlatBlockMatchVerified", true)
                        .put("limitedPreviewScope", "unique_flat_block_stock_price_only")
                } else observation.put("homeScopeVerified", true)
                observation.put("outcome", "HOME_SCOPE")
                if (instruction == null) {
                    assertEquals(sequence, log)
                    return
                }
                if (!fresh) observation.put("cartAddressAgrees", addresses.currentCartAddressId == home.id)
                    .put("addressScope", if (matchingHomePreview) "unique_flat_block_stock_price_preview_only"
                        else "owner_approved_saved_home_search_only")
                home
            } else null
            if (inventory) {
                observation.put("outcome", "INVENTORY_READ")
                val queries = listOf("salted peanuts 200 g", "500 g thick poha", "1000 g fine sooji", "250 g seedless tamarind")
                val wire = SwiggyMcpClient.recommendationBatchWire(requireNotNull(home).id, queries,
                    List(4) { null }, List(4) { null })
                require(JSONObject(wire.body).keys().asSequence().toSet() == setOf("addressId", "queries", "strictMatchPhrases"))
                val raw = helper.requestJson(client, base, token, "POST", cataloguePath, postWire = wire)
                val decoded = wire.parse(raw)
                val rawRows = diagnosticRows(raw, decoded, queries)
                val counts = decoded.mapIndexed { i, row ->
                    val offers = row.candidates
                    JSONObject().put("returnedCandidates", offers.size)
                        .put("positiveWirePricePresentCandidates", offers.count { selectedWirePricePresent(rawRows[i], it) })
                        .put("unverifiedWirePriceOnlyCandidates", offers.count { c -> selectedWirePricePresent(rawRows[i], c) &&
                            c.catalogueUnitPrice?.belongsTo(c) != true })
                        .put("verifiedInrPerSaleUnitCandidates", offers.count { c -> c.catalogueUnitPrice?.belongsTo(c) == true })
                }
                assertEquals(inventoryRoute, log)
                observation.put("inventoryRows", JSONArray(counts)).put("catalogueTransportDecoded", true)
                    .put("outcome", if (priceRepeat) "PAIRED_PRICE_CONTRACT_READ_ONLY" else "GOLD_QUERY_INVENTORY_ONLY")
                return
            }
            observation.put("outcome", "INTENT").put("intentOnly", intentOnly)
            val provider = GroceryIntentProvider.OPENAI
            val wire = SwiggyMcpClient.intentPreparationWire(
                requireNotNull(instruction), provider, GroceryIntentContract.INTERPRETED,
            )
            samplePower("intentStart")
            val raw = helper.requestJson(client, base, token, "POST", intentPath, postWire = wire)
            samplePower("intentBody")
            observation.put("outcome", "INTENT_RESPONSE_RECEIVED")
            val envelope = JSONObject(raw)
            observation.put("outcome", "INTENT_ENVELOPE")
            assertEquals(target.model, envelope.getString("model"))
            assertEquals(target.promptVersion, envelope.getString("promptVersion"))
            if (!fresh) observation.put("model", envelope.getString("model")).put("promptVersion", envelope.getString("promptVersion"))
                .put("intentLatencyMs", envelope.getDouble("latencyMs"))
            observation.put("outcome", "INTENT_DECODE")
            val review = GroceryIntentInterpretedResponse.parse(raw, instruction)
            observation.put("intentHoldCount", review.holdReasons.size)
                .put("intentHoldCountsByCode", intentHoldCounts(review.holdReasons))
            observation.put("outcome", "INTENT_PREPARATION")
            val prepared = if (pantry || fresh) try {
                review.prepareOrRequestEdit()
            } catch (_: GroceryLocalEditHold) {
                observation.put("outcome", "ROW_EDIT_REQUIRED")
                assertEquals(sequence.take(3), log)
                return
            } catch (_: IntentNeedsReviewException) {
                observation.put("outcome", "WHOLE_SOURCE_REVIEW_REQUIRED")
                assertEquals(sequence.take(3), log)
                return
            } else review.prepareForReview()
            val items = prepared.items
            observation.put("preparedRows", items.size)
            if (fresh) {
                val checks = if (items.size == expectedRows) items.mapIndexed(::freshSourceHold) else emptyList()
                val scope = items.size == expectedRows && auditedIntentBasketMatches(items, FRESH_SOURCE, prepared.auditedBasket) &&
                    prepared.unresolvedText.isEmpty() && prepared.excludedText.isEmpty() && prepared.fulfillmentConstraints.isEmpty() &&
                    prepared.itemReviewConcerns.isEmpty() && prepared.auditedBasket?.backgroundProposals?.all {
                        it.source.text.trim() in setOf("Please", "bring", "Please bring", "and", ".")
                    } == true
                observation.put("sourceRowHolds", JSONArray(checks.map { it ?: "PASS" })).put("boundedBasketScope",scope)
                if (!scope || checks.any { it != null }) {
                    observation.put("outcome", if (items.size != expectedRows) "SOURCE_ROW_COUNT" else "FROZEN_SOURCE_NOT_PROVEN")
                    assertEquals(sequence.take(3), log)
                    return
                }
            }
            require(items.size == expectedRows && items.size <= SWIGGY_RECOMMENDATION_BATCH_SIZE && prepared.auditedBasket != null)
            observation.put("preparedRows", items.size)
            val sourceChecks = if (pantry) items.mapIndexed(::pantrySourceChecks) else emptyList()
            if (pantry) {
                val scopeBound = auditedIntentBasketMatches(items, PANTRY_SOURCE, prepared.auditedBasket) &&
                    prepared.unresolvedText.isEmpty() && prepared.excludedText.isEmpty() &&
                    prepared.fulfillmentConstraints.isEmpty() && prepared.itemReviewConcerns.isEmpty() &&
                    checkNotNull(prepared.auditedBasket).backgroundProposals.all { it.source.text.trim() in setOf("Get me", "please", "please.", ", please.") }
                observation.put("sourceRowMatches", JSONArray(sourceChecks.map { it.strict }))
                    .put("sourceSubgates", JSONArray(sourceChecks.map { it.counts() }))
                    .put("boundedBasketScope", scopeBound)
                if (!scopeBound || !sourceChecks.all { it.mayInspectStock }) {
                    observation.put("outcome", "FROZEN_SOURCE_NOT_PROVEN")
                    assertEquals(sequence.take(3), log)
                    return
                }
                observation.put("stockDiagnosticOnly", sourceChecks.any { !it.strict })
            }
            if (diagnostic.rolePackExpectations.isNotEmpty()) {
                val checks = diagnostic.rolePackExpectations.mapIndexed { index, expected ->
                    items.getOrNull(index)?.let {
                        rolePackPreparationCheck(it, expected, requireNotNull(instruction), index, expectedRows)
                    } ?: RolePackPreparationCheck(false, false, false, false)
                }
                observation.put("rolePackPreparationEvidence", rolePackPreparationCounts(checks))
                if (checks.any { !it.passed }) {
                    observation.put("outcome", "ROLE_PACK_PREPARATION_NOT_PROVEN")
                    assertEquals(sequence.take(3), log)
                    return
                }
            }
            if (diagnostic.physicalTotalExpectations.isNotEmpty()) {
                val checks = diagnostic.physicalTotalExpectations.mapIndexed { index, expected ->
                    items.getOrNull(index)?.let {
                        physicalTotalPreparationCheck(it, expected, requireNotNull(instruction), index, expectedRows)
                    } ?: PhysicalTotalPreparationCheck(false, false, false)
                }
                observation.put("physicalTotalPreparationEvidence", physicalTotalPreparationCounts(checks))
                if (checks.any { !it.passed }) {
                    observation.put("physicalPreviewSubscore", physicalPreviewSubscoreCounts(
                        diagnostic.physicalTotalExpectations.map { PhysicalPreviewSubscore(false, false, false, false) }))
                    observation.put("outcome", "PHYSICAL_TOTAL_PREPARATION_NOT_PROVEN")
                    assertEquals(sequence.take(3), log)
                    return
                }
            }
            if (caseId == "plainDahiGudUnitsNov10") {
                val unitChecks = unitsExpectations.mapIndexed { index, expected ->
                    items.getOrNull(index)?.let { unitsSourceMatches(it, expected, requireNotNull(instruction), index) } ?: false
                }
                observation.put("sourceUnitExpectationMatchedCount", unitChecks.count { it })
                if (unitChecks.size != 2 || unitChecks.any { !it }) {
                    observation.put("outcome", "SOURCE_UNIT_EXPECTATION_NOT_PROVEN")
                    assertEquals(sequence.take(3), log)
                    return
                }
            }
            if (intentOnly) {
                observation.put("preparedRows", items.size).put("outcome", "INTENT_PREPARED_NOT_CATALOGUE")
                assertEquals(sequence, log)
                return
            }
            val queries = items.map(::swiggyRecommendationQuery)
            val expectedSellerProperties = requireNotNull(SwiggyMcpClient.recommendationSellerProperties(
                queries, items.map { it.strictMatchPhrase }, items))
            val batchWire = SwiggyMcpClient.recommendationBatchWire(requireNotNull(home).id, queries,
                items.map { it.strictMatchPhrase }, items.map { it.ingredientProvenance }, items, provider)
            val request = JSONObject(batchWire.body)
            if (fresh && (!freshWireGold(request) || !sellerPropertyRequestMatches(request, expectedSellerProperties, provider.requestValue))) {
                observation.put("outcome","SOURCE_WIRE_MISMATCH")
                assertEquals(sequence.take(3), log)
                return
            }
            if (diagnostic.requiresAuditedPhysicalTotals) {
                val totals = request.optJSONArray("auditedPhysicalTotals")
                require(totals != null && totals.length() == diagnostic.physicalTotalExpectations.size &&
                    diagnostic.physicalTotalExpectations.withIndex().all { (i, expected) ->
                        val hint = totals.optJSONObject(i) ?: return@all false
                        val grams = (expected.total as? Quantity.Weight)?.grams ?: return@all false
                        hint.length() == 2 && hint.opt("amount") == grams && hint.opt("unit") == "g"
                    }) { "Current source did not emit both exact totals; no catalogue comparison" }
            }
            require(sellerPropertyRequestMatches(request, expectedSellerProperties, provider.requestValue)) {
                "seller_property_request_gate"
            }
            observation.put("outcome", "CATALOGUE")
            samplePower("catalogueStart")
            val catalogueRaw = helper.requestJson(client, base, token, "POST", cataloguePath, postWire = batchWire)
            observation.put("outcome", "CATALOGUE_RESPONSE_RECEIVED")
            val decoded = batchWire.parse(catalogueRaw)
            val result = if (pantry || fresh) SwiggyMcpClient.reconcileCatalogueVetoes(decoded) else decoded
            require(result.size == items.size && areSwiggyRecommendationsOrdered(result, queries))
            val rawRows = diagnosticRows(catalogueRaw, result, queries)
            var matched = 0
            var exact = 0
            var expectedRolePackExactTwo = 0
            var proposals = 0
            var sellerReceipts = 0
            val physicalPreviewChecks = mutableListOf<PhysicalPreviewSubscore>()
            val rows = JSONArray()
            val currentOffers = mutableMapOf<Int, SwiggyMcpClient.RecommendationCandidate>()
            val currentPreviews = mutableListOf<SwiggyMcpClient.RequestedItem>()
            val assessedRows = mutableListOf<ParsedItem>()
            val freshLines = mutableListOf<SwiggyPackReviewLine>()
            result.forEachIndexed { index, recommendations ->
                val item = assessSwiggyIntentQuantity(items[index], recommendations)
                val eligible = swiggyUsableCandidates(item, recommendations, if (pantry || fresh) Int.MAX_VALUE else SWIGGY_MAX_CANDIDATES)
                val chosen = if (fresh) swiggyAutomaticPackChoice(item, eligible, recommendations.suggested)
                else if (pantry) swiggyAutomaticPackChoice(item, eligible, recommendations.suggested)
                    ?.let { swiggyDefaultSuggestion(item, eligible.take(SWIGGY_MAX_CANDIDATES), recommendations.suggested) }
                else eligible.takeIf { it.isNotEmpty() }?.let {
                    swiggyDefaultSuggestion(item, it, preferred = recommendations.suggested)
                }
                val preview = chosen?.let { swiggyPreviewItemFromParsedItem(it, item) }
                if (pantry || fresh) {
                    assessedRows += item
                    val visible = if (fresh) eligible else eligible.take(SWIGGY_MAX_CANDIDATES)
                    if (chosen != null && preview != null && visible.count { it == chosen } == 1 &&
                        recommendations.candidates.count { it.spinId == chosen.spinId && it.skuId == chosen.skuId } == 1 &&
                        preview.spinId == chosen.spinId && !chosen.skuId.isNullOrBlank() && preview.skuId == chosen.skuId) {
                        currentOffers[index] = chosen
                        currentPreviews += preview
                    }
                }
                val quantity = chosen?.let { resolveSwiggyCartQuantity(item, it) }
                val unitExpectation = unitsExpectations.getOrNull(index).takeIf { caseId == "plainDahiGudUnitsNov10" }
                val selectedCountMatchesExpectation = unitExpectation != null && when (quantity) {
                    is SwiggyCartQuantityResolution.Exact -> quantity.cartUnits
                    is SwiggyCartQuantityResolution.RetailProposal -> quantity.cartUnits
                    else -> null
                } == unitExpectation.count
                val selectedVariantSizeMatchesExpectation = unitExpectation != null && chosen?.ownedOuterAndNetSize()?.let {
                    it.outer == "pack" && it.size.dimension == GroceryPackDimension.WEIGHT &&
                        it.size.baseValue.compareTo(unitExpectation.packGrams.toBigDecimal()) == 0
                } == true
                val expectedRolePack = diagnostic.rolePackExpectations.getOrNull(index)
                val exactTwoForRolePack = expectedRolePack != null &&
                    quantity is SwiggyCartQuantityResolution.Exact && quantity.cartUnits == 2
                val requirement = validatedSellerPropertyRequirement(item)
                val sellerBound = chosen != null && requirement != null &&
                    chosen.sellerAssessment?.matches(requirement, chosen) == true
                diagnostic.physicalTotalExpectations.getOrNull(index)?.let { expected ->
                    val exactUnits = (quantity as? SwiggyCartQuantityResolution.Exact)?.cartUnits
                    physicalPreviewChecks += chosen?.let { selected ->
                        physicalPreviewSubscore(items[index], expected, requireNotNull(instruction), index, expectedRows,
                            selected, rawRows[index], preview, exactUnits, requirement == null || sellerBound)
                    } ?: PhysicalPreviewSubscore(false, false, requirement == null, false)
                }
                val gates = recommendations.candidates.map { candidate ->
                    CandidateGate(isSwiggyCandidateAllowed(item, candidate), requirement != null &&
                        candidate.sellerAssessment?.matches(requirement, candidate) == true,
                        resolveSwiggyCartQuantity(item, candidate))
                }
                val quantityGate = gates.filter { it.identity && (requirement == null || it.seller) }
                val contentHolds = recommendations.candidates.map { swiggyCatalogueContentHold(item, it) }
                if (fresh) {
                    // Never pick a plausible alternative for the shopper. Distinguish an uncertain title,
                    // a real size choice, a real price hold, and a proved wrong amount.
                    val rowHold = swiggyIntentQuantityIssue(item,recommendations) != null
                    fun grade(c: SwiggyMcpClient.RecommendationCandidate): String {
                        if (recommendations.candidates.count { it.spinId == c.spinId } != 1 ||
                            recommendations.candidates.count { it.skuId == c.skuId } != 1) return "SELECTED_SKU_UNVERIFIED"
                        val q = resolveSwiggyCartQuantity(item,c) as? SwiggyCartQuantityResolution.Exact ?: return "QUANTITY_NOT_EXACT"
                        if (requirement != null && c.sellerAssessment?.matches(requirement,c) != true) return "SELLER_REQUIREMENT"
                        val match = pantryCommercialOutcome(index,c,swiggyPreviewItemFromParsedItem(c,item),q.cartUnits,fresh = true)
                        return if (match == "EXACT" && c.catalogueUnitPrice?.belongsTo(c) != true) "EXACT_PRICE_UNCONFIRMED" else match
                    }
                    val outcome = when {
                        recommendations.candidates.isEmpty() -> "NO_CANDIDATES_RETURNED"
                        rowHold -> "ROW_QUANTITY_HOLD"
                        eligible.isEmpty() -> "NO_ELIGIBLE_OFFER"
                        chosen == null -> "EXPLICIT_PACK_CHOICE_NEEDED"
                        index !in currentOffers -> "SELECTED_SKU_UNVERIFIED"
                        else -> grade(chosen)
                    }
                    pantryOutcomes.put(index,outcome)
                    val alternatives = eligible.filterNot { it == chosen }.map(::grade)
                    val reading = if (eligible.isEmpty()) swiggyProductReadingReviewOffers(item,recommendations) else emptyList()
                    rows.put(JSONObject().put("candidateCount",recommendations.candidates.size)
                        .put("firstContentHolds",JSONObject(contentHolds.filterNotNull().groupingBy { it.broadCategory }.eachCount()))
                        .put("firstIdentityHolds",JSONObject(contentHolds.filterNotNull().filter { it.isProductIdentity }.groupingBy { it.name }.eachCount()))
                        .put("contentPassing",contentHolds.count { it == null }).put("rowQuantityHeld",rowHold)
                        .put("contentPassQuantityHolds",quantityHoldCounts(gates.zip(contentHolds).mapNotNull { (gate,hold) ->
                            (gate.quantity as? SwiggyCartQuantityResolution.Held)?.reason?.takeIf { hold == null }
                        }))
                        .put("eligibleCount",eligible.size).put("validPricedNonselectedOffers",alternatives.count { it == "EXACT" })
                        .put("validUnpricedNonselectedOffers",alternatives.count { it == "EXACT_PRICE_UNCONFIRMED" })
                        .put("explicitIdentityProposalsNotSelected",reading.size).put("ordinarySelected",chosen != null))
                    if (chosen != null) {
                        val quantities = eligible.map { swiggyPreviewItemFromParsedItem(it,item).quantity }
                        freshLines += SwiggyPackReviewLine(index,swiggyDisplayItem(item),eligible,chosen,eligible.size > 1,
                            eligible.mapIndexed { j,c -> swiggyIdentityListing(c) + " — " +
                                swiggyPackPriceLine(quantities[j],c,swiggyOfferedPackMeasure(item,c)) }, quantities)
                    }
                    return@forEachIndexed
                }
                if (preview != null) matched++
                if (quantity is SwiggyCartQuantityResolution.Exact) exact++
                if (exactTwoForRolePack) expectedRolePackExactTwo++
                if (quantity is SwiggyCartQuantityResolution.RetailProposal) proposals++
                if (sellerBound) sellerReceipts++
                val rowReport = JSONObject()
                if (pantry) {
                    val units = (quantity as? SwiggyCartQuantityResolution.Exact)?.cartUnits
                    val price = chosen?.let { c -> c.catalogueUnitPrice?.takeIf { it.belongsTo(c) } }
                    val outcome = pantryCommercialOutcome(index, chosen, preview, units)
                    pantryOutcomes.put(index, when {
                        chosen == null && eligible.size > 1 -> "NEEDS_EXPLICIT_CHOICE"
                        outcome == "EXACT" && !sourceChecks[index].strict -> "STOCK_MATCH_ONLY_SOURCE_INCONCLUSIVE"
                        outcome == "EXACT" && index !in currentOffers -> "SELECTED_SKU_UNVERIFIED"
                        else -> outcome
                    })
                    rowReport.put("requiresExplicitPackChoice", eligible.size > 1 && chosen == null)
                        .put("skuBoundUnitPriceKnown", price != null)
                        .put("countDerivedLinePriceKnown", price != null && units != null && units in 1..100)
                } else rowReport.put("selectedPositiveWirePricePresent", selectedWirePricePresent(rawRows[index], chosen))
                rows.put(rowReport.put("rowIndex", index).put("candidateCount", recommendations.candidates.size)
                    .put("catalogueQuantityEvidenceCounts", catalogueQuantityEvidenceCounts(recommendations.candidates))
                    .put("rowQuantityHeld", swiggyIntentQuantityIssue(item, recommendations) != null)
                    .put("exactHealthHold", swiggyNeedsExactHealthProduct(item))
                    .put("warningRowCounts", warningCounts(rawRows[index]))
                    .put("quantityGateCandidateCount", quantityGate.size)
                    .put("quantityGateHoldCounts", quantityHoldCounts(quantityGate.mapNotNull {
                        (it.quantity as? SwiggyCartQuantityResolution.Held)?.reason
                    }))
                    .put("candidateQuantityNotHeld", gates.count { it.quantity !is SwiggyCartQuantityResolution.Held })
                    .put("candidateContentAllowed", contentHolds.count { it == null })
                    .put("firstContentHolds", JSONObject(contentHolds.filterNotNull().groupingBy { it.broadCategory }.eachCount()))
                    .put("firstIdentityHolds", JSONObject(contentHolds.filterNotNull().filter { it.isProductIdentity }.groupingBy { it.name }.eachCount()))
                    .put("candidateIdentityAllowed", gates.count { it.identity })
                    .put("candidateSellerBound", gates.count { it.seller })
                    .put("eligibleCount", eligible.size).put("previewConstructed", preview != null)
                    .put("sellerRequirementPresent", requirement != null).put("selectedSellerReceiptBound", sellerBound)
                    .put("exactQuantity", quantity is SwiggyCartQuantityResolution.Exact)
                    .put("selectedCountMatchesSourceExpectation", selectedCountMatchesExpectation)
                    .put("selectedVariantPackSizeMatchesSourceExpectation", selectedVariantSizeMatchesExpectation)
                    .put("expectedRolePackExactTwo", exactTwoForRolePack)
                    .put("retailProposal", quantity is SwiggyCartQuantityResolution.RetailProposal))
            }
            if (fresh) {
                val exactPriced = (0 until expectedRows).all { pantryOutcomes.getString(it) == "EXACT" }
                val requestShape = SwiggyCartReviewRequest.build(assessedRows,currentOffers,emptySet(),prepared.auditedBasket)
                val bound = currentOffers.size == expectedRows && currentOffers.values.map { it.spinId }.distinct().size == expectedRows &&
                    currentOffers.values.map { it.skuId }.distinct().size == expectedRows && requestShape != null &&
                    requestShape.quantityProposals.isEmpty() && requestShape.requestedItems == currentPreviews
                // Only grade a fully selected screen model. Do not launch an Activity, touch a choice, or
                // claim that a customer saw this view. The cart-plan wire is never sent.
                val model = if (freshLines.size != expectedRows) null else swiggyInlinePackReviewScreen(
                    freshLines,{ _,_ -> error("No choices in a read-only probe") },{}, {})
                val displayed = exactPriced && bound && model != null && model.rows.size == expectedRows &&
                    model.primary == null && model.blockedPrimaryLabel == "Add to cart" && currentPreviews.withIndex().all { (i,p) ->
                        val price = currentOffers[i]?.catalogueUnitPrice ?: return@all false
                        val line = "${showSwiggyRupees(price.amountPaise)} each · ${showSwiggyRupees(price.amountPaise * p.quantity)} for ${p.quantity}"
                        model.rows[i].detail?.contains(line) == true
                    }
                observation.put("rows",rows).put("catalogueTransportDecoded",true)
                    .put("localWholeReviewRequestMatched",bound).put("wholePricedPreviewModel",displayed)
                    .put("outcome", if (displayed) "WHOLE_EXACT_PRICED_MODEL" else if (exactPriced) "REVIEW_MODEL_NOT_PROVEN"
                        else "FIRST_COMMERCIAL_HOLD")
                assertEquals(sequence,log)
                return
            }
            if (pantry) {
                // Same local check as the coordinator before any cart-plan network request. Never dispatch it.
                val request = SwiggyCartReviewRequest.build(assessedRows, currentOffers, emptySet(), prepared.auditedBasket)
                val complete = request != null && currentOffers.size == expectedRows &&
                    currentOffers.values.distinctBy { it.spinId }.size == expectedRows &&
                    currentOffers.values.distinctBy { it.skuId }.size == expectedRows &&
                    request.requestedItems == currentPreviews && request.quantityProposals.isEmpty()
                val allPriced = currentOffers.size == expectedRows && currentOffers.values.all { c -> c.catalogueUnitPrice?.belongsTo(c) == true }
                observation.put("localWholeReviewRequestMatched", complete)
                    .put("wholeReviewAllExactAndPriced", complete && allPriced && sourceChecks.all { it.strict } &&
                        (0 until expectedRows).all { pantryOutcomes.getString(it) == "EXACT" })
                    .put("renderedReviewVerified", false)
            }
            if (diagnostic.rolePackExpectations.isNotEmpty()) {
                observation.put("rolePackSelectedExactTwoCount", expectedRolePackExactTwo)
            }
            if (physicalPreviewChecks.isNotEmpty()) {
                observation.put("physicalPreviewSubscore", physicalPreviewSubscoreCounts(physicalPreviewChecks))
            }
            observation.put("rows", rows).put("matchedRows", matched).put("catalogueTransportDecoded", true)
                .put("exactQuantityRows", exact).put("retailProposalRows", proposals).put("boundSellerReceiptRows", sellerReceipts)
                .put("outcome", when {
                    diagnostic.rolePackExpectations.isNotEmpty() && matched > expectedRolePackExactTwo -> "ROLE_PACK_SELECTION_NOT_PROVEN"
                    diagnostic.physicalTotalExpectations.isNotEmpty() && matched > exact -> "PHYSICAL_QUANTITY_NOT_PROVEN"
                    matched == expectedRows -> "ALL_ROWS_PREVIEWED_NOT_QUALIFIED"
                    else -> "UNRESOLVED_CATALOGUE_ROWS"
                })
            assertEquals(sequence, log)
            // A successful transport is evidence, but missing candidates are not successful baskets.
        } catch (error: Throwable) {
            if (error !is Exception && error !is AssertionError) throw error
            observation.put("failedStage", observation.getString("outcome")).put("outcome", "FAILED")
            val safeMessage = error.message.orEmpty().takeIf { Regex("^home_scope_[a-z_]+$").matches(it) }
            Regex("^Read-only intent catalogue HTTP ([1-5][0-9]{2});").find(error.message.orEmpty())?.let {
                observation.put("httpStatus", it.groupValues[1].toInt())
            }
            observation.put("failureCode", safeMessage ?: diagnosticFailureBucket(error))
            throw IllegalStateException("Read-only interpreted probe stopped; see aggregate result")
        } finally {
            try {
                val unchanged = before == stateHashes()
                if (fresh && !unchanged) observation.put("wholePricedPreviewModel",false).put("outcome","PROTECTED_STATE_CHANGED")
                val originalsUnchanged = !priceRepeat || baselineDigests() == originalDigests
                if (priceRepeat) observation.put("originalReceiptsUnchanged", originalsUnchanged)
                samplePower("end")
                observation.put("protectedAppStateUnchanged", unchanged).put("requestCount", log.size)
                    .put("receivedHeaderStatuses", JSONArray(responseStatuses))
                if (!fresh) observation.put("devicePower", powerSamples)
                resultFile.writeText(observation.toString())
                inst.sendStatus(0, Bundle().apply { putString("interpreted_catalogue_result", observation.toString()) })
                assertTrue("Protected app state changed during read-only probe", unchanged)
                assertTrue("Original spent receipts changed during the repeat", originalsUnchanged)
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    private fun isSpentPantryInventoryBaseline(prior: JSONObject): Boolean {
        val counts = prior.optJSONArray("inventoryRows") ?: return false
        val keys = setOf("returnedCandidates", "positiveWirePricePresentCandidates",
            "unverifiedWirePriceOnlyCandidates", "verifiedInrPerSaleUnitCandidates")
        return prior.opt("caseId") == PANTRY_FOUR && prior.opt("outcome") == "GOLD_QUERY_INVENTORY_ONLY" &&
            prior.opt("inventoryOnly") == true && prior.opt("catalogueTransportDecoded") == true &&
            prior.opt("expectedRows") == 4 && prior.opt("protectedAppStateUnchanged") == true &&
            prior.opt("uniqueFlatBlockMatchVerified") == true && prior.opt("addressScope") == "unique_flat_block_stock_price_preview_only" &&
            prior.opt("requestCount") == 3 && prior.optJSONArray("receivedHeaderStatuses")?.toString() == "[200,200,200]" &&
            prior.opt("cartAuthority") == false && prior.opt("wholeBasketQualified") == false &&
            counts.length() == 4 && listOf(3, 2, 0, 0).withIndex().all { (i, n) ->
                val row = counts.optJSONObject(i) ?: return@all false
                row.keys().asSequence().toSet() == keys && keys.all { key ->
                    row.opt(key) == if (key == "verifiedInrPerSaleUnitCandidates") 0 else n
                }
            }
    }

    @Test fun pairedPriceControlRejectsMissingOrChangedBaselineOffline() {
        val rows = JSONArray(listOf(3, 2, 0, 0).map { n -> JSONObject().put("returnedCandidates", n)
            .put("positiveWirePricePresentCandidates", n).put("unverifiedWirePriceOnlyCandidates", n)
            .put("verifiedInrPerSaleUnitCandidates", 0) })
        val receipt = JSONObject().put("caseId", PANTRY_FOUR).put("outcome", "GOLD_QUERY_INVENTORY_ONLY")
            .put("inventoryOnly", true).put("catalogueTransportDecoded", true).put("expectedRows", 4)
            .put("protectedAppStateUnchanged", true).put("uniqueFlatBlockMatchVerified", true)
            .put("addressScope", "unique_flat_block_stock_price_preview_only").put("requestCount", 3)
            .put("receivedHeaderStatuses", JSONArray(listOf(200,200,200))).put("cartAuthority", false)
            .put("wholeBasketQualified", false).put("inventoryRows", rows)
        assertTrue(isSpentPantryInventoryBaseline(receipt))
        assertFalse(isSpentPantryInventoryBaseline(JSONObject(receipt.toString()).put("uniqueFlatBlockMatchVerified", false)))
        assertFalse(isSpentPantryInventoryBaseline(JSONObject(receipt.toString()).put("outcome", "PAIRED_PRICE_CONTRACT_READ_ONLY")))
        rows.getJSONObject(0).put("verifiedInrPerSaleUnitCandidates", 1)
        assertFalse(isSpentPantryInventoryBaseline(receipt))
    }

    @Test
    fun rolePackOracleRequiresSourceBoundInterpretedRowsOffline() {
        val diagnostic = diagnosticCases.getValue("rolePacks2")
        assertEquals(2, diagnostic.expectedRows)
        assertEquals(listOf("basmati rice", "toned milk"), diagnostic.rolePackExpectations.map { it.identity })
        assertEquals(listOf(1000, 1000), diagnostic.rolePackExpectations.map {
            when (val quantity = it.quantity) {
                is Quantity.Weight -> quantity.grams
                is Quantity.Volume -> quantity.ml
                else -> -1
            }
        })
        assertEquals(listOf(500 to "g", 500 to "ml"), diagnostic.rolePackExpectations.map { it.packAmount to it.packUnit })

        // Plausible query/total text alone cannot satisfy the oracle without the immutable interpreted receipt.
        val unbound = ParsedItem(
            rawText = "synthetic row", query = "basmati rice pack 500 g", strictMatchPhrase = "basmati rice pack 500 g",
            quantity = Quantity.Weight(1000), requiresIntentQuantityProof = true,
        )
        val check = rolePackPreparationCheck(unbound, diagnostic.rolePackExpectations.first(),
            requireNotNull(diagnostic.instruction), 0, diagnostic.expectedRows)
        assertFalse(check.sourceBound)
        assertFalse(check.passed)
        val instruction = requireNotNull(diagnostic.instruction)
        val primary = "1 kg of basmati rice in 500 g packs"
        val original = unbound.copy(rawText = primary, query = "basmati rice 500 g", strictMatchPhrase = "basmati rice 500 g")
        fun amount(atom: String, unit: String): com.example.beta.automation.IntentLocalAmount {
            val start = primary.indexOf(atom)
            return com.example.beta.automation.IntentLocalAmount(primary, start, start + atom.length, atom, atom.toBigDecimal(), unit)
        }
        val basket = AuditedIntentBasket(instruction, "synthetic", 2, "synthetic", emptyList())
        val bound = AuditedIntentProvenance.create(basket, 0, original, "physical_total", null,
            fixtureSubject(primary, "basmati rice", amount("1", "kg"), amount("500", "g")),
            amount("1", "kg"), amount("500", "g"), emptyList(), null, bareHighPieceIdentity = null).project()
        assertTrue(rolePackPreparationCheck(bound, diagnostic.rolePackExpectations.first(), instruction, 0, 2).passed)
        assertFalse(rolePackPreparationCheck(bound, diagnostic.rolePackExpectations.last(), instruction, 0, 2).passed)
        assertFalse(rolePackPreparationCheck(bound, diagnostic.rolePackExpectations.first(), instruction, 1, 2).passed)
        val large = diagnosticCases.getValue("retailHinglish2")
        val full = requireNotNull(large.instruction)
        val primaryKg = "2 kg masoor dal in 1 kg packs"
        val largeBasket = AuditedIntentBasket(full, "synthetic", 2, "synthetic", emptyList())
        fun projected(packLabel: String): ParsedItem {
            val query = "masoor dal $packLabel"
            val item = original.copy(rawText = primaryKg, query = query, strictMatchPhrase = query, quantity = Quantity.Weight(2000))
            fun kg(digit: String) = primaryKg.indexOf(digit).let { at ->
                com.example.beta.automation.IntentLocalAmount(primaryKg, at, at + 1, digit, digit.toBigDecimal(), "kg")
            }
            return AuditedIntentProvenance.create(largeBasket, 0, item, "physical_total", null,
                fixtureSubject(primaryKg, "masoor dal", kg("2"), kg("1")), kg("2"), kg("1"), emptyList(), null,
                bareHighPieceIdentity = null).project()
        }
        for (rendered in listOf("1 kg", "1000 g", "1000 ml", "100 g", "1000 g or 1 kg")) {
            val actual = rolePackPreparationCheck(projected(rendered), large.rolePackExpectations.first(), full, 0, 2)
            assertEquals(rendered, rendered == "1 kg" || rendered == "1000 g", actual.passed)
        }
    }

    @Test
    fun basic2PhysicalTotalAndSellerPropertyGatesAreSourceBoundOffline() {
        val diagnostic = diagnosticCases.getValue("basic2")
        val priceRegression = diagnosticCases.getValue("priceRice1")
        assertTrue(priceRegression.matchingHomeAllowed)
        assertEquals(1, priceRegression.expectedRows)
        assertEquals(listOf(diagnostic.physicalTotalExpectations.first()), priceRegression.physicalTotalExpectations)
        val instruction = requireNotNull(diagnostic.instruction)
        assertEquals("Please get 1 kg basmati rice and 500 g white sugar.", instruction)
        val basket = AuditedIntentBasket(instruction, "synthetic", 2, "synthetic", emptyList())
        fun projected(index: Int, identity: String, total: Quantity, seller: SellerPropertyRequirement? = null,
                      unexpectedPerUnitSize: Boolean = false): ParsedItem {
            val expected = diagnostic.physicalTotalExpectations[index]
            val source = expected.sourceQuote
            val measure = source.substringBefore(' ')
            val unit = if (measure == "1") "kg" else "g"
            val amount = com.example.beta.automation.IntentLocalAmount(source, 0, measure.length, measure,
                if (unit == "kg") BigDecimal.ONE else BigDecimal(500), unit)
            val item = ParsedItem(source, identity, total, strictMatchPhrase = identity, requiresIntentQuantityProof = true)
            return AuditedIntentProvenance.create(basket, index, item, "physical_total", null,
                fixtureSubject(source, if (index == 0) "basmati rice" else "white sugar", amount),
                amount, amount.takeIf { unexpectedPerUnitSize }, emptyList(), seller, bareHighPieceIdentity = null).project()
        }

        val sourceBoundRows = listOf(
            projected(0, "basmati rice", Quantity.Weight(1000)),
            projected(1, "white sugar", Quantity.Weight(500)),
        )
        val expectedChecks = diagnostic.physicalTotalExpectations.mapIndexed { index, expected ->
            physicalTotalPreparationCheck(sourceBoundRows[index], expected, instruction, index, 2)
        }
        assertTrue(expectedChecks.all { it.passed })
        assertEquals(2, physicalTotalPreparationCounts(expectedChecks).getInt("identityAndRequirementCount"))
        assertFalse(physicalTotalPreparationCheck(projected(0, "ordinary rice", Quantity.Weight(1000)),
            diagnostic.physicalTotalExpectations[0], instruction, 0, 2).passed)
        assertFalse(physicalTotalPreparationCheck(projected(0, "basmati rice", Quantity.Weight(500)),
            diagnostic.physicalTotalExpectations[0], instruction, 0, 2).passed)
        assertFalse(physicalTotalPreparationCheck(projected(0, "basmati rice", Quantity.Weight(1000),
            unexpectedPerUnitSize = true), diagnostic.physicalTotalExpectations[0], instruction, 0, 2).passed)
        assertFalse(sourceBoundRows.reversed().mapIndexed { index, item ->
            physicalTotalPreparationCheck(item, diagnostic.physicalTotalExpectations[index], instruction, index, 2).passed
        }.all { it })
        assertFalse(physicalTotalPreparationCheck(ParsedItem("1 kg basmati rice", "basmati rice",
            Quantity.Weight(1000), strictMatchPhrase = "basmati rice"), diagnostic.physicalTotalExpectations[0],
            instruction, 0, 2).passed)

        val riceExpected = diagnostic.physicalTotalExpectations[0]
        val riceSource = riceExpected.sourceQuote
        val basmatiStart = riceSource.indexOf("basmati")
        val sellerQualification = requireNotNull(SellerPropertyRequirement.fromSource("rice",
            GroceryIntentReviewV2Quote(riceSource, 0, riceSource.length),
            listOf(GroceryIntentReviewV2Quote("basmati", basmatiStart, basmatiStart + "basmati".length))))
        assertTrue(physicalTotalPreparationCheck(projected(0, "rice", Quantity.Weight(1000), sellerQualification),
            riceExpected, instruction, 0, 2).passed)
        assertFalse(physicalTotalPreparationCheck(projected(0, "rice", Quantity.Weight(1000)),
            riceExpected, instruction, 0, 2).passed)

        val noSku = SwiggyMcpClient.RecommendationCandidate("synthetic-rice-spin", "Basmati Rice")
        val noSkuRecommendations = SwiggyMcpClient.Recommendations(listOf(noSku))
        val checked = assessSwiggyIntentQuantity(sourceBoundRows[0], noSkuRecommendations)
        assertTrue(swiggyUsableCandidates(checked, noSkuRecommendations).isEmpty())
        assertTrue(resolveSwiggyCartQuantity(checked, noSku) is SwiggyCartQuantityResolution.Held)
        assertNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to noSku), emptySet(), basket))

        val lowFat = "low fat milk"
        val sellerRequirement = requireNotNull(SellerPropertyRequirement.fromSource("milk",
            GroceryIntentReviewV2Quote(lowFat, 0, lowFat.length),
            listOf(GroceryIntentReviewV2Quote("low fat", 0, "low fat".length))))
        val allNull = listOf(null, null)
        assertTrue(sellerPropertyRequestMatches(JSONObject(), allNull, "openai"))
        assertFalse(sellerPropertyRequestMatches(JSONObject().put("sellerAssessmentProvider", "openai")
            .put("sellerProperties", JSONArray().put(JSONObject.NULL).put(JSONObject.NULL)), allNull, "openai"))
        assertFalse(sellerPropertyRequestMatches(JSONObject().put("sellerAssessmentProvider", "openai"), allNull, "openai"))
        val selected = SwiggyMcpClient.RecommendationCandidate("s", "synthetic", skuId = "k")
        fun priced(body: String) = selectedWirePricePresent(JsonParser("""{"candidates":[$body]}""").parseStrict() as JsonValue.Obj, selected)
        val ids = """"spinId":"s","skuId":"k""""
        assertTrue(priced("""{$ids,"price":40}"""))
        assertTrue(runCatching { priced("""{$ids,"price":3,"price":4}""") }.exceptionOrNull() is IllegalArgumentException)
        for (invalid in listOf("""{$ids,"price":0}""", """{$ids,"price":"40"}""",
            """{"spinId":"s","skuId":"other","price":40}""", """{$ids,"price":4},{$ids,"price":4}"""))
            assertFalse(priced(invalid))
        assertFalse(sellerPropertyRequestMatches(JSONObject(), listOf(sellerRequirement, null), "openai"))
        val aligned = JSONObject().put("sellerAssessmentProvider", "openai")
            .put("sellerProperties", JSONArray().put(JSONObject(sellerRequirement.toPayload())).put(JSONObject.NULL))
        assertTrue(sellerPropertyRequestMatches(aligned, listOf(sellerRequirement, null), "openai"))
        assertFalse(sellerPropertyRequestMatches(JSONObject(aligned.toString()).put("sellerAssessmentProvider", "gemini"),
            listOf(sellerRequirement, null), "openai"))
        val wrongOrder = JSONObject().put("sellerAssessmentProvider", "openai")
            .put("sellerProperties", JSONArray().put(JSONObject.NULL).put(JSONObject(sellerRequirement.toPayload())))
        assertFalse(sellerPropertyRequestMatches(wrongOrder, listOf(sellerRequirement, null), "openai"))
    }

    @Test
    fun whiteSugar500RegressionRequiresBoundQualifierAndExactPhysicalTotalOffline() {
        val diagnostic = diagnosticCases.getValue("whiteSugar500")
        val instruction = requireNotNull(diagnostic.instruction)
        val expected = diagnostic.physicalTotalExpectations.single()
        assertEquals("Please get 500 g white sugar.", instruction)
        assertEquals(diagnosticCases.getValue("basic2").physicalTotalExpectations.last(), expected)
        assertTrue(diagnostic.matchingHomeAllowed && diagnostic.expectedRows == 1)
        val source = expected.sourceQuote
        val basket = AuditedIntentBasket(instruction, "synthetic", 1, "synthetic", emptyList())
        val amount = com.example.beta.automation.IntentLocalAmount(source, 0, 3, "500", BigDecimal(500), "g")
        val start = source.indexOf("white")
        val seller = requireNotNull(SellerPropertyRequirement.fromSource("sugar",
            GroceryIntentReviewV2Quote(source, 0, source.length), listOf(GroceryIntentReviewV2Quote("white", start, start + 5))))
        fun check(query: String, requirements: SellerPropertyRequirement? = null, grams: Int = 500,
                  separatePack: Boolean = false, checkedInstruction: String = instruction): Boolean {
            val item = ParsedItem(source, query, Quantity.Weight(grams), strictMatchPhrase = query, requiresIntentQuantityProof = true)
            val audited = AuditedIntentProvenance.create(basket, 0, item, "physical_total", null,
                fixtureSubject(source, "white sugar", amount), amount, amount.takeIf { separatePack },
                emptyList(), requirements, bareHighPieceIdentity = null).project()
            return physicalTotalPreparationCheck(audited, expected, checkedInstruction, 0, 1).passed
        }
        assertTrue(check("white sugar"))
        assertTrue(check("sugar", seller))
        assertFalse(check("sugar"))
        assertFalse(check("brown sugar"))
        assertFalse(check("white sugar", grams = 1000))
        assertFalse(check("white sugar", separatePack = true))
        assertFalse(check("white sugar", checkedInstruction = "Please get 500 g sugar."))
    }

    @Test
    fun sugarEvidence39ReusesTheExistingOfflineOracle() {
        val existing = diagnosticCases.getValue("whiteSugar500")
        val evidence39 = diagnosticCases.getValue("sugarEvidence39")
        assertEquals(existing.instruction, evidence39.instruction)
        assertEquals(existing.expectedRows, evidence39.expectedRows)
        assertEquals(existing.physicalTotalExpectations, evidence39.physicalTotalExpectations)
        assertEquals(existing.matchingHomeAllowed, evidence39.matchingHomeAllowed)
    }

    @Test
    fun physicalPreviewSubscoreIsIndependentAndFailsClosedOnIdentityAndWireCollisions() {
        val instruction = "Please get 500 g white sugar."
        val expected = diagnosticCases.getValue("whiteSugar500").physicalTotalExpectations.single()
        val source = expected.sourceQuote
        val basket = AuditedIntentBasket(instruction, "synthetic", 1, "synthetic", emptyList())
        val amount = com.example.beta.automation.IntentLocalAmount(source, 0, 3, "500", BigDecimal(500), "g")
        val item = ParsedItem(source, "white sugar", Quantity.Weight(500), strictMatchPhrase = "white sugar",
            requiresIntentQuantityProof = true)
        val prepared = AuditedIntentProvenance.create(basket, 0, item, "physical_total", null,
            fixtureSubject(source, "white sugar", amount), amount, null, emptyList(), null, bareHighPieceIdentity = null).project()
        val whiteStart = source.indexOf("white")
        val sellerRequirement = requireNotNull(SellerPropertyRequirement.fromSource("sugar",
            GroceryIntentReviewV2Quote(source, 0, source.length),
            listOf(GroceryIntentReviewV2Quote("white", whiteStart, whiteStart + 5))))
        val preparedWithRequirement = AuditedIntentProvenance.create(basket, 0, item, "physical_total", null,
            fixtureSubject(source, "white sugar", amount), amount, null, emptyList(), sellerRequirement, bareHighPieceIdentity = null).project()

        fun candidate(label: String = "white sugar", packSize: String = "250 g") =
            SwiggyMcpClient.RecommendationCandidate(
                spinId = "spin1", skuId = "sku1", label = label,
                catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "spin1", "sku1",
                    CatalogueQuantityFields(packSize = packSize)),
            )
        fun row(candidate: SwiggyMcpClient.RecommendationCandidate, duplicate: Boolean = false,
                conflictingName: Boolean = false): JsonValue.Obj {
            val evidence = candidate.catalogueQuantity
            val fields = JSONObject().apply {
                evidence?.fields?.variantName?.let { put("variantName", it) }
                evidence?.fields?.variant?.let { put("variant", it) }
                evidence?.fields?.packSize?.let { put("packSize", it) }
                evidence?.fields?.quantityDescription?.let { put("quantityDescription", it) }
                evidence?.fields?.subTitle?.let { put("subTitle", it) }
            }
            val offerObject = JSONObject().put("spinId", candidate.spinId).put("skuId", candidate.skuId)
                .put("label", candidate.label).put("price", 12)
            if (conflictingName) offerObject.put("name", "brown sugar")
            candidate.variant?.let { offerObject.put("variant", it) }
            candidate.subtitle?.let { offerObject.put("subtitle", it) }
            if (evidence != null) offerObject.put("catalogueQuantity", JSONObject()
                .put("version", evidence.version).put("source", evidence.source)
                .put("spinId", evidence.spinId).put("skuId", evidence.skuId).put("fields", fields))
            val offer = offerObject.toString()
            return JsonParser("{\"candidates\":[${offer}${if (duplicate) ",$offer" else ""}]}").parseStrict() as JsonValue.Obj
        }
        fun preview(label: String, units: Int) = SwiggyMcpClient.RequestedItem("spin1", units, label, "sku1")

        val exactCandidate = candidate()
        val exact = physicalPreviewSubscore(prepared, expected, instruction, 0, 1, exactCandidate, row(exactCandidate),
            preview("white sugar", 2), 2, true)
        assertTrue(exact.identity)
        assertTrue(exact.exactPhysicalAmount)
        assertTrue(exact.sellerRequirementSatisfiedOrNotApplicable)
        assertTrue(exact.positiveWirePrice)
        assertTrue(exact.passed)

        val wrongProductCandidate = candidate("brown sugar")
        val wrongProduct = physicalPreviewSubscore(prepared, expected, instruction, 0, 1, wrongProductCandidate, row(wrongProductCandidate),
            preview("brown sugar", 2), 2, true)
        assertFalse(wrongProduct.identity)
        assertFalse(wrongProduct.exactPhysicalAmount)
        assertFalse(wrongProduct.passed)

        val wrongPackCandidate = candidate(packSize = "300 g")
        val wrongPack = physicalPreviewSubscore(prepared, expected, instruction, 0, 1, wrongPackCandidate, row(wrongPackCandidate),
            preview("white sugar", 1), 1, true)
        assertTrue(wrongPack.identity)
        assertTrue(wrongPack.positiveWirePrice)
        assertFalse(wrongPack.exactPhysicalAmount)
        assertFalse(wrongPack.passed)

        val duplicateCandidate = candidate()
        val duplicateWireIdentity = physicalPreviewSubscore(prepared, expected, instruction, 0, 1, duplicateCandidate, row(duplicateCandidate, true),
            preview("white sugar", 2), 2, true)
        assertFalse(duplicateWireIdentity.identity)
        assertFalse(duplicateWireIdentity.exactPhysicalAmount)

        val conflictingNameCandidate = candidate()
        val conflictingTitle = physicalPreviewSubscore(prepared, expected, instruction, 0, 1,
            conflictingNameCandidate, row(conflictingNameCandidate, conflictingName = true),
            preview("white sugar", 2), 2, true)
        assertFalse(conflictingTitle.identity)
        assertFalse(conflictingTitle.exactPhysicalAmount)

        val unreceiptedCandidate = candidate()
        val unreceiptedRequirement = physicalPreviewSubscore(preparedWithRequirement, expected, instruction, 0, 1, unreceiptedCandidate, row(unreceiptedCandidate),
            preview("white sugar", 2), 2, false)
        assertFalse(unreceiptedRequirement.sellerRequirementSatisfiedOrNotApplicable)
        assertFalse(unreceiptedRequirement.passed)
        val counts = physicalPreviewSubscoreCounts(listOf(exact, wrongProduct, wrongPack, duplicateWireIdentity,
            conflictingTitle, unreceiptedRequirement))
        assertEquals(6, counts.getInt("rowCount"))
        assertEquals(1, counts.getInt("subscorePassedCount"))
        assertEquals(5, counts.getInt("positiveWirePriceCount"))
        // No item labels or catalogue text are emitted by the aggregate.
        assertFalse(counts.toString().contains("white sugar"))
    }

    @Test
    fun productionRecommendationBatchWireMapsAuditedPhysicalTotalOffline() = assertProductionWireMapsAuditedPhysicalTotal()

    private fun assertProductionWireMapsAuditedPhysicalTotal() {
        val instruction = "Please get 1 kg basmati rice."
        val source = "1 kg basmati rice"
        val basket = AuditedIntentBasket(instruction, "synthetic", 1, "synthetic", emptyList())
        val atom = com.example.beta.automation.IntentLocalAmount(source, 0, 1, "1", BigDecimal.ONE, "kg")
        val parsed = ParsedItem(source, "basmati rice", Quantity.Weight(1000),
            strictMatchPhrase = "basmati rice", requiresIntentQuantityProof = true)
        val item = AuditedIntentProvenance.create(basket, 0, parsed, "physical_total", null,
            fixtureSubject(source, "basmati rice", atom), atom, null, emptyList(), null, bareHighPieceIdentity = null).project()
        val query = swiggyRecommendationQuery(item)
        val wire = SwiggyMcpClient.recommendationBatchWire(
            addressId = "synthetic-address",
            queries = listOf(query),
            strictMatchPhrases = listOf(item.strictMatchPhrase),
            ingredientProofs = listOf(item.ingredientProvenance),
            sourceItems = listOf(item),
        )
        val totals = JSONObject(wire.body).getJSONArray("auditedPhysicalTotals")
        assertEquals(1, totals.length())
        assertEquals(1000, totals.getJSONObject(0).getInt("amount"))
        assertEquals("g", totals.getJSONObject(0).getString("unit"))
    }

    @Test
    fun basicHinglish2HasFixedDisjointPhysicalSourcesOffline() {
        val diagnostic = diagnosticCases.getValue("basicHinglish2")
        val instruction = requireNotNull(diagnostic.instruction)
        val expected = diagnostic.physicalTotalExpectations
        assertEquals("Bhai, 500 g black tea aur 2 kg chana dal chahiye.", instruction)
        assertEquals(2, diagnostic.expectedRows)
        assertTrue(diagnostic.matchingHomeAllowed)
        assertEquals(listOf("black tea", "chana dal"), expected.map { it.identity })
        assertEquals(listOf("tea", "dal"), expected.map { it.noun })
        assertEquals(listOf("black", "chana"), expected.map { it.qualification })
        assertEquals(listOf(Quantity.Weight(500), Quantity.Weight(2000)), expected.map { it.total })
        val spans = expected.map { item ->
            val start = instruction.indexOf(item.sourceQuote)
            assertTrue(start >= 0)
            assertEquals(start, instruction.lastIndexOf(item.sourceQuote))
            start until start + item.sourceQuote.length
        }
        assertTrue(spans[0].last < spans[1].first || spans[1].last < spans[0].first)
    }

    @Test
    fun interpretedProbeTargetMappingKeepsLegacyAndNarrowlyScopesSourceQaV44() {
        fun target(
            url: String,
            caseId: String = "basicHinglish2",
            preview: Boolean = true,
            checkout: Boolean = false,
            interpreted: Boolean = true,
            publicOpenAi: Boolean = false,
        ) = interpretedProbeTarget(url, caseId, preview, checkout, interpreted, publicOpenAi)

        assertEquals("2a2ced89004c174ee99a765a7205c1dbc45444e50a2890ba8a8ab7c3c3466cd0",
            MessageDigest.getInstance("SHA-256").digest(checkNotNull(diagnosticCases.getValue(PANTRY_FOUR).instruction)
                .toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) })
        assertEquals("nov11-ordinary-first-matching-home-$PANTRY_FOUR",
            requireNotNull(target(UNITS_QA_V46_BASE, PANTRY_FOUR)).marker(PANTRY_FOUR, true))
        listOf(LEGACY_PROBE_BASE, SOURCE_QA_V44_BASE, SHELF_QA_V45_BASE).forEach { assertNull(target(it, PANTRY_FOUR)) }
        assertNull(target(UNITS_QA_V46_BASE, PANTRY_FOUR, preview = false))
        assertNull(target(UNITS_QA_V46_BASE, PANTRY_FOUR, checkout = true))
        assertNull(target(UNITS_QA_V46_BASE, PANTRY_FOUR, interpreted = false))
        assertNull(target(UNITS_QA_V46_BASE, PANTRY_FOUR, publicOpenAi = true))
        val legacy = requireNotNull(target(LEGACY_PROBE_BASE, preview = false, interpreted = false, publicOpenAi = true))
        assertEquals(LEGACY_PROBE_MODEL, legacy.model)
        assertEquals(LEGACY_PROBE_PROMPT, legacy.promptVersion)
        assertEquals("nov07-interpreted-v14-basicHinglish2", legacy.marker("basicHinglish2", false))
        assertEquals("nov07-interpreted-v14-matching-home-basicHinglish2",
            legacy.marker("basicHinglish2", true))

        val sourceQa = requireNotNull(target(SOURCE_QA_V44_BASE))
        assertEquals(SOURCE_QA_V44_MODEL, sourceQa.model)
        assertEquals(SOURCE_QA_V44_PROMPT, sourceQa.promptVersion)
        assertEquals("nov09-source-qa-v44-matching-home-basicHinglish2",
            sourceQa.marker("basicHinglish2", true))
        val plainId = "plainTeaDalNov10"
        val plain = diagnosticCases.getValue(plainId)
        assertEquals("500 g black tea aur 2 kg chana dal", plain.instruction)
        assertTrue(plain.requiresAuditedPhysicalTotals && plain.matchingHomeAllowed && plain.expectedRows == 2)
        assertEquals(listOf(Quantity.Weight(500), Quantity.Weight(2000)), plain.physicalTotalExpectations.map { it.total })
        assertEquals(listOf("500 g black tea", "2 kg chana dal"), plain.physicalTotalExpectations.map { it.sourceQuote })
        assertTrue(plain.physicalTotalExpectations.all { it.terminalRequestFrame == null && it.ownsPrimary(plain.instruction!!, it.sourceQuote) })
        assertEquals("nov09-source-qa-v44-matching-home-plainTeaDalNov10", requireNotNull(target(SOURCE_QA_V44_BASE, caseId = plainId)).marker(plainId, true))
        assertNull(target(SOURCE_QA_V44_BASE, caseId = plainId, preview = false))
        assertNull(target(SOURCE_QA_V44_BASE, caseId = plainId, checkout = true))
        assertEquals("nov10-shelf-qa-v45-matching-home-plainTeaDalNov10", requireNotNull(target(SHELF_QA_V45_BASE, caseId = plainId)).marker(plainId, true))
        assertNull(target(SHELF_QA_V45_BASE, caseId = "basicHinglish2"))
        assertNull(target(SHELF_QA_V45_BASE, caseId = plainId, preview = false))
        assertNull(target(SHELF_QA_V45_BASE, caseId = plainId, checkout = true))
        assertNull(target(SHELF_QA_V45_BASE, caseId = plainId, publicOpenAi = true))
        assertEquals("nov10-shelf-qa-v45-matching-home-basic2", requireNotNull(target(SHELF_QA_V45_BASE, caseId = "basic2")).marker("basic2", true))
        assertNull(target(SHELF_QA_V45_BASE, caseId = "arbitrary"))
        assertNull(target("https://source-qaX---beta-backend-staging-kvuem5t7mq-el.a.run.app"))
        assertNull(target("HTTPS://SOURCE-QA---BETA-BACKEND-STAGING-KVUEM5T7MQ-EL.A.RUN.APP"))
        assertNull(target(SOURCE_QA_V44_BASE, preview = false))
        assertNull(target(SOURCE_QA_V44_BASE, caseId = "BasicHinglish2"))
        assertNull(target(SOURCE_QA_V44_BASE, caseId = "basic2"))
        assertNull(target(SOURCE_QA_V44_BASE, checkout = true))
        assertNull(target(SOURCE_QA_V44_BASE, interpreted = false))
        assertNull(target(SOURCE_QA_V44_BASE, publicOpenAi = true))

        val unitsId = "plainDahiGudUnitsNov10"
        val staples = requireNotNull(target(UNITS_QA_V46_BASE, caseId = "basic2"))
        assertEquals("nov10-units-qa-v47-matching-home-basic2", staples.marker("basic2", true))
        assertNull(target(UNITS_QA_V46_BASE, caseId = "basic2", checkout = true))
        assertNull(target(UNITS_QA_V46_BASE, caseId = "basic2", preview = false))
        assertNull(target(LEGACY_PROBE_BASE, caseId = unitsId))
        val units = requireNotNull(target(UNITS_QA_V46_BASE, caseId = unitsId))
        assertEquals("nov10-units-qa-v46-matching-home-$unitsId", units.marker(unitsId, true))
        assertEquals("two packs of plain dahi 250 g each and three packs of gud 100 g each",
            diagnosticCases.getValue(unitsId).instruction)
        assertEquals(listOf("plain dahi" to "plain curd", "gud" to "jaggery"),
            unitsExpectations.map { it.sourceName to it.interpretedName })
        assertEquals(listOf(2, 3), unitsExpectations.map { it.count })
        assertEquals(listOf(250, 100), unitsExpectations.map { it.packGrams })
        assertNull(target(UNITS_QA_V46_BASE, caseId = "plainTeaDalNov10"))
        assertNull(target(UNITS_QA_V46_BASE, caseId = "basicHinglish2"))
        assertNull(target(UNITS_QA_V46_BASE, caseId = "arbitrary"))
        assertNull(target(UNITS_QA_V46_BASE, caseId = unitsId, preview = false))
        assertNull(target(UNITS_QA_V46_BASE, caseId = unitsId, checkout = true))
        assertNull(target(UNITS_QA_V46_BASE, caseId = unitsId, interpreted = false))
        assertNull(target(UNITS_QA_V46_BASE, caseId = unitsId, publicOpenAi = true))
        assertNull(target(UNITS_QA_V46_BASE.replace("units-qa", "units-qaX"), caseId = unitsId))
    }

    @Test fun diagnosticFailureBucketsDoNotExposeExceptionText() {
        assertEquals("transport_io", diagnosticFailureBucket(java.io.IOException("private text")))
        assertEquals("transport_timeout_or_interrupt", diagnosticFailureBucket(java.net.SocketTimeoutException("private text")))
        assertEquals("json_shape", diagnosticFailureBucket(org.json.JSONException("private text")))
        assertEquals("other", diagnosticFailureBucket(Exception("private text")))
    }

    @Test
    fun capTeaRegression40ReusesBasicHinglish2OracleOffline() {
        val prior = diagnosticCases.getValue("basicHinglish2")
        val regression = diagnosticCases.getValue("capTeaRegression40")
        assertEquals(prior.copy(requiresAuditedPhysicalTotals = true), regression)
        assertEquals(setOf("capTeaRegression40"), diagnosticCases.filterValues { it.requiresAuditedPhysicalTotals }.keys)
    }

    @Test
    fun fixedDiagnosticRegistryKeepsAddressAndIntentOutOfMatchingHomePreview() {
        val pantry = diagnosticCases.getValue("smallPantryPacks2")
        assertTrue(pantry.matchingHomeAllowed)
        assertEquals(2, pantry.expectedRows)
        assertEquals(listOf("chana dal", "wheat flour"), pantry.rolePackExpectations.map { it.identity })
        assertEquals(listOf(Quantity.Weight(500), Quantity.Weight(1000)), pantry.rolePackExpectations.map { it.quantity })
        assertEquals(listOf(250 to "g", 500 to "g"), pantry.rolePackExpectations.map { it.packAmount to it.packUnit })
        val hinglish = diagnosticCases.getValue("retailHinglish2")
        assertTrue(hinglish.matchingHomeAllowed)
        assertEquals(2, hinglish.expectedRows)
        assertEquals(listOf("masoor dal", "sunflower oil"), hinglish.rolePackExpectations.map { it.identity })
        assertEquals(listOf(Quantity.Weight(2000), Quantity.Volume(2000)), hinglish.rolePackExpectations.map { it.quantity })
        assertEquals(listOf(1 to "kg", 1 to "l"), hinglish.rolePackExpectations.map { it.packAmount to it.packUnit })
        assertEquals("Please get 500 g of rolled oats, 200 g of unsalted peanuts, and tea (ready to drink, no added sugar).",
            diagnosticCases.getValue("forms3").instruction)
        assertEquals(3, diagnosticCases.getValue("forms3").expectedRows)
        assertTrue(diagnosticCases.getValue("forms3").matchingHomeAllowed)
        for (id in listOf("address", "address_detail", "address_roles", "intent")) {
            assertFalse(diagnosticCases.getValue(id).matchingHomeAllowed)
        }
        assertEquals(0, diagnosticCases.getValue("address_detail").expectedRows)
        assertEquals(3, diagnosticCases.getValue("intent").expectedRows)
    }

    @Test
    fun diagnosticAggregatesUseOnlyFixedHoldCodesAndBoundQuantityCounts() {
        val holdCounts = intentHoldCounts(setOf(
            GroceryIntentInterpretedHoldReason(GroceryIntentInterpretedHoldCode.BLOCKED_ROW, 0),
            GroceryIntentInterpretedHoldReason(GroceryIntentInterpretedHoldCode.AUDIT_ISSUE, 0),
        ))
        assertEquals(GroceryIntentInterpretedHoldCode.entries.map { it.wireValue }.toSet(),
            holdCounts.keys().asSequence().toSet())
        assertEquals(1, holdCounts.getInt(GroceryIntentInterpretedHoldCode.BLOCKED_ROW.wireValue))
        assertEquals(1, holdCounts.getInt(GroceryIntentInterpretedHoldCode.AUDIT_ISSUE.wireValue))
        assertTrue(GroceryIntentInterpretedHoldCode.entries.filterNot {
            it in setOf(GroceryIntentInterpretedHoldCode.BLOCKED_ROW, GroceryIntentInterpretedHoldCode.AUDIT_ISSUE)
        }.all { holdCounts.getInt(it.wireValue) == 0 })

        val quantityCandidate = SwiggyMcpClient.RecommendationCandidate(
            "synthetic-spin", "Milk 500 ml", skuId = "synthetic-sku",
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "synthetic-spin", "synthetic-sku",
                CatalogueQuantityFields(packSize = "500 ml")),
        )
        val unboundCandidate = quantityCandidate.copy(
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "other-spin", "other-sku",
                CatalogueQuantityFields(packSize = "500 ml")),
        )
        val quantityCounts = catalogueQuantityEvidenceCounts(listOf(quantityCandidate, unboundCandidate,
            quantityCandidate.copy(catalogueQuantity = null),
            quantityCandidate.copy(catalogueQuantity = null, catalogueQuantityInvalid = true)))
        assertEquals(4, quantityCounts.getInt("candidateCount"))
        assertEquals(1, quantityCounts.getInt("boundCatalogueQuantityCount"))
        assertEquals(1, quantityCounts.getInt("missingCatalogueQuantityCount"))
        assertEquals(2, quantityCounts.getInt("invalidCatalogueQuantityCount"))
    }

    @Test
    fun rowDiagnosticsRetainOnlyFixedFlagsAndQuantityCountsOffline() {
        val secret = "PRIVATE_SENTINEL_NEVER_RECORD"
        val first = JSONObject().put("query", "synthetic one").put("candidates", JSONArray())
            .put("sellerProperties", JSONObject.NULL)
            .put("warnings", JSONArray(listOf("seller_property_unverified", "seller_property_unverified",
                "catalogue_match_unverified", secret)))
        val second = JSONObject().put("query", "synthetic two").put("candidates", JSONArray())
            .put("sellerProperties", JSONObject.NULL)
            .put("warnings", JSONArray().put("seller_property_assessment_limited").put(JSONObject().put("raw", secret)))
        val wire = JSONObject().put("sellerPropertyVersion", 2)
            .put("sellerAssessmentPolicy", SwiggySellerAssessment.POLICY)
            .put("results", JSONArray().put(first).put(second)).toString()
        val parsed = SwiggyMcpClient.parseRecommendationBatch(wire, expectedSellerProperties = listOf(null, null))
        val counts = warningCountsByRow(wire, parsed, listOf("synthetic one", "synthetic two"))
        assertEquals(setOf("seller_property_unverified", "catalogue_match_unverified", "other_warning_present"),
            counts[0].keys().asSequence().toSet())
        assertEquals(1, counts[0].getInt("seller_property_unverified"))
        assertEquals(setOf("warning_data_unavailable"), counts[1].keys().asSequence().toSet())
        val holds = quantityHoldCounts(listOf("interpreted_retail_contents_missing", secret,
            "interpreted_retail_contents_missing", "seller_limit_exceeded"))
        assertEquals(2, holds.getInt("interpreted_retail_contents_missing"))
        assertEquals(1, holds.getInt("other_quantity_hold"))
        assertEquals(1, holds.getInt("seller_limit_exceeded"))
        assertFalse((counts.toString() + holds.toString()).contains(secret))
    }

    @Test
    fun malformedOrMisalignedDiagnosticRowsFailWithoutEchoingPayloadOffline() {
        val secret = "PRIVATE_SENTINEL_NEVER_RECORD"
        val row = JSONObject().put("query", secret).put("candidates", JSONArray())
            .put("warnings", JSONArray().put("search_products_unavailable"))
        val other = JSONObject().put("query", "synthetic second").put("candidates", JSONArray())
        fun body(vararg rows: JSONObject) = JSONObject().put("results", JSONArray(rows.toList())).toString()
        val valid = body(row, other)
        val parsed = SwiggyMcpClient.parseRecommendationBatch(valid)
        val queries = listOf(secret, "synthetic second")
        assertEquals(1, warningCountsByRow(valid, parsed, queries)[1].getInt("warning_data_unavailable"))
        for (invalid in listOf(body(other, row), body(row), "$secret{",
            valid.replace("\"warnings\":", "\"warnings\":[],\"warnings\":"))) {
            val failure = runCatching { warningCountsByRow(invalid, parsed, queries) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals("Catalogue diagnostic rows could not be aligned", failure?.message)
        }
        assertTrue(runCatching { warningCountsByRow(valid, parsed, queries.reversed()) }.isFailure)
    }

    @Test
    fun androidDecimalArithmeticAndIdentityUseOriginalUtf16Spans() {
        for (number in listOf("२००", "২০০", "٢٠٠", "２００")) {
            assertEquals(0, requireNotNull(parseIntentCorrectionAmount(number)).compareTo(BigDecimal(200)))
            val source = "$number g rice"
            val amount = requireNotNull(sourceQuotedLocalAmount(source, number, "g"))
            assertEquals(number, amount.atom)
            assertEquals(number.length, amount.endUtf16)
        }
        val source = "🙂 𝟝 Star chocolate"
        val identity = ProductLexicon.numericProductIdentities(source).single()
        assertEquals("𝟝", source.substring(identity.amountRange))
        assertEquals("5 star", identity.key)
        assertNull(sourceQuotedLocalAmount(source, "𝟝", "count"))
        assertNull(parseIntentCorrectionAmount("²"))
        assertNull(parseIntentCorrectionAmount("①"))
    }

    @Test
    fun emitsExactInterpretedContractWithoutLegacyProfileOrCapabilities() {
        val wire = SwiggyMcpClient.intentPreparationWire(
            "two milk", GroceryIntentProvider.AUTO, GroceryIntentContract.INTERPRETED,
        )
        assertEquals("/swiggy/intent", wire.path)
        val body = JSONObject(wire.body)
        assertEquals(setOf("instruction", "provider", "contract_version"), body.keys().asSequence().toSet())
        assertEquals("two milk", body.getString("instruction"))
        assertEquals("auto", body.getString("provider"))
        assertEquals("grocery-intent-interpreted-v2", body.getString("contract_version"))
        assertFalse(SwiggyMcpClient.intentPreparationCapabilities(GroceryIntentContract.INTERPRETED).isNotEmpty())
        val request = wire.applyTo(Request.Builder().url("https://example.invalid/swiggy/intent")).build()
        assertNull(request.header("X-Beta-Intent-Profile"))
    }
}
