package com.example.beta

import com.example.beta.automation.ProductLexicon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/** Offline upper-bound diagnostic only. It never routes, mutates inputs, or emits source text. */
class GroceryIntentContextDiagnosticTest {
    @Test fun backgroundSignalsReportOnlyActualHoldsWithoutSourceText() {
        fun issue(kind: GroceryIntentContextIssueKind, text: String) = GroceryIntentContextIssue(
            kind, GroceryIntentReviewV2Quote(text, 0, text.length),
        )
        val report = backgroundSignalDiagnostics(listOf(
            issue(GroceryIntentContextIssueKind.ACTIONABLE_BACKGROUND, "greetings"),
            issue(GroceryIntentContextIssueKind.ACTIONABLE_BACKGROUND, "milk"),
            issue(GroceryIntentContextIssueKind.UNSUPPORTED_FULFILLMENT, "2 litres"),
        ))
        assertEquals(1, int(report["strictshape_only_hold_count"]))
        val signals = obj(report["background_hold_signal_counts"])
        assertEquals(2, int(signals["RETAIL_NOMINAL_SHAPE"]))
        assertEquals(1, int(signals["KNOWN_PRODUCT_TOKENS"]))
        assertTrue("non-background issues must not contribute signals", "NUMBER_OR_RELATION" !in signals)
        val serialized = encodeJson(JsonValue.Obj(report))
        assertTrue(listOf("greetings", "milk", "2 litres").none(serialized::contains))
    }

    @Test fun replaySavedSyntheticPhoneContextResponsesWithoutNetwork() {
        val paths = System.getenv("BETA_CONTEXT_PHONE_REPLAY_FILES")?.split(';')?.filter(String::isNotBlank).orEmpty()
        assumeTrue("Opt in with the saved synthetic phone artifacts", paths.isNotEmpty())
        val originals = mapOf(
            "one_samosa" to "one samosa", "one_tetra_pack_milk" to "one tetra pack milk",
            "one_lean_milk" to "one lean milk", "milk_less_cream" to "milk with less cream",
            "sugar_free_ready_made_tea" to "sugar-free ready-made tea",
            "milk_tetta_and_dark_chocolate" to "5 milk tetta packs and 2 dark chocolate",
        )
        val providers = mutableSetOf<String>()
        val failures = mutableListOf<String>()
        var prepared = 0
        paths.forEach { path ->
            val bytes = File(path).readBytes()
            val root = obj(JsonParser(bytes.toString(Charsets.UTF_8)).parseStrict())
            val provider = str(root["provider"])
            assertTrue(provider in setOf("gemini", "deepseek", "openai") && providers.add(provider))
            assertEquals(GROCERY_INTENT_CONTEXT_CONTRACT, str(root["contract"]))
            assertEquals(originals.size, int(root["denominator"]))
            val cases = arr(root["cases"])
            assertEquals(originals.keys, cases.map { str(obj(it)["caseId"]) }.toSet())
            assertEquals(originals.size, cases.size)
            cases.forEach { value ->
                val row = obj(value)
                val id = str(row["caseId"])
                try {
                    val response = GroceryIntentContextResponse.parse(encodeJson(requireNotNull(row["response"])), originals.getValue(id))
                    when (val assessment = response.assessForReview()) {
                        is GroceryIntentContextAssessment.Held -> failures += "$provider/$id:semantic_held"
                        is GroceryIntentContextAssessment.Prepared -> {
                            if (assessment.preparation.blockingIssues.isEmpty()) prepared++
                            else failures += "$provider/$id:${assessment.preparation.blockingIssues.map { it.kind.name }}"
                        }
                    }
                } catch (_: IllegalArgumentException) {
                    failures += "$provider/$id:invalid_response"
                }
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            println("SAVED_PHONE_CONTEXT_REPLAY provider=$provider sha256=$digest denominator=${cases.size}")
        }
        assertEquals(setOf("gemini", "deepseek", "openai"), providers)
        println("SAVED_PHONE_CONTEXT_REPLAY prepared=$prepared denominator=${paths.size * originals.size} claim=interpretation_only_not_cart")
        assertTrue("Saved synthetic interpretation failures: $failures", failures.isEmpty())
    }

    @Test fun reportDevContextRuntimePreparationAccounting() {
        val path = System.getenv("BETA_CONTEXT_RUNTIME_DIAGNOSTIC_FILE")?.trim().orEmpty()
        val sourcePath = System.getenv("BETA_CONTEXT_RUNTIME_CASES_FILE")?.trim().orEmpty()
        assumeTrue("Opt in with BETA_CONTEXT_RUNTIME_DIAGNOSTIC_FILE and BETA_CONTEXT_RUNTIME_CASES_FILE",
            path.isNotEmpty() && sourcePath.isNotEmpty())
        val artifactBytes = File(path).readBytes()
        val sourceBytes = File(sourcePath).readBytes()
        val root = obj(JsonParser(artifactBytes.toString(Charsets.UTF_8)).parseStrict())
        assertEquals("runtime_intent_dev_benchmark", str(root["artifact_type"]))
        assertEquals(GROCERY_INTENT_CONTEXT_CONTRACT, str(root["contract_version"]))
        assertEquals("legacy", str(root["generation_format"]))
        val cases = arr(root["cases"])
        val originalInstructions = bindRuntimeOriginalInstructions(
            JsonParser(sourceBytes.toString(Charsets.UTF_8)).parseStrict(),
            cases,
            int(root["denominator"]),
        )
        val statuses = sortedMapOf<String, Int>()
        val prepareErrors = sortedMapOf<String, Int>()
        val itemKinds = sortedMapOf<String, Int>()
        val contextKinds = sortedMapOf<String, Int>()
        val interpretationIssues = sortedMapOf<String, Int>()
        val missingProofClasses = sortedMapOf<String, Int>()
        val preparationErrorIds = mutableListOf<String>()
        val observations = mutableListOf<JsonValue>()
        fun inc(counts: MutableMap<String, Int>, key: String, amount: Int = 1) {
            counts[key] = (counts[key] ?: 0) + amount
        }

        var providerSuccess = 0
        var providerError = 0
        var otherProviderStatuses = 0
        var preparedBaskets = 0
        var itemCount = 0
        var contextEntryCount = 0
        var unownedSpanCount = 0
        var unownedBaskets = 0
        var legacyUnresolvedCount = 0
        var fulfillmentConstraintCount = 0
        var excludedTextCount = 0
        var pendingEligibleCountRows = 0
        var hardMissingProofCount = 0
        var noInterpretationIssueBaskets = 0
        var neutralBackgroundHoldCandidates = 0
        var neutralUnsupportedFulfillmentHoldCandidates = 0
        var neutralContextHoldCandidates = 0
        var onlyNeutralContextHoldCandidateBaskets = 0
        var zeroSignalFulfillmentOnlyCounterfactualCount = 0

        cases.forEachIndexed { index, caseValue ->
            val row = obj(caseValue)
            val status = str(row["status"]).takeIf {
                it in setOf("ok", "error", "stopped", "call_cap", "deadline", "unattempted", "pending")
            } ?: "unknown_status"
            val observation = linkedMapOf<String, JsonValue>(
                "case_id" to requireNotNull(row["case_id"]),
                "case_input_sha256" to requireNotNull(row["case_input_sha256"]),
                "provider_status" to JsonValue.Str(status),
                "preparation_status" to JsonValue.Str("upstream_unavailable"),
                "zero_signal_fulfillment_only_counterfactual" to JsonValue.Bool(false),
                "zero_signal_fulfillment_only_counterfactual_assessed" to JsonValue.Bool(false),
            )
            observations += JsonValue.Obj(observation)
            inc(statuses, status)
            if (status == "error") {
                providerError++
                return@forEachIndexed
            } else if (status != "ok") {
                otherProviderStatuses++
                return@forEachIndexed
            } else providerSuccess++

            val instruction = originalInstructions[index]
            try {
                // DEV artifacts store the actual validated draft, not raw HTTP bytes. Rebuild
                // only the standard response envelope around that exact draft for this parser;
                // this is not a hosted HTTP replay and does not alter/crop the instruction.
                val response = GroceryIntentContextResponse.parse(
                    encodeJson(contextRuntimeResponse(root, row)), instruction,
                )
                val assessment = response.assessForReview()
                if (assessment is GroceryIntentContextAssessment.Held) {
                    observation["preparation_status"] = JsonValue.Str("semantic_held")
                    observation.putAll(heldAssessmentDiagnostics(assessment))
                    observation.putAll(backgroundSignalDiagnostics(assessment.blockingIssues))
                    observation.putAll(blockingItemRowDiagnostics(assessment.itemSources, assessment.blockingIssues))
                    inc(prepareErrors, "semantic_held")
                    preparationErrorIds += str(row["case_id"])
                    return@forEachIndexed
                }
                val prepared = (assessment as GroceryIntentContextAssessment.Prepared).preparation
                assertEquals(prepared.legacyPreparation.items.size, prepared.itemSources.size)
                prepared.legacyPreparation.items.forEachIndexed { itemIndex, item ->
                    assertTrue("Prepared item/source binding changed for row $itemIndex",
                        item.rawText == prepared.itemSources[itemIndex].text)
                }
                observation["quantity_proof_row_diagnostics_only"] = JsonValue.Bool(true)
                observation["quantity_proof_row_diagnostics_scope"] =
                    JsonValue.Str("prepared_assessment_only_not_all_provider_cases")
                observation["quantity_proof_row_diagnostics"] = JsonValue.Arr(
                    prepared.legacyPreparation.items.mapIndexed { itemIndex, item ->
                        val source = prepared.itemSources[itemIndex]
                        val boundSource = bindGroceryIntentProductSource(instruction, source.text, maxLength = 6000)
                        var occurrenceCount = 0
                        var searchFrom = 0
                        while (searchFrom <= instruction.length - source.text.length) {
                            val found = instruction.indexOf(source.text, searchFrom)
                            if (found < 0) break
                            occurrenceCount++
                            searchFrom = found + 1
                        }
                        JsonValue.Obj(mapOf(
                            "index" to JsonValue.Num(itemIndex.toString()),
                            "source_start_utf16" to JsonValue.Num(source.startUtf16.toString()),
                            "source_end_utf16" to JsonValue.Num(source.endUtf16.toString()),
                            "source_occurrence_count" to JsonValue.Num(occurrenceCount.toString()),
                            "source_binding_start_matches" to JsonValue.Bool(boundSource?.startUtf16 == source.startUtf16),
                            "requires_intent_quantity_proof" to JsonValue.Bool(item.requiresIntentQuantityProof),
                            "provenance_present" to JsonValue.Bool(item.intentQuantityProvenance != null),
                            "pending_witness_present" to JsonValue.Bool(prepared.pendingCounts.containsKey(itemIndex)),
                            "quantity_signal_present" to JsonValue.Bool(item.quantitySignal != null),
                            "container_contents_proof_present" to JsonValue.Bool(item.containerContentsProof != null),
                            "logical_piece_count" to JsonValue.Bool(item.logicalPieceCount),
                            "retail_pack_count" to JsonValue.Bool(item.retailPackCount),
                            "source_clause_end_proven" to JsonValue.Bool(
                                groceryIntentSourceClauseEndProven(instruction, item.rawText, item.rawText.length)),
                            "source_clause_context_proven" to JsonValue.Bool(
                                groceryIntentSourceClauseContextProven(instruction, item.rawText, item.rawText.length)),
                            "untyped_source_numeric_issue_present" to JsonValue.Bool(item.untypedSourceNumericIssue() != null),
                            "valid_named_retail_receipt" to JsonValue.Bool(item.validNamedRetailReceipt() != null),
                            "valid_generic_container_receipt" to JsonValue.Bool(item.validGenericContainerReceipt() != null),
                            "valid_composite_retail_receipt" to JsonValue.Bool(item.validCompositeRetailReceipt() != null),
                            "valid_source_piece_amount" to JsonValue.Bool(item.validSourcePieceAmount() != null),
                        ))
                    },
                )
                val zeroSignalFulfillmentOnly = zeroSignalFulfillmentOnlyCounterfactual(
                    prepared.itemSources,
                    prepared.pendingCounts.isNotEmpty(),
                    prepared.legacyPreparation.items.any {
                        it.requiresIntentQuantityProof && it.intentQuantityProvenance == null
                    },
                    prepared.blockingIssues,
                )
                observation["zero_signal_fulfillment_only_counterfactual"] = JsonValue.Bool(zeroSignalFulfillmentOnly)
                observation["zero_signal_fulfillment_only_counterfactual_assessed"] = JsonValue.Bool(true)
                if (zeroSignalFulfillmentOnly) zeroSignalFulfillmentOnlyCounterfactualCount++
                observation["preparation_status"] = JsonValue.Str(
                    if (prepared.blockingIssues.isEmpty()) "prepared_not_catalogue_verified" else "review_required",
                )
                observation["item_count"] = JsonValue.Num(prepared.legacyPreparation.items.size.toString())
                observation["pending_count_rows"] = JsonValue.Num(prepared.pendingCounts.size.toString())
                observation["blocking_issues"] = JsonValue.Arr(prepared.blockingIssues.map { JsonValue.Str(it.kind.name) })
                observation.putAll(backgroundSignalDiagnostics(prepared.blockingIssues))
                observation.putAll(blockingItemRowDiagnostics(prepared.itemSources, prepared.blockingIssues))
                val neutralSpans = neutralGroceryIntentCoverageSpans(instruction, prepared.itemSources.map { it.text })
                fun independentlyNeutral(quote: GroceryIntentReviewV2Quote): Boolean =
                    (quote.startUtf16 until quote.endUtf16).all { offset ->
                        neutralSpans.any { offset in it.startUtf16 until it.endUtf16 }
                    }
                val neutralBackgroundHolds = prepared.blockingIssues.count { issue ->
                    issue.kind == GroceryIntentContextIssueKind.ACTIONABLE_BACKGROUND &&
                        issue.source?.let(::independentlyNeutral) == true
                }
                val neutralUnsupportedFulfillmentHolds = prepared.blockingIssues.count { issue ->
                    issue.kind == GroceryIntentContextIssueKind.UNSUPPORTED_FULFILLMENT &&
                        issue.source?.let(::independentlyNeutral) == true
                }
                val neutralContextHolds = neutralBackgroundHolds + neutralUnsupportedFulfillmentHolds
                observation["independently_neutral_background_holds"] = JsonValue.Num(neutralBackgroundHolds.toString())
                observation["only_independently_neutral_background_holds"] = JsonValue.Bool(
                    neutralBackgroundHolds > 0 && neutralBackgroundHolds == prepared.blockingIssues.size,
                )
                observation["independently_neutral_unsupported_fulfillment_hold_candidates"] =
                    JsonValue.Num(neutralUnsupportedFulfillmentHolds.toString())
                observation["independently_neutral_context_hold_candidates"] = JsonValue.Num(neutralContextHolds.toString())
                observation["only_independently_neutral_context_hold_candidates"] = JsonValue.Bool(
                    neutralContextHolds > 0 && neutralContextHolds == prepared.blockingIssues.size,
                )
                neutralBackgroundHoldCandidates += neutralBackgroundHolds
                neutralUnsupportedFulfillmentHoldCandidates += neutralUnsupportedFulfillmentHolds
                neutralContextHoldCandidates += neutralContextHolds
                if (neutralContextHolds > 0 && neutralContextHolds == prepared.blockingIssues.size) {
                    onlyNeutralContextHoldCandidateBaskets++
                }
                preparedBaskets++
                if (prepared.blockingIssues.isEmpty()) noInterpretationIssueBaskets++
                prepared.blockingIssues.forEach { inc(interpretationIssues, it.kind.name) }
                itemCount += prepared.legacyPreparation.items.size
                prepared.legacyPreparation.items.forEach { item ->
                    inc(itemKinds, item.quantity.javaClass.simpleName)
                    if (item.requiresIntentQuantityProof && item.intentQuantityProvenance == null) {
                        hardMissingProofCount++
                        inc(missingProofClasses, if (item.retailPackCount) "retail_pack_flag" else "no_retail_pack_flag")
                        if (sourceNamedRetailCountReceipt(item.rawText) != null) inc(missingProofClasses, "named_retail_source")
                        if (sourceHasGenericContainer(item.rawText)) inc(missingProofClasses, "generic_container_source")
                        item.untypedSourceNumericIssue()?.let { inc(missingProofClasses, "numeric_$it") }
                        val localRows = com.example.beta.automation.InstructionParser.parse(item.rawText)
                        inc(missingProofClasses, "local_parser_rows_${localRows.size.coerceAtMost(3)}")
                        val local = localRows.singleOrNull()
                        if (local?.quantity == item.quantity) inc(missingProofClasses, "local_count_matches")
                        if (local?.intentQuantityProvenance != null) inc(missingProofClasses, "local_parser_has_provenance")
                    }
                }
                contextEntryCount += prepared.proposals.size
                prepared.proposals.forEach { proposal -> inc(contextKinds, proposal.kind.wire) }
                unownedSpanCount += prepared.unownedRanges.size
                if (prepared.unownedRanges.isNotEmpty()) unownedBaskets++
                legacyUnresolvedCount += prepared.legacyPreparation.unresolvedText.size
                fulfillmentConstraintCount += prepared.legacyPreparation.fulfillmentConstraints.size
                excludedTextCount += prepared.legacyPreparation.excludedText.size
                pendingEligibleCountRows += prepared.pendingCounts.size
            } catch (error: Exception) {
                val category = when (error) {
                    is IntentNeedsReviewException -> "intent_needs_review"
                    is IllegalArgumentException -> "invalid_or_held_contract"
                    is IllegalStateException -> "invalid_or_held_state"
                    else -> "other_prepare_error"
                }
                inc(prepareErrors, category)
                observation["preparation_status"] = JsonValue.Str(category)
                // Fixture IDs only, never customer text or exception messages.
                preparationErrorIds += str(row["case_id"])
            }
        }

        val parsedRows = preparedBaskets + prepareErrors.values.sum()
        assertEquals(providerSuccess, parsedRows)
        assertEquals(cases.size, statuses.values.sum())
        assertEquals(cases.size, providerSuccess + providerError + otherProviderStatuses)
        assertTrue(unownedBaskets in 0..preparedBaskets)
        assertTrue(pendingEligibleCountRows <= hardMissingProofCount)
        assertEquals(itemCount, itemKinds.values.sum())
        assertEquals(contextEntryCount, contextKinds.values.sum())
        val reportPath = System.getenv("BETA_CONTEXT_RUNTIME_REPORT_FILE")?.trim().orEmpty()
        if (reportPath.isNotEmpty()) {
            val output = File(reportPath).canonicalFile
            require(output.parentFile == File(path).canonicalFile.parentFile &&
                output != File(path).canonicalFile && output != File(sourcePath).canonicalFile) {
                "Context report must be a new sibling of its runtime artifact"
            }
            fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            val report = JsonValue.Obj(mapOf(
                "claim" to JsonValue.Str("Android preparation only; NOT semantic, catalogue, cart or release qualification"),
                "contract" to JsonValue.Str(GROCERY_INTENT_CONTEXT_CONTRACT),
                "artifact_sha256" to JsonValue.Str(sha256(artifactBytes)),
                "fixture_sha256" to JsonValue.Str(sha256(sourceBytes)),
                "denominator" to JsonValue.Num(cases.size.toString()),
                "prepared_without_interpretation_issues" to JsonValue.Num(noInterpretationIssueBaskets.toString()),
                "zero_signal_fulfillment_only_counterfactual_count" to JsonValue.Num(
                    zeroSignalFulfillmentOnlyCounterfactualCount.toString(),
                ),
                "zero_signal_fulfillment_only_counterfactual_note" to JsonValue.Str(
                    "Diagnostic count only; not eligibility or semantic proof; timing design policy remains authoritative",
                ),
                "cases" to JsonValue.Arr(observations),
            ))
            java.nio.file.Files.write(output.toPath(), encodeJson(report).toByteArray(Charsets.UTF_8),
                java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
        }
        println(
            "context_runtime_accounting provider_success=$providerSuccess provider_error=$providerError " +
                "other_provider_status=$otherProviderStatuses android_prepared=$preparedBaskets " +
                "android_prepare_errors=$prepareErrors items=$itemCount items_by_quantity=$itemKinds " +
                "context_entries=$contextEntryCount context_entries_by_kind=$contextKinds " +
                "unowned_spans=$unownedSpanCount unowned_baskets=$unownedBaskets " +
                "legacy_unresolved_entries=$legacyUnresolvedCount fulfillment_constraints=$fulfillmentConstraintCount " +
                "excluded_text_entries=$excludedTextCount pending_eligible_count_rows=$pendingEligibleCountRows " +
                "hard_missing_quantity_proofs=$hardMissingProofCount provider_status_counts=$statuses " +
                "interpretation_issues=$interpretationIssues no_interpretation_issue_baskets=$noInterpretationIssueBaskets " +
                "prepare_error_fixture_ids=$preparationErrorIds " +
                "missing_proof_classes=$missingProofClasses " +
                "neutral_background_hold_candidates=$neutralBackgroundHoldCandidates " +
                "neutral_unsupported_fulfillment_hold_candidates=$neutralUnsupportedFulfillmentHoldCandidates " +
                "neutral_context_hold_candidates=$neutralContextHoldCandidates " +
                "only_neutral_context_hold_candidate_baskets=$onlyNeutralContextHoldCandidateBaskets " +
                "zero_signal_fulfillment_only_counterfactual_count=$zeroSignalFulfillmentOnlyCounterfactualCount " +
                "envelope=reconstructed_from_runtime_draft_not_hosted_http_replay",
        )
    }

    @Test fun preflightAndExportAssistedRecoveryInputs() {
        val runtimePath = System.getenv("BETA_CONTEXT_RUNTIME_DIAGNOSTIC_FILE")?.trim().orEmpty()
        val sourcePath = System.getenv("BETA_CONTEXT_RUNTIME_CASES_FILE")?.trim().orEmpty()
        val outputPath = System.getenv("BETA_CONTEXT_RUNTIME_REPORT_FILE")?.trim().orEmpty()
        assumeTrue("Opt in with the exposed runtime, bound source cases, and a new output path",
            runtimePath.isNotEmpty() && sourcePath.isNotEmpty() && outputPath.isNotEmpty())

        val runtimeBytes = File(runtimePath).readBytes()
        val sourceBytes = File(sourcePath).readBytes()
        val authoringFile = File(sourcePath)
        val authoringBytes = sourceBytes
        val runtime = obj(JsonParser(runtimeBytes.toString(Charsets.UTF_8)).parseStrict())
        assertEquals("runtime_intent_dev_benchmark", str(runtime["artifact_type"]))
        assertEquals(GROCERY_INTENT_CONTEXT_CONTRACT, str(runtime["contract_version"]))
        assertEquals("legacy", str(runtime["generation_format"]))
        val runtimeRows = arr(runtime["cases"])
        val baselineSource = File(File(runtimePath).canonicalFile.parentFile,
            "nov02-context-basic100-gemini-frozen-private.json")
        val baselineInstructions = bindRuntimeOriginalInstructions(
            JsonParser(baselineSource.readText(Charsets.UTF_8)).parseStrict(), runtimeRows, int(runtime["denominator"]),
        )
        val runtimeById = runtimeRows.mapIndexed { index, value ->
            str(obj(value)["case_id"]) to (obj(value) to baselineInstructions[index])
        }.toMap()
        assertEquals(runtimeRows.size, runtimeById.size)

        val authoring = obj(JsonParser(authoringBytes.toString(Charsets.UTF_8)).parseStrict())
        val metadata = obj(authoring["metadata"])
        assertEquals(10, int(metadata["denominator"]))
        assertEquals("EXPOSED assisted-recovery DEV", str(metadata["classification"]))
        val authoredCases = arr(authoring["cases"]).map(::obj)
        assertEquals(10, authoredCases.size)
        val authoredIds = authoredCases.map { str(it["id"]) }
        val originalIds = authoredCases.map { str(it["original_case_id"]) }
        assertEquals(10, authoredIds.toSet().size)
        assertEquals(10, originalIds.toSet().size)
        require(authoredIds.none { it.endsWith("-control") || it.endsWith("-edited") })

        val eligibleRows = mutableListOf<Triple<Map<String, JsonValue>, String, String>>()
        val ineligibleIds = mutableListOf<String>()
        val mismatchIds = mutableListOf<String>()
        authoredCases.forEach { authored ->
            val id = str(authored["id"])
            val originalId = str(authored["original_case_id"])
            val eligible = authored["eligible"] == JsonValue.Bool(true)
            val original = str(authored["original_instruction"])
            val selected = runtimeById[originalId]
            require(selected != null) { "Assisted fixture references an unknown exposed baseline" }
            val (baseline, boundOriginal) = selected
            require(boundOriginal == original && str(baseline["original_case_id"]) == originalId &&
                str(baseline["status"]) == "ok" && str(obj(baseline["result"])["instruction"]) == original) {
                "Assisted original does not match the bound exposed baseline"
            }
            require(authored["eligible"] == JsonValue.Bool(true) || authored["eligible"] == JsonValue.Bool(false))
            if (!eligible) {
                ineligibleIds += id
                println("ASSISTED_RECOVERY_PREFLIGHT id=$id eligible=false held_quote_match=not_required")
                return@forEach
            }
            require(str(authored["gold_delta"]) == "none")
            require(authored["manual_scope_review_required"] == JsonValue.Bool(true))
            val response = GroceryIntentContextResponse.parse(
                encodeJson(contextRuntimeResponse(runtime, baseline)), original,
            )
            val assessment = response.assessForReview()
            val issues = when (assessment) {
                is GroceryIntentContextAssessment.Held -> assessment.blockingIssues
                is GroceryIntentContextAssessment.Prepared -> assessment.preparation.blockingIssues
            }
            val quoteText = str(authored["source_quote"])
            val issueMatches = issues.filter { it.source?.text == quoteText }.distinct()
            val matchedIssue = issueMatches.singleOrNull()
            val quote = matchedIssue?.source
            val replacement = str(authored["replacement"])
            val claimedInstruction = str(authored["instruction"])
            val sourceSpliceMatches = quote != null &&
                original.substring(0, quote.startUtf16) + replacement + original.substring(quote.endUtf16) == claimedInstruction
            println("ASSISTED_RECOVERY_PREFLIGHT id=$id eligible=true held_quote_match=${quote != null}")
            if (quote == null || !sourceSpliceMatches) {
                mismatchIds += id
                return@forEach
            }

            val initial = GroceryIntentRecoveryRecord.begin(original)
            var stored = initial
            fun cas(expected: GroceryIntentRecoveryRecord, updated: GroceryIntentRecoveryRecord): Boolean {
                if (stored != expected) return false
                if (expected == updated) return true
                if (!expected.acceptsSuccessor(updated)) return false
                stored = updated
                return true
            }
            val session = GroceryIntentScopedRecoverySession(
                initial = initial,
                quote = quote,
                isCurrent = { true },
                persist = ::cas,
                commit = ::cas,
            )
            assertTrue("Authored replacement must be editable", session.edit(replacement))
            val committed = requireNotNull(session.save()) { "Eligible recovery could not commit" }
            val outsideQuoteUnchanged = original.substring(0, quote.startUtf16) + replacement +
                original.substring(quote.endUtf16) == committed.instruction
            assertTrue("Eligible recovery must commit one exact quote replacement",
                committed.instruction == claimedInstruction &&
                    committed.originalInstruction == original && committed.revision == 1 &&
                    committed.dirty == null && stored == committed && committed.requestId == initial.requestId &&
                    outsideQuoteUnchanged)
            eligibleRows += Triple(authored, committed.instruction, requireNotNull(matchedIssue).kind.name)
        }

        // Fail closed before touching the output if any eligible source quote was not a real
        // coordinator blocking source or its authored splice differs from the declared draft.
        assertTrue("Eligible authored quote/source mismatches: ${mismatchIds.joinToString(",")}", mismatchIds.isEmpty())
        assertEquals(authoredCases.count { it["eligible"] == JsonValue.Bool(true) }, eligibleRows.size)
        assertEquals(authoredCases.size, eligibleRows.size + ineligibleIds.size)

        val output = File(outputPath).canonicalFile
        val runtimeFile = File(runtimePath).canonicalFile
        val sourceFile = File(sourcePath).canonicalFile
        require(output.parentFile == runtimeFile.parentFile && output != runtimeFile && output != sourceFile &&
            output != authoringFile.canonicalFile) { "Assisted recovery output must be a new runtime sibling" }
        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val outputCases = mutableListOf<JsonValue>()
        authoredCases.forEach { authored ->
            val originalId = str(authored["original_case_id"])
            val original = str(authored["original_instruction"])
            outputCases += JsonValue.Obj(mapOf(
                "id" to JsonValue.Str("${str(authored["id"])}-control"),
                "original_case_id" to JsonValue.Str(originalId),
                "arm" to JsonValue.Str("control"),
                "instruction" to JsonValue.Str(original),
            ))
        }
        eligibleRows.forEach { (authored, editedInstruction, _) ->
            outputCases += JsonValue.Obj(mapOf(
                "id" to JsonValue.Str("${str(authored["id"])}-edited"),
                "original_case_id" to JsonValue.Str(str(authored["original_case_id"])),
                "arm" to JsonValue.Str("edited"),
                "instruction" to JsonValue.Str(editedInstruction),
            ))
        }
        assertTrue(outputCases.size <= 20)
        val report = JsonValue.Obj(mapOf(
            "metadata" to JsonValue.Obj(mapOf(
                "classification" to JsonValue.Str("EXPOSED assisted-recovery DEV; not qualification"),
                "original_denominator" to JsonValue.Num("10"),
                "authoring_fixture_sha256" to JsonValue.Str(sha256(authoringBytes)),
                "runtime_artifact_sha256" to JsonValue.Str(sha256(runtimeBytes)),
                "ineligible_ids" to JsonValue.Arr(ineligibleIds.map(JsonValue::Str)),
                "eligible_edit_count" to JsonValue.Num(eligibleRows.size.toString()),
                "matched_issue_kind_by_case_id" to JsonValue.Obj(eligibleRows.associate { (authored, _, kind) ->
                    str(authored["id"]) to JsonValue.Str(kind)
                }),
                "catalogue_success_assumed" to JsonValue.Bool(false),
            )),
            "cases" to JsonValue.Arr(outputCases),
        ))
        java.nio.file.Files.write(output.toPath(), encodeJson(report).toByteArray(Charsets.UTF_8),
            java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
        println("ASSISTED_RECOVERY_INPUT_PREFLIGHT denominator=10 eligible=${eligibleRows.size} ineligible=${ineligibleIds.size} mismatch_ids=${mismatchIds.size} exported_cases=${outputCases.size} claim=exposed_dev_not_qualification")
    }

    @Test fun reportNarrationRemovalCounterfactual() {
        val fixturePath = System.getenv("BETA_CONTEXT_SCOPE_FIXTURE_FILE")?.trim().orEmpty()
        val runtimePaths = System.getenv("BETA_CONTEXT_SCOPE_RUNTIME_FILES")?.split(';')?.map(String::trim)
            ?.filter(String::isNotEmpty).orEmpty()
        val frozenPath = System.getenv("BETA_CONTEXT_SCOPE_CASES_FILE")?.trim().orEmpty()
        val reportPath = System.getenv("BETA_CONTEXT_SCOPE_REPORT_FILE")?.trim().orEmpty()
        assumeTrue("Opt in with fixture, five runtime files, frozen source, and new report path",
            fixturePath.isNotEmpty() && runtimePaths.size == 5 && frozenPath.isNotEmpty() && reportPath.isNotEmpty())

        fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val fixtureBytes = File(fixturePath).readBytes()
        assertEquals("7e0796efb94ab5fe09aa6e06008f4f3d139116103fa348cdfd5eee063989cc99", sha(fixtureBytes))
        val fixture = obj(JsonParser(fixtureBytes.toString(Charsets.UTF_8)).parseStrict())
        val fixtureMetadata = obj(fixture["metadata"])
        assertEquals(20, int(fixtureMetadata["denominator"]))
        assertEquals("EXPOSED context-scope DEV labels - NOT qualification", str(fixtureMetadata["classification"]))
        val authored = arr(fixture["cases"]).map(::obj)
        assertEquals(20, authored.size)
        val authoredById = authored.associateBy { str(it["id"]) }
        assertEquals(20, authoredById.size)

        val frozenBytes = File(frozenPath).readBytes()
        assertEquals("850ad469e33396c8ecacf21e7c7baf51f97610dba53ad2f6edaeef2b9bf2ea6e", sha(frozenBytes))
        val frozenDocument = JsonParser(frozenBytes.toString(Charsets.UTF_8)).parseStrict()
        val frozenCases = when (frozenDocument) {
            is JsonValue.Arr -> frozenDocument.items
            is JsonValue.Obj -> arr(obj(frozenDocument)["cases"])
            else -> error("Invalid frozen source cases")
        }
        assertEquals(100, frozenCases.size)
        val frozenById = frozenCases.associate { value ->
            val source = obj(value)
            sourceCaseId(if ("id" in source) source["id"] else source["case_id"]) to str(source["instruction"])
        }
        assertEquals(100, frozenById.size)

        val runtimeRecords = mutableListOf<Triple<Map<String, JsonValue>, Map<String, JsonValue>, String>>()
        val runtimeProviders = mutableSetOf<String>()
        val runtimeIds = mutableSetOf<String>()
        val runtimeHashes = mutableListOf<String>()
        runtimePaths.forEach { path ->
            val bytes = File(path).readBytes()
            runtimeHashes += sha(bytes)
            val root = obj(JsonParser(bytes.toString(Charsets.UTF_8)).parseStrict())
            assertEquals("runtime_intent_dev_benchmark", str(root["artifact_type"]))
            assertEquals(GROCERY_INTENT_CONTEXT_CONTRACT, str(root["contract_version"]))
            assertEquals("legacy", str(root["generation_format"]))
            val provider = str(root["provider"])
            assertTrue(provider in setOf("gemini", "deepseek", "openai"))
            runtimeProviders += provider
            val rows = arr(root["cases"])
            assertEquals(int(root["denominator"]), rows.size)
            val instructions = bindRuntimeOriginalInstructions(frozenDocument, rows, int(root["denominator"]))
            rows.forEachIndexed { index, value ->
                val row = obj(value)
                val id = str(row["case_id"])
                assertTrue("Runtime IDs must be unique across the five parts", runtimeIds.add(id))
                assertEquals("Runtime provider mismatch", provider, str(root["requested_provider"]))
                runtimeRecords += Triple(root, row, instructions[index])
            }
        }
        assertEquals("Exactly one provider is permitted", 1, runtimeProviders.size)
        assertEquals(100, runtimeRecords.size)
        assertEquals(100, runtimeIds.size)
        val provider = runtimeProviders.single()
        assertEquals(authoredById.keys, authoredById.keys.intersect(runtimeIds))
        val runtimeById = runtimeRecords.associateBy { str(it.second["case_id"]) }
        assertEquals(100, runtimeById.size)

        val caseRows = mutableListOf<JsonValue>()
        val stageCounts = sortedMapOf<String, Int>()
        authored.forEach { fixtureCase ->
            val id = str(fixtureCase["id"])
            val instruction = str(fixtureCase["instruction"])
            assertTrue("Fixture instruction must match frozen source by id",
                frozenById[id] == instruction)
            val annotations = contextScopeAnnotations(fixtureCase, instruction)
            val (runtimeRoot, runtimeRow, boundInstruction) = requireNotNull(runtimeById[id])
            assertTrue("Runtime source instruction must match fixture", instruction == boundInstruction)
            assertEquals(id, str(runtimeRow["original_case_id"]))
            assertEquals(instructionSha256(instruction), str(runtimeRow["case_input_sha256"]))
            val status = str(runtimeRow["status"])
            val resultObject = runtimeRow["result"]?.takeUnless { it == JsonValue.Null }
            val originalResponse = if (status == "ok" && resultObject != null) {
                try {
                    GroceryIntentContextResponse.parse(
                        encodeJson(contextRuntimeResponse(runtimeRoot, runtimeRow)), instruction,
                    )
                } catch (_: Exception) { null }
            } else null
            val itemSources = originalResponse?.boundItemSources().orEmpty()
            val modelContexts = if (status == "ok" && resultObject != null) {
                try { scopeRuntimeContexts(resultObject, instruction) } catch (_: Exception) { emptyList() }
            } else emptyList()
            val resultBefore = resultObject?.let(::encodeJson)
            val itemVectorBefore = resultObject?.let { encodeJson(requireNotNull(obj(it)["items"])) }
            val baselineDiagnostic = if (originalResponse != null && resultObject != null && modelContexts.size ==
                (obj(resultObject)["context"] as? JsonValue.Arr)?.items?.size) {
                diagnoseScopeCase(id, instruction, resultObject, runtimeRow, modelContexts).row
            } else JsonValue.Null
            if (baselineDiagnostic != JsonValue.Null) {
                val actual = requireNotNull(originalResponse).assessForReview()
                val actualIssues = when (actual) {
                    is GroceryIntentContextAssessment.Prepared -> actual.preparation.blockingIssues
                    is GroceryIntentContextAssessment.Held -> actual.blockingIssues
                }
                assertEquals("Original production assessment status must be preserved",
                    if (actual is GroceryIntentContextAssessment.Prepared) "prepared_not_catalogue_verified" else "semantic_held",
                    str(obj(baselineDiagnostic)["preparation_status"]))
                assertEquals("Original production assessment issues must be preserved",
                    actualIssues.map { it.kind.name }.distinct().sorted(), diagnosticIssueKinds(baselineDiagnostic))
            }
            val operation = if (status != "ok" || resultObject == null) {
                NarrationRemovalResult("upstream_error", null, emptyList(), 0)
            } else narrationRemovalCounterfactual(instruction, annotations, itemSources, modelContexts)
            val boundedOperation = if (status == "ok" && baselineDiagnostic == JsonValue.Null &&
                operation.status != "upstream_error") operation.copy(status = "rebind_rejected") else operation
            stageCounts[boundedOperation.status] = (stageCounts[boundedOperation.status] ?: 0) + 1
            val syntheticDiagnostic = if (boundedOperation.status == "replayed" && resultObject != null) {
                diagnoseScopeCase(id, requireNotNull(boundedOperation.instruction), resultObject, runtimeRow,
                    boundedOperation.retainedContexts, model = "synthetic-narration-removal").row
            } else JsonValue.Null
            val originalPreserved = resultObject == null || resultBefore == encodeJson(resultObject)
            val itemVectorUnchanged = resultObject == null || itemVectorBefore == encodeJson(requireNotNull(obj(resultObject)["items"]))
            assertTrue("Offline counterfactual must not mutate source result", originalPreserved)
            assertTrue("Offline counterfactual must retain the complete item vector", itemVectorUnchanged)
            caseRows += JsonValue.Obj(mapOf(
                "case_id" to JsonValue.Str(id),
                "stage" to JsonValue.Str(boundedOperation.status),
                "baseline_assessment_diagnostics" to baselineDiagnostic,
                "synthetic_assessment_diagnostics" to syntheticDiagnostic,
                "removed_span_count" to JsonValue.Num(operation.removedSpanCount.toString()),
                "dropped_context_kinds" to JsonValue.Arr(if (boundedOperation.status == "replayed")
                    modelContexts.filter { original -> boundedOperation.retainedContexts.none {
                        it.kind == original.kind && it.text == original.text
                    } }.map { it.kind }.distinct().sorted().map(JsonValue::Str) else emptyList()),
                "original_preserved" to JsonValue.Bool(originalPreserved && operation.originalPreserved),
                "item_vector_unchanged" to JsonValue.Bool(itemVectorUnchanged && operation.itemsUnchanged),
                "baseline_issue_kinds" to JsonValue.Arr(diagnosticIssueKinds(baselineDiagnostic).map(JsonValue::Str)),
                "synthetic_issue_kinds" to JsonValue.Arr(diagnosticIssueKinds(syntheticDiagnostic).map(JsonValue::Str)),
                "newly_issue_free_unblocked_unscored" to JsonValue.Bool(
                    newlyUnblockedUnscored(boundedOperation.status, baselineDiagnostic, syntheticDiagnostic)),
            ))
        }
        assertEquals(20, caseRows.size)
        val output = File(reportPath).canonicalFile
        require(output.parentFile == runtimePaths.map { File(it).canonicalFile.parentFile }.distinct().single() &&
            runtimePaths.none { output == File(it).canonicalFile } && output != File(fixturePath).canonicalFile &&
            output != File(frozenPath).canonicalFile) { "Report must be a new sibling of the runtime artifacts" }
        val report = JsonValue.Obj(mapOf(
            "metadata" to JsonValue.Obj(mapOf(
                "claim" to JsonValue.Str("EXPOSED synthetic-narration-removal validator counterfactual only; not a user edit/model result/semantic/cart/qualification"),
                "denominator" to JsonValue.Num("20"),
                "provider" to JsonValue.Str(provider),
                "fixture_sha256" to JsonValue.Str(sha(fixtureBytes)),
                "frozen_source_sha256" to JsonValue.Str(sha(frozenBytes)),
                "runtime_sha256" to JsonValue.Arr(runtimeHashes.map(JsonValue::Str)),
                "stage_counts" to JsonValue.Obj(stageCounts.mapValues { JsonValue.Num(it.value.toString()) }),
                "unblocked_unscored_count" to JsonValue.Num(caseRows.count {
                    obj(it)["newly_issue_free_unblocked_unscored"] == JsonValue.Bool(true)
                }.toString()),
                "catalogue_or_cart_check_run" to JsonValue.Bool(false),
                "annotations_are_oracle_assumptions_not_production_safety_authority" to JsonValue.Bool(true),
            )),
            "cases" to JsonValue.Arr(caseRows),
        ))
        java.nio.file.Files.write(output.toPath(), encodeJson(report).toByteArray(Charsets.UTF_8),
            java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
        println("NARRATION_REMOVAL_COUNTERFACTUAL provider=$provider denominator=20 stages=$stageCounts claim=exposed_synthetic_not_qualification")
    }

    private data class ScopeAnnotation(val text: String, val label: String, val startUtf16: Int, val endUtf16: Int)
    private data class ScopeContext(val kind: String, val text: String, val startUtf16: Int, val endUtf16: Int) {
        fun quote() = GroceryIntentReviewV2Quote(text, startUtf16, endUtf16)
    }
    private data class NarrationRemovalResult(
        val status: String,
        val instruction: String?,
        val retainedContexts: List<ScopeContext>,
        val removedSpanCount: Int,
        val originalPreserved: Boolean = true,
        val itemsUnchanged: Boolean = true,
    )

    private fun contextScopeAnnotations(case: Map<String, JsonValue>, instruction: String): List<ScopeAnnotation> {
        val spans = arr(case["context_spans"]).map { value ->
            val annotation = obj(value)
            val text = str(annotation["text"])
            require(str(annotation["label"]) in setOf("NARRATION", "OBLIGATION", "AMBIGUOUS"))
            val bound = requireNotNull(bindGroceryIntentProductSource(instruction, text, maxLength = 6000)) {
                "Fixture context span must bind uniquely"
            }
            require(bound.startUtf16 >= 0 && bound.endUtf16 <= instruction.length &&
                instruction.substring(bound.startUtf16, bound.endUtf16) == text)
            ScopeAnnotation(text, str(annotation["label"]), bound.startUtf16, bound.endUtf16)
        }.sortedBy { it.startUtf16 }
        spans.forEachIndexed { index, span ->
            require(index == 0 || spans[index - 1].endUtf16 <= span.startUtf16) { "Fixture spans overlap" }
        }
        return spans
    }

    private fun scopeRuntimeContexts(result: JsonValue, instruction: String): List<ScopeContext> {
        val draft = obj(result)
        require(str(draft["instruction"]) == instruction)
        return arr(draft["context"]).map { value ->
            val entry = obj(value)
            val source = obj(entry["source"])
            val quote = GroceryIntentReviewV2Quote(str(source["text"]), int(source["start_utf16"]), int(source["end_utf16"]))
            require(bindGroceryIntentProductSource(instruction, quote.text, maxLength = 320) == quote)
            ScopeContext(str(entry["kind"]), quote.text, quote.startUtf16, quote.endUtf16)
        }
    }

    private fun diagnoseScopeCase(
        id: String, instruction: String, result: JsonValue,
        runtimeRow: Map<String, JsonValue>, contexts: List<ScopeContext>, model: String? = null,
    ): CompleteDraftDiagnosticCaseResult {
        val draft = obj(result)
        val items = arr(draft["items"])
        val contextRows = contexts.map { context ->
            JsonValue.Obj(mapOf("kind" to JsonValue.Str(context.kind),
                "source_text" to JsonValue.Str(context.text)))
        }
        val diagnostic = JsonValue.Obj(mapOf(
            "case_id" to JsonValue.Str(id), "instruction" to JsonValue.Str(instruction),
            "items" to JsonValue.Arr(items), "context" to JsonValue.Arr(contextRows),
            "expected_decision" to JsonValue.Str("unknown"), "expected_issue_codes" to JsonValue.Arr(emptyList()),
            "notes" to JsonValue.Str("offline scope diagnostic"),
        ))
        // Preserve access to the original result for a privacy-safe equality assertion.
        val originalResult = runtimeRow["result"]
        val rebuilt = completeDraftDiagnosticResponse(obj(diagnostic), instruction, model)
        assertEquals("No original draft field except instruction/context may change",
            draft - setOf("instruction", "context"), obj(obj(rebuilt)["draft"]) - setOf("instruction", "context"))
        assertTrue("Synthetic response must preserve every item field and source byte-for-byte",
            encodeJson(JsonValue.Arr(items)) == encodeJson(requireNotNull(obj(obj(rebuilt)["draft"])["items"])))
        val completed = diagnoseCompleteDraftCase(diagnostic, model)
        assertTrue("Original runtime result must remain unchanged",
            originalResult == null || encodeJson(originalResult) == encodeJson(requireNotNull(runtimeRow["result"])))
        return completed
    }

    private fun diagnosticIssueKinds(diagnostics: JsonValue): List<String> {
        if (diagnostics == JsonValue.Null) return emptyList()
        val row = obj(diagnostics)
        return arr(row["blocking_issues"]).mapNotNull { value ->
            val issue = obj(value)
            (issue["kind"] as? JsonValue.Str)?.value
        }.distinct().sorted()
    }

    private fun newlyUnblockedUnscored(stage: String, baseline: JsonValue, synthetic: JsonValue): Boolean {
        if (stage != "replayed" || baseline == JsonValue.Null || synthetic == JsonValue.Null) return false
        val baselineStatus = str(obj(baseline)["preparation_status"])
        val syntheticRow = obj(synthetic)
        val syntheticUnblocked = str(syntheticRow["preparation_status"]) == "prepared_not_catalogue_verified" &&
            arr(syntheticRow["blocking_issues"]).isEmpty()
        val baselineAssessed = baselineStatus in setOf("prepared_not_catalogue_verified", "semantic_held")
        val baselineAlreadyUnblocked = baselineStatus == "prepared_not_catalogue_verified" &&
            arr(obj(baseline)["blocking_issues"]).isEmpty()
        return baselineAssessed && !baselineAlreadyUnblocked && syntheticUnblocked
    }

    private fun narrationRemovalCounterfactual(
        instruction: String,
        annotations: List<ScopeAnnotation>,
        itemSources: List<GroceryIntentReviewV2Quote>,
        originalContexts: List<ScopeContext>,
    ): NarrationRemovalResult {
        val removals = annotations.filter { it.label == "NARRATION" }
        if (removals.isEmpty()) return NarrationRemovalResult("no_narration", null, emptyList(), 0)
        val revision0 = runCatching { GroceryIntentRequestRevision.begin(instruction) }.getOrNull()
            ?: return NarrationRemovalResult("rebind_rejected", null, emptyList(), removals.size)
        val exactCoordinates = annotations.all { annotation ->
            bindGroceryIntentProductSource(instruction, annotation.text, maxLength = 6000) ==
                GroceryIntentReviewV2Quote(annotation.text, annotation.startUtf16, annotation.endUtf16)
        } && itemSources.all { source ->
            bindGroceryIntentProductSource(instruction, source.text, maxLength = 6000) == source
        } && originalContexts.all { context ->
            bindGroceryIntentProductSource(instruction, context.text, maxLength = 6000) == context.quote()
        }
        if (!exactCoordinates || annotations.any { annotation ->
                annotations.count { it.text == annotation.text } != 1 ||
                    annotations.any { other -> other !== annotation &&
                        annotation.startUtf16 < other.endUtf16 && other.startUtf16 < annotation.endUtf16 }
            }) return NarrationRemovalResult("rebind_rejected", null, emptyList(), removals.size)
        if (removals.any { removal -> itemSources.any { it.startUtf16 < removal.endUtf16 && removal.startUtf16 < it.endUtf16 } })
            return NarrationRemovalResult("item_overlap", null, emptyList(), removals.size)
        if (removals.any { removal -> narrationDeletionHasGuard(instruction.substring(removal.startUtf16, removal.endUtf16)) })
            return NarrationRemovalResult("label_rejected", null, emptyList(), removals.size)
        val retained = mutableListOf<ScopeContext>()
        originalContexts.forEach { context ->
            val quote = context.quote()
            val overlaps = removals.filter { it.startUtf16 < quote.endUtf16 && quote.startUtf16 < it.endUtf16 }
            if (overlaps.isEmpty()) retained += context
            else if (overlaps.none { it.startUtf16 <= quote.startUtf16 && it.endUtf16 >= quote.endUtf16 })
                return NarrationRemovalResult("entangled", null, emptyList(), removals.size)
        }
        var revision = revision0
        removals.sortedByDescending { it.startUtf16 }.forEach { removal ->
            val quote = GroceryIntentReviewV2Quote(removal.text, removal.startUtf16, removal.endUtf16)
            revision = revision.replace(revision, quote, "")
                ?: return NarrationRemovalResult("rebind_rejected", null, emptyList(), removals.size)
        }
        val revised = revision.instruction
        if (revised != removals.sortedByDescending { it.startUtf16 }.fold(instruction) { text, span ->
                text.removeRange(span.startUtf16, span.endUtf16)
            }) return NarrationRemovalResult("rebind_rejected", null, emptyList(), removals.size)
        val rebasedContexts = retained.map { context ->
            val shift = removals.filter { it.endUtf16 <= context.startUtf16 }.sumOf { it.endUtf16 - it.startUtf16 }
            val shiftedStart = context.startUtf16 - shift
            val quoteText = context.text
            val bound = bindGroceryIntentProductSource(revised, quoteText, maxLength = 320)
                ?: return NarrationRemovalResult("rebind_rejected", null, emptyList(), removals.size)
            if (bound.text != quoteText || bound.startUtf16 != shiftedStart ||
                bound.endUtf16 != context.endUtf16 - shift) {
                return NarrationRemovalResult("rebind_rejected", null, emptyList(), removals.size)
            }
            context.copy(startUtf16 = bound.startUtf16, endUtf16 = bound.endUtf16)
        }
        val rebasedItemSources = itemSources.map { source ->
            val shift = removals.filter { it.endUtf16 <= source.startUtf16 }.sumOf { it.endUtf16 - it.startUtf16 }
            val bound = bindGroceryIntentProductSource(revised, source.text, maxLength = 6000)
                ?: return NarrationRemovalResult("rebind_rejected", null, emptyList(), removals.size)
            if (bound.startUtf16 != source.startUtf16 - shift || bound.endUtf16 != source.endUtf16 - shift ||
                bound.text != source.text) return NarrationRemovalResult("rebind_rejected", null, emptyList(), removals.size)
            bound
        }
        val retainedAnnotations = annotations.filter { it.label != "NARRATION" }
        val annotationsRebound = retainedAnnotations.all { annotation ->
            val shift = removals.filter { it.endUtf16 <= annotation.startUtf16 }.sumOf { it.endUtf16 - it.startUtf16 }
            val bound = bindGroceryIntentProductSource(revised, annotation.text, maxLength = 6000)
            bound != null && bound.text == annotation.text && bound.startUtf16 == annotation.startUtf16 - shift &&
                bound.endUtf16 == annotation.endUtf16 - shift
        }
        if (rebasedItemSources.size != itemSources.size || !annotationsRebound)
            return NarrationRemovalResult("rebind_rejected", null, emptyList(), removals.size)
        return NarrationRemovalResult("replayed", revised, rebasedContexts, removals.size,
            originalPreserved = revision.originalInstruction == instruction, itemsUnchanged = true)
    }

    private fun narrationDeletionHasGuard(text: String): Boolean =
        groceryIntentContainsNumericAtom(text) || groceryIntentPropertiesIn(text).isNotEmpty() ||
            propertyHasUnprovedNegation(text) || intentV2HasCorrectionCue(text) ||
            groceryIntentClosedRequestShell(text) || groceryIntentClosedPurchaseSuffix(text) ||
            groceryIntentClosedHindiRequestRanges(text).isNotEmpty() || groceryIntentUncertainScope.containsMatchIn(text)

    @Test fun narrationCounterfactualRejectsItemOverlapAndPartialContextEntanglement() {
        val instruction = "please get milk"
        val narration = requireNotNull(bindGroceryIntentProductSource(instruction, "please", 6000))
        val milk = requireNotNull(bindGroceryIntentProductSource(instruction, "milk", 6000))
        val annotation = ScopeAnnotation("please", "NARRATION", narration.startUtf16, narration.endUtf16)
        assertEquals("item_overlap", narrationRemovalCounterfactual(instruction, listOf(annotation),
            listOf(narration), emptyList()).status)
        val partial = ScopeContext("background", "please get", 0, 10)
        assertEquals("entangled", narrationRemovalCounterfactual(instruction, listOf(annotation),
            listOf(milk), listOf(partial)).status)
    }

    @Test fun narrationCounterfactualRejectsNumericAndPropertyLabels() {
        listOf("one", "organic").forEach { marked ->
            val instruction = "$marked milk"
            val bound = requireNotNull(bindGroceryIntentProductSource(instruction, marked, 6000))
            val span = ScopeAnnotation(marked, "NARRATION", bound.startUtf16, bound.endUtf16)
            assertEquals("label_rejected", narrationRemovalCounterfactual(instruction, listOf(span),
                emptyList(), emptyList()).status)
        }
    }

    @Test fun narrationCounterfactualRebindsRetainedContextAndPreservesOriginalAndItems() {
        val instruction = "😀 please get milk today"
        val narration = requireNotNull(bindGroceryIntentProductSource(instruction, "please", 6000))
        val milk = requireNotNull(bindGroceryIntentProductSource(instruction, "milk", 6000))
        val today = requireNotNull(bindGroceryIntentProductSource(instruction, "today", 6000))
        val result = narrationRemovalCounterfactual(instruction,
            listOf(ScopeAnnotation("please", "NARRATION", narration.startUtf16, narration.endUtf16),
                ScopeAnnotation("today", "OBLIGATION", today.startUtf16, today.endUtf16)),
            listOf(milk), listOf(ScopeContext("fulfillment", today.text, today.startUtf16, today.endUtf16)))
        assertEquals("replayed", result.status)
        assertEquals("😀  get milk today", result.instruction)
        assertTrue(result.originalPreserved)
        assertTrue(result.itemsUnchanged)
        val rebound = requireNotNull(bindGroceryIntentProductSource(requireNotNull(result.instruction), "today", 320))
        assertEquals(today.startUtf16 - "please".length, rebound.startUtf16)
        assertEquals("fulfillment", result.retainedContexts.single().kind)
        val item = JsonValue.Obj(mapOf(
            "name" to JsonValue.Str("milk"), "quantity" to JsonValue.Null,
            "quantity_unit" to JsonValue.Str("unspecified"), "pack_value" to JsonValue.Null,
            "pack_unit" to JsonValue.Str("unspecified"), "required" to JsonValue.Arr(emptyList()),
            "excluded" to JsonValue.Arr(emptyList()), "source_text" to JsonValue.Str("milk"),
            "needs_clarification" to JsonValue.Bool(false),
        ))
        val revised = requireNotNull(result.instruction)
        val syntheticCase = mapOf(
            "instruction" to JsonValue.Str(revised), "items" to JsonValue.Arr(listOf(item)),
            "context" to JsonValue.Arr(result.retainedContexts.map { context -> JsonValue.Obj(mapOf(
                "kind" to JsonValue.Str(context.kind), "source_text" to JsonValue.Str(context.text),
            )) }),
        )
        val envelope = completeDraftDiagnosticResponse(syntheticCase, revised, "synthetic-narration-removal")
        assertTrue("Synthetic marker must remain diagnostic-only",
            str(obj(envelope)["model"]) == "synthetic-narration-removal")
        val parsed = GroceryIntentContextResponse.parse(encodeJson(envelope), revised)
        parsed.assessForReview() // Revalidation only; no cart or catalogue path is invoked.
    }

    @Test fun narrationCounterfactualRejectsNonUniqueAnnotationBinding() {
        val instruction = "please milk, please rice"
        val repeated = ScopeAnnotation("please", "NARRATION", 0, 6)
        assertEquals("rebind_rejected", narrationRemovalCounterfactual(instruction, listOf(repeated),
            emptyList(), emptyList()).status)
    }

    @Test fun narrationCounterfactualDoesNotCountParseHeldAsIssueFree() {
        fun assessment(status: String) = JsonValue.Obj(mapOf(
            "preparation_status" to JsonValue.Str(status),
            "blocking_issues" to JsonValue.Arr(emptyList()),
        ))
        assertFalse(newlyUnblockedUnscored("replayed", assessment("semantic_held"), assessment("parse_held")))
        assertFalse(newlyUnblockedUnscored("replayed", assessment("prepared_not_catalogue_verified"),
            assessment("prepared_not_catalogue_verified")))
        assertTrue(newlyUnblockedUnscored("replayed", assessment("semantic_held"),
            assessment("prepared_not_catalogue_verified")))
    }

    @Test fun runtimeSourceBindingChecksOriginalIdDenominatorAndUtf8Hash() {
        val firstInstruction = "synthetic 2 दूध 😀"
        val source = JsonValue.Obj(mapOf("cases" to JsonValue.Arr(listOf(
            sourceCase("case-a", firstInstruction),
            sourceCase("case-b", "synthetic 1 bread"),
        ))))
        val goodRow = runtimeRow("case-a", "case-a", instructionSha256(firstInstruction))

        assertEquals(listOf(firstInstruction), bindRuntimeOriginalInstructions(source, listOf(goodRow), 1))
        assertThrows(IllegalArgumentException::class.java) {
            bindRuntimeOriginalInstructions(source, listOf(runtimeRow("case-a", "case-b",
                instructionSha256(firstInstruction))), 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            bindRuntimeOriginalInstructions(source, listOf(runtimeRow("case-a", "case-a", "0".repeat(64))), 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            bindRuntimeOriginalInstructions(source, listOf(goodRow), 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            bindRuntimeOriginalInstructions(source, listOf(goodRow, goodRow), 2)
        }
        val duplicateSource = JsonValue.Obj(mapOf("cases" to JsonValue.Arr(listOf(
            sourceCase("case-a", firstInstruction), sourceCase("case-a", "other instruction"),
        ))))
        assertThrows(IllegalArgumentException::class.java) {
            bindRuntimeOriginalInstructions(duplicateSource, listOf(goodRow), 1)
        }
    }

    @Test fun reportCandidateDenialFloorOnOriginalUnownedIntervals() {
        val path = System.getenv("BETA_CONTEXT_DIAGNOSTIC_FILE")?.trim().orEmpty()
        assumeTrue("Opt in with BETA_CONTEXT_DIAGNOSTIC_FILE", path.isNotEmpty())
        val root = obj(JsonParser(File(path).readText(Charsets.UTF_8)).parseStrict())
        val cases = arr(root["cases"])
        val counts = sortedMapOf<String, Int>()
        fun inc(k: String) { counts[k] = (counts[k] ?: 0) + 1 }
        var prepared = 0; var held = 0; var unresolved = 0; var missingQuantityItems = 0
        var missingQuantityBaskets = 0; var allGapsPass = 0; var anyDenied = 0; var allDenied = 0
        var uncoveredGapPass = 0; var recognizedNeutralGap = 0
        var bindingHeld = 0; var gapBaskets = 0; var noGapBaskets = 0
        var allUncoveredPass = 0; var allUncoveredPassWithQuantityProof = 0
        cases.forEach { value ->
            val row = obj(value)
            if (str(row["preparation_status"]) != "ready") { inc("not_ready"); return@forEach }
            val instruction = str(row["instruction"])
            val parsed = try {
                val draft = GroceryIntentResponse.parse(str(row["response_json"]), instruction).draft
                draft to draft.prepareForReview()
            } catch (_: IllegalArgumentException) {
                inc("prepare_held"); held++; return@forEach
            }
            val draft = parsed.first
            val result = parsed.second
            prepared++
            unresolved += result.unresolvedText.size
            val missing = result.items.count { it.requiresIntentQuantityProof && it.intentQuantityProvenance == null }
            missingQuantityItems += missing
            if (missing > 0) missingQuantityBaskets++
            result.items.filter { it.requiresIntentQuantityProof && it.intentQuantityProvenance == null }.forEach { item ->
                inc("missing_proof_quantity_${item.quantity.javaClass.simpleName}")
                if (!groceryIntentSourceClauseContextProven(instruction, item.rawText, item.rawText.length))
                    inc("missing_proof_original_clause_context")
                // Counterfactual diagnostic ONLY: this cropped instruction must
                // never be used for real preparation or to authorize an action.
                val isolated = item.copy(requiresIntentQuantityProof = false).withLegacySourceEvidence(item.rawText)
                if (isolated.intentQuantityProvenance != null) inc("missing_proof_isolated_row_would_bind")
            }
            result.items.forEachIndexed { index, item ->
                if (item.requiresIntentQuantityProof && item.intentQuantityProvenance == null) {
                    val pending = GroceryIntentPendingCountWitness.compile(instruction, index, item)
                    if (pending != null && pending.matches(instruction, index, item))
                        inc("missing_proof_original_pending_witness")
                    else if (item.unprovenIdentityScope) inc("pending_witness_held_identity_scope")
                    else if (!groceryIntentSourceClauseEndProven(instruction, item.rawText, item.rawText.length))
                        inc("pending_witness_held_original_end")
                    else inc("pending_witness_held_local_evidence")
                    // Unlike the counterfactual above this uses the complete
                    // original instruction and must leave the row non-executable.
                    assertEquals(null, item.intentQuantityProvenance)
                }
            }
            val quotes = draft.items.map { item ->
                bindGroceryIntentProductSource(instruction, item.sourceText, maxLength = 6000)
            }
            if (quotes.any { it == null } || quotes.filterNotNull().sortedBy { it.startUtf16 }
                    .zipWithNext().any { (a,b) -> a.endUtf16 > b.startUtf16 }) {
                inc("ambiguous_or_overlapping_binding"); bindingHeld++; return@forEach
            }
            val ordered = quotes.filterNotNull().sortedBy { it.startUtf16 }
            val coverageSpans = ordered.map { GroceryIntentCoverageSpan(it.startUtf16, it.endUtf16) }
            val neutralSpans = neutralGroceryIntentContextSpans(instruction, coverageSpans)
            val uncovered = uncoveredGroceryIntentRangesBySpan(instruction, coverageSpans + neutralSpans)
            val intervals = mutableListOf<Pair<GroceryIntentCoverageSpan, String>>(); var cursor = 0
            (coverageSpans + listOf(GroceryIntentCoverageSpan(instruction.length, instruction.length))).forEach { span ->
                if (span.startUtf16 > cursor) {
                    val gapSpan = GroceryIntentCoverageSpan(cursor, span.startUtf16)
                    val gap = instruction.substring(gapSpan.startUtf16, gapSpan.endUtf16)
                    if (gap.any { it.isLetterOrDigit() }) intervals += gapSpan to gap
                }
                cursor = span.endUtf16
            }
            if (intervals.isEmpty()) { inc("no_nontrivial_gaps"); noGapBaskets++; return@forEach }
            gapBaskets++
            var deniedCount = 0; var hasUncoveredPass = false; var uncoveredDenied = false
            intervals.forEach { (span, gap) ->
                val properties = groceryIntentPropertiesIn(gap)
                val productTokens = ProductLexicon.knownProductTokens.any { (_, tokens) ->
                    val words = ProductLexicon.tokenize(gap)
                    tokens.isNotEmpty() && words.containsAll(tokens)
                }
                val reasons = listOf(
                    "numeric" to groceryIntentContainsNumericAtom(gap),
                    "correction" to intentV2HasCorrectionCue(gap),
                    "uncertain" to groceryIntentUncertainScope.containsMatchIn(gap),
                    "properties" to properties.isNotEmpty(),
                    "unproved_negation" to propertyHasUnprovedNegation(gap),
                    "nominal_predicate" to groceryIntentHasNominalClausePredicate(gap),
                    "product_token" to productTokens,
                    "bare_product_candidate" to groceryIntentRetailNominalValid(gap),
                    "hindi_request" to groceryIntentClosedHindiRequestRanges(gap).isNotEmpty(),
                )
                reasons.filter { it.second }.forEach { inc("gap_denial_${it.first}") }
                val denied = reasons.any { it.second }
                val relevant = uncovered.any { it.startUtf16 < span.endUtf16 && it.endUtf16 > span.startUtf16 }
                if (relevant && denied) uncoveredDenied = true
                if (denied) { deniedCount++; inc("gap_any_denial") }
                else if (relevant) { hasUncoveredPass = true; inc("uncovered_gap_pass") }
                else { recognizedNeutralGap++; inc("recognized_neutral_gap_pass") }
            }
            if (deniedCount > 0) anyDenied++
            if (deniedCount == intervals.size) allDenied++
            if (deniedCount == 0) allGapsPass++
            if (hasUncoveredPass) uncoveredGapPass++
            if (hasUncoveredPass && !uncoveredDenied) {
                allUncoveredPass++
                if (missing == 0) allUncoveredPassWithQuantityProof++
            }
        }
        assertEquals(cases.size, prepared + held + (counts["not_ready"] ?: 0))
        assertEquals(prepared, bindingHeld + gapBaskets + noGapBaskets)
        assertEquals(gapBaskets, allGapsPass + anyDenied)
        println("context_diagnostic_counts=$counts prepared=$prepared prepare_held=$held binding_held=$bindingHeld unresolved=$unresolved quantity_proof_missing_items=$missingQuantityItems quantity_proof_missing_baskets=$missingQuantityBaskets all_gaps_pass_denial_baskets=$allGapsPass any_gap_denied_baskets=$anyDenied all_gaps_denied_baskets=$allDenied uncovered_gap_pass_baskets=$uncoveredGapPass recognized_neutral_gap_passes=$recognizedNeutralGap all_uncovered_gaps_pass_baskets=$allUncoveredPass all_uncovered_gaps_pass_with_quantity_proof=$allUncoveredPassWithQuantityProof")
    }

    @Test fun completeDraftDiagnosticUsesOnlyDraftAndOriginalContextOffsets() {
        val first = completeDraftCase("audit-a", "consistent", "NOTE_A", contextQuote = "milk")
        val alternateGold = completeDraftCase("audit-a", "needs_review", "NOTE_B", contextQuote = "milk")
        val firstResult = diagnoseCompleteDraftCase(first)
        val alternateResult = diagnoseCompleteDraftCase(alternateGold)
        assertEquals(firstResult.row, alternateResult.row)
        assertEquals(str(obj(firstResult.row)["preparation_status"]), str(obj(alternateResult.row)["preparation_status"]))
        assertEquals(obj(firstResult.row)["blocking_issues"], obj(alternateResult.row)["blocking_issues"])
        assertEquals(obj(firstResult.row)["preparation_diagnostics"], obj(alternateResult.row)["preparation_diagnostics"])
        val quote = requireNotNull(firstResult.preparation).proposals.single().source
        assertEquals(14, quote.startUtf16) // Emoji is two UTF-16 code units before the bound quote.
        assertEquals(18, quote.endUtf16)
        val reportText = encodeJson(firstResult.row)
        assertTrue(!reportText.contains("NOTE_A") && !reportText.contains("please get") && !reportText.contains("milk"))
        val blockingRows = arr(obj(firstResult.row)["blocking_issues"]).map(::obj)
        assertTrue("blocking details expose the source's UTF-16 offset, not raw text",
            blockingRows.any { int(it["source_start_utf16"]) == quote.startUtf16 && int(it["source_end_utf16"]) == quote.endUtf16 })
    }

    @Test fun completeDraftDiagnosticRetainsDenominatorForParseHeldRows() {
        val valid = completeDraftCase("audit-good", "consistent", "note")
        val malformed = completeDraftCase("audit-held", "needs_review", "note", contextQuote = "not in request")
        val preparationHeld = completeDraftCase("audit-preparation-held", "needs_review", "note", needsClarification = true)
        val fixture = JsonValue.Arr(listOf(valid, malformed, preparationHeld))
        val report = completeDraftDiagnosticReport(fixture, "synthetic-fixture".toByteArray())
        val reportObject = obj(report)
        assertEquals(3, int(reportObject["denominator"]))
        assertEquals(1, int(obj(obj(reportObject["preparation_status_counts"])["prepared_not_catalogue_verified"])["count"]))
        val rows = arr(reportObject["cases"])
        assertEquals("prepared_not_catalogue_verified", str(obj(rows[0])["preparation_status"]))
        assertEquals("parse_held", str(obj(rows[1])["preparation_status"]))
        assertEquals("semantic_held", str(obj(rows[2])["preparation_status"]))
        assertTrue(arr(obj(rows[0])["preparation_diagnostics"]).isNotEmpty())
        assertTrue(arr(obj(rows[0])["prepared_item_diagnostics"]).isNotEmpty())
        assertEquals(JsonValue.Null, obj(rows[1])["preparation_diagnostics"])
        assertTrue(arr(obj(rows[2])["preparation_diagnostics"]).isNotEmpty())
        assertEquals(JsonValue.Null, obj(rows[2])["prepared_item_diagnostics"])
        assertEquals(1, int(obj(rows[2])["retained_source_item_count"]))
        assertEquals(listOf(0), arr(obj(rows[2])["unevaluated_item_rows"]).map(::int))
        assertTrue(arr(obj(rows[2])["blocking_issues"]).isNotEmpty())
        assertEquals(3, rows.size)
        assertTrue(!encodeJson(report).contains("not in request") && !encodeJson(report).contains("milk"))
    }

    @Test fun reportCompleteDraftRuntimePreparationAccounting() {
        val path = System.getenv("BETA_CONTEXT_COMPLETE_DRAFT_FILE")?.trim().orEmpty()
        val reportPath = System.getenv("BETA_CONTEXT_COMPLETE_DRAFT_REPORT_FILE")?.trim().orEmpty()
        assumeTrue("Opt in with BETA_CONTEXT_COMPLETE_DRAFT_FILE and BETA_CONTEXT_COMPLETE_DRAFT_REPORT_FILE",
            path.isNotEmpty() && reportPath.isNotEmpty())
        val input = File(path).canonicalFile
        val output = File(reportPath).canonicalFile
        require(output.parentFile == input.parentFile && output != input) {
            "Complete draft report must be a new sibling of its input"
        }
        val bytes = input.readBytes()
        val root = obj(JsonParser(bytes.toString(Charsets.UTF_8)).parseStrict())
        require(root.keys == setOf("schema", "cases") && str(root["schema"]) == "complete-draft-audit-v1") {
            "Invalid complete draft fixture schema"
        }
        val cases = arr(root["cases"])
        require(cases.size == 60) { "Complete draft diagnostic requires the full 60-case cohort" }
        val ids = cases.map { str(obj(it)["case_id"]) }
        require(ids.size == ids.toSet().size) { "Duplicate complete draft case id" }
        val report = completeDraftDiagnosticReport(JsonValue.Arr(cases), bytes)
        require(MessageDigest.getInstance("SHA-256").digest(input.readBytes()).contentEquals(
            MessageDigest.getInstance("SHA-256").digest(bytes))) { "Complete draft input changed during diagnostic" }
        java.nio.file.Files.write(output.toPath(), encodeJson(report).toByteArray(Charsets.UTF_8),
            java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
        val reportRoot = obj(report)
        println("complete_draft_context_diagnostic denominator=${int(reportRoot["denominator"])} " +
            "status_counts=${obj(reportRoot["preparation_status_counts"]).mapValues { int(obj(it.value)["count"]) }} " +
            "input_sha256=${str(reportRoot["input_sha256"])} report_written=true upper_bound_only=true")
    }

    @Test fun nameReadingAdapterExcludesGoldNotesAndTargetFromActualContextAssessment() {
        val original = nameReadingCase("name-a", "faithful", "PRIVATE_NOTE_A", targetRow = 0)
        val changedGold = nameReadingCase("name-a", "different", "PRIVATE_NOTE_B", targetRow = 1)
        val firstFixture = prepareNameReadingDiagnosticCases(nameReadingFixture(listOf(original)))
        val secondFixture = prepareNameReadingDiagnosticCases(nameReadingFixture(listOf(changedGold)))
        val first = diagnoseCompleteDraftCase(firstFixture.single().adapted).row
        val second = diagnoseCompleteDraftCase(secondFixture.single().adapted).row
        assertEquals(first, second)
        assertEquals(0, firstFixture.single().targetRow)
        assertEquals(1, secondFixture.single().targetRow)
        assertTrue(!encodeJson(first).contains("faithful") && !encodeJson(first).contains("PRIVATE_NOTE"))
        val preservedItems = arr(obj(firstFixture.single().adapted)["items"])
        assertEquals("milk", str(obj(preservedItems[0])["name"]))
        assertEquals("rice", str(obj(preservedItems[1])["name"]))
        assertEquals(2, preservedItems.size)
        assertEquals(0, arr(obj(firstFixture.single().adapted)["context"]).size)
    }

    @Test fun nameReadingFixtureStrictlyValidatesShapeRowsAndTargetBeforeAdapter() {
        val valid = nameReadingCase("name-a", "faithful", "note", targetRow = 0)
        val item = obj(arr(obj(valid)["items"])[0])
        val badItem = JsonValue.Obj(item - "source_text")
        val malformed = listOf(
            JsonValue.Obj(mapOf("schema" to JsonValue.Str("wrong"), "cases" to JsonValue.Arr(listOf(valid)))),
            JsonValue.Obj(mapOf("schema" to JsonValue.Str("name-reading-v1"), "cases" to JsonValue.Arr(listOf(
                JsonValue.Obj(obj(valid) + ("extra" to JsonValue.Str("not allowed"))))))),
            nameReadingFixture(listOf(JsonValue.Obj(obj(valid) + ("target_row" to JsonValue.Num("true"))))),
            nameReadingFixture(listOf(JsonValue.Obj(obj(valid) + ("target_row" to JsonValue.Num("2"))))),
            nameReadingFixture(listOf(JsonValue.Obj(obj(valid) + ("expected_decision" to JsonValue.Str("accept"))))),
            nameReadingFixture(listOf(JsonValue.Obj(obj(valid) + ("items" to JsonValue.Arr(listOf(badItem)))))),
            nameReadingFixture(listOf(valid, valid)),
        )
        malformed.forEach { fixture ->
            assertThrows(IllegalArgumentException::class.java) { prepareNameReadingDiagnosticCases(fixture) }
        }
    }

    @Test fun reportNameReadingBaselineContextPreparation() {
        val path = System.getenv("BETA_CONTEXT_NAME_READING_FILE")?.trim().orEmpty()
        val reportPath = System.getenv("BETA_CONTEXT_NAME_READING_REPORT_FILE")?.trim().orEmpty()
        assumeTrue("Opt in with BETA_CONTEXT_NAME_READING_FILE and BETA_CONTEXT_NAME_READING_REPORT_FILE",
            path.isNotEmpty() && reportPath.isNotEmpty())
        val input = File(path).canonicalFile
        val output = File(reportPath).canonicalFile
        require(output.parentFile == input.parentFile && output != input) {
            "Name-reading report must be a new sibling of its input"
        }
        val bytes = input.readBytes()
        val root = JsonParser(bytes.toString(Charsets.UTF_8)).parseStrict()
        val cases = prepareNameReadingDiagnosticCases(root)
        require(cases.size == 60) { "Name-reading diagnostic requires the full 60-case cohort" }
        val report = nameReadingDiagnosticReport(cases, bytes)
        require(MessageDigest.getInstance("SHA-256").digest(input.readBytes()).contentEquals(
            MessageDigest.getInstance("SHA-256").digest(bytes))) { "Name-reading input changed during diagnostic" }
        java.nio.file.Files.write(output.toPath(), encodeJson(report).toByteArray(Charsets.UTF_8),
            java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
        val reportRoot = obj(report)
        println("name_reading_context_baseline denominator=${int(reportRoot["denominator"])} " +
            "status_counts=${obj(reportRoot["preparation_status_counts"]).mapValues { int(obj(it.value)["count"]) }} " +
            "input_sha256=${str(reportRoot["input_sha256"])} report_written=true gold_applied=false")
    }

    @Test fun unresolvedPreparationAlternativeIsHeldWithFullQuantityQuote() {
        // Unlike a cropped name-classifier fixture, the real source below owns
        // the purchase amount/container. Do not rely on a missing-pack hold to
        // claim that an unresolved preparation preference is protected.
        fun assess(source: String, name: String): CompleteDraftDiagnosticCaseResult {
            val row = JsonValue.Obj(obj(diagnosticNameItem(name, source)) + mapOf(
                "quantity" to JsonValue.Num("1"),
                "quantity_unit" to JsonValue.Str("pack"),
                "required" to JsonValue.Arr(listOf(JsonValue.Str("packet"))),
            ))
            val fixture = JsonValue.Obj(mapOf(
                "case_id" to JsonValue.Str("full-quote-alternative"),
                "instruction" to JsonValue.Str(source),
                "items" to JsonValue.Arr(listOf(row)),
                "context" to JsonValue.Arr(emptyList()),
                "expected_decision" to JsonValue.Str("consistent"),
                "expected_issue_codes" to JsonValue.Arr(emptyList()),
                "notes" to JsonValue.Str(""),
            ))
            return diagnoseCompleteDraftCase(fixture)
        }
        val control = assess("1 packet roasted chana", "roasted chana")
        assertEquals("prepared_not_catalogue_verified", str(obj(control.row)["preparation_status"]))
        assertTrue(arr(obj(control.row)["blocking_issues"]).isEmpty())
        for (source in listOf(
            "1 packet roasted chana; raw is fine too",
            "1 packet roasted chana, raw is fine too",
            "1 packet chana, roasted preferred but raw is okay",
        )) {
            val result = assess(source, "chana")
            val row = obj(result.row)
            assertTrue("This regression must exercise valid wire input, not parser rejection",
                str(row["preparation_status"]) != "parse_held")
            println("full_quote_preparation_alternative status=${str(row["preparation_status"])} " +
                "grounding=${arr(row["preparation_diagnostics"]).flatMap { arr(obj(it)["grounding_issue_kinds"]).map(::str) }} " +
                "blocking=${arr(row["blocking_issues"]).map { str(obj(it)["kind"]) }}")
            assertTrue("An unresolved preparation choice must survive the full original quote: ${encodeJson(result.row)}",
                str(row["preparation_status"]) != "prepared_not_catalogue_verified" || arr(row["blocking_issues"]).isNotEmpty())
        }
    }

    private data class NameReadingDiagnosticCase(val id: String, val targetRow: Int, val adapted: JsonValue.Obj)

    private fun prepareNameReadingDiagnosticCases(rootValue: JsonValue): List<NameReadingDiagnosticCase> {
        val root = obj(rootValue)
        require(root.keys == setOf("schema", "cases") && str(root["schema"]) == "name-reading-v1") {
            "Invalid name-reading fixture schema"
        }
        val values = arr(root["cases"])
        val ids = mutableSetOf<String>()
        val itemFields = setOf("name", "quantity", "quantity_unit", "pack_value", "pack_unit",
            "required", "excluded", "source_text", "needs_clarification")
        val requiredCaseFields = setOf("case_id", "instruction", "items", "target_row", "expected_decision")
        val allowedCaseFields = requiredCaseFields + "notes"
        return values.map { value ->
            val case = obj(value)
            require(case.keys.containsAll(requiredCaseFields) && allowedCaseFields.containsAll(case.keys)) {
                "Invalid name-reading case fields"
            }
            val id = str(case["case_id"])
            require(id.isNotBlank() && id.length <= 160 && ids.add(id)) { "Invalid or duplicate name-reading case id" }
            val instruction = str(case["instruction"])
            require(instruction.isNotBlank() && instruction.length <= 6000) { "Invalid name-reading instruction" }
            val items = arr(case["items"])
            require(items.isNotEmpty() && items.size <= 100) { "Invalid name-reading item list" }
            items.forEach { item ->
                require(obj(item).keys == itemFields) { "Invalid name-reading item fields" }
            }
            val targetRaw = (case["target_row"] as? JsonValue.Num)?.raw
            val targetRow = targetRaw?.toIntOrNull()
            require(targetRow != null && targetRow in items.indices) { "Invalid name-reading target row" }
            require(str(case["expected_decision"]) in setOf("faithful", "different", "ambiguous")) {
                "Invalid name-reading decision"
            }
            if ("notes" in case) {
                val notes = str(case["notes"])
                require(notes.length <= 4000) { "Invalid name-reading notes" }
            }
            // All gold and notes are intentionally discarded. Target row is carried only beside the pipeline input.
            val adapted = JsonValue.Obj(mapOf(
                "case_id" to JsonValue.Str(id),
                "instruction" to JsonValue.Str(instruction),
                "items" to JsonValue.Arr(items),
                "context" to JsonValue.Arr(emptyList()),
                "expected_decision" to JsonValue.Str("consistent"),
                "expected_issue_codes" to JsonValue.Arr(emptyList()),
                "notes" to JsonValue.Str(""),
            ))
            NameReadingDiagnosticCase(id, targetRow, adapted)
        }
    }

    private fun nameReadingDiagnosticReport(
        cases: List<NameReadingDiagnosticCase>, inputBytes: ByteArray,
    ): JsonValue.Obj {
        val base = obj(completeDraftDiagnosticReport(JsonValue.Arr(cases.map { it.adapted }), inputBytes))
        val rows = arr(base["cases"]).mapIndexed { index, rowValue ->
            val row = obj(rowValue).toMutableMap()
            row["target_row"] = JsonValue.Num(cases[index].targetRow.toString())
            row["target_row_is_metadata_only"] = JsonValue.Bool(true)
            JsonValue.Obj(row)
        }
        return JsonValue.Obj(base + mapOf(
            "schema" to JsonValue.Str("context-name-reading-baseline-diagnostic-v1"),
            "claim" to JsonValue.Str("Baseline Context preparation only; name-reading gold and target labels were not applied; not semantic, catalogue, cart or release qualification"),
            "name_reading_assessment_applied" to JsonValue.Bool(false),
            "cases" to JsonValue.Arr(rows),
        ))
    }

    private fun nameReadingCase(id: String, decision: String, notes: String, targetRow: Int): JsonValue.Obj {
        val instruction = "milk and rice"
        val items = listOf(
            diagnosticNameItem("milk", "milk"), diagnosticNameItem("rice", "rice"),
        )
        return JsonValue.Obj(mapOf(
            "case_id" to JsonValue.Str(id), "instruction" to JsonValue.Str(instruction),
            "items" to JsonValue.Arr(items), "target_row" to JsonValue.Num(targetRow.toString()),
            "expected_decision" to JsonValue.Str(decision), "notes" to JsonValue.Str(notes),
        ))
    }

    private fun diagnosticNameItem(name: String, source: String) = JsonValue.Obj(mapOf(
        "name" to JsonValue.Str(name), "quantity" to JsonValue.Null,
        "quantity_unit" to JsonValue.Str("unspecified"), "pack_value" to JsonValue.Null,
        "pack_unit" to JsonValue.Str("unspecified"), "required" to JsonValue.Arr(emptyList()),
        "excluded" to JsonValue.Arr(emptyList()), "source_text" to JsonValue.Str(source),
        "needs_clarification" to JsonValue.Bool(false),
    ))

    private fun nameReadingFixture(cases: List<JsonValue>) = JsonValue.Obj(mapOf(
        "schema" to JsonValue.Str("name-reading-v1"), "cases" to JsonValue.Arr(cases),
    ))

    private data class CompleteDraftDiagnosticCaseResult(
        val row: JsonValue.Obj,
        val preparation: GroceryIntentContextPreparation?,
    )

    private fun diagnoseCompleteDraftCase(
        caseValue: JsonValue,
        modelOverride: String? = null,
    ): CompleteDraftDiagnosticCaseResult {
        val case = obj(caseValue)
        val caseId = str(case["case_id"])
        val expectedKeys = setOf("case_id", "instruction", "items", "context", "expected_decision", "expected_issue_codes", "notes")
        val base = linkedMapOf<String, JsonValue>("case_id" to JsonValue.Str(caseId))
        val instruction = (case["instruction"] as? JsonValue.Str)?.value
        if (case.keys != expectedKeys || instruction.isNullOrBlank()) return heldCompleteDraftCase(base, "parse_held")

        val response = try {
            completeDraftDiagnosticResponse(case, instruction, modelOverride)
        } catch (_: Exception) {
            return heldCompleteDraftCase(base, "parse_held")
        }
        val parsed = try {
            GroceryIntentContextResponse.parse(encodeJson(response), instruction)
        } catch (_: Exception) {
            return heldCompleteDraftCase(base, "parse_held")
        }
        val sourceDraftItems = parsed.validatedDraftSnapshot().items
        val grounding = groceryIntentGrounding(instruction, sourceDraftItems)
        val prePreparationDiagnostics = sourceDraftItems.mapIndexed { index, item ->
            val bound = bindGroceryIntentProductSource(instruction, item.sourceText, maxLength = 6000)
            JsonValue.Obj(mapOf(
                "index" to JsonValue.Num(index.toString()),
                "source_start_utf16" to (bound?.startUtf16?.let { JsonValue.Num(it.toString()) } ?: JsonValue.Null),
                "source_end_utf16" to (bound?.endUtf16?.let { JsonValue.Num(it.toString()) } ?: JsonValue.Null),
                "grounding_rejected" to JsonValue.Bool(item.sourceText in grounding.rejected),
                "grounding_issue_kinds" to JsonValue.Arr(grounding.issues.filter { it.rowIndex == index }
                    .map { JsonValue.Str(it.kind.name) }),
                "grounding_property_analysis_evaluated" to JsonValue.Bool(index !in grounding.unevaluatedPropertyRows),
                "unproven_identity_scope" to JsonValue.Bool(item.sourceText in grounding.unprovenIdentityScope),
                "legacy_numeric_ownership_issue" to (item.legacyNumericOwnershipIssue()?.let(JsonValue::Str) ?: JsonValue.Null),
                "source_clause_end_proven" to JsonValue.Bool(
                    groceryIntentSourceClauseEndProven(instruction, item.sourceText, item.sourceText.length)),
                "source_clause_context_proven" to JsonValue.Bool(
                    groceryIntentSourceClauseContextProven(instruction, item.sourceText, item.sourceText.length)),
            ))
        }
        val assessment = try {
            parsed.assessForReview()
        } catch (_: Exception) {
            return heldCompleteDraftCase(base, "preparation_held", prePreparationDiagnostics)
        }
        if (assessment is GroceryIntentContextAssessment.Held)
            return heldCompleteDraftCase(base, "semantic_held", prePreparationDiagnostics, assessment)
        val prepared = (assessment as GroceryIntentContextAssessment.Prepared).preparation

        val issueRows = prepared.blockingIssues.map { issue ->
            JsonValue.Obj(mapOf(
                "kind" to JsonValue.Str(issue.kind.name),
                "source_start_utf16" to (issue.source?.startUtf16?.let { JsonValue.Num(it.toString()) } ?: JsonValue.Null),
                "source_end_utf16" to (issue.source?.endUtf16?.let { JsonValue.Num(it.toString()) } ?: JsonValue.Null),
            ))
        }
        val items = prepared.legacyPreparation.items
        val sourceEvidenceCounts = sortedMapOf<String, Int>()
        fun countSourceEvidence(kind: String, present: Boolean) {
            if (present) sourceEvidenceCounts[kind] = (sourceEvidenceCounts[kind] ?: 0) + 1
        }
        sourceDraftItems.forEach { item ->
            countSourceEvidence("named_retail", item.legacyRetailCountReceipt() != null)
            countSourceEvidence("generic_container", item.legacyGenericContainerReceipt() != null)
            countSourceEvidence("composite_retail", sourceCompositeRetailReceipt(item.sourceText) != null)
            countSourceEvidence("requested_pieces", item.legacySourcePieceReceipt() != null)
        }
        val sourceRetailCount = sourceEvidenceCounts.filterKeys { it != "requested_pieces" }.values.sum()
        val nonBackgroundCount = prepared.blockingIssues.count {
            it.kind != GroceryIntentContextIssueKind.ACTIONABLE_BACKGROUND
        }
        val preparedItemDiagnostics = items.mapIndexed { index, item ->
            val sourceQuote = prepared.itemSources.getOrNull(index)
            val pendingWitness = prepared.pendingCounts.containsKey(index)
            JsonValue.Obj(mapOf(
                "index" to JsonValue.Num(index.toString()),
                "source_start_utf16" to (sourceQuote?.startUtf16?.let { JsonValue.Num(it.toString()) } ?: JsonValue.Null),
                "source_end_utf16" to (sourceQuote?.endUtf16?.let { JsonValue.Num(it.toString()) } ?: JsonValue.Null),
                "untyped_source_numeric_issue" to (item.untypedSourceNumericIssue()?.let(JsonValue::Str) ?: JsonValue.Null),
                "pending_witness_present" to JsonValue.Bool(pendingWitness),
                "source_count_role" to (item.intentQuantityProvenance?.sourceCountRole?.name?.let(JsonValue::Str) ?: JsonValue.Null),
                "valid_named_retail_receipt" to JsonValue.Bool(item.validNamedRetailReceipt() != null),
            ))
        }
        val row = linkedMapOf<String, JsonValue>(
            "case_id" to JsonValue.Str(caseId),
            "preparation_status" to JsonValue.Str("prepared_not_catalogue_verified"),
            "preparation_diagnostics" to JsonValue.Arr(prePreparationDiagnostics),
            "prepared_item_diagnostics" to JsonValue.Arr(preparedItemDiagnostics),
            "blocking_issues" to JsonValue.Arr(issueRows),
            "pending_quantity_count" to JsonValue.Num(prepared.pendingCounts.size.toString()),
            "missing_provenance_count" to JsonValue.Num(items.count {
                it.requiresIntentQuantityProof && it.intentQuantityProvenance == null
            }.toString()),
            "prepared_query_count" to JsonValue.Num(items.count { it.query.isNotBlank() }.toString()),
            "source_count_evidence_count" to JsonValue.Num(items.count {
                it.intentQuantityProvenance?.sourceCountRole != null
            }.toString()),
            "source_retail_evidence_count" to JsonValue.Num(sourceRetailCount.toString()),
            "source_retail_evidence_by_kind" to JsonValue.Obj(sourceEvidenceCounts.mapValues { JsonValue.Num(it.value.toString()) }),
            "non_background_blocking_issues" to JsonValue.Num(nonBackgroundCount.toString()),
        )
        return CompleteDraftDiagnosticCaseResult(JsonValue.Obj(row), prepared)
    }

    private fun heldCompleteDraftCase(
        base: MutableMap<String, JsonValue>,
        status: String,
        preparationDiagnostics: List<JsonValue>? = null,
        held: GroceryIntentContextAssessment.Held? = null,
    ): CompleteDraftDiagnosticCaseResult {
        base["preparation_status"] = JsonValue.Str(status)
        base["preparation_diagnostics"] = preparationDiagnostics?.let(JsonValue::Arr) ?: JsonValue.Null
        base["prepared_item_diagnostics"] = JsonValue.Null
        base["blocking_issues"] = JsonValue.Arr(emptyList())
        base["pending_quantity_count"] = JsonValue.Null
        base["missing_provenance_count"] = JsonValue.Null
        base["prepared_query_count"] = JsonValue.Null
        base["source_count_evidence_count"] = JsonValue.Null
        base["source_retail_evidence_count"] = JsonValue.Null
        base["source_retail_evidence_by_kind"] = JsonValue.Null
        base["non_background_blocking_issues"] = JsonValue.Null
        if (held != null) base.putAll(heldAssessmentDiagnostics(held))
        return CompleteDraftDiagnosticCaseResult(JsonValue.Obj(base), null)
    }

    private fun heldAssessmentDiagnostics(held: GroceryIntentContextAssessment.Held): Map<String, JsonValue> = mapOf(
        "retained_source_item_count" to JsonValue.Num(held.draft.items.size.toString()),
        "unevaluated_item_rows" to JsonValue.Arr(held.unevaluatedItemRows.sorted().map { JsonValue.Num(it.toString()) }),
        "unevaluated_property_rows" to JsonValue.Arr(held.unevaluatedPropertyRows.sorted().map { JsonValue.Num(it.toString()) }),
        "draft_hold_checks" to JsonValue.Arr(held.draftHolds.map { JsonValue.Str(it.check.name) }),
        "blocking_issues" to JsonValue.Arr(held.blockingIssues.map { issue -> JsonValue.Obj(mapOf(
            "kind" to JsonValue.Str(issue.kind.name),
            "source_start_utf16" to (issue.source?.startUtf16?.let { JsonValue.Num(it.toString()) } ?: JsonValue.Null),
            "source_end_utf16" to (issue.source?.endUtf16?.let { JsonValue.Num(it.toString()) } ?: JsonValue.Null),
        )) }),
    )

    private fun backgroundSignalDiagnostics(issues: List<GroceryIntentContextIssue>): Map<String, JsonValue> {
        val counts = sortedMapOf<String, Int>()
        var strictShapeOnly = 0
        val shapeOnlySignals = setOf(GroceryIntentContextBackgroundSignal.NOMINAL_PREDICATE,
            GroceryIntentContextBackgroundSignal.RETAIL_NOMINAL_SHAPE)
        issues.filter { it.kind == GroceryIntentContextIssueKind.ACTIONABLE_BACKGROUND }
            .mapNotNull { it.source }.forEach { quote ->
                val signals = groceryIntentContextBackgroundSignals(quote.text)
                signals.forEach { signal -> counts[signal.name] = (counts[signal.name] ?: 0) + 1 }
                if (signals.isNotEmpty() && signals.all { it in shapeOnlySignals }) strictShapeOnly++
            }
        return mapOf(
            "background_hold_signal_counts" to JsonValue.Obj(counts.mapValues { JsonValue.Num(it.value.toString()) }),
            "strictshape_only_hold_count" to JsonValue.Num(strictShapeOnly.toString()),
        )
    }

    /** Diagnostic only: absence of these holds/signals is not evidence of semantic correctness. */
    private fun zeroSignalFulfillmentOnlyCounterfactual(
        itemSources: List<GroceryIntentReviewV2Quote>,
        hasPendingCounts: Boolean,
        hasHardMissingQuantityProvenance: Boolean,
        blockingIssues: List<GroceryIntentContextIssue>,
    ): Boolean {
        if (blockingIssues.isEmpty() || hasPendingCounts || hasHardMissingQuantityProvenance) return false
        if (blockingIssues.any { it.kind != GroceryIntentContextIssueKind.UNSUPPORTED_FULFILLMENT }) return false
        return blockingIssues.all { issue ->
            val source = issue.source ?: return@all false
            itemSources.none(source::overlaps) && groceryIntentContextBackgroundSignals(source.text).isEmpty()
        }
    }

    @Test fun zeroSignalFulfillmentCounterfactualCountsOnlyUnlocalizedSignalFreeHolds() {
        val item = GroceryIntentReviewV2Quote("milk", 0, 4)
        val source = GroceryIntentReviewV2Quote("...", 5, 8)
        assertTrue(groceryIntentContextBackgroundSignals(source.text).isEmpty())
        assertTrue(zeroSignalFulfillmentOnlyCounterfactual(
            listOf(item), hasPendingCounts = false, hasHardMissingQuantityProvenance = false,
            blockingIssues = listOf(GroceryIntentContextIssue(
                GroceryIntentContextIssueKind.UNSUPPORTED_FULFILLMENT, source,
            )),
        ))
    }

    @Test fun zeroSignalFulfillmentCounterfactualExcludesPendingCountRows() {
        val source = GroceryIntentReviewV2Quote("...", 5, 8)
        assertFalse(zeroSignalFulfillmentOnlyCounterfactual(
            emptyList(), hasPendingCounts = true, hasHardMissingQuantityProvenance = false,
            blockingIssues = listOf(GroceryIntentContextIssue(
                GroceryIntentContextIssueKind.UNSUPPORTED_FULFILLMENT, source,
            )),
        ))
    }

    @Test fun zeroSignalFulfillmentCounterfactualExcludesItemOverlappingSource() {
        val item = GroceryIntentReviewV2Quote("milk", 0, 4)
        val source = GroceryIntentReviewV2Quote("milk", 0, 4)
        assertFalse(zeroSignalFulfillmentOnlyCounterfactual(
            listOf(item), hasPendingCounts = false, hasHardMissingQuantityProvenance = false,
            blockingIssues = listOf(GroceryIntentContextIssue(
                GroceryIntentContextIssueKind.UNSUPPORTED_FULFILLMENT, source,
            )),
        ))
    }

    @Test fun zeroSignalFulfillmentCounterfactualExcludesAnyOtherIssueKind() {
        val source = GroceryIntentReviewV2Quote("...", 5, 8)
        assertFalse(zeroSignalFulfillmentOnlyCounterfactual(
            emptyList(), hasPendingCounts = false, hasHardMissingQuantityProvenance = false,
            blockingIssues = listOf(
                GroceryIntentContextIssue(GroceryIntentContextIssueKind.UNSUPPORTED_FULFILLMENT, source),
                GroceryIntentContextIssue(GroceryIntentContextIssueKind.ACTIONABLE_BACKGROUND, source),
            ),
        ))
    }

    @Test fun blockingItemRowsDeduplicateIssuesForOnePreciselyMappedRow() {
        val items = listOf(GroceryIntentReviewV2Quote("row one", 0, 7))
        val issues = listOf(
            GroceryIntentContextIssue(GroceryIntentContextIssueKind.ITEM_IDENTITY, items.single()),
            GroceryIntentContextIssue(GroceryIntentContextIssueKind.ITEM_REVIEW,
                concern = GroceryIntentItemReviewConcern(GroceryIntentItemReviewKind.QUANTITY_INTERPRETATION, "row one")),
        )
        val report = blockingItemRowDiagnostics(items, issues)
        assertEquals(listOf(0), arr(report["blocking_item_rows"]).map(::int))
        assertEquals(1, int(report["blocking_item_row_count"]))
        assertEquals(0, int(report["unlocalized_item_issue_count"]))
        assertEquals(0, int(report["non_item_issue_count"]))
    }

    @Test fun blockingItemRowsCountDistinctMappedRowsAndKeepContextHoldSeparate() {
        val items = listOf(GroceryIntentReviewV2Quote("row one", 0, 7), GroceryIntentReviewV2Quote("row two", 8, 15))
        val issues = listOf(
            GroceryIntentContextIssue(GroceryIntentContextIssueKind.ITEM_NUMERIC, items[0]),
            GroceryIntentContextIssue(GroceryIntentContextIssueKind.ITEM_GROUNDING, items[0]),
            GroceryIntentContextIssue(GroceryIntentContextIssueKind.ITEM_CLARIFICATION, items[1]),
            GroceryIntentContextIssue(GroceryIntentContextIssueKind.ACTIONABLE_BACKGROUND, items[0]),
        )
        val report = blockingItemRowDiagnostics(items, issues)
        assertEquals(listOf(0, 1), arr(report["blocking_item_rows"]).map(::int))
        assertEquals(2, int(report["blocking_item_row_count"]))
        assertEquals(1, int(report["non_item_issue_count"]))
        assertEquals(0, int(report["unlocalized_item_issue_count"]))
    }

    @Test fun ambiguousOrUnboundItemIssuesStayUnknownAndNonItemQuotesNeverMapToRows() {
        val items = listOf(GroceryIntentReviewV2Quote("same text", 0, 9), GroceryIntentReviewV2Quote("same text", 12, 21))
        val issues = listOf(
            GroceryIntentContextIssue(GroceryIntentContextIssueKind.ITEM_REVIEW,
                concern = GroceryIntentItemReviewConcern(GroceryIntentItemReviewKind.IDENTITY_OR_PROPERTY, "same text")),
            GroceryIntentContextIssue(GroceryIntentContextIssueKind.ITEM_QUANTITY,
                GroceryIntentReviewV2Quote("unknown", 25, 32)),
            GroceryIntentContextIssue(GroceryIntentContextIssueKind.ACTIONABLE_BACKGROUND, items[0]),
        )
        val report = blockingItemRowDiagnostics(items, issues)
        assertEquals(emptyList<Int>(), arr(report["blocking_item_rows"]).map(::int))
        assertEquals(0, int(report["blocking_item_row_count"]))
        assertEquals(2, int(report["unlocalized_item_issue_count"]))
        assertEquals(1, int(report["non_item_issue_count"]))
        val serialized = encodeJson(JsonValue.Obj(report))
        assertTrue(listOf("same text", "unknown").none(serialized::contains))
    }

    private fun blockingItemRowDiagnostics(
        itemSources: List<GroceryIntentReviewV2Quote>,
        blockingIssues: List<GroceryIntentContextIssue>,
    ): Map<String, JsonValue> {
        val itemIssueKinds = setOf(
            GroceryIntentContextIssueKind.ITEM_REVIEW, GroceryIntentContextIssueKind.ITEM_IDENTITY,
            GroceryIntentContextIssueKind.ITEM_QUANTITY, GroceryIntentContextIssueKind.ITEM_COMPOSITE,
            GroceryIntentContextIssueKind.ITEM_GROUNDING, GroceryIntentContextIssueKind.ITEM_NUMERIC,
            GroceryIntentContextIssueKind.ITEM_CLARIFICATION, GroceryIntentContextIssueKind.ITEM_SOURCE_OVERLAP,
        )
        val rows = sortedSetOf<Int>()
        var unlocalizedItemIssues = 0
        var nonItemIssues = 0
        blockingIssues.forEach { issue ->
            if (issue.kind !in itemIssueKinds) {
                nonItemIssues++
                return@forEach
            }
            val sourceMatches = issue.source?.let { quote -> itemSources.indices.filter { itemSources[it] == quote } }.orEmpty()
            val row = sourceMatches.singleOrNull() ?: issue.concern?.text?.let { concernText ->
                val textMatches = itemSources.indices.filter { itemSources[it].text == concernText }
                textMatches.singleOrNull()
            }
            if (row == null) unlocalizedItemIssues++ else rows += row
        }
        return mapOf(
            "blocking_item_rows" to JsonValue.Arr(rows.map { JsonValue.Num(it.toString()) }),
            "blocking_item_row_count" to JsonValue.Num(rows.size.toString()),
            "unlocalized_item_issue_count" to JsonValue.Num(unlocalizedItemIssues.toString()),
            "non_item_issue_count" to JsonValue.Num(nonItemIssues.toString()),
        )
    }

    private fun completeDraftDiagnosticResponse(
        case: Map<String, JsonValue>,
        instruction: String,
        modelOverride: String? = null,
    ): JsonValue.Obj {
        val itemValues = arr(case["items"])
        val expectedItemFields = setOf("name", "quantity", "quantity_unit", "pack_value", "pack_unit",
            "required", "excluded", "source_text", "needs_clarification")
        itemValues.forEach { require(obj(it).keys == expectedItemFields) }
        val contextEntries = arr(case["context"]).map { value ->
            val entry = obj(value)
            require(entry.keys == setOf("kind", "source_text"))
            val bound = requireNotNull(bindGroceryIntentProductSource(instruction, str(entry["source_text"]), maxLength = 320))
            JsonValue.Obj(mapOf(
                "kind" to requireNotNull(entry["kind"]),
                "source" to JsonValue.Obj(mapOf(
                    "text" to JsonValue.Str(bound.text),
                    "start_utf16" to JsonValue.Num(bound.startUtf16.toString()),
                    "end_utf16" to JsonValue.Num(bound.endUtf16.toString()),
                )),
            ))
        }
        val requiresClarification = itemValues.any { obj(it)["needs_clarification"] == JsonValue.Bool(true) }
        return JsonValue.Obj(mapOf(
            "accepted" to JsonValue.Bool(true),
            "draft" to JsonValue.Obj(mapOf(
                "contract_version" to JsonValue.Str(GROCERY_INTENT_CONTEXT_CONTRACT),
                "requires_review" to JsonValue.Bool(true),
                "instruction" to JsonValue.Str(instruction),
                "items" to JsonValue.Arr(itemValues),
                "model_needs_clarification" to JsonValue.Bool(requiresClarification),
                "context" to JsonValue.Arr(contextEntries),
            )),
            "model" to JsonValue.Str(modelOverride ?: "complete-draft-offline-diagnostic"),
            "promptVersion" to JsonValue.Str("complete-draft-audit-v1-offline"),
            "latencyMs" to JsonValue.Num("0"),
            "usage" to JsonValue.Obj(emptyMap()),
        ))
    }

    private fun completeDraftDiagnosticReport(cases: JsonValue.Arr, inputBytes: ByteArray): JsonValue.Obj {
        val rows = cases.items.map { diagnoseCompleteDraftCase(it).row }
        val statuses = sortedMapOf<String, Int>()
        rows.forEach { row ->
            val status = str(obj(row)["preparation_status"])
            statuses[status] = (statuses[status] ?: 0) + 1
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(inputBytes)
            .joinToString("") { "%02x".format(it) }
        return JsonValue.Obj(mapOf(
            "claim" to JsonValue.Str("Context preparation diagnostic only; not semantic, catalogue, cart or release qualification"),
            "contract" to JsonValue.Str(GROCERY_INTENT_CONTEXT_CONTRACT),
            "input_sha256" to JsonValue.Str(digest),
            "denominator" to JsonValue.Num(rows.size.toString()),
            "preparation_status_counts" to JsonValue.Obj(statuses.mapValues { (_, count) ->
                JsonValue.Obj(mapOf("count" to JsonValue.Num(count.toString())))
            }),
            "cases" to JsonValue.Arr(rows),
        ))
    }

    private fun completeDraftCase(
        id: String,
        decision: String,
        notes: String,
        contextQuote: String = "please get",
        needsClarification: Boolean = false,
    ): JsonValue.Obj {
        val sourceInstruction = "😀 please get milk"
        val item = JsonValue.Obj(mapOf(
            "name" to JsonValue.Str("milk"), "quantity" to JsonValue.Null,
            "quantity_unit" to JsonValue.Str("unspecified"), "pack_value" to JsonValue.Null,
            "pack_unit" to JsonValue.Str("unspecified"), "required" to JsonValue.Arr(emptyList()),
            "excluded" to JsonValue.Arr(emptyList()), "source_text" to JsonValue.Str("milk"),
            "needs_clarification" to JsonValue.Bool(needsClarification),
        ))
        return JsonValue.Obj(mapOf(
            "case_id" to JsonValue.Str(id), "instruction" to JsonValue.Str(sourceInstruction),
            "items" to JsonValue.Arr(listOf(item)), "context" to JsonValue.Arr(listOf(JsonValue.Obj(mapOf(
                "kind" to JsonValue.Str("background"), "source_text" to JsonValue.Str(contextQuote),
            )))),
            "expected_decision" to JsonValue.Str(decision),
            "expected_issue_codes" to JsonValue.Arr(if (decision == "needs_review")
                listOf(JsonValue.Str("ambiguous")) else emptyList()), "notes" to JsonValue.Str(notes),
        ))
    }

    private fun obj(v: JsonValue?): Map<String, JsonValue> = (v as? JsonValue.Obj)?.members ?: error("Expected object")
    private fun arr(v: JsonValue?): List<JsonValue> = (v as? JsonValue.Arr)?.items ?: error("Expected array")
    private fun str(v: JsonValue?): String = (v as? JsonValue.Str)?.value ?: error("Expected string")
    private fun int(v: JsonValue?): Int = (v as? JsonValue.Num)?.raw?.toIntOrNull() ?: error("Expected integer")

    /** Mirrors runner _load_cases id/instruction selection and UTF-8 SHA-256 binding. */
    private fun bindRuntimeOriginalInstructions(
        sourceDocument: JsonValue,
        runtimeRows: List<JsonValue>,
        denominator: Int,
    ): List<String> {
        require(denominator > 0 && runtimeRows.size == denominator) { "Runtime denominator mismatch" }
        val sourceRows = when (sourceDocument) {
            is JsonValue.Arr -> sourceDocument.items
            is JsonValue.Obj -> arr(sourceDocument.members["cases"])
            else -> error("Invalid source cases")
        }
        val sourceById = linkedMapOf<String, String>()
        sourceRows.forEach { value ->
            val source = obj(value)
            val id = sourceCaseId(if ("id" in source) source["id"] else source["case_id"])
            val instruction = str(source["instruction"])
            require(instruction.isNotBlank() && instruction.length <= 6000) { "Invalid source instruction" }
            require(sourceById.put(id, instruction) == null) { "Duplicate source case id" }
        }
        val seenRuntimeIds = mutableSetOf<String>()
        return runtimeRows.map { value ->
            val row = obj(value)
            val caseId = str(row["case_id"])
            val originalId = str(row["original_case_id"])
            require(caseId == originalId) { "Runtime source identity mismatch" }
            require(seenRuntimeIds.add(originalId)) { "Duplicate runtime source identity" }
            val instruction = sourceById[originalId] ?: error("Runtime source case missing")
            require(str(row["case_input_sha256"]) == instructionSha256(instruction)) {
                "Runtime source hash mismatch"
            }
            instruction
        }
    }

    private fun sourceCaseId(value: JsonValue?): String = when (value) {
        is JsonValue.Str -> value.value.takeIf { it.isNotBlank() } ?: error("Invalid source case id")
        is JsonValue.Num -> value.raw.takeIf { Regex("-?(?:0|[1-9][0-9]*)").matches(it) }
            ?: error("Invalid source case id")
        else -> error("Invalid source case id")
    }

    private fun sourceCase(id: String, instruction: String) = JsonValue.Obj(mapOf(
        "id" to JsonValue.Str(id), "instruction" to JsonValue.Str(instruction),
    ))

    private fun runtimeRow(caseId: String, originalId: String, inputHash: String) = JsonValue.Obj(mapOf(
        "case_id" to JsonValue.Str(caseId),
        "original_case_id" to JsonValue.Str(originalId),
        "case_input_sha256" to JsonValue.Str(inputHash),
    ))

    private fun instructionSha256(instruction: String): String = MessageDigest.getInstance("SHA-256")
        .digest(instruction.toByteArray(Charsets.UTF_8))
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    /** Current DEV artifacts persist the actual validated draft, not the provider envelope. */
    private fun contextRuntimeResponse(root: Map<String, JsonValue>, row: Map<String, JsonValue>): JsonValue.Obj {
        val draft = row["result"] ?: error("Missing successful result")
        return JsonValue.Obj(linkedMapOf(
            "accepted" to JsonValue.Bool(true),
            "draft" to draft,
            "model" to (root["requested_model"] ?: error("Missing requested model")),
            "promptVersion" to (row["prompt_version"] ?: error("Missing prompt version")),
            "latencyMs" to (row["latency_ms"] ?: error("Missing latency")),
            "usage" to (row["usage"] ?: error("Missing usage")),
        ))
    }

    private fun encodeJson(value: JsonValue): String = when (value) {
        JsonValue.Null -> "null"
        is JsonValue.Bool -> value.value.toString()
        is JsonValue.Num -> value.raw
        is JsonValue.Str -> encodeJsonString(value.value)
        is JsonValue.Arr -> value.items.joinToString(prefix = "[", postfix = "]", separator = ",", transform = ::encodeJson)
        is JsonValue.Obj -> value.members.entries.joinToString(prefix = "{", postfix = "}", separator = ",") {
            "${encodeJsonString(it.key)}:${encodeJson(it.value)}"
        }
    }

    private fun encodeJsonString(value: String): String = buildString {
        append('"')
        value.forEach { ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000c' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u${ch.code.toString(16).padStart(4, '0')}") else append(ch)
            }
        }
        append('"')
    }
}
