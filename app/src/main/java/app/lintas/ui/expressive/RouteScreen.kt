@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package app.lintas.ui.expressive

import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.lintas.vpn.ProbeState
import app.lintas.vpn.ProbeStatus
import app.lintas.vpn.TunnelState
import app.lintas.vpn.TunnelStatus
import app.lintas.vpn.TunnelTransport
import app.lintas.vpn.VpnProtocol
import app.lintas.warp.WarpState

@Composable
internal fun RouteScreen(
    tunnel: TunnelState,
    protocol: VpnProtocol,
    warp: WarpState,
    probe: ProbeState,
    modifier: Modifier = Modifier,
    onProbe: () -> Unit,
) {
    val connected = tunnel.status == TunnelStatus.CONNECTED
    val connecting = tunnel.status == TunnelStatus.CONNECTING
    val reconnecting = connecting && tunnel.reconnecting
    val error = tunnel.status == TunnelStatus.ERROR
    val testMode = connected && tunnel.transport == TunnelTransport.SPIKE
    val identity = warp.identity
    val visibleProtocol = sessionProtocolOf(tunnel) ?: protocol
    val endpoint = endpointLabel(identity, tunnel, protocol)
    val warpAddress = identity?.ipv4?.substringBefore('/') ?: "Belum tersedia"
    val netStatus = when {
        reconnecting -> "Menyambung ulang"
        connecting -> "Menyiapkan"
        testMode -> "Mode uji"
        connected -> "Aman"
        error -> "Gangguan"
        else -> "Belum aktif"
    }
    val netTone = when {
        connected && !testMode -> StatusTone.Positive
        connecting || error -> StatusTone.Attention
        else -> StatusTone.Neutral
    }
    val colors = MaterialTheme.colorScheme

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
    ) {
        Spacer(Modifier.height(14.dp))
        ScreenHead(
            kicker = "RUTE",
            title = "Rute",
            subtitle = "Jalur yang dipakai Lintas saat ini.",
        )
        Spacer(Modifier.height(20.dp))

        SurfaceCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusChip(netStatus, netTone)
                Spacer(Modifier.weight(1f))
                Text(
                    transportLabel(if (connected) tunnel.transport else null),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(18.dp))
            RouteStop(
                title = "Perangkat ini",
                subtitle = "Anda",
                meta = "WARP",
                active = true,
                last = false,
            )
            RouteStop(
                title = "Cloudflare",
                subtitle = "Gerbang terdekat",
                meta = if (connected) visibleProtocol.label else "—",
                active = connected,
                last = false,
            )
            RouteStop(
                title = "Internet",
                subtitle = if (testMode) "Belum dialihkan" else "Keluar lewat WARP",
                meta = netStatus,
                active = connected && !testMode,
                last = true,
            )
            Spacer(Modifier.height(16.dp))
            HorizontalDivider(color = colors.outlineVariant)
            Spacer(Modifier.height(12.dp))
            Text(
                "Cloudflare memilih gerbang terdekat dari lokasi dan kondisi jaringan.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }

        SectionLabel("Detail koneksi")
        SurfaceCard {
            InfoRow("Transport", transportLabel(if (connected) tunnel.transport else null))
            HorizontalDivider(color = colors.outlineVariant)
            InfoRow("Endpoint", endpoint, mono = true)
            HorizontalDivider(color = colors.outlineVariant)
            InfoRow("Alamat WARP", warpAddress, mono = true)
        }

        SectionLabel("DNS")
        SurfaceCard {
            InfoRow("Resolver tunnel", dnsDetailLabel(), mono = true)
            HorizontalDivider(color = colors.outlineVariant)
            InfoRow("Private DNS", privateDnsLabel())
        }
        Text(
            "Saat Private DNS aktif dengan mode hostname, Android memakai resolver itu lewat tunnel. " +
                "Bila resolver tidak terjangkau, nama domain gagal walau tunnel tetap aktif.",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(top = 10.dp, start = 2.dp, end = 2.dp),
        )

        Spacer(Modifier.height(22.dp))
        PrimaryPill(
            label = when {
                !connected -> "Sambungkan dulu"
                probe.status == ProbeStatus.RUNNING -> "Menguji…"
                probe.status == ProbeStatus.SUCCESS -> "Uji ulang"
                else -> "Uji rute"
            },
            icon = Icons.Outlined.Speed,
            onClick = onProbe,
            enabled = connected && probe.status != ProbeStatus.RUNNING,
            loading = probe.status == ProbeStatus.RUNNING,
        )
        RouteProbeFeedback(probe)
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun RouteStop(
    title: String,
    subtitle: String,
    meta: String,
    active: Boolean,
    last: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth()) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.width(18.dp),
        ) {
            Box(
                modifier = Modifier
                    .padding(top = 4.dp)
                    .size(9.dp)
                    .background(
                        if (active) colors.primary else colors.outlineVariant,
                        CircleShape,
                    ),
            )
            if (!last) {
                Box(
                    modifier = Modifier
                        .width(1.5.dp)
                        .height(34.dp)
                        .background(
                            if (active) colors.primary.copy(alpha = 0.35f) else colors.outlineVariant,
                        ),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(bottom = if (last) 0.dp else 18.dp),
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = colors.onSurface,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        Text(
            meta,
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.4.sp),
            color = if (active) colors.primary else colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun RouteProbeFeedback(probe: ProbeState) {
    val colors = MaterialTheme.colorScheme
    val text: String
    val color: androidx.compose.ui.graphics.Color
    when (probe.status) {
        ProbeStatus.IDLE -> return
        ProbeStatus.RUNNING -> {
            text = "Menguji resolver tunnel…"
            color = colors.onSurfaceVariant
        }
        ProbeStatus.SUCCESS -> {
            val target = probe.target?.let { " · $it" }.orEmpty()
            text = "Latensi ${probe.latencyMs} ms$target"
            color = colors.primary
        }
        ProbeStatus.FAILURE -> {
            text = probe.message ?: "Uji rute gagal."
            color = colors.error
        }
    }
    Row(
        modifier = Modifier.padding(top = 10.dp, start = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).background(color, CircleShape))
        Spacer(Modifier.width(7.dp))
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
    }
}
