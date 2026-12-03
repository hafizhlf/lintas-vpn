package app.lintas.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsResolverTest {
    @Test
    fun acceptsPublicIpv4() {
        assertTrue(DnsResolver.isValidAddress("94.140.14.14"))
        assertTrue(DnsResolver.isValidAddress("1.1.1.3"))
    }

    @Test
    fun rejectsNonIpv4Text() {
        assertFalse(DnsResolver.isValidAddress("dns.adguard.com"))
        assertFalse(DnsResolver.isValidAddress("1.1.1"))
        assertFalse(DnsResolver.isValidAddress("1.1.1.256"))
        assertFalse(DnsResolver.isValidAddress(""))
    }

    @Test
    fun rejectsPrivateAndSpecialRanges() {
        assertFalse(DnsResolver.isValidAddress("192.168.1.10"))
        assertFalse(DnsResolver.isValidAddress("10.0.0.1"))
        assertFalse(DnsResolver.isValidAddress("172.16.0.1"))
        assertFalse(DnsResolver.isValidAddress("172.31.255.254"))
        assertFalse(DnsResolver.isValidAddress("127.0.0.1"))
        assertFalse(DnsResolver.isValidAddress("169.254.1.1"))
    }

    @Test
    fun acceptsPublicAddressesJustOutsidePrivateRanges() {
        assertTrue(DnsResolver.isValidAddress("172.15.0.1"))
        assertTrue(DnsResolver.isValidAddress("172.32.0.1"))
    }

    @Test
    fun acceptsPublicIpv6AndRejectsHostnames() {
        assertTrue(DnsResolver.isValidAddress("2606:4700:4700::1111"))
        assertTrue(DnsResolver.isValidAddress("2a10:50c0::ad1:ff"))
        assertFalse(DnsResolver.isValidAddress("dns.google"))
        assertFalse(DnsResolver.isValidAddress("not:an:address"))
    }

    @Test
    fun rejectsHostileIpv6Ranges() {
        assertFalse(DnsResolver.isValidAddress("::1"))
        assertFalse(DnsResolver.isValidAddress("fe80::1"))
        assertFalse(DnsResolver.isValidAddress("fd00::1"))
        assertFalse(DnsResolver.isValidAddress("ff00::1"))
    }

    @Test
    fun normalizeTrimsWhitespace() {
        assertEquals("9.9.9.9", DnsResolver.normalize("  9.9.9.9  "))
    }

    @Test
    fun eachPresetCarriesPrimarySecondaryAndIpv6() {
        DnsResolver.presets.forEach { preset ->
            assertEquals(4, preset.addresses().size)
            assertEquals(2, preset.addresses().count { !it.contains(':') })
            assertEquals(2, preset.addresses().count { it.contains(':') })
            preset.addresses().forEach { assertTrue(it, DnsResolver.isValidAddress(it)) }
        }
    }

    @Test
    fun presetSettingsRoundTripThroughParse() {
        DnsResolver.presets.forEach { preset ->
            val settings = preset.settings()
            assertEquals(preset.addresses(), DnsResolver.parse(settings))
            assertEquals(preset.label, DnsResolver.label(settings))
        }
    }

    @Test
    fun parseAcceptsCommaAndSpaceSeparatedLists() {
        assertEquals(
            listOf("94.140.14.14", "94.140.15.15"),
            DnsResolver.parse("94.140.14.14, 94.140.15.15"),
        )
        assertEquals(
            listOf("94.140.14.14", "94.140.15.15"),
            DnsResolver.parse("94.140.14.14 94.140.15.15"),
        )
    }

    @Test
    fun parseDropsInvalidEntriesAndDuplicates() {
        assertEquals(listOf("9.9.9.9"), DnsResolver.parse("9.9.9.9, 192.168.1.1, 9.9.9.9"))
    }

    @Test
    fun tunServersRegistersEveryAddressWhenIpv6IsAvailable() {
        val preset = DnsResolver.presets.first { it.label == "AdGuard" }
        assertEquals(preset.addresses(), DnsResolver.tunServers(preset.settings(), includeIpv6 = true))
    }

    @Test
    fun tunServersSkipsIpv6WhenTheTunnelHasNone() {
        val preset = DnsResolver.presets.first { it.label == "Quad9" }
        assertEquals(
            listOf("9.9.9.9", "149.112.112.112"),
            DnsResolver.tunServers(preset.settings(), includeIpv6 = false),
        )
    }

    @Test
    fun tunServersFallsBackToDefaultForAnUnusableValue() {
        assertEquals(
            DnsResolver.parse(DnsResolver.defaultSettings),
            DnsResolver.tunServers("not-an-address", includeIpv6 = true),
        )
    }

    @Test
    fun primaryAddressPrefersIpv4() {
        val preset = DnsResolver.presets.first { it.label == "AdGuard" }
        assertEquals("94.140.14.14", DnsResolver.primaryAddress(preset.settings()))
        assertEquals("2606:4700:4700::1111", DnsResolver.primaryAddress("2606:4700:4700::1111"))
    }

    @Test
    fun defaultIsCloudflareWithBothFamilies() {
        assertEquals(
            listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001"),
            DnsResolver.parse(DnsResolver.defaultSettings),
        )
        assertTrue(DnsResolver.isDefault(DnsResolver.defaultSettings))
    }

    @Test
    fun presetsIncludeTheDocumentedResolvers() {
        assertEquals(
            listOf("Cloudflare", "Cloudflare Family", "AdGuard", "Quad9"),
            DnsResolver.presets.map { it.label },
        )
        assertEquals("1.1.1.1", DnsResolver.presets[0].primary)
        assertEquals("1.1.1.3", DnsResolver.presets[1].primary)
        assertEquals("94.140.14.14", DnsResolver.presets[2].primary)
        assertEquals("9.9.9.9", DnsResolver.presets[3].primary)
    }
}
