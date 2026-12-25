package com.maifeipin.webmusic.core.network

import android.content.Context
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class Ipv4RouteEntry(
    val destinationIp: String,
    val prefixLength: Int,
    val isUnicast: Boolean
)

/**
 * Pure PKCE S256 & callback validation helpers (JVM unit-testable with zero Android framework dependency).
 */
object PkceHelper {
    private val secureRandom = SecureRandom()

    fun generateCodeVerifier(): String {
        val bytes = ByteArray(48)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun computeCodeChallenge(codeVerifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(codeVerifier.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a.isNullOrEmpty() || b.isNullOrEmpty()) return false
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    fun isAllowedPublicHttpsOrigin(url: String): Boolean {
        return try {
            val parsed = URI(url.trim())
            parsed.scheme.equals("https", ignoreCase = true) && !parsed.host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Checks whether a host literal belongs strictly to the Tailscale CGNAT range (100.64.0.0/10).
     * Note: IP range alone does NOT prove WireGuard encryption because ISPs also use 100.64.0.0/10;
     * callers must combine this with configured-target pinning and live Android VPN route verification.
     */
    fun isTailscaleCgnatIp(host: String?): Boolean {
        val ipv4 = parseIpv4ToLong(host) ?: return false
        val octet0 = ((ipv4 ushr 24) and 0xFFL).toInt()
        val octet1 = ((ipv4 ushr 16) and 0xFFL).toInt()
        return octet0 == 100 && octet1 in 64..127
    }

    fun parseIpv4ToLong(host: String?): Long? {
        if (host.isNullOrBlank()) return null
        val parts = host.trim().split(".")
        if (parts.size != 4) return null
        var acc = 0L
        for (p in parts) {
            val octet = p.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            acc = (acc shl 8) or octet.toLong()
        }
        return acc
    }

    fun ipv4CidrContains(networkIp: String?, prefixLength: Int, targetIp: String?): Boolean {
        if (prefixLength !in 0..32) return false
        val net = parseIpv4ToLong(networkIp) ?: return false
        val target = parseIpv4ToLong(targetIp) ?: return false
        if (prefixLength == 0) return true
        val mask = (0xFFFFFFFFL shl (32 - prefixLength)) and 0xFFFFFFFFL
        return (net and mask) == (target and mask)
    }

    /**
     * Evaluates Android VPN IPv4 routes using Longest Prefix Match (LPM).
     * Returns true ONLY when at least one route matches targetIp AND every route at the
     * longest matching prefix length is unicast (i.e., no more-specific or equal-prefix
     * RTN_THROW / exclusion route overrides it).
     */
    fun isIpv4RouteAllowedByLpm(routes: List<Ipv4RouteEntry>, targetIp: String?): Boolean {
        if (targetIp.isNullOrBlank() || parseIpv4ToLong(targetIp) == null) return false
        val matching = routes.filter { r -> ipv4CidrContains(r.destinationIp, r.prefixLength, targetIp) }
        if (matching.isEmpty()) return false
        val longestPrefix = matching.maxOf { it.prefixLength }
        val bestRoutes = matching.filter { it.prefixLength == longestPrefix }
        return bestRoutes.isNotEmpty() && bestRoutes.all { it.isUnicast }
    }

    /**
     * Validates syntactically allowed intranet URLs for user configuration:
     * - Preferred: HTTPS (e.g. Tailscale HTTPS MagicDNS https://<host>.ts.net)
     * - Conditional: HTTP to a Tailscale CGNAT IP (requires live VPN verification before sending Bearer tokens).
     */
    fun isTrustedIntranetUrl(url: String): Boolean {
        return try {
            val parsed = URI(url.trim())
            val scheme = parsed.scheme ?: return false
            val host = parsed.host ?: return false
            when {
                scheme.equals("https", ignoreCase = true) -> host.isNotBlank()
                scheme.equals("http", ignoreCase = true) -> isTailscaleCgnatIp(host)
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Enforces transport security before attaching an admin Bearer token:
     * - HTTPS is always allowed (TLS-protected).
     * - HTTP is ONLY allowed when the host is in 100.64.0.0/10, matches the explicitly configured
     *   intranet host, AND live VPN route verification confirms traffic traverses a Tailscale VPN interface.
     */
    fun isTrustedBearerTarget(
        scheme: String?,
        host: String?,
        configuredIntranetHost: String? = null,
        isVpnRouteVerified: (String) -> Boolean = { false }
    ): Boolean {
        if (scheme.isNullOrBlank() || host.isNullOrBlank()) return false
        if (scheme.equals("https", ignoreCase = true)) return true
        if (scheme.equals("http", ignoreCase = true)) {
            if (!isTailscaleCgnatIp(host)) return false
            if (configuredIntranetHost.isNullOrBlank() || !host.equals(configuredIntranetHost, ignoreCase = true)) {
                return false
            }
            return isVpnRouteVerified(host)
        }
        return false
    }

    fun isMatchingRedirectUri(redirectUriStr: String, expectedPublicServerUrl: String): Boolean {
        return try {
            val uri = URI(redirectUriStr)
            val expected = URI(expectedPublicServerUrl.trim())
            uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrBlank() &&
                uri.host.equals(expected.host, ignoreCase = true) &&
                uri.path == "/android/oauth2redirect"
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * Manages Pocket ID backend-mediated PKCE login via Chrome Custom Tabs and verified HTTPS App Links.
 * The APK never embeds a client_secret; all token exchanges happen server-side at /api/auth/oidc/android/exchange.
 */
object PocketIdOidcManager {
    private const val PENDING_FLOW_TTL_MS = 10 * 60 * 1000L

    fun isOidcCallbackUri(uri: Uri?): Boolean {
        if (uri == null) return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            uri.path == "/android/oauth2redirect"
    }

    suspend fun startLogin(
        context: Context,
        tokenManager: TokenManager,
        publicServerUrl: String
    ): Result<Unit> {
        val normalizedUrl = publicServerUrl.trim().trimEnd('/')
        if (!PkceHelper.isAllowedPublicHttpsOrigin(normalizedUrl)) {
            return Result.failure(IllegalArgumentException("Pocket ID 登录需要有效的 HTTPS 服务器地址"))
        }

        return try {
            val codeVerifier = PkceHelper.generateCodeVerifier()
            val codeChallenge = PkceHelper.computeCodeChallenge(codeVerifier)

            val anonApi = WebMusicNetwork.createAnonymousApi(normalizedUrl)
            val startRes = withContext(Dispatchers.IO) {
                anonApi.startAndroidOidc(AndroidOidcStartRequest(codeChallenge))
            }

            if (startRes.authorizationUrl.isBlank() || startRes.state.isBlank()) {
                return Result.failure(IllegalStateException("服务端未返回有效的授权地址"))
            }

            tokenManager.savePendingOidc(
                state = startRes.state,
                codeVerifier = codeVerifier,
                publicServerUrl = normalizedUrl,
                createdAtMs = System.currentTimeMillis()
            )

            withContext(Dispatchers.Main) {
                val customTabsIntent = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .build()
                customTabsIntent.launchUrl(context, Uri.parse(startRes.authorizationUrl))
            }
            Result.success(Unit)
        } catch (e: Exception) {
            tokenManager.clearPendingOidc()
            Result.failure(e)
        }
    }

    suspend fun completeCallback(
        tokenManager: TokenManager,
        callbackUri: Uri
    ): Result<AndroidOidcExchangeResponse> {
        val pending = tokenManager.readPendingOidc()
        // Always consume pending state immediately to guarantee single-use.
        tokenManager.clearPendingOidc()

        if (pending == null) {
            return Result.failure(IllegalStateException("未找到进行中的登录流程，请重新点击登录"))
        }

        if (System.currentTimeMillis() - pending.createdAtMs > PENDING_FLOW_TTL_MS) {
            return Result.failure(IllegalStateException("登录已超时，请重新点击登录"))
        }

        if (!PkceHelper.isMatchingRedirectUri(callbackUri.toString(), pending.publicServerUrl)) {
            return Result.failure(SecurityException("回调地址与当前服务器不匹配"))
        }

        val error = callbackUri.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            val msg = if (error == "access_denied") "您已取消登录或该账号无权访问" else "身份认证失败（$error）"
            return Result.failure(IllegalStateException(msg))
        }

        val code = callbackUri.getQueryParameter("code")
        val state = callbackUri.getQueryParameter("state")
        if (code.isNullOrBlank() || state.isNullOrBlank()) {
            return Result.failure(IllegalStateException("回调缺少必要参数，请重试"))
        }

        if (!PkceHelper.constantTimeEquals(state, pending.state)) {
            return Result.failure(SecurityException("登录状态校验失败，请重试"))
        }

        return try {
            val anonApi = WebMusicNetwork.createAnonymousApi(pending.publicServerUrl)
            val exchanged = withContext(Dispatchers.IO) {
                anonApi.exchangeAndroidOidc(
                    AndroidOidcExchangeRequest(
                        code = code,
                        state = state,
                        codeVerifier = pending.codeVerifier
                    )
                )
            }

            if (exchanged.token.isBlank()) {
                return Result.failure(IllegalStateException("服务端未签发有效会话令牌"))
            }

            tokenManager.token = exchanged.token
            tokenManager.username = exchanged.username?.ifBlank { "admin" } ?: "admin"
            tokenManager.tokenExpiresAtEpochSec = exchanged.expiresAtEpochSec ?: 0L
            Result.success(exchanged)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
