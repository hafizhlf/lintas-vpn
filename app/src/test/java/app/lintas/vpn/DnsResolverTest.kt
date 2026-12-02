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
    fun normalizeTrimsWhitespace() {
        assertEquals("9.9.9.9", DnsResolver.normalize("  9.9.9.9  "))
    }

    @Test
    fun tunServersUsesOnlyIpv4ForCustomResolver() {
        assertEquals(listOf("94.140.14.14"), DnsResolver.tunServers("94.140.14.14", true))
    }

    @Test
    fun tunServersAddsIpv6ForDefaultResolver() {
        assertEquals(
            listOf("1.1.1.1", "2606:4700:4700::1111"),
            DnsResolver.tunServers("1.1.1.1", true),
        )
        assertEquals(listOf("1.1.1.1"), DnsResolver.tunServers("1.1.1.1", false))
    }

    @Test
    fun invalidAddressFallsBackToDefaultServers() {
        assertEquals(
            listOf("1.1.1.1", "2606:4700:4700::1111"),
            DnsResolver.tunServers("not-an-address", true),
        )
    }

    @Test
    fun presetsIncludeTheDocumentedResolvers() {
        assertEquals(
            listOf("1.1.1.1", "1.1.1.3", "94.140.14.14", "9.9.9.9"),
            DnsResolver.presets.map { it.address },
        )
    }
}
