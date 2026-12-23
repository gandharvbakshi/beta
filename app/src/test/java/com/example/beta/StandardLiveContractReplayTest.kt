package com.example.beta

import com.example.beta.SwiggyMcpClient.SwiggyMcpResult
import com.example.beta.automation.IntentCartQuantityMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only fictional shelves; no transport, persisted envelopes, or cart application. */
class StandardLiveContractReplayTest {
    @Test fun syntheticPreviewAndSignedPlanAgree() {
        assumeTrue(System.getenv("BETA_STANDARD_SYNTHETIC_REPLAY") == "1")
        val lines = syntheticWire().lineSequence().iterator()
        val header = lines.next().split('\t')
        assertTrue("Replay header", header.size == 3 && header[0] == "BETA_OFFLINE_V1" &&
            header[1].matches(Regex("[0-9a-f]{64}")))
        val count = header[2].toIntOrNull() ?: error("Invalid case count")
        assertTrue("Insufficient replay coverage", count >= 30)
        val pendingTwoPacks = mutableSetOf("two packets of 1 kg sugar, eggs and butter",
            "two packets of 1 kg sugar, eggs aur butter")
        var tripleChecked = false
        var scriptChecked = false
        var mixedChecked = false
        var negationChecked = false
        var partial = false
        var noPlan = false
        for (index in 1..count) {
            val label = "Replay case $index"
            assertTrue("$label missing", lines.hasNext())
            val fields = lines.next().split('\t')
            assertTrue("$label field count", fields.size == 5)
            val (words, address, requestId, preview, plan) = redacted("$label encoding") {
                fields.map { Base64.getDecoder().decode(it).decodeToString(throwOnInvalidSequence = true) }
            }
            val review = redacted("$label preview") {
                StandardServerReview.decode(preview, words, address, requestId, allowOrdinarySuggestions = true)
            }
            val receipt = redacted("$label receipt") {
                StandardCartReceipt.decode(plan, words, address, requestId)
            }
            val screen = redacted("$label display") { standardServerReviewScreen(review, {}, {}) }
            val signedRows = redacted("$label signed display") { receipt.itemReviewRows() }
            assertTrue("$label row count", review.rows.size == receipt.rows.size &&
                screen.rows.size == review.rows.size && signedRows.size == review.rows.size)
            val requested = receipt.requested.iterator()
            review.rows.forEachIndexed { i, row ->
                val other = receipt.rows[i]
                val view = screen.rows[i]
                val signedView = signedRows[i]
                val at = "$label row ${i + 1}"
                assertTrue("$at decision", row.source == other.source && row.status == other.status &&
                    row.reason == other.reason)
                val offer = row.offer
                val signedOffer = other.offer
                assertTrue("$at offer", offer?.name == signedOffer?.name && offer?.pack == signedOffer?.pack &&
                    offer?.cartUnits == signedOffer?.units && offer?.unitPricePaise == signedOffer?.price)
                val detail = if (offer == null) standardHeldDetail(row.reason) else
                    "${offer.name} · ${offer.pack} · ${offer.cartUnits} × ${showSwiggyRupees(offer.unitPricePaise)}"
                val total = if (offer != null && offer.cartUnits > 1)
                    " = ${showSwiggyRupees(offer.cartUnits * offer.unitPricePaise)}" else ""
                assertTrue("$at display", view.title == row.source && detail.isNotBlank() &&
                    view.detail?.substringBefore('\n') == detail)
                assertTrue("$at selection label", (view.badge?.contains("Not selected") == true) == (row.status != "selected"))
                assertTrue("$at signed display", signedView.title == row.source &&
                    signedView.detail?.substringBefore('\n') == detail + total)
                if (row.status != "selected") {
                    assertTrue("$at not requested", signedView.badge == "Not selected" &&
                        !signedView.detail.orEmpty().contains("\nCart:"))
                    return@forEachIndexed
                }
                assertTrue("$at requested label", signedView.badge == "To add" && requested.hasNext())
                val item = requested.next()
                val chosen = signedOffer ?: error("$at missing offer")
                assertTrue("$at requested item", item.spinId == chosen.spin &&
                    item.skuId == chosen.sku && item.quantity == chosen.units && item.displayName == chosen.name &&
                    item.quantityMode == IntentCartQuantityMode.INCREMENT)
                val change = receipt.plan?.changes?.singleOrNull { it.spinId == chosen.spin }
                    ?: error("$at missing or duplicate change")
                val from = change.fromQuantity ?: error("$at missing starting quantity")
                val to = change.toQuantity ?: error("$at missing ending quantity")
                assertTrue("$at cart change", to - from == chosen.units &&
                    signedView.detail?.substringAfter('\n', "") == "Cart: $from → $to")
                if (row.source == "two packets of 1 kg sugar" && pendingTwoPacks.remove(words)) {
                    assertTrue("$at two-pack amount", chosen.units == 2 && chosen.price == 4875L &&
                        signedView.detail.orEmpty().contains("2 × ₹48.75 = ₹97.5\n"))
                }
            }
            assertTrue("$label extra requested items", !requested.hasNext())
            assertTrue("$label plan presence", (receipt.plan != null) == receipt.requested.isNotEmpty())
            if (words == "three packets of 1 kg sugar, oranges") {
                val item = receipt.requested.singleOrNull()
                assertTrue("$label exact three-pack increment", item != null && item.displayName == "Sugar" &&
                    item.quantityMode == IntentCartQuantityMode.INCREMENT && item.quantity == 3 &&
                    item.spinId == "spin-sugar" && item.skuId == "sugar")
                assertTrue("$label exact three-pack amount", signedRows.size == 2 &&
                    signedRows[0].title == "three packets of 1 kg sugar" && signedRows[0].badge == "To add" &&
                    signedRows[0].detail == "Sugar · 1 kg packet · 3 × ₹48.37 = ₹145.11\nCart: 0 → 3" &&
                    signedRows[1].title == "oranges" && signedRows[1].badge == "Not selected")
                tripleChecked = true
            }
            // A visible hold tests exact script transport, not language understanding.
            if (words == "नमक") {
                assertTrue("$label held source round trip", review.rows.singleOrNull()?.source == "नमक" &&
                    receipt.rows.singleOrNull()?.source == "नमक" && screen.rows.singleOrNull()?.title == "नमक" &&
                    signedRows.singleOrNull()?.title == "नमक" && receipt.rows[0].status == "not_matched" &&
                    signedRows[0].badge == "Not selected" && receipt.plan == null)
                scriptChecked = true
            }
            if (words == "bread, मक्खन, eggs") {
                val sources = listOf("bread", "मक्खन", "eggs")
                val descriptions = listOf("Bread · 400 g · 1 × ₹45", "Butter · 100 g · 1 × ₹60", "Eggs · 6 pcs · 1 × ₹74")
                assertTrue("$label mixed sources", review.rows.map { it.source } == sources &&
                    receipt.rows.map { it.source } == sources)
                assertTrue("$label mixed selections", receipt.requested.map { it.skuId } == listOf("bread", "butter", "eggs") &&
                    receipt.requested.all { it.quantity == 1 } && signedRows.all { it.badge == "To add" })
                assertTrue("$label mixed amounts", screen.rows.map { it.detail } == descriptions &&
                    signedRows.map { it.detail?.substringBefore('\n') } == descriptions &&
                    receipt.rows[1].offer?.price == 6000L && receipt.rows[1].offer?.pack == "100 g")
                mixedChecked = true
            }
            if (words == "bread, मक्खन नहीं, eggs") {
                assertTrue("$label global hold", review.rows.singleOrNull()?.source == words &&
                    receipt.rows.singleOrNull()?.source == words && receipt.rows[0].status == "not_matched" &&
                    signedRows[0].badge == "Not selected" && receipt.requested.isEmpty() && receipt.plan == null)
                negationChecked = true
            }
            noPlan = noPlan || receipt.plan == null
            partial = partial || (receipt.plan != null && receipt.requested.size < receipt.rows.size)
        }
        assertTrue("Unexpected replay data", lines.asSequence().all { it.isEmpty() })
        assertTrue("Expected signed partial and no-plan examples", partial && noPlan)
        assertTrue("Expected two-pack examples with both connectors", pendingTwoPacks.isEmpty())
        assertTrue("Expected three-pack and non-Latin controls", tripleChecked && scriptChecked)
        assertTrue("Expected mixed-script selection and negation controls", mixedChecked && negationChecked)
    }

    @Test fun syntheticShopperPreviewMatchesTheSignedReview() {
        assumeTrue(System.getenv("BETA_STANDARD_SYNTHETIC_REPLAY") == "1")
        val lines = syntheticWire(script = "scripts/dec23_shopper_wire.py").trimEnd('\n').lines()
        assertTrue("Shopper header", lines.first() == "BETA_SHOPPER_V3_V4\t24" && lines.size == 26)
        val coverage = mutableMapOf<String, MutableSet<String>>()
        var multi = false
        var partial = false
        var unavailable = false
        var longList = false
        lines.subList(1, 22).forEachIndexed { index, line -> redacted("Shopper case $index") {
            val fields = shopperFields(line)
            require(fields.size == 7)
            val (words, address, id, provider, raw) = fields
            val request = ShopperPreviewSession.Request(words, address, id, provider, 1L, 0L, ShopperPreviewSession.PICK_CONSENT)
            val http = shopperHttp(raw, request)
            require(http is SwiggyMcpResult.Success)
            val preview = http.value
            if (index == 0) {
                // Even a valid receipt cannot override an HTTP denial or a different saved address.
                val denied = shopperHttp(raw, request, 403)
                require(denied is SwiggyMcpResult.Failure && denied.httpCode == 403 && !denied.retryable)
                val mismatch = shopperHttp(raw, ShopperPreviewSession.Request(
                    words, "$address-other", id, provider, 1L, 0L, ShopperPreviewSession.PICK_CONSENT))
                require(mismatch is SwiggyMcpResult.Failure && !mismatch.retryable)
                require(!SwiggyMcpClient.permitsConnectionRetry(ShopperPreviewSession.PATH))
            }
            val input = StandardCartReceipt.ShopperPlanInput(words,address,id,provider,StandardCartReceipt.SHOPPER_PLAN_V4)
            val cart = StandardCartReceipt.decodeShopperPlan(fields[5], input)
            require(runCatching { StandardCartReceipt.decode(fields[5], words, address, id) }.isFailure)
            require(runCatching { StandardCartReceipt.decodeShopperPlan(fields[6], input) }.isFailure)
            require(runCatching { StandardCartReceipt.decodeShopperPlan(raw, input) }.isFailure)
            for ((grantProvider, grant) in listOf(provider to ShopperPreviewSession.PICK_CONSENT,
                    provider to ShopperPreviewSession.CONSENT, "unknown" to StandardCartReceipt.SHOPPER_PLAN_V4)) {
                require(runCatching { StandardCartReceipt.decodeShopperPlan(fields[5],
                    StandardCartReceipt.ShopperPlanInput(words,address,id,grantProvider,grant)) }.isFailure)
            }
            require(runCatching { ShopperPreviewReceipt.decode(raw, ShopperPreviewSession.Request(
                words,address,id,provider,1L,0L,ShopperPreviewSession.CONSENT)) }.isFailure)
            val standard = StandardCartReceipt.decode(fields[6], words, address, id)
            val standardRows = standard.itemReviewRows()
            require(standardRows.size == preview.rows.size && standard.rows.size == preview.rows.size)
            require(coverage.getOrPut(words) { mutableSetOf() }.add(provider))
            val screen = shopperPreviewScreen(preview, "Home") {}
            val grouped = cart.shopperPlanGroupedReview()
            require(cart.plan?.cartMutationEnabled != true && cart.plan?.confirmationToken == null)
            require(grouped.primary == null && grouped.secondary == null && grouped.tertiary == null &&
                grouped.acknowledgement == null && grouped.choices.isEmpty() && grouped.rows.size == cart.rows.size)
            val spoken = screen.standardReviewAnnouncement()
            require(screen.primary?.label == "Done" && screen.secondary == null &&
                screen.tertiary == null && screen.choices.isEmpty())
            require("Nothing has been added" in spoken && "Home" in spoken)
            require(screen.rows.size == cart.rows.size && preview.rows.size == cart.rows.size)
            for ((i, row) in cart.rows.withIndex()) {
                val p = preview.rows[i]
                val base = standard.rows[i]
                val displayed = standardRows[i]
                require(base.source == p.source && displayed.title == base.source)
                if (base.offer == null) {
                    require(displayed.badge == "Not selected" && displayed.detail == standardHeldDetail(base.reason))
                } else {
                    require(displayed.badge == "To add")
                }
                val v = screen.rows[i]
                val g = grouped.rows[i]
                require(row.source == p.source && row.status == p.status && row.reason == p.reason)
                require(v.title == row.source && v.action == null && v.changeField == null && v.reportField == null)
                require(g.title == row.source && g.action == null && g.changeField == null && g.reportField == null)
                val a = row.offer
                val b = p.offer
                require((a == null) == (b == null))
                if (a != null && b != null) {
                    require(a.name == b.name && a.pack == b.pack && a.units == b.units &&
                        a.price == b.price && a.spin == b.spin && a.sku == b.sku)
                    multi = multi || a.units > 1
                }
                val detail = a?.let { "${it.name} · ${it.pack} · ${it.units} × ${showSwiggyRupees(it.price)}" }
                    ?: standardHeldDetail(row.reason)
                val badge = if (row.status == "selected") "Suggested" else "Not selected"
                require(v.detail == detail && v.badge == badge && "${row.source}. $detail. $badge" in spoken)
                val total = if (a != null && a.units > 1) " = ${showSwiggyRupees(a.units * a.price)}" else ""
                require(g.detail?.substringBefore('\n') == detail + total)
                if (row.status == "selected" && a != null) {
                    val change = cart.plan!!.changes.single { it.spinId == a.spin }
                    require(change.toQuantity!! - change.fromQuantity!! == a.units)
                    require(g.badge == "To add" && g.detail?.substringAfter('\n') ==
                        "Cart: ${change.fromQuantity} → ${change.toQuantity}")
                } else require(g.badge == "Not selected" && !g.detail.orEmpty().contains("\nCart:"))
            }
            partial = partial || cart.plan != null && cart.requested.size < cart.rows.size
            unavailable = unavailable || cart.plan == null && cart.requested.isEmpty()
            longList = longList || cart.requested.size == 15
        } }
        redacted("Multiline closest-size preview") {
            val providers = lines.subList(22,25).map { line ->
                val (words, address, id, provider, raw) = shopperFields(line)
                require(words == "aadha kilo curd,\nchai और cheeni")
                val request = ShopperPreviewSession.Request(words,address,id,provider,1L,0L,ShopperPreviewSession.PICK_CONSENT)
                val result = shopperHttp(raw, request)
                require(result is SwiggyMcpResult.Success)
                val rows = result.value.rows
                require(rows.map { it.source } == listOf("aadha kilo curd","chai","cheeni"))
                require(rows.map { it.status } == listOf("suggested","selected","selected"))
                require(rows.map { it.offer?.name } == listOf("Curd","Tea","Sugar"))
                val offer = requireNotNull(rows.first().offer)
                require(offer.pack == "400 g" && offer.units == 1 && offer.spin == null && offer.sku == null)
                val screen = shopperPreviewScreen(result.value, "Home") {}
                require(screen.rows.size == 3 && screen.message.startsWith("2 of 3 matched"))
                require(screen.rows.first().badge == "Closest size · Not selected")
                val spoken = screen.standardReviewAnnouncement()
                require(listOf("aadha kilo curd","400 g","Not selected","Tea","Sugar").all { it in spoken })
                provider
            }
            require(providers.toSet() == setOf("openai","gemini","deepseek"))
        }
        redacted("Retired shopper control") {
            val legacy = shopperFields(lines.last())
            require(legacy.size == 5)
            val (words, address, id, provider, raw) = legacy
            val envelope = JsonParser(raw).parseStrict() as JsonValue.Obj
            require(envelope.members["consentVersion"] == JsonValue.Str("shopper-v1"))
            val session = ShopperPreviewSession()
            require(session.begin(words,address,provider,"shopper-v1",1L,0L) == null)
            require(session.begin(words,address,"unknown",ShopperPreviewSession.PICK_CONSENT,1L,0L) == null)
            for (grant in listOf(ShopperPreviewSession.CONSENT, ShopperPreviewSession.PICK_CONSENT)) {
                val request = ShopperPreviewSession.Request(words,address,id,provider,1L,0L,grant)
                require(runCatching { ShopperPreviewReceipt.decode(raw, request) }.isFailure)
            }
        }
        assertTrue("Missing shopper controls", partial && unavailable && multi && longList)
        assertTrue("Incomplete provider matrix", coverage.size == 7 &&
            coverage.values.all { it == setOf("openai", "gemini", "deepseek") })
    }

    // Never attach parser exception messages or wire values to a JUnit report.
    private inline fun <T> redacted(label: String, block: () -> T): T =
        try { block() } catch (_: Exception) { throw AssertionError("$label failed") }

    private fun shopperHttp(raw: String, request: ShopperPreviewSession.Request, code: Int = 200): SwiggyMcpResult<ShopperPreviewReceipt> {
        val path = ShopperPreviewSession.PATH
        val response = Response.Builder().request(Request.Builder().url("https://example.invalid$path").build())
            .protocol(Protocol.HTTP_1_1).code(code).message("synthetic").body(raw.toResponseBody()).build()
        return SwiggyMcpClient.readSwiggyHttpResponse(path, response) { ShopperPreviewReceipt.decode(it, request) }
    }

    private fun shopperFields(line: String): List<String> = line.split('\t').map {
        Base64.getDecoder().decode(it).decodeToString(throwOnInvalidSequence = true)
    }

    private fun syntheticWire(script: String = "scripts/dec12_android_wire.py"): String {
        val process = ProcessBuilder("python", "-B", script, "--synthetic-only")
            .directory(File("..").canonicalFile)
            .redirectErrorStream(true)
            .start()
        try {
            process.outputStream.close()
            val limit = 16 * 1024 * 1024
            val output = FutureTask<ByteArray> {
                process.inputStream.use { stream ->
                    val buffer = ByteArray(8192)
                    val captured = ByteArrayOutputStream()
                    while (true) {
                        val size = stream.read(buffer)
                        if (size < 0) break
                        check(captured.size() + size <= limit)
                        captured.write(buffer, 0, size)
                    }
                    captured.toByteArray()
                }
            }
            Thread(output, "synthetic-wire-reader").apply { isDaemon = true }.start()
            assertTrue("Synthetic producer timed out", process.waitFor(90, TimeUnit.SECONDS))
            assertTrue("Synthetic producer failed", process.exitValue() == 0)
            val bytes = redacted("Synthetic stdout") { output.get(5, TimeUnit.SECONDS) }
            assertTrue("Invalid synthetic stream", bytes.all { it >= 0 })
            return bytes.toString(Charsets.US_ASCII)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
