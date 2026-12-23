package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.Quantity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic single variation, with independently bound original title/variant and optional maker. */
internal fun formSeller(id: String, title: String, variant: String = "100 g", maker: String? = null,
    detail: String? = null): RecommendationCandidate {
    val spin = "form-$id"
    // This fixture models a negotiated merchandise-evidence batch, not a legacy display-only response.
    return RecommendationCandidate(spinId=spin,skuId=id,label="$title · $variant",variant=variant,subtitle=detail,
        merchandiseEvidenceRequested=true,
        catalogueBrand=maker?.let { SwiggyMcpClient.CatalogueBrandEvidence(it,spin,id,"search_variation") },
        catalogueIngredients=sellerTitleFixture(spin,id,title,variant,detail=detail),
        catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation",spin,id,CatalogueQuantityFields(variantName=variant)))
}

/** Exposed synthetic human wording and explicitly separate matched controls; no model, prices, or order. */
class SwiggySellerObligationCarryThroughTest {
    private fun card(id: String, name: String, size: String, claim: String? = null): RecommendationCandidate {
        val binding = """"version":1,"source":"search_variation","spinId":"s-$id","skuId":"$id""""
        val description = claim?.let { ""","subTitle":"$it"""" }.orEmpty()
        val subtitle = claim?.let { ""","subtitle":"$it"""" }.orEmpty()
        val record = """{"spinId":"s-$id","skuId":"$id","label":"$name · $size","variant":"$size"$subtitle,
            "catalogueQuantity":{$binding,"fields":{"variantName":"$size"}},
            "catalogueIngredients":{$binding,"fields":{"title":"$name","variantName":"$size"$description}}}"""
        return SwiggyMcpClient.parseRecommendations("""{"candidates":[$record]}""").candidates.single()
    }

    private data class Probe(val stage: String, val visible: Set<String>, val forced: Set<String>,
                             val complete: List<Pair<String?, Int>>?)

    private fun review(text: String, vararg stock: RecommendationCandidate): Probe {
        val items = prepareSwiggyMcpItems(text) { null } // production Standard parser; no injected predicates or English aliases
        if (items.isEmpty() || swiggyMcpItemValidationMessage(text,items) != null)
            return Probe("source_held",emptySet(),emptySet(),null)
        // Give every row the same fixed shelf; do not assign the right listing by a test oracle.
        val shelf = Recommendations(stock.toList())
        val checked = items.map { assessSwiggyIntentQuantity(it,shelf) }
        val choices = checked.map { swiggyUsableCandidates(it,shelf) }
        val visible = choices.flatten().mapTo(mutableSetOf()) { requireNotNull(it.skuId) }
        // A forced candidate after explicitly skipping all siblings must still pass the final constructor.
        val forced = mutableSetOf<String>()
        for (i in checked.indices) for (c in stock) {
            val remaining = checked.indices.filter { it != i }.toSet()
            if (SwiggyCartReviewRequest.build(checked,mapOf(i to c),remaining) != null) forced += requireNotNull(c.skuId)
        }
        val picks = choices.mapIndexedNotNull { i, row -> row.singleOrNull()?.let { i to it } }.toMap()
        val complete = SwiggyCartReviewRequest.build(checked,picks,emptySet())?.requestedItems?.map { it.skuId to it.quantity }
        return Probe(if (complete == null) "shelf_or_final_held" else "complete_unique_review",visible,forced,complete)
    }

    private fun noUnproved(case: String, source: String, weak: RecommendationCandidate, vararg siblings: RecommendationCandidate): Probe {
        val result = review(source,weak,*siblings)
        println("spent_standard_obligation case=$case stage=${result.stage} visible=${result.visible.size} final=${result.forced.size}")
        assertFalse("$case offered unsupported SKU", weak.skuId in result.visible)
        assertFalse("$case accepted unsupported SKU", weak.skuId in result.forced)
        assertNull("$case must not be a complete basket",result.complete)
        return result
    }

    @Test fun originalSpentCommandsCannotPrepareAnUnwitnessedCommercialRow() {
        // Exact full sources from S05/S01/M02. A source hold is safe, not proof the seller restriction was understood.
        noUnproved("S05","List chhoti hai: bina cheeni wala almond drink 200 ml ke do cartons, pineapple flavour ka coconut water ek litre ka ek carton, elaichi rusk ka ek 200 g packet.",
            card("almond","Unsweetened Almond Drink","200 ml","Unsweetened plant drink"),
            card("water","Coconut Water With Pineapple","1 L","Pineapple flavoured"),
            card("rusk","Toast Rusk Cardamom","200 g","Cardamom flavoured"))
        noUnproved("S01","For the baking shelf, could you get two tins of unsweetened cocoa powder, 100 g each?",
            card("cocoa","Cocoa Powder Unsweetened","100 g","No sugar added"))
        noUnproved("M02","Dabyaasathi mala lakdi ghanyache tilache tel ardha litrechi ek batli; pandhrya jwariche peeth ek kilocha pratyeki ase don pack; bin biyanchi chinch donshe gramche ek pakit; kale til shambhar gramche ek pakit; limbache lonche tinshe gramchi ek barani aan.",
            card("oil","Cold Pressed Sesame Oil","500 ml","Cold extracted from sesame seeds"),
            card("flour","White Jowar Flour","1 kg"),card("tamarind","Seedless Tamarind","200 g"),
            card("seeds","Black Sesame Seeds","100 g"),card("pickle","Lime Pickle","300 g"))
    }

    @Test fun englishSugarAbsenceNeedsStrongerSellerEvidenceAndHinglishMustNotBecomeWeaker() {
        val weak = card("weak","Unsweetened Almond Drink","200 ml","Unsweetened plant drink")
        val proven = card("proven","Sugar-Free Almond Drink","200 ml")
        noUnproved("english-absence","almond drink without sugar",weak)
        assertEquals(listOf("proven" to 1),review("almond drink without sugar",proven).complete)
        noUnproved("hinglish-absence","bina cheeni wala almond drink",weak)
        val native = review("bina cheeni wala almond drink",proven)
        println("spent_standard_obligation case=hinglish-strong stage=${native.stage}")
        assertEquals(listOf("proven" to 1),native.complete)
    }

    @Test fun twoNamedTinsRequireActualTinsAndRetainAnIndependentSibling() {
        val bare = card("bare","Plain Cocoa Powder","100 g")
        val tin = card("tin","Plain Cocoa Powder","1 tin · 100 g")
        val soap = card("soap","Soap","1 bar")
        val source = "two tins of plain cocoa powder and one bar of soap"
        val held = noUnproved("tin-size-only",source,bare,soap)
        assertEquals(setOf("soap"),held.visible)
        assertEquals(setOf("soap"),held.forced)
        assertEquals(listOf("tin" to 2,"soap" to 1),review(source,tin,soap).complete)
    }

    @Test fun aSpecificPressMethodIsNotProvenByAColdPressDescription() {
        val source = "one bottle of wood-pressed sesame oil"
        noUnproved("press-method",source,card("cold","Cold Pressed Sesame Oil","1 bottle · 500 ml","Cold extracted from sesame seeds"))
        assertEquals(listOf("wood" to 1),review(source,card("wood","Wood Pressed Sesame Oil","1 bottle · 500 ml")).complete)
    }

    @Test fun linkedInflectionsPreserveTheRightHandGoodsAndTheLiteralCountedSource() {
        val almond = card("almond","Sugar-Free Almond Drink","200 ml")
        val oat = card("oat","Sugar-Free Oat Drink","200 ml")
        val weak = card("weak","Unsweetened Almond Drink","200 ml")
        for (link in listOf("wala","wali","wale")) {
            val source = "bina cheeni $link almond drink"
            val actual = review(source,almond,oat,weak)
            assertEquals(source,setOf("almond"),actual.visible)
            assertEquals(source,setOf("almond"),actual.forced)
            assertEquals(source,listOf("almond" to 1),actual.complete)
        }
        for (source in listOf("do bina cheeni wale almond drinks","bina cheeni wale 2 almond drinks",
            "bina cheeni wale do almond drinks","two almond drinks without sugar")) {
            val row = prepareSwiggyMcpItems(source) { null }.single()
            assertEquals(source,row.rawText)
            assertEquals(Quantity.Count(2),row.quantity)
            val actual = review(source,almond,oat,weak)
            assertEquals(source,setOf("almond"),actual.forced)
            assertEquals(source,listOf("almond" to 2),actual.complete)
        }
    }

    @Test fun linkedSaltAbsenceRequiresTheClaimNotSaltedOrMerelyUnsalted() {
        val source = "bina namak wale peanuts"
        val actual = review(source,card("salted","Salted Peanuts","100 g"),
            card("unsalted","Unsalted Peanuts","100 g"),card("proved","Salt-Free Peanuts","100 g"))
        assertEquals(setOf("proved"),actual.visible)
        assertEquals(setOf("proved"),actual.forced)
        assertEquals(listOf("proved" to 1),actual.complete)
    }

    @Test fun linkedExclusionCannotTurnANegationCorrectionOrConditionIntoAPurchase() {
        val almond = card("almond","Sugar-Free Almond Drink","200 ml")
        for (source in listOf("bina cheeni wala almond drink mat lena",
            "agar doctor bole tabhi bina cheeni wala almond drink")) noUnproved("scoped",source,almond)
        // A correction may legitimately keep the second item; only the explicitly rejected one is forbidden.
        val corrected = review("bina cheeni wala almond drink nahi, oat drink chahiye",
            almond,card("oat","Oat Drink","200 ml"))
        assertFalse("rejected almond visible","almond" in corrected.visible)
        assertFalse("rejected almond selected","almond" in corrected.forced)
        noUnproved("unknown-compound","bina kala namak wale peanuts",card("generic","Peanuts","100 g"))
    }

    @Test fun numericBoundaryCannotDetachARestrictionFromTheOnlyPurchasableGoods() {
        // Holding the whole utterance is safe. An unrecognized fragment cannot be skipped to buy weak evidence.
        noUnproved("linked-interior-count","bina cheeni wale 2 almond drinks",card("weak","Unsweetened Almond Drink","200 ml"))
    }

    @Test fun anUnlinkedPrefixCannotMoveTheProductIdentityIntoAnUnenforcedExclusion() {
        val plain = card("plain","Milk","200 ml")
        for (source in listOf("bina cheeni almond milk","bina cheeni flavoured almond milk","bina cheeni badam doodh"))
            noUnproved("ambiguous-unlinked",source,plain)
    }

    @Test fun anOrphanedRestrictionCannotBeSkippedAcrossAnExplicitBoundary() {
        for (separator in listOf(", ", " aur ")) {
            val source = "bina cheeni${separator}2 almond drinks"
            val items = prepareSwiggyMcpItems(source) { null }
            assertTrue(items.isNotEmpty() && items.all { it.unprovenIdentityScope })
            noUnproved("orphan-before-sibling",source,card("weak","Unsweetened Almond Drink","200 ml"))
        }
    }

    @Test fun attachedExclusionRetainsItsOperandAndNeedsTheSelectedSkusOwnClaim() {
        val plain = card("plain","Almond Drink","200 ml")
        val sugarFree = card("sugar","Sugar-Free Almond Drink","200 ml")
        val powderFree = card("powder","Almond Drink","200 ml","No milk powder")
        for ((suffix, proved, contradiction) in listOf(
            Triple("without any sugar", sugarFree, "Contains sugar"),
            Triple("bina cheeni ke", sugarFree, "Contains sugar"),
            Triple("bina cheeni wale", sugarFree, "Contains sugar"),
            Triple("without milk powder", powderFree, "Contains milk powder"),
        )) {
            val source = "2 almond drinks $suffix"
            val conflicting = if (proved == sugarFree)
                card("conflict", "Sugar-Free Almond Drink","200 ml",contradiction)
            else card("conflict","Almond Drink","200 ml","No milk powder; $contradiction")
            val borrowed = card("borrowed","Almond Drink","200 ml").copy(catalogueIngredients = proved.catalogueIngredients)
            val stock = listOf(plain, conflicting, borrowed, proved).map { it.copy(merchandiseEvidenceRequested = true) }
            val result = review(source,*stock.toTypedArray())
            assertEquals(source,setOf(proved.skuId),result.visible)
            assertEquals(source,setOf(proved.skuId),result.forced)
            assertEquals(source,listOf(proved.skuId to 2),result.complete)
        }
    }

    @Test fun detachedExclusionsCannotBeSkippedToBuyAnUnrestrictedSibling() {
        val almond = card("plain","Almond Drink","200 ml")
        val tea = card("tea","Tea","100 g")
        for (source in listOf("2 almond drinks, without milk powder", "without sugar, 2 almond drinks",
            "cheeni ke bina, 2 almond drinks", "two almond drinks and tea, both without sugar")) {
            val actual = review(source, almond, tea)
            assertTrue(source,actual.visible.isEmpty())
            assertTrue(source,actual.forced.isEmpty())
            assertNull(source,actual.complete)
        }
    }

    @Test fun anAttachedDietaryClaimDoesNotTransferToAnIndependentCountedSibling() {
        val soap = card("soap","Soap Bar","100 g")
        for ((source, supported) in listOf(
            "milk without sugar, 2 soap bars" to card("milk","Sugar-Free Milk","200 ml"),
            "no added sugar tea, 2 soap bars" to card("tea","No Added Sugar Tea","100 g"))) {
            val result = review(source,supported.copy(merchandiseEvidenceRequested = true),soap)
            assertEquals(source,listOf(supported.skuId to 1,"soap" to 2),result.complete)
        }
    }

    @Test fun restrictedStandardSearchRequiresAVersionedReceiptButAnUnrelatedPlainSearchDoesNot() {
        fun fields(source: String): SwiggyMcpClient.RecommendationBatchFields {
            val rows = prepareSwiggyMcpItems(source) { null }
            return SwiggyMcpClient.recommendationBatchFields("synthetic",rows.map(::swiggyRecommendationQuery),
                rows.map { it.strictMatchPhrase },rows.map { it.ingredientProvenance },
                sourceItems = standardRestrictionWindow(rows), standardPhysicalEvidence = standardMerchandiseEvidenceNeeded(rows))
        }
        val results = """"results":[{"query":"synthetic","candidates":[{"spinId":"s","skuId":"k","label":"Synthetic"}]}]"""
        for (source in listOf("2 almond drinks without any sugar","2 almond drinks bina cheeni ke",
            "2 almond drinks bina cheeni wale","2 almond drinks without milk powder")) {
            val request = fields(source)
            assertEquals(source,true,request.body["includeMerchandiseEvidence"])
            for (bad in listOf("{$results}", """{"merchandiseEvidenceVersion":"1",$results}"""))
                assertTrue(source,runCatching { request.parse(bad) }.isFailure)
            val operand = if (source.endsWith("powder")) "milk powder" else "sugar"
            val claim = """[{"operator":"absent","operand":"$operand"}]"""
            val emptyRow = """{"query":"synthetic","candidates":[],"ingredientPredicates":$claim}"""
            assertEquals(source,listOf(listOf(mapOf("operator" to "absent","operand" to operand))),
                request.body["ingredientPredicates"])
            assertTrue(source,runCatching { request.parse("""{"merchandiseEvidenceVersion":1,$results}""") }.isFailure)
            val accepted = """{"merchandiseEvidenceVersion":1,"ingredientPredicateVersion":1,"results":[$emptyRow]}"""
            assertTrue(source,request.parse(accepted).single().candidates.isEmpty())
            val card = """[{"spinId":"s","skuId":"k","label":"Synthetic"}]"""
            val parsed = request.parse(accepted.replace("\"candidates\":[]","\"candidates\":$card")).single()
            assertTrue(source,parsed.candidates.single().merchandiseEvidenceRequested)
            assertTrue(source,runCatching { request.parse(accepted.replace("absent","no_addition")) }.isFailure)
        }
        val ordinary = fields("2 soap bars")
        assertFalse(ordinary.body.containsKey("includeMerchandiseEvidence"))
        assertFalse(ordinary.parse("{$results}").single().candidates.single().merchandiseEvidenceRequested)
    }

    @Test fun ordinaryRetrievalCarriesOnlyAttachedLiteralRestrictionsOnTheirOwnRow() {
        fun claims(text: String): List<List<IngredientPredicate>>? {
            val rows=prepareSwiggyMcpItems(text) { null }
            return SwiggyMcpClient.recommendationPredicates(rows.map(::swiggyRecommendationQuery),
                rows.map { it.strictMatchPhrase },rows.map { it.ingredientProvenance },standardRestrictionWindow(rows))
        }
        val powder=IngredientPredicate(IngredientPredicateOperator.ABSENT,"milk powder")
        val sugar=IngredientPredicate(IngredientPredicateOperator.ABSENT,"sugar")
        assertEquals(listOf(listOf(powder),emptyList<IngredientPredicate>()),claims("almond drink without milk powder and soap"))
        assertEquals(listOf(emptyList<IngredientPredicate>(),listOf(sugar)),claims("soap and bina cheeni wale 2 almond drinks"))
        assertEquals(null,claims("almond drink, without milk powder"))
        assertEquals(null,claims("one carton milk, not frozen"))
        assertEquals(null,claims("no added sugar tea"))
    }

    @Test fun sourceMeaningSurvivesEditionWordsAndPolitenessThroughFinalReview() {
        for (ingredient in listOf("vanilla","milk powder")) {
            val noIngredient=card("ingredient","Almond Drink","200 ml","No $ingredient")
            val noFlavour=card("flavour","Almond Drink","200 ml","No $ingredient flavour")
            for (connector in listOf("without","not")) {
                val src="2 almond drinks $connector the $ingredient flavour"
                val result=review(src,noIngredient,noFlavour)
                assertEquals(src,setOf("flavour"),result.visible)
                assertEquals(src,setOf("flavour"),result.forced)
                assertEquals(src,listOf("flavour" to 2),result.complete)
            }
            for (src in listOf("2 almond drinks without any $ingredient","2 almond drinks without $ingredient please")) {
                val row=prepareSwiggyMcpItems(src) { null }.single()
                assertEquals(src,listOf(ingredient),standardRetrievalPredicates(row).map { it.operand })
                assertEquals(src,listOf("ingredient" to 2),review(src,noIngredient).complete)
            }
            val ref="2 almond drinks without the $ingredient variant"
            assertTrue(standardRetrievalPredicates(prepareSwiggyMcpItems(ref) { null }.single()).isEmpty())
            noUnproved("edition-must-not-become-ingredient",ref,noIngredient)
        }
    }

    @Test fun sourceFormContrastsRequireAnExplicitOriginalEditionOfTheCurrentSku() {
        for ((subject,wanted,avoided) in listOf(Triple("mint","fresh","dried"),Triple("peas","frozen","fresh"),
            Triple("mango","dried","fresh"))) {
            val source = "$wanted $subject not $avoided"
            val row = prepareSwiggyMcpItems(source) { null }.single()
            assertEquals(source,source,row.rawText)
            assertEquals(source,"$wanted $subject",row.query)
            assertNull(source,swiggyMcpItemValidationMessage(source,listOf(row)))
            // Selling form must never be represented to the shop as an ingredient absence.
            val fields = SwiggyMcpClient.recommendationBatchFields("synthetic",listOf(swiggyRecommendationQuery(row)),
                listOf(row.strictMatchPhrase),listOf(row.ingredientProvenance),sourceItems=standardRestrictionWindow(listOf(row)),
                standardPhysicalEvidence=standardMerchandiseEvidenceNeeded(listOf(row)))
            assertEquals(source,true,fields.body["includeMerchandiseEvidence"])
            assertFalse(source,fields.body.containsKey("ingredientPredicates"))
            val explicitTitle = formSeller("named","Orchard $wanted $subject",maker="Orchard")
            val explicitVariant = formSeller("variant",subject,wanted)
            val plain = formSeller("neutral",subject)
            val staleMaker = formSeller("wrong-maker","Orchard $wanted $subject",maker="Orchard")
            val others = listOf(plain,formSeller("opposite",subject,avoided),
                formSeller("annotation",subject,detail="never $avoided"),
                formSeller("marketed","Orchard $wanted $subject",maker="Orchard",detail="never $avoided"),
                formSeller("maker-only","$wanted $subject",maker=wanted),
                formSeller("sibling",subject).copy(catalogueIngredients=explicitVariant.catalogueIngredients),
                staleMaker.copy(catalogueBrand=staleMaker.catalogueBrand!!.copy(skuId="another-sku")))
            for (good in listOf(explicitTitle,explicitVariant)) {
                val result = review(source,*(others + good).toTypedArray())
                assertEquals(source,setOf(good.skuId),result.visible)
                assertEquals(source,setOf(good.skuId),result.forced)
                assertEquals(source,listOf(good.skuId to 1),result.complete)
            }
        }
    }

    @Test fun sellingFormCannotLendAProofToAnIngredientOrAnotherSourceRow() {
        val source = "fresh mint not dried and tea without sugar"
        val mint = formSeller("mint","Orchard Fresh Mint",maker="Orchard")
        val tea = card("tea","Sugar-Free Tea","100 g")
        val plainTea = card("plain","Tea","100 g")
        val mintWithTeaClaim = formSeller("mint-with-claim","Mint","Fresh",detail="Sugar-free")
        val prepared = prepareSwiggyMcpItems(source) { null }
        assertEquals(listOf("fresh mint","tea"),prepared.map { it.query })
        assertEquals(listOf(emptyList<String>(),listOf("sugar")),prepared.map { standardRetrievalPredicates(it).map { p -> p.operand } })
        val both = review(source,mint,tea,plainTea)
        assertEquals(setOf("mint","tea"),both.forced)
        assertEquals(listOf("mint" to 1,"tea" to 1),both.complete)
        val lacksSugar = review(source,mint,mintWithTeaClaim,plainTea)
        assertFalse("sibling form/claim cannot prove tea", "plain" in lacksSugar.visible || "plain" in lacksSugar.forced)
        assertNull(lacksSugar.complete)
        noUnproved("ingredient-is-not-edition","mint without sugar",mint)
    }
}
