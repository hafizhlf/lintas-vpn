package app.lintas.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.lintas.ui.theme.PaperFaint
import app.lintas.ui.theme.PaperInk
import app.lintas.ui.theme.PaperLine
import app.lintas.ui.theme.PaperLight
import app.lintas.ui.theme.PaperMuted
import app.lintas.ui.theme.StampOrange
import app.lintas.vpn.DnsPreset
import app.lintas.vpn.DnsResolver

/**
 * Lets the user pick the resolvers the tunnel hands to Android. [onSave]
 * receives the chosen set, or null to go back to the default.
 *
 * A resolver is a set, not one address: Android asks the registered servers in
 * order, so the primary, the secondary, and both IPv6 addresses are filled in
 * together. One slow or dropped query then falls through to the next server
 * instead of stalling the app.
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
    // A resolver the user typed by hand has no preset; saying so avoids
    // implying the chips cover it.
    val custom = selected == null

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.border(1.dp, PaperLine, RoundedCornerShape(2.dp)),
        containerColor = PaperLight,
        title = {
            Text(
                "DNS",
                style = MaterialTheme.typography.headlineSmall.copy(fontSize = 22.sp),
                color = PaperInk,
            )
        },
        text = {
            Column {
                Text(
                    "Server DNS untuk tunnel. Tiap resolver didaftarkan dengan alamat " +
                        "primary, secondary, dan IPv6, jadi satu kueri yang gagal " +
                        "dijawab server berikutnya.",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 16.sp),
                    color = PaperMuted,
                )
                Spacer(Modifier.height(10.dp))
                DnsResolver.presets.chunked(2).forEach { row ->
                    Row(modifier = Modifier.fillMaxWidth()) {
                        row.forEach { preset ->
                            DnsPresetChip(
                                preset = preset,
                                selected = selected == preset.label,
                                onClick = { text = preset.settings() },
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.padding(horizontal = 3.dp))
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Spacer(Modifier.height(4.dp))
                BasicTextField(
                    value = text,
                    onValueChange = { text = it },
                    cursorBrush = SolidColor(StampOrange),
                    textStyle = TextStyle(fontSize = 12.sp, color = PaperInk, lineHeight = 18.sp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, if (valid) PaperLine else StampOrange, RoundedCornerShape(2.dp))
                        .padding(horizontal = 8.dp, vertical = 7.dp),
                )
                Text(
                    when {
                        addresses.isEmpty() ->
                            "Alamat IPv4 atau IPv6 tidak valid. Resolver di jaringan lokal " +
                                "(192.168.x.x) tidak bisa dipakai karena dikirim ke dalam tunnel."
                        addresses.size == 1 ->
                            "Hanya satu alamat terpakai. Tambahkan alamat kedua supaya kueri " +
                                "yang gagal dijawab server lain."
                        else -> "${addresses.size} alamat terdaftar."
                    },
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp, lineHeight = 14.sp),
                    color = if (addresses.size >= 2) PaperFaint else StampOrange,
                    modifier = Modifier.padding(top = 5.dp),
                )
                if (custom && valid) {
                    Text(
                        "Alamat di luar daftar preset. Salin alamat secondary dan IPv6 " +
                            "resolver yang Anda pakai, kalau ada.",
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp, lineHeight = 14.sp),
                        color = PaperMuted,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (privateDnsStrict) {
                    Text(
                        "Private DNS ketat sedang aktif. Android memakai resolver itu dan " +
                            "mengabaikan pilihan ini sampai Private DNS diubah ke Otomatis.",
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp, lineHeight = 14.sp),
                        color = StampOrange,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Berlaku untuk koneksi berikutnya.",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp),
                    color = PaperFaint,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(DnsResolver.settings(text)) },
                enabled = valid,
            ) {
                Text("Simpan", color = if (valid) StampOrange else PaperFaint)
            }
        },
        dismissButton = {
            Row {
                if (!DnsResolver.isDefault(current)) {
                    TextButton(onClick = { onSave(null) }) {
                        Text("Default", color = PaperMuted)
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Batal", color = PaperMuted)
                }
            }
        },
    )
}

@Composable
private fun DnsPresetChip(
    preset: DnsPreset,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Text(
        preset.label,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.5.sp),
        color = if (selected) PaperLight else PaperInk,
        modifier = modifier
            .clickable(onClick = onClick)
            .background(if (selected) StampOrange else PaperLight, RoundedCornerShape(2.dp))
            .border(1.dp, if (selected) StampOrange else PaperLine, RoundedCornerShape(2.dp))
            .padding(vertical = 6.dp, horizontal = 4.dp),
    )
}
