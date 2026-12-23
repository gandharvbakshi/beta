package com.example.beta

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import com.example.beta.automation.Quantity
import com.example.beta.automation.IntentSourceCountRole
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Fixed synthetic DEV; edit location only, never seed a cart or count this as a usable basket. */
@RunWith(AndroidJUnit4::class)
class GroceryHostedEditHintOnceTest {
    private val original="एक किलो प्याज, एक पैकेट मुरमुरे, और two lemons"
    private val digest="68a641082dfa5c9d8d331d49421dce7186effa97c2f37eb9953a428dd4f84154"
    private val gold="v1|rows=3|row2=15..31|1 kg onion|1 packet puffed rice|2 lemons|no actions"
    private val goldHash="65f8997448b894f5490206125a50192292239b61753f1037ee621e4abda63192"
    private val receiptHash="1f7f7db3111e1011cc2100bba5f05b7c0b4ee2c9c8faccd8a017fc135c923573"
    private val replacement="one packet of puffed rice"
    private val revisedHash="e33000069a9f99cf1ae7a778eeb177d4378b0cf6c36486ac3edad66b6660d15f"
    private val target=15 until 31
    private val allowed=listOf(0 until 13,target,36 until original.length)
    private val url="https://context-canary---beta-backend-staging-kvuem5t7mq-el.a.run.app/swiggy/intent"
    private fun hash(s:String)=MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}
    private val legacy="""{"detail":{"accepted":false,"reason":"intent_needs_review"}}"""
    private fun hint(start:Int=15,end:Int=31, binding:String=digest) =
        """{"detail":{"accepted":false,"reason":"intent_needs_review","editHint":{"version":1,"instructionSha256":"$binding","ranges":[{"startUtf16":$start,"endUtf16":$end}]}}}"""
    private fun controls(){
        require(hash(original)==digest && hash(gold)==goldHash && original.substring(target)=="एक पैकेट मुरमुरे")
        require(allowed.map(original::substring)==listOf("एक किलो प्याज","एक पैकेट मुरमुरे","two lemons"))
        check(GroceryIntentEditHints.fromRejection(original,hint()).map { it.startUtf16 until it.endUtf16 }==listOf(target))
        for(bad in listOf(legacy,hint(16),hint(binding="0".repeat(64)),hint(0,original.length)))
            check(GroceryIntentEditHints.fromRejection(original,bad).isEmpty())
    }
    @Test fun lockedGoldAndFallbackStayLocalOffline()=controls()

    private fun simulatedRevision(text:String=original,range:IntRange=target):String? {
        if(hash(text)!=digest || range!=target)return null
        val q=GroceryIntentEditHints.fromRanges(text,listOf(range)).singleOrNull()?:return null
        var memory=GroceryIntentRecoveryRecord.begin(text)
        fun save(previous:GroceryIntentRecoveryRecord,next:GroceryIntentRecoveryRecord):Boolean {
            if(memory!=previous)return false
            memory=next;return true
        }
        val session=GroceryIntentScopedRecoverySession(memory,q,{true},::save,::save)
        if(!session.edit(replacement) || memory.instruction!=text)return null
        val revised=session.save()?:return null
        return revised.instruction.takeIf{revised.revision==1 && revised.originalInstruction==text &&
            revised.changedRanges==listOf(GroceryIntentRecoveryRecord.ChangedRange(15,40)) &&
            it==text.substring(0,range.first)+replacement+text.substring(range.last+1) && hash(it)==revisedHash}
    }
    private fun verifiedReceipt(raw:String):Boolean {
        if(hash(raw)!=receiptHash)return false
        val j=JSONObject(raw)
        return j.getInt("httpStatus")==422 && j.getString("outcome")=="VERIFIED_422_TARGET" &&
            j.getInt("dispatchCount")==1 && j.getInt("rangeCount")==1 && j.getJSONArray("safeRowIndices").toString()=="[2]"
    }
    // The item interpretation is graded separately from a proposal/visible query and from market success.
    private val expectedNames=listOf(setOf("प्याज","onion","onions"),setOf("puffed rice","puffed rice packet"),setOf("lemon","lemons","नींबू"))
    private val rowQuotes=listOf("एक किलो प्याज",replacement,"two lemons")
    private fun faithfulDraft(i:Int,r:GroceryIntentItem):Boolean {
        val n=r.quantity?:return false
        if(r.sourceText!=rowQuotes[i] || r.name.trim().lowercase() !in expectedNames[i] ||
            r.required.isNotEmpty() || r.excluded.isNotEmpty() || r.needsClarification ||
            r.packValue!=null || r.packUnit!="unspecified")return false
        fun eq(v:Int)=n.compareTo(v.toBigDecimal())==0
        return when(i){0->r.quantityUnit=="kg" && eq(1) || r.quantityUnit=="g" && eq(1000)
            1->r.quantityUnit in setOf("count","pack") && eq(1)
            else->r.quantityUnit in setOf("count","piece") && eq(2)}
    }
    @Test fun simulatedRevisionLineageAndScalarProofOffline(){
        controls()
        require(hash(requireNotNull(simulatedRevision()))==revisedHash)
        require(simulatedRevision(original+"!",target)==null && simulatedRevision(original,0 until 13)==null)
        val scalar="""{"httpStatus":422,"outcome":"VERIFIED_422_TARGET","dispatchCount":1,"elapsedMs":4410,"preparedRowCount":-1,"rangeCount":1,"safeRowIndices":[2],"qualificationCredit":0}"""
        require(verifiedReceipt(scalar) && !verifiedReceipt(scalar.replace("[2]","[1]")))
        val packet=GroceryIntentItem("puffed rice",1.toBigDecimal(),"pack",null,"unspecified",
            emptyList(),emptyList(),replacement,false)
        require(faithfulDraft(1,packet) && !faithfulDraft(1,packet.copy(quantity=2.toBigDecimal())) &&
            !faithfulDraft(1,packet.copy(name="puffed wheat")) && !faithfulDraft(1,packet.copy(quantityUnit="g")))
    }
    @Test fun oneCanaryV1EditHintNoDiscoveryOrMutation() = once(false)
    @Test fun oneSimulatedShopperRevisionNoDiscoveryOrMutation() = once(true)
    private fun once(revision:Boolean) {
        val args=InstrumentationRegistry.getArguments()
        val flag=if(revision)"betaSimulatedV1EditRevisionOnce" else "betaHostedV1EditHintOnce"
        assumeTrue(args.getString(flag)=="true")
        require(args.getString(if(revision)"betaHostedV1EditHintOnce" else "betaSimulatedV1EditRevisionOnce")!="true")
        require(args.getString("betaIntentBaseUrl")==null && !AppConfig.isLocalBackend && AppConfig.backendApiKey.isNotBlank())
        controls()
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        require(ctx.packageName=="live.betaapp.android")
        require(ctx.getSharedPreferences("swiggy_installation_identity",android.content.Context.MODE_PRIVATE)
            .contains("encrypted_installation_token_v1")){"Use an already authenticated QA installation"}
        val sourceText=if(revision){
            val prior=File(ctx.filesDir,"nov04-v1-native-packet-edit-result.json")
            require(File(ctx.filesDir,"nov04-v1-native-packet-edit-spent.lock").isFile && prior.isFile &&
                prior.length() in 1L..1024L && verifiedReceipt(prior.readText())){"Prior verified original attempt is required"}
            requireNotNull(simulatedRevision())
        }else original
        val permitted=if(revision)listOf(0 until 13,15 until 40,45 until 55) else allowed
        val stem=if(revision)"nov04-v1-simulated-packet-revision" else "nov04-v1-native-packet-edit"
        val nonce=File(ctx.filesDir,"$stem-spent.lock")
        val result=File(ctx.filesDir,"$stem-result.json")
        require(!result.exists() && nonce.createNewFile()){"First attempt already claimed; do not retry"}
        val count=AtomicInteger(0)
        val client=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(5,TimeUnit.SECONDS).readTimeout(17,TimeUnit.SECONDS).callTimeout(20,TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val r=chain.request()
                if(r.method!="POST" || r.url.toString()!=url || !count.compareAndSet(0,1))
                    throw IOException("Single endpoint budget exhausted")
                chain.proceed(r)
            }.build()
        var code=0;var outcome="NOT_DISPATCHED";var ranges=listOf<IntRange>();var rows=-1
        var faithful=-1;var preparedFaithful=-1;var boundPacket=false
        val started=android.os.SystemClock.elapsedRealtime()
        try {
            val wire=SwiggyMcpClient.intentPreparationWire(sourceText,GroceryIntentProvider.GEMINI,GroceryIntentContract.V1)
            val builder=Request.Builder().url(url).header("x-beta-backend-key",AppConfig.backendApiKey)
                .header("x-beta-installation-token",SwiggyInstallationIdentity.installationToken(ctx))
                .header("X-Beta-Intent-Edit-Hints","1")
            val request=wire.applyTo(builder).build()
            require(wire.path=="/swiggy/intent" && request.header("X-Beta-Intent-Profile")=="v1-source-offers-1" &&
                request.header("X-Beta-Intent-Edit-Hints")=="1")
            client.newCall(request).execute().use { res ->
                code=res.code
                // Buffer at most 64 KiB, transiently; no raw response or exception message gets persisted.
                val source=res.body?.source()
                if(source==null || source.request(65537)) {outcome="MISSING_OR_OVERSIZED_BODY";return@use}
                val body=source.readUtf8()
                when(code){
                    422 -> {
                        ranges=GroceryIntentEditHints.fromRejection(sourceText,body).map {it.startUtf16 until it.endUtf16}
                        val generic=runCatching { JsonParser(body).parseStrict()==JsonParser(legacy).parseStrict() }.getOrDefault(false)
                        outcome=when{
                            ranges==listOf(permitted[1])->if(revision)"REVISION_422_ON_EDITED_ROW" else "VERIFIED_422_TARGET"
                            ranges.isNotEmpty() && ranges.all { it in permitted }->"OTHER_VALID_422_ROW"
                            generic->"LEGACY_422_NO_HINT"
                            else->"UNEXPECTED_422"
                        }
                    }
                    200 -> {
                        try {
                            val draft=if(revision)GroceryIntentResponse.parse(body,sourceText).draft else null
                            if(draft!=null)faithful=if(draft.items.size!=3)0 else rowQuotes.indices.count{ i->
                                draft.items.singleOrNull{it.sourceText==rowQuotes[i]}?.let{faithfulDraft(i,it)}==true }
                            val p=SwiggyMcpClient.prepareV1WithEditHints(body,sourceText)
                            rows=p.items.size
                            if(draft!=null)preparedFaithful=if(draft.items.size!=3 || rows!=3)0 else rowQuotes.indices.count{ i->
                                val at=draft.items.indexOfFirst{it.sourceText==rowQuotes[i]}
                                if(at<0 || !faithfulDraft(i,draft.items[at]))false else {
                                    val v=p.items[at]; val q=v.query.trim().lowercase()
                                    when(i){0->q in expectedNames[i] && v.quantity==Quantity.Weight(1000)
                                        1->{boundPacket=v.intentQuantityProvenance?.sourceCountRole==IntentSourceCountRole.GENERIC_WRAPPERS
                                            q in expectedNames[i] && v.quantity==Quantity.Count(1) && boundPacket}
                                        else->q in expectedNames[i] && v.quantity==Quantity.Count(2)}
                                }}
                            outcome="HTTP_200_"+groceryIntentPreparationRoute(p.inputRepair!=null,true,p.recoverySnapshot!=null,
                                p.unresolvedText.isNotEmpty(),p.inputRepair==null && swiggyMcpItemValidationMessage("",p.items)!=null,
                                p.items.isEmpty()).name
                        }catch(h:GroceryLocalEditHold){ranges=h.ranges;outcome="HTTP_200_LOCAL_EDIT_HINT"}
                         catch(_:IllegalArgumentException){outcome="HTTP_200_LOCAL_HOLD"}
                    }
                    else -> outcome="HTTP_FAILURE"
                }
            }
        } catch(_:IOException){outcome="TRANSPORT_FAILURE"}
          catch(_:Exception){outcome="HARNESS_OR_DECODE_FAILURE"}
        finally{
            val safe=ranges.filter {it in permitted}
            val metrics=JSONObject().put("httpStatus",code).put("outcome",outcome).put("dispatchCount",count.get())
                .put("elapsedMs",android.os.SystemClock.elapsedRealtime()-started).put("preparedRowCount",rows)
                .put("rangeCount",ranges.size).put("safeRowIndices",org.json.JSONArray(safe.map{permitted.indexOf(it)+1}))
                .put("qualificationCredit",0)
            if(revision)metrics.put("simulatedRevision",true).put("faithfulDraftRows",faithful)
                .put("faithfulPreparedRows",preparedFaithful).put("packetRoleBound",boundPacket)
            require(result.createNewFile());result.writeText(metrics.toString())
            client.connectionPool.evictAll();client.dispatcher.executorService.shutdown()
        }
        assertTrue(count.get()<=1)
        assertNotEquals("Malformed or unbound rejection response", "UNEXPECTED_422", outcome)
        assertNotEquals("Local test or decoder failure", "HARNESS_OR_DECODE_FAILURE", outcome)
    }
}
