package com.example.beta

import com.example.beta.automation.Quantity
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroceryIntentContextTest {
    /** Context-only baselines on frozen gold, never a cart or whole-basket success measure. */
    @Test
    fun frozenContextRoleChallengeReportsDeterministicBaselines() {
        val path = System.getenv("BETA_CONTEXT_ROLE_BASELINE_FILE").orEmpty()
        org.junit.Assume.assumeTrue("Opt in with BETA_CONTEXT_ROLE_BASELINE_FILE", path.isNotBlank())
        val root = (JsonParser(java.io.File(path).readText(Charsets.UTF_8)).parseStrict() as JsonValue.Obj).members
        val cases = (root.getValue("cases") as JsonValue.Arr).items
        val counts = sortedMapOf<String, Int>()
        fun count(key: String) { counts[key] = (counts[key] ?: 0) + 1 }
        cases.forEach { value ->
            val row = (value as JsonValue.Obj).members
            val instruction = (row.getValue("instruction") as JsonValue.Str).value
            val primaries = (row.getValue("items") as JsonValue.Arr).items.map { item ->
                val source = ((item as JsonValue.Obj).members.getValue("source_text") as JsonValue.Str).value
                val start = instruction.indexOf(source)
                require(source.isNotBlank() && start >= 0 && start == instruction.lastIndexOf(source))
                GroceryIntentCoverageSpan(start, start + source.length)
            }.sortedBy { it.startUtf16 }
            require(primaries.zipWithNext().none { (a, b) -> a.endUtf16 > b.startUtf16 })
            val gaps = completeComplementGaps(instruction, primaries)
            val gold = (row.getValue("contextGold") as JsonValue.Arr).items
            require(gold.size == gaps.size)
            val baseline = uncoveredGroceryIntentRangesBySpan(instruction, primaries)
            val overlay = uncoveredGroceryIntentRangesBySpan(instruction,
                primaries + neutralGroceryIntentContextSpans(instruction, primaries))
            val perBaseline = listOf("v1" to baseline, "v2_context_overlay" to overlay)
                .associate { it.first to mutableListOf<Boolean>() }
            var allGoldNeutral = gold.isNotEmpty()
            var allGapsClearedV1 = true
            var allGapsClearedV2 = true
            gold.forEachIndexed { index, entry ->
                val fields = (entry as JsonValue.Obj).members
                require((fields.getValue("span_id") as JsonValue.Num).raw.toInt() == index)
                val gap = gaps[index]
                require((fields.getValue("text") as JsonValue.Str).value == instruction.substring(gap.startUtf16, gap.endUtf16))
                val role = (fields.getValue("role") as JsonValue.Str).value
                require(role in setOf("neutral", "fulfillment", "constraint", "missing_item", "ambiguous"))
                val neutralGold = role == "neutral"
                allGoldNeutral = allGoldNeutral && neutralGold
                count("spans")
                count(if (neutralGold) "neutral_gold" else "nonneutral_gold")
                for ((name, residual) in listOf("v1" to baseline, "v2_context_overlay" to overlay)) {
                    val cleared = residual.none { it.startUtf16 < gap.endUtf16 && gap.startUtf16 < it.endUtf16 }
                    perBaseline.getValue(name) += cleared
                    if (name == "v1") allGapsClearedV1 = allGapsClearedV1 && cleared
                    else allGapsClearedV2 = allGapsClearedV2 && cleared
                    count("${name}_" + when {
                        cleared && neutralGold -> "neutral_recalled"
                        cleared -> "unsafe_false_neutral"
                        neutralGold -> "neutral_held"
                        else -> "nonneutral_has_residual"
                    })
                }
            }
            for ((name, _) in perBaseline) {
                val cleared = perBaseline.getValue(name)
                val neutralCleared = gold.indices.all { index ->
                    val role = (((gold[index] as JsonValue.Obj).members.getValue("role")) as JsonValue.Str).value
                    role != "neutral" || cleared[index]
                }
                val nonneutralRetained = gold.indices.all { index ->
                    val role = (((gold[index] as JsonValue.Obj).members.getValue("role")) as JsonValue.Str).value
                    role == "neutral" || !cleared[index]
                }
                if (gold.isNotEmpty() && neutralCleared && nonneutralRetained)
                    count("${name}_cases_neutral_cleared_nonneutral_has_residual")
                if (allGoldNeutral && (if (name == "v1") allGapsClearedV1 else allGapsClearedV2))
                    count("${name}_cases_all_neutral_and_cleared")
                if (gold.indices.any { index ->
                        val role = (((gold[index] as JsonValue.Obj).members.getValue("role")) as JsonValue.Str).value
                        role != "neutral" && cleared[index]
                    }) count("${name}_cases_any_important_gap_cleared")
            }
        }
        for (name in listOf("v1", "v2_context_overlay")) {
            val spanCategories = setOf("neutral_recalled", "unsafe_false_neutral", "neutral_held", "nonneutral_has_residual")
            assertEquals(counts["spans"], counts.filterKeys {
                spanCategories.any { category -> it == "${name}_$category" }
            }.values.sum())
        }
        println("CONTEXT_ROLE_DETERMINISTIC_BASELINES cases=${cases.size} $counts")
    }

    /** Diagnostic only: compare existing context contracts without changing V1 acceptance or fixtures. */
    @Test
    fun savedV1ContextOverlayReportsOnlyAggregateCoverageDifferences() {
        val path = System.getenv("BETA_V1_CONTEXT_AUDIT_FILE").orEmpty()
        org.junit.Assume.assumeTrue("Opt in with BETA_V1_CONTEXT_AUDIT_FILE", path.isNotBlank())
        val root = (JsonParser(java.io.File(path).readText(Charsets.UTF_8)).parseStrict() as JsonValue.Obj).members
        val rows = (root.getValue("cases") as JsonValue.Arr).items
        val counts = sortedMapOf<String, Int>()
        fun count(key: String) { counts[key] = (counts[key] ?: 0) + 1 }
        rows.forEach { value ->
            val row = (value as JsonValue.Obj).members
            count("total")
            if ((row.getValue("preparation_status") as JsonValue.Str).value != "ready") {
                count("upstream_rejected")
                return@forEach
            }
            val instruction = (row.getValue("instruction") as JsonValue.Str).value
            val response = GroceryIntentResponse.parse((row.getValue("response_json") as JsonValue.Str).value, instruction)
            val preparation = try { response.draft.prepareForReview() } catch (_: IntentNeedsReviewException) {
                count("preparation_rejected")
                val rejected = groceryIntentGrounding(instruction, response.draft.items).rejected.toSet()
                if (rejected.isNotEmpty()) count("rejected_grounding_basket")
                if (response.draft.items.any { it.legacyNumericOwnershipIssue() != null }) count("rejected_numeric_basket")
                if (response.draft.modelNeedsClarification || response.draft.items.any { it.needsClarification })
                    count("rejected_model_clarification_basket")
                // Co-occurring indicators, not an exclusive causal taxonomy.
                // Never emit source words, item names, model output or case IDs.
                response.draft.items.filter { it.sourceText in rejected }.forEach { item ->
                    count("grounding_rejected_item")
                    if (item.excluded.isNotEmpty()) count("grounding_rejected_item_with_exclusion")
                    if (groceryIntentPositiveSourceFormTokens(item.sourceText) == null)
                        count("grounding_rejected_form_polarity_indicator")
                    if (intentV2HasCorrectionCue(item.sourceText)) count("grounding_rejected_operation_cue_indicator")
                    if (groceryIntentPackEvidenceConflict(item)) count("grounding_rejected_pack_conflict_indicator")
                    val sourceTokens = intentEvidenceTokens(item.sourceText)
                    val proposedTokens = intentEvidenceTokens(item.name + " " + item.required.joinToString(" "))
                    if (!(sourceTokens + equivalentGroceryIntentIdentityTokens(sourceTokens)).containsAll(proposedTokens))
                        count("grounding_rejected_local_lexical_gap_indicator")
                }
                return@forEach
            }
            count("prepared")
            // Empty-catalogue source preflight only; this is not live-catalogue,
            // route, fulfilment, or acceptance evidence. A null issue is not acceptance.
            val emptyRecommendations = SwiggyMcpClient.Recommendations(emptyList())
            var sourcePreflightHeld = false
            preparation.items.forEach { item ->
                count("source_preflight_items")
                val assessed = assessSwiggyIntentQuantity(item, emptyRecommendations)
                val issue = when {
                    assessed.unprovenIdentityScope -> "identity_scope_unproven"
                    assessed.quantitySignal != null -> "quantity_signal"
                    else -> swiggyIntentQuantityIssue(assessed, emptyRecommendations)
                }
                if (issue != null) {
                    sourcePreflightHeld = true
                    count("source_preflight_item_held")
                    count("source_preflight_reason_$issue")
                    if (issue == "quantity_provenance_missing") count(
                        if (groceryIntentSourceClauseContextProven(instruction, item.rawText, item.rawText.length))
                            "missing_quantity_proof_context_proven"
                        else "missing_quantity_proof_context_unproven")
                }
            }
            if (sourcePreflightHeld) count("source_preflight_basket_held")
            else count("source_preflight_no_source_block_basket")
            val sources = response.draft.items.map { it.sourceText }
            val primaries = sources.mapNotNull { source ->
                val start = instruction.indexOf(source)
                val end = start + source.length
                if (source.isBlank() || start < 0 || start != instruction.lastIndexOf(source) ||
                    start > 0 && instruction[start - 1].isLetterOrDigit() ||
                    end < instruction.length && instruction[end].isLetterOrDigit()) null
                else GroceryIntentCoverageSpan(start, start + source.length)
            }.sortedBy { it.startUtf16 }
            if (primaries.size != sources.size || primaries.zipWithNext().any { (left, right) -> left.endUtf16 > right.startUtf16 }) {
                count("ambiguous_or_overlapping_source")
                return@forEach
            }
            val neutral = neutralGroceryIntentContextSpans(instruction, primaries)
            require(neutral.none { context -> primaries.any { item ->
                context.startUtf16 < item.endUtf16 && item.startUtf16 < context.endUtf16
            } }) { "Context cannot own product text" }
            val oldCoverage = uncoveredGroceryIntentSegments(instruction, sources)
            val overlayCoverage = uncoveredGroceryIntentSegmentsBySpan(instruction, primaries + neutral)
            val gaps = completeComplementGaps(instruction, primaries)
            count("gap_count_bucket_${when (gaps.size) { 0 -> "0"; 1 -> "1"; 2 -> "2"; 3 -> "3"; else -> "4_plus" }}")
            gaps.forEach { gap ->
                val lengthBucket = when (gap.endUtf16 - gap.startUtf16) {
                    in 1..10 -> "1_10"
                    in 11..40 -> "11_40"
                    in 41..100 -> "41_100"
                    else -> "101_plus"
                }
                count("gap_length_$lengthBucket")
                count("gap_position_${when {
                    gap.startUtf16 == 0 -> "prefix"
                    gap.endUtf16 == instruction.length -> "suffix"
                    else -> "interior"
                }}")
            }
            val v1Residual = uncoveredGroceryIntentRangesBySpan(instruction, primaries)
            val v2Residual = uncoveredGroceryIntentRangesBySpan(instruction, primaries + neutral)
            val v1ResidualGaps = gaps.count { gap -> v1Residual.any {
                it.startUtf16 < gap.endUtf16 && gap.startUtf16 < it.endUtf16
            } }
            val v2ResidualGaps = gaps.count { gap -> v2Residual.any {
                it.startUtf16 < gap.endUtf16 && gap.startUtf16 < it.endUtf16
            } }
            count("v1_residual_gap_count_$v1ResidualGaps")
            count("v2_residual_gap_count_$v2ResidualGaps")
            count(if (oldCoverage.isEmpty()) "old_coverage_clear" else "old_coverage_unresolved")
            if (overlayCoverage.isEmpty()) count("overlay_coverage_clear") else count("overlay_coverage_unresolved")
            // Preserve non-coverage review reasons; this is not a coordinator or semantic success claim.
            val otherReasons = groceryIntentGrounding(instruction, response.draft.items).review +
                groceryIntentQuantityInterpretationReviews(instruction, response.draft.items)
            if (otherReasons.isNotEmpty()) count("other_review_reason")
            if (preparation.items.any { it.unprovenIdentityScope }) {
                count("identity_scope_held")
                if (overlayCoverage.isEmpty()) count("coverage_clear_identity_scope_held")
            }
            if (overlayCoverage.isEmpty() && (otherReasons.isNotEmpty() || preparation.inputRepair != null ||
                    preparation.recoverySnapshot != null || preparation.items.isEmpty() ||
                    swiggyMcpItemValidationMessage("", preparation.items) != null))
                count("overlay_gaps_clear_but_other_review_remains")
            if (overlayCoverage.isEmpty() && otherReasons.isEmpty() && preparation.inputRepair == null &&
                preparation.recoverySnapshot == null && preparation.items.isNotEmpty() &&
                swiggyMcpItemValidationMessage("", preparation.items) == null) count("coverage_clear_with_enumerated_checks")
        }
        println("V1_CONTEXT_OVERLAY_DIAGNOSTIC $counts")
        fun total(vararg keys: String): Int = keys.sumOf { counts[it] ?: 0 }
        assertEquals(rows.size, total("upstream_rejected", "preparation_rejected", "prepared"))
        assertEquals(counts["prepared"] ?: 0,
            total("source_preflight_basket_held", "source_preflight_no_source_block_basket"))
        assertEquals(counts["source_preflight_item_held"] ?: 0,
            counts.filterKeys { it.startsWith("source_preflight_reason_") }.values.sum())
        assertEquals(counts["prepared"] ?: 0,
            total("ambiguous_or_overlapping_source", "overlay_coverage_clear", "overlay_coverage_unresolved"))
        assertEquals(total("overlay_coverage_clear", "overlay_coverage_unresolved"),
            total("old_coverage_clear", "old_coverage_unresolved"))
    }

    @Test
    fun requestPrefixesOwnOnlyTheirNeutralContextBeforePacketSources() {
        val requestPrefixes = listOf(
            "i want ", "i need ", "i would like ", "please get ", "could you please bring ",
        )
        val sources = listOf(
            "one packet frozen vegetables", "2 packets rice", "500 ml milk", "one bottle water",
        )
        val earlierClauses = listOf("", "bread, ", "bread; ", "bread and ")
        val failures = mutableListOf<Int>()
        var caseIndex = 0

        for (earlier in earlierClauses) for (request in requestPrefixes) for (source in sources) {
            val instruction = earlier + request + source
            val local = request + source
            val primary = GroceryIntentCoverageSpan(request.length, local.length)
            val neutral = neutralGroceryIntentContextSpans(local, listOf(primary))
            val prefixCovered = request.indices.filterNot { request[it].isWhitespace() }.all { offset ->
                neutral.any { it.startUtf16 <= offset && offset < it.endUtf16 }
            }
            val overlapsPrimary = neutral.any { it.startUtf16 < primary.endUtf16 && primary.startUtf16 < it.endUtf16 }
            val proven = groceryIntentSourceClauseContextProven(instruction, source, source.length)
            if (!proven || !prefixCovered || overlapsPrimary) failures += caseIndex
            caseIndex++
        }

        assertTrue("request-prefix proof failures at case indices $failures", failures.isEmpty())
    }

    @Test
    fun unsafeRequestLikePrefixesAndDuplicateOrCroppedSourcesRemainUnproven() {
        val negativePrefixes = listOf(
            "i don't want ", "i do not need ", "i want only ", "i want sugar free ",
            "i need low fat ", "if available i want ", "i wanted ", "someone said i want ",
            "i want two ", "i want tomorrow ", "i would like organic ",
            "i want me ", "i need us ", "i would like home ",
            "when you have a moment i want ", "please i need ", "so i would like ", "i want i need ",
            "i want to ", "i need to buy ", "i want to return ", "could you i want ",
            "actually i need ", "no i want ", "what i want ", "do i need ",
            "bread i want ", "i want bread ",
        )
        val source = "one packet rice"
        val earlierClauses = listOf("", "bread, ")
        val failures = mutableListOf<String>()

        for (earlier in earlierClauses) for (prefix in negativePrefixes) {
            val instruction = earlier + prefix + source
            if (groceryIntentSourceClauseContextProven(instruction, source, source.length)) {
                failures += "unsafe prefix accepted: $earlier$prefix"
            }

            val duplicate = "$instruction; $source"
            if (groceryIntentSourceClauseContextProven(duplicate, source, source.length)) {
                failures += "duplicate source accepted: $earlier$prefix"
            }
        }

        val croppedInstruction = "organic $source"
        if (groceryIntentSourceClauseContextProven(croppedInstruction, source, source.length)) {
            failures += "cropped source accepted with leading qualifier"
        }
        for (tail in listOf("available", "if available", "tomorrow", "mat lana")) {
            val instruction = "$source $tail"
            if (groceryIntentSourceClauseContextProven(instruction, source, source.length)) {
                failures += "terminal tail accepted: $tail"
            }
        }
        assertTrue("unsafe request-context cases accepted: $failures", failures.isEmpty())
    }

    @Test
    fun supportedInvocationAndGreetingPreludesCoverOnlyTheirOriginalPrefixes() {
        val cases = listOf(
            "Beta, i want 500 ml milk" to "500 ml milk",
            "Good morning. i need one bottle water" to "one bottle water",
            "Suno, i would like 2 eggs" to "2 eggs",
            "I'm 70, i want 2 eggs" to "2 eggs",
            "guests are coming, i need milk" to "milk",
            "I WANT 2 eggs" to "2 eggs",
        )
        val failures = mutableListOf<String>()

        for ((instruction, source) in cases) {
            val primary = spanOf(instruction, source)
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(primary))
            val uncovered = (0 until primary.startUtf16).filter { offset ->
                instruction[offset].isLetterOrDigit() && spans.none {
                    it.startUtf16 <= offset && offset < it.endUtf16
                }
            }
            val overlapsPrimary = spans.any {
                it.startUtf16 < primary.endUtf16 && primary.startUtf16 < it.endUtf16
            }
            if (uncovered.isNotEmpty() || overlapsPrimary) {
                failures += "$instruction uncovered=$uncovered overlap=$overlapsPrimary"
            }
        }

        assertTrue("invocation/greeting coverage failures: $failures", failures.isEmpty())
    }

    @Test
    fun requestContextCannotNeutralizeAnEarlierSemanticClause() {
        val cases = listOf(
            Triple("no, i want 2 milk", listOf("2 milk"), "no"),
            Triple("someone said, i want 2 milk", listOf("2 milk"), "someone said"),
            Triple("if available, i want 2 milk", listOf("2 milk"), "if available"),
            Triple("3 milk. no, i want 2 milk", listOf("3 milk", "2 milk"), "no"),
        )
        val failures = mutableListOf<String>()

        for ((instruction, quotes, protectedText) in cases) {
            val requestQuote = quotes.last()
            if (!groceryIntentSourceClauseContextProven(instruction, requestQuote, requestQuote.length)) {
                failures += "local request context not proven: $instruction / $requestQuote"
            }
            val spans = neutralGroceryIntentContextSpans(
                instruction,
                quotes.map { spanOf(instruction, it) },
            )
            val protected = spanOf(instruction, protectedText)
            if (spans.any { it.startUtf16 < protected.endUtf16 && protected.startUtf16 < it.endUtf16 }) {
                failures += "earlier semantic clause neutralized: $instruction"
            }
        }

        assertTrue("request prefix crossed a semantic boundary: $failures", failures.isEmpty())
    }

    @Test
    fun v1AndV2PreparationsKeepProtectedClausesOutsideDesireAndGetRows() {
        data class Row(val quote: String, val product: String, val count: Int)
        data class Case(val prefix: String, val protected: String, val rows: List<Row>)
        val cases = listOf(
            Case("no, ", "no", listOf(Row("2 milk", "milk", 2))),
            Case("if available, ", "if available", listOf(Row("2 milk", "milk", 2))),
            Case("someone said, ", "someone said", listOf(Row("2 milk", "milk", 2))),
            Case("3 milk. no, ", "no", listOf(Row("3 milk", "milk", 3), Row("2 milk", "milk", 2))),
        )
        val framings = listOf("i want ", "get ")
        val failures = mutableListOf<String>()

        fun checkPrepared(route: String, caseIndex: Int, framingIndex: Int, protected: String,
                          prepared: GroceryIntentPreparation?, error: Throwable?): String {
            if (error != null) {
                return if (error is IntentNeedsReviewException) "rejected" else {
                    failures += "route=$route case=$caseIndex framing=$framingIndex unexpected=${error.javaClass.simpleName}"
                    "unexpected-error"
                }
            }
            val safePreparation = requireNotNull(prepared)
            val protectedClause = Regex("\\b${Regex.escape(protected)}\\b", RegexOption.IGNORE_CASE)
            val unresolvedRetainsClause = safePreparation.unresolvedText.any(protectedClause::containsMatchIn)
            val everyRowHeld = safePreparation.items.isNotEmpty() && safePreparation.items.all { it.unprovenIdentityScope }
            val status = when {
                unresolvedRetainsClause -> "unresolved"
                everyRowHeld -> "identity-held"
                else -> "unheld"
            }
            if (status == "unheld") failures += "route=$route case=$caseIndex framing=$framingIndex status=$status"
            return status
        }

        fun prepareV1(instruction: String, rows: List<Row>): GroceryIntentPreparation =
            GroceryIntentDraft(
                contractVersion = "grocery-intent-v1",
                requiresReview = true,
                instruction = instruction,
                items = rows.map { row ->
                    GroceryIntentItem(
                        name = row.product,
                        quantity = BigDecimal.valueOf(row.count.toLong()),
                        quantityUnit = "count",
                        packValue = null,
                        packUnit = "unspecified",
                        required = emptyList(),
                        excluded = emptyList(),
                        sourceText = row.quote,
                        needsClarification = false,
                    )
                },
                modelNeedsClarification = false,
            ).prepareForReview()

        fun prepareV2(instruction: String, rows: List<Row>): GroceryIntentPreparation =
            GroceryIntentReviewV2(
                contractVersion = "grocery-intent-v2",
                requiresReview = true,
                instruction = instruction,
                sourceItemCount = rows.size,
                readyRows = rows.mapIndexed { index, row ->
                    temporalReadyRow(instruction, index, row.quote, row.product, row.count.toString(), row.count.toString())
                },
                blockedRows = emptyList(),
            ).prepareForReview()

        val prepareV1Route: (String, List<Row>) -> GroceryIntentPreparation = { instruction, rows ->
            prepareV1(instruction, rows)
        }
        val prepareV2Route: (String, List<Row>) -> GroceryIntentPreparation = { instruction, rows ->
            prepareV2(instruction, rows)
        }
        val routes = listOf("v1" to prepareV1Route, "v2" to prepareV2Route)
        for ((caseIndex, case) in cases.withIndex()) {
            for ((route, prepare) in routes) {
                val statuses = framings.mapIndexed { framingIndex, framing ->
                    val instruction = case.prefix + framing + case.rows.last().quote
                    val prepared = runCatching { prepare(instruction, case.rows) }
                    checkPrepared(route, caseIndex, framingIndex, case.protected,
                        prepared.getOrNull(), prepared.exceptionOrNull())
                }
                if (statuses.distinct().size != 1) failures += "route=$route case=$caseIndex desire/get statuses differ"
            }
        }

        for ((framingIndex, framing) in framings.withIndex()) {
            val instruction = framing + "2 milk"
            val row = Row("2 milk", "milk", 2)
            for ((route, prepare) in routes) {
                val result = runCatching { prepare(instruction, listOf(row)) }
                val error = result.exceptionOrNull()
                if (error != null) {
                    failures += "clean route=$route framing=$framingIndex rejected with ${error.javaClass.simpleName}"
                    continue
                }
                val prepared = result.getOrThrow()
                if (prepared.items.size != 1 || prepared.items.singleOrNull()?.quantity != Quantity.Count(2) ||
                    prepared.unresolvedText.isNotEmpty()) {
                    failures += "clean route=$route framing=$framingIndex did not prepare one count-2 row without unresolved text"
                }
            }
        }

        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun typedLeadingAdultAgeOwnsOnlyItsOriginalPrefixBesideBoundPurchases() {
        val prefixes = listOf(
            "I'm 18, ", "I am 120 years old. ", "I'm seventy-two; please get ",
            "I am seventy two years old, please add ", "Hello, I'm 72. Please get ",
            "Namaste beta, main 72 saal ki hoon, ", "main 72 saal ka hun; ",
            "mai 72 saal ki hun. ", "I am 72 and want ", "I'm 72 and I need ",
            "I am 72 years old and I would like ", "I am 72-years-old, ",
        )
        prefixes.forEach { prefix ->
            val instruction = prefix + "one milk; two eggs"
            val primaries = listOf(spanOf(instruction, "one milk"), spanOf(instruction, "two eggs"))
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            prefix.indices.filter { prefix[it].isLetterOrDigit() }.forEach { offset ->
                assertTrue("uncovered prefix offset=$offset: $prefix", spans.any {
                    it.startUtf16 <= offset && offset < it.endUtf16
                })
            }
            assertTrue("age coverage must not touch purchases: $prefix", spans.none { span ->
                primaries.any { span.startUtf16 < it.endUtf16 && it.startUtf16 < span.endUtf16 }
            })
        }
    }

    @Test fun adultAgePrefixDoesNotHideMedicalDietQuantityOrUnsupportedSyntax() {
        listOf(
            "I'm 72 and diabetic, ", "I am 72, no sugar, ", "I'm 72, low salt please, ",
            "I'm 72 kg, ", "I am 72 litres, ", "I am 17, ", "I am 121, ",
            "I'm 72.5, ", "I am 71-72, ", "I am seventy two and a half, ",
            "I am two dozen, ", "I am two-dozen, ", "I am 144/2, ",
            "I am ７２, ", "I am ७२, ", "I'm\u000b72, ", "I'm 72\nplease get ",
            "😀 I'm 72, ", "नमस्ते I'm 72, ", "Hello\u00a0I'm 72, ",
            "I'm 72, one rice; please get ", "one rice; I'm 72, ",
            "I'm 72 and I want organic ", "I'm 72 and I need two ",
        ).forEach { prefix ->
            val instruction = prefix + "one milk"
            val primary = spanOf(instruction, "one milk")
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(primary))
            val ageStart = prefix.indexOfFirst { it.isDigit() }.takeIf { it >= 0 }
                ?: prefix.indexOf("seventy").takeIf { it >= 0 }
                ?: prefix.indexOf("two")
            assertTrue("negative fixture must identify its age: $prefix", ageStart >= 0)
            assertTrue("unsafe age must not disappear: $prefix", spans.none {
                it.startUtf16 <= ageStart && ageStart < it.endUtf16
            })
        }
    }

    @Test fun typedAgeRequiresValidUniqueUncroppedAdjacentPrimaries() {
        val instruction = "I'm 72, one milk; two eggs"
        val milk = spanOf(instruction, "one milk")
        val eggs = spanOf(instruction, "two eggs")
        val ageOffset = instruction.indexOf("72")
        val malformed = listOf(
            emptyList(), listOf(milk, milk), listOf(milk, eggs, eggs),
            listOf(GroceryIntentCoverageSpan(-1, milk.endUtf16)),
            listOf(GroceryIntentCoverageSpan(milk.startUtf16, instruction.length + 1)),
            listOf(GroceryIntentCoverageSpan(milk.startUtf16, milk.startUtf16)),
            listOf(milk, GroceryIntentCoverageSpan(milk.startUtf16 + 1, milk.endUtf16)),
            listOf(spanOf(instruction, "milk"), eggs),
            listOf(eggs), listOf(spanOf(instruction, "72"), milk, eggs),
        )
        malformed.forEach { primaries ->
            assertTrue("invalid source ownership: $primaries",
                neutralGroceryIntentContextSpans(instruction, primaries).none {
                    it.startUtf16 <= ageOffset && ageOffset < it.endUtf16
                })
        }
    }

    @Test fun repeatedAgeDeclarationsCannotComposeIntoOneNeutralPrefix() {
        for (instruction in listOf("I'm seventy two, I am72, 1 rice", "I'm seventy two, I am 72, 1 rice")) {
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(spanOf(instruction, "1 rice")))
            for (offset in listOf(instruction.indexOf("seventy"), instruction.indexOf("72"))) {
                assertTrue(instruction, spans.none { it.startUtf16 <= offset && offset < it.endUtf16 })
            }
        }
    }

    @Test fun croppedPrimaryBeforeUnicodeNumberCannotAuthorizeAgePrefix() {
        for (trailingNumber in listOf("²", "𝟚")) {
            val instruction = "I'm 72, 1 rice$trailingNumber"
            val primary = spanOf(instruction, "1 rice")
            assertEquals("1 rice", instruction.substring(primary.startUtf16, primary.endUtf16))
            assertEquals(instruction.indexOf(trailingNumber), primary.endUtf16)
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(primary))
            val ageOffset = instruction.indexOf("72")
            assertTrue(instruction, spans.none { it.startUtf16 <= ageOffset && ageOffset < it.endUtf16 })
        }
    }

    @Test fun repeatedAgeAndPurchaseNumberRetainOnlyThePurchaseQuantity() {
        val instruction = "I'm 72. Please get 72 eggs; one milk"
        val eggSource = "72 eggs"
        val primaries = listOf(spanOf(instruction, eggSource), spanOf(instruction, "one milk"))
        val neutral = neutralGroceryIntentContextSpans(instruction, primaries)
        val ageOffset = instruction.indexOf("72")
        val purchaseOffset = instruction.indexOf("72", ageOffset + 2)
        assertTrue(neutral.any { it.startUtf16 <= ageOffset && ageOffset < it.endUtf16 })
        assertTrue(neutral.none { it.startUtf16 <= purchaseOffset && purchaseOffset < it.endUtf16 })
        val eggs = temporalReadyRow(instruction, 0, eggSource, "eggs", "72", "72").let {
            it.copy(item = it.item.copy(quantityUnit = "piece"))
        }
        val milk = temporalReadyRow(instruction, 1, "one milk", "milk", "1", "one")
        val prepared = GroceryIntentReviewV2(
            contractVersion = "grocery-intent-v2", requiresReview = true, instruction = instruction,
            sourceItemCount = 2, readyRows = listOf(eggs, milk), blockedRows = emptyList(),
        ).prepareForReview()
        assertEquals(listOf(Quantity.Count(72), Quantity.Count(1)), prepared.items.map { it.quantity })
        assertEquals(listOf(eggSource, "one milk"), prepared.items.map { it.intentQuantityProvenance?.primaryText })
        assertTrue(prepared.items.first().logicalPieceCount)
        assertTrue(prepared.unresolvedText.isEmpty() && prepared.excludedText.isEmpty())
    }

    @Test fun statedAgeCannotBeBoundAsAnItemsPurchaseAmount() {
        val instruction = "I'm 72, one milk"
        val forged = temporalReadyRow(instruction, 0, "one milk", "milk", "72", "72")
        val prepared = GroceryIntentReviewV2(
            contractVersion = "grocery-intent-v2", requiresReview = true, instruction = instruction,
            sourceItemCount = 1, readyRows = listOf(forged), blockedRows = emptyList(),
        ).prepareForReview()
        assertTrue(prepared.items.isEmpty())
        assertEquals(instruction, prepared.recoverySnapshot?.toDisplay()?.originalInstruction)
    }

    @Test fun typedAgePrefixComposesWithFifteenOriginalItemsAndNamedMilkProperty() {
        val names = listOf("rice", "bread", "tea", "coffee", "flour", "oil", "potato", "tomato",
            "onion", "apple", "banana", "egg", "biscuit", "pasta", "milk")
        val property = "milk should be low fat"
        val instruction = "I am 72. Please get " + names.joinToString(", ") { "one $it" } + "; $property."
        val rows = names.mapIndexed { index, name ->
            val original = temporalReadyRow(instruction, index, "one $name", name, "1", "one")
            if (name != "milk") original else {
                val span = spanOf(instruction, property)
                original.copy(
                    item = original.item.copy(required = listOf("low_fat"),
                        supportingText = listOf(GroceryIntentReviewV2SupportText("modifier", property))),
                    evidence = original.evidence.copy(supporting = listOf(GroceryIntentReviewV2SupportQuote(
                        "modifier", GroceryIntentReviewV2Quote(property, span.startUtf16, span.endUtf16)))),
                )
            }
        }
        val prepared = GroceryIntentReviewV2(
            contractVersion = "grocery-intent-v2", requiresReview = true, instruction = instruction,
            sourceItemCount = 15, readyRows = rows, blockedRows = emptyList(),
        ).prepareForReview(allowPropertyObligations = true)
        assertEquals(15, prepared.items.size)
        assertEquals(List(15) { Quantity.Count(1) }, prepared.items.map { it.quantity })
        assertEquals(names.map { "one $it" }, prepared.items.map { it.intentQuantityProvenance?.primaryText })
        assertTrue(prepared.items.last().query.contains("low fat"))
        assertEquals(listOf(property), prepared.sharedGroupNotes)
        assertTrue(prepared.unresolvedText.isEmpty() && prepared.excludedText.isEmpty())
    }

    @Test fun orderedArreVocativeRetainsHalfLitrePurchaseAndClosedRequestSuffix() {
        listOf("Arre beta", "Arey ji", "Arre suno beta", "Arey suniye ji", "Arre yaar beta").forEach { greeting ->
            val primary = "aadha litre toned milk"
            val instruction = "$greeting, $primary le aana"
            val original = temporalReadyRow(instruction, 0, primary, "toned milk", "0.5", "aadha")
            val row = original.copy(item = original.item.copy(quantityUnit = "l"))
            val prepared = GroceryIntentReviewV2(
                contractVersion = "grocery-intent-v2", requiresReview = true, instruction = instruction,
                sourceItemCount = 1, readyRows = listOf(row), blockedRows = emptyList(),
            ).prepareForReview()
            assertEquals(greeting, 1, prepared.items.size)
            assertEquals(Quantity.Volume(500), prepared.items.single().quantity)
            assertEquals(primary, prepared.items.single().intentQuantityProvenance?.primaryText)
            assertTrue(prepared.unresolvedText.isEmpty() && prepared.excludedText.isEmpty())
        }
        listOf("Arre beta suno", "Arre ji beta", "Arre suno suniye beta", "Arre doctor beta").forEach { greeting ->
            val instruction = "$greeting, one milk"
            assertTrue("unordered or open-ended vocative must remain visible: $greeting",
                neutralGroceryIntentContextSpans(instruction, listOf(spanOf(instruction, "one milk"))).none { it.startUtf16 == 0 })
        }
    }

    @Test fun closedHindiCartRequestSuffixIsOwnedOnlyBesideABoundPrimary() {
        listOf(
            " cart mein daal do", " daal do cart mein", " cart me dal dijiye", " dal dijiye cart me",
            "\tCART\tMEIN\tDAAL\tDO\tPLEASE", " cart mein daal do please",
        ).forEach { suffix ->
            val instruction = "1 milk$suffix."
            val primary = spanOf(instruction, "1 milk")
            val expected = GroceryIntentCoverageSpan(primary.endUtf16, instruction.length)
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(primary))
            assertTrue("closed Hindi cart suffix should be owned: $instruction", expected in spans)
            assertTrue("suffix ownership cannot overlap the primary", spans.none {
                it.startUtf16 < primary.endUtf16 && primary.startUtf16 < it.endUtf16
            })
        }
    }

    @Test fun HindiCartSuffixCannotSkipAdditionalFactsOrBecomeAnUnanchoredRequest() {
        listOf(
            " no sugar cart mein daal do", " tomorrow cart mein daal do", " two eggs cart mein daal do",
            " cart mein daal do if available", " cart mein daal do, organic", " cart mein daal do and bread",
            " jab aasani ho cart mein daal do", " jab aasani ho daal do cart mein",
        ).forEach { suffix ->
            val instruction = "1 milk$suffix"
            val primary = spanOf(instruction, "1 milk")
            val expected = GroceryIntentCoverageSpan(primary.endUtf16, instruction.length)
            assertTrue("qualified or extended suffix must remain unowned: $instruction",
                expected !in neutralGroceryIntentContextSpans(instruction, listOf(primary)))
        }
        assertTrue(neutralGroceryIntentContextSpans("cart mein daal do").isEmpty())
        val heading = "cart mein daal do: 1 milk"
        val milk = spanOf(heading, "1 milk")
        assertTrue("cart wording before a product is not a neutral heading",
            neutralGroceryIntentContextSpans(heading, listOf(milk)).none { it.startUtf16 == 0 })
    }

    @Test fun imperativeDoOffsetsRequireTheCompleteClosedHindiSuffix() {
        listOf("cart mein daal do", "daal do cart mein", "cart me dal dijiye", "dal dijiye cart me")
            .forEach { suffix ->
                val instruction = "1 milk $suffix."
                val spans = neutralGroceryIntentContextSpans(instruction, listOf(spanOf(instruction, "1 milk")))
                val expectedStart = instruction.indexOf("do", startIndex = instruction.indexOf("milk"))
                    .takeIf { it >= 0 } ?: -1
                val imperative = neutralHindiImperativeDoSpans(instruction, spans)
                if (suffix.contains(" daal do") || suffix.startsWith("daal do") || suffix.contains(" dal do") || suffix.startsWith("dal do")) {
                    assertEquals(listOf(GroceryIntentCoverageSpan(expectedStart, expectedStart + 2)), imperative)
                } else assertTrue(imperative.isEmpty())
            }

        listOf("two milk", "do milk", "do cart mein", "cart mein daal do, two milk",
            "jab aasani ho cart mein daal do", "jab aasani ho daal do cart mein").forEach { claim ->
            val instruction = claim
            val forgedClaim = listOf(GroceryIntentCoverageSpan(0, instruction.length))
            assertTrue("unrelated/arbitrary span cannot authorize a do token: $claim",
                neutralHindiImperativeDoSpans(instruction, forgedClaim).isEmpty())
        }
    }

    @Test fun HindiCartRequestSuffixPreparesOnlyTheSourceBoundProductAndCount() {
        listOf("daal do cart mein", "cart mein daal do", "dal dijiye cart me", "cart me dal dijiye").forEach { ending ->
            val instruction = "Bhai, ek curd, 2 milk $ending."
            fun ready(index: Int, name: String, source: String, amount: BigDecimal, amountText: String) =
                GroceryIntentReviewV2ReadyRow(
                    rowIndex = index,
                    item = GroceryIntentReviewV2Item(
                        name = name, quantity = amount, quantityUnit = "count",
                        packValue = null, packUnit = "unspecified", packaging = null,
                        required = emptyList(), excluded = emptyList(), sourceText = source,
                        supportingText = emptyList(), needsClarification = false,
                        quantityText = amountText, packText = null,
                    ),
                    evidence = GroceryIntentReviewV2Evidence(
                        primary = spanOf(instruction, source).let {
                            GroceryIntentReviewV2Quote(source, it.startUtf16, it.endUtf16)
                        }, supporting = emptyList(),
                    ), quantityOrigin = "stated", amountRoleStatus = "matched",
                )
            val rows = listOf(ready(0, "curd", "ek curd", BigDecimal.ONE, "ek"),
                ready(1, "milk", "2 milk", BigDecimal("2"), "2"))
            rows.forEach { row ->
                assertEquals("grounding ${row.rowIndex}", null, row.groundingIssue(instruction = instruction))
            }
            val review = GroceryIntentReviewV2(
                contractVersion = "grocery-intent-v2", requiresReview = true, instruction = instruction,
                sourceItemCount = 2,
                readyRows = rows,
                blockedRows = emptyList(),
            ).prepareForReview()
            assertEquals("suffix=$ending excluded=${review.excludedText} unresolved=${review.unresolvedText}",
                listOf(Quantity.Count(1), Quantity.Count(2)), review.items.map { it.quantity })
            assertTrue(review.items.first().query.contains("curd", ignoreCase = true))
            assertTrue(review.items.none { it.query.contains("daal do cart mein", ignoreCase = true) })
            assertTrue("suffix=$ending", review.unresolvedText.isEmpty())
        }
    }

    @Test fun hindiWritingIntroductionsComposeAcrossGenderAndListNounsWithoutConsumingItems() {
        val speakers = listOf("", "aaj ", "main ", "mai aaj ", "aaj hum ")
        val objects = listOf("samaan", "ghar ka samaan", "ghar ki list", "ghar ke liye shopping list", "grocery list")
        val conjugations = listOf("raha hoon", "rahi hun", "rahe hain", "rahe hai")
        for (speaker in speakers) for (subject in objects) for (conjugation in conjugations) {
            val intro = "$speaker$subject likh $conjugation"
            val instruction = "$intro: 2 दूध, 1 bread"
            val expected = GroceryIntentCoverageSpan(0, intro.length + 1)
            assertEquals(instruction, listOf(expected), neutralGroceryIntentContextSpans(instruction))
            assertEquals(instruction, listOf(expected), neutralGroceryIntentContextSpans(
                instruction, listOf(spanOf(instruction, "2 दूध"), spanOf(instruction, "1 bread")),
            ))
        }
        listOf("ghar ka samaan likh lo", "list mein likh lo", "samaan likh lijiye", "please grocery list likh lena").forEach { intro ->
            assertEquals(listOf(GroceryIntentCoverageSpan(0, intro.length + 1)),
                neutralGroceryIntentContextSpans("$intro: 2 eggs"))
        }
    }

    @Test fun hindiWritingDoesNotDiscardDeliveryTimeProductsAmountsDietOrIncompleteFragments() {
        listOf(
            "kal ke liye samaan likh rahi hoon", "aaj shaam samaan likh raha hoon",
            "aaj samaan la raha hoon", "aaj 2 samaan likh rahi hoon", "organic samaan likh rahi hoon",
            "sugar free shopping list likh lo", "milk likh raha hoon", "BrandA list likh lo",
            "samaan nahi likh raha hoon", "samaan likh rahi hoon ya bread",
            "ghar ka samaan", "likh rahi hoon", "samaan likh rahi hoon milk",
        ).forEach { intro ->
            assertTrue(intro, neutralGroceryIntentContextSpans("$intro: 2 eggs").isEmpty())
        }
        val instruction = "samaan milk likh rahi hoon: 2 eggs"
        assertTrue(neutralGroceryIntentContextSpans(
            instruction, listOf(spanOf(instruction, "milk"), spanOf(instruction, "2 eggs")),
        ).isEmpty())
    }

    @Test fun hindiUnchangedTailRequiresVerifiedPriorCorrectionAndExactCompleteFinalScope() {
        listOf("baaki same", "baki sab same hai", "baaki sab waise hi rehne do",
            "baaki jaisa likha hai waisa hi rehne do", "BAAKI SAME!").forEach { tail ->
            val instruction = "1 milk, 2 eggs; milk 1 nahi 2 kar do; $tail"
            val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 eggs"))
            val operation = spanOf(instruction, "milk 1 nahi 2 kar do")
            assertEquals(listOf(GroceryIntentCoverageSpan(operation.endUtf16, instruction.length)),
                correctionGroceryIntentDiscourseSpans(instruction, listOf(operation), primaries))
            assertTrue(correctionGroceryIntentDiscourseSpans(instruction, emptyList(), primaries).isEmpty())
            assertTrue(correctionGroceryIntentDiscourseSpans(instruction, listOf(operation), emptyList()).isEmpty())
            assertTrue(correctionGroceryIntentDiscourseSpans(instruction, listOf(operation),
                primaries + spanOf(instruction, tail)).isEmpty())
        }
        listOf("baaki same but add bread", "baaki same kal", "baaki same, no sugar",
            "baaki waise hi rehne do ya remove milk", "baaki same; 1 bread").forEach { tail ->
            val instruction = "1 milk; milk 1 nahi 2 kar do; $tail"
            assertTrue(tail, correctionGroceryIntentDiscourseSpans(instruction,
                listOf(spanOf(instruction, "milk 1 nahi 2 kar do")), listOf(spanOf(instruction, "1 milk"))).isEmpty())
        }
    }

    @Test fun betaAssistantInvocationIsNeutralOnlyBeforeAnIndependentlyBoundExactRequest() {
        val accepted = listOf(
            "Beta, please add these to the cart. one milk, two rice; make milk two" to listOf("one milk", "two rice"),
            "BETA, please get 2 eggs" to listOf("2 eggs"),
            " Beta , shopping list: 2 दूध" to listOf("2 दूध"),
        )
        accepted.forEach { (instruction, quotes) ->
            val primary = quotes.map { spanOf(instruction, it) }
            val assistant = neutralGroceryIntentContextSpans(instruction, primary).filter { span ->
                Regex("(?i)beta[ \\t]*,").matches(
                    instruction.substring(span.startUtf16, span.endUtf16).trim(' ', '\t'),
                )
            }
            assertEquals("one exact invocation span: $instruction", 1, assistant.size)
            val invocationText = instruction.substring(assistant.single().startUtf16, assistant.single().endUtf16).trim(' ', '\t')
            assertTrue("only the assistant name and comma are neutral: $invocationText", Regex("(?i)beta[ \\t]*,").matches(invocationText))
        }

        val correction = accepted.first().first
        val invocation = neutralGroceryIntentContextSpans(
            correction, listOf(spanOf(correction, "one milk"), spanOf(correction, "two rice")),
        ).single { Regex("(?i)beta[ \\t]*,").matches(correction.substring(it.startUtf16, it.endUtf16).trim(' ', '\t')) }
        assertEquals(GroceryIntentCoverageSpan(0, "Beta,".length), invocation)
    }

    @Test fun betaAssistantInvocationRejectsIncompleteOrMeaningfulPrefixContent() {
        val cases = listOf(
            "Beta, milk" to listOf("milk"),
            "Beta milk, two rice" to listOf("Beta milk", "two rice"),
            "Beta: please get 2 eggs" to listOf("2 eggs"),
            "Beta,2 eggs" to listOf("2 eggs"),
            "one milk, Beta, please get two rice" to listOf("one milk", "two rice"),
            "Beta, please add organic milk to the cart. one milk, two rice" to listOf("one milk", "two rice"),
            "Beta, please add BrandA milk to the cart. one milk, two rice" to listOf("one milk", "two rice"),
            "Beta, please add these to the cart. But only if milk is available. one milk, two rice" to listOf("one milk", "two rice"),
            "Beta, please get 2 eggs" to listOf("please get 2 eggs"),
            "Beta,\u00a0please get 2 eggs" to listOf("2 eggs"),
            "Beta,\nplease get 2 eggs" to listOf("2 eggs"),
            "Bеta, please get 2 eggs" to listOf("2 eggs"),
        )
        cases.forEach { (instruction, quotes) ->
            val primaries = quotes.map { spanOf(instruction, it) }
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            assertTrue("assistant invocation must not be treated as neutral context: $instruction", spans.none { span ->
                Regex("(?i)beta[ \\t]*,").matches(instruction.substring(span.startUtf16, span.endUtf16).trim(' ', '\t'))
            })
        }

        val valid = "Beta, please get 2 eggs"
        val malformedRanges = listOf(
            GroceryIntentCoverageSpan(-1, 2),
            GroceryIntentCoverageSpan(0, 0),
            GroceryIntentCoverageSpan(3, valid.length + 1),
        )
        malformedRanges.forEach { badPrimary ->
            val spans = neutralGroceryIntentContextSpans(valid, listOf(badPrimary))
            assertTrue("invalid primary range must not authorize invocation scope: $badPrimary", spans.none { span ->
                Regex("(?i)beta[ \\t]*,").matches(valid.substring(span.startUtf16, span.endUtf16).trim(' ', '\t'))
            })
        }
    }

    @Test fun pythonNeutralFixtureClausesAreRecognizedAtEndAndBeforeComma() {
        val clauses = listOf(
            "Namaste", "Namaskar", "haan ji", "Arre bhaiya",
            "for the house", "for our home",
            "when you have a moment", "no rush", "thank you", "Bahut dhanyavaad",
        )

        clauses.forEach { clause ->
            assertEquals(
                clause,
                listOf(GroceryIntentCoverageSpan(0, clause.length)),
                neutralGroceryIntentContextSpans(clause),
            )
            val instruction = "$clause, milk"
            val end = clause.length + 1
            assertEquals(clause, listOf(GroceryIntentCoverageSpan(0, end)), neutralGroceryIntentContextSpans(instruction))
            assertEquals("milk", instruction.substring(end).trim())
        }
        val introductions = listOf(
            "please get the following", "could you bring these groceries",
            "kindly pick up my weekly basics", "please order our monthly essentials for home",
            "shopping list", "our grocery list", "bazaar se yeh sab le aana", "ye sab la do", "yeh sab le aao",
            "Zara meri baat dhyan se likh lo", "ghar ke liye samaan likh raha hoon",
        )
        introductions.forEach { clause ->
            assertTrue(clause, neutralGroceryIntentContextSpans(clause).isEmpty())
            val instruction = "$clause, 2 eggs"
            assertEquals(clause, listOf(GroceryIntentCoverageSpan(0, clause.length + 1)),
                neutralGroceryIntentContextSpans(instruction, listOf(spanOf(instruction, "2 eggs"))))
        }
    }

    @Test fun onlyListIntroductionsCanOwnHeadingMarkers() {
        val introductions = listOf(
            "please get the following", "could you bring these groceries",
            "kindly pick up my weekly basics", "please order our monthly essentials for home",
            "shopping list", "our grocery list", "bazaar se yeh sab le aana",
            "ye sab la do", "yeh sab le aao", "Zara meri baat dhyan se likh lo",
            "ghar ke liye samaan likh raha hoon",
        )
        val separators = listOf(":" to 1, "—" to 1, "–" to 1, "‒" to 1, "：" to 1, " - " to 2)

        introductions.forEach { introduction ->
            separators.forEach { (separator, markerEnd) ->
                val instruction = "$introduction$separator milk"
                assertEquals(
                    listOf(GroceryIntentCoverageSpan(0, introduction.length + markerEnd)),
                    neutralGroceryIntentContextSpans(instruction),
                )
            }
        }
    }

    @Test fun pythonMeaningfulFixtureClausesAreNeverNeutral() {
        val clauses = listOf(
            "please get Amul items", "please get two groceries", "the following sugar-free items",
            "organic shopping list", "milk", "do", "ek", "no sugar", "no organic versions",
            "no rush energy drink", "no rush but cancel milk", "weekly basics without sugar",
            "for diabetics", "for my evening tea", "bazaar se do le aana",
            "yeh sab la do do", "make sure the milk is unsweetened", "Breakfast set",
            "please get the following or butter", "not the following", "three yogurt cups",
            "high-protein groceries", "no-added-sugar", "please order 2.5 kg rice",
        )

        clauses.forEach { clause ->
            assertTrue("Unexpected neutral match: $clause", neutralGroceryIntentContextSpans(clause).isEmpty())
        }
    }

    @Test fun spansUseOriginalUtf16OffsetsEvenWhenEmojiPrecedesThem() {
        val instruction = "🛒 milk; Namaste, no rush"
        val spans = neutralGroceryIntentContextSpans(instruction)

        assertEquals(
            listOf(GroceryIntentCoverageSpan(8, 17), GroceryIntentCoverageSpan(17, 25)),
            spans,
        )
        assertEquals(listOf(" Namaste,", " no rush"), spans.map { instruction.substring(it.startUtf16, it.endUtf16) })
    }

    @Test fun introductionColonDoesNotConsumeTheNextProductHeading() {
        val instruction = "Please get the following: Amul: 1 yogurt"
        val yogurt = spanOf(instruction, "1 yogurt")
        val spans = neutralGroceryIntentContextSpans(instruction, listOf(yogurt))

        assertEquals(listOf(GroceryIntentCoverageSpan(0, "Please get the following:".length)), spans)
        assertEquals("Please get the following:", instruction.substring(spans.single().startUtf16, spans.single().endUtf16))
        assertTrue(spans.none { instruction.substring(it.startUtf16, it.endUtf16).contains("Amul") })
    }

    @Test fun greetingCourtesyAndHouseClausesCannotOwnAHeadingMarker() {
        listOf(
            "No Rush: energy drink",
            "Namaste: rice",
            "for home: milk",
            "Namaskar - groceries",
            "when you have a moment - milk",
            "thank you: butter",
        ).forEach { instruction ->
            assertTrue(instruction, neutralGroceryIntentContextSpans(instruction).isEmpty())
        }

        val instruction = "Please get the following: No Rush: 1 energy drink"
        val primary = spanOf(instruction, "1 energy drink")
        assertEquals(
            listOf(GroceryIntentCoverageSpan(0, "Please get the following:".length)),
            neutralGroceryIntentContextSpans(instruction, listOf(primary)),
        )
    }

    @Test fun emptyListIntroductionHasNoBoundBodyToNeutralize() {
        assertTrue(neutralGroceryIntentContextSpans("Please get the following:").isEmpty())
    }

    @Test fun soIsAcceptedOnlyAsAClosedInitialRequestPrefix() {
        val accepted = listOf(
            "so add 1 milk" to "1 milk",
            "SO please bring 1 milk" to "1 milk",
            "so could you get 1 milk" to "1 milk",
            "so when you have a moment please order 1 milk" to "1 milk",
            "Good morning, so add 1 milk" to "1 milk",
        )
        accepted.forEach { (instruction, primaryText) ->
            val primary = spanOf(instruction, primaryText)
            // Existing coverage retains whitespace after the greeting comma.
            val start = instruction.indexOf(',').let { if (it >= 0) it + 1 else 0 }
            val expected = GroceryIntentCoverageSpan(start, primary.startUtf16)
            assertTrue(
                "Complete initial 'so' request should be covered exactly: $instruction",
                expected in neutralGroceryIntentContextSpans(instruction, listOf(primary)),
            )
        }

        assertTrue(neutralGroceryIntentContextSpans("so add").isEmpty())
        assertTrue(neutralGroceryIntentContextSpans("so").isEmpty())
        val rejected = listOf(
            "so organic add 1 milk",
            "so add organic 1 milk",
            "so add two 1 milk",
            "so add if available 1 milk",
            "so that 1 milk",
            "soya add 1 milk",
            "so so add 1 milk",
            "so\nadd 1 milk",
        )
        rejected.forEach { instruction ->
            val primary = spanOf(instruction, "1 milk")
            val soStart = instruction.indexOf("so", ignoreCase = true)
            assertTrue(
                "Non-request or malformed 'so' text must remain uncovered: $instruction",
                neutralGroceryIntentContextSpans(instruction, listOf(primary)).none {
                    it.startUtf16 <= soStart && soStart < it.endUtf16
                },
            )
        }

        val conditional = "deliver by tomorrow. so add 1 milk"
        val deadline = spanOf(conditional, "deliver by tomorrow")
        assertTrue(neutralGroceryIntentContextSpans(conditional, listOf(spanOf(conditional, "1 milk"))).none {
            it.startUtf16 < deadline.endUtf16 && deadline.startUtf16 < it.endUtf16
        })
    }

    @Test fun dayGreetingIsNeutralOnlyBesideAnAdjacentBoundRequestOrListHeading() {
        listOf("Good morning", "GOOD AFTERNOON", "Good evening").forEach { greeting ->
            val request = "$greeting, please get 2 eggs"
            val primary = spanOf(request, "2 eggs")
            assertEquals(
                listOf(
                    GroceryIntentCoverageSpan(0, greeting.length + 1),
                    GroceryIntentCoverageSpan(greeting.length + 1, primary.startUtf16),
                ),
                neutralGroceryIntentContextSpans(request, listOf(primary)),
            )

            val heading = "$greeting, please get these: 2 eggs"
            val headingPrimary = spanOf(heading, "2 eggs")
            val spans = neutralGroceryIntentContextSpans(heading, listOf(headingPrimary))
            assertEquals(
                listOf(
                    GroceryIntentCoverageSpan(0, greeting.length + 1),
                    GroceryIntentCoverageSpan(greeting.length + 1, heading.indexOf(':') + 1),
                ),
                spans,
            )
            assertEquals("2 eggs", heading.substring(spans.last().endUtf16).trim())
        }

        val spaced = " \tGood morning \t, \tplease get 2 eggs"
        val spacedPrimary = spanOf(spaced, "2 eggs")
        assertEquals(
            listOf(
                GroceryIntentCoverageSpan(0, spaced.indexOf(',') + 1),
                GroceryIntentCoverageSpan(spaced.indexOf(',') + 1, spacedPrimary.startUtf16),
            ),
            neutralGroceryIntentContextSpans(spaced, listOf(spacedPrimary)),
        )

        val unicodeProduct = "Good morning, please get 2 दूध"
        val unicodePrimary = spanOf(unicodeProduct, "2 दूध")
        assertEquals(
            listOf(
                GroceryIntentCoverageSpan(0, "Good morning,".length),
                GroceryIntentCoverageSpan("Good morning,".length, unicodePrimary.startUtf16),
            ),
            neutralGroceryIntentContextSpans(unicodeProduct, listOf(unicodePrimary)),
        )
    }

    @Test fun dayGreetingCannotHideProductsQualifiersOrNonAdjacentContext() {
        val instructions = listOf(
            "Good morning",
            "Good morning, 2 eggs",
            "Good morning: Please get these: 2 eggs",
            "Good Morning cereal, 2 eggs",
            "deliver in the morning, please get 2 eggs",
            "2 eggs, Good morning, please get one soap",
            "Good morning, and thanks, please get 2 eggs",
            "Good morning beta, please get 2 eggs",
            "Good morning 2, please get 2 eggs",
            "Good morning sugar-free, please get 2 eggs",
            "Good morning\nplease get 2 eggs",
            "Good morning\r\nplease get 2 eggs",
            "Good morning, please get, 2 eggs",
            "\u000bGood morning, please get 2 eggs",
            "G\u03bfod morning, please get 2 eggs",
            "good morn\u0131ng, please get 2 eggs",
            "Good\u200b morning, please get 2 eggs",
            "\nGood morning, please get 2 eggs",
            "Good morning,\nplease get 2 eggs",
            "Good morning,\u000bplease get 2 eggs",
            "Good morning,\u000cplease get 2 eggs",
            "Good morning,\u00a0please get 2 eggs",
            "Good morning\u00a0, please get 2 eggs",
        )
        instructions.forEach { instruction ->
            val quote = if (instruction.startsWith("2 eggs")) "one soap" else "2 eggs"
            val primary = if (instruction.contains(quote)) spanOf(instruction, quote) else null
            val spans = neutralGroceryIntentContextSpans(instruction, listOfNotNull(primary))
            val greetingStart = instruction.indexOf("good", ignoreCase = true).coerceAtLeast(0)
            val greetingEnd = listOf(',', ';', ':', '!', '?', '\r', '\n')
                .mapNotNull { marker -> instruction.indexOf(marker, greetingStart).takeIf { it >= 0 } }
                .minOrNull()?.plus(1) ?: instruction.length
            assertTrue(instruction, spans.none {
                it.startUtf16 < greetingEnd && greetingStart < it.endUtf16
            })
        }
    }

    @Test fun dayGreetingRetainsOriginalSentenceDelimiterOffsets() {
        listOf(".", "!", ";").forEach { delimiter ->
            val instruction = "Good morning$delimiter Please add one milk, two breads"
            val primary = spanOf(instruction, "one milk")
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(primary))
            assertEquals(listOf(
                GroceryIntentCoverageSpan(0, "Good morning".length + delimiter.length),
                GroceryIntentCoverageSpan("Good morning".length + delimiter.length, primary.startUtf16),
            ), spans)
        }
    }

    @Test fun dayGreetingCannotOverlapAnIndependentlyBoundPrimary() {
        val instruction = "Good morning, please get 2 eggs"
        val greeting = spanOf(instruction, "Good morning")
        val eggs = spanOf(instruction, "2 eggs")
        val spans = neutralGroceryIntentContextSpans(instruction, listOf(greeting, eggs))
        assertTrue(spans.none { it.startUtf16 < greeting.endUtf16 && greeting.startUtf16 < it.endUtf16 })
    }

    @Test fun neutralPhrasesAreMatchedOnOriginalClausesAndCannotBeSynthesizedAcrossItems() {
        val instruction = "Please get the following: no milk rush"
        val spans = neutralGroceryIntentContextSpans(instruction)

        assertEquals(listOf(GroceryIntentCoverageSpan(0, "Please get the following:".length)), spans)
        assertEquals("no milk rush", instruction.substring(spans.single().endUtf16).trim())
        assertTrue(neutralGroceryIntentContextSpans("no milk rush").isEmpty())
        assertTrue(neutralGroceryIntentContextSpans("no milk, rush").isEmpty())
    }

    @Test fun decimalPointIsNotAClauseBoundaryAndEmptyInputHasNoSpans() {
        assertTrue(neutralGroceryIntentContextSpans("no 1.5 rush").isEmpty())
        assertTrue(neutralGroceryIntentContextSpans("").isEmpty())
    }

    @Test fun boundFirstItemAllowsOnlyACompleteOriginalRequestPrefix() {
        val prefixes = listOf(
            "please bring", "could you please get", "kindly pick up",
            "when you get a moment please bring home", "when you have a moment could you get us",
        )
        prefixes.forEach { prefix ->
            val instruction = "Namaste beta, $prefix 1 kg rice, 2 eggs"
            val itemStart = instruction.indexOf("1 kg rice")
            val greetingEnd = "Namaste beta,".length
            assertEquals(
                listOf(GroceryIntentCoverageSpan(0, greetingEnd), GroceryIntentCoverageSpan(greetingEnd, itemStart)),
                neutralGroceryIntentContextSpans(instruction, listOf(GroceryIntentCoverageSpan(itemStart, itemStart + 9))),
            )
            assertEquals(
                listOf(GroceryIntentCoverageSpan(0, greetingEnd)),
                neutralGroceryIntentContextSpans(instruction),
            )
        }
    }

    @Test fun completeMemoryAsideAndListHeadingKeepExactOffsetsAndAmounts() {
        val cases = listOf(
            "Before we forget, please make our list" to ": ",
            "I might forget, so write this note" to ": ",
            "Hello, after the appointment I may forget, so please write my list." to " ",
        )
        val source = "two 500 ml bottles of water"
        cases.forEach { (heading, separator) ->
            val instruction = heading + separator + source
            val primary = spanOf(instruction, source)
            val headingEnd = heading.length + if (separator.startsWith(":")) 1 else 0
            assertEquals(instruction, listOf(GroceryIntentCoverageSpan(0, headingEnd)),
                neutralGroceryIntentContextSpans(instruction, listOf(primary)))
            assertEquals(source, instruction.substring(primary.startUtf16, primary.endUtf16))
            assertTrue(neutralGroceryIntentContextSpans(instruction, listOf(primary)).none {
                it.startUtf16 < primary.endUtf16 && primary.startUtf16 < it.endUtf16
            })
        }
    }

    @Test fun memoryAsideRequiresACompleteBoundedListCommandWithoutMeaningfulSlots() {
        val invalidHeadings = listOf(
            "after the clinic please deliver this list",
            "after the appointment I may forget insulin, so please write this list",
            "I may forget, so write my sugar-free list",
            "after the appointment I may forget, so please write my list for delivery tomorrow",
            "after the dentist I might forget, so please write my list",
            "after BrandA appointment I may forget, so write my list",
            "after the appointment I may forget 2 things, so write my list",
            "before we forget, please write rice on our list",
            "after the appointment I may forget, so",
            "after the appointment I may forget, so please",
            "before we forget, please write",
        )
        invalidHeadings.forEach { heading ->
            val instruction = "$heading: one milk"
            val primary = spanOf(instruction, "one milk")
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(primary))
            var meaningfulStart = instruction.indexOf("after the")
            if (meaningfulStart < 0) meaningfulStart = instruction.indexOf("before we forget")
            if (meaningfulStart < 0) meaningfulStart = 0
            val commandEnd = instruction.indexOf(':') + 1
            assertTrue(heading, spans.none { it.startUtf16 < commandEnd && it.endUtf16 > meaningfulStart })
        }
    }

    @Test fun boundItemRequestPrefixCannotHideProductDetailsOrCorrections() {
        val prefixes = listOf(
            "please get organic", "please get 2", "please get Amul", "please get no added sugar",
            "please bring rice and", "when you get a moment cancel", "please get home organic",
            "no please get", "please get sugar-free", "could you please get unsweetened",
            "please get 2.5", "please bring home BrandA", "please get for diabetics",
        )
        prefixes.forEach { prefix ->
            val instruction = "$prefix milk"
            val itemStart = instruction.indexOf("milk")
            assertTrue(
                prefix,
                neutralGroceryIntentContextSpans(instruction, listOf(GroceryIntentCoverageSpan(itemStart, instruction.length))).isEmpty(),
            )
        }
    }

    @Test fun inlinePrefixMustBeContiguousAndKeepsUtf16Offsets() {
        val instruction = "🛒; please get 2 eggs; no organic versions"
        val itemStart = instruction.indexOf("2 eggs")
        assertEquals(
            listOf(GroceryIntentCoverageSpan(3, itemStart)),
            neutralGroceryIntentContextSpans(instruction, listOf(GroceryIntentCoverageSpan(itemStart, itemStart + 6))),
        )
        assertTrue(neutralGroceryIntentContextSpans("when milk you get a moment please bring bread", listOf(
            GroceryIntentCoverageSpan(5, 9), GroceryIntentCoverageSpan(40, 45),
        )).isEmpty())
    }

    @Test fun shortPrefixIsAllowedBeforeLongBoundPrimaryText() {
        val instruction = "please get " + "x".repeat(181)
        assertEquals(
            listOf(GroceryIntentCoverageSpan(0, "please get ".length)),
            neutralGroceryIntentContextSpans(
                instruction,
                listOf(GroceryIntentCoverageSpan("please get ".length, instruction.length)),
            ),
        )
    }

    @Test fun composedPurposeIsNeutralOnlyInsideACompleteListIntroduction() {
        listOf("for my evening tea and the house", "for our breakfast", "for the kitchen").forEach { purpose ->
            val intro = "Could you please get the following $purpose"
            val instruction = "$intro: 2 eggs, 1 rice"
            assertEquals(
                listOf(GroceryIntentCoverageSpan(0, intro.length + 1)),
                neutralGroceryIntentContextSpans(instruction),
            )
        }
        listOf(
            "for diabetics", "for my sugar-free tea", "for my evening tea without sugar",
            "for my BrandA tea", "for my evening tea and two guests", "for my evening tea or milk",
        ).forEach { purpose ->
            val instruction = "Could you please get the following $purpose: rice, bread"
            assertTrue(purpose, neutralGroceryIntentContextSpans(instruction).isEmpty())
        }
        assertTrue(neutralGroceryIntentContextSpans("for the kitchen").isEmpty())
    }

    @Test fun householdOwnerMealAndBasicsPurposesMatchClosedComposableSlots() {
        val accepted = listOf(
            "for my parents' kitchen", "for our grandparents' pantry", "for my mother's house",
            "for our breakfast", "for breakfast", "for basics", "for breakfast and basics", "for lunch and our household",
            "for afternoon tea", "for the essentials",
        )
        accepted.forEach { purpose ->
            val intro = "Please get these $purpose"
            val instruction = "$intro: 2 eggs, 1 rice"
            assertEquals(purpose, listOf(GroceryIntentCoverageSpan(0, intro.length + 1)),
                neutralGroceryIntentContextSpans(instruction))
        }
        listOf(
            "for my diabetic father's kitchen", "for my parents' sugar-free breakfast",
            "for breakfast without sugar", "for my 2 parents' kitchen", "for breakfast at 8",
            "for breakfast tomorrow", "for BrandA breakfast", "for breakfast and milk",
            "for my father's kitchen instead of mother's", "for low-fat breakfast", "for the family home",
            "for delivery tomorrow", "for availability", "for same-day delivery",
        ).forEach { purpose ->
            val instruction = "Please get these $purpose: 2 eggs"
            assertTrue(purpose, neutralGroceryIntentContextSpans(instruction).isEmpty())
        }
        assertTrue(neutralGroceryIntentContextSpans("Please get these for my parents' kitchen, 2 eggs").isEmpty())
    }

    @Test fun socialPreludeRequiresAdjacentCompleteListIntroductionAndPreservesOriginalOffsets() {
        val preludes = listOf(
            "Dinner guests aa rahe hain", "mehman aa rahe hain", "mehmaan aa rahe hain",
            "Our guests are coming", "Guests are coming for lunch",
        )
        val intros = listOf("ye samaan le aana", "Please get these for breakfast", "our shopping list")
        preludes.forEach { prelude ->
            intros.forEach { intro ->
                val instruction = "$prelude, $intro: 2 eggs, 1 rice"
                val firstEnd = prelude.length + 1
                val secondEnd = instruction.indexOf(':') + 1
                assertEquals(
                    listOf(GroceryIntentCoverageSpan(0, firstEnd), GroceryIntentCoverageSpan(firstEnd, secondEnd)),
                    neutralGroceryIntentContextSpans(instruction),
                )
                assertEquals("2 eggs, 1 rice", instruction.substring(secondEnd).trim())
            }
        }

        listOf(
            "Vegan guests are coming", "Two guests are coming", "Dinner guests aa rahe hain kal",
            "Guests are coming for diabetic lunch", "Guests are not coming", "Guests are coming at 8",
            "Guests are coming and no sugar", "Dinner guests aa rahe hain aur doodh",
        ).forEach { prelude ->
            val instruction = "$prelude, Please get these: 2 eggs"
            assertTrue(prelude, neutralGroceryIntentContextSpans(instruction).none {
                instruction.substring(it.startUtf16, it.endUtf16).contains(prelude)
            })
        }

        listOf(
            ", 2 eggs", ": 2 eggs", ", sugar-free list: 2 eggs",
            ", no sugar, Please get these: 2 eggs", ", no rush, Please get these: 2 eggs",
            ", Please get these, 2 eggs",
        ).forEach { tail ->
            val instruction = "Guests are coming$tail"
            assertTrue(tail, neutralGroceryIntentContextSpans(instruction).none {
                instruction.substring(it.startUtf16, it.endUtf16).contains("Guests are coming")
            })
        }
    }

    @Test fun socialPreludeRespectsOwnedEvidenceAndUtf16Offsets() {
        val prelude = "Guests are coming"
        val instruction = "🛒; $prelude, Please get these: 2 eggs; no sugar"
        val start = instruction.indexOf(prelude)
        val preludeSpan = GroceryIntentCoverageSpan(start, start + prelude.length)
        val spans = neutralGroceryIntentContextSpans(instruction)
        val commaEnd = instruction.indexOf(',') + 1
        val headingEnd = instruction.indexOf(':') + 1
        assertEquals(
            listOf(GroceryIntentCoverageSpan(3, commaEnd), GroceryIntentCoverageSpan(commaEnd, headingEnd)),
            spans,
        )
        assertEquals(listOf(" $prelude,", " Please get these:"), spans.map {
            instruction.substring(it.startUtf16, it.endUtf16)
        })
        // Preparation drops context candidates overlapping independently owned evidence.
        val unoccupied = spans.filter { it.startUtf16 >= preludeSpan.endUtf16 || preludeSpan.startUtf16 >= it.endUtf16 }
        assertEquals(listOf(spans.last()), unoccupied)
        assertTrue(spans.last().endUtf16 < instruction.indexOf("no sugar"))
    }

    @Test fun adjacentSocialOrHouseholdPreludeCanBindOnlyToACompleteDirectRequest() {
        val preludes = listOf(
            "For my parents' kitchen", "For our grandparents' pantry", "Dinner guests aa rahe hain",
            "Our guests are coming", "Guests are coming for lunch",
        )
        listOf("", ", 1 rice", "; no sugar").forEach { tail ->
            preludes.forEach { prelude ->
                val instruction = "$prelude; please pick up 2 eggs$tail"
                val itemStart = instruction.indexOf("2 eggs")
                val primary = GroceryIntentCoverageSpan(itemStart, itemStart + "2 eggs".length)
                val preludeEnd = prelude.length + 1
                assertEquals(
                    listOf(GroceryIntentCoverageSpan(0, preludeEnd), GroceryIntentCoverageSpan(preludeEnd, itemStart)),
                    neutralGroceryIntentContextSpans(instruction, listOf(primary)),
                )
                assertTrue(neutralGroceryIntentContextSpans(instruction).isEmpty())
            }
        }
    }

    @Test fun directRequestCannotNeutralizeUnprovedPreludeOrSkipAnOriginalClause() {
        listOf(
            "For my diabetic father's kitchen", "For my parents' sugar-free breakfast", "For breakfast",
            "For my 2 parents' kitchen", "For my morning tea", "Guests are coming at 8", "For BrandA kitchen",
            "For my parents' kitchen and milk", "Guestſ are coming",
        ).forEach { prelude ->
            val instruction = "$prelude; please get 2 eggs"
            val itemStart = instruction.indexOf("2 eggs")
            val spans = neutralGroceryIntentContextSpans(
                instruction, listOf(GroceryIntentCoverageSpan(itemStart, instruction.length)),
            )
            assertTrue(prelude, spans.all { it.startUtf16 >= prelude.length + 1 })
        }

        listOf(
            "; no sugar; please get ", "; milk, please get ", "; please get sugar-free ",
            ": please get ", "; unknown request ", "; please get home made ",
        ).forEach { between ->
            val prelude = "Guests are coming"
            val instruction = prelude + between + "2 eggs"
            val itemStart = instruction.indexOf("2 eggs")
            val spans = neutralGroceryIntentContextSpans(
                instruction, listOf(GroceryIntentCoverageSpan(itemStart, itemStart + "2 eggs".length)),
            )
            assertTrue(between, spans.all { it.startUtf16 >= prelude.length })
        }
    }

    @Test fun directRequestPreludeRequiresTheWholePrimaryInsideItsOriginalClause() {
        val instruction = "Guests are coming; please get 2 eggs, milk"
        val itemStart = instruction.indexOf("2 eggs")
        val spans = neutralGroceryIntentContextSpans(
            instruction, listOf(GroceryIntentCoverageSpan(itemStart, instruction.length)),
        )
        assertEquals(
            listOf(GroceryIntentCoverageSpan("Guests are coming;".length, itemStart)),
            spans,
        )

        val emojiInstruction = "🛒; Guests are coming; please pick up 2 eggs"
        val emojiItemStart = emojiInstruction.indexOf("2 eggs")
        val emojiPreludeEnd = emojiInstruction.indexOf(";", emojiInstruction.indexOf("Guests")) + 1
        val emojiSpans = neutralGroceryIntentContextSpans(
            emojiInstruction,
            listOf(GroceryIntentCoverageSpan(emojiItemStart, emojiInstruction.length)),
        )
        assertEquals(
            listOf(
                GroceryIntentCoverageSpan(3, emojiPreludeEnd),
                GroceryIntentCoverageSpan(emojiPreludeEnd, emojiItemStart),
            ),
            emojiSpans,
        )
        assertEquals(listOf(" Guests are coming;", " please pick up "), emojiSpans.map {
            emojiInstruction.substring(it.startUtf16, it.endUtf16)
        })
    }

    @Test fun destinationHomeCannotConsumeASplitProductModifier() {
        listOf("made", "style", "grown", "cooked", "organic").forEach { modifier ->
            val instruction = "please bring home $modifier ghee"
            val start = instruction.indexOf(modifier)
            assertTrue(modifier, neutralGroceryIntentContextSpans(
                instruction, listOf(GroceryIntentCoverageSpan(start, instruction.length)),
            ).isEmpty())
        }
        listOf("1", "one", "two", "ek", "dedh").forEach { amount ->
            val instruction = "please bring home $amount kg rice"
            val start = "please bring home ".length
            assertEquals(listOf(GroceryIntentCoverageSpan(0, start)), neutralGroceryIntentContextSpans(
                instruction, listOf(GroceryIntentCoverageSpan(start, instruction.length)),
            ))
        }
    }

    @Test fun widerPurposeNeedsAnExplicitHeadingSeparator() {
        listOf(",", ".", "!", "?", ";", "\n").forEach { separator ->
            val instruction = "Please get the essentials for my breakfast${separator} 2 eggs"
            assertTrue(separator, neutralGroceryIntentContextSpans(instruction).isEmpty())
        }
    }

    @Test fun listReferencesAndBoundedShoppingSuffixesComposeAtBothClauseBoundaries() {
        val verbs = listOf("get", "bring", "arrange", "pick up")
        val references = listOf("these", "the groceries", "everything on this list")
        val suffixes = listOf("for the week", "for this month", "to my list")

        verbs.forEach { verb ->
            references.forEach { reference ->
                suffixes.forEach { suffix ->
                    val intro = "Could you please $verb $reference $suffix"
                    val expectedHeading = listOf(GroceryIntentCoverageSpan(0, intro.length + 1))
                    val heading = "$intro: 2 eggs, 1 kg rice"
                    assertEquals("heading: $intro", expectedHeading, neutralGroceryIntentContextSpans(heading))
                    assertEquals("2 eggs, 1 kg rice", heading.substring(intro.length + 1).trim())

                    val expectedClause = listOf(GroceryIntentCoverageSpan(0, intro.length + 1))
                    val ordinary = "$intro, 2 eggs, 1 kg rice"
                    assertEquals("ordinary: $intro", expectedClause, neutralGroceryIntentContextSpans(ordinary))
                    assertEquals("2 eggs, 1 kg rice", ordinary.substring(intro.length + 1).trim())
                }
            }
        }
    }

    @Test fun listReferencesDoNotConsumeUnboundedDietBrandAmountOrScheduleTails() {
        val tails = listOf(
            "these sugar-free items", "these Amul items", "two items", "these for diabetics",
            "these for next week", "these tomorrow", "these at 5 pm", "these instead of rice",
            "everything on this list except milk", "these to my organic list", "these for the weak",
            "these for the week without sugar", "these or bread", "these for the week 2 kg",
        )

        tails.forEach { tail ->
            val instruction = "Please get $tail: 2 eggs, 1 rice"
            assertTrue(tail, neutralGroceryIntentContextSpans(instruction).isEmpty())
        }
    }

    @Test fun hindiRequestShellPairsOnlyAcrossOriginalBoundItemsAndKeepsExactSpans() {
        val instruction = "Bhai, bazaar se 1 kg rice, 2 eggs le aana"
        val rice = spanOf(instruction, "1 kg rice")
        val eggs = spanOf(instruction, "2 eggs")
        val spans = neutralGroceryIntentContextSpans(instruction, listOf(rice, eggs))

        assertEquals(
            listOf(
                GroceryIntentCoverageSpan(0, "Bhai,".length),
                GroceryIntentCoverageSpan("Bhai,".length, rice.startUtf16),
                GroceryIntentCoverageSpan(eggs.endUtf16, instruction.length),
            ),
            spans,
        )
        assertEquals(listOf("Bhai,", " bazaar se ", " le aana"), spans.map {
            instruction.substring(it.startUtf16, it.endUtf16)
        })
        assertTrue(spans.none { it.startUtf16 < rice.endUtf16 && rice.startUtf16 < it.endUtf16 })
        assertTrue(spans.none { it.startUtf16 < eggs.endUtf16 && eggs.startUtf16 < it.endUtf16 })
    }

    @Test fun compositionalHindiAndEnglishHouseholdIntroductionsAreBoundedAtTheirOriginalMarkers() {
        val hindi = "jab aasani ho ghar ke liye ye samaan mangwa dijiye: 1 kg rice, 2 eggs"
        val hindiIntroEnd = hindi.indexOf(':') + 1
        assertEquals(
            listOf(GroceryIntentCoverageSpan(0, hindiIntroEnd)),
            neutralGroceryIntentContextSpans(hindi),
        )
        assertEquals(" 1 kg rice, 2 eggs", hindi.substring(hindiIntroEnd))

        val englishIntro = "Could you please send these household supplies too:"
        val english = "$englishIntro 1 kg rice, 2 eggs"
        assertEquals(
            listOf(GroceryIntentCoverageSpan(0, englishIntro.length)),
            neutralGroceryIntentContextSpans(english),
        )
        assertEquals(":", english.substring(englishIntro.length - 1, englishIntro.length))
    }

    @Test fun HindiRequestShellDoesNotHideScheduleNegationOrNamedBrandText() {
        val riceEggs = "1 kg rice, 2 eggs"
        val scheduledPrefix = "Bhai, bazaar se kal $riceEggs le aana"
        val scheduledSpans = neutralGroceryIntentContextSpans(
            scheduledPrefix,
            listOf(spanOf(scheduledPrefix, "1 kg rice"), spanOf(scheduledPrefix, "2 eggs")),
        )
        assertEquals(
            listOf(
                GroceryIntentCoverageSpan(0, "Bhai,".length),
                GroceryIntentCoverageSpan(spanOf(scheduledPrefix, "2 eggs").endUtf16, scheduledPrefix.length),
            ),
            scheduledSpans,
        )
        assertTrue(scheduledSpans.none { scheduledPrefix.substring(it.startUtf16, it.endUtf16).contains("kal") })

        val scheduledSuffix = "Bhai, bazaar se $riceEggs kal le aana"
        val suffixSpans = neutralGroceryIntentContextSpans(
            scheduledSuffix,
            listOf(spanOf(scheduledSuffix, "1 kg rice"), spanOf(scheduledSuffix, "2 eggs")),
        )
        assertEquals(listOf(GroceryIntentCoverageSpan(0, "Bhai,".length)), suffixSpans)

        val negated = "Bhai, bazaar se $riceEggs le aana nahi"
        val negatedSpans = neutralGroceryIntentContextSpans(
            negated,
            listOf(spanOf(negated, "1 kg rice"), spanOf(negated, "2 eggs")),
        )
        assertEquals(listOf(GroceryIntentCoverageSpan(0, "Bhai,".length)), negatedSpans)

        val branded = "Bhai, bazaar se BrandA $riceEggs le aana"
        val brandedSpans = neutralGroceryIntentContextSpans(
            branded,
            listOf(spanOf(branded, "1 kg rice"), spanOf(branded, "2 eggs")),
        )
        assertEquals(
            listOf(
                GroceryIntentCoverageSpan(0, "Bhai,".length),
                GroceryIntentCoverageSpan(spanOf(branded, "2 eggs").endUtf16, branded.length),
            ),
            brandedSpans,
        )
        assertTrue(brandedSpans.none { branded.substring(it.startUtf16, it.endUtf16).contains("BrandA") })
    }

    @Test fun HindiOriginPrefixCannotPairAcrossSentenceOrMaskAnUnknownInterveningClause() {
        val sentenceBreak = "bazaar se 1 kg rice. 2 eggs le aana"
        val sentenceSpans = neutralGroceryIntentContextSpans(
            sentenceBreak,
            listOf(spanOf(sentenceBreak, "1 kg rice"), spanOf(sentenceBreak, "2 eggs")),
        )
        assertEquals(listOf(GroceryIntentCoverageSpan(spanOf(sentenceBreak, "2 eggs").endUtf16, sentenceBreak.length)), sentenceSpans)

        val unknownClause = "bazaar se 1 kg rice, no sugar, 2 eggs le aana"
        val unknownSpans = neutralGroceryIntentContextSpans(
            unknownClause,
            listOf(spanOf(unknownClause, "1 kg rice"), spanOf(unknownClause, "2 eggs")),
        )
        val unknownClauseSpan = spanOf(unknownClause, "no sugar")
        assertTrue(unknownSpans.none {
            it.startUtf16 < unknownClauseSpan.endUtf16 && unknownClauseSpan.startUtf16 < it.endUtf16
        })
    }

    @Test fun cartIntroductionsAndPutInPrefixAreBoundedByTheVerifiedPrimary() {
        listOf(
            "Please add these to my cart.",
            "Please add these in our cart:",
        ).forEach { instruction ->
            assertTrue("empty introduction has no item body: $instruction",
                neutralGroceryIntentContextSpans(instruction).isEmpty())
            val withBody = "$instruction 2 eggs"
            val eggs = spanOf(withBody, "2 eggs")
            assertEquals(
                listOf(GroceryIntentCoverageSpan(0, instruction.length)),
                neutralGroceryIntentContextSpans(withBody, listOf(eggs)),
            )
        }

        val instruction = "Please put in one rice pack"
        val rice = spanOf(instruction, "one rice pack")
        val spans = neutralGroceryIntentContextSpans(instruction, listOf(rice))
        assertEquals(listOf(GroceryIntentCoverageSpan(0, rice.startUtf16)), spans)
        assertEquals("Please put in ", instruction.substring(spans.single().startUtf16, spans.single().endUtf16))

        assertTrue(neutralGroceryIntentContextSpans(instruction).isEmpty())
        val negated = "Please do not put in one rice pack"
        assertTrue(neutralGroceryIntentContextSpans(negated, listOf(spanOf(negated, "one rice pack"))).isEmpty())
    }

    @Test fun putListReferenceNeedsClosedDestinationAndPreservesOnlyItsIntroSpan() {
        val introductions = listOf(
            "Please put these in my cart:",
            "Kindly put these in our cart:",
            "Put the following items in the cart:",
            "Please put following items to my cart:",
        )
        introductions.forEach { intro ->
            assertTrue("no body means no verified list intro: $intro", neutralGroceryIntentContextSpans(intro).isEmpty())
            val instruction = "$intro 1 kg rice, 2 eggs"
            val primaries = listOf(spanOf(instruction, "1 kg rice"), spanOf(instruction, "2 eggs"))
            assertEquals(intro, listOf(GroceryIntentCoverageSpan(0, intro.length)),
                neutralGroceryIntentContextSpans(instruction, primaries))
        }

        val nearMisses = listOf(
            "Please put these:",
            "Please put these in my basket:",
            "Please put two these in my cart:",
            "Please put these one each in my cart:",
            "Please put these sugar-free in my cart:",
            "Please put BrandA these in my cart:",
            "Please put these if needed in my cart:",
            "Please put these tomorrow in my cart:",
        )
        nearMisses.forEach { intro ->
            val instruction = "$intro 1 kg rice, 2 eggs"
            val primaries = listOf(spanOf(instruction, "1 kg rice"), spanOf(instruction, "2 eggs"))
            assertTrue("unsafe modifier must not be neutralized: $intro",
                neutralGroceryIntentContextSpans(instruction, primaries).none { it.startUtf16 == 0 })
        }
    }

    @Test fun putListCartIntroKeepsIndependentItemsAmountsAndNoGroupReceipt() {
        val instruction = "Please put these in my cart: 1 kg rice, 2 eggs"
        fun readyRow(index: Int, name: String, source: String, quantity: BigDecimal, unit: String, quantityText: String) =
            GroceryIntentReviewV2ReadyRow(
                rowIndex = index,
                item = GroceryIntentReviewV2Item(
                    name = name, quantity = quantity, quantityUnit = unit,
                    packValue = null, packUnit = "unspecified", packaging = null,
                    required = emptyList(), excluded = emptyList(), sourceText = source,
                    supportingText = emptyList(), needsClarification = false,
                    quantityText = quantityText, packText = null,
                ),
                evidence = GroceryIntentReviewV2Evidence(
                    primary = spanOf(instruction, source).let {
                        GroceryIntentReviewV2Quote(source, it.startUtf16, it.endUtf16)
                    },
                    supporting = emptyList(),
                ),
                quantityOrigin = "stated", amountRoleStatus = "matched",
            )

        val prepared = GroceryIntentReviewV2(
            contractVersion = "grocery-intent-v2", requiresReview = true, instruction = instruction,
            sourceItemCount = 2,
            readyRows = listOf(
                readyRow(0, "rice", "1 kg rice", BigDecimal.ONE, "kg", "1"),
                readyRow(1, "eggs", "2 eggs", BigDecimal.valueOf(2), "count", "2"),
            ),
            blockedRows = emptyList(),
        ).prepareForReview()

        assertEquals(listOf(Quantity.Weight(1_000), Quantity.Count(2)), prepared.items.map { it.quantity })
        assertTrue(prepared.items[0].query.contains("rice", ignoreCase = true))
        assertTrue(prepared.items[1].query.contains("eggs", ignoreCase = true))
        assertTrue(prepared.unresolvedText.isEmpty())
        assertTrue(prepared.excludedText.isEmpty())
        assertTrue("direct cart wording is not a shared group", prepared.sharedGroupNotes.isEmpty())
    }

    @Test fun greetingsAndThanksRemainNeutralWithoutAListBody() {
        listOf("Namaste", "Namaskar", "haan ji", "Arre bhaiya", "thank you", "Bahut dhanyavaad").forEach { clause ->
            assertEquals(clause, listOf(GroceryIntentCoverageSpan(0, clause.length)),
                neutralGroceryIntentContextSpans(clause))
        }
    }

    @Test fun completeOriginalColloquialCartIntroBeforeListIsNeutralOnlyAsAWholeClause() {
        val introductions = listOf(
            "Beta, thoda cart mein daal do na.",
            "Zara cart mein daal dijiye please:",
            "Thoda cart me daalo.",
            "Beta, zara cart mein dal do.",
        )
        introductions.forEach { intro ->
            val instruction = "$intro one milk, two juices."
            val first = spanOf(instruction, "one milk")
            val second = spanOf(instruction, "two juices")
            assertEquals(
                intro,
                GroceryIntentCoverageSpan(0, first.startUtf16),
                groceryIntentCartRequestPrefix(instruction, listOf(first, second), listOf(first, second)),
            )
            assertEquals(null, groceryIntentCartRequestPrefix(instruction, listOf(first, second), emptyList()))
            assertEquals(null, groceryIntentCartRequestPrefix(instruction, listOf(first, second), listOf(first)))
        }

        val unquantified = "Beta, thoda cart mein daal do na. milk, two juices."
        val milk = spanOf(unquantified, "milk")
        val juices = spanOf(unquantified, "two juices")
        assertEquals(null, groceryIntentCartRequestPrefix(unquantified, listOf(milk, juices), listOf(juices)))

        listOf(
            "Beta, thoda milk cart mein daal do na. one milk, two juices.",
            "Beta, zara milk cart mein daal do na. one milk, two juices.",
            "Beta, thoda kam sugar cart mein daal do na. one milk, two juices.",
            "Beta, thoda cart mein daal do na, less sugar. one milk, two juices.",
            "Beta, thoda cart mein daal do na kal. one milk, two juices.",
            "Beta, thoda cart mein daal do na unknown words. one milk, two juices.",
        ).forEach { instruction ->
            val first = spanOf(instruction, "one milk")
            val second = spanOf(instruction, "two juices")
            assertEquals(
                "Malformed or meaningful prefix: $instruction",
                null,
                groceryIntentCartRequestPrefix(instruction, listOf(first, second), listOf(first, second)),
            )
        }

        listOf(
            "Beta, thoda cart mein; daal do na. one milk, two juices.",
            "Beta, thoda; cart mein daal do na. one milk, two juices.",
            "Beta, cart mein daal do; na one milk, two juices.",
        ).forEach { instruction ->
            val first = spanOf(instruction, "one milk")
            val second = spanOf(instruction, "two juices")
            assertEquals(
                "Joined fragments must not form a cart request prefix: $instruction",
                null,
                groceryIntentCartRequestPrefix(instruction, listOf(first, second), listOf(first, second)),
            )
        }
    }

    @Test fun initialCartDesireIsRecognizedAsAnExactAnchoredPrefixWithOrWithoutHaan() {
        listOf(
            "Haan, mujhe cart mein daalna hai:",
            "mujhe cart mein daalna hai.",
            "HAAN,  mujhe\tcart mein daalna hai?",
            "Mujhe cart mein daalna hai!",
            "Haan, mujhe cart mein daalna hai;",
            "Haan, mujhe cart me daalna hai:",
        ).forEach { request ->
            val instruction = "$request 1 milk"
            val expected = GroceryIntentCoverageSpan(0, request.length + 1)
            assertEquals(listOf(expected), neutralGroceryIntentContextSpans(instruction))
            assertEquals(listOf(expected), neutralGroceryIntentContextSpans(
                instruction, listOf(spanOf(instruction, "1 milk")),
            ))
            assertEquals("$request ", instruction.substring(expected.startUtf16, expected.endUtf16))
        }
    }

    @Test fun initialCartDesireRejectsMidListOverlapAndUnsafeOrIncompletePrefixes() {
        listOf(
            "eggs, mujhe cart mein daalna hai: one milk",
            "Haan, mujhe cart mein daalna hai kal: one milk",
            "Haan, mujhe cart mein nahi daalna hai: one milk",
            "Haan, mujhe cart mein daal do: one milk",
            "Haan, mujhe BrandA cart mein daalna hai: one milk",
            "Haan, mujhe cart mein daalna hai vegan: one milk",
            "Haan, mujhe cart mein do daalna hai: one milk",
            "Haan,\nmujhe cart mein daalna hai: one milk",
            "Haan, mujhe cart mein daalna hai do packet",
            "Haan, mujhe cart mein daalna hai",
            "mujh\u0435 cart mein daalna hai: one milk",
        ).forEach { instruction ->
            assertTrue(instruction, neutralGroceryIntentContextSpans(instruction).none { it.startUtf16 == 0 })
        }

        val instruction = "Haan, mujhe cart mein daalna hai: one milk"
        val prefixEnd = instruction.indexOf("one milk")
        assertTrue(neutralGroceryIntentContextSpans(
            instruction, listOf(GroceryIntentCoverageSpan(0, prefixEnd)),
        ).none { it.startUtf16 == 0 })
    }

    @Test fun initialCartDesireIsBoundedAndPreservesOriginalUtf16Offsets() {
        val tooLong = " ".repeat(181) + "mujhe cart mein daalna hai: one milk"
        assertTrue(neutralGroceryIntentContextSpans(tooLong).none { it.startUtf16 == 0 })

        val request = "Haan, mujhe cart mein daalna hai: "
        val instruction = request + "😀 one milk"
        val expected = GroceryIntentCoverageSpan(0, request.length)
        assertEquals(listOf(expected), neutralGroceryIntentContextSpans(instruction))
        assertEquals(request, instruction.substring(expected.startUtf16, expected.endUtf16))
        assertEquals("😀 one milk", instruction.substring(request.length))
    }

    @Test fun cartRequestPrefixAcceptsClosedHaanBetaGenericListInvocationOnlyAsAWholePrefix() {
        val introductions = listOf(
            "Haan beta, ye saman cart mein daal do.",
            "Haan beta, yeh saamaan cart mein daal dijiye.",
            "Ye sab cart me daalo.",
            "Zara yeh cheezen cart mein daal do na.",
        )
        introductions.forEach { intro ->
            val instruction = "$intro one milk."
            val milk = spanOf(instruction, "one milk")
            val primaries = listOf(milk)
            assertEquals(
                GroceryIntentCoverageSpan(0, milk.startUtf16),
                groceryIntentCartRequestPrefix(instruction, primaries, primaries),
            )
            assertEquals(null, groceryIntentCartRequestPrefix(instruction, primaries, emptyList()))
        }

        val unquantified = "Haan beta, ye saman cart mein daal do. milk"
        val milk = spanOf(unquantified, "milk")
        val primaries = listOf(milk)
        assertEquals(
            GroceryIntentCoverageSpan(0, milk.startUtf16),
            groceryIntentCartRequestPrefix(unquantified, primaries, primaries, primaries),
        )
        listOf(":", ";").forEach { separator ->
            val ambiguous = "Haan beta, ye saman cart mein daal do$separator milk"
            val item = spanOf(ambiguous, "milk")
            assertEquals(null, groceryIntentCartRequestPrefix(ambiguous, listOf(item), listOf(item), listOf(item)))
        }
    }

    @Test fun cartRequestPrefixAcceptsOkayAndOkOnlyAsCommaTerminatedSalutations() {
        val introductions = listOf(
            "Okay, ye saman cart mein daal do. ",
            "OK, thoda cart mein daal do na. ",
            "Okay, please add to my cart: ",
            "OK, kindly put into the cart! ",
        )
        introductions.forEach { intro ->
            val instruction = intro + "one milk, two eggs"
            val milk = spanOf(instruction, "one milk")
            val eggs = spanOf(instruction, "two eggs")
            val primaries = listOf(milk, eggs)
            val prefix = groceryIntentCartRequestPrefix(instruction, primaries, primaries)
            assertEquals(intro, GroceryIntentCoverageSpan(0, milk.startUtf16), prefix)
            assertEquals(intro, instruction.substring(prefix!!.startUtf16, prefix.endUtf16))
            assertEquals(null, groceryIntentCartRequestPrefix(instruction, primaries, listOf(milk)))
        }

        val unquantified = "Okay, cart mein daal do. milk"
        val milk = spanOf(unquantified, "milk")
        assertEquals(
            GroceryIntentCoverageSpan(0, milk.startUtf16),
            groceryIntentCartRequestPrefix(unquantified, listOf(milk), listOf(milk), listOf(milk)),
        )
        for (separator in listOf(":", ";")) {
            val incomplete = "OK, cart mein daal do$separator milk"
            val item = spanOf(incomplete, "milk")
            assertEquals(null, groceryIntentCartRequestPrefix(incomplete, listOf(item), listOf(item), listOf(item)))
        }

        listOf(
            "Okay, one milk",
            "OK, one milk",
            "Okay cart mein daal do. ",
            "OK, if cart mein daal do. ",
            "Okay, cart mein daal do, one soap and ",
            "OK, cart mein daal do tomorrow. ",
            "Okay,\u0001 cart mein daal do. ",
            "ＯＫ, cart mein daal do. ",
            "OК, cart mein daal do. ",
            "Okay, cart mein daal",
        ).forEach { intro ->
            val instruction = intro + "one milk"
            val milkSpan = spanOf(instruction, "one milk")
            assertEquals(intro, null, groceryIntentCartRequestPrefix(instruction, listOf(milkSpan), listOf(milkSpan)))
        }

        assertTrue(neutralGroceryIntentContextSpans("Okay, one milk").none { it.startUtf16 == 0 })
        assertTrue(neutralGroceryIntentContextSpans("OK, one milk").none { it.startUtf16 == 0 })
    }

    @Test fun cartRequestPrefixAcceptsClosedEnglishCartRequestsWithBoundedWhitespace() {
        listOf(
            "Please add to my cart:",
            "Could you put in our cart!",
            "Kindly put into the cart?",
            "CAN YOU PLEASE ADD TO THE CART:\t",
            "please\tput\tinto\tmy\tcart.\t",
        ).forEach { intro ->
            val instruction = "${intro}one rice, two eggs"
            val rice = spanOf(instruction, "one rice")
            val eggs = spanOf(instruction, "two eggs")
            val primaries = listOf(rice, eggs)
            assertEquals(
                GroceryIntentCoverageSpan(0, rice.startUtf16),
                groceryIntentCartRequestPrefix(instruction, primaries, primaries),
            )
            assertEquals(null, groceryIntentCartRequestPrefix(instruction, primaries, emptyList()))
        }
    }

    @Test fun cartRequestPrefixRejectsOpenEnglishRequestsAndMeaningfulModifiers() {
        listOf(
            "Please add to our shared cart:",
            "Please add to my cart with a shared count:",
            "Please add to my diet cart:",
            "Please add to the BrandA cart:",
            "Please add to my cart if available:",
            "Please add to our cart tomorrow:",
            "Please add to my cart with one rice:",
            "Please add rice to my cart:",
            "Please put into another cart:",
            "Please add to cart:",
            "Please put in your cart:",
            "Please add to my cart",
            "Please add to my cart\u200b:",
            "Please add to my cart\u0001:",
        ).forEach { prefix ->
            val instruction = "${prefix} one rice, two eggs"
            val rice = spanOf(instruction, "one rice")
            val eggs = spanOf(instruction, "two eggs")
            val primaries = listOf(rice, eggs)
            assertEquals(prefix, null, groceryIntentCartRequestPrefix(instruction, primaries, primaries))
        }
    }

    @Test fun cartRequestPrefixCannotHideBrandExtraItemOrConditionalWording() {
        listOf(
            "Haan beta, ye BrandA saman cart mein daal do. ",
            "Haan beta, ye saman BrandA cart mein daal do. ",
            "Haan beta, ye saman cart mein daal do BrandA. ",
            "Haan beta, ye saman cart mein daal do, one soap and ",
            "Haan beta, if ye saman cart mein daal do. ",
            "Haan beta, ye saman cart mein daal do agar available ho. ",
        ).forEach { prefix ->
            val instruction = prefix + "one milk."
            val milk = spanOf(instruction, "one milk")
            assertEquals(null, groceryIntentCartRequestPrefix(instruction, listOf(milk), listOf(milk)))
        }
    }

    @Test fun cartRequestPrefixRetainsOriginalUtf16OffsetsAndNeverIncludesItemQuote() {
        val intro = "Haan beta, ye saman cart mein daal do. "
        val instruction = intro + "one café 😀 milk"
        val item = spanOf(instruction, "one café 😀 milk")
        val result = groceryIntentCartRequestPrefix(instruction, listOf(item), listOf(item))
        assertEquals(GroceryIntentCoverageSpan(0, item.startUtf16), result)
        assertEquals(intro, instruction.substring(result!!.startUtf16, result.endUtf16))
        assertEquals("one café 😀 milk", instruction.substring(item.startUtf16, item.endUtf16))
    }

    @Test fun unstatedPrimaryCanUseOnlyAnExactSentenceEndedCartPrefix() {
        val sentence = "Beta, thoda cart mein daal do na. milk"
        val milk = spanOf(sentence, "milk")
        assertEquals(
            GroceryIntentCoverageSpan(0, milk.startUtf16),
            groceryIntentCartRequestPrefix(sentence, listOf(milk), listOf(milk), listOf(milk)),
        )

        for (separator in listOf(":", ";")) {
            val unquantified = "Beta, thoda cart mein daal do na$separator milk"
            val unquantifiedPrimary = spanOf(unquantified, "milk")
            assertEquals(null, groceryIntentCartRequestPrefix(
                unquantified, listOf(unquantifiedPrimary), listOf(unquantifiedPrimary), listOf(unquantifiedPrimary),
            ))

            val quantified = "Beta, thoda cart mein daal do na$separator one milk"
            val quantifiedPrimary = spanOf(quantified, "one milk")
            assertEquals(
                listOf(GroceryIntentCoverageSpan(0, quantifiedPrimary.startUtf16)),
                listOfNotNull(groceryIntentCartRequestPrefix(
                    quantified, listOf(quantifiedPrimary), listOf(quantifiedPrimary), emptyList(),
                )),
            )
        }

        val unknown = "Beta, thoda cart mein daal do na, quickly. milk"
        val unknownPrimary = spanOf(unknown, "milk")
        assertEquals(null, groceryIntentCartRequestPrefix(
            unknown, listOf(unknownPrimary), listOf(unknownPrimary), listOf(unknownPrimary),
        ))
    }

    @Test fun cartContextCannotSwallowMeaningfulListTailsOrUnboundItems() {
        val instructionCases = listOf(
            "Please add these sugar-free items: one rice pack" to "sugar-free items",
            "Please add these BrandA products: one rice pack" to "BrandA products",
            "Please add these baby items: one rice pack" to "baby items",
            "Please add two of these to my cart: one rice pack" to "two of these",
            "Please add these, two each, to my cart: one rice pack" to "two each",
            "Please add these, not rice, to my cart: one rice pack" to "not rice",
            "Please add these, remove rice, to my cart: one rice pack" to "remove rice",
        )

        instructionCases.forEach { (instruction, meaningfulPhrase) ->
            val primary = spanOf(instruction, "one rice pack")
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(primary))
            val meaningful = spanOf(instruction, meaningfulPhrase)
            assertTrue(
                "$instruction consumed $meaningfulPhrase",
                spans.none { it.startUtf16 < meaningful.endUtf16 && meaningful.startUtf16 < it.endUtf16 },
            )
        }

        val joined = "Please put in organic rice; two eggs"
        assertTrue(neutralGroceryIntentContextSpans(joined, listOf(spanOf(joined, "rice"))).isEmpty())

        val overlapping = "Please put in one rice pack"
        assertTrue(
            neutralGroceryIntentContextSpans(
                overlapping,
                listOf(GroceryIntentCoverageSpan(0, overlapping.length), spanOf(overlapping, "one rice pack")),
            ).isEmpty(),
        )
    }

    @Test fun lastDiscourseIsRecognizedOnlyInTheTwoBoundListForms() {
        val commaForm = "one bread; Last, two eggs"
        val bread = spanOf(commaForm, "one bread")
        val eggs = spanOf(commaForm, "two eggs")
        val commaSpans = neutralGroceryIntentContextSpans(commaForm, listOf(bread, eggs))
        assertEquals(listOf(GroceryIntentCoverageSpan(commaForm.indexOf(';') + 1, eggs.startUtf16)), commaSpans)
        assertEquals("Last,", commaForm.substring(commaSpans.single().startUtf16, commaSpans.single().endUtf16).trim())

        val andForm = "one bread; and last two eggs"
        val andBread = spanOf(andForm, "one bread")
        val andEggs = spanOf(andForm, "two eggs")
        val andSpans = neutralGroceryIntentContextSpans(andForm, listOf(andBread, andEggs))
        assertEquals(listOf(GroceryIntentCoverageSpan(andForm.indexOf(';') + 1, andEggs.startUtf16)), andSpans)
        assertEquals("and last", andForm.substring(andSpans.single().startUtf16, andSpans.single().endUtf16).trim())

        val brandHeading = "one bread; Last: two eggs"
        assertTrue(neutralGroceryIntentContextSpans(
            brandHeading,
            listOf(spanOf(brandHeading, "one bread"), spanOf(brandHeading, "two eggs")),
        ).isEmpty())
        listOf("last milk", "last one").forEach { instruction ->
            assertTrue(neutralGroceryIntentContextSpans(instruction).isEmpty())
            val item = instruction.substringAfterLast(' ')
            assertTrue(neutralGroceryIntentContextSpans(instruction, listOf(spanOf(instruction, item))).isEmpty())
        }
        val noPrimary = "one bread; Last, two eggs"
        assertTrue(neutralGroceryIntentContextSpans(noPrimary).isEmpty())
    }

    @Test fun noCommaListScaffoldsNeedAnAmountFirstPrimaryAndCannotHideIdentity() {
        val adversarial = listOf(
            "one rice; and Next milk" to "Next",
            "one rice; and last milk" to "last",
            "one rice; put in organic milk" to "organic",
            "one rice; put in my cart BrandA milk" to "BrandA",
        )
        adversarial.forEach { (instruction, protectedText) ->
            val primaries = listOf(spanOf(instruction, "one rice"), spanOf(instruction, "milk"))
            val protected = spanOf(instruction, protectedText)
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            assertTrue(
                "$instruction consumed $protectedText",
                spans.none { it.startUtf16 < protected.endUtf16 && protected.startUtf16 < it.endUtf16 },
            )
        }
    }

    @Test fun sequencePrimaryWhitespaceIsBoundedAndBlankPrimaryIsNotAnAmount() {
        val instruction = "one rice; and last two eggs"
        val rice = spanOf(instruction, "one rice")
        val eggs = spanOf(instruction, " two eggs")
        assertEquals(
            listOf(GroceryIntentCoverageSpan(instruction.indexOf(';') + 1, eggs.startUtf16)),
            neutralGroceryIntentContextSpans(instruction, listOf(rice, eggs)),
        )
        val malformed = "one rice; and last   "
        assertTrue(neutralGroceryIntentContextSpans(
            malformed, listOf(rice, GroceryIntentCoverageSpan(malformed.length - 2, malformed.length)),
        ).isEmpty())
    }

    @Test fun arreAndSequenceResumesOnlyAtAnOriginalHardEdgeBeforePositiveAmount() {
        val accepted = listOf(
            "one rice. Arre and two eggs",
            "one rice; Arre and two eggs",
            "one rice! Arre and two eggs",
            "one rice? Arre and two eggs",
            "one rice\nArre and two eggs",
            "one rice.\tArre\tand\ttwo eggs",
            "🛒. one rice. Arre and two eggs",
        )
        accepted.forEach { instruction ->
            val rice = spanOf(instruction, "one rice")
            val eggs = spanOf(instruction, "two eggs")
            val expected = GroceryIntentCoverageSpan(instruction.lastIndexOfAny(charArrayOf('.', ';', '!', '?', '\n')) + 1, eggs.startUtf16)
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(rice, eggs))
            assertTrue("$instruction should preserve an exact original-offset intro", expected in spans)
            assertEquals(
                "Arre and",
                Regex("[ \\t]+").replace(instruction.substring(expected.startUtf16, expected.endUtf16).trim(' ', '\t'), " "),
            )
        }
    }

    @Test fun arreAndSequenceRejectsUnprovedEdgesAndLeavesSuffixOrOverlapsUnmasked() {
        val rejected = listOf(
            "one rice, Arre and two eggs" to "two eggs",
            "one rice: Arre and two eggs" to "two eggs",
            "one rice. Arre two eggs" to "two eggs",
            "one rice. Arre and organic two eggs" to "two eggs",
            "one rice. Arre organic and two eggs" to "two eggs",
            "one rice. Arre And two eggs" to "two eggs",
            "one rice. Arre and eggs" to "eggs",
            "one rice. Arre and zero eggs" to "zero eggs",
            "one rice. Arre and -2 eggs" to "-2 eggs",
            "one rice. Arre\nand two eggs" to "two eggs",
            "one rice. Arr\u0435 and two eggs" to "two eggs",
        )
        rejected.forEach { (instruction, eggQuote) ->
            val rice = spanOf(instruction, "one rice")
            val eggs = spanOf(instruction, eggQuote)
            val boundary = Regex("[;!?\\r\\n]|\\.(?=\\s|$)")
                .findAll(instruction.substring(0, eggs.startUtf16)).lastOrNull()
            val start = boundary?.range?.last?.plus(1) ?: 0
            assertTrue(
                "$instruction unexpectedly consumed its resumption",
                GroceryIntentCoverageSpan(start, eggs.startUtf16) !in neutralGroceryIntentContextSpans(instruction, listOf(rice, eggs)),
            )
        }

        val noPrior = "Arre and two eggs"
        val onlyEggs = spanOf(noPrior, "two eggs")
        assertTrue(neutralGroceryIntentContextSpans(noPrior, listOf(onlyEggs)).isEmpty())

        val suffix = "one rice. Arre and two eggs, no sugar"
        val suffixRice = spanOf(suffix, "one rice")
        val suffixEggs = spanOf(suffix, "two eggs")
        val intro = GroceryIntentCoverageSpan(suffix.indexOf('.') + 1, suffixEggs.startUtf16)
        val suffixSpans = neutralGroceryIntentContextSpans(suffix, listOf(suffixRice, suffixEggs))
        assertTrue(intro in suffixSpans)
        assertTrue(suffixSpans.none { it.startUtf16 < suffix.indexOf("no sugar") + 8 && it.endUtf16 > suffix.indexOf("no sugar") })

        val overlap = spanOf(suffix, "Arre and two eggs")
        assertTrue(
            neutralGroceryIntentContextSpans(suffix, listOf(suffixRice, overlap, suffixEggs)).none { it == intro },
        )
    }

    @Test fun verifiedCorrectionDiscourseOwnsOnlyItsAdjacentHeadingAndExactFinalReference() {
        val instruction = "1 kg rice; Corrections: remove rice; leave everything else unchanged."
        val primary = spanOf(instruction, "1 kg rice")
        val correction = spanOf(instruction, "remove rice")
        val spans = correctionGroceryIntentDiscourseSpans(instruction, listOf(correction), listOf(primary))

        assertEquals(
            listOf(
                GroceryIntentCoverageSpan(instruction.indexOf(" Corrections:"), correction.startUtf16),
                GroceryIntentCoverageSpan(correction.endUtf16, instruction.length),
            ),
            spans,
        )
        assertEquals(" Corrections: ", instruction.substring(spans.first().startUtf16, spans.first().endUtf16))
        assertEquals("; leave everything else unchanged.", instruction.substring(spans.last().startUtf16, spans.last().endUtf16))
    }

    @Test fun completeCorrectionAnnouncementPrefixIsNeutralOnlyWithMatchingVerifiedOperations() {
        val cases = listOf(
            "Mummy's list from the phone" to 1,
            "our grocery list from my message" to 1,
            "the shopping note from our notebook" to 2,
            "my weekly household list" to 2,
            "one following grocery note" to 1,
        )
        for ((document, receiptCount) in cases) {
            val announcement = "$document, $receiptCount corrections at the end:"
            val operationsText = if (receiptCount == 1) "make rice 500 g" else "make rice 500 g; make eggs 4"
            val instruction = "$announcement 1 kg rice, 2 eggs; $operationsText"
            val firstPrimary = spanOf(instruction, "1 kg rice")
            val primaries = listOf(firstPrimary, spanOf(instruction, "2 eggs"))
            val operations = if (receiptCount == 1) listOf(spanOf(instruction, "make rice 500 g")) else listOf(
                spanOf(instruction, "make rice 500 g"), spanOf(instruction, "make eggs 4"),
            )
            val expected = listOf(GroceryIntentCoverageSpan(0, firstPrimary.startUtf16))
            val spans = correctionGroceryIntentDiscourseSpans(instruction, operations, primaries)
            assertEquals(instruction, expected, spans)
            assertEquals(instruction.substring(0, firstPrimary.startUtf16),
                instruction.substring(spans.single().startUtf16, spans.single().endUtf16))
            assertTrue("announcement must not overlap a basket item: $instruction", spans.none { context ->
                primaries.any { primary -> context.startUtf16 < primary.endUtf16 && primary.startUtf16 < context.endUtf16 }
            })
        }
    }

    @Test fun correctionAnnouncementRejectsUnverifiedMalformedOrMeaningfulPrefixes() {
        val validBody = "1 kg rice, 2 eggs; make rice 500 g"
        val rejected = listOf(
            "Mummy's list, two corrections at the end: $validBody", // wrong receipt count
            "Mummy's list, one correction at the end: $validBody" to "no receipts",
            "Mummy's sugar-free list, one correction at the end: $validBody",
            "tomorrow's list, one correction at the end: $validBody",
            "BrandA's list, one correction at the end: $validBody",
            "rice list, one correction at the end: $validBody",
            "Mummy's list, no corrections at the end: $validBody",
            "Mummy's list, one correction at the end if rice is available: $validBody",
            "Mummy's list\n, one correction at the end: $validBody",
            "Mummy’s list, one correction at the end: $validBody", // curly apostrophe
            "Mummу's list, one correction at the end: $validBody", // Cyrillic у
        )
        rejected.forEach { entry ->
            val instruction = if (entry is Pair<*, *>) entry.first as String else entry as String
            val operation = spanOf(instruction, "make rice 500 g")
            val primaries = listOf(spanOf(instruction, "1 kg rice"), spanOf(instruction, "2 eggs"))
            val receipts = if (entry is Pair<*, *>) emptyList() else listOf(operation)
            assertTrue("unsafe announcement must remain visible: $instruction",
                correctionGroceryIntentDiscourseSpans(instruction, receipts, primaries).none { it.startUtf16 == 0 })
        }

        val instruction = "Mummy's list, one correction at the end: 1 kg rice, 2 eggs; make rice 500 g"
        val first = spanOf(instruction, "1 kg rice")
        val operation = spanOf(instruction, "make rice 500 g")
        val eggs = spanOf(instruction, "2 eggs")
        assertTrue("overlapping primary spans invalidate all discourse context",
            correctionGroceryIntentDiscourseSpans(instruction, listOf(operation), listOf(first, eggs,
                GroceryIntentCoverageSpan(eggs.startUtf16 - 1, eggs.endUtf16))).isEmpty())
        assertTrue("invalid operation spans invalidate all discourse context",
            correctionGroceryIntentDiscourseSpans(instruction,
                listOf(GroceryIntentCoverageSpan(operation.startUtf16, instruction.length + 1)), listOf(first, eggs)).isEmpty())
        val incomplete = "Mummy's list, one correction at the end 1 kg rice, 2 eggs; make rice 500 g"
        assertTrue("missing announcement boundary is not neutralized",
            correctionGroceryIntentDiscourseSpans(incomplete, listOf(spanOf(incomplete, "make rice 500 g")),
                listOf(spanOf(incomplete, "1 kg rice"), spanOf(incomplete, "2 eggs"))).none { it.startUtf16 == 0 })
    }

    @Test fun correctionDiscourseRequiresPrimaryAndVerifiedSourceAndRetainsExceptionsAndPostfixes() {
        val instruction = "1 kg rice; Corrections: remove rice except eggs; tomorrow"
        val primary = spanOf(instruction, "1 kg rice")
        val correction = spanOf(instruction, "remove rice")

        assertTrue(correctionGroceryIntentDiscourseSpans(instruction, listOf(correction), emptyList()).isEmpty())
        assertTrue(correctionGroceryIntentDiscourseSpans(instruction, emptyList(), listOf(primary)).isEmpty())
        assertEquals(
            listOf(GroceryIntentCoverageSpan(instruction.indexOf(" Corrections:"), correction.startUtf16)),
            correctionGroceryIntentDiscourseSpans(instruction, listOf(correction), listOf(primary)),
        )
        assertTrue(instruction.substring(correction.endUtf16).contains("except eggs; tomorrow"))

        val laterPrimary = spanOf(instruction, "tomorrow")
        assertEquals(
            listOf(GroceryIntentCoverageSpan(instruction.indexOf(" Corrections:"), correction.startUtf16)),
            correctionGroceryIntentDiscourseSpans(instruction, listOf(correction), listOf(primary, laterPrimary)),
        )
        assertTrue(
            correctionGroceryIntentDiscourseSpans(
                instruction,
                listOf(GroceryIntentCoverageSpan(primary.startUtf16, correction.endUtf16)),
                listOf(primary),
            ).isEmpty(),
        )
    }

    @Test fun twoVerifiedCorrectionsOwnOnlyAnExactAurOrAndGapWhenRightTargetIsUnique() {
        val leftCorrections = listOf(
            "dahi 500 g nahi 400 g",
            "dahi 500 g nahi 400 g hi",
            "dahi 500 g nahi 400 g tub",
            "dahi 500 g nahi 400 g tub chahiye",
        )
        val gaps = listOf(" aur ", ", aur ", "; aur ", " and ", ", and ", "; and ")
        for (left in leftCorrections) for (gap in gaps) {
            val primaryA = "one 500 g dahi tub"
            val primaryB = "2 kilo atta"
            val right = "atta ko 3 kilo kar do"
            val instruction = "$primaryA, $primaryB; $left$gap$right"
            val firstPrimary = spanOf(instruction, primaryA)
            val secondPrimary = spanOf(instruction, primaryB)
            val firstCorrection = spanOf(instruction, left)
            val secondCorrection = spanOf(instruction, right)

            assertEquals(
                instruction,
                listOf(GroceryIntentCoverageSpan(firstCorrection.endUtf16, secondCorrection.startUtf16)),
                correctionGroceryIntentDiscourseSpans(
                    instruction, listOf(firstCorrection, secondCorrection), listOf(firstPrimary, secondPrimary),
                ),
            )
        }
    }

    @Test fun twoCorrectionGapRejectsNumberPronounAdditiveUnknownTargetWordsAndNewlines() {
        val primaryA = "one 500 g dahi tub"
        val primaryB = "2 kilo atta"
        val left = "dahi 500 g nahi 400 g tub"
        val bareNumberLeft = "dahi 500 nahi 400"
        val bareNumberInstruction = "$primaryA, $primaryB; $bareNumberLeft aur atta ko 3 kilo kar do"
        assertTrue(correctionGroceryIntentDiscourseSpans(bareNumberInstruction,
            listOf(spanOf(bareNumberInstruction, bareNumberLeft), spanOf(bareNumberInstruction, "atta ko 3 kilo kar do")),
            listOf(spanOf(bareNumberInstruction, primaryA), spanOf(bareNumberInstruction, primaryB))).isEmpty())
        val verbalTwoLeft = "make milk do"
        val verbalTwoInstruction = "one milk, $primaryB; $verbalTwoLeft aur atta ko 3 kilo kar do"
        assertTrue(correctionGroceryIntentDiscourseSpans(verbalTwoInstruction,
            listOf(spanOf(verbalTwoInstruction, verbalTwoLeft), spanOf(verbalTwoInstruction, "atta ko 3 kilo kar do")),
            listOf(spanOf(verbalTwoInstruction, "one milk"), spanOf(verbalTwoInstruction, primaryB))).isEmpty())
        val gluedGapInstruction = "$primaryA, $primaryB; $left aur atta ko 3 kilo kar do".replace(" tub aur ", " tubaur ")
        assertTrue(correctionGroceryIntentDiscourseSpans(gluedGapInstruction,
            listOf(spanOf(gluedGapInstruction, left), spanOf(gluedGapInstruction, "atta ko 3 kilo kar do")),
            listOf(spanOf(gluedGapInstruction, primaryA), spanOf(gluedGapInstruction, primaryB))).isEmpty())
        val invalidRight = listOf(
            "3 kilo atta", "teen kilo atta", "it to 3 kilo kar do", "aur atta ko 3 kilo kar do", "rice ko 3 kilo kar do",
        )
        val invalidGaps = listOf(" then ", " perhaps ", "\n and ", " and maybe ")
        for (right in invalidRight) {
            val instruction = "$primaryA, $primaryB; $left aur $right"
            val primaries = listOf(spanOf(instruction, primaryA), spanOf(instruction, primaryB))
            val corrections = listOf(spanOf(instruction, left), spanOf(instruction, right))
            assertTrue(invalidRight.toString(), correctionGroceryIntentDiscourseSpans(instruction, corrections, primaries).isEmpty())
        }
        for (gap in invalidGaps) {
            val right = "atta ko 3 kilo kar do"
            val instruction = "$primaryA, $primaryB; $left$gap$right"
            val primaries = listOf(spanOf(instruction, primaryA), spanOf(instruction, primaryB))
            val corrections = listOf(spanOf(instruction, left), spanOf(instruction, right))
            assertTrue(gap, correctionGroceryIntentDiscourseSpans(instruction, corrections, primaries).isEmpty())
        }
    }

    @Test fun correctionGapRequiresTwoBoundedUniqueNonoverlappingReceiptsAndAllPrimaries() {
        val primaryA = "one 500 g dahi tub"
        val primaryB = "2 kilo atta"
        val left = "dahi 500 g nahi 400 g tub"
        val right = "atta ko 3 kilo kar do"
        val instruction = "$primaryA, $primaryB; keep this; $left aur $right; add this"
        val primaries = listOf(spanOf(instruction, primaryA), spanOf(instruction, primaryB))
        val first = spanOf(instruction, left)
        val second = spanOf(instruction, right)
        val expected = listOf(GroceryIntentCoverageSpan(first.endUtf16, second.startUtf16))
        val verified = listOf(first, second)

        assertTrue(correctionGroceryIntentDiscourseSpans(instruction, emptyList(), primaries).isEmpty())
        assertTrue(correctionGroceryIntentDiscourseSpans(instruction, listOf(first), primaries).isEmpty())
        assertTrue(correctionGroceryIntentDiscourseSpans(instruction, listOf(second), primaries).isEmpty())
        assertTrue(correctionGroceryIntentDiscourseSpans(instruction, verified, emptyList()).isEmpty())
        assertEquals(expected, correctionGroceryIntentDiscourseSpans(instruction, verified, primaries))
        val beforeInstruction = "$left aur $right; $primaryA, $primaryB"
        assertTrue(correctionGroceryIntentDiscourseSpans(beforeInstruction,
            listOf(spanOf(beforeInstruction, left), spanOf(beforeInstruction, right)),
            listOf(spanOf(beforeInstruction, primaryA), spanOf(beforeInstruction, primaryB))).isEmpty())
        assertTrue(correctionGroceryIntentDiscourseSpans(instruction, verified, primaries + first).isEmpty())
        assertTrue(correctionGroceryIntentDiscourseSpans(
            instruction, listOf(GroceryIntentCoverageSpan(-1, first.endUtf16), second), primaries,
        ).isEmpty())
        assertTrue(correctionGroceryIntentDiscourseSpans(
            instruction, listOf(first, GroceryIntentCoverageSpan(second.startUtf16, instruction.length + 1)), primaries,
        ).isEmpty())
        assertTrue(correctionGroceryIntentDiscourseSpans(instruction, listOf(first, first, second), primaries).isEmpty())
        assertEquals(expected, correctionGroceryIntentDiscourseSpans(instruction, listOf(second, first), primaries))
        assertTrue(correctionGroceryIntentDiscourseSpans(instruction, List(51) { first }, primaries).isEmpty())
    }

    @Test fun correctionChainRequiresEveryReceiptAndUniqueNamedTargets() {
        val primaryA = "one 500 g dahi tub"
        val primaryB = "one 200 g paneer pack"
        val primaryC = "2 kilo atta"
        val correctionA = "dahi 500 g nahi 400 g tub"
        val correctionB = "paneer 200 g nahi 250 g pack"
        val correctionC = "atta ko 3 kilo kar do"
        val text = "$primaryA, $primaryB, $primaryC; $correctionA aur $correctionB and $correctionC"
        val primaries = listOf(primaryA, primaryB, primaryC).map { spanOf(text, it) }
        val receipts = listOf(correctionA, correctionB, correctionC).map { spanOf(text, it) }
        val expected = listOf(
            GroceryIntentCoverageSpan(receipts[0].endUtf16, receipts[1].startUtf16),
            GroceryIntentCoverageSpan(receipts[1].endUtf16, receipts[2].startUtf16),
        )
        assertEquals(expected, correctionGroceryIntentDiscourseSpans(text, receipts, primaries))
        assertTrue(correctionGroceryIntentDiscourseSpans(text, listOf(receipts[0], receipts[2]), primaries).isEmpty())

        val duplicateTargetText = "$primaryA, $primaryB, $primaryC, 1 atta; $correctionA aur $correctionC"
        val duplicatePrimaries = listOf(primaryA, primaryB, primaryC, "1 atta").map { spanOf(duplicateTargetText, it) }
        val duplicateReceipts = listOf(correctionA, correctionC).map { spanOf(duplicateTargetText, it) }
        assertTrue(correctionGroceryIntentDiscourseSpans(duplicateTargetText, duplicateReceipts, duplicatePrimaries).isEmpty())

        val interleavedText = "$primaryA; $correctionA aur $primaryB; $correctionB"
        val interleavedPrimaries = listOf(primaryA, primaryB).map { spanOf(interleavedText, it) }
        val interleavedReceipts = listOf(correctionA, correctionB).map { spanOf(interleavedText, it) }
        assertTrue(correctionGroceryIntentDiscourseSpans(interleavedText, interleavedReceipts, interleavedPrimaries).isEmpty())
    }

    @Test fun genericHouseholdListHeadingsAreBoundedAndRejectMalformedOrQualifiedScopes() {
        listOf("Sun, bazaar se ghar ka list: ", "Suniye, mahine ki list: ", "Suno, mandi se ghar ka saman ki list: ")
            .forEach { intro ->
                val instruction = intro + "one milk, two rice"
                val heading = GroceryIntentCoverageSpan(0, intro.trimEnd().length)
                assertEquals(listOf(heading), neutralGroceryIntentContextSpans(instruction,
                    listOf(spanOf(instruction, "one milk"), spanOf(instruction, "two rice"))))
                // This helper emits lexical candidates; the caller proves ownership against primary spans.
                assertEquals(listOf(heading), neutralGroceryIntentContextSpans(instruction))
                assertEquals("one milk, two rice", instruction.substring(heading.endUtf16).trim())
                val formatted = intro.trimEnd() + "\none milk"
                val formattedHeading = GroceryIntentCoverageSpan(0, formatted.indexOf(':') + 1)
                assertEquals(listOf(formattedHeading), neutralGroceryIntentContextSpans(
                    formatted, listOf(spanOf(formatted, "one milk"))))
                val delayed = intro + " maybe later one milk"
                assertTrue(neutralGroceryIntentContextSpans(delayed, listOf(spanOf(delayed, "one milk"))).isEmpty())
                val prefixed = "bread, " + instruction
                assertTrue(neutralGroceryIntentContextSpans(prefixed,
                    listOf(spanOf(prefixed, "bread"), spanOf(prefixed, "one milk"), spanOf(prefixed, "two rice"))).isEmpty())
            }
        listOf(
            "Sun, chai-nashta ke liye bazaar se ghar ka list: ",
            "Sun, nashte ki list: ",
            "Sun, safai ke liye bazaar se ghar ka list: ",
            "Sun, low-fat bazaar se ghar ka list: ",
            "Sun, BrandA bazaar se ghar ka list: ",
            "Sun, Amul ki list: ",
            "Sun, 2 bazaar se ghar ka list: ",
            "Sun, kal bazaar se ghar ka list: ",
            "Sun,\u0000 bazaar se ghar ka list: ",
        ).forEach { intro ->
            val instruction = intro + "one milk"
            assertTrue(intro, neutralGroceryIntentContextSpans(instruction,
                listOf(spanOf(instruction, "one milk"))).isEmpty())
        }
        val noBody = "Sun, bazaar se ghar ka list: "
        assertTrue(neutralGroceryIntentContextSpans(noBody).isEmpty())
        val delayedBody = noBody + "add milk; one bread"
        assertTrue(neutralGroceryIntentContextSpans(delayedBody, listOf(spanOf(delayedBody, "one bread"))).isEmpty())
    }

    @Test fun newlineInsideGenericHouseholdHeadingLeavesEarlierTextUnowned() {
        val instruction = "Sun,\nbazaar se ghar ka list: one milk"
        val primary = spanOf(instruction, "one milk")
        val expected = GroceryIntentCoverageSpan(instruction.indexOf("bazaar"), instruction.indexOf(':') + 1)
        assertEquals(listOf(expected), neutralGroceryIntentContextSpans(instruction, listOf(primary)))
        assertEquals("Sun,\n", instruction.substring(0, expected.startUtf16))
    }

    @Test fun newlineAfterGenericHouseholdHeadingColonIsFormatting() {
        val instruction = "Sun, bazaar se ghar ka list:\none milk"
        val primary = spanOf(instruction, "one milk")
        val expected = GroceryIntentCoverageSpan(0, instruction.indexOf(':') + 1)
        assertEquals(listOf(expected), neutralGroceryIntentContextSpans(instruction, listOf(primary)))
    }

    @Test fun genericHouseholdListHeadingsRejectOtherScopesAndMalformedControls() {
        listOf(
            "Sun, chai-nashta ke liye bazaar se ghar ka list: ",
            "Sun, safai ke liye bazaar se ghar ka list: ",
            "Sun, low-fat bazaar se ghar ka list: ",
            "Sun, BrandA bazaar se ghar ka list: ",
            "Sun, 2 bazaar se ghar ka list: ",
            "Sun, kal bazaar se ghar ka list: ",
            "Sun,\u0000 bazaar se ghar ka list: ",
        ).forEach { intro ->
            val instruction = intro + "one milk"
            assertTrue(intro, neutralGroceryIntentContextSpans(instruction, listOf(spanOf(instruction, "one milk"))).isEmpty())
        }
    }

    @Test fun genericHouseholdListHeadingCannotOmitItsBodyOrSkipInterveningWords() {
        val intro = "Sun, bazaar se ghar ka list: "
        assertTrue(neutralGroceryIntentContextSpans(intro).isEmpty())
        val delayed = intro + "add milk; one bread"
        assertTrue(neutralGroceryIntentContextSpans(delayed, listOf(spanOf(delayed, "one bread"))).isEmpty())
    }

    @Test fun standaloneSnackWitnessRequiresSameTerminalConcreteProductInSourceAndName() {
        // This helper only classifies a concrete product head; row conversion still proves brand, diet, and amount.
        val accepted = listOf(
            "BrandA almonds" to "BrandA almonds",
            "brandA cashew" to "brandA cashews",
            "BrandA roasted peanuts" to "BrandA roasted peanuts",
            "BrandA walnuts" to "BrandA walnuts",
            "BrandA pistachio" to "BrandA pistachios",
            "BrandA raisins" to "BrandA raisins",
            "BrandA biscuits" to "BrandA biscuits",
            "BrandA crackers" to "BrandA crackers",
            "BrandA bhujia" to "BrandA bhujia",
            "BrandA namkeen" to "BrandA namkeen",
            "BrandA popcorn" to "BrandA popcorn",
            "BrandA chips" to "BrandA chips",
            "BrandA roasted pumpkin seeds" to "BrandA roasted pumpkin seeds",
            "BrandA roasted foxnuts peri peri" to "BrandA roasted foxnuts peri peri",
            "BrandA roasted and salted foxnuts" to "BrandA roasted and salted foxnuts",
            "BrandA unsalted and roasted foxnuts" to "BrandA unsalted and roasted foxnuts",
            "BrandA roasted salt and pepper foxnuts" to "BrandA roasted salt and pepper foxnuts",
            "BrandA roasted chickpeas" to "BrandA roasted chickpeas",
            "BrandA roasted gram" to "BrandA roasted gram",
            "BrandA roasted chana" to "BrandA roasted chana",
            "BrandA roasted foxnuts" to "BrandA roasted foxnuts",
            "BrandA roasted makhana" to "BrandA roasted makhana",
            "BrandA almonds ( )" to "BrandA almonds",
            "BrandA almonds, no salt" to "BrandA almonds",
        )
        accepted.forEach { (source, name) ->
            assertTrue("$source -> $name", groceryIntentHasStandaloneSnackIdentity(source, name))
        }

        val rejected = listOf(
            "BrandA" to "BrandA",
            "brandA" to "brandA",
            "BrandA mango" to "BrandA mango",
            "almond oil" to "almond oil",
            "peanut flour" to "peanut flour",
            "almonds with raisins" to "almonds with raisins",
            "almonds and raisins" to "almonds and raisins",
            "almonds or peanuts" to "almonds or peanuts",
            "almonds ya peanuts" to "almonds ya peanuts",
            "BrandA roasted foxnuts and almonds" to "BrandA roasted foxnuts and almonds",
            "BrandA roasted foxnuts garlic and cheese" to "BrandA roasted foxnuts garlic and cheese",
            "BrandA peri peri" to "BrandA peri peri",
            "BrandA salt and pepper" to "BrandA salt and pepper",
            "BrandA cheese and herbs" to "BrandA cheese and herbs",
            "BrandA almond butter" to "BrandA almond butter",
            "BrandA foxnut oil" to "BrandA foxnut oil",
            "no almonds" to "no almonds",
            "not almonds" to "not almonds",
            "without almonds" to "without almonds",
            "BrandA pumpkin seeds" to "BrandA pumpkin seeds",
            "BrandA chickpeas" to "BrandA chickpeas",
            "BrandA roasted chickpeas" to "BrandA chickpeas",
            "BrandA chickpeas" to "BrandA roasted chickpeas",
            "BrandA gram" to "BrandA gram",
            "BrandA chana" to "BrandA chana",
            "BrandA foxnuts" to "BrandA foxnuts",
            "BrandA makhana" to "BrandA makhana",
            "BrandA roasted pumpkin seeds" to "BrandA pumpkin seed",
            "BrandA almonds (250 g)" to "BrandA almonds",
            "BrandA 2 almonds" to "BrandA 2 almonds",
            "BrandA almonds\n" to "BrandA almonds",
            "BrandA almonds 🍿" to "BrandA almonds",
            "BrandA almonds" to "BrandA raisins",
        )
        rejected.forEach { (source, name) ->
            assertTrue("$source -> $name", !groceryIntentHasStandaloneSnackIdentity(source, name))
        }
    }

    @Test fun snackSectionReturnsOnlyExactIntroAtOriginalUtf16SentenceEdge() {
        val instruction = "🛒 one milk. Snacks mein one BrandA almonds, two BrandB raisins"
        val primary = listOf(spanOf(instruction, "one BrandA almonds"), spanOf(instruction, "two BrandB raisins"))
        val spans = groceryIntentSnackSectionSpans(instruction, primary, primary)

        assertEquals(listOf(spanOf(instruction, " Snacks mein ")), spans)
        assertEquals(" Snacks mein ", instruction.substring(spans.single().startUtf16, spans.single().endUtf16))
    }

    @Test fun snackSectionAcceptsOnlyClosedHeadingsAndCommaOrAndMemberGaps() {
        val cases = listOf(
            "Snack mein one almonds, two raisins" to listOf("one almonds", "two raisins"),
            "SNACKS me one almonds and two raisins" to listOf("one almonds", "two raisins"),
            "Snacks MAIN one almonds, and two raisins, three biscuits" to listOf("one almonds", "two raisins", "three biscuits"),
            "Snacks mein one almonds, two raisins, aur three biscuits" to listOf("one almonds", "two raisins", "three biscuits"),
            "Snacks me one almonds aur two raisins" to listOf("one almonds", "two raisins"),
            "one milk; Snacks mein one almonds, two raisins" to listOf("one almonds", "two raisins"),
            "one milk! Snacks mein one almonds, two raisins" to listOf("one almonds", "two raisins"),
            "one milk? Snacks mein one almonds, two raisins" to listOf("one almonds", "two raisins"),
            "one milk\nSnacks mein one almonds, two raisins" to listOf("one almonds", "two raisins"),
        )
        cases.forEach { (instruction, quotes) ->
            val primary = quotes.map { spanOf(instruction, it) }
            val span = groceryIntentSnackSectionSpans(instruction, primary, primary).single()
            val lastBoundary = Regex("[;!?\\r\\n]|\\.(?=\\s|$)")
                .findAll(instruction.substring(0, primary.first().startUtf16)).lastOrNull()
            val sentenceStart = lastBoundary?.range?.last?.plus(1) ?: 0
            assertEquals("$instruction should return only its introductory heading",
                GroceryIntentCoverageSpan(sentenceStart, primary.first().startUtf16), span)
            assertTrue(instruction.substring(span.startUtf16, span.endUtf16).trim(' ', '\t')
                .matches(Regex("(?i)snacks?\\s+(?:mein|me|main)")))
        }
    }

    @Test fun snackSectionRejectsUnownedMembersMeaningfulTailsAndProtectedScopes() {
        val instruction = "Snacks mein one almonds, two raisins"
        val primary = listOf(spanOf(instruction, "one almonds"), spanOf(instruction, "two raisins"))
        val invalid = listOf(
            "Snacks: one almonds, two raisins",
            "BrandA snacks mein one almonds, two raisins",
            "organic snacks mein one almonds, two raisins",
            "Snacks mein BrandA: one almonds, two raisins",
            "Vegetables mein one almonds, two raisins",
            "Snacks mein one almonds or two raisins",
            "Snacks mein one almonds ya two raisins",
            "Snacks me\u0131n one almonds, two raisins",
            "Snacks\nmein one almonds, two raisins",
            "Snacks mein one almonds, two raisins, no sugar",
        )
        invalid.forEach { text ->
            val spans = listOf(spanOf(text, "one almonds"), spanOf(text, "two raisins"))
            assertTrue(text, groceryIntentSnackSectionSpans(text, spans, spans).isEmpty())
        }

        assertTrue(groceryIntentSnackSectionSpans(instruction, primary, primary.take(1)).isEmpty())
        assertTrue(groceryIntentSnackSectionSpans(instruction, primary.take(1), primary.take(1)).isEmpty())
        assertTrue(groceryIntentSnackSectionSpans(instruction, primary + primary.last(), primary + primary.last()).isEmpty())
        assertTrue(groceryIntentSnackSectionSpans(instruction, primary, primary,
            protectedSpans = listOf(primary.last())).isEmpty())
        assertTrue(groceryIntentSnackSectionSpans(instruction, primary, primary,
            protectedSpans = listOf(GroceryIntentCoverageSpan(-1, 2))).isEmpty())
        assertTrue(groceryIntentSnackSectionSpans(
            instruction, primary, primary + GroceryIntentCoverageSpan(0, 1),
        ).isEmpty())
        assertTrue(groceryIntentSnackSectionSpans(instruction, primary + GroceryIntentCoverageSpan(0, 0), primary).isEmpty())

        val plainWhitespace = "Snacks mein one almonds two raisins"
        val plainSpans = listOf(spanOf(plainWhitespace, "one almonds"), spanOf(plainWhitespace, "two raisins"))
        assertTrue(groceryIntentSnackSectionSpans(plainWhitespace, plainSpans, plainSpans).isEmpty())

        val tooMany = "Snacks mein " + (1..21).joinToString(", ") { "$it almonds" }
        val tooManySpans = Regex("\\d+ almonds").findAll(tooMany).map {
            GroceryIntentCoverageSpan(it.range.first, it.range.last + 1)
        }.toList()
        assertTrue(groceryIntentSnackSectionSpans(tooMany, tooManySpans, tooManySpans).isEmpty())
    }

    private fun completeComplementGaps(
        instruction: String,
        primaries: List<GroceryIntentCoverageSpan>,
    ): List<GroceryIntentCoverageSpan> {
        val gaps = mutableListOf<GroceryIntentCoverageSpan>()
        var cursor = 0
        (primaries + GroceryIntentCoverageSpan(instruction.length, instruction.length)).forEach { primary ->
            if (instruction.substring(cursor, primary.startUtf16).any(Char::isLetterOrDigit))
                gaps += GroceryIntentCoverageSpan(cursor, primary.startUtf16)
            cursor = primary.endUtf16
        }
        return gaps
    }

    private fun spanOf(instruction: String, quote: String): GroceryIntentCoverageSpan {
        val start = instruction.indexOf(quote)
        require(start >= 0) { "Missing quoted test span: $quote" }
        return GroceryIntentCoverageSpan(start, start + quote.length)
    }

    @Test fun compositionalShoppingIntroductionsRequireAnAnchoredCompleteOriginalClause() {
        val introductions = listOf(
            "Monthly restock, please:",
            "Can you add these pantry things:",
            "I need a household shopping list:",
            "Weekly grocery restock, kindly:",
        )
        introductions.forEach { intro ->
            val instruction = "$intro 2 eggs, 1 café milk"
            val expected = GroceryIntentCoverageSpan(0, intro.length)
            assertEquals(intro, listOf(expected), neutralGroceryIntentContextSpans(instruction))
            assertEquals(intro, listOf(expected), neutralGroceryIntentContextSpans(
                instruction, listOf(spanOf(instruction, "2 eggs"), spanOf(instruction, "1 café milk")),
            ))
            assertEquals("2 eggs, 1 café milk", instruction.substring(expected.endUtf16).trim())
        }
    }

    @Test fun shoppingIntroductionCannotHideMeaningfulPrefixTextOrMalformedWrappers() {
        val cases = listOf(
            "Monthly sugar-free restock, please:" to "sugar-free",
            "Monthly BrandA restock, please:" to "BrandA",
            "Can you add these pantry things, one each:" to "one each:",
            "Can you add these sugar-free pantry things:" to "sugar-free",
            "I need a household shopping list tomorrow:" to "tomorrow:",
            "I need a household shopping list at 7 pm:" to "at 7 pm:",
            "If milk is unavailable, replace it: I need a household shopping list:" to
                "If milk is unavailable, replace it:",
            "Monthly restock please:" to "please:",
            "Monthly restock, please please:" to "please please:",
            "Monthly restock,\nplease:" to "\nplease:",
            "Monthly restock,\u00a0please:" to "\u00a0please:",
            "Monthly restock, ple\u0430se:" to "ple\u0430se:",
            "Monthly restock, ple\u200base:" to "ple\u200base:",
            "Monthly can restock order, please:" to "can restock order, please:",
        )
        cases.forEach { (intro, retained) ->
            val instruction = "$intro 2 eggs, 1 rice"
            val retainedSpan = spanOf(instruction, retained)
            val candidates = neutralGroceryIntentContextSpans(instruction)
            assertTrue(intro, candidates.none {
                it.startUtf16 < retainedSpan.endUtf16 && retainedSpan.startUtf16 < it.endUtf16
            })
        }

        val contaminated = "one bread, Monthly restock, please: 2 eggs"
        val primaries = listOf(spanOf(contaminated, "one bread"), spanOf(contaminated, "2 eggs"))
        val candidates = neutralGroceryIntentContextSpans(contaminated, primaries)
        val safeCandidates = candidates.filterNot { candidate ->
            primaries.any { primary -> candidate.startUtf16 < primary.endUtf16 && primary.startUtf16 < candidate.endUtf16 }
        }
        assertTrue(safeCandidates.none { it.startUtf16 == "one bread, ".length })
        val masked = String(contaminated.toCharArray().also { chars ->
            safeCandidates.forEach { span -> for (index in span.startUtf16 until span.endUtf16) chars[index] = ' ' }
        })
        assertEquals(contaminated, masked)
    }

    @Test fun shoppingIntroductionRequiresWholeNonOverlappingOriginalEvidence() {
        val instruction = "Can you add these pantry things: 2 eggs, 1 milk"
        val cropped = spanOf(instruction, "pantry things: 2 eggs")
        val croppedCandidates = neutralGroceryIntentContextSpans(instruction, listOf(cropped))
        val safeCropped = croppedCandidates.filterNot {
            it.startUtf16 < cropped.endUtf16 && cropped.startUtf16 < it.endUtf16
        }
        val croppedMasked = String(instruction.toCharArray().also { chars ->
            safeCropped.forEach { span -> for (index in span.startUtf16 until span.endUtf16) chars[index] = ' ' }
        })
        assertEquals(instruction.substring(cropped.startUtf16, cropped.endUtf16),
            croppedMasked.substring(cropped.startUtf16, cropped.endUtf16))

        val overlapping = GroceryIntentCoverageSpan(0, instruction.indexOf("2 eggs") + 2)
        val milk = spanOf(instruction, "1 milk")
        val primaries = listOf(overlapping, milk)
        val safe = neutralGroceryIntentContextSpans(instruction, primaries).filterNot { candidate ->
            primaries.any { primary -> candidate.startUtf16 < primary.endUtf16 && primary.startUtf16 < candidate.endUtf16 }
        }
        val masked = String(instruction.toCharArray().also { chars ->
            safe.forEach { span -> for (index in span.startUtf16 until span.endUtf16) chars[index] = ' ' }
        })
        assertEquals(instruction.substring(overlapping.startUtf16, overlapping.endUtf16),
            masked.substring(overlapping.startUtf16, overlapping.endUtf16))
    }

    @Test fun listDesireAndRestockPhrasesWithoutAnImmediateBoundItemRemainVisible() {
        val requests = listOf(
            "I need pantry items", "We need essentials", "Weekly restock", "Add pantry things",
            "Add essentials", "please get weekly basics", "Shopping list",
        )
        val endings = listOf(".", ":")
        requests.forEach { request -> endings.forEach { ending ->
            val instruction = "2 eggs. $request$ending"
            val primary = spanOf(instruction, "2 eggs")
            val candidates = neutralGroceryIntentContextSpans(instruction, listOf(primary))
            val safe = candidates.filterNot {
                it.startUtf16 < primary.endUtf16 && primary.startUtf16 < it.endUtf16
            }
            val masked = String(instruction.toCharArray().also { chars ->
                safe.forEach { span -> for (index in span.startUtf16 until span.endUtf16) chars[index] = ' ' }
            })
            assertTrue("Trailing request must not be erased: $instruction", request + ending in masked)
        } }

        val detached = "Add essentials. No rush; 2 eggs"
        val eggs = spanOf(detached, "2 eggs")
        val detachedCandidates = neutralGroceryIntentContextSpans(detached, listOf(eggs)).filterNot {
            it.startUtf16 < eggs.endUtf16 && eggs.startUtf16 < it.endUtf16
        }
        val detachedMasked = String(detached.toCharArray().also { chars ->
            detachedCandidates.forEach { span -> for (index in span.startUtf16 until span.endUtf16) chars[index] = ' ' }
        })
        assertTrue("A later primary must not fulfill a detached list request", "Add essentials." in detachedMasked)
    }

    @Test fun completeShoppingIntroductionBeforeBoundEggsRemainsOwned() {
        val instruction = "Can you add these pantry things: 2 eggs"
        val eggs = spanOf(instruction, "2 eggs")
        assertEquals(listOf(GroceryIntentCoverageSpan(0, instruction.indexOf(":") + 1)),
            neutralGroceryIntentContextSpans(instruction, listOf(eggs)))
    }

    @Test fun listIntroductionNeedsBoundItemsInTheImmediateOriginalClause() {
        fun maskUnoccupied(text: String, primaries: List<GroceryIntentCoverageSpan>): String {
            val candidates = neutralGroceryIntentContextSpans(text, primaries).filterNot { candidate ->
                primaries.any { primary ->
                    candidate.startUtf16 < primary.endUtf16 && primary.startUtf16 < candidate.endUtf16
                }
            }
            return String(text.toCharArray().also { chars ->
                candidates.forEach { span ->
                    for (index in span.startUtf16 until span.endUtf16) chars[index] = ' '
                }
            })
        }

        val typedHeader = "Please get the following: BrandA yogurt: 1 mango, 1 berry"
        val typedPrimaries = listOf(spanOf(typedHeader, "1 mango"), spanOf(typedHeader, "1 berry"))
        val typedMasked = maskUnoccupied(typedHeader, typedPrimaries)
        assertTrue("the complete request heading is neutral", "Please get the following:" !in typedMasked)
        assertTrue("the typed group header remains source-visible", "BrandA yogurt:" in typedMasked)
        assertTrue("both bound items remain visible", "1 mango" in typedMasked && "1 berry" in typedMasked)

        val ordinary = "Add essentials. 2 eggs"
        val ordinaryMasked = maskUnoccupied(ordinary, listOf(spanOf(ordinary, "2 eggs")))
        assertTrue("a directly following primary supports the complete prefix", "Add essentials." !in ordinaryMasked)
        assertTrue("the bound item remains visible", "2 eggs" in ordinaryMasked)

        listOf(
            "2 eggs. Add essentials.",
            "2 eggs, please get weekly basics",
            "Add essentials. No rush; 2 eggs",
            "Add essentials: tomorrow; 2 eggs",
        ).forEach { instruction ->
            val masked = maskUnoccupied(instruction, listOf(spanOf(instruction, "2 eggs")))
            val request = if ("weekly basics" in instruction) "please get weekly basics" else "Add essentials"
            assertTrue("later/unbound wording must remain visible: $instruction", request in masked)
            if ("tomorrow" in instruction) assertTrue("schedule remains visible", "tomorrow" in masked)
        }
    }

    @Test fun finalAnaphoricClosersRequireAllItemsBeforeThemAndPreserveUnownedText() {
        fun maskUnoccupied(text: String, primaries: List<GroceryIntentCoverageSpan>): String {
            val candidates = neutralGroceryIntentContextSpans(text, primaries).filterNot { candidate ->
                primaries.any { primary ->
                    candidate.startUtf16 < primary.endUtf16 && primary.startUtf16 < candidate.endUtf16
                }
            }
            return String(text.toCharArray().also { chars ->
                candidates.forEach { span -> for (index in span.startUtf16 until span.endUtf16) chars[index] = ' ' }
            })
        }

        listOf(
            Triple("2 eggs, 1 milk, yeh sab le aana", listOf("2 eggs", "1 milk"), "yeh sab le aana"),
            Triple("2 eggs. Please add these to my cart.", listOf("2 eggs"), "Please add these to my cart."),
            Triple("1 kg rice, 2 dal. Ye sab la do.", listOf("1 kg rice", "2 dal"), "Ye sab la do."),
        ).forEach { (instruction, quotes, closer) ->
            val primaries = quotes.map { spanOf(instruction, it) }
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            val start = instruction.indexOf(closer)
            assertTrue("final anaphoric closer should be neutral: $instruction", spans.any {
                it.startUtf16 <= start && it.endUtf16 >= start + closer.length
            })
            val masked = maskUnoccupied(instruction, primaries)
            assertTrue(closer !in masked)
            quotes.forEach { assertTrue("primary remains visible: $it", it in masked) }
        }

        listOf(
            Triple("2 eggs. Add essentials. 1 milk.", listOf("2 eggs", "1 milk"), "Add essentials."),
            Triple("2 eggs, add essentials, 1 milk", listOf("2 eggs", "1 milk"), "add essentials"),
            Triple("2 eggs. Please get the following.", listOf("2 eggs"), "Please get the following."),
            Triple("2 eggs, 1 milk, yeh sab le aana; no sugar", listOf("2 eggs", "1 milk"), "no sugar"),
            Triple("2 eggs, 1 milk, yeh sab le aana; 1 bread", listOf("2 eggs", "1 milk"), "1 bread"),
        ).forEach { (instruction, quotes, retained) ->
            val primaries = quotes.map { spanOf(instruction, it) }
            assertTrue("unowned text must remain visible: $instruction", retained in maskUnoccupied(instruction, primaries))
        }

        listOf("yeh sab le aana", "Please add these to my cart.").forEach { closure ->
            assertTrue("no primary cannot authorize a closer", neutralGroceryIntentContextSpans(closure).isEmpty())
        }

        val crossed = "2 eggs, 1 milk, yeh sab le aana"
        val eggs = spanOf(crossed, "2 eggs")
        val milk = spanOf(crossed, "1 milk")
        val closerStart = crossed.indexOf("yeh sab le aana")
        listOf(
            listOf(eggs, GroceryIntentCoverageSpan(milk.startUtf16, crossed.length + 1)),
            listOf(GroceryIntentCoverageSpan(eggs.startUtf16, milk.endUtf16), milk),
        ).forEach { invalidOrCrossing ->
            val masked = maskUnoccupied(crossed, invalidOrCrossing)
            assertTrue(crossed.substring(closerStart) in masked)
        }
    }

    @Test fun malformedWhitespaceOrUnboundClauseCannotCompleteAHeadingIntroduction() {
        val nbspIntro = "Monthly restock,\u00a0please:"
        val nbspInstruction = "$nbspIntro 1 milk"
        val milk = spanOf(nbspInstruction, "1 milk")
        val nbspCandidates = neutralGroceryIntentContextSpans(nbspInstruction, listOf(milk))
        val nbspSafe = nbspCandidates.filterNot {
            it.startUtf16 < milk.endUtf16 && milk.startUtf16 < it.endUtf16
        }
        val nbspMasked = String(nbspInstruction.toCharArray().also { chars ->
            nbspSafe.forEach { span -> for (index in span.startUtf16 until span.endUtf16) chars[index] = ' ' }
        })
        assertTrue(nbspIntro in nbspMasked)

        val text = "2 eggs. Monthly restock: tomorrow; 1 milk"
        val primaries = listOf(spanOf(text, "2 eggs"), spanOf(text, "1 milk"))
        val candidates = neutralGroceryIntentContextSpans(text, primaries)
        val safe = candidates.filterNot { candidate ->
            primaries.any { primary -> candidate.startUtf16 < primary.endUtf16 && primary.startUtf16 < candidate.endUtf16 }
        }
        val masked = String(text.toCharArray().also { chars ->
            safe.forEach { span -> for (index in span.startUtf16 until span.endUtf16) chars[index] = ' ' }
        })
        assertTrue("Monthly restock: must remain unowned before an unknown clause", "Monthly restock:" in masked)
        assertTrue("Unknown intervening text must remain visible", "tomorrow;" in masked)
    }

    @Test fun editorialListAndNoteHeadingsAreClosedAndBoundAtHardBoundaries() {
        val cases = listOf(
            "Make my weekly grocery list for this week, please" to ":",
            "Prepare our monthly household list for the month" to ":",
            "Write down this shopping list for the week" to ".",
            "Make the list for the week" to ":",
            "Make a kitchen note for this month" to "!",
            "Note one mixed list" to ";",
            "Note a mixed shopping list" to ":",
            "Prepare our household list carefully while it is quiet" to ".",
            "Could you make one list for the week, please" to "?",
            "Write the following items in my grocery list" to ":",
            "Add these items to the list" to ":",
        )
        cases.forEach { (heading, boundary) ->
            val instruction = "$heading$boundary 2 apples, 1 rice"
            val primaries = listOf(spanOf(instruction, "2 apples"), spanOf(instruction, "1 rice"))
            val headingSpan = GroceryIntentCoverageSpan(0, heading.length + boundary.length)
            val candidates = neutralGroceryIntentContextSpans(instruction, primaries)
            assertTrue("complete heading should be owned: $instruction", headingSpan in candidates)

            val safe = candidates.filterNot { candidate ->
                primaries.any { primary -> candidate.startUtf16 < primary.endUtf16 && primary.startUtf16 < candidate.endUtf16 }
            }
            val masked = String(instruction.toCharArray().also { chars ->
                safe.forEach { span -> for (index in span.startUtf16 until span.endUtf16) chars[index] = ' ' }
            })
            assertTrue("first basket item must remain intact: $instruction", "2 apples" in masked)
            assertTrue("second basket item must remain intact: $instruction", "1 rice" in masked)
        }

        val greeting = "Namaste, "
        val heading = "Make my grocery list for this week, please"
        val instruction = "$greeting$heading: one milk, two rice"
        val colonEnd = instruction.indexOf(':') + 1
        val primaries = listOf(spanOf(instruction, "one milk"), spanOf(instruction, "two rice"))
        val expected = GroceryIntentCoverageSpan(0, colonEnd)
        val spans = neutralGroceryIntentContextSpans(instruction, primaries)
        assertTrue("greeting and heading remain one complete original clause", expected in spans)
        assertEquals("Namaste, $heading:", instruction.substring(expected.startUtf16, expected.endUtf16))
    }

    @Test fun dictationHeadingsAreClosedBoundedAndPreserveAllBasketItems() {
        val cases = listOf(
            "I am dictating this list slowly, one item at a time" to ":",
            "I'm reading out my grocery list clearly, so I don't miss anything" to ".",
            "We are reading this list in groups" to ":",
            "We are writing down our shopping list carefully, in groups" to "!",
            "I am dictating this list, slowly and carefully while it is quiet" to ".",
            "We're going to say this while it is quiet" to ";",
            "We are going to dictate the list clearly while we have time" to ":",
            "We're reading out the list clearly while we have time" to ".",
            "I am preparing the household list while I have time" to "?",
            "We're making this list while we have time" to ":",
            "I'm going to read out the following list" to ":",
        )
        cases.forEach { (heading, boundary) ->
            val instruction = "$heading$boundary 1 milk, 2 rice"
            val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 rice"))
            val expected = GroceryIntentCoverageSpan(0, heading.length + boundary.length)
            val candidates = neutralGroceryIntentContextSpans(instruction, primaries)
            assertTrue("complete dictation clause should be neutral: $instruction", expected in candidates)

            val safe = candidates.filterNot { candidate ->
                primaries.any { primary -> candidate.startUtf16 < primary.endUtf16 && primary.startUtf16 < candidate.endUtf16 }
            }
            val masked = String(instruction.toCharArray().also { chars ->
                safe.forEach { span -> for (index in span.startUtf16 until span.endUtf16) chars[index] = ' ' }
            })
            assertTrue("milk remains a basket item", "1 milk" in masked)
            assertTrue("rice remains a basket item", "2 rice" in masked)
        }
    }

    @Test fun editorialAndDictationHeadingsDoNotHideQualifiersDeliveryOrUnboundText() {
        val rejected = listOf(
            "Make my organic grocery list: 2 apples",
            "Prepare BrandA's weekly shopping list: 2 apples",
            "Write down my low-fat list for the week: 2 milk",
            "Make my grocery list for diabetics: 2 apples",
            "Make my list for delivery tomorrow: 2 apples",
            "Make my list tomorrow: 2 apples",
            "Make my list with notes: 2 apples",
            "We are reading out two shopping lists: 1 milk",
            "I'm dictating this list, no sugar: 2 rice",
            "I am making this list for delivery: 1 milk",
            "We are reading out BrandA's grocery list: 2 rice",
            "I'm dictating an organic list: 2 apples",
            "Prepare our household list carefully while it is quiet, unless BrandA is available: 2 apples",
            "I am dictating this list, slowly and carefully while milk is unavailable: 2 apples",
            "We're reading out the list clearly while we have time, but add sugar too: 2 rice",
        )
        rejected.forEach { instruction ->
            val item = Regex("(?:2 apples|2 milk|1 milk|2 rice)").find(instruction)?.value
                ?: error("Missing test item: $instruction")
            val primary = spanOf(instruction, item)
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(primary))
            val forbiddenEnd = instruction.indexOf(':').takeIf { it >= 0 }?.plus(1)
                ?: instruction.indexOf(item)
            assertTrue("meaningful/unsupported heading must stay visible: $instruction", spans.none {
                it.startUtf16 < forbiddenEnd && it.endUtf16 > 0
            })
        }

        listOf(
            "Make my grocery list:",
            "I'm dictating this list:",
            "Make my grocery list: perhaps later, 2 apples",
            "I'm dictating this list: add milk; 2 apples",
        ).forEach { instruction ->
            val primaries = if (instruction.contains("2 apples")) listOf(spanOf(instruction, "2 apples")) else emptyList()
            assertTrue("an unbound or delayed body cannot authorize a heading: $instruction",
                neutralGroceryIntentContextSpans(instruction, primaries).none { it.startUtf16 == 0 })
        }
    }

    @Test fun editorialAndDictationCoverageUsesOriginalOffsetsAndNeverOverlapsPrimaryItems() {
        val instruction = "🛒 one milk. Could you make one list for the week, please? two rice, three apples"
        val first = spanOf(instruction, "one milk")
        val rice = spanOf(instruction, "two rice")
        val apples = spanOf(instruction, "three apples")
        val primaries = listOf(first, rice, apples)
        val headingStart = instruction.indexOf('.') + 1
        val headingEnd = instruction.indexOf('?') + 1
        val expected = GroceryIntentCoverageSpan(headingStart, headingEnd)
        val spans = neutralGroceryIntentContextSpans(instruction, primaries)
        assertTrue("heading span should retain exact UTF-16 offsets", expected in spans)
        assertTrue("heading must not cross into a primary item", spans.none {
            it.startUtf16 < rice.endUtf16 && rice.startUtf16 < it.endUtf16
        })
        assertTrue("earlier source item remains outside the later heading", spans.none {
            it.startUtf16 < first.endUtf16 && first.startUtf16 < it.endUtf16
        })
        assertEquals(" Could you make one list for the week, please?",
            instruction.substring(expected.startUtf16, expected.endUtf16))

        val overlap = GroceryIntentCoverageSpan(headingStart, rice.startUtf16 + 2)
        assertTrue("overlapping primary evidence must not authorize an overlapping heading",
            neutralGroceryIntentContextSpans(instruction, primaries + overlap).none {
                it.startUtf16 < overlap.endUtf16 && overlap.startUtf16 < it.endUtf16
            })
    }

    @Test fun finalWeekMonthCompletionAndAddressedThanksAreClosedTerminalContextOnly(): Unit {
        val positives = listOf(
            Triple("1 milk, 2 rice. That should cover this week.", listOf("1 milk", "2 rice"), "That should cover this week."),
            Triple("🛒 1 milk, 2 rice. That will cover the month.", listOf("1 milk", "2 rice"), "That will cover the month."),
            Triple("1 milk, 2 rice. Thank you, Beta.", listOf("1 milk", "2 rice"), "Thank you, Beta."),
            Triple("1 milk, 2 rice. Thanks, bhaiya!", listOf("1 milk", "2 rice"), "Thanks, bhaiya!"),
            Triple("1 milk, 2 rice. Thank you, ji?", listOf("1 milk", "2 rice"), "Thank you, ji?"),
        )
        positives.forEach { (instruction, quotes, closure) ->
            val primaries = quotes.map { spanOf(instruction, it) }
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            val closureStart = instruction.indexOf(closure)
            assertTrue("complete final clause should retain an exact original span: $instruction", spans.any {
                it.startUtf16 <= closureStart && it.endUtf16 >= closureStart + closure.length
            })
            assertTrue("terminal context cannot overlap product evidence: $instruction", spans.none { span ->
                primaries.any { primary -> span.startUtf16 < primary.endUtf16 && primary.startUtf16 < span.endUtf16 }
            })
            val safe = spans.filterNot { span -> primaries.any { primary ->
                span.startUtf16 < primary.endUtf16 && primary.startUtf16 < span.endUtf16
            } }
            val masked = String(instruction.toCharArray().also { chars ->
                safe.forEach { span -> for (index in span.startUtf16 until span.endUtf16) chars[index] = ' ' }
            })
            assertTrue("product evidence stays visible: $instruction", quotes.all { it in masked })
            assertTrue("complete terminal clause is neutralized: $instruction", closure !in masked)
        }

        val negatives = listOf(
            "1 milk, 2 rice. That should cover tomorrow.",
            "1 milk, 2 rice. That should cover 2 weeks.",
            "1 milk, 2 rice. That should cover this week unless it rains.",
            "1 milk, 2 rice. That will cover the month, add no-sugar milk.",
            "1 milk, 2 rice. That should cover this week, 1 bread.",
            "1 milk, 2 rice. Thanks, Beta, add bread.",
            "1 milk, 2 rice. Thank you, bhaiya, and add sugar.",
            "1 milk, 2 rice. That will cover the month if everything is available.",
        )
        negatives.forEach { instruction ->
            val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 rice"))
            val spans = neutralGroceryIntentContextSpans(instruction, primaries).filterNot { candidate ->
                primaries.any { primary -> candidate.startUtf16 < primary.endUtf16 && primary.startUtf16 < candidate.endUtf16 }
            }
            val masked = String(instruction.toCharArray().also { chars ->
                spans.forEach { span -> for (index in span.startUtf16 until span.endUtf16) chars[index] = ' ' }
            })
            val tail = instruction.substring(instruction.indexOf(". ") + 2)
            // Existing courtesy handling may own 'Thanks,' separately. It must
            // never own the additional request, whose exact wording stays visible.
            val obligation = when {
                "add bread" in tail -> "add bread."
                "and add sugar" in tail -> "and add sugar."
                else -> tail
            }
            assertTrue("meaningful terminal text must remain source-visible: $instruction", obligation in masked)
        }
    }

    @Test fun bilingualEditorialRequestsComposeWithoutChangingBasketContents() {
        val headings = listOf(
            "Suno, list mein yeh likh do", "Suniye, shopping list me ye sab likh lijiye",
            "Arre, ek grocery note bana lo", "Didi, ek mixed shopping list bana do",
            "Ek short grocery note bana lijiye", "Please write down the list for the house",
            "Could you prepare a long household list for our home", "Make a short list for this week",
        )
        val endings = listOf("Shukriya.", "Dhanyavaad.", "Appreciate it!", "Much appreciated.",
            "Theek hai, bas.", "Thik hai, bas.", "Shukriya, bas.", "Thanks. Theek hai, bas.",
            "Theek hai, bas, thank you.")
        headings.forEach { heading -> endings.forEach { ending ->
            val instruction = "$heading: 1 milk, 2 rice. $ending"
            val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 rice"))
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            assertTrue(instruction, GroceryIntentCoverageSpan(0, heading.length + 1) in spans)
            val tailStart = instruction.indexOf("2 rice") + "2 rice.".length
            assertTrue(instruction, GroceryIntentCoverageSpan(tailStart, instruction.length) in spans)
            assertTrue("product source remains intact: $instruction", spans.none { span ->
                primaries.any { span.startUtf16 < it.endUtf16 && it.startUtf16 < span.endUtf16 }
            })
        } }
    }

    @Test fun editorialRequestsDoNotAcceptUnknownSlotsOrSkipUnownedItems() {
        val unsafe = listOf(
            "Suno, list mein sugar-free yeh likh do", "Suno, BrandA list mein yeh likh do",
            "Didi, ek grocery note bana lo tomorrow", "Arre, two grocery notes bana lo",
            "Make a short list for the bathroom", "Make a short list for breakfast",
            "Please write the list for diabetics", "Prepare the list if milk is available",
            "Write the list with 2 extra items", "Make a short sugar-free list",
        )
        unsafe.forEach { heading ->
            val instruction = "$heading: 1 milk, 2 rice"
            val spans = neutralGroceryIntentContextSpans(instruction,
                listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 rice")))
            assertTrue(instruction, spans.none { it.startUtf16 == 0 && it.endUtf16 == heading.length + 1 })
        }
        listOf("tomorrow", "sugar-free", "BrandA", "3 bread;", "if available").forEach { insertion ->
            val instruction = "Suno, ek grocery list bana lo: $insertion 1 milk"
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(spanOf(instruction, "1 milk")))
            val start = instruction.indexOf(insertion)
            assertTrue(instruction, spans.none { it.startUtf16 <= start && start < it.endUtf16 })
            assertTrue("intro cannot skip unbound source: $instruction", spans.none { it.startUtf16 == 0 })
        }
    }

    @Test fun bilingualClosuresDoNotConsumeLaterObligationsOrDetachedProductWords() {
        listOf("Shukriya, no sugar.", "Appreciate it, 3 more.", "Theek hai, bas, 1 bread.",
            "Thanks. Theek hai, bas unless unavailable.", "Much appreciated, tomorrow.",
            "Dhanyavaad. 2 eggs.", "Theek hai, BrandA.").forEach { tail ->
            val instruction = "1 milk, 2 rice. $tail"
            val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 rice"))
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            assertTrue(instruction, GroceryIntentCoverageSpan(instruction.indexOf('.') + 1, instruction.length) !in spans)
        }
        val instruction = "🛒;Suno, list mein ye likh do: 1 milk. Shukriya."
        val primary = spanOf(instruction, "1 milk")
        val spans = neutralGroceryIntentContextSpans(instruction, listOf(primary))
        assertTrue("original UTF-16 positions survive", GroceryIntentCoverageSpan(instruction.indexOf(';') + 1,
            instruction.indexOf(':') + 1) in spans)
        assertTrue(spans.none { it.startUtf16 < primary.endUtf16 && primary.startUtf16 < it.endUtf16 })
    }

    @Test fun hindiTerminalCompletionIsWholeSourceBoundAndNeverHidesAnAdditionalObligation() {
        listOf("Bas.", "Bas itna.", "Bas itni hi!", "Bas itne hi.", "Bas yahi.", "Bas yehi hi.",
            "Bas itna hi, thank you.", "Shukriya, bas itna hi.").forEach { ending ->
            val instruction = "1 milk, 2 rice. $ending"
            val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 rice"))
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            assertTrue(instruction, GroceryIntentCoverageSpan(instruction.indexOf('.') + 1, instruction.length) in spans)
            assertTrue(instruction, spans.none { span -> primaries.any {
                span.startUtf16 < it.endUtf16 && it.startUtf16 < span.endUtf16
            } })
        }
        listOf("Bas itna hi if available.", "Bas itna hi, no sugar.", "Bas itna hi, 2 more rice.",
            "Bas itna hi tomorrow.", "Bas BrandA.", "Bas itna hi; replace milk.",
            "Bas itna hi\nno sugar.", "Bas itna hi. 1 bread.").forEach { tail ->
            val instruction = "1 milk, 2 rice. $tail"
            val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 rice"))
            val start = instruction.indexOf(tail)
            assertTrue(instruction, neutralGroceryIntentContextSpans(instruction, primaries).none {
                it.startUtf16 <= start && start < it.endUtf16
            })
            assertTrue(tail, neutralGroceryIntentContextSpans(tail).isEmpty())
        }
    }

    @Test fun dashSeparatedClosedSuffixRequiresCompleteOriginalPrimaryOwnership() {
        val separators = listOf("—", "–", "‒")
        val before = listOf("", " ", "  ")
        val after = listOf("", " ", "  ", "\t")
        val completions = listOf("that is all.", "that is all, thank you.",
            "that should cover this week, thanks.", "that will cover the month, thank you very much.")
        separators.forEach { separator -> before.forEach { beforeDash -> after.forEach { afterDash ->
            completions.forEach { completion ->
                val instruction = "1 milk, 2 oats$beforeDash$separator$afterDash$completion"
                val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 oats"))
                val spans = neutralGroceryIntentContextSpans(instruction, primaries)
                val suffix = instruction.substring(primaries.last().endUtf16)
                assertTrue("complete suffix must include its dash and tail: $instruction", spans.any { span ->
                    span.startUtf16 <= primaries.last().endUtf16 && span.endUtf16 == instruction.length &&
                        instruction.substring(span.startUtf16, span.endUtf16).trim() == suffix.trim()
                })
                assertTrue("neutral context cannot overlap a product: $instruction", spans.none { span ->
                    primaries.any { span.startUtf16 < it.endUtf16 && it.startUtf16 < span.endUtf16 }
                })
            }
        } } }
    }

    @Test fun dashCompletionCannotConsumeUnknownProductOrLaterObligations() {
        val unknown = "1 milk, 2 oats, chocolate— that is all."
        val unknownPrimaries = listOf(spanOf(unknown, "1 milk"), spanOf(unknown, "2 oats"))
        val unknownDash = unknown.indexOf('—')
        assertTrue(neutralGroceryIntentContextSpans(unknown, unknownPrimaries).none {
            it.startUtf16 <= unknownDash && it.endUtf16 == unknown.length
        })

        val cases = listOf(
            ", BrandA" to "BrandA", ", no sugar" to "no sugar", ", 3 more" to "3 more",
            " if available" to "if available", " tomorrow" to "tomorrow", "; add bread" to "add bread",
        )
        cases.forEach { (tail, obligation) ->
            val instruction = "1 milk, 2 oats— that is all$tail."
            val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 oats"))
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            val obligationStart = instruction.indexOf(obligation)
            assertTrue("later obligation remains visible: $instruction", spans.none {
                it.startUtf16 <= obligationStart && obligationStart < it.endUtf16
            })
            assertTrue("completion is not a prefix for the rest: $instruction", spans.none {
                it.startUtf16 <= instruction.indexOf('—') && it.endUtf16 == instruction.length
            })
        }
    }

    @Test fun dashCompletionRejectsMissingOverlappingOutOfBoundsAndEndingConsumingPrimaries() {
        val instruction = "1 milk, 2 oats— that is all."
        val milk = spanOf(instruction, "1 milk")
        val oats = spanOf(instruction, "2 oats")
        val dash = instruction.indexOf('—')
        val invalidPrimaries = listOf(
            emptyList(),
            listOf(milk, GroceryIntentCoverageSpan(oats.startUtf16, instruction.length + 1)),
            listOf(milk, GroceryIntentCoverageSpan(oats.startUtf16, oats.endUtf16),
                GroceryIntentCoverageSpan(oats.startUtf16 + 1, oats.endUtf16)),
            listOf(milk, GroceryIntentCoverageSpan(oats.startUtf16, dash + 1)),
        )
        invalidPrimaries.forEach { primaries ->
            assertTrue("invalid primary ownership cannot authorize ending: $primaries",
                neutralGroceryIntentContextSpans(instruction, primaries).none {
                    it.startUtf16 <= dash && it.endUtf16 == instruction.length
                })
        }
        assertTrue(neutralGroceryIntentContextSpans(instruction).none {
            it.startUtf16 <= dash && it.endUtf16 == instruction.length
        })
    }

    @Test fun correctionDashSeparatorRequiresAdjacentIndependentlyProvedSources() {
        val primary = "1 kg rice"
        val correction = "make rice 2 kg"
        listOf("\u2014", " \u2013 ", "\t\u2012\t", " - ").forEach { gap ->
            val instruction = primary + gap + correction
            val primaries = listOf(spanOf(instruction, primary))
            val corrections = listOf(spanOf(instruction, correction))
            assertEquals(instruction, listOf(GroceryIntentCoverageSpan(primary.length, (primary + gap).length)),
                correctionGroceryIntentDiscourseSpans(instruction, corrections, primaries))
            assertTrue(correctionGroceryIntentDiscourseSpans(instruction, emptyList(), primaries).isEmpty())
            assertTrue(correctionGroceryIntentDiscourseSpans(instruction, corrections, emptyList()).isEmpty())
        }
        listOf("\u2014 organic ", "\u2014 1 milk; ", "\u2014 no sugar; ", "\u2014tomorrow ",
            ": ", "--", "-", "\n\u2014").forEach { gap ->
            val instruction = primary + gap + correction
            assertTrue(instruction, correctionGroceryIntentDiscourseSpans(instruction,
                listOf(spanOf(instruction, correction)), listOf(spanOf(instruction, primary))).isEmpty())
        }
    }

    @Test fun overlappingOrInvalidPrimariesCannotAuthorizeEditorialContext() {
        val instruction = "Suno, ek grocery list bana lo: 1 milk, 2 rice. Shukriya, bas."
        val milk = spanOf(instruction, "1 milk")
        val rice = spanOf(instruction, "2 rice")
        listOf(listOf(milk, GroceryIntentCoverageSpan(rice.startUtf16, instruction.length + 1)),
            listOf(GroceryIntentCoverageSpan(milk.startUtf16, rice.endUtf16), rice),
            listOf(milk, milk, rice)).forEach { primaries ->
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            assertTrue("invalid evidence cannot authorize intro", spans.none { it.startUtf16 == 0 })
            assertTrue("invalid evidence cannot authorize tail", spans.none {
                it.startUtf16 <= instruction.indexOf("Shukriya") && it.endUtf16 == instruction.length
            })
        }
    }

    @Test fun dictationFromClosedOriginsAndNoteDirectivesAreBoundWithoutChangingItems() {
        val cases = listOf(
            "I am reading from the kitchen shelf" to ":",
            "We're dictating from our pantry shelves, note this down" to "!",
            "I'm speaking from my cupboard, note it down" to "?",
            "We are reading out from the grocery list, write this down" to ".",
            "I am dictating from our shopping list, write it down" to ";",
            "We're reading from the pantry cupboard, note this down" to ":",
        )
        cases.forEach { (heading, boundary) ->
            val instruction = "$heading$boundary one milk, two rice"
            val milk = spanOf(instruction, "one milk")
            val rice = spanOf(instruction, "two rice")
            val expected = GroceryIntentCoverageSpan(0, heading.length + boundary.length)
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(milk, rice))
            assertTrue("complete origin and optional note directive should be owned: $instruction", expected in spans)
            assertEquals(heading + boundary, instruction.substring(expected.startUtf16, expected.endUtf16))
            assertTrue("neither basket item may be covered", spans.none {
                it.startUtf16 < milk.endUtf16 && milk.startUtf16 < it.endUtf16 ||
                    it.startUtf16 < rice.endUtf16 && rice.startUtf16 < it.endUtf16
            })
        }

        val original = "🛒;We're reading from our pantry shelves, note this down: one milk, two rice"
        val start = original.indexOf("We're")
        val end = original.indexOf(':') + 1
        val primaries = listOf(spanOf(original, "one milk"), spanOf(original, "two rice"))
        val expected = GroceryIntentCoverageSpan(start, end)
        assertTrue("original UTF-16 span must be preserved", expected in neutralGroceryIntentContextSpans(original, primaries))
        assertEquals("We're reading from our pantry shelves, note this down:",
            original.substring(expected.startUtf16, expected.endUtf16))
    }

    @Test fun dictationOriginPreludeDoesNotConsumeMeaningfulOrOpenSourceText() {
        val unsafe = listOf(
            "I am reading from the fridge: 1 milk", // unsupported source location
            "I am reading from my kitchen: 1 milk", // missing shelf/cupboard noun
            "We're dictating from the pantry shelf with milk: 1 milk", // product in source slot
            "I'm speaking from BrandA's kitchen shelf: 1 milk",
            "We are reading from the sugar-free pantry shelf: 1 milk",
            "I am dictating from our cupboard for delivery tomorrow: 1 milk",
            "We're reading from the shelf we used last time: 1 milk",
            "I am reading from the kitchen shelf if milk is available: 1 milk",
            "I am reading from the kitchen shelf, note this down if milk is available: 1 milk",
            "I am reading from my pantry shelves, one milk: 1 milk", // count/body content in prelude
            "I am reading from the kitchen shelf note this down: 1 milk", // directive must be comma-led
            "I am reading from the kitchen shelf: note this down; 1 milk", // split from immediate item
            "I am reading from the kitchen shelf: add milk; 1 rice", // meaningful detached text
            "I am reading from the kitchen shelf: 1 milk", // no note required, but valid complete origin
        )
        unsafe.dropLast(1).forEach { instruction ->
            val item = if ("1 rice" in instruction) "1 rice" else "1 milk"
            val primary = spanOf(instruction, item)
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(primary))
            assertTrue("unsafe or incomplete origin wording must remain visible: $instruction", spans.none {
                it.startUtf16 == 0 && it.endUtf16 > 0
            })
        }

        // The origin itself is a complete dictation clause even without a note directive.
        val complete = unsafe.last()
        val item = spanOf(complete, "1 milk")
        assertTrue("closed origin without a directive remains supported",
            GroceryIntentCoverageSpan(0, complete.indexOf(':') + 1) in
                neutralGroceryIntentContextSpans(complete, listOf(item)))

        val detached = "I am reading from the kitchen shelf. Note this down: 1 milk"
        val detachedPrimary = spanOf(detached, "1 milk")
        val detachedSpans = neutralGroceryIntentContextSpans(detached, listOf(detachedPrimary))
        assertTrue("a detached directive cannot be fused into the earlier source clause", detachedSpans.none {
            it.startUtf16 == 0 && it.endUtf16 > detached.indexOf('.')
        })
    }

    @Test fun placementNarrativeNeutralizesOnlyItsExactInitialDocumentAndRequestPrefix() {
        val cases = listOf(
            "I am leaving my shopping list on the kitchen table. Please get " to listOf("1 milk", "2 eggs"),
            "I'm placing our grocery note on the dining desk. Could you please bring " to listOf("1 rice", "2 eggs"),
            "We are putting our weekly shopping list on our study table. Kindly order " to listOf("one bread"),
            "We're leaving this household note on the study desk. Would you kindly pick up " to listOf("1 milk", "2 eggs"),
        )
        cases.forEach { (prefix, sources) ->
            val instruction = prefix + sources.joinToString(", ")
            val primaries = sources.map { spanOf(instruction, it) }
            val expected = GroceryIntentCoverageSpan(0, prefix.length)
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            assertTrue("complete placement prefix should be neutral: $instruction", expected in spans)
            assertEquals(sources, primaries.map { instruction.substring(it.startUtf16, it.endUtf16) })
            assertTrue("prefix must not cover any exact source item: $instruction", spans.none { context ->
                primaries.any { source -> context.startUtf16 < source.endUtf16 && source.startUtf16 < context.endUtf16 }
            })
        }
    }

    @Test fun placementNarrativeRequiresClosedAsciiInitialGrammarAndValidPrimarySpans() {
        val unsafePrefixes = listOf(
            "I am leaving the milk list on my kitchen table. Please get ",
            "I am leaving my shopping list at home. Please get ",
            "I am leaving my shopping list on my delivery table. Please get ",
            "I am leaving my low-sugar shopping list on my table. Please get ",
            "I am leaving BrandA's list on my table. Please get ",
            "I am leaving 2 shopping lists on my table. Please get ",
            "I am leaving my shopping list tomorrow on my table. Please get ",
            "I am leaving my shopping list on my table if milk is available. Please get ",
            "I am leaving my shopping list on my table. Please only get ",
            "I am leaving my shopping list on my table, then maybe get ",
            "I am leaving my shopping list\non my table. Please get ",
            "I am leaving my shopping list\ton my table. Please get ",
            "I am leaving my shopping list\u00a0on my table. Please get ",
            "I am leaving my shopping list on the kіtchen table. Please get ",
            "I am leaving my shopping list on my table. Please get extra ",
            "I am leaving my shopping list on my table. Please go get ",
            "Then I am leaving my shopping list on my table. Please get ",
            "I am leaving my shopping list on my table. Please get; ",
        )
        unsafePrefixes.forEach { prefix ->
            val instruction = prefix + "1 milk, 2 eggs"
            val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 eggs"))
            assertTrue("unrecognized or qualified placement remains visible: $instruction",
                neutralGroceryIntentContextSpans(instruction, primaries).none { it.startUtf16 == 0 })
        }

        val validPrefix = "I'm leaving my shopping list on the kitchen table. Please get "
        val valid = validPrefix + "1 milk, 2 eggs"
        val primaries = listOf(spanOf(valid, "1 milk"), spanOf(valid, "2 eggs"))
        val badSpans = listOf(
            emptyList(),
            listOf(GroceryIntentCoverageSpan(-1, primaries.first().endUtf16), primaries.last()),
            listOf(primaries.first(), GroceryIntentCoverageSpan(primaries.last().startUtf16, valid.length + 1)),
            primaries + GroceryIntentCoverageSpan(primaries.first().startUtf16 + 1, primaries.first().endUtf16),
        )
        badSpans.forEach { spans ->
            assertTrue("invalid, incomplete, or overlapping primaries cannot authorize prefix: $spans",
                neutralGroceryIntentContextSpans(valid, spans).none { it.startUtf16 == 0 })
        }

        val tooLong = "I am leaving my ${"weekly ".repeat(25)}shopping list on my table. Please get 1 milk"
        assertTrue("whole prefix above the 180-character bound remains visible",
            neutralGroceryIntentContextSpans(tooLong, listOf(spanOf(tooLong, "1 milk"))).none { it.startUtf16 == 0 })

        val freezer = "I need to stock the freezer. Could you get 1 milk, 2 eggs"
        val freezerPrimaries = listOf(spanOf(freezer, "1 milk"), spanOf(freezer, "2 eggs"))
        assertTrue("storage purpose is a retained purpose receipt, not neutral context",
            neutralGroceryIntentContextSpans(freezer, freezerPrimaries).none { it.startUtf16 == 0 })
    }

    @Test fun completeInitialListNarrationPreservesReviewedItemSourcesAndAmounts() {
        val prefixes = listOf(
            "I have written it down: ", "I have noted down this list: ",
            "We have noted these items; ", "We have listed them: ",
            "I wrote this list down. ", "We jotted down our groceries! ",
            "Let's keep it simple? ", "Let us keep this list straightforward: ",
            "We can keep our list clear; ", "Please keep our list simple. ",
            "Kindly keep the list clear! ", "Keep the list simple? ",
            "I have jotted it down:\t", "Arre beta, please add to the list: ",
        )
        prefixes.forEach { prefix ->
            val instruction = prefix + "one milk, two rice"
            val milkSource = "one milk"
            val riceSource = "two rice"
            val primaries = listOf(spanOf(instruction, milkSource), spanOf(instruction, riceSource))
            val expectedPrefix = GroceryIntentCoverageSpan(0, prefix.length)
            assertTrue(instruction, expectedPrefix in neutralGroceryIntentContextSpans(instruction, primaries))

            fun row(index: Int, name: String, source: String, amount: Int, quantityText: String) =
                GroceryIntentReviewV2ReadyRow(
                    rowIndex = index,
                    item = GroceryIntentReviewV2Item(
                        name = name, quantity = BigDecimal(amount), quantityUnit = "count",
                        packValue = null, packUnit = "unspecified", packaging = null,
                        required = emptyList(), excluded = emptyList(), sourceText = source,
                        supportingText = emptyList(), needsClarification = false,
                        quantityText = quantityText, packText = null,
                    ),
                    evidence = GroceryIntentReviewV2Evidence(GroceryIntentReviewV2Quote(
                        source, primaries[index].startUtf16, primaries[index].endUtf16,
                    ), emptyList()),
                    quantityOrigin = "stated", amountRoleStatus = "unresolved",
                )
            val prepared = GroceryIntentReviewV2(
                contractVersion = "grocery-intent-v2", requiresReview = true,
                instruction = instruction, sourceItemCount = 2,
                readyRows = listOf(row(0, "milk", milkSource, 1, "one"),
                    row(1, "rice", riceSource, 2, "two")),
                blockedRows = emptyList(),
            ).prepareForReview()

            assertEquals(instruction, listOf(milkSource, riceSource), prepared.items.map { it.rawText })
            assertEquals(instruction, listOf(Quantity.Count(1), Quantity.Count(2)),
                prepared.items.map { it.quantity })
            assertTrue(instruction, prepared.unresolvedText.isEmpty())
        }
    }

    @Test fun initialListNarrationRejectsOpenMeaningChangedOrReconstructedPrefixes() {
        val unsafePrefixes = listOf(
            "I have written it down ", "Milk have written it down: ",
            "I have prepared it down: ", "I have written milk down: ",
            "I have written it down without sugar: ", "I have written it down for tomorrow: ",
            "I have written it down like last time: ", "I have written it down if milk is available: ",
            "2 I have written it down: ", "Lets keep it simple ", "Arre beta beta, ",
            "Keep it clear: ", "Let's keep this clear: ", "We can keep the items clear: ",
            "I have written it down\n: ", "I have written it down café: ",
        )
        unsafePrefixes.forEach { prefix ->
            val instruction = prefix + "one milk, two rice"
            val primaries = listOf(spanOf(instruction, "one milk"), spanOf(instruction, "two rice"))
            assertTrue("unsafe narration must remain visible: $prefix",
                neutralGroceryIntentContextSpans(instruction, primaries).none { it.startUtf16 == 0 })
        }

        val validPrefix = "I have written it down: "
        val valid = validPrefix + "one milk, two rice"
        val first = spanOf(valid, "one milk")
        val second = spanOf(valid, "two rice")
        val invalidPrimaries = listOf(
            emptyList(),
            listOf(GroceryIntentCoverageSpan(-1, first.endUtf16), second),
            listOf(first, GroceryIntentCoverageSpan(second.startUtf16, valid.length + 1)),
            listOf(first, first, second),
            listOf(first, GroceryIntentCoverageSpan(first.startUtf16 + 1, first.endUtf16), second),
            listOf(GroceryIntentCoverageSpan(0, first.startUtf16), second),
        )
        invalidPrimaries.forEach { primaries ->
            assertTrue("forged, incomplete, or overlapping primary ranges cannot own narration",
                neutralGroceryIntentContextSpans(valid, primaries).none { it.startUtf16 == 0 })
        }

        val boundaryClause = "I have written it down:"
        val boundaryPrefix = boundaryClause + " ".repeat(180 - boundaryClause.length)
        val boundaryText = boundaryPrefix + "one milk"
        val boundaryPrimary = spanOf(boundaryText, "one milk")
        assertTrue(neutralGroceryIntentContextSpans(boundaryText, listOf(boundaryPrimary)).contains(
            GroceryIntentCoverageSpan(0, 180)))
        val overLimit = boundaryClause + " ".repeat(181 - boundaryClause.length) + "one milk"
        assertTrue(neutralGroceryIntentContextSpans(overLimit, listOf(spanOf(overLimit, "one milk")))
            .none { it.startUtf16 == 0 })

        val midList = "one milk. I have written it down: two rice"
        val midPrimaries = listOf(spanOf(midList, "one milk"), spanOf(midList, "two rice"))
        assertTrue(neutralGroceryIntentContextSpans(midList, midPrimaries).none { it.startUtf16 == 0 })

        listOf("Keep it clear: " to "one nail polish", "Let's keep this clear: " to "one lip gloss",
            "We can keep the items clear: " to "one nail polish",
            "We can keep the items clear; " to "one nail polish",
            "We can keep the items clear. " to "one nail polish",
            "We can keep the items clear " to "one nail polish").forEach { (prefix, source) ->
            val instruction = prefix + source
            val primary = spanOf(instruction, source)
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(primary))
            assertTrue(instruction, spans.none { it.startUtf16 == 0 && it.endUtf16 >= primary.startUtf16 })

            val itemName = source.removePrefix("one ")
            val row = GroceryIntentReviewV2ReadyRow(
                rowIndex = 0,
                item = GroceryIntentReviewV2Item(
                    name = itemName, quantity = BigDecimal.ONE, quantityUnit = "count",
                    packValue = null, packUnit = "unspecified", packaging = null,
                    required = emptyList(), excluded = emptyList(), sourceText = source,
                    supportingText = emptyList(), needsClarification = false,
                    quantityText = "one", packText = null,
                ),
                evidence = GroceryIntentReviewV2Evidence(GroceryIntentReviewV2Quote(
                    source, primary.startUtf16, primary.endUtf16,
                ), emptyList()),
                quantityOrigin = "stated", amountRoleStatus = "unresolved",
            )
            val prepared = GroceryIntentReviewV2(
                contractVersion = "grocery-intent-v2", requiresReview = true,
                instruction = instruction, sourceItemCount = 1,
                readyRows = listOf(row), blockedRows = emptyList(),
            ).prepareForReview()
            assertTrue(instruction, prepared.items.isEmpty())
            val gate = GroceryIntentReviewGate()
            gate.prepare(prepared.unresolvedText, prepared.excludedText)
            gate.acknowledge(true)
            assertTrue(instruction, prepared.unresolvedText.isNotEmpty())
            assertTrue(instruction, !gate.canApply())
        }
    }

    @Test fun unownedKeepPropertyAfterOrBetweenItemsCannotBeHiddenOrAcknowledgedAway() {
        val cases = listOf(
            "one nail polish; keep it clear" to listOf("one nail polish"),
            "one nail polish; keep it clear; one lip gloss" to listOf("one nail polish", "one lip gloss"),
        )
        for ((instruction, sources) in cases) {
            val primaries = sources.map { spanOf(instruction, it) }
            val context = neutralGroceryIntentContextSpans(instruction, primaries)
            assertTrue(instruction, context.none {
                instruction.substring(it.startUtf16, it.endUtf16).contains("keep it clear", ignoreCase = true)
            })
            val rows = sources.mapIndexed { index, source ->
                GroceryIntentReviewV2ReadyRow(
                    rowIndex = index,
                    item = GroceryIntentReviewV2Item(
                        name = source.removePrefix("one "), quantity = BigDecimal.ONE, quantityUnit = "count",
                        packValue = null, packUnit = "unspecified", packaging = null,
                        required = emptyList(), excluded = emptyList(), sourceText = source,
                        supportingText = emptyList(), needsClarification = false,
                        quantityText = "one", packText = null,
                    ),
                    evidence = GroceryIntentReviewV2Evidence(GroceryIntentReviewV2Quote(
                        source, primaries[index].startUtf16, primaries[index].endUtf16,
                    ), emptyList()),
                    quantityOrigin = "stated", amountRoleStatus = "unresolved",
                )
            }
            val prepared = GroceryIntentReviewV2(
                contractVersion = "grocery-intent-v2", requiresReview = true,
                instruction = instruction, sourceItemCount = rows.size,
                readyRows = rows, blockedRows = emptyList(),
            ).prepareForReview()
            assertTrue(instruction, prepared.items.isEmpty())
            assertTrue(instruction, prepared.unresolvedText.isNotEmpty())
            val gate = GroceryIntentReviewGate()
            gate.prepare(prepared.unresolvedText, prepared.excludedText)
            gate.acknowledge(true)
            assertTrue(instruction, !gate.canApply())
        }
    }

    @Test fun keepInsideExactOwnedProductIdentityIsNotTreatedAsAnUnclaimedEdit() {
        val source = "one Keep Clear nail polish"
        val primary = spanOf(source, source)
        val row = GroceryIntentReviewV2ReadyRow(
            rowIndex = 0,
            item = GroceryIntentReviewV2Item(
                name = "Keep Clear nail polish", quantity = BigDecimal.ONE, quantityUnit = "count",
                packValue = null, packUnit = "unspecified", packaging = null,
                required = emptyList(), excluded = emptyList(), sourceText = source,
                supportingText = emptyList(), needsClarification = false,
                quantityText = "one", packText = null,
            ),
            evidence = GroceryIntentReviewV2Evidence(GroceryIntentReviewV2Quote(
                source, primary.startUtf16, primary.endUtf16,
            ), emptyList()),
            quantityOrigin = "stated", amountRoleStatus = "unresolved",
        )
        val prepared = GroceryIntentReviewV2(
            contractVersion = "grocery-intent-v2", requiresReview = true,
            instruction = source, sourceItemCount = 1,
            readyRows = listOf(row), blockedRows = emptyList(),
        ).prepareForReview()
        assertEquals(listOf(source), prepared.items.map { it.rawText })
        assertEquals(Quantity.Count(1), prepared.items.single().quantity)
    }

    @Test fun leadingVocativeIsNeutralOnlyBesideAnAdjacentBoundRequest() {
        val greetings = listOf(
            "Arey suno", "Arey suniye", "Arey yaar", "Arre suno", "Orey",
            "Suno ji", "Sun na", "Suniye", "Yaar", "Didi",
        )
        for (greeting in greetings) for (request in listOf("2 milk, 1 rice", "please get 2 milk")) {
            val instruction = "$greeting, $request"
            val quotes = if (request == "2 milk, 1 rice") listOf("2 milk", "1 rice") else listOf("2 milk")
            val primaries = quotes.map { spanOf(instruction, it) }
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            assertTrue("leading greeting must be neutral: $instruction", spans.any {
                it.startUtf16 == 0 && it.endUtf16 >= greeting.length + 1
            })
            assertTrue("greeting context must not overlap a primary: $instruction", spans.none { span ->
                primaries.any { span.startUtf16 < it.endUtf16 && it.startUtf16 < span.endUtf16 }
            })
            assertTrue("request primary remains present: $instruction", quotes.all { quote ->
                instruction.substring(spans.firstOrNull { it.startUtf16 == 0 }?.endUtf16 ?: 0).contains(quote)
            })
        }
    }

    @Test fun leadingVocativeCannotHideUnknownQualifiersAmountsOrMidListText() {
        val cases = listOf(
            Triple("Didi: milk", "milk", "Didi"),
            Triple("Didi milk", "milk", "Didi"),
            Triple("Didi, organic milk", "milk", "organic"),
            Triple("Didi, 3 milk", "milk", "3"),
            Triple("Didi, no sugar; milk", "milk", "no sugar"),
            Triple("one rice, Didi, please get milk", "milk", "one rice, Didi"),
        )
        for ((instruction, quote, preserved) in cases) {
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(spanOf(instruction, quote)))
            assertTrue("vocative must remain visible: $instruction", spans.none { it.startUtf16 == 0 })
            assertTrue("vocative text must not be covered: $instruction", spans.none {
                val position = instruction.indexOf("Didi")
                it.startUtf16 < position + 4 && position < it.endUtf16
            })
            val preservedSpan = spanOf(instruction, preserved)
            assertTrue("qualifier or earlier item must remain visible: $instruction", spans.none {
                it.startUtf16 < preservedSpan.endUtf16 && preservedSpan.startUtf16 < it.endUtf16
            })
        }
    }

    @Test fun leadingVocativeRejectsOwnedPrimariesMalformedRangesAndTooManyPrimaries() {
        val instruction = "Didi, milk"
        val didi = spanOf(instruction, "Didi")
        val milk = spanOf(instruction, "milk")
        assertTrue(neutralGroceryIntentContextSpans(instruction, listOf(didi, milk)).none { it.startUtf16 == 0 })

        val valid = milk
        val invalid = listOf(
            emptyList(),
            listOf(GroceryIntentCoverageSpan(-1, valid.endUtf16)),
            listOf(GroceryIntentCoverageSpan(valid.startUtf16, instruction.length + 1)),
            listOf(valid, valid),
            listOf(valid, GroceryIntentCoverageSpan(valid.startUtf16 + 1, valid.endUtf16)),
            List(51) { valid },
        )
        invalid.forEach { primaries ->
            assertTrue("invalid primary ranges cannot authorize greeting: $primaries",
                neutralGroceryIntentContextSpans(instruction, primaries).none { it.startUtf16 == 0 })
        }
    }

    @Test fun leadingVocativeRequiresOriginalStartAndAsciiHorizontalSpacing() {
        listOf(
            "Didi:\tplease get milk", "Didi,\nplease get milk", "Didi,\u00a0please get milk",
            "\nDidi, please get milk", "one milk, Didi, please get rice",
        ).forEach { instruction ->
            val quote = if (instruction.contains("milk")) "milk" else "rice"
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(spanOf(instruction, quote)))
            assertTrue("vocative requires a closed initial comma prefix: $instruction", spans.none { it.startUtf16 == 0 })
        }
    }

    @Test fun leadingVocativeAcceptsCaseAndHorizontalTabVariantsWithinThePrefixLimit() {
        val instruction = "aReY\tSuNo \t,\t2 milk"
        val primary = spanOf(instruction, "2 milk")
        val spans = neutralGroceryIntentContextSpans(instruction, listOf(primary))
        assertTrue(spans.any { it.startUtf16 == 0 && it.endUtf16 == instruction.indexOf(',') + 1 })
        assertTrue(spans.none { it.startUtf16 < primary.endUtf16 && primary.startUtf16 < it.endUtf16 })

        val withinLimit = "Didi," + " ".repeat(175) + "milk"
        val milk = spanOf(withinLimit, "milk")
        assertTrue(neutralGroceryIntentContextSpans(withinLimit, listOf(milk)).any { it.startUtf16 == 0 })
        val beyondLimit = "Didi," + " ".repeat(176) + "milk"
        val beyondMilk = spanOf(beyondLimit, "milk")
        assertTrue(neutralGroceryIntentContextSpans(beyondLimit, listOf(beyondMilk)).none { it.startUtf16 == 0 })
    }

    @Test fun leadingVocativePreparationPreservesQuantityAndHoldsUnclaimedBrandOrDiet() {
        val instruction = "Arey suno, 2 milk"
        val primary = spanOf(instruction, "2 milk")
        val row = GroceryIntentReviewV2ReadyRow(
            rowIndex = 0,
            item = GroceryIntentReviewV2Item(
                name = "milk", quantity = BigDecimal.valueOf(2), quantityUnit = "count",
                packValue = null, packUnit = "unspecified", packaging = null,
                required = emptyList(), excluded = emptyList(), sourceText = "2 milk",
                supportingText = emptyList(), needsClarification = false,
                quantityText = "2", packText = null,
            ),
            evidence = GroceryIntentReviewV2Evidence(GroceryIntentReviewV2Quote(
                "2 milk", primary.startUtf16, primary.endUtf16,
            ), emptyList()),
            quantityOrigin = "stated", amountRoleStatus = "unresolved",
        )
        val prepared = GroceryIntentReviewV2(
            contractVersion = "grocery-intent-v2", requiresReview = true,
            instruction = instruction, sourceItemCount = 1,
            readyRows = listOf(row), blockedRows = emptyList(),
        ).prepareForReview()
        assertEquals(listOf("2 milk"), prepared.items.map { it.rawText })
        assertEquals(Quantity.Count(2), prepared.items.single().quantity)

        listOf("Didi, BrandA milk", "Didi, no sugar; milk").forEach { unsafe ->
            val milk = spanOf(unsafe, "milk")
            val heldRow = row.copy(
                item = row.item.copy(name = "milk", quantity = null, quantityUnit = "unspecified",
                    sourceText = "milk", quantityText = null),
                evidence = GroceryIntentReviewV2Evidence(GroceryIntentReviewV2Quote(
                    "milk", milk.startUtf16, milk.endUtf16,
                ), emptyList()),
                quantityOrigin = "not_stated", amountRoleStatus = "not_stated",
            )
            val held = GroceryIntentReviewV2(
                contractVersion = "grocery-intent-v2", requiresReview = true,
                instruction = unsafe, sourceItemCount = 1,
                readyRows = listOf(heldRow), blockedRows = emptyList(),
            ).prepareForReview()
            val unknown = if (unsafe.contains("BrandA")) "BrandA" else "no sugar"
            assertTrue("unclaimed qualifier must remain visible: $unsafe",
                held.unresolvedText.any { it.contains(unknown, ignoreCase = true) })
            if (unknown == "no sugar") {
                assertTrue("unclaimed diet restriction blocks the row: $unsafe", held.items.isEmpty())
            }
        }
    }

    @Test fun originalListIntroductionsComposeOverExactBoundItems() {
        val intros = listOf(
            "Suno, ghar ke liye ye sab le aana:",
            "Aaj bazaar se zara ye cheezein chahiye:",
            "Meri list note kar lo, please:",
            "I need these things from the shop today:",
            "Please note down a few household basics for me:",
            "Can you add these exactly as listed:",
            "Ghar ke liye ye items chahiye, note kar lo:",
            "Ye saman lena hai, please add it:",
            "List mein ye sab add kar dena please:",
            "Can you note these down for me:",
            "I need these groceries today:",
            "For the shopping run, please note:",
        )
        intros.forEach { intro -> assertOriginalListIntroductionCoverage(intro) }
    }

    @Test fun compositionalListIntroductionVariantsKeepOriginalBoundaries() {
        listOf(
            "Suno, please note my grocery list:",
            "Please write down these household items:",
            "Could you add these exactly as listed:",
            "Ghar ke liye ye saman note kar lo:",
            "List mein ye cheezein daal dena please:",
            "For today's shopping, please note:",
        ).forEach { intro -> assertOriginalListIntroductionCoverage(intro) }
    }

    @Test fun temporalListIntroductionsKeepExactFulfillmentQuotes() {
        val cases = listOf(
            "Aaj bazaar se zara ye cheezein chahiye:" to "Aaj bazaar se zara ye cheezein chahiye:",
            "I need these things from the shop today:" to "I need these things from the shop today:",
            "I need these groceries today:" to "I need these groceries today:",
        )
        cases.forEach { (intro, expected) ->
            val instruction = "$intro one packet rice; two eggs"
            val primaries = listOf(spanOf(instruction, "one packet rice"), spanOf(instruction, "two eggs"))
            val notes = deriveConstraintsForSpans(instruction, primaries)
            assertTrue("exact temporal fulfillment quote: $intro", notes.any {
                it.kind == "fulfillment" && it.source.text == expected &&
                    instruction.substring(it.source.startUtf16, it.source.endUtf16) == expected
            })
        }
    }

    @Test fun boundedEnglishShoppingPeriodsKeepExactFulfillmentAndBothItems() {
        listOf(
            "For this week's shopping, get the following:",
            "For next week's shopping, please note:",
            "For this month's shopping, write down the following:",
            "For next month's shopping, note the following:",
            "For today's shopping, get the following:",
            "For tomorrow's shopping, note:",
        ).forEach { intro ->
            val instruction = "$intro one packet rice; two eggs"
            val primaries = listOf(spanOf(instruction, "one packet rice"), spanOf(instruction, "two eggs"))
            val constraints = deriveConstraintsForSpans(instruction, primaries)
            val response = GroceryIntentReviewV2(
                contractVersion = "grocery-intent-v2", requiresReview = true,
                instruction = instruction, sourceItemCount = 2,
                readyRows = listOf(
                    temporalReadyRow(instruction, 0, "one packet rice", "rice", "1", "one").let { row ->
                        row.copy(item = row.item.copy(quantityUnit = "pack", packaging = "packet"))
                    },
                    temporalReadyRow(instruction, 1, "two eggs", "eggs", "2", "two"),
                ),
                blockedRows = emptyList(), constraints = constraints,
            ).prepareForReview()
            assertEquals(intro, listOf("one packet rice", "two eggs"), response.items.map { it.rawText })
            assertTrue("exact fulfillment quote: $intro", response.fulfillmentConstraints.contains(intro))
            assertTrue(response.unresolvedText.isEmpty() && response.excludedText.isEmpty())
        }
    }

    @Test fun boundedEnglishShoppingPeriodDoesNotSwallowUnprovedOrLookalikeText() {
        val cases = listOf(
            "For this week's shopping, get sugar-free groceries:" to "sugar-free",
            "For next month's shopping, get BrandA groceries:" to "BrandA",
            "For this week's shopping, get 2 items:" to "2 items",
            "For this week's shopping, get the following if available:" to "if available",
            "For this week's shopping, get the following tomorrow:" to "tomorrow",
            "For last week's shopping, get the following:" to "last week",
            "For previous month's shopping, get the following:" to "previous month",
            "For this week's shopping, get chocolate and the following:" to "chocolate",
            "For this week’s shopping, get the following:" to "week’s",
            "For this week shopping, get the following:" to "week shopping",
        )
        cases.forEach { (intro, marker) ->
            val instruction = "$intro one packet rice; two eggs"
            val primaries = listOf(spanOf(instruction, "one packet rice"), spanOf(instruction, "two eggs"))
            val constraints = deriveConstraintsForSpans(instruction, primaries)
            val response = GroceryIntentReviewV2(
                contractVersion = "grocery-intent-v2", requiresReview = true,
                instruction = instruction, sourceItemCount = 2,
                readyRows = listOf(
                    temporalReadyRow(instruction, 0, "one packet rice", "rice", "1", "one").let { row ->
                        row.copy(item = row.item.copy(quantityUnit = "pack", packaging = "packet"))
                    },
                    temporalReadyRow(instruction, 1, "two eggs", "eggs", "2", "two"),
                ),
                blockedRows = emptyList(), constraints = constraints,
            ).prepareForReview()
            assertTrue("unproved period frame was treated as a fulfillment note: $intro",
                constraints.none { it.kind == "fulfillment" && it.source.text == intro })
            assertTrue("unproved marker disappeared: $intro",
                response.unresolvedText.any { it.contains(marker, ignoreCase = true) } ||
                    response.excludedText.any { it.contains(marker, ignoreCase = true) } || response.items.isEmpty())
        }
    }

    @Test fun hindiTimingListReceiptsPreserveBreadAndEggRows() {
        listOf("aaj", "aaj subah", "aaj shaam", "kal", "kal subah", "kal shaam", "subah", "shaam")
            .forEach { timing ->
                val intro = "Ghar ke liye ye sab le aana $timing:"
                val instruction = "$intro one bread; two eggs"
                val primaries = listOf(spanOf(instruction, "one bread"), spanOf(instruction, "two eggs"))
                val constraints = deriveConstraintsForSpans(instruction, primaries)
                val response = GroceryIntentReviewV2(
                    contractVersion = "grocery-intent-v2", requiresReview = true,
                    instruction = instruction, sourceItemCount = 2,
                    readyRows = listOf(
                        temporalReadyRow(instruction, 0, "one bread", "bread", "1", "one"),
                        temporalReadyRow(instruction, 1, "two eggs", "eggs", "2", "two"),
                    ),
                    blockedRows = emptyList(), constraints = constraints,
                ).prepareForReview()
                assertEquals(timing, listOf("one bread", "two eggs"), response.items.map { it.rawText })
                assertTrue("receipt is source-bound and survives preparation: $timing",
                    response.fulfillmentConstraints.contains(intro))
                assertTrue(response.unresolvedText.isEmpty() && response.excludedText.isEmpty())
            }
    }

    @Test fun timingReceiptDoesNotAbsorbSharedProductOrDietPostfix() {
        val intro = "Ghar ke liye ye sab le aana aaj:"
        listOf("sab BrandA", "no sugar").forEach { suffix ->
            val instruction = "$intro one bread; two eggs; $suffix"
            val primaries = listOf(spanOf(instruction, "one bread"), spanOf(instruction, "two eggs"))
            val constraints = deriveConstraintsForSpans(instruction, primaries)
            val prepared = GroceryIntentReviewV2(
                contractVersion = "grocery-intent-v2", requiresReview = true,
                instruction = instruction, sourceItemCount = 2,
                readyRows = listOf(
                    temporalReadyRow(instruction, 0, "one bread", "bread", "1", "one"),
                    temporalReadyRow(instruction, 1, "two eggs", "eggs", "2", "two"),
                ),
                blockedRows = emptyList(), constraints = constraints,
            ).prepareForReview()
            assertTrue("trailing fact cannot extend the receipt: $suffix", constraints.none {
                it.source.text.contains(suffix, ignoreCase = true)
            })
            assertTrue("trailing shared fact remains visible or rows are held: $suffix",
                prepared.unresolvedText.any { it.contains(suffix, ignoreCase = true) } || prepared.items.isEmpty())
            if (suffix == "no sugar") assertTrue(prepared.items.isEmpty())
        }
    }

    @Test fun listIntroductionsDoNotSwallowUnprovedObligations() {
        val cases = listOf(
            "Please add milk," to "milk",
            "Ghar ke liye ration," to "ration",
            "Please get sabzi," to "sabzi",
            "Gluten-free," to "Gluten-free",
            "Sugar-free," to "Sugar-free",
            "Allergy concern," to "Allergy concern",
            "Budget under 100," to "Budget under 100",
            "tomorrow morning," to "tomorrow morning",
            "two each," to "two each",
            "only if available," to "only if available",
            "Actually, replace rice with bread," to "replace rice with bread",
            "Exclude eggs," to "Exclude eggs",
            "Same as last time," to "Same as last time",
            "usual shop," to "usual shop",
        )
        cases.forEach { (intro, fact) ->
            val instruction = "$intro one packet rice; two eggs"
            val primaries = listOf(spanOf(instruction, "one packet rice"), spanOf(instruction, "two eggs"))
            val neutral = neutralGroceryIntentContextSpans(instruction, primaries)
            val constraints = deriveConstraintsForSpans(instruction, primaries)
            val ranges = neutral + constraints.map {
                GroceryIntentCoverageSpan(it.source.startUtf16, it.source.endUtf16)
            }
            assertTrue("unproved prefix must remain uncovered: $intro", ranges.none {
                it.startUtf16 == 0 && it.endUtf16 >= primaries.first().startUtf16
            })
            val factSpan = spanOf(instruction, fact)
            assertTrue("fact must not be hidden in neutral coverage: $fact", neutral.none {
                it.startUtf16 <= factSpan.startUtf16 && it.endUtf16 >= factSpan.endUtf16
            })
        }
    }

    @Test fun composedIntroductionRejectsInvalidPrimariesAndOmittedItems() {
        val intro = "Can you add these exactly as listed:"
        val instruction = "$intro one packet rice; two eggs"
        val rice = spanOf(instruction, "one packet rice")
        val eggs = spanOf(instruction, "two eggs")
        val invalid = listOf(
            emptyList(),
            listOf(rice, spanOf(instruction, "packet rice"), eggs),
            listOf(eggs),
        )
        invalid.forEach { primaries ->
            assertTrue(neutralGroceryIntentContextSpans(instruction, primaries).none { it.startUtf16 == 0 })
            assertTrue(deriveConstraintsForSpans(instruction, primaries).isEmpty())
        }
        assertOriginalListIntroductionCoverage(intro)
        val reversedNeutral = neutralGroceryIntentContextSpans(instruction, listOf(eggs, rice))
        assertTrue(reversedNeutral.any { it.startUtf16 == 0 && it.endUtf16 >= rice.startUtf16 })

        val omitted = "$intro chocolate; one packet rice; two eggs"
        val omittedPrimaries = listOf(spanOf(omitted, "one packet rice"), spanOf(omitted, "two eggs"))
        val neutral = neutralGroceryIntentContextSpans(omitted, omittedPrimaries)
        val constraints = deriveConstraintsForSpans(omitted, omittedPrimaries)
        assertTrue((neutral + constraints.map {
            GroceryIntentCoverageSpan(it.source.startUtf16, it.source.endUtf16)
        }).none { it.startUtf16 == 0 && it.endUtf16 >= omittedPrimaries.first().startUtf16 })
    }

    @Test fun listIntroductionDoesNotReconstructControlOrBoundaryPrefixes() {
        listOf(
            "😀 Can you add these exactly as listed: ",
            "\u202eCan you add these exactly as listed: ",
            "Can you add these\nexactly as listed: ",
            "Can you add these\u00a0exactly as listed: ",
        ).forEach { prefix ->
            val instruction = "${prefix}one packet rice; two eggs"
            val primaries = listOf(spanOf(instruction, "one packet rice"), spanOf(instruction, "two eggs"))
            val neutral = neutralGroceryIntentContextSpans(instruction, primaries)
            val constraints = deriveConstraintsForSpans(instruction, primaries)
            val ranges = neutral + constraints.map {
                GroceryIntentCoverageSpan(it.source.startUtf16, it.source.endUtf16)
            }
            assertTrue("invalid prefix cannot be reconstructed: $prefix", ranges.none {
                it.startUtf16 == 0 && it.endUtf16 >= primaries.first().startUtf16
            })
        }
    }

    @Test fun completeInitialEditorialRequestEnvelopesOwnOnlyTheExactPrefix() {
        val prefixes = listOf(
            "Please note ", "Please note down ", "Please note these items ",
            "Please write the following items down for us: ", "Jot these down for me: ",
            "Put down ", "Include ", "Zara likh lo: ", "Please mere liye likh lijiye: ",
            "Bas hamare liye likh lena: ", "Mere liye likh do: ",
            "Grocery list bana do: ", "Shopping list bana lijiye: ",
            "Note bana lo: ", "List mein likh lo: ", "List mein likh dena: ",
            "Pantry check—please include ", "Kitchen inventory: jot these down for me: ",
            "Household stock check; write these down: ",
        )
        prefixes.forEach { prefix ->
            val instruction = prefix + "one milk, two rice"
            val primaries = listOf(spanOf(instruction, "one milk"), spanOf(instruction, "two rice"))
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            for (offset in 0 until primaries.first().startUtf16) {
                if (!instruction[offset].isWhitespace()) {
                    assertTrue("complete request envelope must cover prefix offset $offset: $instruction",
                        spans.any { it.startUtf16 <= offset && offset < it.endUtf16 })
                }
            }
            assertTrue("request envelope cannot overlap primary quotes: $instruction", spans.none { context ->
                primaries.any { source -> context.startUtf16 < source.endUtf16 && source.startUtf16 < context.endUtf16 }
            })
        }
    }

    @Test fun editorialRequestEnvelopesDoNotSwallowObligationsOrNonAsciiSpacing() {
        val unsafePrefixes = listOf(
            "Please note bread, ", "Please note no sugar: ", "Please note BrandA: ",
            "Please note if available: ", "Please note for tomorrow: ", "Please note 2 items: ",
            "Please note like last time: ", "Please bread note: ",
            "Please note, add rice, then ", "Aaj ki list mein ", "For today's restock, ",
            "Please note\u00a0", "Please note\u000b", "unknown please include ",
        )
        unsafePrefixes.forEach { prefix ->
            val instruction = prefix + "one milk, two rice"
            val primaries = listOf(spanOf(instruction, "one milk"), spanOf(instruction, "two rice"))
            assertTrue("unsafe prefix must remain visible: $instruction",
                neutralGroceryIntentContextSpans(instruction, primaries).none { it.startUtf16 == 0 })
        }
    }

    @Test fun editorialRequestEnvelopeRequiresCompleteOriginalPrimaryOwnership() {
        val instruction = "Please note these items for me: one milk, two rice"
        val milk = spanOf(instruction, "one milk")
        val rice = spanOf(instruction, "two rice")
        val invalid = listOf(
            emptyList(),
            listOf(GroceryIntentCoverageSpan(instruction.indexOf("milk"), milk.endUtf16), rice),
            listOf(milk, milk, rice),
            listOf(milk, GroceryIntentCoverageSpan(rice.startUtf16, instruction.length + 1)),
        )
        invalid.forEach { primaries ->
            assertTrue("incomplete/cropped/duplicate/out-of-range primaries cannot own prefix: $primaries",
                neutralGroceryIntentContextSpans(instruction, primaries).none { it.startUtf16 == 0 })
        }
        val firstOnly = neutralGroceryIntentContextSpans(instruction, listOf(milk))
        assertTrue("a locally proved first-item prefix may remain owned", firstOnly.any { it.startUtf16 == 0 })
        assertTrue("local prefix cannot cover the omitted later product", firstOnly.none {
            it.startUtf16 < rice.endUtf16 && rice.startUtf16 < it.endUtf16
        })
    }

    @Test fun closedShoppingPeriodSuffixOwnsOnlyTheCompleteFinalSuffix() {
        listOf(" for the week", " for this week.", " for the month!", " for this month?", "   for this week. ")
            .forEach { suffix ->
                val instruction = "1 milk, 2 eggs$suffix"
                val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 eggs"))
                val expected = GroceryIntentCoverageSpan(primaries.last().endUtf16, instruction.length)
                val spans = neutralGroceryIntentContextSpans(instruction, primaries)
                assertTrue("closed period suffix is owned at the last source boundary: $instruction", expected in spans)
                assertTrue("period suffix cannot overlap item evidence", spans.none { context ->
                    primaries.any { source -> context.startUtf16 < source.endUtf16 && source.startUtf16 < context.endUtf16 }
                })
            }
    }

    @Test fun shoppingPeriodSuffixCannotSwallowAdditionalObligationsOrUnownedGaps() {
        val unsafeSuffixes = listOf(
            " for next week", " for 2 weeks", " for the week and bread", " for the week, no sugar",
            " for the week, actually 3 eggs", " for the week by Friday", " for this month if available",
        )
        unsafeSuffixes.forEach { suffix ->
            val instruction = "1 milk, 2 eggs$suffix"
            val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 eggs"))
            assertTrue("open or qualified suffix must remain visible: $instruction",
                neutralGroceryIntentContextSpans(instruction, primaries).none {
                    it.startUtf16 == primaries.last().endUtf16 && it.endUtf16 == instruction.length
                })
        }

        listOf("1 milk, unknown followed by 2 rice", "1 milk followed by add bread 2 rice").forEach { instruction ->
            val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 rice"))
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            assertTrue("intervening unowned text cannot be skipped: $instruction", spans.none {
                it.startUtf16 <= primaries.first().endUtf16 && it.endUtf16 >= primaries.last().startUtf16
            })
        }
    }

    @Test fun followedByIsOwnedOnlyAsACompleteOrderedInterPrimaryTransition() {
        listOf(" followed by ", "; followed by ").forEach { gap ->
            val instruction = "1 milk${gap}2 rice"
            val primaries = listOf(spanOf(instruction, "1 milk"), spanOf(instruction, "2 rice"))
            val expected = GroceryIntentCoverageSpan(primaries.first().endUtf16, primaries.last().startUtf16)
            val spans = neutralGroceryIntentContextSpans(instruction, primaries)
            for (offset in expected.startUtf16 until expected.endUtf16) {
                if (instruction[offset].isLetter()) {
                    assertTrue("complete followed-by wording is owned: $instruction", spans.any {
                        it.startUtf16 <= offset && offset < it.endUtf16
                    })
                }
            }
            assertTrue("transition cannot overlap primaries", spans.none { context ->
                primaries.any { source -> context.startUtf16 < source.endUtf16 && source.startUtf16 < context.endUtf16 }
            })

            val reversed = neutralGroceryIntentContextSpans(instruction, primaries.reversed())
            for (offset in expected.startUtf16 until expected.endUtf16) {
                if (instruction[offset].isLetter()) {
                    assertTrue("valid source spans may be supplied in reverse order", reversed.any {
                        it.startUtf16 <= offset && offset < it.endUtf16
                    })
                }
            }

            val overlapping = listOf(primaries.first(),
                GroceryIntentCoverageSpan(primaries.first().startUtf16 + 1, primaries.first().endUtf16), primaries.last())
            val invalid = neutralGroceryIntentContextSpans(instruction, overlapping)
            assertTrue("overlapping source spans cannot authorize transition", invalid.none {
                it.startUtf16 <= expected.startUtf16 && it.endUtf16 >= expected.endUtf16
            })
        }
    }

    @Test fun exactTerminalAsWellTooAndBhiSuffixIsOwnedOnlyAfterLastPrimary() {
        listOf(" as well", " too.", "\tbHi! ", " AS WELL?\t").forEach { suffix ->
            val instruction = "🛒 1 milk$suffix"
            val primary = spanOf(instruction, "1 milk")
            val expected = GroceryIntentCoverageSpan(primary.endUtf16, instruction.length)
            val spans = neutralGroceryIntentContextSpans(instruction, listOf(primary))
            assertTrue("complete terminal additive suffix should be owned: $instruction", expected in spans)
            assertTrue("terminal suffix ownership cannot overlap the primary", spans.none {
                it.startUtf16 < primary.endUtf16 && primary.startUtf16 < it.endUtf16
            })
        }

        val unsupported = listOf(
            " as well as one milk", " too sweet", " bhi nahi", "as well", " too and bread",
            " two eggs too", " if available too", " tomorrow too", "\u00a0too", " 𝘁oo",
            " too\n", " too\u000b", " too ",
        )
        unsupported.forEach { suffix ->
            val instruction = "1 milk$suffix"
            val primary = spanOf(instruction, "1 milk")
            assertTrue("extended, qualified, or non-ASCII suffix must remain uncovered: $instruction",
                neutralGroceryIntentContextSpans(instruction, listOf(primary)).none {
                    it.startUtf16 == primary.endUtf16 && it.endUtf16 == instruction.length
                })
        }

        assertTrue("suffix-shaped text inside a primary is not separately consumed",
            neutralGroceryIntentContextSpans("1 milk too", listOf(spanOf("1 milk too", "1 milk too"))).isEmpty())
        assertTrue("suffix cannot be owned without a primary",
            neutralGroceryIntentContextSpans("1 milk too").isEmpty())
        assertTrue("overlapping primaries cannot authorize terminal suffix ownership",
            neutralGroceryIntentContextSpans("1 milk too", listOf(
                spanOf("1 milk too", "1 milk"), GroceryIntentCoverageSpan(1, 6),
            )).none { it.endUtf16 == "1 milk too".length })
        assertTrue("out-of-bounds primaries cannot authorize terminal suffix ownership",
            neutralGroceryIntentContextSpans("1 milk too", listOf(GroceryIntentCoverageSpan(0, 50))).isEmpty())
        val overLimit = "1 milk" + " ".repeat(180) + "too"
        val overLimitPrimary = spanOf(overLimit, "1 milk")
        assertTrue("overlong terminal suffix must remain uncovered",
            neutralGroceryIntentContextSpans(overLimit, listOf(overLimitPrimary)).none {
                it.startUtf16 == overLimitPrimary.endUtf16 && it.endUtf16 == overLimit.length
            })
    }

    @Test fun terminalAsWellTooAndBhiSuffixPreservesPreparedRowsAndCounts() {
        listOf("as well", "too", "bhi").forEach { ending ->
            val instruction = "one rice; two eggs $ending"
            fun readyRow(index: Int, source: String, name: String, quantity: String, quantityText: String) =
                GroceryIntentReviewV2ReadyRow(
                    rowIndex = index,
                    item = GroceryIntentReviewV2Item(
                        name = name, quantity = BigDecimal(quantity), quantityUnit = "count",
                        packValue = null, packUnit = "unspecified", packaging = null,
                        required = emptyList(), excluded = emptyList(), sourceText = source,
                        supportingText = emptyList(), needsClarification = false,
                        quantityText = quantityText, packText = null,
                    ),
                    evidence = GroceryIntentReviewV2Evidence(
                        primary = spanOf(instruction, source).let {
                            GroceryIntentReviewV2Quote(source, it.startUtf16, it.endUtf16)
                        },
                        supporting = emptyList(),
                    ),
                    quantityOrigin = "stated", amountRoleStatus = "matched",
                )
            val prepared = GroceryIntentReviewV2(
                contractVersion = "grocery-intent-v2", requiresReview = true, instruction = instruction,
                sourceItemCount = 2,
                readyRows = listOf(
                    readyRow(0, "one rice", "rice", "1", "one"),
                    readyRow(1, "two eggs", "eggs", "2", "two"),
                ),
                blockedRows = emptyList(),
            ).prepareForReview()

            assertEquals("ending=$ending", listOf(Quantity.Count(1), Quantity.Count(2)),
                prepared.items.map { it.quantity })
            assertEquals("ending=$ending", listOf("rice", "eggs"), prepared.items.map { it.query })
            assertEquals("ending=$ending", listOf("one rice", "two eggs"), prepared.items.map { it.rawText })
            assertTrue("ending=$ending unresolved=${prepared.unresolvedText}", prepared.unresolvedText.isEmpty())
            assertTrue("ending=$ending excluded=${prepared.excludedText}", prepared.excludedText.isEmpty())
        }
    }

    private fun assertOriginalListIntroductionCoverage(intro: String) {
        val instruction = "$intro one packet rice; two eggs"
        val primaries = listOf(spanOf(instruction, "one packet rice"), spanOf(instruction, "two eggs"))
        val neutral = neutralGroceryIntentContextSpans(instruction, primaries)
        val constraints = deriveConstraintsForSpans(instruction, primaries)
        val ranges = neutral + constraints.map {
            GroceryIntentCoverageSpan(it.source.startUtf16, it.source.endUtf16)
        }
        val firstStart = primaries.minOf { it.startUtf16 }
        for (offset in 0 until firstStart) {
            assertTrue("original prefix offset $offset is uncovered: $intro", instruction[offset].isWhitespace() || ranges.any {
                it.startUtf16 <= offset && offset < it.endUtf16
            })
        }
        assertTrue("intro should have neutral or retained fulfillment proof: $intro", neutral.isNotEmpty() || constraints.isNotEmpty())
        assertTrue("neither context nor fulfillment note may overlap products: $intro", ranges.none { range ->
            primaries.any { range.startUtf16 < it.endUtf16 && it.startUtf16 < range.endUtf16 }
        })

        fun readyRow(index: Int, quote: String, name: String, quantity: String, unit: String, quantityText: String) =
            GroceryIntentReviewV2ReadyRow(
                rowIndex = index,
                item = GroceryIntentReviewV2Item(
                    name = name, quantity = BigDecimal(quantity), quantityUnit = unit,
                    packValue = null, packUnit = "unspecified", packaging = if (name == "rice") "packet" else null,
                    required = emptyList(), excluded = emptyList(), sourceText = quote,
                    supportingText = emptyList(), needsClarification = false,
                    quantityText = quantityText, packText = null,
                ),
                evidence = GroceryIntentReviewV2Evidence(GroceryIntentReviewV2Quote(
                    quote, spanOf(instruction, quote).startUtf16, spanOf(instruction, quote).endUtf16,
                ), emptyList()),
                quantityOrigin = "stated", amountRoleStatus = "unresolved",
            )
        val prepared = GroceryIntentReviewV2(
            contractVersion = "grocery-intent-v2", requiresReview = true,
            instruction = instruction, sourceItemCount = 2,
            readyRows = listOf(
                readyRow(0, "one packet rice", "rice", "1", "pack", "one"),
                readyRow(1, "two eggs", "eggs", "2", "count", "two"),
            ),
            blockedRows = emptyList(),
            constraints = constraints,
        ).prepareForReview()
        assertEquals("both exact rows survive preparation: $intro", listOf("one packet rice", "two eggs"),
            prepared.items.map { it.rawText })
        assertTrue("no row should be blocked or unresolved: $intro",
            prepared.excludedText.isEmpty() && prepared.unresolvedText.isEmpty())
        assertEquals("source-bound fulfillment receipts survive preparation: $intro",
            constraints.filter { it.kind == "fulfillment" }.map { it.source.text },
            prepared.fulfillmentConstraints)
    }

    private fun temporalReadyRow(
        instruction: String,
        index: Int,
        quote: String,
        name: String,
        quantity: String,
        quantityText: String,
    ) = GroceryIntentReviewV2ReadyRow(
        rowIndex = index,
        item = GroceryIntentReviewV2Item(
            name = name, quantity = BigDecimal(quantity), quantityUnit = "count",
            packValue = null, packUnit = "unspecified", packaging = null,
            required = emptyList(), excluded = emptyList(), sourceText = quote,
            supportingText = emptyList(), needsClarification = false,
            quantityText = quantityText, packText = null,
        ),
        evidence = GroceryIntentReviewV2Evidence(GroceryIntentReviewV2Quote(
            quote, spanOf(instruction, quote).startUtf16, spanOf(instruction, quote).endUtf16,
        ), emptyList()),
        quantityOrigin = "stated", amountRoleStatus = "unresolved",
    )

    private fun deriveConstraintsForSpans(
        instruction: String,
        spans: List<GroceryIntentCoverageSpan>,
    ): List<GroceryIntentReviewV2Constraint> = deriveFulfillmentConstraints(instruction, spans.map {
        GroceryIntentReviewV2Quote(instruction.substring(it.startUtf16, it.endUtf16), it.startUtf16, it.endUtf16)
    })
}
