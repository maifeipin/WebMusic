package com.maifeipin.webmusic.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit

private const val SMART_NET_TAG = "SmartNetworkRouter"

/**
 * 智能网络选路模式（手机与 TV 共享持久化配置）。
 */
enum class NetworkRouteMode(
    val storageKey: String,
    val label: String,
    val shortLabel: String
) {
    AUTO("auto", "自动选择（推荐）", "自动选择"),
    FORCE_LAN("force_lan", "强制局域网直连", "局域网"),
    FORCE_TAILSCALE("force_tailscale", "强制 Tailscale VPN", "Tailscale"),
    FORCE_PUBLIC("force_public", "强制公网 HTTPS", "公网");

    companion object {
        fun fromKey(key: String?): NetworkRouteMode =
            values().firstOrNull { it.storageKey == key } ?: AUTO
    }
}

/**
 * 当前实际生效的网络链路类型。
 */
enum class ActiveRouteKind(val label: String, val shortLabel: String) {
    LAN_DIRECT("局域网直连 (HTTPS)", "局域网直连"),
    TAILSCALE("Tailscale VPN 直连", "Tailscale"),
    PUBLIC_HTTPS("公网 HTTPS", "公网 HTTPS")
}

/**
 * 局域网直连目标解析形态：
 * - SPLIT_DNS_IP: 用户填写内网 IP（如 10.67.89.105），客户端仍访问公网 HTTPS 域名（如 https://music.maifeipin.com），
 *   通过 OkHttp 自定义 Dns 将该域名指向此内网 IP，并严格执行 CA 签发的 TLS 证书与域名校验（零明文 HTTP、零自签降级）；
 * - DEDICATED_HTTPS_HOST: 用户填写独立的局域网 HTTPS 域名（如 https://lan.music.maifeipin.com）。
 */
enum class LanTargetMode {
    SPLIT_DNS_IP,
    DEDICATED_HTTPS_HOST
}

data class LanTargetSpec(
    val rawInput: String,
    val mode: LanTargetMode,
    val publicHost: String,
    val resolvedIp: String?,
    val baseUrl: String
) {
    val displayLabel: String
        get() = when (mode) {
            LanTargetMode.SPLIT_DNS_IP -> resolvedIp ?: rawInput
            LanTargetMode.DEDICATED_HTTPS_HOST -> baseUrl.removePrefix("https://")
        }
}

data class RouteProbeResult(
    val kind: ActiveRouteKind,
    val targetDisplay: String,
    val reachable: Boolean,
    val latencyMs: Long?,
    val detail: String
)

data class ResolvedNetworkRoute(
    val mode: NetworkRouteMode,
    val activeKind: ActiveRouteKind,
    val activeBaseUrl: String,
    val lanDnsOverrideHost: String? = null,
    val lanDnsOverrideIp: String? = null,
    val latencyMs: Long? = null,
    val lastProbedAtMs: Long = 0L,
    val isProbing: Boolean = false,
    val probeDetails: List<RouteProbeResult> = emptyList()
) {
    /** 原生播放器（如 LibVLC）不经 OkHttp Dns，需要通过本机 127.0.0.1 TLS 桥接享受局域网直连与完整证书校验。 */
    val requiresLocalTlsRelayForNativePlayers: Boolean
        get() = activeKind == ActiveRouteKind.LAN_DIRECT &&
            !lanDnsOverrideHost.isNullOrBlank() &&
            !lanDnsOverrideIp.isNullOrBlank()

    fun formatDiagnosticSummary(): String {
        val lat = latencyMs?.let { "${it}ms" } ?: "待测"
        return when (activeKind) {
            ActiveRouteKind.LAN_DIRECT -> {
                val target = lanDnsOverrideIp ?: activeBaseUrl.removePrefix("https://")
                "局域网直连 ($target · $lat)"
            }
            ActiveRouteKind.TAILSCALE -> {
                val host = TailscaleVpnGuard.extractHost(activeBaseUrl) ?: activeBaseUrl
                "Tailscale ($host · $lat)"
            }
            ActiveRouteKind.PUBLIC_HTTPS -> "公网 HTTPS ($lat)"
        }
    }
}

/**
 * 纯 Kotlin / JVM 可测的智能选路决策核心：
 * - 优先级：局域网直连（严格 TLS 身份校验）→ Tailscale（VPN 路由校验 + 探测）→ 公网 HTTPS；
 * - 保留原有安全边界：严格拒绝明文局域网 HTTP 承载登录凭证与管理员 Bearer Token。
 */
object SmartNetworkSelector {

    fun isPrivateLanIpv4(host: String?): Boolean {
        val ipv4 = PkceHelper.parseIpv4ToLong(host) ?: return false
        val o0 = ((ipv4 ushr 24) and 0xFFL).toInt()
        val o1 = ((ipv4 ushr 16) and 0xFFL).toInt()
        return when {
            o0 == 10 -> true // 10.0.0.0/8
            o0 == 172 && o1 in 16..31 -> true // 172.16.0.0/12
            o0 == 192 && o1 == 168 -> true // 192.168.0.0/16
            else -> false
        }
    }

    /**
     * 解析并校验用户配置的局域网直连地址：
     * - 允许纯私有 IPv4（如 `10.67.89.105` 或 `192.168.1.10`），自动走公网域名 TLS 443 分流解析；
     * - 允许 `https://<私有IP>`（仅默认 443 端口时走同域名 TLS 分流解析）或 `https://<内网域名>`；
     * - 严格拒绝 `http://192.168.x.x` / `http://10.x.x.x` 等普通局域网明文 HTTP，防止凭据裸奔。
     */
    fun parseLanTarget(rawInput: String?, publicServerUrl: String): LanTargetSpec? {
        val trimmed = rawInput?.trim()?.trimEnd('/').orEmpty()
        if (trimmed.isEmpty()) return null
        val publicHost = TailscaleVpnGuard.extractHost(publicServerUrl) ?: return null

        // 1. 明确拒绝明文 HTTP 局域网地址
        if (trimmed.startsWith("http://", ignoreCase = true)) {
            return null
        }

        // 2. 纯私有 IPv4 字面量（如 10.67.89.105）→ 同公网域名 HTTPS 分流解析（完整 CA TLS 校验）
        if (isPrivateLanIpv4(trimmed)) {
            return LanTargetSpec(
                rawInput = trimmed,
                mode = LanTargetMode.SPLIT_DNS_IP,
                publicHost = publicHost,
                resolvedIp = trimmed,
                baseUrl = TokenManager.normalizePublicUrl(publicServerUrl)
            )
        }

        // 3. https:// 开头的地址
        if (trimmed.startsWith("https://", ignoreCase = true)) {
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val port = uri.port
            if (isPrivateLanIpv4(host)) {
                val base = TokenManager.normalizePublicUrl(publicServerUrl)
                val baseWithPort = if (port > 0 && port != 443) {
                    val pubUri = runCatching { URI(base) }.getOrNull()
                    if (pubUri != null) "https://${pubUri.host}:$port" else base
                } else {
                    base
                }
                return LanTargetSpec(
                    rawInput = trimmed,
                    mode = LanTargetMode.SPLIT_DNS_IP,
                    publicHost = publicHost,
                    resolvedIp = host,
                    baseUrl = baseWithPort
                )
            }
            return LanTargetSpec(
                rawInput = trimmed,
                mode = LanTargetMode.DEDICATED_HTTPS_HOST,
                publicHost = publicHost,
                resolvedIp = null,
                baseUrl = trimmed
            )
        }

        // 4. 不带协议头的内网域名（如 lan.music.maifeipin.com）→ 自动补 https://
        val candidateHttps = "https://$trimmed"
        val uri = runCatching { URI(candidateHttps) }.getOrNull() ?: return null
        val host = uri.host?.takeIf { it.isNotBlank() && it.contains('.') } ?: return null
        if (PkceHelper.parseIpv4ToLong(host) != null) {
            // 非私有公网 IP 不作为局域网直连目标
            return null
        }
        return LanTargetSpec(
            rawInput = trimmed,
            mode = LanTargetMode.DEDICATED_HTTPS_HOST,
            publicHost = publicHost,
            resolvedIp = null,
            baseUrl = candidateHttps
        )
    }

    /**
     * 校验探测响应体是否为真实的 WebMusic 后端 `/api/auth/config` 载荷（避免命中家庭路由器或陌生网关页面）。
     */
    fun isValidWebMusicAuthConfigBody(body: String?): Boolean {
        if (body.isNullOrBlank()) return false
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return false
        return trimmed.contains("oidcEnabled", ignoreCase = true) ||
            trimmed.contains("legacyPasswordLoginEnabled", ignoreCase = true) ||
            trimmed.contains("pocketId", ignoreCase = true)
    }

    /**
     * 根据选路模式与实测探测结果，确定最终生效路由。
     */
    fun selectRoute(
        mode: NetworkRouteMode,
        publicServerUrl: String,
        lanSpec: LanTargetSpec?,
        tailscaleUrl: String?,
        tailscaleVpnAllowed: Boolean,
        lanProbe: RouteProbeResult?,
        tailscaleProbe: RouteProbeResult?,
        publicProbe: RouteProbeResult?,
        nowMs: Long
    ): ResolvedNetworkRoute {
        val normalizedPublic = TokenManager.normalizePublicUrl(publicServerUrl)
        val details = listOfNotNull(lanProbe, tailscaleProbe, publicProbe)

        fun buildLanRoute(): ResolvedNetworkRoute? {
            if (lanSpec == null) return null
            return ResolvedNetworkRoute(
                mode = mode,
                activeKind = ActiveRouteKind.LAN_DIRECT,
                activeBaseUrl = lanSpec.baseUrl,
                lanDnsOverrideHost = if (lanSpec.mode == LanTargetMode.SPLIT_DNS_IP) lanSpec.publicHost else null,
                lanDnsOverrideIp = if (lanSpec.mode == LanTargetMode.SPLIT_DNS_IP) lanSpec.resolvedIp else null,
                latencyMs = lanProbe?.latencyMs,
                lastProbedAtMs = nowMs,
                isProbing = false,
                probeDetails = details
            )
        }

        fun buildTailscaleRoute(): ResolvedNetworkRoute? {
            val ts = tailscaleUrl?.takeIf { PkceHelper.isTrustedIntranetUrl(it) } ?: return null
            if (!ts.startsWith("https://", ignoreCase = true) && !tailscaleVpnAllowed) return null
            return ResolvedNetworkRoute(
                mode = mode,
                activeKind = ActiveRouteKind.TAILSCALE,
                activeBaseUrl = ts,
                lanDnsOverrideHost = null,
                lanDnsOverrideIp = null,
                latencyMs = tailscaleProbe?.latencyMs,
                lastProbedAtMs = nowMs,
                isProbing = false,
                probeDetails = details
            )
        }

        fun buildPublicRoute(): ResolvedNetworkRoute = ResolvedNetworkRoute(
            mode = mode,
            activeKind = ActiveRouteKind.PUBLIC_HTTPS,
            activeBaseUrl = normalizedPublic,
            lanDnsOverrideHost = null,
            lanDnsOverrideIp = null,
            latencyMs = publicProbe?.latencyMs,
            lastProbedAtMs = nowMs,
            isProbing = false,
            probeDetails = details
        )

        return when (mode) {
            NetworkRouteMode.FORCE_PUBLIC -> buildPublicRoute()
            NetworkRouteMode.FORCE_LAN -> buildLanRoute() ?: buildPublicRoute()
            NetworkRouteMode.FORCE_TAILSCALE -> buildTailscaleRoute() ?: buildPublicRoute()
            NetworkRouteMode.AUTO -> when {
                lanProbe?.reachable == true -> buildLanRoute() ?: buildPublicRoute()
                tailscaleProbe?.reachable == true -> buildTailscaleRoute() ?: buildPublicRoute()
                else -> buildPublicRoute()
            }
        }
    }
}

/**
 * 手机与 TV 共享的智能网络选路协调器（单例，位于 :core:network）：
 * - 冷启动零阻塞：先以安全默认路径立即可用，后台 IO 异步探测并平滑切换；
 * - 监听 Android ConnectivityManager 网络变化（Wi-Fi / 蜂窝 / 有线 / VPN），自动重新探测；
 * - 通过自定义 OkHttp Dns（SmartNetworkDns）统一接管 Retrofit API、Media3、Coil 封面、离线下载与 LibVLC 桥接。
 */
object SmartNetworkRouter {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var callbackRegistered = false

    private var probeJob: Job? = null
    private var debounceJob: Job? = null

    private val _currentRoute = MutableStateFlow(
        ResolvedNetworkRoute(
            mode = NetworkRouteMode.AUTO,
            activeKind = ActiveRouteKind.PUBLIC_HTTPS,
            activeBaseUrl = TokenManager.DEFAULT_PUBLIC_URL
        )
    )
    val currentRoute: StateFlow<ResolvedNetworkRoute> = _currentRoute.asStateFlow()

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        TailscaleVpnGuard.init(ctx)
        applyImmediateBaseline(ctx)
        registerNetworkCallbackIfNeeded(ctx)
        reprobeAsync("init")
    }

    /** 立即同步读取持久化配置并设置安全初始值，绝不阻塞冷启动。 */
    fun applyImmediateBaseline(context: Context? = appContext) {
        val ctx = context?.applicationContext ?: return
        val tm = TokenManager(ctx)
        val mode = tm.routeMode
        val publicUrl = tm.serverUrl
        val lanSpec = SmartNetworkSelector.parseLanTarget(tm.lanAddress, publicUrl)
        val tsUrl = tm.intranetUrl
        val tsVpnOk = tm.isIntranetVpnCurrentlyVerified()

        val prev = _currentRoute.value
        val next = when (mode) {
            NetworkRouteMode.FORCE_PUBLIC -> ResolvedNetworkRoute(
                mode = mode,
                activeKind = ActiveRouteKind.PUBLIC_HTTPS,
                activeBaseUrl = publicUrl,
                latencyMs = if (prev.activeKind == ActiveRouteKind.PUBLIC_HTTPS) prev.latencyMs else null,
                lastProbedAtMs = prev.lastProbedAtMs,
                probeDetails = prev.probeDetails
            )
            NetworkRouteMode.FORCE_LAN -> if (lanSpec != null) {
                ResolvedNetworkRoute(
                    mode = mode,
                    activeKind = ActiveRouteKind.LAN_DIRECT,
                    activeBaseUrl = lanSpec.baseUrl,
                    lanDnsOverrideHost = if (lanSpec.mode == LanTargetMode.SPLIT_DNS_IP) lanSpec.publicHost else null,
                    lanDnsOverrideIp = if (lanSpec.mode == LanTargetMode.SPLIT_DNS_IP) lanSpec.resolvedIp else null,
                    latencyMs = if (prev.activeKind == ActiveRouteKind.LAN_DIRECT) prev.latencyMs else null,
                    lastProbedAtMs = prev.lastProbedAtMs,
                    probeDetails = prev.probeDetails
                )
            } else {
                ResolvedNetworkRoute(mode = mode, activeKind = ActiveRouteKind.PUBLIC_HTTPS, activeBaseUrl = publicUrl)
            }
            NetworkRouteMode.FORCE_TAILSCALE -> if (tsVpnOk && PkceHelper.isTrustedIntranetUrl(tsUrl)) {
                ResolvedNetworkRoute(
                    mode = mode,
                    activeKind = ActiveRouteKind.TAILSCALE,
                    activeBaseUrl = tsUrl,
                    latencyMs = if (prev.activeKind == ActiveRouteKind.TAILSCALE) prev.latencyMs else null,
                    lastProbedAtMs = prev.lastProbedAtMs,
                    probeDetails = prev.probeDetails
                )
            } else {
                ResolvedNetworkRoute(mode = mode, activeKind = ActiveRouteKind.PUBLIC_HTTPS, activeBaseUrl = publicUrl)
            }
            NetworkRouteMode.AUTO -> {
                // AUTO 模式若已有有效缓存路由则先沿用，否则安全起步于公网 HTTPS，等待异步探测完成
                if (prev.mode == NetworkRouteMode.AUTO && prev.lastProbedAtMs > 0L) {
                    prev
                } else {
                    ResolvedNetworkRoute(
                        mode = mode,
                        activeKind = ActiveRouteKind.PUBLIC_HTTPS,
                        activeBaseUrl = publicUrl
                    )
                }
            }
        }
        _currentRoute.value = next
    }

    fun resolveActiveBaseUrl(tokenManager: TokenManager): String {
        if (appContext == null) {
            return tokenManager.serverUrl
        }
        val current = _currentRoute.value
        val mode = tokenManager.routeMode
        return when (mode) {
            NetworkRouteMode.FORCE_PUBLIC -> tokenManager.serverUrl
            NetworkRouteMode.FORCE_LAN -> {
                val lanSpec = SmartNetworkSelector.parseLanTarget(tokenManager.lanAddress, tokenManager.serverUrl)
                lanSpec?.baseUrl ?: tokenManager.serverUrl
            }
            NetworkRouteMode.FORCE_TAILSCALE -> {
                val ts = tokenManager.intranetUrl
                if (PkceHelper.isTrustedIntranetUrl(ts) && tokenManager.isIntranetVpnCurrentlyVerified()) {
                    ts
                } else {
                    tokenManager.serverUrl
                }
            }
            NetworkRouteMode.AUTO -> {
                when (current.activeKind) {
                    ActiveRouteKind.LAN_DIRECT -> {
                        val lanSpec = SmartNetworkSelector.parseLanTarget(tokenManager.lanAddress, tokenManager.serverUrl)
                        lanSpec?.baseUrl ?: tokenManager.serverUrl
                    }
                    ActiveRouteKind.TAILSCALE -> {
                        val ts = tokenManager.intranetUrl
                        if (PkceHelper.isTrustedIntranetUrl(ts) && tokenManager.isIntranetVpnCurrentlyVerified()) {
                            ts
                        } else {
                            tokenManager.serverUrl
                        }
                    }
                    ActiveRouteKind.PUBLIC_HTTPS -> tokenManager.serverUrl
                }
            }
        }
    }

    fun onConfigChanged(context: Context? = appContext) {
        val ctx = context?.applicationContext ?: return
        appContext = ctx
        WebMusicNetwork.evictConnectionPool()
        applyImmediateBaseline(ctx)
        reprobeAsync("config-changed")
    }

    fun reprobeAsync(reason: String = "manual") {
        val ctx = appContext ?: return
        probeJob?.cancel()
        probeJob = scope.launch {
            runProbeInternal(ctx, reason)
        }
    }

    suspend fun probeNow(context: Context? = appContext): ResolvedNetworkRoute {
        val ctx = context?.applicationContext ?: appContext ?: return _currentRoute.value
        appContext = ctx
        return withContext(Dispatchers.IO) {
            runProbeInternal(ctx, "user-test")
        }
    }

    private fun registerNetworkCallbackIfNeeded(ctx: Context) {
        if (callbackRegistered) return
        synchronized(this) {
            if (callbackRegistered) return
            runCatching {
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
                cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = scheduleDebouncedReprobe("net-available")
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                        scheduleDebouncedReprobe("net-caps")
                    override fun onLost(network: Network) = scheduleDebouncedReprobe("net-lost")
                })
                callbackRegistered = true
            }
        }
    }

    private fun scheduleDebouncedReprobe(reason: String) {
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(800L)
            reprobeAsync(reason)
        }
    }

    private fun runProbeInternal(ctx: Context, reason: String): ResolvedNetworkRoute {
        val tm = TokenManager(ctx)
        val mode = tm.routeMode
        val publicUrl = tm.serverUrl
        val lanSpec = SmartNetworkSelector.parseLanTarget(tm.lanAddress, publicUrl)
        val tsUrl = tm.intranetUrl
        val tsVpnOk = tm.isIntranetVpnCurrentlyVerified()

        _currentRoute.value = _currentRoute.value.copy(isProbing = true)

        // 1. 探测局域网直连（严格 CA TLS + WebMusic 后端身份校验）
        val lanProbe: RouteProbeResult? = if (lanSpec != null) {
            probeWebMusicEndpoint(
                kind = ActiveRouteKind.LAN_DIRECT,
                targetDisplay = lanSpec.displayLabel,
                baseUrl = lanSpec.baseUrl,
                dnsOverrideHost = if (lanSpec.mode == LanTargetMode.SPLIT_DNS_IP) lanSpec.publicHost else null,
                dnsOverrideIp = if (lanSpec.mode == LanTargetMode.SPLIT_DNS_IP) lanSpec.resolvedIp else null,
                useVpnSocketFactory = false,
                connectTimeoutMs = 900L,
                readTimeoutMs = 1500L
            )
        } else if (tm.lanAddress.isNotBlank()) {
            RouteProbeResult(
                kind = ActiveRouteKind.LAN_DIRECT,
                targetDisplay = tm.lanAddress,
                reachable = false,
                latencyMs = null,
                detail = "格式不受信任（需内网 HTTPS 或私有 IP）"
            )
        } else null

        // 2. 探测 Tailscale（若为 HTTP CGNAT 必须先通过实时 VPN 路由校验）
        val tsProbe: RouteProbeResult? = if (PkceHelper.isTrustedIntranetUrl(tsUrl)) {
            if (!tsUrl.startsWith("https://", ignoreCase = true) && !tsVpnOk) {
                RouteProbeResult(
                    kind = ActiveRouteKind.TAILSCALE,
                    targetDisplay = TailscaleVpnGuard.extractHost(tsUrl) ?: tsUrl,
                    reachable = false,
                    latencyMs = null,
                    detail = "未检测到 Tailscale VPN 路由"
                )
            } else {
                probeWebMusicEndpoint(
                    kind = ActiveRouteKind.TAILSCALE,
                    targetDisplay = TailscaleVpnGuard.extractHost(tsUrl) ?: tsUrl,
                    baseUrl = tsUrl,
                    dnsOverrideHost = null,
                    dnsOverrideIp = null,
                    useVpnSocketFactory = true,
                    connectTimeoutMs = 1100L,
                    readTimeoutMs = 1800L
                )
            }
        } else null

        // 3. 探测公网 HTTPS（在自动且局域网已命中、且非用户手动测试时可跳过以节省冷启动开销）
        val shouldProbePublic = (reason == "user-test") ||
            mode == NetworkRouteMode.FORCE_PUBLIC ||
            (lanProbe?.reachable != true && tsProbe?.reachable != true)
        val publicProbe: RouteProbeResult? = if (shouldProbePublic) {
            probeWebMusicEndpoint(
                kind = ActiveRouteKind.PUBLIC_HTTPS,
                targetDisplay = TailscaleVpnGuard.extractHost(publicUrl) ?: publicUrl,
                baseUrl = publicUrl,
                dnsOverrideHost = null,
                dnsOverrideIp = null,
                useVpnSocketFactory = false,
                connectTimeoutMs = 2000L,
                readTimeoutMs = 2500L
            )
        } else null

        val resolved = SmartNetworkSelector.selectRoute(
            mode = mode,
            publicServerUrl = publicUrl,
            lanSpec = lanSpec,
            tailscaleUrl = tsUrl,
            tailscaleVpnAllowed = tsVpnOk,
            lanProbe = lanProbe,
            tailscaleProbe = tsProbe,
            publicProbe = publicProbe,
            nowMs = System.currentTimeMillis()
        )
        val prevRoute = _currentRoute.value
        _currentRoute.value = resolved
        if (prevRoute.activeKind != resolved.activeKind ||
            prevRoute.activeBaseUrl != resolved.activeBaseUrl ||
            prevRoute.lanDnsOverrideIp != resolved.lanDnsOverrideIp
        ) {
            WebMusicNetwork.evictConnectionPool()
        }
        runCatching {
            Log.i(
                SMART_NET_TAG,
                "reason=$reason mode=${resolved.mode.storageKey} active=${resolved.activeKind} base=${resolved.activeBaseUrl} " +
                    "lanIp=${resolved.lanDnsOverrideIp} latencyMs=${resolved.latencyMs}"
            )
        }
        return resolved
    }

    private fun probeWebMusicEndpoint(
        kind: ActiveRouteKind,
        targetDisplay: String,
        baseUrl: String,
        dnsOverrideHost: String?,
        dnsOverrideIp: String?,
        useVpnSocketFactory: Boolean,
        connectTimeoutMs: Long,
        readTimeoutMs: Long
    ): RouteProbeResult {
        val probeUrl = "${baseUrl.trimEnd('/')}/api/auth/config"
        val builder = OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)

        if (!dnsOverrideHost.isNullOrBlank() && !dnsOverrideIp.isNullOrBlank()) {
            builder.dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    return if (hostname.equals(dnsOverrideHost, ignoreCase = true)) {
                        listOf(InetAddress.getByName(dnsOverrideIp))
                    } else {
                        Dns.SYSTEM.lookup(hostname)
                    }
                }
            })
        }
        if (useVpnSocketFactory) {
            builder.socketFactory(TailscaleVpnGuard.createVpnPinnedSocketFactory())
        }

        val client = builder.build()
        val req = Request.Builder()
            .url(probeUrl)
            .header("Cache-Control", "no-cache")
            .get()
            .build()

        val t0 = System.nanoTime()
        return try {
            client.newCall(req).execute().use { resp ->
                val coldMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                val body = resp.body?.string()
                if (resp.isSuccessful && SmartNetworkSelector.isValidWebMusicAuthConfigBody(body)) {
                    // 复测同一条已建连 TLS Keep-Alive 通道的真实稳态业务 RTT（排除低功耗电视首次 TLS 握手 CPU 耗时干扰）
                    val warmMs = runCatching {
                        val tWarm = System.nanoTime()
                        client.newCall(req).execute().use { resp2 ->
                            resp2.body?.close()
                            if (resp2.isSuccessful) {
                                ((System.nanoTime() - tWarm) / 1_000_000L).coerceAtLeast(1L)
                            } else coldMs
                        }
                    }.getOrDefault(coldMs)
                    RouteProbeResult(
                        kind = kind,
                        targetDisplay = targetDisplay,
                        reachable = true,
                        latencyMs = warmMs,
                        detail = "HTTPS 校验通过 (稳态 ${warmMs}ms / 建连 ${coldMs}ms)"
                    )
                } else {
                    RouteProbeResult(
                        kind = kind,
                        targetDisplay = targetDisplay,
                        reachable = false,
                        latencyMs = coldMs,
                        detail = "HTTP ${resp.code} 身份校验未通过"
                    )
                }
            }
        } catch (e: Exception) {
            val simple = e.javaClass.simpleName
            RouteProbeResult(
                kind = kind,
                targetDisplay = targetDisplay,
                reachable = false,
                latencyMs = null,
                detail = "$simple: ${e.message?.take(60) ?: "不可达"}"
            )
        } finally {
            runCatching { client.connectionPool.evictAll() }
            runCatching { client.dispatcher.executorService.shutdown() }
        }
    }

    /**
     * 供全部 OkHttpClient（Retrofit API / Media3 / Coil 封面 / 离线下载 / LibVLC 桥接）共享的动态 DNS：
     * 局域网分流直连生效时，将公网域名精准解析至经过 CA TLS 校验的内网 IP，其余域名走系统 DNS。
     */
    fun createDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val route = _currentRoute.value
            val overrideHost = route.lanDnsOverrideHost
            val overrideIp = route.lanDnsOverrideIp
            if (route.activeKind == ActiveRouteKind.LAN_DIRECT &&
                !overrideHost.isNullOrBlank() &&
                !overrideIp.isNullOrBlank() &&
                hostname.equals(overrideHost, ignoreCase = true)
            ) {
                return listOf(InetAddress.getByName(overrideIp))
            }
            return Dns.SYSTEM.lookup(hostname)
        }
    }
}
