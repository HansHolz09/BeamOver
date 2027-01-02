package dev.hansholz.beamover.core

/** IPv4 addresses and networks as text ("192.168.178.23/24"). */
object Ipv4 {
    fun isAddress(text: String): Boolean = parse(text) != null

    /** True if any network in [a] overlaps one in [b]. The same address on both sides is no shared network. */
    fun sharesSubnet(a: List<String>, b: List<String>): Boolean {
        val left = a.mapNotNull(::parseNetwork)
        val right = b.mapNotNull(::parseNetwork)
        return left.any { (addressA, prefixA) ->
            right.any { (addressB, prefixB) ->
                val mask = mask(minOf(prefixA, prefixB))
                addressA != addressB && (addressA and mask) == (addressB and mask)
            }
        }
    }

    /** Whether [address] lies in one of [networks]. */
    fun isIn(address: String, networks: List<String>): Boolean {
        val value = parse(address) ?: return false
        return networks.mapNotNull(::parseNetwork).any { (network, prefix) -> (value and mask(prefix)) == (network and mask(prefix)) }
    }

    /** The addresses of [networks] without their prefixes. */
    fun addressesOf(networks: List<String>): List<String> = networks.map(::addressOf).filter(::isAddress)

    fun addressOf(network: String): String = network.substringBefore('/').trim()

    /** The 32-bit value of a dotted address, or null if [text] is not one. */
    internal fun parse(text: String): Long? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        var value = 0L
        for (part in parts) {
            if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
            val octet = part.toInt()
            if (octet > 255) return null
            value = value shl 8 or octet.toLong()
        }
        return value
    }

    internal fun format(value: Long): String =
        "${value ushr 24 and 0xFF}.${value ushr 16 and 0xFF}.${value ushr 8 and 0xFF}.${value and 0xFF}"

    internal fun mask(prefix: Int): Long = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL

    private fun parseNetwork(text: String): Pair<Long, Int>? {
        val prefix = text.substringAfter('/', "24").toIntOrNull()?.takeIf { it in 8..32 } ?: return null
        return parse(text.substringBefore('/'))?.let { it to prefix }
    }
}
