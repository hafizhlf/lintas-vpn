package app.lintas.warp

/**
 * Pure merge rules for concurrent identity updates. Each operation changes
 * only the fields it owns, applied to the latest stored identity, so a late
 * response for one operation cannot revert a newer operation's fields.
 */
internal object WarpIdentityMerge {
    /**
     * Applies an account-status response fetched from [snapshotRevision].
     * Returning null discards the response when the stored identity changed
     * while the request was in flight (a WARP+ activation, MASQUE enrollment,
     * reset, or protocol save), preventing a stale "free account" reply from
     * reverting newer credentials.
     */
    fun accountStatus(
        latest: WarpIdentity?,
        deviceId: String,
        snapshotRevision: Long,
        response: WarpIdentity,
    ): WarpIdentity? {
        if (latest == null || latest.deviceId != deviceId) return null
        if (latest.revision != snapshotRevision) return null
        return latest.copy(
            accountType = response.accountType,
            warpPlus = response.warpPlus,
            plusExpiresAt = response.plusExpiresAt,
        )
    }

    fun licenseActivated(latest: WarpIdentity?, response: WarpIdentity): WarpIdentity? {
        if (latest == null || latest.deviceId != response.deviceId) return null
        return latest.copy(
            accountType = response.accountType,
            warpPlus = response.warpPlus,
            plusExpiresAt = response.plusExpiresAt,
            licenseKey = response.licenseKey,
        )
    }

    fun masqueEnrolled(
        latest: WarpIdentity?,
        original: WarpIdentity,
        enrolled: WarpIdentity,
    ): WarpIdentity? {
        if (latest == null || latest.deviceId != original.deviceId) return null
        if (enrolled.deviceId != original.deviceId) return null
        return latest.copy(
            clientId = changedString(enrolled.clientId, original.clientId, latest.clientId),
            ipv4 = changedString(enrolled.ipv4, original.ipv4, latest.ipv4),
            ipv6 = changedString(enrolled.ipv6, original.ipv6, latest.ipv6),
            masqueCertificatePem = changedValue(
                enrolled.masqueCertificatePem,
                original.masqueCertificatePem,
                latest.masqueCertificatePem,
            ),
            masquePrivateKeyPem = changedValue(
                enrolled.masquePrivateKeyPem,
                original.masquePrivateKeyPem,
                latest.masquePrivateKeyPem,
            ),
            masqueEnrolledAt = changedValue(
                enrolled.masqueEnrolledAt,
                original.masqueEnrolledAt,
                latest.masqueEnrolledAt,
            ),
            masqueEndpointHost = changedString(
                enrolled.masqueEndpointHost,
                original.masqueEndpointHost,
                latest.masqueEndpointHost,
            ),
            masqueEndpointPort = changedPositive(
                enrolled.masqueEndpointPort,
                original.masqueEndpointPort,
                latest.masqueEndpointPort,
            ),
            masqueEndpointPublicKeyPem = changedValue(
                enrolled.masqueEndpointPublicKeyPem,
                original.masqueEndpointPublicKeyPem,
                latest.masqueEndpointPublicKeyPem,
            ),
            activeTunnelType = changedString(
                enrolled.activeTunnelType,
                original.activeTunnelType,
                latest.activeTunnelType,
            ),
        )
    }

    /**
     * Saves the transport/config fields prepared for a connect or protocol
     * switch, leaving account fields (WARP+ license) from the latest store
     * untouched. Only fields that actually changed from [original] are
     * replaced so another concurrent change is not reverted.
     */
    fun protocolPrepared(
        latest: WarpIdentity?,
        original: WarpIdentity,
        prepared: WarpIdentity,
    ): WarpIdentity? {
        if (latest == null || latest.deviceId != original.deviceId) return null
        if (prepared.deviceId != original.deviceId) return null
        return latest.copy(
            clientId = changedString(prepared.clientId, original.clientId, latest.clientId),
            ipv4 = changedString(prepared.ipv4, original.ipv4, latest.ipv4),
            ipv6 = changedString(prepared.ipv6, original.ipv6, latest.ipv6),
            wireGuardPublicKey = changedString(
                prepared.wireGuardPublicKey,
                original.wireGuardPublicKey,
                latest.wireGuardPublicKey,
            ),
            wireGuardPrivateKey = changedString(
                prepared.wireGuardPrivateKey,
                original.wireGuardPrivateKey,
                latest.wireGuardPrivateKey,
            ),
            wireGuardPeerPublicKey = changedString(
                prepared.wireGuardPeerPublicKey,
                original.wireGuardPeerPublicKey,
                latest.wireGuardPeerPublicKey,
            ),
            endpointHost = changedString(
                prepared.endpointHost,
                original.endpointHost,
                latest.endpointHost,
            ),
            endpointPort = changedPositive(
                prepared.endpointPort,
                original.endpointPort,
                latest.endpointPort,
            ),
            masqueCertificatePem = changedValue(
                prepared.masqueCertificatePem,
                original.masqueCertificatePem,
                latest.masqueCertificatePem,
            ),
            masquePrivateKeyPem = changedValue(
                prepared.masquePrivateKeyPem,
                original.masquePrivateKeyPem,
                latest.masquePrivateKeyPem,
            ),
            masqueEnrolledAt = changedValue(
                prepared.masqueEnrolledAt,
                original.masqueEnrolledAt,
                latest.masqueEnrolledAt,
            ),
            masqueEndpointHost = changedString(
                prepared.masqueEndpointHost,
                original.masqueEndpointHost,
                latest.masqueEndpointHost,
            ),
            masqueEndpointPort = changedPositive(
                prepared.masqueEndpointPort,
                original.masqueEndpointPort,
                latest.masqueEndpointPort,
            ),
            masqueEndpointPublicKeyPem = changedValue(
                prepared.masqueEndpointPublicKeyPem,
                original.masqueEndpointPublicKeyPem,
                latest.masqueEndpointPublicKeyPem,
            ),
            activeTunnelType = changedString(
                prepared.activeTunnelType,
                original.activeTunnelType,
                latest.activeTunnelType,
            ),
        )
    }

    /**
     * Takes the prepared value only when it changed and carries a meaningful
     * value; an empty/null prepared field never wipes newer stored state.
     */
    private fun changedString(prepared: String, original: String, latest: String): String =
        if (prepared != original && prepared.isNotBlank()) prepared else latest

    private fun changedPositive(prepared: Int, original: Int, latest: Int): Int =
        if (prepared != original && prepared > 0) prepared else latest

    private fun <T : Any> changedValue(prepared: T?, original: T?, latest: T?): T? =
        if (prepared != original && prepared != null) prepared else latest
}
