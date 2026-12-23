package com.example.beta

import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Offline DEV parser snapshot only; this is not a qualification or success test. */
class BasicOrderLegacyDevTest {
    @Test
    fun writeBasicOrderLegacyDevSnapshotWhenExplicitlyConfigured() {
        val casesValue = System.getenv(CASES_ENV)?.trim().orEmpty()
        val reportValue = System.getenv(REPORT_ENV)?.trim().orEmpty()
        assumeTrue("Set both $CASES_ENV and $REPORT_ENV to opt in", casesValue.isNotEmpty() && reportValue.isNotEmpty())

        val root = findRepositoryRoot(Paths.get(System.getProperty("user.dir")))
        val expectedInput = root.resolve(FIXTURE_RELATIVE).toRealPath()
        val input = Paths.get(casesValue).toAbsolutePath().normalize()
        require(Files.isRegularFile(input)) { "DEV cases input must be a regular file" }
        require(input.toRealPath() == expectedInput) { "DEV cases input must be the named synthetic fixture" }
        require(Files.size(input) in 1L..MAX_INPUT_BYTES) { "DEV cases input has an invalid size" }

        val report = Paths.get(reportValue).toAbsolutePath().normalize()
        val reportDirectory = root.resolve(REPORT_DIRECTORY)
        require(Files.isDirectory(reportDirectory) && !Files.isSymbolicLink(reportDirectory) &&
            reportDirectory.toRealPath() == reportDirectory.toAbsolutePath().normalize()) {
            "DEV report directory must already exist"
        }
        require(report.parent == reportDirectory.toAbsolutePath().normalize()) {
            "DEV report must be a direct child of the ignored benchmark log directory"
        }
        require(report.fileName.toString().endsWith(".json", ignoreCase = true)) {
            "DEV report must use a .json filename"
        }
        require(report != input && !Files.exists(report) && !Files.exists(report.resolveSibling(report.fileName.toString() + ".tmp"))) {
            "DEV report path must be new and must not overwrite input"
        }

        val rootValue = JsonParser(String(Files.readAllBytes(input), StandardCharsets.UTF_8)).parseStrict() as? JsonValue.Obj
            ?: error("DEV cases root must be an object")
        require(rootValue.duplicateKeys.isEmpty()) { "DEV cases root contains duplicate fields" }
        val cases = (rootValue.members["cases"] as? JsonValue.Arr)?.items
            ?: error("DEV cases must be an array")
        require(cases.size == EXPECTED_CASES) { "Expected exactly $EXPECTED_CASES synthetic DEV rows" }

        val caseRows = cases.map { value ->
            val members = (value as? JsonValue.Obj)?.also {
                require(it.duplicateKeys.isEmpty()) { "DEV case contains duplicate fields" }
            }?.members ?: error("DEV case must be an object")
            require(members.keys == setOf("id", "instruction")) { "DEV case may contain only id and instruction" }
            val id = (members["id"] as? JsonValue.Str)?.value?.takeIf { it.isNotBlank() }
                ?: error("DEV case ID must be a nonblank string")
            val instruction = (members["instruction"] as? JsonValue.Str)?.value?.takeIf { it.isNotBlank() }
                ?: error("DEV instruction must be a nonblank string")
            id to instruction
        }
        val ids = caseRows.map { it.first }
        require(ids.toSet().size == EXPECTED_CASES) { "DEV case IDs must be unique" }

        var preparedItemCount = 0
        var validationMessageCount = 0
        val parsedRows = caseRows.map { (id, instruction) ->
            val parsed = prepareSwiggyMcpItems(instruction, lookup = { null })
            val validationMessage = swiggyMcpItemValidationMessage(instruction, parsed)
            preparedItemCount += parsed.size
            if (validationMessage != null) validationMessageCount++
            jsonObject(
                "id" to jsonString(id),
                "query" to jsonArray(parsed.map { jsonString(it.query) }),
                "quantity" to jsonArray(parsed.map(::quantityJson)),
                "flags" to jsonArray(parsed.map(::flagsJson)),
                "strictMatchPhrase" to jsonArray(parsed.map { it.strictMatchPhrase?.let(::jsonString) ?: "null" }),
                "rawText" to jsonArray(parsed.map { jsonString(it.rawText) }),
                "validationMessage" to (validationMessage?.let(::jsonString) ?: "null"),
            )
        }

        val reportJson = jsonObject(
            "classification" to jsonString("DEV ONLY - NOT QUALIFICATION"),
            "source" to jsonString(FIXTURE_RELATIVE),
            "caseCount" to EXPECTED_CASES.toString(),
            "preparedItemCount" to preparedItemCount.toString(),
            "validationMessageCount" to validationMessageCount.toString(),
            "cases" to jsonArray(parsedRows),
        ) + "\n"
        require(reportJson.toByteArray(StandardCharsets.UTF_8).size <= MAX_REPORT_BYTES) { "DEV report exceeds size limit" }

        // CREATE_NEW prevents clobbering an existing report even if another process races validation.
        Files.write(report, reportJson.toByteArray(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        println("basic_order_legacy_dev rows=${caseRows.size} ids=${ids.joinToString(",")} prepared_items=$preparedItemCount validation_messages=$validationMessageCount")
    }

    private fun findRepositoryRoot(start: Path): Path {
        val absolute = start.toAbsolutePath().normalize()
        return generateSequence(absolute) { it.parent }
            .firstOrNull { Files.isRegularFile(it.resolve(FIXTURE_RELATIVE)) }
            ?: error("Could not locate the repository's named DEV fixture")
    }

    private fun quantityJson(item: ParsedItem): String = when (val quantity = item.quantity) {
        Quantity.Default -> jsonObject("kind" to jsonString("default"))
        is Quantity.Count -> jsonObject("kind" to jsonString("count"), "value" to quantity.n.toString())
        is Quantity.Weight -> jsonObject("kind" to jsonString("weight_g"), "value" to quantity.grams.toString())
        is Quantity.Volume -> jsonObject("kind" to jsonString("volume_ml"), "value" to quantity.ml.toString())
    }

    private fun flagsJson(item: ParsedItem): String = jsonObject(
        "retailPackCount" to item.retailPackCount.toString(),
        "logicalPieceCount" to item.logicalPieceCount.toString(),
        "requiresIntentQuantityProof" to item.requiresIntentQuantityProof.toString(),
        "hasQuantitySignal" to (item.quantitySignal != null).toString(),
    )

    private fun jsonArray(values: List<String>): String = values.joinToString(prefix = "[", postfix = "]")

    private fun jsonObject(vararg members: Pair<String, String>): String =
        members.joinToString(prefix = "{", postfix = "}") { (key, value) -> "${jsonString(key)}:$value" }

    private fun jsonString(value: String): String = buildString {
        append('"')
        value.forEach { character ->
            when (character) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (character.code < 0x20) append("\\u%04x".format(character.code)) else append(character)
            }
        }
        append('"')
    }

    private companion object {
        const val CASES_ENV = "BETA_BASIC_DEV_CASES"
        const val REPORT_ENV = "BETA_BASIC_DEV_REPORT"
        const val FIXTURE_RELATIVE = "scripts/fixtures/basic_order_dev_oct28.json"
        const val REPORT_DIRECTORY = "logs/model_benchmark_oct03"
        const val EXPECTED_CASES = 16
        const val MAX_INPUT_BYTES = 64L * 1024L
        const val MAX_REPORT_BYTES = 256 * 1024
    }
}
