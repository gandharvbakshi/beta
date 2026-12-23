package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.ParsedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.TreeMap

/** Offline Android preparation diagnostic only; never semantic gold or catalogue/cart proof. */
class GroceryIntentInterpretedReplayTest {
    @Test
    fun replayInterpretedRuntimeDraftsWithoutNetworkOrGoldAdjudication() {
        val artifactText = System.getenv(ARTIFACT_ENV)?.trim().orEmpty()
        val casesText = System.getenv(CASES_ENV)?.trim().orEmpty()
        assumeTrue("Set both $ARTIFACT_ENV and $CASES_ENV to opt in",
            artifactText.isNotEmpty() && casesText.isNotEmpty())

        val root = findRepositoryRoot(Paths.get(System.getProperty("user.dir")))
        val logDirectory = root.resolve("logs/model_benchmark_oct03").toAbsolutePath().normalize()
        require(Files.isDirectory(logDirectory) && !Files.isSymbolicLink(logDirectory) &&
            logDirectory.toRealPath() == logDirectory) { "Expected existing benchmark log directory" }
        val artifact = Paths.get(artifactText).toAbsolutePath().normalize()
        val fixture = Paths.get(casesText).toAbsolutePath().normalize()
        val fixtureDirectory = root.resolve("scripts/fixtures").toAbsolutePath().normalize()
        require(Files.isRegularFile(artifact) && Files.isRegularFile(fixture)) { "Replay inputs must be files" }
        require(artifact.parent == logDirectory && artifact.toRealPath().parent == logDirectory &&
            fixture.parent == fixtureDirectory && fixture.toRealPath().parent == fixtureDirectory) {
            "Replay inputs must be direct files in the existing logs and fixture directories"
        }
        require(artifact != fixture) { "Replay artifact and source fixture must differ" }
        val artifactBytes = Files.readAllBytes(artifact)
        val fixtureBytes = Files.readAllBytes(fixture)
        val decoderBytes = Files.readAllBytes(root.resolve("app/src/main/java/com/example/beta/GroceryIntentInterpretedReview.kt"))
        val decoderSha256 = sha256(decoderBytes)
        val runtimeSha256 = sha256(Files.readAllBytes(root.resolve(
            "app/build/intermediates/runtime_app_classes_jar/debug/bundleDebugClassesToRuntimeJar/classes.jar")))
        val runSuffix = System.getenv(RUN_SUFFIX_ENV)?.trim().orEmpty()
        require(runSuffix.isEmpty() || RUN_SUFFIX.matches(runSuffix)) { "Invalid replay run suffix" }
        val runSuffixPart = runSuffix.takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()
        val report = artifact.resolveSibling(
            artifact.fileName.toString() + ".android-preparation." + runtimeSha256.take(12) + runSuffixPart + ".json")
        require(report.parent == logDirectory && !Files.exists(report) &&
            !Files.isSymbolicLink(report)) { "Preparation sidecar must be a new file in the benchmark log directory" }
        val rootObject = obj(JsonParser(artifactBytes.toString(Charsets.UTF_8)).parseStrict())
        require(str(rootObject["contract_version"]) == CONTRACT)
        val denominator = integer(rootObject["denominator"])
        val artifactRows = arr(rootObject["cases"])
        val fixtureRoot = obj(JsonParser(fixtureBytes.toString(Charsets.UTF_8)).parseStrict())
        val fixtureRows = arr(fixtureRoot["cases"])
        require(denominator >= 0 && artifactRows.size == denominator && fixtureRows.size == denominator) {
            "Artifact, source fixture, and denominator must have complete matching coverage"
        }

        // Intentionally read only id, instruction, and the optional input hash from the
        // gold fixture. Expected interpretations/adjudications are not consulted here.
        val inputById = linkedMapOf<String, Pair<String, String?>>()
        fixtureRows.forEach { value ->
            val row = obj(value)
            val id = caseId(row["id"])
            val instruction = str(row["instruction"])
            require(id.isNotBlank() && instruction.isNotBlank() && instruction.length <= 6000)
            val declaredHash = row["case_input_sha256"]?.let(::str)
            require(inputById.put(id, instruction to declaredHash) == null) { "Duplicate fixture case ID" }
        }
        val seen = mutableSetOf<String>()
        val counts = TreeMap<String, Int>()
        val observations = mutableListOf<JsonValue>()
        artifactRows.forEach { value ->
            val row = obj(value)
            val id = str(row["case_id"])
            require(id.isNotBlank() && seen.add(id)) { "Duplicate artifact case ID" }
            val (instruction, fixtureHash) = inputById[id] ?: error("Artifact case missing from fixture")
            val expectedHash = sha256(instruction)
            require(str(row["case_input_sha256"]) == expectedHash &&
                (fixtureHash == null || fixtureHash == expectedHash)) { "Case input hash mismatch" }
            val providerStatus = str(row["status"])
            var finalStatus = preparationStatus(providerStatus)
            val record = linkedMapOf<String, JsonValue>(
                "case_id" to JsonValue.Str(id),
                "case_input_sha256" to JsonValue.Str(expectedHash),
                "provider_status" to JsonValue.Str(providerStatus),
                "hold_reasons" to JsonValue.Arr(emptyList()),
            )
            if (providerStatus == "ok") {
                val draft = row["result"]
                if (draft == null) {
                    finalStatus = "provider_error"
                } else {
                    val draftObject = runCatching { obj(draft) }.getOrNull()
                    (draftObject?.get("source_item_count") as? JsonValue.Num)?.raw?.toIntOrNull()?.let {
                        record["source_item_count"] = JsonValue.Num(it.toString())
                    }
                    runCatching { auditIssueCodes(draft) }.getOrNull()?.let { record["audit_issue_codes"] = it }
                    try {
                        val review = GroceryIntentInterpretedReview.parse(encodeJson(draft), instruction)
                        val holdReasons = review.holdReasons
                        record["hold_reasons"] = JsonValue.Arr(holdReasons
                            .sortedWith(compareBy({ it.code.wireValue }, { it.rowIndex ?: -1 }))
                            .map { reason ->
                                JsonValue.Obj(linkedMapOf<String, JsonValue>(
                                    "code" to JsonValue.Str(reason.code.wireValue),
                                ).also { fields -> reason.rowIndex?.let { fields["row_index"] = JsonValue.Num(it.toString()) } })
                            })
                        try {
                            val prepared = review.prepareForReview()
                            assertTrue("Prepared review must have no hold diagnostics", holdReasons.isEmpty())
                            record["prepared_item_count"] = JsonValue.Num(prepared.items.size.toString())
                        } catch (failure: IntentNeedsReviewException) {
                            assertTrue("Every review hold must have a fixed diagnostic reason", holdReasons.isNotEmpty())
                            finalStatus = "held"
                            record["hold_class"] = JsonValue.Str("review_required")
                        } catch (_: Exception) {
                            finalStatus = "held"
                            record["hold_class"] = JsonValue.Str("invalid_interpreted_wire")
                            record["replay_diagnostic"] = JsonValue.Str("invalid_interpreted_wire")
                        }
                    } catch (failure: Exception) {
                        finalStatus = "held"
                        record["hold_class"] = JsonValue.Str(
                            if (failure is IntentNeedsReviewException) "review_required" else "invalid_interpreted_wire")
                        if (failure !is IntentNeedsReviewException) {
                            record["replay_diagnostic"] = JsonValue.Str("invalid_interpreted_wire")
                        }
                    }
                }
            }
            record["preparation_status"] = JsonValue.Str(finalStatus)
            increment(counts, finalStatus)
            observations += JsonValue.Obj(record)
        }
        require(seen == inputById.keys && observations.size == denominator) {
            "Replay must include every fixture and artifact case exactly once"
        }
        require(counts.values.sum() == denominator) { "Preparation accounting must retain the full denominator" }

        val sidecar = JsonValue.Obj(linkedMapOf(
            "artifact_type" to JsonValue.Str("android_interpreted_preparation_diagnostic"),
            "contract_version" to JsonValue.Str(CONTRACT),
            "claim" to JsonValue.Str(CLAIM),
            "source_artifact_sha256" to JsonValue.Str(sha256(artifactBytes)),
            "source_fixture_sha256" to JsonValue.Str(sha256(fixtureBytes)),
            "review_decoder_sha256" to JsonValue.Str(decoderSha256),
            "runtime_jar_sha256" to JsonValue.Str(runtimeSha256),
            "run_suffix" to JsonValue.Str(runSuffix),
            "denominator" to JsonValue.Num(denominator.toString()),
            "preparation_status_counts" to JsonValue.Obj(counts.mapValues { JsonValue.Num(it.value.toString()) }),
            "cases" to JsonValue.Arr(observations),
        ))
        Files.newBufferedWriter(report, Charsets.UTF_8,
            java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).use {
            it.write(encodeJson(sidecar))
            it.newLine()
        }
        assertEquals(denominator, observations.size)
        assertEquals(denominator, counts.values.sum())
        println("INTERPRETED_ANDROID_PREPARATION denominator=$denominator counts=$counts claim=preparation_only")
    }

    @Test
    fun allProviderOutcomesRemainInPreparationAccounting() {
        val values = listOf("ok", "error", "provider_error", "unattempted", "stopped", "deadline", "call_cap")
            .map(::preparationStatus)
        assertEquals(listOf("prepared", "provider_error", "provider_error", "unattempted", "unattempted", "unattempted", "unattempted"), values)
    }

    /** Controlled market, never a release metric. The backend ranks a fixed synthetic shelf;
     * no expected SKU or quantity is passed to the production matcher on either side. */
    @Test
    fun frozenDevShelfThroughActualInterpretedCartReview() {
        val tag = System.getenv("BETA_CONTROLLED_SHELF_PROVIDER").orEmpty()
        assumeTrue("Opt in to the controlled DEV shelf", tag.isNotEmpty())
        val pieceModel = mapOf("openai_pieces" to "96c672beca44e67e2a9e024afedb7eb01e5dface5efb20573e55f1804374dcba",
            "gemini_pieces" to "d517a7120a2d4059f79566b23980faf9b30b91ddeee25af50aaab6a019fbdfd4",
            "openai_pieces_coordinated" to "c0c0c8aef02998210c2fb46d3f1ce736643e17ece789174d28270699e4a6983c",
            "gemini_pieces_coordinated" to "75acf2c6104110d02b6291ffe341df4c07a111c37e2452d5334a712628b1b540")[tag]
        require(pieceModel != null || tag in setOf("gemini", "openai", "deepseek", "gemini_language_b"))
        val languageTrial = tag == "gemini_language_b"
        val coordinated = tag.endsWith("_pieces_coordinated")
        val provider = tag.substringBefore('_')
        val run = System.getenv("BETA_CONTROLLED_SHELF_RUN").orEmpty()
        require(pieceModel == null || run in setOf("requests", "full"))
        val recheck = run.startsWith("recheck_")
        val originalRun = run.removePrefix("recheck_")
        val pin = if (recheck) requireNotNull(SHELF_BASELINES[tag]) { "No frozen DEV request for this provider" } else null
        require(if (pin != null) originalRun in pin.batches else run in setOf("requests", "full", "without", "assessed"))
        val root = findRepositoryRoot(Paths.get(System.getProperty("user.dir")))
        val logs = root.resolve("logs/model_benchmark_oct03").toRealPath()
        val fixture = root.resolve("scripts/fixtures").resolve(if (pieceModel == null) "nov07_controlled_shelf_dev.json" else "nov07_source_piece_controls.json")
        val shelfBytes = Files.readAllBytes(fixture)
        val shelfHash = sha256(shelfBytes)
        require(shelfHash == if (pieceModel == null) "106103f1564b036c3d58b5648f3f9ab099850a6d1b028edeb24c8951ae98e8ef"
            else "c95311bc91af6016351b59746df497087fa0d7ead7ec4988f2c233239d4cdc79")
        fun read(path: Path): ByteArray {
            require(path.parent == logs && path.toRealPath() == path && Files.isRegularFile(path))
            return Files.readAllBytes(path)
        }
        fun parse(bytes: ByteArray) = obj(JsonParser(bytes.toString(Charsets.UTF_8)).parseStrict())
        fun write(path: Path, value: Map<String, Any?>) =
            Files.write(path, encodeJson(shelfJson(value)).toByteArray(Charsets.UTF_8), java.nio.file.StandardOpenOption.CREATE_NEW)
        val model = read(logs.resolve(if (languageTrial) "nov07-language-gemini-shelf-c-trial.json"
            else if (coordinated) "nov07-piece-controls-v16-coordinated-$provider.json"
            else if (pieceModel != null) "nov07-piece-controls-v16-$provider.json"
            else "nov07-controlled-shelf-$tag-first-dev.json"))
        val artifact = parse(model)
        val allCases = arr(parse(shelfBytes)["cases"]).map(::obj)
        val cases = when {
            coordinated -> listOf(allCases[1]).also { require(str(it.single()["id"]) == "piece-control-b") }
            languageTrial -> allCases.filter { str(it["id"]) == "shelf-c" }
            else -> allCases
        }
        val attempts = arr(artifact["cases"]).map(::obj)
        require(str(artifact["provider"]) == provider && str(artifact["contract_version"]) == CONTRACT &&
            integer(artifact["denominator"]) == cases.size && attempts.size == cases.size)
        val jar = root.resolve("app/build/intermediates/runtime_app_classes_jar/debug/bundleDebugClassesToRuntimeJar/classes.jar")
        val modelHash = sha256(model)
        require(pieceModel == null || modelHash == pieceModel)
        val pieceGold by lazy {
            val bytes = Files.readAllBytes(fixture.resolveSibling("nov07_source_piece_controls_expected.json"))
            require(sha256(bytes) == "15b7e79f9a86c0d96826a92c47d27d709a035afe808a53a868f571248eac8734")
            arr(parse(bytes)["cases"]).map(::obj).also { rows -> require(rows.map { it["id"] } == allCases.map { it["id"] }) }
                .associateBy { str(it["id"]) }
        }
        val runtimeHash = sha256(Files.readAllBytes(jar))
        val binding = sha256(listOf(modelHash, shelfHash, runtimeHash).joinToString(":"))
        val reqFile = logs.resolve("nov07_controlled_shelf_requests_$tag.json")
        val requestBytes = if (run == "requests") null else read(reqFile)
        val baselineRequest = requestBytes?.let(::parse)
        val batchBytes = if (run == "requests") null else read(logs.resolve("nov07_controlled_shelf_catalogue_${tag}_$originalRun.json"))
        if (pin != null) require(modelHash == pin.model && sha256(requireNotNull(requestBytes)) == pin.request &&
            sha256(requireNotNull(batchBytes)) == pin.batches[originalRun] &&
            str(requireNotNull(baselineRequest)["runBinding"]) == pin.binding) { "Frozen DEV baseline changed" }
        val actual = batchBytes?.let(::parse)
        val sourceBinding = pin?.binding ?: binding
        val omit = if (originalRun == "without") "V7P2" else null
        if (actual != null) require(str(actual["schema"]) == "controlled-shelf-catalogue-v1" &&
            str(actual["runBinding"]) == sourceBinding && str(actual["requestsSha256"]) == sha256(requireNotNull(requestBytes)) &&
            str(actual["shelfSha256"]) == shelfHash && actual["omittedSku"] == (omit?.let(JsonValue::Str) ?: JsonValue.Null))
        val batches = actual?.let { arr(it["rows"]).map(::obj) }.orEmpty()
        val requests = mutableListOf<Map<String, Any?>>()
        val scores = mutableListOf<() -> Map<String, Any?>>()
        for ((gold, attempt) in cases.zip(attempts)) {
            val id = str(gold["id"])
            val source = str(gold["instruction"])
            require(id == str(attempt["case_id"]) && sha256(source) == str(attempt["case_input_sha256"]))
            val (prepared, held) = prepareShelfAttempt(attempt, source)
            if (prepared == null) {
                scores += { mapOf("id" to id, "outcome" to held, "wrongPicks" to 0) }
                continue
            }
            val projection = shelfProjection(prepared.items, provider)
            requests += mapOf("id" to id, "body" to projection.body)
            if (actual == null) continue
            val response = requireNotNull(batches.singleOrNull { str(it["id"]) == id }?.get("batch"))
            val (recs, checked, picked, review) = shelfDryReview(prepared, projection, response)
            // Defer scoring so every dry review is built before the detached control expectations are opened.
            scores += {
                val expected = arr((if (pieceModel == null) gold else pieceGold.getValue(id))["expected"]).map(::obj)
                val wanted = expected.map { str(it["sku"]) to integer(it["cartUnits"]) }
                val reviewed = review?.requestedItems?.map { it.skuId to it.quantity }
                val rows = checked.mapIndexed { i, item ->
                    val candidate = picked[i]
                    val selected = candidate?.let { swiggyPreviewItemFromParsedItem(it, item) }
                    val right = i in expected.indices && selected != null &&
                        wanted[i] == (selected.skuId to selected.quantity)
                    val state = if (selected == null) "held" else if (right) "exact" else "wrong_pick"
                    val goldOffer = recs[i].candidates.singleOrNull { it.skuId == wanted.getOrNull(i)?.first }
                    val amount = goldOffer?.let { resolveSwiggyCartQuantity(item, it) }
                    mapOf("index" to i, "returned" to recs[i].candidates.size, "eligible" to swiggyUsableCandidates(item, recs[i]).size,
                        "requiresSeller" to (projection.seller?.get(i) != null), "outcome" to state,
                        "goldOfferReturned" to (goldOffer != null), "goldOfferAllowed" to goldOffer?.let { isSwiggyCandidateAllowed(item, it) },
                        "goldOfferQuantityHold" to (amount as? SwiggyCartQuantityResolution.Held)?.reason,
                        "batchHold" to swiggyIntentQuantityIssue(item, recs[i])) + (if (pieceModel == null) emptyMap() else
                        mapOf("selectedSku" to selected?.skuId, "cartUnits" to selected?.quantity, "price" to candidate?.let {
                            selectedShelfPrice(arr(obj(response)["results"])[i], it)
                        }))
                }
                val wrong = rows.count { it["outcome"] == "wrong_pick" }
                val complete = reviewed == wanted && checked.size == wanted.size && rows.all { it["outcome"] == "exact" }
                mapOf("id" to id, "outcome" to when {
                    wrong > 0 -> "wrong_pick"
                    complete -> "exact_dry_review"
                    else -> "held_or_incomplete"
                }, "wrongPicks" to wrong, "expectedRows" to expected.size,
                    "reviewBuilt" to (review != null), "rows" to rows)
            }
        }
        // A new runtime hash is expected after a change. No other request field may differ:
        // JsonValue equality includes the complete schema, ordered rows/arrays and typed bodies.
        val packet = mapOf("schema" to "controlled-shelf-requests-v1", "runBinding" to sourceBinding, "rows" to requests)
        if (actual == null) write(reqFile, packet) else {
            require(baselineRequest == obj(shelfJson(packet)) && batches.map { str(it["id"]) } == requests.map { it["id"] }) {
                "Reconstructed recommendation request differs from frozen catalogue source"
            }
            val name = if (pin == null) "nov07_controlled_shelf_score_v3_${tag}_$run.json"
                else "nov07_controlled_shelf_score_v4_${tag}_${run}_${binding.take(12)}.json"
            val provenance = if (pin == null) emptyMap() else mapOf(
                "baselineRun" to originalRun, "baselineRunBinding" to sourceBinding, "replayRunBinding" to binding,
                "requestsSha256" to pin.request, "modelArtifactSha256" to modelHash, "shelfSha256" to shelfHash,
                "replayRuntimeJarSha256" to runtimeHash, "requestRowsAndSchemaIdentical" to true)
            write(logs.resolve(name), mapOf(
                "scope" to "synthetic baskets on one controlled shelf; not stock, visible UI, or release qualification",
                "catalogueSha256" to sha256(requireNotNull(batchBytes)), "denominator" to cases.size,
                "runBinding" to binding, "provider" to provider, "omittedSku" to omit, "cases" to scores.map { it() }) + provenance)
        }
    }

    /** Frozen DEV inputs; the scorer alone reads the detached oracle on role panels. */
    @Test
    fun retailNamingDevThroughActualInterpretedDryReview() {
        val prefix = "BETA_NAMING_DEV_"
        val provider = System.getenv(prefix + "PROVIDER").orEmpty()
        assumeTrue("Opt in to exposed DEV naming controls", provider.isNotEmpty())
        val arm = System.getenv(prefix + "ARM").orEmpty()
        val step = System.getenv(prefix + "STEP").orEmpty()
        val panel = System.getenv(prefix + "PANEL").orEmpty().ifEmpty { "naming" }
        data class RolePanel(val fixture: String, val pin: String, val model: String, val market: String, val run: String, val count: Int)
        val sourcePin = "52af486a9102a9ac070433f67131e9bfcc15a87acf56cb337c53a0a5cbab78a9"
        val householdRoundPin = "a888363b29ceb12d223d2a92d4cb3f07cfaab0f6bcb8a37d09d4758d128eb6c0"
        val originalRole = when (panel) {
            "sourceRoles" -> RolePanel("source_roles", sourcePin, "source-roles", "source_roles", "first1", 9)
            "sourceGap" -> RolePanel("source_roles", sourcePin, "gap-paired", "source_gap", "sourcegap1", 9)
            "gapFresh" -> RolePanel("household_round", householdRoundPin,
                "gap-fresh", "gap_fresh", "gapfresh1", 8)
            "numericPair" -> RolePanel("household_round", householdRoundPin, "numeric-pair", "numeric_pair", "numericpair1", 8)
            "numericFresh" -> RolePanel("household_basket", "092a80b52277548adebbec07761b9ed951886edc3b5de4dc30f666188f9941a5",
                "numeric-fresh", "numeric_fresh", "numericfresh1", 8)
            "everydayBlind" -> RolePanel("everyday_blind", "a34a834b2fbd9f8aff91c6e8c01e9f67cfc599d812f09ee3ee7d24e15e536e28",
                "everyday-blind", "everyday_blind", "everyday1", 12)
            else -> null
        }
        // Retrospective runs read exactly the same model packets and fixture.
        // Only the output namespace changes; the paired bridge verifies their
        // hashes against the sealed first reports before contacting an assessor.
        val replayTagForPanel = mapOf("numericFresh" to "contextq1", "numericPair" to "contexth1")[panel]
        val requestedRun = System.getenv(prefix + "RUN_TAG")
        val role = if (replayTagForPanel != null && requestedRun == replayTagForPanel)
            requireNotNull(originalRole).copy(run = replayTagForPanel) else originalRole
        require(provider in setOf("openai", "gemini") && arm in setOf("baseline", "trial") &&
            (step in setOf("requests", "reviews") || step == "frozenReviews" && panel == "literal") &&
            (role != null || panel in setOf("naming", "merchandise", "literal", "basic")))
        val root = findRepositoryRoot(Paths.get(System.getProperty("user.dir"))).toRealPath()
        val logs = root.resolve("logs/model_benchmark_oct03"); require(logs.toRealPath() == logs)
        val panelTag = panel
        val fixtureName = if (panel == "naming") "nov07_retail_name_controls.json"
            else if (panel == "literal") "nov09_catalogue_literal_contrasts.json"
            else if (panel == "basic") "nov09_prospective_basic_market_dev.json"
            else if (role != null) "nov09_${role.fixture}_market_dev.json"
            else "nov07_counted_merchandise_controls.json"
        val panelArtifact = if (panel == "naming") "nov07-retail-name-$provider-$arm.json"
            else if (panel == "literal") "nov09-literal-panel-$provider-first.json"
            else if (panel == "basic") "nov09-prospective-basic-$provider-first1.json"
            else if (role != null) "nov09-${role.model}-$provider-first1.json"
            else "nov07-counted-merchandise-$provider-$arm.json"
        val basicTag = if (panel == "basic") requireNotNull(System.getenv(prefix + "RUN_TAG")).also {
            require(arm == "trial" && it in setOf("first1", "paired1"))
        } else ""
        val literalTag = if (panel == "literal") requireNotNull(System.getenv(prefix + "RUN_TAG")).also {
            require(arm == "trial" && it.matches(Regex("[a-z0-9]{1,12}")))
        } else ""
        if (role != null) require(arm == "trial" && System.getenv(prefix + "RUN_TAG") == role.run)
        fun packet(part: String, suffix: String = "") =
            if (panel == "literal") logs.resolve("nov09_catalogue_literal_${part}_${provider}_$literalTag$suffix.json")
            else if (panel == "basic") logs.resolve("nov09_basic_market_${part}_${provider}_$basicTag$suffix.json")
            else if (role != null) logs.resolve("nov09_${role.market}_market_${part}_${provider}_${role.run}$suffix.json")
            else logs.resolve("nov07_controlled_shelf_${part}_${provider}_${panelTag}_${arm}$suffix.json")
        val fixtureSha = if (panel == "naming") "2f1bd3905895c196b87b0ec27d165abdd928a65b49d22ed86cf7db7732a866c6"
            else if (panel == "basic") "650ecda822375ab484ff71df31f1deb1686d2306ab838a2e0a650f2556ffce26"
            else if (role != null) role.pin
            else requireNotNull(System.getenv(prefix + "FIXTURE_SHA256"))
        val frozenFixture = pinned(root.resolve("scripts/fixtures/$fixtureName"), fixtureSha)
        // Only score a sealed terminal result against the oracle in the separate scorer.
        val fixture = if (role != null) {
            val fields = frozenFixture.toString(Charsets.UTF_8).split(Regex(""",\s*"gold"\s*:"""), limit = 2)
            require(fields.size == 2)
            parse((fields.first() + "}").toByteArray(Charsets.UTF_8))
        } else parse(frozenFixture)
        val cases = arr(fixture["cases"]).map(::obj)
        val ids = cases.map { str(it["id"]) }
        require(cases.isNotEmpty() && ids.distinct() == ids && cases.all { it.keys == setOf("id", "instruction") })
        if (role != null) require(cases.size == role.count)
        val modelSha = requireNotNull(System.getenv(prefix + "MODEL_SHA256"))
        val model = parse(pinned(logs.resolve(panelArtifact), modelSha))
        val attempts = arr(model["cases"]).map(::obj)
        require(str(model["artifact_type"]) == "runtime_intent_dev_benchmark" && integer(model["artifact_version"]) == 1 &&
            str(model["classification"]) == "DEV ONLY - NOT QUALIFICATION" && str(model["contract_version"]) == CONTRACT &&
            str(model["provider"]) == provider && str(model["requested_provider"]) == provider && integer(model["denominator"]) == ids.size &&
            attempts.map { str(it["case_id"]) } == ids && attempts.map { str(it["original_case_id"]) } == ids)
        val runtimeSha = sha256(read(root.resolve("app/build/intermediates/runtime_app_classes_jar/debug/bundleDebugClassesToRuntimeJar/classes.jar")))
        if (role != null && panel != "sourceRoles") require(runtimeSha == System.getenv(prefix + "RUNTIME_SHA256"))
        val basicBaselinePin = if (basicTag == "paired1") {
            if (provider == "gemini") "9c00cf4587aded4840e4cf41a32c52bb5cf04532cdd8cfd4fc98563f33f07857"
            else "3ff5f36031257d68c4b2cdf810bb1d3a5421369e2b629adfbe7ad35b760d9667"
        } else null
        basicBaselinePin?.let {
            val prior = parse(pinned(logs.resolve("nov09_basic_market_reviews_${provider}_first1.json"), it))
            require(str(prior["provider"]) == provider && str(prior["fixtureSha256"]) == fixtureSha &&
                str(prior["modelSha256"]) == modelSha && str(prior["runtimeJarSha256"]) != runtimeSha)
        }
        val bindingNamespace = when (panel) {
            "literal" -> "nov09-literal-controls-v1-$literalTag"
            "basic" -> "nov09-basic-market-v1-$basicTag"
            "naming" -> "nov07-retail-name-controls-v1"
            else -> role?.let { "nov09-${it.market.replace('_', '-')}-market-v1-${it.run}" } ?: "nov07-merchandise-controls-v1"
        }
        // A changed Android runtime may consume a previously sealed response ONLY
        // if it independently rebuilds the identical requests/held partition.
        val oldReviewSha = if (step == "frozenReviews") {
            require(literalTag == "role2b")
            if (provider == "openai") "eb60b124d18bbd190b087909b22f6b017ea1f05da19d7bdc1e3a37561e9a2e72"
            else "293a3116e448678f03ed88ae0d7a6d94cb278608628239e988c8b5db4ffb63d9"
        } else null
        val old = oldReviewSha?.let { parse(pinned(packet("reviews"), it)) }
        val originalRuntimeSha = old?.let { str(it["runtimeJarSha256"]) } ?: runtimeSha
        val binding = sha256(listOf(bindingNamespace, provider, arm, fixtureSha, modelSha, originalRuntimeSha).joinToString(":"))
        val requests = mutableListOf<Map<String, Any?>>()
        val preparations = cases.mapIndexed { i, row ->
            val source = str(row["instruction"])
            val attempt = attempts[i]
            require(sha256(source) == str(attempt["case_input_sha256"]) && str(attempt["status"]) != "pending" &&
                str(attempt["provider"]) == provider && str(attempt["requested_provider"]) == provider && attempt["requested_model"] == model["requested_model"])
            val (prepared, reason) = prepareShelfAttempt(attempt, source)
            val projection = prepared?.let { shelfProjection(it.items, provider) }
            if (projection != null) requests += mapOf("id" to ids[i], "body" to projection.body)
            Triple(prepared, projection, reason)
        }
        val request = mapOf("schema" to "controlled-shelf-requests-v1", "runBinding" to binding, "rows" to requests)
        if (step == "requests") { write(packet("requests"), request); return }
        val reqBytes = read(packet("requests")); require(parse(reqBytes) == obj(shelfJson(request)))
        val catSha = requireNotNull(System.getenv(prefix + "CATALOGUE_SHA256"))
        if (old != null) require(str(old["requestsSha256"]) == sha256(reqBytes) &&
            str(old["catalogueSha256"]) == catSha && str(old["modelSha256"]) == modelSha &&
            str(old["fixtureSha256"]) == fixtureSha && str(old["runBinding"]) == binding)
        val catalogue = parse(pinned(packet("catalogue", "_full"), catSha))
        val batches = arr(catalogue["rows"]).map(::obj)
        require(str(catalogue["schema"]) == "controlled-shelf-catalogue-v1" && str(catalogue["runBinding"]) == binding &&
            str(catalogue["shelfSha256"]) == fixtureSha && str(catalogue["requestsSha256"]) == sha256(reqBytes) &&
            catalogue["omittedSku"] == JsonValue.Null && batches.map { str(it["id"]) } == requests.map { it["id"] })
        val byId = batches.associate { str(it["id"]) to it["batch"] }
        val outcomes = preparations.mapIndexed { i, (prepared, projection, reason) ->
            val holdTrace = if ((basicTag == "paired1" || role != null && panel != "sourceRoles") && reason == "interpretation_held") {
                val review = GroceryIntentInterpretedReview.parse(encodeJson(requireNotNull(attempts[i]["result"])), str(cases[i]["instruction"]))
                mapOf("holdReasons" to review.holdReasons.map {
                    it.code.wireValue + (it.rowIndex?.let { index -> ":$index" } ?: "")
                }.sorted())
            } else emptyMap()
            mapOf("id" to ids[i], "providerStatus" to str(attempts[i]["status"])) + holdTrace +
                if (prepared == null || projection == null) mapOf("outcome" to reason, "rows" to emptyList<Any>(), "requestedItems" to null)
                else observedShelfReview(prepared, projection, byId[ids[i]])
        }
        val replayTag = if (old == null) "" else "_android_" + runtimeSha.take(12)
        val provenance = if (old == null) emptyMap() else mapOf("frozenBaselineReviewSha256" to oldReviewSha,
            "originalRuntimeSha256" to originalRuntimeSha)
        write(packet("reviews", replayTag), mapOf("schema" to "retail-$panelTag-dev-reviews-v1", "provider" to provider, "arm" to arm,
            "fixtureSha256" to fixtureSha, "modelSha256" to modelSha, "runtimeJarSha256" to runtimeSha, "requestsSha256" to sha256(reqBytes),
            "catalogueSha256" to catSha, "runBinding" to binding, "denominator" to ids.size, "cases" to outcomes) + provenance +
            (basicBaselinePin?.let { mapOf("pairedBaselineReviewSha256" to it) } ?: emptyMap()))
    }

    /** Same exposed h02 input/Android runtime, with a separately frozen catalogue response. No network or oracle. */
    @Test
    fun replayExposedH02MeasuredOuter() {
        val provider = System.getenv("BETA_H02_PROVIDER").orEmpty()
        assumeTrue("Opt in to exposed h02 replay", provider.isNotEmpty())
        val tag = System.getenv("BETA_H02_TAG").orEmpty()
        require(provider in setOf("openai", "gemini") && tag in setOf("outerh1", "outerh2"))
        val root = findRepositoryRoot(Paths.get(System.getProperty("user.dir"))).toRealPath()
        val logs = root.resolve("logs/model_benchmark_oct03")
        val base = "nov09_numeric_pair_market_"
        val stem = "nov09_h02_measured_outer_${provider}_${tag}"
        val prior = parse(pinned(logs.resolve("${base}reviews_${provider}_contexth1.json"), if (provider == "openai")
            "5eccafeaacc1faea56c57df7b143c64d134326df8c24ab8f931491c72d3bcfba" else
            "4b1b33ccfd50cbf09f8900002bb61aaf9a6692e21bc0d97d2837bfa37ffa06e1"))
        val jar = sha256(read(root.resolve("app/build/intermediates/runtime_app_classes_jar/debug/bundleDebugClassesToRuntimeJar/classes.jar")))
        val newSha = requireNotNull(System.getenv("BETA_H02_CATALOGUE_SHA256"))
        val ctlSha = requireNotNull(System.getenv("BETA_H02_CONTROLS_SHA256"))
        val replayJar = System.getenv("BETA_H02_REPLAY_ANDROID_SHA256")?.takeIf { it.isNotBlank() }
        val previousFinal = if (replayJar == null) {
            require(prior["runtimeJarSha256"] == JsonValue.Str(jar)); null
        } else {
            require(tag == "outerh2" && replayJar == jar && prior["runtimeJarSha256"] != JsonValue.Str(jar))
            parse(pinned(logs.resolve("${stem}_reviews.json"), if (provider == "openai")
                "674b9ea833f4e7729c96b6a520e6595c87170b7fa9cbd8ada4d041ee97b95732" else
                "d7abe5d83a4667577b82943c386e4fa89505fbd199d9946388df3aac4c205661")).also {
                require(it["androidRuntimeSha256"] == prior["runtimeJarSha256"] &&
                    str(it["catalogueSha256"]) == newSha && str(it["controlsSha256"]) == ctlSha && str(it["provider"]) == provider)
            }
        }
        val outputStem = stem + (replayJar?.let { "_android_" + jar.take(16) } ?: "")
        val result = parse(pinned(logs.resolve("${stem}_catalogue.json"), newSha))
        val controls = parse(pinned(logs.resolve("${stem}_controls.json"), ctlSha))
        require(str(result["provider"]) == provider && str(result["caseId"]) == "h02")
        val src = obj(result["provenance"])
        require(src["androidRuntimeSha256"] == prior["runtimeJarSha256"] && src["modelSha256"] == prior["modelSha256"] &&
            src["priorRequestSha256"] == prior["requestsSha256"] && src["priorCatalogueSha256"] == prior["catalogueSha256"])
        fun row(rows: JsonValue?) = arr(rows).map(::obj).single { str(it["id"]) == "h02" }
        val model = parse(pinned(logs.resolve("nov09-numeric-pair-${provider}-first1.json"), str(prior["modelSha256"])))
        val attempt = arr(model["cases"]).map(::obj).single { str(it["case_id"]) == "h02" }
        val source = str(obj(attempt["result"])["instruction"])
        require(str(attempt["case_input_sha256"]) == sha256(source))
        val prepared = requireNotNull(prepareShelfAttempt(attempt, source).first)
        val projection = shelfProjection(prepared.items, provider)
        val request = parse(pinned(logs.resolve("${base}requests_${provider}_contexth1.json"), str(prior["requestsSha256"])))
        require(shelfJson(projection.body) == row(request["rows"])["body"])
        val old = parse(pinned(logs.resolve("${base}catalogue_${provider}_contexth1_full.json"), str(prior["catalogueSha256"])))
        val oldResult = observedShelfReview(prepared, projection, row(old["rows"])["batch"])
        for (key in listOf("rows", "outcome", "requestedItems"))
            require(shelfJson(oldResult[key]) == row(prior["cases"])[key])
        require(controls.keys == if (tag == "outerh1") setOf("wrong400", "outerMultipack")
            else setOf("wrong400", "outerMultipack", "ambiguousCount"))
        val selection = shelfDryReview(prepared, projection, requireNotNull(result["batch"]))
        val gates = assessedGateRows(selection)
        if (System.getenv("BETA_H02_GATE_ONLY") == "1") {
            val item = selection.checked.first()
            val fields = selection.recommendations.first().candidates.map { offer ->
                val strict = item.strictMatchPhrase.orEmpty()
                val title = offer.label.removeSuffix(" · ${offer.variant}")
                val raw = swiggyRawCatalogueFields(offer)
                val identity = listOf(title) + raw.drop(1)
                mapOf("sku" to offer.skuId, "strictPhrase" to strict, "title" to title,
                    "outer" to offer.ownedOuterAndNetSize()?.outer, "auditedForm" to item.auditedIntent()?.packaging,
                    "brand" to offer.catalogueBrand?.name, "strictSize" to swiggyStrictPackMatches(strict, swiggyCandidateLabel(offer), offer),
                    "sourceVesselConflict" to sellerVesselConflicts(item, offer),
                    "typedIngredientsMatch" to swiggyTypedIngredientsMatch(item, offer),
                    "quantityFieldConflict" to swiggyCatalogueQuantityConflict(offer),
                    "unresolvedBundle" to swiggyCatalogueHasUnresolvedBundle(raw),
                    "formsAllowed" to swiggyProductFormsAllowed(listOf(item.query, strict), item.avoidPhrases, raw),
                    "identityWithoutOffer" to swiggyMatchesProductIdentity(item, swiggyCandidateLabel(offer), identity),
                    "identityWithOffer" to swiggyMatchesProductIdentity(item, swiggyCandidateLabel(offer), identity, offer))
            }
            write(logs.resolve("${outputStem}_details.json"), mapOf("catalogueSha256" to newSha, "runtimeSha256" to jar,
                "row" to gates.first(), "subgates" to fields))
            return
        }
        write(logs.resolve("${outputStem}_reviews.json"), mapOf("schema" to "exposed-outer-h02-review-v1", "provider" to provider,
            "caseId" to "h02", "runTag" to tag, "androidRuntimeSha256" to jar,
            "catalogueSha256" to newSha, "controlsSha256" to ctlSha, "previous" to oldResult,
            "previousTerminalFile" to previousFinal?.let { "${stem}_reviews.json" },
            "observed" to observedShelfReview(prepared, projection, result["batch"]), "gates" to gates,
            "controls" to controls.mapValues { observedShelfReview(prepared, projection, obj(it.value)["batch"]) }))
    }

    /** Fixed historical synthetic pm-01 causal replay; no release fixture or answer key is read. */
    @Test
    fun replayCountedPm01GeminiAuditAblation() {
        val pin = System.getenv("BETA_UNIT_AUDIT_REPLAY_SHA256").orEmpty()
        assumeTrue("Set BETA_UNIT_AUDIT_REPLAY_SHA256 to opt in", pin.isNotEmpty())
        require(pin.matches(Regex("[0-9a-f]{64}")))
        val root = findRepositoryRoot(Paths.get(System.getProperty("user.dir"))).toRealPath()
        val logs = root.resolve("logs/model_benchmark_oct03").toRealPath()
        fun pinnedFile(path: Path, expected: String): ByteArray {
            require(path.parent.toRealPath() == path.parent && path.toRealPath() == path && Files.isRegularFile(path))
            val bytes = Files.readAllBytes(path)
            require(sha256(bytes) == expected) { "Historical synthetic input hash mismatch: ${path.fileName}" }
            return bytes
        }
        val instructionsPath = root.resolve("scripts/fixtures/nov07_prospective_market_instructions.json")
        val requestsPath = logs.resolve("nov07_prospective_market_requests_gemini.json")
        val cataloguePath = logs.resolve("nov07_prospective_market_catalogue_gemini_assessed.json")
        val modelPath = logs.resolve("nov07-prospective-market-gemini-first-dev.json")
        val instructionsBytes = pinnedFile(instructionsPath,
            "91b994bea8f1da18ae6b4d9a7b5fdbd64ddb17f68ace71afb5e7ffa18def6236")
        val requestsBytes = pinnedFile(requestsPath,
            "1346c697a305f19e5bc49f54382bdebbe159ca1f98648eaf35a402315947e6a1")
        val catalogueBytes = pinnedFile(cataloguePath,
            "07aff72253755b9a57b22b815d64c223f2557f554bf53203e22c0e6b3b7ccb80")
        val modelBytes = pinnedFile(modelPath,
            "a6bbe264e1e33491e2ab3f793a6c8c579b8bc5233cd0c7bbc1a30cfa6692e0f0")
        val runtimePath = root.resolve("app/build/intermediates/runtime_app_classes_jar/debug/bundleDebugClassesToRuntimeJar/classes.jar")
        val runtimeSha = sha256(read(runtimePath))

        val sourceCases = arr(obj(JsonParser(instructionsBytes.toString(Charsets.UTF_8)).parseStrict())["cases"]).map(::obj)
        val sourceIds = sourceCases.map { str(it["id"]) }
        require(sourceIds.size == 8 && sourceIds.distinct() == sourceIds)
        val source = sourceCases.single { str(it["id"]) == "pm-01" }
        val instruction = str(source["instruction"])
        val model = obj(JsonParser(modelBytes.toString(Charsets.UTF_8)).parseStrict())
        require(str(model["provider"]) == "gemini" && str(model["requested_provider"]) == "gemini")
        val attempts = arr(model["cases"]).map(::obj)
        require(attempts.map { str(it["case_id"]) } == sourceIds &&
            attempts.map { str(it["original_case_id"]) } == sourceIds)
        val originalAttempt = attempts.single { str(it["case_id"]) == "pm-01" }
        require(str(originalAttempt["original_case_id"]) == "pm-01" && str(originalAttempt["status"]) == "ok" &&
            str(originalAttempt["case_input_sha256"]) == sha256(instruction))
        val originalWire = obj(originalAttempt["result"])
        val originalAudit = obj(originalWire["audit"])
        val originalFingerprint = str(originalAudit["request_fingerprint"])
        require(originalFingerprint == "ce1c59f6143e54c797666bbcafc08b6446ba9af96df9e6d4b09d82bd9d0ced76")

        val requestRoot = obj(JsonParser(requestsBytes.toString(Charsets.UTF_8)).parseStrict())
        require(str(requestRoot["schema"]) == "prospective-market-requests-v1")
        val requestRows = arr(requestRoot["rows"]).map(::obj)
        require((requestRows.map { str(it["id"]) } + arr(requestRoot["heldIds"]).map(::str)).toSet() == sourceIds.toSet())
        val originalRequest = requestRows.single { str(it["id"]) == "pm-01" }
        val catalogueRoot = obj(JsonParser(catalogueBytes.toString(Charsets.UTF_8)).parseStrict())
        require(str(catalogueRoot["schema"]) == "controlled-shelf-catalogue-v1" &&
            str(catalogueRoot["provider"]) == "gemini" &&
            str(catalogueRoot["requestsSha256"]) == sha256(requestsBytes))
        val catalogueRows = arr(catalogueRoot["rows"]).map(::obj)
        require(catalogueRows.map { str(it["id"]) } == requestRows.map { str(it["id"]) })
        val savedBatch = catalogueRows.single { str(it["id"]) == "pm-01" }["batch"]

        val replayPath = logs.resolve("nov07-counted-pm01-gemini-reaudit.json")
        val replayBytes = pinnedFile(replayPath, pin)
        val replay = obj(JsonParser(replayBytes.toString(Charsets.UTF_8)).parseStrict())
        require(replay.keys == setOf("schema", "caseId", "provider", "originalWireFingerprint", "wire") &&
            str(replay["schema"]) == "counted-referent-reaudit-v1" && str(replay["caseId"]) == "pm-01" &&
            str(replay["provider"]) == "gemini" && str(replay["originalWireFingerprint"]) == originalFingerprint)
        val newWire = obj(replay["wire"])
        require(str(obj(newWire["audit"])["request_fingerprint"]) == originalFingerprint &&
            (newWire - "audit") == (originalWire - "audit")) { "Reaudit changed non-audit wire content" }

        fun evaluate(wire: Map<String, JsonValue>): Triple<Any?, Any?, Any?> {
            val (prepared, reason) = prepareShelfAttempt(mapOf("status" to JsonValue.Str("ok"), "result" to JsonValue.Obj(wire)), instruction)
            if (prepared == null) return Triple(null, mapOf("outcome" to reason), null)
            val projection = shelfProjection(prepared.items, "gemini")
            require(shelfJson(projection.body) == originalRequest["body"]) {
                "Projection differs from saved request; refusing saved catalogue replay"
            }
            val outcome = observedShelfReview(prepared, projection, savedBatch)
            val request = shelfDryReview(prepared, projection, requireNotNull(savedBatch)).review?.let { review ->
                mapOf("addressId" to "synthetic-address",
                "requestedItems" to review.requestedItems.map { item -> SwiggyMcpClient.requestedItemPayload(item) }) }
            return Triple(projection.body, outcome, request)
        }
        val (oldProjection, oldOutcome, oldRequest) = evaluate(originalWire)
        val (newProjection, newOutcome, newRequest) = evaluate(newWire)
        val output = logs.resolve("nov07-counted-pm01-gemini-reaudit-review-${runtimeSha.take(16)}.json")
        write(output, mapOf("schema" to "counted-referent-reaudit-dry-review-v1", "caseId" to "pm-01",
            "provider" to "gemini", "instructionSha256" to sha256(instruction), "originalWireSha256" to sha256(encodeJson(JsonValue.Obj(originalWire)).toByteArray(Charsets.UTF_8)),
            "reauditedWireSha256" to sha256(encodeJson(JsonValue.Obj(newWire)).toByteArray(Charsets.UTF_8)),
            "originalAuditFingerprint" to originalFingerprint, "reauditArtifactSha256" to sha256(replayBytes),
            "sourceFixtureSha256" to sha256(instructionsBytes), "requestsSha256" to sha256(requestsBytes),
            "catalogueSha256" to sha256(catalogueBytes), "runtimeJarSha256" to runtimeSha,
            "originalProjection" to oldProjection, "reauditedProjection" to newProjection,
            "originalDryOutcome" to oldOutcome, "originalDryRequest" to oldRequest,
            "reauditedDryOutcome" to newOutcome, "reauditedDryRequest" to newRequest))
    }

    private fun read(path: Path): ByteArray {
        require(path.toRealPath() == path && Files.isRegularFile(path))
        return Files.readAllBytes(path)
    }
    private fun parse(bytes: ByteArray) = obj(JsonParser(bytes.toString(Charsets.UTF_8)).parseStrict())
    private fun pinned(path: Path, digest: String?): ByteArray = read(path).also {
        require(sha256(it) == digest) { "Incorrect pin for ${path.fileName}" }
    }
    private fun write(path: Path, value: Map<String, Any?>) =
        Files.write(path, encodeJson(shelfJson(value)).toByteArray(Charsets.UTF_8), java.nio.file.StandardOpenOption.CREATE_NEW)

    /** Exposed Standard comparator: no inferred rows, user preferences, model, network, or gold. */
    @Test
    fun exposedEverydayStandardDryReview() {
        val stage = System.getenv("BETA_EVERYDAY_STANDARD_STAGE")
        assumeTrue("Opt in to the exposed Standard comparator", stage != null)
        require(stage in setOf("requests", "reviews"))
        val logs = findRepositoryRoot(Paths.get(System.getProperty("user.dir"))).toRealPath().resolve("logs/model_benchmark_oct03")
        fun packet(kind: String) = logs.resolve("nov09_everyday_blind_standard_${kind}_std1.json")
        val fixture = "a34a834b2fbd9f8aff91c6e8c01e9f67cfc599d812f09ee3ee7d24e15e536e28"
        val inputs = "794697b9d85598f3c98221ed1eccbacd0bd17b0144e1c156d3b305997ea8e06f"
        val runtime = "e4f27cafb6ced921d884521e27c2d3a40c94e5dcf1b5316452a43ceac8c22728"
        pinned(logs.parent.parent.resolve("app/build/intermediates/runtime_app_classes_jar/debug/bundleDebugClassesToRuntimeJar/classes.jar"), runtime)
        val cases = arr(parse(pinned(logs.resolve("nov09-everyday-blind-instructions-only.json"), inputs))["cases"]).map(::obj)
        require(cases.size == 12 && cases.all { it.keys == setOf("id", "instruction") } && cases.map { it["id"] }.distinct().size == 12)
        val binding = sha256(listOf("nov09-everyday-standard-exposed-std1", fixture, inputs, runtime).joinToString(":"))
        val requests = mutableListOf<Map<String, Any?>>()
        val preparations = cases.map { case ->
            val source = str(case["instruction"])
            val items = prepareSwiggyMcpItems(source) { null }
            val hold = when {
                hasExplicitGroceryIntentProductOperationCue(source) -> "product_operation_held"
                items.isEmpty() -> "no_products_prepared"
                swiggyMcpItemValidationMessage(source, items) != null -> "standard_validation_held"
                else -> null
            }
            val projection = if (hold == null) {
                // startStandardPreparation clears interpretation. fetchRecommendationChunk therefore passes
                // no audited sourceItems, nor seller provider. Fail closed outside this one-chunk panel.
                require(items.size <= SWIGGY_RECOMMENDATION_BATCH_SIZE && items.none { it.hasAuditedIntent() })
                shelfProjection(items, null).also { requests += mapOf("id" to str(case["id"]), "body" to it.body) }
            } else null
            Triple(items, projection, hold)
        }
        val request = mapOf("schema" to "controlled-shelf-requests-v1", "runBinding" to binding, "rows" to requests)
        if (stage == "requests") { write(packet("requests"), request); return }
        val reqBytes = read(packet("requests"))
        require(parse(reqBytes) == obj(shelfJson(request)))
        val catSha = requireNotNull(System.getenv("BETA_EVERYDAY_STANDARD_CATALOGUE_SHA256"))
        val catalogue = parse(pinned(packet("catalogue"), catSha))
        require(str(catalogue["schema"]) == "controlled-shelf-catalogue-v1" && str(catalogue["runBinding"]) == binding &&
            str(catalogue["shelfSha256"]) == fixture && str(catalogue["requestsSha256"]) == sha256(reqBytes) &&
            catalogue["omittedSku"] == JsonValue.Null)
        val rows = arr(catalogue["rows"]).map(::obj)
        require(rows.map { str(it["id"]) } == requests.map { it["id"] } && rows.all { integer(it["sellerRequiredRows"]) == 0 })
        val batches = rows.associate { str(it["id"]) to it["batch"] }
        val outcomes = cases.zip(preparations).map { (case, result) ->
            val (items, projection, hold) = result
            val id = str(case["id"])
            val observed = if (projection == null) mapOf("outcome" to hold, "rows" to emptyList<Any>(), "requestedItems" to null)
                else observedShelfReview(GroceryIntentPreparation(items, emptyList()), projection, batches[id]) { selected ->
                    selected.review?.let { review ->
                        val previews = items.indices.map { i -> swiggyPreviewItemFromParsedItem(selected.picked.getValue(i), selected.checked[i]) }
                        require(review.requestedItems.isNotEmpty() && review.requestedItems == consolidateSwiggyRequestedItems(previews))
                    }
                }
            mapOf("id" to id, "instructionSha256" to sha256(str(case["instruction"])), "parsedCount" to items.size) + observed
        }
        write(packet("reviews"), mapOf("schema" to "retail-everydayBlind-dev-reviews-v1", "provider" to "standard",
            "fixtureSha256" to fixture, "sourceInputsSha256" to inputs, "runtimeJarSha256" to runtime, "requestsSha256" to sha256(reqBytes),
            "catalogueSha256" to catSha, "runBinding" to binding, "denominator" to cases.size, "cases" to outcomes))
    }

    /** Detached, gold-free first-attempt panel. Only the post-review scorer can open the oracle. */
    @Test
    fun prospectiveMarketThroughActualInterpretedDryReview() {
        val prefix = "BETA_PROSPECTIVE_MARKET_"
        val provider = System.getenv(prefix + "PROVIDER").orEmpty()
        assumeTrue("Opt in to the frozen prospective market", provider.isNotEmpty())
        require(provider in setOf("openai", "gemini"))
        val run = System.getenv(prefix + "RUN")
        require(run in setOf("requests", "reviews", "assessed_reviews", "assessed_evidence"))
        val evidence = run == "assessed_evidence"
        val assessed = run == "assessed_reviews" || evidence
        val root = findRepositoryRoot(Paths.get(System.getProperty("user.dir"))).toRealPath()
        val logs = root.resolve("logs/model_benchmark_oct03")
        require(logs.toRealPath() == logs)
        fun log(part: String, paired: Boolean = false) = logs.resolve(
            "nov07_prospective_market_${part}_$provider" + (if (paired) "_assessed" else "") + ".json")
        fun fixture(part: String) = root.resolve("scripts/fixtures/nov07_prospective_market_$part.json")
        val manifestSha = requireNotNull(System.getenv(prefix + "MANIFEST_SHA256"))
        val manifest = parse(pinned(fixture("manifest"), manifestSha))
        val schema = "prospective-market-reviews-v1"
        require(str(manifest["schema"]) == "prospective-market-manifest-v1")
        val ids = arr(manifest["caseIds"]).map(::str)
        require(ids.size == 8 && ids.distinct().size == ids.size && ids.all { RUN_SUFFIX.matches(it) })
        val instructionSha = str(manifest["instructionSha256"])
        val sources = parse(pinned(fixture("instructions"), instructionSha))
        require(sources.keys == setOf("cases"))
        val cases = arr(sources["cases"]).map(::obj)
        require(cases.all { it.keys == setOf("id", "instruction") } && cases.map { str(it["id"]) } == ids)
        val shelfSha = str(manifest["shelfSha256"])
        pinned(fixture("shelf"), shelfSha) // Only hash it. The bridge owns catalogue generation.
        val runtimeSha = str(manifest["runtimeJarSha256"])
        val replayRuntimeSha = if (evidence) "d454d5c57fc6d884a6dbde20dfe0154a75572cc5be0cfaded0da86793cba3536" else runtimeSha
        pinned(root.resolve("app/build/intermediates/runtime_app_classes_jar/debug/bundleDebugClassesToRuntimeJar/classes.jar"), replayRuntimeSha)
        val modelSha = requireNotNull(System.getenv(prefix + "MODEL_SHA256"))
        val model = parse(pinned(logs.resolve("nov07-prospective-market-$provider-first-dev.json"), modelSha))
        val requestedModel = str(obj(manifest["providerModels"])[provider])
        val runtime = obj(model["runtime_metadata"])
        require(str(manifest["promptSha256"]) == "0cfec9164415d99133068d48efd939e5e6ec77c9bebf23a907ca508570a5b3e1" &&
            runtime["context_generation_prompt_sha256"] == manifest["promptSha256"] && str(runtime["contract_version"]) == CONTRACT)
        require(str(model["artifact_type"]) == "runtime_intent_dev_benchmark" && integer(model["artifact_version"]) == 1 &&
            "resume_ledger" !in model && str(model["classification"]) == "DEV ONLY - NOT QUALIFICATION" &&
            str(model["contract_version"]) == CONTRACT && str(model["requested_model"]) == requestedModel &&
            str(model["provider"]) == provider && str(model["requested_provider"]) == provider && integer(model["denominator"]) == ids.size)
        val attempts = arr(model["cases"]).map(::obj)
        require(attempts.map { str(it["case_id"]) } == ids && attempts.map { str(it["original_case_id"]) } == ids)
        val binding = sha256(listOf(schema, provider, manifestSha, modelSha, runtimeSha).joinToString(":"))
        val requests = mutableListOf<Map<String, Any?>>()
        val held = mutableListOf<String>()
        val preparedCases = cases.mapIndexed { i, row ->
            val source = str(row["instruction"])
            val attempt = attempts[i]
            require(source.isNotBlank() && source.length <= 6000 && sha256(source) == str(attempt["case_input_sha256"]) &&
                str(attempt["requested_model"]) == requestedModel && str(attempt["provider"]) == provider &&
                str(attempt["requested_provider"]) == provider)
            val (prepared, reason) = prepareShelfAttempt(attempt, source)
            val projection = prepared?.let { shelfProjection(it.items, provider) }
            if (projection == null) held += ids[i] else requests += mapOf("id" to ids[i], "body" to projection.body)
            Triple(prepared, projection, reason)
        }
        val requestPacket = mapOf("schema" to "prospective-market-requests-v1", "manifestSha256" to manifestSha,
            "runBinding" to binding, "rows" to requests, "heldIds" to held)
        if (run == "requests") { write(log("requests"), requestPacket); return }
        val reqBytes = read(log("requests"))
        require(obj(shelfJson(requestPacket)) == parse(reqBytes)) { "Rebuilt request differs from frozen input" }
        val catBytes = read(log("catalogue", paired = assessed))
        val catalogue = parse(catBytes)
        require(str(catalogue["schema"]) == "controlled-shelf-catalogue-v1" && str(catalogue["provider"]) == provider &&
            str(catalogue["runBinding"]) == binding && str(catalogue["requestsSha256"]) == sha256(reqBytes) &&
            str(catalogue["manifestSha256"]) == manifestSha && catalogue["omittedSku"] == JsonValue.Null &&
            integer(catalogue["denominator"]) == ids.size && catalogue["caseIds"] == manifest["caseIds"] &&
            arr(catalogue["heldIds"]).map(::str) == held && listOf("instructionSha256", "shelfSha256",
                "backendModuleSha256", "bridgeSha256").all { str(catalogue[it]) == str(manifest[it]) })
        val returned = arr(catalogue["rows"]).map(::obj)
        require(returned.map { str(it["id"]) } == requests.map { it["id"] })
        val pairing = if (!assessed) emptyMap() else {
            val baselineSha = requireNotNull(System.getenv(prefix + "BASELINE_SHA256"))
            val baseline = parse(pinned(log("catalogue"), baselineSha))
            val assessorSha = "c98ec499f39d455e3354b0ef58e19935798e5029ee1390224b40d0f3cb69bec2"
            pinned(root.resolve("scripts/controlled_shelf_model_dev.py"), assessorSha)
            require(catalogue["baselineCatalogueSha256"] == JsonValue.Str(baselineSha) &&
                catalogue["assessorSha256"] == JsonValue.Str(assessorSha) &&
                (baseline - "rows").all { (key, value) -> catalogue[key] == value })
            val requiredCounts = preparedCases.mapIndexedNotNull { n, (_, projection, _) ->
                projection?.let { ids[n] to it.seller.orEmpty().count { requirement -> requirement != null } }
            }.toMap()
            validatePairedSellerEvidence(catalogue, baseline, provider, requestedModel,
                str(obj(manifest["profiles"])[provider]), requiredCounts)
            mapOf("diagnostic" to "paired_exposed_dev_not_first_attempt", "baselineCatalogueSha256" to baselineSha)
        }
        val batches = returned.associate { str(it["id"]) to it["batch"] }
        val gateRows = mutableMapOf<String, List<Map<String, Any?>>>()
        val outcomes = ids.mapIndexed { i, id ->
            val (prepared, projection, reason) = preparedCases[i]
            val base = mapOf("id" to id, "providerStatus" to str(attempts[i]["status"]))
            if (prepared == null || projection == null) return@mapIndexed base +
                mapOf("outcome" to reason, "rows" to emptyList<Any>(), "requestedItems" to null)
            base + observedShelfReview(prepared, projection, batches[id]) { if (evidence) gateRows[id] = assessedGateRows(it) }
        }
        val metadata = mapOf("schema" to schema, "provider" to provider, "manifestSha256" to manifestSha,
            "modelSha256" to modelSha, "runtimeJarSha256" to runtimeSha, "instructionSha256" to instructionSha,
            "shelfSha256" to shelfSha, "requestsSha256" to sha256(reqBytes), "catalogueSha256" to sha256(catBytes),
            "runBinding" to binding, "denominator" to ids.size)
        if (!evidence) { write(log("reviews", paired = assessed), metadata + ("cases" to outcomes) + pairing); return }

        // Frozen observed reviews, never gold; compare only AFTER building all new dry reviews.
        val originalSha = if (provider == "openai") "1e6ffef07a1785f9c95fbb3926ce3eab43d09fc741ad36b3f60e6dc97c49a0a6"
            else "1aeebba9f155580d60adec2823b4d1c2deeb9344d093008f02acd837c33b837a"
        val original = parse(pinned(log("reviews", paired = true), originalSha))
        require(original - "cases" == obj(shelfJson(metadata + pairing))) { "Frozen assessed review inputs differ" }
        val previous = arr(original["cases"])
        require(previous.map { str(obj(it)["id"]) } == ids)
        val comparisons = outcomes.mapIndexed { i, current ->
            mapOf("id" to ids[i], "outcome" to current["outcome"], "originalOutcome" to str(obj(previous[i])["outcome"]),
                "matchesFrozenDryReview" to (shelfJson(current) == previous[i]), "rows" to gateRows[ids[i]].orEmpty())
        }
        write(log("evidence", paired = true), (metadata - "runtimeJarSha256") + pairing + mapOf(
            "schema" to "prospective-market-assessed-gates-v1", "diagnostic" to "exposed_current_runtime_not_original_run",
            "originalRuntimeJarSha256" to runtimeSha, "replayRuntimeJarSha256" to replayRuntimeSha,
            "originalReviewSha256" to originalSha, "cases" to comparisons))
    }

    private fun assessedGateRows(selection: ShelfSelection): List<Map<String, Any?>> = selection.checked.mapIndexed { i, item ->
        val rec = selection.recommendations[i]
        val usable = swiggyUsableCandidates(item, rec)
        val requirement = validatedSellerPropertyRequirement(item)
        require(rec.candidates.size <= SWIGGY_MAX_CANDIDATES) { "Unexpected frozen diagnostic response size" }
        mapOf("queryIndex" to i, "candidateCount" to rec.candidates.size, "batchHold" to swiggyIntentQuantityIssue(item, rec),
            "needsExactHealthProduct" to swiggyNeedsExactHealthProduct(item), "candidates" to rec.candidates.mapIndexed { j, offer ->
                val resolution = when (val q = resolveSwiggyCartQuantity(item, offer)) {
                    is SwiggyCartQuantityResolution.Exact -> mapOf("kind" to "exact", "cartUnits" to q.cartUnits)
                    is SwiggyCartQuantityResolution.RetailProposal -> mapOf("kind" to "retail_proposal", "cartUnits" to q.cartUnits)
                    is SwiggyCartQuantityResolution.Held -> mapOf("kind" to "held", "reason" to q.reason)
                }
                val primary = offer.variant?.takeIf { it.isNotBlank() }?.let { offer.label.removeSuffix(" · $it") } ?: offer.label
                mapOf("candidateIndex" to j, "sku" to offer.skuId, "allowed" to isSwiggyCandidateAllowed(item, offer),
                    "catalogueContentMatches" to swiggyCatalogueContentMatches(item, offer),
                    "identityMatches" to swiggyMatchesProductIdentity(item, swiggyCandidateLabel(offer), listOf(primary) + swiggyRawCatalogueFields(offer).drop(1)),
                    "dietaryFormsAgree" to swiggyDietaryFormsAgree(item, offer, primary),
                    "sellerReceiptMatches" to requirement?.let { offer.sellerAssessment?.matches(it, offer) == true },
                    "sourceNameMatchesTitle" to item.auditedIntent()?.merchandise?.matchesSourceName(primary),
                    "sourceNameMatchesMakerAndTitle" to item.auditedIntent()?.let { offer.sellerAssessment?.namesMerchandise(it, offer, primary) },
                    "netContentsConfirmed" to item.auditedIntent()?.let { offer.auditedVariantNetContents(it) != null },
                    "quantity" to resolution, "usable" to usable.any { it === offer }, "selected" to (selection.picked[i] === offer))
            })
    }

    private fun validatePairedSellerEvidence(
        catalogue: Map<String, JsonValue>, baseline: Map<String, JsonValue>, provider: String, model: String,
        profile: String, requiredCounts: Map<String, Int>,
    ) {
        val meta = obj(catalogue["sellerAssessment"])
        require(str(catalogue["diagnostic"]) == "paired_exposed_dev_not_first_attempt" &&
            str(meta["mode"]) == "paired_prospective_seller_assessment_dev" &&
            str(meta["provider"]) == provider && str(meta["model"]) == model && str(meta["profile"]) == profile &&
            str(meta["policyVersion"]) == SwiggySellerAssessment.POLICY &&
            str(meta["policySha256"]) == "4677b763a6e7835249ec1a03a52bac3085febb2b1b922edf06b3912a580f1381")
        val budget = integer(meta["callBudget"])
        val rows = arr(catalogue["rows"]).map(::obj)
        val controls = arr(baseline["rows"]).map(::obj)
        require(budget in 1..4 && rows.map { str(it["id"]) } == controls.map { str(it["id"]) })
        var attempts = 0
        var successes = 0
        for ((row, control) in rows.zip(controls)) {
            val required = requiredCounts.getValue(str(row["id"]))
            require(integer(row["sellerRequiredRows"]) == required && row["sellerRequiredRows"] == control["sellerRequiredRows"] &&
                str(row["sellerAssessmentMode"]) == (if (required > 0) "production_model" else "not_required") &&
                str(control["sellerAssessmentMode"]) == (if (required > 0) "offline_unknown_only" else "not_required"))
            val batch = obj(row["batch"])
            val old = obj(control["batch"])
            require(batch - "results" == old - "results")
            val results = arr(batch["results"]).map(::obj)
            val original = arr(old["results"]).map(::obj)
            require(results.size == original.size && results.count { it["sellerProperties"] is JsonValue.Obj } == required)
            var receipts = 0
            for ((result, before) in results.zip(original)) {
                if (before["sellerProperties"] !is JsonValue.Obj) { require(result == before); continue }
                val mutable = setOf("candidates", "suggested", "warnings", "requiresConfirmation")
                require((result - mutable) == (before - mutable) && arr(before["candidates"]).isEmpty() &&
                    before["suggested"] == JsonValue.Null)
                val offers = arr(result["candidates"]).map(::obj)
                require(offers.all { it["sellerAssessment"] is JsonValue.Obj })
                receipts += offers.size
            }
            val stats = obj(row["sellerAssessmentCoverage"])
            val calls = integer(stats["attempts"])
            val submitted = integer(stats["offersSubmitted"])
            val validated = integer(stats["offersValidated"])
            val supported = integer(stats["offersSupported"])
            require(calls in 0..1 && submitted in 0..40 && validated in 0..submitted && supported in 0..validated &&
                receipts == integer(stats["wireReceipts"]) && receipts <= supported)
            val outcome = str(stats["outcome"])
            require((outcome == "not_required") == (required == 0))
            when (outcome) {
                "validated" -> { require(calls == 1 && submitted > 0 && validated == submitted); successes++ }
                "not_required", "no_eligible_packet", "budget_withheld", "provider_unavailable" ->
                    require(calls == 0 && submitted == 0)
                "provider_timeout", "provider_http_error", "provider_transport_error", "invalid_provider_response", "failed_or_invalid" ->
                    require(calls == 1 && submitted > 0 && validated == 0)
                else -> error("Unrecognized seller coverage outcome")
            }
            attempts += calls
        }
        require(attempts <= budget && integer(meta["callsAttempted"]) == attempts && integer(meta["callsValidated"]) == successes)
    }

    /** Price is an observation from exactly one returned offer, not a selection input or an expected value. */
    private fun selectedShelfPrice(row: JsonValue, picked: RecommendationCandidate): JsonValue.Num? {
        val sku = picked.skuId?.takeIf { it.isNotBlank() } ?: return null
        if (picked.spinId.isBlank()) return null
        val candidates = ((row as? JsonValue.Obj)?.members?.get("candidates") as? JsonValue.Arr)?.items ?: return null
        val match = candidates.filterIsInstance<JsonValue.Obj>().singleOrNull {
            it.members["spinId"] == JsonValue.Str(picked.spinId) && it.members["skuId"] == JsonValue.Str(sku)
        } ?: return null
        return (match.members["price"] as? JsonValue.Num)?.takeIf { it.raw.toBigDecimalOrNull()?.signum() == 1 }
    }

    private fun prepareShelfAttempt(row: Map<String, JsonValue>, source: String): Pair<GroceryIntentPreparation?, String> {
        if (str(row["status"]) != "ok") return null to "provider_not_prepared"
        return try {
            GroceryIntentInterpretedReview.parse(encodeJson(requireNotNull(row["result"])), source).prepareForReview() to "prepared"
        } catch (_: IntentNeedsReviewException) { null to "interpretation_held" }
          catch (_: IllegalArgumentException) { null to "invalid_wire" }
          catch (_: IllegalStateException) { null to "invalid_wire" }
    }

    private class ShelfProjection(val queries: List<String>, val fields: SwiggyMcpClient.RecommendationBatchFields) {
        val body get() = fields.body
        val seller get() = body["sellerProperties"] as? List<*>
    }

    // These are production resource projections, not a test of HTTP transport or the JSONObject serializer.
    private fun shelfProjection(items: List<ParsedItem>, provider: String?): ShelfProjection {
        val queries = items.map(::swiggyRecommendationQuery)
        val phrases = items.map { it.strictMatchPhrase }
        val audited = items.takeIf { provider != null }
        return ShelfProjection(queries, SwiggyMcpClient.recommendationBatchFields("synthetic-address", queries, phrases,
            items.map { it.ingredientProvenance }, audited, provider?.let { selected ->
                GroceryIntentProvider.entries.single { it.requestValue == selected }
            }, quantityRolesEnabled = System.getenv("BETA_TEST_QUANTITY_ROLES") == "true"))
    }

    private data class ShelfSelection(val recommendations: List<Recommendations>, val checked: List<ParsedItem>,
        val picked: Map<Int, RecommendationCandidate>, val review: SwiggyCartReviewRequest?)

    private fun observedShelfReview(prepared: GroceryIntentPreparation, projection: ShelfProjection, batch: JsonValue?,
        observe: (ShelfSelection) -> Unit = {}): Map<String, Any?> {
        val selection = try {
            batch?.let { shelfDryReview(prepared, projection, it) }
        } catch (_: IllegalArgumentException) { null } catch (_: IllegalStateException) { null }
        if (selection == null) return mapOf("outcome" to "catalogue_not_returned_or_invalid",
            "rows" to List(prepared.items.size) { null }, "requestedItems" to null)
        observe(selection)
        val rawResults = arr(obj(requireNotNull(batch))["results"])
        val rows = selection.checked.mapIndexed { n, item -> selection.picked[n]?.let { candidate ->
            val selected = swiggyPreviewItemFromParsedItem(candidate, item)
            mapOf("sku" to selected.skuId, "cartUnits" to selected.quantity, "price" to selectedShelfPrice(rawResults[n], candidate))
        } }
        return mapOf("outcome" to if (selection.review == null) "held_or_incomplete" else "dry_review_built",
            "rows" to rows, "requestedItems" to selection.review?.requestedItems?.map { mapOf("sku" to it.skuId, "cartUnits" to it.quantity) })
    }

    private fun shelfDryReview(prepared: GroceryIntentPreparation, projection: ShelfProjection, response: JsonValue): ShelfSelection {
        val recs = projection.fields.parse(encodeJson(response))
        require(areSwiggyRecommendationsOrdered(recs, projection.queries))
        val checked = prepared.items.mapIndexed { i, item -> assessSwiggyIntentQuantity(item, recs[i]) }
        val picked = checked.mapIndexedNotNull { i, item ->
            swiggyUsableCandidates(item, recs[i]).takeIf { it.isNotEmpty() }?.let { usable ->
                i to swiggyDefaultSuggestion(item, usable, recs[i].suggested) }
        }.toMap()
        return ShelfSelection(recs, checked, picked, SwiggyCartReviewRequest.build(checked, picked, emptySet(), prepared.auditedBasket))
    }

    /** Strict, read-only companion to the historical ranked/scalar dry score. No gold, tap or cart call. */
    @Suppress("unused") // Offline harness invokes this exact method by reflection.
    private fun pricedPreviewFromShelf(prepared: GroceryIntentPreparation, projection: ShelfProjection,
        response: JsonValue): Map<String, Any?> = evaluatePricedShelf(prepared,projection,response,null)

    /** Targets represent a hypothetical, explicit tap on a current shop offer; not automatic membership or consent. */
    @Suppress("unused")
    private fun spentChosenPreviewFromShelf(prepared: GroceryIntentPreparation, projection: ShelfProjection,
        response: JsonValue, targets: JsonValue): Map<String,Any?> =
        evaluatePricedShelf(prepared,projection,response,(targets as? JsonValue.Arr)?.items?.map { (it as? JsonValue.Str)?.value }.orEmpty())

    private fun evaluatePricedShelf(prepared: GroceryIntentPreparation, projection: ShelfProjection,
        response: JsonValue, tapTargets: List<String?>?): Map<String, Any?> {
        val items = prepared.items
        val rows = MutableList<Map<String,Any?>?>(items.size) { null }
        val holds = MutableList(items.size) { "NOT_REACHED" }
        fun result(outcome: String, rendered: Int = 0, blocked: Boolean = false): Map<String,Any?> =
            mapOf("outcome" to outcome, "rows" to rows, "rowHolds" to holds, "renderedPriceRows" to rendered,
                "addDisabled" to blocked, "cartAuthority" to false)
        if (items.isEmpty() || prepared.auditedBasket == null || !auditedIntentBasketMatches(items, expected = prepared.auditedBasket) ||
            prepared.unresolvedText.isNotEmpty() || prepared.excludedText.isNotEmpty() || prepared.fulfillmentConstraints.isNotEmpty() ||
            prepared.sharedGroupNotes.isNotEmpty() || prepared.itemReviewConcerns.isNotEmpty() || prepared.inputRepair != null)
            return result("source_not_complete")
        // Re-derive all Android request fields (not just the query string). A different source/seller
        // projection, even for a coincidentally identical shopping term, cannot upgrade this reply.
        val provider = projection.body["sellerAssessmentProvider"] as? String
        val rebuilt = shelfProjection(items, provider ?: "openai") // Provider is omitted on the wire when no seller requirements exist.
        if (projection.queries != rebuilt.queries || projection.body != rebuilt.body) return result("request_not_bound")
        fun clean(v: JsonValue): Boolean = when (v) {
            is JsonValue.Obj -> v.duplicateKeys.isEmpty() && v.members.values.all(::clean)
            is JsonValue.Arr -> v.items.all(::clean)
            else -> true
        }
        if (!clean(response)) return result("invalid_shelf")
        val raw = ((response as? JsonValue.Obj)?.members?.get("results") as? JsonValue.Arr)?.items ?: return result("invalid_shelf")
        val recs = try { SwiggyMcpClient.reconcileCatalogueVetoes(rebuilt.fields.parse(encodeJson(response))) }
            catch (_: IllegalArgumentException) { return result("invalid_shelf") }
            catch (_: IllegalStateException) { return result("invalid_shelf") }
        if (!areSwiggyRecommendationsOrdered(recs,projection.queries) || raw.size != items.size) return result("misaligned_shelf")
        val checked = items.mapIndexed { i,item -> assessSwiggyIntentQuantity(item,recs[i]) }
        val picked = mutableMapOf<Int,RecommendationCandidate>()
        val previews = mutableListOf<SwiggyMcpClient.RequestedItem>()
        val lines = checked.mapIndexed { i,item ->
            val rec = recs[i]
            val eligible = swiggyUsableCandidates(item,rec,Int.MAX_VALUE)
            val chosen = swiggyAutomaticPackChoice(item,eligible,rec.suggested)
            val readings = if (eligible.isEmpty()) swiggyProductReadingReviewOffers(item,rec) else null
            val offers = readings?.map { it.candidate } ?: eligible
            val quantities = readings?.map { it.units } ?: offers.map { swiggyPreviewItemFromParsedItem(it,item).quantity }
            val labels = offers.mapIndexed { n,c -> swiggyIdentityListing(c) + " — " +
                swiggyPackPriceLine(quantities[n],c,swiggyOfferedPackMeasure(item,c)) }
            val q = chosen?.let { resolveSwiggyCartQuantity(item,it) as? SwiggyCartQuantityResolution.Exact }
            val direct = ((raw[i] as? JsonValue.Obj)?.members?.get("candidates") as? JsonValue.Arr)?.items
                .orEmpty().filterIsInstance<JsonValue.Obj>()
            val spin = chosen?.spinId?.let(JsonValue::Str)
            val sku = chosen?.skuId?.let(JsonValue::Str)
            val exactOffer = direct.singleOrNull { it.members["spinId"] == spin && it.members["skuId"] == sku }
            val quote = chosen?.let { c -> c.catalogueUnitPrice?.takeIf { it.belongsTo(c) } }
            holds[i] = when {
                rec.candidates.isEmpty() -> "NO_OFFERS"
                eligible.isEmpty() -> "NO_ELIGIBLE_OFFER"
                chosen == null -> "EXPLICIT_CHOICE_REQUIRED"
                q == null || q.cartUnits !in 1..100 -> "QUANTITY_NOT_EXACT"
                sku == null || exactOffer == null || eligible.count { it == chosen } != 1 ||
                    direct.count { it.members["spinId"] == spin } != 1 || direct.count { it.members["skuId"] == sku } != 1 ||
                    recs.any { row -> (row.candidates + listOfNotNull(row.suggested)).any {
                        (it.spinId == chosen.spinId) != (it.skuId == chosen.skuId) } } -> "SKU_NOT_UNIQUE"
                quote == null || SwiggyShelfUnitPrice.read(exactOffer) != quote -> "NO_BOUND_UNIT_PRICE"
                else -> {
                    val preview = swiggyPreviewItemFromParsedItem(chosen,item)
                    if (preview.quantity != q.cartUnits || preview.spinId != chosen.spinId || preview.skuId != chosen.skuId)
                        "PREVIEW_MISMATCH" else {
                        picked[i] = chosen; previews += preview
                        rows[i] = mapOf("sku" to chosen.skuId,"units" to q.cartUnits,"paise" to quote.amountPaise.toInt())
                        "PASS"
                    }
                }
            }
            SwiggyPackReviewLine(i,swiggyDisplayItem(item),offers,chosen,readings != null || offers.size > 1,
                labels,quantities,originalProductRequest = readings?.let { item.rawText },productReadings = readings.orEmpty())
        }
        if (tapTargets != null) return spentTapReadback(checked,prepared,lines,raw,recs,tapTargets)
        val screen = swiggyInlinePackReviewScreen(lines,{ _,_ -> error("No shopper action") },{}, {})
        val disabled = screen.primary == null && screen.blockedPrimaryLabel == "Add to cart"
        if (!disabled || screen.rows.size != items.size) return result("unsafe_or_incomplete_review_model")
        var rendered = 0
        picked.forEach { (i,c) ->
            val n = requireNotNull(rows[i]?.get("units") as? Int)
            val paise = requireNotNull(c.catalogueUnitPrice).amountPaise
            val expected = "${showSwiggyRupees(paise)} each · ${showSwiggyRupees(paise * n)} for $n"
            val detail = screen.rows[i].detail.orEmpty()
            val wanted = swiggyIdentityListing(c) + " — " + expected
            if (detail == wanted || detail.startsWith("$wanted · ")) rendered++
            else { holds[i] = "PRICE_LINE_NOT_RENDERED"; rows[i] = null }
        }
        if (holds.any { it != "PASS" }) return result("held_or_incomplete",rendered,disabled)
        val request = SwiggyCartReviewRequest.build(checked,picked,emptySet(),prepared.auditedBasket)
        if (picked.values.map { it.spinId }.distinct().size != items.size || picked.values.map { it.skuId }.distinct().size != items.size ||
            request == null || request.quantityProposals.isNotEmpty() || request.requestedItems != previews)
            return result("whole_review_not_bound",rendered,disabled)
        return result("whole_exact_priced_preview",rendered,disabled)
    }

    private fun spentTapReadback(items: List<ParsedItem>, prepared: GroceryIntentPreparation,
        initial: List<SwiggyPackReviewLine>, raw: List<JsonValue>, recs: List<Recommendations>, targets: List<String?>): Map<String,Any?> {
        var lines = initial
        val rows = MutableList<Map<String,Any?>?>(items.size) { null }
        val holds = MutableList(items.size) { "NOT_REACHED" }
        val selected = mutableMapOf<Int,RecommendationCandidate>()
        var taps = 0
        fun screen() = swiggyInlinePackReviewScreen(lines,{ i,c ->
            val line = lines.single { it.index == i }
            val offer = requireNotNull(c)
            val j = line.offers.indices.single { line.offers[it] === offer }
            val receipt = line.productReadings.single { it.belongsTo(items[i],offer) }
            check(line.selected == null && line.needsChoice && line.canChooseIdentityOffer(j) && receipt.units == line.quantities[j])
            lines = lines.map { if (it.index == i) it.copy(selected=offer) else it }
            selected[i] = offer; taps++
        },{}, {})
        fun disabled(s: SwiggyStepScreen) = s.primary == null && s.blockedPrimaryLabel == "Add to cart" && s.rows.size == items.size
        val targetCountValid = targets.size == items.size && targets.filterNotNull().distinct().size == targets.filterNotNull().size
        val allOffers = recs.flatMap { it.candidates + listOfNotNull(it.suggested) }
        var allDisabled = true
        for (i in items.indices) {
            val line = lines[i]
            val view = screen()
            allDisabled = allDisabled && disabled(view)
            holds[i] = "TARGET_VECTOR_INVALID"
            if (!targetCountValid || !allDisabled) continue
            holds[i] = "NO_UNIQUE_CURRENT_PRODUCT_READING"
            val sku = targets[i]?.takeIf { it.isNotBlank() } ?: continue
            if (line.originalProductRequest == null || line.selected != null) continue // No auto or pack default becomes a shopper tap.
            val j = line.offers.indices.singleOrNull { line.offers[it].skuId == sku } ?: continue
            val c = line.offers[j]
            val receipt = line.productReadings.singleOrNull { it.belongsTo(items[i],c) } ?: continue
            val n = receipt.units.takeIf { it in 1..20 && it == line.quantities[j] } ?: continue
            holds[i] = "SKU_OR_PRICE_NOT_BOUND"
            val candidates = (((raw[i] as? JsonValue.Obj)?.members?.get("candidates") as? JsonValue.Arr)?.items ?: continue)
            val direct = candidates.filterIsInstance<JsonValue.Obj>().singleOrNull { it.members["skuId"] == JsonValue.Str(sku) } ?: continue
            if (direct.members["spinId"] != JsonValue.Str(c.spinId) || candidates.filterIsInstance<JsonValue.Obj>()
                    .count { it.members["spinId"] == JsonValue.Str(c.spinId) } != 1 ||
                allOffers.any { (it.spinId == c.spinId) != (it.skuId == sku) }) continue
            val quote = c.catalogueUnitPrice?.takeIf { it.belongsTo(c) && it == SwiggyShelfUnitPrice.read(direct) } ?: continue
            if (!line.canChooseIdentityOffer(j)) continue
            holds[i] = "NO_UNTICKED_AFFIRMATIVE"
            val label = "Yes, I want " + swiggyIdentityListing(c)
            val control = view.rows[i].inlinePackChoices.singleOrNull { it.label == label && !it.selected } ?: continue
            val text = "Shop sells: " + swiggyIdentityListing(c) + " — " + swiggyPackPriceLine(n,c,null)
            val shown = view.rows[i].detail.orEmpty().lines()
            if (shown.none { it == text || it == "Option ${j+1}. $text" }) continue
            control.onClick()
            val after = screen()
            allDisabled = allDisabled && disabled(after)
            holds[i] = "TAP_NOT_RETAINED_OR_LINE_MISMATCH"
            if (!allDisabled || selected[i] !== c || after.rows[i].inlinePackChoices.singleOrNull { it.selected }?.label != label ||
                after.rows[i].detail != view.rows[i].detail || lines[i].selected !== c) continue
            rows[i] = mapOf("sku" to sku,"units" to n,"paise" to quote.amountPaise.toInt(),"linePaise" to (quote.amountPaise*n))
            holds[i] = "TAPPED_AND_PRICED"
        }
        val final = screen()
        val complete = targetCountValid && rows.all { it != null } && selected.size == items.size && taps == items.size
        val total = rows.filterNotNull().sumOf { it["linePaise"] as Long }
        val subtotalVerified = complete && final.message.lines().any {
            it == "Verified item subtotal: ${showSwiggyRupees(total)}. Items still to review: 0." }
        val retained = complete && final.rows.indices.all { i -> final.rows[i].inlinePackChoices.singleOrNull { it.selected }?.label ==
            "Yes, I want " + swiggyIdentityListing(requireNotNull(selected[i])) }
        val noPlan = SwiggyCartReviewRequest.build(items,selected,emptySet(),prepared.auditedBasket) == null
        val safe = allDisabled && disabled(final)
        return mapOf("outcome" to if (complete && subtotalVerified && retained && noPlan && safe) "whole_explicit_priced_preview" else "held_or_partial",
            "rows" to rows,"rowHolds" to holds,"explicitTaps" to taps,"selectedRetained" to retained,
            "displayedSubtotalPaise" to total.takeIf { subtotalVerified },"addDisabled" to safe,"cartAuthority" to false,"localPlanAbsent" to noPlan)
    }

    private inner class SyntheticPricedRice {
        // Authored source proof; nothing in this synthetic control is a recorded provider answer.
        val source = "500 g rice"
        val prim = """{"text":"$source","start_utf16":0,"end_utf16":${source.length}}"""
        val claim = """{"name":"rice","quantity":500,"quantity_unit":"g","pack_value":null,"pack_unit":"unspecified","required":[],"excluded":[],"source_text":"$source","needs_clarification":false}"""
        val item = claim.dropLast(1) + ""","packaging":null,"supporting_text":[],"quantity_text":"500","pack_text":null}"""
        val wire = """{"contract_version":"grocery-intent-interpreted-v2","requires_review":true,"instruction":"$source","source_item_count":1,
            "claims":[$claim],"requirements":[[]],"rows":[{"row_index":0,"item":$item,"evidence":{"primary":$prim,"supporting":[]},
            "quantity_atom":{"text":"500","start_utf16":0,"end_utf16":3},"pack_atom":null,"unassigned_numeric":[],"requirements":[]}],"blocked_rows":[],"context":[],
            "audit":{"version":"value-audit-v3","request_fingerprint":"${"a".repeat(64)}","rows":[{"row_index":0,"issues":[],"quantity_role":"physical_total",
            "package_size_role":"unstated","packaging":null,"requirements":[]}],"source":[{"source":$prim,"role":"item","row_indices":[0]}]}}"""
        val prepared = GroceryIntentInterpretedReview.parse(wire,source).prepareForReview()
        val projection = shelfProjection(prepared.items,"openai")
        fun offer(sku: String = "rice", size: String = "250 g", amount: Int? = 12345,
            citedSku: String = sku, currency: String = "INR", outer: String? = null): Map<String,Any?> {
            val ids = mapOf("skuId" to sku,"spinId" to "spin-$sku")
            fun receipt(fields: Map<String,String>) = ids + mapOf("version" to 1,"source" to "search_variation","fields" to fields)
            val sizeFields = mapOf("variantName" to size) + (outer?.let { mapOf("quantityDescription" to it) } ?: emptyMap())
            return ids + mapOf("label" to if (outer == null) "Rice" else "Rice · $size","variant" to size,"price" to 77,
                "catalogueIngredients" to receipt(mapOf("displayName" to "Rice")+sizeFields),
                "catalogueQuantity" to receipt(sizeFields)) +
                (amount?.let { mapOf("catalogueUnitPrice" to (ids + mapOf("skuId" to citedSku,"version" to 1,
                    "source" to "search_variation_explicit_unit_rate","currency" to currency,"amountPaise" to it))) } ?: emptyMap())
        }
        fun response(vararg offers: Map<String,Any?>, suggested: Map<String,Any?>? = null): JsonValue {
            val row = mapOf("query" to projection.queries.single(),"ingredientPredicates" to emptyList<String>(),
                "candidates" to offers.toList()) + (suggested?.let { mapOf("suggested" to it) } ?: emptyMap())
            return shelfJson(mapOf("merchandiseEvidenceVersion" to 1,"ingredientPredicateVersion" to 1,"results" to listOf(row)))
        }
        fun check(value: JsonValue) = pricedPreviewFromShelf(prepared,projection,value)
    }

    @Test fun strictPricedPreviewRequiresOrdinaryChoiceSameSkuPriceAndExactLine() = with(SyntheticPricedRice()) {
        val normal = check(response(offer()))
        assertEquals("whole_exact_priced_preview",normal["outcome"])
        assertEquals(listOf(mapOf("sku" to "rice","units" to 2,"paise" to 12345)),normal["rows"])
        assertEquals(1,normal["renderedPriceRows"])
        assertEquals(true,normal["addDisabled"])
        assertEquals(false,normal["cartAuthority"])
        // A fresh consistent quote is not the former price; the external oracle compares exact observed paise.
        assertEquals(listOf(mapOf("sku" to "rice","units" to 2,"paise" to 12346)),check(response(offer(amount=12346)))["rows"])
        val scalarOnly = response(offer(amount=null))
        assertEquals("dry_review_built",observedShelfReview(prepared,projection,scalarOnly)["outcome"])
        listOf(
            scalarOnly, response(offer(amount=0)), response(offer(citedSku="other")),
            response(offer(currency="USD")), response(offer(),suggested=offer(amount=12800)),
            response(offer(),offer(sku="large",size="500 g"),suggested=offer()), response(offer(),offer()),
            response(offer(size="750 g")), response(),
        ).forEachIndexed { i,batch ->
            val out = check(batch)
            assertTrue("bad control $i",out["outcome"] != "whole_exact_priced_preview")
            assertEquals("bad control $i",listOf(null),out["rows"])
            assertEquals(false,out["cartAuthority"])
        }
        assertEquals("source_not_complete",pricedPreviewFromShelf(prepared.copy(excludedText=listOf("unresolved")),
            projection,response(offer()))["outcome"])
    }

    @Test fun spentExplicitTapReadsOnlyVisibleBoundSkuAndDisplayedSubtotal() = with(SyntheticPricedRice()) {
        val card = offer(size="500 g pack",outer="1 pack")
        fun taps(data: JsonValue, vararg skus: String) = spentChosenPreviewFromShelf(prepared,projection,data,shelfJson(skus.toList()))
        val current = response(card)
        val target = "rice"
        assertTrue(check(current)["outcome"] != "whole_exact_priced_preview")
        val picked = taps(current,target)
        assertEquals("whole_explicit_priced_preview",picked["outcome"])
        assertEquals(listOf(mapOf("sku" to target,"units" to 1,"paise" to 12345,"linePaise" to 12345L)),picked["rows"])
        assertEquals(12345L,picked["displayedSubtotalPaise"])
        assertEquals(true,picked["localPlanAbsent"])
        assertEquals(true,picked["addDisabled"])
        val missingRows = (current as JsonValue.Obj).copy(members=current.members + ("results" to JsonValue.Arr(emptyList())))
        val row = (current.members.getValue("results") as JsonValue.Arr).items.single()
        val duplicateRows = current.copy(members=current.members + ("results" to JsonValue.Arr(listOf(row,row))))
        val doublePrice = JsonValue.Obj((shelfJson(card) as JsonValue.Obj).members,setOf("catalogueUnitPrice"))
        val badRow = (row as JsonValue.Obj).copy(members=row.members + ("candidates" to JsonValue.Arr(listOf(doublePrice))))
        val duplicatePrice = current.copy(members=current.members + ("results" to JsonValue.Arr(listOf(badRow))))
        listOf(taps(current,"wrong"), taps(current), taps(current,target,target), taps(response(card,card),target),
            taps(response(offer(size="500 g pack",outer="1 pack",amount=null)),target),
            taps(response(offer(size="500 g pack",outer="1 pack",citedSku="other")),target),
            taps(response(offer()),target), // ordinary automatic result is NOT an explicit tap
            taps(missingRows,target),taps(duplicateRows,target),taps(duplicatePrice,target)).forEach {
            assertTrue(it["outcome"] != "whole_explicit_priced_preview")
            assertEquals(null,it["displayedSubtotalPaise"])
            assertTrue(it["explicitTaps"] == null || it["explicitTaps"] == 0)
        }
    }

    private fun shelfJson(value: Any?): JsonValue = when (value) {
        null -> JsonValue.Null
        is JsonValue.Num -> value
        is String -> JsonValue.Str(value)
        is Boolean -> JsonValue.Bool(value)
        is Int -> JsonValue.Num(value.toString())
        is Long -> JsonValue.Num(value.toString())
        is List<*> -> JsonValue.Arr(value.map(::shelfJson))
        is Map<*, *> -> JsonValue.Obj(value.entries.associate { (k, v) -> k as String to shelfJson(v) })
        else -> error("Unexpected controlled-shelf field type")
    }

    private data class ShelfBaseline(val model: String, val request: String, val binding: String, val batches: Map<String, String>)

    private fun preparationStatus(status: String): String = when (status) {
        "ok" -> "prepared"
        "error", "provider_error" -> "provider_error"
        else -> "unattempted"
    }

    private fun auditIssueCodes(draft: JsonValue): JsonValue.Arr {
        val audit = obj(obj(draft)["audit"])
        val issues = arr(audit["rows"]).flatMap { row -> arr(obj(row)["issues"]).map(::str) }.distinct().sorted()
        require(issues.all { it in AUDIT_ISSUES }) { "Unknown audit issue code" }
        return JsonValue.Arr(issues.map(JsonValue::Str))
    }

    private fun increment(values: MutableMap<String, Int>, key: String) { values[key] = (values[key] ?: 0) + 1 }
    private fun obj(value: JsonValue?): Map<String, JsonValue> = (value as? JsonValue.Obj)?.members ?: error("Expected object")
    private fun arr(value: JsonValue?): List<JsonValue> = (value as? JsonValue.Arr)?.items ?: error("Expected array")
    private fun str(value: JsonValue?): String = (value as? JsonValue.Str)?.value ?: error("Expected string")
    private fun integer(value: JsonValue?): Int = (value as? JsonValue.Num)?.raw?.toIntOrNull() ?: error("Expected integer")
    private fun caseId(value: JsonValue?): String = when (value) {
        is JsonValue.Str -> value.value
        is JsonValue.Num -> value.raw.takeIf { Regex("-?(?:0|[1-9][0-9]*)").matches(it) } ?: error("Invalid case ID")
        else -> error("Invalid case ID")
    }
    private fun sha256(value: String) = sha256(value.toByteArray(Charsets.UTF_8))
    private fun sha256(value: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(value)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun findRepositoryRoot(start: Path): Path = generateSequence(start.toAbsolutePath().normalize()) { it.parent }
        .firstOrNull { Files.isDirectory(it.resolve("app/src")) && Files.isDirectory(it.resolve("logs/model_benchmark_oct03")) }
        ?: error("Cannot locate beta repository root")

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

    companion object {
        // Nov 7 synthetic, unmodified first-attempt evidence. Nothing here is a target SKU or quantity.
        private val SHELF_BASELINES = mapOf(
            "openai" to ShelfBaseline("4fb08e75777efc42818243e3d9b3ba46544130be1ed2ea8f3e5f301c06b8bd6b",
                "4a6f71735ddbef51815e150f4acbdddbb67dee155a3a1aa53d6e5f584b6b549c",
                "47ff2f35428b07fa37b45dcab7526e53eb50cca468300db2a92d83b2cc45e2f0", mapOf(
                    "full" to "5f13d83fd8ed3484fe6f6753fa21140ba3438d4b6de44821a048ad2dcb8de65e",
                    "without" to "bb03b808e3d8c31a7156d3f31ea70dc39d652d5ca53f88c895e86f5f56f4b55d",
                    "assessed" to "967fa19d438017cc7b511a5b3844c98930c8f222c732076e82bdeedefde1ddc3")),
            "gemini" to ShelfBaseline("f1b5a4dee23702ab5a59e7a4a113c1aa815663d0183b89200ed9429c65e6569b",
                "475706255c94a6deb3653290b94935b7d400c751bd555f0f7cb0b68f10577c95",
                "7119051597cc94c10dcf5edd12863dd0b04ebe3e65efc6f73ea2e66d0c9ae0e5", mapOf(
                    "full" to "5323fc07c659cc0dd246144454880e8658a1e2700344f9f0a45a6ef63c2eb83b",
                    "without" to "a37226f63180617561f49b26ccea4c42e74fbefe34047788235c8ae6ebb74c1e",
                    "assessed" to "718c28c08593c31630b585619617e6ca3c40d9c33915bb760f3e4d2cf0e94a0e")),
            "gemini_language_b" to ShelfBaseline("8ec9792d2bfb329d8edf1aeb5603acaea8370e9e64d4f63e293f84e40fa579f1",
                "ffcbc044de3069a070c414936a63f002c29eb5f68c474d591277e3998582cff1",
                "ed2e739d0efcf4bfb72e4117f1669e03c9a33198c0b23209b9c0862cc7e6ddd0", mapOf(
                    "full" to "5b0ab7aaf93f890ab21984ba2fe7852f34f13149dfbcc9195aa2761d0666ee15")))
        private const val ARTIFACT_ENV = "BETA_INTERPRETED_REPLAY_FILE"
        private const val CASES_ENV = "BETA_INTERPRETED_REPLAY_CASES_FILE"
        private const val RUN_SUFFIX_ENV = "BETA_INTERPRETED_REPLAY_RUN_SUFFIX"
        private const val CONTRACT = "grocery-intent-interpreted-v2"
        private const val CLAIM = "Interpretation preparation only; not semantic gold, catalogue, cart, or whole-basket qualification."
        private val AUDIT_ISSUES = setOf("product", "quantity", "size", "diet", "condition", "timing",
            "shared_allocation", "correction", "binding", "unknown")
        private val RUN_SUFFIX = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
    }
}
