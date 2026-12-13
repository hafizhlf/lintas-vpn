package app.lintas.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.lintas.ui.expressive.SectionLabel
import app.lintas.ui.expressive.SettingsPageHead
import app.lintas.vpn.DnsPreset
import app.lintas.vpn.DnsResolver

/**
 * Full page for the resolver handed to Android inside the tunnel.
 *
 * The summary card, described presets, and address editor are the three
 * decisions the page asks for, in that order. [onSave] receives the chosen set.
 */
@Composable
internal fun DnsResolverScreen(
    current: String,
    privateDnsStrict: Boolean,
    onSave: (String) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)

    var text by remember(current) { mutableStateOf(current) }
    val addresses = DnsResolver.parse(text)
    val valid = addresses.isNotEmpty()
    val selected = DnsResolver.label(text)
    val custom = selected == null
    val colors = MaterialTheme.colorScheme

    Box(modifier = Modifier.fillMaxSize().background(colors.background)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            SettingsPageHead(
                section = "DNS",
                title = "DNS",
                subtitle = "Resolver untuk tunnel.",
                onBack = onBack,
                action = if (DnsResolver.isDefault(text)) {
                    null
                } else {
                    {
                        TextButton(onClick = { text = DnsResolver.defaultSettings }) {
                            Text("Pakai default")
                        }
                    }
                },
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                Spacer(Modifier.height(16.dp))
                ResolverSummary(
                    label = selected ?: "Kustom",
                    addresses = addresses,
                )

                SectionLabel("Pilih resolver", top = 22)
                DnsResolver.presets.chunked(2).forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        row.forEach { preset ->
                            ResolverTile(
                                preset = preset,
                                note = presetNote(preset.label),
                                selected = selected == preset.label,
                                onClick = { text = preset.settings() },
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(10.dp))
                }

                SectionLabel("Alamat", top = 22)
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = false,
                    minLines = 2,
                    maxLines = 4,
                    isError = !valid,
                    shape = RoundedCornerShape(18.dp),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace,
                    ),
                    placeholder = {
                        Text(
                            DnsResolver.defaultSettings,
                            fontFamily = FontFamily.Monospace,
                        )
                    },
                    trailingIcon = if (valid) {
                        {
                            Icon(
                                Icons.Outlined.Check,
                                contentDescription = null,
                                tint = colors.primary,
                            )
                        }
                    } else {
                        null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    when {
                        addresses.isEmpty() ->
                            "Alamat IPv4 atau IPv6 tidak valid. Resolver jaringan lokal " +
                                "(192.168.x.x) dikirim ke dalam tunnel dan tidak akan menjawab."
                        addresses.size == 1 ->
                            "Hanya satu alamat. Tambahkan alamat kedua sebagai cadangan."
                        else -> "${addresses.size} alamat terdaftar, dicoba berurutan."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (addresses.size >= 2) colors.onSurfaceVariant else colors.error,
                    modifier = Modifier.padding(top = 6.dp),
                )
                if (custom && valid) {
                    Text(
                        "Alamat di luar preset. Sertakan alamat secondary dan IPv6 bila ada.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }

                if (privateDnsStrict) {
                    Surface(
                        color = colors.errorContainer,
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.fillMaxWidth().padding(top = 18.dp),
                    ) {
                        Column(Modifier.padding(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Outlined.Warning,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                    tint = colors.onErrorContainer,
                                )
                                Spacer(Modifier.size(8.dp))
                                Text(
                                    "Private DNS ketat aktif",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = colors.onErrorContainer,
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Android memakai resolver itu dan mengabaikan pilihan ini " +
                                    "sampai Private DNS diubah ke Otomatis.",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onErrorContainer,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(24.dp))
            }

            HorizontalDivider(color = colors.outlineVariant)
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = {
                    onSave(DnsResolver.settings(text))
                    onBack()
                },
                enabled = valid,
                shape = CircleShape,
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                Text(
                    "Simpan",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ResolverSummary(
    label: String,
    addresses: List<String>,
) {
    val colors = MaterialTheme.colorScheme
    val valid = addresses.isNotEmpty()
    val hasIpv4 = addresses.any { !it.contains(':') }
    val hasIpv6 = addresses.any { it.contains(':') }
    val family = when {
        hasIpv4 && hasIpv6 -> "IPv4 dan IPv6"
        hasIpv6 -> "IPv6"
        else -> "IPv4"
    }

    Surface(
        shape = RoundedCornerShape(28.dp),
        color = colors.surfaceContainerLowest,
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = CircleShape,
                    color = if (valid) colors.primaryContainer else colors.errorContainer,
                ) {
                    Icon(
                        Icons.Outlined.Dns,
                        contentDescription = null,
                        tint = if (valid) colors.onPrimaryContainer else colors.onErrorContainer,
                        modifier = Modifier.padding(12.dp).size(24.dp),
                    )
                }
                Spacer(Modifier.size(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        label,
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        if (valid) {
                            "${addresses.size} alamat · $family"
                        } else {
                            "Belum ada alamat valid"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            HorizontalDivider(color = colors.outlineVariant)
            Spacer(Modifier.height(10.dp))
            Text(
                "Berlaku untuk koneksi berikutnya.",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ResolverTile(
    preset: DnsPreset,
    note: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(22.dp),
        color = if (selected) colors.primaryContainer else colors.surfaceContainerLowest,
        border = BorderStroke(1.dp, if (selected) colors.primary else colors.outlineVariant),
        modifier = modifier,
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    preset.label,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (selected) colors.onPrimaryContainer else colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.size(6.dp))
                SelectionMark(selected)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                note,
                style = MaterialTheme.typography.bodySmall,
                color = if (selected) {
                    colors.onPrimaryContainer.copy(alpha = 0.78f)
                } else {
                    colors.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun SelectionMark(selected: Boolean) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(20.dp)
            .clip(CircleShape)
            .background(if (selected) colors.primary else Color.Transparent)
            .border(
                width = 1.5.dp,
                color = if (selected) colors.primary else colors.outline,
                shape = CircleShape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                Icons.Outlined.Check,
                contentDescription = null,
                tint = colors.onPrimary,
                modifier = Modifier.size(13.dp),
            )
        }
    }
}

private fun presetNote(label: String): String = when (label) {
    "Cloudflare" -> "Cepat, tanpa penyaringan."
    "Cloudflare Family" -> "Menyaring malware dan konten dewasa."
    "AdGuard" -> "Memblokir iklan dan pelacak."
    "Quad9" -> "Memblokir domain berbahaya."
    else -> "Resolver publik."
}
