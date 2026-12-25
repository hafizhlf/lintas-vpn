package app.lintas.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import app.lintas.net.createBoundSocket
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * One network an update check may travel over, reduced to the few facts the
 * selection rule needs. Kept apart from [Network] so the rule can be unit
 * tested without an Android device.
 */
internal data class UnderlyingNetwork(
    val key: String,
    val isVpn: Boolean,
    val hasInternet: Boolean,
    val isValidated: Boolean,
)

/**
 * Picks the network for an update check.
 *
 * The VPN is always excluded. GitHub rate limits anonymous requests per source
 * IP, and WARP egress is shared by many users, so a check through the tunnel
 * can be answered with HTTP 429 even though this device sent one request. The
 * same applies to a tunnel that is up but cannot resolve: the check would
 * report a failure that has nothing to do with updates.
 *
 * A validated network is preferred, but an unvalidated one is still better than
 * sending the check into the tunnel.
 */
internal fun selectUnderlying(candidates: List<UnderlyingNetwork>): UnderlyingNetwork? {
    val usable = candidates.filter { !it.isVpn && it.hasInternet }
    // minByOrNull keeps the choice deterministic when both Wi-Fi and cellular
    // are up, instead of depending on the order the system reports them.
    return usable.filter { it.isValidated }.minByOrNull { it.key }
        ?: usable.minByOrNull { it.key }
}

/**
 * Finds the network update checks should use, and pins a client's sockets and
 * name lookups to it.
 */
object UpdateNetwork {
    // A VPN app can see its own tunnel in allNetworks, so the transport filter
    // below is what keeps a check from being sent into it. Deprecated in 31 in
    // favour of callbacks, but this is a one-shot lookup and the alternatives
    // are heavier than the check needs.
    @Suppress("DEPRECATION")
    fun underlying(context: Context): Network? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val networks = manager.allNetworks.mapNotNull { network ->
            val capabilities = manager.getNetworkCapabilities(network)
                ?: return@mapNotNull null
            network to UnderlyingNetwork(
                key = network.toString(),
                isVpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                hasInternet = capabilities.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET,
                ),
                isValidated = capabilities.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_VALIDATED,
                ),
            )
        }
        val chosen = selectUnderlying(networks.map { it.second }) ?: return null
        return networks.firstOrNull { it.second == chosen }?.first
    }

    /**
     * Sockets opened through this factory leave on [network] instead of the
     * default route, which while a tunnel is up is the TUN device.
     */
    fun socketFactory(network: Network): SocketFactory = object : SocketFactory() {
        override fun createSocket(): Socket =
            createBoundSocket(network) { active, socket -> active.bindSocket(socket) }

        override fun createSocket(host: String?, port: Int): Socket =
            createSocket().apply { connect(java.net.InetSocketAddress(host, port)) }

        override fun createSocket(
            host: String?,
            port: Int,
            localHost: InetAddress?,
            localPort: Int,
        ): Socket = createSocket(host, port)

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            createSocket().apply { connect(java.net.InetSocketAddress(host, port)) }

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int,
        ): Socket = createSocket(address, port)
    }
}
