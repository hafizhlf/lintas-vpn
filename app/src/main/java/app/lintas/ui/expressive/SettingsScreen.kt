@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package app.lintas.ui.expressive

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.lintas.BuildConfig
import app.lintas.update.UpdateState
import app.lintas.update.UpdateStatus
import app.lintas.ui.updateSubtitle
import app.lintas.vpn.DnsResolver
import app.lintas.vpn.TunnelState
import app.lintas.vpn.TunnelStatus
import app.lintas.vpn.VpnProtocol
import app.lintas.warp.WarpState

@Composable
internal fun SettingsScreen(
    warp: WarpState,
    tunnel: TunnelState,
    protocol: VpnProtocol,
    update: UpdateState,
    splitTunnelCount: Int,
    splitTunnelActive: Boolean,
    dnsResolver: String,
    dnsCacheEnabled: Boolean,
    diagnosticsEnabled: Boolean,
    modifier: Modifier = Modifier,
    onProtocol: (VpnProtocol) -> Unit,
    onWarpRegister: () -> Unit,
    onWarpEnroll: () -> Unit,
    onOpenWarpPlus: () -> Unit,
    onShowResetWarp: () -> Unit,
    onOpenUpdate: () -> Unit,
    onOpenSplitTunnel: () -> Unit,
    onOpenDnsResolver: () -> Unit,
    onDnsCacheToggle: (Boolean) -> Unit,
    onDiagnosticsToggle: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val connected = tunnel.status == TunnelStatus.CONNECTED
    val identity = warp.identity
    val busy = warp.status == app.lintas.warp.WarpStatus.REGISTERING ||
        warp.status == app.lintas.warp.WarpStatus.ENROLLING
    val needsRegister = identity == null
    val needsMasque = identity != null && !identity.hasMasqueTransport
    val sessionProtocol = sessionProtocolOf(tunnel)
    val protocolNote = when {
        connected && sessionProtocol != null && sessionProtocol != protocol ->
            "Berlaku untuk koneksi berikutnya."
        connected -> "Sedang dipakai sesi ini."
        else -> "Dipakai untuk koneksi berikutnya."
    }
    val title = when {
        needsRegister -> "WARP belum siap"
        needsMasque -> "WARP siap untuk WireGuard"
        else -> "WARP siap"
    }
    val body = when {
        needsRegister -> "Daftarkan identitas untuk mulai menyambung."
        needsMasque -> "MASQUE belum disiapkan untuk jalur modern."
        else -> "Satu identitas untuk WireGuard dan MASQUE."
    }
    val statusLabel = when {
        busy -> "Memproses"
        identity != null -> "Aktif"
        else -> "Baru"
    }
    val statusTone = when {
        busy -> StatusTone.Attention
        identity != null -> StatusTone.Positive
        else -> StatusTone.Neutral
    }
    val actionLabel = when {
        needsRegister -> "Daftar"
        needsMasque -> "Siapkan"
        else -> null
    }
    val action = when {
        needsRegister -> onWarpRegister
        needsMasque -> onWarpEnroll
        else -> null
    }
    val updateSubtitleText = updateSubtitle(update)
    val updateBadge = when (update.status) {
        UpdateStatus.AVAILABLE -> update.release?.versionName ?: "Baru"
        UpdateStatus.CHECKING -> "…"
        UpdateStatus.ERROR -> "Ulang"
        UpdateStatus.UP_TO_DATE -> "Terbaru"
        else -> "Cek"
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
            kicker = "PENGATURAN",
            title = "Pengaturan",
            subtitle = "Identitas, transport, dan preferensi.",
        )
        Spacer(Modifier.height(20.dp))

        SurfaceCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    StatusChip(statusLabel, statusTone)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.onSurface,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        body,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(10.dp))
                if (action != null && actionLabel != null) {
                    Button(
                        onClick = action,
                        enabled = !busy,
                        shape = CircleShape,
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 16.dp,
                        ),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.primary,
                            contentColor = colors.onPrimary,
                        ),
                        modifier = Modifier.height(40.dp),
                    ) {
                        Text(
                            if (busy) "…" else actionLabel,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                } else if (identity != null) {
                    Text(
                        "Terdaftar\n${formatDate(identity.registeredAt)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(end = 2.dp),
                    )
                }
            }
            if (warp.error != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    warp.error,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.error,
                )
            }
            if (identity != null && !connected) {
                Spacer(Modifier.height(2.dp))
                TextButton(
                    onClick = onShowResetWarp,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        horizontal = 0.dp,
                        vertical = 2.dp,
                    ),
                ) {
                    Text(
                        "Reset identitas WARP",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        SurfaceCard(
            modifier = Modifier.clickable(enabled = identity != null, onClick = onOpenWarpPlus),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = CircleShape,
                    color = if (identity?.warpPlus == true) colors.secondaryContainer else colors.tertiaryContainer,
                ) {
                    Icon(
                        Icons.Outlined.Star,
                        contentDescription = null,
                        modifier = Modifier.padding(9.dp).size(18.dp),
                        tint = if (identity?.warpPlus == true) {
                            colors.onSecondaryContainer
                        } else {
                            colors.onTertiaryContainer
                        },
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (identity?.warpPlus == true) "WARP+ aktif" else "WARP+",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        when {
                            identity == null -> "Daftarkan WARP terlebih dahulu."
                            identity.warpPlus ->
                                "Argo Smart Routing aktif" +
                                    (identity.plusExpiresAt?.let { " sampai $it" } ?: "") + "."
                            else -> "Argo Smart Routing untuk rute lebih cepat."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = colors.onSurfaceVariant,
                )
            }
        }

        SectionLabel("Transport")
        SurfaceCard {
            ProtocolSegmented(
                selected = protocol,
                enabled = !busy,
                onSelect = onProtocol,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                protocolNote,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }

        SectionLabel("Preferensi")
        SurfaceCard {
            SettingRow(
                title = "Split tunnel",
                subtitle = "Aplikasi yang tidak melewati WARP.",
                onClick = onOpenSplitTunnel,
                trailing = {
                    Text(
                        when {
                            splitTunnelCount == 0 -> "Tidak ada"
                            splitTunnelCount == 1 -> "1 aplikasi"
                            else -> "$splitTunnelCount aplikasi"
                        } + if (splitTunnelActive && splitTunnelCount > 0) " · sambung ulang" else "",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                },
            )
            HorizontalDivider(color = colors.outlineVariant)
            SettingRow(
                title = "DNS",
                subtitle = "Resolver untuk tunnel.",
                onClick = onOpenDnsResolver,
                trailing = {
                    Text(
                        "${DnsResolver.label(dnsResolver) ?: "Kustom"} · " +
                            "${DnsResolver.parse(dnsResolver).size} server",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                },
            )
            HorizontalDivider(color = colors.outlineVariant)
            ToggleRow(
                title = "Cache DNS",
                subtitle = if (dnsCacheEnabled) {
                    "Nama yang sering dipakai disegarkan sebelum kedaluwarsa."
                } else {
                    "Nonaktif. Android memakai cache bawaannya."
                },
                checked = dnsCacheEnabled,
                onToggle = onDnsCacheToggle,
            )
            HorizontalDivider(color = colors.outlineVariant)
            ToggleRow(
                title = "Log diagnostik",
                subtitle = if (diagnosticsEnabled) {
                    "Aktif. Event koneksi dan error transport dicatat."
                } else {
                    "Nonaktif. Aktifkan saat perlu."
                },
                checked = diagnosticsEnabled,
                onToggle = onDiagnosticsToggle,
            )
        }

        SectionLabel("Pembaruan")
        SurfaceCard(
            modifier = Modifier.clickable(onClick = onOpenUpdate),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = CircleShape, color = colors.tertiaryContainer) {
                    Icon(
                        Icons.Outlined.Refresh,
                        contentDescription = null,
                        modifier = Modifier.padding(9.dp).size(18.dp),
                        tint = colors.onTertiaryContainer,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "Pembaruan",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        updateSubtitleText,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    updateBadge,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (update.status == UpdateStatus.AVAILABLE) colors.tertiary else colors.onSurfaceVariant,
                )
                Icon(
                    Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = colors.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(24.dp))
        Text(
            "Lintas ${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "GPL-3.0 · Rust + Kotlin",
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        )
        Spacer(Modifier.height(18.dp))
    }
}
