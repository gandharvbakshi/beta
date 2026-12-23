package com.example.beta

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Frozen development interpretations, not shoppers, catalogue outcomes, server 422 replays or adoption. */
class GroceryV1LocalEditHintDevAuditTest {
    private data class Capture(val cohort:String,val provider:String,val name:String,val hash:String,val size:Int)
    private val captures=listOf(
        Capture("ordinary","gemini","nov04-ordinary10-v1-gemini-android-input-private.json","88b0fe8664da2f10a42a1578f46a1117178d17ae62f974b53ea3fd2c8901e846",10),
        Capture("ordinary","deepseek","nov04-ordinary10-v1-deepseek-android-input-private.json","c5550820137e0b22212f032c5cea857dd6ed5eaa5acefbdf90825c7361be9060",10),
        Capture("ordinary","openai","nov04-ordinary10-v1-openai-android-input-private.json","ec04863e4f188adac7f025841c442cd0f04f714f71e40202418f3a93c27e9350",10),
        Capture("basic","gemini","nov04-basic100-gemini-v1-split-total-final-replay-private.json","926a422a56cf165e3ef654ffb6bffb6b8aeec3b0cc13faeba17d35ad36ff3af0",100),
        Capture("basic","deepseek","nov04-basic100-deepseek-v1-split-total-final-replay-private.json","a500dde856046f2099d7fb924b6b9f374a214a13fe25d4bc227ecd1408d1b02d",100),
        Capture("basic","openai","nov04-basic100-openai-v1-split-total-final-replay-private.json","e6ffc82fbd8170536b3d7b6619f6243e34d3e27e748b15cb9acbbae79a49ce2a",100),
    )
    private fun obj(v: JsonValue?)=(v as JsonValue.Obj).members
    private fun str(v: JsonValue?)=(v as JsonValue.Str).value
    private fun route(p:GroceryIntentPreparation)=groceryIntentPreparationRoute(p.inputRepair!=null,true,
        p.recoverySnapshot!=null,p.unresolvedText.isNotEmpty(),
        p.inputRepair==null && swiggyMcpItemValidationMessage("",p.items)!=null,p.items.isEmpty())

    @Test fun auditedPreparedAndHeldOutcomesDoNotAcquireNewShoppingAuthority() {
        val source="rice, bread"
        fun body(name:String) = """{"accepted":true,"model":"test","promptVersion":"local","latencyMs":1,"usage":{},"draft":{"contract_version":"grocery-intent-v1","requires_review":true,"instruction":"$source","model_needs_clarification":false,"items":[{"name":"$name","quantity":null,"quantity_unit":"unspecified","pack_value":null,"pack_unit":"unspecified","required":[],"excluded":[],"needs_clarification":false,"source_text":"rice"},{"name":"bread","quantity":null,"quantity_unit":"unspecified","pack_value":null,"pack_unit":"unspecified","required":[],"excluded":[],"needs_clarification":false,"source_text":"bread"}]}}"""
        val good=body("rice")
        val old=GroceryIntentResponse.parse(good,source).draft.prepareForReview()
        val integrated=SwiggyMcpClient.prepareV1WithEditHints(good,source)
        assertEquals(route(old),route(integrated))
        assertTrue(old.items.map { it.quantity } == integrated.items.map { it.quantity })
        val bad=body("shampoo")
        val originalHold=runCatching { GroceryIntentResponse.parse(bad,source).draft.prepareForReview() }
        val withHints=runCatching { SwiggyMcpClient.prepareV1WithEditHints(bad,source) }
        assertTrue(originalHold.exceptionOrNull() is IntentNeedsReviewException)
        assertTrue(withHints.exceptionOrNull() is IntentNeedsReviewException || withHints.exceptionOrNull() is GroceryLocalEditHold)
        // The integrated helper cannot produce purchase rows, a catalogue route or cart request on this hold.
        assertNull(withHints.getOrNull())
    }

    @Test fun traceOriginalFirstResponsesWithoutNewInferenceOrCatalogueRequests() {
        assumeTrue("Local synthetic benchmark fixtures only",System.getenv("BETA_V1_LOCAL_EDIT_HINT_AUDIT")=="true")
        val root=listOf(File("."),File("..")).map(File::getCanonicalFile).single { File(it,"scripts/fixtures/nov04_ordinary_blind_dev_10.json").isFile }
        var total=0
        for (f in captures) {
            val bytes=File(root,"logs/model_benchmark_oct03/"+f.name).readBytes()
            val sha=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(f.hash,sha)
            val data=(obj(JsonParser(bytes.toString(Charsets.UTF_8)).parseStrict())["cases"] as JsonValue.Arr).items.map(::obj)
            val prefix=if(f.cohort=="ordinary") "ordinary_dev_n04_" else "nov04_basic_"
            val expected=(1..f.size).map { prefix+it.toString().padStart(if(f.size==10) 2 else 3,'0') }
            assertEquals(expected,data.map { str(it["case_id"]) })
            val counts=linkedMapOf<String,Int>()
            fun emit(id:String,stage:String,n:Int=0) {
                counts[stage]=1+(counts[stage]?:0)
                println("V1_EDIT_DEV cohort=${f.cohort} provider=${f.provider} id=$id stage=$stage hintCount=$n")
            }
            for ((index,r) in data.withIndex()) {
                total++
                val id=expected[index]
                if(str(r["preparation_status"])!="ready") {
                    require(str(r["preparation_reason"])=="provider_result_unavailable" && r["response_json"] !is JsonValue.Str)
                    emit(id,"UPSTREAM_UNKNOWN"); continue
                }
                val source=str(r["instruction"]);val wire=str(r["response_json"])
                val baseline=runCatching { GroceryIntentResponse.parse(wire,source).draft.prepareForReview() }
                val next=runCatching { SwiggyMcpClient.prepareV1WithEditHints(wire,source) }
                val before=baseline.getOrNull();val after=next.getOrNull()
                assertEquals("No successful preparation gained or lost $id",before!=null,after!=null)
                if (before!=null && after!=null) {
                    val beforeRoute=route(before);val afterRoute=route(after)
                    assertEquals("Route unchanged $id",beforeRoute,afterRoute)
                    // Equality checks without dumping item/source information into a failed assertion.
                    fun surface(p:GroceryIntentPreparation)=p.items.map { listOf(it.rawText,it.query,it.strictMatchPhrase,
                        it.quantity,it.avoidPhrases,it.cartQuantityMode,it.logicalPieceCount,it.requiresIntentQuantityProof) }
                    assertTrue("Actionable item identity/amount or basket restrictions changed $id",surface(before)==surface(after) &&
                        before.unresolvedText==after.unresolvedText && before.excludedText==after.excludedText &&
                        before.sharedGroupNotes==after.sharedGroupNotes && before.fulfillmentConstraints==after.fulfillmentConstraints)
                    emit(id, if(afterRoute==GroceryIntentPreparationRoute.EDITOR) "SOFT_EDITOR" else afterRoute.name)
                } else {
                    val failure=next.exceptionOrNull();val previous=baseline.exceptionOrNull()
                    when(failure) {
                        is GroceryLocalEditHold -> {
                            assertTrue("Hints have a row-local original hold $id",previous is IntentNeedsReviewException && previous.localEditOnly)
                            assertTrue("Hint-only exceptions cannot create a preparation $id",after==null)
                            assertTrue("Invalid hint count $id",failure.ranges.size in 1..3)
                            emit(id,"LOCAL_HARD_WITH_HINT",failure.ranges.size)
                        }
                        is IntentNeedsReviewException -> {
                            assertTrue(previous is IntentNeedsReviewException)
                            emit(id,"LOCAL_HARD_NO_HINT")
                        }
                        is IllegalArgumentException -> {
                            assertTrue("Non-row local parsing/validation failed consistently $id",
                                previous!=null && previous.javaClass==failure.javaClass)
                            emit(id,"LOCAL_NONROW_REJECT")
                        }
                        else -> throw AssertionError("Unexpected failure type for pinned $id")
                    }
                }
            }
            assertEquals(f.size,counts.values.sum())
            println("V1_EDIT_DEV_SUM cohort=${f.cohort} provider=${f.provider} total=${f.size} stages=$counts")
        }
        assertEquals(330,total)
    }
}
