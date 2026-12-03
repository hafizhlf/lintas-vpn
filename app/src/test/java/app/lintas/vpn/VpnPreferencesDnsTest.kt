package app.lintas.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnPreferencesDnsTest {
    @Test
    fun validStoredSetIsKept() {
        val stored = "94.140.14.14, 94.140.15.15, 2a10:50c0::ad1:ff, 2a10:50c0::ad2:ff"
        assertEquals(DnsResolver.parse(stored), DnsResolver.parse(resolveStoredDns(stored)))
    }

    @Test
    fun aSingleStoredAddressFromAnOlderBuildIsKept() {
        // The previous build stored one IPv4 address. Reading it must not throw
        // the user's choice away.
        assertEquals(listOf("94.140.14.14"), DnsResolver.parse(resolveStoredDns("94.140.14.14")))
    }

    @Test
    fun missingValueFallsBackToDefault() {
        assertEquals(
            DnsResolver.parse(DnsResolver.defaultSettings),
            DnsResolver.parse(resolveStoredDns(null)),
        )
        assertEquals(
            DnsResolver.parse(DnsResolver.defaultSettings),
            DnsResolver.parse(resolveStoredDns("")),
        )
    }

    @Test
    fun corruptedValueFallsBackToDefault() {
        assertEquals(
            DnsResolver.parse(DnsResolver.defaultSettings),
            DnsResolver.parse(resolveStoredDns("hello")),
        )
        assertEquals(
            DnsResolver.parse(DnsResolver.defaultSettings),
            DnsResolver.parse(resolveStoredDns("192.168.1.1")),
        )
    }

    @Test
    fun surroundingWhitespaceIsTrimmed() {
        assertEquals(listOf("9.9.9.9"), DnsResolver.parse(resolveStoredDns(" 9.9.9.9 ")))
    }

    @Test
    fun savingNormalizesToTheCanonicalSet() {
        assertEquals(
            "9.9.9.9, 149.112.112.112, 2620:fe::fe, 2620:fe::9",
            DnsResolver.settings("9.9.9.9,  149.112.112.112,2620:fe::fe, 2620:fe::9"),
        )
    }

    @Test
    fun anEmptySaveFallsBackToTheDefaultSet() {
        assertTrue(DnsResolver.isDefault(DnsResolver.settings("")))
    }
}
