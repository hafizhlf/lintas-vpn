package app.lintas.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateNetworkTest {
    private fun wifi(validated: Boolean = true) = UnderlyingNetwork(
        key = "wifi",
        isVpn = false,
        hasInternet = true,
        isValidated = validated,
    )

    private fun vpn() = UnderlyingNetwork(
        key = "vpn",
        isVpn = true,
        hasInternet = true,
        isValidated = true,
    )

    @Test fun neverSendsTheCheckThroughTheTunnel() {
        // The VPN is validated and would win on every other count, but its
        // egress IP is shared, which is what returns 429.
        assertEquals("wifi", selectUnderlying(listOf(vpn(), wifi()))?.key)
    }

    @Test fun returnsNullWhenOnlyTheTunnelIsUp() {
        assertNull(selectUnderlying(listOf(vpn())))
    }

    @Test fun ignoresNetworksWithoutInternet() {
        val captive = UnderlyingNetwork("wifi", isVpn = false, hasInternet = false, isValidated = false)
        assertNull(selectUnderlying(listOf(captive)))
    }

    @Test fun prefersValidatedOverUnvalidated() {
        val unvalidated = UnderlyingNetwork("wifi", isVpn = false, hasInternet = true, isValidated = false)
        val validated = UnderlyingNetwork("cell", isVpn = false, hasInternet = true, isValidated = true)
        assertEquals(
            "cell",
            selectUnderlying(listOf(unvalidated, validated))?.key,
        )
    }

    @Test fun usesUnvalidatedInsteadOfFallingBackToTheTunnel() {
        val unvalidated = UnderlyingNetwork("wifi", isVpn = false, hasInternet = true, isValidated = false)
        assertEquals("wifi", selectUnderlying(listOf(vpn(), unvalidated))?.key)
    }

    @Test fun choiceIsStableRegardlessOfOrder() {
        val cell = UnderlyingNetwork("cell", isVpn = false, hasInternet = true, isValidated = true)
        val wifi = UnderlyingNetwork("wifi", isVpn = false, hasInternet = true, isValidated = true)
        assertEquals(
            selectUnderlying(listOf(cell, wifi)),
            selectUnderlying(listOf(wifi, cell)),
        )
    }
}
