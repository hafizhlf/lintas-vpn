package app.lintas.vpn

internal enum class RoundOutcome {
    /** The token belongs to a superseded transition and must do nothing. */
    STALE,

    /** The first connect never succeeded, so the failure is shown to the user. */
    FAIL_FIRST_CONNECT,

    /** The session connected before; keep the TUN up and retry in the background. */
    HOLD,
}

internal data class SwitchToken(
    val token: Long,
    val wasEstablished: Boolean,
)

/**
 * Single source of truth for the VPN session lifecycle and its transition
 * epoch.
 *
 * Starting a session, switching protocol, and scheduling a reconnect each take
 * a new [token]. Work started under an older token is stale: it must not
 * commit a transport, mark a session established, start a hold, or fail the
 * tunnel after a newer transition took over. Every operation is synchronized
 * so those checks and the state changes they guard are atomic with respect to
 * the main thread, network callbacks, and IO coroutines.
 */
internal class SessionState {
    private var epoch = 0L
    private var requested = false
    private var initialConnect = false
    private var established = false
    private var holding = false
    private var holdRound = 0
    private var protocol = VpnProtocol.WIREGUARD

    @Synchronized fun isRequested(): Boolean = requested

    @Synchronized fun isInitialConnect(): Boolean = initialConnect

    @Synchronized fun isEstablished(): Boolean = established

    @Synchronized fun isHolding(): Boolean = holding

    @Synchronized fun holdRound(): Int = holdRound

    @Synchronized fun protocol(): VpnProtocol = protocol

    @Synchronized fun currentToken(): Long = epoch

    @Synchronized fun isCurrent(token: Long): Boolean = token == epoch

    @Synchronized fun isCurrentAndRequested(token: Long): Boolean = requested && token == epoch

    @Synchronized fun protocolFor(token: Long): VpnProtocol? =
        if (requested && token == epoch) protocol else null

    @Synchronized fun start(protocol: VpnProtocol): Long {
        requested = true
        initialConnect = true
        holding = false
        holdRound = 0
        established = false
        this.protocol = protocol
        epoch += 1
        return epoch
    }

    @Synchronized fun beginSwitch(protocol: VpnProtocol): SwitchToken? {
        if (!requested) return null
        val wasEstablished = established
        this.protocol = protocol
        holding = false
        holdRound = 0
        epoch += 1
        return SwitchToken(epoch, wasEstablished)
    }

    /**
     * Reserves a new epoch for a reconnect. Returns null while holding (the
     * hold loop drives the next round itself) or when [expectedToken] names a
     * superseded transition.
     */
    @Synchronized fun beginReconnect(expectedToken: Long? = null): Long? {
        if (!requested || holding) return null
        if (expectedToken != null && expectedToken != epoch) return null
        epoch += 1
        return epoch
    }

    /**
     * Ends the hold and reserves a new epoch for the retry round. Atomic, so
     * a protocol switch or stop cannot slip between clearing the hold and
     * starting the retry.
     */
    @Synchronized fun beginHoldRetry(token: Long): Long? {
        if (!requested || !holding || token != epoch) return null
        holding = false
        epoch += 1
        return epoch
    }

    @Synchronized fun markTransportStarted(token: Long): Boolean {
        if (!requested || token != epoch) return false
        initialConnect = false
        return true
    }

    @Synchronized fun markEstablished(token: Long): Boolean {
        if (!requested || token != epoch) return false
        established = true
        holding = false
        holdRound = 0
        return true
    }

    @Synchronized fun roundExhausted(token: Long): RoundOutcome {
        if (!requested || token != epoch) return RoundOutcome.STALE
        return if (established) RoundOutcome.HOLD else RoundOutcome.FAIL_FIRST_CONNECT
    }

    @Synchronized fun beginHold(token: Long): Int? {
        if (!requested || token != epoch || holding || !established) return null
        holding = true
        holdRound += 1
        return holdRound
    }

    @Synchronized fun endHold(token: Long): Boolean {
        if (!requested || token != epoch) return false
        holding = false
        return true
    }

    /** Clears the session and invalidates every in-flight token. */
    @Synchronized fun stop() {
        requested = false
        initialConnect = false
        holding = false
        holdRound = 0
        established = false
        epoch += 1
    }

    fun holdBackoffMs(round: Int): Long {
        val index = (round - 1).coerceIn(0, HOLD_BACKOFF_MS.lastIndex)
        return HOLD_BACKOFF_MS[index]
    }

    companion object {
        private val HOLD_BACKOFF_MS = longArrayOf(5_000L, 10_000L, 20_000L, 30_000L)
    }
}
