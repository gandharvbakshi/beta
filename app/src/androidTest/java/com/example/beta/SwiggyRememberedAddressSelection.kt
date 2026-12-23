package com.example.beta

import android.content.Context
import java.security.MessageDigest

internal data class SwiggyRememberedAddressSelection(
    val address: SwiggyMcpClient.SwiggyAddress,
    val source: String = "remembered_saved_address",
)

internal fun resolveRememberedSwiggyAddress(
    context: Context,
    addresses: List<SwiggyMcpClient.SwiggyAddress>,
): SwiggyRememberedAddressSelection {
    return resolveRememberedSwiggyAddress(context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE).all, addresses)
}

internal fun resolveRememberedSwiggyAddress(
    usage: Map<String, *>, addresses: List<SwiggyMcpClient.SwiggyAddress>,
): SwiggyRememberedAddressSelection {
    val latestUsageKey = latestUsageKey(usage)
        ?: throw IllegalStateException("No remembered Swiggy address selection exists yet.")
    val rememberedAddress = addresses.singleOrNull { it.id.isNotBlank() && usageKey(it.id) == latestUsageKey }
        ?: throw IllegalStateException("The remembered selection must identify exactly one fresh saved address.")

    return SwiggyRememberedAddressSelection(address = rememberedAddress)
}

internal fun assertRememberedAddressMatchesCurrentCart(
    currentCartAddressId: String?,
    rememberedAddressId: String,
) {
    if (currentCartAddressId.isNullOrBlank()) return
    check(currentCartAddressId == rememberedAddressId) {
        "The current cart address does not match the remembered address selection."
    }
}

private fun usageKey(addressId: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(addressId.toByteArray(Charsets.UTF_8))
    return digest.take(12).joinToString("") { byte -> "%02x".format(byte) }
}

private fun latestUsageKey(usage: Map<String, *>): String? = latestUsageKeys(usage).singleOrNull()

private fun latestUsageKeys(usage: Map<String, *>): List<String> {
    val usages = usage.asSequence()
        .mapNotNull { (key, value) ->
            if (!key.endsWith("_time")) return@mapNotNull null
            val timestamp = when (value) {
                is Number -> value.toLong()
                is String -> value.toLongOrNull()
                else -> null
            } ?: return@mapNotNull null
            if (timestamp > 0L) key.removeSuffix("_time") to timestamp else null
        }
        .toList()
    val latest = usages.maxOfOrNull { it.second } ?: return emptyList()
    return usages.filter { it.second == latest }.map { it.first }
}

/** Fixed booleans/counts only; never return a provider ID, fingerprint or label for evidence. */
internal data class AddressDiagnosticCounts(val latestEntries:Int,val latestFingerprintPresent:Boolean,
    val rememberedMatches:Int,val cartIdPresent:Boolean,val savedRowsForCart:Int,val cartAgrees:Boolean,
    val existingGuardAllows:Boolean)

internal fun addressDiagnosticCounts(usage:Map<String,*>,response:SwiggyMcpClient.AddressResponse):AddressDiagnosticCounts {
    val keys=latestUsageKeys(usage)
    val key=keys.singleOrNull()
    val matches=response.addresses.filter { key!=null && it.id.isNotBlank() && usageKey(it.id)==key }
    val cart=response.currentCartAddressId?.takeIf { it.isNotBlank() }
    val agrees=cart!=null && matches.singleOrNull()?.id==cart
    return AddressDiagnosticCounts(keys.size,key!=null && Regex("[a-f0-9]{24}").matches(key),
        matches.size,cart!=null,response.addresses.count { cart!=null && it.id==cart },agrees,
        matches.size==1 && (cart==null || agrees))
}

private const val PREFERENCES_NAME = "swiggy_address_intelligence"
