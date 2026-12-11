package app.lintas.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.lintas.vpn.DnsResolver

/**
 * Lets the user pick the resolvers the tunnel hands to Android. [onSave]
 * receives the chosen set, or null to go back to the default.
 */
@Composable
internal fun DnsResolverDialog(
    current: String,
    privateDnsStrict: Boolean,
    onSave: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(current) }
    val addresses = DnsResolver.parse(text)
    val valid = addresses.isNotEmpty()
    val selected = DnsResolver.label(text)
    val custom = selected == null

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        title = { Text("DNS") },
        text = {
            Column {
                Text(
                    "Server DNS untuk tunnel. Tiap resolver didaftarkan dengan alamat primary, " +
                        "secondary, dan IPv6, jadi kueri yang gagal dijawab server berikutnya.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                DnsResolver.presets.chunked(2).forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        row.forEach { preset ->
                            FilterChip(
                                selected = selected == preset.label,
                                onClick = { text = preset.settings() },
                                label = {
                                    Text(
                                        preset.label,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = false,
                    minLines = 2,
                    maxLines = 3,
                    isError = !valid,
                    shape = RoundedCornerShape(16.dp),
                    textStyle = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    when {
                        addresses.isEmpty() ->
                            "Alamat IPv4 atau IPv6 tidak valid. Resolver jaringan lokal " +
                                "(192.168.x.x) tidak bisa dipakai karena dikirim ke dalam tunnel."
                        addresses.size == 1 ->
                            "Hanya satu alamat terpakai. Tambahkan alamat kedua supaya kueri " +
                                "yang gagal dijawab server lain."
                        else -> "${addresses.size} alamat terdaftar."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (addresses.size >= 2) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    modifier = Modifier.padding(top = 6.dp),
                )
                if (custom && valid) {
                    Text(
                        "Alamat di luar daftar preset. Salin alamat secondary dan IPv6 " +
                            "resolver yang Anda pakai, kalau ada.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (privateDnsStrict) {
                    Text(
                        "Private DNS ketat sedang aktif. Android memakai resolver itu dan " +
                            "mengabaikan pilihan ini sampai Private DNS diubah ke Otomatis.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Berlaku untuk koneksi berikutnya.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(DnsResolver.settings(text)) },
                enabled = valid,
            ) { Text("Simpan") }
        },
        dismissButton = {
            Row {
                if (!DnsResolver.isDefault(current)) {
                    TextButton(onClick = { onSave(null) }) { Text("Default") }
                }
                TextButton(onClick = onDismiss) { Text("Batal") }
            }
        },
    )
}
