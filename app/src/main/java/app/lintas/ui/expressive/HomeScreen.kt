@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package app.lintas.ui.expressive

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.lintas.vpn.ProbeState
import app.lintas.vpn.ProbeStatus
import app.lintas.vpn.TunnelState
import app.lintas.vpn.TunnelStatus
import app.lintas.vpn.TunnelTransport
import app.lintas.vpn.VpnProtocol
import app.lintas.warp.WarpIdentity
import app.lintas.warp.WarpState
import app.lintas.warp.WarpStatus
import java.util.Locale

@Composable
fun HomeScreen(
    tunnel: TunnelState,
    protocol: VpnProtocol,
    warp: WarpState,
    probe: ProbeState,
    nowMillis: Long,
    modifier: Modifier = Modifier,
    onStart: (VpnProtocol) -> Unit,
    onStop: () -> Unit,
    onAskDisconnect: () -> Unit,
    onRegister: () -> Unit,
    onProbe: () -> Unit,
    onChooseProtocol: (VpnProtocol) -> Unit,
) {
    val connected = tunnel.status == TunnelStatus.CONNECTED
    val connecting = tunnel.status == TunnelStatus.CONNECTING
    val reconnecting = connecting && tunnel.reconnecting
    val holding = reconnecting && tunnel.holding
    val error = tunnel.status == TunnelStatus.ERROR
    val testMode = connected && tunnel.transport == TunnelTransport.SPIKE
    val protected = connected && !testMode
    val activeProtocol = sessionProtocolOf(tunnel) ?: protocol
    val identity = warp.identity
    val needsRegister = identity == null && !connected && !connecting
    val registering = warp.status == WarpStatus.REGISTERING || warp.status == WarpStatus.ENROLLING
    val hasSession = tunnel.startedAtMillis != null && (connected || reconnecting)
    val headline = when {
        registering -> "Mendaftarkan"
        needsRegister && warp.status == WarpStatus.ERROR -> "Pendaftaran gagal"
        needsRegister -> "Daftarkan WARP"
        holding || reconnecting -> "Menyambung ulang"
        connecting -> "Menyambungkan"
        protected -> "Terlindungi"
        testMode -> "Mode uji"
        error -> "Tidak terhubung"
        else -> "Belum terhubung"
    }
    val lead = when {
        registering -> "Menyiapkan identitas WARP di perangkat ini."
        needsRegister && warp.status == WarpStatus.ERROR ->
            warp.error ?: "Pendaftaran gagal. Coba lagi."
        needsRegister -> "Sekali daftar, lalu sambungkan kapan saja."
        holding && tunnel.waitingForNetwork ->
            "Jaringan hilang. Trafik ditahan sampai jaringan kembali."
        holding -> retryLead(tunnel, nowMillis)
        reconnecting -> "Jaringan berubah. Lintas menyiapkan rute baru."
        connecting -> "Menyiapkan tunnel dan memeriksa jaringan."
        protected ->
            "Cloudflare WARP · ${activeProtocol.label} · sejak ${formatClock(tunnel.startedAtMillis)}"
        testMode -> "TUN aktif; trafik internet belum dialihkan."
        error -> "Jalur ini tidak menjawab."
        else -> "WARP belum aktif. Sambungkan untuk mulai."
    }
    val sectionColor = MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Lintas",
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.4).sp,
                    ),
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    todayLabel(),
                    style = MaterialTheme.typography.labelMedium,
                    color = sectionColor,
                )
            }

            Spacer(Modifier.height(26.dp))
            Text(
                "STATUS",
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.5.sp),
                color = sectionColor,
            )
            Spacer(Modifier.height(6.dp))
            AnimatedContent(
                targetState = headline,
                transitionSpec = {
                    fadeIn(tween(180)) togetherWith fadeOut(tween(120))
                },
                label = "statusTitle",
            ) { value ->
                Text(
                    value,
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                lead,
                style = MaterialTheme.typography.bodyMedium,
                color = if (error) MaterialTheme.colorScheme.error else sectionColor,
                modifier = Modifier.widthIn(max = 330.dp),
            )

            Spacer(Modifier.height(10.dp))
            if (connecting) {
                ConnectingWave(modifier = Modifier.fillMaxWidth().height(16.dp))
            } else {
                StaticWave(
                    active = protected,
                    modifier = Modifier.fillMaxWidth().height(16.dp),
                )
            }

            AnimatedVisibility(
                visible = error && tunnel.error != null,
                enter = fadeIn(tween(180)) + expandVertically(tween(180)),
                exit = fadeOut(tween(120)) + shrinkVertically(tween(120)),
            ) {
                Column {
                    Spacer(Modifier.height(14.dp))
                    ErrorNotice(tunnel = tunnel)
                }
            }

            AnimatedVisibility(
                visible = hasSession,
                enter = fadeIn(tween(200)) + expandVertically(tween(220)),
                exit = fadeOut(tween(120)) + shrinkVertically(tween(160)),
            ) {
                Column {
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatTile(
                            label = "Durasi",
                            value = formatDuration(tunnel.startedAtMillis, nowMillis),
                            modifier = Modifier.weight(1f),
                        )
                        StatTile(
                            label = "Unduh",
                            value = formatBytes(tunnel.rxBytes),
                            modifier = Modifier.weight(1f),
                        )
                        StatTile(
                            label = "Unggah",
                            value = formatBytes(tunnel.bytes),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            Spacer(Modifier.height(22.dp))
            TransportSection(
                protocol = protocol,
                activeProtocol = activeProtocol,
                connected = connected || reconnecting,
                enabled = !connecting || reconnecting,
                onChooseProtocol = onChooseProtocol,
            )

            Spacer(Modifier.height(18.dp))
            RouteCard(
                identity = identity,
                protocol = if (connected || reconnecting) activeProtocol else protocol,
                probe = probe,
            )

            Spacer(Modifier.height(20.dp))
        }
        HomeAction(
            tunnel = tunnel,
            protocol = protocol,
            probe = probe,
            connected = connected,
            connecting = connecting,
            reconnecting = reconnecting,
            error = error,
            testMode = testMode,
            needsRegister = needsRegister,
            registering = registering,
            onStart = onStart,
            onStop = onStop,
            onAskDisconnect = onAskDisconnect,
            onRegister = onRegister,
            onProbe = onProbe,
            onChooseProtocol = onChooseProtocol,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        Spacer(Modifier.height(14.dp))
    }
}

@Composable
private fun ErrorNotice(tunnel: TunnelState) {
    val colors = MaterialTheme.colorScheme
    Surface(
        color = colors.errorContainer,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = colors.onErrorContainer,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    if (tunnel.suggestMasque) "Tidak ada balasan UDP" else "Koneksi gagal",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.onErrorContainer,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    tunnel.error ?: "Terjadi kesalahan saat menyambung.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onErrorContainer.copy(alpha = 0.86f),
                )
            }
        }
    }
}

@Composable
private fun StatTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 11.dp)) {
            Text(
                label.uppercase(Locale.US),
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.9.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                value,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TransportSection(
    protocol: VpnProtocol,
    activeProtocol: VpnProtocol,
    connected: Boolean,
    enabled: Boolean,
    onChooseProtocol: (VpnProtocol) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "TRANSPORT",
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.3.sp),
                color = colors.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(8.dp))
        ProtocolSegmented(
            selected = protocol,
            enabled = enabled,
            onSelect = onChooseProtocol,
        )
        Spacer(Modifier.height(7.dp))
        Text(
            when {
                connected && activeProtocol != protocol ->
                    "Berlaku pada koneksi berikutnya."
                connected -> "Sesi aktif memakai ${activeProtocol.label}."
                else -> "Pilihan dipakai saat menyambung."
            },
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun RouteCard(
    identity: WarpIdentity?,
    protocol: VpnProtocol,
    probe: ProbeState,
) {
    val colors = MaterialTheme.colorScheme
    val endpoint = endpointFor(identity, protocol)
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = colors.surfaceContainerLowest,
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "RUTE",
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.3.sp),
                    color = colors.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                TransportChip(protocol)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                endpoint ?: "Belum tersedia",
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = (-0.2).sp,
                ),
                color = if (endpoint == null) colors.onSurfaceVariant else colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                routeNote(protocol),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            probeLine(probe)?.let { (text, color) ->
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(6.dp)
                            .background(color, CircleShape),
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun TransportChip(protocol: VpnProtocol) {
    val colors = MaterialTheme.colorScheme
    val container = if (protocol == VpnProtocol.MASQUE) {
        colors.tertiaryContainer
    } else {
        colors.primaryContainer
    }
    val content = if (protocol == VpnProtocol.MASQUE) {
        colors.onTertiaryContainer
    } else {
        colors.onPrimaryContainer
    }
    Surface(color = container, shape = CircleShape) {
        Text(
            protocol.label.uppercase(Locale.US),
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.8.sp),
            color = content,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun ConnectingWave(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "connectingWave")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1_800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "phase",
    )
    val color = MaterialTheme.colorScheme.primary
    val strokeWidth = with(LocalDensity.current) { 2.5.dp.toPx() }
    Canvas(modifier = modifier) {
        val amplitude = 2.4.dp.toPx()
        val period = 26.dp.toPx()
        val centerY = size.height / 2f
        val shift = phase * period
        val path = Path()
        var x = -period + shift
        path.moveTo(x, centerY)
        while (x < size.width + period) {
            path.quadraticTo(x + period / 4f, centerY - amplitude, x + period / 2f, centerY)
            path.quadraticTo(x + period * 3f / 4f, centerY + amplitude, x + period, centerY)
            x += period
        }
        drawPath(path, color, style = Stroke(width = strokeWidth, cap = StrokeCap.Round))
    }
}

@Composable
private fun StaticWave(active: Boolean, modifier: Modifier = Modifier) {
    val color = if (active) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val strokeWidth = with(LocalDensity.current) { 2.5.dp.toPx() }
    Canvas(modifier = modifier) {
        val amplitude = 2.4.dp.toPx()
        val period = 26.dp.toPx()
        val centerY = size.height / 2f
        val path = Path().apply {
            var x = -period
            moveTo(x, centerY)
            while (x < size.width + period) {
                quadraticTo(x + period / 4f, centerY - amplitude, x + period / 2f, centerY)
                quadraticTo(x + period * 3f / 4f, centerY + amplitude, x + period, centerY)
                x += period
            }
        }
        drawPath(path, color, style = Stroke(width = strokeWidth, cap = StrokeCap.Round))
    }
}

@Composable
private fun HomeAction(
    tunnel: TunnelState,
    protocol: VpnProtocol,
    probe: ProbeState,
    connected: Boolean,
    connecting: Boolean,
    reconnecting: Boolean,
    error: Boolean,
    testMode: Boolean,
    needsRegister: Boolean,
    registering: Boolean,
    onStart: (VpnProtocol) -> Unit,
    onStop: () -> Unit,
    onAskDisconnect: () -> Unit,
    onRegister: () -> Unit,
    onProbe: () -> Unit,
    onChooseProtocol: (VpnProtocol) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val label: String
    val action: () -> Unit
    val enabled: Boolean
    val showLoading: Boolean
    val icon = when {
        needsRegister || registering -> Icons.Outlined.Shield
        error && tunnel.suggestMasque -> Icons.Outlined.Bolt
        else -> Icons.Outlined.PowerSettingsNew
    }
    when {
        registering -> {
            label = "Mendaftarkan…"
            action = {}
            enabled = false
            showLoading = true
        }
        needsRegister -> {
            label = "Daftarkan WARP"
            action = onRegister
            enabled = true
            showLoading = false
        }
        reconnecting -> {
            label = "Hentikan"
            action = onStop
            enabled = true
            showLoading = false
        }
        connecting -> {
            label = "Menyambungkan…"
            action = {}
            enabled = false
            showLoading = true
        }
        connected || testMode -> {
            label = "Putuskan sesi"
            action = onAskDisconnect
            enabled = true
            showLoading = false
        }
        error && tunnel.suggestMasque -> {
            label = "Coba MASQUE"
            action = { onStart(VpnProtocol.MASQUE) }
            enabled = true
            showLoading = false
        }
        error -> {
            label = "Coba lagi"
            action = { onStart(protocol) }
            enabled = true
            showLoading = false
        }
        else -> {
            label = "Sambungkan"
            action = { onStart(protocol) }
            enabled = true
            showLoading = false
        }
    }
    val secondary: Pair<String, () -> Unit>? = when {
        error && protocol == VpnProtocol.MASQUE && !tunnel.suggestMasque ->
            "Pakai WireGuard" to { onStart(VpnProtocol.WIREGUARD) }
        error && tunnel.suggestWireGuard ->
            "Coba WireGuard" to { onStart(VpnProtocol.WIREGUARD) }
        error && tunnel.suggestMasque ->
            "Coba lagi" to { onStart(protocol) }
        connected || testMode ->
            probeLabel(probe) to onProbe
        reconnecting && tunnel.suggestMasque ->
            "Pakai MASQUE" to { onChooseProtocol(VpnProtocol.MASQUE) }
        reconnecting && tunnel.suggestWireGuard ->
            "Pakai WireGuard" to { onChooseProtocol(VpnProtocol.WIREGUARD) }
        else -> null
    }

    Column(modifier = modifier) {
        PrimaryPill(
            label = label,
            icon = icon,
            onClick = action,
            enabled = enabled,
            loading = showLoading,
        )
        if (secondary != null) {
            TextButton(
                onClick = secondary.second,
                modifier = Modifier.fillMaxWidth().height(40.dp),
            ) {
                Text(
                    secondary.first,
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.primary,
                )
            }
        }
    }
}

@Composable
private fun probeLine(probe: ProbeState): Pair<String, Color>? {
    val colors = MaterialTheme.colorScheme
    return when (probe.status) {
        ProbeStatus.IDLE -> null
        ProbeStatus.RUNNING -> "Menguji rute…" to colors.outline
        ProbeStatus.SUCCESS -> {
            val target = probe.target?.let { " · $it" }.orEmpty()
            "Latensi ${probe.latencyMs} ms$target" to colors.primary
        }
        ProbeStatus.FAILURE ->
            (probe.message ?: "Uji rute gagal.") to colors.error
    }
}

private fun probeLabel(probe: ProbeState): String = when (probe.status) {
    ProbeStatus.RUNNING -> "Menguji…"
    ProbeStatus.SUCCESS -> "Uji ulang · ${probe.latencyMs} ms"
    ProbeStatus.FAILURE -> "Uji ulang"
    ProbeStatus.IDLE -> "Uji rute"
}

private fun endpointFor(identity: WarpIdentity?, protocol: VpnProtocol): String? {
    if (identity == null) return null
    return when (protocol) {
        VpnProtocol.MASQUE -> identity.masqueEndpointHost
            .takeIf { it.isNotBlank() }
            ?.let { "$it:${identity.effectiveMasquePort}" }
        VpnProtocol.WIREGUARD -> identity.endpointHost
            .takeIf { it.isNotBlank() }
            ?.let { "$it:${identity.effectiveEndpointPort}" }
    }
}

private fun routeNote(protocol: VpnProtocol): String = when (protocol) {
    VpnProtocol.MASQUE -> "UDP 443 · QUIC · Cloudflare"
    VpnProtocol.WIREGUARD -> "UDP 2408 · 500 · 1701 · 4500"
}

private fun retryLead(tunnel: TunnelState, nowMillis: Long): String {
    val seconds = tunnel.nextRetryAtMillis
        ?.let { ((it - nowMillis) / 1000L).coerceAtLeast(0L) }
    return if (seconds != null && seconds > 0L) {
        "Jaringan bermasalah. Mencoba lagi dalam ${seconds}s."
    } else {
        "Jaringan bermasalah. Mencoba lagi sekarang."
    }
}


