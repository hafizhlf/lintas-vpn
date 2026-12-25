package app.lintas.warp

import android.content.Context
import java.io.File

/**
 * Older builds wrote the MASQUE private key to cacheDir as plaintext PEM.
 * Current builds pass the credentials to native memory only; this removes any
 * file left behind by an earlier version or crash.
 */
internal fun cleanupLegacyMasqueFiles(baseDir: File) {
    listOf("masque-cert.pem", "masque-key.pem").forEach { name ->
        runCatching { File(baseDir, name).delete() }
    }
}

internal object MasqueCredentialFiles {
    fun cleanupLegacy(context: Context) {
        cleanupLegacyMasqueFiles(context.cacheDir)
    }
}
