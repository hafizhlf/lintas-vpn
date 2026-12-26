package app.lintas.warp

import org.junit.Assert.assertEquals
import org.junit.Test

class WarpEndpointCandidatesTest {
    @Test fun usesOnlyPort2408ForConfiguredAndFallbackHosts() {
        val identity = identity(host = "162.159.192.3", port = 2408)

        val candidates = warpEndpointCandidates(identity, limit = 6)

        assertEquals(
            listOf(
                WarpEndpoint("162.159.192.3", 2408),
                WarpEndpoint(WARP_FALLBACK_HOST, 2408),
            ),
            candidates,
        )
        assertEquals(setOf(2408), candidates.map { it.port }.toSet())
    }

    @Test fun ignoresConfiguredPortOtherThan2408() {
        val identity = identity(host = "162.159.192.3", port = 443)

        val candidates = warpEndpointCandidates(identity, limit = 4)

        assertEquals(2408, identity.effectiveEndpointPort)
        assertEquals("162.159.192.3:2408", identity.endpoint)
        assertEquals(
            listOf(
                WarpEndpoint("162.159.192.3", 2408),
                WarpEndpoint(WARP_FALLBACK_HOST, 2408),
            ),
            candidates,
        )
    }

    @Test fun deduplicatesWhenConfiguredHostIsAlreadyFallbackHost() {
        val identity = identity(host = WARP_FALLBACK_HOST, port = 2408)

        val candidates = warpEndpointCandidates(identity, limit = 6)

        assertEquals(
            listOf(WarpEndpoint(WARP_FALLBACK_HOST, 2408)),
            candidates,
        )
    }

    @Test fun preferredEndpointComesFirstAndIsRetriedLast() {
        val identity = identity(host = "162.159.192.3", port = 2408)
        val preferred = WarpEndpoint("162.159.192.3", 2408)

        val candidates = warpWireGuardCandidates(identity, preferred, limit = 6)

        assertEquals(preferred, candidates.first())
        assertEquals(preferred, candidates.last())
        assertEquals(3, candidates.size)
        assertEquals(2, candidates.count { it == preferred })
    }

    @Test fun preferredFallbackHostIsKeptInTheCandidateWindow() {
        val identity = identity(host = "162.159.192.3", port = 2408)
        val preferred = WarpEndpoint(WARP_FALLBACK_HOST, 2408)

        val candidates = warpWireGuardCandidates(identity, preferred, limit = 6)

        assertEquals(preferred, candidates.first())
        assertEquals(preferred, candidates.last())
        assertEquals(3, candidates.size)
        assertEquals(2, candidates.count { it == preferred })
    }

    @Test fun preferredEndpointOnOtherPortIsIgnored() {
        val identity = identity(host = "162.159.192.3", port = 2408)
        val preferred = WarpEndpoint("162.159.192.3", 4500)

        val candidates = warpWireGuardCandidates(identity, preferred, limit = 6)

        assertEquals(warpEndpointCandidates(identity, limit = 6), candidates)
        assertEquals(setOf(2408), candidates.map { it.port }.toSet())
    }

    @Test fun unknownPreferredHostIsIgnored() {
        val identity = identity(host = "162.159.192.3", port = 2408)
        val preferred = WarpEndpoint("stale.example", 2408)

        val candidates = warpWireGuardCandidates(identity, preferred, limit = 6)

        assertEquals(warpEndpointCandidates(identity, limit = 6), candidates)
    }

    @Test fun fallsBackWhenConfiguredHostIsBlank() {
        val identity = identity(host = " ", port = 0)

        val candidates = warpEndpointCandidates(identity, limit = 3)

        assertEquals(
            listOf(WarpEndpoint(WARP_FALLBACK_HOST, 2408)),
            candidates,
        )
    }

    private fun identity(host: String, port: Int): WarpIdentity {
        return WarpIdentity(
            deviceId = "device",
            accessToken = "token",
            wireGuardPublicKey = "public",
            wireGuardPrivateKey = "private",
            wireGuardPeerPublicKey = "peer",
            clientId = "client",
            ipv4 = "172.16.0.2",
            ipv6 = "",
            endpointHost = host,
            endpointPort = port,
            accountType = "free",
            organization = "",
            registeredAt = 0L,
        )
    }
}
