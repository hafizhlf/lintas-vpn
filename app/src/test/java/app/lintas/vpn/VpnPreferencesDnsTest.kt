package app.lintas.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class VpnPreferencesDnsTest {
    @Test
    fun validStoredValueIsKept() {
        assertEquals("94.140.14.14", resolveStoredDns("94.140.14.14"))
    }

    @Test
    fun missingValueFallsBackToDefault() {
        assertEquals("1.1.1.1", resolveStoredDns(null))
        assertEquals("1.1.1.1", resolveStoredDns(""))
    }

    @Test
    fun corruptedValueFallsBackToDefault() {
        assertEquals("1.1.1.1", resolveStoredDns("hello"))
        assertEquals("1.1.1.1", resolveStoredDns("192.168.1.1"))
    }

    @Test
    fun surroundingWhitespaceIsTrimmed() {
        assertEquals("9.9.9.9", resolveStoredDns(" 9.9.9.9 "))
    }
}
