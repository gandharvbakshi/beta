package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.automation.ParsedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SwiggyInlineBasketReviewTest {
    private fun offer(id: String, name: String, size: String, paise: Long? = null) =
        RecommendationCandidate(spinId = "spin-$id", skuId = id, label = name, variant = size,
            catalogueUnitPrice = paise?.let { SwiggyShelfUnitPrice("spin-$id", id, it) })
    private val tea = offer("tea", "Ground tea", "200 g pack", 12500)
    private val large = offer("large", "Ground tea", "500 g pack")
    private val label = "Ground tea · 200 g pack · ₹125 each · ₹250 for 2"
    private val unknown = "Ground tea · 500 g pack · Price not shown by shop."
    private fun screen(vararg rows: SwiggyPackReviewLine) =
        swiggyInlinePackReviewScreen(rows.toList(), { _, _ -> }, {}, {})

    private fun packetPreview(count: Int? = 2, price: SwiggyShelfUnitPrice? = SwiggyShelfUnitPrice("spin-nuts","nuts",4300)) :
            Pair<RecommendationCandidate, SwiggyPackReviewLine> {
        val source = "do packet peanuts"
        val candidate = offer("nuts","Peanuts","200 g").copy(catalogueUnitPrice = price,
            catalogueQuantity = CatalogueQuantityEvidence(1,"search_variation","spin-nuts","nuts",
                CatalogueQuantityFields(variantName = "200 g")),
            catalogueIngredients = sellerTitleFixture("spin-nuts","nuts","Peanuts","200 g"))
        val row = assessSwiggyIntentQuantity(prepareSwiggyMcpItems(source) { null }.single(),
            SwiggyMcpClient.Recommendations(listOf(candidate)))
        assertTrue("Expected a genuine two-packet proposal: ${resolveSwiggyCartQuantity(row,candidate)}",
            (resolveSwiggyCartQuantity(row,candidate) as? SwiggyCartQuantityResolution.RetailProposal)?.cartUnits == 2)
        val ranked = SwiggyPackReviewLine(0,source,listOf(candidate),candidate,false,listOf("old label"),listOf(count))
        return candidate to privateStandardReviewLines(listOf(row),listOf(ranked)).single()
    }

    @Test fun privatePacketSuggestionRequiresAnExplicitChoiceAndOnlyItsVerifiedPacksEnterTheSubtotal() {
        val (candidate, line) = packetPreview()
        assertNull(line.selected)
        assertTrue(line.needsChoice)
        val held = SwiggyPackReviewLine(1,"soap",emptyList(),null,false,emptyList(),emptyList())
        val exact = SwiggyPackReviewLine(2,"Tea",listOf(tea),tea,false,listOf(label),listOf(2))
        var tapped: RecommendationCandidate? = null
        fun view(lines: List<SwiggyPackReviewLine>) = swiggyInlinePackReviewScreen(lines,
            { index, chosen -> assertEquals(0,index); tapped = chosen }, {}, {}, showPricedSubtotal = true)
        val start = view(listOf(line,held,exact))
        val choice = start.rows.first().inlinePackChoices.single()
        for (part in listOf("Yes, I want 2 pack", "200 g", "₹43 each", "₹86 for 2")) assertTrue(choice.label, choice.label.contains(part))
        assertFalse(choice.selected)
        assertTrue(start.message.contains("₹250. Items still to review: 2"))
        choice.onClick()
        assertSame(candidate,tapped)
        assertFalse(view(listOf(line,held,exact)).rows.first().inlinePackChoices.single().selected)
        assertFalse(view(listOf(line.copy(selected = candidate.copy()),held,exact)).rows.first().inlinePackChoices.single().selected)
        val retained = line.copy(selected=tapped)
        val partial = view(listOf(retained,held,exact))
        assertTrue(partial.rows.first().inlinePackChoices.single().selected)
        assertTrue(partial.message.contains("₹336. Items still to review: 1"))
        val complete = view(listOf(retained,exact))
        assertTrue(complete.message.contains("₹336. Items still to review: 0"))
        assertEquals("Add to cart",complete.blockedPrimaryLabel)
        assertNull(complete.primary)
    }

    @Test fun privatePacketPriceAndCountMustBelongToThisExactOfferBeforeItCanBeSelected() {
        for (line in listOf(packetPreview(1).second, packetPreview(null).second, packetPreview(price=null).second,
                            packetPreview(price=SwiggyShelfUnitPrice("other","nuts",4300)).second)) {
            assertTrue(line.offers.isEmpty())
            val state = swiggyInlinePackReviewScreen(listOf(line), { _, _ -> error("unverified offer") },
                {}, {}, showPricedSubtotal=true)
            assertTrue(state.rows.single().inlinePackChoices.isEmpty())
            assertTrue(state.message.contains("not available yet. Items still to review: 1"))
        }
    }

    @Test fun identityChoiceStartsUntickedAndOnlyVerifiedSelectedRowsContributeToSubtotal() {
        val original = "two packs of breakfast tea"
        val line = SwiggyPackReviewLine(4,"Tea",listOf(tea),null,false,listOf("arbitrary displayed suggestion"),listOf(2),
            originalProductRequest = original)
        val rice = offer("rice","Rice","1 kg",5500)
        val known = SwiggyPackReviewLine(7,"Rice",listOf(rice),rice,false,listOf("Rice"),listOf(1))
        var selected: RecommendationCandidate? = null
        fun draw() = swiggyInlinePackReviewScreen(listOf(line.copy(selected=selected),known),
            { i,c -> assertEquals(4,i); selected=c },{},{})
        val initial = draw()
        assertEquals("You asked for: $original",initial.rows.first().title)
        val choice = initial.rows.first().inlinePackChoices.single()
        assertFalse(choice.selected)
        val listing = "Shop sells: Ground tea · 200 g pack — ₹125 each · ₹250 for 2"
        assertEquals(listing, initial.rows.first().detail)
        assertEquals("Yes, I want Ground tea · 200 g pack", choice.label)
        assertFalse(choice.label.contains("₹"))
        assertTrue(initial.message.contains("subtotal: ₹55."))
        assertTrue(initial.message.contains("still to review: 1"))
        assertTrue(initial.caption.contains("yes to"))
        choice.onClick()
        val picked = draw()
        assertTrue(picked.rows.first().inlinePackChoices.single().selected)
        assertEquals(listing, picked.rows.first().detail)
        assertEquals(choice.label, picked.rows.first().inlinePackChoices.single().label)
        assertTrue(picked.message.contains("subtotal: ₹305."))
        assertTrue(picked.message.contains("still to review: 0"))
        assertTrue(picked.caption.contains("Review your items"))
        assertFalse(picked.caption.contains("yes", ignoreCase = true))
        assertNull(picked.primary)
        assertEquals("Add to cart",picked.blockedPrimaryLabel)
    }

    @Test fun identityChoiceWithNoBoundPriceOrQuantityShowsListingAndEditOrRemoveOnly() {
        for ((candidate,count) in listOf(large to 1, tea.copy(skuId="changed") to 2, tea to null, tea to 0, tea to 21)) {
            val line = SwiggyPackReviewLine(4,"Tea",listOf(candidate),candidate,true,listOf("unsafe stale ₹999"),listOf(count),
                originalProductRequest="my breakfast tea")
            var edited: Int? = null
            var removed: Int? = null
            val view = swiggyInlinePackReviewScreen(listOf(line), { i,c -> assertNull(c); removed=i }, {}, {}, onEdit={ edited=it })
            val row = view.rows.single()
            assertTrue(row.inlinePackChoices.isEmpty())
            assertTrue(row.detail.orEmpty().contains("Shop sells:"))
            assertFalse(row.detail.orEmpty().contains("999"))
            if (candidate.catalogueUnitPrice?.belongsTo(candidate) != true)
                assertTrue(row.detail.orEmpty().endsWith("Price not confirmed. This item can’t be added."))
            assertTrue(view.message.contains("subtotal: not available yet"))
            assertTrue(view.message.contains("still to review: 1"))
            assertEquals("Edit my list", row.action?.label)
            assertEquals("Remove Tea", row.secondaryAction?.label)
            assertTrue(view.choices.isEmpty())
            requireNotNull(row.action).onClick()
            requireNotNull(row.secondaryAction).onClick()
            assertEquals(4,edited)
            assertEquals(4,removed)
            assertNull(view.primary)
        }
    }

    @Test fun blockedIdentityWithoutOffersShowsNoInventedShopListing() {
        val empty = SwiggyPackReviewLine(3, "Tea", emptyList(), null, true, emptyList(), emptyList(),
            originalProductRequest = "tea bags")
        val screen = swiggyInlinePackReviewScreen(listOf(empty), { _,_ -> }, {}, {}, onEdit = {})
        val row = screen.rows.single()
        assertEquals("You asked for: tea bags", row.title)
        assertEquals("No matching shop item was confirmed.", row.detail)
        assertTrue(screen.message.contains("Items without a confirmed offer: 1."))
        assertFalse(screen.message.contains("Product choice needed"))
        assertTrue(screen.caption.contains("Edit your list or remove"))
        assertFalse(screen.caption.contains("yes", ignoreCase = true))
        assertTrue(row.inlinePackChoices.isEmpty())
        assertEquals("Edit my list", row.action?.label)
        assertEquals("Remove Tea", row.secondaryAction?.label)
        assertTrue(screen.choices.isEmpty())
        assertNull(screen.primary)
    }

    @Test fun mixedBlockedIdentityAndPackChoiceKeepTheirOwnGuidance() {
        val blocked = SwiggyPackReviewLine(0, "Tea", emptyList(), null, true, emptyList(), emptyList(),
            originalProductRequest = "tea bags")
        val packs = SwiggyPackReviewLine(1, "Ground tea", listOf(tea,large), null, true, listOf(label,unknown), listOf(1,1))
        val mixed = screen(blocked,packs)
        assertTrue(mixed.caption.contains("Remove the items without a confirmed offer"))
        assertTrue(mixed.caption.contains("say its size"))
        assertFalse(mixed.caption.contains("yes", ignoreCase = true))
        assertTrue(mixed.message.contains("Pack choice needed: 1."))
        assertFalse(mixed.message.contains("Product choice needed"))
    }

    @Test fun listedSaleUnitRequiresExplicitChoiceAndStillDisclosesUnknownPhysicalCount() {
        for (rate in listOf(null, 4500L)) {
            val carton = offer("juice", "Apple Juice Tetra Pack", "500 ml", rate)
            // A one-option shelf must not auto-tick this even if a caller omitted needsChoice.
            val line = SwiggyPackReviewLine(0, "One tetra pack of apple juice", listOf(carton), null, false,
                listOf("${carton.label} · ${carton.variant} · ${swiggyPackPriceLine(1, carton, null)}"), listOf(1), saleUnitOnly = true)
            val held = SwiggyPackReviewLine(1, "Oats", emptyList(), null, false, emptyList(), emptyList())
            var chosen: RecommendationCandidate? = null
            fun render() = swiggyInlinePackReviewScreen(listOf(line.copy(selected = chosen), held),
                { index, candidate -> assertEquals(0, index); chosen = candidate }, {}, {})
            val initial = render()
            val action = initial.rows.first().inlinePackChoices.single()
            assertFalse(action.selected)
            assertTrue(action.label.contains("Choose one sale unit as listed"))
            assertTrue(action.label.contains("500 ml"))
            assertTrue(action.label.contains("does not confirm how many individual containers"))
            assertTrue(action.label.contains(if (rate == null) "Price not shown by shop" else "₹45 each"))
            assertNull(initial.primary)
            assertEquals("Add to cart", initial.blockedPrimaryLabel)
            action.onClick()
            assertSame(carton, chosen)
            val after = render()
            assertEquals(if (rate == null) "Price unavailable" else "Sale unit selected", after.rows.first().badge)
            val selected = after.rows.first().inlinePackChoices.single()
            assertTrue(selected.selected)
            assertEquals(action.label, selected.label)
            assertTrue(after.rows.first().detail.orEmpty().contains("does not confirm how many individual containers"))
            assertEquals(SwiggyStepTone.AMBER, after.rows.first().tone)
            assertTrue(after.message.contains("has not confirmed the physical container count"))
            val justPicked = screen(line.copy(selected = chosen))
            assertFalse(justPicked.message.contains("Every item has a pack, quantity and displayed price"))
            assertTrue(justPicked.message.contains("has not confirmed the physical container count"))
            assertNull(justPicked.primary)
            assertEquals("No match", after.rows.last().badge)
            assertNull(after.primary)
            assertEquals("Add to cart", after.blockedPrimaryLabel)
            assertTrue(screen(line.copy(quantities = listOf(2))).rows.single().inlinePackChoices.isEmpty())
        }
    }

    @Test fun allRowsAndInlineActionsRemainOnOnePreview() {
        val changes = mutableListOf<Pair<Int, RecommendationCandidate?>>()
        var spoke = 0
        var cancelled = 0
        val screen = swiggyInlinePackReviewScreen(listOf(
            SwiggyPackReviewLine(3, "Tea", listOf(tea, large), null, true, listOf(label, unknown), listOf(2, 1)),
            SwiggyPackReviewLine(6, "Rice", emptyList(), null, false, emptyList(), emptyList()),
            SwiggyPackReviewLine(9, "Hotel tea", listOf(large), large, false, listOf(unknown), listOf(1)),
        ), { index, candidate -> changes += index to candidate }, { spoke++ }, { cancelled++ }, "Try a different size.")
        assertEquals(listOf("Tea", "Rice", "Hotel tea"), screen.rows.map { it.title })
        assertEquals(listOf("Choose a pack", "No match", "Price unavailable"), screen.rows.map { it.badge })
        val options = screen.rows.first().inlinePackChoices
        assertEquals(listOf(label, unknown), options.map { it.label })
        assertTrue(options.none { it.selected })
        assertEquals(unknown, screen.rows.last().detail)
        assertTrue(screen.message.contains("Try a different size."))
        assertNull(screen.primary)
        assertEquals("Add to cart", screen.blockedPrimaryLabel)
        assertTrue(changes.isEmpty())
        options.last().onClick()
        assertEquals(3, changes.single().first)
        assertSame(large, changes.single().second)
        screen.rows.forEach { requireNotNull(it.action).onClick() }
        assertEquals(listOf(3 to null, 6 to null, 9 to null), changes.drop(1))
        requireNotNull(screen.secondary).onClick()
        assertTrue(screen.caption.isNotBlank())
        assertEquals("Close preview", screen.tertiary?.label)
        requireNotNull(screen.tertiary).onClick()
        requireNotNull(screen.cancel).invoke()
        assertEquals(1, spoke)
        assertEquals(2, cancelled)
    }

    @Test fun singletonAndCurrentExplicitChoiceShowPriceButNeverEnableAdd() {
        val ready = screen(SwiggyPackReviewLine(0, "Tea", listOf(tea), null, false, listOf(label), listOf(2)),
            SwiggyPackReviewLine(1, "Other tea", listOf(large, tea), tea, false, listOf(unknown, label), listOf(1, 2)))
        assertTrue(ready.message.startsWith("Preview only."))
        assertTrue(ready.rows.all { it.detail == label && it.inlinePackChoices.isEmpty() })
        assertNull(ready.primary)
        assertEquals("Add to cart", ready.blockedPrimaryLabel)
        assertNull(screen().primary)
        assertFalse(screen().message.startsWith("Preview only. Every item"))
    }

    @Test fun changedOfferOrMissingPriceCannotBeDescribedAsReady() {
        val changed = screen(SwiggyPackReviewLine(0, "Tea", listOf(large), tea, false, listOf(unknown), listOf(1)))
        assertEquals("Choose a pack", changed.rows.single().badge)
        assertFalse(changed.rows.single().inlinePackChoices.single().selected)
        val mismatched = tea.copy(catalogueUnitPrice = SwiggyShelfUnitPrice("spin-other", "other", 12500))
        val price = screen(SwiggyPackReviewLine(1, "Tea", listOf(mismatched), mismatched, false, listOf(label), listOf(2)))
        assertEquals("Price unavailable", price.rows.single().badge)
        assertFalse(price.rows.single().detail.orEmpty().contains("₹"))
        assertNull(price.primary)
        val badLabels = screen(SwiggyPackReviewLine(2, "Tea", listOf(tea, large), null, true, listOf(label), listOf(2, 1)))
        assertTrue(badLabels.rows.single().inlinePackChoices.isEmpty())
        assertFalse(badLabels.message.contains("Every item has"))
    }

    @Test fun choosingSecondRadioRetainsAllOptionsAndMarksOnlyCurrentSnapshot() {
        var picked: RecommendationCandidate? = null
        val line = SwiggyPackReviewLine(0, "Tea", listOf(large, tea), null, true,
            listOf(unknown, label), listOf(1, 2))
        fun redraw() = swiggyInlinePackReviewScreen(listOf(line.copy(selected = picked)),
            { _, offer -> picked = offer }, {}, {})
        val initial = redraw()
        assertTrue(initial.rows.single().inlinePackChoices.none { it.selected })
        initial.rows.single().inlinePackChoices[1].onClick()
        val ready = redraw()
        assertEquals(listOf(false, true), ready.rows.single().inlinePackChoices.map { it.selected })
        assertEquals("Pack selected", ready.rows.single().badge)
        assertTrue(ready.message.startsWith("Preview only."))
        assertNull(ready.primary)
        ready.rows.single().inlinePackChoices[0].onClick()
        val blocked = redraw()
        assertEquals(listOf(true, false), blocked.rows.single().inlinePackChoices.map { it.selected })
        assertEquals("Price unavailable", blocked.rows.single().badge)
        assertTrue(blocked.message.contains("Price unavailable: 1."))
    }

    @Test fun boundUnitPriceWithoutVerifiedQuantityCannotClaimALinePrice() {
        for (count in listOf(null, 0, 101)) {
            val held = screen(SwiggyPackReviewLine(5, "Tea", listOf(tea), tea, false,
                listOf(label), listOf(count)))
            assertEquals("Quantity unavailable", held.rows.single().badge)
            assertTrue(held.message.contains("Quantity unavailable: 1."))
            assertTrue(held.rows.single().detail.orEmpty().contains("₹125 each"))
            assertFalse(held.rows.single().detail.orEmpty().contains("₹250"))
            assertFalse(held.message.contains("Every item has"))
            assertNull(held.primary)
        }
    }

    @Test fun ownedParentTitleWarnsOnlyWhenAPreselectedNounActuallyDiffers() {
        val plural = merchandise("plural", "Zibble Wafers", parent = "Zibble Wafers", edition = "Zibble Wafers")
        val extra = merchandise("extra", "Garden Zibble Wafers", parent = "Garden Zibble Wafers")
        val sized = merchandise("sized", "Zibble Wafers", boundTitle = "500 g", parent = "Zibble Wafers")
        val branded = merchandise("nimbus", "Nimbus", parent = "Nimbus").copy(catalogueBrand =
            SwiggyMcpClient.CatalogueBrandEvidence("Nimbus Snacks", "spin-nimbus", "nimbus", "search_variation"))
        for ((text, offer) in listOf("zibble wafer" to plural, "zibble wafers" to extra, "zibble wafers" to sized, "nimbus" to branded)) {
            assertEligibleExact(text, offer)
            val line = project(text, offer)
            assertSame(text, offer, line.selected)
            assertFalse(line.needsChoice)
            val view = swiggyInlinePackReviewScreen(listOf(line), { _, _ -> }, {}, {})
            assertEquals("Pack selected", view.rows.single().badge)
            assertTrue(view.rows.single().inlinePackChoices.isEmpty())
            assertNull(view.primary)
        }
        val repeated = SwiggyMcpClient.reconcileCatalogueVetoes(listOf(
            SwiggyMcpClient.Recommendations(listOf(sized)),
            SwiggyMcpClient.Recommendations(listOf(sized.copy())),
        )).map { it.candidates.single() }
        assertEquals(sized.catalogueListingIdentity, repeated[0].catalogueListingIdentity)
        assertEquals(sized.catalogueListingIdentity, repeated[1].catalogueListingIdentity)
        assertFalse(repeated[0].catalogueListingIdentityInvalid)
        assertSame(repeated[0], project("zibble wafers", repeated[0]).selected)
    }

    @Test fun sizeOnlyChildStaysVisibleButAnAffirmativelyDifferentParentIsRemoved() {
        val powder = merchandise("powder", "Zibble Wafers Powder", boundTitle = "500 g", parent = "Zibble Wafers Powder")
        val relation = merchandise("relation", "Powder for Zibble Wafers", boundTitle = "500 g pack",
            parent = "Powder for Zibble Wafers", edition = "Zibble Wafers")
        val childOnly = merchandise("child", "Zibble Wafers", boundTitle = "500 g")
        for (offer in listOf(powder, relation)) {
            assertEligibleExact("zibble wafers", offer)
            val line = project("zibble wafers", offer)
            assertNull(line.selected)
            assertTrue(line.offers.isEmpty())
            assertTrue(line.needsChoice)
        }
        assertEligibleExact("zibble wafers", childOnly)
        val held = project("zibble wafers", childOnly)
        assertNull(held.selected)
        assertSame(childOnly, held.offers.single())
        assertTrue(held.needsChoice)
        val keptChoice = extraWords()
        val legitimate = project("zibble wafers", listOf(keptChoice, powder, childOnly), keptChoice)
        assertSame(keptChoice, legitimate.selected)
        assertEquals(listOf(keptChoice, childOnly), legitimate.offers)
        val choices = swiggyInlinePackReviewScreen(listOf(legitimate), { _, _ -> }, {}, {}).rows.single().inlinePackChoices
        assertEquals(listOf(true, false), choices.map { it.selected })
        assertTrue(choices.all { "500 g" in it.label && "stale" !in it.label })
    }

    @Test fun privateOrdinaryReviewOmitsProvenWrongKindsNotJustTheirDefaults() {
        val examples = listOf(
            Triple("wheat bread", "Whole Wheat Bread", listOf("Whole Wheat Bread Crumbs", "Toasted Wheat Bread Crumbs")),
            Triple("cornflakes", "Golden Cornflakes", listOf("Haldiram’s Cornflakes Mixture")),
            Triple("nubbin sheets", "Sable Nubbin Sheets", listOf("Nubbin Sheet Binder", "Binder for Nubbin Sheets")),
        )
        for ((request, rightTitle, wrongTitles) in examples) {
            val item = ParsedItem(request, request)
            // The child fields look like the requested product; neither can undo
            // a contradictory parent from the same seller observation.
            val wrong = wrongTitles.mapIndexed { index, parent ->
                merchandise("wrong-$index", rightTitle, boundTitle = "500 g", parent = parent)
            }
            val correct = merchandise("correct", rightTitle, parent = rightTitle)
            val offers = wrong + correct
            offers.forEach { assertEligibleExact(request, it) }
            val projected = project(request, offers, wrong.first())
            assertEquals(request, listOf(correct), projected.offers)
            assertEquals(listOf(1), projected.quantities)
            assertNull(projected.selected)
            assertTrue(projected.needsChoice)
            var chosen: RecommendationCandidate? = null
            val displayed = swiggyInlinePackReviewScreen(listOf(projected), { index, offer ->
                assertEquals(0, index)
                chosen = offer
            }, {}, {})
            val choice = displayed.rows.single().inlinePackChoices.single()
            assertFalse(choice.selected)
            assertNull(displayed.primary)
            choice.onClick()
            assertSame(correct, chosen)
            val held = project(request, wrong, wrong.first())
            val shelf = SwiggyMcpClient.Recommendations(wrong, query = swiggyCatalogueLookup(item).first)
            assertSame(held, privateListedAlternatives(listOf(item), listOf(shelf), listOf(held)).single())
            assertTrue(held.offers.isEmpty())
        }
    }

    @Test fun missingLiteralHeadAndAmbiguousSellerDecorationDoNotRemoveOptions() {
        val request = "nubbin sheets"
        val titles = listOf("Sable Folios", "Nubbin Sheets (Signature)", "Nubbin Sheets Pack", "Pack of Nubbin Sheets")
        for ((index, parent) in titles.withIndex()) {
            val offer = merchandise("ambiguous-$index", request, boundTitle = "500 g", parent = parent)
            assertEligibleExact(request, offer)
            assertSame(parent, offer, project(request, offer).offers.single())
        }
    }

    @Test fun malformedIdentityDoesNotSelectAndAHeldChoiceDoesNotFallBack() {
        val oldShelf = merchandise("old", "Zibble Wafers")
        assertSame(oldShelf, project("zibble wafers", oldShelf).selected)
        val flattened = merchandise("flat", "Zibble Wafers Powder", label = "Zibble Wafers Powder · 500 g",
            boundTitle = "Zibble Wafers Powder · 500 g")
        assertSame(flattened, project("zibble wafers", flattened).selected)
        val malformed = merchandise("bad", "Zibble Wafers", parent = "Zibble Wafers", invalidIdentity = true)
        val wrongSku = merchandise("sku", "Zibble Wafers", parent = "Zibble Wafers").let {
            it.copy(catalogueListingIdentity = it.catalogueListingIdentity!!.copy(skuId = "other"))
        }
        val wrongFact = merchandise("fact", "Zibble Wafers", parent = "Zibble Wafers").let {
            it.copy(catalogueListingIdentity = it.catalogueListingIdentity!!.copy(sellerFact = "sf1:" + "c".repeat(64)))
        }
        for (offer in listOf(malformed, wrongSku, wrongFact)) {
            assertEligibleExact("zibble wafers", offer)
            val line = project("zibble wafers", offer)
            assertNull(offer.spinId, line.selected)
            assertSame(offer, line.offers.single())
            assertTrue(line.needsChoice)
        }
        val rival = merchandise("sku", "Zibble Wafers", parent = "Zibble Wafers Powder")
        val matched = merchandise("sku", "Zibble Wafers", parent = "Zibble Wafers")
        val conflicted = SwiggyMcpClient.reconcileCatalogueVetoes(listOf(
            SwiggyMcpClient.Recommendations(listOf(matched)),
            SwiggyMcpClient.Recommendations(listOf(rival)),
        )).map { it.candidates.single() }
        assertTrue(conflicted.all { it.catalogueListingIdentity == null && it.catalogueListingIdentityInvalid && it.catalogueSellerFact == sellerFact })
        assertNull(project("zibble wafers", conflicted[0]).selected)
        assertSame(conflicted[0], project("zibble wafers", conflicted[0]).offers.single())
        val neighbor = merchandise("oats", "Quartz Oats", parent = "Quartz Oats")
        val reconciled = SwiggyMcpClient.reconcileCatalogueVetoes(listOf(
            SwiggyMcpClient.Recommendations(listOf(neighbor)),
            SwiggyMcpClient.Recommendations(listOf(wrongSku)),
        ))
        assertEquals(neighbor.catalogueListingIdentity, reconciled[0].candidates.single().catalogueListingIdentity)
        assertFalse(reconciled[0].candidates.single().catalogueListingIdentityInvalid)
        assertTrue(reconciled[1].candidates.single().catalogueListingIdentityInvalid)
        val rows = privateStandardReviewLines(
            listOf(ParsedItem("quartz oats", "quartz oats"), ParsedItem("zibble wafers", "zibble wafers")),
            listOf(
                reviewLine(0, "quartz oats", listOf(reconciled[0].candidates.single()), reconciled[0].candidates.single()),
                reviewLine(1, "zibble wafers", listOf(reconciled[1].candidates.single()), reconciled[1].candidates.single()),
            ),
        )
        assertSame(reconciled[0].candidates.single(), rows[0].selected)
        assertFalse(rows[0].needsChoice)
        assertNull(rows[1].selected)
        assertTrue(rows[1].needsChoice)
        assertSame(reconciled[1].candidates.single(), rows[1].offers.single())
        val held = merchandise("held", "Zibble Wafers", parent = "Zibble Wafers").copy(catalogueQuantityInvalid = true)
        assertTrue(project("zibble wafers", held).offers.isEmpty())
        assertNull(project("zibble wafers", held).selected)
        assertTrue(project("sugar free zibble wafers", merchandise("diet", "Zibble Wafers", parent = "Zibble Wafers")).offers.isEmpty())
        assertTrue(project("zibble wafers", merchandise("price", "Zibble Wafers Powder", parent = "Zibble Wafers", priceSku = "other")).offers.isEmpty())
    }

    private val sellerFact = "sf1:" + "ab".repeat(32)

    private fun extraWords() = merchandise("garden", "Garden Zibble Wafers", parent = "Garden Zibble Wafers")

    private fun merchandise(id: String, title: String, label: String = "$title · 500 g", variant: String = "500 g",
                            boundTitle: String? = title, priceSku: String = id, parent: String? = null,
                            edition: String = variant, invalidIdentity: Boolean = false): RecommendationCandidate {
        val spin = "spin-$id"
        return RecommendationCandidate(spinId = spin, skuId = id, label = label, variant = variant,
            catalogueUnitPrice = SwiggyShelfUnitPrice(spin, priceSku, 2_500),
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, id,
                CatalogueQuantityFields(variantName = variant)),
            catalogueIngredients = boundTitle?.let { sellerTitleFixture(spin, id, it, variant) },
            catalogueSellerFact = sellerFact, merchandiseEvidenceRequested = true,
            catalogueListingIdentity = parent?.let { SwiggyMcpClient.CatalogueListingIdentity(spin, id, sellerFact, it, edition) },
            catalogueListingIdentityInvalid = invalidIdentity)
    }

    private fun reviewLine(index: Int, name: String, offers: List<RecommendationCandidate>, selected: RecommendationCandidate?) =
        SwiggyPackReviewLine(index, name, offers, selected, false, offers.map { "stale" }, List(offers.size) { 1 })

    private fun project(text: String, offer: RecommendationCandidate) = project(text, listOf(offer), offer)

    private fun project(text: String, offers: List<RecommendationCandidate>, selected: RecommendationCandidate?) =
        privateStandardReviewLines(listOf(ParsedItem(text, text)), listOf(reviewLine(0, text, offers, selected))).single()

    private fun assertEligibleExact(text: String, offer: RecommendationCandidate) {
        val item = ParsedItem(text, text)
        assertTrue(text, resolveSwiggyCartQuantity(item, offer) is SwiggyCartQuantityResolution.Exact)
        assertTrue(text, isSwiggyCandidateAllowed(item, offer))
    }
}
