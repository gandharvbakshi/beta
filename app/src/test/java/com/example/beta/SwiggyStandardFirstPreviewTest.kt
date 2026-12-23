package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.IntentCartQuantityMode
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SwiggyStandardFirstPreviewTest {
    private val policy = SwiggyStandardFirstPreview

    @Test fun standaloneClosingIsNotAShoppingRowAndRetainsEveryOriginalItem() {
        for (body in listOf("Bananas and butter", "tea", "2 packets of biscuits and 3 packs of peanut butter",
            "2 packets of lactose-free biscuits, 3 packs of gluten-free peanut butter")) {
            val expected = prepareSwiggyMcpItems(body) { null }
            assertTrue(body, expected.isNotEmpty())
            for (ending in listOf(", thanks", "; thank you", ", shukriya", ", much appreciated", ", thanks for helping me")) {
                val source = body + ending
                val actual = prepareSwiggyMcpItems(source) { null }
                assertEquals(source, expected, actual)
                assertEquals(source, policy.canStartWithCatalogue(body, expected), policy.canStartWithCatalogue(source, actual))
            }
        }
    }

    @Test fun closingCannotHideMerchandiseConditionsOrLooseQuantities() {
        val body = "tea and bread"
        val ordinary = prepareSwiggyMcpItems(body) { null }
        for (suffix in listOf(", thank you cards", ", \"thank you\"", ", thanks, rice", ", shukriya rice", ", 2, thanks")) {
            assertNotEquals(suffix, ordinary, prepareSwiggyMcpItems(body + suffix) { null })
        }
        for ((source, rows) in listOf(
            "tea if fresh and bread, thanks" to listOf("tea if fresh", "bread", "thanks"),
            "tea and bread, without sugar, thanks" to listOf("tea", "bread", "thanks"),
            "tea and bread,, thanks" to listOf("tea", "bread", "thanks"),
            "tea and bread, \"thanks\"" to listOf("tea", "bread", "thanks"),
            "tea and bread, 2, thanks" to listOf("tea", "bread", "thanks"),
        )) assertFalse(source, hasTerminalGratitudeRow(source, rows))
    }
    @Test fun privatePricedShelfRequestsSameSellerFactsForIsolatedEditedAndMixedBatches() {
        fun wire(text: String, privateReview: Boolean): Map<String, Any?> {
            val rows = prepareSwiggyMcpItems(text) { null }
            require(rows.isNotEmpty() && swiggyMcpItemValidationMessage(text, rows) == null)
            val lookup = rows.map(::swiggyCatalogueLookup)
            return SwiggyMcpClient.recommendationBatchFields("synthetic-home",lookup.map { it.first },
                lookup.map { it.second }, rows.map { it.ingredientProvenance }, sourceItems = standardRestrictionWindow(rows),
                standardPhysicalEvidence = standardMerchandiseEvidenceNeeded(rows, privateReview)).body
        }
        for (source in listOf("2 packets of biscuits", "3 packs of peanut butter", "2 packets of biscuits and 3 packs of peanut butter")) {
            val ordinary = wire(source, false)
            assertNull(ordinary["includeMerchandiseEvidence"])
            assertEquals(ordinary + ("includeMerchandiseEvidence" to true), wire(source, true))
        }
        val mixed = "2 packets of biscuits and 3 jars of peanut butter"
        assertEquals(true, wire(mixed, false)["includeMerchandiseEvidence"])
        assertEquals(wire(mixed, false), wire(mixed, true))
        assertFalse(standardMerchandiseEvidenceNeeded(emptyList(), true))
    }
    @Test fun onlyExplicitConsistentPrivateSkuCanSupplyOneNamedNetUnit() {
        fun listing(net:String = "1 carton; net volume 250 ml", echo:String="250 ml",
                    edition:String="250 ml carton", extra:String=""): RecommendationCandidate {
            val wire = """{"source":"search_variation","version":1,"spinId":"sx","skuId":"kx","fields":{"displayName":"$edition","variantName":"$net","quantityDescription":"$echo"$extra}}"""
            return RecommendationCandidate("sx","Orange Juice · $edition",variant=net,skuId="kx",
                catalogueIngredients=requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(wire).parseStrict(),"sx","kx",emptySet())),
                catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation","sx","kx",CatalogueQuantityFields(
                    variantName=net,quantityDescription=echo)), catalogueUnitPrice=SwiggyShelfUnitPrice("sx","kx",4500L),
                catalogueSellerFact="sf1:"+"1".repeat(64), merchandiseEvidenceRequested=true)
        }
        val valid=listing()
        if (BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW && BuildConfig.DEBUG && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED)
            assertEquals(parseSingleOuterNetSize("1 carton; net volume 250 ml"), valid.privateListingNetSize())
        else assertNull(valid.privateListingNetSize())
        if (valid.privateListingNetSize() != null) {
            val packs = listing(net="1 pack; net volume 250 ml",edition="250 ml pack")
            val row = items("two 250 ml packs of orange juice",listOf(packs)).single()
            assertFalse("A product containing the words is not necessarily the requested product",
                isSwiggyCandidateAllowed(row, packs.copy(label="Orange Juice Face Mask · 250 ml pack")))
            assertFalse(isSwiggyCandidateAllowed(row, packs.copy(label="Storage Case for Orange Juice · 250 ml pack")))
            assertTrue("One priced pack with its own net volume satisfies a volume request",
                isSwiggyCandidateAllowed(row, packs))
            assertEquals(SwiggyCartQuantityResolution.Exact(2), resolveSwiggyCartQuantity(row, packs))
            val cartonRow = prepareSwiggyMcpItems("one 250 ml carton of orange juice") { null }.single()
            assertFalse(isSwiggyCandidateAllowed(cartonRow, valid.copy(label="Orange Juice Face Mask · 250 ml carton")))
        }
        for (bad in listOf(listing(net="2 cartons; net volume 250 ml"),listing(net="1 bottle; net volume 250 ml"),
            listing(net="1 carton; capacity 250 ml"),listing(net="1 carton; net volume 500 ml"),listing(edition="250 ml bottles"),
            listing(extra=",\"subTitle\":\"makes 500 ml\""),valid.copy(skuId="other"),valid.copy(catalogueSellerFact=null),
            valid.copy(merchandiseEvidenceRequested=false),valid.copy(catalogueUnitPrice=null),valid.copy(subtitle="filled with water"),
            valid.copy(label="Orange Juice · 250 ml")) ) assertNull(bad.privateListingNetSize())
    }
    private val positive = "Please get 500 g poha, 100 g black pepper and 250 ml dish soap."
    private fun fixture(id: String): String {
        val file = "scripts/fixtures/nov20_owned_metric_android_receipts.json"
        // The checked-in capture uses one compact original receipt per line. Don't reserialize it.
        val prefix = "{\"id\":\"$id\",\"receipt\":"
        return listOf(File(file), File("../$file")).first { it.isFile }.useLines { lines ->
            lines.map(String::trim).single { it.startsWith(prefix) }.removePrefix(prefix).removeSuffix(",").dropLast(1)
        }
    }
    private fun read(wire: String, source: String) = requireNotNull(SwiggyBasketReview.parse(wire, source,
        "synthetic-home", "deepseek", SwiggyBasketReview.SCOPED_CONTRACT))

    // Mutate only specified rows of the synthetic capture; preserve original spans, order and offer facts.
    private fun holdRows(wire: String, vararg indices: Int): String {
        val root = JsonParser(wire).parseStrict() as JsonValue.Obj
        val rows = (root.members.getValue("rows") as JsonValue.Arr).items.map { it as JsonValue.Obj }
        require(indices.isNotEmpty() && indices.all { it in rows.indices })
        val partial = rows.mapIndexed { i, row ->
            if (i !in indices) row else row.copy(members = row.members + mapOf(
                "selected" to JsonValue.Null, "choices" to JsonValue.Arr(emptyList()), "reason" to JsonValue.Str("held")))
        }
        val subtotal = partial.sumOf { row ->
            val selected = row.members.getValue("selected") as? JsonValue.Obj
            (selected?.members?.getValue("linePricePaise") as? JsonValue.Num)?.raw?.toLong() ?: 0L
        }
        return encode(root.copy(members = root.members + mapOf("rows" to JsonValue.Arr(partial),
            "complete" to JsonValue.Bool(false), "totalEstimatePaise" to JsonValue.Num(subtotal.toString()))))
    }

    private fun encode(v: JsonValue): String = when (v) {
        JsonValue.Null -> "null"
        is JsonValue.Bool -> v.value.toString()
        is JsonValue.Num -> v.raw
        is JsonValue.Str -> {
            require(v.value.none(Char::isISOControl)) // The fixture contains only single-line display text.
            "\"" + v.value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        }
        is JsonValue.Arr -> v.items.joinToString(",", "[", "]", transform = ::encode)
        is JsonValue.Obj -> v.members.entries.joinToString(",", "{", "}") { (k, child) -> "${encode(JsonValue.Str(k))}:${encode(child)}" }
    }
    private fun seller(name: String, sku: String, outer: String, variant: String, price: Long,
                       note: String? = null, spin: String = "s-$sku"): RecommendationCandidate {
        val echo = "1 $outer"
        val extra = note?.let { ",\"subTitle\":\"$it\"" }.orEmpty()
        val facts = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"displayName":"$name","variantName":"$variant","quantityDescription":"$echo"$extra}}"""
        return RecommendationCandidate(spin, "$name · $variant", variant = variant, subtitle = note, skuId = sku,
            catalogueQuantity = CatalogueQuantityEvidence(1,"search_variation",spin,sku,CatalogueQuantityFields(
                variantName = variant, quantityDescription = echo, subTitle = note)),
            catalogueIngredients = requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(facts).parseStrict(),spin,sku,emptySet())),
            catalogueUnitPrice = SwiggyShelfUnitPrice(spin,sku,price), merchandiseEvidenceRequested = true)
    }
    private val offers = listOf(seller("Poha","G1","bag","1 bag; net weight 500 g",4500),
        seller("Black Pepper","D1","pouch","1 pouch; net weight 100 g",5700),
        seller("Dish Soap","E1","bottle","1 bottle; net volume 250 ml",6100))
    private fun shelves(items: List<ParsedItem>, products: List<RecommendationCandidate> = offers) = items.zip(products).map { (item,c) ->
        Recommendations(listOf(c), suggested = c, query = swiggyCatalogueLookup(item).first)
    }
    private fun lines(items: List<ParsedItem>, shelf: List<Recommendations>) = items.indices.map { i ->
        val available = swiggyEligibleDisplayOffers(items[i],shelf[i],Int.MAX_VALUE)
        val choices = available.map { it.offer }
        SwiggyPackReviewLine(i,swiggyDisplayItem(items[i]),choices,swiggyAutomaticPackChoice(items[i],choices,shelf[i].suggested),
            choices.size > 1, choices.map { it.label },available.map { it.units })
    }
    private fun items(source: String, products: List<RecommendationCandidate> = offers): List<ParsedItem> {
        val parsed = prepareSwiggyMcpItems(source) { null }; val shelf = shelves(parsed,products)
        return parsed.mapIndexed { n,item -> assessSwiggyIntentQuantity(item,shelf[n]) }
    }

    @Test fun realThreeRowPricedCaptureCanOnlyBeAnImprovedReadOnlyPreview() {
        val i = items(positive); val s = shelves(i); val l = lines(i,s); val r = read(fixture("P07"),positive)
        assertEquals(3,l.size)
        for ((n,c) in offers.withIndex()) {
            assertEquals("row $n: ${i[n].query}", SwiggyCartQuantityResolution.Held("physical_contents_unproven"),resolveSwiggyCartQuantity(i[n],c))
            assertTrue("row $n: Standard identity",isSwiggyCandidateAllowed(i[n],c)); assertNull(swiggyIntentQuantityIssue(i[n],s[n]))
            assertNotNull("row $n: declared seller net",c.ownedOuterAndNetSize(requireDeclaredNet = true))
            assertTrue("row $n: source noun ${i[n].query}",c.catalogueIngredients!!.titlesFor(c.spinId,c.skuId)!!.all { it.equals(i[n].query,true) })
        }
        assertTrue(l.all { it.offers.isEmpty() }); assertTrue(policy.shouldRequest(i,s,l))
        assertTrue(policy.accepts(i,s,l,r)); assertFalse(r.actionAllowed); assertNull(SwiggyCartReviewRequest.buildServer(r))
        assertEquals(16300L,r.totalEstimatePaise)
    }

    @Test fun previouslySelectedSiblingMustKeepItsSkuPackUnitsAndPrice() {
        val source = positive.replace("100 g black pepper","black pepper")
        val wire = fixture("P07").replace("100 g black pepper","black pepper")
            .replace("_utf16\":41","_utf16\":35").replace("_utf16\":46","_utf16\":40").replace("_utf16\":62","_utf16\":56")
            .replace("\"converted\",\"quantityMode\":\"target\",\"skuId\":\"D1\"", "\"default_one\",\"quantityMode\":\"target\",\"skuId\":\"D1\"")
        val i = items(source); val s = shelves(i); val l = lines(i,s); val r = read(wire,source)
        assertEquals(offers[1],l[1].selected); assertTrue(policy.accepts(i,s,l,r))
        assertTrue("Keeping the exact pepper and pricing one new row improves the preview",
            policy.accepts(i,s,l,read(holdRows(wire,0),source)))
        assertFalse("Cannot drop the prior exact pepper even when two other rows improve",
            policy.accepts(i,s,l,read(holdRows(wire,1),source)))
        assertFalse("Keeping just the prior exact pepper is not an improvement",
            policy.accepts(i,s,l,read(holdRows(wire,0,2),source)))
        for (changed in listOf(
            wire.replace("\"D1\"","\"wrong-sku\""), wire.replace("s-D1","s-other"),
            wire.replace("1 pouch; net weight 100 g","1 pouch; net weight 200 g"),
            wire.replace("5700","5800").replace("16300","16400"),
            wire.replace("\"cartUnits\":1,\"linePricePaise\":5700", "\"cartUnits\":2,\"linePricePaise\":11400")
                .replace("default_one","stated").replace("16300","22000")
        )) assertFalse(policy.accepts(i,s,l,read(changed,source)))
        assertFalse(policy.shouldRequest(i,s,l.map { it.copy(selected = null,offers = emptyList(),optionLabels = emptyList(),quantities = emptyList()) }))
    }

    @Test fun partialDensePreviewKeepsTwoExactPricesAndExplicitlyHoldsOneRowWithoutCartAuthority() {
        val i = items(positive); val s = shelves(i); val l = lines(i,s)
        assertEquals(listOf(null,null,null),l.map { it.selected }); assertTrue(policy.shouldRequest(i,s,l))
        val wire = holdRows(fixture("P07"),0)
        val r = read(wire,positive)
        assertTrue(policy.accepts(i,s,l,r))
        assertTrue(policy.accepts(i,s,l,read(wire.replace("\"reason\":\"held\"","\"reason\":\"needs_clarification\""),positive)))
        assertTrue(r.coverageClear); assertFalse(r.complete); assertTrue(r.requiresAcknowledgement)
        assertFalse(r.actionAllowed); assertNull(SwiggyCartReviewRequest.buildServer(r))
        assertEquals(listOf(null,"D1","E1"),r.rows.map { it.selected?.skuId })
        assertEquals(listOf(null,5700L,6100L),r.rows.map { it.selected?.linePricePaise })
        assertEquals(11800L,r.totalEstimatePaise)
        assertEquals("Verified item subtotal: ₹118. Items still to review: 1.",swiggyScopedPreviewSubtotal(r))
        val held = r.rows.first()
        assertEquals("held",held.reason); assertTrue(held.choices.isEmpty()); assertTrue(held.requirements.isEmpty())
        val cards = swiggyServerBasketRows(r,null,null) {}
        assertEquals(listOf("500 g poha","Black Pepper","Dish Soap"),cards.map { it.title })
        assertEquals("Not added",cards.first().badge); assertEquals("Edit your list",cards.first().action?.label)
        assertTrue(cards.first().detail.orEmpty().contains("It will NOT be added."))
        assertTrue(cards[1].detail.orEmpty().contains("₹57 each · ₹57 for 1"))
        assertTrue(cards[2].detail.orEmpty().contains("₹61 each · ₹61 for 1"))
    }

    @Test fun unchangedUnpricedAlternativesRequirementOrScopedWordingCannotEnterPartialPreview() {
        val i = items(positive); val s = shelves(i); val l = lines(i,s)
        val full = fixture("P07"); val wire = holdRows(full,0)
        assertFalse(policy.accepts(i,s,l,read(holdRows(fixture("P07"),0,1,2),positive)))
        assertFalse(policy.accepts(i,s,l,read(wire.replace("5700","5800").replace("11800","11900"),positive)))
        assertFalse(policy.accepts(i,s,l,read(wire.replace("\"reason\":\"held\"","\"reason\":\"search_unavailable\""),positive)))
        val firstRow = ((JsonParser(full).parseStrict() as JsonValue.Obj).members.getValue("rows") as JsonValue.Arr).items.first() as JsonValue.Obj
        val offered = wire.replaceFirst("\"choices\":[]","\"choices\":${encode(firstRow.members.getValue("choices"))}")
        assertFalse(policy.accepts(i,s,l,read(offered,positive)))
        // The same two correct prices cannot waive an inline requirement on the otherwise held row.
        val requirement = """{"origin":"inline","elementId":null,"id":"r17:21","kind":"seller","source":{"start_utf16":17,"end_utf16":21,"text":"poha"},"ingredient_predicates":[]}"""
        val attached = wire.replaceFirst("\"requirements\":[]","\"requirements\":[$requirement]")
        assertFalse(policy.accepts(i,s,l,read(attached,positive)))
        val scoped = wire.replaceFirst("\"rowIds\":[]","\"rowIds\":[\"row0\"]")
        assertFalse(policy.accepts(i,s,l,read(scoped,positive)))
        // A basket-wide condition blocks *all* rows, even if the disclosure names only the first one.
        val condition = scoped.replaceFirst("\"disposition\":\"neutral\"","\"disposition\":\"condition\"")
        assertNull(SwiggyBasketReview.parse(condition,positive,"synthetic-home","deepseek",SwiggyBasketReview.SCOPED_CONTRACT))
    }

    @Test fun distinctHeldAndPricedRowsCannotShareEvenOneSellerIdInEitherOrder() {
        val full = fixture("P07")
        for (held in listOf(0,2)) {
            val r = read(holdRows(full,held),positive)
            assertNull(r.rows[held].selected)
            val priced = requireNotNull(r.rows[1].selected)
            for (aliasSpin in listOf(true,false)) {
                // The held shelf still proves its own noun, net size and price. Only one ID aliases the priced pepper.
                val sku = if (aliasSpin) requireNotNull(offers[held].skuId) else priced.skuId
                val spin = if (aliasSpin) priced.spinId else offers[held].spinId
                val alias = if (held == 0) seller("Poha",sku,"bag","1 bag; net weight 500 g",4500,spin = spin)
                    else seller("Dish Soap",sku,"bottle","1 bottle; net volume 250 ml",6100,spin = spin)
                val products = offers.mapIndexed { index, product -> if (index == held) alias else product }
                val i = items(positive,products); val s = shelves(i,products); val l = lines(i,s)
                assertTrue("Independent local row proofs still qualify for a preview",policy.shouldRequest(i,s,l))
                assertFalse("held row $held, shared ${if (aliasSpin) "spin" else "sku"}",policy.accepts(i,s,l,r))
            }
        }
    }

    @Test fun choicesEmptyShelfScopeAndChangedSlotCannotTriggerOrBorrowAReceipt() {
        val i = items(positive); val s = shelves(i); val l = lines(i,s); val r = read(fixture("P07"),positive)
        for (bad in listOf(l[0].copy(index = 1), l[0].copy(label = l[1].label), l[0].copy(needsChoice = true),
            l[0].copy(saleUnitOnly = true), l[0].copy(originalProductRequest = "verify pack")))
            assertFalse(policy.shouldRequest(i,s,listOf(bad)+l.drop(1)))
        for (bad in listOf(s[0].copy(candidates = emptyList()),s[0].copy(searchProductsUnavailable = true),
            s[0].copy(usualProductUnavailable = true),s[0].copy(candidates = listOf(offers[0].copy(catalogueUnitPrice = null)))))
            assertFalse(policy.shouldRequest(i,listOf(bad)+s.drop(1),l))
        for (changed in listOf(i[0].copy(unprovenIdentityScope = true),i[0].copy(cartQuantityMode = IntentCartQuantityMode.INCREMENT),
            i[0].copy(sourceLiteralExclusions = listOf("salt")),i[0].copy(rawText = "500 g of poha"),
            i[0].copy(quantity = Quantity.Weight(1000)))) assertFalse(policy.accepts(listOf(changed)+i.drop(1),s,l,r))
        assertFalse(policy.accepts(i.reversed(),s.reversed(),l.reversed(),r))
        assertFalse(policy.accepts(i,s.mapIndexed { n,v -> if (n == 0) v.copy(candidates = v.candidates + v.candidates) else v },l,r))
        val other = seller("Poha","another","bag","1 bag; net weight 500 g",4700)
        val alternative = listOf(s[0].copy(candidates = listOf(offers[0],other))) + s.drop(1)
        val both = prepareSwiggyMcpItems(positive) { null }.mapIndexed { n,item -> assessSwiggyIntentQuantity(item,alternative[n]) }
        assertFalse(policy.shouldRequest(both,alternative,lines(both,alternative)))
        assertFalse(policy.accepts(i,s.mapIndexed { n,v -> if (n == 0) v.copy(candidates = listOf(offers[0].copy(
            cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit("s-G1","G1",1)))) else v },l,r))
    }

    private fun emptyResultRow(
        warnings: String = "[]",
        query: String = swiggyCatalogueLookup(prepareSwiggyMcpItems(positive) { null }.first()).first,
    ): String = """{"query":${encode(JsonValue.Str(query))},"candidates":[],"suggested":null,"requiresConfirmation":true,"warnings":$warnings}"""

    private fun decodeEmptyResult(row: String, merchandise: Boolean = true, hasVersion: Boolean = true): Recommendations {
        val version = if (hasVersion) "\"merchandiseEvidenceVersion\":1," else ""
        return SwiggyMcpClient.parseRecommendationBatch(
            """{$version"results":[$row]}""", expectMerchandiseEvidence = merchandise,
        ).single()
    }

    private fun mixedWithCleanEmptyRow(
        empty: Recommendations = decodeEmptyResult(emptyResultRow()),
    ): Triple<List<ParsedItem>, List<Recommendations>, List<SwiggyPackReviewLine>> {
        val parsed = prepareSwiggyMcpItems(positive) { null }
        val shelf = listOf(empty) + shelves(parsed).drop(1)
        val checked = parsed.mapIndexed { index, item -> assessSwiggyIntentQuantity(item, shelf[index]) }
        assertEquals(parsed.map { it.rawText to it.query }, checked.map { it.rawText to it.query })
        return Triple(checked, shelf, lines(checked, shelf))
    }

    @Test fun cleanEmptyRowStaysHeldWhileIndependentPricedSiblingsCanImprovePreview() {
        val (items, shelf, lines) = mixedWithCleanEmptyRow()
        val empty = lines.first()
        val first = shelf.first()
        assertEquals(swiggyCatalogueLookup(items.first()).first, first.heldOnlySearchQuery)
        assertTrue(first.candidates.isEmpty() && first.requiresConfirmation)
        assertNull(first.suggested)
        assertEquals(items.indices.toList(), lines.map { it.index })
        assertEquals(swiggyDisplayItem(items.first()), empty.label)
        assertTrue(empty.offers.isEmpty() && empty.optionLabels.isEmpty() && empty.quantities.isEmpty())
        assertNull(empty.selected)
        assertFalse(empty.needsChoice)
        for (index in 1..2) {
            assertTrue("Sibling satisfies existing pending-offer admission",
                policy.shouldRequest(listOf(items[index]), listOf(shelf[index]), listOf(lines[index].copy(index = 0))))
        }
        assertTrue(policy.shouldRequest(items, shelf, lines))

        val wire = fixture("P07")
        val partial = read(holdRows(wire, 0), positive)
        assertTrue(policy.accepts(items, shelf, lines, partial))
        assertEquals(listOf(null, "D1", "E1"), partial.rows.map { it.selected?.skuId })
        assertEquals(listOf(null, 5700L, 6100L), partial.rows.map { it.selected?.linePricePaise })
        assertEquals(11800L, partial.totalEstimatePaise)
        assertEquals("Not added", swiggyServerBasketRows(partial, null, null) {}.first().badge)
        assertFalse(partial.actionAllowed)
        assertNull(SwiggyCartReviewRequest.buildServer(partial))
        assertFalse("Even an otherwise exact complete receipt cannot invent an offer for the empty row",
            policy.accepts(items, shelf, lines, read(wire, positive)))
        val order = listOf(0, 2, 1)
        val reorderedItems = order.map { items[it] }
        val reorderedShelf = order.map { shelf[it] }
        assertFalse("A pending sibling cannot move to a different source row",
            policy.accepts(reorderedItems, reorderedShelf, this.lines(reorderedItems, reorderedShelf), partial))
    }

    @Test fun privateEditionKeepsAnEmptySellerQualifiedRowHeldWhileVerifyingItsSibling() {
        val clauses = listOf("500 g organic poha", "100 g black pepper")
        val source = clauses.joinToString(" and ")
        val parsed = prepareSwiggyMcpItems(source) { null }
        val products = listOf(
            seller("Organic Poha", "G1", "bag", "1 bag; net weight 500 g", 4500), offers[1],
        )
        val nonempty = shelves(parsed, products)
        val empty = decodeEmptyResult(emptyResultRow(query = swiggyCatalogueLookup(parsed.first()).first))
        val shelf = listOf(empty) + nonempty.drop(1)
        val checked = parsed.zip(shelf).map { (item, rec) -> assessSwiggyIntentQuantity(item, rec) }
        val local = lines(checked, shelf)
        val qualifier = "organic"
        val start = source.indexOf(qualifier)
        val end = start + qualifier.length
        val requirement = """{"origin":"inline","elementId":null,"id":"r$start:$end","kind":"seller","source":{"start_utf16":$start,"end_utf16":$end,"text":"$qualifier"},"ingredient_predicates":[]}"""
        val wire = holdRows(scalarWire(source, clauses, products).replace("default_one", "converted"), 0)
        val gap = clauses.first().length
        val link = """{"id":"u0","kind":"uncovered","disposition":"neutral","rowIds":[],"source":{"start_utf16":$gap,"end_utf16":${gap + 5},"text":" and "}}"""
        val review = read(wire.replaceFirst("\"requirements\":[]", "\"requirements\":[$requirement]")
            .replace("\"disclosures\":[]", "\"disclosures\":[$link]"), source)

        assertNull(local.first().selected)
        assertTrue(policy.shouldRequest(checked, shelf, local, editionMetrics = true))
        assertTrue(policy.accepts(checked, shelf, local, review, editionMetrics = true))
        assertEquals(listOf(null, "D1"), review.rows.map { it.selected?.skuId })
        assertEquals(5700L, review.totalEstimatePaise)
        assertEquals("Not added", swiggyServerBasketRows(review, null, null) {}.first().badge)
        assertFalse(review.actionAllowed)
        assertFalse(policy.accepts(checked, shelf, local, review))

        val stocked = parsed.zip(nonempty).map { (item, rec) -> assessSwiggyIntentQuantity(item, rec) }
        assertFalse(policy.accepts(stocked, nonempty, lines(stocked, nonempty), review, editionMetrics = true))
        val selected = local.first().copy(selected = products.first())
        assertFalse(policy.accepts(checked, shelf, listOf(selected) + local.drop(1), review, editionMetrics = true))
    }

    @Test fun emptyRowIsNotItselfPendingAndMustHaveNoResidualChoiceOrOutage() {
        val (items, shelf, lines) = mixedWithCleanEmptyRow()
        val empty = shelf.first()
        val partial = read(holdRows(fixture("P07"), 0), positive)
        assertFalse(policy.shouldRequest(items.take(1), shelf.take(1), lines.take(1)))
        val parsed = prepareSwiggyMcpItems(positive) { null }
        val allEmpty = parsed.map { decodeEmptyResult(emptyResultRow(query = swiggyCatalogueLookup(it).first)) }
        val allChecked = parsed.zip(allEmpty).map { (item, rec) -> assessSwiggyIntentQuantity(item, rec) }
        assertFalse(policy.shouldRequest(allChecked, allEmpty, this.lines(allChecked, allEmpty)))
        val uncleanShelves = listOf(
            "stale suggested offer" to empty.copy(suggested = offers.first()),
            "confirmation cleared after decoding" to empty.copy(requiresConfirmation = false),
            "true confirmation without decoded evidence" to empty.copy(heldOnlySearchQuery = null),
            "upstream search unavailable" to empty.copy(searchProductsUnavailable = true),
        )
        for ((reason, rec) in uncleanShelves) {
            val changed = listOf(rec) + shelf.drop(1)
            assertFalse(reason, policy.shouldRequest(items, changed, lines))
            assertFalse(reason, policy.accepts(items, changed, lines, partial))
        }
        for (line in listOf(lines.first().copy(needsChoice = true),
            lines.first().copy(optionLabels = listOf("Residual choice")))) {
            assertFalse(policy.shouldRequest(items, shelf, listOf(line) + lines.drop(1)))
        }
        val claimed = holdRows(fixture("P07"), 0).replaceFirst("\"reason\":\"held\"",
            "\"namedMetricSku\":\"G1\",\"reason\":\"held\"")
        assertNull("A held row cannot carry a named metric sidecar",
            SwiggyBasketReview.parseNamedMetricFlight(claimed, positive, "synthetic-home", "deepseek"))
    }

    @Test fun unnegotiatedMalformedAndForeignEmptyRowsCannotAuthorizePreview() {
        val clean = emptyResultRow()
        val partial = read(holdRows(fixture("P07"), 0), positive)
        fun reject(label: String, rec: Recommendations) {
            val (items, shelf, lines) = mixedWithCleanEmptyRow(rec)
            assertFalse(label, policy.shouldRequest(items, shelf, lines))
            assertFalse(label, policy.accepts(items, shelf, lines, partial))
        }
        val legacy = decodeEmptyResult(clean, merchandise = false, hasVersion = false)
        assertTrue(legacy.requiresConfirmation)
        assertNull(legacy.heldOnlySearchQuery)
        reject("legacy result", legacy)
        val unhandshaken = decodeEmptyResult(clean, merchandise = false)
        assertNull(unhandshaken.heldOnlySearchQuery)
        reject("version field without negotiated merchandise evidence", unhandshaken)
        assertTrue(runCatching { decodeEmptyResult(clean, hasVersion = false) }.isFailure)
        for ((reason, wire) in listOf(
            "absent candidates" to clean.replace("\"candidates\":[],", ""),
            "wrong candidate list type" to clean.replace("\"candidates\":[]", "\"candidates\":{}"),
            "malformed candidate" to clean.replace("\"candidates\":[]", "\"candidates\":[{}]"),
            "non-null suggested" to clean.replace("\"suggested\":null", "\"suggested\":{}"),
            "missing confirmation" to clean.replace("\"requiresConfirmation\":true,", ""),
            "wrong confirmation type" to clean.replace("\"requiresConfirmation\":true", "\"requiresConfirmation\":\"true\""),
            "false confirmation" to clean.replace("\"requiresConfirmation\":true", "\"requiresConfirmation\":false"),
            "unknown warning" to emptyResultRow("""["unknown_warning"]"""),
            "outage warning" to emptyResultRow("""["search_products_unavailable"]"""),
            "duplicate candidate keys" to clean.replace("\"candidates\":[]", "\"candidates\":[],\"candidates\":[]"),
        )) {
            // A schema error is also fail closed. Tolerant decoding must not mint evidence.
            runCatching { decodeEmptyResult(wire) }.getOrNull()?.let { rec ->
                assertNull(reason, rec.heldOnlySearchQuery)
                reject(reason, rec)
            }
        }
        val foreign = decodeEmptyResult(emptyResultRow(query = "unrelated product"))
        assertEquals("unrelated product", foreign.heldOnlySearchQuery)
        reject("proof belongs to a different query", foreign)
    }

    @Test fun aFilteredEmptySearchCannotGainAnOfferButDoesNotDisqualifyOtherRows() {
        val empty = decodeEmptyResult(emptyResultRow("""["catalogue_match_unverified","search_query_broadened"]"""))
        val (items, filtered, lines) = mixedWithCleanEmptyRow(empty)
        assertTrue(empty.catalogueMatchUnverified && empty.requiresConfirmation)
        assertEquals(swiggyCatalogueLookup(items.first()).first, empty.heldOnlySearchQuery)
        val full = fixture("P07")
        assertTrue(policy.shouldRequest(items, filtered, lines))
        assertTrue(policy.accepts(items, filtered, lines, read(holdRows(full, 0), positive)))
        assertFalse(policy.accepts(items, filtered, lines, read(full, positive)))
        // An uncertain match with actual candidates has not been isolated as an empty slot.
        val disputed = filtered.mapIndexed { i, r -> if (i == 1) r.copy(catalogueMatchUnverified = true) else r }
        assertFalse(policy.shouldRequest(items, disputed, lines))
        assertFalse(policy.accepts(items, disputed, lines, read(holdRows(full, 0), positive)))
    }

    @Test fun conflictingSellerRoleCannotGetThroughEvenWithFabricatedCompleteModelAgreement() {
        // An untrustworthy positive model answer still has to agree with local seller facts.
        // A same-length alternate name keeps genuine source/disclosure boundaries intact.
        val source = positive.replace("poha","tool")
        val scale = seller("Tool","G1","bag","1 bag; net weight 500 g",4500,"Capacity 2 kg")
        val i = items(source,listOf(scale)+offers.drop(1))
        val s = shelves(i,listOf(scale)+offers.drop(1)); val l = lines(i,s)
        val r = read(fixture("P07").replace("poha","tool").replace("Poha","Tool"),source)
        assertTrue(r.complete); assertFalse(policy.shouldRequest(i,s,l)); assertFalse(policy.accepts(i,s,l,r))
        for (key in listOf("scale-only-net","mix-yield")) {
            val wire = fixture(key); val original = ((JsonParser(wire).parseStrict() as JsonValue.Obj).members["instruction"] as JsonValue.Str).value
            val partial = read(wire,original)
            assertFalse(partial.complete); assertEquals(11800L,partial.totalEstimatePaise)
            val control = if (key == "scale-only-net") seller("Kitchen Scale","scale-demo","box","1 box; net weight 500 g",4500)
                else seller("Mix","mix-demo","packet","1 packet; net weight 100 g",4500,"Yields 500 g when prepared")
            val controlItems = items(original,listOf(control)+offers.drop(1)); val controlShelf = shelves(controlItems,listOf(control)+offers.drop(1))
            assertFalse(policy.accepts(controlItems,controlShelf,lines(controlItems,controlShelf),partial))
        }
    }

    private fun scalarSeller(name: String = "Toned Milk", variant: String = "500 ml", sku: String = "milk",
                             secondary: String? = null, subtitle: String? = null): RecommendationCandidate {
        val spin = "s-$sku"
        val fields = listOfNotNull("displayName" to name, "variantName" to variant,
            secondary?.let { "packSize" to it }, subtitle?.let { "subTitle" to it })
        val raw = JsonValue.Obj(fields.associate { (key,value) -> key to JsonValue.Str(value) })
        val facts = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":${encode(raw)}}"""
        return RecommendationCandidate(spin, "$name · $variant", variant = variant, subtitle = subtitle, skuId = sku,
            catalogueQuantity = CatalogueQuantityEvidence(1,"search_variation",spin,sku,
                CatalogueQuantityFields(variantName = variant, packSize = secondary, subTitle = subtitle)),
            catalogueIngredients = requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(facts).parseStrict(),spin,sku,emptySet())),
            catalogueUnitPrice = SwiggyShelfUnitPrice(spin,sku,4500),
            cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(spin,sku,4), merchandiseEvidenceRequested = true)
    }

    // Locally constructed decoder input, not a provider response. Seller evidence is separate on the shelf.
    private fun scalarWire(source: String, clauses: List<String>, products: List<RecommendationCandidate>): String {
        var end = 0
        val rows = clauses.zip(products).mapIndexed { index, (clause, product) ->
            val start = source.indexOf(clause,end)
            require(start >= end)
            end = start + clause.length
            val variant = requireNotNull(product.variant)
            val name = product.label.removeSuffix(" · $variant")
            val basis = if (index == 0) "converted" else "default_one"
            val price = requireNotNull(product.catalogueUnitPrice).amountPaise
            val max = product.cataloguePurchaseLimit?.maxUnits ?: 20
            val choice = """{"cartUnits":1,"linePricePaise":$price,"maxUnits":$max,"name":"$name","previouslyBought":false,"quantityBasis":"$basis","quantityMode":"target","skuId":"${product.skuId}","spinId":"${product.spinId}","unitPricePaise":$price,"variant":"$variant"}"""
            """{"choices":[$choice],"id":"row$index","name":"$clause","reason":null,"requirements":[],"selected":$choice,"source":{"start_utf16":$start,"end_utf16":$end,"text":"$clause"}}"""
        }
        val subtotal = products.sumOf { requireNotNull(it.catalogueUnitPrice).amountPaise }
        return """{"actionAllowed":false,"addressId":"synthetic-home","complete":true,"contract_version":"swiggy-basket-review-v3","coverageClear":true,"disclosures":[],"expiresInSeconds":600,"instruction":"$source","provider":"deepseek","reviewId":"00000000-0000-0000-0000-000000000001","rows":[${rows.joinToString(",")}],"totalEstimatePaise":$subtotal,"warnings":[]}"""
    }

    @Test fun scalarMilkAndPaneerStayHeldLocallyButCanGainOneReadOnlyPricedUnit() {
        for ((source,product) in listOf("500 ml milk" to scalarSeller(),
            "200 g paneer" to scalarSeller("Fresh Paneer","200 g","paneer"))) {
            val products = listOf(product)
            val i = items(source,products); val s = shelves(i,products); val l = lines(i,s)
            assertEquals(source,SwiggyCartQuantityResolution.Held("physical_contents_unproven"),resolveSwiggyCartQuantity(i.single(),product))
            assertTrue(source,l.single().offers.isEmpty()); assertNull(l.single().selected)
            assertTrue(source,policy.shouldRequest(i,s,l))
            val wire = scalarWire(source,listOf(source),products)
            val review = read(wire,source)
            assertTrue(source,policy.accepts(i,s,l,review)); assertFalse(review.actionAllowed)
            assertNull(SwiggyCartReviewRequest.buildServer(review)); assertEquals(4500L,review.totalEstimatePaise)
            assertFalse(policy.accepts(i,s,l,read(wire.replace("converted","default_one"),source)))
            assertFalse(policy.accepts(i,s,l,read(wire.replace("4500","4600"),source)))
            assertFalse(policy.accepts(i,s,l,read(wire.replace("\"maxUnits\":4","\"maxUnits\":5"),source)))
            assertFalse(policy.accepts(i,s,l,read(wire.replace("\"skuId\":\"${product.skuId}\"","\"skuId\":\"different\""),source)))
        }
    }

    @Test fun scalarPreviewMustRetainPreviouslyExactSibling() {
        val clauses = listOf("500 ml milk","black pepper")
        val source = clauses.joinToString(", ")
        val products = listOf(scalarSeller(),offers[1])
        val i = items(source,products); val s = shelves(i,products); val l = lines(i,s)
        assertNull(l[0].selected); assertEquals(offers[1],l[1].selected)
        val wire = scalarWire(source,clauses,products)
        assertTrue(policy.shouldRequest(i,s,l)); assertTrue(policy.accepts(i,s,l,read(wire,source)))
        assertFalse(policy.accepts(i,s,l,read(holdRows(wire,0),source)))
        assertFalse(policy.accepts(i,s,l,read(holdRows(wire,1),source)))
    }

    private val supplementClauses = listOf("500 g poha", "do packet peanuts")
    private val supplementSource = supplementClauses.joinToString(", ")

    private fun packetProposalSeller(spin: String = "spin-nuts", sku: String = "nuts") =
        RecommendationCandidate(spin, "Peanuts", variant = "200 g", skuId = sku,
            catalogueUnitPrice = SwiggyShelfUnitPrice(spin, sku, 4300),
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku,
                CatalogueQuantityFields(variantName = "200 g")),
            catalogueIngredients = sellerTitleFixture(spin, sku, "Peanuts", "200 g"))

    private fun supplementFixture(packet: RecommendationCandidate = packetProposalSeller()):
        Triple<List<ParsedItem>, List<Recommendations>, List<SwiggyPackReviewLine>> {
        val products = listOf(offers.first(), packet)
        val checked = items(supplementSource, products)
        val shelf = shelves(checked, products)
        val resolution = resolveSwiggyCartQuantity(checked[1], packet)
        assertTrue("This control must be a genuine two-packet proposal: $resolution",
            (resolution as? SwiggyCartQuantityResolution.RetailProposal)?.cartUnits == 2)
        val projected = privateStandardReviewLines(checked, lines(checked, shelf))
        assertTrue(projected[0].offers.isEmpty())
        assertNull(projected[0].selected)
        assertSame(packet, projected[1].offers.single())
        assertEquals(listOf(2), projected[1].quantities)
        assertNull(projected[1].selected)
        assertTrue(projected[1].needsChoice)
        assertTrue(projected[1].optionLabels.single().startsWith("Yes, I want 2 pack"))
        return Triple(checked, shelf, projected)
    }

    @Test fun supplementAddsOnlyTheExactPricedSiblingWithoutConsumingThePacketChoice() {
        val (items, shelf, original) = supplementFixture()
        val wire = scalarWire(supplementSource, supplementClauses, listOf(offers.first(), packetProposalSeller()))
        val partial = read(holdRows(wire, 1), supplementSource)
        assertFalse(policy.shouldRequest(items, shelf, original))
        assertFalse(policy.accepts(items, shelf, original, partial))
        assertTrue(policy.canSupplement(items, shelf, original))
        val improved = requireNotNull(policy.supplement(items, shelf, original, partial))

        assertEquals(original.map { it.index to it.label }, improved.map { it.index to it.label })
        assertSame(original[1], improved[1])
        assertSame(original[1].offers.single(), improved[1].offers.single())
        assertNull(improved[1].selected)
        assertSame(offers.first(), improved[0].selected)
        assertEquals(listOf(1), improved[0].quantities)
        assertEquals(4500L, improved[0].selected?.catalogueUnitPrice?.amountPaise)
        val screen = swiggyInlinePackReviewScreen(improved, { _, _ -> error("No shopper choice made") },
            {}, {}, showPricedSubtotal = true)
        assertTrue(screen.message, screen.message.contains("₹45. Items still to review: 1."))
        assertTrue(screen.rows.first().detail.orEmpty().contains("₹45 each · ₹45 for 1"))
        assertFalse(screen.rows[1].inlinePackChoices.single().selected)
        assertNull(screen.primary)
        assertFalse(partial.actionAllowed)
        assertNull(SwiggyCartReviewRequest.buildServer(partial))
    }

    @Test fun supplementFreezesTwoLocalChoicesWhileAddingVerifiedPoha() {
        val clauses = listOf("500 g poha", "black pepper")
        val source = clauses.joinToString(", ")
        val first = offers[1]
        val second = seller("Black Pepper","D2","pouch","1 pouch; net weight 200 g", 9100)
        val products = listOf(offers.first(), first)
        val parsed = prepareSwiggyMcpItems(source) { null }
        val shelf = listOf(
            Recommendations(listOf(products[0]), suggested = products[0], query = swiggyCatalogueLookup(parsed[0]).first),
            Recommendations(listOf(first, second), suggested = first, query = swiggyCatalogueLookup(parsed[1]).first),
        )
        val checked = parsed.mapIndexed { n, item -> assessSwiggyIntentQuantity(item, shelf[n]) }
        val original = privateStandardReviewLines(checked, lines(checked, shelf))
        assertTrue(original[1].offers.all { resolveSwiggyCartQuantity(checked[1], it) is SwiggyCartQuantityResolution.Exact })
        assertEquals(listOf(1, 1), original[1].quantities)
        assertEquals(listOf(first, second), original[1].offers)
        assertNull(original[1].selected)
        assertTrue(original[1].needsChoice)

        val wire = scalarWire(source, clauses, products)
        val partial = read(holdRows(wire, 1), source)
        assertTrue(policy.canSupplement(checked, shelf, original))
        val improved = requireNotNull(policy.supplement(checked, shelf, original, partial))
        assertSame(original[1], improved[1])
        assertSame(first, improved[1].offers[0]); assertSame(second, improved[1].offers[1])
        assertNull(improved[1].selected)
        assertFalse(improved[1].offers.any { it == improved[0].selected })
        assertSame(offers.first(), improved[0].selected)
        assertEquals(4500L, improved[0].selected?.catalogueUnitPrice?.amountPaise)
        assertTrue(swiggyInlinePackReviewScreen(improved, { _, _ -> error("No shopper choice made") },
            {}, {}, showPricedSubtotal = true).message.contains("₹45. Items still to review: 1."))
        assertFalse(partial.actionAllowed)

        assertNull(policy.supplement(checked, shelf, original, read(wire, source)))
        for (forged in listOf(original[1].copy(offers=listOf(second, first)),
                original[1].copy(offers=listOf(first.copy(), second)), original[1].copy(quantities=listOf(1, 2)),
                original[1].copy(selected=second))) {
            assertNull(policy.supplement(checked, shelf, listOf(original[0], forged), partial))
        }
        assertNull(policy.supplement(checked.reversed(), shelf.reversed(), original.reversed(), partial))
        assertNull(policy.supplement(checked.mapIndexed { n, item -> if (n == 1) item.copy(quantity = Quantity.Count(3)) else item },
            shelf, original, partial))
    }

    @Test fun supplementRefusesAClaimOnTheReservedRowAndUnboundSiblingEvidence() {
        val (items, shelf, original) = supplementFixture()
        val wire = scalarWire(supplementSource, supplementClauses, listOf(offers.first(), packetProposalSeller()))
        val held = holdRows(wire, 1)
        val partial = read(held, supplementSource)
        assertTrue(policy.canSupplement(items, shelf, original))
        val modelChosePacket = wire.replace("\"cartUnits\":1,\"linePricePaise\":4300",
            "\"cartUnits\":2,\"linePricePaise\":8600").replace("\"default_one\"", "\"stated\"")
            .replace("\"totalEstimatePaise\":8800", "\"totalEstimatePaise\":13100")
        val claimed = read(modelChosePacket, supplementSource)
        assertEquals(2, claimed.rows[1].selected?.cartUnits)
        assertNull(policy.supplement(items, shelf, original, claimed))
        assertFalse(policy.accepts(items, shelf, original, claimed))
        val start = supplementSource.indexOf("poha")
        val requirement = """{"origin":"inline","elementId":null,"id":"r$start:${start + 4}","kind":"seller","source":{"start_utf16":$start,"end_utf16":${start + 4},"text":"poha"},"ingredient_predicates":[]}"""
        for (bad in listOf(held.replace("4500", "4600"), held.replace("\"name\":\"Poha\"", "\"name\":\"Another product\""),
            held.replaceFirst("\"requirements\":[]", "\"requirements\":[$requirement]"))) {
            assertNotEquals(held, bad)
            assertNull(policy.supplement(items, shelf, original, read(bad, supplementSource)))
        }
        for (packet in listOf(packetProposalSeller(spin = offers.first().spinId),
            packetProposalSeller(sku = requireNotNull(offers.first().skuId)))) {
            val (aliasedItems, aliasedShelf, aliasedLines) = supplementFixture(packet)
            assertNull("The held packet must not share a spin or SKU with the priced sibling",
                policy.supplement(aliasedItems, aliasedShelf, aliasedLines, partial))
        }
    }

    @Test fun scalarPreviewRejectsConflictingMerchandiseWithoutTrustingTheReadOnlyReceipt() {
        val source = "500 ml milk"
        val clean = scalarSeller()
        val invalid = listOf(
            "empty vessel" to scalarSeller("Milk Bottle"),
            "cross dimension" to scalarSeller(variant = "500 g"),
            "multipack" to scalarSeller(variant = "2 x 250 ml"),
            "wrong SKU quantity proof" to clean.copy(catalogueQuantity = clean.catalogueQuantity!!.copy(skuId = "other")),
            "wrong SKU title proof" to clean.copy(catalogueIngredients = scalarSeller(sku = "other").catalogueIngredients),
            "wrong SKU price" to clean.copy(catalogueUnitPrice = SwiggyShelfUnitPrice(clean.spinId,"other",4500)),
            "no price" to clean.copy(catalogueUnitPrice = null),
            "no cap" to clean.copy(cataloguePurchaseLimit = null),
            "wrong SKU cap" to clean.copy(cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(clean.spinId,"other",4)),
            "disagreeing secondary size" to scalarSeller(secondary = "250 ml"),
            "disagreeing subtitle" to scalarSeller(subtitle = "250 ml"),
            "nonfood title" to scalarSeller("Toned Milk Bath Wash"),
            "merchandise claim" to scalarSeller(subtitle = "Yields 500 ml when prepared"),
            "plant substitute" to scalarSeller("Oat Milk"),
            "derived product" to scalarSeller("Toned Milk Powder"),
            "unverified brand-like wording" to scalarSeller("Milk Magic Toned Milk"),
        )
        val review = read(scalarWire(source,listOf(source),listOf(clean)),source)
        for ((reason,product) in invalid) {
            val i = items(source,listOf(product)); val s = shelves(i,listOf(product)); val l = lines(i,s)
            assertFalse(reason,policy.shouldRequest(i,s,l)); assertFalse(reason,policy.accepts(i,s,l,review))
        }
        val i = items(source,listOf(clean)); val s = shelves(i,listOf(clean)); val l = lines(i,s)
        val alternative = scalarSeller("Full Cream Milk",sku = "other")
        for (offered in listOf(listOf(alternative),listOf(clean,alternative))) {
            val changed = listOf(s.single().copy(candidates = offered, suggested = offered.first()))
            assertFalse(policy.accepts(i,changed,lines(i,changed),review))
            if (offered.size > 1) assertFalse(policy.shouldRequest(i,changed,lines(i,changed)))
        }
    }

    @Test fun scalarPreviewCannotDiscardDietaryQualifiedOrNegatedSourceWording() {
        val product = scalarSeller()
        for (source in listOf("500 ml lactose-free milk","500 ml fresh milk","500 ml milk without sugar","500 ml milk, not toned")) {
            val i = prepareSwiggyMcpItems(source) { null }
            val s = shelves(i,listOf(product))
            assertFalse(source,i.size == s.size && policy.shouldRequest(i,s,lines(i,s)))
        }
    }

    @Test fun askingAboutAnUnresolvedEditionDoesNotAuthorizeDisplayingIt() {
        val source = "500 g sugar"
        val offered = scalarSeller("White Sugar", "500 g", "sugar-500")
        val rows = items(source,listOf(offered)); val shelf = shelves(rows,listOf(offered)); val lines = lines(rows,shelf)
        val ordinary = scalarWire(source,listOf(source),listOf(offered))
        val wire = ordinary.replace("\"reason\":null", "\"namedMetricSku\":\"sugar-500\",\"reason\":null")
        assertNotEquals(ordinary,wire)
        assertFalse(policy.shouldRequest(rows,shelf,lines))
        assertTrue(policy.shouldRequest(rows,shelf,lines,namedMetrics = true))
        assertFalse(policy.accepts(rows,shelf,lines,read(ordinary,source),namedMetrics = true))
        val named = requireNotNull(SwiggyBasketReview.parseNamedMetricFlight(wire,source,"synthetic-home","deepseek"))
        assertFalse(policy.accepts(rows,shelf,lines,named))
        assertTrue(policy.accepts(rows,shelf,lines,named,namedMetrics = true))
        assertFalse(named.actionAllowed)
        for (modified in listOf(scalarSeller("White Sugar Storage Container","500 g","sugar-500"),
                scalarSeller("White Sugar","750 g","sugar-500"), scalarSeller("White Sugar","500 g","different"))) {
            val changed = shelves(rows,listOf(modified))
            assertFalse(policy.accepts(rows,changed,lines(rows,changed),named,namedMetrics = true))
        }
    }

    private val editionSource = "1 litre sunflower oil and 500 g moong dal"
    private fun edition(parent: String, sku: String, display: String, size: String, price: Long,
                        fact: String? = "sf1:" + "1".repeat(64), sellerSubtitle: String? = null): RecommendationCandidate {
        val spin = "edition-$sku"
        val quantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku,
            CatalogueQuantityFields(quantityDescription = size))
        val subtitleField = sellerSubtitle?.let { ",\"subTitle\":\"$it\"" }.orEmpty()
        val ingredientWire = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"displayName":"$display","quantityDescription":"$size"$subtitleField}}"""
        return RecommendationCandidate(spin, "$parent · $display", variant = size, skuId = sku,
            catalogueQuantity = quantity,
            catalogueIngredients = requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(ingredientWire).parseStrict(), spin, sku, emptySet())),
            catalogueUnitPrice = SwiggyShelfUnitPrice(spin, sku, price),
            cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(spin, sku, 4),
            catalogueSellerFact = fact, merchandiseEvidenceRequested = true)
    }

    private fun netListing(parent: String, sku: String, child: String, net: String, variant: String = net,
                           price: Long = 4500, fact: String? = "sf1:" + "c".repeat(64),
                           sellerSubtitle: String? = null, packSize: String? = null): RecommendationCandidate {
        val spin = "net-$sku"
        val extra = buildString {
            if (variant != child) append(""","variantName":"$variant"""")
            if (packSize != null) append(""","packSize":"$packSize"""")
            if (sellerSubtitle != null) append(""","subTitle":"$sellerSubtitle"""")
        }
        val ingredientWire = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"displayName":"$child","quantityDescription":"$net"$extra}}"""
        return RecommendationCandidate(spin, "$parent · $variant", variant = variant, subtitle = sellerSubtitle, skuId = sku,
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku, CatalogueQuantityFields(
                variantName = variant.takeIf { it != child }, packSize = packSize, quantityDescription = net,
                subTitle = sellerSubtitle)),
            catalogueIngredients = requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(ingredientWire).parseStrict(), spin, sku, emptySet())),
            catalogueUnitPrice = SwiggyShelfUnitPrice(spin, sku, price),
            cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(spin, sku, 4),
            catalogueSellerFact = fact, merchandiseEvidenceRequested = true)
    }

    @Test fun privateEditionPreviewRequiresBothLocalSkuOwnedMerchandiseAndEditionProofs() {
        val source = editionSource
        val oil = edition("Example Refined Sunflower Oil", "oil-1l", "1 L bottle", "1 L", 6300)
        val dal = edition("Example Moong Dal", "dal-500g", "500 g", "500 g", 8900, "sf1:"+"2".repeat(64))
        val products = listOf(oil, dal)
        val parsed = prepareSwiggyMcpItems(source) { null }
        assertEquals(listOf("sunflower oil", "moong dal"), parsed.map { it.query })
        val shelf = shelves(parsed, products)
        val checked = parsed.mapIndexed { i, item -> assessSwiggyIntentQuantity(item, shelf[i]) }
        val local = lines(checked, shelf)
        assertTrue(local.all { it.selected == null })
        assertFalse("Edition-only local proof is gated off", policy.shouldRequest(checked, shelf, local,
            namedMetrics = true, editionMetrics = false))
        if (BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW && BuildConfig.DEBUG && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED) {
            assertTrue("Both parent merchandise and SKU-bound edition evidence are present",
                policy.shouldRequest(checked, shelf, local, namedMetrics = true, editionMetrics = true))
            for (bad in listOf(
                oil.copy(label = "Cooking Spray · 1 L bottle"),
                oil.copy(variant = "2 L bottle", label = "Sunflower Oil · 2 L bottle"),
                oil.copy(catalogueUnitPrice = null),
                oil.copy(catalogueSellerFact = null),
            )) {
                val changedProducts = listOf(bad, dal)
                val changedShelf = shelves(checked, changedProducts)
                val changedItems = checked.mapIndexed { i, item -> assessSwiggyIntentQuantity(item, changedShelf[i]) }
                assertFalse("Unproven oil cannot be admitted alongside an otherwise valid dal SKU",
                    policy.shouldRequest(changedItems, changedShelf, lines(changedItems, changedShelf),
                        namedMetrics = true, editionMetrics = true))
            }
        }
    }

    private val listedAlternativesEnabled get() = BuildConfig.DEBUG && BuildConfig.BETA_NAMED_METRIC_PREVIEW &&
        BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED

    @Test fun bareCropCanOfferOnePrintedEditionWithoutResolvingTheOriginalCartQuantity() {
        val cucumber = edition("Fresh Cucumber", "cucumber-500", "500 g bag", "500 g", 4500)
        val products = listOf(cucumber)
        val checked = items("cucumber", products)
        val item = checked.single()
        val shelf = shelves(checked, products)
        val prior = privateStandardReviewLines(checked, lines(checked, shelf))
        assertEquals(Quantity.Default, item.quantity)
        val held = resolveSwiggyCartQuantity(item, cucumber)
        assertTrue(held is SwiggyCartQuantityResolution.Held)
        assertTrue(prior.single().offers.isEmpty())

        assertEquals(if (listedAlternativesEnabled) 1 else null, policy.printedListingUnits(item, shelf.single(), cucumber))
        val displayed = privateListedAlternatives(checked, shelf, prior)
        if (!listedAlternativesEnabled) {
            assertEquals(prior, displayed)
            return
        }
        val line = displayed.single()
        assertSame(cucumber, line.offers.single())
        assertEquals(listOf(1), line.quantities)
        assertEquals(item.rawText, line.originalProductRequest)
        assertNull(line.selected)
        assertTrue(line.needsChoice)
        assertTrue(line.canChooseIdentityOffer(0))
        assertTrue(line.productReadings.single().belongsTo(item, cucumber))
        assertEquals(held, resolveSwiggyCartQuantity(item, cucumber))
    }

    @Test fun bareCropEditionCannotDiscardOriginalWordingOrUseAmbiguousOrStaleSellerEvidence() {
        val cucumber = edition("Fresh Cucumber", "cucumber-500", "500 g bag", "500 g", 4500)
        val parsed = prepareSwiggyMcpItems("cucumber") { null }.single()
        for ((reason, candidates) in listOf(
            "wrong crop" to listOf(edition("Fresh Zucchini", "zucchini-500", "500 g bag", "500 g", 4500)),
            "different species with the same suffix" to listOf(edition("Sea Cucumber", "sea-cucumber-500", "500 g bag", "500 g", 4500)),
            "processed product" to listOf(edition("Pickled Cucumber", "pickle-500", "500 g bag", "500 g", 4500)),
            "contradictory vessel merchandise" to listOf(cucumber.copy(catalogueVesselRole = "vessel")),
            "stale quantity SKU" to listOf(cucumber.copy(catalogueQuantity = cucumber.catalogueQuantity!!.copy(skuId = "old-sku"))),
            "duplicate candidate" to listOf(cucumber, cucumber.copy()),
            "two valid editions" to listOf(cucumber, edition("Fresh Cucumber", "cucumber-250", "250 g bag", "250 g", 2900)),
        )) {
            val shelf = Recommendations(candidates, suggested = candidates.first(), query = swiggyCatalogueLookup(parsed).first)
            val item = assessSwiggyIntentQuantity(parsed, shelf)
            assertNull(reason, policy.printedListingUnits(item, shelf, candidates.first()))
        }
        val shelf = shelves(listOf(parsed), listOf(cucumber)).single()
        val hiddenWording = listOf("500 g cucumber", "2 cucumbers", "organic cucumber", "cucumber without seeds")
            .map { it to parsed.copy(rawText = it) }
        for ((reason, request) in hiddenWording + listOf(
            "different strict phrase" to parsed.copy(strictMatchPhrase = "seedless cucumber"),
            "hidden retail pack count" to parsed.copy(retailPackCount = true),
            "hidden logical piece count" to parsed.copy(logicalPieceCount = true),
        )) {
            // The visible query is unchanged; only the original request or local constraints differ.
            val cropped = assessSwiggyIntentQuantity(request, shelf)
            assertNull(reason, policy.printedListingUnits(cropped, shelf, cucumber))
        }
    }

    @Test fun pricedMixedShelfCanOfferOnlyTheStandaloneCropForExplicitChoice() {
        val crop = edition("Fresh Cucumber", "cucumber-500", "500 g bag", "500 g", 4500)
        val mixed = edition("Pickled Cucumber and Carrot", "pickle-500", "500 g jar", "500 g", 7900)
        val parsed = prepareSwiggyMcpItems("cucumber") { null }.single()
        val shelf = listOf(Recommendations(listOf(mixed, crop), suggested = crop, query = swiggyCatalogueLookup(parsed).first))
        val item = assessSwiggyIntentQuantity(parsed, shelf.single())
        assertEquals(Quantity.Default, item.quantity)
        val held = resolveSwiggyCartQuantity(item, crop)
        assertTrue(held is SwiggyCartQuantityResolution.Held)
        val prior = privateStandardReviewLines(listOf(item), lines(listOf(item), shelf))
        assertTrue(prior.single().offers.isEmpty())
        val after = privateListedAlternatives(listOf(item), shelf, prior)
        if (!listedAlternativesEnabled) {
            assertEquals(prior, after)
            return
        }
        val line = after.single()
        assertSame(crop, line.offers.single())
        assertEquals(listOf(1), line.quantities)
        assertEquals(item.rawText, line.originalProductRequest)
        assertNull(line.selected)
        assertTrue(line.needsChoice)
        assertTrue(line.canChooseIdentityOffer(0))
        assertTrue(line.productReadings.single().belongsTo(item, crop))
        assertFalse(line.productReadings.single().belongsTo(item, mixed))
        assertEquals(held, resolveSwiggyCartQuantity(item, crop))
    }

    @Test fun mixedCropShelfCannotResolveAmbiguityOrBypassQuantityAndDietConstraints() {
        val crop = edition("Fresh Cucumber", "cucumber-500", "500 g bag", "500 g", 4500)
        val mixed = edition("Pickled Cucumber and Carrot", "pickle-500", "500 g jar", "500 g", 7900)
        fun assertNoListing(reason: String, request: String, rival: RecommendationCandidate, suggested: RecommendationCandidate = crop) {
            val parsed = prepareSwiggyMcpItems(request) { null }.single()
            val shelf = listOf(Recommendations(listOf(crop, rival), suggested = suggested, query = swiggyCatalogueLookup(parsed).first))
            val item = assessSwiggyIntentQuantity(parsed, shelf.single())
            val prior = privateStandardReviewLines(listOf(item), lines(listOf(item), shelf))
            assertEquals(reason, prior, privateListedAlternatives(listOf(item), shelf, prior))
            assertNull(reason, policy.printedListingUnits(item, shelf.single(), crop))
        }
        assertNoListing("unproved rival", "cucumber", mixed.copy(catalogueSellerFact = null))
        assertNoListing("unpriced rival", "cucumber", mixed.copy(catalogueUnitPrice = null))
        assertNoListing("second valid edition", "cucumber", edition("Fresh Cucumber", "cucumber-250", "250 g bag", "250 g", 2900))
        assertNoListing("wrong suggested SKU", "cucumber", mixed, suggested = mixed)
        assertNoListing("duplicate spin", "cucumber", mixed.copy(spinId = crop.spinId))
        assertNoListing("duplicate SKU", "cucumber", mixed.copy(skuId = crop.skuId))
        for (request in listOf("500 g cucumber", "2 cucumbers", "organic cucumber", "cucumber without seeds")) {
            assertNoListing(request, request, mixed)
        }
    }

    @Test fun privateListedAlternativeIsAnExplicitChoiceAndNotPhysicalQuantityProof() {
        val products = listOf(
            edition("Example Refined Sunflower Oil", "oil-1l", "1 L bottle", "1 L", 6300),
            edition("Example Moong Dal", "dal-500g", "500 g", "500 g", 8900, "sf1:" + "2".repeat(64)),
        )
        val checked = items(editionSource, products)
        val shelf = shelves(checked, products)
        val original = privateStandardReviewLines(checked, lines(checked, shelf))
        assertEquals(2, original.size)
        assertTrue(original.all { it.offers.isEmpty() && it.selected == null })
        val before = checked.zip(products).map { (item, offer) -> resolveSwiggyCartQuantity(item, offer) }
        assertTrue(before.all { it is SwiggyCartQuantityResolution.Held })

        val displayed = privateListedAlternatives(checked, shelf, original)
        if (!listedAlternativesEnabled) {
            assertEquals(original, displayed)
            return
        }
        displayed.forEachIndexed { index, line ->
            val item = checked[index]
            val seller = products[index]
            assertEquals(item.rawText, line.originalProductRequest)
            assertSame(seller, line.offers.single())
            assertEquals(listOf(1), line.quantities)
            assertNull(line.selected)
            assertTrue(line.needsChoice)
            assertFalse(line.saleUnitOnly)
            assertTrue(line.privateStandardProjection)
            assertTrue(line.canChooseIdentityOffer(0))
            val receipt = line.productReadings.single()
            assertEquals(1, receipt.units)
            assertTrue(receipt.belongsTo(item, seller))
            assertFalse(receipt.belongsTo(checked[1 - index], seller))
            assertFalse(receipt.belongsTo(item.copy(), seller))
            assertFalse(receipt.belongsTo(item, seller.copy()))
            assertEquals(before[index], resolveSwiggyCartQuantity(item, seller))
        }
        assertEquals(2, displayed.size)
        val screen = swiggyInlinePackReviewScreen(displayed, { _, _ -> error("No shopper choice made") }, {}, {},
            showPricedSubtotal = true)
        assertTrue(screen.rows.all { !it.inlinePackChoices.single().selected })
        assertTrue(screen.rows[0].detail.orEmpty().contains("₹63"))
        assertTrue(screen.rows[1].detail.orEmpty().contains("₹89"))
        assertNull(screen.primary)
    }

    @Test fun privateListedAlternativesRejectIncompleteContradictoryAndAmbiguousShelfFacts() {
        val oil = edition("Example Refined Sunflower Oil", "oil-1l", "1 L bottle", "1 L", 6300)
        val source = "1 litre sunflower oil"
        val badShelves = listOf(
            "missing fact" to listOf(oil.copy(catalogueSellerFact = null)),
            "missing price" to listOf(oil.copy(catalogueUnitPrice = null)),
            "cross-SKU price" to listOf(oil.copy(catalogueUnitPrice = SwiggyShelfUnitPrice(oil.spinId, "other", 6300))),
            "missing limit" to listOf(oil.copy(cataloguePurchaseLimit = null)),
            "zero limit" to listOf(oil.copy(cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(oil.spinId, "oil-1l", 0))),
            "cross-SKU limit" to listOf(oil.copy(cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(oil.spinId, "other", 4))),
            "different size" to listOf(edition("Example Refined Sunflower Oil", "oil-2l", "2 L bottle", "2 L", 6300)),
            "storage vessel" to listOf(edition("Storage Bottle for Sunflower Oil", "oil-vessel", "1 L bottle", "1 L", 6300)),
            "contradictory ingredient" to listOf(edition("Example Refined Sunflower Oil", "oil-1l", "1 L bottle", "1 L", 6300,
                sellerSubtitle = "Contains only palm oil")),
            "repeated SKU" to listOf(oil, oil.copy()),
            "no rows" to emptyList(),
        )
        for ((reason, candidates) in badShelves) {
            val parsed = prepareSwiggyMcpItems(source) { null }.single()
            val shelf = listOf(Recommendations(candidates, suggested = candidates.firstOrNull(), query = swiggyCatalogueLookup(parsed).first))
            val checked = listOf(assessSwiggyIntentQuantity(parsed, shelf.single()))
            val prior = privateStandardReviewLines(checked, lines(checked, shelf))
            assertEquals(reason, prior, privateListedAlternatives(checked, shelf, prior))
        }
        val duplicateSkuProducts = listOf(oil, edition(
            "Example Moong Dal", "oil-1l", "500 g", "500 g", 8900, "sf1:" + "2".repeat(64),
        ))
        val checked = items(editionSource, duplicateSkuProducts)
        val shelf = shelves(checked, duplicateSkuProducts)
        val prior = privateStandardReviewLines(checked, lines(checked, shelf))
        assertEquals("repeated SKU across source rows", prior, privateListedAlternatives(checked, shelf, prior))
        assertTrue(privateListedAlternatives(emptyList(), emptyList(), emptyList()).isEmpty())
    }

    @Test fun privateListedCountedPouchesRemainAnExplicitChoiceNotAnExactQuantity() {
        val source = "two 500 ml pouches of toned milk"
        val parent = "Amul Taaza Toned Milk"
        val milk = edition(parent, "milk-500", "500 ml pouch", "500 ml", 2600)
        fun preview(request: String, product: RecommendationCandidate) =
            run {
                val checked = items(request, listOf(product))
                val shelf = shelves(checked, listOf(product))
                val prior = privateStandardReviewLines(checked, lines(checked, shelf))
                Triple(checked.single(), prior.single(), privateListedAlternatives(checked, shelf, prior).single())
            }

        val (item, prior, displayed) = preview(source, milk)
        // Some quantity spellings route to the interpreter. A local Default for
        // a multiplication must never generate a one-unit alternative.
        val (multiplied, oldForm, newForm) = preview("2 x 500 ml pouches of toned milk", milk)
        if (multiplied.quantity != Quantity.Count(2)) assertEquals(oldForm,newForm)
        assertEquals(Quantity.Count(2), item.quantity)
        val held = resolveSwiggyCartQuantity(item, milk)
        assertTrue(held is SwiggyCartQuantityResolution.Held)
        assertTrue(prior.offers.isEmpty())
        if (listedAlternativesEnabled) {
            assertEquals(item.rawText, displayed.originalProductRequest)
            assertSame(milk, displayed.offers.single())
            assertEquals(listOf(2), displayed.quantities)
            assertNull(displayed.selected)
            assertTrue(displayed.needsChoice)
            assertEquals(2, displayed.productReadings.single().units)
            assertTrue(displayed.productReadings.single().belongsTo(item, milk))
            assertEquals(held, resolveSwiggyCartQuantity(item, milk))
        } else assertEquals(prior, displayed)

        for ((reason, seller) in listOf(
            "different outer" to edition(parent, "milk-500", "500 ml bottle", "500 ml", 2600),
            "wrong per-pouch size" to edition(parent, "milk-250", "250 ml pouch", "250 ml", 2600),
            "purchase limit below two" to milk.copy(cataloguePurchaseLimit =
                SwiggyMcpClient.CataloguePurchaseLimit(milk.spinId, "milk-500", 1)),
            "wrong merchandise" to edition("Amul Taaza Buttermilk", "buttermilk-500", "500 ml pouch", "500 ml", 2600),
            "multipack" to edition(parent, "milk-500", "2 x 500 ml pouches", "2 x 500 ml", 2600),
            "conflicting subtitle" to edition(parent, "milk-500", "500 ml pouch", "500 ml", 2600, sellerSubtitle = "1 L pouch"),
        )) {
            val (_, before, after) = preview(source, seller)
            assertEquals(reason, before, after)
        }
        val (_, dietBefore, dietAfter) = preview("2 x 500 ml pouches of lactose-free toned milk", milk)
        assertEquals(dietBefore, dietAfter)
        assertTrue(dietAfter.offers.isEmpty())
    }

    @Test fun privateGenericPackCanOfferAPrintedListingWithoutProvingContents() {
        val curdSource = "a 400 g pack of curd"
        val curdName = "Mother Dairy Classic Curd"
        val curd = edition(curdName, "curd-400", "400 g tub", "400 g", 6400)
        val poha = edition("Tata Sampann Thick Poha", "poha-500", "500 g pouch", "500 g", 8900)
        fun preview(request: String, product: RecommendationCandidate):
            Triple<ParsedItem, SwiggyPackReviewLine, SwiggyPackReviewLine> {
            val checked = items(request, listOf(product))
            val shelf = shelves(checked, listOf(product))
            val prior = privateStandardReviewLines(checked, lines(checked, shelf))
            return Triple(checked.single(), prior.single(), privateListedAlternatives(checked, shelf, prior).single())
        }

        for ((request, product, units) in listOf(Triple(curdSource, curd, 1), Triple("2 packs of 500 g poha", poha, 2))) {
            val (item, prior, after) = preview(request, product)
            val held = resolveSwiggyCartQuantity(item, product)
            assertTrue(request, held is SwiggyCartQuantityResolution.Held)
            assertTrue(prior.offers.isEmpty())
            if (listedAlternativesEnabled) {
                assertEquals(item.rawText, after.originalProductRequest)
                assertSame(product, after.offers.single())
                assertEquals(listOf(units), after.quantities)
                assertNull(after.selected)
                assertTrue(after.needsChoice)
                assertTrue(after.productReadings.single().belongsTo(item, product))
                assertEquals(held, resolveSwiggyCartQuantity(item, product))
            } else assertEquals(prior, after)
        }
        for ((request, product) in listOf(
            "a 400 g carton of curd" to curd,
            "a 400 g pack of unsweetened curd" to curd,
            curdSource to edition(curdName, "curd-200", "200 g tub", "200 g", 3400),
            curdSource to edition("Mother Dairy Classic Butter", "butter-400", "400 g tub", "400 g", 6400),
            curdSource to edition(curdName, "curd-twin", "2 x 400 g tub", "2 x 400 g", 9800),
            curdSource to edition("Storage Tub for Curd", "curd-storage", "400 g tub", "400 g", 6400),
        )) {
            val (_, prior, after) = preview(request, product)
            assertEquals("$request / ${product.label}", prior, after)
            assertNull(after.originalProductRequest)
        }
    }

    @Test fun neutralWeightEditionOffersTheSameUnselectedPrivateListing() {
        for ((crop, parent) in listOf("tomato" to "Fresh Tomato", "onion" to "Fresh Onion")) {
            val offer = edition(parent, "$crop-500", "500 g", "500 g", 3200)
            val checked = items(crop, listOf(offer))
            val item = checked.single()
            val shelf = shelves(checked, listOf(offer))
            val prior = privateStandardReviewLines(checked, lines(checked, shelf))
            val held = resolveSwiggyCartQuantity(item, offer)
            assertEquals(crop, Quantity.Default, item.quantity)
            assertEquals(crop, SwiggyCartQuantityResolution.Held("default_identity_not_proven"), held)
            assertTrue(prior.single().offers.isEmpty())
            assertEquals("$parent · 500 g", offer.label)
            assertEquals("500 g", offer.variant)
            assertEquals(crop, if (listedAlternativesEnabled) 1 else null,
                policy.printedListingUnits(item, shelf.single(), offer))
            val displayed = privateListedAlternatives(checked, shelf, prior)
            if (!listedAlternativesEnabled) {
                assertEquals(crop, prior, displayed)
                continue
            }
            val line = displayed.single()
            assertSame(offer, line.offers.single())
            assertEquals(listOf(1), line.quantities)
            assertNull(line.selected)
            assertTrue(line.needsChoice)
            assertTrue(line.canChooseIdentityOffer(0))
            assertEquals(item.rawText, line.originalProductRequest)
            assertTrue(line.productReadings.single().belongsTo(item, offer))
            assertEquals(held, resolveSwiggyCartQuantity(item, offer))
            assertTrue(line.optionLabels.single().startsWith(offer.label))
            assertFalse(line.optionLabels.single().contains("bag"))
            assertFalse(line.optionLabels.single().contains("pack"))
            assertFalse(line.optionLabels.single().contains("piece"))
        }
        val tomato = edition("Fresh Tomato", "tomato-500", "500 g", "500 g", 3200)
        val pickled = edition("Pickled Tomato", "pickle-500", "500 g jar", "500 g", 7900)
        val parsed = prepareSwiggyMcpItems("tomato") { null }.single()
        val mixed = Recommendations(listOf(pickled, tomato), suggested = tomato,
            query = swiggyCatalogueLookup(parsed).first)
        val item = assessSwiggyIntentQuantity(parsed, mixed)
        val held = resolveSwiggyCartQuantity(item, tomato)
        val rows = listOf(item)
        val shelf = listOf(mixed)
        val prior = privateStandardReviewLines(rows, lines(rows, shelf))
        val after = privateListedAlternatives(rows, shelf, prior)
        assertNull(policy.printedListingUnits(item, mixed, tomato))
        if (!listedAlternativesEnabled) {
            assertEquals(prior, after)
            return
        }
        assertSame(tomato, after.single().offers.single())
        assertEquals(listOf(1), after.single().quantities)
        assertNull(after.single().selected)
        assertTrue(after.single().needsChoice)
        assertEquals(held, resolveSwiggyCartQuantity(item, tomato))
        assertFalse(after.single().optionLabels.single().contains("jar"))
    }

    @Test fun neutralWeightEditionDoesNotSelectExplicitUnboundOrAmbiguousSlots() {
        val tomato = edition("Fresh Tomato", "tomato-500", "500 g", "500 g", 3200)
        fun noListing(reason: String, request: String, candidates: List<RecommendationCandidate>,
                      suggested: RecommendationCandidate = candidates.first()) {
            val parsed = prepareSwiggyMcpItems(request) { null }.single()
            val shelf = Recommendations(candidates, suggested = suggested, query = swiggyCatalogueLookup(parsed).first)
            val item = assessSwiggyIntentQuantity(parsed, shelf)
            val rows = listOf(item)
            val shelves = listOf(shelf)
            val prior = privateStandardReviewLines(rows, lines(rows, shelves))
            assertEquals(reason, prior, privateListedAlternatives(rows, shelves, prior))
            assertNull(reason, policy.printedListingUnits(item, shelf, candidates.first()))
        }
        for (request in listOf("500 g tomato", "2 tomatoes", "organic tomato"))
            noListing(request, request, listOf(tomato))
        noListing("unpriced", "tomato", listOf(tomato.copy(catalogueUnitPrice = null)))
        noListing("unstocked", "tomato", listOf(tomato.copy(cataloguePurchaseLimit = null)))
        noListing("duplicate", "tomato", listOf(tomato, tomato.copy()))
        noListing("two weights", "tomato", listOf(
            tomato, edition("Fresh Tomato", "tomato-250", "250 g", "250 g", 2100)))
        val pickled = edition("Pickled Tomato", "pickle-500", "500 g jar", "500 g", 7900)
        noListing("wrong suggested", "tomato", listOf(tomato, pickled), suggested = pickled)
        noListing("wrong crop", "tomato", listOf(edition("Fresh Zucchini", "zucchini-500", "500 g", "500 g", 4500)))
        noListing("stale quantity", "tomato", listOf(
            tomato.copy(catalogueQuantity = tomato.catalogueQuantity!!.copy(skuId = "old-sku"))))
        noListing("contradictory label", "tomato", listOf(tomato.copy(label = "Fresh Tomato · 1 kg")))
        noListing("contradictory subtitle", "tomato", listOf(
            edition("Fresh Tomato", "tomato-sub", "500 g", "500 g", 3200, sellerSubtitle = "1 kg")))
        noListing("vessel", "tomato", listOf(tomato.copy(catalogueVesselRole = "vessel")))
        noListing("volume edition", "tomato", listOf(edition("Fresh Tomato", "tomato-ml", "500 ml", "500 ml", 3200)))
        noListing("pack edition", "tomato", listOf(edition("Fresh Tomato", "tomato-pack", "1 pack", "1 pack", 3200)))
        val onion = edition("Fresh Onion", "onion-500", "500 g", "500 g", 2800).copy(skuId = tomato.skuId)
        val checked = listOf(items("tomato", listOf(tomato)).single(), items("onion", listOf(onion)).single())
        val shelf = shelves(checked, listOf(tomato, onion))
        val prior = privateStandardReviewLines(checked, lines(checked, shelf))
        assertEquals("shared sku", prior, privateListedAlternatives(checked, shelf, prior))
    }

    @Test fun declaredNetEditionOffersOneExplicitUnitForAFoodAndALiquid() {
        val dal = netListing("Moong Dal", "dal-250", "250 g", "Net Weight 250 g", variant = "250 g", price = 3900)
        val trimmed = netListing("Moong Dal 250 g", "dal-trim", "250 g", "Net Weight 250 g", variant = "250 g",
            fact = "sf1:" + "d".repeat(64))
        val declared = netListing("Moong Dal", "dal-declared", "Net Weight 250 g", "Net Weight 250 g",
            fact = "sf1:" + "e".repeat(64))
        val milk = netListing("Toned Milk", "milk-500", "500 ml", "Net Volume 500 ml", price = 2800,
            fact = "sf1:" + "f".repeat(64))
        val cases = listOf(
            "250 g moong dal" to dal,
            "moong dal 250 g" to dal,
            "250 g moong dal" to trimmed,
            "250 g moong dal" to declared,
            "500 ml milk" to milk,
            "milk 500 ml" to milk,
        )
        for ((request, product) in cases) {
            val checked = items(request, listOf(product))
            val item = checked.single()
            val shelf = shelves(checked, listOf(product))
            val held = resolveSwiggyCartQuantity(item, product)
            val mark = request + " / " + product.skuId
            assertTrue(mark, held is SwiggyCartQuantityResolution.Held)
            assertEquals(mark, product.skuId, product.catalogueQuantity?.skuId)
            val prior = privateStandardReviewLines(checked, lines(checked, shelf))
            assertTrue(mark, prior.single().offers.isEmpty())
            assertNull(mark, prior.single().selected)
            assertEquals(mark, if (listedAlternativesEnabled) 1 else null,
                policy.printedListingUnits(item, shelf.single(), product))
            val displayed = privateListedAlternatives(checked, shelf, prior)
            if (!listedAlternativesEnabled) {
                assertEquals(mark, prior, displayed)
                continue
            }
            val line = displayed.single()
            assertSame(mark, product, line.offers.single())
            assertEquals(mark, listOf(1), line.quantities)
            assertNull(mark, line.selected)
            assertTrue(mark, line.needsChoice)
            assertTrue(mark, line.canChooseIdentityOffer(0))
            assertEquals(mark, item.rawText, line.originalProductRequest)
            val reading = line.productReadings.single()
            assertEquals(mark, 1, reading.units)
            assertTrue(mark, reading.belongsTo(item, product))
            assertFalse(mark, reading.belongsTo(item.copy(), product))
            assertFalse(mark, reading.belongsTo(item, product.copy()))
            assertEquals(mark, held, resolveSwiggyCartQuantity(item, product))
            assertEquals(mark, product.catalogueUnitPrice?.amountPaise, line.offers.single().catalogueUnitPrice?.amountPaise)
            val screen = swiggyInlinePackReviewScreen(displayed, { _, _ -> error("No shopper choice made") }, {}, {},
                showPricedSubtotal = true)
            assertNull(mark, screen.primary)
            assertFalse(mark, screen.rows.single().inlinePackChoices.single().selected)
        }
    }

    @Test fun ordinaryPrintedCucumberAndPricedSiblingDoNotNeedOptionalReview() {
        val source = "cucumbers and black pepper"
        val cucumber = repeatedPack("Fresh Cucumbers", "500 g bag", "Market", "cucumber-500", boundParent = true)
        val pepper = offers[1]
        val items = items(source, listOf(cucumber, pepper))
        val shelf = shelves(items, listOf(cucumber, pepper))
        val prior = privateStandardReviewLines(items, lines(items, shelf))
        val display = privateListedAlternatives(items, shelf, prior)
        assertSame(pepper, prior[1].selected)
        assertSame(pepper, display[1].selected)
        assertEquals(listOf(1), display[1].quantities)
        assertEquals(5700L, display[1].selected!!.catalogueUnitPrice!!.amountPaise)
        if (!listedAlternativesEnabled) {
            assertEquals(prior, display)
            return
        }
        assertTrue(prior[0].offers.isEmpty())
        assertFalse("Lookup admission must account for the ordinary choice, even from the unprojected rows",
            policy.shouldRequest(items, shelf, prior, namedMetrics = true, editionMetrics = true))
        val choice = display[0]
        assertSame(cucumber, choice.offers.single())
        assertEquals(listOf(1), choice.quantities)
        assertNull(choice.selected)
        assertTrue(choice.needsChoice && choice.canChooseIdentityOffer(0))
        assertFalse("A complete ordinary shopper choice does not justify a lookup",
            policy.canSupplement(items, shelf, display, namedMetrics = true, editionMetrics = true))
    }

    @Test fun independentReviewGainKeepsOrdinaryChoiceAndPricedSelectionUntouched() {
        if (!listedAlternativesEnabled) return
        val clauses = listOf("500 g poha", "cucumbers", "black pepper")
        val source = clauses.joinToString(" and ")
        val cucumber = repeatedPack("Fresh Cucumbers", "500 g bag", "Market", "cucumber-500", boundParent = true)
        val products = listOf(offers[0], cucumber, offers[1])
        val items = items(source, products)
        val shelf = shelves(items, products)
        val prior = privateStandardReviewLines(items, lines(items, shelf))
        val ordinary = privateListedAlternatives(items, shelf, prior)
        assertTrue("A private printed choice must not veto an independent missing price",
            policy.shouldRequest(items, shelf, prior, namedMetrics = true, editionMetrics = true))
        assertTrue(ordinary[0].offers.isEmpty())
        assertSame(cucumber, ordinary[1].offers.single())
        assertNull(ordinary[1].selected)
        assertSame(products[2], ordinary[2].selected)
        val gaps = Regex(" and ").findAll(source).mapIndexed { i, match ->
            """{"id":"u$i","kind":"uncovered","disposition":"neutral","rowIds":[],"source":{"start_utf16":${match.range.first},"end_utf16":${match.range.last + 1},"text":" and "}}"""
        }.joinToString(",")
        val wire = scalarWire(source, clauses, products).replace("\"disclosures\":[]", "\"disclosures\":[$gaps]")
        val review = read(holdRows(wire,1), source)
        assertTrue(policy.accepts(items, shelf, prior, review, namedMetrics = true, editionMetrics = true))
        assertNull(review.rows[1].selected)
        assertFalse("A checker cannot select something it cannot independently verify",
            policy.accepts(items, shelf, prior, read(wire,source), namedMetrics = true, editionMetrics = true))
        val combined = policy.displayGains(shelf, ordinary, review)
        assertSame(products[0], combined[0].selected)
        assertEquals(listOf(1), combined[0].quantities)
        assertSame(ordinary[1], combined[1])
        assertNull(combined[1].selected)
        assertSame(ordinary[2], combined[2])
        assertFalse(review.actionAllowed)
    }

    @Test fun repeatedSellerNameOffersOnlyOneUnselectedPrintedPack() {
        val cases = listOf(
            "500 ml of Millbrook sunflower oil" to repeatedPack("Millbrook Sunflower Oil", "500 ml bottle", "Millbrook", "partitive", boundParent = true),
            "500 ml Millbrook sunflower oil" to repeatedPack("Millbrook Sunflower Oil", "500 ml bottle", "Millbrook", "oil"),
            "chickpeas 500 g" to repeatedPack("Meadowfield Chickpeas", "500 g pouch", "Meadowfield", "chickpeas"),
            "500 g basmati rice" to repeatedPack("Basmati Rice", "500 g pouch", "Greenstone", "rice", boundParent = true),
        )
        for ((request, offer) in cases) {
            val checked = items(request,listOf(offer))
            val item = checked.single()
            val shelf = shelves(checked,listOf(offer))
            val held = SwiggyCartQuantityResolution.Held("physical_contents_unproven")
            assertEquals(request,held,resolveSwiggyCartQuantity(item,offer))
            val prior = privateStandardReviewLines(checked,lines(checked,shelf))
            val displayed = privateListedAlternatives(checked,shelf,prior)
            if (!listedAlternativesEnabled) {
                assertEquals(request,prior,displayed)
                continue
            }
            val line = displayed.single()
            assertSame(request,offer,line.offers.single())
            assertEquals(request,listOf(1),line.quantities)
            assertNull(request,line.selected)
            assertTrue(request,line.needsChoice && line.canChooseIdentityOffer(0))
            assertTrue(request,line.productReadings.single().belongsTo(item,offer))
            assertFalse(request,line.productReadings.single().belongsTo(item,offer.copy()))
            assertEquals(request,held,resolveSwiggyCartQuantity(item,offer))
        }
    }

    @Test fun repeatedSellerNameOffersCountedPrintedPacksWithoutCartQuantity() {
        val cases = listOf(
            Triple("two 200 g packs of Harbor spaghetti", 2,
                repeatedPack("Harbor Spaghetti", "200 g pouch", "Harbor", "spaghetti-200", boundParent = true)),
            Triple("three 250 ml packs of Ridgeway cranberry juice", 3,
                repeatedPack("Ridgeway Cranberry Juice", "250 ml carton", "Ridgeway", "juice-250", boundParent = true)),
        )
        for ((request, units, offer) in cases) {
            val checked = items(request, listOf(offer))
            val item = checked.single()
            val shelf = shelves(checked, listOf(offer))
            val held = SwiggyCartQuantityResolution.Held("named_retail_seller_size_unproven")
            assertEquals(request, held, resolveSwiggyCartQuantity(item, offer))
            assertEquals(request, if (listedAlternativesEnabled) units else null,
                policy.printedListingUnits(item, shelf.single(), offer))
            val prior = privateStandardReviewLines(checked, lines(checked, shelf))
            val displayed = privateListedAlternatives(checked, shelf, prior)
            if (!listedAlternativesEnabled) {
                assertEquals(request, prior, displayed)
                continue
            }
            val line = displayed.single()
            assertSame(request, offer, line.offers.single())
            assertEquals(request, listOf(units), line.quantities)
            assertNull(request, line.selected)
            assertTrue(request, line.needsChoice && line.canChooseIdentityOffer(0))
            assertEquals(request, units, line.productReadings.single().units)
            assertTrue(request, line.productReadings.single().belongsTo(item, offer))
            assertFalse(request, line.productReadings.single().belongsTo(item, offer.copy()))
            val screen = swiggyInlinePackReviewScreen(displayed, { _, _ -> error("No shopper choice made") }, {}, {},
                showPricedSubtotal = true)
            assertNull(request, screen.primary)
            val row = screen.rows.single()
            assertFalse(request, row.inlinePackChoices.single().selected)
            val each = requireNotNull(offer.catalogueUnitPrice).amountPaise
            assertTrue(request, row.detail.orEmpty().contains(swiggyUnitAndLinePrice(each, each * units, units)))
            assertEquals(request, held, resolveSwiggyCartQuantity(item, offer))
        }
    }

    @Test fun repeatedSellerNameCannotOfferUnprovenCountedPrintedPacks() {
        val request = "two 200 g packs of Harbor spaghetti"
        val offer = repeatedPack("Harbor Spaghetti", "200 g pouch", "Harbor", "spaghetti", boundParent = true)
        val cases = listOf(
            Triple("wrong mass", "two 250 g packs of Harbor spaghetti", offer),
            Triple("wrong product", "two 200 g packs of Harbor linguine", offer),
            Triple("wrong brand", "two 200 g packs of Ridgeway spaghetti", offer),
            Triple("wrong explicit container", "two 200 g boxes of Harbor spaghetti", offer),
            Triple("double pack", request,
                repeatedPack("Harbor Spaghetti", "2 x 200 g pouch", "Harbor", "double", boundParent = true)),
            Triple("low purchase limit", request,
                offer.copy(cataloguePurchaseLimit = offer.cataloguePurchaseLimit!!.copy(maxUnits = 1))),
            Triple("stale purchase limit", request,
                offer.copy(cataloguePurchaseLimit = offer.cataloguePurchaseLimit!!.copy(skuId = "stale"))),
            Triple("conflicting variant", request, offer.copy(variant = "250 g pouch")),
            Triple("stale quantity", request,
                offer.copy(catalogueQuantity = offer.catalogueQuantity!!.copy(skuId = "stale"))),
            Triple("conflicting parent", request, offer.copy(catalogueListingIdentity =
                offer.catalogueListingIdentity!!.copy(productTitle = "Harbor Linguine"))),
            Triple("evidence not requested", request, offer.copy(merchandiseEvidenceRequested = false)),
        )
        for ((reason, source, candidate) in cases) {
            val checked = items(source, listOf(candidate))
            val item = checked.single()
            val shelf = shelves(checked, listOf(candidate))
            assertNull(reason, policy.printedListingUnits(item, shelf.single(), candidate))
            val prior = privateStandardReviewLines(checked, lines(checked, shelf))
            assertEquals(reason, prior, privateListedAlternatives(checked, shelf, prior))
        }
    }

    @Test fun repeatedSellerNameMetricEditionRequiresCurrentUniqueScopedProof() {
        val cases = listOf(
            Triple("1 kg basmati rice", "Long Grain Basmati Rice", "1 kg pouch" to "500 g pouch"),
            Triple("500 ml milk", "Toned Milk", "500 ml bottle" to "1 L bottle"),
        )
        for ((index, case) in cases.withIndex()) {
            val (source, title, sizes) = case
            fun pack(size: String, sku: String, token: Char): RecommendationCandidate {
                val candidate = repeatedPack(title, size, "Greenstone", "scoped-$index-$sku", boundParent = true)
                val fact = "sf1:" + token.toString().repeat(64)
                return candidate.copy(catalogueSellerFact = fact,
                    catalogueListingIdentity = candidate.catalogueListingIdentity!!.copy(sellerFact = fact))
            }
            val exact = pack(sizes.first, "exact", 'a')
            val different = pack(sizes.second, "different", 'b')
            val equalAmount = pack(sizes.first, "equal", 'c')
            val parsed = prepareSwiggyMcpItems(source) { null }.single()
            fun makeShelf(vararg offers: RecommendationCandidate) =
                listOf(Recommendations(offers.toList(), suggested = offers.first(), query = swiggyCatalogueLookup(parsed).first))
            val shelf = makeShelf(exact, different)
            val checked = listOf(assessSwiggyIntentQuantity(parsed, shelf.single()))
            val local = lines(checked, shelf)
            fun parse(wire: String) = SwiggyBasketReview.parseEditionMetricFlight(wire, source, "synthetic-home", "deepseek")
            fun wire(candidate: RecommendationCandidate, fact: String = requireNotNull(candidate.catalogueSellerFact)) =
                scalarWire(source, listOf(source), listOf(candidate)).replaceFirst("\"reason\":null",
                    "\"reason\":null,\"sellerFact\":\"$fact\"")
            val canonical = wire(exact)
            val receipt = requireNotNull(parse(canonical))
            val held = SwiggyCartQuantityResolution.Held("physical_contents_unproven")
            assertEquals(source, held, resolveSwiggyCartQuantity(checked.single(), exact))
            assertNull(source, local.single().selected)
            assertFalse(source, policy.shouldRequest(checked, shelf, local))
            assertFalse(source, policy.accepts(checked, shelf, local, receipt))
            val enabled = BuildConfig.DEBUG && BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW &&
                !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED
            assertEquals(source, enabled, policy.shouldRequest(checked, shelf, local, editionMetrics = true))
            assertEquals(source, enabled, policy.accepts(checked, shelf, local, receipt, editionMetrics = true))
            val selected = requireNotNull(receipt.rows.single().selected)
            assertEquals(source, SwiggyBasketReview.QuantityBasis.CONVERTED, selected.quantityBasis)
            assertEquals(source, 1, selected.cartUnits)
            assertFalse(source, receipt.actionAllowed)
            assertNull(source, SwiggyCartReviewRequest.buildServer(receipt))
            assertEquals(source, held, resolveSwiggyCartQuantity(checked.single(), exact))

            fun rejects(reason: String, wire: String, catalogue: List<Recommendations> = shelf) {
                val changed = listOf(assessSwiggyIntentQuantity(parsed, catalogue.single()))
                assertFalse("$source: $reason", policy.accepts(changed, catalogue, lines(changed, catalogue),
                    requireNotNull(parse(wire)), editionMetrics = true))
            }
            rejects("no receipt seller fact", scalarWire(source, listOf(source), listOf(exact)))
            rejects("stale receipt seller fact", wire(exact, "sf1:" + "e".repeat(64)))
            rejects("wrong variant", wire(exact.copy(variant = sizes.second)))
            rejects("wrong amount", wire(different))
            rejects("equal amount does not establish one choice", canonical, makeShelf(exact, equalAmount))
            val missingProof = makeShelf(exact.copy(catalogueListingIdentity = null), different)
            assertFalse(source, policy.shouldRequest(checked, missingProof, lines(checked, missingProof), editionMetrics = true))
            rejects("unbound parent and child title", canonical, missingProof)
            assertNull(source, parse(canonical.replaceFirst("\"reason\":null", "\"reason\":null,\"extra\":true")))
        }
    }

    @Test fun repeatedSellerNameCannotReadConflictingOrUnboundPacks() {
        val plain = repeatedPack("Meadowfield Chickpeas", "500 g pouch", "Meadowfield", "chickpeas")
        val separateMaker = repeatedPack("Basmati Rice", "500 g pouch", "Greenstone", "rice", boundParent = true)
        val mismatchedParent = SwiggyMcpClient.CatalogueListingIdentity(plain.spinId,requireNotNull(plain.skuId),
            requireNotNull(plain.catalogueSellerFact),"Meadowfield Lentils","Meadowfield Chickpeas")
        val cases = listOf(
            "1000 g chickpeas" to plain,
            "500 ml chickpeas" to plain,
            "500 g chickpeas without salt" to plain,
            "500 g chickpeas" to plain.copy(catalogueBrand = null),
            "500 g chickpeas" to plain.copy(catalogueSellerFact = null),
            "500 g chickpeas" to plain.copy(catalogueUnitPrice = null),
            "500 g chickpeas" to plain.copy(cataloguePurchaseLimit = null),
            "500 g chickpeas" to plain.copy(label = "Meadowfield Lentils · 500 g pouch"),
            "500 g chickpeas" to plain.copy(variant = "1 kg pouch"),
            "500 g chickpeas" to plain.copy(catalogueQuantity = plain.catalogueQuantity!!.copy(skuId = "stale")),
            "500 g chickpeas" to plain.copy(catalogueBrand = plain.catalogueBrand!!.copy(name = "Other Maker")),
            "500 g chickpeas" to plain.copy(catalogueVesselRole = "vessel"),
            "500 g chickpeas" to plain.copy(catalogueListingIdentityInvalid = true),
            "500 g chickpeas" to plain.copy(catalogueListingIdentity = mismatchedParent),
            "500 g Other Maker basmati rice" to separateMaker,
            "500 g basmati rice" to separateMaker.copy(catalogueListingIdentity = null),
            "500 ml glass bottle" to repeatedPack("Glass Bottle", "500 ml bottle", null, "vessel"),
            "500 ml juice" to repeatedPack("Juice", "500 ml capacity bottle", null, "capacity"),
            "500 g chickpeas" to repeatedPack("Chickpeas", "2 x 500 g pouch", null, "multi"),
        )
        for ((request, offer) in cases) {
            val checked = items(request,listOf(offer))
            for (item in checked) {
                val shelf = Recommendations(listOf(offer),suggested = offer,query = swiggyCatalogueLookup(item).first)
                assertNull(request,policy.printedListingUnits(item,shelf,offer))
            }
        }
    }

    @Test fun sameSkuProductTitleAndSizeDescriptionGiveOnlyOneReviewableProducePack() {
        for ((source, name) in listOf("radishes" to "Fresh Radishes", "apples" to "Red Apples",
                "cucumbers" to "Fresh Cucumbers")) {
            val c = repeatedPack(name, "500 g bag", "Market", "produce", boundParent = true)
            val row = items(source,listOf(c)).single()
            val shelf = shelves(listOf(row),listOf(c)).single()
            assertEquals(source, SwiggyCartQuantityResolution.Held("default_identity_not_proven"), resolveSwiggyCartQuantity(row,c))
            assertEquals(source, if (listedAlternativesEnabled) 1 else null,policy.printedListingUnits(row,shelf,c))
            assertNull(source,policy.printedListingUnits(row,shelf.copy(candidates=listOf(c,c)),c))
        }
        for ((source, name, size) in listOf(Triple("apples","Apple Juice","500 g bag"),
                Triple("tomatoes","Fresh Tomatoes","500 ml bottle"), Triple("carrots","Carrot Powder","500 g bag"),
                Triple("cucumbers","Fresh Cucumbers","2 x 500 g bag"))) {
            val c = repeatedPack(name,size,"Market","veto",boundParent=true)
            val row = items(source,listOf(c)).single()
            assertNull(name,policy.printedListingUnits(row,shelves(listOf(row),listOf(c)).single(),c))
        }
    }

    @Test fun bareProduceAdvertisedBunchIsOnePreviewChoiceNotCartQuantity() {
        val cases = listOf(
            Triple("spinach", "Fresh Spinach", "250 g bunch"),
            Triple("bananas", "Fresh Bananas", "500 g bunch"),
            Triple("cucumbers", "Fresh Cucumbers", "500 g bag"),
        )
        for ((source, title, printed) in cases) {
            val offer = repeatedPack(title, printed, "Market", source, boundParent = true)
            val row = items(source, listOf(offer)).single()
            val shelf = shelves(listOf(row), listOf(offer)).single()
            assertEquals(source, Quantity.Default, row.quantity)
            val held = SwiggyCartQuantityResolution.Held("default_identity_not_proven")
            assertEquals(source, held, resolveSwiggyCartQuantity(row, offer))
            val reading = SwiggyProductReadingOffer.printedListing(row, shelf)
            if (!listedAlternativesEnabled) {
                assertNull(source, reading)
                continue
            }
            val actual = requireNotNull(reading) { "$source: expected one advertised sale listing for $printed" }
            assertSame(source, offer, actual.candidate)
            assertEquals(source, 1, actual.units)
            assertTrue(source, actual.belongsTo(row, offer))
            assertFalse(source, actual.belongsTo(row, offer.copy()))
            val original = privateStandardReviewLines(listOf(row), lines(listOf(row), listOf(shelf)))
            val listed = privateListedAlternatives(listOf(row), listOf(shelf), original).single()
            assertEquals(source, row.rawText, listed.originalProductRequest)
            assertSame(source, offer, listed.offers.single())
            assertEquals(source, listOf(1), listed.quantities)
            assertNull(source, listed.selected)
            val screen = swiggyInlinePackReviewScreen(listOf(listed), { _, _ -> }, {}, {})
            assertTrue(source, screen.rows.single().inlinePackChoices.single().label.contains(printed))
            assertFalse(source, screen.rows.single().inlinePackChoices.single().selected)
            assertNull(source, screen.primary)
            assertEquals(source, "Add to cart", screen.blockedPrimaryLabel)
            assertEquals(source, held, resolveSwiggyCartQuantity(row, offer))
        }
    }

    @Test fun bareProduceAdvertisedBunchRejectsOtherKindsExplicitCountsAndStaleEvidence() {
        val good = repeatedPack("Fresh Spinach", "250 g bunch", "Market", "spinach", boundParent = true)
        val rejected = listOf(
            Triple("explicit container count", "one bunch of spinach", good),
            Triple("explicit physical amount", "250 g spinach", good),
            Triple("prepared kind", "spinach", repeatedPack("Spinach Powder", "250 g bunch", "Market", "powder", true)),
            Triple("promotional title", "spinach", repeatedPack("Fresh Spinach Buy One Get One", "250 g bunch", "Market", "sale", true)),
            Triple("product-changing sale form", "spinach", repeatedPack("Fresh Spinach", "250 g roll", "Market", "roll", true)),
            Triple("unknown advertised form", "spinach", repeatedPack("Fresh Spinach", "250 g sleeve", "Market", "sleeve", true)),
            Triple("mismatched SKU binding", "spinach", good.copy(catalogueListingIdentity = good.catalogueListingIdentity!!.copy(skuId = "stale"))),
            Triple("missing listing identity", "spinach", good.copy(catalogueListingIdentity = null)),
            Triple("missing current price", "spinach", good.copy(catalogueUnitPrice = null)),
        )
        for ((reason, source, offer) in rejected) {
            val row = items(source, listOf(offer)).single()
            val shelf = shelves(listOf(row), listOf(offer)).single()
            assertNull(reason, SwiggyProductReadingOffer.printedListing(row, shelf))
        }
    }

    private fun boundProduceNetEdition(parent: String, sku: String, child: String, size: String,
                                       sellerSubtitle: String? = null): RecommendationCandidate {
        val candidate = edition(parent, sku, child, size, 3900, sellerSubtitle = sellerSubtitle)
        return candidate.copy(catalogueListingIdentity = SwiggyMcpClient.CatalogueListingIdentity(
            candidate.spinId, sku, requireNotNull(candidate.catalogueSellerFact), parent, child))
    }

    @Test fun bareProduceWithBoundNetWeightEditionOffersOneUnselectedListing() {
        val fixtures = listOf(
            "beetroot" to boundProduceNetEdition("Fresh Beetroot", "beetroot-500", "Net weight 500 g", "500 g"),
            "radishes" to boundProduceNetEdition("Fresh Radishes", "radish-250", "Net weight 250 g", "250 g"),
        )
        for ((source, offer) in fixtures) {
            val checked = items(source, listOf(offer))
            val item = checked.single()
            val shelf = shelves(checked, listOf(offer))
            val hold = resolveSwiggyCartQuantity(item, offer)
            assertTrue(source, hold is SwiggyCartQuantityResolution.Held)
            assertEquals(source, if (listedAlternativesEnabled) 1 else null,
                policy.printedListingUnits(item, shelf.single(), offer))
            val prior = privateStandardReviewLines(checked, lines(checked, shelf))
            val shown = privateListedAlternatives(checked, shelf, prior)
            if (!listedAlternativesEnabled) {
                assertEquals(source, prior, shown)
                continue
            }
            val line = shown.single()
            assertSame(source, offer, line.offers.single())
            assertEquals(source, listOf(1), line.quantities)
            assertNull(source, line.selected)
            assertTrue(source, line.needsChoice && line.canChooseIdentityOffer(0))
            assertTrue(source, line.productReadings.single().belongsTo(item, offer))
            val choices = mutableListOf<RecommendationCandidate?>()
            val screen = swiggyInlinePackReviewScreen(shown, { index, candidate ->
                assertEquals(0, index)
                choices += candidate
            }, {}, {}, showPricedSubtotal = true)
            assertNull(source, screen.primary)
            val choice = screen.rows.single().inlinePackChoices.single()
            assertFalse(source, choice.selected)
            assertTrue(source, choice.label.contains(offer.label))
            choice.onClick()
            assertSame(source, offer, choices.single())
            assertEquals(source, hold, resolveSwiggyCartQuantity(item, offer))
        }
    }

    @Test fun bareProduceRejectsUnboundOrContradictoryNetWeightEdition() {
        val title = "Fresh Beetroot"
        val valid = boundProduceNetEdition(title, "beetroot-500", "Net weight 500 g", "500 g")
        val identity = requireNotNull(valid.catalogueListingIdentity)
        val cases = listOf(
            "conflicting typed weight" to boundProduceNetEdition(title, "wrong-weight", "Net weight 500 g", "1 kg"),
            "volume is not bare produce weight" to boundProduceNetEdition(title, "volume", "Net volume 500 ml", "500 ml"),
            "wrong dimension under weight label" to boundProduceNetEdition(title, "wrong-dimension", "Net weight 500 ml", "500 ml"),
            "missing parent" to valid.copy(catalogueListingIdentity = null),
            "stale parent fact" to valid.copy(catalogueListingIdentity = identity.copy(sellerFact = "sf1:" + "a".repeat(64))),
            "stale parent SKU" to valid.copy(catalogueListingIdentity = identity.copy(skuId = "stale")),
            "unbound edition title" to valid.copy(catalogueListingIdentity = identity.copy(editionTitle = "Net weight 1 kg")),
            "derivative parent" to boundProduceNetEdition("Beetroot Juice", "juice", "Net weight 500 g", "500 g"),
            "dosage edition" to boundProduceNetEdition(title, "dosage", "Dose 500 g", "500 g"),
            "yield edition" to boundProduceNetEdition(title, "yield", "Makes 500 g", "500 g"),
            "edition free text" to boundProduceNetEdition(title, "extra", "Net weight 500 g when prepared", "500 g"),
            "conflicting subtitle" to boundProduceNetEdition(title, "subtitle", "Net weight 500 g", "500 g", "Makes 1 kg"),
        )
        for ((reason, offer) in cases) {
            val checked = items("beetroot", listOf(offer))
            val shelf = shelves(checked, listOf(offer))
            assertNull(reason, policy.printedListingUnits(checked.single(), shelf.single(), offer))
            val prior = privateStandardReviewLines(checked, lines(checked, shelf))
            assertEquals(reason, prior, privateListedAlternatives(checked, shelf, prior))
        }
    }

    private fun distinctEdition(title: String, printed: String, maker: String, sku: String, key: Char): RecommendationCandidate {
        val candidate = repeatedPack(title, printed, maker, sku, boundParent = true)
        val fact = "sf1:" + key.toString().repeat(64)
        return candidate.copy(catalogueSellerFact = fact,
            catalogueListingIdentity = candidate.catalogueListingIdentity!!.copy(sellerFact = fact))
    }

    private fun phaseOneEdition(title: String, printed: String, sku: String, token: Char, paise: Long, cap: Int = 6): RecommendationCandidate {
        val c = distinctEdition(title, printed, "Market", sku, token)
        return c.copy(catalogueUnitPrice = SwiggyShelfUnitPrice(c.spinId, sku, paise),
            cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(c.spinId, sku, cap))
    }

    private fun verifyPhaseOneChoice(source: String, shelfOffers: List<RecommendationCandidate>,
                                     expected: RecommendationCandidate?, units: Int, hold: String? = null,
                                     suggested: RecommendationCandidate? = shelfOffers.first().copy()) {
        val parsed = prepareSwiggyMcpItems(source) { null }.single()
        val shelf = Recommendations(shelfOffers, suggested = suggested, query = swiggyCatalogueLookup(parsed).first)
        val item = assessSwiggyIntentQuantity(parsed, shelf)
        val prior = privateStandardReviewLines(listOf(item), lines(listOf(item), listOf(shelf)))
        val reading = SwiggyProductReadingOffer.printedListing(item, shelf)
        val shown = privateListedAlternatives(listOf(item), listOf(shelf), prior).single()
        val target = expected ?: shelfOffers.first()
        val resolved = resolveSwiggyCartQuantity(item, target)
        assertTrue("$source cart resolution: $resolved", resolved is SwiggyCartQuantityResolution.Held)
        if (hold != null) assertEquals(source, SwiggyCartQuantityResolution.Held(hold), resolved)
        assertNull("$source has no automatic selection", shown.selected)
        if (!listedAlternativesEnabled || expected == null) {
            assertNull(source, reading)
            assertTrue("$source must not become a choice", shown.offers.isEmpty())
            return
        }
        assertSame(source, expected, reading?.candidate)
        assertEquals(source, units, reading?.units)
        assertSame(source, expected, shown.offers.single())
        assertEquals(source, listOf(units), shown.quantities)
        assertTrue(source, shown.needsChoice && shown.canChooseIdentityOffer(0))
        val screen = swiggyInlinePackReviewScreen(listOf(shown), { _, _ -> error("no shopper choice") }, {}, {}, showPricedSubtotal = true)
        val price = requireNotNull(expected.catalogueUnitPrice).amountPaise
        assertNull(source, screen.primary)
        assertTrue(source, screen.rows.single().detail.orEmpty().contains(swiggyUnitAndLinePrice(price, price * units, units)))
    }

    @Test fun phaseOneExplicitWeightOffersOnlyMatchingPrintedEditionForChoice() {
        data class Case(val source: String, val title: String, val exact: String, val other: String, val price: Long, val otherPrice: Long)
        for (c in listOf(
            Case("300 g of drumstick pods", "Fresh Drumstick Pods", "300 g pouch", "200 g pouch", 4800, 3800),
            Case("250 g coconut yogurt", "Plain Coconut Yogurt", "250 g tub", "400 g tub", 11200, 16800),
            Case("250 g of mawa", "Plain Mawa", "250 g pack", "400 g pack", 14600, 21600),
        )) {
            val wanted = phaseOneEdition(c.title, c.exact, "wanted", 'a', c.price)
            val other = phaseOneEdition(c.title, c.other, "other", 'b', c.otherPrice)
            verifyPhaseOneChoice(c.source, listOf(other, wanted), wanted, 1, "physical_contents_unproven")
        }
    }

    @Test fun phaseOneNamedOuterMayOfferExactNounButNeverCountContentsOrAssumeFlavour() {
        val syrup = phaseOneEdition("Kokum Syrup", "500 ml bottle", "syrup", 'a', 15100)
        val pickle = phaseOneEdition("Mango Pickle", "250 g jar", "pickle", 'b', 10300)
        verifyPhaseOneChoice("2 bottles of kokum syrup", listOf(syrup), syrup, 2, "retail_container_not_proven")
        verifyPhaseOneChoice("a jar of mango pickle", listOf(pickle), pickle, 1, "retail_container_not_proven")
    }

    // First draw, before any shopper taps. A priced preview default is not authority to change the cart.
    @Test fun privateHouseholdBottleShowsThePrintedScentAndPriceWithoutATap() {
        for ((source, title, edition, price, shownPrice) in listOf(
            HouseholdBottle("one bottle of dishwashing liquid", "Lemon Dishwashing Liquid", "500 ml bottle", 11600, "₹116"),
            HouseholdBottle("one bottle of floor cleaner", "Lavender Floor Cleaner", "750 ml bottle", 14975, "₹149.75"),
        )) {
            val offer = phaseOneEdition(title, edition, "normal-bottle", 'f', price)
            val parsed = prepareSwiggyMcpItems(source) { null }.single()
            val stock = listOf(Recommendations(listOf(offer), query = swiggyCatalogueLookup(parsed).first))
            val checked = listOf(assessSwiggyIntentQuantity(parsed, stock.single()))
            val prior = privateStandardReviewLines(checked, lines(checked, stock))
            val result = privateListedAlternatives(checked, stock, prior)
            val screen = swiggyInlinePackReviewScreen(result, { _, _ -> error("first draw must not tap") }, {}, {}, showPricedSubtotal = true)
            assertNull(source, screen.primary)
            assertEquals(source, "Add to cart", screen.blockedPrimaryLabel)
            assertTrue(source, resolveSwiggyCartQuantity(checked.single(), offer) is SwiggyCartQuantityResolution.Held)
            if (!listedAlternativesEnabled) {
                assertEquals(source, prior, result)
                assertNull(source, result.single().selected)
                continue
            }
            assertSame(source, offer, result.single().selected)
            assertEquals(source, listOf(1), result.single().quantities)
            val detail = screen.rows.single().detail.orEmpty()
            assertTrue(source, detail.contains("$title · $edition"))
            assertTrue(source, detail.contains("$shownPrice each · $shownPrice for 1"))
            assertTrue(source, screen.message.contains("Verified item subtotal: $shownPrice. Items still to review: 0."))
        }
    }

    private data class HouseholdBottle(val source: String, val title: String, val edition: String, val price: Long, val displayed: String)

    @Test fun privateHouseholdBottleNeverDefaultsWrongFormsFlavoursOrUnprovenScent() {
        val dish = "one bottle of dishwashing liquid"
        val title = "Lemon Dishwashing Liquid"
        val size = "500 ml bottle"
        for ((source, name, edition) in listOf(
            Triple(dish, "Moonstone Dishwashing Liquid", size),
            Triple("one bottle of window polish", "Lavender Window Polish", size),
            Triple(dish, title, "500 ml refill pouch"),
            Triple(dish, "Rinse Aid for Dishwashing Liquid", size),
            Triple(dish, "Dishwashing Liquid Dispenser", size),
            Triple(dish, title, "2 x 500 ml bottles"),
            Triple("two bottles of dishwashing liquid", title, size), // only one purchasable
            Triple("one bottle of unscented dishwashing liquid", title, size),
            Triple("one bottle of sparkling water", "Lemon Sparkling Water", size),
        )) {
            val cap = if (source.startsWith("two ")) 1 else 6
            val offer = phaseOneEdition(name, edition, "challenge", 'a', 8700, cap)
            val parsed = prepareSwiggyMcpItems(source) { null }.single()
            val stock = listOf(Recommendations(listOf(offer), suggested = offer.copy(), query = swiggyCatalogueLookup(parsed).first))
            val checked = listOf(assessSwiggyIntentQuantity(parsed, stock.single()))
            val prior = privateStandardReviewLines(checked, lines(checked, stock))
            val result = privateListedAlternatives(checked, stock, prior)
            val screen = swiggyInlinePackReviewScreen(result, { _, _ -> error("first draw must not tap") }, {}, {}, showPricedSubtotal = true)
            val why = "$source / $name / $edition"
            assertNull(why, result.single().selected)
            assertTrue(why, screen.rows.single().inlinePackChoices.none { it.selected })
            assertTrue(why, screen.message.contains("Verified item subtotal: not available yet. Items still to review: 1."))
            assertNull(why, screen.primary)
        }
    }

    private fun verifyPrintedMenu(source: String, offers: List<RecommendationCandidate>,
                                  expected: List<RecommendationCandidate>, units: Int,
                                  preferred: RecommendationCandidate? = expected.firstOrNull(),
                                  suggested: RecommendationCandidate? = offers.first().copy(),
                                  decorate: (Recommendations) -> Recommendations = { it }) {
        val parsed = prepareSwiggyMcpItems(source) { null }.single()
        val shelf = decorate(Recommendations(offers, suggested = suggested, query = swiggyCatalogueLookup(parsed).first))
        val item = assessSwiggyIntentQuantity(parsed, shelf)
        val prior = privateStandardReviewLines(listOf(item), lines(listOf(item), listOf(shelf)))
        val result = privateListedAlternatives(listOf(item), listOf(shelf), prior)
        assertNull(source, SwiggyProductReadingOffer.printedListing(item, shelf))
        if (!listedAlternativesEnabled) { assertEquals(source, prior, result); return }
        val row = result.single()
        assertSame(source, preferred, row.selected)
        assertEquals(source, expected.map { it.skuId }, row.offers.map { it.skuId })
        assertEquals(source, expected.map { units }, row.quantities)
        val tapped = mutableListOf<RecommendationCandidate?>()
        val screen = swiggyInlinePackReviewScreen(result, { _, c -> tapped += c }, {}, {}, showPricedSubtotal = true)
        assertNull(source, screen.primary)
        assertEquals(source, "Add to cart", screen.blockedPrimaryLabel)
        assertTrue(source, tapped.isEmpty())
        val initialPaise = preferred?.catalogueUnitPrice?.amountPaise?.times(units) ?: 0L
        assertTrue(source, screen.message.contains(swiggyPricedItemsSummary(initialPaise, if (preferred == null) 0 else 1, 1)))
        val ui = screen.rows.single()
        for ((i, c) in expected.withIndex()) {
            assertTrue(source, resolveSwiggyCartQuantity(item,c) is SwiggyCartQuantityResolution.Held)
            assertTrue(source, row.productReadings[i].belongsTo(item,c))
            val price = requireNotNull(c.catalogueUnitPrice).amountPaise
            assertTrue(source, ui.detail.orEmpty().contains(swiggyUnitAndLinePrice(price,price * units,units)))
            assertEquals(source, c === preferred, ui.inlinePackChoices[i].selected)
            ui.inlinePackChoices[i].onClick()
            assertSame(source, c, tapped.last())
        }
        val cleared = listOf(row.copy(selected = null))
        assertNull(source, privateListedAlternatives(listOf(item), listOf(shelf), cleared).single().selected)
        assertTrue(source, privateListedAlternatives(listOf(item), listOf(shelf), emptyList()).isEmpty())
    }

    @Test fun countedOuterDoesNotBuyThePrintedContentsOrAnotherKindOfContainer() {
        for ((source,title,contents) in listOf(Triple("two boxes of facial tissues","Facial Tissues","pulls"),
                Triple("two boxes of paper napkins","Paper Napkins","sheets"))) {
            val a = phaseOneEdition(title,"100 $contents box","small",'a',6700)
            val b = phaseOneEdition(title,"120 $contents box","large",'b',7300)
            val other = phaseOneEdition(title,"80 $contents carton","carton",'c',5900)
            val capped = phaseOneEdition(title,"50 $contents box","low-limit",'d',3900,cap=1)
            val multipack = phaseOneEdition(title,"2 x 100 $contents box","multipack",'e',8700)
            verifyPrintedMenu(source,listOf(a,b,other,capped,multipack),listOf(a,b),2)
            verifyPrintedMenu(source,listOf(b,a),listOf(b,a),2)
        }
    }

    @Test fun bareFruitOffersOnlyThePricedFruitVarietiesNotNectar() {
        for ((source,light,dark) in listOf(Triple("guavas","White Guavas","Pink Guavas"),
                Triple("apples","Green Apples","Red Apples"))) {
            val a = phaseOneEdition(light,"500 g bag","light",'a',7100)
            val b = phaseOneEdition(dark,"500 g bag","dark",'b',8500)
            val nectar = phaseOneEdition(source.dropLast(1) + " Nectar","500 ml bottle","juice",'c',5500)
            verifyPrintedMenu(source,listOf(b,nectar,a),listOf(b,a),1)
        }
    }

    @Test fun firstPrintedVariantPrefersEligibleRankThenStableCheapestEquivalentEdition() {
        val a = phaseOneEdition("White Guavas", "500 g bag", "a", 'a', 7100)
        val b = phaseOneEdition("Pink Guavas", "0.5 kg bag", "b", 'b', 8500)
        verifyPrintedMenu("guavas", listOf(a,b), listOf(a,b), 1, preferred=b, suggested=b.copy())
        verifyPrintedMenu("guavas", listOf(b,a), listOf(b,a), 1, preferred=a, suggested=null)
        val tied = phaseOneEdition("Pink Guavas", "500 g bag", "b", 'b', 7100)
        for (order in listOf(listOf(a,tied), listOf(tied,a)))
            verifyPrintedMenu("guavas", order, order, 1, preferred=a, suggested=null)
        val small = phaseOneEdition("Facial Tissues", "100 pulls box", "small", 'a', 6700)
        val large = phaseOneEdition("Facial Tissues", "120 pulls box", "large", 'b', 7300)
        verifyPrintedMenu("two boxes of facial tissues", listOf(large,small), listOf(large,small), 2,
            preferred=small, suggested=null)
    }

    private fun tiedPrintedWire(query: String, first: String, second: String, size: String, otherSize: String,
                                warnings: String, secondScore: Int = 80): String {
        fun offer(id: String, title: String, edition: String, score: Int): String {
            val ref = """"spinId":"spin-$id","skuId":"sku-$id""""
            val fact = "sf1:" + id.repeat(64)
            val proof = """"version":1,"source":"search_variation",$ref"""
            return """{$ref,"label":"$title · $edition","variant":"$edition","sources":["search"],"occurrences":1,"score":$score,
                "catalogueQuantity":{$proof,"fields":{"quantityDescription":"$edition"}},
                "catalogueIngredients":{$proof,"fields":{"displayName":"$title","quantityDescription":"$edition"}},
                "cataloguePurchaseLimit":{"source":"live_search_variation",$ref,"maxUnits":6},
                "catalogueUnitPrice":{"version":1,"source":"search_variation_inr_contract_v1",$ref,"currency":"INR","amountPaise":6700},
                "catalogueSellerFact":"$fact","catalogueListingIdentity":{"version":1,"source":"search_parent_display_v1",$ref,
                "sellerFact":"$fact","productTitle":"$title","editionTitle":"$title"}}"""
        }
        val a = offer("a", first, size, 80); val b = offer("b", second, otherSize, secondScore)
        return """{"merchandiseEvidenceVersion":1,"results":[{"query":"$query","requiresConfirmation":true,"warnings":$warnings,
            "candidates":[$a,$b],"suggested":$a}]}"""
    }

    @Test fun wireRankTieKeepsConfirmationButMaySuggestAnEquivalentFirstDisplayChoice() {
        for (case in listOf(
            listOf("guavas","Pink Guavas","White Guavas","500 g bag","500 g bag","[\"generic_product_choice\"]"),
            listOf("two boxes of facial tissues","Facial Tissues","Facial Tissues","100 pulls box","120 pulls box","[]"))) {
            val (source, title, other, edition, otherEdition) = case
            val warnings = case[5]
            val parsed = prepareSwiggyMcpItems(source) { null }.single()
            val body = tiedPrintedWire(swiggyCatalogueLookup(parsed).first,title,other,edition,otherEdition,warnings)
            val shelf = SwiggyMcpClient.parseRecommendationBatch(body, expectMerchandiseEvidence=true).single()
            assertTrue(source, shelf.requiresConfirmation)
            val item = assessSwiggyIntentQuantity(parsed,shelf)
            val prior = privateStandardReviewLines(listOf(item),lines(listOf(item),listOf(shelf)))
            val result = privateListedAlternatives(listOf(item),listOf(shelf),prior).single()
            if (!listedAlternativesEnabled) { assertNull(shelf.previewShelfRank); assertNull(result.selected); continue }
            assertTrue(source, shelf.previewShelfRank?.belongsTo(shelf) == true)
            assertSame(source, shelf.candidates.first(), result.selected)
            assertTrue(source, result.offers.size == 2 && result.needsChoice)
            assertTrue(source, resolveSwiggyCartQuantity(item, result.selected!!) is SwiggyCartQuantityResolution.Held)
            assertNull(swiggyInlinePackReviewScreen(listOf(result),{ _,_ -> },{},{},showPricedSubtotal=true).primary)
            val tie = requireNotNull(shelf.previewShelfRank)
            assertFalse(tie.belongsTo(shelf.copy(candidates=shelf.candidates.reversed())))
            assertFalse(tie.belongsTo(shelf.copy(query="other")))
        }
    }

    @Test fun rankTieIsNeverInferredFromMissingUnknownConflictingOrChangedEvidence() {
        val wire = tiedPrintedWire("guavas","Pink Guavas","White Guavas","500 g bag","500 g bag","[]")
        for (bad in listOf(wire.replace("\"warnings\":[],",""), wire.replace("\"warnings\":[]","\"warnings\":{}"),
                wire.replace("\"warnings\":[]","\"warnings\":[\"usual_product_unavailable\"]"),
                wire.replace("\"warnings\":[]","\"warnings\":[\"generic_product_choice\",\"other\"]"),
                wire.replace("\"warnings\":[]","\"warnings\":[],\"warnings\":[]"),
                wire.replace("\"warnings\":[]","\"warnings\":[],\"substitution\":true"),
                wire.replace("\"score\":80","\"score\":80,\"matchWarning\":\"different_kind\""),
                wire.replace("\"score\":80","\"score\":\"80\""), wire.replace("\"score\":80","\"score\":0"),
                wire.replace("\"sources\":[\"search\"]","\"sources\":[\"orders\",\"search\"]"),
                tiedPrintedWire("guavas","Pink Guavas","White Guavas","500 g bag","500 g bag","[]",79))) {
            val parsed = runCatching { SwiggyMcpClient.parseRecommendationBatch(bad, expectMerchandiseEvidence=true).single() }
            assertNull(parsed.getOrNull()?.previewShelfRank)
        }
        assertNull(SwiggyMcpClient.parseRecommendationBatch(wire,expectMerchandiseEvidence=false).single().previewShelfRank)
        assertNull(SwiggyMcpClient.parseRecommendationBatch(wire,expectMerchandiseEvidence=true,checkoutDisabledProjection=false).single().previewShelfRank)
    }

    @Test fun falseConfirmationCannotHideMalformedWarningsOrContradictoryRankOnTheWire() {
        val parsed = prepareSwiggyMcpItems("two boxes of facial tissues") { null }.single()
        val wire = tiedPrintedWire(swiggyCatalogueLookup(parsed).first,"Facial Tissues","Facial Tissues",
            "100 pulls box","120 pulls box","[]",72).replace("\"score\":80","\"score\":100")
            .replace("\"requiresConfirmation\":true","\"requiresConfirmation\":false")
        for ((body, valid) in listOf(wire to true,
                wire.replace("\"warnings\":[],","") to false,
                wire.replace("\"warnings\":[]","\"warnings\":null") to false,
                wire.replace("\"warnings\":[]","\"warnings\":[\"unknown_warning\"]") to false,
                wire.replace("\"warnings\":[]","\"warnings\":[\"generic_product_choice\"]") to false,
                wire.replace("\"requiresConfirmation\":false","\"requiresConfirmation\":\"false\"") to false,
                wire.replace("\"score\":72","\"score\":94") to false,
                wire.replace("\"score\":100","\"score\":88") to false)) {
            val shelf = SwiggyMcpClient.parseRecommendationBatch(body, expectMerchandiseEvidence=true).single()
            assertTrue(shelf.fromSellerReply)
            val item = assessSwiggyIntentQuantity(parsed, shelf)
            val prior = privateStandardReviewLines(listOf(item),lines(listOf(item),listOf(shelf)))
            val row = privateListedAlternatives(listOf(item),listOf(shelf),prior).single()
            if (valid && listedAlternativesEnabled) assertSame(shelf.candidates.first(), row.selected)
            else assertNull(row.selected)
        }
    }

    @Test fun unclearAmountUnconfirmedOrConflictingShelfNeverDefaultsEvenIfPriced() {
        val a = phaseOneEdition("White Guavas", "500 g bag", "a", 'a', 7100)
        val b = phaseOneEdition("Pink Guavas", "500 g bag", "b", 'b', 8500)
        for (other in listOf(phaseOneEdition("Pink Guavas","1 kg bag","b",'b',7200),
                phaseOneEdition("Pink Guavas","500 g box","b",'b',7200)))
            verifyPrintedMenu("guavas", listOf(a,other), listOf(a,other), 1, preferred=null)
        verifyPrintedMenu("guavas", listOf(a,b), listOf(a,b), 1, preferred=null) { it.copy(requiresConfirmation=true) }
        verifyPrintedMenu("guavas", listOf(a,b), emptyList(), 1) { it.copy(usualProductUnavailable=true) }
        verifyPrintedMenu("guavas", listOf(a,b), emptyList(), 1) { it.copy(searchProductsUnavailable=true) }
        verifyPrintedMenu("guavas", listOf(a,b), emptyList(), 1) { it.copy(catalogueMatchUnverified=true) }
        val nectar = phaseOneEdition("Guava Nectar", "500 ml bottle", "nectar", 'c', 5500)
        verifyPrintedMenu("guavas", listOf(a,b,nectar), listOf(a,b), 1, preferred=null, suggested=nectar)
        val tissue = phaseOneEdition("Facial Tissues", "100 pulls box", "small", 'd', 6700)
        val otherUnit = phaseOneEdition("Facial Tissues", "120 sheets box", "large", 'e', 7300)
        verifyPrintedMenu("two boxes of facial tissues", listOf(tissue,otherUnit), listOf(tissue,otherUnit), 2, preferred=null)
    }

    @Test fun crossRowSellerFactCollisionNeverDefaultsEitherPrintedMenu() {
        val parsed = prepareSwiggyMcpItems("guavas and two boxes of facial tissues") { null }
        assertEquals(2, parsed.size)
        val stock = listOf(
            listOf(phaseOneEdition("White Guavas","500 g bag","a",'a',7100),
                phaseOneEdition("Pink Guavas","500 g bag","b",'b',8500)),
            listOf(phaseOneEdition("Facial Tissues","100 pulls box","c",'a',6700),
                phaseOneEdition("Facial Tissues","120 pulls box","d",'c',7300)),
        ).mapIndexed { i, choices -> Recommendations(choices, query=swiggyCatalogueLookup(parsed[i]).first) }
        val checked = parsed.mapIndexed { i, row -> assessSwiggyIntentQuantity(row,stock[i]) }
        val initial = privateStandardReviewLines(checked,lines(checked,stock))
        val result = privateListedAlternatives(checked,stock,initial)
        assertTrue(result.all { it.selected == null })
        if (listedAlternativesEnabled) assertTrue(result.all { it.offers.size == 2 })
    }

    @Test fun clearedOriginalThreeRowsContributeTheirPricedDefaultsOnFirstDisplay() {
        val source = "guavas and two boxes of facial tissues and one bottle of dishwashing liquid"
        val parsed = prepareSwiggyMcpItems(source) { null }
        assertEquals(3, parsed.size)
        val chosen = listOf(phaseOneEdition("White Guavas","500 g bag","white",'a',7100),
            phaseOneEdition("Facial Tissues","100 pulls box","small",'b',6700),
            phaseOneEdition("Lemon Dishwashing Liquid","500 ml bottle","lemon",'c',11600))
        val stock = listOf(listOf(phaseOneEdition("Pink Guavas","500 g bag","pink",'d',8500), chosen[0]),
            listOf(phaseOneEdition("Facial Tissues","120 pulls box","large",'e',7300), chosen[1]),
            listOf(chosen[2])).mapIndexed { i, offers ->
            Recommendations(offers, suggested=chosen[i].copy(), query=swiggyCatalogueLookup(parsed[i]).first)
        }
        val checked = parsed.mapIndexed { i, item -> assessSwiggyIntentQuantity(item, stock[i]) }
        val prior = privateStandardReviewLines(checked, lines(checked, stock))
        val shown = privateListedAlternatives(checked, stock, prior)
        if (!listedAlternativesEnabled) { assertEquals(prior, shown); return }
        val screen = swiggyInlinePackReviewScreen(shown, { _, _ -> error("first draw must not tap") },
            {}, {}, showPricedSubtotal=true)
        val quantities = listOf(1,2,1)
        chosen.forEachIndexed { i, candidate ->
            assertSame(candidate, shown[i].selected)
            assertEquals(quantities[i], shown[i].quantities[shown[i].offers.indexOf(candidate)])
            assertTrue(resolveSwiggyCartQuantity(checked[i], candidate) is SwiggyCartQuantityResolution.Held)
        }
        assertTrue(screen.message, screen.message.contains("Verified item subtotal: ₹321. Items still to review: 0."))
        assertNull(screen.primary)
        assertEquals("Add to cart", screen.blockedPrimaryLabel)
    }

    @Test fun differentProductAtSameWeightDoesNotVetoTheUniquePrintedSubject() {
        for ((source, title, other) in listOf(
            Triple("250 g coconut yogurt","Plain Coconut Yogurt","Strawberry Coconut Yogurt"),
            Triple("250 g of mawa","Plain Mawa","Mawa Sweets"),
            Triple("200 g noodles","Plain Noodles","Noodles Seasoning"),
        )) {
            val size = source.substringBefore(" g") + " g pack"
            val wanted = phaseOneEdition(title, size, "basic", 'a', 9000)
            val neighbour = phaseOneEdition(other, size, "different", 'b', 11500)
            for (shelf in listOf(listOf(wanted,neighbour),listOf(neighbour,wanted)))
                verifyPhaseOneChoice(source, shelf, wanted, 1, "physical_contents_unproven")
            verifyPhaseOneChoice(source, listOf(neighbour), null, 1)
        }
    }

    @Test fun phaseOneWrongWeightsConflictingSellerFactsWrongOuterAndCapStayOut() {
        val yogurt = phaseOneEdition("Plain Coconut Yogurt", "250 g tub", "y250", 'a', 11200)
        val large = phaseOneEdition("Plain Coconut Yogurt", "400 g tub", "y400", 'b', 16800)
        verifyPhaseOneChoice("250 g coconut yogurt", listOf(large), null, 1)
        verifyPhaseOneChoice("250 g coconut yogurt", listOf(yogurt.copy(variant = "400 g tub"), large), null, 1)
        val price = requireNotNull(yogurt.catalogueUnitPrice)
        verifyPhaseOneChoice("250 g coconut yogurt", listOf(yogurt, large), null, 1,
            suggested = yogurt.copy(catalogueUnitPrice = price.copy(amountPaise = price.amountPaise + 100)))
        val jar = phaseOneEdition("Kokum Syrup", "500 ml jar", "jar", 'c', 15100)
        val capped = phaseOneEdition("Kokum Syrup", "500 ml bottle", "bottle", 'd', 15100, cap = 1)
        verifyPhaseOneChoice("2 bottles of kokum syrup", listOf(jar), null, 2)
        verifyPhaseOneChoice("2 bottles of kokum syrup", listOf(capped), null, 2)
    }

    @Test fun printedEditionDoesNotConvertDimensionsDropProductWordsOrCountUnknownMultipacks() {
        val cases = listOf(
            Triple("500 g cold pressed olive oil", "Cold Pressed Olive Oil", "500 ml bottle"),
            Triple("250 g Roquefort blue cheese", "French Blue Cheese", "250 g tub"),
            Triple("6 cans of sparkling water", "Sparkling Water Multipack", "330 ml can"),
        )
        for ((source, title, label) in cases) {
            val candidate = phaseOneEdition(title, label, "negative", 'e', 5000, cap = 10)
            verifyPhaseOneChoice(source, listOf(candidate), null, 1)
        }
    }

    @Test fun mixedBasicListUsesOnlyTheChosenEditionsInTheReviewSubtotal() {
        val source = "Please bring 300 g of drumstick pods, 2 bottles of kokum syrup and a jar of mango pickle."
        val parsed = prepareSwiggyMcpItems(source) { null }
        val pods = phaseOneEdition("Fresh Drumstick Pods", "300 g pouch", "pods300", 'a', 4800)
        val smaller = phaseOneEdition("Fresh Drumstick Pods", "200 g pouch", "pods200", 'b', 3800)
        val syrup = phaseOneEdition("Kokum Syrup", "500 ml bottle", "syrup", 'c', 15100)
        val pickle = phaseOneEdition("Mango Pickle", "250 g jar", "pickle", 'd', 10300)
        val products = listOf(pods, syrup, pickle)
        assertEquals(3, parsed.size)
        val stock = parsed.zip(listOf(listOf(smaller,pods), listOf(syrup), listOf(pickle))).map { (p, offers) ->
            Recommendations(offers, query = swiggyCatalogueLookup(p).first)
        }
        val items = parsed.mapIndexed { i, p -> assessSwiggyIntentQuantity(p,stock[i]) }
        val prior = privateStandardReviewLines(items,lines(items,stock))
        val initial = privateListedAlternatives(items,stock,prior)
        assertTrue(initial.all { it.selected == null })
        if (!listedAlternativesEnabled) { assertEquals(prior, initial); return }
        var review = initial
        fun draw() = swiggyInlinePackReviewScreen(review, { index, candidate ->
            assertSame(products[index], candidate)
            review = review.mapIndexed { i, row -> if (i == index) row.copy(selected=candidate) else row }
        }, {}, {}, showPricedSubtotal = true)
        val screen = draw()
        assertEquals(listOf(1,2,1), review.map { it.quantities.single() })
        screen.rows.forEach { it.inlinePackChoices.single().onClick() }
        val picked = draw()
        assertTrue(picked.rows.all { it.inlinePackChoices.single().selected })
        assertTrue(picked.message, picked.message.contains("₹453"))
        assertNull(picked.primary)
        assertTrue(items.indices.all { resolveSwiggyCartQuantity(items[it], products[it]) is SwiggyCartQuantityResolution.Held })
    }

    @Test fun ordinaryPrintedChoiceFindsOneExactEditionOnSameProductShelf() {
        val cases = listOf(
            Triple("1 kg basmati rice", distinctEdition("Basmati Rice", "1 kg pouch", "Sunfield", "rice-1k", 'a'),
                distinctEdition("Basmati Rice", "500 g pouch", "Sunfield", "rice-500", 'b')),
            Triple("500 ml cranberry juice", distinctEdition("Cranberry Juice", "500 ml bottle", "Ridgeway", "juice-500", 'c'),
                distinctEdition("Cranberry Juice", "250 ml bottle", "Ridgeway", "juice-250", 'd')),
        )
        for ((source, exact, different) in cases) for (candidates in listOf(listOf(different, exact), listOf(exact, different))) {
            val parsed = prepareSwiggyMcpItems(source) { null }.single()
            val shelf = Recommendations(candidates, query = swiggyCatalogueLookup(parsed).first)
            val item = assessSwiggyIntentQuantity(parsed, shelf)
            val held = SwiggyCartQuantityResolution.Held("physical_contents_unproven")
            assertEquals(source, held, resolveSwiggyCartQuantity(item, exact))
            val prior = privateStandardReviewLines(listOf(item), lines(listOf(item), listOf(shelf)))
            val reading = SwiggyProductReadingOffer.printedListing(item, shelf)
            val shown = privateListedAlternatives(listOf(item), listOf(shelf), prior)
            if (!listedAlternativesEnabled) {
                assertNull(source, reading)
                assertEquals(source, prior, shown)
                continue
            }
            val actual = requireNotNull(reading) { source }
            assertSame(source, exact, actual.candidate)
            assertEquals(source, 1, actual.units)
            assertTrue(source, actual.belongsTo(item, exact))
            assertFalse(source, actual.belongsTo(item, exact.copy()))
            val review = shown.single()
            assertSame(source, exact, review.offers.single())
            assertEquals(source, listOf(1), review.quantities)
            assertNull(source, review.selected)
            assertTrue(source, review.needsChoice && review.canChooseIdentityOffer(0))
            assertEquals(source, held, resolveSwiggyCartQuantity(item, exact))
        }
    }

    @Test fun ordinaryPrintedChoiceRejectsAmbiguousOrUnverifiedMultiEditionShelves() {
        val source = "1 kg basmati rice"
        val exact = distinctEdition("Basmati Rice", "1 kg pouch", "Sunfield", "rice-1k", 'a')
        val smaller = distinctEdition("Basmati Rice", "500 g pouch", "Sunfield", "rice-500", 'b')
        val equal = distinctEdition("Basmati Rice", "1000 g pouch", "Sunfield", "rice-1000", 'c')
        val unrelated = distinctEdition("Rice Pulao Mix", "1 kg pouch", "Sunfield", "rice-mix", 'd')
        val health = distinctEdition("Vitamin C Tablets", "500 g pouch", "Market", "vitamin-500", 'e')
        val healthOther = distinctEdition("Vitamin C Tablets", "250 g pouch", "Market", "vitamin-250", 'f')
        fun reject(reason: String, text: String, a: RecommendationCandidate, b: RecommendationCandidate,
                   decorate: (Recommendations) -> Recommendations = { it }) {
            val parsed = prepareSwiggyMcpItems(text) { null }.single()
            val shelf = decorate(Recommendations(listOf(a, b), query = swiggyCatalogueLookup(parsed).first))
            val item = assessSwiggyIntentQuantity(parsed, shelf)
            assertNull(reason, SwiggyProductReadingOffer.printedListing(item, shelf))
        }
        reject("equivalent sizes on two independent SKUs", source, exact, equal)
        reject("unrelated merchandise at the requested weight", source, unrelated, smaller)
        reject("specific package is not a free choice", "one 1 kg box of basmati rice", exact, smaller)
        reject("different maker", "1 kg Ridgeway basmati rice", exact, smaller)
        reject("unproved dietary constraint", "1 kg basmati rice without salt", exact, smaller)
        reject("health product", "500 g vitamin C tablets", health, healthOther)
        reject("contradictory variant", source, exact.copy(variant = "2 kg pouch"), smaller)
        reject("missing exact listing receipt", source, exact.copy(catalogueListingIdentity = null), smaller)
        reject("missing competing size evidence", source, exact, smaller.copy(catalogueQuantity = null))
        reject("missing current price", source, exact.copy(catalogueUnitPrice = null), smaller)
        reject("missing purchase limit", source, exact.copy(cataloguePurchaseLimit = null), smaller)
        reject("unavailable search", source, exact, smaller) { it.copy(searchProductsUnavailable = true) }
        reject("unverified match", source, exact, smaller) { it.copy(catalogueMatchUnverified = true) }
    }

    private fun echoedEdition(parent: String, printed: String, maker: String, sku: String,
                              key: Char, childTitle: String = printed): RecommendationCandidate {
        val fact = "sf1:" + key.toString().repeat(64)
        val candidate = edition(parent, sku, childTitle, printed, 6900, fact = fact)
        return candidate.copy(
            catalogueBrand = SwiggyMcpClient.CatalogueBrandEvidence(maker, candidate.spinId, sku, "search_variation"),
            catalogueListingIdentity = SwiggyMcpClient.CatalogueListingIdentity(candidate.spinId, sku, fact, parent, childTitle),
        )
    }

    @Test fun echoedChildAndRepeatedSiblingOfferOneUnselectedPhysicalEdition() {
        val cases = listOf(
            Triple("1 kg basmati rice", echoedEdition("Basmati Rice", "1 kg pouch", "Sunfield", "rice-echo", 'a'),
                distinctEdition("Basmati Rice", "500 g pouch", "Sunfield", "rice-repeat", 'b')),
            Triple("500 ml cranberry juice", echoedEdition("Cranberry Juice", "500 ml bottle", "Ridgeway", "juice-echo", 'c'),
                distinctEdition("Cranberry Juice", "250 ml bottle", "Ridgeway", "juice-repeat", 'd')),
        )
        for ((source, exact, smaller) in cases) for (candidates in listOf(listOf(exact, smaller), listOf(smaller, exact))) {
            val parsed = prepareSwiggyMcpItems(source) { null }.single()
            val recommendation = Recommendations(candidates, suggested = smaller, query = swiggyCatalogueLookup(parsed).first)
            val item = assessSwiggyIntentQuantity(parsed, recommendation)
            val prior = privateStandardReviewLines(listOf(item), lines(listOf(item), listOf(recommendation)))
            val held = resolveSwiggyCartQuantity(item, exact)
            assertTrue(source, held is SwiggyCartQuantityResolution.Held)
            assertNull(source, prior.single().selected)
            val reading = SwiggyProductReadingOffer.printedListing(item, recommendation)
            val shown = privateListedAlternatives(listOf(item), listOf(recommendation), prior)
            if (!listedAlternativesEnabled) {
                assertNull(source, reading)
                assertEquals(source, prior, shown)
                continue
            }
            val actual = requireNotNull(reading) { source }
            assertSame(source, exact, actual.candidate)
            assertEquals(source, 1, actual.units)
            assertTrue(source, actual.belongsTo(item, exact))
            assertFalse(source, actual.belongsTo(item, exact.copy()))
            val line = shown.single()
            assertSame(source, exact, line.offers.single())
            assertEquals(source, listOf(1), line.quantities)
            assertNull(source, line.selected)
            assertTrue(source, line.needsChoice && line.canChooseIdentityOffer(0))
            val taps = mutableListOf<RecommendationCandidate?>()
            val screen = swiggyInlinePackReviewScreen(shown, { index, offer ->
                assertEquals(0, index)
                taps += offer
            }, {}, {}, showPricedSubtotal = true)
            assertNull(source, screen.primary)
            val row = screen.rows.single()
            assertTrue(source, row.detail.orEmpty().contains(swiggyUnitAndLinePrice(6900, 6900, 1)))
            val button = row.inlinePackChoices.single()
            assertFalse(source, button.selected)
            button.onClick()
            assertSame(source, exact, taps.single())
            assertEquals(source, held, resolveSwiggyCartQuantity(item, exact))
        }
    }

    @Test fun echoedEditionCannotBorrowIdentityPriceOrAnUnrequestedForm() {
        val source = "1 kg basmati rice"
        val exact = echoedEdition("Basmati Rice", "1 kg pouch", "Sunfield", "rice-echo", 'a')
        val smaller = distinctEdition("Basmati Rice", "500 g pouch", "Sunfield", "rice-repeat", 'b')
        val identity = requireNotNull(exact.catalogueListingIdentity)
        val cases = listOf(
            Triple("foreign bound parent", exact.copy(catalogueListingIdentity = identity.copy(productTitle = "Couscous")), smaller),
            Triple("foreign bound edition title", exact.copy(catalogueListingIdentity = identity.copy(editionTitle = "1 kg box")), smaller),
            Triple("conflicting owned child field", echoedEdition("Basmati Rice", "1 kg pouch", "Sunfield", "rice-child", 'e',
                childTitle = "1 kg box").copy(label = exact.label), smaller),
            Triple("stale seller fact", exact.copy(catalogueListingIdentity = identity.copy(sellerFact = "sf1:" + "e".repeat(64))), smaller),
            Triple("foreign maker witness", exact.copy(catalogueBrand = exact.catalogueBrand!!.copy(skuId = "other")), smaller),
            Triple("stale price", exact.copy(catalogueUnitPrice = smaller.catalogueUnitPrice), smaller),
            Triple("duplicate normalized match", exact,
                distinctEdition("Basmati Rice", "1000 g pouch", "Sunfield", "rice-equivalent", 'f')),
            Triple("unrequested processed product",
                echoedEdition("Frozen Basmati Rice", "1 kg pouch", "Sunfield", "rice-frozen", 'e'), smaller),
            Triple("competing maker", exact, distinctEdition("Basmati Rice", "500 g pouch", "Harbor", "rice-other", 'c')),
            Triple("competing product", exact, distinctEdition("Basmati Rice Pulao Mix", "500 g pouch", "Sunfield", "rice-mix", 'd')),
        )
        for ((reason, candidate, neighbor) in cases) {
            val parsed = prepareSwiggyMcpItems(source) { null }.single()
            val recommendation = Recommendations(listOf(candidate, neighbor), query = swiggyCatalogueLookup(parsed).first)
            val item = assessSwiggyIntentQuantity(parsed, recommendation)
            val prior = privateStandardReviewLines(listOf(item), lines(listOf(item), listOf(recommendation)))
            assertNull(reason, SwiggyProductReadingOffer.printedListing(item, recommendation))
            assertEquals(reason, prior, privateListedAlternatives(listOf(item), listOf(recommendation), prior))
        }
    }

    private fun repeatedPack(title: String, printed: String, maker: String?, sku: String,
                             boundParent: Boolean = false): RecommendationCandidate {
        val spin = "printed-$sku"
        val fact = "sf1:" + "d".repeat(64)
        val wire = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"displayName":"$title","quantityDescription":"$printed"}}"""
        return RecommendationCandidate(spin, "$title · $printed", variant = printed, skuId = sku,
            catalogueQuantity = CatalogueQuantityEvidence(1,"search_variation",spin,sku,
                CatalogueQuantityFields(quantityDescription = printed)),
            catalogueIngredients = requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(wire).parseStrict(),spin,sku,emptySet())),
            catalogueBrand = maker?.let { SwiggyMcpClient.CatalogueBrandEvidence(it,spin,sku,"search_variation") },
            catalogueUnitPrice = SwiggyShelfUnitPrice(spin,sku,4500),
            cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(spin,sku,4),
            catalogueSellerFact = fact, merchandiseEvidenceRequested = true,
            catalogueListingIdentity = if (boundParent) SwiggyMcpClient.CatalogueListingIdentity(
                spin,sku,fact,title,title) else null)
    }

    @Test fun declaredNetEditionRejectsMissingConflictDietMultipackAndOtherGoods() {
        val dal = netListing("Moong Dal", "dal-250", "250 g", "Net Weight 250 g", variant = "250 g")
        val milk = netListing("Toned Milk", "milk-500", "500 ml", "Net Volume 500 ml",
            fact = "sf1:" + "a".repeat(64))
        fun assertNoReading(reason: String, request: String, product: RecommendationCandidate,
                            companions: List<RecommendationCandidate> = emptyList()) {
            val products = listOf(product) + companions
            val parsed = prepareSwiggyMcpItems(request) { null }
            assertFalse("$reason did not parse", parsed.isEmpty())
            for (row in parsed) {
                val shelf = Recommendations(products, suggested = products.first(),
                    query = swiggyCatalogueLookup(row).first)
                val item = assessSwiggyIntentQuantity(row, shelf)
                assertNull(reason, policy.printedListingUnits(item, shelf, product))
                if (parsed.size != 1) continue
                val rows = listOf(item)
                val shelves = listOf(shelf)
                val prior = privateStandardReviewLines(rows, lines(rows, shelves))
                assertEquals(reason, prior, privateListedAlternatives(rows, shelves, prior))
            }
        }
        assertNoReading("no price", "250 g moong dal", dal.copy(catalogueUnitPrice = null))
        assertNoReading("no seller fact", "250 g moong dal", dal.copy(catalogueSellerFact = null))
        assertNoReading("no purchase cap", "250 g moong dal", dal.copy(cataloguePurchaseLimit = null))
        assertNoReading("no child title", "250 g moong dal", dal.copy(catalogueIngredients = null))
        assertNoReading("quantity bound to another sku", "250 g moong dal",
            dal.copy(catalogueQuantity = dal.catalogueQuantity!!.copy(skuId = "other-sku")))
        assertNoReading("child and net disagree", "250 g moong dal",
            netListing("Moong Dal", "dal-mismatch", "250 g", "Net Weight 500 g", variant = "250 g"))
        assertNoReading("parent measure conflicts", "250 g moong dal",
            netListing("Moong Dal 500 g", "dal-parent-500", "250 g", "Net Weight 250 g", variant = "250 g"))
        assertNoReading("weight labelled as volume", "250 g moong dal",
            netListing("Moong Dal", "dal-volume", "250 g", "Net Volume 250 g", variant = "250 g"))
        assertNoReading("extra pack field", "250 g moong dal",
            netListing("Moong Dal", "dal-pack", "250 g", "Net Weight 250 g", variant = "250 g", packSize = "1 kg"))
        assertNoReading("dose", "250 g moong dal",
            netListing("Moong Dal", "dal-dose", "250 g", "Net Weight 250 g", variant = "250 g", sellerSubtitle = "Dose 250 g"))
        assertNoReading("capacity", "500 ml milk",
            netListing("Toned Milk", "milk-capacity", "500 ml", "Net Volume 500 ml", sellerSubtitle = "Capacity 2 L",
                fact = "sf1:" + "b".repeat(64)))
        assertNoReading("object specification", "250 g moong dal",
            netListing("Moong Dal", "dal-jar", "250 g jar", "Net Weight 250 g"))
        assertNoReading("unknown net role", "250 g moong dal",
            netListing("Moong Dal", "dal-unknown", "250 g", "Net Quantity 250 g", variant = "250 g"))
        assertNoReading("multipack child", "250 g moong dal",
            netListing("Moong Dal", "dal-multi", "2 x 250 g", "Net Weight 250 g", variant = "2 x 250 g"))
        assertNoReading("second sale unit", "250 g moong dal", dal, companions = listOf(
            netListing("Moong Dal", "dal-500", "500 g", "Net Weight 500 g", variant = "500 g", fact = "sf1:" + "9".repeat(64))))
        for (request in listOf("500 g moong dal", "1 kg moong dal", "0.25 kg moong dal", "2 moong dal",
            "2 x 250 g moong dal", "250 g organic moong dal")) {
            assertNoReading(request, request, dal)
        }
        for (request in listOf("500 ml lactose-free milk", "500 ml milk without sugar", "1 L milk", "two 500 ml milk")) {
            assertNoReading(request, request, milk)
        }
        assertNoReading("cleaner containing milk", "500 ml milk",
            netListing("Milk Cleaner", "milk-cleaner", "500 ml", "Net Volume 500 ml", fact = "sf1:" + "7".repeat(64)))
        assertNoReading("powder containing milk", "250 g milk",
            netListing("Milk Powder", "milk-powder", "250 g", "Net Weight 250 g", variant = "250 g", fact = "sf1:" + "8".repeat(64)))
        assertNoReading("arbitrary brand", "500 ml milk",
            netListing("Amul Milk", "amul-milk", "500 ml", "Net Volume 500 ml", fact = "sf1:" + "6".repeat(64)))
        assertNoReading("mixed nouns", "250 g moong dal",
            netListing("Moong Dal and Rice", "dal-mix", "250 g", "Net Weight 250 g", variant = "250 g"))
        assertNoReading("other food", "250 g moong dal",
            netListing("Toor Dal", "toor-250", "250 g", "Net Weight 250 g", variant = "250 g", fact = "sf1:" + "5".repeat(64)))
    }
}
