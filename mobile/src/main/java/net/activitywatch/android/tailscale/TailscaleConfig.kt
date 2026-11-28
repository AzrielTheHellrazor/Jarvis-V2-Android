package net.activitywatch.android.tailscale

import android.content.Context
import net.activitywatch.android.BuildConfig
import net.activitywatch.android.ensureDashboardApiKey
import java.net.InetAddress
import java.security.MessageDigest

object TailscaleConfig {
    const val API_PORT = 5605
    val DEFAULT_TOKEN: String = BuildConfig.AW_SYNC_TOKEN
    val MAC_IMPORT_URLS: List<String> = BuildConfig.AW_SYNC_URLS
        .split(",")
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    fun isTailscaleOrLoopback(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress) return true
        if (addr.isSiteLocalAddress) return true // Private LAN: 192.168.0.0/16, 10.0.0.0/8, 172.16.0.0/12
        val bytes = addr.address
        // Tailscale CGNAT range: 100.64.0.0/10
        return bytes.size == 4 &&
            (bytes[0].toInt() and 0xFF) == 100 &&
            (bytes[1].toInt() and 0xC0) == 64
    }

    fun isValidToken(context: Context, bearerToken: String?): Boolean {
        if (bearerToken.isNullOrEmpty()) return false
        if (constantTimeEquals(bearerToken, DEFAULT_TOKEN)) return true
        val dashboardKey = ensureDashboardApiKey(context)
        return dashboardKey.isNotEmpty() && constantTimeEquals(bearerToken, dashboardKey)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }
}
