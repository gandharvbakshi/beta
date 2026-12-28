package com.example.beta

import com.example.beta.automation.ProductLexicon
import com.example.beta.automation.ParsedItem
import java.util.Locale

/** Categories attach only to source-validated produce groups or whole-item count corrections. */
enum class IntentProduceCategory { FRUITS, VEGETABLES }

/**
 * Require a closed, positive produce identity from the provider's candidate text.
 * This deliberately accepts no brand/category inference and fails closed on any
 * unrecognized title, variant, or subtitle token.
 */
internal fun swiggyIntentProduceCandidateMatches(
    category: IntentProduceCategory,
    candidate: SwiggyMcpClient.RecommendationCandidate,
): Boolean {
    val allowedNouns = when (category) {
        IntentProduceCategory.FRUITS -> fruitNouns
        IntentProduceCategory.VEGETABLES -> vegetableNouns
    }
    val labelTokens = produceTokens(candidate.label, allowedNouns) ?: return false
    val subject = labelTokens.intersect(allowedNouns).singleOrNull() ?: return false
    if (!produceContextAgrees(category,subject,labelTokens,title = true)) return false
    return listOfNotNull(candidate.variant, candidate.subtitle).filterNot(String::isBlank).all { field ->
        val tokens = produceTokens(field, allowedNouns) ?: return@all false
        produceContextAgrees(category,subject,tokens,title = false) && tokens.intersect(allowedNouns).all { it == subject }
    }
}

private fun produceContextAgrees(category: IntentProduceCategory, subject: String, tokens: Set<String>, title: Boolean): Boolean {
    // Beans/peas also name dried pulses. A vegetable heading cannot supply
    // missing catalogue evidence of fresh green produce. Keep this narrow
    // until the provider exposes a typed fresh/dried category or form.
    val ambiguousLegume = category == IntentProduceCategory.VEGETABLES &&
        subject in setOf("bean", "beans", "pea", "peas")
    if (ambiguousLegume && ((title && !tokens.containsAll(setOf("fresh", "green"))) ||
            tokens.any { it in setOf("black", "white", "red", "yellow") })) return false
    // Those qualifiers can denote cooking produce rather than eating fruit.
    // Even an explicit request remains unresolved here until source-specific
    // variety evidence is supported; do not silently infer ripeness.
    return category != IntentProduceCategory.FRUITS || !(tokens.any { it in setOf("raw", "baby") } ||
        "green" in tokens && subject in setOf("banana", "papaya", "mango"))
}

/** Only the same positive subject on the selected offer; a matching ingredient is not enough.
 * Undo the backend's exact display join, not arbitrary punctuation or a brand/variant prefix. */
internal fun swiggyMeasuredProduceSubjectMatches(subject: String, candidate: SwiggyMcpClient.RecommendationCandidate): Boolean {
    val expected = measuredSubjectTokens(subject)?.singleOrNull()?.takeIf { it in vegetableNouns } ?: return false
    val title = candidate.variant?.takeIf(String::isNotBlank)?.let { candidate.label.removeSuffix(" · $it") } ?: candidate.label
    val allowed = setOf(expected, "fresh", "whole")
    return measuredSellerTitleMatches(subject,expected,title) &&
        (listOfNotNull(candidate.variant, candidate.subtitle) + candidate.catalogueQuantityFields().orEmpty().map { it.second })
            .filter(String::isNotBlank).all { field -> measuredSubjectTokens(field)?.let(allowed::containsAll) == true }
}

private fun measuredSellerTitleMatches(subject: String, expected: String, title: String): Boolean {
    val allowed = setOf(expected, "fresh", "whole")
    // Parentheses can contain a variety, flavour or pack, not necessarily a translation.
    // Only use an entire second name we can establish independently for this same subject.
    val ordinaryHead = measuredSubjectTokens(title)
    if (ordinaryHead == null || expected !in ordinaryHead || !allowed.containsAll(ordinaryHead)) {
        val legend = sellerMarketLegend.matchEntire(title) ?: return false
        val alias = legend.groupValues[2].lowercase(Locale.ROOT)
        val category = ProductLexicon.completeIdentityNoun(alias) ?: exactSellerMarketNames[alias]
        if (category != subject) return false
        val literalHead = legend.groupValues[1].lowercase(Locale.ROOT)
        if (literalHead != subject && producePluralAliases[literalHead] != subject) return false
    }
    return true
}

// The attested whole commodity name is one identity, not a head noun plus an
// optional adjective. Keep this view limited to the measured-list proof.
private val measuredCompounds by lazy {
    measuredProduceCompoundNames.associate { name ->
        val head = name.substringAfterLast(' ')
        val heads = (producePluralAliases.filterValues { it == head }.keys + head).joinToString("|", transform = Regex::escape)
        val prefix = name.substringBeforeLast(' ').split(' ').joinToString("[ \\t]+", transform = Regex::escape)
        Regex("(?<![\\p{L}\\p{M}\\p{N}_])$prefix[ \\t]+(?:$heads)(?![\\p{L}\\p{M}\\p{N}_])",
            RegexOption.IGNORE_CASE) to name.replace(" ", "")
    }
}
private fun measuredSubjectTokens(text: String) = produceTokens(
    measuredCompounds.entries.fold(text) { field, (phrase, key) -> phrase.replace(field, key) }, vegetableNouns)
    ?.mapTo(mutableSetOf(), ::measuredProduceExactName)

// Seller display only: no change to source interpretation or general aliases.
// VTU Vyavaharika Kannada table 3.26 (Aalugadde / ಆಲೂಗಡ್ಡೆ); Savi-Ruchi's
// English/Kannada glossary independently confirms the spaced market spelling.
private val exactSellerMarketNames = mapOf("aloo gadde" to "potato", "aalugadde" to "potato")
private val sellerMarketLegend = Regex("([A-Za-z]+(?: [A-Za-z]+){0,4}) \\(([A-Za-z]+(?: [A-Za-z]+){0,4})\\)")

private fun produceTokens(raw: String, allowedNouns: Set<String>): Set<String>? {
    if (raw.isBlank()) return null
    if (Regex("[^\\p{L}\\p{N}\\s.,()×-]").containsMatchIn(raw)) return null
    var text = raw.lowercase(Locale.ROOT)
        .replace(Regex("\\bbell\\s+peppers?\\b"), " capsicum ")
        .replace(Regex("\\bsweet\\s+limes?\\b"), " mosambi ")
        .replace(Regex("\\bcustard\\s+apples?\\b"), " sitaphal ")
        .replace(Regex("\\bdragon\\s+fruits?\\b"), " dragonfruit ")
        .replace(Regex("\\bbottle\\s+gourds?\\b"), " bottlegourd ")
        .replace(Regex("\\bbitter\\s+gourds?\\b"), " bittergourd ")
        .replace(Regex("\\bridge\\s+gourds?\\b"), " ridgegourd ")
        .replace(Regex("\\blady\\s+fingers?\\b"), " okra ")
        .replace(Regex("\\bgreen\\s+chill(?:i|ies)\\b"), " greenchilli ")

    // Only explicit bounded measure, piece-count, or pack-count syntax is metadata.
    val metadata = listOf(
        Regex("\\b\\d{1,3}\\s*[x×]\\s*\\d{1,4}(?:\\.\\d+)?\\s*(?:kg|kgs|g|gm|gms|grams?)\\b"),
        Regex("\\b\\d{1,4}(?:\\.\\d+)?\\s*(?:kg|kgs|g|gm|gms|grams?)(?:\\s+pack(?:s)?)?\\b"),
        Regex("\\bpack\\s+of\\s+\\d{1,3}\\b"),
        Regex("\\b\\d{1,3}\\s*(?:pcs?|pieces?|count)\\b"),
    )
    var removedMetadata = false
    metadata.forEach { pattern ->
        if (pattern.findAll(text).any { match ->
            Regex("[0-9]+(?:\\.[0-9]+)?").findAll(match.value).any { it.value.toBigDecimal().signum() <= 0 }
        }) return null
        if (pattern.containsMatchIn(text)) removedMetadata = true
        text = pattern.replace(text, " ")
    }

    val tokens = Regex("[\\p{L}\\p{N}]+").findAll(text)
        .map { match -> producePluralAliases[match.value] ?: match.value }
        .toSet()
    if (tokens.isEmpty()) return if (removedMetadata) emptySet() else null
    val allowed = allowedProduceQualifiers + allowedNouns
    return tokens.takeIf { it.all(allowed::contains) }
}

private val allowedProduceQualifiers = setOf(
    "fresh", "local", "organic", "imported", "green", "red", "yellow", "orange",
    "small", "medium", "large", "seedless", "royal", "gala", "pink", "white",
    "black", "purple", "ripe", "raw", "whole", "farm", "seasonal", "baby",
)

private val fruitNouns = setOf(
    "apple", "banana", "orange", "mango", "grape", "pomegranate", "anar", "guava", "amrood",
    "papaya", "watermelon", "muskmelon", "pineapple", "pear", "peach", "plum", "kiwi",
    "strawberry", "blueberry", "lemon", "lime", "mosambi", "chikoo", "sapota", "sitaphal",
    "jackfruit", "kathal", "coconut", "nariyal", "dragonfruit", "cherry", "apricot", "fig",
    "date", "dates", "lychee", "litchi", "raspberry", "blackberry",
)

internal fun isLiteralProduceNoun(word: String): Boolean = word in fruitNouns || word in vegetableNouns

/** An attested singular/plural pair, not every produce noun (e.g. spinach).
 * Only the untouched noun is eligible; normalization must not erase a modifier. */
internal fun isSingularProduceCountNoun(noun: String): Boolean =
    noun.lowercase(Locale.ROOT).let { it in producePluralAliases.values && isLiteralProduceNoun(it) }

internal fun isNeutralProduceSaleSize(size: String): Boolean = groceryPackMeasurePattern.matches(size) &&
    groceryPackMeasures(size).singleOrNull()?.baseValue?.signum() == 1 && produceTokens(size, emptySet())?.isEmpty() == true

/** The original literal, when present, cannot be laundered into a different item by
 * a later search or preference rewrite. A specifically requested prepared product
 * is not a bare produce noun. No seller text is consulted here. */
internal data class ProduceLiteral(val noun: String, val qualifiers: Set<String>)
private val produceNouns by lazy { fruitNouns + vegetableNouns }

internal fun ParsedItem.bareProduceSubject(): ProduceLiteral? {
    fun subject(value: String): ProduceLiteral? {
        val words = produceTokens(value.trim().trimEnd('.', '!', '?', '।'), produceNouns) ?: return null
        val noun = words.singleOrNull(::isLiteralProduceNoun) ?: return null
        return ProduceLiteral(noun, words - noun)
    }
    return subject(rawText) ?: subject(query)
}

/** One seller field against this literal. A required subject must carry the crop
 * and every requested qualifier; any other field may be measure metadata only.
 * Unrecognised tokens fail closed. Same decision as the former nested check. */
internal fun ProduceLiteral.sellerFieldAgrees(value: String, requireSubject: Boolean): Boolean {
    val nouns = if (noun in vegetableNouns) vegetableNouns else fruitNouns
    val category = if (noun in vegetableNouns) IntentProduceCategory.VEGETABLES else IntentProduceCategory.FRUITS
    val tokens = produceTokens(value, nouns) ?: return false
    val identities = tokens.intersect(nouns)
    return (!requireSubject || tokens.containsAll(qualifiers)) &&
        produceContextAgrees(category, noun, tokens, requireSubject) &&
        (identities == setOf(noun) || !requireSubject && identities.isEmpty())
}

/** Private first display only. A parenthetical legend must independently name the
 * same crop on both sides; no qualifier or unknown word may disappear. */
internal fun ProduceLiteral.ownsTranslatedSellerTitles(parent: String, edition: String): Boolean {
    if (qualifiers.isNotEmpty() || '(' !in parent && '(' !in edition) return false
    val canonical = ProductLexicon.completeIdentityNoun(noun)?.takeIf(::isLiteralProduceNoun) ?: return false
    val subject = ProduceLiteral(canonical, emptySet())
    fun qualifier(raw: String): String? {
        val legend = sellerMarketLegend.matchEntire(raw)
        val title = (legend?.groupValues?.get(1) ?: raw).lowercase(Locale.ROOT)
        val modifier = if (ProductLexicon.completeIdentityNoun(title) == canonical) ""
            else title.substringBefore(' ').takeIf { ' ' in title && it in allowedProduceQualifiers } ?: return null
        val head = if (modifier.isEmpty()) title else title.substringAfter(' ')
        if (ProductLexicon.completeIdentityNoun(head) != canonical) return null
        if (legend != null) {
            val translation = legend.groupValues[2]
            if (head.equals(translation, true) || ProductLexicon.completeIdentityNoun(translation) != canonical) return null
        }
        return modifier.takeIf { subject.sellerFieldAgrees("$modifier $canonical".trim(), true) }
    }
    val p = qualifier(parent) ?: return false
    val e = qualifier(edition) ?: return false
    return p.isEmpty() || p == e
}

/** Positive evidence for cheap matching, not a suffix/ingredient test. Independent
 * SKU fields can each veto; a clean display name cannot erase a conflicting sale
 * edition. Unrecognised varieties need verification rather than an automatic cart. */
private fun ProduceLiteral.ownsCropEdition(source: String, title: String): Boolean {
    fun crop(word: String) = producePluralAliases[word] ?: word
    val label = title.lowercase(Locale.ROOT)
    return crop(source.lowercase(Locale.ROOT)) == noun && crop(label.substringAfterLast(' ')) == noun &&
        label.substringBeforeLast(' ', "") in documentedCropPrefixes[noun].orEmpty()
}

internal fun SwiggyMcpClient.RecommendationCandidate.provesBareProduce(request: ProduceLiteral,
    audit: AuditedIntentProvenance? = null, edition: SellingFormContrast? = null, measuredSource: String? = null,
    pinnedSource: String? = null, ordinarySource: String? = null, sourceItem: ParsedItem? = null): Boolean {
    if (catalogueIngredientsInvalid || catalogueQuantityInvalid || catalogueBrandUncertain) return false
    val evidence = catalogueIngredients ?: return false
    val titles = evidence.titlesFor(spinId, skuId)?.takeIf { it.isNotEmpty() } ?: return false
    val raw = evidence.fieldsFor(spinId, skuId) ?: return false
    val sizes = catalogueQuantityFields()
    if (catalogueQuantity != null && (sizes == null || !evidence.agreesOnSharedFields(spinId, skuId, sizes))) return false
    // An explicitly named, source-audited product already has a whole-title
    // check covering the seller, variant AND secondary fields. A category
    // request still needs independent evidence of the kind of produce.
    if (audit != null && edition == null && sourceItem?.intentQuantityProvenance?.produceCategory == null &&
        request.qualifiers.isNotEmpty() && sourceItem?.avoidPhrases?.isEmpty() == true &&
        produceTokens(audit.merchandise.merchantNoun, produceNouns) == request.qualifiers + request.noun &&
        produceContextAgrees(if (request.noun in vegetableNouns) IntentProduceCategory.VEGETABLES else IntentProduceCategory.FRUITS,
            request.noun, request.qualifiers, title = false) && swiggyOwnsMerchandise(audit, this)) return true
    // Older responses may include a bound seller title without the request
    // flag. Only a verbatim, unqualified title can stand alone for identity.
    // No amount or other property is inferred from that title.
    if (!merchandiseEvidenceRequested) return sourceItem != null && sourceItem.avoidPhrases.isEmpty() &&
        edition == null && audit == null && catalogueBrand == null && request.qualifiers.isEmpty() &&
        variant == null && subtitle == null && sizes.isNullOrEmpty() &&
        label.equals(sourceItem.query, true) && titles.all { it == label } && raw.all { it == label } &&
        request.sellerFieldAgrees(label, true)
    // An original, source-bound "fresh, not frozen/dried" choice can already be discharged
    // by a complete current-SKU title or a separate, exact "Fresh" sale edition. Retain
    // the crop, every additional qualifier and the ordinary ambiguous-legume restriction.
    if (edition?.wanted == "fresh" && request.qualifiers.all { it == edition.wanted } &&
        ProductLexicon.sameQualifiedNoun(request.noun,edition.subject) &&
        request.sellerFieldAgrees("fresh " + request.noun,true) && evidence.showsSellingForm(edition,this)) return true
    val display = variant?.takeIf(String::isNotBlank)?.let { label.removeSuffix(" · $it") } ?: label
    // Only default bare requests can use a documented, complete crop edition.
    // The variety cannot supply a brand, measure, processing claim or another title.
    if (ordinarySource != null && request.qualifiers.isEmpty() && catalogueBrand == null &&
        subtitle.isNullOrBlank() && variant != null && isNeutralProduceSaleSize(variant) &&
        groceryPackMeasures(variant).singleOrNull()?.dimension == GroceryPackDimension.WEIGHT &&
        sizes?.any { (key,value) -> key != "subTitle" && value == variant } == true &&
        sizes.all { it.second == variant } && titles.all { it == display } &&
        raw.all { it == display || it == variant } &&
        request.ownsCropEdition(ordinarySource, display)) return true
    // A maker prefix cannot supply a missing qualifier in the literal fallback.
    if (pinnedSource != null && catalogueBrand?.name?.let { nounAfterSellerMaker(display, it) }
            ?.let { !request.sellerFieldAgrees(it, true) } == true) return false
    // Translate the complete seller noun only. Never strip a maker to make a title fit:
    // it could actually describe a preparation, variety, or another product.
    if (pinnedSource != null && catalogueBrand == null && titles.all { it == display } &&
        raw.all { it == display || it == variant || isNeutralProduceSaleSize(it) } &&
        provesMeasuredProduceTitle(request, pinnedSource, display)) return true
    // The untouched, independently measured source and *each* current SKU title must name
    // this precise commodity. Only an attested whole translation, never a flavour or brand.
    if (measuredSource != null && request.qualifiers.isEmpty() && catalogueBrand == null && !sizes.isNullOrEmpty() &&
        measuredSubjectTokens(measuredSource)?.singleOrNull() == request.noun &&
        sellerMarketLegend.matches(display) && swiggyMeasuredProduceSubjectMatches(measuredSource,this) &&
        titles.all { measuredSellerTitleMatches(measuredSource,request.noun,it) } &&
        (raw + sizes.map { it.second } + listOfNotNull(variant,subtitle).filter(String::isNotBlank))
            .all { it in titles || isNeutralProduceSaleSize(it) }) return true
    // An exact, dated-to-this-offer declaration may describe a single outer, never
    // the number of pieces. The independent quantity resolver still owns that decision.
    val outer = variant?.takeIf { '·' in it || ';' in it }?.let { ownedOuterAndNetSize() }
        ?.takeIf { it.outer in produceOuters && it.size.dimension == GroceryPackDimension.WEIGHT }
    val auditedOuter = audit?.takeIf { it.role == "physical_total" && variant?.let(::plainProduceOuterLabel) == true }
        ?.let { auditedVariantNetContents(it) }?.takeIf { it.primaryTitle in titles && it.size.dimension == GroceryPackDimension.WEIGHT }
    val neutralOuter = variant?.takeIf { (outer != null || auditedOuter != null) && it !in titles && it != display }
    // A separately printed outer is metadata only when the existing quantity
    // validator proves the same SKU also declares one independent net weight.
    // This never supplies a piece count or authorizes another sale form.
    val printedOuter = sizes?.singleOrNull { it.first == "quantityDescription" }?.second?.takeIf { field ->
        audit?.role in setOf("physical_total", "requested_pieces") && audit?.packaging == null &&
            field.startsWith("1 ") && field.drop(2) in produceOuters &&
            swiggyCatalogueSourcePhysicalMeasure(this, defaultVariant = true) { it in produceOuters }
                ?.dimension == GroceryPackDimension.WEIGHT
    }
    // Inspect the entire seller claim first. Only closed affirmative forms of ONE crop
    // may project to "organic <crop>"; never erase another merchandise word or denial.
    // A verified standalone denial of processing is not a crop qualifier.
    // Recheck ownership here. No title or size is excused by this comparison.
    val denial = subtitle?.takeIf { sourceItem != null && excludedProcessingForm(sourceItem) != null }
    fun agrees(field: String, needTitle: Boolean): Boolean {
        if (!needTitle && field == denial) return true
        if (!needTitle && (field == neutralOuter || field == printedOuter)) return true
        return request.sellerFieldAgrees(field, needTitle) ||
            (affirmativeCrop.matchEntire(field)?.let {
                swiggyHasAffirmativeOrganicClaim(field) && request.sellerFieldAgrees("organic " + it.groupValues[1], needTitle)
            } == true)
    }
    if (!(titles + display).all { agrees(it, true) }) return false
    // A literal exclusion already checked by catalogueContentHold can be printed
    // only in the seller receipt. Identify its field by key, not by display echo.
    // Require the requested SKU size independently of that statement.
    val exclusionDetail = sourceItem?.let { item ->
        val literal = item.sourceLiteralExclusions.singleOrNull() ?: return@let null
        if (item.quantity != com.example.beta.automation.Quantity.Default || catalogueBrand != null ||
            item.sellingFormContrast != null || item.avoidPhrases != listOf(literal)) return@let null
        val detail = raw.singleOrNull { it.equals("Without $literal", ignoreCase = true) } ?: return@let null
        if (subtitle != null && subtitle != detail || !swiggyHasExplicitIngredientAbsence(detail, literal) ||
            !item.rawText.endsWith(" $detail", ignoreCase = true)) return@let null
        // Bind both the crop and the size to the original words, not a preference rewrite.
        val positive = item.rawText.dropLast(detail.length + 1)
        val amount = groceryPackMeasurePattern.findAll(positive).singleOrNull() ?: return@let null
        val size = amount.value
        val title = titles.distinct().singleOrNull() ?: return@let null
        if (!isNeutralProduceSaleSize(size) || !positive.removeRange(amount.range).trim().equals(title, true) ||
            groceryPackMeasurePattern.findAll(item.query).singleOrNull()?.value != size ||
            (display != title && display != "$title $size")) return@let null
        // Every independent size observation must agree; a subtitle cannot supply a size.
        if (sizes.isNullOrEmpty() || sizes.none { it.first != "subTitle" } ||
            sizes.any { (key, value) -> value != (if (key == "subTitle") detail else size) } ||
            (variant != null && variant != size) || raw.any { it != title && it != size && it != detail }) return@let null
        listOf("subTitle" to detail, "subtitle" to detail).singleOrNull { entry ->
            evidence.fieldsFor(spinId, skuId, except = entry)?.size == raw.size - 1
        }
    }
    val cropFields = evidence.fieldsFor(spinId, skuId, except = exclusionDetail) ?: return false
    return (cropFields + sizes.orEmpty().filterNot { it == exclusionDetail }.map { it.second } +
        listOfNotNull(variant, subtitle.takeIf { exclusionDetail == null }).filterNot(String::isBlank))
        .all { agrees(it, false) }
}

private val affirmativeCrop = Regex("""(?:certified |non-gmo |100(?:\.0+)?% )?organic ([a-z]+)(?: without preservatives)?""", RegexOption.IGNORE_CASE)
private val produceOuters = setOf("bag", "pack", "packet")

// Only an outer + a single gram amount. An edition, accessory or promotion is not size metadata.
private fun plainProduceOuterLabel(raw: String): Boolean {
    val text = raw.lowercase(Locale.ROOT)
    val comma = text.split(',').map(String::trim)
    if (comma.size == 2) return comma.first() in produceOuters && isNeutralProduceSaleSize(comma.last())
    return comma.size == 1 && text.substringAfterLast(' ') in produceOuters &&
        isNeutralProduceSaleSize(text.substringBeforeLast(' '))
}

private val vegetableNouns = setOf(
    "tomato", "potato", "onion", "carrot", "cucumber", "capsicum", "drumstick", "moringa",
    "brinjal", "eggplant", "okra", "bhindi", "cabbage", "cauliflower", "broccoli", "spinach",
    "palak", "coriander", "dhaniya", "lettuce", "bean", "beans", "pea", "peas", "pumpkin",
    "bottlegourd", "lauki", "bittergourd", "karela", "ridgegourd", "turai", "zucchini", "radish",
    "mooli", "beetroot", "turnip", "garlic", "ginger", "greenchilli", "chilli", "chili", "corn",
    "maize", "sweetpotato", "yam", "celery", "kale", "springonion", "leek", "mushroom",
)

private val producePluralAliases = mapOf(
    "anaar" to "anar",
    "apples" to "apple", "bananas" to "banana", "oranges" to "orange", "mangoes" to "mango",
    "mangos" to "mango", "grapes" to "grape", "guavas" to "guava", "papayas" to "papaya",
    "watermelons" to "watermelon", "pineapples" to "pineapple", "pears" to "pear", "peaches" to "peach",
    "plums" to "plum", "kiwis" to "kiwi", "strawberries" to "strawberry", "blueberries" to "blueberry",
    "lemons" to "lemon", "limes" to "lime", "cherries" to "cherry", "figs" to "fig",
    "tomatoes" to "tomato", "potatoes" to "potato", "onions" to "onion", "carrots" to "carrot",
    "cucumbers" to "cucumber", "drumsticks" to "drumstick", "brinjals" to "brinjal", "eggplants" to "eggplant",
    "cabbages" to "cabbage", "cauliflowers" to "cauliflower", "beans" to "bean", "peas" to "pea",
    "pumpkins" to "pumpkin", "radishes" to "radish", "beetroots" to "beetroot", "turnips" to "turnip",
    "mushrooms" to "mushroom",
)
