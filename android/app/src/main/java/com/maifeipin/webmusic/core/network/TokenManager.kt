package com.maifeipin.webmusic.core.network

import android.content.Context
import android.content.SharedPreferences

class TokenManager(context: Context) {
    companion object {
        const val DEFAULT_PUBLIC_URL = "https://music.maifeipin.com"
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

    /** 是否启用 Tailscale 内网直连（仅允许 HTTPS 或 Tailscale 100.64.0.0/10 WireGuard 通道） */
    var useIntranet: Boolean
        get() = prefs.getBoolean("use_intranet", false)
        set(value) = prefs.edit().putBoolean("use_intranet", value).apply()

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
     * - 若关闭内网模式，使用公网 HTTPS serverUrl；
     * - 若内网地址为 HTTPS（如 Tailscale MagicDNS，形如 `https://<host>.ts.net`），直接使用；
     * - 若内网地址为 HTTP CGNAT，必须实时验证 Android 活跃 VPN 接口拥有 100.64.0.0/10 地址及覆盖路由；
     *   无法验证（例如处于运营商 CGNAT 且未开启 Tailscale VPN）时自动回退至公网 HTTPS。
     */
    val activeServerUrl: String
        get() {
            if (!useIntranet) return serverUrl
            val candidate = intranetUrl
            if (!PkceHelper.isTrustedIntranetUrl(candidate)) return serverUrl
            if (candidate.startsWith("https://", ignoreCase = true)) return candidate
            val host = TailscaleVpnGuard.extractHost(candidate) ?: return serverUrl
            return if (TailscaleVpnGuard.isHostRoutedOverTailscaleVpn(host, appContext)) {
                candidate
            } else {
                serverUrl
            }
        }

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
