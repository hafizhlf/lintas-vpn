package app.lintas.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionStateTest {
    private fun connectedMasque(): Pair<SessionState, Long> {
        val session = SessionState()
        val token = session.start(VpnProtocol.WIREGUARD)
        assertTrue(session.markTransportStarted(token))
        assertTrue(session.markEstablished(token))
        val switch = session.beginSwitch(VpnProtocol.MASQUE)
        assertNotNull(switch)
        val masqueToken = switch!!.token
        assertTrue(switch.wasEstablished)
        assertTrue(session.markTransportStarted(masqueToken))
        assertTrue(session.markEstablished(masqueToken))
        return session to masqueToken
    }

    @Test fun switchInvalidatesAnInFlightReconnect() {
        val (session, token) = connectedMasque()
        val reconnect = session.beginReconnect(token)
        assertNotNull(reconnect)

        val switched = session.beginSwitch(VpnProtocol.WIREGUARD)
        assertNotNull(switched)
        val switchToken = switched!!.token

        // The old reconnect job finishes after the user tapped "Pakai
        // WireGuard". It must not commit a transport, mark itself established,
        // put the session on hold, or fail the newer session.
        assertFalse(session.isCurrent(reconnect!!))
        assertFalse(session.markTransportStarted(reconnect))
        assertFalse(session.markEstablished(reconnect))
        assertEquals(RoundOutcome.STALE, session.roundExhausted(reconnect))
        assertNull(session.protocolFor(reconnect))
        assertNull(session.beginHold(reconnect))

        // Only the switch token may drive the session now.
        assertEquals(VpnProtocol.WIREGUARD, session.protocolFor(switchToken))
        assertTrue(session.isCurrent(switchToken))
        assertTrue(session.markTransportStarted(switchToken))
        assertTrue(session.markEstablished(switchToken))
    }

    @Test fun switchDuringReconnectKeepsTheSessionEstablished() {
        val (session, token) = connectedMasque()
        val reconnect = session.beginReconnect(token)!!
        val switched = session.beginSwitch(VpnProtocol.WIREGUARD)!!

        assertTrue(switched.wasEstablished)
        assertTrue(session.isEstablished())
        // A session that connected before must hold, not fail, if the switch round fails.
        assertEquals(RoundOutcome.HOLD, session.roundExhausted(switched.token))
    }

    @Test fun twoSwitchesOnlyLetTheLatestCommit() {
        val (session, _) = connectedMasque()
        val first = session.beginSwitch(VpnProtocol.WIREGUARD)!!
        val second = session.beginSwitch(VpnProtocol.MASQUE)!!

        assertFalse(session.isCurrent(first.token))
        assertFalse(session.markTransportStarted(first.token))
        assertTrue(session.markTransportStarted(second.token))
        assertEquals(VpnProtocol.MASQUE, session.protocolFor(second.token))
    }

    @Test fun firstConnectFailureFailsInsteadOfHolding() {
        val session = SessionState()
        val token = session.start(VpnProtocol.WIREGUARD)

        assertEquals(RoundOutcome.FAIL_FIRST_CONNECT, session.roundExhausted(token))
        assertFalse(session.isEstablished())
        assertNull(session.beginHold(token))
    }

    @Test fun establishedSessionHoldsAndRunsBackoffRounds() {
        val (session, token) = connectedMasque()
        assertEquals(RoundOutcome.HOLD, session.roundExhausted(token))

        repeat(6) { attempt ->
            val round = session.beginHold(token)
            assertEquals(attempt + 1, round)
            val expected = when (attempt + 1) {
                1 -> 5_000L
                2 -> 10_000L
                3 -> 20_000L
                else -> 30_000L
            }
            assertEquals(expected, session.holdBackoffMs(round!!))
            assertTrue(session.endHold(token))
        }
    }

    @Test fun reconnectIsRejectedWhileHolding() {
        val (session, token) = connectedMasque()
        val round = session.beginHold(token)!!
        assertEquals(1, round)

        // Network callbacks must not stack a reconnect on top of the hold loop.
        assertNull(session.beginReconnect())
        assertNull(session.beginReconnect(token))

        // The hold loop retry clears the hold and reserves the next epoch in
        // one atomic step.
        val retry = session.beginHoldRetry(token)
        assertNotNull(retry)
        assertFalse(session.isHolding())
        assertFalse(session.isCurrent(token))
        assertTrue(session.isCurrent(retry!!))
    }

    @Test fun holdRoundIncrementsAgainAfterAnException() {
        val (session, token) = connectedMasque()
        assertEquals(1, session.beginHold(token))
        assertTrue(session.endHold(token))
        assertEquals(2, session.beginHold(token))
    }

    @Test fun handshakeCompletionClearsHoldAndResetsRound() {
        val (session, token) = connectedMasque()
        session.beginHold(token)
        assertTrue(session.isHolding())

        assertTrue(session.markEstablished(token))
        assertFalse(session.isHolding())
        assertEquals(0, session.holdRound())
        assertEquals(1, session.beginHold(token))
    }

    @Test fun successFromAStaleAttemptDoesNotOverwriteNewerState() {
        val (session, token) = connectedMasque()
        val reconnect = session.beginReconnect(token)!!
        val switched = session.beginSwitch(VpnProtocol.WIREGUARD)!!

        assertFalse(session.markEstablished(reconnect))
        assertTrue(session.isCurrent(switched.token))
        assertEquals(VpnProtocol.WIREGUARD, session.protocol())
    }

    @Test fun stopInvalidatesEveryInFlightToken() {
        val (session, token) = connectedMasque()
        val reconnect = session.beginReconnect(token)!!
        session.stop()

        assertFalse(session.isRequested())
        assertFalse(session.isEstablished())
        assertFalse(session.isHolding())
        assertFalse(session.isCurrent(reconnect))
        assertEquals(RoundOutcome.STALE, session.roundExhausted(reconnect))
        assertNull(session.beginReconnect(reconnect))
        assertNull(session.beginSwitch(VpnProtocol.MASQUE))

        // A fresh start works after stop and gets a new epoch.
        val fresh = session.start(VpnProtocol.MASQUE)
        assertTrue(session.isRequested())
        assertTrue(session.isCurrent(fresh))
        assertTrue(session.isInitialConnect())
        assertEquals(VpnProtocol.MASQUE, session.protocol())
        assertFalse(session.isCurrent(token))
    }

    @Test fun transportStartClearsInitialConnectOnlyForTheCurrentToken() {
        val session = SessionState()
        val token = session.start(VpnProtocol.WIREGUARD)

        assertTrue(session.isInitialConnect())
        assertTrue(session.markTransportStarted(token))
        assertFalse(session.isInitialConnect())
        assertFalse(session.markTransportStarted(token - 1))
    }
}
