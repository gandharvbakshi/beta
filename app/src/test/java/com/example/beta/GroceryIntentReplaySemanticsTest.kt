package com.example.beta

import com.example.beta.automation.IntentCartQuantityMode
import com.example.beta.automation.IntentLocalAmount
import com.example.beta.automation.IntentQuantityCandidate
import com.example.beta.automation.IntentQuantityCatalogueCheck
import com.example.beta.automation.IntentQuantityOrigin
import com.example.beta.automation.IntentQuantityProvenance
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroceryIntentReplaySemanticsTest {
    @Test fun serializationFailureDoesNotEscapeOrChangeProcessingAndRemainsVisibleAfterLaterFailure() {
        var calls = 0
        val collector = GroceryIntentReplaySemantics(listOf("success", "later", "unvisited"), true) { _, _ ->
            calls++
            throw IllegalArgumentException("PRIVATE_SYNTHETIC_EXCEPTION_MESSAGE")
        }
        val console = ByteArrayOutputStream()
        val originalOut = System.out
        try {
            System.setOut(PrintStream(console))
            collector.prepared("success", preparation(ParsedItem("one juice", "juice")))
            collector.itemValidation("success", true)
            collector.prepared("later", preparation(ParsedItem("one juice", "juice")))
            collector.itemValidation("later", false)
            collector.failed("later")
            // Failed serialization is still an attempted capture; do not retry or replace it.
            collector.prepared("later", preparation(ParsedItem("different text", "different query")))
        } finally {
            System.setOut(originalOut)
        }
        assertEquals(2, calls)
        val actual = cases(collector)
        assertEquals(listOf("success", "later", "unvisited"), actual.map { str(it["case_id"]) })
        assertEquals(listOf("prepared", "post_preparation_rejected", "not_processed"), actual.map { str(it["status"]) })
        assertEquals(listOf("accepted", "rejected", "not_run"), actual.map { str(it["item_validation"]) })
        assertEquals(listOf("snapshot_error", "snapshot_error", "not_captured"), actual.map { str(it["snapshot_status"]) })
        assertTrue(actual.all { it["preparation_snapshot"] == JsonValue.Null })
        assertEquals(listOf("preparation_serialization_failed"), array(actual[0]["snapshot_errors"]).map(::str))
        assertEquals(listOf("preparation_serialization_failed", "duplicate_preparation_capture"),
            array(actual[1]["snapshot_errors"]).map(::str))
        assertFalse(collector.reportFieldJson().contains("PRIVATE_SYNTHETIC_EXCEPTION_MESSAGE"))
        assertEquals("", console.toString(Charsets.UTF_8.name()))
    }

    @Test fun duplicateCaptureKeepsFirstActualSnapshotAndFatalJvmErrorsAreNotHidden() {
        val collector = GroceryIntentReplaySemantics(listOf("duplicate"), true)
        collector.prepared("duplicate", preparation(ParsedItem("original synthetic", "original")))
        collector.prepared("duplicate", preparation(ParsedItem("replacement synthetic", "replacement")))
        collector.itemValidation("duplicate", true)
        val actual = cases(collector).single()
        assertEquals("prepared", str(actual["status"]))
        assertEquals("accepted", str(actual["item_validation"]))
        assertEquals("snapshot_error", str(actual["snapshot_status"]))
        assertEquals(listOf("duplicate_preparation_capture"), array(actual["snapshot_errors"]).map(::str))
        assertEquals("original synthetic", str(obj(array(obj(actual["preparation_snapshot"])["items"]).single())["rawText"]))
        val fatal = AssertionError("synthetic fatal")
        val fatalCollector = GroceryIntentReplaySemantics(listOf("fatal"), true) { _, _ -> throw fatal }
        var caught: AssertionError? = null
        try {
            fatalCollector.prepared("fatal", preparation(ParsedItem("synthetic", "synthetic")))
        } catch (error: AssertionError) {
            caught = error
        }
        assertTrue("Fatal errors must propagate", caught === fatal)
    }

    @Test fun recomputedDiagnosticSerializationFailureDoesNotChangePreparedOutcome() {
        val collector = GroceryIntentReplaySemantics(listOf("diagnostic"), true)
        collector.prepared("diagnostic", preparation(ParsedItem("one juice", "juice")))
        val throwingDiagnostics = object : AbstractList<GroceryIntentPropertyObligation>() {
            override val size = 1
            override fun get(index: Int): GroceryIntentPropertyObligation =
                throw IllegalStateException("PRIVATE_SYNTHETIC_DIAGNOSTIC_MESSAGE")
        }
        collector.propertyObligations("diagnostic", throwingDiagnostics)
        collector.itemValidation("diagnostic", true)
        val actual = cases(collector).single()
        assertEquals("prepared", str(actual["status"]))
        assertEquals("accepted", str(actual["item_validation"]))
        assertEquals("snapshot_error", str(actual["snapshot_status"]))
        assertEquals(listOf("property_diagnostics_serialization_failed"), array(actual["snapshot_errors"]).map(::str))
        assertEquals(1, array(obj(actual["preparation_snapshot"])["items"]).size)
        assertEquals(JsonValue.Null, obj(actual["recomputed_property_diagnostics"])["obligations"])
        assertFalse(collector.reportFieldJson().contains("PRIVATE_SYNTHETIC_DIAGNOSTIC_MESSAGE"))
    }

    @Test fun unicodeAndUnpairedUtf16SurrogatesRoundTripThroughArtifactEncoding() {
        val text = "पालक \uD83E\uDD6C unpaired-high:\uD800 unpaired-low:\uDC00"
        val collector = GroceryIntentReplaySemantics(listOf("unicode"), true)
        collector.prepared("unicode", preparation(ParsedItem(text, text)))
        val serialized = collector.reportFieldJson()
        assertTrue(serialized.contains("\\ud83e\\udd6c"))
        assertTrue(serialized.contains("\\ud800"))
        assertTrue(serialized.contains("\\udc00"))
        assertFalse(serialized.any { it.isSurrogate() })
        val encodedRoundTrip = serialized.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8)
        val report = obj(JsonParser("{\"total\":1$encodedRoundTrip}").parseStrict())
        val actual = obj(array(obj(report["preparation_snapshots"])["cases"]).single())
        val item = obj(array(obj(actual["preparation_snapshot"])["items"]).single())
        assertEquals(text, str(item["rawText"]))
        assertEquals(text, str(item["query"]))
    }

    @Test fun optInIsExactAndOptOutAddsNoPayloadOrRawConsoleOutput() {
        for (value in listOf(null, "", "false", "TRUE", " true ", "1")) {
            assertFalse(GroceryIntentReplaySemantics.enabled(value))
        }
        assertTrue(GroceryIntentReplaySemantics.enabled("true"))
        val console = ByteArrayOutputStream()
        val originalOut = System.out
        try {
            System.setOut(PrintStream(console))
            val disabled = GroceryIntentReplaySemantics(listOf("case"), enabled = false)
            disabled.prepared("case", preparation(ParsedItem("PRIVATE_SYNTHETIC_TEXT", "PRIVATE_SYNTHETIC_QUERY")))
            disabled.itemValidation("case", false)
            disabled.failed("case")
            assertEquals("", disabled.reportFieldJson())
            assertEquals(setOf("total"), obj(JsonParser("{\"total\":1${disabled.reportFieldJson()}}").parseStrict()).keys)
            val enabled = GroceryIntentReplaySemantics(listOf("case"), enabled = true)
            enabled.prepared("case", preparation(ParsedItem("PRIVATE_SYNTHETIC_TEXT", "PRIVATE_SYNTHETIC_QUERY")))
            assertTrue(enabled.reportFieldJson().contains("PRIVATE_SYNTHETIC_TEXT"))
        } finally {
            System.setOut(originalOut)
        }
        assertEquals("Serializer must never print the private snapshot", "", console.toString(Charsets.UTF_8.name()))
    }

    @Test fun everyCaseSurvivesRejectedBlockedEarlyReturnAndLaterFailureStates() {
        val ids = listOf("backend", "parse", "blocked", "validation", "later", "unvisited")
        val collector = GroceryIntentReplaySemantics(ids, enabled = true)
        collector.backendRejected("backend")
        collector.failed("parse")
        collector.prepared("blocked", GroceryIntentPreparation(emptyList(), listOf("unresolved synthetic clause")))
        collector.itemValidation("blocked", accepted = true)
        collector.prepared("validation", preparation(ParsedItem("21 synthetic", "synthetic", Quantity.Count(21))))
        val validation = swiggyMcpItemValidationMessage("", listOf(ParsedItem("21 synthetic", "synthetic", Quantity.Count(21))))
        assertTrue(validation != null)
        collector.itemValidation("validation", accepted = validation == null)
        collector.prepared("later", preparation(ParsedItem("one synthetic", "synthetic", Quantity.Count(1))))
        collector.failed("later")
        val cases = cases(collector)
        assertEquals(ids, cases.map { str(it["case_id"]) })
        assertEquals(listOf("backend_review_rejected", "dto_or_preparation_rejected", "prepared", "prepared",
            "post_preparation_rejected", "not_processed"), cases.map { str(it["status"]) })
        for (index in listOf(0, 1, 5)) {
            assertEquals(JsonValue.Null, cases[index]["preparation_snapshot"])
            assertEquals("not_run", str(cases[index]["item_validation"]))
        }
        assertTrue(array(obj(cases[2]["preparation_snapshot"])["items"]).isEmpty())
        assertEquals("rejected", str(cases[3]["item_validation"]))
        assertEquals(1, array(obj(cases[3]["preparation_snapshot"])["items"]).size)
        assertEquals(1, array(obj(cases[4]["preparation_snapshot"])["items"]).size)
        assertFalse(collector.reportFieldJson().contains("semantic_pass"))
    }

    @Test fun quantitiesNullableFieldsAndEnumsAreSerializedWithoutDefaultingOrConversion() {
        val quantities = listOf(Quantity.Count(2), Quantity.Weight(1250), Quantity.Volume(500), Quantity.Default)
        val origins = IntentQuantityOrigin.values().toList()
        val items = quantities.mapIndexed { index, quantity ->
            val mode = if (index == 0) IntentCartQuantityMode.INCREMENT else IntentCartQuantityMode.TARGET
            val proof = IntentQuantityProvenance(origin = origins[index], primaryText = "original-$index", rawText = "raw-$index",
                resolvedQuantity = quantity, local = null, query = "query-$index", strictMatchPhrase = null,
                retailPackCount = index == 0, logicalPieceCount = index == 1, cartQuantityMode = mode)
            ParsedItem("raw-$index", "query-$index", quantity, quantitySignal = if (index == 3) null else "signal-$index",
                retailPackCount = index == 0, logicalPieceCount = index == 1, requiresIntentQuantityProof = true,
                intentQuantityProvenance = proof, cartQuantityMode = mode)
        }
        val collector = GroceryIntentReplaySemantics(listOf("variants"), true)
        collector.prepared("variants", GroceryIntentPreparation(items, emptyList()))
        val serialized = array(obj(cases(collector).single()["preparation_snapshot"])["items"]).map(::obj)
        assertEquals(listOf("count", "grams", "ml", "default"), serialized.map { str(obj(it["quantity"])["kind"]) })
        assertEquals(listOf("2", "1250", "500"), serialized.take(3).map { (obj(it["quantity"])["value"] as JsonValue.Num).raw })
        assertEquals(JsonValue.Null, obj(serialized.last()["quantity"])["value"])
        assertEquals(JsonValue.Null, serialized.last()["quantitySignal"])
        assertEquals(listOf("INCREMENT", "TARGET", "TARGET", "TARGET"), serialized.map { str(it["cartQuantityMode"]) })
        assertEquals(origins.take(quantities.size).map { it.name },
            serialized.map { str(obj(it["intentQuantityProvenance"])["origin"]) })
        serialized.forEachIndexed { index, item ->
            assertEquals(JsonValue.Null, item["strictMatchPhrase"])
            assertEquals(index == 0, (item["retailPackCount"] as JsonValue.Bool).value)
            assertEquals(index == 1, (item["logicalPieceCount"] as JsonValue.Bool).value)
            val proof = obj(item["intentQuantityProvenance"])
            assertEquals(JsonValue.Null, proof["local"])
            assertEquals(JsonValue.Null, proof["corrected"])
            assertEquals(JsonValue.Null, proof["produceCategory"])
            assertTrue(array(proof["opaqueNumericLabels"]).isEmpty())
            assertEquals(item["quantity"], proof["resolvedQuantity"])
        }
    }

    @Test fun everyQuantityOriginIsSerializedIndependentlyOfQuantityVariantCount() {
        val origins = IntentQuantityOrigin.values().toList()
        val items = origins.map { origin ->
            val proof = IntentQuantityProvenance(origin, "source", "source", Quantity.Default, null,
                "query", null, retailPackCount = false, logicalPieceCount = false)
            ParsedItem("source", "query", intentQuantityProvenance = proof)
        }
        val collector = GroceryIntentReplaySemantics(listOf("origins"), true)
        collector.prepared("origins", GroceryIntentPreparation(items, emptyList()))
        val serialized = array(obj(cases(collector).single()["preparation_snapshot"])["items"]).map(::obj)
        assertEquals(origins.map { it.name }, serialized.map { str(obj(it["intentQuantityProvenance"])["origin"]) })
    }

    @Test fun exactTextDecimalSourceOffsetsAndRequiredEvidenceRoundTripWithoutCatalogueData() {
        val text = "one \"synthetic\" \\ bag\nnext\tline\r\b\u000C\u0001"
        val local = IntentLocalAmount("0.50 kg \"synthetic\"", 0, 4, "0.50", BigDecimal("0.50"), "kg")
        val corrected = IntentLocalAmount("make it 0.75 kg", 8, 12, "0.75", BigDecimal("0.75"), "kg")
        val proof = IntentQuantityProvenance(IntentQuantityOrigin.CORRECTION, text, text, Quantity.Weight(750), local,
            "query\\quoted", "strict\"quoted", retailPackCount = false, logicalPieceCount = true,
            produceCategory = IntentProduceCategory.VEGETABLES, opaqueNumericLabels = linkedSetOf("a2", "b7"), corrected = corrected)
        val item = ParsedItem(text, "query\\quoted", Quantity.Weight(750), quantitySignal = "0.75 kg",
            avoidPhrases = listOf("added salt", "quote\"\\\n"), strictMatchPhrase = "strict\"quoted",
            logicalPieceCount = true, requiresIntentQuantityProof = true, intentQuantityProvenance = proof,
            intentQuantityCatalogueCheck = IntentQuantityCatalogueCheck(proof, "CATALOGUE_PRIVATE",
                listOf(IntentQuantityCandidate("PRIVATE_SPIN", "PRIVATE_SKU", "PRIVATE_LABEL", null, null)), null))
        val unresolved = mutableListOf("unresolved\n\"text\"")
        val prepared = GroceryIntentPreparation(listOf(item), unresolved, listOf("excluded\\text"),
            listOf("shared\tnote"), listOf("tomorrow\nconstraint"))
        val collector = GroceryIntentReplaySemantics(listOf("case\"\\\n"), true)
        collector.prepared("case\"\\\n", prepared)
        unresolved += "later mutation must not rewrite captured output"
        val case = cases(collector).single()
        assertEquals("case\"\\\n", str(case["case_id"]))
        val snapshot = obj(case["preparation_snapshot"])
        assertEquals(setOf("items", "unresolvedText", "excludedText", "sharedGroupNotes", "fulfillmentConstraints"), snapshot.keys)
        assertEquals(listOf("unresolved\n\"text\""), array(snapshot["unresolvedText"]).map(::str))
        assertEquals(prepared.excludedText, array(snapshot["excludedText"]).map(::str))
        assertEquals(prepared.sharedGroupNotes, array(snapshot["sharedGroupNotes"]).map(::str))
        assertEquals(prepared.fulfillmentConstraints, array(snapshot["fulfillmentConstraints"]).map(::str))
        val serialized = obj(array(snapshot["items"]).single())
        assertEquals(text, str(serialized["rawText"]))
        assertEquals(item.query, str(serialized["query"]))
        assertEquals(item.strictMatchPhrase, str(serialized["strictMatchPhrase"]))
        assertEquals(item.avoidPhrases, array(serialized["avoidPhrases"]).map(::str))
        assertTrue((serialized["requiresIntentQuantityProof"] as JsonValue.Bool).value)
        val provenance = obj(serialized["intentQuantityProvenance"])
        assertEquals(text, str(provenance["primaryText"]))
        assertEquals("VEGETABLES", str(provenance["produceCategory"]))
        assertEquals(listOf("a2", "b7"), array(provenance["opaqueNumericLabels"]).map(::str))
        for ((key, amount) in listOf("local" to local, "corrected" to corrected)) {
            val actual = obj(provenance[key])
            assertEquals(key, str(actual["kind"]))
            assertEquals(amount.source, str(actual["source"]))
            assertEquals(amount.atom, str(actual["atom"]))
            assertEquals(amount.unit, str(actual["unit"]))
            assertEquals(amount.value.toPlainString(), (actual["value"] as JsonValue.Num).raw)
            assertEquals(amount.startUtf16.toString(), (actual["startUtf16"] as JsonValue.Num).raw)
            assertEquals(amount.endUtf16.toString(), (actual["endUtf16"] as JsonValue.Num).raw)
        }
        val json = collector.reportFieldJson()
        for (forbidden in listOf("CATALOGUE_PRIVATE", "PRIVATE_SPIN", "PRIVATE_SKU", "PRIVATE_LABEL", "intentQuantityCatalogueCheck")) {
            assertFalse(forbidden, json.contains(forbidden))
        }
    }

    @Test fun rawReadyRowBindingRequiresUniqueExactProvenancePrimaryNeverFirstOrRawText() {
        val primary = "one synthetic product"
        val proof = IntentQuantityProvenance(IntentQuantityOrigin.LOCAL, primary, "different raw text", Quantity.Count(1),
            null, "synthetic product", null, false, false)
        val item = ParsedItem("different raw text", "synthetic product", Quantity.Count(1), intentQuantityProvenance = proof)
        val collector = GroceryIntentReplaySemantics(listOf("unique", "missing", "ambiguous", "no-proof"), true)
        collector.prepared("unique", preparation(item), listOf(99 to "other", 7 to primary, 2 to "$primary extra"))
        collector.prepared("missing", preparation(item), listOf(99 to item.rawText, 2 to "$primary extra"))
        collector.prepared("ambiguous", preparation(item), listOf(9 to primary, 7 to primary))
        collector.prepared("no-proof", preparation(item.copy(intentQuantityProvenance = null)), listOf(7 to item.rawText))
        val bindings = cases(collector).map { case ->
            obj(obj(array(obj(case["preparation_snapshot"])["items"]).single())["rawReadyRowBinding"])
        }
        assertEquals("7", (bindings.first()["rowIndex"] as JsonValue.Num).raw)
        assertEquals(JsonValue.Null, bindings.first()["issue"])
        assertEquals(listOf("source_row_missing", "source_row_ambiguous", "provenance_primary_missing"),
            bindings.drop(1).map { str(it["issue"]) })
        assertTrue(bindings.drop(1).all { it["rowIndex"] == JsonValue.Null })
    }

    @Test fun typedObligationsKeepSourceMembershipAndOperatorSeparateFromPreparedItems() {
        val source = "juice without salt or added sugar"
        val proof = GroceryIntentPropertyObligation(
            GroceryIntentReviewV2Quote(source, 10, 10 + source.length), "juice", listOf(3, 8), emptyList(), emptyList(),
            listOf(IngredientPredicate(IngredientPredicateOperator.ABSENT, "salt"),
                IngredientPredicate(IngredientPredicateOperator.NO_ADDITION, "sugar")),
        )
        val collector = GroceryIntentReplaySemantics(listOf("typed", "empty", "absent"), true)
        // Diagnostics may exist even when the actual preparation returned no items.
        collector.prepared("typed", GroceryIntentPreparation(emptyList(), listOf("held synthetic clause")))
        collector.propertyObligations("typed", listOf(proof))
        collector.propertyObligations("empty", emptyList())
        collector.propertyObligations("absent", null)
        val cases = cases(collector)
        val diagnostics = obj(cases[0]["recomputed_property_diagnostics"])
        assertEquals("not_asserted_used_by_preparation", str(diagnostics["relationship_to_preparation"]))
        assertTrue(cases.all { "proven_property_preparation_snapshot" !in it })
        val actual = obj(array(diagnostics["obligations"]).single())
        assertEquals(source, str(obj(actual["source"])["text"]))
        assertEquals("10", (obj(actual["source"])["startUtf16"] as JsonValue.Num).raw)
        assertEquals((10 + source.length).toString(), (obj(actual["source"])["endUtf16"] as JsonValue.Num).raw)
        assertEquals("juice", str(actual["selector"]))
        assertEquals(listOf("3", "8"), array(actual["memberIndices"]).map { (it as JsonValue.Num).raw })
        assertTrue(array(actual["required"]).isEmpty() && array(actual["excluded"]).isEmpty())
        val predicates = array(actual["ingredientPredicates"]).map(::obj)
        assertEquals(listOf("ABSENT", "NO_ADDITION"), predicates.map { str(it["operator"]) })
        assertEquals(listOf("salt", "sugar"), predicates.map { str(it["operand"]) })
        assertTrue(array(obj(cases[0]["preparation_snapshot"])["items"]).isEmpty())
        assertEquals(listOf("held synthetic clause"), array(obj(cases[0]["preparation_snapshot"])["unresolvedText"]).map(::str))
        assertTrue(array(obj(cases[1]["recomputed_property_diagnostics"])["obligations"]).isEmpty())
        assertEquals(JsonValue.Null, obj(cases[2]["recomputed_property_diagnostics"])["obligations"])
    }

    private fun preparation(item: ParsedItem) = GroceryIntentPreparation(listOf(item), emptyList())
    private fun cases(collector: GroceryIntentReplaySemantics): List<Map<String, JsonValue>> {
        val report = obj(JsonParser("{\"total\":0${collector.reportFieldJson()}}").parseStrict())
        val snapshots = obj(report["preparation_snapshots"])
        assertEquals("preparation_snapshot", str(snapshots["kind"]))
        return array(snapshots["cases"]).map(::obj)
    }
    private fun obj(value: JsonValue?) = (value as JsonValue.Obj).members
    private fun array(value: JsonValue?) = (value as JsonValue.Arr).items
    private fun str(value: JsonValue?) = (value as JsonValue.Str).value
}
