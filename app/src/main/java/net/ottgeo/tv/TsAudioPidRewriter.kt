package net.ottgeo.tv

import okhttp3.Interceptor
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * Zero-copy-friendly MPEG-TS PMT audio PID rewriter for multi-audio live HLS segments.
 * Every channel zap bumps [sessionId] so in-flight HTTP segments from a previous channel
 * can never pollute the new channel's state.
 */
class TsAudioPidRewriter(
    private val onSingleAudioDetected: (sessionId: Long, preferredLang: String) -> Unit,
    private val onMuxedTracksChanged: (sessionId: Long, langs: List<String>) -> Unit
) {
    @Volatile var sessionId: Long = 0L
        private set
    @Volatile var preferredAudioLang: String = "rus"
    @Volatile var isVod: Boolean = false
    @Volatile var muxedLangs: List<String> = emptyList()
        private set
    @Volatile var activeAudioIdx: Int = 0
    @Volatile var manualAudioSelected: Boolean = false
    @Volatile var segmentInspected: Boolean = false
        private set
    @Volatile private var singleAudioConfirmed: Boolean = false
    @Volatile private var noPmtCount: Int = 0

    private val crcTable: IntArray = IntArray(256).apply {
        for (i in 0 until 256) {
            var c = i shl 24
            for (j in 0 until 8) {
                c = if ((c and Int.MIN_VALUE) != 0) ((c shl 1) xor 0x04C11DB7) else (c shl 1)
            }
            this[i] = c
        }
    }

    fun resetForSession(newSessionId: Long) {
        sessionId = newSessionId
        isVod = false
        muxedLangs = emptyList()
        activeAudioIdx = 0
        manualAudioSelected = false
        segmentInspected = false
        singleAudioConfirmed = false
        noPmtCount = 0
    }

    fun advanceSessionKeepState(newSessionId: Long) {
        sessionId = newSessionId
    }

    fun selectManualAudioTrack(index: Int) {
        activeAudioIdx = index
        manualAudioSelected = true
    }

    fun createInterceptor(): Interceptor = Interceptor { chain ->
        val req = chain.request()
        val reqSession = sessionId
        val resp = chain.proceed(req)
        val body = resp.body ?: return@Interceptor resp
        if (!resp.isSuccessful) return@Interceptor resp

        // Zero-copy bypass for VOD and confirmed single-audio live channels
        if (isVod || singleAudioConfirmed) return@Interceptor resp

        val urlPath = req.url.encodedPath.lowercase()
        val mediaType = body.contentType()
        val mimeStr = (mediaType?.toString() ?: "").lowercase()
        if (isSkippableAsset(urlPath, mimeStr)) return@Interceptor resp

        val contentLen = body.contentLength()
        // Cap full-segment heap rewrite at 8 MB to prevent OOM on low-RAM Android TV boxes
        if (contentLen in 0L..375L || contentLen > MAX_SEGMENT_BYTES) {
            return@Interceptor resp
        }

        // Zero-copy 64 KB discovery peek before buffering full TS segment into heap
        if (!segmentInspected) {
            val peekLangs = try {
                val peekBytes = resp.peekBody(PEEK_BYTES).bytes()
                if (peekBytes.size >= 376) rewriteInPlace(peekBytes, dryRun = true) else emptyList()
            } catch (_: Exception) {
                emptyList()
            }
            if (reqSession != sessionId) return@Interceptor resp
            if (peekLangs.size == 1) {
                segmentInspected = true
                noPmtCount = 0
                singleAudioConfirmed = true
                if (!manualAudioSelected && preferredAudioLang.isNotEmpty()) {
                    onSingleAudioDetected(reqSession, preferredAudioLang)
                }
                return@Interceptor resp
            }
        }

        val bytes = body.bytes()
        if (reqSession != sessionId || bytes.size < 376) {
            return@Interceptor resp.newBuilder().body(bytes.toResponseBody(mediaType)).build()
        }

        val langs = try {
            rewriteInPlace(bytes, dryRun = false)
        } catch (_: Exception) {
            emptyList()
        }
        if (reqSession != sessionId) {
            return@Interceptor resp.newBuilder().body(bytes.toResponseBody(mediaType)).build()
        }

        val wasInspected = segmentInspected
        if (langs.isNotEmpty()) {
            segmentInspected = true
            noPmtCount = 0
            if (langs.size == 1) singleAudioConfirmed = true
        } else {
            val miss = noPmtCount + 1
            noPmtCount = miss
            if (miss >= 3) singleAudioConfirmed = true
        }

        if (langs.size > 1) {
            val changed = (muxedLangs != langs)
            muxedLangs = langs
            if (changed) onMuxedTracksChanged(reqSession, langs)
        } else if (!wasInspected && langs.size == 1 && !manualAudioSelected && preferredAudioLang.isNotEmpty()) {
            onSingleAudioDetected(reqSession, preferredAudioLang)
        }

        resp.newBuilder().body(bytes.toResponseBody(mediaType)).build()
    }

    private fun isSkippableAsset(urlPath: String, mimeStr: String): Boolean {
        return urlPath.contains(".m3u8") ||
            urlPath.contains(".key") ||
            urlPath.endsWith(".m4s") ||
            urlPath.endsWith(".mp4") ||
            urlPath.endsWith(".m4a") ||
            urlPath.endsWith(".m4v") ||
            urlPath.endsWith(".vtt") ||
            urlPath.endsWith(".srt") ||
            urlPath.endsWith(".jpg") ||
            urlPath.endsWith(".jpeg") ||
            urlPath.endsWith(".png") ||
            urlPath.endsWith(".webp") ||
            mimeStr.contains("mpegurl") ||
            mimeStr.startsWith("text/") ||
            mimeStr.contains("json") ||
            mimeStr.contains("xml") ||
            mimeStr.contains("mp4") ||
            mimeStr.startsWith("image/")
    }

    private fun crc32(bytes: ByteArray, start: Int, len: Int): Int {
        var crc = -1
        for (i in 0 until len) {
            val idx = ((crc ushr 24) xor (bytes[start + i].toInt() and 0xFF)) and 0xFF
            crc = (crc shl 8) xor crcTable[idx]
        }
        return crc
    }

    private fun isAudioStreamType(st: Int): Boolean {
        return st == 0x0F || st == 0x03 || st == 0x04 || st == 0x11 || st == 0x81 || st == 0x87
    }

    private fun matchLangPref(iso3: String, pref: String): Boolean {
        val a = iso3.trim().lowercase()
        val p = pref.trim().lowercase()
        if (a.isEmpty() || p.isEmpty()) return false
        if (a == p || a.startsWith(p) || p.startsWith(a)) return true
        return LANG_ALIASES[p] == a || LANG_ALIASES[a] == p
    }

    private fun rewriteInPlace(bytes: ByteArray, dryRun: Boolean): List<String> {
        val len = bytes.size
        var off = 0
        while (off + 376 < len && off < 1024 &&
            !((bytes[off].toInt() and 0xFF) == 0x47 &&
                (bytes[off + 188].toInt() and 0xFF) == 0x47 &&
                (bytes[off + 376].toInt() and 0xFF) == 0x47)
        ) {
            off++
        }
        if (off + 188 > len || (bytes[off].toInt() and 0xFF) != 0x47) return emptyList()

        var pmtPid = -1
        var detectedLangs: List<String> = emptyList()
        var i = off
        while (i + 188 <= len) {
            if ((bytes[i].toInt() and 0xFF) != 0x47) {
                i += 188
                continue
            }
            val b1 = bytes[i + 1].toInt() and 0xFF
            if ((b1 and 0x40) == 0) {
                i += 188
                continue
            }
            val pid = ((b1 and 0x1F) shl 8) or (bytes[i + 2].toInt() and 0xFF)
            val afc = (bytes[i + 3].toInt() ushr 4) and 0x03
            var idx = i + 4
            if (afc == 2) {
                i += 188
                continue
            }
            if (afc == 3) idx += 1 + (bytes[idx].toInt() and 0xFF)
            if (idx >= i + 188) {
                i += 188
                continue
            }

            if (pid == 0 && pmtPid < 0) {
                val sec0 = idx + 1 + (bytes[idx].toInt() and 0xFF)
                if (sec0 + 12 >= i + 188 || (bytes[sec0].toInt() and 0xFF) != 0x00) {
                    i += 188
                    continue
                }
                val slen0 = ((bytes[sec0 + 1].toInt() and 0x0F) shl 8) or (bytes[sec0 + 2].toInt() and 0xFF)
                var pos0 = sec0 + 8
                val end0 = minOf(sec0 + 3 + slen0 - 4, i + 188)
                while (pos0 + 4 <= end0) {
                    val prog = ((bytes[pos0].toInt() and 0xFF) shl 8) or (bytes[pos0 + 1].toInt() and 0xFF)
                    val pp = ((bytes[pos0 + 2].toInt() and 0x1F) shl 8) or (bytes[pos0 + 3].toInt() and 0xFF)
                    if (prog != 0) {
                        pmtPid = pp
                        break
                    }
                    pos0 += 4
                }
            } else if (pmtPid >= 0 && pid == pmtPid) {
                val sec = idx + 1 + (bytes[idx].toInt() and 0xFF)
                if (sec + 16 >= i + 188 || (bytes[sec].toInt() and 0xFF) != 0x02) {
                    i += 188
                    continue
                }
                val slen = ((bytes[sec + 1].toInt() and 0x0F) shl 8) or (bytes[sec + 2].toInt() and 0xFF)
                val secEnd = sec + 3 + slen
                if (secEnd > i + 188 || slen < 13) {
                    i += 188
                    continue
                }
                val progInfoLen = ((bytes[sec + 10].toInt() and 0x0F) shl 8) or (bytes[sec + 11].toInt() and 0xFF)
                var pos = sec + 12 + progInfoLen
                val crcPos = secEnd - 4
                val audioEntries = ArrayList<Int>()
                val entryLangs = ArrayList<String>()
                while (pos + 5 <= crcPos) {
                    val st = bytes[pos].toInt() and 0xFF
                    val esLen = ((bytes[pos + 3].toInt() and 0x0F) shl 8) or (bytes[pos + 4].toInt() and 0xFF)
                    if (isAudioStreamType(st)) {
                        audioEntries.add(pos)
                        var lg = ""
                        var dp = pos + 5
                        val dEnd = minOf(dp + esLen, crcPos)
                        while (dp + 2 <= dEnd) {
                            val dTag = bytes[dp].toInt() and 0xFF
                            val dLen = bytes[dp + 1].toInt() and 0xFF
                            if (dTag == 0x0A && dLen >= 3 && dp + 5 <= dEnd) {
                                lg = String(bytes, dp + 2, 3, Charsets.US_ASCII)
                                break
                            }
                            dp += 2 + dLen
                        }
                        entryLangs.add(lg)
                    }
                    pos += 5 + esLen
                }
                if (audioEntries.size > detectedLangs.size) detectedLangs = entryLangs
                if (!dryRun && audioEntries.size > 1) {
                    var targetIdx = activeAudioIdx
                    if (!manualAudioSelected && preferredAudioLang.isNotEmpty()) {
                        for (k in entryLangs.indices) {
                            if (matchLangPref(entryLangs[k], preferredAudioLang)) {
                                targetIdx = k
                                activeAudioIdx = k
                                break
                            }
                        }
                    }
                    if (targetIdx !in audioEntries.indices) targetIdx = 0
                    for (k in audioEntries.indices) {
                        if (k != targetIdx) bytes[audioEntries[k]] = 0x00.toByte()
                    }
                    val newCrc = crc32(bytes, sec, crcPos - sec)
                    bytes[crcPos] = ((newCrc ushr 24) and 0xFF).toByte()
                    bytes[crcPos + 1] = ((newCrc ushr 16) and 0xFF).toByte()
                    bytes[crcPos + 2] = ((newCrc ushr 8) and 0xFF).toByte()
                    bytes[crcPos + 3] = (newCrc and 0xFF).toByte()
                }
            }
            i += 188
        }
        return detectedLangs
    }

    companion object {
        private const val PEEK_BYTES = 65_536L
        private const val MAX_SEGMENT_BYTES = 8_000_000L
        private val LANG_ALIASES = mapOf(
            "ru" to "rus", "rus" to "ru",
            "en" to "eng", "eng" to "en",
            "uk" to "ukr", "ukr" to "uk",
            "ka" to "geo", "geo" to "ka", "kat" to "ka",
            "tr" to "tur", "tur" to "tr",
            "de" to "deu", "deu" to "de", "ger" to "de",
            "fr" to "fra", "fra" to "fr", "fre" to "fr"
        )
    }
}
