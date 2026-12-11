@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package app.lintas.ui.expressive

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.lintas.ui.DnsResolverDialog
import app.lintas.ui.SplitTunnelScreen
import app.lintas.ui.UpdateDialog
import app.lintas.update.UpdateController
import app.lintas.update.UpdateStatus
import app.lintas.vpn.DiagnosticLog
import app.lintas.vpn.DnsResolver
import app.lintas.vpn.TunnelStatus
import app.lintas.vpn.VpnController
import app.lintas.vpn.VpnPreferences
import app.lintas.vpn.VpnProtocol
import app.lintas.warp.WarpController
import kotlinx.coroutines.delay

@Composable
fun LintasApp(
    onConnect: (VpnProtocol) -> Unit,
    onDisconnect: () -> Unit,
    onProbe: () -> Unit,
) {
    val context = LocalContext.current
    val tunnel by VpnController.state.collectAsStateWithLifecycle()
    val probe by VpnController.probeState.collectAsStateWithLifecycle()
    val warp by WarpController.state.collectAsStateWithLifecycle()
    val warpPlusState by WarpController.warpPlus.collectAsStateWithLifecycle()
    val warpCheck by WarpController.check.collectAsStateWithLifecycle()
    val update by UpdateController.state.collectAsStateWithLifecycle()

    var tab by rememberSaveable { mutableStateOf(0) }
    var protocolName by rememberSaveable {
        mutableStateOf(VpnPreferences.loadProtocol(context).name)
    }
    var diagnosticsEnabled by rememberSaveable {
        mutableStateOf(DiagnosticLog.isEnabled(context))
    }
    val protocol = runCatching { VpnProtocol.valueOf(protocolName) }
        .getOrDefault(VpnProtocol.WIREGUARD)

    var showSplitTunnel by rememberSaveable { mutableStateOf(false) }
    var showDnsResolver by rememberSaveable { mutableStateOf(false) }
    var showUpdateDialog by rememberSaveable { mutableStateOf(false) }
    var showDisconnect by rememberSaveable { mutableStateOf(false) }
    var showWarpPlus by rememberSaveable { mutableStateOf(false) }
    var showResetWarp by rememberSaveable { mutableStateOf(false) }
    var licenseInput by remember { mutableStateOf("") }
    var toastMessage by remember { mutableStateOf<String?>(null) }

    var excludedApps by remember { mutableStateOf(VpnPreferences.loadExcludedApps(context)) }
    var dnsResolver by remember { mutableStateOf(VpnPreferences.loadDnsResolver(context)) }
    var dnsCacheEnabled by rememberSaveable { mutableStateOf(VpnPreferences.loadDnsCache(context)) }

    val connected = tunnel.status == TunnelStatus.CONNECTED
    val nowMillis = rememberNow(connected || tunnel.holding || tunnel.status == TunnelStatus.CONNECTING)
    val downloadSpeed = rememberDownloadSpeed(tunnel)

    LaunchedEffect(Unit) {
        DiagnosticLog.initialize(context)
        WarpController.initialize(context)
        UpdateController.initialize(context)
    }
    LaunchedEffect(tunnel.status) {
        if (tunnel.status == TunnelStatus.IDLE) showDisconnect = false
    }
    LaunchedEffect(warpPlusState.success) {
        if (warpPlusState.success) {
            showWarpPlus = false
            licenseInput = ""
            WarpController.clearWarpPlusFeedback()
            toastMessage = "WARP+ aktif. Argo Smart Routing menyala."
        }
    }
    LaunchedEffect(toastMessage) {
        val shown = toastMessage ?: return@LaunchedEffect
        delay(2_600L)
        if (toastMessage == shown) toastMessage = null
    }

    if (showSplitTunnel) {
        SplitTunnelScreen(
            excluded = excludedApps,
            tunnelActive = connected || tunnel.status == TunnelStatus.CONNECTING,
            onExcludedChange = { next ->
                excludedApps = next
                VpnPreferences.saveExcludedApps(context, next)
            },
            onBack = { showSplitTunnel = false },
        )
        return
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                AppNav(selected = tab, onSelect = { tab = it })
            },
        ) { padding ->
            when (tab) {
                0 -> HomeScreen(
                    tunnel = tunnel,
                    protocol = protocol,
                    warp = warp,
                    probe = probe,
                    nowMillis = nowMillis,
                    modifier = Modifier.padding(padding),
                    onStart = { next ->
                        protocolName = next.name
                        VpnPreferences.saveProtocol(context, next)
                        onConnect(next)
                    },
                    onStop = onDisconnect,
                    onAskDisconnect = { showDisconnect = true },
                    onRegister = { WarpController.register(context) },
                    onProbe = onProbe,
                    onChooseProtocol = { next ->
                        protocolName = next.name
                        VpnPreferences.saveProtocol(context, next)
                        val current = VpnController.state.value
                        if (
                            current.status == TunnelStatus.CONNECTING &&
                            current.reconnecting
                        ) {
                            VpnController.switchProtocol(context, next)
                        }
                    },
                )
                1 -> RouteScreen(
                    tunnel = tunnel,
                    protocol = protocol,
                    warp = warp,
                    probe = probe,
                    modifier = Modifier.padding(padding),
                    onProbe = onProbe,
                )
                2 -> SessionScreen(
                    tunnel = tunnel,
                    protocol = protocol,
                    speed = downloadSpeed,
                    nowMillis = nowMillis,
                    warpAddress = warp.identity?.ipv4?.substringBefore('/'),
                    modifier = Modifier.padding(padding),
                )
                else -> SettingsScreen(
                    warp = warp,
                    tunnel = tunnel,
                    protocol = protocol,
                    update = update,
                    splitTunnelCount = excludedApps.size,
                    splitTunnelActive = connected || tunnel.status == TunnelStatus.CONNECTING,
                    dnsResolver = dnsResolver,
                    dnsCacheEnabled = dnsCacheEnabled,
                    diagnosticsEnabled = diagnosticsEnabled,
                    modifier = Modifier.padding(padding),
                    onProtocol = { next ->
                        protocolName = next.name
                        VpnPreferences.saveProtocol(context, next)
                        val session = sessionProtocolOf(tunnel)
                        toastMessage = if (connected && session != null && session != next) {
                            "Protokol baru berlaku untuk koneksi berikutnya."
                        } else {
                            "${next.label} dipilih."
                        }
                    },
                    onWarpRegister = { WarpController.register(context) },
                    onWarpEnroll = { WarpController.enroll(context) },
                    onOpenWarpPlus = {
                        WarpController.clearWarpPlusFeedback()
                        licenseInput = ""
                        showWarpPlus = true
                    },
                    onShowResetWarp = { showResetWarp = true },
                    onOpenUpdate = {
                        showUpdateDialog = true
                        UpdateController.clearJustUpdated()
                        if (
                            update.status == UpdateStatus.IDLE ||
                            update.status == UpdateStatus.UP_TO_DATE ||
                            update.status == UpdateStatus.ERROR
                        ) {
                            UpdateController.check(context, manual = true)
                        }
                    },
                    onOpenSplitTunnel = { showSplitTunnel = true },
                    onOpenDnsResolver = { showDnsResolver = true },
                    onDnsCacheToggle = { enabled ->
                        VpnPreferences.saveDnsCache(context, enabled)
                        dnsCacheEnabled = enabled
                        toastMessage = if (enabled) {
                            "Cache DNS aktif untuk koneksi berikutnya."
                        } else {
                            "Cache DNS nonaktif."
                        }
                    },
                    onDiagnosticsToggle = { enabled ->
                        DiagnosticLog.setEnabled(context, enabled)
                        diagnosticsEnabled = enabled
                    },
                )
            }
        }

        toastMessage?.let { message ->
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 104.dp),
            ) {
                AppToast(message)
            }
        }
    }

    if (showDisconnect) {
        DisconnectSheet(
            tunnel = tunnel,
            nowMillis = nowMillis,
            protocol = protocol,
            onDismiss = { showDisconnect = false },
            onConfirm = {
                showDisconnect = false
                onDisconnect()
            },
        )
    }

    if (showWarpPlus) {
        WarpPlusSheet(
            identity = warp.identity,
            state = warpPlusState,
            check = warpCheck,
            license = licenseInput,
            onLicenseChange = { licenseInput = it },
            onCheck = { WarpController.checkStatus(context) },
            onActivate = {
                if (licenseInput.isNotBlank()) {
                    WarpController.activateWarpPlus(context, licenseInput)
                }
            },
            onDismiss = {
                if (!warpPlusState.busy) {
                    showWarpPlus = false
                    licenseInput = ""
                    WarpController.clearWarpPlusFeedback()
                }
            },
        )
    }

    if (showDnsResolver) {
        DnsResolverDialog(
            current = dnsResolver,
            privateDnsStrict = privateDnsStrictHost(),
            onSave = { settings ->
                if (settings == null) {
                    VpnPreferences.resetDnsResolver(context)
                    dnsResolver = DnsResolver.defaultSettings
                } else {
                    VpnPreferences.saveDnsResolver(context, settings)
                    dnsResolver = settings
                }
                showDnsResolver = false
            },
            onDismiss = { showDnsResolver = false },
        )
    }

    if (showUpdateDialog) {
        UpdateDialog(
            state = update,
            onCheck = { UpdateController.check(context, manual = true) },
            onOpenRelease = { url ->
                if (url.startsWith("https://github.com/hafizhlf/lintas-vpn/releases/")) {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, url.toUri())
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }.onFailure { error ->
                        DiagnosticLog.log("UPDATE", "release link failed: ${error.message}")
                        Toast.makeText(
                            context,
                            "Tidak bisa membuka tautan rilis.",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
            onDismiss = { showUpdateDialog = false },
        )
    }

    if (showResetWarp) {
        AlertDialog(
            onDismissRequest = { showResetWarp = false },
            title = { Text("Reset identitas WARP?") },
            text = {
                Text(
                    "Identitas dan kunci WARP di perangkat ini akan dihapus. Daftarkan ulang untuk membuat identitas baru.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetWarp = false
                        WarpController.reset(context)
                        toastMessage = "Identitas WARP dihapus."
                    },
                ) { Text("Reset") }
            },
            dismissButton = {
                TextButton(onClick = { showResetWarp = false }) { Text("Batal") }
            },
        )
    }
}
