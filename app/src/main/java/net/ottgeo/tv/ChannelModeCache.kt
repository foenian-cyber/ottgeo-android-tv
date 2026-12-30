package net.ottgeo.tv

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe, TTL-bounded per-channel fallback mode cache.
 * Remembers only verified fallback modes (VLC_HW / VLC_SW) so healthy channels always stay on ExoPlayer HW.
 */
class ChannelModeCache(context: Context) {

    enum class CachedMode(val code: String) {
        VLC_HW("vhw"),
        VLC_SW("vsw");

        companion object {
            fun fromCode(code: String): CachedMode? {
                return when (code) {
                    VLC_HW.code -> VLC_HW
                    VLC_SW.code -> VLC_SW
                    else -> null
                }
            }
        }
    }

    private data class Entry(val mode: CachedMode, val expiresAtMs: Long)

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val map = ConcurrentHashMap<String, Entry>()

    init {
        load()
    }

    private fun load() {
        try {
            // Purge legacy permanent-poisoning keys once
            val editor = prefs.edit()
            var dirty = false
            for (legacy in LEGACY_KEYS) {
                if (prefs.contains(legacy)) {
                    editor.remove(legacy)
                    dirty = true
                }
            }
            if (dirty) editor.apply()

            val now = System.currentTimeMillis()
            val saved = prefs.getStringSet(KEY_ENGINE_CACHE, null) ?: return
            for (raw in saved) {
                // Format: "<mode>|<expiresAtMs>|<channelKey>"
                val p1 = raw.indexOf('|')
                if (p1 <= 0) continue
                val p2 = raw.indexOf('|', p1 + 1)
                if (p2 <= p1 + 1) continue
                val mode = CachedMode.fromCode(raw.substring(0, p1)) ?: continue
                val exp = raw.substring(p1 + 1, p2).toLongOrNull() ?: continue
                val key = raw.substring(p2 + 1)
                if (key.isNotEmpty() && exp > now) {
                    map[key] = Entry(mode, exp)
                }
            }
        } catch (_: Exception) {}
    }

    private fun persist() {
        try {
            val now = System.currentTimeMillis()
            // Prune expired entries first
            val iter = map.entries.iterator()
            while (iter.hasNext()) {
                val e = iter.next()
                if (e.value.expiresAtMs <= now) iter.remove()
            }
            // Enforce bounded size by evicting earliest-expiring entries
            if (map.size > MAX_ENTRIES) {
                val overflow = map.entries
                    .sortedBy { it.value.expiresAtMs }
                    .take(map.size - KEEP_ENTRIES)
                for (item in overflow) {
                    map.remove(item.key)
                }
            }
            val encoded = HashSet<String>(map.size)
            for ((k, v) in map) {
                encoded.add("${v.mode.code}|${v.expiresAtMs}|$k")
            }
            prefs.edit().putStringSet(KEY_ENGINE_CACHE, encoded).apply()
        } catch (_: Exception) {}
    }

    fun get(channelKey: String): CachedMode? {
        if (channelKey.isEmpty()) return null
        val entry = map[channelKey] ?: return null
        if (entry.expiresAtMs <= System.currentTimeMillis()) {
            map.remove(channelKey)
            return null
        }
        return entry.mode
    }

    fun hasVlcKey(channelKey: String): Boolean = get(channelKey) != null

    fun put(channelKey: String, mode: CachedMode) {
        if (channelKey.isEmpty()) return
        val exp = System.currentTimeMillis() + TTL_MS
        val prev = map.put(channelKey, Entry(mode, exp))
        if (prev == null || prev.mode != mode || (exp - prev.expiresAtMs) > REFRESH_PERSIST_MS) {
            persist()
        }
    }

    fun remove(channelKey: String) {
        if (channelKey.isEmpty()) return
        if (map.remove(channelKey) != null) {
            persist()
        }
    }

    fun clear() {
        map.clear()
        try {
            prefs.edit().remove(KEY_ENGINE_CACHE).apply()
        } catch (_: Exception) {}
    }

    companion object {
        private const val PREFS_NAME = "ottgeo_prefs"
        private const val KEY_ENGINE_CACHE = "engine_mode_cache_v1"
        private val LEGACY_KEYS = arrayOf(
            "sw_video_keys_v3",
            "sw_video_keys_v4",
            "vlc_video_keys_v1",
            "vlc_video_keys_v2"
        )
        private const val TTL_MS = 12L * 60L * 60L * 1000L // 12 hours
        private const val REFRESH_PERSIST_MS = 30L * 60L * 1000L
        private const val MAX_ENTRIES = 120
        private const val KEEP_ENTRIES = 96
    }
}
