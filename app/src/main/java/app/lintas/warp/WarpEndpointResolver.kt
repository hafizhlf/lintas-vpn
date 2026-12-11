package app.lintas.warp

import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Resolves WARP endpoint hosts without letting a broken DNS server stall the
 * connect path. Android's blocking resolver can take tens of seconds on a
 * network that is still handing over, so each lookup gets a hard deadline and
 * failed hosts are skipped for a while.
 */
class WarpEndpointResolver(
    private val timeoutMs: Long = 2_000L,
    private val failureTtlMs: Long = 60_000L,
    private val successTtlMs: Long = 10 * 60_000L,
    lookup: (String) -> InetAddress? = { host ->
        runCatching { InetAddress.getAllByName(host) }
            .getOrNull()
            ?.firstOrNull { it is Inet4Address }
    },
) {
    /**
     * Replaced by the VPN service so lookups use the underlying network instead
     * of the tunnel's DNS, which is unreachable while reconnecting.
     */
    @Volatile var lookup: (String) -> InetAddress? = lookup

    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "lintas-endpoint-resolver").apply { isDaemon = true }
    }
    private data class Resolved(val address: InetAddress, val at: Long)

    private val resolved = ConcurrentHashMap<String, Resolved>()
    private val failedAt = ConcurrentHashMap<String, Long>()

    fun resolve(host: String): InetAddress? {
        val key = host.trim()
        if (key.isEmpty()) return null
        val now = System.currentTimeMillis()
        resolved[key]?.let { cached ->
            if (now - cached.at < successTtlMs) return cached.address
            // A long-lived service can outlive a DNS change or an anycast
            // rotation. Expiring the success entry is what makes the next
            // reconnect resolve again instead of dialing a stale address.
            resolved.remove(key, cached)
        }

        val failed = failedAt[key]
        if (failed != null && System.currentTimeMillis() - failed < failureTtlMs) {
            return null
        }

        if (isIpLiteral(key)) {
            return runCatching { InetAddress.getByName(key) }
                .onSuccess { resolved[key] = Resolved(it, System.currentTimeMillis()) }
                .getOrNull()
        }

        val future = runCatching {
            executor.submit(Callable {
                lookup(key)
            })
        }.getOrNull() ?: return null
        return try {
            val address = future.get(timeoutMs, TimeUnit.MILLISECONDS)
            if (address == null) {
                failedAt[key] = System.currentTimeMillis()
            } else {
                resolved[key] = Resolved(address, System.currentTimeMillis())
                failedAt.remove(key)
            }
            address
        } catch (timeout: TimeoutException) {
            future.cancel(true)
            failedAt[key] = System.currentTimeMillis()
            null
        } catch (error: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            failedAt[key] = System.currentTimeMillis()
            null
        } catch (error: Exception) {
            future.cancel(true)
            failedAt[key] = System.currentTimeMillis()
            null
        }
    }

    fun clearFailures() {
        failedAt.clear()
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    private fun isIpLiteral(host: String): Boolean {
        return host.contains(':') || IPV4.matches(host)
    }

    private companion object {
        val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    }
}
