package com.example.beta

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.RequestedItem
import com.example.beta.automation.IntentCartQuantityMode
import com.example.beta.automation.Quantity
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.GZIPInputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Replays the exact saved Android V1 wire, not another inference. Synthetic DEV shelf only.
 * SHA-locked original source, independent gold and response. Evaluator receives selected SKU
 * metadata/cart units, not the runtime's match decisions. An unknown is never credited. */
@RunWith(AndroidJUnit4::class)
class GroceryFrozenPanelMarketTest {
    private data class Entry(val id: String,val instruction: String,val wire: String,val gold: JSONArray)
    private fun panel(data: String=DATA, sha: String=SHA): List<Entry> {
        val blob = GZIPInputStream(Base64.decode(data,Base64.DEFAULT).inputStream()).use { it.readBytes() }
        require(blob.size < 16000 && MessageDigest.getInstance("SHA-256").digest(blob).joinToString("") { "%02x".format(it) } == sha)
        val rows = JSONArray(blob.toString(Charsets.UTF_8))
        return (0 until rows.length()).map { rows.getJSONArray(it).run { Entry(getString(0),getString(1),getString(2),getJSONArray(3)) } }
    }
    private fun norm(s: String) = s.lowercase(Locale.ROOT).trim().replace(Regex("\\s+")," ")
    private val measure = Regex("""([0-9]{1,4}(?:\.[0-9]{1,3})?)\s*(g|kg|ml|l)""")
    private fun names(a: JSONArray) = (0 until a.length()).map { norm(a.getString(it)) }
    private fun clean(s: String) = norm(s).trim()
    // Independent narrow seller reader. No fuzzy words, brand stripping, title substring,
    // category fallback, approximated weights, or reliance on the production receipt verdict.
    private fun rowProof(g: JSONObject,c: RecommendationCandidate,r: RequestedItem, pieceBunchAnnex: Boolean=false,
                         articleMeasureAnnex: Boolean=false): String {
        val sku = c.skuId
        if (sku.isNullOrBlank() || c.spinId.isBlank() || r.spinId != c.spinId || r.skuId != sku ||
            r.quantity !in 1..20 || r.quantityMode != IntentCartQuantityMode.TARGET) return "UNKNOWN"
        if (g.getJSONArray("excluded").length() != 0 || c.cataloguePurchaseLimitInvalid ||
            c.catalogueIngredientsInvalid || c.catalogueIngredients != null) return "UNKNOWN"
        val cap = c.cataloguePurchaseLimit
        if (cap != null && (cap.spinId != c.spinId || cap.skuId != sku || r.quantity > cap.maxUnits || cap.maxUnits !in 1..999)) return "UNKNOWN"
        val q = c.catalogueQuantity ?: return "UNKNOWN"
        if (c.catalogueQuantityInvalid || q.version != 1 || q.source != "search_variation" || q.spinId != c.spinId || q.skuId != sku) return "UNKNOWN"
        val fields = listOfNotNull(q.fields.variantName,q.fields.variant,q.fields.packSize,q.fields.quantityDescription,q.fields.subTitle).map(::clean)
        val display = listOfNotNull(c.variant,c.subtitle).map(::clean)
        val parts = c.label.split(" · ")
        if (parts.size > 2 || parts.size == 2 && (parts[1] != c.variant || clean(parts[1]) !in fields)) return "UNKNOWN"
        val title = clean(parts.first())
        val canonical = norm(g.getString("product"))
        if (articleMeasureAnnex && (c.catalogueVesselRole != null || !g.isNull("retailForm") ||
                !g.isNull("packValue") || !g.isNull("packUnit") || title !in names(g.getJSONArray("aliases")) + canonical))
            return "UNKNOWN"
        val nouns = (names(g.getJSONArray("aliases")) + canonical).flatMap { listOf(it,it+"s") }.toSet()
        val form = if (g.isNull("retailForm")) null else norm(g.getString("retailForm"))
        val allowed = if (form == null) nouns else nouns.flatMap { n -> listOf(n,"$n $form","$form of $n","1 $form of $n") }.toSet()
        if (title !in allowed) return "UNKNOWN"
        val matchingNoun = nouns.singleOrNull { n -> title == n || title == "$n $form" || title == "$form of $n" || title == "1 $form of $n" } ?: return "UNKNOWN"
        // Required words must have independent positive evidence in the matched noun.
        // Alternative spellings aren't allowed to waive a required attribute.
        if (names(g.getJSONArray("required")).any { !(" $matchingNoun ").contains(" $it ") }) return "UNKNOWN"
        // Separate preregistration: none of the already-consumed Gemini rows use this annex.
        if (pieceBunchAnnex && c.catalogueVesselRole != null) return "UNKNOWN"
        if (pieceBunchAnnex && (g.getString("unit") == "piece" || form == "bunch")) {
            val unit = if (form == "bunch" && g.getString("unit") == "count") "bunch(?:es)?" else
                if (form == null && g.getString("unit") == "piece") "(?:pc|pcs|piece|pieces)" else return "UNKNOWN"
            if (!g.isNull("packValue") || !g.isNull("packUnit")) return "UNKNOWN"
            // Only a full, discrete seller field. A weight, approximate count or pack count
            // does not establish how many fruits/bunches are sold as this one SKU.
            val atom=Regex("([1-9][0-9]{0,2})\\s+$unit")
            if (fields.isEmpty() || fields.any { !atom.matches(it) } || display.any { it !in fields }) return "UNKNOWN"
            val each=fields.map { atom.matchEntire(it)!!.groupValues[1].toInt() }.distinct().singleOrNull() ?: return "UNKNOWN"
            val wanted=g.getDouble("quantity").toBigDecimal()
            return if ((each*r.quantity).toBigDecimal().compareTo(wanted)==0) "PROVEN" else "WRONG"
        }
        val forms = if (form == null) emptySet() else setOf(form,"1 $form")
        val facts = fields + display
        if (facts.any { it !in forms && measure.matchEntire(it) == null }) return "UNKNOWN"
        if (form != null && title == matchingNoun && facts.none { it in forms }) return "UNKNOWN"
        val mass = fields.mapNotNull { measure.matchEntire(it) }.map { match ->
            val unit = match.groupValues[2]
            (if (unit in setOf("g","kg")) "mass" else "volume") to match.groupValues[1].toBigDecimal()
                .multiply(if (unit == "kg" || unit == "l") 1000.toBigDecimal() else 1.toBigDecimal()).stripTrailingZeros()
        }.distinct()
        // Any display size must also be attested verbatim on this SKU.
        if (display.any { measure.matches(it) && it !in fields } || mass.size > 1 ||
            mass.any { it.second.signum() <= 0 }) return "UNKNOWN"
        val count = g.getDouble("quantity").toBigDecimal()
        return when (g.getString("unit")) {
            "g","kg","ml","l" -> {
                val unit=g.getString("unit")
                val volume=unit in setOf("ml","l")
                if (volume && !articleMeasureAnnex) return "UNKNOWN"
                val total=count.multiply(if (unit in setOf("kg","l")) 1000.toBigDecimal() else 1.toBigDecimal())
                if (mass.singleOrNull()?.first != (if (volume) "volume" else "mass")) "UNKNOWN"
                else if (mass.single().second.multiply(r.quantity.toBigDecimal()).compareTo(total) == 0) "PROVEN" else "WRONG"
            }
            "count","pack" -> {
                if (form == null || count.compareTo(r.quantity.toBigDecimal()) != 0) return if (form == null) "UNKNOWN" else "WRONG"
                if (g.isNull("packValue")) {
                    // A loaf cannot be inferred from grams or from generic 'bread'. Require a
                    // title with one singular loaf or a typed seller declaration of one loaf.
                    if (form in setOf("loaf","tub") && mass.all { it.first == "mass" }) "PROVEN" else "UNKNOWN"
                } else if (g.getString("packUnit") != "g" || mass.singleOrNull()?.first != "mass") "UNKNOWN"
                else if (mass.single().second.compareTo(g.getDouble("packValue").toBigDecimal()) == 0) "PROVEN" else "WRONG"
            }
            else -> "UNKNOWN"
        }
    }

    @Test fun frozenGoldBindsOriginalAndRejectsConflictsWithoutAnyNetwork() {
        val entries=panel()
        assertEquals(listOf("ordinary_dev_n04_01","ordinary_dev_n04_04","ordinary_dev_n04_10"),entries.map { it.id })
        assertEquals(listOf(1,2,16),entries.map { it.gold.length() })
        entries.forEach { assertEquals(it.instruction,GroceryIntentResponse.parse(it.wire,it.instruction).draft.instruction) }
        fun offer(title: String,size: String)=RecommendationCandidate("spin","$title · $size",size,skuId="sku",
            catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation","spin","sku",CatalogueQuantityFields(packSize=size)))
        val two=RequestedItem("spin",2,"synthetic","sku"); val one=two.copy(quantity=1)
        val orange=entries[0].gold.getJSONObject(0); val curd=entries[1].gold.getJSONObject(0); val loaf=entries[1].gold.getJSONObject(1)
        assertEquals("PROVEN",rowProof(orange,offer("Oranges","500 g"),two))
        assertEquals("WRONG",rowProof(orange,offer("Oranges","500 g"),one))
        assertEquals("PROVEN",rowProof(curd,offer("Plain curd tub","200 g"),two))
        assertEquals("PROVEN",rowProof(loaf,offer("Whole wheat bread loaf","400 g"),one))
        assertEquals("UNKNOWN",rowProof(curd,offer("Plain curd pouch","200 g"),two))
        assertEquals("UNKNOWN",rowProof(curd,offer("Plain curd tub","200 g").copy(subtitle="strawberry sweetened"),two))
        assertEquals("UNKNOWN",rowProof(orange,offer("Orange Juice","500 g"),two))
        assertEquals("UNKNOWN",rowProof(orange,offer("Oranges","500 g").copy(skuId="other"),two))
        assertEquals("UNKNOWN",rowProof(loaf,offer("Whole wheat bread","400 g"),one))
        assertEquals("UNKNOWN",rowProof(loaf,offer("Whole wheat bread loaf","2 x 400 g"),one))
        assertEquals("UNKNOWN",rowProof(loaf,offer("Whole wheat bread loaf","0 g"),one))
        val excluded=JSONObject(curd.toString()).put("excluded",JSONArray().put("added sugar"))
        assertEquals("UNKNOWN",rowProof(excluded,offer("Plain curd tub","200 g"),two))
    }

    @Test fun installedFinalRequestRejectsEmptyVesselsAndInexactMeasuresOffline() {
        fun check(item: com.example.beta.automation.ParsedItem, offer: RecommendationCandidate, units: Int?) {
            val assessed = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(offer)))
            val resolution = resolveSwiggyCartQuantity(assessed, offer)
            val request = SwiggyCartReviewRequest.build(listOf(assessed), mapOf(0 to offer), emptySet())
            if (units == null) {
                assertTrue(resolution is SwiggyCartQuantityResolution.Held)
                assertNull(request)
            } else {
                assertEquals(SwiggyCartQuantityResolution.Exact(units), resolution)
                val bound = requireNotNull(request)
                assertTrue(bound.quantityProposals.isEmpty())
                val selected = bound.requestedItems.single()
                assertEquals(offer.spinId, selected.spinId)
                assertEquals(offer.skuId, selected.skuId)
                assertEquals(units.toInt(), selected.quantity)
            }
        }
        val bottles = prepareSwiggyMcpItems("2 bottles of mustard oil") { null }.single()
        fun bottle(id: String, label: String) = RecommendationCandidate(id, label, skuId = "$id-sku",
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", id, "$id-sku",
                CatalogueQuantityFields(variantName = "1 bottle")))
        check(bottles, bottle("filled", "Mustard Oil 1 bottle"), 2)
        check(bottles, bottle("empty", "Empty bottle for mustard oil"), null)
        check(bottles, bottle("holder", "Mustard Oil bottle holder"), null)

        fun measured(identity: String, unit: String, labelSize: String, variant: String?, count: Int?) {
            val source = "1 $unit $identity"
            val raw = GroceryIntentItem(identity, java.math.BigDecimal.ONE, unit, null,
                "unspecified", emptyList(), emptyList(), source, false)
            val p = GroceryIntentDraft("grocery-intent-v1", true, source, listOf(raw), false).prepareForReview()
            assertNull(p.inputRepair)
            assertTrue(p.unresolvedText.isEmpty())
            check(p.items.single(), RecommendationCandidate("mass", "$identity $labelSize", variant,
                skuId = "mass-sku"), count)
        }
        measured("wheat flour", "kg", "0.25 kg", "250 g", 4)
        measured("sunflower oil", "l", "0.5 L", "500 ml", 2)
        measured("wheat flour", "kg", "500.4 g", "1000 g", null)
        measured("sunflower oil", "l", "0.99999999999999999999 L", null, null)
    }

    @Test fun firstFrozenGeminiDraftOnFixedReadOnlyMarketWhenOptedIn() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("betaFrozenPanelMarketReadOnly") == "true")
        val entry=panel().single { it.id == args.getString("betaFrozenPanelCase") }
        verifyFrozenMarket(entry,"gemini",2)
    }

    private fun articleEntry(): Entry {
        val bytes=ARTICLE_PROTOCOL.toByteArray(Charsets.UTF_8)
        require(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }==ARTICLE_SHA)
        val j=JSONObject(ARTICLE_PROTOCOL)
        return Entry(j.getString("id"),j.getString("instruction"),"",j.getJSONArray("gold"))
    }

    @Test fun firstModelOffArticleTotalsOnFixedReadOnlyMarketWhenOptedIn() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("betaModelOffArticleMarketReadOnly")=="true")
        require(args.getString("betaFrozenPanelMarketReadOnly")!="true" && args.getString("betaFrozenDeepSeek03MarketReadOnly")!="true")
        val entry=articleEntry()
        require(args.getString("betaFrozenPanelCase")==ARTICLE_ID && entry.id==ARTICLE_ID)
        verifyFrozenMarket(entry,"off",2)
    }

    private fun matchesArticleSource(entry: Entry, rows: List<com.example.beta.automation.ParsedItem>): Boolean =
        rows.size==2 && rows.map { norm(it.query) }==(0..1).map { norm(entry.gold.getJSONObject(it).getString("product")) } &&
            rows.map { it.quantity }==listOf(Quantity.Volume(1000), Quantity.Weight(1000))

    // Separate OFF-only preregistration. Don't infer the merchandise from the brand,
    // remove modifiers by prefix/substring matching, or grant this authority to another gold.
    private fun articleBrandVerdict(g: JSONObject,c: RecommendationCandidate,r: RequestedItem,primary: String): String {
        if (primary!="UNKNOWN") return primary
        if ((0..1).none { articleEntry().gold.getJSONObject(it).toString()==g.toString() }) return "UNKNOWN"
        val b=c.catalogueBrand ?: return "UNKNOWN"
        val q=c.catalogueQuantity ?: return "UNKNOWN"
        if (c.skuId.isNullOrBlank() || c.spinId.isBlank() || b.source!="search_variation" ||
            b.spinId!=c.spinId || b.skuId!=c.skuId || q.version!=1 || q.source!="search_variation" ||
            q.spinId!=c.spinId || q.skuId!=c.skuId || c.catalogueQuantityInvalid) return "UNKNOWN"
        if (!Regex("[A-Za-z]{2,28}(?:[ '-][A-Za-z]{2,28}){0,2}").matches(b.name)) return "UNKNOWN"
        val brand=norm(b.name)
        val subjects=(names(g.getJSONArray("aliases"))+norm(g.getString("product"))).toSet()
        val brandWords=brand.split(' ','-','\'').toSet()
        if (subjects.any { subject->subject.split(' ').any { it in brandWords } } ||
            brandWords.any { it in setOf("brand","with","for","no","not","without","from","plus","mix","free","unsweetened",
                "added","sugar","salt","organic","plain","pure","refined","light","premium","fortified","flavoured",
                "flavored","almond","coconut","sesame","nut","nuts","milk","hair","holder","refill","empty","packet","bottle") })
            return "UNKNOWN"
        val parts=c.label.split(" · ")
        if (parts.size !in 1..2 || parts.size==2 && parts[1]!=c.variant) return "UNKNOWN"
        val title=norm(parts[0]); val explicit="brand: $brand | "
        val marked=title.startsWith(explicit)
        val subject=when {
            marked->title.removePrefix(explicit)
            title.startsWith("$brand ")->title.removePrefix("$brand ")
            else->return "UNKNOWN"
        }
        if (subject !in subjects) return "UNKNOWN"
        // A bare brand-looking word might be an ingredient. Require a separate positive
        // declaration of this entire subject (not manufacturer name alone, not a size).
        val f=q.fields
        fun declared(s: String?)=s!=null && norm(s)==subject
        if (!marked && !declared(f.variantName) && !declared(f.quantityDescription)) return "UNKNOWN"
        // Only discard fields that have just been checked, never neighbouring clauses.
        // Still require a separate numerical seller field, cross-field consistency and
        // the original quantity/target/SKU checks from the primary oracle.
        val remaining=f.copy(variantName=f.variantName?.takeUnless(::declared),
            quantityDescription=f.quantityDescription?.takeUnless(::declared))
        val display=if(parts.size==2) "$subject · ${parts[1]}" else subject
        return rowProof(g,c.copy(label=display,catalogueQuantity=q.copy(fields=remaining)),r,articleMeasureAnnex=true)
    }

    @Test fun modelOffStructuredBrandSecondaryRequiresIndependentSubjectAndSkuOffline() {
        val g=articleEntry().gold.getJSONObject(0)
        val r=RequestedItem("spin",4,"synthetic","sku")
        fun make(head: String,brand: String="Suncrest",subject: String?=null,size: String="250 ml") =
            RecommendationCandidate("spin","$head · $size",size,skuId="sku",
                catalogueBrand=SwiggyMcpClient.CatalogueBrandEvidence(brand,"spin","sku","search_variation"),
                catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation","spin","sku",
                    CatalogueQuantityFields(variant=size,quantityDescription=subject)))
        fun grade(c: RecommendationCandidate,req: RequestedItem=r,gold: JSONObject=g) =
            articleBrandVerdict(gold,c,req,rowProof(gold,c,req,articleMeasureAnnex=true))
        val marked=make("Brand: Suncrest | Rice Bran Oil")
        val plain=make("Suncrest Rice Bran Oil",subject="Rice Bran Oil")
        for (c in listOf(marked,plain,make("Suncrest Rice Bran Cooking Oil",subject="Rice Bran Cooking Oil"))) {
            assertEquals("UNKNOWN",rowProof(g,c,r,articleMeasureAnnex=true))
            assertEquals("PROVEN",grade(c))
        }
        for (c in listOf(make("Suncrest Rice Bran Oil"), make("Rice Bran Oil with Suncrest"),
            make("Rice Bran Oil Suncrest",subject="Rice Bran Oil"),make("Suncrestville Rice Bran Oil",subject="Rice Bran Oil"),
            make("Suncrest Hair Serum",subject="Rice Bran Oil"),make("Suncrest Rice Bran Oil Hair Serum",subject="Rice Bran Oil"),
            make("Suncrest Rice Bran Oil",subject="Suncrest"), make("Suncrest Suncrest Rice Bran Oil",subject="Rice Bran Oil"),
            make("Almond Rice Bran Oil",brand="Almond",subject="Rice Bran Oil"),
            make("Rice Rice Bran Oil",brand="Rice",subject="Rice Bran Oil"),
            plain.copy(subtitle="Contains almond"),plain.copy(catalogueBrand=null),
            plain.copy(catalogueBrand=plain.catalogueBrand!!.copy(source="not_live")),
            plain.copy(catalogueBrand=plain.catalogueBrand!!.copy(spinId="other")),
            plain.copy(catalogueBrand=plain.catalogueBrand!!.copy(skuId="other")),
            plain.copy(catalogueQuantity=plain.catalogueQuantity!!.copy(skuId="other")),
            make("Brand: Suncrest | Rice Bran Oil",size="250 g"))) assertEquals("UNKNOWN",grade(c))
        assertEquals("WRONG",grade(plain,r.copy(quantity=2)))
        assertEquals("UNKNOWN",grade(plain,r.copy(skuId="other")))
        assertEquals("UNKNOWN",grade(plain,gold=JSONObject(g.toString()).put("required",JSONArray().put("Suncrest"))))
        assertEquals("WRONG",articleBrandVerdict(g,plain,r,"WRONG"))
    }

    @Test fun modelOffArticleTotalsAndSellerBindingOffline() {
        val e=articleEntry()
        val rows=prepareSwiggyMcpItems(e.instruction) { null }
        assertNull(swiggyMcpItemValidationMessage(e.instruction,rows))
        assertTrue(matchesArticleSource(e,rows))
        fun offer(i: Int, title: String, size: String, second: String?=null) = RecommendationCandidate(
            "off-spin-$i","$title · $size",size,skuId="off-sku-$i",catalogueQuantity=CatalogueQuantityEvidence(
                1,"search_variation","off-spin-$i","off-sku-$i",CatalogueQuantityFields(variant=size,packSize=second)))
        fun grade(i: Int,c: RecommendationCandidate,n: Int,reqSku: String?=c.skuId)=rowProof(e.gold.getJSONObject(i),c,
            RequestedItem(c.spinId,n,"synthetic",reqSku),articleMeasureAnnex=true)
        val good=listOf(offer(0,"Rice Bran Oil","250 ml"),offer(1,"Semolina","250 g"))
        val assessed=rows.mapIndexed { i,x->assessSwiggyIntentQuantity(x,SwiggyMcpClient.Recommendations(listOf(good[i]))) }
        val request=requireNotNull(SwiggyCartReviewRequest.build(assessed,good.indices.associateWith { good[it] },emptySet()))
        assertTrue(request.quantityProposals.isEmpty());assertEquals(2,request.requestedItems.size)
        for(i in good.indices) {
            val req=request.requestedItems.single { it.skuId==good[i].skuId && it.spinId==good[i].spinId }
            assertEquals(4,req.quantity)
            assertEquals("PROVEN",rowProof(e.gold.getJSONObject(i),good[i],req,articleMeasureAnnex=true))
            assertEquals("WRONG",grade(i,good[i],3))
            assertEquals("UNKNOWN",grade(i,good[i],4,"different"))
            assertEquals("UNKNOWN",grade(i,good[i].copy(catalogueQuantity=null),4))
            assertEquals("UNKNOWN",grade(i,good[i].copy(variant="500 g"),4))
        }
        assertEquals("UNKNOWN",grade(0,offer(0,"Rice Bran Oil","250 g"),4))
        assertEquals("UNKNOWN",grade(1,offer(1,"Semolina","250 ml"),4))
        assertEquals("WRONG",grade(0,offer(0,"Rice Bran Oil","500 ml"),4))
        assertEquals("UNKNOWN",grade(0,offer(0,"Rice Bran Oil Hair Serum","250 ml"),4))
        assertEquals("UNKNOWN",grade(1,offer(1,"Semolina","250 g","500 g"),4))
        assertEquals("UNKNOWN",grade(1,offer(1,"Semolina","250.00000000000001 g"),4))
    }

    @Test fun firstFrozenDeepSeek03OnFixedReadOnlyMarketWhenOptedIn() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("betaFrozenDeepSeek03MarketReadOnly") == "true")
        require(args.getString("betaFrozenPanelCase")=="ordinary_dev_n04_03")
        val entry=panel(DEEPSEEK03_DATA,DEEPSEEK03_SHA).single()
        require(entry.id=="ordinary_dev_n04_03" && entry.gold.length()==3)
        verifyFrozenMarket(entry,"deepseek",3)
    }

    @Test fun frozenDeepSeek03GoldBindsWeightPiecesAndBunchOffline() {
        val entry=panel(DEEPSEEK03_DATA,DEEPSEEK03_SHA).single()
        val draft=GroceryIntentResponse.parse(entry.wire,entry.instruction).draft
        assertEquals("ordinary_dev_n04_03",entry.id)
        assertEquals(listOf("Poha aadha kilo","do nimbu","ek gaddi dhaniya"),draft.items.map { it.sourceText })
        assertEquals(listOf("poha","nimbu","coriander leaves"),(0 until 3).map { entry.gold.getJSONObject(it).getString("product") })
        fun offer(name: String, amount: String, secondary: String?=null) =
            RecommendationCandidate("fresh","$name · $amount",amount,skuId="bound",
                catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation","fresh","bound",
                    CatalogueQuantityFields(packSize=amount,quantityDescription=secondary)))
        fun grade(index: Int, candidate: RecommendationCandidate, units: Int=1, gold: JSONObject=entry.gold.getJSONObject(index)) =
            rowProof(gold,candidate,RequestedItem("fresh",units,"synthetic","bound"),true)
        assertEquals("PROVEN",grade(0,offer("Flattened Rice","250 g"),2))
        assertEquals("WRONG",grade(0,offer("Poha","400 g")))
        assertEquals("UNKNOWN",grade(0,offer("Poha","500 ml")))
        assertEquals("UNKNOWN",grade(0,offer("Poha ready-to-eat mix","500 g")))
        assertEquals("PROVEN",grade(1,offer("Fresh Lime","1 pc"),2))
        assertEquals("PROVEN",grade(1,offer("Nimbu","2 pieces")))
        assertEquals("WRONG",grade(1,offer("Fresh Lemon","3 pcs")))
        assertEquals("UNKNOWN",grade(1,offer("Nimbu","2 pieces","3 pieces")))
        assertEquals("UNKNOWN",grade(1,offer("Nimbu","2 packs")))
        assertEquals("UNKNOWN",grade(1,offer("Nimbu","250 g")))
        assertEquals("UNKNOWN",grade(1,offer("Lemon juice","2 pieces")))
        assertEquals("UNKNOWN",grade(1,offer("Nimbu","2 pieces").copy(skuId="other")))
        assertEquals("PROVEN",grade(2,offer("Fresh Cilantro","1 bunch")))
        assertEquals("WRONG",grade(2,offer("Coriander leaves","2 bunches")))
        assertEquals("UNKNOWN",grade(2,offer("Coriander seed","1 bunch")))
        assertEquals("UNKNOWN",grade(2,offer("Coriander leaves","100 g")))
        assertEquals("UNKNOWN",grade(2,offer("Coriander leaves","1 bunch","1 pack")))
        assertEquals("UNKNOWN",grade(2,offer("Coriander leaves","1 bunch").copy(subtitle="2 bunches")))
        val dietary=JSONObject(entry.gold.getJSONObject(0).toString()).put("excluded",JSONArray().put("added sugar"))
        assertEquals("UNKNOWN",grade(0,offer("Poha","500 g"),gold=dietary))
    }

    private fun verifyFrozenMarket(entry: Entry,provider: String,maxRows: Int) {
        val args=InstrumentationRegistry.getArguments()
        require(!AppConfig.isLocalBackend && AppConfig.backendApiKey.isNotBlank() && args.getString("betaIntentBaseUrl")==null)
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val id=entry.id
        val annex=provider=="deepseek"
        val off=provider=="off"
        require(provider in setOf("gemini","deepseek","off") && (!off || id==ARTICLE_ID))
        require(!annex || id=="ordinary_dev_n04_03")
        val file=File(context.filesDir,if(off) "ordinary-model-off-$id-first.json"
            else if (annex) "ordinary-frozen-deepseek-$id-first.json" else "ordinary-frozen-$id-first.json")
        check(file.createNewFile()) { "Frozen first attempt already consumed; do not retry" }
        val log=mutableListOf<Pair<String,String>>()
        val result=JSONObject().put("caseId",id).put("intent",if(off) "model_off_article_no_inference" else "frozen_first_${provider}_v1").put("attempt",1)
            .put("goldRows",entry.gold.length()).put("provenRows",0).put("wrongRows",0)
            .put("wholeProven",false).put("releaseScore",false).put("marker","STARTED")
        if(off) result.put("secondaryBrandProtocolSha256",ARTICLE_BRAND_SHA).put("structuredBrandProvenRows",0)
            .put("structuredBrandAdditionalRows",0).put("structuredBrandWholeProven",false)
        fun persist() { file.writeText(result.put("requests",log.size)
            .put("recommendationNetworkDispatch",("POST" to REC) in log).toString()) }
        fun stage(label:String){result.put("lastStage",label);persist()}
        stage("PRESTATE")
        try {
            val draft=if(off) null else GroceryIntentResponse.parse(entry.wire,entry.instruction).draft
            val p=if(off) GroceryIntentPreparation(prepareSwiggyMcpItems(entry.instruction){null}, emptyList())
                else try { requireNotNull(draft).prepareForReview() } catch (_:IntentNeedsReviewException) { null }
            val route=if (p==null) GroceryIntentPreparationRoute.EDITOR else groceryIntentPreparationRoute(p.inputRepair!=null,true,
                p.recoverySnapshot!=null,p.unresolvedText.isNotEmpty(),p.inputRepair==null && swiggyMcpItemValidationMessage(if(off)entry.instruction else "",p.items)!=null,p.items.isEmpty())
            result.put("route",route.name).put("sourceRows",draft?.items?.size?:p?.items?.size?:0)
            if (p==null || route!=GroceryIntentPreparationRoute.DISCOVERY) { result.put("marker","ROUTED_NO_NETWORK"); return }
            if (off && !matchesArticleSource(entry,p.items)) { result.put("marker","ARTICLE_PARSE_MISMATCH_NO_NETWORK"); return }
            if (id.endsWith("_10")) { result.put("marker","LONG_ROUTE_CHANGED_REQUIRES_SEPARATE_PREREGISTRATION"); return }
            require(p.items.size == entry.gold.length() && p.items.size in 1..maxRows)
            val h=GroceryIntentCatalogReadOnlyTest()
            val allowed=setOf("GET" to STATUS,"GET" to ADDRESSES,"POST" to REC)
            val client=h.client(URL,log,90,allowed,3)
            val token=SwiggyInstallationIdentity.installationToken(context)
            stage("STATUS_REQUEST")
            val statusBody=h.requestJson(client,URL,token,"GET",STATUS)
            stage("STATUS_BYTES_PARSE")
            val status=SwiggyMcpClient.parseStatus(statusBody)
            stage("STATUS_READY_GUARD")
            check(status.state == SwiggyMcpClient.ConnectionState.READY) { "Swiggy is not ready" }
            stage("ADDRESSES_REQUEST")
            val addressBody=h.requestJson(client,URL,token,"GET",ADDRESSES)
            stage("ADDRESSES_BYTES_PARSE")
            val addresses=SwiggyMcpClient.parseAddressesResponse(addressBody)
            result.put("addressCount",addresses.addresses.size).put("cartAddressPresent",!addresses.currentCartAddressId.isNullOrBlank())
            stage("REMEMBERED_BIND")
            val address=resolveRememberedSwiggyAddress(context,addresses.addresses).address
            stage("CURRENT_CART_GUARD")
            assertRememberedAddressMatchesCurrentCart(addresses.currentCartAddressId,address.id)
            require(address.id.isNotBlank())
            stage("WIRE_CONSTRUCTION")
            val queries=p.items.map(::swiggyRecommendationQuery)
            val wire=SwiggyMcpClient.recommendationBatchWire(address.id,queries,p.items.map { it.strictMatchPhrase },p.items.map { it.ingredientProvenance })
            result.put("marker","CATALOGUE_ATTEMPT"); persist()
            val start=System.nanoTime()
            stage("RECOMMENDATION_REQUEST")
            val responseBody=h.requestJson(client,URL,token,"POST",REC,postWire=wire)
            stage("RECOMMENDATION_BYTES_PARSE")
            val rec=wire.parse(responseBody)
            stage("CATALOGUE_EVALUATION")
            result.put("catalogueMs",(System.nanoTime()-start)/1_000_000L)
            require(areSwiggyRecommendationsOrdered(rec,queries))
            require(log == listOf("GET" to STATUS,"GET" to ADDRESSES,"POST" to REC))
            val actual=p.items.mapIndexed { i,item -> assessSwiggyIntentQuantity(item,rec[i]) }
            val chosen=actual.mapIndexedNotNull { i,item ->
                val eligible=swiggyUsableCandidates(item,rec[i])
                eligible.takeIf { it.isNotEmpty() }?.let { i to swiggyDefaultSuggestion(item,it,rec[i].suggested?.takeIf { a -> eligible.any { e -> e.spinId==a.spinId && e.skuId==a.skuId } }) }
            }.toMap()
            val request=if (chosen.size==actual.size) SwiggyCartReviewRequest.build(actual,chosen,emptySet()) else null
            val selected=request?.requestedItems.orEmpty()
            val rows=JSONArray(); var proven=0; var wrong=0; var brandProven=0
            actual.indices.forEach { i ->
                val c=chosen[i]
                val bound=if (c!=null) selected.singleOrNull { it.spinId==c.spinId && it.skuId==c.skuId } else null
                // For a partial basket, independently check only a separately buildable exact preview
                // for that row. This never manufactures a whole-basket request or a success.
                val partial=if (bound==null && c!=null) SwiggyCartReviewRequest.build(listOf(actual[i]),mapOf(0 to c),emptySet())
                    ?.takeIf { it.quantityProposals.isEmpty() }?.requestedItems?.singleOrNull() else null
                val chosenUnits=bound ?: partial
                val verdict=if (chosenUnits==null || c==null) "UNKNOWN" else rowProof(entry.gold.getJSONObject(i),c,chosenUnits,annex,off)
                if(off && (verdict=="PROVEN" || c!=null && chosenUnits!=null && request?.quantityProposals?.isNotEmpty()!=true &&
                    articleBrandVerdict(entry.gold.getJSONObject(i),c,chosenUnits,verdict)=="PROVEN")) brandProven++
                val candidates = rec[i].candidates
                val holds = candidates.mapNotNull { candidate ->
                    (resolveSwiggyCartQuantity(actual[i], candidate) as? SwiggyCartQuantityResolution.Held)?.reason
                }
                rows.put(JSONObject().put("row",i+1).put("returned",candidates.size).put("picked",c!=null).put("gold",verdict)
                    .put("liveSkuLimitPresent", candidates.count { it.cataloguePurchaseLimit != null })
                    .put("identityEligible", candidates.count { isSwiggyCandidateAllowed(actual[i], it) })
                    .put("quantityHoldFamilies", JSONObject().apply {
                        holds.groupingBy(h::diagnosticQuantityHoldFamily).eachCount().forEach { (key, count) -> put(key, count) }
                    })
                    .put("quantityHeld", holds.size).put("limitExceeded", holds.count { it == "seller_limit_exceeded" })
                    .put("limitInvalid", holds.count { it == "seller_limit_invalid" }))
                if (verdict=="PROVEN") proven++ else if (verdict=="WRONG") wrong++
            }
            val bijection=chosen.size==actual.size && chosen.values.map { it.skuId }.distinct().size==actual.size &&
                chosen.values.map { it.spinId }.distinct().size==actual.size && selected.size==actual.size
            result.put("rows",rows).put("provenRows",proven).put("wrongRows",wrong).put("wholePreview",request!=null)
                .put("wholeProven",proven==entry.gold.length() && bijection && request!=null && request.quantityProposals.isEmpty())
                .put("marker","CATALOGUE_COMPLETED")
            if(off) result.put("structuredBrandProvenRows",brandProven).put("structuredBrandAdditionalRows",brandProven-proven)
                .put("structuredBrandWholeProven",brandProven==entry.gold.length() && bijection && request!=null && request.quantityProposals.isEmpty())
        } catch(e:Exception) {
            val code=Regex("Read-only intent catalogue HTTP ([0-9]{3})").find(e.message.orEmpty())?.groupValues?.get(1)
            result.put("marker","FAILED_NO_RETRY");if(code!=null) result.put("http",code.toInt())
            throw AssertionError("Fixed read-only first attempt failed; no retry; consult aggregate receipt.")
        } finally { persist() }
    }
    private companion object {
        const val ARTICLE_ID="nov04_off_article_ricebran_semolina_2"
        const val ARTICLE_BRAND_SHA="b402553609d012b9fb5dcedfb0f52abbc8bfbdee2502e1a8763d90807b335fc0"
        const val ARTICLE_SHA="abb95229f63f6e3f89044139ff6e2a7d6a2fc4ffadd6ff3ac5d55567a9079356"
        const val ARTICLE_PROTOCOL="""{"id":"nov04_off_article_ricebran_semolina_2","instruction":"A litre of rice bran oil and a kilo of semolina.","gold":[{"product":"rice bran oil","aliases":["rice bran cooking oil"],"quantity":1,"unit":"l","retailForm":null,"packValue":null,"packUnit":null,"required":[],"excluded":[]},{"product":"semolina","aliases":["wheat semolina","sooji","suji"],"quantity":1,"unit":"kg","retailForm":null,"packValue":null,"packUnit":null,"required":[],"excluded":[]}]}"""
        const val DEEPSEEK03_SHA="b4e356e3f5bffddf00584f2780dfee3a378fab9102f75d528c3b87a2d3ad3b6b"
        const val DEEPSEEK03_DATA="H4sIAAAAAAACCsVU224aMRD9lZWfAQGhNMkH9K1SX5oXQKuJPbCj9dobe0yDIv69s15uQVErKrV9AebMxefMhcVC+WDIQdiVBrelG8/K8Z0aqG++ggLAyGdN1g8K4wtHzXMqIIUC62IDxlAhfkc7KHQFFe1wJJlvSwVaY8toluqRQ8LBUpkAaxZTnNo7DqC53GKI5J2gS7UJXmPYDckxOh5uJ0slWQFfEgWMZcAt4Y9zOXJRfmk+pv8h2/wIMTZRqiyEm4MGc8FWCmbvSwLHxDtBx6NPF0CZHHGOrTc5sgVdl1uwqavgkrVH7BSYXGxR05q6zpzldW1arMTGV22TOdvRp6CxZHzlj1TmGg7RxFJbCFJXw6Eja7AR94NLRbkd15KmHwrSPjn+R5qOg7pNzGGQ13Im/13O9ar9VlZXpPEGbflL8YegXjxiGxHr4dpCrHphwTctP10c1PGQ7ode83iWoywIpndfu22fTKefR7P5g8Apwgb72yTXJi7Z1+hy0P1DF+ATv4fnM0HZM9gzOB3P7/Z7NVi8dWyMHKd6zGckfwnHmfQ3pLpui7PeiKtr/1M3kcNAMvA9B/R2QAayX3xozkg/kzyC00R6CyxBxCiGku6w6EVTBNIoT3VfhaC1+FeyTxc88wq+Izo90WwJc/pfZCp/cVVhsfFO3jlY1OA1S+0DgTMYJBa2kntJeHIinPf9VsLqOTldqRs5a7LyfvCSV0GA49YL8dVq9RO2lEyvXAYAAA=="
        const val URL="https://context-canary---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        const val STATUS="/swiggy/status"
        const val ADDRESSES="/swiggy/addresses"
        const val REC="/swiggy/recommendations/batch"
        // Fixed from the independently authored ordinary10 gold and the V1 replay payloads.
        // JSONArray entries are [caseId, original, originalSavedResponseJsonString, independentlyAuthoredGoldRows].
        const val SHA="26f75efaa3d0ca185449edc37b1aae13f36d369328c01a517d5ac75aa0dc9f9f"
        const val DATA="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"
    }
}
