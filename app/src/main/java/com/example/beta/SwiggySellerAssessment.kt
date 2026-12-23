package com.example.beta

/** Immutable server assessment bound to one exact normalized catalogue candidate. */
class SwiggySellerAssessment private constructor(
    private val policy: String,
    internal val snapshotFingerprint: String,
    private val requirement: SellerPropertyRequirement,
    private val spinId: String,
    private val skuId: String,
    private val label: String,
    private val variant: String?,
    private val subtitle: String?,
    private val catalogueIngredientsIdentity: String,
    private val catalogueBrand: SwiggyMcpClient.CatalogueBrandEvidence?,
    private val properties: List<String>,
) {
    /** True only while every identity/text/evidence binding remains unchanged. */
    internal fun matches(
        expectedRequirement: SellerPropertyRequirement,
        candidate: SwiggyMcpClient.RecommendationCandidate,
    ): Boolean = (policy == policyFor(expectedRequirement) ||
        policy == MAKER_POLICY && makerReceiptEligible(expectedRequirement, candidate.catalogueBrand)) &&
        snapshotFingerprint.matches(FINGERPRINT) &&
        requirement == expectedRequirement &&
        properties.size == expectedRequirement.properties.size &&
        properties.toSet() == expectedRequirement.properties.toSet() &&
        candidate.spinId == spinId && candidate.skuId == skuId &&
        candidate.label == label && candidate.variant == variant && candidate.subtitle == subtitle &&
        !candidate.catalogueIngredientsInvalid &&
        candidate.catalogueIngredients?.identityKey() == catalogueIngredientsIdentity &&
        candidate.catalogueBrand == catalogueBrand &&
        candidate.catalogueIngredients.supportsProcessingLabels(expectedRequirement, candidate)

    /** Combine the two owned name fields only for the row and unchanged SKU the server assessed. */
    internal fun namesMerchandise(proof: AuditedIntentProvenance, candidate: SwiggyMcpClient.RecommendationCandidate,
                                  goods: String): Boolean {
        val maker = catalogueBrand?.name ?: return false
        val required = proof.sellerProperties() ?: return false
        val names = candidate.catalogueIngredients?.titlesFor(candidate.spinId, candidate.skuId) ?: return false
        if (names.isEmpty() || names.any { !it.equals(goods, ignoreCase = true) }) return false
        val full = "$maker $goods"
        return policy == MAKER_POLICY && matches(required, candidate) &&
            makerKey(full) == makerKey(required.subject) && proof.merchandise.matchesSourceName(full)
    }

    override fun toString(): String = "SwiggySellerAssessment(<redacted>)"

    internal companion object {
        const val POLICY = "seller-assessment-v3"
        const val LITERAL_POLICY = "seller-assessment-v4-literal"
        const val MAKER_POLICY = "seller-assessment-v5-maker"
        const val METRIC_POLICY = "seller-assessment-v6-metric"
        // Policy selection only. The assessed seller fields and numeric comparisons belong to the server.
        private val metricSource = Regex("""(?<![a-z])(?:[0-9][0-9.,]*[ \t\u00a0\-\u2010-\u2013]*(?:mm|cm|m)|(?:milli|centi)?met(?:re|er)s?)(?![a-z])""")
        private val makerWords = Regex("[\\p{L}\\p{M}\\p{N}]+(?: [\\p{L}\\p{M}\\p{N}]+)*")
        private val makerSeparators = Regex("[\\s\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\-\\u2010-\\u2015]+")
        private fun makerKey(value: String): String = value.lowercase(java.util.Locale.ROOT)
            .replace(makerSeparators, " ").trim()

        /** V5 is a per-case opt-in for a source-quoted maker, never a batch policy. */
        private fun makerReceiptEligible(
            requirement: SellerPropertyRequirement,
            brand: SwiggyMcpClient.CatalogueBrandEvidence?,
        ): Boolean {
            if (policyFor(requirement) != POLICY || brand == null || brand.source != "search_variation") return false
            if (brand.spinId.isBlank() || brand.skuId.isBlank()) return false
            val maker = makerKey(brand.name)
            val subject = makerKey(requirement.subject)
            if (!makerWords.matches(maker) || !subject.startsWith("$maker ")) return false
            return requirement.requirements.any { quote ->
                val literal = makerKey(quote.text)
                literal == maker || literal == subject
            }
        }
        fun policyFor(requirement: SellerPropertyRequirement?): String {
            val source = requirement?.source?.text ?: return POLICY
            // Match the server's ASCII-only case folding and boundaries, including on Android's regex engine.
            val asciiFolded = buildString(source.length) {
                for (ch in source) append(if (ch in 'A'..'Z') ch.lowercaseChar() else ch)
            }
            return when {
                metricSource.containsMatchIn(asciiFolded) -> METRIC_POLICY
                literalProcessingLabel.containsMatchIn(source) -> LITERAL_POLICY
                else -> POLICY
            }
        }
        fun batchPolicy(requirements: List<SellerPropertyRequirement?>): String {
            val policies = requirements.map(::policyFor)
            return when {
                METRIC_POLICY in policies -> METRIC_POLICY
                LITERAL_POLICY in policies -> LITERAL_POLICY
                else -> POLICY
            }
        }
        private val FINGERPRINT = Regex("[0-9a-f]{64}")

        /** Validate exact wire shape and raw candidate binding before caller normalizes text. */
        fun parse(raw: JsonValue?, rawCandidate: JsonValue.Obj, expected: SellerPropertyRequirement,
                  normalizedCandidate: SwiggyMcpClient.RecommendationCandidate): SwiggySellerAssessment {
            val assessment = raw as? JsonValue.Obj ?: error("Missing seller assessment")
            require(assessment.duplicateKeys.isEmpty() && assessment.members.keys ==
                setOf("policy", "snapshotFingerprint", "requirement", "candidate", "properties"))
            val receiptPolicy = (assessment.members["policy"] as? JsonValue.Str)?.value
                ?: error("Invalid seller assessment policy")
            val makerReceipt = receiptPolicy == MAKER_POLICY
            require(receiptPolicy == policyFor(expected) || makerReceipt &&
                makerReceiptEligible(expected, normalizedCandidate.catalogueBrand))
            val fingerprint = (assessment.members["snapshotFingerprint"] as? JsonValue.Str)?.value
                ?: error("Invalid seller assessment fingerprint")
            require(FINGERPRINT.matches(fingerprint))
            val requirement = SellerPropertyRequirement.fromPayload(
                assessment.members["requirement"] ?: error("Missing seller assessment requirement"))
            require(requirement == expected) { "Changed seller assessment requirement" }

            val candidateMirror = assessment.members["candidate"] as? JsonValue.Obj
                ?: error("Missing seller assessment candidate")
            val mirrorKeys = setOf("spinId", "skuId", "label", "variant", "subtitle", "catalogueIngredients") +
                if (makerReceipt) setOf("catalogueBrand") else emptySet()
            require(candidateMirror.duplicateKeys.isEmpty() && candidateMirror.members.keys == mirrorKeys)
            require(rawCandidate.duplicateKeys.isEmpty())
            if (makerReceipt) {
                val rawBrand = rawCandidate.members["catalogueBrand"] as? JsonValue.Obj
                    ?: error("Missing assessed catalogue maker")
                require(rawBrand.duplicateKeys.isEmpty() && rawBrand.members.keys == setOf("name", "spinId", "skuId", "source"))
                require(candidateMirror.members["catalogueBrand"] == rawBrand)
                require(makerReceiptEligible(expected, normalizedCandidate.catalogueBrand))
            }
            val rawSpin = (rawCandidate.members["spinId"] as? JsonValue.Str)?.value
                ?: error("Invalid assessed candidate spin ID")
            val rawSku = (rawCandidate.members["skuId"] as? JsonValue.Str)?.value
                ?: error("Invalid assessed candidate SKU ID")
            val rawLabel = (rawCandidate.members["label"] as? JsonValue.Str)?.value
                ?: error("Invalid assessed candidate label")
            require(rawSpin.isNotBlank() && rawSku.isNotBlank() && rawLabel.isNotBlank())
            require((candidateMirror.members["spinId"] as? JsonValue.Str)?.value == rawSpin)
            require((candidateMirror.members["skuId"] as? JsonValue.Str)?.value == rawSku)
            require((candidateMirror.members["label"] as? JsonValue.Str)?.value == rawLabel)

            fun nullableText(key: String): String? {
                val rawValue = rawCandidate.members[key]
                val mirrorValue = candidateMirror.members[key] ?: error("Missing candidate mirror field")
                // The backend canonicalizes missing optional text to JSON null.
                val parsed = when (rawValue) {
                    null, JsonValue.Null -> null
                    is JsonValue.Str -> rawValue.value
                    else -> error("Invalid assessed candidate text")
                }
                val mirrored = when (mirrorValue) {
                    JsonValue.Null -> null
                    is JsonValue.Str -> mirrorValue.value
                    else -> error("Invalid seller assessment mirror text")
                }
                require(parsed == mirrored)
                return parsed
            }
            val variant = nullableText("variant")
            val subtitle = nullableText("subtitle")

            val rawIngredients = rawCandidate.members["catalogueIngredients"] ?: JsonValue.Null
            val mirroredIngredients = candidateMirror.members["catalogueIngredients"]
                ?: error("Missing candidate mirror ingredients")
            require(rawIngredients == mirroredIngredients) { "Changed seller assessment catalogue evidence" }
            val evidence = CatalogueIngredientEvidence.parse(rawIngredients, rawSpin, rawSku, emptySet())
                ?: error("Missing or invalid assessed catalogue evidence")
            require(normalizedCandidate.spinId == rawSpin && normalizedCandidate.skuId == rawSku &&
                normalizedCandidate.variant == variant && normalizedCandidate.subtitle == subtitle &&
                normalizedCandidate.catalogueIngredients == evidence &&
                !normalizedCandidate.catalogueIngredientsInvalid)

            val propertiesRaw = assessment.members["properties"] as? JsonValue.Arr
                ?: error("Invalid seller assessment properties")
            val properties = propertiesRaw.items.map { value ->
                (value as? JsonValue.Str)?.value ?: error("Invalid seller assessment property ID")
            }
            require(properties.size == properties.distinct().size &&
                properties.size == expected.properties.size && properties.toSet() == expected.properties.toSet()) {
                "Incomplete seller assessment property coverage"
            }
            return SwiggySellerAssessment(receiptPolicy, fingerprint, requirement, rawSpin, rawSku,
                normalizedCandidate.label, variant, subtitle, evidence.identityKey(), normalizedCandidate.catalogueBrand,
                properties.toList())
        }
    }
}
