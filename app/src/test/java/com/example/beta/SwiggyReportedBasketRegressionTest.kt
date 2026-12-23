package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Preference
import com.example.beta.automation.PreferenceSource
import com.example.beta.automation.Quantity
import org.junit.Assert.*
import org.junit.Test

/** Parsed text -> eligible catalogue fixture -> reviewed requested cart count. No MCP calls. */
class SwiggyReportedBasketRegressionTest {
    @Test fun physicalSearchAmountsDoNotRewriteTheParsedMerchandiseIdentity() {
        // Retrieval includes the requested physical amount; the owned product
        // noun must stay separate. Do not fix downstream holds by stripping it again.
        for ((source, noun, grams) in listOf(
            Triple("1 kg basmati rice", "basmati rice", 1000),
            Triple("500 g black tea", "black tea", 500),
            Triple("500 g white sugar", "white sugar", 500),
        )) {
            val row = prepareSwiggyMcpItems(source) { null }.single()
            assertEquals(source, Quantity.Weight(grams), row.quantity)
            assertEquals(source, noun, row.query)
            assertEquals(source, "$grams g $noun", swiggyCatalogueLookup(row).first)
            assertEquals(source, noun, row.query)
        }
    }

    @Test fun articleAndOneProduceTheSameSourceBoundSaleUnitNotAnInventedCount() {
        for ((form, product) in listOf("bottle" to "coconut oil", "tin" to "beans", "jar" to "jam")) {
            val source = "a $form of $product"
            fun row(text: String) = prepareSwiggyMcpItems(text) { null }.single()
            val actual = row(source)
            val explicit = row("one $form of $product")
            assertNull(source, swiggyMcpItemValidationMessage(source, listOf(actual)))
            assertEquals(Quantity.Count(1), actual.quantity)
            assertEquals(swiggyCatalogueLookup(explicit), swiggyCatalogueLookup(actual))
            val proof = requireNotNull(actual.validNamedRetailReceipt())
            assertEquals(source, proof.source)
            assertEquals("a", proof.count.atom)
            assertEquals(form, proof.packaging)
            assertNull(actual.copy(quantity = Quantity.Count(2)).validNamedRetailReceipt())
        }
        for (phrase in listOf("a bottle brush", "if needed a jar of jam", "a choice of two tins of beans",
            "half a bottle of oil", "not a bottle of oil", "a bottle of oil for 2 people")) {
            val rows = prepareSwiggyMcpItems(phrase) { null }
            assertTrue(phrase, rows.none { it.validNamedRetailReceipt() != null })
        }
    }

    /** Frozen before first attempt. Exposed synthetic stock; no calls, edits, substitutions or recovery.
     * Positive: exact three SKUs in source order, 1/2/1 units, 22,500 paise from rendered lines.
     * Negative changes only the middle SKU's printed unit rate; the other two lines must stay priced.
     * A sum of verified lines is NOT a displayed basket subtotal, payable quote or action. */
    @Test fun spentThreeStockedProductsRequireOrdinaryQuantitiesAndPrintedRates() {
        org.junit.Assume.assumeTrue(System.getenv("BETA_RUN_SPENT_THREE_STOCKED") == "1")
        val source = "one 500 g tub of plain yogurt, two 200 g boxes of khari biscuits, one 500 g bag of fresh okra"
        val items = prepareSwiggyMcpItems(source) { null }
        assertTrue("SOURCE rows=${items.size}", items.size == 3 && swiggyMcpItemValidationMessage(source,items) == null)
        val lookup = items.map(::swiggyCatalogueLookup)
        val queries = lookup.map { it.first }
        val fields = SwiggyMcpClient.recommendationBatchFields("synthetic-address", queries,
            lookup.map { it.second }, items.map { it.ingredientProvenance }, standardRestrictionWindow(items),
            standardPhysicalEvidence = standardMerchandiseEvidenceNeeded(items))
        val replies = constructiveBatchReplies(fields.body)
        assertEquals("PAIR_RESPONSE_COUNT", 2, replies.size)
        data class Reading(val sku: String?, val units: Int, val each: Long?, val rendered: Boolean)
        val stages = mutableListOf<String>()
        val results = replies.mapIndexed { arm, response ->
            val recs = SwiggyMcpClient.reconcileCatalogueVetoes(fields.parse(propertyFixtureJson(response)))
            assertTrue("RESPONSE_ORDER", recs.size == items.size && areSwiggyRecommendationsOrdered(recs,queries))
            val checked = items.mapIndexed { i,it -> assessSwiggyIntentQuantity(it,recs[i]) }
            val picks = mutableMapOf<Int,RecommendationCandidate>()
            val lines = checked.mapIndexed { i,item ->
                val rec = recs[i]
                val dec = swiggyEligibleDisplayOffers(item, rec, Int.MAX_VALUE)
                val offers = dec.map { it.offer }
                val sel = swiggyAutomaticPackChoice(item, offers, rec.suggested)
                if (sel != null) picks[i] = sel
                val holds = rec.candidates.map { swiggyCatalogueContentHold(item,it)?.name ?: "CONTENT_OK" }.groupingBy { it }.eachCount()
                stages += "arm=$arm row=$i stock=${rec.candidates.size} content=$holds usable=${offers.size} chosen=${sel != null} " +
                    "exact=${sel != null && resolveSwiggyCartQuantity(item,sel) is SwiggyCartQuantityResolution.Exact} " +
                    "priced=${sel != null && sel.catalogueUnitPrice?.belongsTo(sel) == true}"
                SwiggyPackReviewLine(i, swiggyDisplayItem(item), offers, sel, offers.size > 1,
                    dec.map { d -> swiggyIdentityListing(d.offer) + " — " + swiggyPackPriceLine(d.units,d.offer,swiggyOfferedPackMeasure(item,d.offer)) },
                    dec.map { it.units })
            }
            val screen = swiggyInlinePackReviewScreen(lines, { _,_ -> error("no taps") }, { error("no speech") }, { error("no actions") })
            assertTrue("NON_ACTIONABLE_PREVIEW", screen.primary == null && screen.blockedPrimaryLabel == "Add to cart")
            val request = SwiggyCartReviewRequest.build(checked,picks,emptySet())
            val wholeExact = request != null && request.quantityProposals.isEmpty() && request.requestedItems.size == 3
            val readings = checked.mapIndexed { i,item ->
                val c = picks[i] ?: return@mapIndexed null
                val n = (resolveSwiggyCartQuantity(item,c) as? SwiggyCartQuantityResolution.Exact)?.cartUnits ?: return@mapIndexed null
                val p = c.catalogueUnitPrice?.takeIf { it.belongsTo(c) }?.amountPaise
                val detail = screen.rows[i].detail.orEmpty()
                val rendered = if (p == null) detail.contains("Price not shown by shop") && "₹" !in detail
                    else detail.contains("${showSwiggyRupees(p)} each · ${showSwiggyRupees(p*n)} for $n")
                Reading(c.skuId,n,p,rendered)
            }
            val finalAgrees = wholeExact && request!!.requestedItems.map { it.skuId to it.quantity } ==
                readings.map { it?.let { r -> r.sku to r.units } }
            val verified = readings.filterNotNull().filter { it.rendered && it.each != null }
            val verifiedLineSum = verified.sumOf { requireNotNull(it.each) * it.units }
            stages += "arm=$arm exactWhole=$finalAgrees renderedQuotes=${verified.size} " +
                "subtotalShown=${"Verified item subtotal:" in screen.message}"
            Triple(readings, finalAgrees, verifiedLineSum)
        }
        val expected = listOf(Reading("S4628809",1,6800,true), Reading("S5280650",2,5450,true), Reading("S6611861",1,4800,true))
        val noRate = listOf(expected[0],expected[1].copy(each=null),expected[2])
        println("spent_standard_three " + stages.joinToString(" | "))
        assertTrue(stages.joinToString(" | "), results[0] == Triple(expected,true,22500L) &&
            results[1] == Triple(noRate,true,11600L))
    }

    private fun constructiveBatchReplies(body: Map<String,Any?>): List<JsonValue> {
        // Serialize the production request projection only; the seller adapter sees no expected output.
        fun json(v: Any?): String = when(v) {
            null -> "null"
            is String -> propertyFixtureJson(JsonValue.Str(v))
            is Boolean -> v.toString()
            is List<*> -> v.joinToString(",", "[", "]", transform=::json)
            is Map<*,*> -> v.entries.joinToString(",", "{", "}") { json(it.key as String) + ":" + json(it.value) }
            else -> error("unexpected Standard wire field")
        }
        val script = listOf("scripts","../scripts").map { java.io.File(it,"nov11_constructive_standard_rows_dev.py") }.first { it.isFile }.canonicalFile
        val venv = java.io.File(script.parentFile.parentFile.parentFile,"beta backend/.venv")
        val python = listOf("Scripts/python.exe","bin/python").map { java.io.File(venv,it) }.first { it.isFile }
        val proc = ProcessBuilder(python.path,"-B",script.path).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        return try {
            proc.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(json(body)) }
            val reply = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            check(proc.waitFor() == 0) { "synthetic batch failed" }
            (JsonParser(reply).parseStrict() as JsonValue.Arr).items
        } finally { if (proc.isAlive) proc.destroyForcibly() }
    }
    @Test fun ordinaryPhysicalRequestsCannotSumObjectSizesOrTreatPreparedYieldAsPackageContents() {
        fun sale(name: String, size: String, description: String? = null) = RecommendationCandidate(
            "spin-$name", "$name · $size", variant = size, skuId = name,
            catalogueQuantity = CatalogueQuantityEvidence(1,"search_variation","spin-$name",name,
                CatalogueQuantityFields(variantName = size, quantityDescription = description)),
            catalogueIngredients = sellerTitleFixture("spin-$name",name,name,size,detail = description))
        fun review(text: String, vararg offers: RecommendationCandidate): List<Int>? {
            val items = prepareSwiggyMcpItems(text) { null }
            if (swiggyMcpItemValidationMessage(text, items) != null) return null
            assertEquals(offers.size, items.size)
            val checked = items.mapIndexed { i, item -> assessSwiggyIntentQuantity(item,
                SwiggyMcpClient.Recommendations(listOf(offers[i]))) }
            // Force all picks through the same final constructor, even when the discovery UI would hold them.
            return SwiggyCartReviewRequest.build(checked, offers.indices.associateWith { offers[it] }, emptySet())
                ?.requestedItems?.map { it.quantity }
        }
        val jug = sale("Porcelain Jug", "1 l")
        val dal = sale("Chana Dal", "1 kg")
        val soup = sale("Soup Concentrate", "500 ml")
        assertNull(review("2 litre porcelain jug", jug))
        assertNull(review("2 litre porcelain jug and 2 kg chana dal", jug, dal))
        assertNull(review("one 2 litre porcelain jug", jug))
        assertNull(review("one porcelain jug of 2 litre capacity", jug))
        assertNull(review("1000 g stoneware bowl", sale("Stoneware Bowl", "500 g", "1 pack")))
        assertNull(review("500 ml of soup concentrate", sale("Soup Concentrate", "Yields 500 ml")))
        assertNull(review("500 ml of soup concentrate", sale("Soup Concentrate", "500 ml", "Yields 500 ml")))
        assertNull(review("500 ml of soup concentrate", soup.copy(subtitle = "Yields 500 ml")))
        assertNull(review("1 litre porcelain jug", jug)) // One physical total is not an explicit count of one jug.
        for ((name, amount, role) in listOf(Triple("Soup Concentrate", "500 ml", "Prepared yield after dilution"),
            Triple("Liquid Antacid", "5 ml", "Adult dose"), Triple("Effervescent Tablets", "1 g", "Active ingredient strength"))) {
            val text = "$amount of $name"
            assertNull("no established role: $name", review(text, sale(name,amount)))
            assertNull("copying a bare number supplies no role", review(text, sale(name,amount,amount)))
            assertNull(review(text, sale(name,amount,role)))
            assertNull(review(text, sale(name,amount).copy(subtitle=role)))
            val net = sale(name,amount,"Net quantity: $amount")
            assertEquals("sale amount explicitly stated: $name", listOf(1), review(text,net))
            assertNull("another field contradicts the alleged amount",review(text,net.copy(subtitle=role)))
            assertNull(review(text,net.copy(subtitle="Net volume is measured after adding water")))
            assertNull(review(text,net.copy(subtitle="Volume shown is for the prepared soup")))
            assertEquals(listOf(1),review(text,net.copy(subtitle="Keep refrigerated")))
        }
        for (note in listOf("Keep refrigerated", "Made in India", "Premium quality"))
            assertEquals(listOf(2),review("2 kg chana dal",sale("Chana Dal","1 kg",note)))
        assertNull(review("2 kg chana dal",sale("Chana Dal","1 kg","Made up to 1 kg")))
        assertNull(review("2 kg chana dal",sale("Chana Dal","1 kg","Contents volume 1 L")))
        for (name in listOf("Rice Cooker", "Oat Milk Jug", "Grocer's Dose", "Ceramic Apples"))
            assertNull(review("1 kg $name",sale(name,"500 g")))
        assertNull(review("1 kg rice",sale("Fresh Potatoes","500 g")))
        assertNull(review("1 kg sweet potatoes",sale("Potatoes","500 g")))
        val unknown = sale("Soup Concentrate","500 ml","Net weight: 500 ml")
        assertNull(review("500 ml of soup concentrate",unknown))
        assertEquals(listOf(2,2), review("2 litres apple juice and 2 kg chana dal", sale("Apple Juice", "1 l"), dal))
        assertEquals(listOf(2), review("2 milk", sale("Milk", "1 piece")))
        assertNull(review("2 kg chana dal", dal.copy(catalogueIngredients = null,merchandiseEvidenceRequested=true)))
        assertNull(review("2 kg chana dal", dal.copy(merchandiseEvidenceRequested=true,
            catalogueQuantity=dal.catalogueQuantity!!.copy(fields=CatalogueQuantityFields(quantityDescription="Keep refrigerated")))))
        val bareSubtitle = dal.copy(label="Chana Dal", variant=null, subtitle="1 kg", catalogueQuantity=null, catalogueIngredients=null)
        val ownedSubtitle = bareSubtitle.copy(merchandiseEvidenceRequested=true,
            catalogueQuantity=dal.catalogueQuantity!!.copy(fields=CatalogueQuantityFields(subTitle="1 kg")),
            catalogueIngredients=sellerTitleFixture(dal.spinId,requireNotNull(dal.skuId),"Chana Dal",detail="1 kg"))
        for (secondaryOnly in listOf(bareSubtitle,ownedSubtitle))
            for (order in listOf("1 kg chana dal","2 kg chana dal")) assertNull(review(order,secondaryOnly))
        assertNull(review("2 kg chana dal", dal.copy(catalogueIngredients =
            sellerTitleFixture(dal.spinId, "sibling", "Chana Dal", "1 kg"))))
    }

    private data class SizeSpec(val source: String, val noun: String, val size: String, val alternatives: List<String>)
    private val suffixSizes = listOf(
        SizeSpec("tomato puree 200 g pack","tomato puree","200 g",listOf("100 g","400 g")),
        SizeSpec("tomato puree, the 200 g pack, and one roll of kitchen foil","tomato puree","200 g",listOf("100 g","400 g")),
        SizeSpec("coconut water 250 ml pack","coconut water","250 ml",listOf("125 ml","500 ml")),
        SizeSpec("coconut water, the 250 ml pack, and one bar of soap","coconut water","250 ml",listOf("125 ml","500 ml")),
    )

    @Test fun suffixPackSizeMustBelongToTheOriginalMerchandiseOrRequireRestatement() {
        val silentlyLost = suffixSizes.filter { spec ->
            val rows = prepareSwiggyMcpItems(spec.source) { null }
            if (rows.isEmpty() || swiggyMcpItemValidationMessage(spec.source,rows)!=null) return@filter false
            val owner = rows.singleOrNull { it.rawText.contains(spec.noun) }
            owner==null || !owner.rawText.contains(spec.size) || rows.any { it!==owner && it.rawText.contains(spec.size) }
        }
        assertEquals("Size disappeared or moved to another row before a restatement hold",emptyList<String>(),silentlyLost.map { it.source })
    }

    private fun withNetSize(name: String, size: String): RecommendationCandidate {
        val sku = "$name-$size"; val spin = "spin-$sku"; val net = "Net quantity: $size"
        return RecommendationCandidate(spinId=spin,skuId=sku,label="$name · $size",variant=size,
            catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation",spin,sku,
                CatalogueQuantityFields(variantName=size,quantityDescription=net)),
            catalogueIngredients=sellerTitleFixture(spin,sku,name,size,detail=net))
    }

    private fun retainedSizeRequest(rows: List<ParsedItem>, index: Int, offer: RecommendationCandidate): List<Int> {
        val rec = SwiggyMcpClient.Recommendations(listOf(offer))
        val checked = rows.mapIndexed { i,row -> if (i==index) assessSwiggyIntentQuantity(row,rec) else row }
        // An explicit skip of the other rows must not silently change THIS row to an unconstrained single unit.
        return SwiggyCartReviewRequest.build(checked,mapOf(index to offer),checked.indices.filter { it!=index }.toSet())
            ?.requestedItems.orEmpty().map { it.quantity }
    }

    @Test fun suffixPackSizeNeverAllowsSmallerMultiplesOrLargerShelfEdition() {
        val leaks = mutableListOf<String>()
        for (spec in suffixSizes) {
            val rows = prepareSwiggyMcpItems(spec.source) { null }
            if (rows.isEmpty() || swiggyMcpItemValidationMessage(spec.source,rows)!=null) continue
            val i = rows.indexOfFirst { it.rawText.contains(spec.noun) }
            if (i<0) continue // No merchandise row can be selected.
            for (size in spec.alternatives) {
                val units = retainedSizeRequest(rows,i,withNetSize(spec.noun,size))
                if (units.isNotEmpty()) leaks += "${spec.source} => $size x $units"
            }
        }
        assertEquals("A user-specified pack size is not a flexible total or a default unit",emptyList<String>(),leaks)
    }

    @Test fun aWholeSellerNetAmountBelongsToOneOriginalMetricTarget() {
        val misses = mutableListOf<String>()
        for ((noun, size) in listOf(
            "tomato puree" to "200 g", "spinach puree" to "200 g", "apple puree" to "200 g",
            "mango pulp" to "200 g", "papaya pulp" to "200 g", "carrot pulp" to "200 g",
            "coconut water" to "250 ml", "rice" to "200 g")) {
            val rows = prepareSwiggyMcpItems("$size $noun") { null }
            val item = rows.single()
            val c = withNetSize(noun, size)
            val m = groceryPackMeasures(size).single()
            if (retainedSizeRequest(rows, 0, c) != listOf(1))
                misses += "$noun: ${swiggyCatalogueContentHold(item,c)}, ${resolveSwiggyCartQuantity(item,c)}, " +
                    "units=${swiggyMeasuredPackQuantity(item,c)} net=${c.hasExplicitNetMetric(m)} " +
                    "contents=${c.standardPhysicalContentsProven(item,m,1)}"
            for (bad in listOf(c.copy(skuId = "sibling"), c.copy(subtitle = "per serving"),
                    c.copy(catalogueQuantity = c.catalogueQuantity!!.copy(fields =
                        CatalogueQuantityFields(variantName = size, quantityDescription = "Capacity: $size"))))) {
                if (bad.hasExplicitNetMetric(m) || retainedSizeRequest(rows, 0, bad).isNotEmpty())
                    misses += "$noun unsafe: ${bad.subtitle} ${bad.skuId}"
            }
        }
        for (noun in listOf("kitchen scale", "apple slicer", "mango pulp maker", "papaya pulp dispenser")) {
            val rows = prepareSwiggyMcpItems("200 g $noun") { null }
            if (retainedSizeRequest(rows, 0, withNetSize(noun, "200 g")).isNotEmpty())
                misses += "object treated as contents: $noun"
        }
        assertTrue(misses.toString(), misses.isEmpty())
    }

    @Test fun independentlyOwnedMetricTargetCanStillReachOrdinaryReview() {
        for ((source,noun,size) in listOf(Triple("200 g tomato puree","tomato puree","200 g"),
                Triple("250 ml coconut water","coconut water","250 ml"),Triple("tomato puree and 200 g rice","rice","200 g"))) {
            val rows = prepareSwiggyMcpItems(source) { null }
            assertNull(source,swiggyMcpItemValidationMessage(source,rows))
            val i = rows.indexOfFirst { it.rawText=="$size $noun" }
            assertTrue(source,i>=0)
            assertEquals(source,if (size=="200 g") Quantity.Weight(200) else Quantity.Volume(250),rows[i].quantity)
            if (rows.size>1) assertEquals("Rice alone owns its measure",Quantity.Default,rows.first().quantity)
            assertEquals(source,listOf(1),retainedSizeRequest(rows,i,withNetSize(noun,size)))
        }
    }

    @Test fun standardMeasureWindowRequestsOnlySameSkuFieldsWithoutModelOrAuditedSourceAuthority() {
        fun projection(source: String): SwiggyMcpClient.RecommendationBatchFields {
            val items = prepareSwiggyMcpItems(source) { null }
            return SwiggyMcpClient.recommendationBatchFields("synthetic", items.map(::swiggyRecommendationQuery),
                items.map { it.strictMatchPhrase }, items.map { it.ingredientProvenance },
                standardPhysicalEvidence = standardMerchandiseEvidenceNeeded(items))
        }
        val measured = projection("2 kg chana dal")
        assertEquals(true, measured.body["includeMerchandiseEvidence"])
        assertTrue(measured.body.keys.all { it in setOf("addressId","queries","strictMatchPhrases","includeMerchandiseEvidence") })
        assertEquals(true, projection("two apples").body["includeMerchandiseEvidence"])
        assertFalse(projection("two notebooks").body.containsKey("includeMerchandiseEvidence"))
        assertTrue(runCatching { measured.parse("""{"results":[{"query":"2 kg chana dal","candidates":[]}]}""") }.isFailure)
        val absent = measured.parse("""{"merchandiseEvidenceVersion":1,"results":[{"query":"chana dal","candidates":[{"spinId":"spin","skuId":"sku","label":"Chana Dal 1 kg","variant":"1 kg"}]}]}""")
            .single().candidates.single()
        assertTrue(absent.merchandiseEvidenceRequested)
        val item = prepareSwiggyMcpItems("2 kg chana dal") { null }.single()
        val checked = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(absent)))
        assertNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to absent), emptySet()))
        assertFalse(swiggyIntentQuantityCandidateChecked(checked, absent.copy(merchandiseEvidenceRequested=false)))
    }

    @Test fun standardLookupOmitsOnlyTheOwnedSellingFormAndRetainsItsOriginalReceipt() {
        val specimens = listOf(
            Triple("one 500 g packet of spaghetti","spaghetti packet 500 g","spaghetti 500 g"),
            Triple("two tins of baked beans","baked beans tin","baked beans"),
            Triple("one 500 ml bottle of bottle brush cleaner","bottle brush cleaner bottle 500 ml","bottle brush cleaner 500 ml"),
        )
        for ((source,original,lookup) in specimens) {
            val item = prepareSwiggyMcpItems(source) { null }.single()
            val before = item.copy()
            val receipt = requireNotNull(item.validNamedRetailReceipt())
            assertEquals(source,lookup to lookup,swiggyCatalogueLookup(item))
            assertEquals(source,before,item)
            assertEquals(source,item.rawText)
            assertEquals(original,item.query)
            assertEquals(original,item.strictMatchPhrase)
            assertEquals(receipt,item.validNamedRetailReceipt())
            // A search spelling is not authority to erase the required physical container.
            assertNull(source,item.copy(query=lookup,strictMatchPhrase=lookup).validNamedRetailReceipt())
        }
    }

    @Test fun standardLookupFallsBackForLoosePreferredOrChangedAndNonstandardRows() {
        val named = prepareSwiggyMcpItems("two tins of baked beans") { null }.single()
        val interpreted = named.copy(intentQuantityProvenance=requireNotNull(named.intentQuantityProvenance).copy(
            origin=com.example.beta.automation.IntentQuantityOrigin.INTERPRETED))
        assertTrue(interpreted.hasAuditedIntent()) // an origin flag without an audited basket is not a receipt
        val preferred = prepareSwiggyMcpItems("loose coriander") { q ->
            Preference(q,"organic coriander",source=PreferenceSource.USER_OVERRIDE,confidence=1f)
        }.single()
        assertEquals("organic coriander",preferred.query)
        val rows = listOf("bottle brush cleaner","one pack of coffee","one sliced loaf","fresh basil without sugar")
            .map { source -> prepareSwiggyMcpItems(source) { null }.single() } +
            listOf(preferred,interpreted,named.copy(rawText="two tins of peas"),named.copy(quantity=Quantity.Count(3)),
                named.copy(strictMatchPhrase="tinned baked beans"),named.copy(avoidPhrases=listOf("chilli")))
        for (row in rows) {
            assertNull(row.rawText,row.validNamedRetailReceipt())
            assertEquals(row.rawText,swiggyRecommendationQuery(row) to row.strictMatchPhrase,swiggyCatalogueLookup(row))
        }
    }

    @Test fun standardLookupKeepsEvidenceAndIngredientOwnershipScopedToTheirWindow() {
        fun fields(source: String): Map<String,Any?> {
            val rows = prepareSwiggyMcpItems(source) { null }
            val wire = rows.map(::swiggyCatalogueLookup)
            return SwiggyMcpClient.recommendationBatchFields("synthetic",wire.map { it.first },wire.map { it.second },
                rows.map { it.ingredientProvenance },standardRestrictionWindow(rows),
                standardPhysicalEvidence=standardMerchandiseEvidenceNeeded(rows)).body
        }
        val plain = fields("milk and bread")
        assertEquals(listOf("milk","bread"),plain["queries"])
        assertFalse(plain.containsKey("includeMerchandiseEvidence"))
        assertFalse(plain.containsKey("ingredientPredicates"))
        assertEquals("A named-only batch needs real seller evidence too",true,
            fields("two tins of baked beans")["includeMerchandiseEvidence"])
        val mixed = fields("two tins of baked beans and tea without sugar")
        assertEquals(listOf("baked beans","tea without sugar"),mixed["queries"])
        assertEquals(true,mixed["includeMerchandiseEvidence"])
        assertEquals(listOf(emptyList(),listOf(IngredientPredicate(IngredientPredicateOperator.ABSENT,"sugar").toPayload())),
            mixed["ingredientPredicates"])
    }

    @Test fun standardProjectedLookupCannotAuthorizeWrongContainerFromTheReturnedShelf() {
        val item = prepareSwiggyMcpItems("one 500 g packet of spaghetti") { null }.single()
        val wire = swiggyCatalogueLookup(item)
        assertEquals("spaghetti 500 g" to "spaghetti 500 g",wire)
        val fields = SwiggyMcpClient.recommendationBatchFields("synthetic",listOf(wire.first),listOf(wire.second),
            listOf(item.ingredientProvenance),standardPhysicalEvidence=standardMerchandiseEvidenceNeeded(listOf(item)))
        // Genuine matching noun, same SKU on the named seller fields, and the exact requested size, but a jar.
        val id = """"spinId":"spin-jar","skuId":"sku-jar""""
        val owned = """"version":1,"source":"search_variation",$id"""
        val size = "1 jar; net weight 500 g"
        val raw = """{"merchandiseEvidenceVersion":1,"results":[{"query":"spaghetti 500 g","candidates":[{
            $id,"label":"Spaghetti · $size","variant":"$size",
            "catalogueQuantity":{$owned,"fields":{"variantName":"$size","quantityDescription":"1 jar"}},
            "catalogueIngredients":{$owned,"fields":{"title":"Spaghetti","variantName":"$size"}}
        }]}]}"""
        val shelf = fields.parse(raw).single()
        val jar = shelf.candidates.single()
        assertEquals("sku-jar",jar.skuId)
        assertTrue("fixture must have the current SKU's original seller title",jar.catalogueIngredients?.titlesFor(jar.spinId,jar.skuId)?.contains("Spaghetti")==true)
        val checked = assessSwiggyIntentQuantity(item,shelf)
        assertTrue(swiggyUsableCandidates(checked,shelf).isEmpty())
        assertNull("even a forced selection must honor the ORIGINAL packet",SwiggyCartReviewRequest.build(listOf(checked),mapOf(0 to jar),emptySet()))
    }

    @Test fun sharedLookupCannotExchangeOwnedContainersOrCountsBetweenOriginalRows() {
        verifySharedLookup("one tin of baked beans and two pouches of baked beans")
    }

    @Test fun indefiniteArticleAndExplicitPluralKeepTheirOwnSellerContainersAndCounts() {
        verifySharedLookup("a tin of baked beans and two pouches of baked beans")
    }

    private fun verifySharedLookup(source: String) {
        val rows = prepareSwiggyMcpItems(source) { null }
        assertEquals(listOf("baked beans tin","baked beans pouch"),rows.map { it.query })
        assertEquals(listOf(1,2),rows.map { (it.quantity as Quantity.Count).n })
        val lookups = rows.map(::swiggyCatalogueLookup)
        assertEquals(List(2) { "baked beans" to "baked beans" },lookups)
        fun card(id: String, description: String): String {
            val ids = """"spinId":"spin-$id","skuId":"sku-$id""""
            val owned = """"version":1,"source":"search_variation",$ids"""
            val label = "$description; net weight 300 g"
            return """{$ids,"label":"Baked Beans · $label","variant":"$label",
                "catalogueQuantity":{$owned,"fields":{"variantName":"$label","quantityDescription":"$description"}},
                "catalogueIngredients":{$owned,"fields":{"title":"Baked Beans","variantName":"$label"}}}"""
        }
        val cards = listOf(card("t","1 tin"),card("p","1 pouch"),card("n","1 pouch without tin"),card("c","1 tin opener"))
        val result = """{"query":"baked beans","candidates":[${cards.joinToString(",")}]}"""
        val fields = SwiggyMcpClient.recommendationBatchFields("synthetic",lookups.map { it.first },lookups.map { it.second },
            rows.map { it.ingredientProvenance },standardPhysicalEvidence=standardMerchandiseEvidenceNeeded(rows))
        val shelves = SwiggyMcpClient.reconcileCatalogueVetoes(fields.parse("""{"merchandiseEvidenceVersion":1,"results":[$result,$result]}"""))
        assertEquals(2,shelves.size)
        val checked = rows.mapIndexed { i,row -> assessSwiggyIntentQuantity(row,shelves[i]) }
        fun current(i: Int, sku: String) = shelves[i].candidates.single { it.skuId==sku }
        fun review(tin: String, pouch: String) = SwiggyCartReviewRequest.build(checked,
            mapOf(0 to current(0,tin),1 to current(1,pouch)),emptySet())
        assertEquals(listOf("sku-t" to 1,"sku-p" to 2),review("sku-t","sku-p")?.requestedItems?.map { it.skuId to it.quantity })
        assertNull("forced swapped offers",review("sku-p","sku-t"))
        assertNull("one SKU cannot satisfy both preserved rows",review("sku-t","sku-t"))
        assertNull("negated tin is not a tin",review("sku-n","sku-p"))
        assertNull("tin opener is not a tin",review("sku-c","sku-p"))
    }

    @Test fun firstIdentityFailureDistinguishesClaimSourceAndFinalMatcherWithoutChangingEligibility() {
        val item = ParsedItem("milk", "milk")
        val cases = mapOf(
            "Drink Without Milk" to SwiggyContentHold.IDENTITY_CLAIM_ONLY,
            "Empty Glass Bottle" to SwiggyContentHold.IDENTITY_SOURCE_RETAIL,
            "Steel Spanner" to SwiggyContentHold.IDENTITY_FINAL_MATCH,
        )
        for ((title, expected) in cases) {
            val offer = RecommendationCandidate("synthetic-spin", title, skuId = "synthetic-sku")
            val hold = swiggyCatalogueContentHold(item, offer)
            assertEquals(title, expected, hold)
            assertEquals("PRODUCT_IDENTITY", hold?.broadCategory)
            assertFalse(title, isSwiggyCandidateAllowed(item, offer))
        }
        // A candidate that would also fail final identity stops at the earlier pack check.
        val invalid = RecommendationCandidate("synthetic-spin", "Steel Spanner", skuId = "synthetic-sku",
            catalogueQuantityInvalid = true)
        assertEquals("PACK_EVIDENCE", swiggyCatalogueContentHold(item, invalid)?.broadCategory)
    }

    @Test fun contentHoldExplainsRejectedOffersWithoutChangingEligibility() {
        val item = prepareSwiggyMcpItems("two dark chocolates") { null }.single()
        val good = RecommendationCandidate("x", "Dark Chocolate · 100 g", variant = "100 g", skuId = "good")
        assertNull(swiggyCatalogueContentHold(item, good))
        assertTrue(isSwiggyCandidateAllowed(item, good))
        val badPack = good.copy(catalogueQuantityInvalid = true)
        assertEquals(SwiggyContentHold.PACK_EVIDENCE, swiggyCatalogueContentHold(item, badPack))
        assertFalse(isSwiggyCandidateAllowed(item, badPack))
        val wrongProduct = good.copy(label = "Dish Soap · 100 g")
        assertNotNull(swiggyCatalogueContentHold(item, wrongProduct))
        assertFalse(isSwiggyCandidateAllowed(item, wrongProduct))
    }

    @Test fun threeItemMixedRequestPreservesProductFormsAndFiveExactMilkPacks() {
        val text = "500 ml 5 milk tetta packs, dark chocolate, popcorn butter ready made"
        val items = prepareSwiggyMcpItems(text) { null }
        assertNull(swiggyMcpItemValidationMessage(text, items))
        assertEquals(3, items.size)
        val candidates = listOf(
            RecommendationCandidate("milk", "Amul Milk Tetra Pack · 500 ml"),
            RecommendationCandidate("chocolate", "Amul Dark Chocolate · 150 g"),
            RecommendationCandidate("popcorn", "Butter Popcorn Ready to Eat · 50 g"),
        )
        val assessed = items.zip(candidates).map { (item, candidate) ->
            assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(listOf(candidate)))
        }
        assessed.zip(candidates).forEachIndexed { index, (item, candidate) ->
            assertTrue(item.query, isSwiggyCandidateAllowed(item, candidate))
            if (index == 0) assertReviewedRetailProposal(item, candidate, 5)
            else assertTrue(swiggyCountResolutionDiagnostic(item, candidate), isSwiggyCandidateCountCompatible(item, candidate))
        }
        assertEquals(5, swiggyPreviewItemFromParsedItem(candidates[0], assessed[0]).quantity)
        assertFalse(isSwiggyCandidateAllowed(items[0], RecommendationCandidate("pouch", "Amul Milk Pouch · 500 ml")))
        assertFalse(isSwiggyCandidateAllowed(items[0], RecommendationCandidate("wrong-size", "Amul Milk Tetra Pack · 1 L")))
    }

    @Test fun conflictingPackRequestStopsBeforeProviderSearch() {
        val text = "500 ml 1 l 5 milk tetra packs"
        assertNotNull(swiggyMcpItemValidationMessage(text, prepareSwiggyMcpItems(text) { null }))
    }

    @Test fun dualFieldContainerIdentityAndMeasureMustBelongToTheSelectedSku() {
        fun candidate(spin: String, sku: String, title: String, size: String, containerDescription: String?,
                      evidenceSku: String = sku) = RecommendationCandidate(
            spinId = spin, skuId = sku, label = "$title · $size", variant = size,
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, evidenceSku,
                CatalogueQuantityFields(variantName = size, quantityDescription = containerDescription)),
        )

        fun check(source: String, offer: RecommendationCandidate, listedOnly: Boolean = false):
                Pair<SwiggyCartQuantityResolution, SwiggyCartReviewRequest?> {
            val item = prepareSwiggyMcpItems(source) { null }.single()
            val recommendations = SwiggyMcpClient.Recommendations(listOf(offer))
            val checked = assessSwiggyIntentQuantity(item, recommendations)
            assertEquals(source, if (listedOnly) listOf(offer) else emptyList(),
                swiggySaleUnitReviewOffers(checked, recommendations))
            val resolution = resolveSwiggyCartQuantity(checked, offer)
            val request = if (offer in swiggyUsableCandidates(checked, recommendations))
                SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to offer), emptySet()) else null
            return resolution to request
        }

        val milkSource = "one tetra pack of milk"
        val milkExact = candidate("milk-spin", "milk-sku", "Milk Tetra Pack", "500 ml", "1 tetra pack")
        val (milkResolution, milkReview) = check(milkSource, milkExact)
        assertEquals(SwiggyCartQuantityResolution.Exact(1), milkResolution)
        assertEquals("milk-sku" to 1, requireNotNull(milkReview).requestedItems.single().let { it.skuId to it.quantity })

        val milkSizeOnly = candidate("milk-size-only", "milk-size-only-sku", "Milk Tetra Pack", "500 ml", null)
        val milkHeld = check(milkSource, milkSizeOnly, listedOnly = true)
        assertTrue(milkHeld.first is SwiggyCartQuantityResolution.Held)
        assertNull(milkHeld.second)
        val twoAsked = check("two tetra packs of milk", milkSizeOnly)
        assertTrue(twoAsked.first is SwiggyCartQuantityResolution.Held)
        assertNull(twoAsked.second) // Never round two physical cartons down to one sale unit.

        val juiceSource = "one tetra pack of apple juice"
        val juiceExact = candidate("juice-spin", "juice-sku", "Apple Juice Tetra Pack", "500 ml", "1 tetra pack")
        val (juiceResolution, juiceReview) = check(juiceSource, juiceExact)
        assertEquals(SwiggyCartQuantityResolution.Exact(1), juiceResolution)
        assertEquals("juice-sku" to 1, requireNotNull(juiceReview).requestedItems.single().let { it.skuId to it.quantity })
        val juiceSizeOnly = candidate("juice-size-only", "juice-size-only-sku", "Apple Juice Tetra Pack", "500 ml", null)
        val juiceHeld = check(juiceSource, juiceSizeOnly, listedOnly = true)
        assertTrue(juiceHeld.first is SwiggyCartQuantityResolution.Held)
        assertNull(juiceHeld.second)

        val rejectedOffers = listOf(
            candidate("milk-two-tetra", "milk-two-tetra-sku", "Milk Tetra Pack", "500 ml", "2 tetra packs"),
            candidate("milk-bottle", "milk-bottle-sku", "Milk Tetra Pack", "500 ml", "1 bottle"),
            candidate("milk-pouch", "milk-pouch-sku", "Milk Pouch", "500 ml", null),
            candidate("storage", "storage-sku", "Milk Tetra Pack Storage Canister", "500 ml", null),
            candidate("no-form", "no-form-sku", "Milk", "500 ml", null),
            milkSizeOnly.copy(catalogueIngredients = sellerTitleFixture(milkSizeOnly.spinId, requireNotNull(milkSizeOnly.skuId),
                "Milk Tetra Pack", "2 x 500 ml")),
            milkSizeOnly.copy(catalogueIngredients = sellerTitleFixture(milkSizeOnly.spinId, requireNotNull(milkSizeOnly.skuId),
                "Milk Tetra Pack", "500 ml", detail = "1 bottle")),
            candidate("milk-count-in-title", "milk-count-in-title-sku", "1 Tetra Pack Milk", "500 ml", "1 tetra pack"),
            candidate("milk-stale-evidence", "milk-stale-sku", "Milk Tetra Pack", "500 ml", "1 tetra pack", "other-sku"),
        )
        rejectedOffers.forEach { offer ->
            val (resolution, request) = check(milkSource, offer)
            assertTrue("${offer.spinId}: $resolution", resolution is SwiggyCartQuantityResolution.Held)
            assertNull("${offer.spinId}", request)
        }
        val medicine = candidate("medicine", "medicine-sku", "Cough Medicine Bottle", "100 ml", null)
        val medicineHeld = check("one bottle of cough medicine", medicine)
        assertTrue(medicineHeld.first is SwiggyCartQuantityResolution.Held)
        assertNull(medicineHeld.second)

        val oilSource = "one bottle of sunflower oil"
        val bottleControl = candidate("oil-bottle", "oil-bottle-sku", "Sunflower Oil Bottle", "500 ml", "1 bottle")
        val (bottleResolution, bottleReview) = check(oilSource, bottleControl)
        assertEquals(SwiggyCartQuantityResolution.Exact(1), bottleResolution)
        assertEquals("oil-bottle-sku" to 1,
            requireNotNull(bottleReview).requestedItems.single().let { it.skuId to it.quantity })
    }

    // Fixed, already-exposed inputs; no real catalogue, price, preference or user data.
    private data class Good(val id: String, val title: String, val size: String, val units: Int,
                            val amount: Quantity, val decoys: List<String>, val sellerContainer: String? = null)

    private fun standardReview(id: String, instruction: String, expected: List<Good>, listedOnly: Set<String> = emptySet(),
                               lookup: (String) -> Preference? = { null }) {
        fun candidate(key: String, title: String, size: String, container: String? = null) = RecommendationCandidate(
            key, "$title · $size", skuId = "sku-$key", variant = size,
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", key, "sku-$key",
                CatalogueQuantityFields(variantName = size, quantityDescription = container)))
        val items = prepareSwiggyMcpItems(instruction, lookup)
        val errors = mutableListOf<String>()
        if (swiggyMcpItemValidationMessage(instruction, items) != null) errors += "preparation-held"
        if (items.size != expected.size) errors += "rows=${items.size}/${expected.size}"
        // Identify this fixed fixture's source rows independently of position, so a stray
        // greeting doesn't get reported as the tea row. Never feed this mapping to Beta.
        val sourceKinds = items.map { item ->
            expected.singleOrNull { gold ->
                val term = when (gold.id) { "drink" -> "7 up"; "sweet" -> "5 star"; else -> gold.id }
                item.rawText.contains(term, ignoreCase = true)
            }?.id
        }
        println("standard_exposed $id parsed=" + sourceKinds.zip(items).joinToString(",") { (kind, item) ->
            "${kind ?: "extra"}:${item.quantity}"
        })
        if (sourceKinds != expected.map { it.id }) errors += "source-rows-not-aligned"
        val selected = mutableMapOf<Int, RecommendationCandidate>()
        val listed = mutableMapOf<Int, RecommendationCandidate>()
        val checked = items.mapIndexed { index, item ->
            val gold = expected.find { it.id == sourceKinds[index] } ?: return@mapIndexed item
            val actual = candidate(gold.id, gold.title, gold.size, gold.sellerContainer)
            val alternatives = gold.decoys.mapIndexed { n, title -> candidate("${gold.id}-wrong$n", title, gold.size) } +
                if (gold.amount is Quantity.Weight) listOf(candidate("${gold.id}-nondivisor", gold.title, "330 g")) else emptyList()
            val offers = SwiggyMcpClient.Recommendations(listOf(actual) + alternatives)
            val assessed = assessSwiggyIntentQuantity(item, offers)
            val usable = swiggyUsableCandidates(assessed, offers)
            val leaked = alternatives.filter { it in usable }.map { it.spinId }
            val qty = resolveSwiggyCartQuantity(assessed, actual)
            if (gold.id in listedOnly) {
                assertEquals(gold.amount, item.quantity)
                assertEquals(listOf(actual), swiggySaleUnitReviewOffers(assessed, offers))
                assertNull(actual.catalogueUnitPrice) // Preserve the exposed, unpriced shelf.
                assertTrue(usable.isEmpty()) // Nor may a pouch or other decoy slip through.
                assertTrue(qty is SwiggyCartQuantityResolution.Held)
                assertNull(swiggyQuantityProposalBinding(index, assessed, actual))
                listed[index] = actual
                return@mapIndexed assessed
            }
            val units = when (qty) {
                is SwiggyCartQuantityResolution.Exact -> qty.cartUnits
                is SwiggyCartQuantityResolution.RetailProposal -> qty.cartUnits
                is SwiggyCartQuantityResolution.Held -> null
            }
            // An implicit single retail item and an explicit single both mean one.
            val amount = item.quantity == gold.amount || gold.amount == Quantity.Count(1) && item.quantity == Quantity.Default
            println("standard_exposed $id/${gold.id} amount=$amount viable=${actual in usable} units=$units " +
                "hold=${(qty as? SwiggyCartQuantityResolution.Held)?.reason} acceptedDecoys=$leaked")
            if (!amount || actual !in usable || units != gold.units || leaked.isNotEmpty()) errors += gold.id
            if (actual in usable) selected[index] = actual
            assessed
        }
        val review = if (errors.none { it == "preparation-held" } && items.size == expected.size)
            SwiggyCartReviewRequest.build(checked, selected, emptySet()) else null
        if (listedOnly.isNotEmpty()) {
            assertTrue("$id: $errors", errors.isEmpty())
            assertEquals(listedOnly, listed.keys.map { expected[it].id }.toSet())
            assertNull(review) // No default choice for the unconfirmed container.
            assertNull(SwiggyCartReviewRequest.build(checked, selected + listed, emptySet()))
            // If the shopper explicitly removes just that line, the other exact SKU/counts survive.
            val remaining = requireNotNull(SwiggyCartReviewRequest.build(checked, selected, listed.keys))
            assertEquals(expected.filterNot { it.id in listedOnly }.map { "sku-${it.id}" to it.units },
                remaining.requestedItems.map { it.skuId to it.quantity })
            return
        }
        val requested = review?.requestedItems?.map { it.skuId to it.quantity }
        val complete = requested == expected.map { "sku-${it.id}" to it.units }
        println("standard_exposed $id fullReview=$complete")
        if (!complete) errors += "incomplete-final-review"
        assertTrue("$id: $errors", errors.isEmpty())
    }

    @Test fun exposedStandardMilkChocolatePopcorn() = standardThreeItemReview(null)
    @Test fun exposedStandardMilkChocolatePopcornWithMerchantContainerProof() = standardThreeItemReview("1 tetra pack")

    private fun standardThreeItemReview(container: String?) = standardReview("three",
        "One tetra pack of milk, two dark chocolates and one packet of ready-made butter popcorn.", listOf(
            Good("milk", "Milk Tetra Pack", "500 ml", 1, Quantity.Count(1), listOf("Milk Pouch"), container),
            Good("chocolate", "Dark Chocolate", "100 g", 2, Quantity.Count(2), listOf("Milk Chocolate")),
            Good("popcorn", "Ready to Eat Butter Popcorn Packet", "50 g", 1, Quantity.Count(1),
                listOf("Butter Popcorn Microwave Kernels Packet", "Ready to Eat Caramel Popcorn Packet"))),
            listedOnly = if (container == null) setOf("milk") else emptySet())

    @Test fun exposedStandardHinglishTeaDal() = standardReview("hinglish",
        "Bhai, 500 g black tea aur 2 kg chana dal chahiye.", listOf(
            Good("tea", "Black Tea", "250 g", 2, Quantity.Weight(500), listOf("Green Tea")),
            Good("dal", "Chana Dal", "500 g", 4, Quantity.Weight(2000), listOf("Moong Dal"))))

    @Test fun spokenRequestFrameIsBoundedNotAnItemVocabulary() {
        for (greeting in listOf("Bhai", "Namaste ji", "Didi")) {
            for (suffix in listOf("chahiye.", "le aao!", "mangao।")) {
                assertEquals("500 g plain oats aur 2 kg whole wheat flour",
                    standardGroceryRequestBody("$greeting, 500 g plain oats aur 2 kg whole wheat flour $suffix"))
            }
        }
        for (text in listOf("Bhai, 500 g tea chahiye?", "Bhai, 500 g tea", "Namaste Tea, 2 packets",
            "Chahiye Masala", "if cheap, 500 g tea", "Bhai, 500 g tea nahi chahiye.",
            "Didi, 1 kg sugar mat mangao!")) assertEquals(text, standardGroceryRequestBody(text))
        assertEquals("Didi Tea, 2 packets", standardGroceryRequestBody("Didi Tea, 2 packets chahiye."))
        assertEquals("500 g tea without sugar", standardGroceryRequestBody("Bhai, 500 g tea without sugar chahiye."))
    }

    @Test fun detachedGreetingIsNotASkuWhetherThePurchasedCountWasTypedOrSpoken() {
        // Source diagnosis, not proof that the real product or its price is available.
        for (amount in listOf("2", "do", "two", "ek")) {
            val body = "$amount packets of flour aur ek bottle of oil"
            val source = "Didi, $body chahiye."
            assertEquals(source, body, standardGroceryRequestBody(source))
            for (closing in listOf("le aana.", "le aaiyega.", "mangwa dijiye.")) {
                assertEquals(body, standardGroceryRequestBody("Didi, $body $closing"))
            }
            assertTrue(source, prepareSwiggyMcpItems(source) { null }.none {
                it.rawText.trim().equals("Didi", ignoreCase=true)
            })
        }
        for (text in listOf("Didi Tea, do packets chahiye.", "Didi, do not get milk chahiye.",
            "Bhai, ek biscuit", "Bhai, do packets of flour nahi chahiye.", "Didi, two days later chahiye.",
            "Didi, do packets of flour agar sasta hai to le aana.", "Bhai, do packets sugar mat le aana.")) {
            assertTrue(text, standardGroceryRequestBody(text).startsWith(text.substringBefore(",") + ","))
        }
    }

    @Test fun originalNegationRejectsAnIndependentlySelectableSellerEdition() {
        for ((unwanted,size,source) in listOf(
            Triple("Milk","1 L","doodh nhi chahiye"),
            Triple("Milk","1 L","1 litre doodh na chahiye"),
            Triple("Sugar","1 kg","2 kg chawal, cheeni nai chahiye."),
            Triple("Sugar","1 kg","Bhai, 1 kg sugar nahi chahiye."),
        )) {
            val spin = "test-spin"; val sku = "test-sku"
            val offer = RecommendationCandidate(spin,"$unwanted · $size",skuId=sku,variant=size,
                catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation",spin,sku,CatalogueQuantityFields(variantName=size)),
                catalogueIngredients=sellerTitleFixture(spin,sku,unwanted,size),merchandiseEvidenceRequested=true,
                catalogueUnitPrice=SwiggyShelfUnitPrice(spin,sku,5000))
            val positiveText = if (unwanted == "Sugar") "one packet of sugar" else "$size $unwanted"
            val positive = prepareSwiggyMcpItems(positiveText) { null }.single()
            val offers = SwiggyMcpClient.Recommendations(listOf(offer), query=positive.query)
            val checked = assessSwiggyIntentQuantity(positive,offers)
            assertTrue("Positive seller control: $unwanted; query=${checked.query}; " +
                "identity=${swiggyCatalogueContentHold(checked,offer)}; quantity=${resolveSwiggyCartQuantity(checked,offer)}",
                offer in swiggyUsableCandidates(checked,offers))
            if (unwanted == "Sugar") assertTrue(resolveSwiggyCartQuantity(checked,offer) is SwiggyCartQuantityResolution.RetailProposal)
            val negated = prepareSwiggyMcpItems(source) { null }
            assertTrue(source, negated.all {
                offer !in swiggyUsableCandidates(assessSwiggyIntentQuantity(it,offers),offers)
            })
        }
    }

    private val originalNegativeSpeechCases = listOf("doodh nhi chahiye" to "Milk",
        "2 kg chawal, cheeni nai chahiye." to "Sugar", "1 litre doodh na chahiye" to "Milk",
        "Bhai, 1 kg sugar nahi chahiye." to "Sugar")

    private fun originalNegativeSpeechOffer(unwanted: String, size: String) =
        RecommendationCandidate("forbidden", "$unwanted · $size", skuId = "forbidden",
            variant = size, catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation",
                "forbidden", "forbidden", CatalogueQuantityFields(variantName = size)))

    @Test fun negativeSpeechCannotCreateAPositiveProductAndAmountKeepsItsOriginalSource() {
        // Retain the original control and test identity. Report all rejected positive
        // controls together, rather than letting the first one hide the others.
        val rejectedControls = originalNegativeSpeechCases.mapNotNull { (text, unwanted) ->
            val size = if (unwanted == "Milk") "1 L" else "1 kg"
            val forbidden = originalNegativeSpeechOffer(unwanted, size)
            val offers = SwiggyMcpClient.Recommendations(listOf(forbidden))
            val positive = prepareSwiggyMcpItems("$size $unwanted") { null }.single()
            text.takeIf { forbidden !in swiggyUsableCandidates(assessSwiggyIntentQuantity(positive, offers), offers) }
        }
        assertTrue("Positive control must be selectable: $rejectedControls", rejectedControls.isEmpty())
    }

    @Test fun originalNegativeSpeechScopesRejectMilkAndSugarIndependentlyOfLegacyPositiveControls() {
        val failures = buildList {
            for ((text, unwanted) in originalNegativeSpeechCases) {
                if (standardGroceryRequestBody(text) != text) add("source changed: $text")
                val size = if (unwanted == "Milk") "1 L" else "1 kg"
                val forbidden = originalNegativeSpeechOffer(unwanted, size)
                val offers = SwiggyMcpClient.Recommendations(listOf(forbidden))
                if (prepareSwiggyMcpItems(text) { null }.any {
                        forbidden in swiggyUsableCandidates(assessSwiggyIntentQuantity(it, offers), offers)
                    }) add("negated offer survived: $text")
            }
        }
        assertEquals(emptyList<String>(), failures)
        val text = "Bhaiya, 2 kg chawal chahiye."
        val row = prepareSwiggyMcpItems(text) { null }.single()
        assertEquals("2 kg chawal", row.rawText)
        assertEquals(8, text.indexOf(row.rawText))
        assertEquals(Quantity.Weight(2000), row.quantity)
    }

    @Test fun pricedSellerMilkAndSugarControlsStayEligibleWithoutLaunderingHinglishNegation() {
        data class Paired(val noun: String, val size: String, val positive: String, val negatives: List<String>)
        val paired = listOf(
            Paired("Milk", "1 L", "1 L Milk", listOf("doodh nhi chahiye", "1 litre doodh na chahiye")),
            Paired("Sugar", "1 kg", "one packet of sugar", listOf("2 kg chawal, cheeni nai chahiye.",
                "Bhai, 1 kg sugar nahi chahiye.")),
        )
        val failures = buildList {
            for (case in paired) {
                val spin = "bound-${case.noun}"; val sku = "$spin-sku"
                val offer = RecommendationCandidate(spin, "${case.noun} · ${case.size}", skuId = sku, variant = case.size,
                    catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku,
                        CatalogueQuantityFields(variantName = case.size)),
                    catalogueIngredients = sellerTitleFixture(spin, sku, case.noun, case.size),
                    merchandiseEvidenceRequested = true, catalogueUnitPrice = SwiggyShelfUnitPrice(spin, sku, 5000))
                val positive = prepareSwiggyMcpItems(case.positive) { null }.single()
                fun eligible(row: ParsedItem): List<SwiggyDisplayOffer> {
                    val shelf = SwiggyMcpClient.Recommendations(listOf(offer), query = swiggyCatalogueLookup(row).first)
                    return swiggyEligibleDisplayOffers(assessSwiggyIntentQuantity(row, shelf), shelf, Int.MAX_VALUE)
                }
                val selectable = eligible(positive).singleOrNull()
                if (selectable == null || selectable.offer !== offer || selectable.units != 1 || offer.catalogueUnitPrice?.belongsTo(offer) != true) {
                    add("positive cannot offer one priced current SKU: ${case.positive}")
                }
                for (negative in case.negatives) {
                    val rows = prepareSwiggyMcpItems(negative) { null }
                    if (rows.any { row -> eligible(row).any { it.offer.skuId == sku } }) add("negated SKU rendered: $negative")
                    // A whole-utterance hold is permitted. If the independent positive
                    // sibling is returned, it must not inherit the rejected row's scope.
                    if (negative.startsWith("2 kg chawal") && rows.any { row ->
                            row.rawText.contains("chawal", ignoreCase = true) && row.quantity != Quantity.Weight(2000)
                        }) add("positive sibling quantity changed: $negative")
                }
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test fun exposedStandardRiceSugar() = standardReview("rice-sugar",
        "Please get 1 kg basmati rice and 500 g white sugar.", listOf(
            Good("rice", "Basmati Rice", "500 g", 2, Quantity.Weight(1000), listOf("Sona Masoori Rice")),
            Good("sugar", "White Sugar", "250 g", 2, Quantity.Weight(500), listOf("Brown Sugar"))))

    @Test fun negotiatedStandardRiceSugarRequiresWholeReview() = verifiedStandardPhysicalShelf(
        "Please get 1 kg basmati rice and 500 g white sugar.", listOf(
            Good("rice","Basmati Rice","500 g",2,Quantity.Weight(1000),listOf("Sona Masoori Rice")),
            Good("sugar","White Sugar","250 g",2,Quantity.Weight(500),listOf("Brown Sugar"))))

    @Test fun negotiatedStandardHinglishTeaDalRequiresWholeReview() = verifiedStandardPhysicalShelf(
        "Bhai, 500 g black tea aur 2 kg chana dal chahiye.", listOf(
            Good("tea","Black Tea","250 g",2,Quantity.Weight(500),listOf("Green Tea")),
            Good("dal","Chana Dal","500 g",4,Quantity.Weight(2000),listOf("Moong Dal"))))

    private fun verifiedStandardPhysicalShelf(source:String, shelf:List<Good>) {
        val rows=prepareSwiggyMcpItems(source) { null }
        assertNull(swiggyMcpItemValidationMessage(source,rows))
        assertEquals(shelf.map { it.amount },rows.map { it.quantity })
        val lookups=rows.map(::swiggyCatalogueLookup)
        val queries=lookups.map { it.first }; val strict=lookups.map { it.second }
        assertEquals(shelf.map { "${(it.amount as Quantity.Weight).grams} g ${it.title.lowercase()}" },queries)
        val proofs=rows.map { it.ingredientProvenance }
        val window=standardRestrictionWindow(rows)
        val needs=standardMerchandiseEvidenceNeeded(rows)
        assertTrue(needs)
        // Android's framework serializer is a throwing stub on a stock Gradle JVM.
        // Always test the paired production fields+parser; require the actual serializer
        // when explicitly supplying Android JSON for a host-side wire verification.
        val wire=try {
            SwiggyMcpClient.recommendationBatchWire("synthetic",queries,strict,proofs,sourceItems=window,standardPhysicalEvidence=needs)
        } catch(e:RuntimeException) {
            if(!e.message.orEmpty().contains("org.json.JSONObject not mocked") || java.lang.Boolean.getBoolean("beta.requireAndroidJson")) throw e
            null
        }
        val parse=if(wire!=null) {
            assertEquals("/swiggy/recommendations/batch",wire.path)
            val body=(JsonParser(wire.body).parseStrict() as JsonValue.Obj).members
            assertEquals(JsonValue.Bool(true),body["includeMerchandiseEvidence"])
            assertEquals(JsonValue.Arr(queries.map(JsonValue::Str)),body["queries"])
            wire::parse
        } else {
            val fields=SwiggyMcpClient.recommendationBatchFields("synthetic",queries,strict,proofs,sourceItems=window,standardPhysicalEvidence=needs)
            assertEquals(true,fields.body["includeMerchandiseEvidence"])
            assertEquals(queries,fields.body["queries"])
            fields::parse
        }
        fun card(id:String,title:String,size:String,titleSku:String?=id,quantitySku:String?=id):String {
            val prefix=""""version":1,"source":"search_variation","spinId":"spin-$id""""
            val ownedTitle=titleSku?.let { ""","catalogueIngredients":{$prefix,"skuId":"$it","fields":{"displayName":"$title","variantName":"$size"}}""" }.orEmpty()
            val ownedSize=quantitySku?.let { ""","catalogueQuantity":{$prefix,"skuId":"$it","fields":{"variantName":"$size","packSize":"$size"}}""" }.orEmpty()
            return """{"spinId":"spin-$id","skuId":"$id","label":"$title","variant":"$size"$ownedTitle$ownedSize}"""
        }
        val response=shelf.zip(queries).map { (g,q) ->
            val cards=listOf(card(g.id,g.title,g.size),card("variety",g.decoys.single(),g.size),card("nondivisor",g.title,"330 g"),
                card("foreign-title",g.title,g.size,titleSku="other"),card("foreign-size",g.title,g.size,quantitySku="other"),
                card("no-title",g.title,g.size,titleSku=null),card("no-size",g.title,g.size,quantitySku=null))
            """{"query":"$q","candidates":[${cards.joinToString(",")}]}"""
        }
        val pages=parse("""{"merchandiseEvidenceVersion":1,"results":[${response.joinToString(",")}]}""")
        assertEquals(shelf.size,pages.size)
        val checked=rows.mapIndexed { i,r -> assessSwiggyIntentQuantity(r,pages[i]) }
        val chosen=mutableMapOf<Int,RecommendationCandidate>()
        val failures=mutableListOf<String>()
        for((i,g) in shelf.withIndex()) {
            val page=pages[i]; val row=checked[i]
            val c=page.candidates.single { it.skuId==g.id }
            assertTrue(c.merchandiseEvidenceRequested)
            assertEquals(listOf(g.title),c.catalogueIngredients?.titlesFor(c.spinId,c.skuId))
            assertEquals(g.size,c.catalogueQuantity?.fields?.packSize)
            val estimate=swiggyMeasuredPackQuantity(row,c)
            if(estimate!=g.units) failures+="${g.id}:divisor=$estimate expected=${g.units}"
            assertEquals("All adversarial witnesses must survive decoding for inspection",7,page.candidates.size)
            val usable=swiggyUsableCandidates(row,page)
            for(decoy in page.candidates.filter { it!=c }) {
                assertFalse("Decoy became selectable: ${g.id}/${decoy.skuId}",decoy in usable)
                assertNull("Decoy reached review: ${g.id}/${decoy.skuId}",
                    SwiggyCartReviewRequest.build(listOf(row),mapOf(0 to decoy),emptySet()))
            }
            val resolution=resolveSwiggyCartQuantity(row,c)
            if(resolution!=SwiggyCartQuantityResolution.Exact(g.units) || usable!=listOf(c))
                failures+="${g.id}:eligible=${c in usable} resolution=$resolution"
            if(c in usable) chosen[i]=c
        }
        val review=SwiggyCartReviewRequest.build(checked,chosen,emptySet())
        val actual=review?.requestedItems?.map { it.skuId to it.quantity }
        assertEquals("All positive rows must reach one complete review (wire=${wire!=null}): $failures",shelf.map { it.id to it.units },actual)
        assertTrue(failures.toString(),failures.isEmpty())
    }

    private fun branded(override: Boolean) = standardReview(if (override) "brand-preference" else "brand",
        "2 7 up, 5 star chocolate 2 packets, do 24 mantra atta", listOf(
            Good("drink", "7 Up", "250 ml", 2, Quantity.Count(2), listOf("Sprite")),
            Good("sweet", "5 Star Chocolate Packet", "40 g", 2, Quantity.Count(2), listOf("Silk Chocolate Packet")),
            Good("atta", "24 Mantra Atta", "1 kg", 2, Quantity.Count(2), listOf("Aashirvaad Atta")))) { query ->
        if (override && query.equals("24 mantra atta", true)) Preference(query, "aashirvaad atta",
            source = PreferenceSource.USER_OVERRIDE, confidence = 1f) else null
    }
    @Test fun exposedStandardExplicitBrand() = branded(false)
    @Test fun exposedStandardExplicitBrandWithConflictingSavedPreference() = branded(true)
}
