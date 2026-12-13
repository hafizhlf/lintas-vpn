package app.lintas.ui

import app.lintas.ui.ReleaseNoteBlock.Bullet
import app.lintas.ui.ReleaseNoteBlock.Code
import app.lintas.ui.ReleaseNoteBlock.Heading
import app.lintas.ui.ReleaseNoteBlock.Paragraph
import org.junit.Assert.assertEquals
import org.junit.Test

class ReleaseNotesTest {
    @Test fun sectionsAndBulletsBecomeBlocks() {
        val notes = """
            Rilis ini memperbaiki jalur data.

            ## Yang berubah

            - **Sesi mengikuti endpoint.** Paket terautentikasi memindahkan peer.
            - Handshake memakai cookie saat dibanjiri.

            ## Verifikasi

            - 37 tes Rust.
        """.trimIndent()

        assertEquals(
            listOf(
                Paragraph("Rilis ini memperbaiki jalur data."),
                Heading("Yang berubah"),
                Bullet("**Sesi mengikuti endpoint.** Paket terautentikasi memindahkan peer."),
                Bullet("Handshake memakai cookie saat dibanjiri."),
                Heading("Verifikasi"),
                Bullet("37 tes Rust."),
            ),
            releaseNoteBlocks(notes),
        )
    }

    @Test fun fencedBlockKeepsItsContentOnly() {
        val notes = """
            ## SHA-256

            ```text
            a6dc9ae1  lintas-1.1.3.apk
            ```
        """.trimIndent()

        assertEquals(
            listOf(
                Heading("SHA-256"),
                Code("a6dc9ae1  lintas-1.1.3.apk"),
            ),
            releaseNoteBlocks(notes),
        )
    }

    @Test fun numberedItemsBecomeBullets() {
        assertEquals(
            listOf(Bullet("Pasang APK."), Bullet("Sambungkan kembali.")),
            releaseNoteBlocks("1. Pasang APK.\n2) Sambungkan kembali."),
        )
    }

    @Test fun blockquoteStaysReadable() {
        assertEquals(
            listOf(Paragraph("**Wajib baca sebelum memperbarui.**")),
            releaseNoteBlocks("> **Wajib baca sebelum memperbarui.**"),
        )
    }

    @Test fun unclosedFenceStillKeepsItsContent() {
        assertEquals(
            listOf(Code("baris pertama\nbaris kedua")),
            releaseNoteBlocks("```\nbaris pertama\nbaris kedua"),
        )
    }
}
