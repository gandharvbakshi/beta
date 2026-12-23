package com.example.beta

import java.util.Locale

// Frozen compile-time view of the backend's food-role data. Never use it for
// identity, dietary suitability, measured size, or number of sale units.
internal fun isDocumentedWeighedStaple(wholeName: String): Boolean =
    wholeName.lowercase(Locale.ROOT) in documentedSolidFoodNames

// FSSAI cereal products, ch. 2.4, sections 1, 5, 17, 18 and 34. A category
// witness ONLY for an explicitly labelled net weight. Not a synonym list.
private val cerealFlourNames = setOf("wheat flour", "barley flour", "bajra flour", "pearl millet flour",
    "jowar flour", "sorghum flour", "ragi flour")

internal fun isDocumentedCerealFlour(name: String) = name.lowercase(Locale.ROOT) in cerealFlourNames

internal val groceryCutForms = setOf("slices", "flakes", "pieces")
