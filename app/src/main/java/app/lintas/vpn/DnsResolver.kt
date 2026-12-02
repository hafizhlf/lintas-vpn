package app.lintas.vpn

/** A resolver offered as a shortcut in the DNS setting. */
data class DnsPreset(val label: String, val address: String)

/**
 * The DNS resolver Lintas hands to Android for the tunnel.
 *
 * WARP is a full tunnel, so these addresses are reachable only from inside it:
 * a resolver on the local network (Pi-hole, AdGuard Home) would be sent into
 * the tunnel and never answered, which is why private ranges are rejected
 * rather than silently breaking every lookup.
 */
object DnsResolver {
    const val DEFAULT_ADDRESS = "1.1.1.1"
    const val DEFAULT_IPV6_ADDRESS = "2606:4700:4700::1111"

    val presets: List<DnsPreset> = listOf(
        DnsPreset("Cloudflare", DEFAULT_ADDRESS),
        DnsPreset("Cloudflare Family", "1.1.1.3"),
        DnsPreset("AdGuard", "94.140.14.14"),
        DnsPreset("Quad9", "9.9.9.9"),
    )

    private val ipv4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

    fun normalize(value: String): String = value.trim()

    fun isValidAddress(value: String): Boolean {
        // Shape check first: a hostname must never reach the resolver, since
        // resolving it would need the very DNS this address is meant to provide.
        val match = ipv4.matchEntire(normalize(value)) ?: return false
        val octets = match.groupValues.drop(1).map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        return !isPrivateOrSpecial(octets)
    }

    /**
     * The servers registered on the TUN device.
     *
     * A custom resolver is used on its own: the Cloudflare IPv6 server is left
     * out deliberately, because queries that fall through to it would bypass
     * the filtering the user selected.
     */
    fun tunServers(address: String, includeIpv6: Boolean): List<String> {
        val text = normalize(address)
        val resolved = if (isValidAddress(text)) text else DEFAULT_ADDRESS
        if (resolved != DEFAULT_ADDRESS) return listOf(resolved)
        return if (includeIpv6) {
            listOf(DEFAULT_ADDRESS, DEFAULT_IPV6_ADDRESS)
        } else {
            listOf(DEFAULT_ADDRESS)
        }
    }

    private fun isPrivateOrSpecial(octets: List<Int>): Boolean = when {
        octets[0] == 0 || octets[0] == 10 || octets[0] == 127 -> true
        octets[0] == 169 && octets[1] == 254 -> true
        octets[0] == 172 && octets[1] in 16..31 -> true
        octets[0] == 192 && octets[1] == 168 -> true
        // Multicast, reserved, and broadcast ranges are not resolvers either.
        octets[0] >= 224 -> true
        else -> false
    }
}
