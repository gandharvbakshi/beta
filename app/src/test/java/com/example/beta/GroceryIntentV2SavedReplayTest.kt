package com.example.beta

import java.io.File
import java.math.BigDecimal
import com.example.beta.automation.IntentCartQuantityMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Private offline v2 replay. Reused development examples are not a fresh holdout or accuracy estimate. */
class GroceryIntentV2SavedReplayTest {
    // Shape-only fixture conversion; live replay always uses prepareForReview.
    private fun GroceryIntentReviewV2Item.toParsedItem() = GroceryIntentItem(
        name, quantity, quantityUnit, packValue, packUnit,
        (required + listOfNotNull(packaging)).distinct(), excluded, sourceText, needsClarification,
    ).toParsedItem()
    @Test
    fun appItemValidationReasonsAreClosedAndNeverEchoValidationText() {
        val messages = listOf(
            "One product appears with different quantities or preferences. Please combine it into one clear line; nothing was changed." to "duplicate-query",
            "Swiggy supports up to quantity 20 per item. Please reduce the quantity for TOP_SECRET_PRODUCT; nothing was changed." to "invalid-count",
            "Swiggy supports quantity 1 to 20 per item, including repeated items. Please reduce the quantity; nothing was changed." to "invalid-count",
            "Please write the quantity using digits, for example 2 milk or 500 g rice. Beta could not safely understand a quantity; nothing was changed." to "unresolved-quantity",
            "Swiggy supports up to ${MAX_SWIGGY_MCP_ITEMS} items in one Beta cart run. Please split this list so nothing is skipped." to "too-many-items",
            "Please use a positive quantity, or remove that item from your list. Nothing was changed." to "nonpositive-quantity",
        )
        messages.forEach { (message, expected) ->
            val reason = safeAppItemValidationReason(message)
            assertEquals(expected, reason)
            assertTrue("reason must be a closed category", reason.matches(Regex("[a-z-]+")))
            assertTrue("reason must not reveal input", "TOP_SECRET_PRODUCT" !in reason)
        }

        val privateLookingUnknown = "Unexpected validation for TOP_SECRET_PRODUCT at 12 Main Street"
        assertEquals("item_validation_rejected", safeAppItemValidationReason(privateLookingUnknown))
    }

    @Test
    fun savedV2RowsReportReviewAndGateOutcomesWithoutLosingTheDenominator() {
        val replayPath = System.getenv(REPLAY_ENV)?.trim().orEmpty()
        assumeTrue("Set BETA_INTENT_V2_REPLAY_FILE to opt in to this private offline replay", replayPath.isNotEmpty())
        val file = File(replayPath)
        require(file.isFile) { "Replay input file does not exist" }
        val root = objectAt(JsonParser(file.readText(Charsets.UTF_8)).parseStrict())
        require(stringAt(root["schema"]) == EXPECTED_SCHEMA)
        val expectedRows = numberAt(root["expected_rows"]).also { require(it > 0) }
        val cases = arrayAt(root["cases"])
        require(cases.size == expectedRows) { "Expected $expectedRows preserved replay rows" }
        val caseIds = cases.map { stringAt(objectAt(it)["case_id"]) }
        require(caseIds.all(String::isNotBlank) && caseIds.toSet().size == expectedRows) {
            "Replay rows must have unique, nonblank case IDs"
        }
        val allowProductOperations = productOperationsCapability(root["product_operations_capability"])
        var activeReplayReview: GroceryIntentReviewV2? = null
        var activeOperationAccounting: OperationReplayAccounting? = null
        val semantics = GroceryIntentReplaySemantics(caseIds,
            GroceryIntentReplaySemantics.enabled(System.getenv(GroceryIntentReplaySemantics.ENV)),
            serializePreparation = { preparation, rawSources ->
                operationAwarePreparationSnapshot(preparation, rawSources, activeReplayReview, activeOperationAccounting)
            })
        require(root["android_v2_replay_report"] == null) { "Regenerate replay artifact before rerunning this report" }
        val allowPropertyObligations = when (val capability = root["property_obligations_capability"]) {
            null -> false
            is JsonValue.Bool -> capability.value
            else -> error("property_obligations_capability must be a boolean")
        }
        val allowIngredientPredicates = when (val capability = root["ingredient_predicates_capability"]) {
            null -> false
            is JsonValue.Bool -> capability.value
            else -> error("ingredient_predicates_capability must be a boolean")
        }
        val allowTypedIngredientPredicates = when (val capability = root["typed_ingredient_predicates_capability"]) {
            null -> false
            is JsonValue.Bool -> capability.value
            else -> error("typed_ingredient_predicates_capability must be a boolean")
        }
        require(!allowIngredientPredicates || allowPropertyObligations)
        require(!allowTypedIngredientPredicates || (allowIngredientPredicates && allowPropertyObligations))

        val summary = objectAt(root["preparation_summary"])
        val transportOk = numberAt(summary["transport_ok"])
        val backendReviewValid = numberAt(summary["backend_review_valid"])
        val sourceItems = numberAt(summary["source_items"])
        val backendReadyRows = numberAt(summary["backend_ready_rows"])
        val backendBlockedRows = numberAt(summary["backend_blocked_rows"])
        val diagnostics = mutableListOf<Diagnostic>()
        var transportReviewValid = 0
        var backendRejected = 0
        var allItemsReady = 0
        var partialBaskets = 0
        var allBlockedBaskets = 0
        var dtoRejected = 0
        var clientReadyRows = 0
        var incrementPreparedRows = 0
        var clientBlockedRows = 0
        var unpreparedRowsWithoutLocalGroundingIssue = 0
        var packagingOnlyRejections = 0
        var uncoveredSegments = 0
        var acknowledgementNeeded = 0
        var fulfillmentReviewNeeded = 0
        var unsafeGateFailures = 0
        var inputRepairProposals = 0
        var inputRepairRejected = 0
        var unresolvedAmountRoleRows = 0
        var unresolvedAmountRolePreparedRows = 0
        var unresolvedPackOnlyBackendRows = 0
        val unresolvedAmountRoleDiagnostics = mutableListOf<AmountRoleDiagnostic>()
        val groundingIssueCounts = sortedMapOf<String, Int>()

        cases.forEach { caseValue ->
            val row = objectAt(caseValue)
            val caseId = stringAt(row["case_id"])
            var parsedResponse: GroceryIntentReviewV2Response? = null
            try {
                val instruction = stringAt(row["instruction"])
                if (stringAt(row["preparation_status"]) != "ready") {
                    backendRejected++
                    semantics.backendRejected(caseId)
                    diagnostics += Diagnostic(caseId, "backend_review_rejected", safeReason(row["preparation_reason"]))
                    return@forEach
                }
                val response = GroceryIntentReviewV2Response.parse(stringAt(row["response_json"]), instruction)
                if (response.inputRepair != null) inputRepairProposals++
                if (response.inputRepairRejected) inputRepairRejected++
                parsedResponse = response
                val review = response.draft
                requireProductOperationsNegotiated(allowProductOperations, review.operations)
                activeReplayReview = review
                val prepared = review.prepareForReview(allowPropertyObligations = allowPropertyObligations,
                    allowIngredientPredicates = allowIngredientPredicates,
                    allowTypedIngredientPredicates = allowTypedIngredientPredicates)
                val propertyPreparation = if (allowPropertyObligations) review.provenPropertyPreparation(
                    allowIngredientPredicates, allowTypedIngredientPredicates) else null
                semantics.propertyObligations(caseId, propertyPreparation?.properties)
                val diagnosticReview = propertyPreparation?.review ?: review
                val properties = propertyPreparation?.properties.orEmpty()
                val amountRoleRows = buildUnresolvedAmountRoleDiagnostics(
                    caseId = caseId,
                    unresolvedRows = diagnosticReview.readyRows
                        .filter { it.amountRoleStatus == "unresolved" }
                        .map { it.rowIndex to it.item.sourceText },
                    packOnlyRowIndices = diagnosticReview.readyRows
                        .filter { it.amountRoleStatus == "unresolved" && it.quantityOrigin == "not_stated" && it.item.packValue != null }
                        .map { it.rowIndex }.toSet(),
                    convertedSourceTexts = prepared.items.map { it.rawText },
                )
                unresolvedAmountRoleRows += amountRoleRows.size
                unresolvedAmountRolePreparedRows += amountRoleRows.count { it.prepared }
                // This is a backend-shape diagnostic only, not a semantic error or safety claim.
                unresolvedPackOnlyBackendRows += amountRoleRows.count { it.packOnly }
                unresolvedAmountRoleDiagnostics += amountRoleRows
                val groupByMember = diagnosticReview.groups.flatMap { group -> group.memberIndices.map { it to group } }.toMap()
                val allPrimarySources = diagnosticReview.readyRows.map { it.rowIndex to it.evidence.primary.text } +
                    diagnosticReview.blockedRows.mapNotNull { blocked -> blocked.source?.let { blocked.rowIndex to it.text } }
                // Local diagnostics must receive the same independently proved
                // item edges as preparation; an empty neighbour/context list
                // otherwise falsely labels a valid non-final row as cropped.
                fun span(quote: GroceryIntentReviewV2Quote) = GroceryIntentCoverageSpan(quote.startUtf16, quote.endUtf16)
                val primarySpans = diagnosticReview.readyRows.map { span(it.evidence.primary) } +
                    diagnosticReview.blockedRows.mapNotNull { it.source?.let(::span) }
                val quantified = diagnosticReview.groups.flatMap { group ->
                    group.members.filter { it.value != null }.map { it.rowIndex }
                }.toSet()
                val quantitySafeRows = diagnosticReview.readyRows.filter { readyRow ->
                    readyRow.numericOwnershipIssue() == null && readyRow.quantityOmissionIssue() == null &&
                        (readyRow.rowIndex in quantified || readyRow.localQuantityEvidence() != null ||
                            (readyRow.item.quantity == null && (listOf(readyRow.evidence.primary.text) +
                                readyRow.evidence.supporting.map { it.quote.text }).none { intentV2HasCorrectionCue(it) }))
                }
                val diagnosticBoundaries = quantitySafeRows.filter { it.item.quantity != null && !it.item.needsClarification }
                    .map { it.evidence.primary }
                val cartPrefix = if (diagnosticReview.blockedRows.none { it.source == null })
                    groceryIntentCartRequestPrefix(instruction, primarySpans,
                        quantitySafeRows.map { span(it.evidence.primary) },
                        quantitySafeRows.filter { it.item.quantity == null && it.rowIndex !in quantified }
                            .map { span(it.evidence.primary) }) else null
                val diagnosticContext = neutralGroceryIntentContextSpans(instruction, primarySpans) + listOfNotNull(cartPrefix)
                clientReadyRows += prepared.items.size
                incrementPreparedRows += prepared.items.count { it.cartQuantityMode == IntentCartQuantityMode.INCREMENT }
                // A ready count is not enough: additive action must be owned by
                // the unchanged source and must not silently become a total.
                prepared.items.forEach { item ->
                    val proof = item.intentQuantityProvenance
                    val additive = proof?.local?.let(::groceryIntentAdditiveCountPrefixRange) != null
                    if ((item.cartQuantityMode == IntentCartQuantityMode.INCREMENT) != additive ||
                        proof?.cartQuantityMode != item.cartQuantityMode) unsafeGateFailures++
                }
                val rowIssues = diagnosticReview.readyRows.mapNotNull { readyRow ->
                    readyRow.groundingIssue(groupByMember[readyRow.rowIndex], allPrimarySources, instruction,
                        properties.filter { readyRow.rowIndex in it.memberIndices }, diagnosticContext, diagnosticBoundaries)?.let { issue ->
                        groundingIssueCounts[issue] = (groundingIssueCounts[issue] ?: 0) + 1
                        Triple(readyRow.rowIndex, issue, readyRow)
                    }
                }
                val packagingOnlyRows = rowIssues.filter { (_, _, readyRow) ->
                    readyRow.item.packaging != null &&
                        readyRow.copy(item = readyRow.item.copy(packaging = null))
                            .groundingIssue(groupByMember[readyRow.rowIndex], allPrimarySources, instruction,
                                properties.filter { readyRow.rowIndex in it.memberIndices }, diagnosticContext, diagnosticBoundaries) == null
                }.map { it.first }
                val validationMessage = swiggyMcpItemValidationMessage("", prepared.items)
                val operationAccounting = buildOperationReplayAccounting(
                    review, prepared, rowIssues.map { it.first }.toSet(),
                    itemValidationAccepted = validationMessage == null,
                )
                activeOperationAccounting = operationAccounting
                packagingOnlyRejections += packagingOnlyRows.size
                val convertedSourceTexts = prepared.items.map { it.rawText }
                // Counts absent prepared rows despite no LOCAL groundingIssue; this can reflect
                // whole-list correction/category/group exclusion, not measured conversion exceptions.
                val rowUnpreparedIndicesWithoutLocalGroundingIssue = diagnosticReview.readyRows.filter { readyRow ->
                    readyRow.groundingIssue(groupByMember[readyRow.rowIndex], allPrimarySources, instruction,
                        properties.filter { readyRow.rowIndex in it.memberIndices }, diagnosticContext, diagnosticBoundaries) == null && convertedSourceTexts.none { raw ->
                        raw == readyRow.item.sourceText || raw.startsWith(readyRow.item.sourceText + "\n")
                    }
                }.map { it.rowIndex }.filterNot { it in operationAccounting.verifiedTargetRows }
                unpreparedRowsWithoutLocalGroundingIssue += rowUnpreparedIndicesWithoutLocalGroundingIssue.size
                val blockedIndices = (rowIssues.map { it.first } + rowUnpreparedIndicesWithoutLocalGroundingIssue).distinct().sorted()
                clientBlockedRows += (diagnosticReview.readyRows.size - prepared.items.size -
                    operationAccounting.verifiedTargetRows.size).coerceAtLeast(0)
                uncoveredSegments += prepared.unresolvedText.size
                semantics.prepared(caseId, prepared, review.readyRows.map { it.rowIndex to it.evidence.primary.text })
                val needsAck = prepared.unresolvedText.isNotEmpty() || prepared.excludedText.isNotEmpty() ||
                    prepared.fulfillmentConstraints.isNotEmpty()
                if (needsAck) acknowledgementNeeded++
                if (prepared.fulfillmentConstraints.isNotEmpty()) fulfillmentReviewNeeded++

                semantics.itemValidation(caseId, accepted = validationMessage == null)
                if (validationMessage != null) {
                    dtoRejected++
                    diagnostics += Diagnostic(
                        caseId, "app_item_validation_rejected", safeAppItemValidationReason(validationMessage),
                        backendReadyRows = diagnosticReview.readyRows.size,
                        backendBlockedRows = diagnosticReview.blockedRows.size,
                        clientBlockedRowIndices = blockedIndices,
                        groundingRejections = rowIssues.map { (index, reason, _) -> RowIssue(index, reason) },
                        unpreparedRowIndicesWithoutLocalGroundingIssue = rowUnpreparedIndicesWithoutLocalGroundingIssue,
                        packagingOnlyRowIndices = packagingOnlyRows,
                        uncoveredSegmentCount = prepared.unresolvedText.size,
                        uncoveredText = prepared.unresolvedText,
                    )
                    return@forEach
                }

                transportReviewValid++
                val gate = GroceryIntentReviewGate()
                gate.prepare(prepared.unresolvedText, prepared.excludedText, prepared.sharedGroupNotes,
                    prepared.fulfillmentConstraints)
                if (needsAck && gate.canApply()) unsafeGateFailures++
                if (prepared.unresolvedText.isNotEmpty() || prepared.fulfillmentConstraints.isNotEmpty()) gate.acknowledge(true)
                if (prepared.excludedText.isNotEmpty()) gate.confirmExclusions()
                if (!gate.canApply()) unsafeGateFailures++

                val basketAllReady =
                    review.blockedRows.isEmpty() &&
                        review.sourceItemCount > 0 &&
                        operationAccounting.complete &&
                        prepared.items.size + operationAccounting.verifiedTargetRows.size == review.sourceItemCount &&
                        prepared.excludedText.isEmpty() &&
                        prepared.unresolvedText.isEmpty()
                assertTrue("Whole-basket preparation must agree with row diagnostics", !basketAllReady || blockedIndices.isEmpty())
                when {
                    basketAllReady -> allItemsReady++
                    prepared.items.isEmpty() -> allBlockedBaskets++
                    prepared.items.isNotEmpty() -> partialBaskets++
                }
                if (blockedIndices.isNotEmpty() || prepared.excludedText.isNotEmpty() || prepared.unresolvedText.isNotEmpty()) {
                    diagnostics += Diagnostic(
                        caseId, "review_partial_or_blocked", "combined_review_required",
                        backendReadyRows = review.readyRows.size,
                        backendBlockedRows = review.blockedRows.size,
                        clientBlockedRowIndices = blockedIndices,
                        groundingRejections = rowIssues.map { (index, reason, _) -> RowIssue(index, reason) },
                        unpreparedRowIndicesWithoutLocalGroundingIssue = rowUnpreparedIndicesWithoutLocalGroundingIssue,
                        packagingOnlyRowIndices = packagingOnlyRows,
                        uncoveredSegmentCount = prepared.unresolvedText.size,
                        uncoveredText = prepared.unresolvedText,
                    )
                }
            } catch (error: Throwable) {
                semantics.failed(caseId)
                dtoRejected++
                val response = parsedResponse
                diagnostics += Diagnostic(
                    caseId = caseId,
                    category = "android_v2_dto_or_preparation_rejected",
                    reason = error::class.java.simpleName,
                    backendReadyRows = response?.draft?.readyRows?.size ?: 0,
                    backendBlockedRows = response?.draft?.blockedRows?.size ?: 0,
                )
            }
        }

        val categoryTotal = backendRejected + dtoRejected + allItemsReady + partialBaskets + allBlockedBaskets

        val report = reportJson(
            total = expectedRows,
            productOperationsCapability = allowProductOperations,
            transportOk = transportOk,
            backendReviewValid = backendReviewValid,
            transportReviewValid = transportReviewValid,
            allItemsReady = allItemsReady,
            partialBaskets = partialBaskets,
            allBlockedBaskets = allBlockedBaskets,
            dtoRejected = dtoRejected,
            sourceItems = sourceItems,
            backendReadyRows = backendReadyRows,
            backendBlockedRows = backendBlockedRows,
            clientReadyRows = clientReadyRows,
            incrementPreparedRows = incrementPreparedRows,
            clientBlockedRows = clientBlockedRows,
            unpreparedRowsWithoutLocalGroundingIssue = unpreparedRowsWithoutLocalGroundingIssue,
            packagingOnlyRejections = packagingOnlyRejections,
            uncoveredSegments = uncoveredSegments,
            acknowledgementNeeded = acknowledgementNeeded,
            fulfillmentReviewNeeded = fulfillmentReviewNeeded,
            unsafeGateFailures = unsafeGateFailures,
            inputRepairProposals = inputRepairProposals,
            inputRepairRejected = inputRepairRejected,
            unresolvedAmountRoleRows = unresolvedAmountRoleRows,
            unresolvedAmountRolePreparedRows = unresolvedAmountRolePreparedRows,
            unresolvedPackOnlyBackendRows = unresolvedPackOnlyBackendRows,
            unresolvedAmountRoleDiagnostics = unresolvedAmountRoleDiagnostics,
            backendRejected = backendRejected,
            categoryTotal = categoryTotal,
            groundingIssueCounts = groundingIssueCounts,
            diagnostics = diagnostics,
            preparationSnapshotsField = semantics.reportFieldJson(),
        )
        val source = file.readText(Charsets.UTF_8).trimEnd()
        require(source.endsWith("}")) { "Replay artifact root must be a JSON object" }
        file.writeText(source.dropLast(1) + ",\"android_v2_replay_report\":$report}\n", Charsets.UTF_8)

        println(
            "ANDROID_V2_INTENT_REPLAY total=$expectedRows transport_ok=$transportOk " +
                "backend_review_valid=$backendReviewValid transport_review_valid=$transportReviewValid " +
                "all_items_ready=$allItemsReady partial_baskets=$partialBaskets all_blocked=$allBlockedBaskets " +
                "dto_rejected=$dtoRejected source_items=$sourceItems backend_ready_rows=$backendReadyRows " +
                "backend_blocked_rows=$backendBlockedRows client_ready_rows=$clientReadyRows " +
                "client_blocked_rows=$clientBlockedRows packaging_only_rejections=$packagingOnlyRejections " +
                "uncovered_segments=$uncoveredSegments acknowledgement_needed=$acknowledgementNeeded " +
                "fulfillment_review_needed=$fulfillmentReviewNeeded " +
                "unsafe_gate_failures=$unsafeGateFailures",
        )
        // This only verifies accounting and safe gating; it is not a semantic or accuracy threshold.
        assertEquals("Replay denominator changed", expectedRows, cases.size)
        assertEquals("Replay basket categories must account for every row", expectedRows, categoryTotal)
        assertEquals("The combined-review gate allowed an unsafe bypass", 0, unsafeGateFailures)
    }

    private data class RowIssue(val rowIndex: Int, val reason: String)

    private data class AmountRoleDiagnostic(val caseId: String, val rowIndex: Int, val prepared: Boolean, val packOnly: Boolean)

    private fun buildUnresolvedAmountRoleDiagnostics(
        caseId: String,
        unresolvedRows: List<Pair<Int, String>>,
        packOnlyRowIndices: Set<Int>,
        convertedSourceTexts: List<String>,
    ): List<AmountRoleDiagnostic> = unresolvedRows.map { (rowIndex, sourceText) ->
        AmountRoleDiagnostic(
            caseId = caseId,
            rowIndex = rowIndex,
            prepared = convertedSourceTexts.any { raw -> raw == sourceText || raw.startsWith(sourceText + "\n") },
            packOnly = rowIndex in packOnlyRowIndices,
        )
    }

    private fun amountRoleDiagnosticsJson(rows: List<AmountRoleDiagnostic>): String =
        "[" + rows.joinToString(",") { row ->
            "{\"case_id\":${quote(row.caseId)},\"row_index\":${row.rowIndex}," +
                "\"prepared\":${row.prepared},\"backend_pack_only\":${row.packOnly}}"
        } + "]"

    @Test
    fun unresolvedAmountRoleDiagnosticsCountAndSerializeOnlyCaseAndRowMetadata() {
        val empty = buildUnresolvedAmountRoleDiagnostics("case-empty", emptyList(), emptySet(), emptyList())
        assertEquals(0, empty.size)

        val rows = buildUnresolvedAmountRoleDiagnostics(
            caseId = "case-safe-id",
            unresolvedRows = listOf(
                4 to "TOP_SECRET_PRODUCT",
                9 to "PRIVATE_ITEM\nmore text",
                12 to "PRIVATE_OTHER",
            ),
            packOnlyRowIndices = setOf(9),
            convertedSourceTexts = listOf(
                "TOP_SECRET_PRODUCT",
                "PRIVATE_ITEM\nmore text\nadditional modifier",
                "PRIVATE_OTHER_tail",
            ),
        )
        assertEquals(3, rows.size)
        assertEquals(listOf(4, 9, 12), rows.map { it.rowIndex })
        assertEquals(listOf(true, true, false), rows.map { it.prepared })
        assertEquals(listOf(false, true, false), rows.map { it.packOnly })
        val json = amountRoleDiagnosticsJson(rows)
        val serializedRows = arrayAt(JsonParser(json).parseStrict()).map(::objectAt)
        assertEquals(3, serializedRows.size)
        serializedRows.forEach { entry ->
            assertEquals(setOf("case_id", "row_index", "prepared", "backend_pack_only"), entry.keys)
            assertEquals("case-safe-id", stringAt(entry["case_id"]))
        }
        assertEquals(listOf(4, 9, 12), serializedRows.map { numberAt(it["row_index"]) })
        assertEquals(listOf(true, true, false), serializedRows.map { (it["prepared"] as JsonValue.Bool).value })
        assertEquals(listOf(false, true, false), serializedRows.map { (it["backend_pack_only"] as JsonValue.Bool).value })
        assertTrue("serialized diagnostic must not contain source text", "TOP_SECRET_PRODUCT" !in json)
        assertTrue("serialized diagnostic must not contain source text", "PRIVATE_ITEM" !in json)
        assertTrue("serialized diagnostic must not contain source text", "PRIVATE_OTHER" !in json)
    }

    @Test
    fun replacementReceiptCanCoverASupersededPreparedRowWithoutChangingTheSourceDenominator() {
        val instruction = "one milk; replace milk with one oat milk"
        val oldItem = replayItem("one milk", "milk")
        val newItem = replayItem("one oat milk", "oat milk")
        val operations = compileGroceryIntentProductReplacements(instruction, listOf(oldItem, newItem))
        assertEquals(1, operations.size)
        val review = replayReview(instruction, listOf(oldItem, newItem), operations)
        val preparation = GroceryIntentPreparation(
            items = listOf(newItem.toParsedItem()),
            unresolvedText = emptyList(),
            excludedText = emptyList(),
        )
        val accounting = buildOperationReplayAccounting(review, preparation, emptySet())
        assertEquals(2, review.sourceItemCount)
        assertEquals(1, preparation.items.size)
        assertEquals(setOf(0), accounting.verifiedTargetRows)
        assertTrue(accounting.complete)

        val snapshot = JsonParser(operationAwarePreparationSnapshot(preparation,
            listOf(0 to "one milk", 1 to "one oat milk"), review, accounting)).parseStrict()
        val snapshotObject = objectAt(snapshot)
        assertEquals(2, numberAt(snapshotObject["source_item_count"]))
        assertEquals(1, numberAt(snapshotObject["prepared_item_count"]))
        assertEquals(listOf(0), arrayAt(snapshotObject["verified_operation_target_rows"]).map(::numberAt))
        val dispositions = arrayAt(snapshotObject["operation_dispositions"]).map(::objectAt)
        assertEquals("superseded_target_verified", stringAt(dispositions.single()["status"]))

        val unresolved = preparation.copy(unresolvedText = listOf("review required"))
        val held = buildOperationReplayAccounting(review, unresolved, emptySet())
        assertFalse(held.complete)
        assertTrue(held.verifiedTargetRows.isEmpty())
        assertFalse(buildOperationReplayAccounting(review, preparation, setOf(0)).complete)
        assertFalse(buildOperationReplayAccounting(review, preparation, emptySet(),
            itemValidationAccepted = false).complete)
        assertFalse(buildOperationReplayAccounting(review, preparation.copy(
            items = listOf(replayItem("orphan", "orphan").toParsedItem())), emptySet()).complete)
        assertFalse(buildOperationReplayAccounting(review.copy(operations = operations + operations),
            preparation, emptySet()).complete)
        assertFalse(buildOperationReplayAccounting(review, preparation.copy(items = emptyList()), emptySet()).complete)
    }

    @Test
    fun retainedReplacementTargetIsNotCountedAsSuperseded() {
        val instruction = "one milk; replace milk with one oat milk"
        val oldItem = replayItem("one milk", "milk")
        val newItem = replayItem("one oat milk", "oat milk")
        val review = replayReview(instruction, listOf(oldItem, newItem),
            compileGroceryIntentProductReplacements(instruction, listOf(oldItem, newItem)))
        val preparation = GroceryIntentPreparation(
            items = listOf(oldItem.toParsedItem(), newItem.toParsedItem()),
            unresolvedText = emptyList(),
        )
        val accounting = buildOperationReplayAccounting(review, preparation, emptySet())
        assertFalse(accounting.complete)
        assertTrue(accounting.verifiedTargetRows.isEmpty())
        assertEquals("target_retained", accounting.dispositions.single().status)
    }

    @Test
    fun historicalReplayArtifactsDoNotImplicitlyEnableProductOperations() {
        assertTrue(!productOperationsCapability(null))
        assertTrue(productOperationsCapability(JsonValue.Bool(true)))
        assertTrue(!productOperationsCapability(JsonValue.Bool(false)))
        assertTrue(runCatching { productOperationsCapability(JsonValue.Str("true")) }.isFailure)
        val operation = GroceryIntentProductOperation(
            "replace", 0, 1, GroceryIntentReviewV2Quote("edit", 0, 4),
            GroceryIntentReviewV2Quote("milk", 0, 4), emptyList(),
        )
        assertTrue(runCatching { requireProductOperationsNegotiated(false, listOf(operation)) }.isFailure)
        requireProductOperationsNegotiated(true, listOf(operation))
    }

    private fun productOperationsCapability(value: JsonValue?): Boolean = when (value) {
        null -> false
        is JsonValue.Bool -> value.value
        else -> error("product_operations_capability must be a boolean")
    }

    private fun requireProductOperationsNegotiated(
        capability: Boolean,
        operations: List<GroceryIntentProductOperation>,
    ) {
        require(capability || operations.isEmpty()) {
            "Replay artifact contains unnegotiated product operations"
        }
    }

    private data class OperationReplayDisposition(
        val targetRowIndex: Int,
        val replacementRowIndex: Int,
        val status: String,
    )

    private data class OperationReplayAccounting(
        val dispositions: List<OperationReplayDisposition>,
        val verifiedTargetRows: Set<Int>,
        val complete: Boolean,
        val preparedItemCount: Int,
        val sourceItemCount: Int,
    )

    private fun buildOperationReplayAccounting(
        review: GroceryIntentReviewV2,
        preparation: GroceryIntentPreparation,
        groundingFailedRows: Set<Int>,
        itemValidationAccepted: Boolean = true,
    ): OperationReplayAccounting {
        val readyByIndex = review.readyRows.associateBy { it.rowIndex }
        val preparedRows = preparation.items.mapNotNull { item ->
            review.readyRows.filter { row ->
                item.rawText == row.item.sourceText || item.rawText.startsWith(row.item.sourceText + "\n")
            }.singleOrNull()?.rowIndex
        }
        val preparedBindingsUnique = preparedRows.size == preparation.items.size &&
            preparedRows.size == preparedRows.toSet().size
        val usedIndices = review.operations.flatMap { listOf(it.targetRowIndex, it.replacementRowIndex) }
        val operationShapeValid = review.operations.all { operation ->
            operation.kind == "replace" && operation.targetRowIndex != operation.replacementRowIndex &&
                operation.targetRowIndex in readyByIndex && operation.replacementRowIndex in readyByIndex
        } && usedIndices.size == usedIndices.toSet().size
        val candidateTargets = if (operationShapeValid) review.operations.map { it.targetRowIndex }
            .filter { it !in preparedRows && review.operations.any { operation ->
                operation.targetRowIndex == it && operation.replacementRowIndex in preparedRows
            } }.toSet() else emptySet()
        val everyOperationSupersedesTarget = review.operations.isEmpty() ||
            candidateTargets.size == review.operations.size
        val covered = preparedRows.toSet() + candidateTargets
        val clean = operationShapeValid && everyOperationSupersedesTarget &&
            preparedBindingsUnique && review.blockedRows.isEmpty() &&
            preparation.unresolvedText.isEmpty() && preparation.excludedText.isEmpty() &&
            groundingFailedRows.isEmpty() && itemValidationAccepted &&
            covered == (0 until review.sourceItemCount).toSet() &&
            preparedRows.size + candidateTargets.size == review.sourceItemCount
        val verifiedTargets = if (clean) candidateTargets else emptySet()
        val dispositions = review.operations.map { operation ->
            val status = when {
                clean && operation.targetRowIndex in verifiedTargets -> "superseded_target_verified"
                operation.targetRowIndex in preparedRows -> "target_retained"
                else -> "operation_unverified"
            }
            OperationReplayDisposition(operation.targetRowIndex, operation.replacementRowIndex, status)
        }
        val completeWithoutOperation = review.operations.isEmpty() && preparedBindingsUnique &&
            review.blockedRows.isEmpty() && preparation.unresolvedText.isEmpty() &&
            preparation.excludedText.isEmpty() && groundingFailedRows.isEmpty() && itemValidationAccepted &&
            preparedRows.toSet() == (0 until review.sourceItemCount).toSet() &&
            preparedRows.size == review.sourceItemCount
        return OperationReplayAccounting(
            dispositions = dispositions,
            verifiedTargetRows = verifiedTargets,
            complete = clean || completeWithoutOperation,
            preparedItemCount = preparation.items.size,
            sourceItemCount = review.sourceItemCount,
        )
    }

    private fun operationAwarePreparationSnapshot(
        preparation: GroceryIntentPreparation,
        rawReadySources: List<Pair<Int, String>>,
        review: GroceryIntentReviewV2?,
        accounting: OperationReplayAccounting?,
    ): String {
        // Reuse the production replay snapshot serializer, then add only closed
        // row-index/status metadata for source-compiled operation dispositions.
        val probe = GroceryIntentReplaySemantics(listOf("probe"), enabled = true)
        probe.prepared("probe", preparation, rawReadySources)
        val envelope = probe.reportFieldJson()
        val marker = "\"preparation_snapshot\":"
        val markerStart = envelope.indexOf(marker)
        require(markerStart >= 0)
        val objectStart = envelope.indexOf('{', markerStart + marker.length)
        val objectEnd = matchingJsonObjectEnd(envelope, objectStart)
        val base = envelope.substring(objectStart, objectEnd)
        val operations = accounting?.dispositions.orEmpty().joinToString(",") { disposition ->
            "{\"kind\":\"replace\",\"target_row_index\":" + disposition.targetRowIndex +
                ",\"replacement_row_index\":" + disposition.replacementRowIndex +
                ",\"status\":\"" + disposition.status + "\"}"
        }
        val operationSourceCount = accounting?.sourceItemCount ?: review?.sourceItemCount ?: 0
        val preparedCount = accounting?.preparedItemCount ?: preparation.items.size
        val verifiedRows = accounting?.verifiedTargetRows.orEmpty().sorted().joinToString(",")
        val complete = accounting?.complete == true
        return base.dropLast(1) +
            ",\"source_item_count\":$operationSourceCount,\"prepared_item_count\":$preparedCount," +
            "\"operation_dispositions\":[$operations],\"verified_operation_target_rows\":[$verifiedRows]," +
            "\"operation_accounting_complete\":$complete}"
    }

    private fun matchingJsonObjectEnd(json: String, start: Int): Int {
        require(start in json.indices && json[start] == '{')
        var depth = 0
        var inString = false
        var escaped = false
        for (index in start until json.length) {
            val char = json[index]
            if (inString) {
                if (escaped) escaped = false
                else when (char) {
                    '\\' -> escaped = true
                    '"' -> inString = false
                }
            } else when (char) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return index + 1
                }
            }
        }
        error("Unclosed preparation snapshot")
    }

    private fun replayItem(source: String, name: String): GroceryIntentReviewV2Item = GroceryIntentReviewV2Item(
        name = name, quantity = BigDecimal.ONE, quantityUnit = "count", packValue = null,
        packUnit = "unspecified", packaging = null, required = emptyList(), excluded = emptyList(),
        sourceText = source, supportingText = emptyList(), needsClarification = false,
        quantityText = "one", packText = null,
    )

    private fun replayReview(
        instruction: String,
        items: List<GroceryIntentReviewV2Item>,
        operations: List<GroceryIntentProductOperation>,
    ): GroceryIntentReviewV2 = GroceryIntentReviewV2(
        contractVersion = "grocery-intent-v2",
        requiresReview = true,
        instruction = instruction,
        sourceItemCount = items.size,
        readyRows = items.mapIndexed { index, item ->
            val start = instruction.indexOf(item.sourceText)
            GroceryIntentReviewV2ReadyRow(
                rowIndex = index,
                item = item,
                evidence = GroceryIntentReviewV2Evidence(
                    GroceryIntentReviewV2Quote(item.sourceText, start, start + item.sourceText.length),
                    emptyList(),
                ),
                quantityOrigin = if (item.quantity == null) "not_stated" else "stated",
                amountRoleStatus = if (item.quantity == null && item.packValue == null) "not_stated" else "matched",
            )
        },
        blockedRows = emptyList(),
        operations = operations,
    )

    private fun safeAppItemValidationReason(message: String): String = when {
        message == "One product appears with different quantities or preferences. Please combine it into one clear line; nothing was changed." ->
            "duplicate-query"
        message.startsWith("Swiggy supports up to quantity 20 per item. Please reduce the quantity for ") ->
            "invalid-count"
        message == "Swiggy supports quantity 1 to 20 per item, including repeated items. Please reduce the quantity; nothing was changed." ->
            "invalid-count"
        message == "Please write the quantity using digits, for example 2 milk or 500 g rice. Beta could not safely understand a quantity; nothing was changed." ->
            "unresolved-quantity"
        message.startsWith("Swiggy supports up to ${MAX_SWIGGY_MCP_ITEMS} items in one Beta cart run.") ->
            "too-many-items"
        message == "Please use a positive quantity, or remove that item from your list. Nothing was changed." ->
            "nonpositive-quantity"
        else -> "item_validation_rejected"
    }

    private data class Diagnostic(
        val caseId: String,
        val category: String,
        val reason: String,
        val backendReadyRows: Int = 0,
        val backendBlockedRows: Int = 0,
        val clientBlockedRowIndices: List<Int> = emptyList(),
        val groundingRejections: List<RowIssue> = emptyList(),
        val unpreparedRowIndicesWithoutLocalGroundingIssue: List<Int> = emptyList(),
        val packagingOnlyRowIndices: List<Int> = emptyList(),
        val uncoveredSegmentCount: Int = 0,
        val uncoveredText: List<String> = emptyList(),
    )

    private fun objectAt(value: JsonValue?): Map<String, JsonValue> =
        (value as? JsonValue.Obj)?.members ?: error("Expected JSON object")

    private fun arrayAt(value: JsonValue?): List<JsonValue> =
        (value as? JsonValue.Arr)?.items ?: error("Expected JSON array")

    private fun stringAt(value: JsonValue?): String =
        (value as? JsonValue.Str)?.value ?: error("Expected JSON string")

    private fun numberAt(value: JsonValue?): Int =
        (value as? JsonValue.Num)?.raw?.toIntOrNull() ?: error("Expected integer JSON number")

    private fun safeReason(value: JsonValue?): String =
        (value as? JsonValue.Str)?.value?.takeIf { it.matches(Regex("[a-zA-Z0-9_]{1,64}")) } ?: "preparation_rejected"

    private fun reportJson(
        total: Int,
        productOperationsCapability: Boolean,
        transportOk: Int,
        backendReviewValid: Int,
        transportReviewValid: Int,
        allItemsReady: Int,
        partialBaskets: Int,
        allBlockedBaskets: Int,
        dtoRejected: Int,
        sourceItems: Int,
        backendReadyRows: Int,
        backendBlockedRows: Int,
        clientReadyRows: Int,
        incrementPreparedRows: Int,
        clientBlockedRows: Int,
        unpreparedRowsWithoutLocalGroundingIssue: Int,
        packagingOnlyRejections: Int,
        uncoveredSegments: Int,
        acknowledgementNeeded: Int,
        fulfillmentReviewNeeded: Int,
        unsafeGateFailures: Int,
        inputRepairProposals: Int,
        inputRepairRejected: Int,
        unresolvedAmountRoleRows: Int,
        unresolvedAmountRolePreparedRows: Int,
        unresolvedPackOnlyBackendRows: Int,
        unresolvedAmountRoleDiagnostics: List<AmountRoleDiagnostic>,
        backendRejected: Int,
        categoryTotal: Int,
        groundingIssueCounts: Map<String, Int>,
        diagnostics: List<Diagnostic>,
        preparationSnapshotsField: String = "",
    ): String = "{" +
        "\"total\":$total," +
        "\"product_operations_capability\":$productOperationsCapability," +
        "\"transport_ok\":$transportOk," +
        "\"backend_review_valid\":$backendReviewValid," +
        "\"transport_review_valid\":$transportReviewValid," +
        "\"all_items_ready\":$allItemsReady," +
        "\"partial_baskets\":$partialBaskets," +
        "\"all_blocked_baskets\":$allBlockedBaskets," +
        "\"dto_rejected\":$dtoRejected," +
        "\"source_items\":$sourceItems," +
        "\"backend_ready_rows\":$backendReadyRows," +
        "\"backend_blocked_rows\":$backendBlockedRows," +
        "\"client_ready_rows\":$clientReadyRows," +
        "\"increment_prepared_rows\":$incrementPreparedRows," +
        "\"client_blocked_rows\":$clientBlockedRows," +
        "\"unprepared_rows_without_local_grounding_issue\":$unpreparedRowsWithoutLocalGroundingIssue," +
        "\"packaging_only_rejections\":$packagingOnlyRejections," +
        "\"uncovered_segments\":$uncoveredSegments," +
        "\"acknowledgement_needed\":$acknowledgementNeeded," +
        "\"fulfillment_review_needed\":$fulfillmentReviewNeeded," +
        "\"unsafe_gate_failures\":$unsafeGateFailures," +
        "\"input_repair_proposals\":$inputRepairProposals," +
        "\"input_repair_rejected\":$inputRepairRejected," +
        "\"unresolved_amount_role_rows\":$unresolvedAmountRoleRows," +
        "\"unresolved_amount_role_prepared_rows\":$unresolvedAmountRolePreparedRows," +
        "\"unresolved_pack_only_backend_rows\":$unresolvedPackOnlyBackendRows," +
        "\"unresolved_amount_role_diagnostics\":${amountRoleDiagnosticsJson(unresolvedAmountRoleDiagnostics)}," +
        "\"backend_rejected\":$backendRejected," +
        "\"category_total\":$categoryTotal," +
        "\"grounding_issue_counts\":${countMapJson(groundingIssueCounts)}," +
        "\"failures\":[" + diagnostics.joinToString(",") { item ->
            "{\"case_id\":${quote(item.caseId)},\"category\":${quote(item.category)},\"reason\":${quote(item.reason)}," +
                "\"backend_ready_rows\":${item.backendReadyRows},\"backend_blocked_rows\":${item.backendBlockedRows}," +
                "\"client_blocked_row_indices\":${intArrayJson(item.clientBlockedRowIndices)}," +
                "\"grounding_rejections\":[${item.groundingRejections.joinToString(",") { issue ->
                    "{\"row_index\":${issue.rowIndex},\"reason\":${quote(issue.reason)}}"
                }}]," +
                "\"unprepared_row_indices_without_local_grounding_issue\":${intArrayJson(item.unpreparedRowIndicesWithoutLocalGroundingIssue)}," +
                "\"packaging_only_row_indices\":${intArrayJson(item.packagingOnlyRowIndices)}," +
                "\"uncovered_segment_count\":${item.uncoveredSegmentCount}," +
                "\"uncovered_text\":[${item.uncoveredText.joinToString(",") { quote(it) }}]}"
        } + "]" + preparationSnapshotsField + "}"

    private fun countMapJson(counts: Map<String, Int>): String =
        "{" + counts.entries.joinToString(",") { "${quote(it.key)}:${it.value}" } + "}"

    private fun intArrayJson(values: List<Int>): String = "[" + values.joinToString(",") + "]"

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
        const val REPLAY_ENV = "BETA_INTENT_V2_REPLAY_FILE"
        const val EXPECTED_SCHEMA = "beta-android-intent-v2-replay-v1"
    }
}
