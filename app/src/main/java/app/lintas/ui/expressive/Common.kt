@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package app.lintas.ui.expressive

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.AltRoute
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.lintas.vpn.DnsResolver
import app.lintas.vpn.TunnelState
import app.lintas.vpn.TunnelTransport
import app.lintas.vpn.VpnPreferences
import app.lintas.vpn.VpnProtocol
import app.lintas.warp.WarpIdentity
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private val MONTH_LABELS = listOf(
    "Jan", "Feb", "Mar", "Apr", "Mei", "Jun",
    "Jul", "Agu", "Sep", "Okt", "Nov", "Des",
)

internal enum class StatusTone { Neutral, Positive, Attention, Error }

internal val NavItems = listOf(
    "Beranda" to Icons.Outlined.Shield,
    "Rute" to Icons.AutoMirrored.Outlined.AltRoute,
    "Sesi" to Icons.Outlined.BarChart,
    "Pengaturan" to Icons.Outlined.Settings,
)

@Composable
internal fun ScreenHead(
    kicker: String,
    title: String,
    subtitle: String,
) {
    Text(
        kicker,
        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.5.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(6.dp))
    Text(
        title,
        style = MaterialTheme.typography.displaySmall,
        color = MaterialTheme.colorScheme.onBackground,
    )
    Spacer(Modifier.height(8.dp))
    Text(
        subtitle,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * Header shared by the settings sub-pages: a back arrow, the page title, and
 * one optional text action. Split tunnel established this shape; DNS and
 * Pembaruan follow it so leaving a setting always works the same way.
 */
@Composable
internal fun SettingsPageHead(
    section: String,
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    action: (@Composable () -> Unit)? = null,
) {
    Text(
        "PENGATURAN · ${section.uppercase(Locale.US)}",
        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.3.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(4.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack, modifier = Modifier.size(40.dp)) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Kembali",
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
        Spacer(Modifier.width(4.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        action?.invoke()
    }
}

@Composable
internal fun SectionLabel(text: String, top: Int = 22) {
    Text(
        text.uppercase(Locale.US),
        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.3.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = top.dp, bottom = 8.dp),
    )
}

@Composable
internal fun SurfaceCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp)) {
            content()
        }
    }
}

@Composable
internal fun StatusChip(text: String, tone: StatusTone) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (tone) {
        StatusTone.Positive -> colors.secondaryContainer to colors.onSecondaryContainer
        StatusTone.Attention -> colors.tertiaryContainer to colors.onTertiaryContainer
        StatusTone.Error -> colors.errorContainer to colors.onErrorContainer
        StatusTone.Neutral -> colors.surfaceContainerHigh to colors.onSurfaceVariant
    }
    Surface(color = container, shape = CircleShape) {
        Text(
            text.uppercase(Locale.US),
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.8.sp),
            color = content,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            maxLines = 1,
        )
    }
}

@Composable
internal fun ProtocolSegmented(
    selected: VpnProtocol,
    enabled: Boolean,
    onSelect: (VpnProtocol) -> Unit,
) {
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        VpnProtocol.entries.forEachIndexed { index, item ->
            SegmentedButton(
                selected = selected == item,
                onClick = { onSelect(item) },
                shape = SegmentedButtonDefaults.itemShape(index, VpnProtocol.entries.size),
                modifier = Modifier.weight(1f),
                enabled = enabled,
                icon = {
                    if (selected == item) {
                        Icon(
                            Icons.Outlined.Check,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                },
                label = {
                    Text(
                        item.label,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                    )
                },
            )
        }
    }
}

@Composable
internal fun PrimaryPill(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().height(56.dp),
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.primary,
            contentColor = colors.onPrimary,
            disabledContainerColor = colors.primary.copy(alpha = 0.55f),
            disabledContentColor = colors.onPrimary,
        ),
        contentPadding = PaddingValues(horizontal = 20.dp),
    ) {
        if (loading) {
            LoadingIndicator(
                modifier = Modifier.size(18.dp),
                color = colors.onPrimary,
            )
        } else {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(9.dp))
        Text(
            label,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1,
        )
    }
}

@Composable
internal fun SettingRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(10.dp))
        trailing?.invoke()
        Icon(
            Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onToggle(!checked) }
            .padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
internal fun InfoRow(
    label: String,
    value: String,
    mono: Boolean = false,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 11.dp)) {
        Text(
            label.uppercase(Locale.US),
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(3.dp))
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                fontWeight = FontWeight.Medium,
            ),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
internal fun AppNav(selected: Int, onSelect: (Int) -> Unit) {
    ShortNavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
        NavItems.forEachIndexed { index, item ->
            ShortNavigationBarItem(
                selected = selected == index,
                onClick = { onSelect(index) },
                icon = { Icon(item.second, contentDescription = null) },
                label = { Text(item.first) },
            )
        }
    }
}

@Composable
internal fun AppToast(message: String) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shadowElevation = 6.dp,
    ) {
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun rememberNow(active: Boolean): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(active) {
        if (!active) {
            now = System.currentTimeMillis()
            return@LaunchedEffect
        }
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    return now
}

@Composable
internal fun rememberDownloadSpeed(tunnel: TunnelState): Long {
    var speed by remember { mutableLongStateOf(0L) }
    var lastBytes by remember { mutableLongStateOf(tunnel.rxBytes) }
    var lastAt by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(tunnel.status, tunnel.rxBytes) {
        if (tunnel.status != app.lintas.vpn.TunnelStatus.CONNECTED) {
            speed = 0L
            lastBytes = tunnel.rxBytes
            lastAt = System.currentTimeMillis()
            return@LaunchedEffect
        }
        val timestamp = System.currentTimeMillis()
        val elapsed = timestamp - lastAt
        val delta = tunnel.rxBytes - lastBytes
        if (elapsed in 250L..5_000L && delta >= 0L) {
            speed = (delta * 1_000L) / elapsed
        }
        lastBytes = tunnel.rxBytes
        lastAt = timestamp
    }
    return speed
}

internal fun todayLabel(): String {
    val calendar = Calendar.getInstance()
    return String.format(
        Locale.US,
        "%02d %s %04d",
        calendar.get(Calendar.DAY_OF_MONTH),
        MONTH_LABELS[calendar.get(Calendar.MONTH)],
        calendar.get(Calendar.YEAR),
    )
}

internal fun formatDate(millis: Long?): String {
    if (millis == null || millis <= 0L) return "—"
    val calendar = Calendar.getInstance().apply { timeInMillis = millis }
    return String.format(
        Locale.US,
        "%02d %s %04d",
        calendar.get(Calendar.DAY_OF_MONTH),
        MONTH_LABELS[calendar.get(Calendar.MONTH)],
        calendar.get(Calendar.YEAR),
    )
}

internal fun formatClock(millis: Long?): String {
    if (millis == null || millis <= 0L) return "--:--"
    return SimpleDateFormat("HH.mm", Locale.US).format(Date(millis))
}

internal fun formatBytes(bytes: Long): String = when {
    bytes <= 0L -> "0 KB"
    bytes >= 1024L * 1024L * 1024L ->
        String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    bytes >= 1024L * 1024L ->
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L ->
        String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}

internal fun formatSpeed(bytesPerSecond: Long): String = when {
    bytesPerSecond <= 0L -> "0 KB/s"
    bytesPerSecond >= 1024L * 1024L ->
        String.format(Locale.US, "%.1f MB/s", bytesPerSecond / (1024.0 * 1024.0))
    bytesPerSecond >= 1024L ->
        String.format(Locale.US, "%.0f KB/s", bytesPerSecond / 1024.0)
    else -> "$bytesPerSecond B/s"
}

internal fun formatDuration(startedAtMillis: Long?, nowMillis: Long): String {
    if (startedAtMillis == null) return "--:--"
    val total = ((nowMillis - startedAtMillis) / 1000L).coerceAtLeast(0L)
    val hours = total / 3600L
    val minutes = (total % 3600L) / 60L
    val seconds = total % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

internal fun sessionProtocolOf(tunnel: TunnelState): VpnProtocol? = when (tunnel.transport) {
    TunnelTransport.WIREGUARD -> VpnProtocol.WIREGUARD
    TunnelTransport.MASQUE -> VpnProtocol.MASQUE
    else -> null
}

internal fun transportLabel(transport: TunnelTransport?): String = when (transport) {
    TunnelTransport.MASQUE -> "MASQUE"
    TunnelTransport.WIREGUARD -> "WireGuard"
    TunnelTransport.SPIKE -> "TUN"
    null -> "—"
}

internal fun endpointLabel(
    identity: WarpIdentity?,
    tunnel: TunnelState,
    selectedProtocol: VpnProtocol,
): String {
    val protocol = sessionProtocolOf(tunnel) ?: selectedProtocol
    return when (protocol) {
        VpnProtocol.MASQUE -> identity?.let {
            if (it.masqueEndpointHost.isNotBlank()) {
                "${it.masqueEndpointHost}:${it.effectiveMasquePort}"
            } else {
                null
            }
        }
        VpnProtocol.WIREGUARD -> identity?.let {
            if (it.endpointHost.isNotBlank()) {
                "${it.endpointHost}:${it.effectiveEndpointPort}"
            } else {
                null
            }
        }
    } ?: "Belum tersedia"
}

@Composable
internal fun privateDnsLabel(): String {
    val context = LocalContext.current
    val mode = android.provider.Settings.Global.getString(
        context.contentResolver,
        "private_dns_mode",
    )
    val host = android.provider.Settings.Global.getString(
        context.contentResolver,
        "private_dns_specifier",
    )
    return when (mode) {
        "hostname" -> host?.takeIf { it.isNotBlank() } ?: "Hostname"
        "opportunistic" -> "Otomatis"
        else -> "Nonaktif"
    }
}

@Composable
internal fun dnsDetailLabel(): String {
    val context = LocalContext.current
    val addresses = DnsResolver.parse(VpnPreferences.loadDnsResolver(context))
    return addresses.joinToString("\n")
}

@Composable
internal fun privateDnsStrictHost(): Boolean {
    val context = LocalContext.current
    val mode = android.provider.Settings.Global.getString(
        context.contentResolver,
        "private_dns_mode",
    ) ?: return false
    if (mode != "hostname") return false
    val host = android.provider.Settings.Global.getString(
        context.contentResolver,
        "private_dns_specifier",
    )
    return !host.isNullOrBlank()
}
