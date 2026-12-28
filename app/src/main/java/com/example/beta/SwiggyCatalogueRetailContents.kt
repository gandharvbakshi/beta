package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import java.util.Locale

/** One cart unit contains one named outer container and N inner pieces.
 * Never infer this relationship from adjacency ("Box 6 pcs"), history or SKU names.
 */
internal data class SwiggyCatalogueRetailContents(val container: String, val innerPieces: Int)
internal data class SwiggyCatalogueContentsAnalysis(
    val contents: SwiggyCatalogueRetailContents? = null,
    val issue: Boolean = false,
)

private val singularContainer = "(?:tetra[ -]+pack|pack|packet|bag|bottle|carton|can|tin|tub|jar|box|bar|block|loaf|bunch|roll|refill|pouch|sachet|tube)"
private val innerPieces = "(?:pieces?|pcs?)"
private val contentsPatterns = listOf(
    Regex("(?<![a-z0-9.,/+\\-])(?:1 +)?($singularContainer) +of +([1-9][0-9]{0,2}) *$innerPieces\\b", RegexOption.IGNORE_CASE),
    Regex("(?<![a-z0-9.,/+\\-])1 +($singularContainer) *\\( *([1-9][0-9]{0,2}) *$innerPieces *\\)", RegexOption.IGNORE_CASE),
)
private val reverseContentsPatterns = listOf(
    Regex("(?<![a-z0-9.,/+\\-])([1-9][0-9]{0,2}) *$innerPieces +per +(?:1 +)?($singularContainer)\\b", RegexOption.IGNORE_CASE),
    Regex("(?<![a-z0-9.,/+\\-])([1-9][0-9]{0,2}) *$innerPieces +in +(?:a|one|1) +($singularContainer)\\b", RegexOption.IGNORE_CASE),
)
private val barePieces = Regex("(?<![a-z0-9.,/+\\-])([1-9][0-9]{0,2}) *$innerPieces\\b", RegexOption.IGNORE_CASE)
private val oneOuter = Regex("(?<![a-z0-9.,/+\\-])1 +($singularContainer)\\b", RegexOption.IGNORE_CASE)
private val containerMention = Regex("\\b(?:tetra[ -]+packs?|packs?|packets?|bags?|bottles?|cartons?|cups?|cans?|tins?|tubs?|jars?|box(?:es)?|bars?|blocks?|loaf|loaves|bunch(?:es)?|rolls?|refills?|pouch(?:es)?|sachets?|tubes?|sprays?|matchbox(?:es)?)\\b", RegexOption.IGNORE_CASE)
private val unsupportedRelationship = Regex("[×+/÷=]|\\b(?:x|times|each|per|and|or|with|extra|bonus|additional|plus|sets?|bundles?|combos?|multipacks?|sleeves|trays|free|get|buy)\\b", RegexOption.IGNORE_CASE)
private val qualifiedRelationship = Regex(
    "[~<>≤≥≈±]|\\b(?:not|no|non|without|except|excluding|empty|replacement|compatible|fits?|supports?|" +
        "$GROCERY_UNCERTAIN_SCOPE_WORDS|instead|approx(?:imately)?|about|around|estimated|nearly|almost|" +
        "min(?:imum)?|max(?:imum)?|up\\s*to|at\\s+least|at\\s+most|less\\s+than|more\\s+than)\\b",
    RegexOption.IGNORE_CASE,
)
private fun containerKey(text: String) = text.lowercase(Locale.ROOT).replace(Regex("tetra[ -]+pack"), "tetra_pack")
private data class ContentsMatch(val range: IntRange, val contents: SwiggyCatalogueRetailContents)

private fun contentsMatches(text: String): List<ContentsMatch> =
    contentsPatterns.flatMap { pattern -> pattern.findAll(text).map { match ->
        ContentsMatch(match.range, SwiggyCatalogueRetailContents(containerKey(match.groupValues[1]), match.groupValues[2].toInt()))
    }.toList() } + reverseContentsPatterns.flatMap { pattern -> pattern.findAll(text).map { match ->
        ContentsMatch(match.range, SwiggyCatalogueRetailContents(containerKey(match.groupValues[2]), match.groupValues[1].toInt()))
    }.toList() }

/** A source size may explain a typed variation label only if that whole label states the same relation. */
internal fun SourceRetailCountReceipt.matchesTypedContents(text: String): Boolean =
    contentsMatches(text).singleOrNull()?.let {
        text.substring(it.range) == text.trim() && it.contents.container == packaging &&
            size?.unit == "piece" && size.value.compareTo(it.contents.innerPieces.toBigDecimal()) == 0
    } == true

private fun hasUnownedContentsConnector(text: String, owned: List<IntRange>): Boolean =
    Regex("\\b(?:of|in)\\b", RegexOption.IGNORE_CASE).findAll(text).any { connector ->
        owned.none { it.first <= connector.range.first && it.last >= connector.range.last }
    }

/** Deny conflicting or unsupported relations; never complete missing proof. */
internal fun swiggyCatalogueContainerRelationConflicts(
    candidate: RecommendationCandidate, container: String, literalIdentity: String,
): Boolean = swiggyRawCatalogueFields(candidate).withIndex().any { (index, field) ->
    val relations = contentsMatches(field)
    if (relations.any { it.contents.container != container }) return@any true
    val remainder = field.toCharArray()
    relations.forEach { relation -> relation.range.forEach { remainder[it] = ' ' } }
    val text = String(remainder)
    val owned = if (index == 0) Regex(
        "(?<![A-Za-z0-9_])${Regex.escape(literalIdentity)}(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE,
    ).findAll(text).map { it.range }.toList() else emptyList()
    hasUnownedContentsConnector(text, owned)
}

/** Positive relationships must exist wholly within ONE provider-owned field.
 * Every other raw field may corroborate or veto, never complete half a proof.
 */
internal fun swiggyCatalogueContents(candidate: RecommendationCandidate, literalSourceIdentity: String? = null,
    extraVetoFields: List<String> = emptyList()): SwiggyCatalogueContentsAnalysis {
    if (candidate.catalogueQuantityIssue() != null) return SwiggyCatalogueContentsAnalysis(issue = true)
    val metadata = candidate.catalogueQuantityFields() ?: return SwiggyCatalogueContentsAnalysis()
    val proofs = metadata.flatMap { (_, field) ->
        contentsMatches(field).filter { match ->
            // The quantity field must state the relationship, not mention it
            // inside a negation, comparison, accessory name or conditional.
            field.removeRange(match.range).trim(' ', '.', '(', ')').isEmpty()
        }
    }
    if (proofs.isEmpty()) return SwiggyCatalogueContentsAnalysis()
    val contents = proofs.map { it.contents }.distinct().singleOrNull()
        ?: return SwiggyCatalogueContentsAnalysis(issue = true)
    val fields = swiggyRawCatalogueFields(candidate) + extraVetoFields
    if (swiggyCatalogueHasUnresolvedBundle(fields)) return SwiggyCatalogueContentsAnalysis(issue = true)
    for ((index, field) in fields.withIndex()) {
        // Unsupported numeric spellings/units must not be removed as punctuation.
        if (field.any { it.code > 127 && it != '·' || it.isISOControl() }) return SwiggyCatalogueContentsAnalysis(issue = true)
        val matches = contentsMatches(field)
        if (matches.size > 1 || matches.any { it.contents != contents }) return SwiggyCatalogueContentsAnalysis(issue = true)
        var remainder = field
        if (matches.isNotEmpty()) remainder = remainder.replaceRange(matches.single().range, " ")
        val pieces = barePieces.findAll(remainder).toList()
        if (pieces.size > 1 || pieces.any { it.groupValues[1].toInt() != contents.innerPieces } ||
            matches.isNotEmpty() && pieces.isNotEmpty()) return SwiggyCatalogueContentsAnalysis(issue = true)
        remainder = barePieces.replace(remainder, " ")
        val outers = oneOuter.findAll(remainder).toList()
        if (outers.size > 1 || outers.any { containerKey(it.groupValues[1]) != contents.container } ||
            matches.isNotEmpty() && outers.isNotEmpty()) return SwiggyCatalogueContentsAnalysis(issue = true)
        remainder = oneOuter.replace(remainder, " ")
        // A source-grounded product nominal in the title is identity, not an
        // additional outer container. Metadata and explicit relationships
        // above are never masked; neither are numbers/qualifiers below.
        val identityPattern = literalSourceIdentity?.let { Regex(
            "(?<![A-Za-z0-9_])${Regex.escape(literalSourceIdentity)}(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE,
        ) }
        val originalIdentity = if (index == 0) identityPattern?.findAll(field)?.toList()?.singleOrNull() else null
        // Bare-ness is checked before removing any quantity text. A title
        // such as "Tea Bags of 25 Pieces" must not lose its competing relation
        // when the generic piece count is removed from the remainder.
        val bareIdentity = originalIdentity != null && !Regex(
            "^[ \\t]*(?:[(:/×+0-9]|(?:of|per|in|each|x)\\b)", RegexOption.IGNORE_CASE,
        ).containsMatchIn(field.substring(originalIdentity.range.last + 1))
        val identityRanges = if (bareIdentity) requireNotNull(identityPattern).findAll(remainder)
            .map { it.range }.toList() else emptyList()
        // A connector surviving the complete relationship parser is not a
        // bare identity, on either side of it and regardless of punctuation.
        // Literal product nominals can own their own words (cream of wheat),
        // but cannot own a separate "- of 25 pieces" / "25 pieces in" clause.
        val unownedConnector = hasUnownedContentsConnector(remainder, identityRanges)
        if (groceryIntentContainsNumericAtom(remainder) || unsupportedRelationship.containsMatchIn(remainder) ||
            qualifiedRelationship.containsMatchIn(remainder) || unownedConnector ||
            containerMention.findAll(remainder).any { mention -> containerKey(mention.value) != contents.container &&
                identityRanges.none { it.first <= mention.range.first && it.last >= mention.range.last } }) {
            return SwiggyCatalogueContentsAnalysis(issue = true)
        }
    }
    return SwiggyCatalogueContentsAnalysis(contents)
}

/**
 * Read a source-piece count only from one complete provider-owned quantity
 * field. Raw display fields can corroborate that number or veto it, but never
 * establish it. This is intentionally separate from the V2 piece resolver.
 */
internal fun swiggyCatalogueSourcePieceCount(candidate: RecommendationCandidate, literalSourceIdentity: String? = null): Int? {
    if (candidate.catalogueQuantityIssue() != null || candidate.catalogueIngredientsInvalid) return null
    val metadata = candidate.catalogueQuantityFields() ?: return null
    // Search may also supply independent SKU titles. They can contradict a
    // quantity field, never supply a missing positive piece count.
    val projected = swiggyRawCatalogueFields(candidate)
    val extra = candidate.catalogueIngredients?.let {
        if (!it.agreesOnSharedFields(candidate.spinId, candidate.skuId, metadata)) return null
        it.fieldsFor(candidate.spinId, candidate.skuId)?.filterNot(projected::contains) ?: return null
    }.orEmpty()
    val rawFields = projected + extra
    if (swiggyCatalogueHasUnresolvedBundle(rawFields)) return null

    val directCounts = metadata.mapNotNull { (_, field) -> exactWholePieceCount(field) }
    val contents = swiggyCatalogueContents(candidate, literalSourceIdentity, extra)
    if (contents.issue) return null
    val authoritative = (directCounts + listOfNotNull(contents.contents?.innerPieces)).distinct().singleOrNull() ?: return null

    // The contents analyzer performs field-by-field relation validation,
    // including unknown-number and qualified-claim rejection. For direct
    // measures, require every raw numeric atom to be that exact piece amount;
    // a title/SKU number can never be silently ignored as a product code.
    if (contents.contents == null && !rawFields.all {
            rawFieldConfirmsOnlyMeasure(it, GroceryPackMeasure.of(authoritative.toBigDecimal(), "pieces"), authoritative)
        }) return null
    if (swiggyCatalogueQuantityConflict(candidate)) return null
    return authoritative
}

private fun exactWholePieceCount(field: String): Int? {
    val match = groceryPackMeasurePattern.matchEntire(field.trim()) ?: return null
    val amountText = match.groups[1]?.value ?: return null
    val unit = match.groups[2]?.value ?: return null
    if (!amountText.matches(Regex("[1-9][0-9]{0,2}"))) return null
    val measure = runCatching { GroceryPackMeasure.of(amountText.toBigDecimal(), unit) }
        .getOrNull() ?: return null
    if (measure.dimension != GroceryPackDimension.PIECES || measure.baseValue.stripTrailingZeros().scale() > 0) return null
    return measure.baseValue.intValueExact().takeIf { it in 1..999 }
}

/** A generic source wrapper needs one complete SKU-bound physical measure.
 * Display fields may veto it, but cannot establish or complete the measure. */
internal fun swiggyCatalogueSourcePhysicalMeasure(candidate: RecommendationCandidate, singleNamedUnit: String? = null,
    defaultVariant: Boolean = false, acceptsIndependentOuter: ((String) -> Boolean)? = null): GroceryPackMeasure? =
    sourcePhysicalMeasure(candidate, singleNamedUnit, defaultVariant, acceptsIndependentOuter)

private val repeatedSalesName = Regex("""[\p{L}\p{M}]+(?:[ -][\p{L}\p{M}]+)*""")
private val metricContainer = Regex("(.+?)[ \\t]+($singularContainer)", RegexOption.IGNORE_CASE)
/** A printed amount and its enclosing package; neither proves contents or cart quantity. */
internal fun printedListingPack(variant: String): Pair<String, String>? =
    printedSaleForm(variant, ::isLiteralContentContainer)

/** A grouping of the crop can label a shopper-visible listing, not prove a piece or pack count.
 * Other non-enclosing forms (a roll or bar, for example) may be different merchandise. */
internal fun printedProduceListing(variant: String): Pair<String, String>? =
    printedSaleForm(variant) { isLiteralContentContainer(it) || groceryIntentRetailContainerKey(it) == "bunch" }

private fun printedSaleForm(variant: String, accepts: (String) -> Boolean): Pair<String, String>? =
    metricContainer.matchEntire(variant)?.takeIf { accepts(it.groupValues[2]) }?.let {
        it.groupValues[1] to (groceryIntentRetailContainerKey(it.groupValues[2]) ?: return null)
    }
private val singularSellingContainer = Regex(singularContainer, RegexOption.IGNORE_CASE)
private val foodHeads = setOf("juice", "drink", "water", "seeds", "beans", "nuts")
// A private second opinion may propose one fully displayed seller edition of a bare
// food noun. Do not erase these words from the request, title, or cart identity.
private val ordinarySellerEditions = setOf("fresh", "plain", "toned", "pasteurised", "pasteurized", "rolled")
private val foodModifiers = ordinarySellerEditions + setOf("skimmed", "whole", "ground", "raw", "roasted",
    "salted", "unsalted", "unsweetened")

internal fun ordinarySellerEditionOf(noun: String, title: String): Boolean {
    if (!isBareGroceryIntentCommodityHead(noun)) return false
    if (title.equals(noun, ignoreCase = true)) return true
    val cut = title.indexOf(' ')
    return cut > 0 && title.substring(0,cut).lowercase(Locale.ROOT) in ordinarySellerEditions &&
        title.substring(cut+1).equals(noun, ignoreCase = true)
}

// A capacity stamped on a vessel is not a volume of groceries. A compound merchandising
// field is only net-content evidence for a positively recognised, complete contents noun.
// None of these modifiers is optional for identity or evidence of a dietary property.
private fun namesPackedContents(value: String, dimension: GroceryPackDimension): Boolean =
    dimension == GroceryPackDimension.WEIGHT && isDocumentedWeighedStaple(value) || knownPackedContentsNoun(value)

/** Lexical retrieval hint only. Does not establish form, mass, volume, stock or count. */
internal fun knownPackedContentsNoun(value: String): Boolean {
    val literal = value.lowercase(Locale.ROOT).split(' ')
    // Cut forms are not pieces-per-pack evidence; the caller accepts physical totals only.
    val words = if (literal.last() in groceryCutForms) literal.dropLast(1) else literal
    fun ingredient(word: String) = isBareGroceryIntentCommodityHead(word) || isLiteralProduceNoun(word) || isLiteralPlantIngredient(word)
    return words.isNotEmpty() && (ingredient(words.last()) || words.last() in foodHeads) &&
        words.dropLast(1).all { ingredient(it) || it in foodModifiers }
}

internal class AuditedSkuNetContents(val primaryTitle: String, val size: GroceryPackMeasure)

/** Deny-only, after ordinary identity and physical-size validation. A scalar sales variant
 * can be a single object's size or capacity. Only sum an existing contents receipt or an
 * already recognised contents subject, independently named on this exact selected variation. */
internal fun RecommendationCandidate.provesPhysicalContents(units: Int, size: GroceryPackMeasure, listing: AuditedSkuNetContents?,
    matchesRequestedName: (String) -> Boolean): Boolean {
    if (catalogueIngredientsInvalid || catalogueBrandUncertain || sellerVesselRole(this) != null) return false
    val evidence = catalogueIngredients ?: return false
    if (!evidence.agreesOnSharedFields(spinId, skuId, catalogueQuantityFields() ?: return false)) return false
    if (listing?.size == size) return true // already checked all owned names and the complete edition
    val titles = evidence.titlesFor(spinId, skuId)?.takeIf { it.isNotEmpty() } ?: return false
    val maker = catalogueBrand?.let {
        if (it.source != "search_variation" || it.spinId != spinId || it.skuId != skuId) return false
        it.name
    }
    return titles.all { title ->
        val subject = maker?.let { nounAfterSellerMaker(title, it) } ?: title
        // A recognised qualified food inside the exact source AND seller name
        // can classify a single measured sale. Never discard the prefix to
        // compare identities or to justify multiplying retail units.
        val qualified = subject.substringAfter(' ', "").lowercase(Locale.ROOT)
        val singleSale = units == 1 && matchesRequestedName(subject) && !hasNonContentsMetricRole() &&
            (size.dimension == GroceryPackDimension.WEIGHT && subject.lowercase(Locale.ROOT) in standardWeighedFoodNames ||
                qualified.substringBefore(' ') in foodModifiers && namesPackedContents(qualified, size.dimension)) &&
            catalogueQuantityFields().orEmpty().any { (field, value) ->
                field != "subTitle" && groceryPackMeasurePattern.matches(value.trim()) &&
                    groceryPackMeasures(value) == setOf(size)
            }
        singleSale || namesPackedContents(subject, size.dimension) &&
            (matchesRequestedName(subject) || matchesRequestedName(title))
    }
}

// Capture malformed values too: they must still veto a conflicting seller field.
// Only literalNetMetric's whole-scalar and dimension checks can establish a net amount.
private val statedNetMetric = Regex("net (weight|volume|quantity|contents)(?:[ \\t]*:[ \\t]*|[ \\t]+)(.+)", RegexOption.IGNORE_CASE)
// Negative evidence only (including an amount and its property split across two fields).
private val nonContentsMetricRole = Regex("""(?i)\b(?:capacity|tare|load|yields?|dilution|diluted|doses?|dosage|servings?|strength|active ingredient)\b""")

/** A semantic witness cannot overrule an explicit conflicting seller measurement role. */
internal fun RecommendationCandidate.hasNonContentsMetricRole(): Boolean =
    (swiggyRawCatalogueFields(this) + catalogueIngredients?.fieldsFor(spinId, skuId).orEmpty())
        .any(nonContentsMetricRole::containsMatchIn)
internal fun literalNetMetric(field: String): GroceryPackMeasure? {
    val claim = statedNetMetric.matchEntire(field.trim()) ?: return null
    val scalar = groceryPackMeasurePattern.matchEntire(claim.groupValues[2]) ?: return null
    val size = GroceryPackMeasure.of(scalar.groupValues[1].toBigDecimal(),scalar.groupValues[2])
    return size.takeIf { it.baseValue.signum() > 0 && when (claim.groupValues[1].lowercase(Locale.ROOT)) {
        "weight" -> it.dimension == GroceryPackDimension.WEIGHT
        "volume" -> it.dimension == GroceryPackDimension.VOLUME
        else -> it.dimension in setOf(GroceryPackDimension.WEIGHT, GroceryPackDimension.VOLUME)
    } }
}

/** A complete seller declaration, never a bare scalar copied between views of the same field.
 * This names a metric for ONE sale unit; it cannot by itself establish additivity. */
internal fun RecommendationCandidate.hasExplicitNetMetric(size: GroceryPackMeasure): Boolean {
    val raw = catalogueQuantityFields() ?: return false
    val seller = catalogueIngredients ?: return false
    val titles = seller.titlesFor(spinId, skuId)?.takeIf { it.isNotEmpty() } ?: return false
    if (catalogueIngredientsInvalid ||
        !seller.agreesOnSharedFields(spinId, skuId, raw) || sellerVesselRole(this) != null) return false
    if (titles.none { label == it || variant != null && label == "$it · $variant" }) return false
    // When the printed declaration is the only positive witness, unfamiliar prose
    // can qualify its meaning even without another number ("after adding water").
    val facts = raw.map { it.second } + seller.fieldsFor(spinId,skuId).orEmpty() + listOfNotNull(variant,subtitle)
    return raw.any { literalNetMetric(it.second) == size } && facts.all { field ->
        when {
            nonContentsMetricRole.containsMatchIn(field) -> false
            statedNetMetric.matches(field.trim()) -> literalNetMetric(field) == size
            else -> field in titles || groceryPackMeasurePattern.matches(field.trim()) &&
                groceryPackMeasures(field) == setOf(size) || neutralStorageNote.matches(field)
        }
    }
}

/** A legacy sale label may end with its actual size, optionally followed by an incidental piece
 * count. It is not a recipe from which to extract a matching substring. Modern seller titles
 * always win: never manufacture them from a display string when the requested copy is absent. */
private fun saleLabelSubject(label: String, size: GroceryPackMeasure): String? {
    val atoms = groceryPackMeasurePattern.findAll(label).toList()
    if (atoms.isEmpty()) return label.takeIf(String::isNotBlank)
    val measure = atoms.first()
    if (GroceryPackMeasure.of(measure.groupValues[1].toBigDecimal(),measure.groupValues[2]) != size) return null
    val tail = label.substring(measure.range.last + 1).trim()
    if (tail.isNotEmpty() && exactWholePieceCount(tail) == null) return null
    return label.substring(0,measure.range.first).trimEnd(' ', '\t','·').takeIf(String::isNotEmpty)
}

internal fun RecommendationCandidate.standardPhysicalContentsProven(item: ParsedItem, size: GroceryPackMeasure, units: Int): Boolean {
    if (catalogueQuantityIssue() != null || catalogueIngredientsInvalid || catalogueBrandUncertain || sellerVesselRole(this) != null) return false
    val raw = catalogueQuantityFields().orEmpty()
    val owned = catalogueIngredients
    val direct = owned?.titlesFor(spinId,skuId).orEmpty()
    // A legacy response need not repeat the title in a second envelope, but the size used
    // for multiplying units must still come from the same live sale variation, not a label.
    if (units > 1 && raw.isEmpty()) return false
    if ((merchandiseEvidenceRequested || owned != null) && (direct.isEmpty() || raw.isEmpty() ||
            owned?.agreesOnSharedFields(spinId,skuId,raw) != true)) return false
    val fields = swiggyRawCatalogueFields(this) + owned?.fieldsFor(spinId,skuId).orEmpty()
    if (fields.any { nonContentsMetricRole.containsMatchIn(it) || statedNetMetric.matches(it.trim()) && literalNetMetric(it) != size }) return false
    val display = variant?.let { label.removeSuffix(" · $it") } ?: label
    val names = (direct + display).distinct().map { saleLabelSubject(it,size) ?: return false }
    // A second use of the same number is not corroboration unless the whole field
    // carries that sale size or repeats one already checked seller title.
    val secondary = raw.map { it.second } + listOfNotNull(variant,subtitle) +
        owned?.fieldsFor(spinId,skuId).orEmpty().filterNot { it in direct }
    if (secondary.any { field -> groceryPackMeasures(field).any {
                it.dimension == GroceryPackDimension.WEIGHT || it.dimension == GroceryPackDimension.VOLUME
            } && !(groceryPackMeasurePattern.matches(field.trim()) && groceryPackMeasures(field) == setOf(size) ||
                parseSingleOuterNetSize(field)?.size == size || literalNetMetric(field) == size ||
                saleLabelSubject(field,size)?.let { name -> names.any { it.equals(name,true) } } == true)
        }) return false
    // A subtitle can describe a portion, yield or specification, not the variation sold.
    // Even when owned by this SKU it can only veto, or explicitly declare the net quantity.
    val amounts = raw.filter { (key,value) -> key != "subTitle" ||
        literalNetMetric(value)?.let(this::hasExplicitNetMetric) == true }.map { it.second } +
        if (units > 1 || merchandiseEvidenceRequested || owned != null) emptyList() else listOfNotNull(variant)
    val sellerSize = amounts.any {
        groceryPackMeasurePattern.matches(it.trim()) && groceryPackMeasures(it) == setOf(size) ||
            parseSingleOuterNetSize(it)?.size == size || literalNetMetric(it) == size
    } || units == 1 && !merchandiseEvidenceRequested && owned == null && groceryPackMeasures(display).contains(size)
    if (!sellerSize || !isSwiggyCandidateAllowed(item,this)) return false
    val maker = catalogueBrand?.let {
        if (it.source != "search_variation" || it.spinId != spinId || it.skuId != skuId) return false
        it.name
    }
    val subjects = names.map { title -> maker?.let { nounAfterSellerMaker(title,it) } ?: title }
    val source = item.query
    fun same(a: String,b: String) = com.example.beta.automation.ProductLexicon.sameQualifiedNoun(a,b)
    if (subjects.any { !same(it,subjects.first()) }) return false
    val title = subjects.first()
    val container = metricContainer.matchEntire(title)
        ?.takeIf { groceryIntentRetailContainerKey(it.groupValues[2]) in setOf("pack","packet","tetra_pack") }
    val basic = container?.groupValues?.get(1) ?: title
    // A source-qualified unit size can be printed in the search phrase too. The original
    // amount, package identity and corrections already passed their own validators; only
    // separate that whole identical size for comparing nouns, never for new arithmetic.
    val sourceNoun = groceryPackMeasurePattern.findAll(source).toList().singleOrNull()?.takeIf {
        units == 1 && GroceryPackMeasure.of(it.groupValues[1].toBigDecimal(),it.groupValues[2]) == size
    }?.let { source.removeRange(it.range).trim().replace(Regex("[ \\t]+")," ") } ?: source
    val sourceNamesPackage = container != null && same(sourceNoun,title)
    if (sourceNamesPackage && units != 1) return false
    val literal = same(sourceNoun,title) || same(sourceNoun,basic) || item.strictMatchPhrase?.let { same(it,title) } == true
    val checkedProduce = item.measuredProduceSubject?.let { swiggyMeasuredProduceSubjectMatches(it,this) } == true
    val sameLocalProduce = size.dimension == GroceryPackDimension.WEIGHT && subjects.all { it == title } &&
        item.sourceNamesSameMeasuredProduce(title) &&
        raw.any { (key,value) -> key != "subTitle" && groceryPackMeasurePattern.matches(value) &&
            groceryPackMeasures(value) == setOf(size) }
    fun freshSubject(name: String) = if (name.startsWith("fresh ",true)) name.substringAfter(' ') else name
    // The UI joins a title and its variant with a middle dot. For category recognition
    // only, use the original title when both parts are independently bound to this SKU.
    val categoryView = if (variant != null && label == "$display · $variant" &&
        direct.isNotEmpty() && direct.all { it == display } && size.dimension == GroceryPackDimension.WEIGHT &&
        raw.any { (key,value) -> key != "subTitle" && value == variant &&
            groceryPackMeasurePattern.matches(value) && groceryPackMeasures(value) == setOf(size) }
    ) copy(label = display) else this
    val confirmedProduce = (literal || same(freshSubject(sourceNoun),freshSubject(basic))) &&
        IntentProduceCategory.entries.any { swiggyIntentProduceCandidateMatches(it,categoryView) }
    val words = basic.split(' ')
    // A complete existing dietary/processing property is not a new food noun.
    // It remains part of literal source/seller identity and the ordinary diet predicates.
    val edible = namesPackedContents(basic,size.dimension) || words.indices.drop(1).any { cut ->
        groceryIntentWholeProperty(words.take(cut).joinToString(" ")) != null &&
            namesPackedContents(words.drop(cut).joinToString(" "),size.dimension)
    }
    val repeatableNetWeight = size.dimension == GroceryPackDimension.WEIGHT &&
        isDocumentedCerealFlour(basic) && direct.isNotEmpty() && same(sourceNoun,basic)
    // "225 g of X" owns a purchase total; "225 g X" can be a rating or model size.
    // Pair that original span only with one seller-declared net unit of the same
    // merchandise. The typed catalogue routine vetoes inconsistent sibling fields.
    val atom = item.intentQuantityProvenance?.local
    val oneRequestedTotal = units == 1 && display in direct && !sourceNamesPackage &&
        same(sourceNoun,title) && !swiggyNeedsExactHealthProduct(item) &&
        atom != null && atom.source == item.rawText && isSourcePhysicalTotal(atom) &&
        GroceryPackMeasure.of(atom.value,atom.unit) == size
    // A bare measure may be an object's capacity. Only accept the full food
    // preparation named in the original request and one seller-declared net unit.
    val preparedSale = units == 1 && size.dimension == GroceryPackDimension.WEIGHT &&
        words.size == 2 && words[1].lowercase(Locale.ROOT) in preparedProduceForms &&
        isLiteralProduceNoun(words[0].lowercase(Locale.ROOT)) && basic == title && display in direct &&
        names.all { it.equals(title, true) } && sourceNoun.equals(title, true) &&
        (item.strictMatchPhrase == null || item.strictMatchPhrase.equals(title, true)) &&
        !swiggyNeedsExactHealthProduct(item) && hasExplicitNetMetric(size) &&
        groceryPackMeasurePattern.matchAt(item.rawText, 0)?.let { match ->
            GroceryPackMeasure.of(match.groupValues[1].toBigDecimal(), match.groupValues[2]) == size &&
                item.rawText.substring(match.range.last + 1).trim().equals(title, true)
        } == true
    // Standard's complete food names can corroborate a simple SKU weight, not a
    // named outer. A suggested phrase cannot supply a missing source qualifier.
    val proof = item.intentQuantityProvenance
    val standardWeight = size.dimension == GroceryPackDimension.WEIGHT && title == basic &&
        names.all { it.equals(title, true) } && title.lowercase(Locale.ROOT) in standardWeighedFoodNames &&
        sourceNoun.equals(title, true) && (item.strictMatchPhrase == null || item.strictMatchPhrase.equals(title, true)) &&
        raw.any { (key,value) -> key != "subTitle" && groceryPackMeasurePattern.matches(value.trim()) &&
            groceryPackMeasures(value) == setOf(size) } &&
        (intentEvidenceTokens(item.rawText).containsAll(intentEvidenceTokens(title)) ||
            // A saved override keeps the original, independently revalidated numeric source.
            proof?.numericSourceQuery != null && proof.rawText == item.rawText && proof.query == item.query &&
                proof.strictMatchPhrase.equals(title, true))
    return (literal && edible || standardWeight || preparedSale || checkedProduce || sameLocalProduce || confirmedProduce) ||
        repeatableNetWeight && literal && hasExplicitNetMetric(size) ||
        oneRequestedTotal && (hasExplicitNetMetric(size) || ownedOuterAndNetSize(requireDeclaredNet = true)?.size == size)
}

/** A size on the seller's named sale unit is an offer, not a shopper-requested weight.
 * If the shopper did specify a size it must agree. Never use this label for weight-to-packs conversion. */
internal fun RecommendationCandidate.requestedSellingSize(proof: AuditedIntentProvenance): SwiggyRetailOfferContents.SellingSizeLabel? {
    if (proof.role != "retail_units" || proof.sourceGenericOuter || proof.merchandise.compoundOuterSpelling != null ||
        proof.merchandise.pieceContents != null) return null
    return ownedSellingSize(proof.packaging ?: return null,
        proof.packAtom?.let { GroceryPackMeasure.of(it.value, it.unit) }, proof.merchandise::matchesSourceName)
}

/** One explicitly named sale pack on this variation. Its printed size is not, by itself,
 * proof of a shopper-requested physical total. Keep the original declared price/quantity roles. */
internal fun RecommendationCandidate.physicalSellingLabel(proof: AuditedIntentProvenance): SwiggyRetailOfferContents.SellingSizeLabel? {
    if (proof.role != "physical_total" || proof.packaging != null || proof.packAtom != null ||
        proof.sourceGenericOuter || proof.merchandise.compoundOuterSpelling != null || proof.merchandise.pieceContents != null) return null
    val field = catalogueQuantityFields()?.singleOrNull { it.first == "quantityDescription" }?.second ?: return null
    // A package wrapper is not another sized item. "One bottle" on a jug listing,
    // for example, does not establish which vessel the size describes.
    val form = field.removePrefix("1 ").takeIf { field == "1 $it" && it in setOf("pack","packet","bag","pouch") } ?: return null
    return ownedSellingSize(form, null, proof.merchandise::matchesSourceName)
}

/** SKU-bound sale-label fact, never proof of how the shopper meant a source phrase. */
internal fun RecommendationCandidate.ownedSellingSize(container: String, requested: GroceryPackMeasure?,
    matchesTitle: (String) -> Boolean): SwiggyRetailOfferContents.SellingSizeLabel? =
    verifiedSellingLabel(container, requested, requireUnmeasuredCount = true, matchesTitle)

/** What the seller printed on this edition. Neither the shopper's count nor cart authority is a seller fact. */
internal fun RecommendationCandidate.printedSellingEditionFor(source: SourceRetailCountReceipt): SwiggyRetailOfferContents.SellingSizeLabel? {
    if (source.needsSellerNoun || source.qualifier != null || source.attachedIngredient != null) return null
    val noun = source.source.substring(source.identity)
    val requested = source.size?.let { GroceryPackMeasure.of(it.value, it.unit) }
    return verifiedSellingLabel(source.packaging, requested, requireUnmeasuredCount = false) {
        it.equals(noun, ignoreCase = true)
    }
}

private fun RecommendationCandidate.verifiedSellingLabel(container: String, requested: GroceryPackMeasure?,
    requireUnmeasuredCount: Boolean, matchesTitle: (String) -> Boolean): SwiggyRetailOfferContents.SellingSizeLabel? {
    if (catalogueBrand != null || catalogueBrandUncertain || catalogueIngredientsInvalid || catalogueQuantityIssue() != null) return null
    val raw = variant ?: return null
    val field = metricContainer.matchEntire(raw) ?: return null
    val form = field.groupValues[2]
    if (!isLiteralContentContainer(form) || groceryIntentRetailContainerKey(form) != container) return null
    val literalSize = field.groupValues[1]
    val size = groceryPackMeasurePattern.matchEntire(literalSize) ?: return null
    val measure = GroceryPackMeasure.of(size.groupValues[1].toBigDecimal(), size.groupValues[2])
    if (measure.dimension !in setOf(GroceryPackDimension.WEIGHT, GroceryPackDimension.VOLUME) ||
        measure.baseValue.signum() <= 0 || requested != null && measure != requested) return null
    val seller = catalogueIngredients ?: return null
    val titles = seller.titlesFor(spinId, skuId).orEmpty()
    val title = titles.firstOrNull() ?: return null
    if (!matchesTitle(title) || !repeatedSalesName.matches(title) ||
        titles.any { it != title } || label !in setOf(title, "$title · $raw") ||
        containerMention.containsMatchIn(title) || sourceNominalHasAmountOrRelation(title) ||
        swiggyOuterSizeTitleHasPromotionOrRelationship(title) || sellerVesselRole(this) != null) return null
    val qty = catalogueQuantityFields() ?: return null
    if (!seller.agreesOnSharedFields(spinId,skuId,qty)) return null
    val single = "1 $form"
    val corroboratedSingle = qty.any { (key,v) -> key == "quantityDescription" && v == single }
    fun isSize(v: String) = v == literalSize || literalNetMetric(v) == measure
    // "Two packs" can name two sale units. "Two bottles" counts physical objects:
    // a seller's capacity label alone does not tell us how many bottles the SKU contains.
    if (requireUnmeasuredCount && requested == null && container !in setOf("pack", "packet") && !corroboratedSingle) return null
    if (qty.none { (key,v) -> key in setOf("variant","variantName") && v == raw } ||
        raw !in seller.variantsFor(spinId,skuId).orEmpty() ||
        qty.any { (key,v) -> when (key) {
            "variant", "variantName" -> v != raw
            "packSize" -> !isSize(v)
            else -> v != raw && !isSize(v) && !(key == "quantityDescription" && v == single)
        } } || seller.variantsFor(spinId,skuId).orEmpty().any { it != raw } ||
        (seller.fieldsFor(spinId,skuId).orEmpty() + listOfNotNull(subtitle)).any {
            it != title && it != raw && !isSize(it) && !(corroboratedSingle && it == single)
        } ||
        swiggyCatalogueQuantityConflict(this) || swiggyCatalogueHasUnresolvedBundle(swiggyRawCatalogueFields(this))) return null
    val declared = measure.takeIf { qty.any { (_,v) -> literalNetMetric(v) == measure } }
    return SwiggyRetailOfferContents.SellingSizeLabel(raw, requireNotNull(catalogueQuantity), literalSize, declared)
}

/** A complete sale name followed by a net measure, or a metric followed by an enclosing package.
 * Repeated projections of one seller field are not independent facts. The source must explicitly
 * name the whole edition; no inferred adjective, container count or dietary claim is granted. */
internal fun RecommendationCandidate.auditedVariantNetContents(proof: AuditedIntentProvenance): AuditedSkuNetContents? {
    val counted = proof.role == "retail_units" && proof.packAtom != null
    if (!counted && (proof.role != "physical_total" || proof.packaging != null || proof.packAtom != null)) return null
    val raw = variant ?: return null
    val fieldsOfName = if (',' in raw) raw.split(',').map(String::trim)
        .takeIf { it.size in 2..3 && it.none(String::isEmpty) } ?: return null else emptyList()
    val splitEdition = fieldsOfName.size == 3
    // This layout can establish the net size of a sale unit, not how many named containers it holds.
    val plain = groceryPackMeasurePattern.matches(raw)
    val measureThenOuter = metricContainer.matchEntire(raw)?.takeIf { isLiteralContentContainer(it.groupValues[2]) }
    if (splitEdition && !counted || counted &&
        (fieldsOfName.size !in 2..3 || proof.packaging !in setOf(null, "pack", "packet"))) return null
    val size = raw.takeIf { plain } ?: fieldsOfName.lastOrNull() ?: measureThenOuter?.groupValues?.get(1) ?: return null
    val exact = groceryPackMeasurePattern.matchEntire(size) ?: return null
    if (catalogueIngredientsInvalid || swiggyCatalogueQuantityConflict(this)) return null
    val names = catalogueIngredients?.titlesFor(spinId, skuId)?.takeIf { it.isNotEmpty() } ?: return null
    val name = names.first()
    // "bag, 1 kg" and "1 kg bag" state the same net size, not the
    // number of bags. Only an entire singular enclosure can take this role;
    // a sales edition (including "empty bag") still has to match the source.
    val prefix = fieldsOfName.firstOrNull()
    val outerThenMeasure = prefix != null && singularSellingContainer.matches(prefix) && isLiteralContentContainer(prefix)
    val edition = if (splitEdition) "$prefix $name" else if (outerThenMeasure) name else prefix ?: name
    val measure = GroceryPackMeasure.of(exact.groupValues[1].toBigDecimal(), exact.groupValues[2])
    if (measure.dimension !in setOf(GroceryPackDimension.WEIGHT, GroceryPackDimension.VOLUME) ||
        measure.baseValue.signum() <= 0) return null
    fun confirmedField(value: String): Boolean = proof.sellerProperties()?.let { required ->
        sellerAssessment?.matches(required, this) == true && required.requirements.any { it.text.equals(value, true) }
    } == true
    if (counted) {
        // [outer, measure] and [edition, outer, measure] describe the same sale-unit geometry.
        // A general pack is not evidence of the number of physical pouches, bottles or cartons.
        val outer = fieldsOfName[fieldsOfName.lastIndex - 1].lowercase(Locale.ROOT)
        if (outer !in setOf("pack", "packet") ||
            !(proof.packaging == outer || proof.packaging == null && confirmedField(outer))) return null
        val atom = proof.packAtom ?: return null
        if (GroceryPackMeasure.of(atom.value, atom.unit) != measure) return null
    }
    fun plainEdition(modifier: String) = !containerMention.containsMatchIn(modifier) &&
        !qualifiedRelationship.containsMatchIn(modifier) && !unsupportedRelationship.containsMatchIn(modifier) &&
        !qualifiedProcessingLabel.containsMatchIn(modifier) && !propertyHasUnprovedNegation(modifier) &&
        groceryIntentPropertiesIn(modifier).isEmpty() && swiggyIngredientClaimAlarms(modifier).isEmpty()
    if (splitEdition && !plainEdition(fieldsOfName.first())) return null
    // Unknown variety words are not a new food dictionary. They must be individually
    // corroborated on this unchanged offer; neither a search hint nor a sibling SKU counts.
    val confirmedVariety = splitEdition && confirmedField(fieldsOfName.first())
    if (!repeatedSalesName.matches(name) || !namesPackedContents(name, measure.dimension) || !repeatedSalesName.matches(edition) ||
        !(edition == name || namesPackedContents(edition, measure.dimension) || confirmedVariety) ||
        !(proof.merchandise.matchesSourceName(edition) || counted && !splitEdition &&
            sellerAssessment?.namesMerchandise(proof, this, edition) == true) ||
        names.any { !it.equals(name, true) } || names.none { label == it || label == "$it · $raw" }) return null
    if (!edition.equals(name, true) && (!edition.endsWith(" $name", true) || catalogueBrand != null)) return null
    val quantity = catalogueQuantityFields() ?: return null
    // Instamart's direct variation can supply only quantityDescription. Only a
    // measured enclosure (not an edition, title or subtitle) may use this route.
    if (plain || (outerThenMeasure || measureThenOuter != null) && quantity.first().first == "quantityDescription") {
        if (!catalogueIngredients.agreesWithSizeProjection(spinId, skuId, raw, quantity)) return null
    } else if (quantity.none { (key, value) -> key in setOf("variant", "variantName") && value == raw } ||
        raw !in catalogueIngredients.variantsFor(spinId, skuId).orEmpty()) return null
    val fields = quantity.map { it.second } + catalogueIngredients.fieldsFor(spinId, skuId).orEmpty() + listOfNotNull(subtitle)
    if (fields.any { it != raw && it != size && it !in names } ||
        quantity.any { (key, value) -> key == "packSize" && value != size } ||
        swiggyCatalogueHasUnresolvedBundle(fields)) return null
    return AuditedSkuNetContents(name, measure)
}

// A condition/material on a seller's outer container is not its contents or size.
// Only discharge this complete, typed field when the bound primary titles also
// identify this singular selling form. All other fields retain their vetoes.
private val describedOuter = Regex("1[ \\t]+(?:sealed|glass|plastic|metal|paper|cardboard)[ \\t]+($singularContainer)", RegexOption.IGNORE_CASE)
internal fun swiggyAuditedDescribedOuterMeasure(candidate: RecommendationCandidate, container: String): GroceryPackMeasure? {
    val metadata = candidate.catalogueQuantityFields() ?: return null
    val description = metadata.singleOrNull { it.first == "quantityDescription" }?.second ?: return null
    val form = describedOuter.matchEntire(description.trim())?.groupValues?.get(1) ?: return null
    if (groceryIntentRetailContainerKey(form) != container || candidate.catalogueIngredientsInvalid ||
        swiggyCatalogueQuantityConflict(candidate) || swiggyCatalogueHasUnresolvedBundle(swiggyRawCatalogueFields(candidate))) return null
    val names = candidate.catalogueIngredients?.titlesFor(candidate.spinId, candidate.skuId) ?: return null
    val primary = candidate.variant?.let { candidate.label.removeSuffix(" · $it") } ?: candidate.label
    if (names.isEmpty() || names.any { !it.equals(primary, ignoreCase = true) } ||
        !primary.endsWith(" $form", ignoreCase = true) || containerMention.findAll(primary).count() != 1 ||
        unsupportedRelationship.containsMatchIn(primary) || qualifiedRelationship.containsMatchIn(primary) ||
        Regex("\\b(?:for|of|in)\\b", RegexOption.IGNORE_CASE).containsMatchIn(primary)) return null
    val sizes = metadata.filter { (k, v) -> k in setOf("variantName", "variant", "packSize") &&
        groceryPackMeasurePattern.matches(v.trim()) }.map { it.second }
    if (sizes.isEmpty()) return null
    // A second bound observation of this SKU may contradict the quantity
    // snapshot even with matching names and IDs. Unknown fields cannot vote it away.
    val observed = candidate.catalogueIngredients.fieldsFor(candidate.spinId, candidate.skuId) ?: return null
    if (observed.any { it !in sizes && it != description && !it.equals(primary, true) }) return null
    return sourcePhysicalMeasure(candidate, container, false, null, describedOuterProven = true)
}

private fun sourcePhysicalMeasure(candidate: RecommendationCandidate, singleNamedUnit: String?,
    defaultVariant: Boolean, acceptsIndependentOuter: ((String) -> Boolean)?, describedOuterProven: Boolean = false): GroceryPackMeasure? {
    (candidate.ownedOuterAndNetSize() ?: singleNamedUnit?.let { candidate.privateListingNetSize() })?.let { fact ->
        return fact.size.takeIf { (singleNamedUnit == null || singleNamedUnit == fact.outer) &&
            (acceptsIndependentOuter == null || acceptsIndependentOuter(fact.outer)) }
    }
    val metadata = candidate.catalogueQuantityFields() ?: return null
    // One sale unit and its net mass/volume are complementary, not competing
    // measurements. Only set aside the singular, source-compatible SKU field.
    // It remains subject to every raw-field, bundle and size check below.
    val independentOuter = if (singleNamedUnit == null && acceptsIndependentOuter != null)
        metadata.singleOrNull { it.first == "quantityDescription" }?.second
            ?.let { singleOuterSellingUnit.matchEntire(it.trim())?.groupValues?.get(1) }
            ?.lowercase(Locale.ROOT)?.replace(Regex("[ -]+"), "_")
            ?.takeIf { (it in measuredNamedForms || it in setOf("pack", "packet", "tetra_pack")) && acceptsIndependentOuter(it) }
        else null
    if (independentOuter != null && (candidate.catalogueIngredientsInvalid ||
            candidate.catalogueIngredients?.agreesOnSharedFields(candidate.spinId, candidate.skuId, metadata) == false)) return null
    val authoritative = metadata.filterNot { (key, field) ->
        key == "subTitle" || (key == "quantityDescription" && independentOuter != null) ||
            singleNamedUnit != null && isSingleNamedUnitField(field, singleNamedUnit)
    }.mapNotNull { (_, field) ->
        groceryPackMeasurePattern.matchEntire(field.trim())?.let { match ->
            runCatching { GroceryPackMeasure.of(match.groupValues[1].toBigDecimal(), match.groupValues[2]) }.getOrNull()
        }
    }.distinct().singleOrNull() ?: return null
    if (authoritative.dimension !in setOf(GroceryPackDimension.WEIGHT, GroceryPackDimension.VOLUME) ||
        authoritative.baseValue.signum() <= 0) return null
    val fields = swiggyRawCatalogueFields(candidate, if (describedOuterProven) "quantityDescription" else null)
    val dietaryView = defaultVariant && fields.none { promotionContext.containsMatchIn(it) }
    fun compatible(field: String): Boolean =
        rawFieldConfirmsOnlyMeasure(field, authoritative, dietaryView = dietaryView) ||
            singleNamedUnit != null && namedUnitAndMeasureAgree(field, singleNamedUnit, authoritative)
    if (fields.all(::compatible)) return authoritative
    // A variation can state its selling unit and net size separately. Discharge only
    // the typed, singular outer count; title, variant and subtitle keep their veto.
    val outer = independentOuter ?: return null
    if (fields.any { promotionContext.containsMatchIn(it) } || swiggyCatalogueQuantityConflict(candidate)) return null
    if (metadata.none { (key, value) -> key in setOf("packSize", "variantName", "variant") &&
            groceryPackMeasurePattern.matches(value.trim()) }) return null
    if (candidate.catalogueIngredientsInvalid) return null
    val evidence = candidate.catalogueIngredients
    val ownedFields = evidence?.let { it.fieldsFor(candidate.spinId, candidate.skuId) ?: return null }.orEmpty()
    val declaration = metadata.single { it.first == "quantityDescription" }.second
    val titles = evidence?.titlesFor(candidate.spinId, candidate.skuId).orEmpty()
    // The display can repeat either of the typed facts. Only strip a display join we
    // can reconstruct exactly from this SKU's seller title and actual selected variant.
    val repeatsOuter = candidate.variant == declaration
    val title = if (repeatsOuter) titles.firstOrNull { candidate.label == it || candidate.label == "$it · $declaration" }
        ?: return null else candidate.label
    val remaining = listOfNotNull(title, candidate.variant, candidate.subtitle) +
        metadata.filterNot { it.first == "quantityDescription" }.map { it.second } + ownedFields
    return authoritative.takeIf { remaining.all { field -> (field == declaration || compatible(field)) &&
        containerMention.findAll(field).all { groceryIntentRetailContainerKey(it.value) == outer }
    } }
}

private val singleOuterSellingUnit = Regex("1 +([a-z]+(?:[ -]pack)?)", RegexOption.IGNORE_CASE)

// Only called AFTER the selected SKU independently declared a complete "1 <unit>"
// and a complete physical measure. Ignore that same count once in a display field;
// leave every other number, negation, bundle cue and possible conflicting size intact.
private val singleRetailMention = Regex("(?<![^ \\t])1[ \\t]+[A-Za-z]+(?=[ \\t]|$)")
private fun namedUnitAndMeasureAgree(field: String, container: String, expected: GroceryPackMeasure): Boolean {
    val claim = singleRetailMention.findAll(field).singleOrNull { isSingleNamedUnitField(it.value, container) } ?: return false
    val previous = field.substring(0, claim.range.first).trimEnd(' ', '\t').lastOrNull()
    if (previous != null && !previous.isLetter() && previous != '·') return false
    return rawFieldConfirmsOnlyMeasure(field.replaceRange(claim.range, " "), expected)
}
/** A seller's typed "1 bottle" proves a container count, never its physical contents. */
internal fun swiggyNamedRetailSizeConfirmed(item: ParsedItem, candidate: RecommendationCandidate): Boolean {
    val proof = item.intentQuantityProvenance ?: return true
    val container = proof.retailContainer ?: return true
    val size = proof.unitSize ?: return true
    return swiggyCatalogueHasSingleRetailUnit(candidate, container) &&
        swiggyCatalogueSourcePhysicalMeasure(candidate, container) == GroceryPackMeasure.of(size.value, size.unit)
}

/** Display-only legacy offers cannot supply the proof needed by a generic
 * wrapper. Proven offers retain their typed dimension and original SKU facts. */
internal sealed interface SwiggyRetailOfferContents {
    val display: String

    data class DisplayOnly(override val display: String) : SwiggyRetailOfferContents {
        override fun toString(): String = "SwiggyRetailOfferContents.DisplayOnly(<redacted>)"
    }

    data class SellingSizeLabel(val variant: String, val catalogue: CatalogueQuantityEvidence, override val display: String,
        val declaredNet: GroceryPackMeasure? = null) : SwiggyRetailOfferContents {
        override fun toString(): String = "SwiggyRetailOfferContents.SellingSizeLabel(<redacted>)"
    }

    /** Named objects in one sale SKU, not untyped pieces or a physical measure. */
    data class NamedUnits(val perSale: Int, val form: String, val catalogue: CatalogueQuantityEvidence,
        val variant: String) : SwiggyRetailOfferContents {
        override val display: String get() = variant.substringBefore(" per ", variant)
        override fun toString(): String = "SwiggyRetailOfferContents.NamedUnits(<redacted>)"
    }

    data class Proven(
        val measure: GroceryPackMeasure,
        val catalogue: CatalogueQuantityEvidence,
        override val display: String,
    ) : SwiggyRetailOfferContents {
        override fun toString(): String = "SwiggyRetailOfferContents.Proven(<redacted>)"
    }

    data class ProvenComposite(
        val shape: CompositeRetailShape,
        val catalogue: CatalogueQuantityEvidence,
    ) : SwiggyRetailOfferContents {
        override val display: String get() = shape.display
        override fun toString(): String = "SwiggyRetailOfferContents.ProvenComposite(<redacted>)"
    }
}

private val namedSaleField = Regex("""([1-9][0-9]{0,2}) ([a-z]+(?:[ -][a-z]+)?)( per pack)?""")

/** The source counts the named objects. The variant states how many of THOSE objects
 * make up one sale SKU. Neither a title, a size, nor the independent seller judge can
 * manufacture that divisor. Keep both the direct field and the unaltered title bound. */
internal fun RecommendationCandidate.namedSaleUnits(proof: AuditedIntentProvenance): SwiggyRetailOfferContents.NamedUnits? {
    val raw = variant ?: return null
    val match = namedSaleField.matchEntire(raw) ?: return null
    if (catalogueBrand != null || catalogueBrandUncertain || catalogueIngredientsInvalid || catalogueQuantityIssue() != null) return null
    val form = proof.countedSaleForm ?: return null
    val units = match.groupValues[1].toInt()
    val nameOfUnit = match.groupValues[2]
    if (groceryIntentRetailContainerKey(nameOfUnit) != form ||
        (units == 1) != (nameOfUnit.replace('-', ' ') == form.replace('_',' ')) ||
        units > 1 && match.groups[3] == null) return null
    val evidence = catalogueIngredients ?: return null
    val quantity = catalogueQuantityFields() ?: return null
    if (quantity.none { (k,v) -> k in setOf("variant", "variantName") && v == raw } ||
        quantity.any { it.second != raw } || raw !in evidence.variantsFor(spinId, skuId).orEmpty()) return null
    val names = evidence.titlesFor(spinId, skuId).orEmpty()
    val title = names.firstOrNull() ?: return null
    val suffix = retailCountContainerPattern.findAll(title).lastOrNull { it.range.last == title.lastIndex &&
        it.range.first > 0 && title[it.range.first - 1] == ' ' && groceryIntentRetailContainerKey(it.value) == form }
    if (!proof.merchandise.matchesSourceName(title) && (suffix == null ||
            !proof.merchandise.matchesSourceName(title.substring(0,suffix.range.first - 1)))) return null
    if (names.any { it != title } || label !in setOf(title, "$title · $raw") ||
        (evidence.fieldsFor(spinId, skuId).orEmpty() + listOfNotNull(subtitle)).any { it != title && it != raw } ||
        swiggyCatalogueHasUnresolvedBundle(swiggyRawCatalogueFields(this)) || swiggyCatalogueQuantityConflict(this)) return null
    return SwiggyRetailOfferContents.NamedUnits(units, form, requireNotNull(catalogueQuantity), raw)
}

/** A complete typed provider field owns BOTH the multiplier and inner size.
 * Other raw fields can veto, never complete a split proof or imply a total.
 * This does not prove a named retail container or source purchase quantity. */
internal fun swiggyCatalogueCompositeShape(candidate: RecommendationCandidate): SwiggyRetailOfferContents.ProvenComposite? {
    val catalogue = candidate.catalogueQuantity ?: return null
    val metadata = candidate.catalogueQuantityFields() ?: return null
    val shape = metadata.mapNotNull { (_, field) -> exactCompositeRetailShape(field) }.distinct().singleOrNull()
        ?: return null
    val remainders = mutableListOf<String>()
    for (field in swiggyRawCatalogueFields(candidate)) {
        if (field.any { it.code > 127 && it !in setOf('×', '·') || it.isISOControl() } ||
            qualifiedRelationship.containsMatchIn(field)) return null
        val matches = compositeRetailShapeMatches(field)
        if (matches.size > 1 || matches.any { it.shape != shape }) return null
        val match = matches.singleOrNull()
        if (match != null && field.substring(0, match.range.first).trimEnd().lastOrNull() in
            setOf('+', '-', '.', ',', '/', '~', '<', '>')) return null
        val remainder = match?.let { field.replaceRange(it.range, " ") } ?: field
        if (groceryIntentContainsNumericAtom(remainder) || unsupportedRelationship.containsMatchIn(remainder)) return null
        remainders += remainder
    }
    if (swiggyCatalogueHasUnresolvedBundle(remainders)) return null
    return SwiggyRetailOfferContents.ProvenComposite(shape, catalogue)
}

internal fun swiggyProvenRetailOfferContents(
    candidate: RecommendationCandidate, literalSourceIdentity: String?,
): SwiggyRetailOfferContents.Proven? {
    val catalogue = candidate.catalogueQuantity ?: return null
    if (candidate.catalogueQuantityIssue() != null ||
        swiggyCatalogueHasUnresolvedBundle(swiggyRawCatalogueFields(candidate)) ||
        swiggyCatalogueQuantityConflict(candidate)) return null
    val physical = swiggyCatalogueSourcePhysicalMeasure(candidate)
    val pieces = swiggyCatalogueSourcePieceCount(candidate, literalSourceIdentity)
    // Conflicting dimensions never become a default package choice.
    if ((physical == null) == (pieces == null)) return null
    val measure = physical ?: GroceryPackMeasure.of(requireNotNull(pieces).toBigDecimal(), "pieces")
    val unit = when (measure.dimension) {
        GroceryPackDimension.WEIGHT -> "g"
        GroceryPackDimension.VOLUME -> "ml"
        GroceryPackDimension.PIECES -> "pieces"
        else -> return null
    }
    val display = measure.baseValue.stripTrailingZeros().toPlainString() + " " + unit
    return SwiggyRetailOfferContents.Proven(measure, catalogue, display)
}

// Disambiguate only a recognized dietary adjective in the packaging-operator
// scan. No replacement in the raw number, quantity, identity or dietary checks.
private val dietaryFreeAdjective = Regex("\\b(sugar|gluten|lactose)[ \\t-]+free\\b", RegexOption.IGNORE_CASE)
private val promotionContext = Regex("\\b(?:gift|sample|trial|promo(?:tion)?|complimentary|buy|get|bonus|extra|offer|freebie)s?\\b", RegexOption.IGNORE_CASE)

private fun ambiguousRetailRelationship(field: String, dietaryView: Boolean): Boolean {
    val operatorText = if (dietaryView) dietaryFreeAdjective.replace(field) { it.groupValues[1] + "free" } else field
    return qualifiedRelationship.containsMatchIn(field) || unsupportedRelationship.containsMatchIn(operatorText) ||
        swiggyCatalogueHasUnresolvedBundle(listOf(field))
}

/** A net size cannot establish the contents of an offer that also advertises another item. */
internal fun swiggyOuterSizeTitleHasPromotionOrRelationship(title: String): Boolean =
    promotionContext.containsMatchIn(title) || ambiguousRetailRelationship(title, dietaryView = true)

private fun rawFieldConfirmsOnlyMeasure(field: String, expected: GroceryPackMeasure, wholePieceLexeme: Int? = null,
    dietaryView: Boolean = false): Boolean {
    if (field.any { it.code > 127 && it != '·' || it.isISOControl() } ||
        ambiguousRetailRelationship(field, dietaryView)) return false

    val measures = groceryPackMeasurePattern.findAll(field).toList()
    // Repeated amounts in one field are not corroboration; they may encode a
    // range or competing offer. Separate provider fields may corroborate.
    if (measures.size > 1) return false
    val remainder = field.toCharArray()
    measures.singleOrNull()?.let { match ->
        val amount = match.groups[1] ?: return false
        val unit = match.groups[2]?.value ?: return false
        val amountText = amount.value
        val measure = runCatching { GroceryPackMeasure.of(amountText.toBigDecimal(), unit) }.getOrNull() ?: return false
        if (wholePieceLexeme != null && amountText != wholePieceLexeme.toString()) return false
        if (measure.dimension != expected.dimension || measure.baseValue.compareTo(expected.baseValue) != 0) return false
        // Leave signs/range/decimal punctuation in place for the numeric scan.
        // Otherwise matching the positive suffix of "-6", "5-6", or "6.5"
        // could erase the evidence that makes the raw field ambiguous.
        val prefix = field.substring(0, amount.range.first)
        val previous = prefix.trimEnd().lastOrNull()
        // A comma after a complete word and before whitespace separates a
        // label from its typed measure; it is not a decimal/grouping comma.
        // Signs (including spaced hyphens) remain ambiguous. The unmasked
        // remainder must still contain no other numeric atom below.
        val labelComma = previous == ',' && prefix.count { it == ',' } == 1 &&
            Regex("[A-Za-z][ \\t]*,[ \\t]+$").containsMatchIn(prefix)
        if (previous in setOf('+', '-', '−', '~', '<', '>', '≤', '≥', '≈', '±', '.', ',') && !labelComma) return false
        for (index in match.range) remainder[index] = ' '
    }
    return !groceryIntentContainsNumericAtom(String(remainder))
}

/** Null leaves the existing conservative arithmetic in charge. Zero is a hold.
 * The only new conversion is a source-proven count of the SAME outer container.
 * Defaults are resolved independently by the shared final quantity resolver.
 * Logical pieces, corrections and physical totals are not widened.
 */
internal fun swiggyCatalogueRetailCartQuantity(item: ParsedItem, candidate: RecommendationCandidate): Int? {
    val literal = item.containerContentsLiteralIdentity()
    // A provider's exact contents relation proves quantity, not a shortened
    // product identity. Apply the same complete source nominal gate as offers.
    if (item.containerContentsProof != null && literal == null) return 0
    val analysis = swiggyCatalogueContents(candidate, literal)
    if (analysis.issue) return 0
    val contents = analysis.contents ?: return if (item.containerContentsProof != null) 0 else null
    if (!swiggyNamedRetailSizeConfirmed(item, candidate)) return 0
    if (item.containerContentsProof != null) {
        val source = item.validContainerContentsProof() ?: return 0
        if (source.container != contents.container || source.inner.value.compareTo(contents.innerPieces.toBigDecimal()) != 0 ||
            !isSwiggyCandidateAllowed(item, candidate)) return 0
        return (item.quantity as? Quantity.Count)?.n?.takeIf { it in 1..20 } ?: 0
    }
    val proof = item.intentQuantityProvenance ?: return 0
    if (!item.requiresIntentQuantityProof || !groceryIntentSourceRetailReceiptValid(proof) ||
        proof.retailContainer != contents.container || !isSwiggyCandidateAllowed(item, candidate)) return 0
    return (item.quantity as? Quantity.Count)?.n?.takeIf { it in 1..20 } ?: 0
}
