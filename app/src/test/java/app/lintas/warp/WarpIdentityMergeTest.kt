package app.lintas.warp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WarpIdentityMergeTest {
    private fun identity(
        revision: Long = 1L,
        warpPlus: Boolean = false,
        licenseKey: String = "",
        masque: Boolean = false,
        endpointHost: String = "162.159.192.1",
    ): WarpIdentity = WarpIdentity(
        deviceId = "device-1",
        accessToken = "token",
        wireGuardPublicKey = "wg-pub",
        wireGuardPrivateKey = "wg-priv",
        wireGuardPeerPublicKey = "wg-peer",
        clientId = "client",
        ipv4 = "172.16.0.2",
        ipv6 = "2606:4700::2",
        endpointHost = endpointHost,
        endpointPort = 2408,
        accountType = if (warpPlus) "warp_plus" else "free",
        organization = "",
        registeredAt = 1L,
        warpPlus = warpPlus,
        licenseKey = licenseKey,
        activeTunnelType = "wireguard",
        masqueCertificatePem = if (masque) "cert" else null,
        masquePrivateKeyPem = if (masque) "key" else null,
        masqueEndpointHost = if (masque) "masque.cloudflareclient.com" else "",
        masqueEndpointPort = if (masque) 443 else 0,
        revision = revision,
    )

    @Test fun staleAccountStatusCannotRevertANewerLicense() {
        val snapshot = identity(revision = 1L)
        val activated = WarpIdentityMerge.licenseActivated(
            snapshot,
            snapshot.copy(
                accountType = "warp_plus",
                warpPlus = true,
                licenseKey = "license-abc",
                plusExpiresAt = "2027-01-01",
            ),
        )!!.copy(revision = 2L)
        // A status check started before the activation returns the old free
        // account after the activation was saved.
        val staleResponse = snapshot.copy(accountType = "free", warpPlus = false)
        val merged = WarpIdentityMerge.accountStatus(
            latest = activated,
            deviceId = snapshot.deviceId,
            snapshotRevision = snapshot.revision,
            response = staleResponse,
        )

        assertNull(merged)
    }

    @Test fun accountStatusAppliesWhenTheStoredRevisionIsUnchanged() {
        val snapshot = identity(revision = 1L)
        val response = snapshot.copy(
            accountType = "warp_plus",
            warpPlus = true,
            plusExpiresAt = "2027-01-01",
        )

        val merged = WarpIdentityMerge.accountStatus(
            latest = snapshot,
            deviceId = snapshot.deviceId,
            snapshotRevision = 1L,
            response = response,
        )

        assertNotNull(merged)
        assertTrue(merged!!.warpPlus)
        assertEquals("warp_plus", merged.accountType)
        assertEquals("2027-01-01", merged.plusExpiresAt)
        assertEquals(snapshot.masqueCertificatePem, merged.masqueCertificatePem)
    }

    @Test fun accountStatusIsDiscardedAfterEnrollmentChangedTheRevision() {
        val snapshot = identity(revision = 1L)
        val latest = identity(revision = 2L, masque = true)

        assertNull(
            WarpIdentityMerge.accountStatus(
                latest = latest,
                deviceId = snapshot.deviceId,
                snapshotRevision = snapshot.revision,
                response = snapshot.copy(warpPlus = true),
            ),
        )
    }

    @Test fun licenseActivationKeepsNewerTransportFields() {
        val latest = identity(revision = 2L, masque = true, endpointHost = "new-host")
        val activated = identity(
            revision = 1L,
            warpPlus = true,
            licenseKey = "license-abc",
            endpointHost = "old-host",
        )

        val merged = WarpIdentityMerge.licenseActivated(latest, activated)!!

        assertTrue(merged.warpPlus)
        assertEquals("license-abc", merged.licenseKey)
        assertEquals("cert", merged.masqueCertificatePem)
        assertEquals("key", merged.masquePrivateKeyPem)
        assertEquals("new-host", merged.endpointHost)
        assertEquals(latest.deviceId, merged.deviceId)
    }

    @Test fun masqueEnrollmentKeepsALicenseSavedMeanwhile() {
        val original = identity(revision = 1L)
        val enrolled = original.copy(
            masqueCertificatePem = "new-cert",
            masquePrivateKeyPem = "new-key",
            masqueEndpointHost = "masque.cloudflareclient.com",
            masqueEndpointPort = 443,
            activeTunnelType = "masque",
        )
        val latest = original.copy(
            revision = 2L,
            warpPlus = true,
            licenseKey = "license-abc",
            accountType = "warp_plus",
        )

        val merged = WarpIdentityMerge.masqueEnrolled(latest, original, enrolled)!!

        assertTrue(merged.warpPlus)
        assertEquals("license-abc", merged.licenseKey)
        assertEquals("new-cert", merged.masqueCertificatePem)
        assertEquals("new-key", merged.masquePrivateKeyPem)
        assertEquals("masque", merged.activeTunnelType)
    }

    @Test fun protocolPreparationKeepsLicenseAndConcurrentMasqueCredentials() {
        val original = identity(revision = 1L)
        val prepared = original.copy(
            endpointHost = "162.159.193.7",
            endpointPort = 500,
            activeTunnelType = "wireguard",
        )
        val latest = original.copy(
            revision = 2L,
            warpPlus = true,
            licenseKey = "license-abc",
            masqueCertificatePem = "cert",
            masquePrivateKeyPem = "key",
            masqueEndpointHost = "masque.cloudflareclient.com",
            masqueEndpointPort = 443,
        )

        val merged = WarpIdentityMerge.protocolPrepared(latest, original, prepared)!!

        assertTrue(merged.warpPlus)
        assertEquals("license-abc", merged.licenseKey)
        assertEquals("162.159.193.7", merged.endpointHost)
        assertEquals(500, merged.endpointPort)
        assertEquals("cert", merged.masqueCertificatePem)
        assertEquals("key", merged.masquePrivateKeyPem)
    }

    @Test fun protocolPreparationDoesNotBringBackOldMasqueCredentials() {
        val original = identity(revision = 1L, masque = true)
        val prepared = original.copy(
            masqueCertificatePem = null,
            masquePrivateKeyPem = null,
            masqueEndpointHost = "",
            masqueEndpointPort = 0,
            activeTunnelType = "wireguard",
        )
        val latest = original.copy(revision = 2L, warpPlus = true, licenseKey = "license-abc")

        val merged = WarpIdentityMerge.protocolPrepared(latest, original, prepared)!!

        assertTrue(merged.warpPlus)
        assertEquals("license-abc", merged.licenseKey)
        assertEquals("cert", merged.masqueCertificatePem)
        assertEquals("wireguard", merged.activeTunnelType)
    }

    @Test fun mergeRefusesADifferentDevice() {
        val original = identity()
        val other = original.copy(deviceId = "device-2")
        val updated = original.copy(warpPlus = true, licenseKey = "key")
        val enrolled = original.copy(
            masqueCertificatePem = "cert",
            masquePrivateKeyPem = "key",
            masqueEndpointHost = "masque.cloudflareclient.com",
            masqueEndpointPort = 443,
        )

        assertNull(WarpIdentityMerge.accountStatus(other, original.deviceId, 1L, updated))
        assertNull(WarpIdentityMerge.licenseActivated(other, updated))
        assertNull(WarpIdentityMerge.masqueEnrolled(other, original, enrolled))
        assertNull(WarpIdentityMerge.protocolPrepared(other, original, updated))
    }
}
