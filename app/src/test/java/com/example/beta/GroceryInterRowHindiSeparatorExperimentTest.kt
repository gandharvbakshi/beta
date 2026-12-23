package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.IntentLocalAmount
import com.example.beta.automation.IntentQuantityProvenance
import com.example.beta.automation.ParsedItem
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** TEST ONLY. One shared immutable separator receipt; not a vocabulary waiver or deployable gate. */
class GroceryInterRowHindiSeparatorExperimentTest {
    private val joins=setOf(", ", " and ", ", and ", ", और ")
    private val redWord=Regex("(?iu)(?:^|\\s)(?:and|or|if|else|more|total|without|अधिक|और|या|अगर|बिना|नहीं|कुल)(?:$|\\s)")
    private val known=mapOf("प्याज" to "onion","onion" to "onion","puffed rice" to "puffed rice","lemons" to "lemons")
    private val first="एक किलो प्याज"; private val packet="one packet of puffed rice";private val last="two lemons"
    private data class Receipt(val right:Set<Int>,val nouns:List<String>)
    private fun receipt(d:GroceryIntentDraft,p:GroceryIntentPreparation,names:Map<String,String>?):Receipt?{
        if(p.inputRepair!=null || p.recoverySnapshot!=null || p.itemReviewConcerns.isNotEmpty() ||
            d.modelNeedsClarification || p.items.size!=d.items.size || p.items.size !in 2..50)return null
        val full=d.instruction;var end=0;val right=mutableSetOf<Int>();val nouns=mutableListOf<String>()
        for((i,row) in d.items.withIndex()){
            val q=row.sourceText
            val at=bindGroceryIntentProductSource(full,q,6000)?:return null
            if(full.indexOf(q,full.indexOf(q)+1)>=0 || at.startUtf16<end || row.needsClarification || redWord.containsMatchIn(q) ||
                q.any{it in ",;?!।"} || row.required.isNotEmpty() || row.excluded.isNotEmpty() || row.packValue!=null ||
                row.packUnit!="unspecified" || row.legacyNumericOwnershipIssue()!=null)return null
            val gap=full.substring(end,at.startUtf16)
            if(i==0){if(gap.isNotEmpty())return null}else if(gap !in joins)return null
            if(gap==", और ")right+=i
            val amount=row.quantity?:return null
            val outer=sourcePacketOfferSyntax(q)
            val noun=if(outer!=null){
                if(row.quantityUnit !in setOf("count","pack") || !p.items[i].packetOfferProofMatches(outer))return null
                q.substring(outer.identity)
            }else{
                if(row.quantityUnit !in setOf("count","piece","kg","g","ml","l"))return null
                val number=sourceLocalAmount(q,amount,row.quantityUnit)?:return null
                if(number.startUtf16!=0)return null
                val amountEnd=if(row.quantityUnit in setOf("count","piece"))number.endUtf16 else
                    GroceryIntentPhysicalUnitMatcher.after(q,number.endUtf16,row.quantityUnit)?.end?:return null
                if(q.getOrNull(amountEnd)!=' ')return null
                q.substring(amountEnd+1)
            }
            if(noun.isBlank() || !row.name.equals(noun,true) || !p.items[i].query.equals(noun,true))return null
            val key=if(names==null)noun.lowercase() else names[noun.lowercase()]?:return null
            if(key in nouns)return null
            nouns+=key;end=at.endUtf16
        }
        if(right.isEmpty() || full.substring(end) !in setOf("",".","।") ||
            p.unresolvedText.isEmpty() || p.unresolvedText.any{it!="और"} ||
            p.unresolvedText!=uncoveredGroceryIntentSegments(full,d.items.map{it.sourceText}).distinct() ||
            swiggyMcpItemValidationMessage("",p.items)!=null)return null
        return Receipt(right,nouns)
    }

    // This isolated replay calls the actual SDK-private eligibility and provenance constructors.
    // Only the exact failed LEFT delimiter can differ. Never edit/truncate the instruction, raw
    // row, candidate or quantity to make a cart pass. This is not production authorization.
    private fun retainedWithReceipt(d:GroceryIntentDraft,p:GroceryIntentPreparation,r:Receipt):List<ParsedItem>?{
        val kt=Class.forName("com.example.beta.GroceryIntentNumericOwnershipKt")
        val inspect=kt.getDeclaredMethod("inspectLegacySourceCount",ParsedItem::class.java,String::class.java).apply{isAccessible=true}
        val create=kt.getDeclaredMethod("numericSourceProvenance",ParsedItem::class.java,String::class.java,IntentLocalAmount::class.java).apply{isAccessible=true}
        return p.items.mapIndexed{i,old->
            if(i !in r.right || old.intentQuantityProvenance!=null || !old.requiresIntentQuantityProof)return@mapIndexed old
            val raw=d.items[i].toParsedItem()
            if(raw.requiresIntentQuantityProof || raw.withLegacySourceEvidence(d.instruction)!=old ||
                old!=raw.copy(requiresIntentQuantityProof=true) || raw.rawText!=d.items[i].sourceText ||
                !groceryIntentSourceClauseEndProven(d.instruction,raw.rawText,raw.rawText.length) ||
                groceryIntentSourceClauseContextProven(d.instruction,raw.rawText,raw.rawText.length))return null
            val check=inspect.invoke(null,raw,d.instruction)
            fun get(n:String)=check.javaClass.getDeclaredMethod(n).apply{isAccessible=true}.invoke(check)
            if(get("getIdentityHeld")!=false || get("getCountEligible")!=true)return null
            val amt=get("getAmount") as? IntentLocalAmount?:return null
            val proof=create.invoke(null,raw,raw.rawText,amt) as? IntentQuantityProvenance?:return null
            old.copy(intentQuantityProvenance=proof)
        }
    }

    private fun original(gap:String=", और ",suffix:String="",item2:String=packet,n2:String="puffed rice",n3:Int=2,
        afterThird:String="",thirdQuote:String=last,thirdName:String="lemons",prefix:String="") =
        GroceryIntentDraft("grocery-intent-v1",true,prefix+first+", "+item2+gap+thirdQuote+afterThird+suffix,listOf(
            GroceryIntentItem("प्याज",1.toBigDecimal(),"kg",null,"unspecified",emptyList(),emptyList(),first,false),
            GroceryIntentItem(n2,1.toBigDecimal(),"pack",null,"unspecified",emptyList(),emptyList(),item2,false),
            GroceryIntentItem(thirdName,n3.toBigDecimal(),"count",null,"unspecified",emptyList(),emptyList(),thirdQuote,false)),false)
    private fun build(items:List<ParsedItem>,names:List<String> =listOf("प्याज","Puffed Rice","Lemons"),
        packs:List<String> =listOf("1 kg","200 g","1 piece"),
        firstFacts:(RecommendationCandidate)->RecommendationCandidate={it}):SwiggyCartReviewRequest?{
        val cs=names.mapIndexed{i,n->RecommendationCandidate("s$i","$n · ${packs[i]}",variant=packs[i],skuId="v$i",
            catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation","s$i","v$i",CatalogueQuantityFields(packSize=packs[i]))).let {
            if (i == 0) firstFacts(it) else it }}
        val assessed=items.mapIndexed{i,row->assessSwiggyIntentQuantity(row,Recommendations(listOf(cs[i])))}
        if(assessed.indices.any{i->swiggyUsableCandidates(assessed[i],Recommendations(listOf(cs[i]))).singleOrNull()!=cs[i]})return null
        return SwiggyCartReviewRequest.build(assessed,cs.indices.associateWith{cs[it]},emptySet())
    }
    @Test fun sharedOriginalBoundaryCanChangeOnlyAnAssistedSyntheticPreview(){
        val d=original();val p=d.prepareForReview();assertEquals(listOf("और"),p.unresolvedText)
        assertNull(build(p.items))
        val r=requireNotNull(receipt(d,p,known));assertEquals(setOf(2),r.right)
        val counter=requireNotNull(retainedWithReceipt(d,p,r));assertEquals(p.items.take(2),counter.take(2))
        val en=original(gap=", and ").prepareForReview();assertTrue(en.unresolvedText.isEmpty())
        for(rows in listOf(counter,en.items)){
            val onion=rows.first()
            assertTrue(onion.sourceNamesSameMeasuredProduce("प्याज"))
            assertFalse(onion.copy(quantity=com.example.beta.automation.Quantity.Weight(500)).sourceNamesSameMeasuredProduce("प्याज"))
            assertFalse(onion.copy(rawText="एक किलो प्याज और नमक").sourceNamesSameMeasuredProduce("प्याज"))
            assertFalse(onion.copy(rawText="एक लीटर प्याज").sourceNamesSameMeasuredProduce("प्याज"))
            val v=requireNotNull(build(rows))
            assertEquals(listOf("v0" to 1,"v1" to 1,"v2" to 2),v.requestedItems.map{it.skuId to it.quantity})
            assertEquals(2,v.quantityProposals.size)
            assertNull(build(rows,listOf("Onion","Puffed Rice","Lemons")))
            assertNull(build(rows,listOf("प्याज चटनी","Puffed Rice","Lemons")))
            assertNull(build(rows,listOf("आलू","Puffed Rice","Lemons")))
            assertNull(build(rows,firstFacts={it.copy(catalogueQuantity=null)}))
            assertNull(build(rows,firstFacts={it.copy(catalogueQuantity=it.catalogueQuantity!!.copy(skuId="different"))}))
            assertNull(build(rows,listOf("प्याज","Rice Flour","Lemons")))
            assertNull(build(rows,packs=listOf("1 kg","200 g","4 pieces")))
        }
        val mutations=listOf(original(prefix="और "),original(suffix=" और"),original(suffix=" and more"),
            original(afterThird=" tomorrow"),original(suffix=" without sugar"),original(suffix=" if on sale"),
            original(gap=", 3 और "),original(gap=", extra product और "),original(gap=", या "),
            original(item2="$packet and salt"),original(item2="$packet और चीनी"),
            original(item2="$packet और चीनी",n2="puffed rice और चीनी"),original(n3=3),
            original(thirdQuote="two",thirdName="lemons"),original(thirdQuote="two onion",thirdName="onion"),
            original(thirdQuote="two more",thirdName="more"),original(thirdQuote=packet,thirdName="puffed rice"))
        assertTrue(mutations.all{ bad->runCatching{receipt(bad,bad.prepareForReview(),known)}.getOrNull()==null })
    }

    @Test fun exposed330RealRoutesVersusReceiptShapeNoScore(){
        assumeTrue(System.getenv("BETA_INTER_ROW_DEV330")=="true")
        val root=listOf(File("."),File("..")).map(File::getCanonicalFile).single{File(it,"scripts/fixtures/nov04_basic100_independent_gold.json").exists()}
        fun read(name:String)=(JsonParser(File(root,"logs/model_benchmark_oct03/$name").readText()).parseStrict() as JsonValue.Obj).members
        fun str(v:JsonValue?)=(v as? JsonValue.Str)?.value
        val providers=listOf("gemini","deepseek","openai")
        var total=0
        for(provider in providers)for(basic in listOf(false,true)){
            val cap=if(basic)"nov04-basic100-$provider-v1-split-total-final-replay-private.json" else "nov04-ordinary10-v1-$provider-android-input-private.json"
            val rows=(read(cap)["cases"] as JsonValue.Arr).items.map{(it as JsonValue.Obj).members}
            val truth=if(basic){
                val tag=if(provider=="gemini") "" else "_$provider"
                (read("nov04_basic100${tag}_semantic_audit_run1.json")["cases"] as JsonValue.Arr).items.map{(it as JsonValue.Obj).members}
                    .associate{str(it["case_id"]) to (str(it["judgement"])=="semantic_intent_match")}
            }else{
                val host=read("nov04-ordinary10-v1-frozen-summary.json")
                fun find(node:JsonValue?):JsonValue.Obj?=when(node){
                    is JsonValue.Obj->if(str(node.members["provider"])==provider && node.members.containsKey("masked_manual_row_decisions_by_case"))node else node.members.values.firstNotNullOfOrNull(::find)
                    is JsonValue.Arr->node.items.firstNotNullOfOrNull(::find)
                    else->null}
                val labels=requireNotNull(find(JsonValue.Obj(host))).members["masked_manual_row_decisions_by_case"] as JsonValue.Obj
                labels.members.mapValues{(_,v)->str(v)?.let{it.isNotEmpty()&&it.all{c->c=='P'}}==true}
            }
            require(rows.size==(if(basic)100 else 10) && rows.all{str(it["case_id"]) in truth})
            var held=0;var editor=0;var ready=0;var potential=0;var faithful=0;var controlled=0
            for(c in rows){
                total++
                val source=str(c["instruction"]);val wire=str(c["response_json"])
                if(wire==null || source==null){held++;continue}
                val d=runCatching{GroceryIntentResponse.parse(wire,source).draft}.getOrNull()
                val p=d?.let{runCatching{it.prepareForReview()}.getOrNull()}
                if(p==null){editor++;continue}
                val route=groceryIntentPreparationRoute(p.inputRepair!=null,true,p.recoverySnapshot!=null,p.unresolvedText.isNotEmpty(),
                    p.inputRepair==null && swiggyMcpItemValidationMessage("",p.items)!=null,p.items.isEmpty())
                if(route==GroceryIntentPreparationRoute.DISCOVERY){ready++;continue}
                editor++
                if(receipt(d,p,null)!=null){potential++;if(truth[str(c["case_id"])]==true)faithful++
                    if(receipt(d,p,known)!=null)controlled++}
            }
            println("HINDI_JOIN_DEV provider=$provider basic=$basic upstream=$held editorOrOther=$editor discovery=$ready shape=$potential auditedFaithfulShape=$faithful catalogBound=$controlled")
        }
        assertEquals(330,total)
    }
}
