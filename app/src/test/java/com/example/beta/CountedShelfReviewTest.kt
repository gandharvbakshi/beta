package com.example.beta

import org.junit.Assert.*
import org.junit.Test

class CountedShelfReviewTest {
    private fun row(start:Int, end:Int, state:String="priced", n:Int=2, form:String="\"bottle\"",
                    listing:String="\"A shop listing\"", price:String="1150") =
        """{"start_utf16":$start,"end_utf16":$end,"outer":$form,"count":$n,"listing":$listing,"state":"$state","unit_paise":$price}"""
    private fun wire(vararg rows:String) =
        """{"contract_version":"counted-shelf-preview-v1","rows":[${rows.joinToString(",")}]}"""
    private fun individuals(spans:String,vararg rows:String)=
        """{"contract_version":"counted-shelf-individuals-v1","source_product_spans":$spans,"rows":[${rows.joinToString(",")}]}"""

    @Test fun unresolvedPresentationKeepsShopperWordsAndOnlyPricesTheIndependentSibling() {
        val first = "one tetra pack milk"
        val second = "one bag of ready-made butter popcorn"
        val source = "$first and $second"
        val cut = source.indexOf(second)
        val witness = "[[0,${first.length}],[$cut,${source.length}]]"
        val held = row(0,first.length,"held",1,"null","null","null")
        val priced = row(cut,source.length,n=1,form="\"bag\"",price="5400")
        val contract = CountedShelfReview.Contract.INDIVIDUALS
        val screen = CountedShelfReview.screen(CountedShelfReview.parse(individuals(witness,held,priced),source,contract)) {}
        assertEquals(listOf("You asked for: $first","You asked for: $second"), screen.rows.map { it.title })
        assertFalse(screen.rows.first().detail!!.contains("carton"))
        assertFalse(screen.rows.first().detail!!.contains("piece"))
        assertFalse(screen.rows.first().detail!!.contains("₹"))
        assertEquals("Priced item subtotal: ₹54. Priced items: 1 of 2.",screen.message)
        assertNull(screen.primary)
        assertTrue(screen.rows.all { it.action == null && it.inlinePackChoices.isEmpty() })
        for (wrong in listOf(held.replace("\"held\"","\"priced\""), held.replace("\"unit_paise\":null","\"unit_paise\":7600"))) {
            assertThrows(Exception::class.java) { CountedShelfReview.parse(individuals(witness,wrong,priced),source,contract) }
        }
    }

    @Test fun negotiatedIndividualAndPackPricesShareOnlyTheReadOnlyDisplay() {
        val source = "😀 Two pears, a bar of soap, three limes"
        val spans=listOf("Two pears","a bar of soap","three limes").map { source.indexOf(it) until source.indexOf(it)+it.length }
        val witness=spans.joinToString(",", "[", "]") { "[${it.first},${it.last+1}]" }
        val body=individuals(witness,row(spans[0].first,spans[0].last+1,form="\"piece\"",price="155"),
            row(spans[1].first,spans[1].last+1,n=1,form="\"bar\"",price="300"),
            row(spans[2].first,spans[2].last+1,state="listing_only",n=3,form="\"piece\"",price="null"))
        val rows=CountedShelfReview.parse(body,source,CountedShelfReview.Contract.INDIVIDUALS)
        assertEquals(listOf("Two pears","a bar of soap","three limes"),rows.map { it.source })
        assertEquals(listOf("piece","bar","piece"),rows.map { it.outer })
        assertEquals(listOf(2,1,3),rows.map { it.count })
        assertEquals(listOf(155L,300L,null),rows.map { it.paise })
        val screen=CountedShelfReview.screen(rows) {}
        assertEquals("Priced item subtotal: ₹6.1. Priced items: 2 of 3.",screen.message)
        assertTrue(screen.rows.first().detail!!.endsWith("₹1.55 each · ₹3.1 for 2"))
        assertEquals("Sale unit not confirmed",screen.rows.last().badge)
        assertFalse(screen.rows.last().detail!!.contains("₹"))
        assertEquals("Add to cart",screen.blockedPrimaryLabel)
        assertNull(screen.primary); assertNull(screen.secondary)
        assertTrue(screen.rows.all { it.action==null && it.secondaryAction==null && it.inlinePackChoices.isEmpty() })
    }

    @Test fun individualsViewCannotDowngradeOrWidenLegacyOrBypassRowSafety() {
        val source="😀 three pears"
        val piece=row(3,source.length,n=3,form="\"piece\"")
        val common=row(3,source.length,n=3)
        val witness="[[3,${source.length}]]"
        val negotiated=CountedShelfReview.Contract.INDIVIDUALS
        assertThrows(Exception::class.java) { CountedShelfReview.parse(wire(piece),source) }
        assertThrows(Exception::class.java) { CountedShelfReview.parse(individuals(witness,common),source) }
        assertThrows(Exception::class.java) { CountedShelfReview.parse(wire(common),source,negotiated) }
        assertNull(CountedShelfReview.parse(individuals(witness,row(3,source.length,"held",3,"null","null","null")),source,negotiated).single().outer)
        for (wrong in listOf(piece.replace("\"piece\"","null"),piece.replace("\"piece\"","\"pieces\""),
                piece.replace("\"count\":3","\"count\":21"),piece.replace("1150","0"),piece.replace("1150","1.5"),
                piece.replace("1150","null"),piece.replace("\"priced\"","\"unpriced\""),piece.replace("A shop listing","bad\\u202e"),
                piece.replace("\"outer\":","\"skuId\":\"forbidden\",\"outer\":"),piece.replace("\"start_utf16\":3","\"start_utf16\":1"),
                piece.replace("\"start_utf16\":3","\"start_utf16\":999"),piece+","+common))
            assertThrows(Exception::class.java) { CountedShelfReview.parse(individuals(witness,wrong),source,negotiated) }
    }

    @Test fun aPricedReviewCannotDropAnyProductFromTheReadersPriorSpanWitness() {
        val source="😀 one pear, two limes, three figs"
        val spans="[[3,11],[13,22],[24,34]]"
        val rows=listOf(row(3,11,n=1),row(13,22,n=2),row(24,34,n=3))
        fun parse(w:String,entries:List<String>)=CountedShelfReview.parse(individuals(w,*entries.toTypedArray()),source,
            CountedShelfReview.Contract.INDIVIDUALS)
        assertEquals(listOf("one pear","two limes","three figs"),parse(spans,rows).map { it.source })
        for (missing in rows.indices)
            assertThrows(Exception::class.java) { parse(spans,rows.filterIndexed { i,_ -> i!=missing }) }
        for (bad in listOf("[[3,11],[13,21],[24,34]]","[[3,11],[24,34],[13,22]]","[[3,11],[3,11],[24,34]]"))
            assertThrows(Exception::class.java) { parse(bad,rows) }
    }

    @Test fun malformedWitnessesCannotReplaceOriginalIntegerUtf16Offsets() {
        val source="😀 tea"
        val valid=row(0,source.length)
        val expected=CountedShelfReview.Contract.INDIVIDUALS
        fun reject(body:String) = assertThrows(Exception::class.java) { CountedShelfReview.parse(body,source,expected) }
        for(w in listOf("null","true","{}","[]","[true]","[[false,6]]","[[0,true]]","[[0]]","[[0,6,6]]",
                "[[0.0,6]]","[[0,6e0]]","[[0,\"6\"]]","[[-1,6]]","[[0,999999999999]]","[[6,0]]","[[0,1]]"))
            reject(individuals(w,valid))
        reject(individuals("[[1,6]]",row(1,6))) // The two copies agree but split a surrogate pair.
        reject(individuals("[[0,6],[0,6]]",valid,valid))
        val body=individuals("[[0,6]]",valid)
        reject(body.replace("\"source_product_spans\":[[0,6]],",""))
        reject(body.replace("\"source_product_spans\":","\"source_product_spans\":[],\"source_product_spans\":"))
        assertThrows(Exception::class.java) { CountedShelfReview.parse(body.replace(expected.version,CountedShelfReview.Contract.LEGACY.version),source) }
    }

    @Test fun mixedEvidenceKeepsEachPriceAndSubtotalInIntegerPaise() {
        val source = "😀 tea and nuts and milk and oil"
        val spans = listOf("😀 tea","nuts","milk","oil").map { source.indexOf(it) to source.indexOf(it)+it.length }
        val raw = wire(row(spans[0].first,spans[0].second,"held",999,"null","null","null"),
            row(spans[1].first,spans[1].second,"listing_only",price="null"),
            row(spans[2].first,spans[2].second,"unpriced",price="null"),
            row(spans[3].first,spans[3].second))
        val result = CountedShelfReview.screen(CountedShelfReview.parse(raw,source)) {}
        assertEquals(listOf("No match confirmed","Sale unit not confirmed","Price unavailable","Priced listing"),result.rows.map { it.badge })
        assertEquals(listOf("😀 tea","nuts","milk","oil"),result.rows.map { it.title.removePrefix("You asked for: ") })
        assertTrue(result.rows.take(3).none { it.detail!!.contains("₹") })
        assertTrue(result.rows[1].detail!!.contains("does not confirm"))
        assertTrue(result.rows[2].detail!!.contains("Price not shown by shop."))
        assertTrue(result.rows[3].detail!!.endsWith("₹11.5 each · ₹23 for 2"))
        assertEquals("Priced item subtotal: ₹23. Priced items: 1 of 4.",result.message)
        assertEquals("Add to cart",result.blockedPrimaryLabel)
        assertNull(result.primary); assertNull(result.secondary)
        assertTrue(result.rows.all { it.action == null && it.secondaryAction == null && it.inlinePackChoices.isEmpty() })
        val held = CountedShelfReview.screen(CountedShelfReview.parse(wire(row(0,2,"held",1,"null","null","null")),source)) {}
        assertTrue(held.message.contains("not available"))
    }

    @Test fun rejectsMalformedAndActionableWire() {
        val base = row(0,2)
        for (body in listOf(
            wire(base).replace("\"rows\":","\"cartItems\":[],\"rows\":"),wire(base.replace("\"outer\":","\"outer\":null,\"outer\":")),
            wire(base.replace("\"outer\":","\"skuId\":\"other\",\"outer\":")),
            wire(row(0,1)),wire(row(1,2)),wire(row(0,9)),wire(row(2,2)), wire(base,row(0,3)),
            wire(row(0,2,form="null")),wire(row(0,2,form="\"spray\"")),wire(row(0,2,n=21)),
            wire(row(0,2,n=0)),wire(row(0,2,price="1.1")),wire(row(0,2,price="100000001")),
            wire(row(0,2,price="-1")),wire(row(0,2,price="0")),wire(row(0,2,price="\"2\"")),
            wire(row(0,2,listing="\"title\\n₹5\"")),wire(row(0,2,listing="\"x\\u202ey\"")),
            wire(row(0,2,listing="null")),wire(row(0,2,"unpriced")),wire(row(0,2,"listing_only")),
            wire(row(0,2,"held",price="null")),wire(row(0,2,"priced",price="null")),wire(),
            wire(base).replace("v1","v2"),wire(base)+" trailing"
        )) assertThrows(Exception::class.java) { CountedShelfReview.parse(body,"😀 abc") }
    }
    @Test fun privateSwitchNeverEnablesForPublicOrCheckoutBuilds() {
        val host = CountedShelfReview.BASE
        for (individuals in listOf(false,true)) {
            assertNull(CountedShelfReview.privateContract(false,false,host,individuals))
            assertNull(CountedShelfReview.privateContract(true,true,host,individuals))
            assertNull(CountedShelfReview.privateContract(true,false,host.substringBefore("counted-shelf-qa---")+host.substringAfter("counted-shelf-qa---"),individuals))
            assertNull(CountedShelfReview.privateContract(true,false,"$host.evil",individuals))
        }
        assertTrue(CountedShelfReview.enabled(true,false,host))
        assertFalse(CountedShelfReview.enabled(false,false,host))
        assertFalse(CountedShelfReview.enabled(true,true,host))
        assertFalse(CountedShelfReview.enabled(true,false,host.removeRange(8,26)))
        assertFalse(CountedShelfReview.enabled(true,false,"$host.evil"))
        assertFalse(CountedShelfReview.enabled(true,false,null))
    }
    @Test fun modeNeverSubstitutesAnotherVendorOrSendsStandardToAModel() {
        for ((mode,p) in listOf(GroceryIntentPreferences.Mode.GEMINI to GroceryIntentProvider.GEMINI,
            GroceryIntentPreferences.Mode.DEEPSEEK to GroceryIntentProvider.DEEPSEEK,
            GroceryIntentPreferences.Mode.OPENAI to GroceryIntentProvider.OPENAI)) {
            assertEquals(p,CountedShelfReview.explicitProvider(GroceryIntentSelection.Enabled(mode,GroceryIntentContract.INTERPRETED)))
            assertNull(CountedShelfReview.explicitProvider(GroceryIntentSelection.Enabled(mode,GroceryIntentContract.V1)))
        }
        assertNull(CountedShelfReview.explicitProvider(GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.AUTO,GroceryIntentContract.V1)))
        assertNull(CountedShelfReview.explicitProvider(GroceryIntentSelection.Unavailable))
        assertNull(CountedShelfReview.explicitProvider(GroceryIntentSelection.Disabled))
        val local = CountedShelfReview.localScreen(listOf("One bottle of syrup")) {}
        assertEquals("Not checked",local.rows.single().badge)
        assertEquals("Add to cart",local.blockedPrimaryLabel)
        assertNull(local.primary); assertNull(local.secondary)
    }
}
