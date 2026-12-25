package app.lintas.warp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MasqueCredentialFilesTest {
    @Test fun removesLegacyPlaintextKeyAndCertificateOnly() {
        val dir = Files.createTempDirectory("lintas-masque").toFile()
        try {
            val cert = File(dir, "masque-cert.pem").apply { writeText("cert") }
            val key = File(dir, "masque-key.pem").apply { writeText("key") }
            val other = File(dir, "keep.txt").apply { writeText("keep") }

            cleanupLegacyMasqueFiles(dir)

            assertFalse(cert.exists())
            assertFalse(key.exists())
            assertTrue(other.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
