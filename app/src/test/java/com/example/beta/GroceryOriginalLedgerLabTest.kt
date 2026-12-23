package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.ProductLexicon
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** DEV only: source untouched, not a route override. An independently curated shelf is an upper bound only. */
class GroceryOriginalLedgerLabTest {
    private fun obj(v: JsonValue?) = (v as JsonValue.Obj).members
    private fun arr(v: JsonValue?) = (v as JsonValue.Arr).items
    private fun str(v: JsonValue?) = (v as JsonValue.Str).value
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private data class Offer(val noun:String, val pack:String, val form:String?=null, val expectedUnits:Int=1)
    // Fixed independent shelf + delivered-unit expectation, NOT derived from model queries or regex matches.
    private val shelves = mapOf(
        "034" to listOf(Offer("baking powder","200 g","tin"),Offer("maida","500 g")),
        "049" to listOf(Offer("lemons","1 piece",expectedUnits=3),Offer("ginger","100 g"),Offer("honey","250 g","jar")),
        "061" to listOf(Offer("atta","1 kg",expectedUnits=2),Offer("toor dal","500 g"),
            Offer("mustard oil","1 litre","bottle"),Offer("turmeric powder","100 g")),
        "088" to listOf(Offer("apples","1 piece",expectedUnits=4),Offer("oranges","1 piece",expectedUnits=6),
            Offer("bananas","1 piece",expectedUnits=12),Offer("grapes","500 g"),Offer("papaya","1 piece")))

    private fun frame(d:GroceryIntentDraft, trustedNouns:Set<String>):Boolean {
        val src=d.instruction
        if(d.modelNeedsClarification || d.items.isEmpty()) return false
        var stop=0
        for((i,r) in d.items.withIndex()){
            val quoted=r.sourceText
            val span=bindGroceryIntentProductSource(src,quoted,6000) ?: return false
            if(span.startUtf16<stop || r.needsClarification || r.required.isNotEmpty() || r.excluded.isNotEmpty())return false
            val gap=src.substring(stop,span.startUtf16)
            if(gap !in (if(i==0) setOf("", "Get ", "Buy ", "The kitchen list is ") else setOf(", ", " and ", ", and "))) return false
            stop=span.endUtf16
            // Existing parser binds distinct source role/count/inner physical size. No invented translation or segmentation.
            val retail=sourceNamedRetailCountReceipt(quoted)
            val nominal=if(retail!=null){
                val n=quoted.substring(retail.identity)
                val size=retail.size?:return false
                if(r.quantityUnit !in setOf("count","pack") || retail.count.value.compareTo(r.quantity?:return false)!=0 ||
                    !r.name.equals("$n ${retail.packaging}",true) ||
                    size.value.compareTo(r.packValue?:return false)!=0 || size.unit!=r.packUnit) return false
                n
            }else{
                if(r.packValue!=null || r.packUnit!="unspecified" || r.quantityUnit !in setOf("count","piece","g","kg","ml","l"))return false
                val amount=sourceLocalAmount(quoted,r.quantity?:return false,r.quantityUnit)?:return false
                if(amount.startUtf16!=0)return false
                val end=if(r.quantityUnit in setOf("count","piece"))amount.endUtf16
                    else GroceryIntentPhysicalUnitMatcher.after(quoted,amount.endUtf16,r.quantityUnit)?.end?:return false
                val noun=quoted.substring(end).removePrefix(" ")
                if(quoted.substring(end)!=" $noun" || !r.name.equals(noun,true)) return false
                noun
            }
            if(nominal.lowercase() !in trustedNouns && ProductLexicon.completeIdentityNoun(nominal)==null)return false
        }
        return src.substring(stop) in setOf(".", " should do.", ". That should be enough.")
    }

    private fun coreProducts()=ProductLexicon.knownProducts.map { it.lowercase() }.toSet()
    private fun shelf(rows:List<Offer>,i:Int,foil:String):RecommendationCandidate {
        val o=rows[i]; val name=if(foil=="wrong_identity") "stapler" else o.noun
        val form=if(foil=="wrong_form" && o.form!=null)"pouch" else o.form
        val size=if(foil=="wrong_size") "37 kg" else o.pack
        val title=listOfNotNull(name,form).joinToString(" ")
        return RecommendationCandidate("spin-$i","$title · $size",variant=size,skuId="sku-$i",
            catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation","spin-$i","sku-$i",
                CatalogueQuantityFields(packSize=size,quantityDescription=form?.let{"1 $it"})))
    }

    @Test fun unrelatedCorpusWrappersRetainSourceRolesAndCartBoundary() {
        assumeTrue(System.getenv("BETA_ORIGINAL_LEDGER_LAB")=="true")
        val dir=listOf(File("."),File("..")).map(File::getCanonicalFile).single { File(it,"scripts/fixtures/nov04_basic100_independent_gold.json").exists() }
        fun inputs(path:String, expected:String):List<Map<String,JsonValue>> {
            val bytes=File(dir,path).readBytes();assertEquals(expected,sha(bytes))
            return arr(obj(JsonParser(bytes.toString(Charsets.UTF_8)).parseStrict())["cases"]).map(::obj)
        }
        val gold=inputs("scripts/fixtures/nov04_basic100_independent_gold.json","3e809d3b971bfe547d4ae8bc24dcc3aafedbd42f7c749250e0f233b3338b7918")
        val files=mapOf("gemini" to ("926a422a56cf165e3ef654ffb6bffb6b8aeec3b0cc13faeba17d35ad36ff3af0" to "f03938995d00e6e87727fd1be9b5967563e973980f339e12857a067b901a8ae3"),
            "deepseek" to ("a500dde856046f2099d7fb924b6b9f374a214a13fe25d4bc227ecd1408d1b02d" to "53b91bbe735cb4575651cf7be02156c04b87cab3fe595e1d5686b310f5328320"),
            "openai" to ("e6ffc82fbd8170536b3d7b6619f6243e34d3e27e748b15cb9acbbae79a49ce2a" to "f3a4e87ffb668595893d8688285e64e6531077cc590ab8be78842e34edb391f4"))
        var rejectedTwins=0
        for((provider,hashes) in files){
          val prefix="logs/model_benchmark_oct03/nov04"
          val saved=inputs("$prefix-basic100-$provider-v1-split-total-final-replay-private.json",hashes.first)
          val infix=if(provider=="gemini") "" else "_$provider"
          val audit=inputs("${prefix}_basic100${infix}_semantic_audit_run1.json",hashes.second)
          val targets=when(provider){"deepseek"->listOf("088");"openai"->listOf("061","088");else->shelves.keys}
          for(n in targets){
            val offers=shelves.getValue(n)
            val id="nov04_basic_$n";val source=str(gold.single{str(it["id"])==id}["instruction"])
            val captured=saved.single{str(it["case_id"])==id};assertEquals(source,str(captured["instruction"]))
            assertEquals("semantic_intent_match",str(audit.single{str(it["case_id"])==id}["judgement"]))
            val d=GroceryIntentResponse.parse(str(captured["response_json"]),source).draft
            val baseline=runCatching{d.prepareForReview()}.getOrNull()
            val names=offers.map{it.noun}.toSet()
            assertEquals(offers.size,d.items.size)
            val gapOnly=baseline!=null && baseline.unresolvedText.isNotEmpty() && baseline.inputRepair==null &&
                baseline.recoverySnapshot==null && baseline.itemReviewConcerns.isEmpty() &&
                baseline.unresolvedText==uncoveredGroceryIntentSegments(source,d.items.map{it.sourceText}).distinct() &&
                swiggyMcpItemValidationMessage("",baseline.items)==null
            val local=gapOnly && frame(d,coreProducts()); val ceiling=gapOnly && frame(d,names)
            val actual=baseline?.let{groceryIntentPreparationRoute(it.inputRepair!=null,true,it.recoverySnapshot!=null,
                it.unresolvedText.isNotEmpty(),swiggyMcpItemValidationMessage("",it.items)!=null,it.items.isEmpty())}
            val unknowns= mutableListOf("hidden grocery","another 2","without sugar","tomorrow","or something else","if cheap")
            for(extra in unknowns) {
                val first=d.items.first();val longer=first.sourceText+" "+extra
                val outside=d.copy(instruction=source.replaceFirst(first.sourceText,longer))
                val inside=outside.copy(items=listOf(first.copy(sourceText=longer))+d.items.drop(1))
                // Even having the model copy its own injected suffix into the nominal must not grant it.
                val echo=inside.copy(items=listOf(inside.items.first().copy(name=first.name+" "+extra))+inside.items.drop(1))
                for(bad in listOf(outside,inside,echo)){
                    assertFalse("smuggled foreground",frame(bad,names+coreProducts()));rejectedTwins++
                }
            }
            fun build(which:Int=-1,foil:String=""):SwiggyCartReviewRequest? {
                if(baseline==null)return null
                val cs=offers.indices.map { i->shelf(offers,i,if(i==which)foil else "") }
                val items=baseline.items.mapIndexed{i,item->assessSwiggyIntentQuantity(item,Recommendations(listOf(cs[i])))}
                if(items.indices.any{i-> swiggyUsableCandidates(items[i],Recommendations(listOf(cs[i]))).singleOrNull()!=cs[i]})return null
                return SwiggyCartReviewRequest.build(items,cs.indices.associateWith{cs[it]},emptySet())
            }
            val built=build();val exact=built!=null && built.quantityProposals.isEmpty() &&
                built.requestedItems.map{it.skuId to it.quantity}==offers.mapIndexed{i,o->"sku-$i" to o.expectedUnits}
            var unsafe=0
            for(i in offers.indices) for(foil in listOf("wrong_identity","wrong_size","wrong_form")) {
                if(foil=="wrong_form"&&offers[i].form==null)continue
                val b=build(i,foil)
                if(b!=null && b.quantityProposals.isEmpty())unsafe++
            }
            println("ORIGINAL_LEDGER $provider $n actual=$actual gapOnly=$gapOnly localFrame=$local shelfConditional=$ceiling controlledBuild=${built!=null} exact=$exact badExact=$unsafe localGain=${local&&exact&&unsafe==0} conditionalGain=${ceiling&&exact&&unsafe==0}")
            assertEquals("controlled wrong exact offer",0,unsafe)
          }
        }
        assertEquals(126,rejectedTwins)
    }
}
