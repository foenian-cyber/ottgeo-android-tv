package net.ottgeo.tv

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build

/**
 * URL validation, SSRF defense, canonical channel keys, and low-RAM device detection.
 */
object StreamSecurity {
    const val ALLOWED_PORTAL_HOST = "msx.ottgeo.net"

    private val NUMERIC_OR_HEX_HOST = Regex("^(0x[0-9a-f]+|\\d+)$", RegexOption.IGNORE_CASE)
    private val IPV4_PATTERN = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

    fun isAllowedPortalUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val uri = Uri.parse(url)
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host.equals(ALLOWED_PORTAL_HOST, ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    fun isPrivateOrBlockedHost(rawHost: String): Boolean {
        val h = rawHost.trim().lowercase().removePrefix("[").removeSuffix("]")
        if (h.isBlank()) return true
        if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal")) {
            return true
        }
        if (NUMERIC_OR_HEX_HOST.matches(h)) return true
        if (h.contains(":")) {
            return h == "::" ||
                h == "::1" ||
                h.startsWith("fe80:") ||
                h.startsWith("fc") ||
                h.startsWith("fd") ||
                h.startsWith("::ffff:")
        }
        val m = IPV4_PATTERN.matchEntire(h)
        if (m != null) {
            val a = m.groupValues[1].toInt()
            val b = m.groupValues[2].toInt()
            val c = m.groupValues[3].toInt()
            val d = m.groupValues[4].toInt()
            if (a > 255 || b > 255 || c > 255 || d > 255) return true
            if (a == 0 || a == 10 || a == 127) return true
            if (a == 100 && b in 64..127) return true // CGNAT
            if (a == 169 && b == 254) return true // Link-local / Cloud metadata
            if (a == 172 && b in 16..31) return true // RFC1918
            if (a == 192 && b == 168) return true // RFC1918
            if (a >= 224) return true // Multicast / Reserved
        }
        return false
    }

    fun isSafePublicHttpUrl(raw: String): Boolean {
        val uri = try {
            Uri.parse(raw)
        } catch (_: Exception) {
            null
        } ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase()?.trim() ?: ""
        if ((scheme != "http" && scheme != "https") || host.isBlank()) return false
        if (!uri.userInfo.isNullOrEmpty()) return false
        if (isPrivateOrBlockedHost(host)) return false
        return true
    }

    fun channelKeyFromUrl(url: String): String {
        return url.trim().substringBefore("?").lowercase()
    }

    fun isLowRamDevice(context: Context): Boolean {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val lowRamFlag = Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT && (am?.isLowRamDevice == true)
            val memClassLow = (am?.memoryClass ?: 256) <= 192
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            val totalLow = mi.totalMem in 1L..(2200L * 1024L * 1024L)
            lowRamFlag || memClassLow || totalLow
        } catch (_: Exception) {
            false
        }
    }
}
