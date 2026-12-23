package com.example.beta

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Source-only private v72 smoke check. No seller, address, UI, or cart read is permitted. */
@RunWith(AndroidJUnit4::class)
class CountedReadingPooledHostTest {
    private val base="https://counted-shelf-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
    private val path="/swiggy/intent/counted-reading-preview"
    private val revision="beta-backend-staging-intent-nov13-pooled-v72"
    private val targetSha="104e5ad8f36057d2ffddd9f5e5488170ab76b5905563264121be60c9cf622110"
    private val gate="betaCountedPooledSourceOnce"
    private val marker="nov13-v72-pooled-source-pair.spent"
    private val method="com.example.beta.CountedReadingPooledHostTest#sourcePairOnce"
    private val explicit="Two tins of chickpeas, one bottle of lime juice, and three boxes of couscous."
    private val unclear="Please get a few jars of apricot jam."
    // Positions are independently pre-registered UTF-16 half-open offsets. Do not find gold by using returned spans.
    private val expected=listOf(listOf(0,21,2,"tin"),listOf(23,47,1,"bottle"),listOf(53,76,3,"box"))
    private fun parse(body:String):Map<String,JsonValue> {
        require(body.length in 1..32768)
        return (JsonParser(body).parseStrict() as JsonValue.Obj).members
    }
    private fun positive(code:Int,body:String):Boolean {
        if(code!=200)return false
        return try {
            val root=parse(body)
            check(root.keys==setOf("contract_version","readings") &&
                root["contract_version"]==JsonValue.Str("counted-reading-preview-v1"))
            val rows=(root["readings"] as JsonValue.Arr).items
            rows.size==expected.size && rows.zip(expected).all { (row,want) ->
                val m=(row as JsonValue.Obj).members
                m.keys==setOf("start_utf16","end_utf16","count","outer") &&
                    listOf("start_utf16","end_utf16","count").withIndex().all { (i,k) -> m[k]==JsonValue.Num(want[i].toString()) } &&
                    m["outer"]==JsonValue.Str(want[3] as String)
            }
        } catch (_:Exception){false}
    }
    private fun negative(code:Int,body:String):Boolean {
        if(code!=422)return false
        return try {
            val root=parse(body)
            root.keys==setOf("detail") && (root["detail"] as JsonValue.Obj).members==mapOf(
                "accepted" to JsonValue.Bool(false),"reason" to JsonValue.Str("intent_needs_review"))
        } catch (_:Exception){false}
    }

    @Test fun sourcePairOracleOffline() {
        val out="""{"contract_version":"counted-reading-preview-v1","readings":[{"start_utf16":0,"end_utf16":21,"count":2,"outer":"tin"},{"start_utf16":23,"end_utf16":47,"count":1,"outer":"bottle"},{"start_utf16":53,"end_utf16":76,"count":3,"outer":"box"}]}"""
        val no="""{"detail":{"accepted":false,"reason":"intent_needs_review"}}"""
        check(explicit.substring(0,21)=="Two tins of chickpeas" && explicit.substring(23,47)=="one bottle of lime juice" &&
            explicit.substring(53,76)=="three boxes of couscous")
        check(positive(200,out) && !positive(201,out))
        for(bad in listOf(out.replace(":21",":22"),out.replace(":23",":0"),out.replace(":3,",":2,"),
            out.replace("bottle","jar"),out.replace(":2,",":2.0,"),out.replace("tin\"","tin\",\"outer\":\"tin\""),
            out.replace("\"readings\"","\"extra\":1,\"readings\""))) check(!positive(200,bad))
        check(negative(422,no))
        for(code in listOf(200,401,403,404,409,429,500,503))check(!negative(code,no))
        for(bad in listOf(out,"",no.replace("false","true"),no.replace("intent_needs_review","intent_unknown"),
            no.replace("\"accepted\"","\"accepted\":false,\"accepted\""),no.replace("\"accepted\"","\"more\":0,\"accepted\"")))
            check(!negative(422,bad))
    }

    @Test fun sourcePairOnce() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString(gate)=="true")
        val inst=InstrumentationRegistry.getInstrumentation()
        var yes=false; var no=false; var pair=false; var client:okhttp3.OkHttpClient?=null
        try {
            check(args.keySet()==setOf("class",gate,"betaVerifiedRevision") &&
                args.getString("class")==method && args.getString("betaVerifiedRevision")==revision)
            val ctx=inst.targetContext
            check(ctx.packageName=="live.betaapp.android" && ctx.applicationInfo.splitSourceDirs.isNullOrEmpty())
            val digest=MessageDigest.getInstance("SHA-256")
            File(ctx.applicationInfo.sourceDir).inputStream().buffered().use { input ->
                val buf=ByteArray(65536); while(true){val n=input.read(buf);if(n<0)break;digest.update(buf,0,n)}
            }
            check(digest.digest().joinToString(""){"%02x".format(it)}==targetSha &&
                BuildConfig.DEBUG && BuildConfig.BETA_INTENT_INTERPRETED_ENABLED && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED &&
                !BuildConfig.BETA_INTENT_PUBLIC_OPENAI_ENABLED && !BuildConfig.BETA_INTENT_V2_ENABLED && !BuildConfig.BETA_INTENT_CONTEXT_ENABLED &&
                CountedShelfReview.BASE==base && AppConfig.backendBaseUrl==base && AppConfig.backendApiKey.isNotBlank())
            val token=GroceryAddressIsolationOnceTest().existingToken(ctx)
            val calls=mutableListOf<Pair<String,String>>(); val allowed="POST" to path
            val http=GroceryIntentCatalogReadOnlyTest().client(base,calls,75,setOf(allowed),2)
            client=http
            fun post(text:String):Pair<Int,String> {
                val body=JSONObject().put("instruction",text).put("provider","openai").toString()
                val req=Request.Builder().url(base+path).header("x-beta-backend-key",AppConfig.backendApiKey)
                    .header("x-beta-installation-token",token).post(body.toRequestBody("application/json".toMediaType())).build()
                return http.newCall(req).execute().use { response ->
                    val stream=requireNotNull(response.body).source()
                    stream.request(32769); check(stream.buffer.size in 1L..32768L)
                    response.code to stream.readUtf8()
                }
            }
            check(ctx.getFileStreamPath(marker).createNewFile())
            val a=post(explicit)
            // Auth, wrong revision/path, transient trouble or a non-JSON response must never trigger a follow-up.
            check(a.first==200 && calls==listOf(allowed))
            parse(a.second)
            yes=positive(a.first,a.second)
            val b=post(unclear)
            no=negative(b.first,b.second)
            pair=calls==listOf(allowed,allowed)
            check(yes && no && pair)
        } catch (_:Exception) {
            throw AssertionError("Private source pair did not qualify") // never attach text, response or cause
        } finally {
            inst.sendStatus(0,Bundle().apply { putString("pooled_source","positive=$yes negative=$no exact_pair=$pair") })
            client?.connectionPool?.evictAll(); client?.dispatcher?.executorService?.shutdown()
        }
    }
}
