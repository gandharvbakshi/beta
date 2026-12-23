package com.example.beta

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.automation.PreferenceStore
import java.io.File
import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** One private Standard shelf and its production screen model. No Activity, model fallback or cart client. */
@RunWith(AndroidJUnit4::class)
class SwiggyStandardHomePreviewQualificationTest {
    private val gate = "betaStandardHomeV79Once"
    private val base = "https://basket-review-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
    private val routes = listOf("GET" to "/swiggy/status", "GET" to "/swiggy/addresses",
        "POST" to "/swiggy/recommendations/batch")
    private val readTimeoutSeconds = 45L
    private val clauses = listOf("one packet of roasted chana", "one toothpaste tube")
    private val instruction = clauses.joinToString(" and ")

    // Whole seller titles, not search/ranking words, a second model, or a list of preferred SKUs.
    // Unknown decorations remain ungraded. Container evidence must come from that same seller variation.
    private fun independentProduct(index: Int, c: RecommendationCandidate): Pair<Boolean, Boolean> {
        val owner = c.catalogueIngredients ?: return false to false
        val titles = owner.titlesFor(c.spinId, c.skuId).orEmpty()
        val quantity = c.catalogueQuantityFields().orEmpty()
        if (titles.isEmpty() || c.catalogueBrandUncertain || c.catalogueIngredientsInvalid ||
            c.catalogueQuantityInvalid || !owner.agreesOnSharedFields(c.spinId, c.skuId, quantity)) return false to false
        val outer = if (index == 0) "packet" else "tube"
        val names = if (index == 0) setOf("roasted chana", "roasted gram", "roasted chickpeas")
            else setOf("toothpaste", "anticavity toothpaste", "cavity protection toothpaste", "strong teeth toothpaste",
                "strong teeth anticavity toothpaste", "fresh mint toothpaste", "herbal toothpaste", "sensitive toothpaste")
        fun fold(value: String) = value.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
        val brand = c.catalogueBrand?.takeIf { it.spinId == c.spinId && it.skuId == c.skuId &&
            it.source == "search_variation" }?.name?.let(::fold)
        fun unbrand(value: String) = fold(value).let { if (brand != null) it.removePrefix("$brand ") else it }
        val namedOuter = names.map { "$it $outer" }.toSet()
        val bareNames = names + namedOuter
        fun matchesName(value: String) = unbrand(value) in bareNames
        val display = c.variant?.let { c.label.removeSuffix(" · $it") } ?: c.label
        if (!titles.all(::matchesName) || !matchesName(display)) return false to false
        val size = "[1-9][0-9]{0,3}(?:\\.[0-9]{1,2})?\\s*(?:g|gm|kg|ml|l)"
        val form = "(?:1 |one )?$outer"
        val formField = Regex("(?:$form|$size $form|$form (?:of )?$size|$form \\($size\\)|$form · $size)")
        val metadata = owner.fieldsFor(c.spinId, c.skuId).orEmpty() + quantity.map { it.second }
        val directForm = titles.any { unbrand(it) in namedOuter } ||
            metadata.any { formField.matches(fold(it)) }
        val neutral = Regex("(?:$size|1 (?:pc|piece))")
        val consistent = (metadata + listOfNotNull(c.variant, c.subtitle)).all {
            matchesName(it) || neutral.matches(fold(it)) || formField.matches(fold(it))
        }
        return true to (directForm && consistent)
    }

    @Test fun offlineControlRecognizesSingleOuterButNotMultipackOrWrongProduct() {
        check(prepareSwiggyMcpItems(instruction) { null }.map { it.rawText } == clauses)
        fun candidate(title: String, size: String, evidenceSku: String = "s"): RecommendationCandidate {
            val evidence = """"version":1,"source":"search_variation","spinId":"p","skuId":"$evidenceSku""""
            val json = """{"results":[{"query":"fixture","candidates":[{"spinId":"p","skuId":"s","label":"$title","variant":"$size",
                "catalogueQuantity":{$evidence,"fields":{"variantName":"$size"}},
                "catalogueIngredients":{$evidence,"fields":{"title":"$title","variantName":"$size"}}}]}]}"""
            return SwiggyMcpClient.parseRecommendationBatch(json).single().candidates.single()
        }
        check(independentProduct(0, candidate("Roasted Chana", "200 g packet")) == (true to true))
        check(independentProduct(1, candidate("Toothpaste", "100 g tube")) == (true to true))
        check(!independentProduct(1, candidate("Toothpaste", "2 x 100 g tubes")).second)
        check(!independentProduct(0, candidate("Roasted Chana Flour", "200 g packet")).first)
        check(!independentProduct(1, candidate("Toothpaste", "100 g tube", "another")).second)
    }

    // Diagnostic only: these are literal observations, never quantity or identity permissions.
    private fun fieldShape(values: List<String>, outer: String): List<Boolean> {
        require(outer in setOf("jar", "bottle"))
        fun hit(pattern: String) = values.any { Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(it) }
        return listOf(hit("^\\s*\\d+(?:\\.\\d+)?\\s*(?:g|kg|ml|l)\\s*$"),
            hit("\\b${outer}s?\\b"), hit("\\b(?:one|1)\\s+${outer}\\b"))
    }

    @Test fun offlineFieldCensusDoesNotTurnSizesOrMultipacksIntoSingleContainers() {
        check(fieldShape(listOf("350 g"), "jar") == listOf(true, false, false))
        check(fieldShape(listOf("350 g jar"), "jar") == listOf(false, true, false))
        check(fieldShape(listOf("4 bottles", "200 ml"), "bottle") == listOf(true, true, false))
        check(fieldShape(listOf("1 jar; net weight 350 g"), "jar") == listOf(false, true, true))
    }

    // Fixed whole parent titles. Folding case and whitespace is not a synonym or a substring.
    private val knownDishBarTitles = setOf(
        "vim dishwash bar", "dishwash bar", "dishwashing bar", "vim dishwashing bar")

    /** One agreed seller parent title on this SKU. A lower bound, not recall, stock, or accuracy. */
    private fun knownDishBarTitle(c: RecommendationCandidate): Boolean {
        if (c.catalogueIngredientsInvalid) return false
        val titles = c.catalogueIngredients?.titlesFor(c.spinId, c.skuId)?.takeIf { it.isNotEmpty() } ?: return false
        val identity = titles.map { it.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ") }.distinct()
        return identity.size == 1 && identity.single() in knownDishBarTitles
    }

    // Closed exact names. Folding case and whitespace is not a synonym, a substring, or a flavour.
    private val knownTurmericNames = setOf("turmeric powder")
    private val knownCornflakeNames = setOf(
        "corn flakes", "cornflakes", "plain corn flakes", "plain cornflakes",
        "original corn flakes", "original cornflakes")
    private val knownCaseRejectWords = setOf(
        "paste", "mix", "mixed", "mixture", "blend", "blended", "combo",
        "savoury", "savory", "masala", "sweet", "sweetened", "honey", "chocolate", "frosted",
        "flavour", "flavor", "flavours", "flavors", "flavoured", "flavored",
        "accessory", "holder", "spoon", "scoop", "dispenser", "lid", "shaker", "bowl")

    private fun knownCaseFold(value: String) = value.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

    /** Exact primary-title lower bound for this diagnostic only. True is an allowed name, with or
     * without its bound maker prefix. False is a rejected near-miss. Null is unknown and is not
     * proof that the product is wrong. Not a shopper result or a release percentage. */
    private fun knownCaseLowerBound(index: Int, c: RecommendationCandidate): Boolean? {
        if (index !in 0..1 || c.catalogueIngredientsInvalid) return null
        val owner = c.catalogueIngredients ?: return null
        val titles = owner.titlesFor(c.spinId, c.skuId)?.takeIf { it.isNotEmpty() } ?: return null
        val supplied = c.catalogueBrand
        val bound = supplied?.takeIf {
            !c.catalogueBrandUncertain && it.spinId == c.spinId && it.skuId == c.skuId && it.source == "search_variation"
        }
        if (supplied != null && bound == null) return null
        val maker = bound?.name?.let(::knownCaseFold)?.takeIf { it.isNotEmpty() }
        if (bound != null && maker == null) return null
        return titles.map { knownCaseVerdict(index, knownCaseFold(it), maker) }.distinct().singleOrNull()
    }

    private fun knownCaseVerdict(index: Int, title: String, maker: String?): Boolean? {
        val allowed = if (index == 0) knownTurmericNames else knownCornflakeNames
        fun rejected(value: String): Boolean {
            val words = value.split(' ')
            val head = if (index == 0) "turmeric" in words
                else "cornflakes" in words || ("corn" in words && "flakes" in words)
            return head && words.any { it in knownCaseRejectWords }
        }
        if (rejected(title)) return false
        if (title in allowed) return true
        if (maker != null && title.startsWith("$maker ")) {
            val body = title.removePrefix("$maker ")
            if (rejected(body)) return false
            if (body in allowed) return true
        }
        return null
    }

    private data class SelectedPreview(
        val gate: String, val marker: String, val revision: String,
        val queries: List<String>, val fieldOnly: Boolean,
    )

    private fun previewSelection(containerCensus: Boolean, standardV80: Boolean, dishSearch: Boolean,
        knownCase: Boolean = false): SelectedPreview {
        require(listOf(containerCensus, standardV80, dishSearch, knownCase).count { it } <= 1)
        return when {
            containerCensus -> SelectedPreview("betaContainerHomeV80Once", "nov23-v80-container-fields-once.lock",
                "beta-backend-staging-intent-nov23-basket-v80", listOf("peanut butter", "coconut water"), true)
            dishSearch -> SelectedPreview("betaDishSearchV80Once", "nov24-v80-dish-search-once.lock",
                "beta-backend-staging-intent-nov23-basket-v80", listOf("dishwashing bars", "dishwash bar"), true)
            knownCase -> SelectedPreview("betaKnownCaseV80Once", "nov24-v80-known-case-once.lock",
                "beta-backend-staging-intent-nov23-basket-v80", listOf("turmeric powder", "cornflakes"), false)
            standardV80 -> SelectedPreview("betaStandardHomeV80Once", "nov24-standard-home-v80-once.lock",
                "beta-backend-staging-intent-nov23-basket-v80", clauses, false)
            else -> SelectedPreview(gate, "nov23-standard-home-v79-once.lock",
                "beta-backend-staging-intent-nov21-basket-v79", clauses, false)
        }
    }

    private fun previewArgumentWhitelist(gate: String) =
        setOf(gate, "betaVerifiedRevision", "betaPreviewSalt", "betaPreviewAnchors")

    // Opt-in only. A completed run reports counts; it is not a shopper result.
    @Test fun knownDishBarTitleLowerBoundWhenOptedIn() = preview(dishSearch = true)

    // Opt-in only. One known-case diagnostic on Beta's backend-recommended shelf.
    // Not a merchant order, shopper result, or release percentage.
    @Test fun knownCaseShelfLowerBoundWhenOptedIn() = preview(knownCase = true)

    @Test fun offlineKnownDishBarTitlesMatchExactlyAndModesStaySeparate() {
        fun candidate(title: String, label: String = title, field: String = "title",
            also: Pair<String, String>? = null): RecommendationCandidate {
            val extra = also?.let { ",${JSONObject.quote(it.first)}:${JSONObject.quote(it.second)}" }.orEmpty()
            val evidence = """"version":1,"source":"search_variation","spinId":"p","skuId":"s""""
            val json = """{"results":[{"query":"fixture","candidates":[{"spinId":"p","skuId":"s","label":${JSONObject.quote(label)},
                "catalogueIngredients":{$evidence,"fields":{${JSONObject.quote(field)}:${JSONObject.quote(title)}$extra}}}]}]}"""
            return SwiggyMcpClient.parseRecommendationBatch(json).single().candidates.single()
        }
        check(knownDishBarTitle(candidate("Vim Dishwash Bar")))
        check(knownDishBarTitle(candidate("Dishwash Bar")))
        check(knownDishBarTitle(candidate("Dishwashing Bar")))
        check(knownDishBarTitle(candidate("Vim Dishwashing Bar")))
        check(knownDishBarTitle(candidate("  vim   dishwash   BAR  ")))
        check(knownDishBarTitle(candidate("Dishwash Bar", also = "displayName" to "  dishwash   bar ")))
        check(listOf(candidate("Vim Dishwash Bar"), candidate("Dishwash Liquid"), candidate("Soap Bar"),
            candidate("Vim Dishwash Bar Extra")).count(::knownDishBarTitle) == 1)
        for (title in listOf("Vim Dishwash Liquid", "Dishwashing Liquid", "Dishwash Bar Soap", "Dishwash Bar Holder",
            "Dishwashing Soap", "Scrubber", "Pack of 3 Vim Dishwash Bar", "2 x Dishwash Bar", "Dishwashing Bars",
            "dishwashing bars", "Vim Bar")) check(!knownDishBarTitle(candidate(title)))
        check(!knownDishBarTitle(candidate("Vim Dishwash Bar", field = "variantName")))
        check(!knownDishBarTitle(candidate("Kitchen Scrubber", label = "Vim Dishwash Bar")))
        check(!knownDishBarTitle(candidate("Dishwash Bar", also = "productName" to "Dishwashing Bar")))
        check(!knownDishBarTitle(candidate("Vim Dishwash Bar", also = "productName" to "Dishwash Liquid")))
        val bound = candidate("Vim Dishwash Bar")
        check(!knownDishBarTitle(bound.copy(skuId = "other")) && !knownDishBarTitle(bound.copy(spinId = "other")))
        check(!knownDishBarTitle(bound.copy(catalogueIngredients = null)))
        check(!knownDishBarTitle(bound.copy(catalogueIngredientsInvalid = true)))
        val container = previewSelection(true, false, false)
        val standardV80 = previewSelection(false, true, false)
        val dish = previewSelection(false, false, true)
        val v79 = previewSelection(false, false, false)
        check(listOf(container, standardV80, dish, v79).map { it.gate }.distinct().size == 4 &&
            listOf(container, standardV80, dish, v79).map { it.marker }.distinct().size == 4)
        check(container.gate == "betaContainerHomeV80Once" && container.marker == "nov23-v80-container-fields-once.lock" &&
            container.revision == "beta-backend-staging-intent-nov23-basket-v80" &&
            container.queries == listOf("peanut butter", "coconut water") && container.fieldOnly)
        check(standardV80.gate == "betaStandardHomeV80Once" && standardV80.marker == "nov24-standard-home-v80-once.lock" &&
            standardV80.revision == container.revision && !standardV80.fieldOnly &&
            standardV80.queries == listOf("one packet of roasted chana", "one toothpaste tube"))
        check(v79.gate == "betaStandardHomeV79Once" && v79.marker == "nov23-standard-home-v79-once.lock" &&
            v79.revision == "beta-backend-staging-intent-nov21-basket-v79" && v79.queries == standardV80.queries &&
            !v79.fieldOnly)
        check(dish.gate == "betaDishSearchV80Once" && dish.marker == "nov24-v80-dish-search-once.lock" &&
            dish.revision == container.revision && dish.fieldOnly &&
            dish.queries == listOf("dishwashing bars", "dishwash bar"))
        check(routes == listOf("GET" to "/swiggy/status", "GET" to "/swiggy/addresses",
            "POST" to "/swiggy/recommendations/batch") && readTimeoutSeconds == 45L)
        check(previewArgumentWhitelist(dish.gate) == setOf(
            "betaDishSearchV80Once", "betaVerifiedRevision", "betaPreviewSalt", "betaPreviewAnchors"))
        check(previewArgumentWhitelist(container.gate) == setOf(
            "betaContainerHomeV80Once", "betaVerifiedRevision", "betaPreviewSalt", "betaPreviewAnchors"))
        check(previewArgumentWhitelist(standardV80.gate).intersect(previewArgumentWhitelist(dish.gate)) ==
            setOf("betaVerifiedRevision", "betaPreviewSalt", "betaPreviewAnchors"))
        check(runCatching { previewSelection(true, true, false) }.isFailure &&
            runCatching { previewSelection(true, false, true) }.isFailure &&
            runCatching { previewSelection(false, true, true) }.isFailure)
    }

    @Test fun offlineKnownCaseLowerBoundRejectsNearMissAndKeepsModesDistinct() {
        fun candidate(title: String, label: String = "Shelf row", field: String = "title",
            sku: String = "s", spin: String = "p", brand: String? = null, brandSku: String = sku,
            brandSpin: String = spin, also: Pair<String, String>? = null): RecommendationCandidate {
            val extra = also?.let { ",${JSONObject.quote(it.first)}:${JSONObject.quote(it.second)}" }.orEmpty()
            val brandJson = brand?.let { name ->
                ""","catalogueBrand":{"name":${JSONObject.quote(name)},"spinId":${JSONObject.quote(brandSpin)},"skuId":${JSONObject.quote(brandSku)},"source":"search_variation"}"""
            }.orEmpty()
            val evidence = """"version":1,"source":"search_variation","spinId":${JSONObject.quote(spin)},"skuId":${JSONObject.quote(sku)}"""
            val json = """{"results":[{"query":"fixture","candidates":[{"spinId":${JSONObject.quote(spin)},"skuId":${JSONObject.quote(sku)},"label":${JSONObject.quote(label)}$brandJson,
                "catalogueIngredients":{$evidence,"fields":{${JSONObject.quote(field)}:${JSONObject.quote(title)}$extra}}}]}]}"""
            return SwiggyMcpClient.parseRecommendationBatch(json).single().candidates.single()
        }
        val words = listOf("turmeric powder", "cornflakes")
        val parsed = prepareSwiggyMcpItems(words.joinToString(" and ")) { null }
        check(parsed.map { it.rawText } == words && parsed.map { swiggyCatalogueLookup(it).first } == words &&
            parsed.none { it.hasAuditedIntent() } && swiggyMcpItemValidationMessage(words.joinToString(" and "), parsed) == null)
        check(knownCaseLowerBound(0, candidate("Turmeric Powder")) == true)
        check(knownCaseLowerBound(0, candidate("  TURMERIC   powder ")) == true)
        check(knownCaseLowerBound(0, candidate("Everest Turmeric Powder", brand = "Everest")) == true)
        check(knownCaseLowerBound(0, candidate("EVEREST  Turmeric Powder", brand = "Everest")) == true)
        check(knownCaseLowerBound(0, candidate("Turmeric Powder", also = "displayName" to "  turmeric   POWDER ")) == true)
        check(knownCaseLowerBound(1, candidate("Corn Flakes")) == true)
        check(knownCaseLowerBound(1, candidate("Cornflakes")) == true)
        check(knownCaseLowerBound(1, candidate("Plain Corn Flakes")) == true)
        check(knownCaseLowerBound(1, candidate("Original Corn Flakes")) == true)
        check(knownCaseLowerBound(1, candidate("Original Cornflakes")) == true)
        check(knownCaseLowerBound(1, candidate("plain   CORNFLAKES")) == true)
        check(knownCaseLowerBound(1, candidate("Kellogg's Original Corn Flakes", brand = "Kellogg's")) == true)
        check(knownCaseLowerBound(1, candidate("Corn Flakes", also = "productName" to "cornflakes")) == true)
        val everest = candidate("Everest Turmeric Powder", brand = "Everest")
        val maker = requireNotNull(everest.catalogueBrand)
        check(knownCaseLowerBound(0, everest.copy(catalogueBrand = maker.copy(name = "MDH"))) == null)
        check(knownCaseLowerBound(0, everest.copy(catalogueBrand = maker.copy(skuId = "other"))) == null)
        check(knownCaseLowerBound(0, everest.copy(catalogueBrand = maker.copy(spinId = "other"))) == null)
        check(knownCaseLowerBound(0, everest.copy(catalogueBrand = maker.copy(source = "display"))) == null)
        check(knownCaseLowerBound(0, everest.copy(catalogueBrandUncertain = true)) == null)
        check(knownCaseLowerBound(0, candidate("MDH Turmeric Powder", brand = "Everest")) == null)
        check(knownCaseLowerBound(0, candidate("Turmeric Powder Everest", brand = "Everest")) == null)
        check(knownCaseLowerBound(0, candidate("Everest Turmeric Powder", brand = "Everest", brandSku = "other")) == null)
        check(knownCaseLowerBound(0, candidate("Turmeric Powder", also = "displayName" to "Turmeric Paste")) == null)
        check(knownCaseLowerBound(0, candidate("Everest Turmeric Powder", brand = "Everest",
            also = "displayName" to "MDH Turmeric Powder")) == null)
        check(knownCaseLowerBound(1, candidate("Corn Flakes", also = "productName" to "Honey Corn Flakes")) == null)
        check(knownCaseLowerBound(1, candidate("Kellogg's Corn Flakes", brand = "MDH")) == null)
        val powder = candidate("Turmeric Powder")
        val paste = candidate("Turmeric Paste")
        check(knownCaseLowerBound(0, powder.copy(skuId = "other")) == null)
        check(knownCaseLowerBound(0, powder.copy(spinId = "other")) == null)
        check(knownCaseLowerBound(0, paste.copy(skuId = "other")) == null)
        check(knownCaseLowerBound(0, paste.copy(spinId = "other")) == null)
        check(knownCaseLowerBound(0, powder.copy(catalogueIngredients = null)) == null)
        check(knownCaseLowerBound(0, powder.copy(catalogueIngredientsInvalid = true)) == null)
        check(knownCaseLowerBound(0, paste.copy(catalogueIngredientsInvalid = true)) == null)
        check(knownCaseLowerBound(0, candidate("Turmeric Powder", field = "variantName")) == null)
        check(knownCaseLowerBound(0, candidate("Turmeric Paste", field = "variantName")) == null)
        check(knownCaseLowerBound(0, candidate("Kitchen Scrubber", label = "Turmeric Powder")) == null)
        check(knownCaseLowerBound(0, powder.copy(catalogueBrandUncertain = true)) == true)
        for (title in listOf("Turmeric Paste", "Turmeric Powder Paste", "Turmeric Powder Mix", "Turmeric Powder Mixture",
            "Savoury Turmeric Powder", "Sweetened Turmeric Powder", "Flavoured Turmeric Powder",
            "Turmeric Powder Spoon", "Masala Turmeric Powder"))
            check(knownCaseLowerBound(0, candidate(title)) == false)
        check(knownCaseLowerBound(0, candidate("Everest Turmeric Paste", brand = "Everest")) == false)
        for (title in listOf("Honey Corn Flakes", "Chocolate Cornflakes", "Sweetened Corn Flakes", "Flavored Cornflakes",
            "Savoury Corn Flakes", "Corn Flakes Mixture", "Corn Flakes Bowl", "Cornflakes Dispenser", "Frosted Corn Flakes"))
            check(knownCaseLowerBound(1, candidate(title)) == false)
        check(knownCaseLowerBound(1, candidate("Kellogg's Honey Corn Flakes", brand = "Kellogg's")) == false)
        check(knownCaseLowerBound(0, candidate("Turmeric")) == null)
        check(knownCaseLowerBound(0, candidate("Organic Turmeric Powder")) == null)
        check(knownCaseLowerBound(0, candidate("Haldi Powder")) == null)
        check(knownCaseLowerBound(0, candidate("Corn Flakes")) == null)
        check(knownCaseLowerBound(0, candidate("Corn Flakes Paste")) == null)
        check(knownCaseLowerBound(1, candidate("Multigrain Corn Flakes")) == null)
        check(knownCaseLowerBound(1, candidate("Corn Flake")) == null)
        check(knownCaseLowerBound(1, candidate("Roasted Corn Flakes")) == null)
        check(knownCaseLowerBound(1, candidate("Turmeric Powder")) == null)
        check(knownCaseLowerBound(1, candidate("Turmeric Paste")) == null)
        val container = previewSelection(true, false, false)
        val standardV80 = previewSelection(false, true, false)
        val dish = previewSelection(false, false, true)
        val v79 = previewSelection(false, false, false)
        val known = previewSelection(false, false, false, true)
        check(listOf(container, standardV80, dish, v79, known).map { it.gate }.distinct().size == 5 &&
            listOf(container, standardV80, dish, v79, known).map { it.marker }.distinct().size == 5)
        check(container.gate == "betaContainerHomeV80Once" && container.marker == "nov23-v80-container-fields-once.lock" &&
            container.revision == "beta-backend-staging-intent-nov23-basket-v80" &&
            container.queries == listOf("peanut butter", "coconut water") && container.fieldOnly)
        check(standardV80.gate == "betaStandardHomeV80Once" && standardV80.marker == "nov24-standard-home-v80-once.lock" &&
            standardV80.revision == container.revision && !standardV80.fieldOnly &&
            standardV80.queries == listOf("one packet of roasted chana", "one toothpaste tube"))
        check(v79.gate == "betaStandardHomeV79Once" && v79.marker == "nov23-standard-home-v79-once.lock" &&
            v79.revision == "beta-backend-staging-intent-nov21-basket-v79" && v79.queries == standardV80.queries &&
            !v79.fieldOnly)
        check(dish.gate == "betaDishSearchV80Once" && dish.marker == "nov24-v80-dish-search-once.lock" &&
            dish.revision == container.revision && dish.fieldOnly &&
            dish.queries == listOf("dishwashing bars", "dishwash bar"))
        check(known.gate == "betaKnownCaseV80Once" && known.marker == "nov24-v80-known-case-once.lock" &&
            known.revision == container.revision && !known.fieldOnly && known.queries == words)
        check(routes == listOf("GET" to "/swiggy/status", "GET" to "/swiggy/addresses",
            "POST" to "/swiggy/recommendations/batch") && readTimeoutSeconds == 45L &&
            routes.none { it.second.contains("cart") || it.second.contains("order") })
        check(previewArgumentWhitelist(known.gate) == setOf(
            "betaKnownCaseV80Once", "betaVerifiedRevision", "betaPreviewSalt", "betaPreviewAnchors"))
        check(previewArgumentWhitelist(known.gate).intersect(previewArgumentWhitelist(standardV80.gate)) ==
            setOf("betaVerifiedRevision", "betaPreviewSalt", "betaPreviewAnchors"))
        check(previewArgumentWhitelist(known.gate).intersect(previewArgumentWhitelist(dish.gate)) ==
            setOf("betaVerifiedRevision", "betaPreviewSalt", "betaPreviewAnchors"))
        check(runCatching { previewSelection(true, false, false, true) }.isFailure &&
            runCatching { previewSelection(false, true, false, true) }.isFailure &&
            runCatching { previewSelection(false, false, true, true) }.isFailure &&
            runCatching { previewSelection(true, true, false) }.isFailure)
    }

    @Test fun countedContainerEvidenceAtApprovedHomeOnce() = preview(containerCensus = true)

    @Test fun onePrivateStandardHomePreviewWhenOptedIn() = preview(containerCensus = false)

    private fun preview(containerCensus: Boolean = false, dishSearch: Boolean = false, knownCase: Boolean = false) {
        val args = InstrumentationRegistry.getArguments()
        val standardV80 = !containerCensus && !dishSearch && !knownCase &&
            args.getString("betaStandardHomeV80Once") == "true"
        val mode = previewSelection(containerCensus, standardV80, dishSearch, knownCase)
        val gate = mode.gate
        assumeTrue(args.getString(gate) == "true")
        val clauses = mode.queries
        val instruction = clauses.joinToString(" and ")
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(args.keySet().filter { it.startsWith("beta", true) }.toSet() == previewArgumentWhitelist(gate) &&
            args.getString("betaVerifiedRevision") == mode.revision)
        check(ctx.packageName == "live.betaapp.android" && !AppConfig.isLocalBackend && AppConfig.backendBaseUrl == base &&
            AppConfig.backendApiKey.isNotBlank() && !BuildConfig.BETA_INTENT_PUBLIC_OPENAI_ENABLED &&
            SwiggyPrivateShelfWindow.enabled(BuildConfig.DEBUG, BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED, base,
                SwiggyBasketReview.SCOPED_CONTRACT))
        check(!SwiggyCartMutationGuard.isInFlight() && !SwiggyPendingCartStore(ctx).isPending() && !SwiggyCheckoutStore(ctx).isPending())
        val salt = args.getString("betaPreviewSalt").orEmpty()
        val anchors = args.getString("betaPreviewAnchors").orEmpty()
        val groups = anchors.split(':').map { it.split('.') }
        check(salt.matches(Regex("[a-f0-9]{32}")) && anchors.length <= 800 && groups.size == 3 &&
            groups.all { it.size in 1..4 && it.all(Regex("[a-f0-9]{64}")::matches) } &&
            groups.flatten().distinct().size == groups.sumOf { it.size })
        val rows = prepareSwiggyMcpItems(instruction) { PreferenceStore.lookup(ctx, it) }
        check(rows == prepareSwiggyMcpItems(instruction) { null } && rows.map { it.rawText } == clauses &&
            swiggyMcpItemValidationMessage(instruction, rows) == null && rows.none { it.hasAuditedIntent() })
        val lookups = rows.map(::swiggyCatalogueLookup)
        val queries = lookups.map { it.first }
        if (knownCase) check(!mode.fieldOnly && queries == listOf("turmeric powder", "cornflakes"))
        val scope = GroceryAddressIsolationOnceTest()
        val token = runCatching { scope.existingToken(ctx) }.getOrNull() ?: error("Existing QA identity unavailable")
        val io = GroceryIntentCatalogReadOnlyTest()
        val requests = mutableListOf<Pair<String, String>>()
        var step = 0
        val scalar = JSONObject().put("screenProjected", false).put("wholePreviewQualified", false)
        val client = io.client(base, requests, readTimeoutSeconds, routes.toSet(), routes.size).newBuilder()
            .addNetworkInterceptor { chain ->
                val index = step++
                val req = chain.request()
                check(routes.getOrNull(index) == (req.method to req.url.encodedPath)) { "Unexpected read sequence" }
                chain.proceed(req).also { scalar.put("http${index + 1}", it.code) }
            }.build()
        var stage = "single_use"
        var passed = false
        try {
            val marker = mode.marker
            check(File(ctx.noBackupFilesDir, marker).createNewFile())
            stage = "status_read"
            val status = io.requestJson(client, base, token, "GET", routes[0].second)
            stage = "status_shape"
            val state = SwiggyMcpClient.parseStatus(status).state
            val obj = JsonParser(status).parseStrict() as JsonValue.Obj
            scalar.put("connectionState", state.name)
            check(obj.duplicateKeys.isEmpty() && obj.members["cartMutationEnabled"] == JsonValue.Bool(false))
            scalar.put("serverMutationOff", true)
            stage = "swiggy_not_ready"
            check(obj.members["status"] == JsonValue.Str("ready") && state == SwiggyMcpClient.ConnectionState.READY)
            stage = "address_read"
            val saved = io.requestJson(client, base, token, "GET", routes[1].second)
            stage = "address_scope"
            val home = scope.ownerApprovedHomes(saved, SwiggyMcpClient.parseAddressesResponse(saved), salt, anchors,
                uniqueMatchingHomePreview = true).single()
            stage = "catalogue_wire"
            val wire = if (mode.fieldOnly) {
                // Fixed literal product names, no history, generated synonyms or seller-assessment model.
                SwiggyMcpClient.recommendationBatchWire(home.id, clauses, listOf(null, null), listOf(null, null),
                    standardPhysicalEvidence = true).also {
                    val body = JSONObject(it.body)
                    check(body.keys().asSequence().toSet() == setOf("addressId", "queries", "strictMatchPhrases", "includeMerchandiseEvidence") &&
                        body.getBoolean("includeMerchandiseEvidence"))
                }
            } else SwiggyMcpClient.recommendationBatchWire(home.id, queries, lookups.map { it.second },
                rows.map { it.ingredientProvenance }, sourceItems = standardRestrictionWindow(rows),
                standardPhysicalEvidence = standardMerchandiseEvidenceNeeded(rows))
            stage = "catalogue_read"
            val raw = io.requestJson(client, base, token, "POST", routes[2].second, postWire = wire)
            stage = "catalogue_parse"
            val results = wire.parse(raw)
            check(requests == routes && step == routes.size &&
                areSwiggyRecommendationsOrdered(results, if (mode.fieldOnly) clauses else queries))
            val shelf = SwiggyMcpClient.reconcileCatalogueVetoes(results)
            if (containerCensus) {
                check(shelf.size == 2)
                for ((index, rec) in shelf.withIndex()) {
                    val examined = rec.candidates.take(12)
                    val outer = if (index == 0) "jar" else "bottle"
                    val fields = examined.map { it.catalogueQuantityFields().orEmpty().map { pair -> pair.second } }
                    val shapes = fields.map { fieldShape(it, outer) }
                    scalar.put("row${index + 1}", JSONObject().put("returned", rec.candidates.size).put("examined", examined.size)
                        .put("withOwnedQuantityFields", fields.count { it.isNotEmpty() })
                        .put("withMetricOnlyField", shapes.count { it[0] }).put("withOuterWord", shapes.count { it[1] })
                        .put("withLiteralOneOuter", shapes.count { it[2] })
                        .put("withBoundPrice", examined.count { it.catalogueUnitPrice?.belongsTo(it) == true }))
                }
                stage = "container_fields_observed"
                return // finally emits the scalar census. No shopper projection or pass is claimed.
            }
            if (dishSearch) {
                check(shelf.size == clauses.size)
                for ((index, rec) in shelf.withIndex()) {
                    // query1 is dishwashing bars; query2 is dishwash bar. No names, ids, or stock.
                    scalar.put("query${index + 1}", JSONObject()
                        .put("recommendations", rec.candidates.size)
                        .put("knownTitleLowerBound", rec.candidates.count(::knownDishBarTitle)))
                }
                scalar.remove("screenProjected")
                scalar.remove("wholePreviewQualified")
                stage = "known_title_lower_bound"
                return // counts only; not stock, accuracy, or a shopper result
            }
            // One known-case batch. Counts only; title identity is not shopping success.
            if (knownCase) {
                check(!mode.fieldOnly && shelf.size == clauses.size)
                stage = "projection"
                val assessed = rows.mapIndexed { i, item -> assessSwiggyIntentQuantity(item, shelf[i]) }
                val lines = privateStandardReviewLines(assessed, assessed.mapIndexed { i, item ->
                    val options = swiggyEligibleDisplayOffers(item, shelf[i], Int.MAX_VALUE)
                    val offers = options.map { it.offer }
                    SwiggyPackReviewLine(i, swiggyDisplayItem(item), offers,
                        swiggyAutomaticPackChoice(item, offers, shelf[i].suggested),
                        offers.size > 1, offers.map { it.label }, options.map { it.units })
                })
                val screen = swiggyInlinePackReviewScreen(lines, { _, _ -> }, {}, {}, showPricedSubtotal = true)
                check(screen.primary == null && screen.blockedPrimaryLabel == "Add to cart" && screen.choices.isEmpty() &&
                    screen.secondary?.label == "Speak a change" && screen.tertiary?.label == "Close preview" &&
                    lines.size == clauses.size && screen.rows.size == clauses.size &&
                    screen.rows.withIndex().all { (i, row) ->
                        row.action?.label == "Remove ${lines[i].label}" && row.secondaryAction == null })
                // Backend-recommended shelf only. Not a merchant order, shopper success, or release percentage.
                scalar.remove("screenProjected")
                scalar.remove("wholePreviewQualified")
                scalar.put("backendRecommendedShelf", true).put("unknownIsNotWrong", true)
                for ((i, line) in lines.withIndex()) {
                    val row = screen.rows[i]
                    val rec = shelf[i]
                    val pick = line.selected
                    val n = line.offers.indexOfFirst { pick != null && it === pick }
                    val quote = pick?.catalogueUnitPrice?.takeIf { it.belongsTo(pick) }
                    val count = if (n >= 0) line.quantities.getOrNull(n)?.takeIf { it in 1..20 } else null
                    val priceBound = quote != null && count != null && !line.needsChoice && line.offers.size == 1 &&
                        line.offers.getOrNull(n) === pick
                    val shown = if (!priceBound || quote == null || count == null) false else {
                        val text = swiggyUnitAndLinePrice(quote.amountPaise, quote.amountPaise * count, count)
                        row.badge == "Pack selected" && row.detail == line.optionLabels.getOrNull(n) &&
                            row.detail.orEmpty().endsWith(text)
                    }
                    val names = rec.candidates.map { knownCaseLowerBound(i, it) }
                    scalar.put("row${i + 1}", JSONObject()
                        .put("returnedRanked", rec.candidates.size)
                        .put("knownNameLowerBound", names.count { it == true })
                        .put("rejectedNearMiss", names.count { it == false })
                        .put("unknownName", names.count { it == null })
                        .put("nativeChosen", pick != null)
                        .put("chosenPriceBound", priceBound)
                        .put("displayMatchesBoundPrice", shown))
                }
                stage = "known_case_shelf_diagnostic"
                return // counts only; unknownName is not a wrong-product count
            }
            stage = "projection"
            val assessed = rows.mapIndexed { i, item -> assessSwiggyIntentQuantity(item, shelf[i]) }
            val lines = privateStandardReviewLines(assessed, assessed.mapIndexed { i, item ->
                val options = swiggyEligibleDisplayOffers(item, shelf[i], Int.MAX_VALUE)
                val offers = options.map { it.offer }
                SwiggyPackReviewLine(i, swiggyDisplayItem(item), offers, swiggyAutomaticPackChoice(item, offers, shelf[i].suggested),
                    offers.size > 1, offers.map { it.label }, options.map { it.units })
            })
            val screen = swiggyInlinePackReviewScreen(lines, { _, _ -> }, {}, {}, showPricedSubtotal = true)
            check(screen.primary == null && screen.blockedPrimaryLabel == "Add to cart" && screen.choices.isEmpty() &&
                screen.secondary?.label == "Speak a change" && screen.tertiary?.label == "Close preview" &&
                screen.rows.size == clauses.size && screen.rows.withIndex().all { (i, row) ->
                    row.action?.label == "Remove ${lines[i].label}" && row.secondaryAction == null })
            scalar.put("screenProjected", true).put("cartActionAbsent", true)
            val selected = lines.mapNotNull { it.selected }
            val distinct = selected.distinctBy { it.spinId }.size == selected.size && selected.distinctBy { it.skuId }.size == selected.size
            var qualified = 0
            var subtotal = 0L
            for ((i, line) in lines.withIndex()) {
                val row = screen.rows[i]
                val rec = shelf[i]
                val pick = line.selected
                val n = line.offers.indexOfFirst { pick != null && it === pick }
                val grade = pick?.let { independentProduct(i, it) } ?: (false to false)
                val bound = pick != null && rec.candidates.singleOrNull { it.spinId == pick.spinId || it.skuId == pick.skuId } === pick
                val units = n >= 0 && line.quantities.getOrNull(n) == 1 && pick != null &&
                    (resolveSwiggyCartQuantity(assessed[i], pick) as? SwiggyCartQuantityResolution.Exact)?.cartUnits == 1
                val quote = pick?.catalogueUnitPrice?.takeIf { it.belongsTo(pick) }
                val shown = quote != null && row.badge == "Pack selected" &&
                    row.detail == line.optionLabels.getOrNull(n) && row.detail.orEmpty().endsWith(
                        swiggyUnitAndLinePrice(quote.amountPaise, quote.amountPaise, 1))
                val clear = !line.needsChoice && !rec.requiresConfirmation && !rec.searchProductsUnavailable &&
                    !rec.catalogueMatchUnverified && !rec.usualProductUnavailable && line.offers.size == 1
                val ok = distinct && bound && grade.first && grade.second && units && shown && clear
                if (ok) { qualified++; subtotal += requireNotNull(quote).amountPaise }
                scalar.put("row${i + 1}", JSONObject().put("candidates", rec.candidates.size).put("displayOffers", line.offers.size)
                    .put("selected", pick != null).put("boundIdentity", bound && grade.first).put("oneOuter", grade.second)
                    .put("oneExactUnit", units).put("boundPriceDisplayed", shown).put("unambiguous", clear).put("qualified", ok))
            }
            val whole = qualified == clauses.size
            if (whole) check(screen.message.contains(swiggyPricedItemsSummary(subtotal, qualified, clauses.size)))
            scalar.put("qualifiedRows", qualified).put("wholePreviewQualified", whole)
            stage = if (whole) "qualified_catalogue_preview" else "incomplete_catalogue_preview"
            passed = true // transport and projection only; the separate wholePreviewQualified field is the basket grade.
        } catch (_: Exception) {
            // Never expose raw responses, identity, seller strings, address IDs or upstream exception messages.
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
            scalar.put("outcome", stage).put("requestCount", requests.size)
            inst.sendStatus(0, Bundle().apply { putString("standard_home_preview", scalar.toString()) })
        }
        assertTrue(when {
            dishSearch -> "Known-title lower bound did not complete; see scalar outcome"
            knownCase -> "Known-case shelf diagnostic did not complete; see scalar outcome"
            else -> "Standard home preview did not complete; see scalar outcome"
        }, passed)
    }
}
