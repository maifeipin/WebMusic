package com.maifeipin.webmusic.core.network

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private const val RELAY_TAG = "LocalTlsRelay"

/**
 * 面向原生播放器（如 LibVLC）的本机 127.0.0.1 零拷贝 TLS 流媒体桥接器：
 * - 严格仅绑定回环地址 127.0.0.1（外部网络不可达），并用进程级随机 128-bit 密钥令牌与显式注册表防止越权代理；
 * - 当智能选路命中「局域网分流直连 (SPLIT_DNS_IP)」时，把 LibVLC 的媒体流 URL 包装为本机回环地址，
 *   再经 OkHttp + SmartNetworkRouter.createDns() 以真实 CA 签发 TLS 1.3 直连内网 IP（如 10.67.89.105:443），
 *   彻底避免 LibVLC 绕行公网反代，同时在网络线上保持 100% TLS 加密（零局域网明文 HTTP）。
 */
object LocalTlsStreamProxy {

    private val lock = Any()
    private val secretToken: String = ByteArray(16).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    private val idCounter = AtomicLong(1L)
    private val registeredTargets = ConcurrentHashMap<String, String>()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var listenPort: Int = -1

    @Volatile
    private var acceptExecutor: ExecutorService? = null

    @Volatile
    private var workerExecutor: ExecutorService? = null

    @Volatile
    private var upstreamClient: OkHttpClient? = null

    /**
     * 若当前生效路由需要本机 TLS 桥接（即局域网分流直连模式），返回 `http://127.0.0.1:<port>/<secret>/<id>`；
     * 否则直接原样返回 [upstreamUrl]（例如强制公网模式、Tailscale 或独立内网 HTTPS 域名）。
     */
    fun wrapIfNeeded(upstreamUrl: String): String {
        val route = SmartNetworkRouter.currentRoute.value
        if (!route.requiresLocalTlsRelayForNativePlayers) {
            return upstreamUrl
        }
        val targetHost = TailscaleVpnGuard.extractHost(upstreamUrl) ?: return upstreamUrl
        if (!targetHost.equals(route.lanDnsOverrideHost, ignoreCase = true)) {
            return upstreamUrl
        }
        return runCatching { registerAndWrap(upstreamUrl) }.getOrElse { err ->
            runCatching { Log.e(RELAY_TAG, "Failed to start loopback TLS relay, falling back to direct URL", err) }
            upstreamUrl
        }
    }

    internal fun registerAndWrap(
        upstreamUrl: String,
        clientOverride: OkHttpClient? = null
    ): String {
        ensureStarted(clientOverride)
        val port = listenPort
        if (port <= 0) return upstreamUrl
        val entryId = idCounter.getAndIncrement().toString()
        registeredTargets[entryId] = upstreamUrl
        // 控制映射表大小，避免长时间连播无限增长
        if (registeredTargets.size > 32) {
            val minId = registeredTargets.keys.mapNotNull { it.toLongOrNull() }.minOrNull()
            if (minId != null && minId.toString() != entryId) {
                registeredTargets.remove(minId.toString())
            }
        }
        return "http://127.0.0.1:$port/$secretToken/$entryId"
    }

    private fun ensureStarted(clientOverride: OkHttpClient?) {
        if (serverSocket != null && listenPort > 0) {
            if (clientOverride != null) upstreamClient = clientOverride
            return
        }
        synchronized(lock) {
            if (serverSocket != null && listenPort > 0) {
                if (clientOverride != null) upstreamClient = clientOverride
                return
            }
            upstreamClient = clientOverride ?: OkHttpClient.Builder()
                .proxy(java.net.Proxy.NO_PROXY)
                .dns(SmartNetworkRouter.createDns())
                .socketFactory(TailscaleVpnGuard.createVpnPinnedSocketFactory())
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()

            val ipv4Loopback = InetAddress.getByAddress("127.0.0.1", byteArrayOf(127, 0, 0, 1))
            val ss = ServerSocket(0, 16, ipv4Loopback)
            serverSocket = ss
            listenPort = ss.localPort
            acceptExecutor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "WebMusic-TlsRelay-Accept").apply { isDaemon = true }
            }
            workerExecutor = Executors.newCachedThreadPool { r ->
                Thread(r, "WebMusic-TlsRelay-Worker").apply { isDaemon = true }
            }
            acceptExecutor?.execute { acceptLoop(ss) }
            runCatching { Log.i(RELAY_TAG, "Started loopback TLS relay on 127.0.0.1:$listenPort") }
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            try {
                val clientSocket = ss.accept()
                workerExecutor?.execute { handleClient(clientSocket) }
            } catch (_: Exception) {
                if (ss.isClosed) break
            }
        }
    }

    private fun handleClient(socket: Socket) {
        var call: okhttp3.Call? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val output = BufferedOutputStream(socket.getOutputStream(), 65536)

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeSimpleError(output, 400, "Bad Request")
                return
            }
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')
            if (method != "GET" && method != "HEAD") {
                writeSimpleError(output, 405, "Method Not Allowed")
                return
            }

            // 读取客户端请求头（透传 Range / If-Range / User-Agent）
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[name] = value
                }
            }

            // 校验随机路径密钥与显式注册目标
            val segments = path.trimStart('/').split('/')
            if (segments.size < 2 || !PkceHelper.constantTimeEquals(segments[0], secretToken)) {
                writeSimpleError(output, 403, "Forbidden")
                return
            }
            val upstreamUrl = registeredTargets[segments[1]]
            if (upstreamUrl == null) {
                writeSimpleError(output, 404, "Not Found")
                return
            }

            val reqBuilder = Request.Builder()
                .url(upstreamUrl)
                .header("Accept-Encoding", "identity")
            if (method == "HEAD") reqBuilder.head() else reqBuilder.get()
            headers["range"]?.let { reqBuilder.header("Range", it) }
            headers["if-range"]?.let { reqBuilder.header("If-Range", it) }

            val client = upstreamClient ?: return
            val t0 = System.nanoTime()
            call = client.newCall(reqBuilder.build())
            call.execute().use { resp ->
                val ttfb = (System.nanoTime() - t0) / 1_000_000L
                val route = SmartNetworkRouter.currentRoute.value
                runCatching {
                    Log.d(
                        RELAY_TAG,
                        "method=$method range=${headers["range"] ?: "full"} status=${resp.code} " +
                            "lanIp=${route.lanDnsOverrideIp} ttfb=${ttfb}ms"
                    )
                }
                val statusText = resp.message.ifBlank {
                    when (resp.code) {
                        200 -> "OK"
                        206 -> "Partial Content"
                        416 -> "Range Not Satisfiable"
                        else -> "Status"
                    }
                }
                val headerBlock = buildString {
                    append("HTTP/1.1 ${resp.code} $statusText\r\n")
                    resp.header("Content-Type")?.let { append("Content-Type: $it\r\n") }
                    resp.header("Content-Length")?.let { append("Content-Length: $it\r\n") }
                    resp.header("Content-Range")?.let { append("Content-Range: $it\r\n") }
                    resp.header("Accept-Ranges")?.let { append("Accept-Ranges: $it\r\n") }
                        ?: append("Accept-Ranges: bytes\r\n")
                    resp.header("ETag")?.let { append("ETag: $it\r\n") }
                    append("Connection: close\r\n\r\n")
                }
                output.write(headerBlock.toByteArray(Charsets.ISO_8859_1))
                output.flush()

                if (method != "HEAD") {
                    val bodyStream = resp.body?.byteStream()
                    if (bodyStream != null) {
                        val buf = ByteArray(65536)
                        while (true) {
                            val read = bodyStream.read(buf)
                            if (read == -1) break
                            output.write(buf, 0, read)
                        }
                        output.flush()
                    }
                }
            }
        } catch (_: Exception) {
            // 播放器拖动 Seek 或退出时主动断开连接属于正常行为，立即取消上游请求释放连接
            runCatching { call?.cancel() }
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            }
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.ISO_8859_1)
            }
            baos.write(b)
            prev = b
            if (baos.size() > 8192) return null
        }
    }

    private fun writeSimpleError(output: BufferedOutputStream, code: Int, text: String) {
        val msg = "HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        output.write(msg.toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }
}
