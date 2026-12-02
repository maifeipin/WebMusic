package com.maifeipin.webmusic.core.network

import android.content.Context
import android.content.SharedPreferences

class TokenManager(context: Context) {
    companion object {
        const val DEFAULT_PUBLIC_URL = "https://music.maifeipin.com"
        const val DEFAULT_INTRANET_URL = "http://192.168.1.100:5080"

        fun normalizeIntranetUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return DEFAULT_INTRANET_URL
            return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                trimmed
            } else {
                "http://$trimmed"
            }
        }
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences("webmusic_auth_prefs", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString("server_url", DEFAULT_PUBLIC_URL) ?: DEFAULT_PUBLIC_URL
        set(value) {
            val normalized = value.trimEnd('/')
            val current = prefs.getString("server_url", null)
            if (current != null && current != normalized) {
                // 切换新服务器地址时，自动清除旧凭据
                clear()
            }
            prefs.edit().putString("server_url", normalized).apply()
        }

    /** 是否启用内网直连（绕过公网反代与 Nginx，直接访问后端端口；不清除登录态与离线库归属） */
    var useIntranet: Boolean
        get() = prefs.getBoolean("use_intranet", false)
        set(value) = prefs.edit().putBoolean("use_intranet", value).apply()

    /** 内网直连地址（默认 Tailscale 直连后端 5080 端口，绕过双层 Nginx 缓冲） */
    var intranetUrl: String
        get() = prefs.getString("intranet_url", DEFAULT_INTRANET_URL) ?: DEFAULT_INTRANET_URL
        set(value) = prefs.edit().putString("intranet_url", normalizeIntranetUrl(value)).apply()

    /** 当前实际发起网络请求的基地址（网络层用它；本地离线库/缓存归属仍固定用 serverUrl） */
    val activeServerUrl: String
        get() = if (useIntranet && intranetUrl.isNotBlank()) intranetUrl else serverUrl

    var token: String?
        get() = prefs.getString("jwt_token", null)
        set(value) = prefs.edit().putString("jwt_token", value).apply()

    var username: String?
        get() = prefs.getString("username", null)
        set(value) = prefs.edit().putString("username", value).apply()

    fun clear() {
        prefs.edit().remove("jwt_token").remove("username").apply()
    }
}
