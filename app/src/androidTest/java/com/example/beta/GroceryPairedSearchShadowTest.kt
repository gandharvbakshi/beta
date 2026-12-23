package com.example.beta

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.PreferenceStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/** One fixed retrieval observation; no basket, seller approval, price inference or commerce authority. */
@RunWith(AndroidJUnit4::class)
class GroceryPairedSearchShadowTest {
    private val source = "100 g safed til aur 500 g suji"
    private val spans = listOf("100 g safed til", "500 g suji")
    private val nouns = listOf("safed til", "suji")
    private val base = "https://units-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
    private val revision = "beta-backend-staging-intent-nov11-envelope-v57"
    private val routes = listOf("GET" to "/swiggy/addresses", "POST" to "/swiggy/intent/discovery-preview",
        "POST" to "/swiggy/recommendations/batch")
    private val stem = "nov11-query-first-paired-sesame-semolina-v1"
    private val flag = "betaPairedSearchOnce"
    private val english = Regex("[a-z]+(?:[ -][a-z]+){0,7}")
    private data class Discovered(val terms: List<String>, val hadSize: List<Boolean>)
    private fun queries(body: String): Discovered {
        val root = JsonParser(body).parseStrict() as JsonValue.Obj
        check(root.duplicateKeys.isEmpty() && root.members.keys == setOf("contract_version","segments") &&
            (root.members["contract_version"] as? JsonValue.Str)?.value == "grocery-discovery-preview-v1")
        val rows = mutableListOf<String>();val hadSize=mutableListOf<Boolean>()
        var pos = 0
        for (s in (root.members["segments"] as JsonValue.Arr).items) {
            val obj = s as JsonValue.Obj
            check(obj.duplicateKeys.isEmpty() && obj.members.keys == setOf("start_utf16","end_utf16","kind","query"))
            val start = (obj.members["start_utf16"] as JsonValue.Num).raw.toInt()
            val end = (obj.members["end_utf16"] as JsonValue.Num).raw.toInt()
            val q = (obj.members["query"] as JsonValue.Str).value
            check(start == pos && end in start+1..source.length)
            val literal = source.substring(start,end)
            when ((obj.members["kind"] as JsonValue.Str).value) {
                "product" -> {
                    check(literal.trim() == spans.getOrNull(rows.size))
                    val text=q.trim().lowercase(Locale.ROOT)
                    check(text.length in 2..80 && Regex("[a-z0-9 -]+").matches(text))
                    val amount=if(rows.isEmpty()) "100" else "500"
                    val size=Regex("""(?<![a-z0-9])${amount} *(?:grams?|gms?|g)(?![a-z0-9])""")
                    val hits=size.findAll(text).count();check(hits<=1)
                    val term=size.replace(text," ").trim().replace(Regex(" +")," ")
                    check(term.length in 2..64 && english.matches(term) &&
                        term.split(' ', '-').none { it == "aur" || it == "and" })
                    rows += term;hadSize += hits==1
                }
                "context" -> check(start >= spans[0].length && end <= source.indexOf(spans[1]) &&
                    literal.trim() in setOf("", "aur") && q.isEmpty())
                else -> error("unclear discovery segment")
            }
            pos=end
        }
        check(pos==source.length && rows.size==2 &&
            (setOf(rows[0],nouns[0]) intersect setOf(rows[1],nouns[1])).isEmpty())
        return Discovered(rows,hadSize)
    }

    private fun forms(generated: List<String>) = nouns.indices.map { i ->
        val literal=nouns[i];val term=generated[i]
        val mixed=(literal.split(' ') + term.split(' ', '-')).distinct().joinToString(" ")
        check(mixed.length<=80 && mixed.split(' ').size<=10)
        listOf(literal,term,mixed)
    }.also { check((it[0].toSet() intersect it[1].toSet()).isEmpty()) }
    private fun wire(home: String, qs: List<String>): SwiggyMcpClient.RecommendationBatchWire {
        check(home.isNotBlank() && qs.size in 2..6 && qs.distinct()==qs)
        // Explicit stable v57 projection. No interpreted predicates, implied amount or seller assessor.
        val body = mapOf("addressId" to home,"queries" to qs,"strictMatchPhrases" to List(qs.size) { null },
            "includeMerchandiseEvidence" to true)
        return SwiggyMcpClient.RecommendationBatchWire(SwiggyMcpClient.RecommendationBatchFields(body,null,null,true))
    }

    // Frozen deliberately narrow title observation, not an alias or match in the shopping flow.
    private val names = listOf(setOf("white sesame","white sesame seeds","white til","safed til","white til seeds"),
        setOf("semolina","suji","sooji","fine semolina","fine sooji","fine suji","semolina sooji","semolina suji"))
    private fun titleFits(i: Int, offer: RecommendationCandidate): Boolean {
        if (offer.catalogueBrandUncertain) return false
        val maker = offer.catalogueBrand?.takeIf {
            it.source=="search_variation" && it.spinId==offer.spinId && it.skuId==offer.skuId
        }?.name?.lowercase(Locale.ROOT)?.trim()?.takeIf(String::isNotEmpty)
        fun fits(s: String): Boolean {
            val text=s.trim().lowercase(Locale.ROOT)
            return text in names[i] || maker!=null &&
                listOf("$maker ","$maker - ").any { text.startsWith(it) && text.removePrefix(it) in names[i] }
        }
        val display = offer.variant?.let { offer.label.removeSuffix(" · $it") } ?: offer.label
        val titles = offer.catalogueIngredients?.titlesFor(offer.spinId,offer.skuId).orEmpty()
        return !offer.catalogueIngredientsInvalid && fits(display) && titles.all(::fits)
    }
    private fun metricFits(i: Int, offer: RecommendationCandidate): Boolean {
        val fields = offer.catalogueQuantityFields() ?: return false
        val size = if (i==0) "100" else "500"
        val exact=Regex("""(?i)^(?:net (?:weight|contents)\s*:\s*)?${size}\s*(?:g|gm|grams?)(?:\s+(?:pack|bag|pouch))?$""")
        val metric=Regex("""(?i)\d\s*(?:kg|g|gm|grams?|ml|litres?|l)\b""")
        return fields.any { (k,v) -> k!="subTitle" && exact.matches(v.trim()) } &&
            fields.none { (_,v) -> metric.containsMatchIn(v) && !exact.matches(v.trim()) }
    }

    private fun reportRows(raw: String, generated: Discovered, home: String): JSONArray {
        val byRow = forms(generated.terms)
        val qs = byRow.flatten().distinct()
        val parsed = wire(home,qs).parse(raw)
        check(areSwiggyRecommendationsOrdered(parsed,qs))
        val json = JsonParser(raw).parseStrict() as JsonValue.Obj
        val records = (json.members["results"] as JsonValue.Arr).items
        check(json.duplicateKeys.isEmpty() && records.size==qs.size && parsed.size==qs.size)
        return JSONArray(byRow.mapIndexed { i,pair ->
            val skuSets = mutableListOf<Set<Pair<String,String>>>()
            val jointSets = mutableListOf<Set<Pair<String,String>>>()
            val reports = pair.mapIndexed { k,term ->
                val ix=qs.indexOf(term); val record=records[ix] as JsonValue.Obj
                check(record.duplicateKeys.isEmpty() && (record.members["query"] as? JsonValue.Str)?.value==term)
                val rawOffers=(record.members["candidates"] as JsonValue.Arr).items
                val numeric=rawOffers.count { field ->
                    val o=field as? JsonValue.Obj
                    val n=(o?.members?.get("price") as? JsonValue.Num)?.raw
                    o!=null && o.duplicateKeys.isEmpty() && n!=null && n.length<=30 && n.toBigDecimalOrNull()?.signum()==1
                }
                val offers=parsed[ix].candidates
                fun ids(list: List<RecommendationCandidate>) = list.mapNotNull { o ->
                    o.skuId?.takeIf { it.isNotBlank() && o.spinId.isNotBlank() }?.let { o.spinId to it }
                }.toSet()
                val both=offers.filter { titleFits(i,it) && metricFits(i,it) }
                skuSets += ids(offers); jointSets += ids(both)
                JSONObject().put("form",listOf("literal","generated","combined")[k]).put("returned",rawOffers.size)
                    .put("parsed",offers.size).put("titleObservation",offers.count { titleFits(i,it) })
                    .put("sizeObservation",offers.count { metricFits(i,it) }).put("titleAndSize",both.size)
                    .put("positiveNumericPriceFields",numeric)
                    .put("verifiedInrSaleUnit",offers.count { it.catalogueUnitPrice?.belongsTo(it)==true })
                    .put("titleSizeAndVerifiedInr",both.count { it.catalogueUnitPrice?.belongsTo(it)==true })
            }
            JSONObject().put("row",i+1).put("forms",JSONArray(reports)).put("sameSearch",pair[0]==pair[1])
                .put("generatedTermContainedRequestedSize",generated.hadSize[i])
                .put("sharedSkuCount",(skuSets[0] intersect skuSets[1]).size)
                .put("sharedTitleAndSizeSkuCount",(jointSets[0] intersect jointSets[1]).size)
                .put("twoSearchesDistinctSkuCount",(skuSets[0] union skuSets[1]).size)
                .put("twoSearchesDistinctTitleAndSizeSkuCount",(jointSets[0] union jointSets[1]).size)
                .put("combinedDistinctSkuCount",skuSets[2].size).put("combinedDistinctTitleAndSizeSkuCount",jointSets[2].size)
                .put("combinedSharedWithTwoSearches",(skuSets[2] intersect (skuSets[0] union skuSets[1])).size)
                .put("combinedSharedTitleAndSizeWithTwoSearches",(jointSets[2] intersect (jointSets[0] union jointSets[1])).size)
        })
    }

    @Test fun frozenPairAndCountingOffline() {
        fun obj(start:Int,end:Int,kind:String,q:String) = JSONObject().put("start_utf16",start).put("end_utf16",end)
            .put("kind",kind).put("query",q)
        val start=source.indexOf(spans[1]); val firstEnd=spans[0].length
        val first=obj(0,firstEnd,"product","white sesame seeds");val join=obj(firstEnd,start,"context","")
        val last=obj(start,source.length,"product","semolina")
        fun body(vararg seg:JSONObject)=JSONObject().put("contract_version","grocery-discovery-preview-v1")
            .put("segments",JSONArray(seg.toList())).toString()
        val gen=queries(body(first,join,last));check(gen==Discovered(listOf("white sesame seeds","semolina"),listOf(false,false)))
        check(queries(body(obj(0,firstEnd+1,"product"," 100g White Sesame Seeds "),obj(firstEnd+1,start-1,"context",""),
            obj(start-1,source.length,"product","SEMOlina 500 Grams")))==Discovered(gen.terms,listOf(true,true)))
        check(forms(queries(body(obj(0,firstEnd,"product","safed til"),join,last)).terms).flatten().distinct().size==4)
        check(forms(listOf("white til seeds","suji"))==listOf(listOf("safed til","white til seeds","safed til white seeds"),List(3){"suji"}))
        for (bad in listOf(body(last,join,first),body(first,join,first),body(first,last),
            body(first,join,obj(start,source.length,"product","safed til")),body(first,join,obj(start,source.length,"unclear","")),
            body(first,join,obj(start,source.length,"product","semolina / private")),body(first,join,obj(start,source.length,"product","100 g semolina")),
            body(first,join,obj(start,source.length,"product","500 g semolina 500g")))) check(runCatching { queries(bad) }.isFailure)
        val terms=forms(gen.terms).flatten().distinct()
        fun result(q:String,vararg labels:String) = JSONObject().put("query",q).put("candidates",JSONArray(labels.map { label ->
            val id=label.lowercase(Locale.ROOT).replace(' ','-')
            JSONObject().put("spinId","spin-$id").put("skuId","sku-$id").put("label",label).put("price",10)
        }))
        // The same SKU can be repeated by different queries; different products must not
        // borrow its identity, or the real decoder correctly marks that evidence conflicting.
        val lab=listOf(listOf("White Sesame Oil","White Sesame Seeds"),listOf("White Sesame Seeds"),
            listOf("White Sesame Oil"),listOf("Semolina"),listOf("Suji Halwa"),listOf("Semolina"))
        val rows=terms.mapIndexed { i,q -> result(q,*lab[i].toTypedArray()) }
        fun envelope(values:List<JSONObject>)=JSONObject().put("merchandiseEvidenceVersion",1).put("results",JSONArray(values)).toString()
        val report=reportRows(envelope(rows),gen,"synthetic")
        check(report.getJSONObject(0).getInt("sharedSkuCount")==1)
        val records=(0..1).flatMap { i -> (0..2).map { report.getJSONObject(i).getJSONArray("forms").getJSONObject(it) } }
        val counts=records.map { it.getInt("titleObservation") }
        check(counts==listOf(1,1,0,1,0,1)) { "Synthetic title counts: $counts" }
        check(records.map { it.getInt("positiveNumericPriceFields") }==lab.map { it.size } &&
            records.all { it.getInt("verifiedInrSaleUnit")==0 })
        check(runCatching { reportRows(envelope(rows.reversed()),gen,"synthetic") }.isFailure)
    }

    private fun v59PackCounts(raw: String): JSONArray {
        // This installed parser verifies complete source coverage, amount refs, closed fields, and offer statuses.
        // Numeric observed_price is deliberately neither read nor counted as a currency quote here.
        val preview = ShelfPreviewTransport.parsePack(raw, source)
        val products = preview.segments.filter { it.kind == "product" }
        check(products.size == spans.size && preview.segments.all { row -> row.kind == "product" ||
            row.kind == "context" && source.substring(row.startUtf16, row.endUtf16).trim() in setOf("", "aur") })
        return JSONArray(products.mapIndexed { i, row ->
            val start = source.indexOf(spans[i])
            check(source.substring(row.startUtf16, row.endUtf16).trim() == spans[i])
            val shelf = requireNotNull(row.shelf)
            val requested = requireNotNull(row.requested)
            val expectedGrams = if (i == 0) 100.0 else 500.0
            fun target(m: ShelfPreviewTransport.Measure?) = m?.unit == "g" && m.value == expectedGrams
            val role = when {
                requested.state != "proposed" -> requested.state
                target(requested.quantity) && requested.perPack == null -> "total_target"
                target(requested.perPack) && requested.quantity == null -> "per_pack_target"
                else -> "other_or_mixed"
            }
            JSONObject().put("shelfStatus", shelf.status).put("returned", shelf.offers.size)
                .put("same", shelf.offers.count { it.kind == "same" })
                .put("different", shelf.offers.count { it.kind == "different" })
                .put("unknown", shelf.offers.count { it.kind == "unknown" })
                .put("editionEqual", shelf.offers.count { it.kind == "same" && it.sizeRelation == "equal" })
                .put("measureRole", role).put("exactSourceEdges", row.startUtf16 == start && row.endUtf16 == start + spans[i].length)
        })
    }

    private fun card(key: String, title: String, size: String): RecommendationCandidate {
        val ids = """"spinId":"s-$key","skuId":"$key""""
        val owned = """"version":1,"source":"search_variation",$ids"""
        val wire = """{"candidates":[{$ids,"label":"$title · $size","variant":"$size",
            "catalogueQuantity":{$owned,"fields":{"variantName":"$size"}},
            "catalogueIngredients":{$owned,"fields":{"title":"$title","variantName":"$size"}}}]}"""
        return SwiggyMcpClient.parseRecommendations(wire).candidates.single()
    }

    /** In-memory Standard parser and final request only. Never obtains a Context, client, token, or UI. */
    @Test fun scopedExclusionStandardReviewOffline() {
        val strong = card("a","Sugar-Free Almond Drink","200 ml")
        val weak = card("b","Unsweetened Almond Drink","200 ml")
        val milk = card("c","Milk","200 ml")
        val soap = card("d","Soap","1 bar")
        check(standardSugarWitness(strong) && !standardSugarWitness(weak) && !standardSugarWitness(milk) &&
            !standardSugarWitness(strong.copy(skuId="other")) &&
            !standardSugarWitness(strong.copy(subtitle="contains added sugar")))
        fun checkShelf(source: String, shelf: List<RecommendationCandidate>, expected: List<Pair<String,Int>>?) {
            val items = prepareSwiggyMcpItems(source) { null }
            val rec = SwiggyMcpClient.Recommendations(shelf)
            val checked = items.map { assessSwiggyIntentQuantity(it, rec) }
            val usable = checked.map { swiggyUsableCandidates(it,rec) }
            for (i in checked.indices) {
                val skipped = checked.indices.filter { it != i }.toSet()
                for (bad in shelf.filter { it === weak || it === milk }) {
                    check(bad !in usable[i])
                    check(SwiggyCartReviewRequest.build(checked,mapOf(i to bad),skipped) == null)
                }
            }
            val picks = usable.mapIndexedNotNull { i, options -> options.singleOrNull()?.let { i to it } }.toMap()
            val result = if (swiggyMcpItemValidationMessage(source,items) == null)
                SwiggyCartReviewRequest.build(checked,picks,emptySet()) else null
            check(result?.requestedItems?.map { it.skuId to it.quantity } == expected)
            if (soap in shelf) {
                check(checked.size == 2 && soap in usable[1])
                val sibling = SwiggyCartReviewRequest.build(checked,mapOf(1 to soap),setOf(0))
                check(sibling?.requestedItems?.single()?.let { it.skuId == soap.skuId && it.quantity == 1 } == true)
            }
        }
        for (source in listOf("bina cheeni wale 2 almond drinks","2 bina cheeni wale almond drinks"))
            checkShelf(source,listOf(strong,weak,milk),listOf("a" to 2))
        checkShelf("bina cheeni almond milk",listOf(weak,milk),null)
        val original = "bina cheeni wala almond drink and one bar of soap"
        checkShelf(original,listOf(weak,milk,soap),null)
        checkShelf(original,listOf(strong,weak,milk,soap),listOf("a" to 1,"d" to 1))
    }

    @Test fun standardDetachedPropertyCannotBeSkippedOffline() {
        // Pure objects; no installation, Context, preferences, request adapter or HTTP client.
        fun owned(sku: String, name: String, size: String): RecommendationCandidate {
            val spin = "s-$sku"
            val ingredient = CatalogueIngredientEvidence.parse(JsonValue.Obj(mapOf("version" to JsonValue.Num("1"),
                "source" to JsonValue.Str("search_variation"),"spinId" to JsonValue.Str(spin),"skuId" to JsonValue.Str(sku),
                "fields" to JsonValue.Obj(mapOf("title" to JsonValue.Str(name),"variantName" to JsonValue.Str(size))))),
                spin,sku,emptySet())
            return RecommendationCandidate(spinId=spin,skuId=sku,label="$name · $size",variant=size,
                catalogueIngredients=requireNotNull(ingredient),
                catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation",spin,sku,CatalogueQuantityFields(variantName=size)))
        }
        val plain = owned("plain-milk","Milk","200 ml")
        val contrary = owned("claimed-milk","Sugar-Free Milk","200 ml")
        val yogurt = owned("plain-yogurt","Yogurt","200 g")
        check(standardSugarWitness(contrary) && !standardSugarWitness(contrary.copy(skuId=plain.skuId)))
        val shelf = SwiggyMcpClient.Recommendations(listOf(plain,contrary,yogurt))
        fun prepare(text: String) = prepareSwiggyMcpItems(text) { null }.map { assessSwiggyIntentQuantity(it,shelf) }
        val control = prepare("1 milk")
        check(plain in swiggyUsableCandidates(control.single(),shelf))
        val allowed = SwiggyCartReviewRequest.build(control,mapOf(0 to plain),emptySet())
        check(allowed?.requestedItems?.singleOrNull()?.let { it.skuId==plain.skuId && it.quantity==1 } == true)

        for (text in listOf("1 milk; milk should not be sugar free", "2 milk; milk sugar-free nahi hona chahiye.",
                "1 yogurt; yogurt mein sugar nahi honi chahiye.")) {
            val held = prepare(text)
            check(held.flatMap { swiggyUsableCandidates(it,shelf) }.isEmpty())
            for (pick in shelf.candidates) {
                fun actionable(picks: Map<Int,RecommendationCandidate>, skipped: Set<Int>) =
                    !SwiggyCartReviewRequest.build(held,picks,skipped)?.requestedItems.isNullOrEmpty()
                check(!actionable(held.indices.associateWith { pick },emptySet()))
                check(!actionable(mapOf(0 to pick),held.indices.drop(1).toSet()))
            }
        }
        val legacy = com.example.beta.automation.InstructionParser.parse("milk; milk should not be sugar free")
        check(legacy.size==2)
        check(SwiggyCartReviewRequest.build(legacy,mapOf(0 to plain),setOf(1)) == null)
    }

    @Test fun standardEligibilityStagesSeparateEmptyRejectedAndEligibleOffline() {
        val item = prepareSwiggyMcpItems("one bar of soap") { null }.single()
        fun verify(row: SwiggyMcpClient.Recommendations, expected: Map<String,Int>): JSONObject {
            val checked = assessSwiggyIntentQuantity(item,row)
            val usable = swiggyUsableCandidates(checked,row,Int.MAX_VALUE)
            val stages = previewCandidateDecisionStages(checked,row,usable)
            val counts = stages.getJSONObject("eligibilityFirst")
            val observed = counts.keys().asSequence().associateWith { counts.getInt(it) }.filterValues { it != 0 }
            check(observed == expected && observed.values.sum() == row.candidates.size &&
                counts.getInt("ELIGIBLE") == usable.size)
            check(stages.has("emptyRecommendations") == row.candidates.isEmpty())
            return stages
        }
        val warnings = """{"candidates":[],"warnings":["catalogue_match_unverified","search_products_unavailable","private-sentinel"]}"""
        val empty = verify(SwiggyMcpClient.parseRecommendations(warnings),emptyMap()).getJSONObject("emptyRecommendations")
        check(empty.getBoolean("catalogueMatchUnverified") && empty.getBoolean("searchProductsUnavailable") &&
            empty.getString("disposition") == "server_match_filtered_and_upstream_search_unavailable" &&
            !empty.toString().contains("private-sentinel"))
        val soap = card("synthetic-key","Soap","1 bar")
        val denied = listOf(card("missing-id","Soap","1 bar").copy(spinId=""),
            card("invalid-limit","Soap","1 bar").copy(cataloguePurchaseLimitInvalid=true))
        verify(SwiggyMcpClient.Recommendations(denied),mapOf("MISSING_SPIN" to 1,"QUANTITY" to 1))
        verify(SwiggyMcpClient.Recommendations(denied + soap),mapOf("MISSING_SPIN" to 1,"QUANTITY" to 1,"ELIGIBLE" to 1))
    }

    @Test fun pairedV59PackCountsOffline() {
        val a = spans[0].length; val b = source.indexOf(spans[1])
        val observed = """{"label":"Synthetic","observed_price":8,"kind":"same","status":"observed","size_relation":"equal"}"""
        val raw = """{"contract_version":"grocery-shelf-pack-preview-v2","segments":[
            {"start_utf16":0,"end_utf16":$a,"kind":"product","query":"first","requested":{"state":"proposed",
             "quantity":{"ref":"n0:3","value":100,"unit":"g"},"per_pack":null},"shelf":{"status":"no_candidates","candidate_count":0,"offers":[]}},
            {"start_utf16":$a,"end_utf16":$b,"kind":"context","query":""},
            {"start_utf16":$b,"end_utf16":${source.length},"kind":"product","query":"second","requested":{"state":"proposed",
             "quantity":null,"per_pack":{"ref":"n$b:${b+3}","value":500,"unit":"g"}},"shelf":{"status":"returned","candidate_count":1,"offers":[$observed]}}]}"""
        val report = v59PackCounts(raw)
        check(report.getJSONObject(0).getString("measureRole") == "total_target" &&
            report.getJSONObject(1).getString("measureRole") == "per_pack_target" &&
            report.getJSONObject(1).getInt("editionEqual") == 1)
        for (field in listOf("skuId", "unitsToBuy", "amountPaise"))
            check(runCatching { v59PackCounts(raw.replace("\"label\":", "\"$field\":1,\"label\":")) }.isFailure)
        check(runCatching { v59PackCounts(raw.replace("\"end_utf16\":$a,", "\"end_utf16\":${a-1},")) }.isFailure)
    }

    @Test fun stockPackAtPairedRevisionOnce() = v59ReadOnce("betaPairedPackV59Once","nov11-paired-pack-stock-v59",
        ShelfPreviewTransport.PATH) { _,home,report,post ->
        val body = ShelfPreviewTransport.requestBody(ShelfPreviewTransport.Request(source,"openai",home,"pack"))
        report.put("rows",v59PackCounts(post(JSONObject(body),null)))
        Unit
    }

    @Test fun sourceFloorUnsaltedSeedsAtApprovedHomeV60Once() {
        val text = "one 100 g bag of roasted pumpkin seeds without salt"
        val noun = "pumpkin seeds"
        fun sha(value: String) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(Locale.ROOT,it) }
        check(sha(text) == "63ff6777a25ec141b0735cf801221227d423a5d437da70c8e7c8d5b8667a5687" &&
            text.contains(noun) && sha("0:${text.length}:$noun") == "399f3a2505eb4070c795756174fff0994def990b44c492c747525c9c72f39040")
        v59ReadOnce("betaSourceFloorSeedsV60Once","nov11-private-source-floor-seeds-v60",
            ShelfPreviewTransport.PATH, expectedRevision="beta-backend-staging-intent-nov11-floor-v60") { _,home,report,post ->
            // The pack wire does not attest which alias ran, the bound diet floor, raw selling unit or SKU.
            // Even an observed same-kind/equal-size label is NOT a verified salt-free purchase unit.
            report.put("sellerEvidenceOutcome","unproven")
            val body = ShelfPreviewTransport.requestBody(ShelfPreviewTransport.Request(text,"openai",home,"pack"))
            val segments = ShelfPreviewTransport.parsePack(post(JSONObject(body),null),text).segments
            val row = segments.singleOrNull()?.takeIf { it.kind=="product" && it.startUtf16==0 && it.endUtf16==text.length }
            val requested = row?.requested
            val shelf = row?.shelf
            val offers = shelf?.offers.orEmpty()
            report.put("productRows",segments.count { it.kind=="product" }).put("exactOriginalRow",row!=null)
                .put("oneSaleUnitProposed",requested?.quantity==ShelfPreviewTransport.Measure("n0:3",1.0,"count"))
                .put("exactPerPackProposed",requested?.perPack==ShelfPreviewTransport.Measure("n4:7",100.0,"g"))
                .put("shelfStatus",shelf?.status ?: "unbound").put("returnedOnExactRow",offers.size)
                .put("observed",offers.count { it.status=="observed" })
                .put("same",offers.count { it.kind=="same" }).put("different",offers.count { it.kind=="different" })
                .put("unknown",offers.count { it.kind=="unknown" })
                .put("sameAndSizeEqual",offers.count { it.kind=="same" && it.sizeRelation=="equal" })
            Unit
        }
    }

    private fun standardSugarWitness(c: RecommendationCandidate): Boolean {
        val evidence = c.catalogueIngredients ?: return false
        val titles = evidence.titlesFor(c.spinId,c.skuId).orEmpty()
        val owned = evidence.fieldsFor(c.spinId,c.skuId) ?: return false
        val primary = titles + evidence.variantsFor(c.spinId,c.skuId).orEmpty()
        return !c.catalogueIngredientsInvalid && titles.isNotEmpty() &&
            primary.any { swiggyHasExplicitIngredientAbsence(it,"sugar") } &&
            swiggyHasExplicitIngredientAbsence((owned + listOfNotNull(c.label,c.variant,c.subtitle)).joinToString(" · "),"sugar")
    }

    private fun ordinaryWire(home: String, rows: List<ParsedItem>) = SwiggyMcpClient.recommendationBatchWire(home,
        rows.map(::swiggyRecommendationQuery),rows.map { it.strictMatchPhrase },rows.map { it.ingredientProvenance },
        sourceItems=standardRestrictionWindow(rows), standardPhysicalEvidence=standardMerchandiseEvidenceNeeded(rows))

    @Test fun standardStockAndHistoryPreviewOnce() = v59ReadOnce("betaStandardStockHistoryV59Once",
        "nov11-standard-stock-history-exclusion-v59","/swiggy/recommendations/batch", "betaAllowNormalHistoryReads") { context,home,report,post ->
        val text = "bina cheeni wala almond drink and one bar of soap"
        val items = prepareSwiggyMcpItems(text) { PreferenceStore.lookup(context,it) }
        val plain = prepareSwiggyMcpItems(text) { null }
        val valid = items.size == 2 && swiggyMcpItemValidationMessage(text,items) == null &&
            items.map { it.rawText } == listOf("bina cheeni wala almond drink","one bar of soap") &&
            items[0].avoidPhrases == listOf("sugar") && items[1].avoidPhrases.isEmpty()
        report.put("twoSourceRows",valid)
        check(valid)
        val wire = ordinaryWire(home,items)
        // Refuse any local preference that changes the synthetic wire; never silently replace it or transmit it.
        check(wire.body == ordinaryWire(home,plain).body)
        report.put("requestedMerchandiseEvidence",JSONObject(wire.body).optBoolean("includeMerchandiseEvidence",false))
        val catalogue = wire.parse(post(null,wire))
        check(areSwiggyRecommendationsOrdered(catalogue,items.map(::swiggyRecommendationQuery)))
        val recs = SwiggyMcpClient.reconcileCatalogueVetoes(catalogue)
        val checked = items.mapIndexed { i,row -> assessSwiggyIntentQuantity(row,recs[i]) }
        val picks = mutableMapOf<Int,RecommendationCandidate>()
        fun priced(c: RecommendationCandidate) = c.catalogueUnitPrice?.belongsTo(c) == true
        report.put("rows",JSONArray(checked.mapIndexed { i,row ->
            val rec = recs[i]; val usable = swiggyUsableCandidates(row,rec,Int.MAX_VALUE)
            val suggested = swiggyAutomaticPackChoice(row,usable,rec.suggested)
            // No synthetic approval, fallback to another rank, or explicit shopper tap.
            val exact = suggested?.takeIf { c -> (i != 0 || standardSugarWitness(c)) && c.skuId?.isNotBlank() == true &&
                rec.candidates.count { it.skuId == c.skuId && it.spinId == c.spinId } == 1 &&
                resolveSwiggyCartQuantity(row,c) == SwiggyCartQuantityResolution.Exact(1) }
            if (exact != null) picks[i] = exact
            JSONObject().put("returned",rec.candidates.size).put("eligible",usable.size)
                .put("held",rec.candidates.size - usable.size).put("verifiedPrices",rec.candidates.count(::priced))
                .put("decisionStages",previewCandidateDecisionStages(row,rec,usable))
                .put("automaticSuggested",suggested != null).put("independentEligible",exact != null)
                .put("sugarWitnesses",if (i == 0) usable.count(::standardSugarWitness) else 0)
        }))
        val final = SwiggyCartReviewRequest.build(checked,picks,emptySet())
        if (final != null) check(final.quantityProposals.isEmpty() && final.requestedItems.size == 2 &&
            final.requestedItems.map { it.skuId to it.quantity } == checked.indices.map { requireNotNull(picks[it]).skuId to 1 })
        report.put("finalSelections",final?.requestedItems?.size ?: 0)
            .put("allFinalPricesVerified",final != null && picks.values.all(::priced))
        Unit
    }

    private val basicSource = "Please get me poha and toothpaste"
    private val basicSubjects = listOf("poha","toothpaste")

    // Deliberately narrow readback of the displayed, current SKU: never credit a noun substring or a maker alone.
    // Unrecognized modifiers/claims stay unproved; they are not a fresh reason to deny ordinary eligibility.
    private fun basicSubjectMatches(subject: String, c: RecommendationCandidate): Boolean {
        if (subject !in basicSubjects || c.spinId.isBlank() || c.skuId.isNullOrBlank() ||
            c.catalogueBrandUncertain || c.catalogueIngredientsInvalid || c.catalogueQuantityInvalid) return false
        val maker = c.catalogueBrand?.let {
            if (it.source != "search_variation" || it.spinId != c.spinId || it.skuId != c.skuId || it.name.isBlank()) return false
            it.name.trim().lowercase(Locale.ROOT)
        }
        if (maker == subject) return false
        fun title(raw: String) = raw.trim().lowercase(Locale.ROOT).let { it == subject ||
            maker != null && it in listOf("$maker $subject","$maker - $subject") }
        val display = c.variant?.takeIf { it.isNotBlank() }?.let { c.label.removeSuffix(" · $it") } ?: c.label
        val owned = c.catalogueIngredients?.let { evidence ->
            val names = evidence.titlesFor(c.spinId,c.skuId) ?: return false
            if (names.any { !title(it) }) return false
            evidence.fieldsFor(c.spinId,c.skuId) ?: return false
        }.orEmpty()
        return title(display) && (owned + swiggyRawCatalogueFields(c).drop(1)).all {
            title(it) || groceryPackMeasurePattern.matches(it.trim())
        }
    }

    @Test fun standardBasicLiteralSubjectAndWireOffline() {
        val rows = prepareSwiggyMcpItems(basicSource) { null }
        check(rows.map { it.rawText } == basicSubjects && rows.map(::swiggyRecommendationQuery) == basicSubjects &&
            rows.all { it.strictMatchPhrase == null && it.quantity == com.example.beta.automation.Quantity.Default })
        val body = JSONObject(ordinaryWire("synthetic",rows).body)
        check(body.keys().asSequence().toSet() == setOf("addressId","queries","strictMatchPhrases"))
        val good = card("p","Poha","500 g")
        check(basicSubjectMatches("poha",good) && !basicSubjectMatches("poha",card("mix","Poha Mix","500 g")) &&
            !basicSubjectMatches("poha",good.copy(skuId="other")) &&
            !basicSubjectMatches("toothpaste",card("fixture","Toothpaste Holder","100 g")))
    }

    /** A synthetic local endpoint replay; no Context, network client, installation token or device preferences. */
    @Test fun ordinaryLiteralRestrictionEndpointReplayOffline() {
        val encoded = InstrumentationRegistry.getArguments().getString("betaSyntheticLiteralWire")
        assumeTrue(encoded != null)
        check(requireNotNull(encoded).length in 1..32000)
        val packet = JSONObject(String(android.util.Base64.decode(encoded,android.util.Base64.URL_SAFE),Charsets.UTF_8))
        val source = "almond drink without milk powder and soap"
        val items = prepareSwiggyMcpItems(source) { null }
        val wire = ordinaryWire("fixture",items)
        check(wire.path == "/swiggy/recommendations/batch" &&
            JsonParser(wire.body).parseStrict() == JsonParser(packet.getJSONObject("request").toString()).parseStrict())
        val result = wire.parse(packet.getJSONObject("response").toString())
        check(areSwiggyRecommendationsOrdered(result,items.map(::swiggyRecommendationQuery)))
        val recs = SwiggyMcpClient.reconcileCatalogueVetoes(result)
        val rows = items.mapIndexed { i,row -> assessSwiggyIntentQuantity(row,recs[i]) }
        val choices = rows.mapIndexed { i,row -> i to swiggyUsableCandidates(row,recs[i]).single() }.toMap()
        val preview = SwiggyCartReviewRequest.build(rows,choices,emptySet())
        check(preview?.requestedItems?.map { it.skuId to it.quantity } == listOf("sku-proved" to 1,"sku-soap" to 1))
        check(preview?.quantityProposals?.isEmpty() == true)
    }

    @Test fun standardBasicPohaToothpasteAtApprovedHomeOnce() = v59ReadOnce("betaStandardBasicTwoV59Once",
        "nov11-standard-basic-poha-toothpaste-v59","/swiggy/recommendations/batch","betaAllowNormalHistoryReads") { context,home,report,post ->
        val rows = prepareSwiggyMcpItems(basicSource) { PreferenceStore.lookup(context,it) }
        val wire = ordinaryWire(home,rows)
        check(rows.map { it.rawText } == basicSubjects && rows.map(::swiggyRecommendationQuery) == basicSubjects &&
            swiggyMcpItemValidationMessage(basicSource,rows) == null && rows.all { it.strictMatchPhrase == null &&
                it.avoidPhrases.isEmpty() && it.quantity == com.example.beta.automation.Quantity.Default } &&
            wire.body == ordinaryWire(home,prepareSwiggyMcpItems(basicSource) { null }).body &&
            JSONObject(wire.body).keys().asSequence().toSet() == setOf("addressId","queries","strictMatchPhrases"))
        report.put("twoSourceRows",true)
        val result = wire.parse(post(null,wire))
        check(result.size == 2 && areSwiggyRecommendationsOrdered(result,basicSubjects))
        val recs = SwiggyMcpClient.reconcileCatalogueVetoes(result)
        val witnessed = mutableListOf<RecommendationCandidate>()
        fun priced(c: RecommendationCandidate) = c.catalogueUnitPrice?.belongsTo(c) == true
        report.put("rows",JSONArray(recs.mapIndexed { i,rec ->
            val checked = assessSwiggyIntentQuantity(rows[i],rec)
            val usable = swiggyUsableCandidates(checked,rec,Int.MAX_VALUE)
            val suggestion = swiggyAutomaticPackChoice(checked,usable,rec.suggested)
            val chosen = suggestion?.let { pick -> rec.candidates.singleOrNull { it.spinId == pick.spinId && it.skuId == pick.skuId }
                ?.takeIf { it == pick && it in usable && !it.skuId.isNullOrBlank() } }
            val single = chosen != null && resolveSwiggyCartQuantity(checked,chosen) == SwiggyCartQuantityResolution.Exact(1)
            val matched = chosen != null && basicSubjectMatches(basicSubjects[i],chosen)
            if (chosen != null && single && matched) witnessed += chosen
            JSONObject().put("returned",rec.candidates.size).put("eligible",usable.size)
                .put("decisionStages",previewCandidateDecisionStages(checked,rec,usable))
                .put("automaticSuggested",suggestion != null).put("currentSelection",chosen != null)
                .put("quantityExactlyOne",single).put("literalListingSubject",matched)
                .put("verifiedPrices",rec.candidates.count(::priced)).put("selectedPriceVerified",chosen?.let(::priced) == true)
        }))
        val both = witnessed.size == 2 && witnessed.distinctBy { it.spinId }.size == 2 && witnessed.distinctBy { it.skuId }.size == 2
        report.put("bothLiteralSubjectsAndExactUnits",both).put("bothSubjectsUnitsAndSalePrices",both && witnessed.all(::priced))
        Unit // Never construct a final cart request; this is a stock/ranking observation only.
    }

    /** Preregistered exposed regression, not unseen qualification. No selection, pin, plan or cart call. */
    @Test fun currentSellingEditionAndIngredientStockOnce() = v59ReadOnce("betaEditionWithIngredientV59Once",
        "nov11-standard-edition-ingredient-v59","/swiggy/recommendations/batch","betaAllowNormalHistoryReads") { context,home,report,post ->
        val command = "fresh mint not dried and tea without sugar"
        val rows = prepareSwiggyMcpItems(command) { PreferenceStore.lookup(context,it) }
        val wire = ordinaryWire(home,rows)
        check(rows.map { it.query } == listOf("fresh mint","tea") && rows[0].sellingFormContrast?.owns(rows[0]) == true &&
            rows[1].sellingFormContrast == null && rows.all { it.quantity == com.example.beta.automation.Quantity.Default } &&
            rows.map { standardRetrievalPredicates(it).map { p -> p.literalExclusion() } } == listOf(emptyList(),listOf("sugar")) &&
            swiggyMcpItemValidationMessage(command,rows) == null &&
            wire.body == ordinaryWire(home,prepareSwiggyMcpItems(command) { null }).body &&
            JSONObject(wire.body).optBoolean("includeMerchandiseEvidence",false))
        val raw = wire.parse(post(null,wire))
        check(areSwiggyRecommendationsOrdered(raw,rows.map(::swiggyRecommendationQuery)))
        val shelf = SwiggyMcpClient.reconcileCatalogueVetoes(raw)
        report.put("rows",JSONArray(rows.mapIndexed { i,row ->
            val rec = shelf[i]
            val eligible = swiggyUsableCandidates(assessSwiggyIntentQuantity(row,rec),rec,Int.MAX_VALUE)
            JSONObject().put("returned",rec.candidates.size).put("eligible",eligible.size)
                .put("ownedEvidence",rec.candidates.count { it.catalogueIngredients?.fieldsFor(it.spinId,it.skuId) != null })
                .put("verifiedPrices",eligible.count { it.catalogueUnitPrice?.belongsTo(it) == true })
                .put("sellerWitnesses",eligible.count { c -> if (i == 0) c.catalogueIngredients?.showsSellingForm(requireNotNull(row.sellingFormContrast),c) == true else standardSugarWitness(c) })
        }))
        Unit
    }

    private fun v59ReadOnce(optIn: String, receipt: String, path: String, extraOptIn: String? = null,
        expectedRevision: String = "beta-backend-staging-intent-nov11-paired-v59",
        observe: (Context,String,JSONObject,(JSONObject?,SwiggyMcpClient.ProfiledPost?) -> String) -> Unit) {
        val inst = InstrumentationRegistry.getInstrumentation(); val c = inst.targetContext
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString(optIn) == "true")
        check(args.keySet().filter { it.startsWith("beta", true) }.toSet() == (setOf(optIn, "betaMatchingHomePreview",
            "betaPreviewSalt", "betaPreviewAnchors", "betaPairedVerifiedRevision") + listOfNotNull(extraOptIn)) &&
            (extraOptIn == null || args.getString(extraOptIn) == "true") &&
            args.getString("betaMatchingHomePreview") == "true" &&
            args.getString("betaPairedVerifiedRevision") == expectedRevision)
        check(BuildConfig.DEBUG && BuildConfig.BETA_INTENT_INTERPRETED_ENABLED && !BuildConfig.BETA_INTENT_PUBLIC_OPENAI_ENABLED &&
            !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED && !AppConfig.isLocalBackend && AppConfig.backendBaseUrl == base &&
            AppConfig.backendApiKey.isNotBlank() && c.packageName == "live.betaapp.android")
        val salt=args.getString("betaPreviewSalt").orEmpty(); val anchors=args.getString("betaPreviewAnchors").orEmpty()
        val groups=anchors.split(':').map { it.split('.') }
        check(Regex("[a-f0-9]{32}").matches(salt) && anchors.length<=800 && groups.size==3 &&
            groups.all { it.size in 1..4 && it.all(Regex("[a-f0-9]{64}")::matches) } && groups.flatten().distinct().size==groups.flatten().size)
        fun quiet() {
            var active = true
            inst.runOnMainSync { active = Stage.values().any { it != Stage.DESTROYED &&
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it).isNotEmpty() } }
            check(!active && !SwiggyCartMutationGuard.isInFlight() && !SwiggyPendingCartStore(c).isPending() && !SwiggyCheckoutStore(c).isPending())
        }
        quiet()
        val scope = GroceryAddressIsolationOnceTest(); val token = scope.existingToken(c)
        val file = c.getFileStreamPath("$receipt.json")
        check(!file.exists() && c.getFileStreamPath("$receipt.spent").createNewFile()) { "Already attempted" }
        val allowed = listOf("GET" to "/swiggy/addresses", "POST" to path)
        val calls = mutableListOf<Pair<String,String>>(); val helper = GroceryIntentCatalogReadOnlyTest()
        var http = 0
        val client = helper.client(base,calls,90,allowed.toSet(),allowed.size).newBuilder().addNetworkInterceptor { chain ->
            check(allowed.getOrNull(calls.lastIndex) == (chain.request().method to chain.request().url.encodedPath))
            chain.proceed(chain.request()).also { http = it.code }
        }.build()
        val report = JSONObject().put("cartAuthority",false).put("wholeBasketQualified",false)
        var stage = "ADDRESS"
        try {
            val saved = helper.requestJson(client,base,token,"GET",allowed.first().second)
            val home = scope.ownerApprovedHomes(saved,SwiggyMcpClient.parseAddressesResponse(saved),salt,anchors,uniqueMatchingHomePreview=true).single()
            quiet(); stage = "SHELF"; http = 0
            observe(c,home.id,report) { body,wire ->
                helper.requestJson(client,base,token,"POST",path,body=body,postWire=wire).also { stage = "BIND" }
            }
            check(calls == allowed); quiet(); stage = "COMPLETE"
        } catch (_: Exception) {
            throw AssertionError("Private stock observation held at $stage")
        } finally {
            report.put("stage",stage).put("requests",calls.size).put("http",http)
            client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
            check(file.createNewFile()); file.writeText(report.toString())
        }
    }

    @Test fun stockOnceAtApprovedHome() {
        val inst=InstrumentationRegistry.getInstrumentation(); val c=inst.targetContext
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString(flag)=="true")
        check(args.keySet().filter { it.startsWith("beta",true) }.toSet()==setOf(flag,"betaMatchingHomePreview",
            "betaPreviewSalt","betaPreviewAnchors","betaPairedVerifiedRevision") &&
            args.getString("betaMatchingHomePreview")=="true" && args.getString("betaPairedVerifiedRevision")==revision)
        check(BuildConfig.DEBUG && BuildConfig.BETA_INTENT_INTERPRETED_ENABLED && !BuildConfig.BETA_INTENT_PUBLIC_OPENAI_ENABLED &&
            !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED && !AppConfig.isLocalBackend && AppConfig.backendBaseUrl==base &&
            AppConfig.backendApiKey.isNotBlank() && c.packageName=="live.betaapp.android")
        val salt=args.getString("betaPreviewSalt").orEmpty();val anchors=args.getString("betaPreviewAnchors").orEmpty()
        val groups=anchors.split(':').map { it.split('.') }
        check(Regex("[a-f0-9]{32}").matches(salt) && anchors.length<=800 && groups.size==3 &&
            groups.all { it.size in 1..4 && it.all(Regex("[a-f0-9]{64}")::matches) } && groups.flatten().distinct().size==groups.flatten().size)
        fun quiet() {
            var active=true
            inst.runOnMainSync {
                active=Stage.values().any { it!=Stage.DESTROYED && ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it).isNotEmpty() }
            }
            check(!active && !SwiggyCartMutationGuard.isInFlight() && !SwiggyPendingCartStore(c).isPending() && !SwiggyCheckoutStore(c).isPending())
        }
        quiet(); val scope=GroceryAddressIsolationOnceTest()
        val token=scope.existingToken(c)
        check(!c.getFileStreamPath("$stem.json").exists() && c.getFileStreamPath("$stem.spent").createNewFile()) { "Already attempted" }
        val calls=mutableListOf<Pair<String,String>>();val helper=GroceryIntentCatalogReadOnlyTest()
        val client=helper.client(base,calls,90,routes.toSet(),3).newBuilder().addNetworkInterceptor { chain ->
            check(routes.getOrNull(calls.lastIndex)==(chain.request().method to chain.request().url.encodedPath))
            chain.proceed(chain.request())
        }.build()
        var stage="ADDRESS";val report=JSONObject().put("case","paired-search-v1").put("cartAuthority",false)
            .put("wholeBasketQualified",false).put("priceOrSkuSelection",false)
        try {
            val raw=helper.requestJson(client,base,token,"GET",routes[0].second)
            val home=scope.ownerApprovedHomes(raw,SwiggyMcpClient.parseAddressesResponse(raw),salt,anchors,uniqueMatchingHomePreview=true).single()
            stage="DISCOVERY"
            val draft=helper.requestJson(client,base,token,"POST",routes[1].second,body=JSONObject().put("instruction",source).put("provider","openai"))
            stage="SOURCE_OR_QUERY_HELD";val generated=queries(draft);val terms=forms(generated.terms).flatten().distinct()
            stage="STOCK";val stock=helper.requestJson(client,base,token,"POST",routes[2].second,postWire=wire(home.id,terms))
            stage="RESPONSE";report.put("distinctSearchTerms",terms.size).put("rows",reportRows(stock,generated,home.id))
            check(calls==routes);quiet();stage="COMPLETE"
        } catch (_: Exception) { throw AssertionError("Fixed paired stock observation held at $stage") }
        finally {
            report.put("stage",stage).put("requests",calls.size)
            c.openFileOutput("$stem.json",Context.MODE_PRIVATE).use { it.write(report.toString().toByteArray()) }
            client.connectionPool.evictAll();client.dispatcher.executorService.shutdown()
        }
    }
}
