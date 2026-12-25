package app.lintas.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.provider.Settings as AndroidSettings
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.lintas.MainActivity
import app.lintas.R
import app.lintas.core.NativeCore
import app.lintas.warp.WarpApiClient
import app.lintas.warp.WarpController
import app.lintas.warp.WarpEndpoint
import app.lintas.warp.WarpEndpointResolver
import app.lintas.warp.WarpIdentity
import app.lintas.warp.MasqueCredentialFiles
import app.lintas.warp.WarpIdentityMerge
import app.lintas.warp.WarpIdentityStore
import app.lintas.warp.warpWireGuardCandidates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Inet4Address

class LintasVpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private var udpPfd: ParcelFileDescriptor? = null
    private var udpSocket: DatagramSocket? = null
    private val session = SessionState()
    private val nativeLock = Any()
    private var nativeHandle: Long = 0L
    private var statsJob: Job? = null
    private var connectJob: Job? = null
    private var reconnectJob: Job? = null
    private var cleanupJob: Job? = null
    private var connectWatchdogJob: Job? = null
    private var holdJob: Job? = null
    private val endpointResolver = WarpEndpointResolver()
    @Volatile private var wireGuardAttempts: List<WarpEndpoint> = emptyList()
    @Volatile private var wireGuardAttemptIndex = 0
    @Volatile private var masqueAttempt = 0
    @Volatile private var lastConnectedEndpoint: WarpEndpoint? = null
    @Volatile private var latestStartId = 0
    @Volatile private var lastNetworkSnapshot: UnderlyingNetworkMonitor.Snapshot? = null
    @Volatile private var transportTransition = false
    /** Tunnel addresses, so the DNS cache can build refresh queries. */
    @Volatile private var tunIpv4: String? = null
    @Volatile private var tunIpv6: String? = null
    private var networkMonitor: UnderlyingNetworkMonitor? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        MasqueCredentialFiles.cleanupLegacy(this)
        DiagnosticLog.initialize(this)
        DiagnosticLog.log("APP", DiagnosticLog.appHeader(this))
        DiagnosticLog.log("SERVICE", "created")
        createNotificationChannel()
        // Endpoint DNS must go through the underlying network: while the TUN is
        // up, the default resolver points at 1.1.1.1 through the dead tunnel.
        endpointResolver.lookup = ::resolveOnUnderlyingNetwork
        networkMonitor = UnderlyingNetworkMonitor(this) { onUnderlyingNetworksChanged() }
            .also { it.start() }    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        DiagnosticLog.log("CMD", "action=${intent?.action} startId=$startId")
        when (intent?.action) {
            ACTION_START -> startTunnel(VpnProtocol.WIREGUARD)
            ACTION_START_MASQUE -> startTunnel(VpnProtocol.MASQUE)
            ACTION_STOP -> stopTunnel(startId)
            ACTION_SWITCH -> switchProtocol(
                VpnProtocol.fromWire(intent.getStringExtra(EXTRA_PROTOCOL)),
            )
            ACTION_PROBE -> sendProbe()
            null -> if (!session.isRequested() && tun == null) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startTunnel(protocol: VpnProtocol) {
        if (session.isRequested()) return
        cleanupJob?.cancel()
        cleanupJob = null
        val token = session.start(protocol)
        resetTransportAttempts()
        lastNetworkSnapshot = networkMonitor?.snapshot()
        DiagnosticLog.log("SESSION", "start protocol=${protocol.wireValue}")
        VpnController.connecting()
        armConnectWatchdog(token)
        startForegroundNotification()

        holdJob?.cancel()
        holdJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        connectJob?.cancel()
        connectJob = scope.launch(Dispatchers.IO) {
            try {
                connect(protocol, token)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (session.isCurrent(token)) {
                    DiagnosticLog.log(
                        "SESSION",
                        "connect exception=${error.javaClass.simpleName} message=${error.message}",
                    )
                    failAndStop(error.message ?: "Gagal menyiapkan koneksi", token = token)
                }
            }
        }
    }

    private fun switchProtocol(protocol: VpnProtocol) {
        if (!session.isRequested()) {
            startTunnel(protocol)
            return
        }
        val switched = session.beginSwitch(protocol) ?: return
        val token = switched.token
        val wasEstablished = switched.wasEstablished
        DiagnosticLog.log("SESSION", "switch protocol=${protocol.wireValue}")
        holdJob?.cancel()
        holdJob = null
        connectJob?.cancel()
        connectJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        resetTransportAttempts()
        transportTransition = true
        VpnController.connecting(reconnecting = true)
        armConnectWatchdog(token)
        startForegroundNotification()
        connectJob = scope.launch(Dispatchers.IO) {
            try {
                if (!session.isCurrent(token)) return@launch
                closeTransportFor(token)
                val snapshot = awaitUsableNetwork(
                    maxWaitMs = if (wasEstablished) NETWORK_WAIT_SHORT_MS else NETWORK_WAIT_TIMEOUT_MS,
                    token = token,
                )
                if (!session.isCurrent(token)) return@launch
                if (snapshot == null) {
                    onRoundExhausted(NO_NETWORK_MESSAGE, token = token)
                    return@launch
                }
                lastNetworkSnapshot = snapshot
                val identity = runCatching { WarpIdentityStore.load(this@LintasVpnService) }
                    .getOrNull()
                if (!session.isCurrent(token)) return@launch
                if (identity == null) {
                    failAndStop("Daftarkan WARP terlebih dahulu", token = token)
                    return@launch
                }
                // The API is pinned to the underlying network, so the TUN can
                // stay up while WARP re-keys the registration for the new
                // protocol.
                val prepared = runCatching {
                    WarpApiClient.ensureProtocol(identity, protocol)
                }.getOrElse { error ->
                    if (session.isCurrent(token)) {
                        onRoundExhausted(
                            error.message ?: "Gagal menyiapkan ${protocol.label}",
                            token = token,
                        )
                    }
                    return@launch
                }
                if (!session.isCurrent(token)) return@launch
                val updated = runCatching {
                    WarpIdentityStore.update(this@LintasVpnService) { latest ->
                        WarpIdentityMerge.protocolPrepared(latest, identity, prepared)
                    }
                }
                if (!session.isCurrent(token)) return@launch
                val stored = updated.getOrNull()
                if (updated.isFailure) {
                    failAndStop(
                        "Gagal menyimpan identitas: ${updated.exceptionOrNull()?.message}",
                        token = token,
                    )
                    return@launch
                }
                if (stored == null) {
                    failAndStop("Daftarkan WARP terlebih dahulu", token = token)
                    return@launch
                }
                WarpController.refresh(this@LintasVpnService)
                if (!session.isCurrent(token)) return@launch
                if (session.protocolFor(token) != protocol) return@launch
                VpnController.connecting(reconnecting = true)
                withTransportLock(token) {
                    closeTransport()
                    when (protocol) {
                        VpnProtocol.WIREGUARD -> startWireGuard(stored, token)
                        VpnProtocol.MASQUE -> {
                            if (stored.hasMasqueTransport) {
                                startMasqueTunnel(stored, token)
                            } else {
                                onRoundExhausted("MASQUE belum siap", token = token)
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (session.isCurrent(token)) {
                    onRoundExhausted(error.message ?: "Gagal berganti protokol", token = token)
                }
            } finally {
                if (session.isCurrent(token)) transportTransition = false
            }
        }
    }

    private suspend fun connect(protocol: VpnProtocol, token: Long) {
        if (!session.isCurrent(token)) return
        if (!NativeCore.isAvailable()) {
            failAndStop("Native core belum terbangun", token = token)
            return
        }
        closeTransportFor(token)
        if (!session.isCurrent(token)) return

        val identity = runCatching { WarpIdentityStore.load(this@LintasVpnService) }.getOrNull()
        if (!session.isCurrent(token)) return
        if (identity == null) {
            failAndStop("Daftarkan WARP terlebih dahulu", token = token)
            return
        }

        val snapshot = awaitUsableNetwork(token = token)
        if (!session.isCurrent(token)) return
        if (snapshot == null) {
            failAndStop(
                "Tidak ada koneksi internet. Sambungkan Wi-Fi atau data seluler lalu coba lagi.",
                token = token,
            )
            return
        }
        lastNetworkSnapshot = snapshot

        val prepared = runCatching {
            WarpApiClient.ensureProtocol(identity, protocol)
        }.getOrElse { error ->
            if (session.isCurrent(token)) {
                failAndStop(error.message ?: "Gagal menyiapkan ${protocol.label}", token = token)
            }
            return
        }
        if (!session.isCurrent(token)) return
        if (!prepared.canUseWireGuard()) {
            failAndStop("Identitas WARP tidak lengkap", token = token)
            return
        }
        val updated = runCatching {
            WarpIdentityStore.update(this@LintasVpnService) { latest ->
                WarpIdentityMerge.protocolPrepared(latest, identity, prepared)
            }
        }
        if (!session.isCurrent(token)) return
        if (updated.isFailure) {
            failAndStop(
                "Gagal menyimpan identitas: ${updated.exceptionOrNull()?.message}",
                token = token,
            )
            return
        }
        val saved = updated.getOrNull()
        if (saved == null) {
            failAndStop("Daftarkan WARP terlebih dahulu", token = token)
            return
        }
        WarpController.refresh(this@LintasVpnService)
        if (!session.isCurrent(token)) return

        withTransportLock(token) {
            when (protocol) {
                VpnProtocol.WIREGUARD -> startWireGuard(saved, token)
                VpnProtocol.MASQUE -> {
                    if (saved.hasMasqueTransport) {
                        startMasqueTunnel(saved, token)
                    } else {
                        failAndStop("MASQUE belum siap", token = token)
                    }
                }
            }
        }
    }

    /** Runs a transport mutation only while [token] is still the session's epoch. */
    private fun withTransportLock(token: Long, block: () -> Unit) {
        synchronized(this) {
            if (!session.isCurrent(token)) return
            block()
        }
    }

    private fun closeTransportFor(token: Long) {
        synchronized(this) {
            if (session.isCurrent(token)) closeTransport()
        }
    }

    private fun openTunnelSocket(): DatagramSocket? {
        val socket = runCatching { DatagramSocket() }.getOrNull() ?: return null
        // Android's default UDP buffers are small; a bulk transfer over a
        // 1.2 Gbps path overruns them and the kernel drops packets, which
        // looks like a slow tunnel rather than loss. Ask for the largest
        // buffer the kernel allows (it silently clamps to net.core.rmem_max).
        runCatching {
            socket.receiveBufferSize = UDP_SOCKET_BUFFER_BYTES
            socket.sendBufferSize = UDP_SOCKET_BUFFER_BYTES
        }.onFailure { error ->
            DiagnosticLog.log("SOCKET", "buffer tuning failed error=${error.javaClass.simpleName}")
        }
        if (!protect(socket)) {
            DiagnosticLog.log("SOCKET", "protect failed")
            socket.close()
            return null
        }
        val network = networkMonitor?.selectedNetwork()
        if (network == null) {
            DiagnosticLog.log("SOCKET", "no selected network; using default")
        } else if (runCatching { network.bindSocket(socket) }.isFailure) {
            DiagnosticLog.log("SOCKET", "bind failed network=$network; using default")
            Log.w(TAG, "bindSocket failed; falling back to default network")
        } else {
            DiagnosticLog.log(
                "SOCKET",
                "bound network=$network local=${socket.localAddress.hostAddress}:${socket.localPort} " +
                    "rcvBuf=${socket.receiveBufferSize} sndBuf=${socket.sendBufferSize}",
            )
        }
        return socket
    }

    @Synchronized
    private fun startWireGuard(identity: WarpIdentity, token: Long) {
        if (!session.isCurrent(token)) return
        if (wireGuardAttempts.isEmpty()) {
            wireGuardAttempts = warpWireGuardCandidates(
                identity,
                lastConnectedEndpoint,
                limit = MAX_WIREGUARD_ATTEMPTS,
            )
            wireGuardAttemptIndex = 0
        }
        if (wireGuardAttempts.isEmpty()) {
            onRoundExhausted("Endpoint WARP tidak bisa di-resolve", suggestMasque = true, token = token)
            return
        }
        val resolved = nextWireGuardEndpoint()
        if (resolved == null) {
            onRoundExhausted("Endpoint WARP tidak bisa di-resolve", suggestMasque = true, token = token)
            return
        }
        val (attempt, address) = resolved
        DiagnosticLog.log(
            "TRANSPORT",
            "wireguard attempt=${wireGuardAttemptIndex + 1}/${wireGuardAttempts.size} " +
                "endpoint=${address.hostAddress}:${attempt.port}",
        )

        val socket = openTunnelSocket()
        if (socket == null) {
            onRoundExhausted("Gagal menyiapkan socket WARP", token = token)
            return
        }

        val descriptor = tun ?: establishTun(identity.ipv4, identity.ipv6)
        if (descriptor == null) {
            socket.close()
            failAndStop("Alamat WARP tidak valid", token = token)
            return
        }
        tun = descriptor

        val udpDescriptor = runCatching {
            ParcelFileDescriptor.fromDatagramSocket(socket)
        }.getOrNull()
        if (udpDescriptor == null) {
            socket.close()
            onRoundExhausted("Gagal mengambil socket WARP", token = token)
            return
        }

        val privateKey = decodeKey(identity.wireGuardPrivateKey)
        val peerKey = decodeKey(identity.wireGuardPeerPublicKey)
        val reserved = runCatching {
            Base64.decode(identity.clientId, Base64.NO_WRAP)
        }.getOrDefault(ByteArray(0)).let { if (it.size == 3) it else ByteArray(3) }

        if (privateKey == null || peerKey == null) {
            udpDescriptor.close()
            socket.close()
            failAndStop("Key WireGuard WARP tidak valid", token = token)
            return
        }

        udpPfd = udpDescriptor
        udpSocket = socket
        val handle = NativeCore.startWireGuard(
            descriptor.fd,
            udpDescriptor.fd,
            privateKey,
            peerKey,
            reserved,
            address.hostAddress.orEmpty(),
            attempt.port,
            dnsCacheResolvers(),
            tunLocalAddress(),
            VpnPreferences.loadDnsCache(this),
        )

        if (handle == 0L) {
            closeTransport()
            onRoundExhausted("Gagal memulai WireGuard", token = token)
            return
        }
        if (!session.isCurrent(token)) {
            runCatching { NativeCore.stop(handle) }
            closeTransport()
            return
        }

        setNativeHandle(handle)
        markTransportStarted(TunnelTransport.WIREGUARD, token)
    }

    private fun nextWireGuardEndpoint(): Pair<WarpEndpoint, InetAddress>? {
        while (true) {
            val candidate = wireGuardAttempts.getOrNull(wireGuardAttemptIndex) ?: return null
            val address = endpointResolver.resolve(candidate.host)
            if (address != null) return candidate to address

            DiagnosticLog.log(
                "TRANSPORT",
                "endpoint resolve failed host=${candidate.host} port=${candidate.port}",
            )
            wireGuardAttemptIndex += 1
        }
    }

    private fun resetTransportAttempts() {
        wireGuardAttempts = emptyList()
        wireGuardAttemptIndex = 0
        masqueAttempt = 0
        endpointResolver.clearFailures()
    }

    /**
     * Resolves endpoint hostnames through the underlying (non-VPN) network.
     * The default resolver is routed into the TUN while the tunnel is up, so a
     * reconnect would otherwise never resolve the fallback endpoint.
     */
    private fun resolveOnUnderlyingNetwork(host: String): InetAddress? {
        val network = networkMonitor?.selectedNetwork()
        WarpApiClient.network = network
        if (network == null) {
            DiagnosticLog.log("DNS", "no underlying network for host=$host")
            return null
        }
        return runCatching {
            network.getAllByName(host)
                .let { addresses -> addresses.firstOrNull { it is Inet4Address } ?: addresses.first() }
        }.onFailure { error ->
            DiagnosticLog.log(
                "DNS",
                "underlying resolve failed host=$host error=${error.javaClass.simpleName}",
            )
        }.getOrNull()
    }

    private fun transportFailureMessage(protocol: VpnProtocol): String {
        return when (protocol) {
            VpnProtocol.WIREGUARD ->
                "WireGuard tidak mendapat balasan. Jaringan mungkin memblokir UDP; coba MASQUE."
            VpnProtocol.MASQUE ->
                "MASQUE tidak mendapat balasan. Coba WireGuard di Dokumen → Protokol."
        }
    }

    @Synchronized
    private fun startMasqueTunnel(identity: WarpIdentity, token: Long) {
        if (!session.isCurrent(token)) return
        val certificatePem = identity.masqueCertificatePem
        val privateKeyPem = identity.masquePrivateKeyPem
        if (certificatePem.isNullOrBlank() || privateKeyPem.isNullOrBlank()) {
            failAndStop("Sertifikat MASQUE tidak tersedia", token = token)
            return
        }

        val address = endpointResolver.resolve(identity.masqueEndpointHost)
        if (address == null) {
            onRoundExhausted("Endpoint MASQUE tidak bisa di-resolve", token = token)
            return
        }
        DiagnosticLog.log("TRANSPORT", "masque endpoint=${address.hostAddress}:${identity.effectiveMasquePort}")

        val socket = openTunnelSocket()
        if (socket == null) {
            onRoundExhausted("Gagal menyiapkan socket MASQUE", token = token)
            return
        }

        val descriptor = tun ?: establishTun(identity.ipv4, identity.ipv6)
        if (descriptor == null) {
            socket.close()
            failAndStop("Alamat WARP tidak valid", token = token)
            return
        }
        tun = descriptor

        val udpDescriptor = runCatching {
            ParcelFileDescriptor.fromDatagramSocket(socket)
        }.getOrNull()
        if (udpDescriptor == null) {
            socket.close()
            onRoundExhausted("Gagal mengambil socket MASQUE", token = token)
            return
        }

        udpPfd = udpDescriptor
        udpSocket = socket

        val handle = NativeCore.startMasque(
            descriptor.fd,
            udpDescriptor.fd,
            certificatePem,
            privateKeyPem,
            address.hostAddress.orEmpty(),
            identity.effectiveMasquePort,
            socket.localAddress.hostAddress.orEmpty(),
            socket.localPort,
            MASQUE_SNI,
            dnsCacheResolvers(),
            tunLocalAddress(),
            VpnPreferences.loadDnsCache(this),
        )

        if (handle == 0L) {
            closeTransport()
            onRoundExhausted("Gagal memulai MASQUE", token = token)
            return
        }
        if (!session.isCurrent(token)) {
            runCatching { NativeCore.stop(handle) }
            closeTransport()
            return
        }

        setNativeHandle(handle)
        markTransportStarted(TunnelTransport.MASQUE, token)
    }

    private fun markTransportStarted(transport: TunnelTransport, token: Long) {
        if (!session.markTransportStarted(token)) return
        val snapshot = networkMonitor?.snapshot()
        val previous = lastNetworkSnapshot
        val networkChanged = previous?.hasNetwork == true && previous != snapshot
        lastNetworkSnapshot = snapshot
        DiagnosticLog.log("TRANSPORT", "started transport=$transport network=${snapshotLabel(snapshot)}")
        startStatsLoop(watchHandshake = true, transport = transport, token = token)
        scope.launch {
            delay(1200L)
            if (session.isCurrent(token)) sendWarpProbe()
        }
        if (networkChanged) {
            Log.i(TAG, "network changed during start ${snapshotLabel(previous)} -> ${snapshotLabel(snapshot)}")
            scheduleReconnect("network-during-start", resetWireGuardAttempts = true, token = token)
        }
    }

    private fun onUnderlyingNetworksChanged() {
        if (!session.isRequested()) return
        // Underlying-network reporting must happen even mid-transition: Android
        // uses it for Private DNS validation, and a stale value is what makes
        // apps claim "no internet" after a handover.
        syncUnderlyingNetworks()
        WarpApiClient.network = networkMonitor?.selectedNetwork()
        if (transportTransition) return
        val snapshot = networkMonitor?.snapshot() ?: return
        if (session.isInitialConnect()) {
            lastNetworkSnapshot = snapshot
            return
        }
        if (snapshot == lastNetworkSnapshot) return
        Log.i(TAG, "network changed ${snapshotLabel(lastNetworkSnapshot)} -> ${snapshotLabel(snapshot)}")
        DiagnosticLog.log("NET", "changed ${snapshotLabel(lastNetworkSnapshot)} -> ${snapshotLabel(snapshot)}")
        scheduleReconnect("network-changed", resetWireGuardAttempts = true)
    }

    private fun networkChangedSinceStart(): Boolean {
        val previous = lastNetworkSnapshot ?: return false
        if (!previous.hasNetwork) return false
        return networkMonitor?.snapshot()?.let { it != previous } ?: false
    }

    private fun scheduleReconnect(
        reason: String,
        immediate: Boolean = false,
        nextWireGuardAttempt: Boolean = false,
        nextMasqueAttempt: Boolean = false,
        resetWireGuardAttempts: Boolean = false,
        token: Long? = null,
    ) {
        // While holding, the hold loop watches the network and starts the next
        // round itself; other reconnect triggers must not stack on top of it.
        // A token from an older transition is rejected here as well.
        val reconnectToken = session.beginReconnect(token) ?: return
        launchReconnect(
            token = reconnectToken,
            reason = reason,
            immediate = immediate,
            nextWireGuardAttempt = nextWireGuardAttempt,
            nextMasqueAttempt = nextMasqueAttempt,
            resetWireGuardAttempts = resetWireGuardAttempts,
        )
    }

    private fun launchReconnect(
        token: Long,
        reason: String,
        immediate: Boolean = false,
        nextWireGuardAttempt: Boolean = false,
        nextMasqueAttempt: Boolean = false,
        resetWireGuardAttempts: Boolean = false,
    ) {
        Log.i(
            TAG,
            "schedule reconnect reason=$reason immediate=$immediate " +
                "nextAttempt=$nextWireGuardAttempt nextMasque=$nextMasqueAttempt " +
                "resetAttempts=$resetWireGuardAttempts",
        )
        DiagnosticLog.log(
            "RECONNECT",
            "reason=$reason immediate=$immediate nextAttempt=$nextWireGuardAttempt " +
                "nextMasque=$nextMasqueAttempt resetAttempts=$resetWireGuardAttempts " +
                "network=${snapshotLabel(lastNetworkSnapshot)}",
        )
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            try {
                if (!immediate) delay(RECONNECT_DEBOUNCE_MS)
                if (!session.isCurrent(token)) return@launch

                var protocol = session.protocolFor(token) ?: return@launch
                if (nextWireGuardAttempt) {
                    val next = wireGuardAttemptIndex + 1
                    if (protocol != VpnProtocol.WIREGUARD || next !in wireGuardAttempts.indices) {
                        onRoundExhausted(
                            transportFailureMessage(protocol),
                            suggestMasque = protocol == VpnProtocol.WIREGUARD,
                            token = token,
                        )
                        return@launch
                    }
                    wireGuardAttemptIndex = next
                    DiagnosticLog.log(
                        "TRANSPORT",
                        "wireguard retry attempt=${next + 1}/${wireGuardAttempts.size}",
                    )
                    delay(HANDSHAKE_RETRY_DELAY_MS)
                    if (!session.isCurrent(token)) return@launch
                }
                if (nextMasqueAttempt) {
                    if (protocol != VpnProtocol.MASQUE || masqueAttempt + 1 >= MAX_MASQUE_ATTEMPTS) {
                        onRoundExhausted(transportFailureMessage(VpnProtocol.MASQUE), token = token)
                        return@launch
                    }
                    masqueAttempt += 1
                    DiagnosticLog.log(
                        "TRANSPORT",
                        "masque retry attempt=${masqueAttempt + 1}/$MAX_MASQUE_ATTEMPTS",
                    )
                    delay(HANDSHAKE_RETRY_DELAY_MS)
                    if (!session.isCurrent(token)) return@launch
                }
                if (resetWireGuardAttempts) resetTransportAttempts()
                if (!session.isCurrent(token)) return@launch

                val monitor = networkMonitor ?: return@launch
                transportTransition = true
                try {
                    closeTransportFor(token)
                    if (!session.isCurrent(token)) return@launch
                    VpnController.connecting(reconnecting = true)
                    armConnectWatchdog(token)
                    val snapshot = awaitUsableNetwork(
                        maxWaitMs = if (session.isEstablished()) {
                            NETWORK_WAIT_SHORT_MS
                        } else {
                            NETWORK_WAIT_TIMEOUT_MS
                        },
                        token = token,
                    )
                    if (!session.isCurrent(token)) return@launch
                    if (snapshot == null) {
                        onRoundExhausted(NO_NETWORK_MESSAGE, token = token)
                        return@launch
                    }
                    lastNetworkSnapshot = snapshot

                    val identity = runCatching {
                        WarpIdentityStore.load(this@LintasVpnService)
                    }.getOrNull()
                    if (!session.isCurrent(token)) return@launch
                    if (identity == null) {
                        failAndStop("Daftarkan WARP terlebih dahulu", token = token)
                        return@launch
                    }
                    protocol = session.protocolFor(token) ?: return@launch

                    withTransportLock(token) {
                        closeTransport()
                        when (protocol) {
                            VpnProtocol.WIREGUARD -> startWireGuard(identity, token)
                            VpnProtocol.MASQUE -> {
                                if (identity.hasMasqueTransport) {
                                    startMasqueTunnel(identity, token)
                                } else {
                                    failAndStop("MASQUE belum siap", token = token)
                                }
                            }
                        }
                    }
                } finally {
                    if (session.isCurrent(token)) transportTransition = false
                }

                if (!session.isCurrent(token)) return@launch
                val current = networkMonitor?.snapshot()
                if (current != null && current != lastNetworkSnapshot) {
                    Log.i(TAG, "network changed after start ${snapshotLabel(lastNetworkSnapshot)} -> ${snapshotLabel(current)}")
                    scheduleReconnect("network-after-start", resetWireGuardAttempts = true, token = token)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (session.isCurrent(token)) {
                    DiagnosticLog.log(
                        "SESSION",
                        "reconnect exception=${error.javaClass.simpleName} message=${error.message}",
                    )
                    onRoundExhausted(error.message ?: "Gagal menyambung ulang", token = token)
                }
            }
        }
    }

    /**
     * Called when a full retry round failed. A session that was connected at
     * least once is held open and retried forever; only a first connect fails
     * visibly so a broken setup does not hang on the very first attempt.
     */
    /**
     * Called when a full retry round failed. A session that was connected at
     * least once is held open and retried forever; only a first connect fails
     * visibly so a broken setup does not hang on the very first attempt.
     */
    private fun onRoundExhausted(
        message: String,
        suggestMasque: Boolean = false,
        token: Long = session.currentToken(),
    ) {
        when (session.roundExhausted(token)) {
            RoundOutcome.STALE -> return
            RoundOutcome.FAIL_FIRST_CONNECT -> failAndStop(message, suggestMasque, token = token)
            RoundOutcome.HOLD -> beginHold(
                suggestMasque = session.protocol() == VpnProtocol.WIREGUARD && suggestMasque,
                token = token,
            )
        }
    }

    private fun beginHold(suggestMasque: Boolean, token: Long = session.currentToken()) {
        val round = session.beginHold(token) ?: return
        disarmConnectWatchdog()
        val protocol = session.protocol()
        val suggestWireGuard = protocol == VpnProtocol.MASQUE
        DiagnosticLog.log(
            "HOLD",
            "enter round=$round protocol=${protocol.wireValue} " +
                "network=${snapshotLabel(networkMonitor?.snapshot())}",
        )
        updateNotification(holdNotificationText())
        holdJob?.cancel()
        holdJob = scope.launch {
            try {
                val backoff = session.holdBackoffMs(round)
                VpnController.holding(
                    suggestMasque = suggestMasque,
                    suggestWireGuard = suggestWireGuard,
                    nextRetryAtMillis = System.currentTimeMillis() + backoff,
                )
                DiagnosticLog.log("HOLD", "wait backoffMs=$backoff")
                awaitHoldDelay(backoff, suggestMasque, suggestWireGuard, token)
                if (!session.isCurrent(token)) return@launch
                if (VpnController.state.value.status == TunnelStatus.CONNECTED) {
                    // A late attempt won while the hold timer was running.
                    DiagnosticLog.log("HOLD", "late connect; hold cancelled")
                    session.endHold(token)
                    return@launch
                }
                DiagnosticLog.log("HOLD", "retry round=$round")
                val retryToken = session.beginHoldRetry(token) ?: return@launch
                VpnController.clearNextRetryAt()
                resetTransportAttempts()
                launchReconnect(token = retryToken, reason = "hold-retry", immediate = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DiagnosticLog.log(
                    "HOLD",
                    "exception=${error.javaClass.simpleName} message=${error.message}",
                )
                if (session.endHold(token)) {
                    beginHold(true, token)
                }
            }
        }
    }

    /**
     * Sleeps out the backoff, but retries as soon as a usable network appears
     * after being lost. The tunnel stays up the whole time.
     */
    private suspend fun awaitHoldDelay(
        backoffMs: Long,
        suggestMasque: Boolean,
        suggestWireGuard: Boolean,
        token: Long,
    ) {
        val monitor = networkMonitor ?: return
        val deadline = System.currentTimeMillis() + backoffMs
        val initialPath = monitor.snapshot().path
        var networkMissing = initialPath.isEmpty()
        if (networkMissing) {
            DiagnosticLog.log("HOLD", "waiting for usable network")
            updateNotification(getString(R.string.vpn_notification_hold_waiting))
            VpnController.holding(
                suggestMasque = suggestMasque,
                suggestWireGuard = suggestWireGuard,
                waitingForNetwork = true,
                nextRetryAtMillis = deadline,
            )
        }
        while (session.isCurrent(token) && session.isHolding() && System.currentTimeMillis() < deadline) {
            val snapshot = monitor.snapshot()
            if (!snapshot.hasNetwork) {
                if (!networkMissing) {
                    DiagnosticLog.log("HOLD", "network lost while holding")
                    updateNotification(getString(R.string.vpn_notification_hold_waiting))
                    VpnController.holding(
                        suggestMasque = suggestMasque,
                        suggestWireGuard = suggestWireGuard,
                        waitingForNetwork = true,
                        nextRetryAtMillis = deadline,
                    )
                    networkMissing = true
                }
            } else if (networkMissing || snapshot.path != initialPath) {
                DiagnosticLog.log("HOLD", "network ready ${snapshotLabel(snapshot)}")
                updateNotification(holdNotificationText())
                VpnController.holding(
                    suggestMasque = suggestMasque,
                    suggestWireGuard = suggestWireGuard,
                    nextRetryAtMillis = deadline,
                )
                // A network just appeared or changed: do not sit out the
                // remaining backoff, reconnect now.
                return
            }
            delay(HOLD_POLL_MS)
        }
    }

    private fun holdNotificationText(): String {
        return getString(R.string.vpn_notification_retrying)
    }

    private suspend fun awaitUsableNetwork(
        maxWaitMs: Long = NETWORK_WAIT_TIMEOUT_MS,
        token: Long,
    ): UnderlyingNetworkMonitor.Snapshot? {
        val monitor = networkMonitor ?: return null
        var snapshot = monitor.snapshot()
        if (snapshot.hasNetwork) return snapshot
        if (!session.isCurrent(token)) return null

        DiagnosticLog.log("NET", "waiting for usable network")
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (session.isCurrent(token) && System.currentTimeMillis() < deadline) {
            delay(NETWORK_WAIT_POLL_MS)
            snapshot = monitor.snapshot()
            if (snapshot.hasNetwork) {
                DiagnosticLog.log("NET", "network ready ${snapshotLabel(snapshot)}")
                return snapshot
            }
        }
        if (session.isCurrent(token)) {
            DiagnosticLog.log("NET", "network wait timed out")
        }
        return null
    }

    private fun scheduleHandshakeRetry(reason: String, token: Long) {
        val protocol = session.protocolFor(token) ?: return
        if (protocol == VpnProtocol.MASQUE) {
            scheduleReconnect(reason, immediate = true, nextMasqueAttempt = true, token = token)
        } else {
            scheduleReconnect(reason, immediate = true, nextWireGuardAttempt = true, token = token)
        }
    }

    private fun armConnectWatchdog(token: Long = session.currentToken()) {
        connectWatchdogJob?.cancel()
        connectWatchdogJob = scope.launch {
            delay(CONNECT_WATCHDOG_MS)
            if (!session.isCurrent(token)) return@launch
            if (VpnController.state.value.status == TunnelStatus.CONNECTING) {
                DiagnosticLog.log("SESSION", "connect watchdog timeout")
                if (session.isEstablished()) {
                    // A held session must survive a slow round: back off
                    // instead of closing TUN. A late success still wins
                    // because connected() clears the hold state.
                    onRoundExhausted(transportFailureMessage(session.protocol()), token = token)
                } else {
                    failAndStop(
                        "Koneksi tidak selesai. Periksa jaringan lalu coba lagi.",
                        token = token,
                    )
                }
            }
        }
    }

    private fun disarmConnectWatchdog() {
        connectWatchdogJob?.cancel()
        connectWatchdogJob = null
    }

    private fun establishTun(rawIpv4: String, rawIpv6: String): ParcelFileDescriptor? {
        val ipv4 = rawIpv4.substringBefore('/').trim()
        if (ipv4.isBlank()) return null
        val ipv6 = rawIpv6.substringBefore('/').trim()
        tunIpv4 = ipv4
        tunIpv6 = ipv6.ifBlank { null }

        val builder = Builder()
            .setSession("Lintas WARP")
            .setMtu(1280)
            .addAddress(ipv4, 32)
            .addRoute("0.0.0.0", 0)
            // Non-blocking is what lets the native loop stop a batch on EAGAIN
            // instead of parking the thread that reads ACKs and runs timers.
            .setBlocking(false)
            // Android marks VPNs from Q+ targets as metered by default, which
            // makes apps defer large transfers even on unmetered Wi-Fi. Match
            // WireGuard Android and report the tunnel as unmetered.
            .setMetered(false)
        if (ipv6.isNotBlank()) {
            builder.addAddress(ipv6, 128)
            builder.addRoute("::", 0)
        }
        // The resolver the user picked, which may filter ads and trackers. Its
        // primary and secondary addresses, IPv4 and IPv6, are all registered:
        // Android tries them in order, so a resolver that drops one query is
        // covered by the next server instead of stalling the app.
        val dnsSettings = VpnPreferences.loadDnsResolver(this)
        DnsResolver.tunServers(dnsSettings, includeIpv6 = ipv6.isNotBlank())
            .forEach { builder.addDnsServer(it) }
        applySplitTunnel(builder)
        val established = builder.establish()
        if (established != null) {
            // Tell Android which network actually carries the tunnel. Without
            // this, after a handover the system still believes the VPN rides on
            // the old Wi-Fi, so Private DNS validation fails and every lookup
            // goes to a resolver that is no longer reachable.
            syncUnderlyingNetworks()
            // Recorded so a "the filter does not work" report can be checked
            // against the resolver the tunnel actually got.
            DiagnosticLog.log("DNS", "tunnel resolver=$dnsSettings")
            if (privateDnsStrictHost() != null) {
                DiagnosticLog.log(
                    "DNS",
                    "strict private dns active host=${privateDnsStrictHost()}; " +
                        "system lookups use the platform resolver inside the tunnel",
                )
            }
        }
        return established
    }

    /**
     * Reports the underlying (non-VPN) network to the platform whenever it
     * changes. Android needs this for Private DNS validation and for the
     * "no internet" heuristics that apps use.
     */
    private fun syncUnderlyingNetworks() {
        val network: Network? = networkMonitor?.selectedNetwork()
        runCatching { setUnderlyingNetworks(network?.let { arrayOf(it) }) }
            .onSuccess {
                DiagnosticLog.log(
                    "NET",
                    "underlying ${network?.toString() ?: "default"}",
                )
            }
            .onFailure { error ->
                DiagnosticLog.log(
                    "NET",
                    "underlying update failed error=${error.javaClass.simpleName}",
                )
            }
    }

    /**
     * Returns the Private DNS hostname when the user set a strict provider.
     * Strict mode has no cleartext fallback: if the DoT resolver cannot be
     * reached through the tunnel, every lookup fails until validation passes.
     */
    private fun privateDnsStrictHost(): String? {
        val mode = runCatching {
            AndroidSettings.Global.getString(contentResolver, "private_dns_mode")
        }.getOrNull()
        if (mode != "hostname") return null
        return runCatching {
            AndroidSettings.Global.getString(contentResolver, "private_dns_specifier")
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun applySplitTunnel(builder: Builder) {
        val excluded = VpnPreferences.loadExcludedApps(this)
        if (excluded.isEmpty()) return

        val applied = applySplitTunnelPackages(
            packages = excluded,
            ownPackage = packageName,
            add = { pkg ->
                requireVisiblePackage(pkg)
                builder.addDisallowedApplication(pkg)
            },
            onSkipped = { pkg, error ->
                DiagnosticLog.log(
                    "SPLIT",
                    "skip package=$pkg error=${error.javaClass.simpleName}",
                )
            },
        )
        DiagnosticLog.log("SPLIT", "excluded=$applied requested=${excluded.size}")
    }

    private fun requireVisiblePackage(packageName: String) {
        // Android 16 accepts a missing package in addDisallowedApplication
        // without throwing. Resolve first so stale selections are skipped and
        // logged instead of silently becoming a no-op.
        if (Build.VERSION.SDK_INT >= 33) {
            packageManager.getApplicationInfo(
                packageName,
                PackageManager.ApplicationInfoFlags.of(0),
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getApplicationInfo(packageName, 0)
        }
    }

    private fun startStatsLoop(watchHandshake: Boolean, transport: TunnelTransport, token: Long) {
        statsJob?.cancel()
        statsJob = scope.launch {
            var ticks = 0
            var handshakeDone = !watchHandshake
            // MASQUE completes QUIC/TLS first and only then exchanges the
            // CONNECT-IP request, so it needs more than one round trip. The
            // WireGuard watchdog stays short to fail fast on a blocked UDP port.
            val handshakeTimeoutTicks = TransportHandshake.timeoutTicks(transport)
            var lastTxBytes = 0L
            var lastRxBytes = 0L
            var lastStatsAt = System.currentTimeMillis()
            if (handshakeDone && session.markEstablished(token)) {
                VpnController.connected(transport)
                disarmConnectWatchdog()
                updateNotification(getString(R.string.vpn_notification_text))
            }
            while (isActive && session.isCurrent(token)) {
                val sample = sampleNative() ?: break
                if (!sample.running) {
                    DiagnosticLog.log(
                        "TRANSPORT",
                        "native stopped error=${sample.error.orEmpty().ifBlank { "unknown" }}",
                    )
                    if (networkChangedSinceStart()) {
                        scheduleReconnect(
                            "native-stopped-network",
                            immediate = true,
                            resetWireGuardAttempts = true,
                            token = token,
                        )
                    } else if (watchHandshake && !handshakeDone) {
                        scheduleHandshakeRetry("native-stopped-handshake", token)
                    } else {
                        scheduleReconnect(
                            "native-stopped",
                            immediate = true,
                            resetWireGuardAttempts = true,
                            token = token,
                        )
                    }
                    break
                }
                val stats = sample.stats
                if (stats != null && stats.size >= 2) {
                    val netRx = stats.getOrElse(2) { 0L }
                    val rxBytes = stats.getOrElse(4) { 0L }
                    val established = TransportHandshake.established(stats)
                    VpnController.updateStats(stats[0], stats[1], rxBytes, netRx)
                    if (watchHandshake && !handshakeDone && established) {
                        if (!session.markEstablished(token)) break
                        handshakeDone = true
                        holdJob?.cancel()
                        holdJob = null
                        if (transport == TunnelTransport.WIREGUARD) {
                            lastConnectedEndpoint = wireGuardAttempts.getOrNull(wireGuardAttemptIndex)
                        } else {
                            masqueAttempt = 0
                        }
                        DiagnosticLog.log("TRANSPORT", "handshake complete transport=$transport")
                        syncUnderlyingNetworks()
                        VpnController.connected(transport)
                        disarmConnectWatchdog()
                        updateNotification(getString(R.string.vpn_notification_text))
                    }
                    if (watchHandshake && !handshakeDone && ticks >= handshakeTimeoutTicks) {
                        val attempt = if (transport == TunnelTransport.WIREGUARD) {
                            " attempt=${wireGuardAttemptIndex + 1}/${wireGuardAttempts.size}"
                        } else {
                            ""
                        }
                        DiagnosticLog.log(
                            "TRANSPORT",
                            "handshake timeout transport=$transport$attempt",
                        )
                        if (networkChangedSinceStart()) {
                            scheduleReconnect(
                                "handshake-timeout-network",
                                immediate = true,
                                resetWireGuardAttempts = true,
                                token = token,
                            )
                        } else {
                            scheduleHandshakeRetry("handshake-timeout", token)
                        }
                        break
                    }
                    if (DiagnosticLog.isActive) {
                        // Log throughput, not just cumulative counters: the
                        // complaint is "slow", and byte deltas over a fixed
                        // interval are what makes that measurable.
                        val now = System.currentTimeMillis()
                        val elapsedMs = now - lastStatsAt
                        if (elapsedMs >= STATS_RATE_INTERVAL_MS) {
                            val txNow = stats.getOrElse(1) { 0L }
                            val rxNow = stats.getOrElse(4) { 0L }
                            val txRate = (txNow - lastTxBytes) * 1000L / elapsedMs
                            val rxRate = (rxNow - lastRxBytes) * 1000L / elapsedMs
                            DiagnosticLog.log(
                                "STATS",
                                "transport=$transport txRate=${txRate}B/s rxRate=${rxRate}B/s " +
                                    "packets=${stats[0]} tx=$txNow rx=$rxNow " +
                                    "netRx=${stats.getOrElse(2) { 0L }} " +
                                    "burst=${stats.getOrElse(7) { 0L }} " +
                                    "dropped=${stats.getOrElse(6) { 0L }} " +
                                    "deferred=${stats.getOrElse(8) { 0L }} " +
                                    "rtt=${stats.getOrElse(9) { 0L }}ms " +
                                    "cwnd=${stats.getOrElse(10) { 0L }} " +
                                    "lost=${stats.getOrElse(11) { 0L }} " +
                                    "retrans=${stats.getOrElse(12) { 0L }} " +
                                    "dnsHits=${stats.getOrElse(13) { 0L }} " +
                                    "dnsEntries=${stats.getOrElse(14) { 0L }} " +
                                    "dnsRefresh=${stats.getOrElse(15) { 0L }} " +
                                    "udpErr=${stats.getOrElse(16) { 0L }} " +
                                    "txInvalid=${stats.getOrElse(17) { 0L }} " +
                                    "rxInvalid=${stats.getOrElse(18) { 0L }}",
                            )
                            lastTxBytes = txNow
                            lastRxBytes = rxNow
                            lastStatsAt = now
                        }
                    }
                }
                ticks += 1
                delay(1000L)
            }
        }
    }

    private fun sampleNative(): NativeSample? = synchronized(nativeLock) {
        val handle = nativeHandle
        if (handle == 0L) {
            null
        } else {
            val running = runCatching { NativeCore.isRunning(handle) }.getOrDefault(false)
            NativeSample(
                running = running,
                stats = runCatching { NativeCore.stats(handle) }.getOrNull(),
                error = if (running) null else runCatching { NativeCore.lastError(handle) }.getOrNull(),
            )
        }
    }

    private fun setNativeHandle(handle: Long) {
        synchronized(nativeLock) {
            nativeHandle = handle
        }
    }

    private fun sendProbe() {
        scope.launch {
            val transport = VpnController.state.value.transport
            if (tun == null || (transport != TunnelTransport.WIREGUARD && transport != TunnelTransport.MASQUE)) {
                VpnController.probeFailure("Tunnel belum siap")
                return@launch
            }
            // Query the resolver the tunnel actually registered. Testing
            // Cloudflare regardless would report a healthy connection while
            // the user's chosen resolver is the thing that cannot answer.
            val target = DnsResolver.primaryAddress(VpnPreferences.loadDnsResolver(this@LintasVpnService))
            val started = System.nanoTime()
            runCatching { probeDns(target) }
                .onSuccess {
                    val latency = (System.nanoTime() - started) / 1_000_000L
                    if (!systemDnsResolves()) {
                        DiagnosticLog.log(
                            "PROBE",
                            "system dns failed target=$target privateDns=${privateDnsStrictHost() ?: "off"}",
                        )
                        VpnController.probeFailure(systemDnsFailureMessage())
                        return@launch
                    }
                    DiagnosticLog.log("PROBE", "success target=$target latencyMs=$latency")
                    VpnController.probeSuccess(latency, target)
                }
                .onFailure { error ->
                    Log.w(TAG, "probe failed: ${error.message}")
                    val message = if (error is java.net.SocketTimeoutException) {
                        "Tidak ada balasan dari $target (timeout)"
                    } else {
                        error.message ?: "Tidak ada balasan dari $target"
                    }
                    DiagnosticLog.log("PROBE", "failure target=$target message=$message")
                    VpnController.probeFailure(message)
                }
        }
    }

    private fun probeDns(target: String) {
        val query = dnsQuery()
        DatagramSocket().use { socket ->
            socket.soTimeout = PROBE_TIMEOUT_MS
            socket.send(
                DatagramPacket(
                    query,
                    query.size,
                    InetAddress.getByName(target),
                    53,
                ),
            )
            val buffer = ByteArray(MAX_DNS_RESPONSE)
            val response = DatagramPacket(buffer, buffer.size)
            socket.receive(response)
            if (response.length < 12 || buffer[0] != query[0] || buffer[1] != query[1]) {
                error("Balasan DNS tidak valid")
            }
        }
    }

    /**
     * Resolves a name the way apps do, through the system resolver. This is the
     * path Private DNS takes, so it catches the case where the tunnel forwards
     * packets fine but the strict DoT resolver is unreachable.
     */
    private suspend fun systemDnsResolves(): Boolean {
        return withTimeoutOrNull(SYSTEM_DNS_PROBE_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                runCatching {
                    InetAddress.getAllByName("cloudflare.com").isNotEmpty()
                }.getOrDefault(false)
            }
        } ?: false
    }

    private fun systemDnsFailureMessage(): String {
        val host = privateDnsStrictHost()
        return if (host != null) {
            "DNS sistem gagal (Private DNS: $host). Tunnel aktif, tapi resolusi nama tidak jalan. " +
                "Set Private DNS ke Otomatis atau nonaktifkan sementara."
        } else {
            "DNS sistem gagal. Tunnel aktif, tapi resolusi nama tidak jalan."
        }
    }

    /**
     * Sends one DNS query into the tunnel right after it comes up. This is a
     * warm-up, not a health check: it only exists so the first real lookup does
     * not pay for a cold path. It targets the resolver the tunnel registered.
     */
    private fun sendWarpProbe() {
        if (tun == null) return
        val query = dnsQuery()
        val target = DnsResolver.primaryAddress(VpnPreferences.loadDnsResolver(this))
        scope.launch {
            runCatching {
                DatagramSocket().use { socket ->
                    socket.send(
                        DatagramPacket(
                            query,
                            query.size,
                            InetAddress.getByName(target),
                            53,
                        ),
                    )
                }
            }
        }
    }

    private fun dnsQuery(): ByteArray = byteArrayOf(
        0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x04, 0x77, 0x61, 0x72,
        0x70, 0x00, 0x00, 0x01, 0x00, 0x01,
    )

    private fun decodeKey(value: String): ByteArray? {
        return runCatching { Base64.decode(value, Base64.NO_WRAP) }
            .getOrNull()
            ?.takeIf { it.size == 32 }
    }

    @Synchronized
    private fun closeTransport() {
        statsJob?.cancel()
        statsJob = null
        val handle = synchronized(nativeLock) {
            val current = nativeHandle
            nativeHandle = 0L
            current
        }
        if (handle != 0L) {
            runCatching { NativeCore.stop(handle) }
        }
        runCatching { udpPfd?.close() }
        udpPfd = null
        runCatching { udpSocket?.close() }
        udpSocket = null
    }

    /**
     * The resolver set the tunnel registered, as one string for the native
     * cache. Keeping the ordering matters: the cache only accepts answers that
     * come from one of these addresses.
     */
    private fun dnsCacheResolvers(): String {
        val settings = VpnPreferences.loadDnsResolver(this)
        return DnsResolver.tunServers(settings, includeIpv6 = tunIpv6 != null)
            .joinToString(", ")
    }

    /**
     * The tunnel's own addresses, the source a cache refresh is sent from. Both
     * families are passed because an IPv6 resolver can only be reached from an
     * IPv6 source; the native cache picks the one that matches each resolver.
     */
    private fun tunLocalAddress(): String =
        listOfNotNull(tunIpv4, tunIpv6).filter { it.isNotBlank() }.joinToString(", ")

    private fun closeResources() {
        closeTransport()
        runCatching { tun?.close() }
        tun = null
    }

    private fun stopTunnel(startId: Int = latestStartId) {
        DiagnosticLog.log("SESSION", "stop")
        cleanupJob?.cancel()
        cleanupJob = null
        disarmConnectWatchdog()
        session.stop()
        transportTransition = false
        holdJob?.cancel()
        holdJob = null
        connectJob?.cancel()
        connectJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        closeResources()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        VpnController.idle()
        stopSelf(startId)
    }

    private fun failAndStop(
        message: String,
        suggestMasque: Boolean = false,
        token: Long? = null,
    ) {
        if (token != null && !session.isCurrent(token)) return
        DiagnosticLog.log(
            "SESSION",
            "failed message=$message suggestMasque=$suggestMasque",
        )
        disarmConnectWatchdog()
        session.stop()
        transportTransition = false
        holdJob?.cancel()
        holdJob = null
        connectJob?.cancel()
        connectJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        closeResources()
        VpnController.error(message, suggestMasque)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)

        // Keep this service instance around briefly so an immediate retry reuses
        // a clean instance instead of racing the previous stop/destroy.
        cleanupJob?.cancel()
        cleanupJob = scope.launch {
            delay(FAILED_IDLE_STOP_MS)
            if (!session.isRequested()) {
                DiagnosticLog.log("SERVICE", "idle stop after failure")
                stopSelf(latestStartId)
            }
        }
    }

    private fun startForegroundNotification() {
        val type = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        WarpApiClient.network = networkMonitor?.selectedNetwork()
        val notification = if (session.isHolding()) {
            buildNotification(holdNotificationText())
        } else {
            buildNotification()
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun buildNotification(detail: String? = null, title: String? = null): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, LintasVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_lintas)
            .setContentTitle(title ?: getString(R.string.vpn_notification_title))
            .setContentText(detail ?: getString(R.string.vpn_notification_text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.vpn_notification_stop), stopIntent)
            .build()
    }

    private fun updateNotification(detail: String, title: String? = null) {
        val manager = getSystemService(NotificationManager::class.java)
        runCatching {
            manager.notify(NOTIFICATION_ID, buildNotification(detail, title))
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.vpn_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.vpn_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    override fun onRevoke() {
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        DiagnosticLog.log("SERVICE", "destroy")
        session.stop()
        transportTransition = false
        connectJob?.cancel()
        reconnectJob?.cancel()
        holdJob?.cancel()
        cleanupJob?.cancel()
        connectWatchdogJob?.cancel()
        endpointResolver.shutdown()
        networkMonitor?.stop()
        networkMonitor = null
        closeResources()
        scope.cancel()
        super.onDestroy()
    }

    private fun snapshotLabel(snapshot: UnderlyingNetworkMonitor.Snapshot?): String {
        return snapshot?.path?.joinToString(prefix = "{", postfix = "}") { it.toString() } ?: "null"
    }

    private data class NativeSample(
        val running: Boolean,
        val stats: LongArray?,
        val error: String?,
    )

    companion object {
        const val ACTION_START = "app.lintas.action.START"
        const val ACTION_START_MASQUE = "app.lintas.action.START_MASQUE"
        const val ACTION_STOP = "app.lintas.action.STOP"
        const val ACTION_SWITCH = "app.lintas.action.SWITCH"
        const val ACTION_PROBE = "app.lintas.action.PROBE"
        const val EXTRA_PROTOCOL = "app.lintas.extra.PROTOCOL"
        private const val TAG = "LintasVpn"
        private const val MASQUE_SNI = "masque.cloudflareclient.com"
        private const val CHANNEL_ID = "lintas_vpn"
        private const val NOTIFICATION_ID = 1
        private const val RECONNECT_DEBOUNCE_MS = 1200L
        private const val HANDSHAKE_RETRY_DELAY_MS = 300L
        private const val MAX_WIREGUARD_ATTEMPTS = 7
        private const val MAX_MASQUE_ATTEMPTS = 3
        private const val FAILED_IDLE_STOP_MS = 30_000L
        private const val NETWORK_WAIT_TIMEOUT_MS = 20_000L
        private const val NETWORK_WAIT_SHORT_MS = 3_000L
        private const val NETWORK_WAIT_POLL_MS = 500L
        private const val HOLD_POLL_MS = 1_000L
        private const val CONNECT_WATCHDOG_MS = 60_000L
        private const val PROBE_TIMEOUT_MS = 3500
        private const val SYSTEM_DNS_PROBE_TIMEOUT_MS = 6_000L
        private const val STATS_RATE_INTERVAL_MS = 10_000L
        // Large enough that a burst of a few hundred datagrams does not overrun
        // the socket, small enough that it cannot hold seconds of traffic. An
        // oversized buffer does not drop anything, it just queues, and queued
        // packets turn into the "everything answers after five seconds" feeling
        // instead of a fast tunnel. The kernel clamps to its own maximum.
        private const val UDP_SOCKET_BUFFER_BYTES = 1024 * 1024
        private const val MAX_DNS_RESPONSE = 1500
        private const val NO_NETWORK_MESSAGE =
            "Tidak ada koneksi internet. Sambungkan Wi-Fi atau data seluler lalu coba lagi."
    }
}

private fun WarpIdentity.canUseWireGuard(): Boolean {
    return ipv4.isNotBlank() &&
        endpointHost.isNotBlank() &&
        wireGuardPrivateKey.isNotBlank() &&
        wireGuardPeerPublicKey.isNotBlank()
}
