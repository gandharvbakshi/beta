package com.example.beta

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** One read-only transport observation. No Android UI, stock, cart, or independent price proof. */
@RunWith(AndroidJUnit4::class)
class CountedIndividualsPhoneTest {
    private val source="One muskmelon and two sweet limes."
    private val revision="beta-backend-staging-intent-nov13-individuals-v73"
    private val gate="betaCountedIndividualsOnce"
    private val marker="nov13-individuals-v73-counted-shelf.spent"
    private val targetSha="104e5ad8f36057d2ffddd9f5e5488170ab76b5905563264121be60c9cf622110"
    private val names=listOf("muskmelons?|musk melons?|kharbuja", "sweet limes?|mosambi|mausambi|mosambi sweet lime")
    private val titles=names.map { Regex("(?:(?:fresh|organic) )?(?:$it)(?: \\(fresh\\))?",RegexOption.IGNORE_CASE) }
    private val units=Regex("""1 (?:piece|pc|pcs)""",RegexOption.IGNORE_CASE)
    private val keys=setOf("start_utf16","end_utf16","count","outer","state","listing","unit_paise")
    private enum class Why { SHAPE, SPAN, COUNT, OUTER, STATE, TITLE, UNIT, PRICE }
    private class Fault(why:Why,row:Int):IllegalStateException("validator=${why.name.lowercase(java.util.Locale.ROOT)} row=$row")
    private inline fun <T> at(why:Why,row:Int,block:()->T):T = try { block() } catch(_:Exception) { throw Fault(why,row) }
    private class Tally(val held:Int,val unpriced:Int,val priced:Int) {
        val literal get()=unpriced+priced
        val stage get()=when { held==2 -> "source_only"; held==1 -> "partial"; else -> "both_literal" }
        fun safe()="stage=$stage source=2 held=$held literal=$literal unpriced=$unpriced price_seen=$priced independent_price=0 cart=0 ui=0"
    }
    private fun JsonValue.obj(keys:Set<String>)=(this as JsonValue.Obj).members.also { require(it.keys==keys) }
    private fun JsonValue.int()=(this as JsonValue.Num).raw.toInt()
    private fun JsonValue.str()=(this as JsonValue.Str).value
    private fun audit(raw:String):Tally {
        val header=at(Why.SHAPE,0) {
            require(raw.length in 1..65536)
            JsonParser(raw).parseStrict().obj(setOf("contract_version","rows","source_product_spans")).also {
                require(it.getValue("contract_version").str()=="counted-shelf-individuals-v1")
            }
        }
        val rows=at(Why.SHAPE,0) { (header.getValue("rows") as JsonValue.Arr).items.also { require(it.size==2) } }
        val spans=at(Why.SPAN,0) { (header.getValue("source_product_spans") as JsonValue.Arr).items.also { require(it.size==2) } }
        var cursor=0; var held=0; var unpriced=0; var priced=0
        for(i in rows.indices) {
            val n=i+1; val r=at(Why.SHAPE,n) { rows[i].obj(keys) }
            at(Why.SPAN,n) {
                val start=r.getValue("start_utf16").int(); val end=r.getValue("end_utf16").int()
                val witness=(spans[i] as JsonValue.Arr).items
                require(witness==listOf(JsonValue.Num(start.toString()),JsonValue.Num(end.toString())))
                require(start>=cursor && end>start && end<=source.length)
                // Only the full original noun/count clauses; the reader may own the joining word or final period.
                val phrase=source.substring(start,end)
                require(if(i==0) phrase=="One muskmelon" else phrase in setOf("two sweet limes","and two sweet limes","two sweet limes.","and two sweet limes."))
                cursor=end
            }
            at(Why.COUNT,n) { require(r.getValue("count")==JsonValue.Num(n.toString())) }
            val state=at(Why.STATE,n) { r.getValue("state").str().also { require(it in setOf("held","unpriced","priced")) } }
            val outer=r.getValue("outer"); val listing=r.getValue("listing"); val price=r.getValue("unit_paise")
            if(state=="held") {
                at(Why.OUTER,n) { require(outer==JsonValue.Null || outer==JsonValue.Str("piece")) }
                at(Why.TITLE,n) { require(listing==JsonValue.Null) }; at(Why.PRICE,n) { require(price==JsonValue.Null) }
                held++; continue
            }
            at(Why.OUTER,n) { require(outer==JsonValue.Str("piece")) }
            val parts=at(Why.TITLE,n) { listing.str().split(" · ").also { require(it.size==2 && titles[i].matches(it[0])) } }
            at(Why.UNIT,n) { require(units.matches(parts[1])) }
            at(Why.PRICE,n) {
                if(state=="priced") { require(price.int() in 1..100_000_000); priced++ }
                else { require(price==JsonValue.Null); unpriced++ }
            }
        }
        return Tally(held,unpriced,priced)
    }

    @Test fun independentIndividualsOracleOffline() {
        val a="""{"start_utf16":0,"end_utf16":13,"count":1,"outer":"piece","state":"unpriced","listing":"Fresh Muskmelon · 1 pc","unit_paise":null}"""
        val b="""{"start_utf16":18,"end_utf16":33,"count":2,"outer":"piece","state":"priced","listing":"Sweet Lime · 1 piece","unit_paise":35}"""
        val spans="[[0,13],[18,33]]"
        fun body(x:String=a,y:String=b,w:String=spans)="""{"contract_version":"counted-shelf-individuals-v1","source_product_spans":$w,"rows":[$x,$y]}"""
        fun hold(s:String)=s.replace(Regex(""""listing":"[^"]+""""),""""listing":null""").replace("unpriced","held")
            .replace("priced","held").replace("\"piece\"","null").replace(":35}",":null}")
        val t=audit(body()); check(t.held==0 && t.unpriced==1 && t.priced==1 && t.stage=="both_literal")
        check(audit(body(hold(a))).stage=="partial" && audit(body(hold(a),hold(b))).stage=="source_only")
        check(audit(body(y=b.replace("Sweet Lime","Mosambi"))).literal==2)
        fun rejects(raw:String,code:String) {
            val e=runCatching { audit(raw) }.exceptionOrNull()
            check(e is Fault && e.message==code && e.cause==null && e.suppressed.isEmpty())
        }
        rejects(body(y=b.replace("Sweet Lime","Lemon")),"validator=title row=2")
        rejects(body(x=a.replace("Fresh Muskmelon","Muskmelon Juice")),"validator=title row=1")
        rejects(body(y=b.replace("Sweet Lime","Sweet Lime ₹99")),"validator=title row=2")
        rejects(body(y=b.replace("1 piece","2 pcs")),"validator=unit row=2")
        rejects(body(y=b.replace("1 piece","500 g")),"validator=unit row=2")
        rejects(body(y=b.replace("\"count\":2","\"count\":1")),"validator=count row=2")
        rejects(body(y=b.replace(":35}",":null}")),"validator=price row=2")
        rejects(body(y=b.replace(":35}",":1.5}")),"validator=price row=2")
        rejects(body(y=b.replace(":35}",":100000001}")),"validator=price row=2")
        rejects(body(y=b.replace("\"piece\"","null")),"validator=outer row=2")
        rejects(body(y=b.replace("\"outer\":","\"skuId\":\"private-canary\",\"outer\":")),"validator=shape row=2")
        rejects(body(w="[[0,13]]"),"validator=span row=0")
        rejects(body(w="[[0,13],[19,33]]",y=b.replace(":18,",":19,")),"validator=span row=2")
    }

    @Test fun ownerHomeIndividualsOnce() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString(gate)=="true")
        val inst=InstrumentationRegistry.getInstrumentation(); val c=inst.targetContext
        val paths=listOf("GET" to "/swiggy/addresses","POST" to CountedShelfReview.PATH)
        val calls=mutableListOf<Pair<String,String>>(); var stage="preflight"
        var http:okhttp3.OkHttpClient?=null
        try {
            check(args.keySet().filter { it.startsWith("beta",true) }.toSet()==setOf(gate,"betaVerifiedRevision","betaPreviewSalt","betaPreviewAnchors") &&
                args.getString("betaVerifiedRevision")==revision)
            val salt=args.getString("betaPreviewSalt").orEmpty(); val anchors=args.getString("betaPreviewAnchors").orEmpty()
            val groups=anchors.split(':').map { it.split('.') }
            require(salt.matches(Regex("[a-f0-9]{32}")) && anchors.length<=800 && groups.size==3 &&
                groups.all { it.size in 1..4 && it.all(Regex("[a-f0-9]{64}")::matches) } && groups.flatten().distinct().size==groups.sumOf { it.size })
            val digest=MessageDigest.getInstance("SHA-256")
            File(c.applicationInfo.sourceDir).inputStream().buffered().use { input ->
                val buffer=ByteArray(65536); while(true) { val n=input.read(buffer); if(n<0) break; digest.update(buffer,0,n) }
            }
            check(c.packageName=="live.betaapp.android" && c.applicationInfo.splitSourceDirs.isNullOrEmpty() &&
                digest.digest().joinToString("") { "%02x".format(it) }==targetSha &&
                BuildConfig.BETA_INTENT_INTERPRETED_ENABLED && !BuildConfig.BETA_INTENT_PUBLIC_OPENAI_ENABLED &&
                !BuildConfig.BETA_INTENT_V2_ENABLED && !BuildConfig.BETA_INTENT_CONTEXT_ENABLED &&
                CountedShelfReview.enabled(BuildConfig.DEBUG,BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED,AppConfig.backendBaseUrl) &&
                AppConfig.backendApiKey.isNotBlank() && !SwiggyCartMutationGuard.isInFlight() &&
                !SwiggyPendingCartStore(c).isPending() && !SwiggyCheckoutStore(c).isPending())
            val helper=GroceryAddressIsolationOnceTest(); val token=helper.existingToken(c)
            val reader=GroceryIntentCatalogReadOnlyTest(); val sequence=AtomicInteger()
            val client=reader.client(CountedShelfReview.BASE,calls,95,paths.toSet(),2).newBuilder().addNetworkInterceptor { chain ->
                val r=chain.request()
                if(paths.getOrNull(sequence.getAndIncrement())!=(r.method to r.url.encodedPath)) throw IOException("Read sequence stopped")
                chain.proceed(r)
            }.build()
            http=client
            stage="marker"; check(c.getFileStreamPath(marker).createNewFile())
            stage="home"; val raw=reader.requestJson(client,CountedShelfReview.BASE,token,"GET",paths[0].second)
            val home=helper.ownerApprovedHomes(raw,SwiggyMcpClient.parseAddressesResponse(raw),salt,anchors,uniqueMatchingHomePreview=true).single()
            stage="preview"; val body=JSONObject().put("instruction",source).put("provider","openai").put("addressId",home.id).put("view","individuals")
            val reply=reader.requestJson(client,CountedShelfReview.BASE,token,"POST",paths[1].second,body)
            check(calls==paths)
            val t=audit(reply)
            inst.sendStatus(0,Bundle().apply { putString("counted_individuals","${t.safe()} requests=2") })
            stage=t.stage; check(t.literal==2)
        } catch(e:Fault) { throw e }
        catch(_:Exception) { error("Private individuals stopped: $stage requests=${calls.size}") }
        finally { http?.connectionPool?.evictAll(); http?.dispatcher?.executorService?.shutdown() }
    }
}
