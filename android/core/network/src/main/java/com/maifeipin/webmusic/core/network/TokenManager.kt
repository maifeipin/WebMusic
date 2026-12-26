package com.maifeipin.webmusic.core.network

import android.content.Context
import android.content.SharedPreferences

class TokenManager(context: Context) {
    companion object {
        const val DEFAULT_PUBLIC_URL = "https://music.maifeipin.com"
        // 家庭局域网直连默认 IP（与公网同域名 CA TLS 443 分流，零明文凭据风险）
        const val DEFAULT_LAN_ADDRESS = "10.67.89.105"
        // WireGuard-encrypted Tailscale CGNAT address for media backend (never default to plain LAN HTTP)
        const val DEFAULT_INTRANET_URL = "http://100.115.42.126:5080"

        fun normalizePublicUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return DEFAULT_PUBLIC_URL
            val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                trimmed
            } else {
                "https://$trimmed"
            }
            return if (PkceHelper.isAllowedPublicHttpsOrigin(withScheme)) withScheme else DEFAULT_PUBLIC_URL
        }

        fun normalizeIntranetUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return DEFAULT_INTRANET_URL
            val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                trimmed
            } else {
                "http://$trimmed"
            }
            return withScheme
        }
    }

    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("webmusic_auth_prefs", Context.MODE_PRIVATE)

    init {
        TailscaleVpnGuard.init(appContext)
        TailscaleVpnGuard.registerConfiguredIntranetHostProvider {
            TailscaleVpnGuard.extractHost(intranetUrl)
        }
    }

    var serverUrl: String
        get() {
            val stored = prefs.getString("server_url", DEFAULT_PUBLIC_URL) ?: DEFAULT_PUBLIC_URL
            return if (PkceHelper.isAllowedPublicHttpsOrigin(stored)) stored else DEFAULT_PUBLIC_URL
        }
        set(value) {
            val normalized = normalizePublicUrl(value)
            val current = prefs.getString("server_url", null)
            if (current != null && current != normalized) {
                // 切换新服务器地址时，自动清除旧凭据
                clear()
            }
            prefs.edit().putString("server_url", normalized).apply()
        }

    /**
     * 智能网络选路模式（AUTO / FORCE_LAN / FORCE_TAILSCALE / FORCE_PUBLIC）。
     * 默认 AUTO：按 局域网直连 → Tailscale → 公网 HTTPS 自动探测，兼容存量配置。
     */
    var routeMode: NetworkRouteMode
        get() {
            val stored = prefs.getString("network_route_mode", null)
            return if (stored != null) {
                NetworkRouteMode.fromKey(stored)
            } else {
                NetworkRouteMode.AUTO
            }
        }
        set(value) {
            prefs.edit()
                .putString("network_route_mode", value.storageKey)
                .putBoolean("use_intranet", value == NetworkRouteMode.FORCE_TAILSCALE || value == NetworkRouteMode.FORCE_LAN)
                .apply()
        }

    /** 局域网直连目标地址（支持私有 IPv4 走同域名 TLS 443 分流，或独立局域网 HTTPS 域名；拒绝普通明文 HTTP） */
    var lanAddress: String
        get() = prefs.getString("lan_address", DEFAULT_LAN_ADDRESS)?.trim() ?: DEFAULT_LAN_ADDRESS
        set(value) {
            val trimmed = value.trim().trimEnd('/')
            if (trimmed.isEmpty() || SmartNetworkSelector.parseLanTarget(trimmed, serverUrl) != null) {
                prefs.edit().putString("lan_address", trimmed).apply()
            }
        }

    /** 兼容旧开关语义：反映当前是否偏好非公网直连（含自动模式已命中局域网/Tailscale 或手动强制模式） */
    var useIntranet: Boolean
        get() {
            val mode = routeMode
            return when (mode) {
                NetworkRouteMode.FORCE_PUBLIC -> false
                NetworkRouteMode.FORCE_LAN, NetworkRouteMode.FORCE_TAILSCALE -> true
                NetworkRouteMode.AUTO -> SmartNetworkRouter.currentRoute.value.activeKind != ActiveRouteKind.PUBLIC_HTTPS
            }
        }
        set(value) {
            routeMode = if (value) NetworkRouteMode.FORCE_TAILSCALE else NetworkRouteMode.AUTO
        }

    /** Tailscale 内网直连地址（拒绝普通局域网明文 HTTP 承载管理员令牌） */
    var intranetUrl: String
        get() {
            val stored = prefs.getString("intranet_url", DEFAULT_INTRANET_URL) ?: DEFAULT_INTRANET_URL
            return if (PkceHelper.isTrustedIntranetUrl(stored)) stored else DEFAULT_INTRANET_URL
        }
        set(value) {
            val normalized = normalizeIntranetUrl(value)
            if (PkceHelper.isTrustedIntranetUrl(normalized)) {
                prefs.edit().putString("intranet_url", normalized).apply()
            }
        }

    /**
     * 当前实际发起网络请求的基地址：
     * 委托 SmartNetworkRouter 统一路由（局域网 HTTPS 分流 / 独立内网 HTTPS / Tailscale VPN / 公网 HTTPS）。
     * 注意：本地离线库、观看进度、缓存键的 serverHash 始终使用 canonical [serverUrl]，确保内外网切换零数据分裂。
     */
    val activeServerUrl: String
        get() = SmartNetworkRouter.resolveActiveBaseUrl(this)

    fun isIntranetVpnCurrentlyVerified(): Boolean {
        val candidate = intranetUrl
        if (candidate.startsWith("https://", ignoreCase = true)) return true
        val host = TailscaleVpnGuard.extractHost(candidate) ?: return false
        return TailscaleVpnGuard.isHostRoutedOverTailscaleVpn(host, appContext)
    }

    var token: String?
        get() = prefs.getString("jwt_token", null)
        set(value) = prefs.edit().putString("jwt_token", value).apply()

    var tokenExpiresAtEpochSec: Long
        get() = prefs.getLong("token_expires_at_epoch_sec", 0L)
        set(value) = prefs.edit().putLong("token_expires_at_epoch_sec", value).apply()

    var username: String?
        get() = prefs.getString("username", null)
        set(value) = prefs.edit().putString("username", value).apply()

    // Persisted in-flight Pocket ID OIDC PKCE state (survives Activity recreation while Custom Tabs is open)
    fun savePendingOidc(state: String, codeVerifier: String, publicServerUrl: String, createdAtMs: Long) {
        prefs.edit()
            .putString("oidc_pending_state", state)
            .putString("oidc_pending_verifier", codeVerifier)
            .putString("oidc_pending_server_url", publicServerUrl.trimEnd('/'))
            .putLong("oidc_pending_created_at_ms", createdAtMs)
            .apply()
    }

    fun readPendingOidc(): PendingOidcState? {
        val state = prefs.getString("oidc_pending_state", null) ?: return null
        val verifier = prefs.getString("oidc_pending_verifier", null) ?: return null
        val url = prefs.getString("oidc_pending_server_url", null) ?: return null
        val createdAtMs = prefs.getLong("oidc_pending_created_at_ms", 0L)
        return PendingOidcState(state, verifier, url, createdAtMs)
    }

    fun clearPendingOidc() {
        prefs.edit()
            .remove("oidc_pending_state")
            .remove("oidc_pending_verifier")
            .remove("oidc_pending_server_url")
            .remove("oidc_pending_created_at_ms")
            .apply()
    }

    fun clear() {
        prefs.edit()
            .remove("jwt_token")
            .remove("token_expires_at_epoch_sec")
            .remove("username")
            .remove("oidc_pending_state")
            .remove("oidc_pending_verifier")
            .remove("oidc_pending_server_url")
            .remove("oidc_pending_created_at_ms")
            .apply()
    }
}

data class PendingOidcState(
    val state: String,
    val codeVerifier: String,
    val publicServerUrl: String,
    val createdAtMs: Long
)
