package com.maifeipin.webmusic.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import javax.net.SocketFactory

/**
 * Verifies at runtime that a Tailscale CGNAT destination (100.64.0.0/10) is actually
 * routed through an active Android VPN Network owning a Tailscale CGNAT address using
 * Longest Prefix Match (LPM) across unicast AND exclusion routes, and provides a
 * SocketFactory that binds sockets directly to the verified VPN Network via
 * [Network.bindSocket] to eliminate TOCTOU races during network handoffs.
 *
 * Fail-closed: if VPN state or routes cannot be verified, returns null/false so callers
 * fall back to public HTTPS or refuse to open cleartext HTTP sockets.
 */
object TailscaleVpnGuard {
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var configuredIntranetHostProvider: (() -> String?)? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun registerConfiguredIntranetHostProvider(provider: () -> String?) {
        configuredIntranetHostProvider = provider
    }

    fun currentConfiguredIntranetHost(): String? {
        return configuredIntranetHostProvider?.invoke()
            ?: appContext?.let { ctx ->
                val raw = ctx.getSharedPreferences("webmusic_auth_prefs", Context.MODE_PRIVATE)
                    .getString("intranet_url", TokenManager.DEFAULT_INTRANET_URL)
                extractHost(raw)
            }
    }

    fun extractHost(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            URI(url.trim()).host?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Returns the verified Android [Network] representing an active Tailscale VPN interface
     * whose IPv4 routing table selects a unicast route for [host] via Longest Prefix Match
     * (rejecting whenever a more-specific or equal-prefix exclusion/RTN_THROW route matches).
     */
    fun resolveVerifiedTailscaleVpnNetwork(host: String, context: Context? = appContext): Network? {
        if (!PkceHelper.isTailscaleCgnatIp(host)) return null
        val ctx = context ?: return null

        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null

            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue

                val lp = cm.getLinkProperties(network) ?: continue

                // 1. Confirm the active VPN interface itself holds a 100.64.0.0/10 IPv4 address (Tailscale tun).
                val hasTailscaleLocalIp = lp.linkAddresses.any { linkAddr ->
                    val addr = linkAddr.address
                    addr is Inet4Address && PkceHelper.isTailscaleCgnatIp(addr.hostAddress)
                }
                if (!hasTailscaleLocalIp) continue

                // 2. Collect ALL IPv4 routes (including API 33+ RTN_THROW exclusion routes) and apply LPM.
                val ipv4Routes = lp.routes.mapNotNull { route ->
                    val dest = route.destination
                    val destAddr = dest.address
                    if (destAddr !is Inet4Address) return@mapNotNull null
                    val destIp = destAddr.hostAddress ?: return@mapNotNull null
                    val isUnicast = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        route.type == RouteInfo.RTN_UNICAST
                    } else {
                        true
                    }
                    Ipv4RouteEntry(destIp, dest.prefixLength, isUnicast)
                }

                if (PkceHelper.isIpv4RouteAllowedByLpm(ipv4Routes, host)) {
                    return network
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    fun isHostRoutedOverTailscaleVpn(host: String, context: Context? = appContext): Boolean {
        return resolveVerifiedTailscaleVpnNetwork(host, context) != null
    }

    /**
     * Returns an OkHttp-compatible [SocketFactory] that binds every socket targeting a
     * 100.64.0.0/10 IPv4 endpoint directly to the LPM-verified Tailscale VPN [Network]
     * via [Network.bindSocket] right before TCP connect().
     *
     * If the VPN drops or its routing table excludes the host before connect(), the socket
     * fails closed with [IOException] instead of ever leaking traffic over Wi-Fi/cellular.
     */
    fun createVpnPinnedSocketFactory(context: Context? = appContext): SocketFactory {
        return VpnPinnedSocketFactory(context)
    }

    private class VpnPinnedSocketFactory(private val contextOverride: Context?) : SocketFactory() {

        private fun bindIfCgnat(socket: Socket, address: InetAddress) {
            if (address is Inet4Address) {
                val ip = address.hostAddress
                if (ip != null && PkceHelper.isTailscaleCgnatIp(ip)) {
                    val vpnNetwork = resolveVerifiedTailscaleVpnNetwork(ip, contextOverride ?: appContext)
                        ?: throw IOException("拒绝连接到 $ip：未检测到包含有效单播路由的 Tailscale VPN 网络")
                    // Touch reuseAddress first to guarantee the underlying SocketImpl FD is initialized before bindSocket
                    runCatching { socket.reuseAddress }
                    vpnNetwork.bindSocket(socket)
                }
            }
        }

        private inner class VpnBoundSocket : Socket() {
            override fun connect(endpoint: SocketAddress?) {
                connect(endpoint, 0)
            }

            override fun connect(endpoint: SocketAddress?, timeout: Int) {
                val inetEndpoint = endpoint as? InetSocketAddress
                val addr = inetEndpoint?.address
                if (addr != null) {
                    bindIfCgnat(this, addr)
                }
                super.connect(endpoint, timeout)
            }
        }

        override fun createSocket(): Socket = VpnBoundSocket()

        override fun createSocket(host: String, port: Int): Socket {
            val addr = InetAddress.getByName(host)
            return createSocket(addr, port)
        }

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket {
            val addr = InetAddress.getByName(host)
            return createSocket(addr, port, localHost, localPort)
        }

        override fun createSocket(host: InetAddress, port: Int): Socket {
            val socket = VpnBoundSocket()
            socket.connect(InetSocketAddress(host, port))
            return socket
        }

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket {
            val socket = VpnBoundSocket()
            socket.bind(InetSocketAddress(localAddress, localPort))
            socket.connect(InetSocketAddress(address, port))
            return socket
        }
    }
}
