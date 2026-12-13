@file:OptIn(ExperimentalMaterial3Api::class)

package app.lintas.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.lintas.ui.expressive.StatusChip
import app.lintas.ui.expressive.StatusTone
import app.lintas.update.UpdateState
import app.lintas.update.UpdateStatus

internal fun updateSubtitle(state: UpdateState): String {
    val updated = state.justUpdatedTo
    if (
        updated != null &&
        (state.status == UpdateStatus.IDLE || state.status == UpdateStatus.UP_TO_DATE)
    ) {
        return "Diperbarui ke $updated"
    }
    return when (state.status) {
        UpdateStatus.IDLE -> "Belum diperiksa"
        UpdateStatus.CHECKING -> "Memeriksa..."
        UpdateStatus.UP_TO_DATE -> "Versi ${state.currentVersion} adalah yang terbaru"
        UpdateStatus.AVAILABLE -> "Versi ${state.release?.versionName ?: "baru"} tersedia"
        UpdateStatus.ERROR -> "Gagal: ${state.error ?: "tidak diketahui"}"
    }
}

/** Primary action on the update sheet, one label per state. */
internal fun updateAction(state: UpdateState): String = when (state.status) {
    UpdateStatus.IDLE -> "Cek pembaruan"
    UpdateStatus.CHECKING -> "Memeriksa…"
    UpdateStatus.UP_TO_DATE -> "Cek lagi"
    UpdateStatus.AVAILABLE -> "Buka halaman rilis"
    UpdateStatus.ERROR -> "Coba lagi"
}

private fun statusChip(state: UpdateState): Pair<String, StatusTone> = when (state.status) {
    UpdateStatus.IDLE -> "Belum diperiksa" to StatusTone.Neutral
    UpdateStatus.CHECKING -> "Memeriksa" to StatusTone.Attention
    UpdateStatus.UP_TO_DATE -> "Terbaru" to StatusTone.Positive
    UpdateStatus.AVAILABLE -> "Tersedia" to StatusTone.Attention
    UpdateStatus.ERROR -> "Gagal" to StatusTone.Error
}

/**
 * Update checking as a bottom sheet, the same shape as the license-key sheet.
 *
 * It was a dialog. A sheet keeps the settings page behind it and gives the
 * release notes a scrollable window instead of eight truncated lines.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UpdateSheet(
    state: UpdateState,
    onCheck: () -> Unit,
    onOpenRelease: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val colors = MaterialTheme.colorScheme
    val (chip, tone) = statusChip(state)
    val checking = state.status == UpdateStatus.CHECKING
    val release = state.release
    val body = when (state.status) {
        UpdateStatus.IDLE ->
            "Pemeriksaan otomatis berjalan sekali sehari. Periksa sekarang untuk rilis terbaru."
        UpdateStatus.CHECKING -> "Menghubungi GitHub untuk rilis terbaru."
        UpdateStatus.UP_TO_DATE ->
            "Lintas ${state.currentVersion} adalah rilis terbaru. Tidak ada yang perlu dipasang."
        UpdateStatus.AVAILABLE ->
            "Rilis yang lebih baru tersedia. Unduh dan pasang manual dari halaman rilis."
        UpdateStatus.ERROR -> state.error ?: "Tidak bisa memeriksa pembaruan. Coba lagi."
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 20.dp),
        ) {
            Text(
                "Pembaruan",
                style = MaterialTheme.typography.headlineSmall,
                color = colors.onSurface,
            )
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusChip(chip, tone)
                Spacer(Modifier.weight(1f))
                Text(
                    "Lintas ${state.currentVersion}",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                body,
                style = MaterialTheme.typography.bodyMedium,
                color = if (state.status == UpdateStatus.ERROR) colors.error else colors.onSurfaceVariant,
            )
            if (checking) {
                Spacer(Modifier.height(12.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (state.status == UpdateStatus.AVAILABLE && release != null) {
                Spacer(Modifier.height(16.dp))
                Text(
                    "CATATAN RILIS",
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.2.sp),
                    color = colors.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                Surface(
                    color = colors.surfaceContainer,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(14.dp),
                    ) {
                        Text(
                            "Versi ${release.versionName}",
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.onSurface,
                        )
                        if (release.notes.isBlank()) {
                            Text(
                                "Rilis ini tidak menyertakan catatan.",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        } else {
                            ReleaseNotes(release.notes)
                        }
                    }
                }
            }

            Spacer(Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f).height(48.dp),
                ) {
                    Text("Tutup")
                }
                Button(
                    onClick = {
                        val url = release?.pageUrl
                        if (state.status == UpdateStatus.AVAILABLE && !url.isNullOrBlank()) {
                            onOpenRelease(url)
                        } else {
                            onCheck()
                        }
                    },
                    enabled = !checking,
                    modifier = Modifier.weight(1f).height(48.dp),
                    shape = RoundedCornerShape(999.dp),
                ) {
                    Text(updateAction(state), fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

internal sealed interface ReleaseNoteBlock {
    data class Heading(val text: String) : ReleaseNoteBlock
    data class Bullet(val text: String) : ReleaseNoteBlock
    data class Paragraph(val text: String) : ReleaseNoteBlock
    data class Code(val text: String) : ReleaseNoteBlock
}

private val NUMBERED_ITEM = Regex("^\\d+[.)]\\s+")

/**
 * Turns a GitHub release body into the handful of blocks the sheet can draw.
 *
 * The app has no Markdown renderer and the release body is the only Markdown
 * it ever shows, so headings, bullets, and fenced blocks are enough. Anything
 * else stays a paragraph rather than disappearing.
 */
internal fun releaseNoteBlocks(notes: String): List<ReleaseNoteBlock> {
    val blocks = mutableListOf<ReleaseNoteBlock>()
    val code = StringBuilder()
    var inCode = false

    fun flushCode() {
        val text = code.toString().trim()
        if (text.isNotEmpty()) blocks += ReleaseNoteBlock.Code(text)
        code.clear()
    }

    notes.lineSequence().forEach { raw ->
        val line = raw.trimEnd()
        if (line.trimStart().startsWith("```")) {
            if (inCode) flushCode()
            inCode = !inCode
            return@forEach
        }
        if (inCode) {
            if (code.isNotEmpty()) code.append('\n')
            code.append(line)
            return@forEach
        }
        when {
            line.isBlank() -> Unit
            line.startsWith("## ") ->
                blocks += ReleaseNoteBlock.Heading(line.removePrefix("## ").trim())
            line.startsWith("# ") ->
                blocks += ReleaseNoteBlock.Heading(line.removePrefix("# ").trim())
            line.startsWith("- ") ->
                blocks += ReleaseNoteBlock.Bullet(line.removePrefix("- ").trim())
            line.startsWith("* ") ->
                blocks += ReleaseNoteBlock.Bullet(line.removePrefix("* ").trim())
            NUMBERED_ITEM.containsMatchIn(line) ->
                blocks += ReleaseNoteBlock.Bullet(line.replaceFirst(NUMBERED_ITEM, "").trim())
            line.startsWith("> ") ->
                blocks += ReleaseNoteBlock.Paragraph(line.removePrefix("> ").trim())
            else -> blocks += ReleaseNoteBlock.Paragraph(line.trim())
        }
    }
    if (inCode) flushCode()
    return blocks
}

/** Applies the **bold** spans the release body uses; other Markdown is left as text. */
internal fun noteText(text: String): AnnotatedString = buildAnnotatedString {
    text.split("**").forEachIndexed { index, part ->
        if (part.isEmpty()) return@forEachIndexed
        withStyle(
            SpanStyle(
                fontWeight = if (index % 2 == 1) FontWeight.SemiBold else FontWeight.Normal,
            ),
        ) {
            append(part)
        }
    }
}

@Composable
private fun ReleaseNotes(notes: String) {
    Column(Modifier.padding(top = 4.dp)) {
        releaseNoteBlocks(notes).forEachIndexed { index, block ->
            when (block) {
                is ReleaseNoteBlock.Heading -> Text(
                    block.text,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = if (index == 0) 6.dp else 16.dp),
                )
                is ReleaseNoteBlock.Bullet -> Row(Modifier.padding(top = 6.dp)) {
                    Text(
                        "•",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        noteText(block.text),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is ReleaseNoteBlock.Paragraph -> Text(
                    noteText(block.text),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
                is ReleaseNoteBlock.Code -> Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) {
                    Text(
                        block.text,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
        }
    }
}
