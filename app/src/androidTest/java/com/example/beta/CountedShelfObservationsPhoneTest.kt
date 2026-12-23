package com.example.beta

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** One private read, not a shopper UI, commercial price oracle, account change, or cart test. */
@RunWith(AndroidJUnit4::class)
class CountedShelfObservationsPhoneTest {
    private enum class Basket(val source:String, val gate:String, val revision:String, val marker:String) {
        V70("One packet of turmeric powder and two bottles of mustard oil.","betaCountedObservationsOnce",
            "beta-backend-staging-intent-nov13-observations-v70","nov13-observations-v70-counted-shelf.spent"),
        V71("One packet of cumin seeds and two bottles of groundnut oil.","betaCountedStockNoticeOnce",
            "beta-backend-staging-intent-nov13-stock-notice-v71","nov13-stock-notice-v71-counted-shelf.spent"),
    }
    private val frozenMainSha = "104e5ad8f36057d2ffddd9f5e5488170ab76b5905563264121be60c9cf622110"
    private val rootKeys = setOf("contract_version","rows")
    private val rowKeys = setOf("start_utf16","end_utf16","count","outer","state","listing","unit_paise","observations","observation_scope")
    private val observedKeys = setOf("title","seller_edition","quantity_description","package_evidence","edition_count")
    private val plainSize = Regex("""([1-9][0-9]{0,5}(?:\.[0-9]{1,3})?|0\.[0-9]{1,3}) *(g|kg|ml|mL|l|L)""")
    private val sellerSize = Regex("""(?i)([1-9][0-9]{0,5}(?:\.[0-9]{1,3})?|0\.[0-9]{1,3}) *(g|gms?|grams?|kgs?|kilograms?|ml|millilit(?:er|re)s?|l|ltrs?|lit(?:er|re)s?)""")
    private val unsafeLabel = Regex("""(?i)\b(?:INR|Rs|rupees?|MRP|SKU|SPIN|ID|price)\b|\p{Sc}|\p{N}|[×†‡+*/\\:=]|[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]""")
    private val formWord = Regex("""(?i)\b(?:packs?|packets?|bags?|bottles?|cartons?|cans?|tins?|tubs?|jars?|boxes|box|bars?|pouches?|sachets?|refills?|tubes?)\b""")
    private val words = listOf(Regex("""(?i)\b(?:turmeric|haldi)[\s-]+powder\b"""),Regex("""(?i)\b(?:mustard|sarson)[\s-]+(?:oil|tel)\b"""))
    private val wrong = Regex("""(?i)\b(?:mix(?:ed|ture)?|blend(?:ed)?|capsules?|tablets?|soap|shampoo|hair|massage|body|paste|seeds?|pickle|face|skin|cream|supplement|coconut|sesame|peanut|sunflower|flavou?red)\b""")
    private val forms = listOf("packet","bottle")
    private val phrases = listOf("one packet of turmeric powder","two bottles of mustard oil")
    private val stockPhrases = listOf("one packet of cumin seeds","two bottles of groundnut oil")
    private val stockWords = listOf(
        Regex("""(?i)\b(?:cumin[ -]+seeds?|whole[ -]+cumin|cumin[ -]+whole|(?:whole|sabut)[ -]+jeera|jeera[ -]+(?:whole|seeds?))\b"""),
        Regex("""(?i)\b(?:ground[ -]?nut|pea[ -]?nut)[ -]+oil\b"""),
    )
    private val stockWrong = Regex("""(?i)\b(?:mix(?:es|ed|ture)?|blends?|blended|roast(?:ed)?|ground(?![ -]+nut\b)|black|kala|shah(?:i)?|caraway|nigella|powder(?:ed)?|season(?:ed|ing)?|masala|extract|oleoresin|butter|flavou?r(?:ed|ing)?|scent(?:ed)?|infused|spray|paste|snacks?|chutney|pickle|soap|shampoo|hair|massage|body|cream|capsules?|tablets?|cake|candy|fake|imitation|substitute|free|not|without|mustard|sunflower|sesame|coconut|olive|palm|soy(?:a|bean)?|rapeseed|canola|rice|coriander|fennel|chia|flax|ajwain|pepper|notes?|notebooks?|toys?|candles?|labels?|baskets?|combos?|kits?|assorted|offers?|discount|cashback|off|save|paise|cents?|dollars?|limit(?:ed)?|stock|coupon|up[ -]+to)\b""")
    private fun stockTitle(i:Int, title:String):Boolean {
        if (!stockWords[i].containsMatchIn(title) || stockWrong.containsMatchIn(title) ||
            !Regex("""[\p{L}\p{M} ()',.&|/-]+""").matches(title)) return false
        // Distinct literal goods; a mixed title cannot count for either row.
        val foreign=if(i==0) Regex("""(?i)\b(?:oil|ground[ -]?nuts?|pea[ -]?nuts?)\b""")
            else Regex("""(?i)\b(?:cumin|jeera|seeds?)\b""")
        val suffixWords=Regex("""[\p{L}\p{M}]+""").findAll(title.substring(stockWords[i].find(title)!!.range.last+1))
            .map { it.value.lowercase(java.util.Locale.ROOT) }
        val qualifiers=if(i==0) setOf("seeds","seed","cumin","jeera","whole","sabut","organic","premium","packet")
            else setOf("pure","groundnut","peanut","oil","filtered","unfiltered","refined","unrefined","cold","wood","pressed","organic","cooking","bottle")
        return !foreign.containsMatchIn(title) && suffixWords.all { it in qualifiers }
    }

    private class Counts {
        var rows=0; var partial=0; var compared=0; var observedRows=0; var metric=0; var outer=0; var priced=0
        var firstEmptyRow=0
        fun safe() = "rows=$rows partial=$partial returned_page_compared=$compared observed_rows=$observedRows metric_only=$metric requested_outer=$outer priced_seen=$priced"
    }
    private enum class Stage { RESPONSE_SHAPE, SOURCE_SPAN, LISTING_IDENTITY, METRIC_FORM, MONEY, MISSING_PRICE, LISTING_ABSENT }
    // Row 0 is the envelope. Never retain the failing object, value, parser error or its cause.
    private class Fault(stage:Stage,row:Int): IllegalStateException("validator=${stage.name.lowercase(java.util.Locale.ROOT)} row=$row")
    private inline fun <T> at(stage:Stage,row:Int,rule:()->T):T =
        try { rule() } catch (_:Exception) { throw Fault(stage,row) }
    private val moneyKeys=setOf("price","unit_price","unit_paise","mrp","currency","amount")
    private val moneyText=Regex("""(?i)\p{Sc}|\b(?:inr|rs|rupees?|mrp|price|paise)\b""")
    private fun JsonValue.obj(keys:Set<String>,row:Int):Map<String,JsonValue> {
        val m=at(Stage.RESPONSE_SHAPE,row) { (this as JsonValue.Obj).members }
        if(m.keys!=keys) {
            val stage=when {
                (m.keys-keys).any { it.lowercase(java.util.Locale.ROOT) in moneyKeys } -> Stage.MONEY
                keys==rowKeys && m["state"]==JsonValue.Str("priced") && "unit_paise" !in m -> Stage.MISSING_PRICE
                else -> Stage.RESPONSE_SHAPE
            }
            throw Fault(stage,row)
        }
        return m
    }
    private fun Map<String,JsonValue>.str(k:String) = (getValue(k) as JsonValue.Str).value
    private fun Map<String,JsonValue>.int(k:String) = (getValue(k) as JsonValue.Num).raw.toInt()
    private fun String.measure(i:Int,basket:Basket): GroceryPackMeasure? {
        val m = (if(basket==Basket.V71) sellerSize else plainSize).matchEntire(this) ?: return null
        val n = m.groupValues[1].toBigDecimal()
        val unit = when(m.groupValues[2].lowercase(java.util.Locale.ROOT)) {
            "g","gm","gms","gram","grams" -> "g"
            "kg","kgs","kilogram","kilograms" -> "kg"
            "ml","milliliter","milliliters","millilitre","millilitres" -> "ml"
            else -> "l" // Only the closed volume spellings above can reach this branch.
        }
        if (n.signum() <= 0 || (unit in setOf("kg","g")) != (i == 0)) return null
        return GroceryPackMeasure.of(n,unit)
    }
    private fun audit(raw:String,basket:Basket=Basket.V70): Counts {
        val source=basket.source
        val expected=if(basket==Basket.V70) phrases else stockPhrases
        val root=at(Stage.RESPONSE_SHAPE,0) {
            require(raw.length in 1..65536)
            JsonParser(raw).parseStrict()
        }.obj(rootKeys,0)
        val rows=at(Stage.RESPONSE_SHAPE,0) {
            check(root.str("contract_version")=="counted-shelf-observations-v1")
            (root.getValue("rows") as JsonValue.Arr).items.also { require(it.size==2) }
        }
        val counts=Counts()
        var cursor=0
        for ((i,value) in rows.withIndex()) {
            val row=i+1
            val r=value.obj(rowKeys,row)
            at(Stage.SOURCE_SPAN,row) {
                val lo=r.int("start_utf16"); val hi=r.int("end_utf16")
                require(lo >= cursor && lo < hi && hi <= source.length)
                cursor=hi
                val phrase=source.substring(lo,hi).trim().trimEnd('.').lowercase(java.util.Locale.ROOT)
                require((if(i==1) phrase.removePrefix("and ") else phrase) == expected[i] && r.int("count")==i+1 && r.str("outer")==forms[i])
            }
            counts.rows++
            val observations=at(Stage.RESPONSE_SHAPE,row) {
                when(r.str("observation_scope")) {
                    "partial" -> counts.partial++
                    "returned_page_compared" -> counts.compared++
                    else -> error("Unknown comparison scope")
                }
                (r.getValue("observations") as JsonValue.Arr).items.also { require(it.size<=32) }
            }
            if(observations.isNotEmpty()) counts.observedRows++
            else if(counts.firstEmptyRow==0) counts.firstEmptyRow=row
            val listings=mutableSetOf<String>()
            val exact=mutableSetOf<String>()
            val groups=mutableSetOf<List<String?>>()
            var editions=0
            for(v in observations) {
                val obs=v.obj(observedKeys,row) // No IDs, money, actions or arbitrary metadata.
                val title=at(Stage.LISTING_IDENTITY,row) { obs.str("title") }
                val label=at(Stage.METRIC_FORM,row) { obs.str("seller_edition") }
                val qty=at(Stage.METRIC_FORM,row) { if(obs["quantity_description"]==JsonValue.Null) null else obs.str("quantity_description") }
                val type=at(Stage.METRIC_FORM,row) { obs.str("package_evidence") }
                val count=at(Stage.RESPONSE_SHAPE,row) { obs.int("edition_count").also {
                    require(it in 1..32 && it+editions <= 32 && groups.add(listOf(title,label,qty,type)))
                } }
                editions+=count
                at(if(moneyText.containsMatchIn(title)) Stage.MONEY else Stage.LISTING_IDENTITY,row) {
                require(title.length in 1..180 && title==title.trim() && !unsafeLabel.containsMatchIn(title) &&
                    (if(basket==Basket.V70) words[i].containsMatchIn(title) && !wrong.containsMatchIn(title) else stockTitle(i,title)) &&
                    formWord.findAll(title).all { it.value.equals(forms[i],true) })
                }
                val outer=forms[i]
                at(if(moneyText.containsMatchIn(label)||qty?.let(moneyText::containsMatchIn)==true) Stage.MONEY else Stage.METRIC_FORM,row) {
                when(type) {
                    "metric_only" -> {
                        val size=requireNotNull(label.measure(i,basket))
                        require(qty==null || qty.measure(i,basket)==size)
                        counts.metric++
                    }
                    "requested_outer" -> {
                        require(qty=="1 $outer")
                        val suffix=if(i==0) "weight" else "volume"
                        require(label=="1 $outer" || label.removeSuffix(" $outer").measure(i,basket)!=null ||
                            label.startsWith("1 $outer; net $suffix ") && label.substringAfter("1 $outer; net $suffix ").measure(i,basket)!=null)
                        exact+=title; exact+="$title · $label"; counts.outer++
                    }
                    else -> error("Unknown package evidence")
                }
                }
                listings+=title; listings+="$title · $label"
            }
            val state=at(Stage.RESPONSE_SHAPE,row) { r.str("state") }
            if(state=="held") {
                at(Stage.LISTING_IDENTITY,row) { require(r["listing"]==JsonValue.Null) }
                at(Stage.MONEY,row) { require(r["unit_paise"]==JsonValue.Null) }
            }
            else {
                at(Stage.RESPONSE_SHAPE,row) { check(r.str("observation_scope")=="returned_page_compared" && editions==1) }
                val listing=at(Stage.LISTING_IDENTITY,row) { r.str("listing") }
                at(if(moneyText.containsMatchIn(listing)) Stage.MONEY else Stage.LISTING_IDENTITY,row) { require(listing in listings) }
                when(state) {
                    "listing_only","unpriced" -> {
                        at(Stage.METRIC_FORM,row) { require((listing in exact)==(state=="unpriced")) }
                        at(Stage.MONEY,row) { require(r["unit_paise"]==JsonValue.Null) }
                    }
                    // Legitimate independent commercial response, never a price verified by this test.
                    "priced" -> {
                        at(Stage.METRIC_FORM,row) { require(listing in exact) }
                        at(if(r["unit_paise"]==JsonValue.Null) Stage.MISSING_PRICE else Stage.MONEY,row) {
                            require(r.int("unit_paise") in 1..100_000_000)
                        }
                        counts.priced++
                    }
                    else -> throw Fault(Stage.RESPONSE_SHAPE,row)
                }
            }
        }
        return counts
    }

    @Test fun observationContractRejectsHiddenMoneyAndEditionIdsOffline() {
        val source=Basket.V70.source
        val a="One packet of turmeric powder"; val b="two bottles of mustard oil"
        val obs="""{"title":"Turmeric Powder","seller_edition":"100 g","quantity_description":"100 g","package_evidence":"metric_only","edition_count":1}"""
        val row="""{"start_utf16":0,"end_utf16":${a.length},"count":1,"outer":"packet","state":"held","listing":null,"unit_paise":null,"observations":[$obs],"observation_scope":"partial"}"""
        val other="""{"start_utf16":${source.indexOf(b)},"end_utf16":${source.length},"count":2,"outer":"bottle","state":"held","listing":null,"unit_paise":null,"observations":[],"observation_scope":"returned_page_compared"}"""
        fun wire(first:String) = """{"contract_version":"counted-shelf-observations-v1","rows":[$first,$other]}"""
        val observed=audit(wire(row))
        check(observed.rows==2 && observed.partial==1 && observed.compared==1 && observed.observedRows==1 &&
            observed.metric==1 && observed.outer==0 && observed.priced==0)
        for (bad in listOf(row.replace("\"edition_count\":1","\"skuId\":\"s\",\"edition_count\":1"),
                row.replace("\"edition_count\":1","\"unit_paise\":300,\"edition_count\":1"),
                row.replace("Turmeric Powder","Mustard Oil"),row.replace("Turmeric Powder","Turmeric Powder Body Cream"),
                row.replace("100 g","100 g x 2"),row.replace("metric_only","requested_outer"),
                row.replace("Turmeric Powder","Turmeric Powder ₹99"),row.replace("\"unit_paise\":null","\"unit_paise\":500")))
            check(runCatching { audit(wire(bad)) }.isFailure)
        val legitimate=row.replace("\"quantity_description\":\"100 g\"","\"quantity_description\":\"1 packet\"")
            .replace("metric_only","requested_outer").replace("partial","returned_page_compared").replace("\"held\"","\"priced\"")
            .replace("\"listing\":null","\"listing\":\"Turmeric Powder · 100 g\"").replace("\"unit_paise\":null","\"unit_paise\":500")
        check(audit(wire(legitimate)).priced==1)
        check(audit(wire(row.replace("[$obs]","[]"))).observedRows==0)
    }

    @Test fun stockNoticeOracleOffline() {
        val basket=Basket.V71
        fun row(i:Int,title:String,label:String,description:String):String {
            val phrase=stockPhrases[i]; val lo=basket.source.lowercase(java.util.Locale.ROOT).indexOf(phrase)
            val item="""{"title":"$title","seller_edition":"$label","quantity_description":"$description","package_evidence":"metric_only","edition_count":1}"""
            return """{"start_utf16":$lo,"end_utf16":${lo+phrase.length},"count":${i+1},"outer":"${forms[i]}","state":"held","listing":null,"unit_paise":null,"observations":[${if(title.isEmpty()) "" else item}],"observation_scope":"partial"}"""
        }
        val a=row(0,"Whole Cumin Seeds (Jeera)","100 gms","0.1 kilograms")
        val b=row(1,"Cold Pressed Peanut Oil","1 ltr","1000 millilitres")
        fun read(x:String=a,y:String=b)=audit("""{"contract_version":"counted-shelf-observations-v1","rows":[$x,$y]}""",basket)
        val gold=read(); check(gold.rows==2 && gold.observedRows==2 && gold.partial==2 && gold.metric==2 && gold.outer==0 && gold.priced==0)
        check(read(y=b.replace("Peanut Oil","Groundnut Oil")).observedRows==2)
        val exact=b.replace("1000 millilitres","1 bottle").replace("metric_only","requested_outer")
        check(read(y=exact).let { it.outer==1 && it.metric==1 && it.priced==0 })
        check(read(y=row(1,"","","")).observedRows==1 && read(row(0,"","",""),row(1,"","","")).observedRows==0)
        for(title in listOf("Black Cumin Seeds","Roasted Cumin Seeds","Cumin Seeds Seasoning","Ground Cumin Seeds",
                "Cumin Seeds Powder","Cumin Seeds & Coriander","Cumin Seeds Toy","Turmeric Powder",
                "Cumin Seeds ₹99","Cumin Seeds SKU ID","Cumin Seeds MRP","Groundnut Oil"))
            check(runCatching { read(a.replace("Whole Cumin Seeds (Jeera)",title)) }.isFailure)
        for(title in listOf("Peanut Butter","Groundnut Oil Blend","Peanut Oil & Sunflower Oil","Roasted Peanut Oil",
                "Peanut Oil Dispenser","Fake Groundnut Oil","Groundnut Oil Shampoo","Peanut Oil Stock Limit","Cumin Seeds"))
            check(runCatching { read(y=b.replace("Cold Pressed Peanut Oil",title)) }.isFailure)
        for(bad in listOf(a.replace("100 gms","100 ml"),a.replace("100 gms","100 gms x 2"),a.replace("100 gms","100 gms ₹5"),
                a.replace("0.1 kilograms","0.2 kilograms"),a.replace("\"edition_count\"","\"cap\":2,\"edition_count\""),
                a.replace("\"edition_count\"","\"skuId\":\"opaque\",\"edition_count\""),a.replace("\"edition_count\"","\"price\":2,\"edition_count\""),
                a.replace("\"count\":1","\"count\":2"),a.replace("metric_only","requested_outer")))
            check(runCatching { read(bad) }.isFailure)
        check(runCatching { read(y=b.replace("1 ltr","1 kg")) }.isFailure)
        check(runCatching { read(y=b.replace("\"count\":2","\"count\":1")) }.isFailure)
    }

    private fun qualify(metrics:Counts,basket:Basket) {
        if(basket==Basket.V71 && metrics.observedRows!=2 ||
            basket==Basket.V70 && metrics.priced==0 && metrics.observedRows==0)
            throw Fault(Stage.LISTING_ABSENT,metrics.firstEmptyRow)
    }

    @Test fun closedFailureAttributionOffline() {
        fun rejected(expected:String,rule:()->Unit) {
            val e=runCatching(rule).exceptionOrNull()
            // Exact output equality, with no cause/suppressed details: payload and parser messages cannot escape.
            check(e is Fault && e.message==expected && e.cause==null && e.suppressed.isEmpty())
        }
        for(basket in Basket.values()) {
            val names=if(basket==Basket.V70) listOf("Turmeric Powder","Mustard Oil") else listOf("Cumin Seeds","Groundnut Oil")
            fun row(i:Int):String {
                val phrase=(if(basket==Basket.V70) phrases else stockPhrases)[i]
                val lo=basket.source.lowercase(java.util.Locale.ROOT).indexOf(phrase)
                val edition="1 ${forms[i]}"
                return """{"start_utf16":$lo,"end_utf16":${lo+phrase.length},"count":${i+1},"outer":"${forms[i]}","state":"unpriced","listing":"${names[i]}","unit_paise":null,"observations":[{"title":"${names[i]}","seller_edition":"$edition","quantity_description":"$edition","package_evidence":"requested_outer","edition_count":1}],"observation_scope":"returned_page_compared"}"""
            }
            val a=row(0); val b=row(1)
            fun read(x:String=a,y:String=b)=audit("""{"contract_version":"counted-shelf-observations-v1","rows":[$x,$y]}""",basket)
            qualify(read(),basket) // Missing price on an expressly unpriced observation is legitimate.
            rejected("validator=response_shape row=0") { audit("""{"private_example_address": """,basket) }
            rejected("validator=response_shape row=2") { read(y=b.replace("\"edition_count\"","\"private_example_id\":true,\"edition_count\"")) }
            rejected("validator=source_span row=1") { read(a.replace("\"end_utf16\":","\"end_utf16\":99")) }
            rejected("validator=listing_identity row=2") { read(y=b.replace(names[1],"Private Example Title")) }
            rejected("validator=metric_form row=1") { read(a.replace("1 packet","private_example_edition")) }
            rejected("validator=money row=2") { read(y=b.replace("\"unit_paise\":null","\"unit_paise\":98765")) }
            rejected("validator=money row=1") { read(a.replace(names[0],"${names[0]} ₹98765")) }
            rejected("validator=missing_price row=2") { read(y=b.replace("unpriced","priced")) }
            rejected("validator=missing_price row=1") { read(a.replace("unpriced","priced").replace("\"unit_paise\":null,","")) }
            fun empty(s:String)=s.replace(Regex(""""observations":\[\{[^}]*}\]"""),""""observations":[]""")
                .replace("unpriced","held").replace(Regex(""""listing":"[^"]*""""),""""listing":null""")
            rejected("validator=listing_absent row=1") { qualify(read(empty(a),empty(b)),basket) }
            if(basket==Basket.V71) rejected("validator=listing_absent row=2") { qualify(read(y=empty(b)),basket) }
        }
    }

    @Test fun ownerHomeObservationsOnce() = ownerHomeOnce(Basket.V70)
    @Test fun ownerHomeStockNoticeOnce() = ownerHomeOnce(Basket.V71)

    private fun ownerHomeOnce(basket:Basket) {
        val gate=basket.gate
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString(gate)=="true")
        check(args.keySet().filter { it.startsWith("beta",true) }.toSet()==setOf(gate,"betaVerifiedRevision","betaPreviewSalt","betaPreviewAnchors") &&
            args.getString("betaVerifiedRevision")==basket.revision)
        val inst=InstrumentationRegistry.getInstrumentation()
        val c=inst.targetContext
        if(basket==Basket.V71) {
            val digest=java.security.MessageDigest.getInstance("SHA-256")
            java.io.File(c.applicationInfo.sourceDir).inputStream().buffered().use { input ->
                val buffer=ByteArray(64*1024)
                while(true) { val n=input.read(buffer); if(n<0) break; digest.update(buffer,0,n) }
            }
            check(c.applicationInfo.splitSourceDirs.isNullOrEmpty() &&
                digest.digest().joinToString("") { "%02x".format(it) }==frozenMainSha) { "Frozen private target required" }
        }
        check(c.packageName=="live.betaapp.android" && BuildConfig.BETA_INTENT_INTERPRETED_ENABLED && !BuildConfig.BETA_INTENT_PUBLIC_OPENAI_ENABLED &&
            CountedShelfReview.enabled(BuildConfig.DEBUG,BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED,AppConfig.backendBaseUrl) &&
            AppConfig.backendApiKey.isNotBlank() && !SwiggyCartMutationGuard.isInFlight() && !SwiggyPendingCartStore(c).isPending() && !SwiggyCheckoutStore(c).isPending())
        val salt=args.getString("betaPreviewSalt").orEmpty(); val anchors=args.getString("betaPreviewAnchors").orEmpty()
        val groups=anchors.split(':').map { it.split('.') }
        require(salt.matches(Regex("[a-f0-9]{32}")) && anchors.length<=800 && groups.size==3 &&
            groups.all { it.size in 1..4 && it.all(Regex("[a-f0-9]{64}")::matches) } && groups.flatten().distinct().size==groups.sumOf { it.size })
        val addr=GroceryAddressIsolationOnceTest(); val token=addr.existingToken(c)
        val h=GroceryIntentCatalogReadOnlyTest()
        val paths=listOf("GET" to "/swiggy/addresses","POST" to CountedShelfReview.PATH)
        val requests=mutableListOf<Pair<String,String>>()
        val sequence=AtomicInteger()
        val guard=h.client(CountedShelfReview.BASE,requests,95,paths.toSet(),2)
        val client=guard.newBuilder().addNetworkInterceptor { chain ->
            val req=chain.request(); val next=sequence.getAndIncrement()
            if(paths.getOrNull(next)!=(req.method to req.url.encodedPath)) throw IOException("Read-only sequence stopped")
            chain.proceed(req)
        }.build()
        check(c.getFileStreamPath(basket.marker).createNewFile()) { "Private observation already attempted" }
        var state="address_check"
        try {
            val saved=h.requestJson(client,CountedShelfReview.BASE,token,"GET",paths[0].second)
            val home=addr.ownerApprovedHomes(saved,SwiggyMcpClient.parseAddressesResponse(saved),salt,anchors,uniqueMatchingHomePreview=true).single()
            state="preview_read"
            val body=JSONObject().put("instruction",basket.source).put("provider","openai").put("addressId",home.id).put("view","observations")
            val reply=h.requestJson(client,CountedShelfReview.BASE,token,"POST",paths[1].second,body)
            check(requests==paths)
            state="wire_check"
            val metrics=audit(reply,basket)
            state=when {
                metrics.priced>0 -> "priced_seen_not_commercially_verified"
                basket==Basket.V71 && metrics.observedRows==1 -> "one_row_literal_only"
                metrics.observedRows>0 -> "literal_observation_verified"
                else -> "source_only"
            }
            val extra=if(basket==Basket.V71) " caps=not_assessed" else ""
            inst.sendStatus(0,Bundle().apply { putString("counted_observations","stage=$state ${metrics.safe()} requests=2 cart=0 ui=0$extra") })
            qualify(metrics,basket)
        } catch (e:Fault) {
            // Fault carries only the closed validator name and row; no backend value or cause.
            throw e
        } catch (_: Exception) {
            // Never export a JSON parser/network exception, title, asset ID, address or price.
            error("Private observation stopped: $state; requests=${requests.size}")
        } finally {
            client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
        }
    }
}
