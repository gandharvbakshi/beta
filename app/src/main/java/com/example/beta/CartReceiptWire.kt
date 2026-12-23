package com.example.beta

/** Two encodings of the identical native signed bytes. Only the backend verifies the HMAC. */
internal object CartReceiptWire {
    const val HEADER = "X-Beta-Cart-Receipt"
    const val MODE = "detached-v1"
    const val INLINE = 4096
    const val MAX_COMPLETE = 60 * 1024
    private const val PREFIX = "$MODE."
    private val alphabet = Regex("[A-Za-z0-9_-]+")

    fun split(token: String): Pair<String, String?> {
        require(token.isNotBlank() && token.length <= MAX_COMPLETE && !token.startsWith(PREFIX))
        if (token.length <= INLINE) return token to null
        val dot = token.length - 44
        require(token[dot] == '.')
        val signature = token.substring(dot + 1)
        val payload = token.substring(0, dot)
        require(alphabet.matches(signature) && alphabet.matches(payload))
        return PREFIX + signature to payload
    }

    fun join(proof: String, payload: String?): String {
        if (payload == null) {
            require(!proof.startsWith(PREFIX) && proof.length in 1..INLINE && proof.isNotBlank())
            return proof
        }
        require(proof.startsWith(PREFIX) && proof.length == PREFIX.length + 43 &&
            payload.length in (INLINE - 43)..(MAX_COMPLETE - 44))
        val signature = proof.removePrefix(PREFIX)
        require(alphabet.matches(signature) && alphabet.matches(payload))
        return "$payload.$signature"
    }
}
