package com.example.beta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.math.BigDecimal
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity

/** V1 saved-envelope replay through Android parsing and coordinator route preparation; not physical UI evidence. */
class GroceryIntentSavedReplayTest {
    /** Offline source-receipt coverage for exposed packaged-product gold rows; no catalogue claim. */
    @Test fun packagedSourceReceiptCoverageOnExposedSavedV1() {
        val paths = System.getenv("BETA_NATIVE_COUNTERFACTUAL_FILES")?.split(';')?.filter(String::isNotBlank).orEmpty()
        assumeTrue("Needs exposed completed V1 replay captures", paths.isNotEmpty())
        val goldPath = System.getenv("BETA_NATIVE_COUNTERFACTUAL_GOLD")?.takeIf(String::isNotBlank)
        assumeTrue("Needs independent synthetic source gold", goldPath != null)
        require(paths.size == 3)
        val goldRows = arrayAt(objectAt(JsonParser(File(requireNotNull(goldPath)).readText(Charsets.UTF_8)).parseStrict())["cases"])
            .map(::objectAt).associateBy { stringAt(it["id"]) }
        require(goldRows.size == 100)
        fun dec(value: JsonValue?): BigDecimal? = (value as? JsonValue.Num)?.raw?.let(::BigDecimal)
        fun measure(value: JsonValue?, unit: JsonValue?): Pair<Int, String>? {
            val amount = dec(value) ?: return null
            val unitName = (unit as? JsonValue.Str)?.value ?: return null
            return runCatching { normalizePack(amount, unitName) }.getOrNull()
        }
        fun receiptMatchesGold(receipt: SourceRetailCountReceipt, target: Map<String, JsonValue>, form: String): Boolean {
            if (receipt.packaging != form || dec(target["quantity"])?.compareTo(receipt.count.value) != 0) return false
            val expectedValue = target["pack_value"]
            val expectedSize = if (expectedValue == null || expectedValue == JsonValue.Null) null
                else measure(expectedValue, target["pack_unit"]) ?: return false
            val actualSize = receipt.size?.let { measure(JsonValue.Num(it.value.toPlainString()), JsonValue.Str(it.unit)) }
            return if (expectedValue == null || expectedValue == JsonValue.Null) receipt.size == null
            else expectedSize != null && expectedSize == actualSize
        }
        paths.forEach { path ->
            val provider = when {
                "deepseek" in path.lowercase() -> "deepseek"
                "gemini" in path.lowercase() -> "gemini"
                "openai" in path.lowercase() -> "openai"
                else -> error("Capture filename must identify one exposed provider")
            }
            val root = objectAt(JsonParser(File(path).readText(Charsets.UTF_8)).parseStrict())
            require(stringAt(root["schema"]) == EXPECTED_SCHEMA && numberAt(root["expected_rows"]) == 100)
            val cases = arrayAt(root["cases"]).map(::objectAt)
            val routes = arrayAt(objectAt(root["android_coordinator_replay_report"])["coordinator_routes"]).map(::objectAt)
            require(cases.size == 100 && routes.size == 100 && cases.map { stringAt(it["case_id"]) }.toSet() == goldRows.keys &&
                cases.map { stringAt(it["case_id"]) }.distinct().size == cases.size)
            val counts = sortedMapOf<String, Int>()
            val unprovedExamples = sortedMapOf<String, MutableSet<String>>()
            fun add(key: String, amount: Int = 1) { counts[key] = (counts[key] ?: 0) + amount }
            cases.forEachIndexed { index, row ->
                val id = stringAt(row["case_id"]); val prior = routes[index]
                require(stringAt(prior["case_id"]) == id && id in goldRows)
                val goldCase = goldRows.getValue(id)
                require(stringAt(goldCase["instruction"]) == stringAt(row["instruction"]))
                val expectedRows = arrayAt(goldCase["expected"]).map(::objectAt)
                val targets = expectedRows.filter { (it["packaging"] != null && it["packaging"] != JsonValue.Null) ||
                    (it["pack_value"] != null && it["pack_value"] != JsonValue.Null) }
                if (targets.isEmpty()) return@forEachIndexed
                add("target_cases"); add("target_rows", targets.size)
                val status = stringAt(row["preparation_status"])
                if (status != "ready") {
                    require(stringAt(prior["route"]) == "upstream-unavailable")
                    add("stage/upstream_unavailable")
                    targets.forEach { add("row/${(it["packaging"] as? JsonValue.Str)?.value ?: "untyped"}/no_response") }
                    return@forEachIndexed
                }
                val instruction = stringAt(row["instruction"])
                val draft = runCatching { GroceryIntentResponse.parse(stringAt(row["response_json"]), instruction).draft }.getOrNull()
                if (draft == null) {
                    add("stage/input_parse_failure")
                    targets.forEach { add("row/${(it["packaging"] as? JsonValue.Str)?.value ?: "untyped"}/unsupported") }
                    return@forEachIndexed
                }
                val prepared = runCatching { draft.prepareForReview() }.getOrNull()
                add("stage/" + if (prepared == null) "review_rejected" else {
                    val p = prepared
                    val route = groceryIntentPreparationRoute(p.inputRepair != null, true, p.recoverySnapshot != null,
                        p.unresolvedText.isNotEmpty(), p.inputRepair == null && swiggyMcpItemValidationMessage("", p.items) != null,
                        p.items.isEmpty())
                    if (route == GroceryIntentPreparationRoute.DISCOVERY) "discovery" else "editor_review"
                })
                val sameCount = draft.items.size == expectedRows.size
                val claimed = mutableSetOf<Int>()
                targets.forEach { target ->
                    val expectedForm = (target["packaging"] as? JsonValue.Str)?.value
                    val form = expectedForm ?: "untyped"
                    val evidence = arrayAt(target["evidence"]).mapNotNull { (it as? JsonValue.Str)?.value }
                    val itemIndex = if (sameCount) evidence.singleOrNull()?.takeIf {
                        it.isNotBlank() && instruction.indexOf(it) >= 0 && instruction.indexOf(it) == instruction.lastIndexOf(it)
                    }?.let { source ->
                        draft.items.indices.filter { draft.items[it].sourceText == source }.singleOrNull()
                    } else null
                    val item = itemIndex?.takeIf(claimed::add)?.let(draft.items::get)
                    val retail = item?.legacySourceRetailCountReceipt()
                    val generic = item?.legacyGenericContainerReceipt()
                    val sourceRetail = item?.let { sourceRetailCountReceipt(it.sourceText) }
                    val match = when {
                        item == null -> "not_uniquely_aligned"
                        expectedForm == null -> "size_without_named_form"
                        retail != null -> if (receiptMatchesGold(retail, target, form)) "proved" else "contradictory"
                        sourceRetail != null -> if (receiptMatchesGold(sourceRetail, target, form))
                            "source_only_not_accepted" else "contradictory"
                        generic != null -> "generic_wrapper_only" // not a named form
                        else -> "no_named_receipt"
                    }
                    add("row/$form/$match")
                    if (match == "no_named_receipt" && form in setOf("bottle", "packet") &&
                        id.matches(Regex("nov04_basic_[0-9]{3}"))) {
                        unprovedExamples.getOrPut(form) { linkedSetOf() }.takeIf { it.size < 4 }?.add(id)
                    }
                }
            }
            println("PACKAGED_SOURCE_RECEIPTS provider=$provider denominator=${cases.size} counts=$counts unprovedExamples=$unprovedExamples")
        }
    }

    /** Opt-in saved-response counterfactual for the narrow native measured-list envelope.
     * Inputs remain unchanged; counts and synthetic case IDs only are emitted. */
    @Test fun nativeMeasuredCoverageDeltaOnExposedSavedV1() {
        val paths = System.getenv("BETA_NATIVE_COUNTERFACTUAL_FILES")?.split(';')?.filter(String::isNotBlank).orEmpty()
        assumeTrue("Needs exposed completed V1 replay captures", paths.isNotEmpty())
        val goldPath = System.getenv("BETA_NATIVE_COUNTERFACTUAL_GOLD")?.takeIf(String::isNotBlank)
        assumeTrue("Needs independent synthetic source gold", goldPath != null)
        require(paths.size == 3) { "Expected the three exposed 100-case captures" }
        val goldRows = arrayAt(objectAt(JsonParser(File(requireNotNull(goldPath)).readText(Charsets.UTF_8)).parseStrict())["cases"])
            .map(::objectAt)
        val gold = goldRows.associateBy { stringAt(it["id"]) }
        require(goldRows.size == 100 && gold.size == goldRows.size) { "Expected 100 unique independent-gold cases" }
        require(paths.distinct().size == paths.size) { "Replay capture paths must be unique" }
        val nativeCategory = mapOf(
            "आलू" to "potato", "टमाटर" to "tomato", "हरी मिर्च" to "green chilli",
            "प्याज" to "onion", "लहसुन" to "garlic", "फूलगोभी" to "cauliflower",
            "पत्तागोभी" to "cabbage", "बैंगन" to "brinjal", "खीरा" to "cucumber",
        )
        fun normalized(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC)
            .trim().replace(Regex("\\s+"), " ").lowercase(java.util.Locale.ROOT)
        fun decimal(value: JsonValue?): BigDecimal = BigDecimal(
            (value as? JsonValue.Num)?.raw ?: error("Expected numeric gold quantity"),
        )
        fun grams(value: BigDecimal, unit: String): BigDecimal = when (unit) {
            "g" -> value
            "kg" -> value.multiply(BigDecimal("1000"))
            else -> error("Native measured counterfactual only supports mass")
        }
        fun verifyNewCase(
            instruction: String,
            draft: GroceryIntentDraft,
            prepared: List<ParsedItem>,
            expected: List<JsonValue>,
            categories: List<String>,
        ) {
            require(draft.items.size == expected.size && categories.size == expected.size && prepared.size == expected.size) {
                "Counterfactual row count mismatch"
            }
            var previousEnd = -1
            draft.items.indices.forEach { index ->
                val item = draft.items[index]
                val parsed = prepared[index]
                val target = objectAt(expected[index])
                val source = item.sourceText
                val targetName = stringAt(target["name"])
                val category = nativeCategory[normalized(targetName)]
                    ?: error("Unknown gold noun must remain unresolved")
                val evidence = arrayAt(target["evidence"]).map(::stringAt)
                require(evidence == listOf(source)) { "Gold primary evidence must exactly equal the original row source" }
                val start = instruction.indexOf(source)
                require(source.isNotBlank() && start >= 0 && instruction.lastIndexOf(source) == start && start > previousEnd) {
                    "Counterfactual source span must be unique, ordered, and non-overlapping"
                }
                previousEnd = start + source.length - 1

                require(item.name in setOf(targetName, category) && categories[index] == category) {
                    "Model identity or production category differs from independent source-name gold"
                }
                val quantity = item.quantity ?: error("Counterfactual quantity is missing")
                val unit = item.quantityUnit
                val expectedQuantity = decimal(target["quantity"])
                val expectedUnit = stringAt(target["quantity_unit"])
                require(unit in setOf("g", "kg") && expectedUnit in setOf("g", "kg") &&
                    grams(quantity, unit).compareTo(grams(expectedQuantity, expectedUnit)) == 0) {
                    "Counterfactual quantity differs from independent gold"
                }
                require(item.packValue == null && item.packUnit == "unspecified" &&
                    item.required.isEmpty() && item.excluded.isEmpty() && !item.needsClarification) {
                    "Counterfactual row has extra package/dietary/constraint state"
                }

                val goldRequired = arrayAt(target["required"]).map(::stringAt)
                val goldExcluded = arrayAt(target["excluded"]).map(::stringAt)
                require(
                    target.keys.containsAll(setOf("evidence", "required", "excluded", "pack_value", "pack_unit", "packaging")) &&
                        goldRequired.isEmpty() && goldExcluded.isEmpty() && target["pack_value"] == JsonValue.Null &&
                        stringAt(target["pack_unit"]) == "unspecified" && target["packaging"] == JsonValue.Null,
                ) { "Independent gold has missing or non-empty package/dietary constraints" }
                val expectedGrams = grams(expectedQuantity, expectedUnit).intValueExact()
                require(parsed.rawText == source && parsed.query == category &&
                    parsed.strictMatchPhrase == category && parsed.measuredProduceSubject == category &&
                    parsed.quantity == Quantity.Weight(expectedGrams) && parsed.avoidPhrases.isEmpty() &&
                    !parsed.retailPackCount && !parsed.logicalPieceCount && !parsed.requiresIntentQuantityProof &&
                    parsed.intentQuantityProvenance == null && parsed.ingredientProvenance == null &&
                    parsed.containerContentsProof == null && !parsed.unprovenIdentityScope) {
                    "Prepared query/strict quantity/order or safety fields differ from independent gold"
                }
            }
        }

        paths.forEachIndexed { fileIndex, path ->
            val root = objectAt(JsonParser(File(path).readText(Charsets.UTF_8)).parseStrict())
            require(stringAt(root["schema"]) == EXPECTED_SCHEMA)
            require(numberAt(root["expected_rows"]) == 100)
            val cases = arrayAt(root["cases"])
            val captured = arrayAt(objectAt(root["android_coordinator_replay_report"])["coordinator_routes"])
            require(cases.size == 100 && captured.size == cases.size)
            val ids = cases.map { stringAt(objectAt(it)["case_id"]) }
            require(ids.toSet().size == cases.size && ids.toSet() == gold.keys) {
                "Replay must contain exactly the independently exposed synthetic case IDs"
            }
            val counts = sortedMapOf<String, Int>()
            fun count(key: String) { counts[key] = (counts[key] ?: 0) + 1 }
            val changes = mutableListOf<String>()
            cases.forEachIndexed { index, value ->
                val row = objectAt(value)
                val caseId = stringAt(row["case_id"])
                val prior = objectAt(captured[index])
                require(stringAt(prior["case_id"]) == caseId)
                val beforeRoute = stringAt(prior["route"])
                val before = beforeRoute == "discovery"
                val instruction = stringAt(row["instruction"])
                require(stringAt(requireNotNull(gold[caseId])["instruction"]) == instruction) {
                    "Replay instruction differs from independent exposed synthetic gold"
                }
                if (stringAt(row["preparation_status"]) != "ready") {
                    require(beforeRoute == "upstream-unavailable")
                    count("upstream_unavailable")
                    count("route_unchanged")
                    return@forEachIndexed
                }
                val response = runCatching {
                    GroceryIntentResponse.parse(stringAt(row["response_json"]), instruction)
                }.getOrNull()
                val draft = response?.draft
                val prepared = draft?.let { runCatching { it.prepareForReview() }.getOrNull() }
                if (draft == null) count("replay_parse_unavailable")
                else if (prepared == null) count("patched_prepare_rejected")
                val afterRoute = prepared?.let { current ->
                    groceryIntentPreparationRoute(
                        inputRepairPresent = current.inputRepair != null, allowQuickRepair = true,
                        recoverySnapshotPresent = current.recoverySnapshot != null,
                        unresolvedTextPresent = current.unresolvedText.isNotEmpty(),
                        validationMessagePresent = current.inputRepair == null && swiggyMcpItemValidationMessage("", current.items) != null,
                        itemsEmpty = current.items.isEmpty(),
                    ).name.lowercase().replace('_', '-')
                } ?: "editor"
                val after = afterRoute == "discovery"
                if (before) count("before_discovery") else count("before_not_discovery")
                if (after) count("after_discovery") else count("after_not_discovery")
                require(!before || after) { "Captured discovery route was lost" }
                if (beforeRoute == afterRoute) count("route_unchanged") else {
                    count("route_changed")
                    changes += caseId
                    if (!before && after) {
                        val currentDraft = draft ?: error("New discovery has no parsed saved response")
                        val currentPreparation = prepared ?: error("New discovery has no successful preparation")
                        val categories = nativeMeasuredListEnvelope(instruction, currentDraft.items)
                            ?: error("New discovery is outside the native measured-list envelope")
                        val answer = requireNotNull(gold[caseId])
                        require(stringAt(answer["instruction"]) == instruction)
                        verifyNewCase(instruction, currentDraft, currentPreparation.items,
                            arrayAt(answer["expected"]), categories)
                        count("envelope_gold_verified")
                        count("new_native_discovery")
                    }
                }
            }
            require((counts["before_discovery"] ?: 0) <= (counts["after_discovery"] ?: 0))
            require((counts["route_unchanged"] ?: 0) + (counts["route_changed"] ?: 0) == cases.size)
            require((counts["before_discovery"] ?: 0) + (counts["before_not_discovery"] ?: 0) +
                (counts["upstream_unavailable"] ?: 0) == cases.size)
            require((counts["after_discovery"] ?: 0) + (counts["after_not_discovery"] ?: 0) +
                (counts["upstream_unavailable"] ?: 0) == cases.size)
            println("NATIVE_MEASURED_COVERAGE file=$fileIndex denominator=${cases.size} counts=$counts changedSyntheticCaseIds=${changes.joinToString(",")}")
        }
    }

    /** Counterfactual diagnostic ONLY: dropping unquoted wording can remove a product,
     * dietary condition or timing. Never send these rewrites to discovery or count them as wins. */
    @Test fun compareSourceOnlyHindiCounterfactualWithOriginalRoutesWithoutNetwork() {
        val paths = System.getenv("BETA_NATIVE_COUNTERFACTUAL_FILES")?.split(';')?.filter(String::isNotBlank).orEmpty()
        assumeTrue("Needs completed V1 replay artifacts", paths.isNotEmpty())
        val gold = System.getenv("BETA_NATIVE_COUNTERFACTUAL_GOLD")?.takeIf(String::isNotBlank)?.let {
            arrayAt(objectAt(JsonParser(File(it).readText(Charsets.UTF_8)).parseStrict())["cases"])
                .map(::objectAt).associateBy { row -> stringAt(row["id"]) }
        }.orEmpty()
        fun discovery(draft: GroceryIntentDraft): Boolean = try {
            val p = draft.prepareForReview()
            groceryIntentPreparationRoute(
                inputRepairPresent = p.inputRepair != null, allowQuickRepair = true,
                recoverySnapshotPresent = p.recoverySnapshot != null, unresolvedTextPresent = p.unresolvedText.isNotEmpty(),
                validationMessagePresent = p.inputRepair == null && swiggyMcpItemValidationMessage("", p.items) != null,
                itemsEmpty = p.items.isEmpty(),
            ) == GroceryIntentPreparationRoute.DISCOVERY
        } catch (_: IntentNeedsReviewException) { false }
        paths.forEachIndexed { fileIndex, path ->
            val root = objectAt(JsonParser(File(path).readText(Charsets.UTF_8)).parseStrict())
            require(stringAt(root["schema"]) == EXPECTED_SCHEMA)
            val cases = arrayAt(root["cases"])
            val baseline = arrayAt(objectAt(root["android_coordinator_replay_report"])["coordinator_routes"])
            require(cases.size == numberAt(root["expected_rows"]) && baseline.size == cases.size)
            val counts = sortedMapOf<String, Int>()
            fun count(key: String) { counts[key] = (counts[key] ?: 0) + 1 }
            cases.forEachIndexed { i, value ->
                val row = objectAt(value)
                val prior = objectAt(baseline[i])
                require(row["case_id"] == prior["case_id"])
                val original = stringAt(row["instruction"])
                val native = original.any { it in '\u0900'..'\u097f' && it.isLetter() }
                if (native) count("native_all")
                if (stringAt(row["preparation_status"]) == "ready") {
                    val draft = GroceryIntentResponse.parse(stringAt(row["response_json"]), original).draft
                    val direct = discovery(draft)
                    if (direct) count("all_direct")
                    if (direct != (stringAt(prior["route"]) == "discovery")) count("direct_changed")
                    if (native) {
                        count("native_valid")
                        if (direct) count("native_direct")
                        val spans = draft.items.mapNotNull { bindGroceryIntentProductSource(original, it.sourceText, 6000) }
                            .sortedBy { it.startUtf16 }
                        if (spans.isNotEmpty() && spans.size == draft.items.size &&
                            spans.zipWithNext().all { (a, b) -> a.endUtf16 <= b.startUtf16 }) {
                            count("native_unique")
                            val isolated = draft.copy(instruction = spans.joinToString(", ") { it.text })
                            if (discovery(isolated)) count("native_quotes_only_direct")
                            // Synthetic oracle of the possible benefit of asking the model for a
                            // literal subject. Never invent a translation or borrow another row's noun.
                            gold[stringAt(row["case_id"])]?.let { answer ->
                                require(stringAt(answer["instruction"]) == original)
                                val expected = arrayAt(answer["expected"]).map(::objectAt)
                                val matches = draft.items.map { item -> expected.singleOrNull { target ->
                                    val noun = stringAt(target["name"])
                                    bindGroceryIntentProductSource(item.sourceText, noun) != null &&
                                        arrayAt(target["evidence"]).any { evidence ->
                                            val quote = stringAt(evidence)
                                            bindGroceryIntentProductSource(original, quote, 6000) != null &&
                                                (quote.contains(item.sourceText) || item.sourceText.contains(quote))
                                        }
                                } }
                                if (matches.size == expected.size && matches.none { it == null } &&
                                    matches.toSet().size == matches.size) {
                                    count("literal_comparable")
                                    val revised = draft.items.zip(matches) { item, target ->
                                        item.copy(name = stringAt(requireNotNull(target)["name"]))
                                    }
                                    if (discovery(isolated)) count("comparable_quotes_only_direct")
                                    if (discovery(draft.copy(items = revised))) count("literal_original_context_direct")
                                    if (discovery(isolated.copy(items = revised))) count("literal_quotes_only_direct")
                                }
                            }
                            for (item in draft.items) {
                                count("native_rows")
                                if (discovery(draft.copy(instruction = item.sourceText, items = listOf(item))))
                                    count("isolated_row_direct")
                            }
                        }
                    }
                } else require(stringAt(prior["route"]) == "upstream-unavailable")
            }
            println("NATIVE_SOURCE_DEV input=$fileIndex denominator=" + cases.size + " counts=$counts")
        }
    }

    /** Recorded catalogue diagnostics only, not unseen whole-basket qualification.
     * Inputs stay untouched; output contains counts/reason codes, never raw data. */
    @Test
    fun recordedCatalogueMeasuresExposeResolutionAndWholeRowEffects() {
        val paths = System.getenv("BETA_CATALOGUE_REPLAY_FILES")?.split(';')?.filter(String::isNotBlank).orEmpty()
        assumeTrue("Opt in with recorded catalogue files", paths.isNotEmpty())
        val counts = sortedMapOf<String, Int>()
        fun count(key: String) { counts[key] = (counts[key] ?: 0) + 1 }
        paths.forEach { path ->
            val root = objectAt(JsonParser(File(path).readText(Charsets.UTF_8)).parseStrict())
            arrayAt(root["rows"]).forEach { rowValue ->
                val row = objectAt(rowValue)
                val candidates = arrayAt(row["privateCandidates"]).map { candidateValue ->
                    projectedCandidate(candidateValue)
                }
                count("recorded_rows")
                counts["candidate_occurrences"] = (counts["candidate_occurrences"] ?: 0) + candidates.size
                listOf("2 milk", "two packets milk", "milk two packets").forEachIndexed { sourceIndex, source ->
                    val rowItem = GroceryIntentItem("milk", 2.toBigDecimal(),
                        if (sourceIndex == 0) "count" else "pack", null, "unspecified",
                        emptyList(), emptyList(), source, false)
                    val before = rowItem.toParsedItem()
                    val after = GroceryIntentDraft("grocery-intent-v1", true, source,
                        listOf(rowItem), false).prepareForReview().items.single()
                    listOf("before" to before, "after" to after).forEach { (version, item) ->
                        val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(candidates))
                        checked.intentQuantityCatalogueCheck?.issue?.let { count("$sourceIndex/$version/whole_row/$it") }
                        var proposals = 0
                        candidates.forEach { candidate ->
                            val result = resolveSwiggyCartQuantity(checked, candidate)
                            val outcome = when (result) {
                                is SwiggyCartQuantityResolution.Exact -> {
                                    count("unexpected_exact")
                                    "exact"
                                }
                                is SwiggyCartQuantityResolution.RetailProposal -> {
                                    proposals++
                                    if (result.cartUnits != 2) count("unexpected_count")
                                    "proposal"
                                }
                                is SwiggyCartQuantityResolution.Held -> "held/${result.reason}"
                            }
                            count("$sourceIndex/$version/$outcome")
                            if (result is SwiggyCartQuantityResolution.Held)
                                count("$sourceIndex/$version/held_identity_${isSwiggyCandidateAllowed(checked, candidate)}")
                            if (version == "after" && result is SwiggyCartQuantityResolution.Held) {
                                val single = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(candidate)))
                                if (resolveSwiggyCartQuantity(single, candidate) is SwiggyCartQuantityResolution.RetailProposal)
                                    count("$sourceIndex/whole_row_only_hold")
                            }
                        }
                        if (proposals > 0) count("$sourceIndex/$version/rows_with_proposal")
                    }
                }
            }
        }
        println("recorded_catalogue_counts=$counts")
        assertEquals("Unexpected exact authority in diagnostic replay", 0, counts["unexpected_exact"] ?: 0)
        assertEquals("Changed requested count in diagnostic replay", 0, counts["unexpected_count"] ?: 0)
    }

    @Test
    fun packageEvidenceSavedSearchReplayScoresSyntheticV1SourceAndRecordedSearchRows() {
        val paths = System.getenv("BETA_CATALOGUE_REPLAY_FILES")?.split(';')?.filter(String::isNotBlank).orEmpty()
        assumeTrue("Opt in with the package-evidence direct-search artifact", paths.isNotEmpty())
        require(paths.size == 1) { "Package-evidence replay requires exactly one artifact" }
        val file = File(paths.single())
        require(file.isFile) { "Package-evidence artifact is unavailable" }
        val originalBytes = file.readBytes()
        val root = objectAt(JsonParser(originalBytes.toString(Charsets.UTF_8)).parseStrict())
        require(root.keys == setOf(
            "querySet", "queryPurpose", "queries", "rows", "cartUnchanged", "freshAddressReadCount", "dispatchCount",
        )) { "Unexpected package-evidence artifact envelope" }
        require(stringAt(root["querySet"]) == PACKAGE_EVIDENCE_QUERY_SET) { "Wrong package-evidence query set" }
        require(stringAt(root["queryPurpose"]) == PACKAGE_EVIDENCE_QUERY_PURPOSE) { "Package-evidence purpose changed" }
        require(arrayAt(root["queries"]).map(::stringAt) == PACKAGE_EVIDENCE_QUERIES) {
            "Package-evidence query order changed"
        }
        require(root["cartUnchanged"] == JsonValue.Bool(true)) { "Cart was not recognized unchanged" }
        val freshAddressReads = numberAt(root["freshAddressReadCount"]).also {
            require(it > 0) { "Fresh address readback is required" }
        }
        require(numberAt(root["dispatchCount"]) == freshAddressReads + 5) {
            "Unexpected package-evidence dispatch count"
        }

        val rows = arrayAt(root["rows"]).map(::objectAt)
        require(rows.size == 3 && rows.map { numberAt(it["queryIndex"]) }.toSet() == setOf(0, 1, 2)) {
            "Expected three distinct package-evidence rows"
        }
        val expectedRowKeys = setOf(
            "queryIndex", "extractedCandidates", "strictMatches", "identityControlMatches", "rankedResultLimit",
            "schemaKeyCounts", "packagingMentions", "paginationMarkers", "availabilitySchemaCounts",
            "privateCandidates", "privateStrictRankIndices", "backendStrictRankedCount", "pageIndex",
        )
        val rowsByIndex = rows.associateBy { numberAt(it["queryIndex"]) }
        val poolsByRow = (0..2).map { rowIndex ->
            val row = requireNotNull(rowsByIndex[rowIndex])
            require(row.keys == expectedRowKeys) { "Unexpected package-evidence row fields" }
            require(numberAt(row["pageIndex"]) == 0) { "Only first-page package-evidence rows are supported" }
            val pool = arrayAt(row["privateCandidates"]).map { value ->
                val candidateFields = objectAt(value).keys
                require(candidateFields.all { it in PROJECTED_CANDIDATE_FIELDS }) {
                    "Unexpected private candidate projection fields"
                }
                projectedCandidate(value)
            }
            require(numberAt(row["extractedCandidates"]) == pool.size) { "Candidate pool count mismatch" }
            val strictOrdinals = arrayAt(row["privateStrictRankIndices"]).map(::numberAt)
            require(strictOrdinals.distinct().size == strictOrdinals.size && strictOrdinals.all { it in pool.indices }) {
                "Invalid strict-rank candidate ordinals"
            }
            val strictCount = numberAt(row["strictMatches"])
            require(strictCount == strictOrdinals.size &&
                numberAt(row["backendStrictRankedCount"]) == strictCount) {
                "Strict ranking count does not match candidate ordinals"
            }
            pool to strictOrdinals.map(pool::get)
        }

        val instruction = "one tetra pack milk and 3 eggs and 1 apple"
        val sourceFixtureItems = GroceryIntentDraft(
            contractVersion = "grocery-intent-v1",
            requiresReview = true,
            instruction = instruction,
            items = listOf(
                GroceryIntentItem("milk", java.math.BigDecimal.ONE, "pack", null, "unspecified",
                    listOf("tetrapack"), emptyList(), "one tetra pack milk", false),
                GroceryIntentItem("eggs", java.math.BigDecimal(3), "count", null, "unspecified",
                    emptyList(), emptyList(), "3 eggs", false),
                GroceryIntentItem("apple", java.math.BigDecimal.ONE, "count", null, "unspecified",
                    emptyList(), emptyList(), "1 apple", false),
            ),
            modelNeedsClarification = false,
        ).prepareForReview().items
        require(sourceFixtureItems.size == 3) { "Synthetic V1 source fixture did not prepare three rows" }
        require(sourceFixtureItems[0].query.contains("tetra", ignoreCase = true) &&
            sourceFixtureItems[0].strictMatchPhrase.orEmpty().contains("tetra", ignoreCase = true)) {
            "Synthetic V1 source fixture lost the tetra-pack milk form"
        }

        val counts = sortedMapOf<String, Int>()
        fun add(key: String, amount: Int = 1) { counts[key] = (counts[key] ?: 0) + amount }
        (0..2).forEach { rowIndex ->
            val item = sourceFixtureItems[rowIndex]
            val (fullPool, strictPool) = poolsByRow[rowIndex]
            listOf("full_pool" to fullPool, "backend_strict_ranked" to strictPool).forEach { (poolName, pool) ->
                val recommendations = SwiggyMcpClient.Recommendations(pool)
                val assessed = assessSwiggyIntentQuantity(item, recommendations)
                val wholeUsable = swiggyUsableCandidates(assessed, recommendations)
                val jointRowReady = swiggyIntentQuantityIssue(assessed, recommendations) == null &&
                    !swiggyNeedsExactHealthProduct(assessed)
                val prefix = "synthetic_v1_fixture/row_$rowIndex/$poolName"
                add("$prefix/candidates", pool.size)
                add("$prefix/quantity_candidate_checked", pool.count { swiggyIntentQuantityCandidateChecked(assessed, it) })
                if (assessed.intentQuantityProvenance == null && assessed.requiresIntentQuantityProof)
                    add("$prefix/missing_required_source_receipt")
                pool.forEach { c ->
                    val held = resolveSwiggyCartQuantity(assessed, c) as? SwiggyCartQuantityResolution.Held
                    when (held?.reason) {
                        "catalogue_evidence_not_proven", "source_retail_identity_not_proven",
                        "retail_container_not_proven", "retail_offer_not_proven" -> add("$prefix/reason_${held.reason}")
                    }
                }
                // Distinguish how the source and catalogue vocabularies recognise the same
                // quoted form; neither counter grants an executable product or quantity.
                val forms = groceryIntentPositiveSourceFormTokens(item.rawText,
                    item.query + " " + item.strictMatchPhrase.orEmpty(), item.avoidPhrases)
                if (!forms.isNullOrEmpty()) {
                    add("$prefix/source_form_via_intent_tokens", pool.count {
                        intentEvidenceTokens(swiggyCandidateLabel(it)).containsAll(forms)
                    })
                    add("$prefix/source_form_via_catalogue_tokens", pool.count {
                        swiggyIdentityTokens(swiggyCandidateLabel(it)).containsAll(forms)
                    })
                }
                if (rowIndex == 0 && poolName == "backend_strict_ranked") {
                    // Hypothetical seller wordings on the same fixed SKU/measure shape; never
                    // used to select a real candidate. Does canonical spelling alone explain the hold?
                    listOf("explicit" to "Milk Tetra Pack", "shorthand" to "Milk Tetra",
                        "negated" to "Milk not in a tetra pack", "other_container" to "Milk Pouch",
                        "other_product" to "Tetra Fish Food").forEach { (kind, title) ->
                        val sku = SwiggyMcpClient.RecommendationCandidate("synthetic", title, variant = "1 L",
                            skuId = "synthetic-sku", catalogueQuantity = CatalogueQuantityEvidence(
                                1, "search_variation", "synthetic", "synthetic-sku", CatalogueQuantityFields(quantityDescription = "1 L")))
                        val shelf = SwiggyMcpClient.Recommendations(listOf(sku))
                        val checked = assessSwiggyIntentQuantity(item, shelf)
                        add("synthetic_title_only/$kind/content", if (swiggyCatalogueContentMatches(checked, sku)) 1 else 0)
                        add("synthetic_title_only/$kind/reviewable", swiggyUsableCandidates(checked, shelf).size)
                    }
                }
                var contentMatches = 0
                var formAllowed = 0
                var productIdentityMatches = 0
                var singleEligible = 0
                var jointEligible = 0
                var singleOnly = 0
                var jointOnly = 0
                pool.forEach { candidate ->
                    if (swiggyCatalogueContentMatches(assessed, candidate)) contentMatches++
                    if (swiggyProductFormsAllowed(
                            listOf(assessed.query, assessed.strictMatchPhrase.orEmpty()), assessed.avoidPhrases,
                            swiggyRawCatalogueFields(candidate),
                        )) formAllowed++
                    val primaryIdentity = candidate.variant?.takeIf { it.isNotBlank() }
                        ?.let { candidate.label.removeSuffix(" · $it") } ?: candidate.label
                    val identityFields = listOf(primaryIdentity) + swiggyRawCatalogueFields(candidate).drop(1)
                    if (swiggyMatchesProductIdentity(assessed, swiggyCandidateLabel(candidate), identityFields))
                        productIdentityMatches++

                    val soloRecommendations = SwiggyMcpClient.Recommendations(listOf(candidate))
                    val soloAssessed = assessSwiggyIntentQuantity(item, soloRecommendations)
                    val soloAllowed = swiggyUsableCandidates(soloAssessed, soloRecommendations).any { it === candidate }
                    if (soloAllowed) singleEligible++
                    // Diagnostic mirror of the pre-truncation candidate predicate in swiggyUsableCandidates;
                    // this count is never used to select a candidate or build a preview.
                    val jointAllowed = jointRowReady && candidate.spinId.isNotBlank() &&
                        resolveSwiggyCartQuantity(assessed, candidate) !is SwiggyCartQuantityResolution.Held &&
                        isSwiggyCandidateAllowed(assessed, candidate)
                    if (jointAllowed) jointEligible++
                    if (soloAllowed && !jointAllowed) singleOnly++
                    if (jointAllowed && !soloAllowed) jointOnly++

                    when (val resolution = resolveSwiggyCartQuantity(assessed, candidate)) {
                        is SwiggyCartQuantityResolution.Exact -> add("$prefix/resolution_exact")
                        is SwiggyCartQuantityResolution.RetailProposal -> add("$prefix/resolution_proposal")
                        is SwiggyCartQuantityResolution.Held -> add("$prefix/${closedHoldBucket(resolution.reason)}")
                    }
                }
                add("$prefix/catalogue_content_match", contentMatches)
                add("$prefix/product_form_allowed", formAllowed)
                add("$prefix/product_identity_match", productIdentityMatches)
                add("$prefix/whole_list_usable_shortlist", wholeUsable.size)
                add("$prefix/single_candidate_eligible", singleEligible)
                add("$prefix/joint_guard_candidate_eligible", jointEligible)
                add("$prefix/single_only_candidate_eligible", singleOnly)
                add("$prefix/joint_only_candidate_eligible", jointOnly)
                val chosen = wholeUsable.firstOrNull()?.let { swiggyDefaultSuggestion(assessed, wholeUsable, null) }
                add("$prefix/default_available", if (chosen == null) 0 else 1)
                add("$prefix/preview_available", if (chosen != null &&
                    runCatching { swiggyPreviewItemFromParsedItem(chosen, assessed) }.isSuccess) 1 else 0)
            }
        }
        require(file.readBytes().contentEquals(originalBytes)) { "Package-evidence artifact changed during replay" }
        println(
            "package_evidence_replay source=synthetic_v1_fixture retrieval=direct_search_rows " +
                "actual_model_rows_scored=0 actual_history_used=false row_indices=[0,1,2] counts=$counts",
        )
    }

    @Test
    fun pieceSearchRowsReplayIndependentCountGoldAgainstActualV1AndCartMachinery() {
        val paths = System.getenv("BETA_PIECE_SEARCH_REPLAY_FILES")?.split(';')?.filter(String::isNotBlank).orEmpty()
        assumeTrue("Opt in with the exposed eggs and apple first-page captures", paths.isNotEmpty())
        require(paths.size == 2) { "Piece-search replay requires eggs then apple artifacts" }
        val specs = listOf(
            Triple("piece-search-eggs", listOf("eggs", "eggs 3 pieces", "eggs 1 piece"), "eggs" to "3 eggs"),
            Triple("piece-search-apple", listOf("apple", "apple 1 piece"), "apple" to "1 apple"),
        )
        // Fixed oracle for the two captured pages, not the production taxonomy.
        val wrongFruit = listOf("custard apple", "wood apple", "ice apple", "thai guava", "pineapple", "muskmelon")
        fun offerBucket(display: String) = when (display.trim().lowercase()) {
            "1 piece", "1 pieces", "1 pc" -> "1_piece"
            "2 pieces", "2 pcs" -> "2_pieces"
            "200 g", "200g" -> "200_g"
            else -> "other"
        }
        val counts = sortedMapOf<String, Int>()
        fun add(key: String, amount: Int = 1) { counts[key] = (counts[key] ?: 0) + amount }
        paths.zip(specs).forEach { (path, spec) ->
            val (querySet, expectedQueries, sourceGold) = spec
            val file = File(path)
            require(file.isFile) { "Piece-search artifact is unavailable" }
            val original = file.readBytes()
            val root = objectAt(JsonParser(original.toString(Charsets.UTF_8)).parseStrict())
            require(root.keys == setOf("querySet", "queryPurpose", "queries", "rows", "cartUnchanged", "freshAddressReadCount", "dispatchCount") &&
                stringAt(root["querySet"]) == querySet && arrayAt(root["queries"]).map(::stringAt) == expectedQueries &&
                root["cartUnchanged"] == JsonValue.Bool(true)) { "Unexpected piece-search capture envelope" }
            val addressReads = numberAt(root["freshAddressReadCount"])
            require(addressReads > 0 && numberAt(root["dispatchCount"]) == addressReads + expectedQueries.size + 2) {
                "Unexpected piece-search capture accounting"
            }
            val (name, source) = sourceGold
            val amount = if (name == "eggs") 3 else 1
            val controlAmount = if (name == "eggs") 10 else 2
            val controlSource = "$controlAmount pieces of $name"
            data class SourceScenario(val kind: String, val source: String, val amount: Int, val unit: String)
            val scenarios = listOf(SourceScenario("source_gold", source, amount, "count"),
                SourceScenario("piece_control", controlSource, controlAmount, "piece")).map { scenario ->
                val (kind, scenarioSource, requestedAmount, unit) = scenario
                val prepared = GroceryIntentDraft("grocery-intent-v1", true, scenarioSource, listOf(
                    GroceryIntentItem(name, BigDecimal(requestedAmount), unit, null, "unspecified", emptyList(), emptyList(), scenarioSource, false),
                ), false).prepareForReview().items.single()
                require(prepared.rawText == scenarioSource && prepared.quantity == Quantity.Count(requestedAmount)) {
                    "Frozen source fixture did not survive actual V1 preparation"
                }
                if (kind == "piece_control") require(prepared.logicalPieceCount &&
                    prepared.validSourcePieceAmount()?.value?.compareTo(BigDecimal(controlAmount)) == 0) {
                    "Piece-count control did not retain its source receipt"
                }
                kind to prepared
            }
            require(scenarios.first().second.rawText == source)
            val rows = arrayAt(root["rows"]).map(::objectAt)
            require(rows.size == expectedQueries.size && rows.map { numberAt(it["queryIndex"]) }.toSet() == expectedQueries.indices.toSet()) {
                "Piece-search row set/order mismatch"
            }
            rows.sortedBy { numberAt(it["queryIndex"]) }.forEach { row ->
                require(numberAt(row["pageIndex"]) == 0) { "Only captured first-page rows are supported" }
                val pool = arrayAt(row["privateCandidates"]).map { value ->
                    require(objectAt(value).keys.all { it in PROJECTED_CANDIDATE_FIELDS }) { "Unexpected candidate projection" }
                    projectedCandidate(value)
                }
                require(pool.all { it.spinId.isNotBlank() && !it.skuId.isNullOrBlank() } &&
                    pool.distinctBy { it.spinId to it.skuId }.size == pool.size) {
                    "Candidate page must contain unique SKU-bound offers"
                }
                val rankedIndices = arrayAt(row["privateStrictRankIndices"]).map(::numberAt)
                require(rankedIndices.distinct().size == rankedIndices.size && rankedIndices.all { it in pool.indices } &&
                    rankedIndices.size == numberAt(row["strictMatches"]) &&
                    rankedIndices.size == numberAt(row["backendStrictRankedCount"])) { "Invalid strict-ranked prefix" }
                listOf("all" to pool, "ranked" to rankedIndices.map(pool::get)).forEach { (scope, candidates) ->
                    scenarios.forEach { (scenario, item) ->
                    val key = "${querySet}/row${numberAt(row["queryIndex"])}/$scope/$scenario"
                    val recommendation = SwiggyMcpClient.Recommendations(candidates)
                    val assessed = assessSwiggyIntentQuantity(item, recommendation)
                    val usable = swiggyUsableCandidates(assessed, recommendation)
                    add("$key/candidates", candidates.size)
                    add("$key/eligible", usable.size)
                    candidates.forEach { candidate ->
                        val sourcePieceCount = swiggyCatalogueSourcePieceCount(candidate)
                        add("$key/catalogue_piece_count_${when {
                            sourcePieceCount == null -> "unknown"
                            sourcePieceCount == 1 -> "one"
                            sourcePieceCount == 2 -> "two"
                            sourcePieceCount == 10 -> "ten"
                            else -> "other"
                        }}")
                        val resolution = resolveSwiggyCartQuantity(assessed, candidate)
                        when (resolution) {
                            is SwiggyCartQuantityResolution.Exact -> add("$key/exact")
                            is SwiggyCartQuantityResolution.RetailProposal -> {
                                add("$key/explicit_offer")
                                add("$key/proposal_contents_${offerBucket(resolution.contents.display)}")
                            }
                            is SwiggyCartQuantityResolution.Held -> Unit
                        }
                        val label = swiggyCandidateLabel(candidate).lowercase()
                        val knownWrongApple = scenario == "source_gold" && name == "apple" && wrongFruit.any(label::contains)
                        if (scenario == "source_gold" && name == "apple" && !knownWrongApple && label.contains("apple"))
                            add("$key/other_apple_label")
                        if (knownWrongApple) {
                            add("$key/independently_known_wrong_fruit")
                            val isolated = SwiggyMcpClient.Recommendations(listOf(candidate))
                            val soloItem = assessSwiggyIntentQuantity(item, isolated)
                            val soloUsable = swiggyUsableCandidates(soloItem, isolated)
                            if (soloUsable.isNotEmpty()) {
                                add("$key/known_wrong_fruit_solo_eligible")
                                val request = SwiggyCartReviewRequest.build(listOf(soloItem), mapOf(0 to soloUsable.first()), emptySet())
                                if (request != null) add("$key/known_wrong_fruit_solo_request")
                            }
                        } else if (scenario == "source_gold" && name == "apple" && candidate in usable) {
                            add("$key/nonlisted_eligible_apple_label")
                            (resolution as? SwiggyCartQuantityResolution.RetailProposal)?.let {
                                add("$key/nonlisted_eligible_offer_${offerBucket(it.contents.display)}")
                            }
                        }
                    }
                    val selected = usable.firstOrNull()?.let { swiggyDefaultSuggestion(assessed, usable, null) }
                    if (selected == null) add("$key/no_request") else {
                        val selectedLabel = swiggyCandidateLabel(selected).lowercase()
                        if (scenario == "source_gold" && name == "apple") add("$key/selected_${if (
                            wrongFruit.any(selectedLabel::contains)) "known_wrong_fruit" else "other_apple_label"}")
                        val built = SwiggyCartReviewRequest.build(listOf(assessed), mapOf(0 to selected), emptySet())
                        if (built == null) add("$key/no_request") else {
                            require(built.requestedItems.size == 1 && built.requestedItems.single().skuId == selected.skuId) {
                                "Built request was not bound to its selected SKU"
                            }
                            add("$key/request")
                            (resolveSwiggyCartQuantity(assessed, selected) as? SwiggyCartQuantityResolution.RetailProposal)?.let {
                                add("$key/selected_offer_${offerBucket(it.contents.display)}")
                            }
                            if (built.requestedItems.single().quantity != (item.quantity as Quantity.Count).n)
                                add("$key/request_quantity_differs_from_source_count")
                            val pieces = swiggyCatalogueSourcePieceCount(selected)
                            add("$key/selected_piece_count_${when {
                                pieces == null -> "unknown"
                                pieces == 1 -> "one"
                                pieces == 2 -> "two"
                                pieces == 10 -> "ten"
                                else -> "other"
                            }}")
                        }
                    }
                }
                    }
            }
            require(file.readBytes().contentEquals(original)) { "Piece-search artifact changed during replay" }
        }
        require(counts.none { (key, value) -> value > 0 && (key.endsWith("/known_wrong_fruit_solo_request") ||
            key.endsWith("/selected_known_wrong_fruit") || key.endsWith("/known_wrong_fruit_solo_eligible")) }) {
            "A known wrong fruit reached selection or cart review"
        }
        println("PIECE_SEARCH_REPLAY source_gold=[3_eggs,1_apple] query_controls_only=true cartUnchanged=true counts=$counts")
    }

    @Test
    fun measuredProduceStagesOnCapturedSellerPage() {
        val path = System.getenv("BETA_MEASURED_PRODUCE_REPLAY")?.takeIf(String::isNotBlank)
        assumeTrue("Opt in with the exposed measured-produce surrogate replay", path != null)
        val file = File(requireNotNull(path))
        require(file.isFile)
        val originalBytes = file.readBytes()
        val root = objectAt(JsonParser(originalBytes.toString(Charsets.UTF_8)).parseStrict())
        require(root.keys == setOf(
            "querySet", "queryPurpose", "queries", "rows", "cartUnchanged", "freshAddressReadCount", "dispatchCount",
        ))
        require(stringAt(root["querySet"]) == "measured-produce")
        val queries = listOf("potato", "tomato", "green chilli")
        require(stringAt(root["queryPurpose"]).contains("fixed first-page produce searches") &&
            stringAt(root["queryPurpose"]).contains("not independent SKU correctness"))
        require(arrayAt(root["queries"]).map(::stringAt) == queries)
        require(root["cartUnchanged"] == JsonValue.Bool(true))
        val addressReads = numberAt(root["freshAddressReadCount"]).also { require(it > 0) }
        require(numberAt(root["dispatchCount"]) == addressReads + 5)

        val source = "एक किलो आलू, आधा किलो टमाटर और हरी मिर्च पचास ग्राम ले आना।"
        val measuredQueries = listOf("1000 g potato", "500 g tomato", "50 g green chilli")
        val draft = GroceryIntentDraft(
            contractVersion = "grocery-intent-v1",
            requiresReview = true,
            instruction = source,
            items = listOf(
                GroceryIntentItem("potato", java.math.BigDecimal.ONE, "kg", null, "unspecified",
                    emptyList(), emptyList(), "एक किलो आलू", false),
                GroceryIntentItem("tomato", java.math.BigDecimal("0.5"), "kg", null, "unspecified",
                    emptyList(), emptyList(), "आधा किलो टमाटर", false),
                GroceryIntentItem("green chilli", java.math.BigDecimal(50), "g", null, "unspecified",
                    emptyList(), emptyList(), "हरी मिर्च पचास ग्राम", false),
            ),
            modelNeedsClarification = false,
        )
        val preparation = draft.prepareForReview()
        val prepared = preparation.items
        require(preparation.unresolvedText.isEmpty() && prepared.size == 3 && prepared.map { it.query } == queries &&
            prepared.map { it.strictMatchPhrase } == queries && prepared.map { it.quantity } == listOf(
                Quantity.Weight(1000), Quantity.Weight(500), Quantity.Weight(50),
            ) && prepared.map { it.measuredProduceSubject } == queries) {
            "Fixed measured-produce V1 source did not prepare as expected"
        }

        val rows = arrayAt(root["rows"]).map(::objectAt)
        val rowKeys = setOf(
            "queryIndex", "extractedCandidates", "strictMatches", "identityControlMatches", "rankedResultLimit",
            "schemaKeyCounts", "packagingMentions", "paginationMarkers", "availabilitySchemaCounts",
            "privateCandidates", "privateStrictRankIndices", "backendStrictRankedCount", "pageIndex",
            "measuredRankStages", "unmeasuredRankStages", "measuredRankQuery", "unmeasuredRankQuery",
            "strictCategory", "comparisonKind",
        )
        require(rows.size == 3 && rows.map { numberAt(it["queryIndex"]) }.distinct() == listOf(0, 1, 2))
        val rowsByIndex = rows.associateBy { numberAt(it["queryIndex"]) }
        val counts = sortedMapOf<String, Int>()
        fun add(index: Int, pool: String, stage: String, value: Int = 1) {
            val key = "row$index/$pool/$stage"
            counts[key] = (counts[key] ?: 0) + value
        }
        queries.indices.forEach { index ->
            val row = requireNotNull(rowsByIndex[index])
            require(row.keys == rowKeys && numberAt(row["pageIndex"]) == 0 &&
                stringAt(row["measuredRankQuery"]) == measuredQueries[index] &&
                stringAt(row["unmeasuredRankQuery"]) == queries[index] &&
                stringAt(row["strictCategory"]) == queries[index] &&
                stringAt(row["comparisonKind"]) == "same_extracted_pool_measured_vs_unmeasured_no_history") {
                "Expected exactly one measured-produce first-page row per query"
            }
            val candidates = arrayAt(row["privateCandidates"]).map { value ->
                require(objectAt(value).keys.all { it in PROJECTED_CANDIDATE_FIELDS })
                projectedCandidate(value)
            }
            require(numberAt(row["extractedCandidates"]) == candidates.size)
            val spinIds = candidates.map { it.spinId }
            val skuIds = candidates.map { it.skuId ?: error("Measured-produce candidate lacks SKU binding") }
            require(spinIds.all(String::isNotBlank) && skuIds.all(String::isNotBlank) &&
                spinIds.distinct().size == spinIds.size && skuIds.distinct().size == skuIds.size) {
                "Duplicate or unbound candidate IDs in measured-produce page"
            }
            val rankedOrdinals = arrayAt(row["privateStrictRankIndices"]).map(::numberAt)
            require(rankedOrdinals.distinct().size == rankedOrdinals.size && rankedOrdinals.all { it in candidates.indices } &&
                numberAt(row["strictMatches"]) == rankedOrdinals.size &&
                numberAt(row["backendStrictRankedCount"]) == rankedOrdinals.size) {
                "Invalid measured-produce ranked ordinals"
            }
            val ranked = rankedOrdinals.map(candidates::get)

            listOf("all" to candidates, "ranked" to ranked).forEach { (poolName, pool) ->
                val item = prepared[index]
                val subject = requireNotNull(item.measuredProduceSubject)
                val recommendation = SwiggyMcpClient.Recommendations(pool)
                val assessed = assessSwiggyIntentQuantity(item, recommendation)
                val usable = swiggyUsableCandidates(assessed, recommendation)
                val generic = item.copy(measuredProduceSubject = null)
                val genericUsable = swiggyUsableCandidates(generic, recommendation)
                add(index, poolName, "candidates", pool.size)
                add(index, poolName, "usable", usable.size)
                add(index, poolName, "genericUsableDiagnosticOnly", genericUsable.size)
                pool.forEach { candidate ->
                    val subjectMatch = swiggyMeasuredProduceSubjectMatches(subject, candidate)
                    if (subjectMatch) add(index, poolName, "subjectMatch")
                    val displayOnly = candidate.copy(
                        catalogueQuantity = null, catalogueQuantityInvalid = false,
                    )
                    if (swiggyMeasuredProduceSubjectMatches(subject, displayOnly))
                        add(index, poolName, "primaryDisplaySubjectMatch")
                    val rawSubject = candidate.catalogueQuantityFields().orEmpty().any { (_, field) ->
                        val rawOnly = candidate.copy(
                            label = field, variant = null, subtitle = null,
                            catalogueQuantity = null, catalogueQuantityInvalid = false,
                        )
                        swiggyMeasuredProduceSubjectMatches(subject, rawOnly)
                    }
                    if (rawSubject) add(index, poolName, "rawTypedFieldSubjectMatch")

                    val proven = swiggyProvenRetailOfferContents(candidate, subject)
                    val hasWeight = proven?.measure?.dimension == GroceryPackDimension.WEIGHT
                    if (hasWeight) add(index, poolName, "boundWeight")
                    val divisor = swiggyMeasuredPackQuantity(assessed, candidate)
                    if (divisor != null) add(index, poolName, "dividesTargetAtMost20")
                    if (subjectMatch && hasWeight) add(index, poolName, "subjectAndBoundWeight")
                    if (subjectMatch && divisor != null) add(index, poolName, "subjectAndDivisor")

                    when (resolveSwiggyCartQuantity(assessed, candidate)) {
                        is SwiggyCartQuantityResolution.Exact -> add(index, poolName, "resolutionExact")
                        is SwiggyCartQuantityResolution.RetailProposal -> add(index, poolName, "resolutionProposal")
                        is SwiggyCartQuantityResolution.Held -> add(index, poolName, "resolutionHeld")
                    }
                    if (isSwiggyCandidateAllowed(assessed, candidate)) add(index, poolName, "identityAndQuantityAllowed")
                }

                val selected = usable.firstOrNull()?.let { swiggyDefaultSuggestion(assessed, usable, preferred = null) }
                if (selected == null) {
                    add(index, poolName, "finalBuildAvailable", 0)
                    add(index, poolName, "selectedCartUnits", 0)
                } else {
                    val request = SwiggyCartReviewRequest.build(listOf(assessed), mapOf(0 to selected), emptySet())
                    require(request != null && request.requestedItems.size == 1 &&
                        request.requestedItems.single().skuId == selected.skuId) {
                        "A default-selected measured-produce offer did not build a single SKU row"
                    }
                    val resolution = resolveSwiggyCartQuantity(assessed, selected)
                    val units = when (resolution) {
                        is SwiggyCartQuantityResolution.Exact -> resolution.cartUnits
                        is SwiggyCartQuantityResolution.RetailProposal -> resolution.cartUnits
                        is SwiggyCartQuantityResolution.Held -> error("Selected usable offer resolved held")
                    }
                    val sellerMeasure = requireNotNull(swiggyProvenRetailOfferContents(selected, subject))
                        .measure
                    require(sellerMeasure.dimension == GroceryPackDimension.WEIGHT &&
                        sellerMeasure.baseValue.multiply(units.toBigDecimal()).compareTo(
                            (item.quantity as Quantity.Weight).grams.toBigDecimal(),
                        ) == 0 && request.requestedItems.single().quantity == units) {
                        "Default-selected preview does not conserve the stated source weight"
                    }
                    add(index, poolName, "finalBuildAvailable")
                    add(index, poolName, "selectedCartUnits", units)
                    add(index, poolName, "finalBuildConserved")
                }
            }
        }
        require(file.readBytes().contentEquals(originalBytes)) { "Measured-produce surrogate artifact changed during replay" }
        println("MEASURED_PRODUCE_REPLAY rows=3 source=exposed_042_default_v1 candidates=surrogate_only cartUnchanged=true counts=$counts")
    }

    @Test
    fun selectedAddressIdentityRetrievalArtifactsCompareNormalizedAndOriginalControls() {
        val paths = System.getenv("BETA_CATALOGUE_REPLAY_FILES")?.split(';')?.filter(String::isNotBlank).orEmpty()
        assumeTrue("Opt in with the two selected-address identity retrieval artifacts", paths.isNotEmpty())
        require(paths.size == 2) { "Identity retrieval diagnostic requires exactly two pinned artifacts" }

        val normalizedQueries = listOf("biscuits", "rice", "potato")
        val originalQueries = listOf("biskits", "चावल", "आलू")
        val hashes = mapOf(
            "nov02-identity-normalized-selected-address-private.json" to
                "17c6e6225a9b62b9aa8b2eb452cac73f753727a1c276575cc77a81992c2b668b",
            "nov02-identity-source-selected-address-private.json" to
                "b8f66e7974d50ef29e23159ac9b9b8d13ab28ad412c8cafe274cd27625b03d79",
        )
        val filesByName = paths.map(::File).associateBy { it.name }
        require(filesByName.keys == hashes.keys) { "Unexpected identity retrieval artifact selection" }
        val counts = sortedMapOf<String, Int>()
        fun add(key: String, amount: Int = 1) { counts[key] = (counts[key] ?: 0) + amount }

        listOf(
            "normalized" to ("nov02-identity-normalized-selected-address-private.json" to normalizedQueries),
            "source" to ("nov02-identity-source-selected-address-private.json" to originalQueries),
        ).forEach { (cohort, artifact) ->
            val (fileName, requestedQueries) = artifact
            val file = requireNotNull(filesByName[fileName])
            val bytes = file.readBytes()
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            require(digest == hashes.getValue(fileName)) { "Identity retrieval artifact hash changed" }
            val root = objectAt(JsonParser(bytes.toString(Charsets.UTF_8)).parseStrict())
            require(root.keys == setOf("queryPurpose", "queries", "rows", "cartUnchanged", "freshAddressReadCount", "dispatchCount"))
            require(root["cartUnchanged"] == JsonValue.Bool(true)) { "Catalogue retrieval readback was not unchanged" }
            require(arrayAt(root["queries"]).map(::stringAt) == requestedQueries) {
                "Identity retrieval query mapping changed"
            }
            val rows = arrayAt(root["rows"]).map(::objectAt)
            require(rows.size == 3 && rows.map { numberAt(it["queryIndex"]) }.toSet() == setOf(0, 1, 2)) {
                "Expected exactly three indexed identity retrieval rows"
            }
            rows.sortedBy { numberAt(it["queryIndex"]) }.forEach { row ->
                val index = numberAt(row["queryIndex"])
                val normalized = normalizedQueries[index]
                val original = originalQueries[index]
                require(numberAt(row["pageIndex"]) == 0 &&
                    stringAt(row["rankedIdentity"]) == normalized &&
                    stringAt(row["originalIdentityControl"]) == original &&
                    stringAt(row["comparisonKind"]) == "retrieval_only") {
                    "Identity retrieval row mapping changed"
                }
                val candidates = arrayAt(row["privateCandidates"]).map(::projectedCandidate)
                val normalizedProbe = com.example.beta.automation.ParsedItem(
                    rawText = original, query = normalized, strictMatchPhrase = normalized,
                )
                val originalProbe = com.example.beta.automation.ParsedItem(
                    rawText = original, query = original, strictMatchPhrase = original,
                )
                val prefix = "${cohort}_row_$index"
                add("$prefix/candidates", candidates.size)
                candidates.forEach { candidate ->
                    val fields = listOf(candidate.label, candidate.variant.orEmpty(), candidate.subtitle.orEmpty())
                    val label = swiggyCandidateLabel(candidate)
                    if (swiggyMatchesProductIdentity(normalizedProbe, label, fields))
                        add("$prefix/normalized_identity_compatible")
                    if (swiggyMatchesProductIdentity(originalProbe, label, fields))
                        add("$prefix/original_identity_compatible")
                }
            }
            require(file.readBytes().contentEquals(bytes)) { "Identity retrieval artifact changed during replay" }
        }
        println("selected_address_identity_retrieval_counts=$counts scope=retrieval_identity_only_not_quantity_or_whole_basket")
    }

    @Test
    fun normalizedTitleDoesNotClearUnprovenIdentityOrMissingQuantityProvenance() {
        val candidate = projectedCandidate(
            """{"spinId":"candidate-synthetic","skuId":"sku-synthetic","label":"Biscuits"}""",
        )
        val hypothetical = com.example.beta.automation.ParsedItem(
            rawText = "biscuits",
            query = "biscuits",
            strictMatchPhrase = "biscuits",
            requiresIntentQuantityProof = true,
            unprovenIdentityScope = true,
        )
        assertTrue(swiggyMatchesProductIdentity(hypothetical, candidate.label))
        assertNull(hypothetical.intentQuantityProvenance)
        assertTrue(swiggyUsableCandidates(hypothetical, SwiggyMcpClient.Recommendations(listOf(candidate))).isEmpty())
    }

    @Test
    fun projectedCatalogueQuantityRetainsPhysicalAndPieceEvidenceAndRejectsBadBindings() {
        val absent = projectedCandidate(
            """{"spinId":"candidate-0","skuId":"sku-0","label":"Synthetic Milk","variant":"500 ml"}""",
        )
        assertNull(absent.catalogueQuantity)
        assertFalse(absent.catalogueQuantityInvalid)

        val physical = projectedCandidate(
            """{"spinId":"candidate-1","skuId":"sku-1","label":"Synthetic Item","variant":"500 g","catalogueQuantity":{"version":1,"source":"search_variation","spinId":"candidate-1","skuId":"sku-1","fields":{"packSize":"500 g"}}}""",
        )
        assertEquals("500 g", physical.catalogueQuantity?.fields?.packSize)
        assertNull(physical.catalogueQuantityIssue())

        val pieces = projectedCandidate(
            """{"spinId":"candidate-2","skuId":"sku-2","label":"Synthetic Item","variant":"6 pieces","catalogueQuantity":{"version":1,"source":"search_variation","spinId":"candidate-2","skuId":"sku-2","fields":{"variantName":"6 pieces"}}}""",
        )
        assertEquals("6 pieces", pieces.catalogueQuantity?.fields?.variantName)
        assertNull(pieces.catalogueQuantityIssue())

        val mismatched = projectedCandidate(
            """{"spinId":"candidate-3","skuId":"sku-3","label":"Synthetic Item","variant":"6 pieces","catalogueQuantity":{"version":1,"source":"search_variation","spinId":"candidate-3","skuId":"other-sku","fields":{"variantName":"6 pieces"}}}""",
        )
        assertNull(mismatched.catalogueQuantity)
        assertTrue(mismatched.catalogueQuantityInvalid)
        assertEquals("catalogue_quantity_evidence_invalid", mismatched.catalogueQuantityIssue())

        val conflicting = projectedCandidate(
            """{"spinId":"candidate-4","skuId":"sku-4","label":"Synthetic Item","catalogueQuantityInvalid":true}""",
        )
        assertNull(conflicting.catalogueQuantity)
        assertTrue(conflicting.catalogueQuantityInvalid)
        assertEquals("catalogue_quantity_evidence_invalid", conflicting.catalogueQuantityIssue())
        assertNotNull(conflicting.skuId)

        val invalidMarkerWithEvidence = projectedCandidate(
            """{"spinId":"candidate-5","skuId":"sku-5","label":"Synthetic Item","catalogueQuantityInvalid":true,"catalogueQuantity":{"version":1,"source":"search_variation","spinId":"candidate-5","skuId":"sku-5","fields":{"packSize":"500 g"}}}""",
        )
        assertTrue(invalidMarkerWithEvidence.catalogueQuantityInvalid)
        assertEquals("catalogue_quantity_evidence_invalid", invalidMarkerWithEvidence.catalogueQuantityIssue())

        val malformedMarker = projectedCandidate(
            """{"spinId":"candidate-6","skuId":"sku-6","label":"Synthetic Item","catalogueQuantityInvalid":"invalid"}""",
        )
        assertTrue(malformedMarker.catalogueQuantityInvalid)
        assertEquals("catalogue_quantity_evidence_invalid", malformedMarker.catalogueQuantityIssue())

        val duplicateEnvelope = projectedCandidate(
            JsonParser(
                """{"spinId":"candidate-7","skuId":"sku-7","label":"Synthetic Item","catalogueQuantity":{"version":1,"source":"search_variation","spinId":"candidate-7","skuId":"sku-7","fields":{"packSize":"500 g"}},"catalogueQuantity":{"version":1,"source":"search_variation","spinId":"candidate-7","skuId":"sku-7","fields":{"packSize":"1 kg"}}}""",
            ).parse() ?: error("Expected duplicate-key candidate object"),
        )
        assertTrue(duplicateEnvelope.catalogueQuantityInvalid)
        assertEquals("catalogue_quantity_evidence_invalid", duplicateEnvelope.catalogueQuantityIssue())
    }

    @Test
    fun replayCandidateProjectionMatchesProductionRecommendationParser() {
        val candidateJson = """{"spinId":"candidate-parity","skuId":"sku-parity","label":"  Synthetic   Item  ","variant":"500 ml","subtitle":"Chilled drink","catalogueQuantity":{"version":1,"source":"search_variation","spinId":"candidate-parity","skuId":"sku-parity","fields":{"variantName":"500 ml","quantityDescription":"500 millilitres"}}}"""
        val replayCandidate = projectedCandidate(JsonParser(candidateJson).parseStrict())
        val productionCandidate = SwiggyMcpClient.parseRecommendations(
            """{"candidates":[$candidateJson]}""",
        ).candidates.single()

        assertEquals(productionCandidate, replayCandidate)
        assertEquals("Synthetic Item", replayCandidate.label)
        assertEquals("Chilled drink", replayCandidate.subtitle)
        assertEquals("500 ml", replayCandidate.catalogueQuantity?.fields?.variantName)
        assertEquals("500 millilitres", replayCandidate.catalogueQuantity?.fields?.quantityDescription)
    }

    /** Classify the first-pass editor routes on a completed replay. No source text or product
     * names in the output, no reinterpretation of a held row, no write to the input artifact. */
    @Test
    fun diagnoseOriginalV1EditorRoutesWithoutChangingOutcomes() {
        val path = System.getenv(REPLAY_ENV)?.takeIf(String::isNotBlank)
        assumeTrue("Needs completed opt-in V1 coordinator replay", path != null)
        val root = objectAt(JsonParser(File(requireNotNull(path)).readText(Charsets.UTF_8)).parseStrict())
        require(stringAt(root["schema"]) == EXPECTED_SCHEMA)
        val report = objectAt(root["android_coordinator_replay_report"])
        val cases = arrayAt(root["cases"])
        val routes = arrayAt(report["coordinator_routes"])
        require(cases.size == numberAt(root["expected_rows"]) && routes.size == cases.size)
        cases.forEachIndexed { i, value ->
            val row = objectAt(value)
            val route = objectAt(routes[i])
            require(row["case_id"] == route["case_id"])
            if (stringAt(route["route"]) != "editor") return@forEachIndexed
            val source = stringAt(row["instruction"])
            val draft = GroceryIntentResponse.parse(stringAt(row["response_json"]), source).draft
            val check = draft.assessForContextReview()
            val reasons = buildSet {
                check.holds.forEach { add("HARD_" + it.check.name) }
                check.grounding.issues.forEach { add("GROUND_" + it.kind.name) }
                check.preparation?.itemReviewConcerns?.forEach { add("REVIEW_" + it.kind.name) }
                if (uncoveredGroceryIntentSegments(source, draft.items.map { it.sourceText }).isNotEmpty()) add("UNCOVERED")
                if (check.grounding.unevaluatedPropertyRows.isNotEmpty()) add("UNEVALUATED_PROPERTY")
            }
            println("V1_EDITOR_ATTR row=$i reasons=" + reasons.sorted().joinToString("+"))
        }
    }

    @Test
    fun savedRowsReportCoordinatorRoutesAndKeepHardRejections() {
        val replayPath = System.getenv(REPLAY_ENV)?.trim().orEmpty()
        assumeTrue("Set BETA_INTENT_REPLAY_FILE to opt in to this private offline replay", replayPath.isNotEmpty())
        val file = File(replayPath)
        require(file.isFile) { "Replay input file does not exist" }
        val originalArtifact = file.readText(Charsets.UTF_8)
        val root = objectAt(JsonParser(originalArtifact).parseStrict())
        require(root["android_coordinator_replay_report"] == null) {
            "Regenerate replay artifact before rerunning this report"
        }
        require(stringAt(root["schema"]) == EXPECTED_SCHEMA)
        val expectedRows = numberAt(root["expected_rows"]).also { require(it > 0) }
        val cases = arrayAt(root["cases"])
        require(cases.size == expectedRows) { "Expected $expectedRows preserved replay rows" }
        val caseIds = cases.map { stringAt(objectAt(it)["case_id"]) }
        require(caseIds.all(String::isNotBlank) && caseIds.toSet().size == expectedRows) {
            "Replay rows must have unique, nonblank case IDs"
        }

        val diagnostics = mutableListOf<Diagnostic>()
        val coordinatorRouteCounts = sortedMapOf<String, Int>()
        val coordinatorRoutes = mutableListOf<Pair<String, String>>()
        val preparedCases = mutableListOf<PreparedCase>()
        var successfulPreparationCount = 0
        var groundingNeedsReviewCount = 0
        var otherIllegalArgumentFailureCount = 0
        var upstreamUnavailableCount = 0
        cases.forEach { value ->
            val row = objectAt(value)
            val caseId = stringAt(row["case_id"])
            val instruction = stringAt(row["instruction"])
            if (stringAt(row["preparation_status"]) != "ready") {
                diagnostics += Diagnostic(caseId, "offline_preparation_rejected", "offline_preparation_rejected")
                coordinatorRouteCounts["upstream-unavailable"] =
                    (coordinatorRouteCounts["upstream-unavailable"] ?: 0) + 1
                coordinatorRoutes += caseId to "upstream-unavailable"
                upstreamUnavailableCount++
                return@forEach
            }

            var parsedResponse: GroceryIntentResponse? = null
            val parsedAndPrepared = try {
                val response = GroceryIntentResponse.parse(stringAt(row["response_json"]), instruction)
                parsedResponse = response
                response to response.draft.prepareForReview()
            } catch (error: IllegalArgumentException) {
                val category = when (error) {
                    is IntentNeedsReviewException -> "model_or_grounding_hard_rejection"
                    else -> "android_dto_or_preparation_rejected"
                }
                if (error is IntentNeedsReviewException) groundingNeedsReviewCount++
                else otherIllegalArgumentFailureCount++
                val rejectedSources = (error as? IntentNeedsReviewException)?.affectedSourceText?.toSet().orEmpty()
                val rejectedIndices = parsedResponse?.draft?.items.orEmpty().mapIndexedNotNull { index, item ->
                    index.takeIf { item.sourceText in rejectedSources }
                }
                val clarificationIndices = parsedResponse?.draft?.items.orEmpty().mapIndexedNotNull { index, item ->
                    index.takeIf { item.needsClarification }
                }
                diagnostics += Diagnostic(
                    caseId = caseId,
                    category = category,
                    reason = error::class.java.simpleName,
                    rejectedItemIndices = rejectedIndices,
                    clarificationItemIndices = clarificationIndices,
                    modelNeedsClarification = parsedResponse?.draft?.modelNeedsClarification == true,
                )
                // /swiggy/intent parse/preparation failures are surfaced as review-required by the HTTP client.
                coordinatorRouteCounts["editor"] = (coordinatorRouteCounts["editor"] ?: 0) + 1
                coordinatorRoutes += caseId to "editor"
                return@forEach
            }

            val prepared = parsedAndPrepared.second
            successfulPreparationCount++
            val validationMessage = if (prepared.inputRepair == null)
                swiggyMcpItemValidationMessage("", prepared.items) else null
            val route = groceryIntentPreparationRoute(
                inputRepairPresent = prepared.inputRepair != null,
                allowQuickRepair = true,
                recoverySnapshotPresent = prepared.recoverySnapshot != null,
                unresolvedTextPresent = prepared.unresolvedText.isNotEmpty(),
                validationMessagePresent = validationMessage != null,
                itemsEmpty = prepared.items.isEmpty(),
            )
            val routeName = route.name.lowercase().replace('_', '-')
            coordinatorRouteCounts[routeName] = (coordinatorRouteCounts[routeName] ?: 0) + 1
            coordinatorRoutes += caseId to routeName
            preparedCases += PreparedCase(
                caseId = caseId,
                items = prepared.items.map(::PreparedItemSnapshot),
                unresolvedText = prepared.unresolvedText,
                coordinatorRoute = routeName,
            )
            if (route == GroceryIntentPreparationRoute.DISCOVERY) {
                require(validationMessage == null && prepared.items.isNotEmpty()) {
                    "Discovery route must have nonempty validated items"
                }
            }
        }

        val hardRejected = diagnostics.groupingBy { it.category }.eachCount().toSortedMap()
        val coordinatorDiscoveryReady = coordinatorRouteCounts["discovery"] ?: 0
        val coordinatorEditorRequired = coordinatorRouteCounts["editor"] ?: 0
        val coordinatorInputRepairRequired = coordinatorRouteCounts["input-repair"] ?: 0
        val coordinatorEmpty = coordinatorRouteCounts["empty"] ?: 0
        require(coordinatorRouteCounts.values.sum() == expectedRows) {
            "Every preserved replay row must have exactly one route classification"
        }
        require(coordinatorRoutes.map { it.first } == caseIds && preparedCases.size == successfulPreparationCount)
        val report = reportJson(
            total = expectedRows,
            successfulPreparationCount = successfulPreparationCount,
            groundingNeedsReviewCount = groundingNeedsReviewCount,
            otherIllegalArgumentFailureCount = otherIllegalArgumentFailureCount,
            upstreamUnavailableCount = upstreamUnavailableCount,
            coordinatorDiscoveryReady = coordinatorDiscoveryReady,
            coordinatorEditorRequired = coordinatorEditorRequired,
            coordinatorInputRepairRequired = coordinatorInputRepairRequired,
            coordinatorEmpty = coordinatorEmpty,
            coordinatorRouteCounts = coordinatorRouteCounts,
            coordinatorRoutes = coordinatorRoutes,
            hardRejected = hardRejected,
            diagnostics = diagnostics,
            preparedCases = preparedCases,
        )
        val source = originalArtifact.trimEnd()
        require(source.endsWith("}")) { "Replay artifact root must be a JSON object" }
        val updatedArtifact = source.dropLast(1) + ",\"android_coordinator_replay_report\":$report}\n"
        val parentDirectory = file.absoluteFile.parentFile ?: error("Replay artifact has no parent directory")
        val temporary = File.createTempFile("replay-report-", ".tmp", parentDirectory)
        try {
            temporary.writeText(updatedArtifact, Charsets.UTF_8)
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            Files.deleteIfExists(temporary.toPath())
        }

        val failedIds = diagnostics.joinToString(",") { it.caseId }
        println(
            "ANDROID_INTENT_REPLAY total=$expectedRows successful_preparations=$successfulPreparationCount " +
                "grounding_needs_review=$groundingNeedsReviewCount other_illegal_argument=$otherIllegalArgumentFailureCount " +
                "upstream_unavailable=$upstreamUnavailableCount coordinator_discovery_ready=$coordinatorDiscoveryReady " +
                "coordinator_editor_required=$coordinatorEditorRequired " +
                "coordinator_input_repair_required=$coordinatorInputRepairRequired coordinator_empty=$coordinatorEmpty " +
                "hard_rejected=${diagnostics.size} hard_rejected_categories=$hardRejected hardRejectedCaseIds=$failedIds",
        )
        // The live coordinator only starts discovery for a clean nonempty preparation; no synthetic ack bypass.
        assertEquals(
            "Rows not routed to discovery; routes=$coordinatorRouteCounts hardRejected=$hardRejected ids=$failedIds",
            expectedRows,
            coordinatorDiscoveryReady,
        )
    }

    /** Compare current local scope holds with the earlier grounding-only scope set.
     * Aggregate counts only: this is not an old runtime or usable-basket baseline. */
    @Test
    fun v1SourceScopeAuditCountsNewLocalHoldsWithoutPrintingFixtureContent() {
        val paths = System.getenv("BETA_V1_SOURCE_AUDIT_FILES")?.split(';')?.filter(String::isNotBlank).orEmpty()
        assumeTrue("Opt in with BETA_V1_SOURCE_AUDIT_FILES", paths.isNotEmpty())

        var cases = 0
        var upstreamNotReady = 0
        var parseOrPrepareRejected = 0
        var preparedBaskets = 0
        var preparedItems = 0
        var baseScopeHeld = 0
        var newlyScopeHeld = 0
        var newlyScopeHeldBaskets = 0
        var requiresProofButMissing = 0
        val newScopeHoldPositions = mutableListOf<String>()
        val newScopeHoldReasons = mutableListOf<String>()
        val newlyScopeHeldByQuantity = sortedMapOf(
            "default" to 0,
            "count" to 0,
            "weight" to 0,
            "volume" to 0,
        )

        paths.forEachIndexed { fileIndex, path ->
            val root = objectAt(JsonParser(File(path).readText(Charsets.UTF_8)).parseStrict())
            require(stringAt(root["schema"]) == EXPECTED_SCHEMA)
            arrayAt(root["cases"]).forEachIndexed caseLoop@{ caseIndex, value ->
                cases++
                val row = objectAt(value)
                if (stringAt(row["preparation_status"]) != "ready") {
                    upstreamNotReady++
                    return@caseLoop
                }
                val audited = runCatching {
                    val instruction = stringAt(row["instruction"])
                    val response = GroceryIntentResponse.parse(stringAt(row["response_json"]), instruction)
                    val prepared = response.draft.prepareForReview()
                    val baseScope = groceryIntentGrounding(instruction, response.draft.items).unprovenIdentityScope
                    prepared.items to baseScope
                }
                if (audited.isFailure) {
                    parseOrPrepareRejected++
                    return@caseLoop
                }
                val (items, baseScope) = audited.getOrThrow()
                preparedBaskets++
                preparedItems += items.size
                var basketHasNewScopeHold = false
                items.forEachIndexed { itemIndex, item ->
                    if (item.rawText in baseScope) baseScopeHeld++
                    if (item.requiresIntentQuantityProof && item.intentQuantityProvenance == null) {
                        requiresProofButMissing++
                    }
                    if (item.unprovenIdentityScope && item.rawText !in baseScope) {
                        newlyScopeHeld++
                        // Numeric positions identify fixture rows for local
                        // inspection without logging grocery text or names.
                        newScopeHoldPositions += "$fileIndex/$caseIndex/$itemIndex"
                        fun tokens(text: String) = equivalentGroceryIntentIdentityTokens(
                            groceryIntentFragmentIdentityTokens(text))
                        val sourceRows = com.example.beta.automation.InstructionParser.parse(item.rawText)
                        val missingPositive = sourceRows.flatMap { tokens(it.query) }.toSet() - tokens(item.query)
                        val missingNegative = sourceRows.flatMap { tokens(it.avoidPhrases.joinToString(" ")) }
                            .toSet() - tokens(item.avoidPhrases.joinToString(" "))
                        // Fixed diagnostic classes only. Never emit an unmatched
                        // token: it could contain private product or brand data.
                        val classes = linkedMapOf(
                            "genitive" to setOf("ka", "ki", "ke"),
                            "request" to setOf("chahiye", "chaahiye", "chahie", "chaiye", "le", "aana", "aao", "please"),
                            "article" to setOf("a", "an"),
                            "qualitative_size" to setOf("small", "medium", "large", "big"),
                            "unproved_amount_particle" to setOf("bhar"),
                        )
                        val categories = classes.mapNotNull { (name, words) ->
                            name.takeIf { missingPositive.intersect(words).isNotEmpty() }
                        }
                        val unknown = missingPositive - classes.values.flatten().toSet()
                        newScopeHoldReasons += "$fileIndex/$caseIndex/$itemIndex:" +
                            "classes=$categories,otherPositive=${unknown.size},negative=${missingNegative.size}"
                        basketHasNewScopeHold = true
                        val quantityKey = when (item.quantity) {
                            com.example.beta.automation.Quantity.Default -> "default"
                            is com.example.beta.automation.Quantity.Count -> "count"
                            is com.example.beta.automation.Quantity.Weight -> "weight"
                            is com.example.beta.automation.Quantity.Volume -> "volume"
                        }
                        newlyScopeHeldByQuantity[quantityKey] = newlyScopeHeldByQuantity.getValue(quantityKey) + 1
                    }
                }
                if (basketHasNewScopeHold) newlyScopeHeldBaskets++
            }
        }

        println(
            "v1_source_scope_audit cases=$cases upstreamNotReady=$upstreamNotReady " +
                "parseOrPrepareRejected=$parseOrPrepareRejected preparedBaskets=$preparedBaskets " +
                "preparedItems=$preparedItems baseScopeHeld=$baseScopeHeld newlyScopeHeld=$newlyScopeHeld " +
                "newlyScopeHeldBaskets=$newlyScopeHeldBaskets requiresProofButMissing=$requiresProofButMissing " +
                "newlyScopeHeldByQuantity=$newlyScopeHeldByQuantity " +
                "newScopeHoldPositions=$newScopeHoldPositions newScopeHoldReasons=$newScopeHoldReasons",
        )
        assertEquals(cases, upstreamNotReady + parseOrPrepareRejected + preparedBaskets)
        assertEquals(newlyScopeHeld, newlyScopeHeldByQuantity.values.sum())
        assertTrue(newlyScopeHeldBaskets <= preparedBaskets)
        assertTrue(baseScopeHeld <= preparedItems)
        assertTrue(newlyScopeHeld <= preparedItems)
        assertTrue(requiresProofButMissing <= preparedItems)
    }

    private data class Diagnostic(
        val caseId: String,
        val category: String,
        val reason: String,
        val rejectedItemIndices: List<Int> = emptyList(),
        val clarificationItemIndices: List<Int> = emptyList(),
        val modelNeedsClarification: Boolean = false,
    )

    private data class PreparedCase(
        val caseId: String,
        val items: List<PreparedItemSnapshot>,
        val unresolvedText: List<String>,
        val coordinatorRoute: String,
    )

    private data class PreparedItemSnapshot(val item: com.example.beta.automation.ParsedItem)

    private fun projectedCandidate(value: JsonValue): SwiggyMcpClient.RecommendationCandidate {
        val candidate = value as? JsonValue.Obj ?: error("Expected projected candidate object")
        val members = candidate.members
        val parsed = SwiggyMcpClient.parseRecommendationsValue(
            JsonValue.Obj(mapOf("candidates" to JsonValue.Arr(listOf(candidate)))),
        ).candidates.singleOrNull() ?: error("Production parser rejected projected candidate")
        val explicitInvalid = candidate.duplicateKeys.contains("catalogueQuantityInvalid") || when (val marker = members["catalogueQuantityInvalid"]) {
            null -> false
            is JsonValue.Bool -> marker.value
            else -> true
        }
        return parsed.copy(catalogueQuantityInvalid = parsed.catalogueQuantityInvalid || explicitInvalid)
    }

    private fun projectedCandidate(json: String): SwiggyMcpClient.RecommendationCandidate =
        projectedCandidate(JsonParser(json).parseStrict())

    private fun objectAt(value: JsonValue?): Map<String, JsonValue> =
        (value as? JsonValue.Obj)?.members ?: error("Expected JSON object")

    private fun arrayAt(value: JsonValue?): List<JsonValue> =
        (value as? JsonValue.Arr)?.items ?: error("Expected JSON array")

    private fun stringAt(value: JsonValue?): String =
        (value as? JsonValue.Str)?.value ?: error("Expected JSON string")

    private fun numberAt(value: JsonValue?): Int =
        (value as? JsonValue.Num)?.raw?.toIntOrNull() ?: error("Expected integer JSON number")

    private fun closedHoldBucket(reason: String): String = when (reason) {
        "catalogue_evidence_not_proven", "catalogue_piece_contents_not_proven", "source_retail_identity_not_proven",
        "source_contents_not_proven", "source_pieces_not_proven", "retail_container_not_proven",
        "retail_count_source_not_proven", "quantity_not_proven", "packet_offer_source_not_proven",
        "packet_offer_identity_not_proven" -> "held_catalogue_or_source_proof"
        "generic_wrapper_not_proven", "generic_wrapper_offer_not_proven", "generic_wrapper_identity_not_proven",
        "composite_retail_source_not_proven", "composite_named_unit_not_proven", "composite_retail_offer_not_proven",
        "composite_retail_offer_mismatch", "packet_offer_contents_not_proven", "default_bundle_not_proven",
        "bundle_not_proven", "retail_offer_not_proven" -> "held_physical_or_package"
        else -> "held_other"
    }

    private fun reportJson(
        total: Int,
        successfulPreparationCount: Int,
        groundingNeedsReviewCount: Int,
        otherIllegalArgumentFailureCount: Int,
        upstreamUnavailableCount: Int,
        coordinatorDiscoveryReady: Int,
        coordinatorEditorRequired: Int,
        coordinatorInputRepairRequired: Int,
        coordinatorEmpty: Int,
        coordinatorRouteCounts: Map<String, Int>,
        coordinatorRoutes: List<Pair<String, String>>,
        hardRejected: Map<String, Int>,
        diagnostics: List<Diagnostic>,
        preparedCases: List<PreparedCase>,
    ): String = "{" +
        "\"total\":$total," +
        "\"replay_scope\":\"saved_v1_envelope_replay; upstream-unavailable is fixture state, not an observed UI route\"," +
        "\"successful_preparations\":$successfulPreparationCount," +
        "\"grounding_needs_review\":$groundingNeedsReviewCount," +
        "\"other_illegal_argument_failures\":$otherIllegalArgumentFailureCount," +
        "\"upstream_unavailable\":$upstreamUnavailableCount," +
        "\"coordinator_discovery_ready\":$coordinatorDiscoveryReady," +
        "\"coordinator_editor_required\":$coordinatorEditorRequired," +
        "\"coordinator_input_repair_required\":$coordinatorInputRepairRequired," +
        "\"coordinator_empty\":$coordinatorEmpty," +
        "\"coordinator_route_counts\":${countMapJson(coordinatorRouteCounts)}," +
        "\"coordinator_routes\":[" + coordinatorRoutes.joinToString(",") { (caseId, route) ->
            "{\"case_id\":${quote(caseId)},\"route\":${quote(route)}}"
        } + "]," +
        "\"hard_rejected\":${countMapJson(hardRejected)}," +
        "\"failures\":[" + diagnostics.joinToString(",") { item ->
            "{\"case_id\":${quote(item.caseId)},\"category\":${quote(item.category)},\"reason\":${quote(item.reason)}," +
                "\"rejected_item_indices\":${intArrayJson(item.rejectedItemIndices)}," +
                "\"clarification_item_indices\":${intArrayJson(item.clarificationItemIndices)}," +
                "\"model_needs_clarification\":${item.modelNeedsClarification}}"
        } + "]," +
        "\"prepared_cases\":[" + preparedCases.joinToString(",") { prepared ->
            "{\"case_id\":${quote(prepared.caseId)}," +
                "\"coordinator_route\":${quote(prepared.coordinatorRoute)}," +
                "\"unresolved_text\":${stringArrayJson(prepared.unresolvedText)}," +
                "\"items\":[" + prepared.items.joinToString(",") { snapshot -> preparedItemJson(snapshot.item) } + "]}"
        } + "]}"

    private fun preparedItemJson(item: com.example.beta.automation.ParsedItem): String {
        val (quantityKind, quantityValue) = when (val quantity = item.quantity) {
            is com.example.beta.automation.Quantity.Count -> "count" to quantity.n
            is com.example.beta.automation.Quantity.Weight -> "weight_grams" to quantity.grams
            is com.example.beta.automation.Quantity.Volume -> "volume_ml" to quantity.ml
            com.example.beta.automation.Quantity.Default -> "default" to null
        }
        return "{" +
            "\"source_text\":${quote(item.rawText)}," +
            "\"raw_text\":${quote(item.rawText)}," +
            "\"query\":${quote(item.query)}," +
            "\"strict_match_phrase\":${nullableStringJson(item.strictMatchPhrase)}," +
            "\"avoid_phrases\":${stringArrayJson(item.avoidPhrases)}," +
            "\"quantity_kind\":${quote(quantityKind)}," +
            "\"quantity_value\":${quantityValue ?: "null"}," +
            "\"retail_pack_count\":${item.retailPackCount}," +
            "\"logical_piece_count\":${item.logicalPieceCount}," +
            "\"requires_intent_quantity_proof\":${item.requiresIntentQuantityProof}" +
            "}"
    }

    private fun countMapJson(counts: Map<String, Int>): String =
        "{" + counts.entries.joinToString(",") { "${quote(it.key)}:${it.value}" } + "}"

    private fun intArrayJson(values: List<Int>): String = "[" + values.joinToString(",") + "]"

    private fun stringArrayJson(values: List<String>): String = "[" + values.joinToString(",") { quote(it) } + "]"

    private fun nullableStringJson(value: String?): String = value?.let(::quote) ?: "null"

    private fun quote(value: String): String = buildString {
        append('"')
        value.forEach { char ->
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char.code < 0x20) append("\\u%04x".format(char.code)) else append(char)
            }
        }
        append('"')
    }

    private companion object {
        const val REPLAY_ENV = "BETA_INTENT_REPLAY_FILE"
        const val EXPECTED_SCHEMA = "beta-android-intent-replay-v1"
        const val PACKAGE_EVIDENCE_QUERY_SET = "package-evidence"
        const val PACKAGE_EVIDENCE_QUERY_PURPOSE =
            "fixed package-evidence retrieval controls; not exact generated queries, recorded orders or whole baskets; " +
                "ordinary strict backend ranking before history; history not evaluated; not quantity/action eligibility"
        val PACKAGE_EVIDENCE_QUERIES = listOf("milk tetra pack", "eggs", "apple")
        val PROJECTED_CANDIDATE_FIELDS = setOf(
            "spinId", "skuId", "name", "label", "variant", "subtitle", "sources", "occurrences",
            "catalogueQuantity", "catalogueQuantityInvalid",
        )
    }
}
