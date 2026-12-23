package com.example.beta

import android.content.Context
import android.os.Bundle
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.beta.automation.ParsedItem
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Independently opted-in diagnostics. Neither changes the saved address, an app preference, or a cart. */
@RunWith(AndroidJUnit4::class)
class GroceryAddressIsolationOnceTest {
    private val base="https://context-canary---beta-backend-staging-kvuem5t7mq-el.a.run.app"
    private val addr="/swiggy/addresses"
    private fun dummyWire(id:String):Boolean {
        val wire=SwiggyMcpClient.recommendationBatchWire(id,listOf("synthetic grocery"),listOf(null),listOf(null))
        return wire.path=="/swiggy/recommendations/batch" && JSONObject(wire.body).getString("addressId")==id
    }
    @Test fun classifySyntheticKnownMissingMismatchAndTiesOffline(){
        fun parse(cart:String?,ids:List<String> = listOf("address-a","address-b")):SwiggyMcpClient.AddressResponse {
            val data=JSONObject().put("addresses",org.json.JSONArray(ids.map { JSONObject().put("id",it).put("label","Home") }))
            cart?.let{data.put("currentCartAddressId",it)}
            return SwiggyMcpClient.parseAddressesResponse(JSONObject().put("success",true).put("data",data).toString())
        }
        fun key(s:String)=MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).take(12).joinToString(""){"%02x".format(it)}+"_time"
        val usage=mapOf(key("address-a") to 7L)
        val response=parse("address-a")
        val ok=addressDiagnosticCounts(usage,response)
        require(ok==AddressDiagnosticCounts(1,true,1,true,1,true,true))
        require(dummyWire(resolveRememberedSwiggyAddress(usage,response.addresses).address.id))
        require(addressDiagnosticCounts(emptyMap<String,Long>(),response)==AddressDiagnosticCounts(0,false,0,true,1,false,false))
        require(addressDiagnosticCounts(usage,parse(null))==AddressDiagnosticCounts(1,true,1,false,0,false,true))
        require(addressDiagnosticCounts(usage,parse("address-b"))==AddressDiagnosticCounts(1,true,1,true,1,false,false))
        require(addressDiagnosticCounts(usage,parse("unknown"))==AddressDiagnosticCounts(1,true,1,true,0,false,false))
        require(addressDiagnosticCounts(usage,parse(null,listOf("other"))).rememberedMatches==0)
        require(addressDiagnosticCounts(usage,parse(null,listOf("address-a","address-a"))).rememberedMatches==2)
        require(addressDiagnosticCounts(usage+mapOf(key("address-b") to 7L),response).latestEntries==2)
    }

    @Test fun oneCanaryAddressReadNoSelectionOrCatalogue(){
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("betaV27AddressIsolationOnce")=="true")
        require(args.getString("betaIntentBaseUrl")==null && !AppConfig.isLocalBackend && AppConfig.backendApiKey.isNotBlank())
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        require(ctx.packageName=="live.betaapp.android" && ctx.getSharedPreferences("swiggy_installation_identity",Context.MODE_PRIVATE)
            .contains("encrypted_installation_token_v1"))
        val stamp=File(ctx.filesDir,"nov04-v27-address-isolation-spent.lock")
        val out=File(ctx.filesDir,"nov04-v27-address-isolation-scalar.json")
        require(!out.exists() && stamp.createNewFile()){"One address read already claimed; no retry"}
        val h=GroceryIntentCatalogReadOnlyTest();val log=mutableListOf<Pair<String,String>>()
        val c=h.client(base,log,18,setOf("GET" to addr),1)
        val m=JSONObject().put("bodyReceived",false).put("strictJson",false).put("productionDecode",false)
            .put("addressCount",-1).put("latestEntryCount",-1).put("latestFingerprintPresent",false)
            .put("rememberedMatchCount",-1).put("uniqueRemembered",false).put("cartIdPresent",false)
            .put("cartSavedRowMatchCount",-1).put("cartAgrees",false).put("existingGuardAllows",false)
            .put("wireAttempted",false).put("wireSerialized",false).put("httpFailure",false).put("httpFailureCode",0)
        try{
            val token=SwiggyInstallationIdentity.installationToken(ctx)
            val raw=h.requestJson(c,base,token,"GET",addr)
            m.put("bodyReceived",true)
            val decoded=runCatching{JsonParser(raw).parseStrict()}.getOrNull()
            val strict=decoded is JsonValue.Obj || decoded is JsonValue.Arr
            m.put("strictJson",strict)
            val parsed=SwiggyMcpClient.parseAddressesResponse(raw)
            // The production decoder is tolerant of invalid/empty envelopes; do not
            // call its empty fallback proof of a successfully decoded address book.
            m.put("productionDecode",strict || parsed.addresses.isNotEmpty()).put("addressCount",parsed.addresses.size)
            val usage=ctx.getSharedPreferences("swiggy_address_intelligence",Context.MODE_PRIVATE).all
            val d=addressDiagnosticCounts(usage,parsed)
            m.put("latestEntryCount",d.latestEntries).put("latestFingerprintPresent",d.latestFingerprintPresent)
                .put("rememberedMatchCount",d.rememberedMatches).put("uniqueRemembered",d.rememberedMatches==1)
                .put("cartIdPresent",d.cartIdPresent).put("cartSavedRowMatchCount",d.savedRowsForCart)
                .put("cartAgrees",d.cartAgrees).put("existingGuardAllows",d.existingGuardAllows)
            if(d.existingGuardAllows){
                val a=resolveRememberedSwiggyAddress(usage,parsed.addresses).address
                assertRememberedAddressMatchesCurrentCart(parsed.currentCartAddressId,a.id)
                m.put("wireAttempted",true).put("wireSerialized",dummyWire(a.id))
            }
        }catch(e:Exception){
            val status=Regex("Read-only intent catalogue HTTP ([0-9]{3})").find(e.message.orEmpty())
            m.put("httpFailure",status!=null).put("httpFailureCode",status?.groupValues?.get(1)?.toIntOrNull()?:0)
        }finally{
            m.put("networkRequests",log.size)
            require(out.createNewFile());out.writeText(m.toString())
            c.connectionPool.evictAll();c.dispatcher.executorService.shutdown()
        }
        assertEquals(listOf("GET" to addr),log)
    }

    // Preview capability only. Neither this resolver nor its returned ID is used by the app or a cart flow.
    private val previewRoute = listOf("GET" to addr, "POST" to "/swiggy/recommendations/batch")
    private fun permitPreview(index: Int, route: Pair<String, String>) = previewRoute.getOrNull(index) == route
    private val word = Regex("[\\p{L}\\p{M}\\p{Nd}]+")
    private fun words(s: String) = word.findAll(Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase(Locale.ROOT))
        .map { it.value }.toList()
    private fun digest(salt: String, normalizedWords: String) =
        MessageDigest.getInstance("SHA-256").digest("$salt:$normalizedWords".toByteArray(Charsets.UTF_8))
            .joinToString("") { b -> val n = b.toInt() and 255; "0123456789abcdef"[n / 16].toString() + "0123456789abcdef"[n % 16] }
    private fun anchorGroups(encoded: String): List<Set<String>> {
        require(encoded.length <= 800) { "home_scope_anchor_format" }
        val groups = encoded.split(':').map { it.split('.').toSet() }
        require(groups.size == 3 && groups.all { it.size in 1..4 && it.all(Regex("[a-f0-9]{64}")::matches) } &&
            groups.flatten().distinct().size == groups.sumOf { it.size }) { "home_scope_anchor_format" }
        return groups
    }
    private fun matchesAll(s: String, salt: String, groups: List<Set<String>>,
                           counts: MutableMap<String, Int>? = null): Boolean {
        val tokens = words(s)
        require(tokens.size in 1..128 && s.length <= 2048) { "home_scope_address_size" }
        val spans = groups.map { mutableListOf<IntRange>() }
        for (start in tokens.indices) for (length in 1..minOf(8, tokens.size - start)) {
            val hash = digest(salt, tokens.subList(start, start + length).joinToString(" "))
            groups.forEachIndexed { i, alts -> if (hash in alts) spans[i].add(start until start + length) }
        }
        counts?.let { values -> spans.forEachIndexed { index, matches ->
            if (matches.isNotEmpty()) values["anchor${index}Rows"] = values.getOrDefault("anchor${index}Rows", 0) + 1
        } }
        fun disjoint(a: IntRange, b: IntRange) = a.last < b.first || b.last < a.first
        return spans[0].any { a -> spans[1].any { b -> disjoint(a, b) && spans[2].any { c -> disjoint(a,c) && disjoint(b,c) } } }
    }
    private fun matchesFlatAndBlock(s: String, salt: String, groups: List<Set<String>>): Boolean {
        require(groups.size == 3)
        val tokens = words(s)
        require(tokens.size in 1..128 && s.length <= 2048) { "home_scope_address_size" }
        val spans = groups.take(2).map { alts ->
            buildList {
                for (start in tokens.indices) for (length in 1..minOf(8, tokens.size - start)) {
                    if (digest(salt, tokens.subList(start, start + length).joinToString(" ")) in alts) {
                        add(start until start + length)
                    }
                }
            }
        }
        return spans[0].any { a -> spans[1].any { b -> a.last < b.first || b.last < a.first } }
    }
    private fun directRows(root: JsonValue.Obj, key: String): List<JsonValue.Obj> {
        require(root.members["success"] in listOf(null, JsonValue.Bool(true))) { "home_scope_saved_rows_alignment" }
        val data = root.members["data"] as? JsonValue.Obj
        val arrays = listOfNotNull(root.members[key], data?.members?.get(key))
        val rows = arrays.singleOrNull() as? JsonValue.Arr
            ?: throw IllegalArgumentException("home_scope_saved_rows_alignment")
        return rows.items.map { it as? JsonValue.Obj ?: throw IllegalArgumentException("home_scope_saved_rows_alignment") }
    }
    private fun scopedHomes(raw: String, response: SwiggyMcpClient.AddressResponse, salt: String,
                            groups: List<Set<String>>, counts: MutableMap<String, Int>? = null,
                            diagnoseDirectAddressFields: Boolean = false,
                            uniqueMatchingHomePreview: Boolean = false): List<SwiggyMcpClient.SwiggyAddress> {
        val root = JsonParser(raw).parseStrict() as? JsonValue.Obj
            ?: throw IllegalArgumentException("home_scope_saved_rows_alignment")
        val originals = directRows(root, "addresses")
        val data = root.members["data"] as? JsonValue.Obj
        val cartIds = listOfNotNull(root,data).flatMap { envelope ->
            listOf("currentCartAddressId","current_cart_address_id").mapNotNull { key ->
                when (val v = envelope.members[key]) {
                    null, JsonValue.Null -> null
                    is JsonValue.Str -> v.value.also { require(it.length <= 2048) { "home_scope_address_size" } }
                        .takeIf(String::isNotBlank)
                    else -> throw IllegalArgumentException("home_scope_cart_alignment")
                }
            }
        }.distinct()
        require(cartIds.size <= 1 && cartIds.singleOrNull() == response.currentCartAddressId) {
            "home_scope_cart_alignment"
        }
        val saved = response.addresses
        require(saved.size == originals.size && saved.size <= 100 && saved.map { it.id }.distinct().size == saved.size) {
            "home_scope_saved_rows_alignment"
        }
        val selected = saved.mapIndexedNotNull { i, row ->
            // Do not let recursive decoder fallbacks, response trimming or position alone identify a saved row.
            val fields = originals[i].members
            fun texts(vararg names: String) = names.mapNotNull { key ->
                when (val v = fields[key]) {
                    null, JsonValue.Null -> null
                    is JsonValue.Str -> v.value.trim().also {
                        require(it.length <= 2048) { "home_scope_address_size" }
                    }
                    else -> throw IllegalArgumentException("home_scope_text_field_type")
                }
            }
            require(texts("id","addressId","address_id","placeId","place_id","value").distinct() == listOf(row.id)) {
                "home_scope_row_id_alignment"
            }
            val directLabels = texts("label","name","title","displayText","display_text","address","formattedAddress",
                "formatted_address","text","addressLine").map(SwiggyMcpClient::normalizeLabel)
            require(row.normalizedLabel in directLabels) { "home_scope_row_label_alignment" }
            val tags = texts("addressCategory","address_category","category","type","addressTag","address_tag","tag")
                .filter(String::isNotBlank)
            val taggedHome = row.categoryLabel.equals("Home", true) && tags.isNotEmpty() && tags.all { it.equals("Home", true) }
            if (diagnoseDirectAddressFields && counts != null && (row.categoryLabel.equals("Home", true) || tags.any { it.equals("Home", true) })) {
                val visibleHome = row.categoryLabel.equals("Home", true)
                val anchorPair = matchesFlatAndBlock(row.normalizedLabel, salt, groups)
                fun count(key: String) { counts[key] = counts.getOrDefault(key, 0) + 1 }
                if (visibleHome) count("visibleHomeRows")
                if (visibleHome && anchorPair) count("visibleHomeFlatBlockRows")
                if (!taggedHome) count("conflictingHomeRows")
                if (!taggedHome && anchorPair) count("conflictingHomeFlatBlockRows")
                if (taggedHome && anchorPair) count("consistentHomeFlatBlockRows")
            }
            val previewCandidate = uniqueMatchingHomePreview &&
                (row.categoryLabel.equals("Home", true) || tags.any { it.equals("Home", true) }) &&
                matchesFlatAndBlock(row.normalizedLabel, salt, groups)
            if (previewCandidate) require(taggedHome) { "home_scope_category_conflict" }
            if (taggedHome && counts != null) counts["taggedHomeRows"] = counts.getOrDefault("taggedHomeRows", 0) + 1
            if (taggedHome && diagnoseDirectAddressFields && counts != null) {
                val diagnosticGroups = listOf(
                    "address_line" to listOf("display", "displayText", "display_text", "label", "address", "formattedAddress", "formatted_address", "addressLine", "address_line"),
                    "flat_house" to listOf("flat", "flatNumber", "flat_number", "house", "houseNumber", "house_number"),
                    "building" to listOf("apartment", "building", "society"),
                    "street_locality" to listOf("street", "road", "locality", "landmark"),
                )
                diagnosticGroups.forEach { (groupName, aliases) ->
                    val values = aliases.mapNotNull { key -> (fields[key] as? JsonValue.Str)?.value?.trim()?.takeIf(String::isNotEmpty) }
                        .filter { it.length <= 2048 }
                    val presenceKey = "diagnostic_${groupName}_field_presence"
                    counts[presenceKey] = counts.getOrDefault(presenceKey, 0) + values.size
                    values.forEach { value ->
                        val anchorCounts = mutableMapOf<String, Int>()
                        matchesAll(value, salt, groups, anchorCounts)
                        anchorCounts.forEach { (anchorKey, count) ->
                            val safeAnchorIndex = anchorKey.removePrefix("anchor").removeSuffix("Rows")
                            val key = "diagnostic_${groupName}_anchor${safeAnchorIndex}_field_matches"
                            counts[key] = counts.getOrDefault(key, 0) + count
                        }
                    }
                }
            }
            val selected = taggedHome && if (uniqueMatchingHomePreview) previewCandidate
                else matchesAll(row.normalizedLabel, salt, groups, counts)
            row.takeIf { selected }
        }
        if (uniqueMatchingHomePreview) require(selected.size == 1) { "home_scope_flat_block_not_unique" }
        return selected
    }

    // The production token accessor may create a replacement if decryption fails. This read-only diagnostic
    // must instead stop, even if the existing QA installation's key is missing or corrupt.
    internal fun existingToken(c: Context): String {
        val encoded = requireNotNull(c.getSharedPreferences("swiggy_installation_identity", Context.MODE_PRIVATE)
            .getString("encrypted_installation_token_v1", null)).split('.')
        require(encoded.size == 2)
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = store.getKey("beta_swiggy_installation_identity_v1", null) as SecretKey
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(encoded[0], Base64.URL_SAFE)))
        return cipher.doFinal(Base64.decode(encoded[1], Base64.URL_SAFE)).toString(Charsets.UTF_8)
            .also { require(Regex("[A-Za-z0-9_-]{43}").matches(it)) }
    }

    internal fun ownerApprovedHomes(raw: String, response: SwiggyMcpClient.AddressResponse,
                                   salt: String, encodedAnchors: String,
                                   counts: MutableMap<String, Int>? = null,
                                   diagnoseDirectAddressFields: Boolean = false,
                                   uniqueMatchingHomePreview: Boolean = false): List<SwiggyMcpClient.SwiggyAddress> {
        require(Regex("[a-f0-9]{32}").matches(salt)) { "home_scope_anchor_format" }
        return scopedHomes(raw, response, salt, anchorGroups(encodedAnchors), counts,
            diagnoseDirectAddressFields, uniqueMatchingHomePreview)
    }

    @Test fun ownerHomePreviewScopeAndRouteFailClosedOffline() {
        val salt = "7".repeat(32)
        fun group(vararg alts: String) = alts.joinToString(".") { digest(salt, words(it).joinToString(" ")) }
        val groups = anchorGroups(listOf(group("Flat 104", "Unit 104"), group("Block B"), group("Elm Towers")).joinToString(":"))
        // Fixed synthetic strings make these controls executable on a host JVM without a device.
        fun row(id: String, category: String, label: String) =
            """{"id":"$id","addressCategory":"$category","addressLine":"$label"}"""
        val home = row("a", "Home", "Unit 104, Block-B, Elm Towers")
        val wrong = row("b", "Home", "Unit 1040, Block B, Elm Towers")
        val work = row("c", "Work", "Unit 104, Block B, Elm Towers")
        fun resolve(vararg rows: String): List<String> {
            val raw = """{"addresses":[${rows.joinToString(",")}],"currentCartAddressId":"c"}"""
            return scopedHomes(raw, SwiggyMcpClient.parseAddressesResponse(raw), salt, groups).map { it.id }
        }
        fun assertScopeFailure(code: String, block: () -> Unit) {
            val failure = assertThrows(IllegalArgumentException::class.java) { block() }
            assertEquals(code, failure.message)
        }
        assertEquals(listOf("a"), resolve(work, wrong, home))
        assertEquals(listOf("a"), resolve(home.replace("{", """{"addressTag":null,"title":null,""")))
        val ambiguousCart = """{"addresses":[$home],"currentCartAddressId":"a","current_cart_address_id":"c"}"""
        assertScopeFailure("home_scope_cart_alignment") {
            scopedHomes(ambiguousCart, SwiggyMcpClient.parseAddressesResponse(ambiguousCart), salt, groups)
        }
        assertScopeFailure("home_scope_anchor_format") { anchorGroups("bad") }
        val pair = """{"addresses":[$home,$wrong],"currentCartAddressId":"c"}"""
        val single = """{"addresses":[$home],"currentCartAddressId":"c"}"""
        assertScopeFailure("home_scope_saved_rows_alignment") {
            scopedHomes(pair, SwiggyMcpClient.parseAddressesResponse(single), salt, groups)
        }
        val changedId = row("other", "Home", "Unit 104, Block B, Elm Towers")
        val changedIdRaw = """{"addresses":[$changedId],"currentCartAddressId":"c"}"""
        assertScopeFailure("home_scope_row_id_alignment") {
            scopedHomes(single, SwiggyMcpClient.parseAddressesResponse(changedIdRaw), salt, groups)
        }
        val changedLabel = row("a", "Home", "Flat 104, Block B, Elm Towers")
        val changedLabelRaw = """{"addresses":[$changedLabel],"currentCartAddressId":"c"}"""
        assertScopeFailure("home_scope_row_label_alignment") {
            scopedHomes(single, SwiggyMcpClient.parseAddressesResponse(changedLabelRaw), salt, groups)
        }
        val wrongTextType = """{"addresses":[{"id":"a","addressCategory":"Home","label":"Unit 104, Block B, Elm Towers","addressLine":17}],"currentCartAddressId":"c"}"""
        assertScopeFailure("home_scope_text_field_type") {
            scopedHomes(wrongTextType, SwiggyMcpClient.parseAddressesResponse(wrongTextType), salt, groups)
        }
        val hugeLabel = "x".repeat(2049)
        val oversized = """{"addresses":[{"id":"a","addressCategory":"Home","label":"$hugeLabel"}],"currentCartAddressId":"c"}"""
        assertScopeFailure("home_scope_address_size") {
            scopedHomes(oversized, SwiggyMcpClient.parseAddressesResponse(oversized), salt, groups)
        }
        assertTrue(resolve(wrong, work).isEmpty())
        assertNull(resolve(home, row("d", "Home", "Flat 104, Block B, Elm Towers")).singleOrNull())
        assertThrows(IllegalArgumentException::class.java) { resolve(home, row("a", "Work", "Elsewhere")) }
        assertThrows(IllegalArgumentException::class.java) { resolve("""{"addressLine":"Unaligned row"}""", home) }
        assertTrue(!matchesAll("Unit 104, Block B, Elm", salt, groups))
        val overlap = anchorGroups(listOf(group("Flat 104"), group("104"), group("Elm Towers")).joinToString(":"))
        assertTrue(!matchesAll("Flat 104 Elm Towers", salt, overlap))

        // Structured address fields are diagnostic-only: a complete set spread across fields cannot
        // rescue an incomplete primary label, and a free-form note is never inspected as evidence.
        val splitEvidence = """{"addresses":[{"id":"a","addressCategory":"Home","label":"Unit 104, Block B","building":"Elm Towers"}],"currentCartAddressId":"c"}"""
        val splitCounts = mutableMapOf<String, Int>()
        assertTrue(scopedHomes(splitEvidence, SwiggyMcpClient.parseAddressesResponse(splitEvidence), salt, groups,
            splitCounts, diagnoseDirectAddressFields = true).isEmpty())
        assertEquals(1, splitCounts["diagnostic_building_anchor2_field_matches"])
        val noteOnly = """{"addresses":[{"id":"a","addressCategory":"Home","label":"Unit 104, Block B","notes":"Elm Towers"}],"currentCartAddressId":"c"}"""
        val noteCounts = mutableMapOf<String, Int>()
        assertTrue(scopedHomes(noteOnly, SwiggyMcpClient.parseAddressesResponse(noteOnly), salt, groups,
            noteCounts, diagnoseDirectAddressFields = true).isEmpty())
        assertEquals(0, noteCounts["diagnostic_building_field_presence"])
        assertEquals(0, noteCounts["diagnostic_street_locality_field_presence"])
        assertTrue(noteCounts.keys.none { it.endsWith("_anchor2_field_matches") })
        fun preview(raw: String, previewGroups: List<Set<String>> = groups) =
            scopedHomes(raw, SwiggyMcpClient.parseAddressesResponse(raw), salt, previewGroups,
                uniqueMatchingHomePreview = true).map { it.id }
        val fullHome = row("a", "Home", "Unit 104, Block B, Elm Towers")
        val fullRaw = """{"addresses":[$fullHome],"currentCartAddressId":"c"}"""
        assertEquals(listOf("a"), preview(fullRaw))
        val previewOnly = row("a", "Home", "Unit 104, Block B")
        assertEquals(listOf("a"), preview("""{"addresses":[$previewOnly],"currentCartAddressId":"c"}"""))
        val office = """{"id":"z","category":"Work","tag":"Office","label":"Unit 104, Block B"}"""
        assertEquals(listOf("a"), preview("""{"addresses":[$office,$previewOnly],"currentCartAddressId":"c"}"""))
        val disputedOffice = office.replace("Office", "Home")
        val disputedRaw = """{"addresses":[$disputedOffice,$previewOnly],"currentCartAddressId":"c"}"""
        val categoryCounts = mutableMapOf<String, Int>()
        assertTrue(scopedHomes(disputedRaw, SwiggyMcpClient.parseAddressesResponse(disputedRaw), salt, groups,
            categoryCounts, diagnoseDirectAddressFields = true).isEmpty())
        assertEquals(1, categoryCounts["visibleHomeRows"])
        assertEquals(1, categoryCounts["visibleHomeFlatBlockRows"])
        assertEquals(1, categoryCounts["conflictingHomeFlatBlockRows"])
        assertEquals(1, categoryCounts["consistentHomeFlatBlockRows"])
        assertScopeFailure("home_scope_category_conflict") {
            preview("""{"addresses":[$disputedOffice,$previewOnly],"currentCartAddressId":"c"}""")
        }
        assertTrue(resolve(previewOnly).isEmpty())
        val categoryConflict = fullHome.replace("\"addressCategory\":\"Home\"", "\"addressCategory\":\"Home\",\"addressTag\":\"Work\"")
        assertThrows(IllegalArgumentException::class.java) {
            preview("""{"addresses":[$categoryConflict],"currentCartAddressId":"c"}""")
        }
        val otherHome = row("b", "Home", "Elsewhere, Block B, Elm Towers")
        assertEquals(listOf("a"), preview("""{"addresses":[$fullHome,$otherHome],"currentCartAddressId":"c"}"""))
        val samePair = row("b", "Home", "Unit 104, Block B, Elsewhere")
        assertScopeFailure("home_scope_flat_block_not_unique") {
            preview("""{"addresses":[$fullHome,$samePair],"currentCartAddressId":"c"}""")
        }
        val overlapGroups = anchorGroups(listOf(group("Unit 104 Block"), group("Block B"), group("Elm Towers")).joinToString(":"))
        assertThrows(IllegalArgumentException::class.java) {
            preview("""{"addresses":[$fullHome],"currentCartAddressId":"c"}""", overlapGroups)
        }
        val missingFlat = row("a", "Home", "Elsewhere, Block B, Elm Towers")
        assertThrows(IllegalArgumentException::class.java) {
            preview("""{"addresses":[$missingFlat],"currentCartAddressId":"c"}""")
        }
        val misaligned = fullRaw.replace("\"id\":\"a\"", "\"id\":\"other\"")
        assertScopeFailure("home_scope_row_id_alignment") {
            scopedHomes(fullRaw, SwiggyMcpClient.parseAddressesResponse(misaligned), salt, groups,
                uniqueMatchingHomePreview = true)
        }
        assertTrue(permitPreview(0, "GET" to addr) && permitPreview(1, previewRoute.last()))
        assertTrue(!permitPreview(0, previewRoute.last()) && !permitPreview(1, "GET" to addr) &&
            !permitPreview(2, previewRoute.last()))
        for (path in listOf("/swiggy/cart/plan","/swiggy/cart/snapshot","/swiggy/cart/apply","/swiggy/checkout","/swiggy/payment"))
            assertTrue((0..2).none { permitPreview(it,"POST" to path) })
    }

    @Test fun oneExplicitOwnerHomeCataloguePreview() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("betaOwnerHomePreviewOnce") == "true")
        require(args.getString("betaIntentBaseUrl") == null && !AppConfig.isLocalBackend && AppConfig.backendApiKey.isNotBlank())
        val salt = args.getString("betaPreviewSalt").orEmpty()
        require(Regex("[a-f0-9]{32}").matches(salt))
        val groups = anchorGroups(args.getString("betaPreviewAnchors").orEmpty())
        val encoded = args.getString("betaPreviewRows").orEmpty()
        require(encoded.length in 4..512 && Regex("[a-zA-Z0-9_-]+").matches(encoded))
        val list = JsonParser(Base64.decode(encoded, Base64.URL_SAFE).toString(Charsets.UTF_8)).parseStrict() as JsonValue.Arr
        val rows = list.items.map { (it as JsonValue.Str).value }
        require(rows.size in 1..2 && rows.map(::words).distinct().size == rows.size && rows.all {
            it == it.trim() && it.length in 1..64 && words(it).size in 1..8 &&
                Regex("[\\p{L}\\p{M}\\p{Nd} -]+").matches(it)
        })
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        require(ctx.packageName == "live.betaapp.android")
        val token = runCatching { existingToken(ctx) }.getOrNull() ?: error("Existing QA identity is unavailable")
        val out = File(ctx.filesDir,"nov05-owner-home-catalogue-preview-scalar.json")
        require(!out.exists() && File(ctx.filesDir,"nov05-owner-home-catalogue-preview-spent.lock").createNewFile()) {
            "Preview already claimed; no retry"
        }
        val h = GroceryIntentCatalogReadOnlyTest()
        val log = mutableListOf<Pair<String,String>>()
        val step = AtomicInteger()
        val client = h.client(base, log, 35, previewRoute.toSet(), 2).newBuilder().addNetworkInterceptor { chain ->
            require(permitPreview(step.getAndIncrement(), chain.request().method to chain.request().url.encodedPath))
            chain.proceed(chain.request())
        }.build()
        val m = JSONObject().put("cartAuthority",false).put("homeMatchCount",-1).put("cartIdPresent",false)
            .put("cartDisagrees",false).put("queryCount",rows.size).put("outcome","ADDRESS_FAILED")
        try {
            val raw = h.requestJson(client,base,token,"GET",addr)
            val response = SwiggyMcpClient.parseAddressesResponse(raw)
            val homes = scopedHomes(raw,response,salt,groups)
            val cart = response.currentCartAddressId?.takeIf(String::isNotBlank)
            m.put("homeMatchCount",homes.size).put("cartIdPresent",cart != null).put("outcome","HOME_NOT_UNIQUE")
            val home = homes.singleOrNull() ?: return
            m.put("cartDisagrees",cart != null && cart != home.id).put("outcome","BATCH_FAILED")
            val wire = SwiggyMcpClient.recommendationBatchWire(home.id, rows, rows, List(rows.size) { null })
            val rawBatch = h.requestJson(client,base,token,"POST",previewRoute.last().second,postWire=wire)
            val result = wire.parse(rawBatch)
            require(areSwiggyRecommendationsOrdered(result, rows) &&
                directRows(JsonParser(rawBatch).parseStrict() as JsonValue.Obj, "results")
                    .map { (it.members["query"] as JsonValue.Str).value } == rows)
            m.put("rows",JSONArray(result.mapIndexed { i, r ->
                val item = ParsedItem(rawText=rows[i], query=rows[i], strictMatchPhrase=rows[i])
                val bound = r.candidates.filter { !it.skuId.isNullOrBlank() && swiggyMatchesProductIdentity(item, it.label) }
                JSONObject().put("candidateCount", r.candidates.size).put("boundIdentityCount", bound.size)
                    .put("exactTitleCount", bound.count { words(it.label.substringBefore(" · ")) == words(rows[i]) })
                    .put("unverified", r.catalogueMatchUnverified).put("searchUnavailable",r.searchProductsUnavailable)
            })).put("outcome","CATALOGUE_READ")
        } catch (e: Exception) {
            val code = Regex("Read-only intent catalogue HTTP ([0-9]{3})").find(e.message.orEmpty())?.groupValues?.get(1)?.toInt()
            m.put("httpFailureCode", code ?: 0)
        } finally {
            m.put("networkRequests",log.size)
            client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
            require(out.createNewFile()); out.writeText(m.toString())
            inst.sendStatus(0, Bundle().apply { putString("owner_home_preview_scalar", m.toString()) })
        }
    }
}
