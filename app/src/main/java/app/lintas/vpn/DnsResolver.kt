package app.lintas.vpn

import java.net.Inet6Address
import java.net.InetAddress

/**
 * A resolver offered as a shortcut in the DNS setting.
 *
 * Public resolvers publish two addresses per family. Android asks the servers
 * in the order they are registered and only moves on when one fails, so a
 * single-address resolver turns every lost query into a long stall with nothing
 * to fall back to. The IPv6 pair matters because the tunnel carries IPv6: an
 * IPv6-only app would otherwise have its lookups translated or dropped.
 */
data class DnsPreset(
    val label: String,
    val primary: String,
    val secondary: String,
    val primaryIpv6: String,
    val secondaryIpv6: String,
) {
    /** Every address, in the order Android should try them. */
    fun addresses(): List<String> = listOf(primary, secondary, primaryIpv6, secondaryIpv6)

    /** The text stored in preferences, editable as one field. */
    fun settings(): String = addresses().joinToString(DnsResolver.SEPARATOR)
}

/**
 * The DNS resolvers Lintas hands to Android for the tunnel.
 *
 * WARP is a full tunnel, so these addresses are reachable only from inside it:
 * a resolver on the local network (Pi-hole, AdGuard Home) would be sent into
 * the tunnel and never answered, which is why private ranges are rejected
 * rather than silently breaking every lookup.
 */
object DnsResolver {
    const val SEPARATOR = ", "

    private val CLOUDFLARE = DnsPreset(
        label = "Cloudflare",
        primary = "1.1.1.1",
        secondary = "1.0.0.1",
        primaryIpv6 = "2606:4700:4700::1111",
        secondaryIpv6 = "2606:4700:4700::1001",
    )

    val presets: List<DnsPreset> = listOf(
        CLOUDFLARE,
        DnsPreset(
            label = "Cloudflare Family",
            primary = "1.1.1.3",
            secondary = "1.0.0.3",
            primaryIpv6 = "2606:4700:4700::1113",
            secondaryIpv6 = "2606:4700:4700::1003",
        ),
        DnsPreset(
            label = "AdGuard",
            primary = "94.140.14.14",
            secondary = "94.140.15.15",
            primaryIpv6 = "2a10:50c0::ad1:ff",
            secondaryIpv6 = "2a10:50c0::ad2:ff",
        ),
        DnsPreset(
            label = "Quad9",
            primary = "9.9.9.9",
            secondary = "149.112.112.112",
            primaryIpv6 = "2620:fe::fe",
            secondaryIpv6 = "2620:fe::9",
        ),
    )

    val defaultSettings: String = CLOUDFLARE.settings()

    private val ipv4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    private val numericIpv6 = Regex("^[0-9a-fA-F:.]+$")

    fun normalize(value: String): String = value.trim()

    /** Splits the stored text into individual addresses. */
    fun split(value: String): List<String> =
        normalize(value)
            .split(',', ' ', '\t', '\n')
            .filter { it.isNotBlank() }

    fun isValidAddress(value: String): Boolean = isPublicAddress(normalize(value))

    /** Every valid address in [value], in the order written, without duplicates. */
    fun parse(value: String): List<String> =
        split(value).filter { isValidAddress(it) }.distinct()

    /** The text to store for [value]: valid addresses only, or the default set. */
    fun settings(value: String): String =
        parse(value).ifEmpty { split(defaultSettings) }.joinToString(SEPARATOR)

    fun isDefault(settings: String): Boolean = parse(settings) == parse(defaultSettings)

    /** The preset whose full server set matches [settings], if any. */
    fun label(settings: String): String? {
        val addresses = parse(settings)
        return presets.firstOrNull { it.addresses() == addresses }?.label
    }

    /**
     * The servers registered on the TUN device.
     *
     * IPv6 servers are left out when the tunnel has no IPv6 address, since a
     * name server the device cannot reach only adds a failed attempt.
     */
    fun tunServers(settings: String, includeIpv6: Boolean): List<String> {
        val addresses = parse(settings).ifEmpty { split(defaultSettings) }
        val usable = if (includeIpv6) addresses else addresses.filterNot { it.contains(':') }
        return usable.ifEmpty { split(defaultSettings).filterNot { it.contains(':') } }
    }

    /** The address the probe queries: the first IPv4 server, else the first one. */
    fun primaryAddress(settings: String): String {
        val addresses = parse(settings).ifEmpty { split(defaultSettings) }
        return addresses.firstOrNull { it.contains(':').not() } ?: addresses.first()
    }

    private fun isPublicAddress(text: String): Boolean = when {
        text.isEmpty() -> false
        text.contains(':') -> isPublicIpv6(text)
        else -> isPublicIpv4(text)
    }

    private fun isPublicIpv4(text: String): Boolean {
        // Shape check first: a hostname must never reach the resolver, since
        // resolving it would need the very DNS this address is meant to provide.
        val match = ipv4.matchEntire(text) ?: return false
        val octets = match.groupValues.drop(1).map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        return !isPrivateOrSpecial(octets)
    }

    private fun isPublicIpv6(text: String): Boolean {
        // Only numeric text reaches InetAddress: getByName would otherwise
        // resolve a hostname, which needs the DNS this address is meant to
        // provide. The character check keeps that guarantee.
        if (!numericIpv6.matches(text)) return false
        val address = runCatching { InetAddress.getByName(text) }.getOrNull() as? Inet6Address
            ?: return false
        return !(
            address.isLoopbackAddress ||
                address.isLinkLocalAddress ||
                address.isSiteLocalAddress ||
                address.isMulticastAddress ||
                address.isAnyLocalAddress ||
                isUniqueLocal(address)
            )
    }

    private fun isUniqueLocal(address: Inet6Address): Boolean {
        // fc00::/7: fc and fd share the top seven bits.
        val first = address.address.first().toInt() and 0xfe
        return first == 0xfc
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
