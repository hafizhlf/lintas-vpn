package app.lintas.net

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.UnknownHostException

/**
 * Creates a socket bound to an underlying (non-VPN) network. Failure is
 * reported instead of returning an unbound socket: the default route while a
 * tunnel is up is the TUN device, which is exactly the path that is dead
 * during a reconnect or hold.
 */
internal fun <T : Any> createBoundSocket(network: T?, bind: (T, Socket) -> Unit): Socket {
    val active = network ?: throw IOException("Tidak ada koneksi internet di luar VPN")
    val socket = Socket()
    return try {
        bind(active, socket)
        socket
    } catch (error: Exception) {
        runCatching { socket.close() }
        throw IOException("Tidak dapat memakai jaringan di luar VPN", error)
    }
}

/**
 * Resolves a host on an underlying network. A missing network or a failed
 * lookup throws instead of falling back to the system resolver, which would
 * send the query into the tunnel.
 */
internal fun <T : Any> resolveOnUnderlying(
    network: T?,
    lookup: (T) -> List<InetAddress>,
): List<InetAddress> {
    val active = network ?: throw UnknownHostException("Tidak ada koneksi internet di luar VPN")
    return try {
        lookup(active)
    } catch (error: Exception) {
        throw UnknownHostException("Gagal memakai DNS jaringan di luar VPN").apply {
            initCause(error)
        }
    }
}
