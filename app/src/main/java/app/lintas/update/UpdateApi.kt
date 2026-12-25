package app.lintas.update

import android.content.Context
import android.net.Network
import app.lintas.net.resolveOnUnderlying
import app.lintas.vpn.DiagnosticLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

data class LatestRelease(
    val version: ParsedVersion,
    val info: ReleaseInfo,
)

sealed interface ReleaseParseResult {
    data class Newer(val release: LatestRelease) : ReleaseParseResult
    data class UpToDate(val versionName: String) : ReleaseParseResult
    data class Invalid(val message: String) : ReleaseParseResult
}

internal data class RateLimitInfo(val resetAtEpochSeconds: Long?)

internal fun rateLimitInfo(
    code: Int,
    remaining: String?,
    retryAfter: String?,
    resetAt: String?,
    nowEpochSeconds: Long,
): RateLimitInfo? {
    val limited = code == 429 ||
        (code == 403 && remaining == "0") ||
        (code == 403 && !retryAfter.isNullOrBlank())
    if (!limited) return null
    val reset = retryAfter
        ?.trim()
        ?.toLongOrNull()
        ?.let { nowEpochSeconds + it }
        ?: resetAt?.trim()?.toLongOrNull()
    return RateLimitInfo(reset)
}

sealed class UpdateException(message: String) : Exception(message) {
    data object NotFound : UpdateException("Belum ada rilis publik.")
    data class RateLimited(val resetAtEpochSeconds: Long?) :
        UpdateException("Batas pemeriksaan GitHub tercapai.")

    data class Http(val code: Int) : UpdateException("GitHub mengembalikan HTTP $code.")
    data class Network(override val message: String) : UpdateException(message)
}

object UpdateApi {
    private const val REPO = "hafizhlf/lintas-vpn"
    const val RELEASE_URL = "https://api.github.com/repos/$REPO/releases/latest"

    private const val CONNECT_TIMEOUT_SECONDS = 15L
    private const val READ_TIMEOUT_SECONDS = 30L

    private fun client(network: Network): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .socketFactory(UpdateNetwork.socketFactory(network))
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    resolveOnUnderlying(network) { active -> active.getAllByName(hostname).toList() }
            })
            .build()

    fun releasePageUrl(tag: String): String =
        "https://github.com/$REPO/releases/tag/$tag"

    internal fun parseRelease(json: String, currentVersion: String): ReleaseParseResult {
        val root = runCatching { JSONObject(json) }.getOrElse {
            return ReleaseParseResult.Invalid("Respons GitHub tidak valid.")
        }
        if (root.optBoolean("draft", false) || root.optBoolean("prerelease", false)) {
            return ReleaseParseResult.Invalid("Rilis terbaru bukan rilis stabil.")
        }
        val tag = root.optString("tag_name")
        val version = parseVersionTag(tag)
            ?: return ReleaseParseResult.Invalid("Format versi rilis tidak dikenal.")
        if (!isNewerVersion(tag, currentVersion)) {
            return ReleaseParseResult.UpToDate(version.toString())
        }
        return ReleaseParseResult.Newer(
            LatestRelease(
                version = version,
                info = ReleaseInfo(
                    versionName = version.toString(),
                    notes = root.optString("body").takeUnless { it == "null" }.orEmpty(),
                    pageUrl = releasePageUrl(tag),
                ),
            ),
        )
    }

    suspend fun fetchLatest(
        context: Context,
        currentVersion: String,
    ): ReleaseParseResult = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Lintas/$currentVersion (Android)")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .build()
        // Leave on the underlying network, never through the tunnel: GitHub
        // rate limits anonymous requests per source IP and WARP egress is
        // shared, so a check through the tunnel can be refused with 429 while
        // this device sent one request.
        val network = runCatching { UpdateNetwork.underlying(context) }.getOrNull()
        DiagnosticLog.log("UPDATE", "check via ${network?.toString() ?: "none"}")
        if (network == null) {
            throw UpdateException.Network("Tidak ada koneksi internet di luar VPN.")
        }
        try {
            client(network).newCall(request).execute().use { response ->
                val rateLimit = rateLimitInfo(
                    code = response.code,
                    remaining = response.header("X-RateLimit-Remaining"),
                    retryAfter = response.header("Retry-After"),
                    resetAt = response.header("X-RateLimit-Reset"),
                    nowEpochSeconds = System.currentTimeMillis() / 1000,
                )
                when {
                    rateLimit != null ->
                        throw UpdateException.RateLimited(rateLimit.resetAtEpochSeconds)
                    response.code == 404 -> throw UpdateException.NotFound
                    !response.isSuccessful -> throw UpdateException.Http(response.code)
                    else -> parseRelease(
                        response.body?.string() ?: throw UpdateException.Network("Respons GitHub kosong."),
                        currentVersion,
                    )
                }
            }
        } catch (error: IOException) {
            throw UpdateException.Network("Tidak bisa menghubungi GitHub. Periksa koneksi internet.")
        }
    }
}
