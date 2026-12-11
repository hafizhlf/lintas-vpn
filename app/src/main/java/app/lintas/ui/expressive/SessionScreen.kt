@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package app.lintas.ui.expressive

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.lintas.core.NativeCore
import app.lintas.vpn.TunnelState
import app.lintas.vpn.TunnelStatus
import app.lintas.vpn.TunnelTransport
import app.lintas.vpn.VpnProtocol

@Composable
internal fun SessionScreen(
    tunnel: TunnelState,
    protocol: VpnProtocol,
    speed: Long,
    nowMillis: Long,
    warpAddress: String?,
    modifier: Modifier = Modifier,
) {
    val connected = tunnel.status == TunnelStatus.CONNECTED
    val connecting = tunnel.status == TunnelStatus.CONNECTING
    val reconnecting = connecting && tunnel.reconnecting
    val holding = reconnecting && tunnel.holding
    val error = tunnel.status == TunnelStatus.ERROR
    val testMode = connected && tunnel.transport == TunnelTransport.SPIKE
    val visibleProtocol = sessionProtocolOf(tunnel) ?: protocol
    val transport = transportLabel(if (connected) tunnel.transport else null)
    val colors = MaterialTheme.colorScheme
    val duration = if (connected) formatDuration(tunnel.startedAtMillis, nowMillis) else "—"
    val statusLabel = when {
        holding -> "Menahan rute"
        reconnecting -> "Menyambung ulang"
        connecting -> "Menyiapkan"
        connected -> if (testMode) "Mode uji" else "Aktif"
        error -> "Gagal"
        else -> "Belum ada sesi"
    }
    val statusTone = when {
        connected && !testMode -> StatusTone.Positive
        connecting || error -> StatusTone.Attention
        else -> StatusTone.Neutral
    }
    val note = when {
        holding && tunnel.waitingForNetwork ->
            "Jaringan hilang. Trafik ditahan sampai jaringan kembali."
        holding -> "Jaringan bermasalah. Lintas menyambung ulang rute."
        reconnecting -> "Jaringan berubah. Lintas menyiapkan rute baru."
        connecting -> "Tunnel sedang disiapkan."
        connected ->
            "Berangkat ${formatClock(tunnel.startedAtMillis)} dari perangkat ini. " +
                "Trafik keluar lewat Cloudflare ${visibleProtocol.label}."
        error -> tunnel.error ?: "Sesi terputus. Sambungkan lagi dari Beranda."
        else -> "Belum ada sesi aktif. Sambungkan dari Beranda untuk mulai mencatat."
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
    ) {
        Spacer(Modifier.height(14.dp))
        ScreenHead(
            kicker = "SESI",
            title = "Sesi",
            subtitle = "Pemakaian dan pemeriksaan koneksi.",
        )
        Spacer(Modifier.height(20.dp))

        Surface(
            shape = RoundedCornerShape(24.dp),
            color = if (connected) colors.surfaceContainerLow else colors.surfaceContainerLowest,
            border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusChip(statusLabel, statusTone)
                    Spacer(Modifier.weight(1f))
                    Text(
                        todayLabel(),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    duration,
                    style = MaterialTheme.typography.displaySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = (-1.2).sp,
                    ),
                    color = if (connected) colors.onSurface else colors.onSurfaceVariant,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "Durasi sesi",
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp),
                    color = colors.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SessionTile("Unduh", if (connected) formatBytes(tunnel.rxBytes) else "—", Modifier.weight(1f))
                SessionTile("Unggah", if (connected) formatBytes(tunnel.bytes) else "—", Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SessionTile("Kecepatan", if (connected) formatSpeed(speed) else "—", Modifier.weight(1f))
                SessionTile("Paket", if (connected) tunnel.packets.toString() else "—", Modifier.weight(1f))
            }
        }

        SectionLabel("Pemeriksaan")
        SurfaceCard {
            CheckRow(
                ok = connected,
                title = "TUN interface",
                subtitle = when {
                    connected && warpAddress != null -> "$warpAddress · full tunnel"
                    else -> "Belum dibuat"
                },
                value = if (connected) "Aktif" else "—",
            )
            HorizontalDivider(color = colors.outlineVariant)
            CheckRow(
                ok = NativeCore.isAvailable(),
                title = "Core Rust",
                subtitle = if (NativeCore.isAvailable()) {
                    "liblintas_core.so termuat"
                } else {
                    "Library belum tersedia"
                },
                value = if (NativeCore.isAvailable()) "Siap" else "Gagal",
            )
            HorizontalDivider(color = colors.outlineVariant)
            CheckRow(
                ok = connected,
                title = if (connected) transport else protocol.label,
                subtitle = "Transport tunnel",
                value = if (connected) "Aktif" else "—",
            )
        }
        Text(
            "Data dihitung sejak sesi dimulai dan tidak memuat kunci WARP atau lisensi.",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(top = 10.dp, start = 2.dp, end = 2.dp),
        )
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SessionTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = colors.surfaceContainerLow,
        modifier = modifier,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 11.dp)) {
            Text(
                label.uppercase(),
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.9.sp),
                color = colors.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                value,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
                color = colors.onSurface,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun CheckRow(
    ok: Boolean,
    title: String,
    subtitle: String,
    value: String,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(7.dp)
                .background(if (ok) colors.primary else colors.outlineVariant, CircleShape),
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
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
            value,
            style = MaterialTheme.typography.labelMedium,
            color = if (ok) colors.primary else colors.onSurfaceVariant,
        )
    }
}
