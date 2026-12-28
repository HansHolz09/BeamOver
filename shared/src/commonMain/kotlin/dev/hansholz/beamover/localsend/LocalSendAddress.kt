package dev.hansholz.beamover.localsend

/** Textual IP addresses as sockets report them, brought into one comparable form. */
object LocalSendAddress {
    /**
     * Strips what makes equal addresses look different: surrounding brackets, an IPv6 zone
     * ("%en0"), a leading "/" (Java's InetAddress.toString) and the IPv4-mapped prefix "::ffff:".
     */
    fun normalize(address: String): String {
        var text = address.trim().substringAfterLast('/').removePrefix("[").substringBefore(']').substringBefore('%').lowercase()
        if (text.startsWith("::ffff:") && '.' in text) text = text.removePrefix("::ffff:")
        return text
    }
}
