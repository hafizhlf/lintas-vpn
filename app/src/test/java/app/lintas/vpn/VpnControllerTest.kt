package app.lintas.vpn

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnControllerTest {
    @After fun resetState() {
        VpnController.idle()
    }

    @Test fun errorCarriesMasqueSuggestion() {
        VpnController.error("WireGuard tidak mendapat balasan", suggestMasque = true)

        val state = VpnController.state.value
        assertTrue(state.status == TunnelStatus.ERROR)
        assertTrue(state.suggestMasque)
    }

    @Test fun reconnectClearsMasqueSuggestion() {
        VpnController.error("WireGuard tidak mendapat balasan", suggestMasque = true)
        VpnController.connecting()

        assertFalse(VpnController.state.value.suggestMasque)
    }

    @Test fun connectedClearsMasqueSuggestion() {
        VpnController.error("WireGuard tidak mendapat balasan", suggestMasque = true)
        VpnController.connected(TunnelTransport.WIREGUARD)

        assertFalse(VpnController.state.value.suggestMasque)
    }

    @Test fun normalErrorDoesNotSuggestMasque() {
        VpnController.error("Daftarkan WARP terlebih dahulu")

        assertFalse(VpnController.state.value.suggestMasque)
    }

    @Test fun reconnectIsFlaggedWhileConnecting() {
        VpnController.connecting(reconnecting = true)

        assertTrue(VpnController.state.value.reconnecting)
    }

    @Test fun initialConnectIsNotFlaggedAsReconnect() {
        VpnController.connecting()

        assertFalse(VpnController.state.value.reconnecting)
    }

    @Test fun connectedClearsReconnectFlag() {
        VpnController.connecting(reconnecting = true)
        VpnController.connected(TunnelTransport.WIREGUARD)

        assertFalse(VpnController.state.value.reconnecting)
    }

    @Test fun holdingKeepsSessionVisibleAndCountsRounds() {
        VpnController.connected(TunnelTransport.WIREGUARD)
        VpnController.holding(retryRound = 3, suggestMasque = true)

        val state = VpnController.state.value
        assertTrue(state.status == TunnelStatus.CONNECTING)
        assertTrue(state.holding)
        assertTrue(state.reconnecting)
        assertTrue(state.suggestMasque)
        assertTrue(state.retryRound == 3)
        assertTrue(state.nextRetryAtMillis == null)
    }

    @Test fun holdingCanReportWaitingForNetwork() {
        VpnController.connected(TunnelTransport.MASQUE)
        VpnController.holding(
            retryRound = 1,
            waitingForNetwork = true,
            nextRetryAtMillis = 1_000L,
        )

        val state = VpnController.state.value
        assertTrue(state.holding)
        assertTrue(state.waitingForNetwork)
        assertTrue(state.nextRetryAtMillis == 1_000L)
    }

    @Test fun connectedClearsHoldState() {
        VpnController.connected(TunnelTransport.WIREGUARD)
        VpnController.holding(retryRound = 4, nextRetryAtMillis = 42L)
        VpnController.connected(TunnelTransport.WIREGUARD)

        val state = VpnController.state.value
        assertFalse(state.holding)
        assertFalse(state.reconnecting)
        assertTrue(state.retryRound == 0)
        assertTrue(state.nextRetryAtMillis == null)
    }

    @Test fun idleClearsHoldState() {
        VpnController.connected(TunnelTransport.WIREGUARD)
        VpnController.holding(retryRound = 2)
        VpnController.idle()

        val state = VpnController.state.value
        assertTrue(state.status == TunnelStatus.IDLE)
        assertFalse(state.holding)
    }
}
