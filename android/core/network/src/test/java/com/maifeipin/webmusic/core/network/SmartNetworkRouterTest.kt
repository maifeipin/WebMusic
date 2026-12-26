package com.maifeipin.webmusic.core.network

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * 阶段 3.1E-Network 智能网络选路与安全边界回归测试：
 * - 验证 LAN_DIRECT → TAILSCALE → PUBLIC_HTTPS 自动选路优先级；
 * - 验证四种手动/自动模式切换与 Tailscale VPN 路由门禁；
 * - 验证严格拒绝普通局域网明文 HTTP 地址；
 * - 验证 LocalTlsStreamProxy 回环令牌校验与 Range 分片透传。
 */
class SmartNetworkRouterTest {

    private val publicUrl = "https://music.maifeipin.com"
    private val tailscaleUrl = "http://100.115.42.126:5080"

    @Test
    fun parseLanTarget_acceptsPrivateIpAndHttpsDomain_rejectsCleartextHttp() {
        val ipSpec = SmartNetworkSelector.parseLanTarget("10.67.89.105", publicUrl)
        assertNotNull(ipSpec)
        assertEquals(LanTargetMode.SPLIT_DNS_IP, ipSpec!!.mode)
        assertEquals("music.maifeipin.com", ipSpec.publicHost)
        assertEquals("10.67.89.105", ipSpec.resolvedIp)
        assertEquals(publicUrl, ipSpec.baseUrl)

        val lanDomain = SmartNetworkSelector.parseLanTarget("https://lan.music.maifeipin.com", publicUrl)
        assertNotNull(lanDomain)
        assertEquals(LanTargetMode.DEDICATED_HTTPS_HOST, lanDomain!!.mode)
        assertEquals("https://lan.music.maifeipin.com", lanDomain.baseUrl)
        assertNull(lanDomain.resolvedIp)

        // 安全边界：严禁放开普通局域网明文 HTTP 传输凭据
        assertNull(SmartNetworkSelector.parseLanTarget("http://10.67.89.105:5080", publicUrl))
        assertNull(SmartNetworkSelector.parseLanTarget("http://192.168.1.10:5080", publicUrl))
        assertNull(SmartNetworkSelector.parseLanTarget("http://lan.local", publicUrl))
        // 非私有公网 IP 不作为局域网直连
        assertNull(SmartNetworkSelector.parseLanTarget("42.192.232.191", publicUrl))
    }

    @Test
    fun autoMode_followsStrictPriority_lanThenTailscaleThenPublic() {
        val lanSpec = SmartNetworkSelector.parseLanTarget("10.67.89.105", publicUrl)!!
        val lanOk = RouteProbeResult(ActiveRouteKind.LAN_DIRECT, "10.67.89.105", true, 2L, "OK")
        val lanFail = RouteProbeResult(ActiveRouteKind.LAN_DIRECT, "10.67.89.105", false, null, "Timeout")
        val tsOk = RouteProbeResult(ActiveRouteKind.TAILSCALE, "100.115.42.126", true, 14L, "OK")
        val tsFail = RouteProbeResult(ActiveRouteKind.TAILSCALE, "100.115.42.126", false, null, "No VPN")
        val pubOk = RouteProbeResult(ActiveRouteKind.PUBLIC_HTTPS, "music.maifeipin.com", true, 29L, "OK")

        // 1. 三者均通时优先局域网直连
        val r1 = SmartNetworkSelector.selectRoute(
            mode = NetworkRouteMode.AUTO,
            publicServerUrl = publicUrl,
            lanSpec = lanSpec,
            tailscaleUrl = tailscaleUrl,
            tailscaleVpnAllowed = true,
            lanProbe = lanOk,
            tailscaleProbe = tsOk,
            publicProbe = pubOk,
            nowMs = 1000L
        )
        assertEquals(ActiveRouteKind.LAN_DIRECT, r1.activeKind)
        assertEquals("10.67.89.105", r1.lanDnsOverrideIp)
        assertEquals(2L, r1.latencyMs)
        assertTrue(r1.requiresLocalTlsRelayForNativePlayers)

        // 2. 离开局域网但开启 Tailscale 时自动切至 Tailscale
        val r2 = SmartNetworkSelector.selectRoute(
            mode = NetworkRouteMode.AUTO,
            publicServerUrl = publicUrl,
            lanSpec = lanSpec,
            tailscaleUrl = tailscaleUrl,
            tailscaleVpnAllowed = true,
            lanProbe = lanFail,
            tailscaleProbe = tsOk,
            publicProbe = pubOk,
            nowMs = 2000L
        )
        assertEquals(ActiveRouteKind.TAILSCALE, r2.activeKind)
        assertEquals(tailscaleUrl, r2.activeBaseUrl)
        assertFalse(r2.requiresLocalTlsRelayForNativePlayers)

        // 3. 局域网与 Tailscale 均不可达时平稳回退公网 HTTPS
        val r3 = SmartNetworkSelector.selectRoute(
            mode = NetworkRouteMode.AUTO,
            publicServerUrl = publicUrl,
            lanSpec = lanSpec,
            tailscaleUrl = tailscaleUrl,
            tailscaleVpnAllowed = false,
            lanProbe = lanFail,
            tailscaleProbe = tsFail,
            publicProbe = pubOk,
            nowMs = 3000L
        )
        assertEquals(ActiveRouteKind.PUBLIC_HTTPS, r3.activeKind)
        assertEquals(publicUrl, r3.activeBaseUrl)
        assertEquals(29L, r3.latencyMs)
    }

    @Test
    fun forceModes_respectExplicitSelectionAndVpnSecurityGate() {
        val lanSpec = SmartNetworkSelector.parseLanTarget("10.67.89.105", publicUrl)!!
        val lanOk = RouteProbeResult(ActiveRouteKind.LAN_DIRECT, "10.67.89.105", true, 3L, "OK")
        val pubOk = RouteProbeResult(ActiveRouteKind.PUBLIC_HTTPS, "music.maifeipin.com", true, 31L, "OK")

        val forcedPublic = SmartNetworkSelector.selectRoute(
            mode = NetworkRouteMode.FORCE_PUBLIC,
            publicServerUrl = publicUrl,
            lanSpec = lanSpec,
            tailscaleUrl = tailscaleUrl,
            tailscaleVpnAllowed = true,
            lanProbe = lanOk,
            tailscaleProbe = null,
            publicProbe = pubOk,
            nowMs = 100L
        )
        assertEquals(ActiveRouteKind.PUBLIC_HTTPS, forcedPublic.activeKind)
        assertNull(forcedPublic.lanDnsOverrideIp)

        // 强制 Tailscale 但未校验通过 VPN 路由时，Fail-Closed 回退公网 HTTPS
        val forcedTsNoVpn = SmartNetworkSelector.selectRoute(
            mode = NetworkRouteMode.FORCE_TAILSCALE,
            publicServerUrl = publicUrl,
            lanSpec = lanSpec,
            tailscaleUrl = tailscaleUrl,
            tailscaleVpnAllowed = false,
            lanProbe = lanOk,
            tailscaleProbe = null,
            publicProbe = pubOk,
            nowMs = 200L
        )
        assertEquals(ActiveRouteKind.PUBLIC_HTTPS, forcedTsNoVpn.activeKind)
    }

    @Test
    fun authConfigIdentityCheck_rejectsNonWebMusicPayload() {
        assertTrue(SmartNetworkSelector.isValidWebMusicAuthConfigBody("""{"oidcEnabled":true,"legacyPasswordLoginEnabled":false}"""))
        assertFalse(SmartNetworkSelector.isValidWebMusicAuthConfigBody("<html>Router Admin</html>"))
        assertFalse(SmartNetworkSelector.isValidWebMusicAuthConfigBody(""))
    }

    @Test
    fun localTlsStreamProxy_enforcesTokenAndForwardsRangeRequests() {
        // 起一个本地模拟上游服务验证 Range 透传与越权令牌拦截
        val upstream = ServerSocket(0, 4, InetAddress.getByAddress("127.0.0.1", byteArrayOf(127, 0, 0, 1)))
        val payload = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        val serverThread = thread(isDaemon = true) {
            repeat(2) {
                val s = runCatching { upstream.accept() }.getOrNull() ?: return@thread
                s.use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    val reqLine = reader.readLine() ?: return@use
                    var rangeHeader: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", ignoreCase = true)) {
                            rangeHeader = line.substringAfter(':').trim()
                        }
                    }
                    val out = sock.getOutputStream()
                    if (rangeHeader == "bytes=10-15") {
                        val slice = payload.substring(10, 16)
                        val resp = "HTTP/1.1 206 Partial Content\r\n" +
                            "Content-Type: video/x-msvideo\r\n" +
                            "Content-Range: bytes 10-15/${payload.length}\r\n" +
                            "Content-Length: ${slice.length}\r\n" +
                            "Connection: close\r\n\r\n$slice"
                        out.write(resp.toByteArray())
                    } else {
                        val resp = "HTTP/1.1 200 OK\r\nContent-Length: ${payload.length}\r\nConnection: close\r\n\r\n$payload"
                        out.write(resp.toByteArray())
                    }
                    out.flush()
                }
            }
        }

        try {
            val wrapped = LocalTlsStreamProxy.registerAndWrap(
                upstreamUrl = "http://127.0.0.1:${upstream.localPort}/api/media/stream/1?stream_ticket=test",
                clientOverride = OkHttpClient()
            )
            assertTrue(wrapped.startsWith("http://127.0.0.1:"))

            val client = OkHttpClient()
            // 1. 正常 Range 206 透传
            client.newCall(
                Request.Builder().url(wrapped).header("Range", "bytes=10-15").get().build()
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("bytes 10-15/${payload.length}", resp.header("Content-Range"))
                assertEquals("ABCDEF", resp.body?.string())
            }

            // 2. 错误密钥路径必须返回 403 Forbidden
            val badUrl = wrapped.replaceAfter("127.0.0.1:", wrapped.substringAfter("127.0.0.1:").substringBefore("/") + "/badtoken/1")
            client.newCall(Request.Builder().url(badUrl).get().build()).execute().use { resp ->
                assertEquals(403, resp.code)
            }
        } finally {
            runCatching { upstream.close() }
            serverThread.join(1000)
        }
    }
}
