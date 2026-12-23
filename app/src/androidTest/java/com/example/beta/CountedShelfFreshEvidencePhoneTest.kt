package com.example.beta

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** One private, read-only v71 reply. A wire quote is not independent confirmation of a shop price. */
@RunWith(AndroidJUnit4::class)
class CountedShelfFreshEvidencePhoneTest {
    // Read-only diagnostic on the already installed private build. Input is not configurable.
    private val ordinary = listOf("semolina", "chickpeas", "paneer")
    private val listSource = "Besan and instant coffee"
    private val basketNames = listOf("besan","instant coffee")
    private fun ordinaryWire(address: String, names: List<String> = ordinary) = SwiggyMcpClient.recommendationBatchWire(
        address, names, List(names.size){null}, List(names.size){null}).also {
        val body=JSONObject(it.body)
        check(body.keys().asSequence().toSet()==setOf("addressId","queries","strictMatchPhrases") &&
            body.getString("addressId")==address && body.getJSONArray("queries").length()==names.size &&
            body.getJSONArray("strictMatchPhrases").length()==names.size && names.indices.all { i ->
                body.getJSONArray("queries").getString(i)==names[i] && body.getJSONArray("strictMatchPhrases").isNull(i) })
    }

    @Test fun ordinaryWireCompatibilityOffline() { ordinaryWire("synthetic") }

    /** Installed app's eligibility and price evidence; no UI or cart action implied. */
    private fun projectList(shelf:List<SwiggyMcpClient.Recommendations>):org.json.JSONArray {
        val items=prepareSwiggyMcpItems(listSource){null}
        check(swiggyMcpItemValidationMessage(listSource,items)==null && items.map(::swiggyCatalogueLookup)==basketNames.map{it to null}
            && shelf.map { it.query }==basketNames)
        return org.json.JSONArray(items.mapIndexed { i,raw ->
            val rec=shelf[i]; val item=assessSwiggyIntentQuantity(raw,rec)
            val offers=swiggyUsableCandidates(item,rec)
            val choice=swiggyAutomaticPackChoice(item,offers,rec.suggested)
            fun priced(c:SwiggyMcpClient.RecommendationCandidate):Boolean =
                c.catalogueUnitPrice?.let { it.belongsTo(c) && it.amountPaise>0 }==true
            fun one(c:SwiggyMcpClient.RecommendationCandidate) =
                (resolveSwiggyCartQuantity(item,c) as? SwiggyCartQuantityResolution.Exact)?.cartUnits==1
            JSONObject().put("ranked",rec.candidates.size).put("eligible",offers.size)
                .put("rankedWithBoundPrice",rec.candidates.count(::priced)).put("eligibleExactOne",offers.count(::one))
                .put("pricedOneOptions",offers.count { one(it) && priced(it) })
                .put("automatic",choice!=null).put("pricedOneSelected",choice!=null && choice in offers && one(choice) && priced(choice))
        })
    }

    @Test fun ordinaryBasketCompatibilityOffline() {
        val wire=ordinaryWire("synthetic",basketNames)
        val rows=org.json.JSONArray(basketNames.map { JSONObject().put("query",it).put("candidates",org.json.JSONArray()) })
        check(projectList(wire.parse(JSONObject().put("results",rows).toString())).length()==2)
    }

    @Test fun ordinaryNamesAtApprovedHomeOnce() = observeOrdinary(false)
    @Test fun ordinaryBasketAtApprovedHomeOnce() = observeOrdinary(true)
    @Test fun currentPricedBasketAtApprovedHomeOnce() = observeOrdinary(true, true)

    private fun observeOrdinary(basket:Boolean, current:Boolean=false) {
        val flag=if(current) "betaCurrentPricePreviewOnce" else if(basket) "betaOrdinaryBasketOnce" else "betaOrdinaryNamesOnce"
        val names=if(basket) basketNames else ordinary
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString(flag)=="true")
        val inst=InstrumentationRegistry.getInstrumentation(); val ctx=inst.targetContext
        val base=if(current) "https://basket-review-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app" else CountedShelfReview.BASE
        val paths=listOf("GET" to "/swiggy/addresses","POST" to "/swiggy/recommendations/batch")
        val log=mutableListOf<Pair<String,String>>(); var stage="preflight"
        var http:okhttp3.OkHttpClient?=null; val statuses=mutableListOf<Int>()
        val out=JSONObject()
        try {
            check(args.keySet().filter { it.startsWith("beta",true) }.toSet()==setOf(
                flag,"betaVerifiedRevision","betaPreviewSalt","betaPreviewAnchors"))
            check(args.getString("betaVerifiedRevision")==if(current) "beta-backend-staging-intent-nov17-basket-v78"
                else "beta-backend-staging-intent-nov14-wire-v74")
            val digest=MessageDigest.getInstance("SHA-256")
            File(ctx.applicationInfo.sourceDir).inputStream().buffered().use { stream ->
                val buf=ByteArray(65536); while(true){ val n=stream.read(buf); if(n<0)break;digest.update(buf,0,n) } }
            val expected=if(current) "367b0dbb4e94b8a74f0188043082cc3b1812d2306ca9092170c0216daf29aead" else sha
            check(ctx.applicationInfo.splitSourceDirs.isNullOrEmpty() && digest.digest().joinToString(""){"%02x".format(it)}==expected &&
                ctx.packageName=="live.betaapp.android" && BuildConfig.DEBUG && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED &&
                AppConfig.backendBaseUrl==base && AppConfig.backendApiKey.isNotBlank() &&
                !SwiggyCartMutationGuard.isInFlight() && !SwiggyPendingCartStore(ctx).isPending() && !SwiggyCheckoutStore(ctx).isPending())
            if(basket) ordinaryBasketCompatibilityOffline() else ordinaryWire("synthetic")
            val helper=GroceryIntentCatalogReadOnlyTest(); val scope=GroceryAddressIsolationOnceTest()
            val salt=args.getString("betaPreviewSalt").orEmpty(); val anchors=args.getString("betaPreviewAnchors").orEmpty()
            val token=scope.existingToken(ctx)
            val client=helper.client(base,log,65,paths.toSet(),2).newBuilder().addNetworkInterceptor { chain ->
                val req=chain.request()
                check(paths.getOrNull(statuses.size)==(req.method to req.url.encodedPath))
                chain.proceed(req).also { statuses+=it.code }
            }.build(); http=client
            stage="one_shot"; check(ctx.getFileStreamPath(if(current) "nov20-besan-coffee-v78.spent"
                else if(basket) "nov20-besan-coffee-v74.spent" else "nov20-ordinary-names-v74.spent").createNewFile())
            stage="address_read"; val raw=helper.requestJson(client,base,token,"GET",paths[0].second)
            stage="address_scope"; val home=scope.ownerApprovedHomes(raw,SwiggyMcpClient.parseAddressesResponse(raw),
                salt,anchors,uniqueMatchingHomePreview=true).single()
            stage="ranked_read"; val wire=ordinaryWire(home.id,names)
            val rows=wire.parse(helper.requestJson(client,base,token,"POST",paths[1].second,postWire=wire))
            stage="verify"; check(log==paths && rows.map{it.query}==names)
            out.put("rows",if(basket) projectList(SwiggyMcpClient.reconcileCatalogueVetoes(rows)) else org.json.JSONArray(rows.mapIndexed { i,row ->
                val terms=listOf(setOf("semolina","rava","rawa","suji","sooji"),setOf("chickpeas","chickpea","chana"),setOf("paneer"))
                JSONObject().put("ranked",row.candidates.size).put("nameFamily",row.candidates.count { c ->
                    c.label.substringBefore(" · ").lowercase(java.util.Locale.ROOT).split(Regex("[^a-z]+")).any { it in terms[i] }
                }).put("unverified",row.catalogueMatchUnverified).put("searchUnavailable",row.searchProductsUnavailable)
            }))
            stage="complete"
        } catch (_: Exception) { throw AssertionError("Read-only stock check stopped: "+stage) }
        finally {
            out.put("stage",stage).put("statuses",org.json.JSONArray(statuses)).put("clientRequests",log.size)
            inst.sendStatus(0,Bundle().apply { putString("ordinary_catalogue",out.toString()) })
            http?.connectionPool?.evictAll();http?.dispatcher?.executorService?.shutdown()
        }
    }
    private val source = "Two packets of rice flour and one jar of strawberry jam."
    private val revision = "beta-backend-staging-intent-nov13-stock-notice-v71"
    private val sha = "104e5ad8f36057d2ffddd9f5e5488170ab76b5905563264121be60c9cf622110"
    private val gate = "betaCountedFreshEvidenceOnce"
    private val marker = "nov13-stock-notice-v71-fresh-evidence-01.spent"
    private val phrases = listOf("Two packets of rice flour", "one jar of strawberry jam")
    private val forms = listOf("packet","jar")
    private val amounts = listOf(2,1)
    // Deliberately closed. An unfamiliar brand or qualifier is not evidence for this test.
    private val titles = listOf(
        Regex("""(?i)(?:(?:Double Horse|Eastern|Manna|Aashirvaad|Organic Tattva|24 Mantra Organic) )?(?:White )?Rice Flour"""),
        Regex("""(?i)(?:(?:Kissan|Mapro|Mala's|Bonne Maman|St\. Dalfour) )?Strawberry Jam"""))
    private val metric = Regex("""(?i)([1-9][0-9]{0,4}(?:\.[0-9]{1,3})?|0\.[0-9]{1,3}) *(g|gm|gms|grams?|kg|kgs?|kilograms?)""")
    private val rootKeys = setOf("contract_version","rows")
    private val rowKeys = setOf("start_utf16","end_utf16","count","outer","state","listing","unit_paise","observations","observation_scope")
    private val obsKeys = setOf("title","seller_edition","quantity_description","edition_count","package_evidence")
    private fun JsonValue.obj(keys:Set<String>) = (this as JsonValue.Obj).members.also { check(it.keys==keys) }
    private fun Map<String,JsonValue>.str(k:String) = (getValue(k) as JsonValue.Str).value
    private fun Map<String,JsonValue>.num(k:String) = (getValue(k) as JsonValue.Num).raw.toInt()
    private fun metricValue(s:String):java.math.BigDecimal? {
        val m=metric.matchEntire(s) ?: return null
        val n=m.groupValues[1].toBigDecimal()
        if(n.signum()<=0) return null
        return if(m.groupValues[2].startsWith("k",true)) n.movePointRight(3) else n
    }
    private class Counts {
        var wireRows=0; var wireOptions=0; var wireCompared=0; var wirePriced=0
        var shape=0; var source=0; var option=0; var outer=0; var quote=0
        fun safe()="wire_rows=$wireRows wire_option_rows=$wireOptions wire_compared=$wireCompared wire_priced=$wirePriced " +
            "shape=$shape source=$source identity=$option exact_outer=$outer quote=$quote merchant_price_verified=0 cart=0 ui=0"
    }
    private enum class Outcome { SHAPE,SOURCE,OPTION,OUTER,QUOTE,STRICT_WIRE }

    private fun inspect(raw:String,c:Counts):Outcome {
        if(raw.length !in 1..65_536) return Outcome.SHAPE
        val rows=try {
            val root=JsonParser(raw).parseStrict().obj(rootKeys)
            check(root.str("contract_version")=="counted-shelf-observations-v1")
            (root.getValue("rows") as JsonValue.Arr).items.also { check(it.size<=20) }
        } catch (_:Exception) { return Outcome.SHAPE }
        // Count uninterpreted wire claims FIRST, even if either row subsequently fails the oracle.
        c.wireRows=rows.size
        for(v in rows) {
            val m=(v as? JsonValue.Obj)?.members ?: continue
            if((m["observations"] as? JsonValue.Arr)?.items?.isNotEmpty()==true)c.wireOptions++
            if(m["observation_scope"]==JsonValue.Str("returned_page_compared"))c.wireCompared++
            if(m["state"]==JsonValue.Str("priced"))c.wirePriced++
        }
        if(rows.size!=2)return Outcome.SHAPE
        for((i,v) in rows.withIndex()) try {
            val r=v.obj(rowKeys); val obs=(r.getValue("observations") as JsonValue.Arr).items
            check(obs.size<=32)
            val state=r.str("state"); val listing=r.getValue("listing"); val money=r.getValue("unit_paise")
            check(state in setOf("held","listing_only","unpriced","priced"))
            val scope=r.str("observation_scope")
            check(scope in setOf("partial","returned_page_compared"))
            val groups=obs.map { it.obj(obsKeys) }
            check(groups.all { it.num("edition_count") in 1..32 } && groups.sumOf { it.num("edition_count") }<=32)
            check((listing is JsonValue.Str && state!="held" || listing==JsonValue.Null && state=="held") &&
                (money is JsonValue.Num && state=="priced" || money==JsonValue.Null && state!="priced"))
            c.shape++
            val lo=r.num("start_utf16"); val hi=r.num("end_utf16")
            if(lo !in 0 until hi || hi>source.length || r.num("count")!=amounts[i] || r.str("outer")!=forms[i])continue
            val phrase=source.substring(lo,hi)
            // Accept only these literal offsets/spans in the frozen instruction, no reordered ownership.
            if(phrase !in (if(i==0) setOf(phrases[i]) else setOf(phrases[i],phrases[i]+".","and "+phrases[i],"and "+phrases[i]+".")))continue
            c.source++
            if(groups.isEmpty() || groups.any { !titles[i].matches(it.str("title")) })continue
            c.option++
            if(scope!="returned_page_compared" || groups.size!=1)continue
            val g=groups.single(); val form=forms[i]; val label=g.str("seller_edition")
            val named="1 $form"; val title=g.str("title")
            if(g.num("edition_count")!=1 || g.str("package_evidence")!="requested_outer" ||
                g["quantity_description"]!=JsonValue.Str(named) ||
                label!=named && metricValue(label.removeSuffix(" $form"))==null ||
                listing!=JsonValue.Str("$title · $label"))continue
            c.outer++
            // Currency convention is the paise wire field, not independently verified shop money.
            if(state=="priced" && (money as? JsonValue.Num)?.raw?.toLongOrNull() in 1L..100_000_000L)c.quote++
        } catch (_:Exception) { /* only aggregates leave the device; continue evaluating the sibling */ }
        return when {
            c.shape!=2 -> Outcome.SHAPE
            c.source!=2 -> Outcome.SOURCE
            c.option!=2 -> Outcome.OPTION
            c.outer!=2 -> Outcome.OUTER
            c.quote!=2 -> Outcome.QUOTE
            else -> Outcome.STRICT_WIRE
        }
    }

    @Test fun coldOracleOffline() {
        val a="""{"start_utf16":0,"end_utf16":25,"count":2,"outer":"packet","state":"priced","listing":"Rice Flour · 500 g","unit_paise":4000,"observations":[{"title":"Rice Flour","seller_edition":"500 g","quantity_description":"1 packet","edition_count":1,"package_evidence":"requested_outer"}],"observation_scope":"returned_page_compared"}"""
        val b="""{"start_utf16":30,"end_utf16":55,"count":1,"outer":"jar","state":"priced","listing":"Strawberry Jam · 250 g","unit_paise":9000,"observations":[{"title":"Strawberry Jam","seller_edition":"250 g","quantity_description":"1 jar","edition_count":1,"package_evidence":"requested_outer"}],"observation_scope":"returned_page_compared"}"""
        fun grade(x:String=a,y:String=b):Pair<Outcome,Counts> {
            val c=Counts()
            return inspect("""{"contract_version":"counted-shelf-observations-v1","rows":[$x,$y]}""",c) to c
        }
        check(grade().first==Outcome.STRICT_WIRE)
        val bad=grade(a.replace("Rice Flour","Rice Flour Face Scrub"))
        check(bad.first==Outcome.OPTION && bad.second.wirePriced==2 && bad.second.quote==1)
        for(t in listOf("Rice Flour Mix","Roasted Rice Flour","Brown Rice Flour","Rice Flour 2 Pack"))
            check(grade(a.replace("Rice Flour",t)).first==Outcome.OPTION)
        for(t in listOf("Mixed Fruit Strawberry Jam","Strawberry Jam Cookies","Strawberry Jam Sugar Free"))
            check(grade(y=b.replace("Strawberry Jam",t)).first==Outcome.OPTION)
        for(x in listOf(a.replace("1 packet","1 bag"),a.replace("500 g","500 ml"),a.replace("500 g","2 x 250 g"),
            a.replace("requested_outer","metric_only"),a.replace("returned_page_compared","partial"),
            a.replace("\"edition_count\":1","\"edition_count\":2")))check(grade(x).first==Outcome.OUTER)
        check(grade(a.replace("\"count\":2","\"count\":1")).first==Outcome.SOURCE)
        check(grade(y=b.replace("9000","0")).first==Outcome.QUOTE)
        check(grade(a.replace("\"priced\"","\"unpriced\"").replace("4000","null")).first==Outcome.QUOTE)
        check(grade(a.replace("\"count\":2","\"count\":2,\"count\":2")).first==Outcome.SHAPE)
        check(grade(y=b.replace("\"title\"","\"extra\":true,\"title\"")).first==Outcome.SHAPE)
    }

    @Test fun ownerHomeFreshEvidenceOnce() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString(gate)=="true")
        val inst=InstrumentationRegistry.getInstrumentation(); val ctx=inst.targetContext
        val requests=mutableListOf<Pair<String,String>>()
        val counts=Counts(); var stage="preflight"; var client:okhttp3.OkHttpClient?=null
        fun report()=inst.sendStatus(0,Bundle().apply {
            putString("counted_evidence","stage=$stage requests=${requests.size} ${counts.safe()}")
        })
        try {
            check(args.keySet().filter { it.startsWith("beta",true) }.toSet()==setOf(gate,"betaVerifiedRevision","betaPreviewSalt","betaPreviewAnchors") &&
                args.getString("betaVerifiedRevision")==revision)
            val digest=MessageDigest.getInstance("SHA-256")
            File(ctx.applicationInfo.sourceDir).inputStream().buffered().use { input ->
                val buf=ByteArray(65536); while(true){val n=input.read(buf);if(n<0)break;digest.update(buf,0,n)}
            }
            check(ctx.applicationInfo.splitSourceDirs.isNullOrEmpty() && digest.digest().joinToString(""){"%02x".format(it)}==sha &&
                ctx.packageName=="live.betaapp.android" && BuildConfig.BETA_INTENT_INTERPRETED_ENABLED &&
                !BuildConfig.BETA_INTENT_PUBLIC_OPENAI_ENABLED && !BuildConfig.BETA_INTENT_V2_ENABLED && !BuildConfig.BETA_INTENT_CONTEXT_ENABLED &&
                CountedShelfReview.enabled(BuildConfig.DEBUG,BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED,AppConfig.backendBaseUrl) &&
                AppConfig.backendApiKey.isNotBlank() && !SwiggyCartMutationGuard.isInFlight() &&
                !SwiggyPendingCartStore(ctx).isPending() && !SwiggyCheckoutStore(ctx).isPending())
            val salt=args.getString("betaPreviewSalt").orEmpty(); val anchors=args.getString("betaPreviewAnchors").orEmpty()
            val groups=anchors.split(':').map { it.split('.') }
            check(salt.matches(Regex("[a-f0-9]{32}")) && anchors.length<=800 && groups.size==3 &&
                groups.all { it.size in 1..4 && it.all(Regex("[a-f0-9]{64}")::matches) } && groups.flatten().distinct().size==groups.sumOf { it.size })
            val isolation=GroceryAddressIsolationOnceTest(); val token=isolation.existingToken(ctx)
            val helper=GroceryIntentCatalogReadOnlyTest(); val base=CountedShelfReview.BASE
            val paths=listOf("GET" to "/swiggy/addresses","POST" to CountedShelfReview.PATH)
            var sent=0
            val http=helper.client(base,requests,95,paths.toSet(),2).newBuilder().addNetworkInterceptor { chain ->
                val req=chain.request()
                if(paths.getOrNull(sent++)!=(req.method to req.url.encodedPath))throw IOException("Stopped")
                chain.proceed(req).also { response ->
                    val prefix=if(sent==1)"address" else "preview"
                    stage=prefix+when {
                        response.isSuccessful -> "_body" // distinguish response/body validation from no HTTP response
                        response.code in setOf(401,403) -> "_http_auth"
                        response.code==404 -> "_http_unavailable"
                        response.code==409 -> "_http_conflict"
                        response.code==422 -> "_http_rejected" // route suppresses reason; not necessarily source
                        response.code==429 -> "_http_limited"
                        response.code in 500..599 -> "_http_upstream"
                        else -> "_http_other"
                    }
                }
            }.build()
            client=http
            stage="one_shot"
            check(ctx.getFileStreamPath(marker).createNewFile())
            stage="address_transport"
            val raw=helper.requestJson(http,base,token,"GET",paths[0].second)
            stage="address_scope"
            val home=isolation.ownerApprovedHomes(raw,SwiggyMcpClient.parseAddressesResponse(raw),salt,anchors,
                uniqueMatchingHomePreview=true).single()
            val body=JSONObject().put("instruction",source).put("addressId",home.id).put("view","observations").put("provider","openai")
            stage="preview_transport"
            val reply=helper.requestJson(http,base,token,"POST",paths[1].second,body)
            check(requests==paths)
            stage="response_shape"
            val outcome=inspect(reply,counts)
            stage=outcome.name.lowercase(java.util.Locale.ROOT)
            check(outcome==Outcome.STRICT_WIRE)
        } catch (_:Exception) {
            throw AssertionError("Read-only probe stopped: $stage") // no parser/HTTP exception, body or cause
        } finally {
            report()
            client?.connectionPool?.evictAll(); client?.dispatcher?.executorService?.shutdown()
        }
    }
}
