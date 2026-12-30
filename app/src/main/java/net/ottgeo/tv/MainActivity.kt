package net.ottgeo.tv

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.PictureInPictureParams
import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioAttributes as SysAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Rational
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.AspectRatioFrameLayout
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private data class TsMuxedAudioTrack(val lang: String, val codec: String)

    private lateinit var rootContainer: FrameLayout
    private lateinit var videoAspectFrame: AspectRatioFrameLayout
    private lateinit var exoSurfaceView: SurfaceView
    private lateinit var vlcVideoLayout: VLCVideoLayout
    private lateinit var webView: WebView
    private lateinit var splashOverlay: LinearLayout
    private lateinit var splashStatusText: TextView
    private lateinit var errorOverlay: LinearLayout
    private lateinit var errorTitleText: TextView
    private lateinit var errorDetailText: TextView
    private lateinit var btnRetry: Button
    private lateinit var btnExit: Button

    @Volatile private var portalLoadFinished = false
    @Volatile private var portalHasError = false
    @Volatile private var portalErrorIsTimeout = false
    private var pausedAtMs: Long = 0L
    @Volatile private var isWebViewRecreating = false

    private var exoPlayer: ExoPlayer? = null
    private var libVlc: LibVLC? = null
    private var vlcPlayer: VlcMediaPlayer? = null
    private val vlcExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    @Volatile private var isVlcActive: Boolean = false
    @Volatile private var vlcFirstFrameRendered: Boolean = false
    @Volatile private var vlcIsBuffering: Boolean = false
    @Volatile private var vlcTriedInSession: Boolean = false
    @Volatile private var vlcPlayingSeq: Int = -1
    @Volatile private var activeVlcSeq: Int = -1
    @Volatile private var vlcFromFallback: Boolean = false
    @Volatile private var vlcUsedSoftwareDecode: Boolean = false
    @Volatile private var vlcPlayStartTimeMs: Long = -1L
    @Volatile private var vlcSawVout: Boolean = false
    @Volatile private var pendingVlcKey: String? = null
    @Volatile private var vlcViewsAttached: Boolean = false
    @Volatile private var vlcAttachGen: Int = 0
    @Volatile private var vlcRebufferBoostMs: Int = 0
    private val vlcInitLock = Any()

    private val vlcVideoChannelKeys = ConcurrentHashMap<String, Long>()
    private val swVideoChannelKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private var okHttpClient: OkHttpClient? = null
    private var hlsOkHttpClient: OkHttpClient? = null
    private var otaOkHttpClient: OkHttpClient? = null
    @Volatile private var tsMuxedTracks: List<TsMuxedAudioTrack> = emptyList()
    @Volatile private var tsActiveAudioIdx: Int = 0
    @Volatile private var tsManualAudioSelected: Boolean = false
    @Volatile private var tsSegmentInspected: Boolean = false
    @Volatile private var tsSingleAudioConfirmed: Boolean = false
    private val tsNoPmtCount = AtomicInteger(0)
    @Volatile private var jsPaused: Boolean = false
    @Volatile private var needsReprepareOnResume: Boolean = false
    @Volatile private var resumePositionMs: Long = C.TIME_UNSET
    @Volatile private var currentPlayIsHls: Boolean = false
    @Volatile private var cachedIsVod: Boolean = false
    @Volatile private var currentPlayReferer: String? = null
    @Volatile private var stoppedByLifecycle: Boolean = false
    @Volatile private var activePreparedSeq: Int = -1
    @Volatile private var hwFreezeCheckSeq: Int = -1
    @Volatile private var readyProbeStartPosMs: Long = -1L
    @Volatile private var readyProbeStartWallMs: Long = 0L
    @Volatile private var hwTriedInSession: Boolean = false
    @Volatile private var swTriedInSession: Boolean = false
    @Volatile private var pendingSwVideoKey: String? = null
    private val isApkDownloading = AtomicBoolean(false)
    @Volatile private var pendingInstallApk: File? = null

    private var vlcAudioFocusRequest: Any? = null
    @Volatile private var vlcAudioFocusHeld: Boolean = false
    @Volatile private var vlcNoisyReceiverRegistered: Boolean = false

    private val tsCrcTable: IntArray = IntArray(256).apply {
        for (i in 0 until 256) {
            var c = i shl 24
            for (j in 0 until 8) {
                c = if ((c and Int.MIN_VALUE) != 0) ((c shl 1) xor 0x04C11DB7) else (c shl 1)
            }
            this[i] = c
        }
    }
    private var hlsMediaSourceFactory: HlsMediaSource.Factory? = null
    private var defaultMediaSourceFactory: DefaultMediaSourceFactory? = null
    @Volatile private var playerUsesSoftwareVideo = false

    @Volatile private var isPipMode = false
    private var pipModeBeforeSystemPip = false
    private var lastPipRect: FloatArray? = null
    @Volatile private var isPlayingActive = false
    @Volatile private var firstFrameRendered = false
    @Volatile private var currentPlayUrl: String = ""
    @Volatile private var currentPlaySeq: Int = 0
    private var currentResizeMode: Int = AspectRatioFrameLayout.RESIZE_MODE_FIT
    @Volatile private var preferredAudioLang: String = "rus"
    @Volatile private var lastAspectRatio: Float = 0f
    @Volatile private var videoDecoderMode: String = "auto"

    @Volatile private var cachedBufferSec: Double = 0.0
    @Volatile private var cachedPositionSec: Double = 0.0
    @Volatile private var cachedDurationSec: Double = 0.0
    @Volatile private var cachedFps: Float = 0f
    @Volatile private var cachedAudioTracksJson: String = "[]"
    @Volatile private var lastReportedBitrateBps: Int = 0
    private var lastTelemetryRenderedFrames: Int = -1
    private var lastTelemetryPosMs: Long = -1L
    private var midStreamVideoFrozenTicks: Int = 0

    private var pendingExoSurfaceCallback: SurfaceHolder.Callback? = null
    private var pendingExoSurfaceTimeout: Runnable? = null
    private var pendingVlcLayoutListener: View.OnLayoutChangeListener? = null
    private var pendingVlcAttachFallback: Runnable? = null
    private var pendingVlcVoutReadyRunnable: Runnable? = null
    private var pendingHideOverlaysRunnable: Runnable? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hwFreezeCheckRunnable = Runnable {
        checkHardwareDecoderHang()
    }
    private val vlcIdleReleaseRunnable = Runnable {
        if (!isVlcActive) {
            releaseVlcInstanceAsync()
        }
    }
    private val vlcStartWatchdogRunnable = Runnable {
        if (isPlayingActive && isVlcActive && !vlcFirstFrameRendered && !jsPaused && activeVlcSeq == currentPlaySeq) {
            val badKey = pendingVlcKey ?: channelKeyFromUrl(currentPlayUrl)
            val fromFallback = vlcFromFallback
            pendingVlcKey = null
            if (badKey.isNotEmpty() && vlcVideoChannelKeys.remove(badKey) != null) {
                saveVlcVideoKeys()
            }
            stopVlcOnFatalError()
            val errLabel = if (fromFallback) {
                "ვიდეო გამოსახულება ვერ ჩაირთო (Exo NO_VIDEO)"
            } else {
                "ვიდეო გამოსახულება ვერ ჩაირთო (VLC TIMEOUT)"
            }
            val msg = JSONObject.quote(errLabel)
            evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
        }
    }
    private val bootTimeoutRunnable = Runnable {
        if (!portalLoadFinished && !portalHasError) {
            showPortalError(
                "სერვერი არ პასუხობს (დრო ამოიწურა)",
                "შეამოწმეთ ინტერნეტი ან DNS პარამეტრები (1.1.1.1 / 8.8.8.8)",
                isTimeout = true
            )
        }
    }
    private val telemetryTicker = object : Runnable {
        override fun run() {
            val p = exoPlayer
            if (isPlayingActive && !isVlcActive && p != null) {
                try {
                    val curPosMs = p.currentPosition.coerceAtLeast(0L)
                    val fwdMs = (p.bufferedPosition - curPosMs).coerceAtLeast(0L)
                    cachedBufferSec = fwdMs / 1000.0
                    cachedPositionSec = curPosMs / 1000.0
                    val durMs = p.duration
                    cachedDurationSec = if (durMs > 0L && durMs != C.TIME_UNSET) durMs / 1000.0 else 0.0
                    val vf = p.videoFormat
                    if (vf != null && vf.frameRate > 0f) {
                        cachedFps = vf.frameRate
                    }
                    val vBitrate = vf?.let { f ->
                        when {
                            f.bitrate > 0 -> f.bitrate
                            f.averageBitrate > 0 -> f.averageBitrate
                            f.peakBitrate > 0 -> f.peakBitrate
                            else -> 0
                        }
                    } ?: 0
                    val aBitrate = p.audioFormat?.let { if (it.bitrate > 0) it.bitrate else 0 } ?: 0
                    val totalBps = vBitrate + aBitrate
                    if (totalBps > 0 && kotlin.math.abs(totalBps - lastReportedBitrateBps) >= 64_000) {
                        lastReportedBitrateBps = totalBps
                        evalJs("if(window.onAndroidPlayerBitrate)onAndroidPlayerBitrate($totalBps);")
                    }
                    if (firstFrameRendered && !jsPaused && p.playbackState == Player.STATE_READY && p.playWhenReady && p.videoFormat != null) {
                        val rendered = p.videoDecoderCounters?.renderedOutputBufferCount ?: -1
                        if (rendered >= 0 && lastTelemetryRenderedFrames >= 0 && lastTelemetryPosMs >= 0L) {
                            val posAdvanced = (curPosMs - lastTelemetryPosMs) >= 500L
                            if (posAdvanced && rendered == lastTelemetryRenderedFrames) {
                                midStreamVideoFrozenTicks++
                                if (midStreamVideoFrozenTicks >= 6) {
                                    midStreamVideoFrozenTicks = 0
                                    handleMidStreamVideoFreeze()
                                    return
                                }
                            } else {
                                midStreamVideoFrozenTicks = 0
                            }
                        }
                        if (rendered >= 0) lastTelemetryRenderedFrames = rendered
                        lastTelemetryPosMs = curPosMs
                    } else {
                        midStreamVideoFrozenTicks = 0
                        lastTelemetryRenderedFrames = -1
                        lastTelemetryPosMs = -1L
                    }
                } catch (_: Exception) {}
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val vlcAudioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (!isVlcActive || !isPlayingActive) return@OnAudioFocusChangeListener
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                val vp = vlcPlayer
                val seq = activeVlcSeq
                abandonVlcAudioFocus()
                if (vp != null && seq > 0) {
                    submitVlcTask {
                        if (seq == activeVlcSeq && isVlcActive) {
                            try { vp.pause() } catch (_: Exception) {}
                        }
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                val vp = vlcPlayer ?: return@OnAudioFocusChangeListener
                val seq = activeVlcSeq
                if (seq > 0) {
                    submitVlcTask {
                        if (seq == activeVlcSeq && isVlcActive) {
                            try { vp.pause() } catch (_: Exception) {}
                        }
                    }
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (!jsPaused) {
                    val vp = vlcPlayer ?: return@OnAudioFocusChangeListener
                    val seq = activeVlcSeq
                    if (seq > 0) {
                        submitVlcTask {
                            if (seq == activeVlcSeq && isVlcActive && !jsPaused) {
                                try { vp.play() } catch (_: Exception) {}
                            }
                        }
                    }
                }
            }
        }
    }

    private val vlcNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && isVlcActive && isPlayingActive) {
                val vp = vlcPlayer ?: return
                val seq = activeVlcSeq
                if (seq > 0) {
                    submitVlcTask {
                        if (seq == activeVlcSeq && isVlcActive) {
                            try { vp.pause() } catch (_: Exception) {}
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val PORTAL_URL = "https://msx.ottgeo.net/app"
        private const val ALLOWED_PORTAL_HOST = "msx.ottgeo.net"
        private const val PREFS_NAME = "ottgeo_prefs"
        private const val KEY_SW_VIDEO = "sw_video_keys_v4"
        private const val KEY_VLC_VIDEO_TTL = "vlc_video_keys_v2"
        private const val LEGACY_KEY_VLC_VIDEO = "vlc_video_keys_v1"
        private const val LEGACY_KEY_SW_VIDEO = "sw_video_keys_v3"
        private const val KEY_DEC_MODE = "video_dec_mode"
        private const val USER_AGENT = "OTT-Play/1.0 (Linux; Android)"
        private const val APK_UPDATE_URL = "https://ottgeo.net/ottgeo.apk"
        private const val KEY_UPD_BASE_VER = "apk_upd_base_ver"
        private const val KEY_UPD_BASE_SIG = "apk_upd_base_sig"
        private const val KEY_UPD_INSTALLED_AT = "apk_upd_installed_at"
        private const val BOOT_TIMEOUT_MS = 15_000L
        private const val STANDBY_RECONNECT_MS = 10_000L
        private const val VIDEO_HANG_POLL_MS = 500L
        private const val VIDEO_HANG_AUDIO_ADV_MS = 3500L
        private const val VIDEO_HANG_HW_MAX_MS = 7500L
        private const val VIDEO_HANG_SW_MAX_MS = 4500L
        private const val VLC_CACHE_MS = 3200
        private const val VLC_LOW_RAM_CACHE_MS = 2600
        private const val VLC_VOD_CACHE_MS = 4500
        private const val VLC_START_TIMEOUT_MS = 11_000L
        private const val VLC_KEY_TTL_MS = 6L * 60L * 60L * 1000L
        private const val VLC_IDLE_RELEASE_MS = 180_000L
        private const val MAX_APK_BYTES = 150_000_000L
    }

    private fun submitVlcTask(task: () -> Unit) {
        if (vlcExecutor.isShutdown) return
        try {
            vlcExecutor.execute {
                try {
                    task()
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    private fun submitIoTask(task: () -> Unit) {
        if (ioExecutor.isShutdown) return
        try {
            ioExecutor.execute {
                try {
                    task()
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    private fun isVlcKeyActive(key: String): Boolean {
        if (key.isEmpty()) return false
        val savedAt = vlcVideoChannelKeys[key] ?: return false
        val age = System.currentTimeMillis() - savedAt
        if (age < 0L || age > VLC_KEY_TTL_MS) {
            vlcVideoChannelKeys.remove(key)
            saveVlcVideoKeys()
            return false
        }
        return true
    }

    private fun loadSwVideoKeys() {
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val ed = prefs.edit()
            var dirty = false
            if (prefs.contains(LEGACY_KEY_SW_VIDEO)) {
                ed.remove(LEGACY_KEY_SW_VIDEO)
                dirty = true
            }
            if (prefs.contains(LEGACY_KEY_VLC_VIDEO)) {
                ed.remove(LEGACY_KEY_VLC_VIDEO)
                dirty = true
            }
            if (dirty) ed.apply()

            val saved = prefs.getStringSet(KEY_SW_VIDEO, null)
            if (saved != null) swVideoChannelKeys.addAll(saved)

            val now = System.currentTimeMillis()
            val savedVlc = prefs.getStringSet(KEY_VLC_VIDEO_TTL, null)
            if (savedVlc != null) {
                for (entry in savedVlc) {
                    val sep = entry.indexOf('|')
                    if (sep <= 0 || sep >= entry.length - 1) continue
                    val ts = entry.substring(0, sep).toLongOrNull() ?: continue
                    val key = entry.substring(sep + 1)
                    if (key.isNotEmpty() && now - ts in 0L..VLC_KEY_TTL_MS) {
                        vlcVideoChannelKeys[key] = ts
                    }
                }
            }
            val savedMode = prefs.getString(KEY_DEC_MODE, "auto") ?: "auto"
            videoDecoderMode = if (savedMode == "hw" || savedMode == "sw") savedMode else "auto"
        } catch (_: Exception) {}
    }

    private fun saveVlcVideoKeys() {
        try {
            val now = System.currentTimeMillis()
            val validEntries = vlcVideoChannelKeys.entries
                .filter { now - it.value in 0L..VLC_KEY_TTL_MS }
                .sortedByDescending { it.value }
                .take(100)
            val validKeys = HashSet<String>(validEntries.size)
            val serialized = HashSet<String>(validEntries.size)
            for (e in validEntries) {
                validKeys.add(e.key)
                serialized.add("${e.value}|${e.key}")
            }
            for (k in vlcVideoChannelKeys.keys.toList()) {
                if (!validKeys.contains(k)) vlcVideoChannelKeys.remove(k)
            }
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putStringSet(KEY_VLC_VIDEO_TTL, serialized)
                .apply()
        } catch (_: Exception) {}
    }

    private fun saveSwVideoKeys() {
        try {
            val snapshot = swVideoChannelKeys.toList()
            val trimmed = if (snapshot.size > 120) snapshot.take(100) else snapshot
            if (snapshot.size > 120) {
                swVideoChannelKeys.clear()
                swVideoChannelKeys.addAll(trimmed)
            }
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putStringSet(KEY_SW_VIDEO, HashSet(trimmed))
                .apply()
        } catch (_: Exception) {}
    }

    private fun channelKeyFromUrl(url: String): String {
        return url.substringBefore("?").lowercase()
    }

    private fun isPrivateOrBlockedAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) {
            return true
        }
        val bytes = addr.address
        if (bytes.size == 4) {
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            if (a == 0 || a == 10 || a == 127) return true
            if (a == 100 && b in 64..127) return true // CGNAT 100.64.0.0/10
            if (a == 169 && b == 254) return true // Cloud metadata / link-local
            if (a == 172 && b in 16..31) return true
            if (a == 192 && b == 168) return true
            if (a >= 224) return true
        } else if (bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if ((b0 and 0xFE) == 0xFC) return true // fc00::/7 ULA
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true // fe80::/10 link-local
            if (b0 == 0x00 && b1 == 0x64 && (bytes[2].toInt() and 0xFF) == 0xFF && (bytes[3].toInt() and 0xFF) == 0x9B) return true // NAT64 64:ff9b::/96
            if (b0 == 0x20 && b1 == 0x02) return true // 6to4 2002::/16
            var isV4Mapped = true
            for (i in 0..9) {
                if (bytes[i].toInt() != 0) {
                    isV4Mapped = false
                    break
                }
            }
            if (isV4Mapped && (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF) {
                val a = bytes[12].toInt() and 0xFF
                val b = bytes[13].toInt() and 0xFF
                if (a == 0 || a == 10 || a == 127 || (a == 100 && b in 64..127) ||
                    (a == 169 && b == 254) || (a == 172 && b in 16..31) ||
                    (a == 192 && b == 168) || a >= 224
                ) {
                    return true
                }
            }
        }
        return false
    }

    private val safePublicDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (isPrivateOrBlockedHost(hostname)) {
                throw UnknownHostException("Blocked private host: $hostname")
            }
            val resolved = Dns.SYSTEM.lookup(hostname)
            val safe = resolved.filter { !isPrivateOrBlockedAddress(it) }
            if (safe.isEmpty()) {
                throw UnknownHostException("Blocked private IP resolution for: $hostname")
            }
            return safe
        }
    }

    private fun createSafeRedirectInterceptor(): Interceptor {
        return Interceptor { chain ->
            val req = chain.request()
            if (!isSafePublicHttpUrl(req.url.toString())) {
                throw IOException("Blocked unsafe URL or redirect")
            }
            chain.proceed(req)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isTelevisionDevice()) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        hideSystemBars()

        rootContainer = findViewById(R.id.root_container)
        videoAspectFrame = findViewById(R.id.video_aspect_frame)
        exoSurfaceView = findViewById(R.id.exo_surface_view)
        vlcVideoLayout = findViewById(R.id.vlc_video_layout)
        webView = findViewById(R.id.web_view)
        splashOverlay = findViewById(R.id.splash_overlay)
        splashStatusText = findViewById(R.id.splash_status_text)
        errorOverlay = findViewById(R.id.error_overlay)
        errorTitleText = findViewById(R.id.error_title_text)
        errorDetailText = findViewById(R.id.error_detail_text)
        btnRetry = findViewById(R.id.btn_retry)
        btnExit = findViewById(R.id.btn_exit)

        btnRetry.setOnClickListener { loadPortal() }
        btnExit.setOnClickListener { performCleanExit() }

        val sharedPool = ConnectionPool(12, 5, TimeUnit.MINUTES)
        okHttpClient = OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .dns(safePublicDns)
            .addNetworkInterceptor(createSafeRedirectInterceptor())
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(14, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()

        hlsOkHttpClient = okHttpClient!!.newBuilder()
            .addInterceptor(createTsAudioPidInterceptor())
            .build()

        otaOkHttpClient = okHttpClient!!.newBuilder()
            .followSslRedirects(false)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

        initMediaSourceFactories()
        loadSwVideoKeys()
        buildExoPlayer(preferSoftwareVideo = false)
        initWebView()
        submitVlcTask { ensureVlcInitialized() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackKeyPress()
            }
        })
    }

    private fun handleBackKeyPress() {
        if (errorOverlay.visibility == View.VISIBLE || splashOverlay.visibility == View.VISIBLE) {
            performCleanExit()
            return
        }
        evalJs("if(window.handleBackAction){handleBackAction();}")
    }

    private fun performCleanExit() {
        stopVlcInternal(releaseInstance = true)
        try {
            exoPlayer?.stop()
            exoPlayer?.clearVideoSurfaceView(exoSurfaceView)
            exoPlayer?.release()
            exoPlayer = null
        } catch (_: Exception) {}
        finishAffinity()
    }

    private fun initMediaSourceFactories() {
        val rawHttpFactory = OkHttpDataSource.Factory(okHttpClient!!)
            .setUserAgent(USER_AGENT)
        val hlsHttpFactory = OkHttpDataSource.Factory(hlsOkHttpClient!!)
            .setUserAgent(USER_AGENT)

        // Broadcast IPTV TS flag: FLAG_ALLOW_NON_IDR_KEYFRAMES only (avoids AUD frame-boundary stalls on interlaced IPTV)
        val tsFlags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES

        val hlsExtractorFactory = DefaultHlsExtractorFactory(tsFlags, false)
        val tsExtractorsFactory = DefaultExtractorsFactory().setTsExtractorFlags(tsFlags)
        val errorPolicy = DefaultLoadErrorHandlingPolicy(2)

        hlsMediaSourceFactory = HlsMediaSource.Factory(hlsHttpFactory)
            .setExtractorFactory(hlsExtractorFactory)
            .setAllowChunklessPreparation(false)
            .setLoadErrorHandlingPolicy(errorPolicy)

        defaultMediaSourceFactory = DefaultMediaSourceFactory(rawHttpFactory, tsExtractorsFactory)
            .setLoadErrorHandlingPolicy(errorPolicy)
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun isTelevisionDevice(): Boolean {
        val uiMode = getSystemService(UI_MODE_SERVICE) as? UiModeManager
        val isTvMode = uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        val hasLeanback = packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        val hasTouch = packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        return isTvMode || hasLeanback || !hasTouch
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hideSystemBars()
        if (isPipMode) {
            rootContainer.postDelayed({
                val rect = lastPipRect
                if (rect != null && rect.size == 4) {
                    applyPipRect(rect[0], rect[1], rect[2], rect[3])
                } else {
                    applyPipBounds(true)
                }
            }, 120L)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isPlayingActive && !isTelevisionDevice() && !isFinishing && !isDestroyed) {
            if (packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
                try {
                    val params = PictureInPictureParams.Builder()
                        .setAspectRatio(Rational(16, 9))
                        .build()
                    enterPictureInPictureMode(params)
                } catch (_: Exception) {}
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode && isPlayingActive) {
            pipModeBeforeSystemPip = isPipMode
            webView.visibility = View.GONE
            applySystemPipFullscreenBounds()
        } else {
            webView.visibility = View.VISIBLE
            hideSystemBars()
            setNativeVideoLayerActive(isPlayingActive)
            isPipMode = pipModeBeforeSystemPip
            val rect = lastPipRect
            if (isPipMode && rect != null && rect.size == 4) {
                applyPipRect(rect[0], rect[1], rect[2], rect[3])
            } else {
                applyPipBounds(isPipMode)
            }
        }
    }

    private fun applySystemPipFullscreenBounds() {
        rootContainer.post {
            val lp = videoAspectFrame.layoutParams as FrameLayout.LayoutParams
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.leftMargin = 0
            lp.topMargin = 0
            lp.gravity = Gravity.CENTER
            videoAspectFrame.layoutParams = lp
            videoAspectFrame.requestLayout()
            vlcVideoLayout.layoutParams = FrameLayout.LayoutParams(lp)
            vlcVideoLayout.requestLayout()
        }
    }

    private fun cancelPendingSurfaceCallbacks() {
        pendingExoSurfaceTimeout?.let { mainHandler.removeCallbacks(it) }
        pendingExoSurfaceTimeout = null
        pendingExoSurfaceCallback?.let {
            try { exoSurfaceView.holder.removeCallback(it) } catch (_: Exception) {}
        }
        pendingExoSurfaceCallback = null
    }

    private fun cancelPendingVlcLayoutWait() {
        pendingVlcAttachFallback?.let { mainHandler.removeCallbacks(it) }
        pendingVlcAttachFallback = null
        pendingVlcVoutReadyRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingVlcVoutReadyRunnable = null
        pendingVlcLayoutListener?.let {
            try { vlcVideoLayout.removeOnLayoutChangeListener(it) } catch (_: Exception) {}
        }
        pendingVlcLayoutListener = null
    }

    private fun stopExoOnFatalError() {
        cancelPendingSurfaceCallbacks()
        mainHandler.removeCallbacks(hwFreezeCheckRunnable)
        mainHandler.removeCallbacks(telemetryTicker)
        activePreparedSeq = -1
        hwFreezeCheckSeq = -1
        isPlayingActive = false
        firstFrameRendered = false
        midStreamVideoFrozenTicks = 0
        lastTelemetryRenderedFrames = -1
        lastTelemetryPosMs = -1L
        try {
            exoPlayer?.stop()
            exoPlayer?.clearMediaItems()
            exoPlayer?.clearVideoSurfaceView(exoSurfaceView)
        } catch (_: Exception) {}
        setNativeVideoLayerActive(false)
    }

    private fun handleMidStreamVideoFreeze() {
        if (!isPlayingActive || isVlcActive || jsPaused || currentPlayUrl.isEmpty()) return
        val seekMs = if (cachedIsVod && cachedPositionSec > 1.0) (cachedPositionSec * 1000.0).toLong() else C.TIME_UNSET
        if (videoDecoderMode == "auto") {
            if (!playerUsesSoftwareVideo && !swTriedInSession && !isLowRamAndroidDevice()) {
                switchToSoftwareAndReplay()
                return
            }
            if (!vlcTriedInSession) {
                vlcTriedInSession = true
                if (startVlcPlayback(currentPlayUrl, currentPlayReferer, notifyFallback = true, forceSwVlc = true, seekToMs = seekMs)) {
                    return
                }
            }
        }
        stopExoOnFatalError()
        val msg = JSONObject.quote("ვიდეო გამოსახულება გაიყინა (Exo VIDEO_FROZEN)")
        evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
    }

    /**
     * Dynamically toggles WebView compositing + transparent window/root ONLY while native video surface is active:
     * - <= 1080p (all Android 5-14+ TV boxes/phones): uses LAYER_TYPE_SOFTWARE + transparent window so Chromium
     *   never leaves an opaque black compositor backing store over SurfaceView.
     * - True 4K (> 1920x1080): keeps GPU LAYER_TYPE_NONE + transparent window to prevent 33-66 MB bitmap OOM.
     * - Inactive surface is immediately set to View.GONE to prevent SurfaceFlinger dual-SurfaceView Z-order occlusion.
     */
    private fun setNativeVideoLayerActive(active: Boolean) {
        if (active) {
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            rootContainer.setBackgroundColor(Color.TRANSPARENT)
            if (isVlcActive) {
                try { exoPlayer?.clearVideoSurfaceView(exoSurfaceView) } catch (_: Exception) {}
                exoSurfaceView.visibility = View.GONE
                videoAspectFrame.visibility = View.GONE
                vlcVideoLayout.visibility = View.VISIBLE
            } else {
                vlcVideoLayout.visibility = View.GONE
                exoSurfaceView.setZOrderMediaOverlay(false)
                videoAspectFrame.visibility = View.VISIBLE
                exoSurfaceView.visibility = View.VISIBLE
            }
            webView.setBackgroundColor(Color.TRANSPARENT)
            val pixels = rootContainer.width.toLong() * rootContainer.height.toLong()
            val needSoftwareLayer = (pixels <= 0L || pixels <= 1920L * 1080L)
            val targetLayer = if (needSoftwareLayer) View.LAYER_TYPE_SOFTWARE else View.LAYER_TYPE_NONE
            if (webView.layerType != targetLayer) {
                webView.setLayerType(targetLayer, null)
            }
            webView.invalidate()
            rootContainer.invalidate()
        } else {
            vlcVideoLayout.visibility = View.GONE
            try { exoPlayer?.clearVideoSurfaceView(exoSurfaceView) } catch (_: Exception) {}
            exoSurfaceView.visibility = View.GONE
            videoAspectFrame.visibility = View.GONE
            window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
            rootContainer.setBackgroundColor(Color.BLACK)
            if (webView.layerType != View.LAYER_TYPE_NONE) {
                webView.setLayerType(View.LAYER_TYPE_NONE, null)
            }
            webView.setBackgroundColor(Color.TRANSPARENT)
            webView.invalidate()
        }
    }

    private fun applyVlcScaleMode() {
        val vp = vlcPlayer ?: return
        vp.videoScale = when (currentResizeMode) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> VlcMediaPlayer.ScaleType.SURFACE_FIT_SCREEN
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> VlcMediaPlayer.ScaleType.SURFACE_FILL
            else -> VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT
        }
    }

    private fun requestVlcAudioFocus() {
        try {
            val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
            if (!vlcAudioFocusHeld) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val attrs = SysAudioAttributes.Builder()
                        .setUsage(SysAudioAttributes.USAGE_MEDIA)
                        .setContentType(SysAudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                    val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener(vlcAudioFocusListener, mainHandler)
                        .build()
                    vlcAudioFocusRequest = req
                    am.requestAudioFocus(req)
                } else {
                    @Suppress("DEPRECATION")
                    am.requestAudioFocus(
                        vlcAudioFocusListener,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN
                    )
                }
                vlcAudioFocusHeld = true
            }
            if (!vlcNoisyReceiverRegistered) {
                ContextCompat.registerReceiver(
                    this,
                    vlcNoisyReceiver,
                    IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                vlcNoisyReceiverRegistered = true
            }
        } catch (_: Exception) {}
    }

    private fun abandonVlcAudioFocus() {
        try {
            if (vlcNoisyReceiverRegistered) {
                vlcNoisyReceiverRegistered = false
                unregisterReceiver(vlcNoisyReceiver)
            }
        } catch (_: Exception) {}
        try {
            if (vlcAudioFocusHeld) {
                vlcAudioFocusHeld = false
                val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    (vlcAudioFocusRequest as? AudioFocusRequest)?.let { am.abandonAudioFocusRequest(it) }
                    vlcAudioFocusRequest = null
                } else {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(vlcAudioFocusListener)
                }
            }
        } catch (_: Exception) {}
    }

    private fun refreshCachedVlcAudioTracks(vp: VlcMediaPlayer, overrideActiveTrackId: Int? = null) {
        try {
            val out = JSONArray()
            val curId = overrideActiveTrackId ?: vp.audioTrack
            val tracks = vp.audioTracks
            if (tracks != null) {
                for (t in tracks) {
                    if (t.id < 0) continue
                    val o = JSONObject()
                    o.put("lang", "")
                    o.put("label", t.name ?: "Audio ${t.id}")
                    o.put("codec", "")
                    o.put("channels", "")
                    o.put("bitrateKbps", 0)
                    o.put("active", t.id == curId)
                    out.put(o)
                }
            }
            cachedAudioTracksJson = out.toString()
        } catch (_: Exception) {}
    }

    private fun updateVlcFps(vp: VlcMediaPlayer) {
        try {
            val vt = vp.currentVideoTrack
            if (vt != null && vt.frameRateDen > 0) {
                val f = vt.frameRateNum.toFloat() / vt.frameRateDen.toFloat()
                if (f in 1f..120f) cachedFps = f
            }
        } catch (_: Exception) {}
    }

    private fun ensureVlcInitialized(): VlcMediaPlayer? {
        vlcPlayer?.let { return it }
        synchronized(vlcInitLock) {
            vlcPlayer?.let { return it }
            return try {
                val opts = ArrayList<String>().apply {
                    add("--network-caching=$VLC_CACHE_MS")
                    add("--live-caching=$VLC_CACHE_MS")
                    add("--file-caching=$VLC_VOD_CACHE_MS")
                    add("--no-stats")
                    add("--no-osd")
                    add("--no-snapshot-preview")
                    add("--http-user-agent=$USER_AGENT")
                    add("--http-reconnect")
                    add("--http-continuous")
                    add("--clock-jitter=0")
                    add("--clock-synchro=0")
                    add("--drop-late-frames")
                    add("--skip-frames")
                    add("--avcodec-threads=0")
                }
                val vlc = LibVLC(applicationContext, opts)
                val vp = VlcMediaPlayer(vlc)
                vp.setEventListener { ev ->
                    val evSeq = vlcPlayingSeq
                    if (evSeq <= 0 || evSeq != currentPlaySeq || evSeq != activeVlcSeq || !isVlcActive || !isPlayingActive) {
                        return@setEventListener
                    }
                    when (ev.type) {
                        VlcMediaPlayer.Event.Buffering -> {
                            val pct = ev.buffering.coerceIn(0f, 100f)
                            val effCap = ((if (cachedIsVod) VLC_VOD_CACHE_MS else VLC_CACHE_MS) + vlcRebufferBoostMs).coerceAtMost(6000)
                            cachedBufferSec = (pct / 100.0) * (effCap / 1000.0)
                            val isBuf = pct < 100f
                            if (vlcFirstFrameRendered && isBuf && !cachedIsVod && vlcRebufferBoostMs < 1500) {
                                vlcRebufferBoostMs = (vlcRebufferBoostMs + 500).coerceAtMost(1500)
                            }
                            mainHandler.post {
                                if (evSeq != vlcPlayingSeq || evSeq != activeVlcSeq || evSeq != currentPlaySeq || !isVlcActive || !isPlayingActive) return@post
                                if (isBuf != vlcIsBuffering || !vlcFirstFrameRendered) {
                                    vlcIsBuffering = isBuf
                                    evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering($isBuf);")
                                }
                            }
                        }
                        VlcMediaPlayer.Event.Playing -> {
                            val vt = try { vp.currentVideoTrack } catch (_: Exception) { null }
                            val w = vt?.width ?: 0
                            val h = vt?.height ?: 0
                            updateVlcFps(vp)
                            refreshCachedVlcAudioTracks(vp)
                            mainHandler.post {
                                if (evSeq != vlcPlayingSeq || evSeq != activeVlcSeq || evSeq != currentPlaySeq || !isVlcActive || !isPlayingActive) return@post
                                vlcIsBuffering = false
                                if (cachedBufferSec <= 0.0) cachedBufferSec = VLC_CACHE_MS / 1000.0
                                evalJs("if(window.onAndroidAudioTracksChanged)onAndroidAudioTracksChanged();")
                                if (w > 0 && h > 0) {
                                    commitVlcVideoReady(evSeq, w, h)
                                }
                            }
                        }
                        VlcMediaPlayer.Event.Vout -> {
                            if (ev.voutCount > 0) {
                                vlcSawVout = true
                                val vt = try { vp.currentVideoTrack } catch (_: Exception) { null }
                                val w = vt?.width ?: 0
                                val h = vt?.height ?: 0
                                updateVlcFps(vp)
                                mainHandler.post {
                                    if (evSeq != vlcPlayingSeq || evSeq != activeVlcSeq || evSeq != currentPlaySeq || !isVlcActive || !isPlayingActive) return@post
                                    if (w > 0 && h > 0) {
                                        commitVlcVideoReady(evSeq, w, h)
                                    } else if (!vlcFirstFrameRendered) {
                                        // Never call blocking LibVLC JNI on Main thread; TimeChanged reports exact dims safely from event thread
                                        pendingVlcVoutReadyRunnable?.let { mainHandler.removeCallbacks(it) }
                                        val r = Runnable {
                                            if (evSeq != vlcPlayingSeq || evSeq != activeVlcSeq || evSeq != currentPlaySeq || !isVlcActive || !isPlayingActive || vlcFirstFrameRendered) return@Runnable
                                            commitVlcVideoReady(evSeq, 0, 0)
                                        }
                                        pendingVlcVoutReadyRunnable = r
                                        mainHandler.postDelayed(r, 250L)
                                    }
                                }
                            }
                        }
                        VlcMediaPlayer.Event.TimeChanged -> {
                            val tMs = try { vp.time } catch (_: Exception) { -1L }
                            val lMs = try { vp.length } catch (_: Exception) { 0L }
                            if (tMs >= 0L) cachedPositionSec = tMs / 1000.0
                            if (lMs >= 180_000L && (try { vp.isSeekable } catch (_: Exception) { false })) {
                                cachedDurationSec = lMs / 1000.0
                                cachedIsVod = true
                            } else if (lMs > 0L && cachedIsVod) {
                                cachedDurationSec = lMs / 1000.0
                            }
                            if (!vlcIsBuffering && cachedBufferSec <= 0.0) {
                                cachedBufferSec = VLC_CACHE_MS / 1000.0
                            }
                            if (cachedFps <= 0f) updateVlcFps(vp)
                            if (!vlcFirstFrameRendered) {
                                val vt = try { vp.currentVideoTrack } catch (_: Exception) { null }
                                val w = vt?.width ?: 0
                                val h = vt?.height ?: 0
                                if (w > 0 && h > 0) {
                                    mainHandler.post {
                                        if (evSeq != vlcPlayingSeq || evSeq != activeVlcSeq || evSeq != currentPlaySeq || !isVlcActive || !isPlayingActive) return@post
                                        commitVlcVideoReady(evSeq, w, h)
                                    }
                                } else if (!vlcSawVout && tMs >= 0L) {
                                    val vCount = try { vp.videoTracksCount } catch (_: Exception) { -1 }
                                    if (vCount == 0 && tMs >= 1500L) {
                                        mainHandler.post {
                                            if (evSeq != vlcPlayingSeq || evSeq != activeVlcSeq || evSeq != currentPlaySeq || !isVlcActive || !isPlayingActive) return@post
                                            commitVlcVideoReady(evSeq, 0, 0)
                                        }
                                    } else if (vlcPlayStartTimeMs < 0L) {
                                        vlcPlayStartTimeMs = tMs
                                    } else if (tMs - vlcPlayStartTimeMs >= 6500L) {
                                        mainHandler.post {
                                            if (evSeq != vlcPlayingSeq || evSeq != activeVlcSeq || evSeq != currentPlaySeq || !isVlcActive || !isPlayingActive || vlcFirstFrameRendered || vlcSawVout) return@post
                                            mainHandler.removeCallbacks(vlcStartWatchdogRunnable)
                                            val badKey = pendingVlcKey ?: channelKeyFromUrl(currentPlayUrl)
                                            pendingVlcKey = null
                                            if (badKey.isNotEmpty() && vlcVideoChannelKeys.remove(badKey) != null) {
                                                saveVlcVideoKeys()
                                            }
                                            stopVlcOnFatalError()
                                            val msg = JSONObject.quote("ვიდეო გამოსახულება ვერ ჩაირთო (VLC NO_VIDEO)")
                                            evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
                                        }
                                    }
                                }
                            }
                        }
                        VlcMediaPlayer.Event.EndReached -> {
                            mainHandler.post {
                                if (evSeq != vlcPlayingSeq || evSeq != activeVlcSeq || evSeq != currentPlaySeq || !isVlcActive || !isPlayingActive) return@post
                                mainHandler.removeCallbacks(vlcStartWatchdogRunnable)
                                evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                                evalJs("if(window.onAndroidPlayerEnded)onAndroidPlayerEnded();")
                            }
                        }
                        VlcMediaPlayer.Event.EncounteredError -> {
                            mainHandler.post {
                                if (evSeq != vlcPlayingSeq || evSeq != activeVlcSeq || evSeq != currentPlaySeq || !isVlcActive || !isPlayingActive) return@post
                                mainHandler.removeCallbacks(vlcStartWatchdogRunnable)
                                val badKey = pendingVlcKey ?: channelKeyFromUrl(currentPlayUrl)
                                pendingVlcKey = null
                                if (badKey.isNotEmpty() && vlcVideoChannelKeys.remove(badKey) != null) {
                                    saveVlcVideoKeys()
                                }
                                stopVlcOnFatalError()
                                val msg = JSONObject.quote("სტრიმი მიუწვდომელია (VLC ERROR)")
                                evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
                            }
                        }
                        else -> {}
                    }
                }
                libVlc = vlc
                vlcPlayer = vp
                vp
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun commitVlcVideoReady(seq: Int, w: Int, h: Int) {
        if (seq != currentPlaySeq || seq != vlcPlayingSeq || !isVlcActive || !isPlayingActive) return
        pendingVlcVoutReadyRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingVlcVoutReadyRunnable = null
        if (vlcFirstFrameRendered) {
            if (w > 0 && h > 0) {
                evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady($w,$h);")
            }
            return
        }
        vlcFirstFrameRendered = true
        mainHandler.removeCallbacks(vlcStartWatchdogRunnable)
        val commitKey = pendingVlcKey
        if (commitKey != null && videoDecoderMode == "auto") {
            pendingVlcKey = null
            vlcVideoChannelKeys[commitKey] = System.currentTimeMillis()
            saveVlcVideoKeys()
        }
        evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
        if (w > 0 && h > 0) {
            evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady($w,$h);")
        } else {
            evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady();")
        }
    }

    private fun releaseVlcInstanceAsync() {
        mainHandler.removeCallbacks(vlcIdleReleaseRunnable)
        val oldVp = vlcPlayer
        val oldVlc = libVlc
        vlcPlayer = null
        libVlc = null
        vlcPlayingSeq = -1
        activeVlcSeq = -1
        vlcAttachGen++
        if (oldVp != null) {
            try { oldVp.setEventListener(null) } catch (_: Exception) {}
        }
        if (oldVp != null || oldVlc != null) {
            submitVlcTask {
                // Always stop LibVLC BEFORE detaching/releasing Surface to prevent Amlogic/Rockchip MediaCodec SIGSEGV
                try { oldVp?.stop() } catch (_: Exception) {}
                if (oldVp != null) {
                    val done = java.util.concurrent.CountDownLatch(1)
                    mainHandler.post {
                        try {
                            if (vlcViewsAttached) {
                                oldVp.detachViews()
                                vlcViewsAttached = false
                            }
                        } catch (_: Exception) {}
                        done.countDown()
                    }
                    try { done.await(400L, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
                }
                try { oldVp?.release() } catch (_: Exception) {}
                try { oldVlc?.release() } catch (_: Exception) {}
            }
        }
    }

    private fun stopVlcOnFatalError() {
        stopVlcInternal()
        activePreparedSeq = -1
        isPlayingActive = false
        firstFrameRendered = false
        setNativeVideoLayerActive(false)
    }

    private fun stopVlcInternal(releaseInstance: Boolean = false) {
        cancelPendingVlcLayoutWait()
        mainHandler.removeCallbacks(vlcStartWatchdogRunnable)
        mainHandler.removeCallbacks(vlcIdleReleaseRunnable)
        val detachGen = ++vlcAttachGen
        isVlcActive = false
        vlcFirstFrameRendered = false
        vlcIsBuffering = false
        vlcPlayingSeq = -1
        activeVlcSeq = -1
        vlcPlayStartTimeMs = -1L
        vlcSawVout = false
        pendingVlcKey = null
        abandonVlcAudioFocus()
        if (releaseInstance) {
            vlcVideoLayout.visibility = View.GONE
            releaseVlcInstanceAsync()
            return
        }
        val vp = vlcPlayer
        if (vp != null) {
            submitVlcTask {
                try { vp.stop() } catch (_: Exception) {}
                mainHandler.post {
                    if (detachGen == vlcAttachGen && !isVlcActive) {
                        if (vlcViewsAttached) {
                            try { vp.detachViews() } catch (_: Exception) {}
                            vlcViewsAttached = false
                        }
                        vlcVideoLayout.visibility = View.GONE
                    }
                }
            }
            mainHandler.postDelayed(vlcIdleReleaseRunnable, VLC_IDLE_RELEASE_MS)
        } else {
            vlcViewsAttached = false
            vlcVideoLayout.visibility = View.GONE
        }
    }

    private fun startVlcPlayback(
        url: String,
        referer: String?,
        notifyFallback: Boolean,
        forceSwVlc: Boolean = false,
        seekToMs: Long = C.TIME_UNSET,
        isVodStream: Boolean = false
    ): Boolean {
        if (!isSafePublicHttpUrl(url)) return false
        cancelPendingSurfaceCallbacks()
        cancelPendingVlcLayoutWait()
        mainHandler.removeCallbacks(vlcIdleReleaseRunnable)
        val vp = ensureVlcInitialized() ?: return false
        val vlc = libVlc ?: return false
        mainHandler.removeCallbacks(hwFreezeCheckRunnable)
        mainHandler.removeCallbacks(telemetryTicker)
        mainHandler.removeCallbacks(vlcStartWatchdogRunnable)
        try {
            exoPlayer?.stop()
            exoPlayer?.clearMediaItems()
            exoPlayer?.clearVideoSurfaceView(exoSurfaceView)
        } catch (_: Exception) {}

        val playSeq = currentPlaySeq
        val sameUrlReconnect = url.equals(currentPlayUrl, ignoreCase = false) && !isVodStream
        if (!sameUrlReconnect) {
            vlcRebufferBoostMs = 0
        }
        vlcAttachGen++
        stoppedByLifecycle = false
        needsReprepareOnResume = false
        isVlcActive = true
        vlcFirstFrameRendered = false
        vlcIsBuffering = true
        activeVlcSeq = playSeq
        vlcPlayingSeq = playSeq
        vlcFromFallback = notifyFallback
        vlcUsedSoftwareDecode = forceSwVlc || (videoDecoderMode == "sw")
        vlcPlayStartTimeMs = -1L
        vlcSawVout = false
        pendingVlcKey = channelKeyFromUrl(url)
        cachedIsVod = isVodStream
        cachedBufferSec = 0.0
        cachedPositionSec = if (seekToMs > 0L) seekToMs / 1000.0 else 0.0
        cachedDurationSec = 0.0
        cachedFps = 0f
        cachedAudioTracksJson = "[]"
        setNativeVideoLayerActive(true)
        requestVlcAudioFocus()

        if (isPipMode) {
            val lp = videoAspectFrame.layoutParams as FrameLayout.LayoutParams
            vlcVideoLayout.layoutParams = FrameLayout.LayoutParams(lp)
            vlcVideoLayout.requestLayout()
        } else {
            val lp = vlcVideoLayout.layoutParams as FrameLayout.LayoutParams
            if (lp.width != ViewGroup.LayoutParams.MATCH_PARENT || lp.height != ViewGroup.LayoutParams.MATCH_PARENT || lp.leftMargin != 0 || lp.topMargin != 0) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                lp.leftMargin = 0
                lp.topMargin = 0
                lp.gravity = Gravity.CENTER
                vlcVideoLayout.layoutParams = lp
                vlcVideoLayout.requestLayout()
            }
        }

        val cleanRef = sanitizeVlcOptionUrl(referer)
        val useSw = vlcUsedSoftwareDecode
        val lowRam = isLowRamAndroidDevice()
        val baseCache = if (isVodStream) VLC_VOD_CACHE_MS else if (lowRam) VLC_LOW_RAM_CACHE_MS else VLC_CACHE_MS
        val effCache = (baseCache + vlcRebufferBoostMs).coerceAtMost(6000)

        var launched = false
        fun attachAndLaunchVlc() {
            if (launched) return
            if (playSeq != currentPlaySeq || !isPlayingActive || !isVlcActive) return
            launched = true
            cancelPendingVlcLayoutWait()
            try {
                // Zero-Detach Fast Zap: keep SurfaceView attached across channel switches
                if (!vlcViewsAttached) {
                    vp.attachViews(vlcVideoLayout, null, false, false)
                    vlcViewsAttached = true
                }
                applyVlcScaleMode()
            } catch (_: Exception) {
                vlcViewsAttached = false
                stopVlcOnFatalError()
                val msg = JSONObject.quote("სტრიმი მიუწვდომელია (VLC SURFACE)")
                evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
                return
            }
            submitVlcTask {
                if (playSeq != currentPlaySeq || !isPlayingActive || !isVlcActive || jsPaused) return@submitVlcTask
                try {
                    val parsedUri = Uri.parse(url)
                    val host = parsedUri.host ?: throw UnknownHostException("Missing host")
                    safePublicDns.lookup(host)
                    try { vp.stop() } catch (_: Exception) {}
                    if (playSeq != currentPlaySeq || !isPlayingActive || !isVlcActive || jsPaused) return@submitVlcTask
                    val media = Media(vlc, parsedUri)
                    media.setHWDecoderEnabled(!useSw, false)
                    media.addOption(":network-caching=$effCache")
                    media.addOption(":live-caching=$effCache")
                    media.addOption(":clock-jitter=0")
                    media.addOption(":clock-synchro=0")
                    media.addOption(":drop-late-frames")
                    media.addOption(":skip-frames")
                    media.addOption(":avcodec-threads=0")
                    media.addOption(":http-user-agent=$USER_AGENT")
                    media.addOption(":http-reconnect")
                    media.addOption(":http-continuous")
                    if (useSw) {
                        media.addOption(":deinterlace=1")
                        media.addOption(":deinterlace-mode=${if (lowRam) "blend" else "linear"}")
                        if (lowRam) {
                            media.addOption(":avcodec-fast")
                            media.addOption(":avcodec-skiploopfilter=1")
                        }
                    }
                    if (seekToMs > 0L) {
                        media.addOption(":start-time=${seekToMs / 1000L}")
                    }
                    if (cleanRef != null) {
                        media.addOption(":http-referrer=$cleanRef")
                    }
                    vp.media = media
                    media.release()
                    if (playSeq != currentPlaySeq || !isPlayingActive || !isVlcActive || jsPaused) return@submitVlcTask
                    vp.play()
                } catch (_: Exception) {
                    mainHandler.post {
                        if (playSeq == currentPlaySeq && isVlcActive && isPlayingActive) {
                            stopVlcOnFatalError()
                            val msg = JSONObject.quote("სტრიმი მიუწვდომელია (VLC INIT)")
                            evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
                        }
                    }
                }
            }
        }

        // Fast path: when VLCVideoLayout is already attached and laid out, launch immediately with zero frame delay
        if (vlcViewsAttached && vlcVideoLayout.width > 0 && vlcVideoLayout.height > 0) {
            attachAndLaunchVlc()
        } else if (vlcVideoLayout.width > 0 && vlcVideoLayout.height > 0 && vlcVideoLayout.isLaidOut) {
            vlcVideoLayout.post { attachAndLaunchVlc() }
        } else {
            val layoutListener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (v.width > 0 && v.height > 0) {
                    v.post { attachAndLaunchVlc() }
                }
            }
            pendingVlcLayoutListener = layoutListener
            vlcVideoLayout.addOnLayoutChangeListener(layoutListener)
            val fallback = Runnable { attachAndLaunchVlc() }
            pendingVlcAttachFallback = fallback
            mainHandler.postDelayed(fallback, 350L)
        }

        if (notifyFallback) {
            evalJs("if(window.onAndroidPlayerSwFallback){onAndroidPlayerSwFallback();}else if(window.showToast){showToast('⚡ FFmpeg/VLC ძრავა ჩაირთო');}")
        }
        mainHandler.postDelayed(vlcStartWatchdogRunnable, VLC_START_TIMEOUT_MS)
        return true
    }

    private fun isLowRamAndroidDevice(): Boolean {
        return try {
            val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager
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

    private fun isCurrentMediaCallbackValid(player: Player): Boolean {
        if (!isPlayingActive || isVlcActive || activePreparedSeq != currentPlaySeq) return false
        val tag = player.currentMediaItem?.localConfiguration?.tag
        return tag == null || tag == currentPlaySeq
    }

    private fun buildExoPlayer(preferSoftwareVideo: Boolean) {
        try {
            exoPlayer?.clearVideoSurfaceView(exoSurfaceView)
            exoPlayer?.release()
        } catch (_: Exception) {}
        exoPlayer = null
        playerUsesSoftwareVideo = preferSoftwareVideo

        val renderersFactory = DefaultRenderersFactory(this)
            // Prefer Jellyfin FFmpeg audio decoder (AC-3, E-AC-3, MP2, DTS, AAC) on all Android TV boxes & phones
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)
            .setAllowedVideoJoiningTimeMs(5000L)

        if (preferSoftwareVideo) {
            renderersFactory.setMediaCodecSelector(MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                if (mimeType.startsWith("video/")) {
                    val sw = all.filter {
                        it.softwareOnly ||
                            it.name.startsWith("c2.android.", ignoreCase = true) ||
                            it.name.startsWith("OMX.google.", ignoreCase = true)
                    }
                    if (sw.isNotEmpty()) sw else all
                } else {
                    all
                }
            })
        }

        val trackSelector = DefaultTrackSelector(this)
        val tsParams = trackSelector.buildUponParameters()
            .setExceedVideoConstraintsIfNecessary(true)
            .setExceedRendererCapabilitiesIfNecessary(true)
            .setAllowAudioMixedMimeTypeAdaptiveness(true)
            .setAllowAudioMixedSampleRateAdaptiveness(true)
            .setAllowAudioMixedChannelCountAdaptiveness(true)
            .setAllowVideoMixedMimeTypeAdaptiveness(true)
            .setAllowVideoNonSeamlessAdaptiveness(true)
        trackSelector.setParameters(tsParams)

        // Enforce strict targetBufferBytes ceiling (prioritizeTimeOverSizeThresholds=false) to prevent LMK OOM kills on 1-2 GB TV boxes
        val lowRamTv = isLowRamAndroidDevice()
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (lowRamTv) 15000 else 25000,
                if (lowRamTv) 35000 else 60000,
                1500,
                if (lowRamTv) 3500 else 4500
            )
            .setBackBuffer(if (lowRamTv) 4000 else 8000, true)
            .setTargetBufferBytes(if (lowRamTv) 28 * 1024 * 1024 else 72 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val player = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setHandleAudioBecomingNoisy(true)
            .build()

        player.setAudioAttributes(audioAttrs, true)
        player.setWakeMode(C.WAKE_MODE_NETWORK)
        player.setVideoSurfaceView(exoSurfaceView)

        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (!isCurrentMediaCallbackValid(player)) return
                firstFrameRendered = true
                readyProbeStartPosMs = -1L
                readyProbeStartWallMs = 0L
                val commitSwKey = pendingSwVideoKey
                if (playerUsesSoftwareVideo && commitSwKey != null && videoDecoderMode == "auto") {
                    pendingSwVideoKey = null
                    if (swVideoChannelKeys.add(commitSwKey)) {
                        saveSwVideoKeys()
                    }
                }
                val durMs = player.duration
                cachedIsVod = (durMs > 0L && durMs != C.TIME_UNSET && !player.isCurrentMediaItemLive)
                mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                refreshCachedAudioTracks(player)
                val vs = player.videoSize
                val w = if (vs.width > 0) vs.width else 0
                val h = if (vs.height > 0) vs.height else 0

                evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                if (w > 0 && h > 0) {
                    evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady($w,$h);")
                } else {
                    evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady();")
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (!isCurrentMediaCallbackValid(player)) return
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val ratio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                    if (ratio > 0f && kotlin.math.abs(ratio - lastAspectRatio) > 0.01f) {
                        lastAspectRatio = ratio
                        videoAspectFrame.setAspectRatio(ratio)
                    }
                    if (firstFrameRendered) {
                        evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady(${videoSize.width},${videoSize.height});")
                    }
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (isCurrentMediaCallbackValid(player)) {
                    refreshCachedAudioTracks(player)
                    evalJs("if(window.onAndroidAudioTracksChanged)onAndroidAudioTracksChanged();")
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!isCurrentMediaCallbackValid(player)) return
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(true);")
                    }
                    Player.STATE_READY -> {
                        val durMs = player.duration
                        cachedIsVod = (durMs > 0L && durMs != C.TIME_UNSET && !player.isCurrentMediaItemLive)
                        refreshCachedAudioTracks(player)
                        if (firstFrameRendered) {
                            mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                            readyProbeStartPosMs = -1L
                            readyProbeStartWallMs = 0L
                            evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                        } else if (videoDecoderMode == "auto" && player.playWhenReady) {
                            // Keep monotonic wall start across brief BUFFERING<->READY flickers so hang detection cannot stall forever
                            hwFreezeCheckSeq = currentPlaySeq
                            if (readyProbeStartWallMs == 0L) {
                                readyProbeStartWallMs = SystemClock.elapsedRealtime()
                                readyProbeStartPosMs = player.currentPosition.coerceAtLeast(0L)
                            }
                            mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                            mainHandler.postDelayed(hwFreezeCheckRunnable, VIDEO_HANG_POLL_MS)
                        }
                    }
                    Player.STATE_ENDED -> {
                        mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                        evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                        evalJs("if(window.onAndroidPlayerEnded)onAndroidPlayerEnded();")
                    }
                    else -> {}
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!isCurrentMediaCallbackValid(player)) return
                mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                readyProbeStartPosMs = -1L
                readyProbeStartWallMs = 0L
                val errSeq = currentPlaySeq
                val savedSeekMs = if (cachedIsVod && cachedPositionSec > 1.0) (cachedPositionSec * 1000.0).toLong() else C.TIME_UNSET
                if (isVideoDecoderError(error) && videoDecoderMode == "auto" && currentPlayUrl.isNotEmpty() && isPlayingActive) {
                    if (!playerUsesSoftwareVideo && !swTriedInSession) {
                        mainHandler.post {
                            if (errSeq == currentPlaySeq && isPlayingActive) switchToSoftwareAndReplay()
                        }
                        return
                    }
                    if (playerUsesSoftwareVideo) {
                        pendingSwVideoKey = null
                        if (swVideoChannelKeys.remove(channelKeyFromUrl(currentPlayUrl))) {
                            saveSwVideoKeys()
                        }
                        if (!hwTriedInSession) {
                            hwTriedInSession = true
                            mainHandler.post {
                                if (errSeq == currentPlaySeq && isPlayingActive) {
                                    playInternal(currentPlayUrl, preferSoftwareVideo = false, referer = currentPlayReferer, seekToMs = savedSeekMs)
                                }
                            }
                            return
                        }
                    }
                    if (!vlcTriedInSession) {
                        vlcTriedInSession = true
                        mainHandler.post {
                            if (errSeq == currentPlaySeq && isPlayingActive) {
                                if (!startVlcPlayback(currentPlayUrl, currentPlayReferer, notifyFallback = true, forceSwVlc = true, seekToMs = savedSeekMs, isVodStream = cachedIsVod)) {
                                    val msg = JSONObject.quote("სტრიმი მიუწვდომელია (Exo ${error.errorCodeName})")
                                    evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
                                }
                            }
                        }
                        return
                    }
                }
                val httpCode = findHttpResponseCode(error)
                val label = if (httpCode != null) {
                    "სტრიმი მიუწვდომელია (Exo HTTP $httpCode)"
                } else {
                    "სტრიმი მიუწვდომელია (Exo ${error.errorCodeName})"
                }
                stopExoOnFatalError()
                val msg = JSONObject.quote(label)
                evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
            }
        })

        exoPlayer = player
    }

    private fun formatAudioCodecName(mime: String?, codecs: String?): String {
        val m = (mime ?: "").lowercase()
        val c = (codecs ?: "").lowercase()
        return when {
            m.contains("eac3") || c.contains("ec-3") -> "DD+"
            m.contains("ac3") || c.contains("ac-3") -> "AC-3"
            m.contains("ac4") -> "AC-4"
            m.contains("dts") -> "DTS"
            m.contains("mp4a") || m.contains("aac") -> "AAC"
            m.contains("mpeg-l2") || m.contains("mp2") -> "MP2"
            m.contains("mpeg") || m.contains("mp3") -> "MP3"
            m.contains("opus") -> "Opus"
            m.contains("vorbis") -> "Vorbis"
            m.contains("flac") -> "FLAC"
            m.contains("raw") || m.contains("pcm") -> "PCM"
            else -> ""
        }
    }

    private fun formatTsStreamTypeCodec(st: Int): String {
        return when (st) {
            0x81 -> "AC-3"
            0x87 -> "DD+"
            0x03, 0x04 -> "MP2"
            0x0F, 0x11 -> "AAC"
            else -> ""
        }
    }

    private fun formatChannelLayout(ch: Int): String {
        return when {
            ch >= 8 -> "7.1"
            ch == 6 -> "5.1"
            ch == 2 -> "2.0"
            ch == 1 -> "1.0"
            ch > 0 -> "${ch}ch"
            else -> ""
        }
    }

    private fun mpegTsCrc32(bytes: ByteArray, start: Int, len: Int): Int {
        var crc = -1
        for (i in 0 until len) {
            val idx = ((crc ushr 24) xor (bytes[start + i].toInt() and 0xFF)) and 0xFF
            crc = (crc shl 8) xor tsCrcTable[idx]
        }
        return crc
    }

    private fun isTsAudioStreamType(st: Int): Boolean {
        return st == 0x0F || st == 0x03 || st == 0x04 || st == 0x11 || st == 0x81 || st == 0x87
    }

    private fun matchLangPref(iso3: String, pref: String): Boolean {
        val a = iso3.trim().lowercase()
        val p = pref.trim().lowercase()
        if (a.isEmpty() || p.isEmpty()) return false
        if (a == p || a.startsWith(p) || p.startsWith(a)) return true
        val map = mapOf(
            "ru" to "rus", "rus" to "ru",
            "en" to "eng", "eng" to "en",
            "uk" to "ukr", "ukr" to "uk",
            "ka" to "geo", "geo" to "ka", "kat" to "ka",
            "tr" to "tur", "tur" to "tr",
            "de" to "deu", "deu" to "de", "ger" to "de",
            "fr" to "fra", "fra" to "fr", "fre" to "fr"
        )
        return map[p] == a || map[a] == p
    }

    private fun rewriteTsAudioPidInPlace(bytes: ByteArray, dryRun: Boolean = false): List<TsMuxedAudioTrack> {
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
        var detectedTracks: List<TsMuxedAudioTrack> = emptyList()
        var i = off
        while (i + 188 <= len) {
            if ((bytes[i].toInt() and 0xFF) != 0x47) { i += 188; continue }
            val b1 = bytes[i + 1].toInt() and 0xFF
            if ((b1 and 0x80) != 0) { i += 188; continue } // transport_error_indicator
            if ((b1 and 0x40) == 0) { i += 188; continue }
            val pid = ((b1 and 0x1F) shl 8) or (bytes[i + 2].toInt() and 0xFF)
            val b3 = bytes[i + 3].toInt() and 0xFF
            if ((b3 and 0xC0) != 0) { i += 188; continue } // scrambled packet
            val afc = (b3 ushr 4) and 0x03
            var idx = i + 4
            if (afc == 0 || afc == 2) { i += 188; continue }
            if (afc == 3) idx += 1 + (bytes[idx].toInt() and 0xFF)
            if (idx >= i + 188) { i += 188; continue }

            if (pid == 0 && pmtPid < 0) {
                val sec0 = idx + 1 + (bytes[idx].toInt() and 0xFF)
                if (sec0 + 12 >= i + 188 || (bytes[sec0].toInt() and 0xFF) != 0x00) { i += 188; continue }
                val slen0 = ((bytes[sec0 + 1].toInt() and 0x0F) shl 8) or (bytes[sec0 + 2].toInt() and 0xFF)
                var pos0 = sec0 + 8
                val end0 = minOf(sec0 + 3 + slen0 - 4, i + 188)
                while (pos0 + 4 <= end0) {
                    val prog = ((bytes[pos0].toInt() and 0xFF) shl 8) or (bytes[pos0 + 1].toInt() and 0xFF)
                    val pp = ((bytes[pos0 + 2].toInt() and 0x1F) shl 8) or (bytes[pos0 + 3].toInt() and 0xFF)
                    if (prog != 0) { pmtPid = pp; break }
                    pos0 += 4
                }
            } else if (pmtPid >= 0 && pid == pmtPid) {
                val sec = idx + 1 + (bytes[idx].toInt() and 0xFF)
                if (sec + 16 >= i + 188 || (bytes[sec].toInt() and 0xFF) != 0x02) { i += 188; continue }
                val slen = ((bytes[sec + 1].toInt() and 0x0F) shl 8) or (bytes[sec + 2].toInt() and 0xFF)
                val secEnd = sec + 3 + slen
                if (secEnd > i + 188 || slen < 13) { i += 188; continue }
                val progInfoLen = ((bytes[sec + 10].toInt() and 0x0F) shl 8) or (bytes[sec + 11].toInt() and 0xFF)
                var pos = sec + 12 + progInfoLen
                val crcPos = secEnd - 4
                val audioEntries = ArrayList<Int>()
                val entryTracks = ArrayList<TsMuxedAudioTrack>()
                while (pos + 5 <= crcPos) {
                    val st = bytes[pos].toInt() and 0xFF
                    val esLen = ((bytes[pos + 3].toInt() and 0x0F) shl 8) or (bytes[pos + 4].toInt() and 0xFF)
                    var dvbAudioCodec = ""
                    var lg = ""
                    var dp = pos + 5
                    val dEnd = minOf(dp + esLen, crcPos)
                    while (dp + 2 <= dEnd) {
                        val dTag = bytes[dp].toInt() and 0xFF
                        val dLen = bytes[dp + 1].toInt() and 0xFF
                        if (dTag == 0x0A && dLen >= 3 && dp + 5 <= dEnd && lg.isEmpty()) {
                            lg = String(bytes, dp + 2, 3, Charsets.US_ASCII)
                        } else if (st == 0x06) {
                            when (dTag) {
                                0x6A -> dvbAudioCodec = "AC-3"
                                0x7A -> dvbAudioCodec = "DD+"
                                0x7B -> dvbAudioCodec = "DTS"
                            }
                        }
                        dp += 2 + dLen
                    }
                    if (isTsAudioStreamType(st) || dvbAudioCodec.isNotEmpty()) {
                        audioEntries.add(pos)
                        val codecName = if (dvbAudioCodec.isNotEmpty()) dvbAudioCodec else formatTsStreamTypeCodec(st)
                        entryTracks.add(TsMuxedAudioTrack(lg, codecName))
                    }
                    pos += 5 + esLen
                }
                if (audioEntries.size > detectedTracks.size) detectedTracks = entryTracks
                if (!dryRun && audioEntries.size > 1) {
                    var targetIdx = tsActiveAudioIdx
                    if (!tsManualAudioSelected && preferredAudioLang.isNotEmpty()) {
                        for (k in entryTracks.indices) {
                            if (matchLangPref(entryTracks[k].lang, preferredAudioLang)) {
                                targetIdx = k
                                tsActiveAudioIdx = k
                                break
                            }
                        }
                    }
                    if (targetIdx !in audioEntries.indices) targetIdx = 0
                    for (k in audioEntries.indices) {
                        if (k != targetIdx) bytes[audioEntries[k]] = 0x00.toByte()
                    }
                    val newCrc = mpegTsCrc32(bytes, sec, crcPos - sec)
                    bytes[crcPos] = ((newCrc ushr 24) and 0xFF).toByte()
                    bytes[crcPos + 1] = ((newCrc ushr 16) and 0xFF).toByte()
                    bytes[crcPos + 2] = ((newCrc ushr 8) and 0xFF).toByte()
                    bytes[crcPos + 3] = (newCrc and 0xFF).toByte()
                }
            }
            i += 188
        }
        return detectedTracks
    }

    private fun applyPreferredAudioForSingleTs(reqSeq: Int, pref: String) {
        mainHandler.post {
            if (reqSeq != currentPlaySeq || isVlcActive) return@post
            val p = exoPlayer ?: return@post
            if (tsMuxedTracks.size <= 1 && !tsManualAudioSelected && pref.isNotEmpty()) {
                var audioCount = 0
                for (g in p.currentTracks.groups) {
                    if (g.type == C.TRACK_TYPE_AUDIO) audioCount += g.length
                }
                if (audioCount > 1) {
                    p.trackSelectionParameters = p.trackSelectionParameters
                        .buildUpon()
                        .setPreferredAudioLanguage(pref)
                        .build()
                }
            }
        }
    }

    private fun createTsAudioPidInterceptor(): Interceptor {
        return Interceptor { chain ->
            val reqSeq = currentPlaySeq
            val req = chain.request()
            val resp = chain.proceed(req)
            val body = resp.body ?: return@Interceptor resp
            if (!resp.isSuccessful || reqSeq != currentPlaySeq) return@Interceptor resp
            // Skip in-memory PMT rewriter for VOD HLS segments and confirmed single-audio Live channels (zero-copy bypass)
            if (cachedIsVod || tsSingleAudioConfirmed) return@Interceptor resp

            val urlPath = req.url.encodedPath.lowercase()
            val mediaType = body.contentType()
            val mimeStr = (mediaType?.toString() ?: "").lowercase()
            if (urlPath.contains(".m3u8") || urlPath.contains(".key") ||
                urlPath.endsWith(".m4s") || urlPath.endsWith(".mp4") ||
                urlPath.endsWith(".m4a") || urlPath.endsWith(".m4v") ||
                urlPath.endsWith(".vtt") || urlPath.endsWith(".srt") ||
                urlPath.endsWith(".jpg") || urlPath.endsWith(".jpeg") ||
                urlPath.endsWith(".png") || urlPath.endsWith(".webp") ||
                mimeStr.contains("mpegurl") || mimeStr.startsWith("text/") ||
                mimeStr.contains("json") || mimeStr.contains("xml") ||
                mimeStr.contains("mp4") || mimeStr.startsWith("image/")
            ) {
                return@Interceptor resp
            }

            val maxRewriteBytes = if (isLowRamAndroidDevice()) 6_500_000L else 8_500_000L
            val contentLen = body.contentLength()
            if (contentLen in 0L..375L || contentLen > maxRewriteBytes) {
                return@Interceptor resp
            }

            // Zero-copy 64 KB discovery peek (also guards chunked Transfer-Encoding where contentLen == -1L)
            val peekTracks = if (!tsSegmentInspected || contentLen < 0L) {
                try {
                    val peekBytes = resp.peekBody(65536L).bytes()
                    if (peekBytes.size >= 376) rewriteTsAudioPidInPlace(peekBytes, dryRun = true) else emptyList()
                } catch (_: Exception) {
                    emptyList()
                }
            } else {
                emptyList()
            }

            if (reqSeq != currentPlaySeq) return@Interceptor resp

            if (!tsSegmentInspected && peekTracks.size == 1) {
                tsSegmentInspected = true
                tsNoPmtCount.set(0)
                tsSingleAudioConfirmed = true
                if (!tsManualAudioSelected && preferredAudioLang.isNotEmpty()) {
                    applyPreferredAudioForSingleTs(reqSeq, preferredAudioLang)
                }
                return@Interceptor resp
            }

            // For chunked responses (contentLen < 0L): never blindly buffer unbounded streams into heap
            val bytes = if (contentLen < 0L) {
                if (peekTracks.size <= 1) {
                    return@Interceptor resp
                }
                val src = body.source()
                if (src.request(maxRewriteBytes + 1L)) {
                    // Exceeds safe heap cap — return untouched with bytes intact in source buffer
                    return@Interceptor resp
                }
                src.readByteArray()
            } else {
                body.bytes()
            }

            if (bytes.size < 376 || reqSeq != currentPlaySeq) {
                return@Interceptor resp.newBuilder().body(bytes.toResponseBody(mediaType)).build()
            }

            val tracks = try { rewriteTsAudioPidInPlace(bytes) } catch (_: Exception) { emptyList() }
            if (reqSeq != currentPlaySeq) {
                return@Interceptor resp.newBuilder().body(bytes.toResponseBody(mediaType)).build()
            }
            val wasInspected = tsSegmentInspected
            if (tracks.isNotEmpty()) {
                tsSegmentInspected = true
                tsNoPmtCount.set(0)
                if (tracks.size == 1) {
                    tsSingleAudioConfirmed = true
                }
            } else {
                val miss = tsNoPmtCount.incrementAndGet()
                if (miss >= 3) {
                    tsSingleAudioConfirmed = true
                }
            }

            if (tracks.size > 1) {
                val changed = (tsMuxedTracks != tracks)
                tsMuxedTracks = tracks
                if (changed) {
                    mainHandler.post {
                        if (reqSeq != currentPlaySeq || isVlcActive) return@post
                        exoPlayer?.let { refreshCachedAudioTracks(it) }
                        evalJs("if(window.onAndroidAudioTracksChanged)onAndroidAudioTracksChanged();")
                    }
                }
            } else if (!wasInspected && tracks.size == 1 && !tsManualAudioSelected && preferredAudioLang.isNotEmpty()) {
                applyPreferredAudioForSingleTs(reqSeq, preferredAudioLang)
            }
            resp.newBuilder().body(bytes.toResponseBody(mediaType)).build()
        }
    }

    private fun refreshCachedAudioTracks(player: ExoPlayer, overrideSelectedIndex: Int? = null) {
        try {
            val muxTracks = tsMuxedTracks
            if (muxTracks.size > 1) {
                val out = JSONArray()
                for (i in muxTracks.indices) {
                    val o = JSONObject()
                    o.put("lang", muxTracks[i].lang)
                    o.put("label", "")
                    o.put("codec", muxTracks[i].codec)
                    o.put("channels", "")
                    o.put("bitrateKbps", 0)
                    o.put("active", i == tsActiveAudioIdx)
                    out.put(o)
                }
                cachedAudioTracksJson = out.toString()
                return
            }
            val arr = JSONArray()
            val groups = player.currentTracks.groups
            var flatIdx = 0
            for (g in groups) {
                if (g.type != C.TRACK_TYPE_AUDIO) continue
                for (i in 0 until g.length) {
                    val fmt = g.getTrackFormat(i)
                    val obj = JSONObject()
                    obj.put("lang", fmt.language ?: "")
                    obj.put("label", fmt.label ?: "")
                    obj.put("codec", formatAudioCodecName(fmt.sampleMimeType, fmt.codecs))
                    obj.put("channels", formatChannelLayout(fmt.channelCount))
                    obj.put("bitrateKbps", if (fmt.bitrate > 0) (fmt.bitrate / 1000) else 0)
                    val active = if (overrideSelectedIndex != null) (flatIdx == overrideSelectedIndex) else g.isTrackSelected(i)
                    obj.put("active", active)
                    arr.put(obj)
                    flatIdx++
                }
            }
            cachedAudioTracksJson = arr.toString()
        } catch (_: Exception) {}
    }

    private fun checkHardwareDecoderHang() {
        if (!isPlayingActive || isVlcActive || hwFreezeCheckSeq != currentPlaySeq || activePreparedSeq != currentPlaySeq || firstFrameRendered || jsPaused || videoDecoderMode != "auto" || currentPlayUrl.isEmpty()) return
        val p = exoPlayer ?: return
        if (!p.playWhenReady) return
        if (p.videoFormat == null && p.audioFormat != null && p.playbackState == Player.STATE_READY) {
            // Audio-only radio stream: never kill as NO_VIDEO
            readyProbeStartPosMs = -1L
            readyProbeStartWallMs = 0L
            return
        }
        if (p.playbackState != Player.STATE_READY) {
            // Keep polling while briefly re-buffering without resetting readyProbeStartWallMs
            if (p.playbackState == Player.STATE_BUFFERING && readyProbeStartWallMs > 0L) {
                mainHandler.postDelayed(hwFreezeCheckRunnable, VIDEO_HANG_POLL_MS)
            }
            return
        }
        val elapsedMs = if (readyProbeStartWallMs > 0L) (SystemClock.elapsedRealtime() - readyProbeStartWallMs) else 0L
        val curPosMs = p.currentPosition.coerceAtLeast(0L)
        val audioAdvancingWithoutVideo = readyProbeStartPosMs >= 0L && (curPosMs - readyProbeStartPosMs) >= VIDEO_HANG_AUDIO_ADV_MS
        val maxWaitMs = if (playerUsesSoftwareVideo) VIDEO_HANG_SW_MAX_MS else VIDEO_HANG_HW_MAX_MS
        if (!audioAdvancingWithoutVideo && elapsedMs < maxWaitMs) {
            mainHandler.postDelayed(hwFreezeCheckRunnable, VIDEO_HANG_POLL_MS)
            return
        }
        readyProbeStartPosMs = -1L
        readyProbeStartWallMs = 0L
        val key = channelKeyFromUrl(currentPlayUrl)
        val lowRam = isLowRamAndroidDevice()
        if (!playerUsesSoftwareVideo) {
            hwTriedInSession = true
            val vf = p.videoFormat
            val isFhdOrAbove = vf != null && (vf.width >= 1920 || vf.height >= 1080)
            // On low-RAM Android TV boxes, CPU software decoding cannot handle FHD 1080i MBAFF smoothly:
            // emit NO_VIDEO immediately for fast mirror failover instead of wasting 10s in SW/VLC CPU decode
            if (isFhdOrAbove && lowRam) {
                stopExoOnFatalError()
                val msg = JSONObject.quote("ვიდეო გამოსახულება ვერ ჩაირთო (Exo NO_VIDEO)")
                evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
                return
            }
            if (!swTriedInSession) {
                switchToSoftwareAndReplay()
                return
            }
        } else {
            swTriedInSession = true
            pendingSwVideoKey = null
            if (swVideoChannelKeys.remove(key)) {
                saveSwVideoKeys()
            }
            if (!hwTriedInSession) {
                hwTriedInSession = true
                playInternal(currentPlayUrl, preferSoftwareVideo = false, referer = currentPlayReferer)
                return
            }
        }
        if (!vlcTriedInSession && currentPlayUrl.isNotEmpty() && isPlayingActive) {
            vlcTriedInSession = true
            if (startVlcPlayback(currentPlayUrl, currentPlayReferer, notifyFallback = true, forceSwVlc = true)) {
                return
            }
        }
        stopExoOnFatalError()
        val msg = JSONObject.quote("ვიდეო გამოსახულება ვერ ჩაირთო (Exo NO_VIDEO)")
        evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
    }

    private fun isVideoDecoderError(error: PlaybackException): Boolean {
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED,
            PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED -> true
            else -> false
        }
    }

    private fun findHttpResponseCode(error: Throwable?): Int? {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is HttpDataSource.InvalidResponseCodeException) {
                return cur.responseCode
            }
            cur = cur.cause
            depth++
        }
        return null
    }

    private fun switchToSoftwareAndReplay() {
        val url = currentPlayUrl
        if (url.isEmpty() || !isPlayingActive) return
        hwTriedInSession = true
        swTriedInSession = true
        pendingSwVideoKey = channelKeyFromUrl(url)
        val seekMs = if (cachedIsVod && cachedPositionSec > 1.0) (cachedPositionSec * 1000.0).toLong() else C.TIME_UNSET
        evalJs("if(window.onAndroidPlayerSwFallback){onAndroidPlayerSwFallback();}else if(window.showToast){showToast('⚡ SW ვიდეო დეკოდერი ჩაირთო');}")
        playInternal(url, preferSoftwareVideo = true, referer = currentPlayReferer, seekToMs = seekMs)
    }

    private fun sanitizeVlcOptionUrl(raw: String?): String? {
        val clean = sanitizeHttpHeaderValue(raw)?.takeIf { isSafePublicHttpUrl(it) } ?: return null
        if (clean.startsWith("-") || clean.startsWith(":")) return null
        if (clean.indexOf(' ') >= 0 || clean.indexOf('"') >= 0 || clean.indexOf('\'') >= 0 || clean.indexOf(';') >= 0) return null
        return clean
    }

    private fun sanitizeHttpHeaderValue(raw: String?): String? {
        val v = raw?.trim() ?: return null
        if (v.isEmpty()) return null
        for (ch in v) {
            val code = ch.code
            if (code < 0x20 || code > 0x7E) return null
        }
        return v
    }

    private fun isPrivateOrBlockedHost(rawHost: String): Boolean {
        val h = rawHost.trim().lowercase().removePrefix("[").removeSuffix("]")
        if (h.isBlank()) return true
        if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal")) return true
        if (Regex("^(0x[0-9a-f]+|\\d+)$", RegexOption.IGNORE_CASE).matches(h)) return true
        if (h.contains(":")) {
            return h == "::" || h == "::1" || h == "0:0:0:0:0:0:0:1" || h == "0:0:0:0:0:0:0:0" ||
                Regex("^fe[89ab][0-9a-f]:").containsMatchIn(h) || h.startsWith("fe80:") ||
                h.startsWith("fc") || h.startsWith("fd") || h.startsWith("::ffff:") ||
                h.startsWith("64:ff9b:") || h.startsWith("2002:")
        }
        if (Regex("^0[0-7]+\\.").containsMatchIn(h)) return true // octal IPv4
        if (Regex("^\\d{1,3}\\.\\d{1,3}(\\.\\d{1,3})?$").matches(h)) return true // short-form IPv4
        val m = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$").matchEntire(h)
        if (m != null) {
            val a = m.groupValues[1].toInt()
            val b = m.groupValues[2].toInt()
            val c = m.groupValues[3].toInt()
            val d = m.groupValues[4].toInt()
            if (a > 255 || b > 255 || c > 255 || d > 255) return true
            if (a == 0 || a == 10 || a == 127) return true
            if (a == 100 && b in 64..127) return true // CGNAT
            if (a == 169 && b == 254) return true // Link-local / Cloud metadata
            if (a == 172 && b in 16..31) return true
            if (a == 192 && b == 168) return true
            if (a >= 224) return true // Multicast / Reserved
        }
        return false
    }

    private fun isSafePublicHttpUrl(raw: String): Boolean {
        if (raw.isBlank()) return false
        for (ch in raw) {
            if (ch.code < 0x20 || ch.code == 0x7F) return false
        }
        val uri = try { Uri.parse(raw) } catch (_: Exception) { null } ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase()?.trim() ?: ""
        if ((scheme != "http" && scheme != "https") || host.isBlank()) return false
        if (!uri.userInfo.isNullOrEmpty()) return false
        if (isPrivateOrBlockedHost(host)) return false
        return true
    }

    private fun playInternal(
        url: String,
        preferSoftwareVideo: Boolean,
        referer: String? = currentPlayReferer,
        seekToMs: Long = C.TIME_UNSET
    ) {
        cancelPendingSurfaceCallbacks()
        if (isVlcActive) stopVlcInternal()
        if (exoPlayer == null || playerUsesSoftwareVideo != preferSoftwareVideo) {
            buildExoPlayer(preferSoftwareVideo)
        }
        val player = exoPlayer ?: return

        setNativeVideoLayerActive(true)
        videoAspectFrame.resizeMode = currentResizeMode
        firstFrameRendered = false
        needsReprepareOnResume = false
        lastAspectRatio = 0f
        cachedBufferSec = 0.0
        cachedFps = 0f
        lastReportedBitrateBps = 0
        lastTelemetryRenderedFrames = -1
        lastTelemetryPosMs = -1L
        midStreamVideoFrozenTicks = 0
        cachedAudioTracksJson = "[]"

        val uri = Uri.parse(url)
        val lower = url.lowercase()
        val isHls = lower.contains(".m3u8") || lower.contains("m3u8?")
        val itemBuilder = MediaItem.Builder().setUri(uri).setTag(currentPlaySeq)
        if (isHls) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
            if (!cachedIsVod) {
                itemBuilder.setLiveConfiguration(
                    MediaItem.LiveConfiguration.Builder()
                        .setTargetOffsetMs(4500L)
                        .setMinPlaybackSpeed(0.97f)
                        .setMaxPlaybackSpeed(1.03f)
                        .build()
                )
            }
        }
        val mediaItem = itemBuilder.build()

        val cleanRef = sanitizeHttpHeaderValue(referer)?.takeIf { isSafePublicHttpUrl(it) }
        val mediaSource = if (cleanRef != null) {
            val refUri = Uri.parse(cleanRef)
            val refAuth = refUri.authority
            val reqProps = if (!refAuth.isNullOrBlank()) {
                mapOf("Referer" to cleanRef, "Origin" to "${refUri.scheme}://$refAuth")
            } else {
                mapOf("Referer" to cleanRef)
            }
            val tsFlags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES
            val errorPolicy = DefaultLoadErrorHandlingPolicy(2)
            if (isHls) {
                val hlsHttp = OkHttpDataSource.Factory(hlsOkHttpClient!!)
                    .setUserAgent(USER_AGENT)
                    .setDefaultRequestProperties(reqProps)
                HlsMediaSource.Factory(hlsHttp)
                    .setExtractorFactory(DefaultHlsExtractorFactory(tsFlags, false))
                    .setAllowChunklessPreparation(false)
                    .setLoadErrorHandlingPolicy(errorPolicy)
                    .createMediaSource(mediaItem)
            } else {
                val rawHttp = OkHttpDataSource.Factory(okHttpClient!!)
                    .setUserAgent(USER_AGENT)
                    .setDefaultRequestProperties(reqProps)
                DefaultMediaSourceFactory(rawHttp, DefaultExtractorsFactory().setTsExtractorFlags(tsFlags))
                    .setLoadErrorHandlingPolicy(errorPolicy)
                    .createMediaSource(mediaItem)
            }
        } else if (isHls) {
            hlsMediaSourceFactory!!.createMediaSource(mediaItem)
        } else {
            defaultMediaSourceFactory!!.createMediaSource(mediaItem)
        }

        currentPlayIsHls = isHls
        val cleanParams = player.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
        if (!isHls && preferredAudioLang.isNotEmpty()) {
            cleanParams.setPreferredAudioLanguage(preferredAudioLang)
        } else {
            cleanParams.setPreferredAudioLanguage(null)
        }
        val prepareSeq = currentPlaySeq
        stoppedByLifecycle = false
        activePreparedSeq = prepareSeq
        hwFreezeCheckSeq = -1
        readyProbeStartPosMs = -1L
        readyProbeStartWallMs = 0L
        player.trackSelectionParameters = cleanParams.build()

        var started = false
        fun bindSurfaceAndPrepare() {
            if (started) return
            if (prepareSeq != currentPlaySeq || !isPlayingActive || isVlcActive || exoPlayer !== player) return
            started = true
            cancelPendingSurfaceCallbacks()
            try {
                player.setVideoSurfaceView(exoSurfaceView)
                player.setMediaSource(mediaSource)
                if (seekToMs > 0L) {
                    player.seekTo(seekToMs)
                }
                player.prepare()
                player.playWhenReady = true
            } catch (_: Exception) {}
            mainHandler.removeCallbacks(hwFreezeCheckRunnable)
            mainHandler.removeCallbacks(telemetryTicker)
            mainHandler.postDelayed(telemetryTicker, 1000L)
        }

        // Wait for valid Surface before calling MediaCodec prepare() to prevent PlaceholderSurface black-screen bugs
        val holder = exoSurfaceView.holder
        val surfValid = try { holder.surface != null && holder.surface.isValid } catch (_: Exception) { false }
        if (surfValid && exoSurfaceView.width > 0 && exoSurfaceView.height > 0) {
            bindSurfaceAndPrepare()
        } else {
            val cb = object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) {
                    bindSurfaceAndPrepare()
                }
                override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
                    if (width > 0 && height > 0) bindSurfaceAndPrepare()
                }
                override fun surfaceDestroyed(h: SurfaceHolder) {}
            }
            pendingExoSurfaceCallback = cb
            holder.addCallback(cb)
            val fallback = Runnable { bindSurfaceAndPrepare() }
            pendingExoSurfaceTimeout = fallback
            mainHandler.postDelayed(fallback, 400L)
        }
    }

    private fun resolveAppVersion(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "2.6.9"
        } catch (_: Exception) {
            "2.6.9"
        }
    }

    private fun loadPortal() {
        mainHandler.removeCallbacks(bootTimeoutRunnable)
        pendingHideOverlaysRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHideOverlaysRunnable = null
        portalLoadFinished = false
        portalHasError = false
        portalErrorIsTimeout = false
        errorOverlay.visibility = View.GONE
        splashOverlay.animate().cancel()
        splashOverlay.alpha = 1f
        splashStatusText.text = "იტვირთება..."
        splashOverlay.visibility = View.VISIBLE
        mainHandler.postDelayed(bootTimeoutRunnable, BOOT_TIMEOUT_MS)
        try {
            webView.stopLoading()
            webView.loadUrl(PORTAL_URL)
        } catch (_: Exception) {
            showPortalError(
                "პორტალის გახსნა ვერ მოხერხდა",
                "სცადეთ ხელახლა ან გადატვირთეთ აპლიკაცია"
            )
        }
    }

    private fun showPortalError(title: String, detail: String, isTimeout: Boolean = false) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            mainHandler.removeCallbacks(bootTimeoutRunnable)
            pendingHideOverlaysRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingHideOverlaysRunnable = null
            portalHasError = true
            portalErrorIsTimeout = isTimeout
            splashOverlay.animate().cancel()
            splashOverlay.alpha = 1f
            splashOverlay.visibility = View.GONE
            errorTitleText.text = title
            errorDetailText.text = detail
            errorOverlay.visibility = View.VISIBLE
            btnRetry.post { btnRetry.requestFocus() }
        }
    }

    private fun hidePortalOverlays() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            mainHandler.removeCallbacks(bootTimeoutRunnable)
            if (portalHasError && !portalErrorIsTimeout) return@runOnUiThread
            portalHasError = false
            portalErrorIsTimeout = false
            portalLoadFinished = true
            errorOverlay.visibility = View.GONE
            if (splashOverlay.visibility == View.VISIBLE) {
                splashOverlay.animate().cancel()
                splashOverlay.animate()
                    .alpha(0f)
                    .setDuration(150L)
                    .withEndAction {
                        splashOverlay.visibility = View.GONE
                        splashOverlay.alpha = 1f
                    }
                    .start()
            } else {
                splashOverlay.visibility = View.GONE
            }
            webView.setBackgroundColor(Color.TRANSPARENT)
            webView.requestFocus()
        }
    }

    private fun mapWebErrorDetail(errorCode: Int): Pair<String, String> {
        return when (errorCode) {
            WebViewClient.ERROR_HOST_LOOKUP -> Pair(
                "სერვერი ვერ მოიძებნა (DNS შეცდომა)",
                "შეამოწმეთ ინტერნეტი ან შეცვალეთ DNS (1.1.1.1 / 8.8.8.8)"
            )
            WebViewClient.ERROR_TIMEOUT, WebViewClient.ERROR_CONNECT -> Pair(
                "სერვერთან კავშირი ვერ დამყარდა",
                "შეამოწმეთ ინტერნეტი ან DNS პარამეტრები (1.1.1.1 / 8.8.8.8)"
            )
            WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> Pair(
                "უსაფრთხო კავშირის შეცდომა (SSL)",
                "შეამოწმეთ ტელევიზორის თარიღი/დრო ან DNS (1.1.1.1 / 8.8.8.8)"
            )
            else -> Pair(
                "სერვერთან კავშირი ვერ დამყარდა",
                "შეამოწმეთ ინტერნეტი ან DNS (1.1.1.1 / 8.8.8.8) — კოდი: $errorCode"
            )
        }
    }

    private fun stopPlaybackForRecovery() {
        cancelPendingSurfaceCallbacks()
        currentPlaySeq++
        activePreparedSeq = -1
        hwFreezeCheckSeq = -1
        isPlayingActive = false
        firstFrameRendered = false
        isPipMode = false
        lastPipRect = null
        currentPlayUrl = ""
        currentPlayReferer = null
        cachedIsVod = false
        jsPaused = false
        needsReprepareOnResume = false
        resumePositionMs = C.TIME_UNSET
        stoppedByLifecycle = false
        tsMuxedTracks = emptyList()
        tsActiveAudioIdx = 0
        tsManualAudioSelected = false
        tsSegmentInspected = false
        tsSingleAudioConfirmed = false
        tsNoPmtCount.set(0)
        mainHandler.removeCallbacks(hwFreezeCheckRunnable)
        mainHandler.removeCallbacks(telemetryTicker)
        stopVlcInternal()
        try {
            exoPlayer?.stop()
            exoPlayer?.clearMediaItems()
        } catch (_: Exception) {}
        setNativeVideoLayerActive(false)
    }

    private fun recreateWebViewAfterCrash() {
        if (isWebViewRecreating || isFinishing || isDestroyed) return
        isWebViewRecreating = true
        runOnUiThread {
            try {
                stopPlaybackForRecovery()
                val idx = rootContainer.indexOfChild(webView)
                try {
                    webView.stopLoading()
                    webView.removeJavascriptInterface("OTTAndroid")
                    rootContainer.removeView(webView)
                    webView.destroy()
                } catch (_: Exception) {}

                val fresh = WebView(this)
                fresh.id = R.id.web_view
                fresh.layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                fresh.setBackgroundColor(Color.TRANSPARENT)
                fresh.isFocusable = true
                fresh.isFocusableInTouchMode = true

                val insertIdx = if (idx >= 0) {
                    idx
                } else {
                    val splashIdx = rootContainer.indexOfChild(splashOverlay)
                    if (splashIdx >= 0) splashIdx else rootContainer.childCount
                }
                rootContainer.addView(fresh, insertIdx)
                webView = fresh
                initWebView()
            } catch (_: Exception) {
                showPortalError(
                    "ბრაუზერის პროცესი გადაიტვირთა",
                    "დააჭირეთ „ხელახლა ცდა“-ს პორტალის აღსადგენად"
                )
            } finally {
                isWebViewRecreating = false
            }
        }
    }

    private fun isMainPortalDocumentUrl(url: String?): Boolean {
        if (url.isNullOrBlank() || !isAllowedPortalUrl(url)) return false
        val clean = url.substringBefore("?").substringBefore("#").trimEnd('/')
        val portalBase = PORTAL_URL.trimEnd('/')
        val currentMain = try {
            webView.url?.substringBefore("?")?.substringBefore("#")?.trimEnd('/')
        } catch (_: Exception) {
            null
        }
        return clean.equals(portalBase, ignoreCase = true) ||
            (currentMain != null && clean.equals(currentMain, ignoreCase = true))
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebView() {
        webView.setBackgroundColor(Color.TRANSPARENT)

        val ws = webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.mediaPlaybackRequiresUserGesture = false
        ws.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW // CRITICAL v2.6.1: Required for HLS.js XHR to http:// IPTV streams
        ws.allowFileAccess = false
        ws.allowContentAccess = false
        ws.cacheMode = WebSettings.LOAD_DEFAULT
        val appVer = resolveAppVersion()
        if (!ws.userAgentString.contains("OTTGeoAndroid/")) {
            ws.userAgentString = ws.userAgentString + " OTTGeoAndroid/$appVer"
        }

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return !isAllowedPortalUrl(request?.url?.toString())
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return !isAllowedPortalUrl(url)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (isAllowedPortalUrl(url)) {
                    portalHasError = false
                    portalErrorIsTimeout = false
                    mainHandler.removeCallbacks(bootTimeoutRunnable)
                    mainHandler.postDelayed(bootTimeoutRunnable, BOOT_TIMEOUT_MS)
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && request?.isForMainFrame == true) {
                    val code = error?.errorCode ?: -1
                    val (title, detail) = mapWebErrorDetail(code)
                    showPortalError(title, detail)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                // On API 21-22 this fires for subresources too; only treat main portal document failures as fatal
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M && isMainPortalDocumentUrl(failingUrl)) {
                    val (title, detail) = mapWebErrorDetail(errorCode)
                    showPortalError(title, detail)
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && request?.isForMainFrame == true) {
                    val status = errorResponse?.statusCode ?: 0
                    if (status >= 500) {
                        showPortalError(
                            "სერვერი დროებით მიუწვდომელია (HTTP $status)",
                            "სცადეთ რამდენიმე წამში ხელახლა"
                        )
                    }
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                // Always fail closed on SSL errors — never call handler.proceed()
                handler?.cancel()
                if (isMainPortalDocumentUrl(error?.url)) {
                    showPortalError(
                        "უსაფრთხო კავშირის შეცდომა (SSL)",
                        "შეამოწმეთ ტელევიზორის თარიღი/დრო ან DNS (1.1.1.1 / 8.8.8.8)"
                    )
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if ((!portalHasError || portalErrorIsTimeout) && isAllowedPortalUrl(url)) {
                    pendingHideOverlaysRunnable?.let { mainHandler.removeCallbacks(it) }
                    val r = Runnable {
                        pendingHideOverlaysRunnable = null
                        hidePortalOverlays()
                    }
                    pendingHideOverlaysRunnable = r
                    mainHandler.postDelayed(r, 120L)
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (view !== webView) return true
                recreateWebViewAfterCrash()
                return true
            }
        }
        webView.addJavascriptInterface(AndroidBridge(), "OTTAndroid")
        loadPortal()
    }

    private fun isAllowedPortalUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val uri = Uri.parse(url)
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host.equals(ALLOWED_PORTAL_HOST, ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    private fun evalJs(js: String) {
        if (isFinishing || isDestroyed || isWebViewRecreating) return
        mainHandler.post {
            if (isFinishing || isDestroyed || isWebViewRecreating) return@post
            try {
                webView.evaluateJavascript(js, null)
            } catch (_: Exception) {}
        }
    }

    private fun applyPipRect(leftFrac: Float, topFrac: Float, widthFrac: Float, heightFrac: Float) {
        if (!leftFrac.isFinite() || !topFrac.isFinite() || !widthFrac.isFinite() || !heightFrac.isFinite()) return
        val lf = leftFrac.coerceIn(0f, 0.95f)
        val tf = topFrac.coerceIn(0f, 0.95f)
        val wf = widthFrac.coerceIn(0.05f, 1f - lf)
        val hf = heightFrac.coerceIn(0.05f, 1f - tf)
        isPipMode = true
        lastPipRect = floatArrayOf(lf, tf, wf, hf)
        rootContainer.post {
            val totalW = rootContainer.width
            val totalH = rootContainer.height
            if (totalW <= 0 || totalH <= 0) return@post
            val lp = videoAspectFrame.layoutParams as FrameLayout.LayoutParams
            lp.gravity = Gravity.TOP or Gravity.START
            lp.leftMargin = (totalW * lf).toInt()
            lp.topMargin = (totalH * tf).toInt()
            lp.width = (totalW * wf).toInt()
            lp.height = (totalH * hf).toInt()
            videoAspectFrame.layoutParams = lp
            videoAspectFrame.requestLayout()
            vlcVideoLayout.layoutParams = FrameLayout.LayoutParams(lp)
            vlcVideoLayout.requestLayout()
        }
    }

    private fun applyPipBounds(pip: Boolean) {
        isPipMode = pip
        if (!pip) lastPipRect = null
        rootContainer.post {
            val totalW = rootContainer.width
            val totalH = rootContainer.height
            if (totalW <= 0 || totalH <= 0) return@post

            val lp = videoAspectFrame.layoutParams as FrameLayout.LayoutParams
            if (!pip) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                lp.leftMargin = 0
                lp.topMargin = 0
                lp.gravity = Gravity.CENTER
            } else if (totalH > totalW) {
                lp.gravity = Gravity.TOP or Gravity.START
                lp.leftMargin = 0
                lp.topMargin = (totalH * 0.064f).toInt()
                lp.width = totalW
                lp.height = (totalH * 0.28f).toInt()
            } else {
                lp.gravity = Gravity.TOP or Gravity.START
                lp.leftMargin = (totalW * 0.607f).toInt()
                lp.topMargin = (totalH * 0.084f).toInt()
                lp.width = (totalW * 0.369f).toInt()
                lp.height = (totalH * 0.340f).toInt()
            }
            videoAspectFrame.layoutParams = lp
            videoAspectFrame.requestLayout()
            vlcVideoLayout.layoutParams = FrameLayout.LayoutParams(lp)
            vlcVideoLayout.requestLayout()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) {
                    handleBackKeyPress()
                }
                return true
            }
            if (event.action == KeyEvent.ACTION_UP) {
                return true
            }
        }
        if (splashOverlay.visibility == View.VISIBLE) {
            return when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_CHANNEL_UP,
                KeyEvent.KEYCODE_CHANNEL_DOWN,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PAUSE,
                KeyEvent.KEYCODE_MEDIA_REWIND,
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> true
                else -> super.dispatchKeyEvent(event)
            }
        }
        if (errorOverlay.visibility != View.VISIBLE) {
            val allowRepeat = event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND || event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
            val hwAct = when (event.keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP -> "ch_up"
                KeyEvent.KEYCODE_CHANNEL_DOWN -> "ch_down"
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "play_pause"
                KeyEvent.KEYCODE_MEDIA_PLAY -> "play"
                KeyEvent.KEYCODE_MEDIA_PAUSE -> "pause"
                KeyEvent.KEYCODE_MEDIA_REWIND -> "rw"
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "ff"
                KeyEvent.KEYCODE_INFO -> "info"
                KeyEvent.KEYCODE_GUIDE -> "guide"
                KeyEvent.KEYCODE_PROG_RED -> "red"
                KeyEvent.KEYCODE_PROG_GREEN -> "green"
                KeyEvent.KEYCODE_PROG_YELLOW -> "yellow"
                KeyEvent.KEYCODE_PROG_BLUE -> "blue"
                else -> null
            }
            if (hwAct != null) {
                if (event.action == KeyEvent.ACTION_DOWN && (allowRepeat || event.repeatCount == 0)) {
                    evalJs("if(window.onAndroidHardwareKey)onAndroidHardwareKey('$hwAct');")
                }
                if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        super.onPause()
        pausedAtMs = System.currentTimeMillis()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip) {
            try {
                if (isVlcActive) {
                    val vp = vlcPlayer
                    val seq = activeVlcSeq
                    if (vp != null && seq > 0) {
                        submitVlcTask {
                            if (seq == activeVlcSeq && isVlcActive) {
                                try { vp.pause() } catch (_: Exception) {}
                            }
                        }
                    }
                } else {
                    exoPlayer?.playWhenReady = false
                    exoPlayer?.pause()
                }
            } catch (_: Exception) {}
            try { webView.onPause() } catch (_: Exception) {}
        }
    }

    override fun onStop() {
        super.onStop()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip) {
            cancelPendingSurfaceCallbacks()
            cancelPendingVlcLayoutWait()
            mainHandler.removeCallbacks(hwFreezeCheckRunnable)
            mainHandler.removeCallbacks(telemetryTicker)
            mainHandler.removeCallbacks(vlcStartWatchdogRunnable)
            try {
                if (isPlayingActive) {
                    stoppedByLifecycle = true
                    if (cachedIsVod && cachedPositionSec > 1.0) {
                        resumePositionMs = (cachedPositionSec * 1000.0).toLong()
                    }
                }
                if (isVlcActive) {
                    vlcPlayingSeq = -1
                    abandonVlcAudioFocus()
                    val vp = vlcPlayer
                    if (vp != null) {
                        try { vp.detachViews() } catch (_: Exception) {}
                        submitVlcTask {
                            try { vp.stop() } catch (_: Exception) {}
                        }
                    }
                } else {
                    exoPlayer?.playWhenReady = false
                    exoPlayer?.stop()
                }
            } catch (_: Exception) {}
        }
    }

    override fun onResume() {
        super.onResume()
        try {
            webView.onResume()
        } catch (_: Exception) {}
        val sleptMs = if (pausedAtMs > 0L) (System.currentTimeMillis() - pausedAtMs).coerceAtLeast(0L) else 0L
        pausedAtMs = 0L
        hideSystemBars()

        val pendingApk = pendingInstallApk
        if (pendingApk != null && pendingApk.exists()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                pendingInstallApk = null
                if (verifyDownloadedApkSignature(pendingApk)) {
                    launchApkInstaller(pendingApk)
                } else {
                    try { pendingApk.delete() } catch (_: Exception) {}
                }
            }
        }

        if (isPlayingActive) {
            val savedSeekMs = if (cachedIsVod && resumePositionMs > 0L) resumePositionMs else C.TIME_UNSET
            if (isVlcActive) {
                if (jsPaused) {
                    if (stoppedByLifecycle) needsReprepareOnResume = true
                    setNativeVideoLayerActive(true)
                } else if ((sleptMs >= STANDBY_RECONNECT_MS || stoppedByLifecycle) && currentPlayUrl.isNotEmpty()) {
                    currentPlaySeq++
                    startVlcPlayback(
                        currentPlayUrl,
                        currentPlayReferer,
                        notifyFallback = false,
                        forceSwVlc = vlcUsedSoftwareDecode,
                        seekToMs = savedSeekMs,
                        isVodStream = cachedIsVod
                    )
                } else {
                    setNativeVideoLayerActive(true)
                    requestVlcAudioFocus()
                    val vp = vlcPlayer
                    val seq = activeVlcSeq
                    if (vp != null && seq > 0) {
                        submitVlcTask {
                            if (seq == activeVlcSeq && isVlcActive && !jsPaused) {
                                try { vp.play() } catch (_: Exception) {}
                            }
                        }
                    }
                }
            } else {
                try { exoPlayer?.setVideoSurfaceView(exoSurfaceView) } catch (_: Exception) {}
                if (jsPaused) {
                    if (stoppedByLifecycle || exoPlayer?.playbackState == Player.STATE_IDLE) {
                        needsReprepareOnResume = true
                    }
                    setNativeVideoLayerActive(true)
                } else if ((sleptMs >= STANDBY_RECONNECT_MS || stoppedByLifecycle || exoPlayer?.playbackState == Player.STATE_IDLE) && currentPlayUrl.isNotEmpty()) {
                    currentPlaySeq++
                    playInternal(
                        currentPlayUrl,
                        preferSoftwareVideo = playerUsesSoftwareVideo,
                        referer = currentPlayReferer,
                        seekToMs = savedSeekMs
                    )
                } else {
                    setNativeVideoLayerActive(true)
                    try { exoPlayer?.play() } catch (_: Exception) {}
                }
            }
        }

        if (portalLoadFinished && sleptMs >= STANDBY_RECONNECT_MS) {
            evalJs("if(window.onAndroidAppResume)onAndroidAppResume($sleptMs);")
        }
    }

    private fun parseHttpDateMs(headerVal: String?): Long {
        if (headerVal.isNullOrBlank()) return 0L
        val formats = arrayOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy"
        )
        for (fmt in formats) {
            try {
                val sdf = SimpleDateFormat(fmt, Locale.US)
                sdf.timeZone = TimeZone.getTimeZone("GMT")
                val d = sdf.parse(headerVal.trim())
                if (d != null) return d.time
            } catch (_: Exception) {}
        }
        return 0L
    }

    @Suppress("DEPRECATION")
    private fun extractPackageCertDigests(pkgInfo: PackageInfo?): Set<String> {
        if (pkgInfo == null) return emptySet()
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val si = pkgInfo.signingInfo ?: return emptySet()
            if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
        } else {
            pkgInfo.signatures
        } ?: return emptySet()
        val out = HashSet<String>()
        val md = MessageDigest.getInstance("SHA-256")
        for (sig in sigs) {
            val digest = md.digest(sig.toByteArray())
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) sb.append(String.format(Locale.US, "%02x", b))
            out.add(sb.toString())
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun verifyDownloadedApkSignature(apkFile: File): Boolean {
        return try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val installedInfo = packageManager.getPackageInfo(packageName, flags)
            val archiveInfo = packageManager.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return false
            if (archiveInfo.packageName != packageName) return false
            val installedVer = PackageInfoCompat.getLongVersionCode(installedInfo)
            val archiveVer = PackageInfoCompat.getLongVersionCode(archiveInfo)
            if (archiveVer < installedVer) return false
            val installedDigests = extractPackageCertDigests(installedInfo)
            val archiveDigests = extractPackageCertDigests(archiveInfo)
            installedDigests.isNotEmpty() && installedDigests == archiveDigests
        } catch (_: Exception) {
            false
        }
    }

    private fun launchApkInstaller(apkFile: File) {
        if (isFinishing || isDestroyed) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                pendingInstallApk = apkFile
                val msg = JSONObject.quote("ჩართეთ „უცნობი აპების ინსტალაცია“ OTTGEO-სთვის")
                evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(100,$msg,false);")
                val permIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                permIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(permIntent)
                return
            }
            val apkUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(installIntent)
        } catch (_: Exception) {
            val err = JSONObject.quote("ინსტალატორის გახსნა ვერ მოხერხდა")
            evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(0,$err,true);")
        }
    }

    override fun onDestroy() {
        cancelPendingSurfaceCallbacks()
        cancelPendingVlcLayoutWait()
        pendingHideOverlaysRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHideOverlaysRunnable = null
        mainHandler.removeCallbacks(bootTimeoutRunnable)
        mainHandler.removeCallbacks(hwFreezeCheckRunnable)
        mainHandler.removeCallbacks(telemetryTicker)
        mainHandler.removeCallbacks(vlcStartWatchdogRunnable)
        mainHandler.removeCallbacks(vlcIdleReleaseRunnable)
        try { okHttpClient?.dispatcher?.cancelAll() } catch (_: Exception) {}
        try { hlsOkHttpClient?.dispatcher?.cancelAll() } catch (_: Exception) {}
        try { otaOkHttpClient?.dispatcher?.cancelAll() } catch (_: Exception) {}
        abandonVlcAudioFocus()
        releaseVlcInstanceAsync()
        try {
            exoPlayer?.clearVideoSurfaceView(exoSurfaceView)
            exoPlayer?.release()
        } catch (_: Exception) {}
        exoPlayer = null
        try {
            webView.stopLoading()
            webView.removeJavascriptInterface("OTTAndroid")
            rootContainer.removeView(webView)
            webView.destroy()
        } catch (_: Exception) {}
        try { vlcExecutor.shutdown() } catch (_: Exception) {}
        try { ioExecutor.shutdown() } catch (_: Exception) {}
        super.onDestroy()
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun isTv(): Boolean {
            return isTelevisionDevice()
        }

        @JavascriptInterface
        fun getEngineName(): String {
            return "ExoPlayer"
        }

        @JavascriptInterface
        fun getActiveNativeEngine(): String {
            return if (isVlcActive) "VLC" else "Exo"
        }

        @JavascriptInterface
        fun getVideoDecoderMode(): String {
            return videoDecoderMode
        }

        @JavascriptInterface
        fun setVideoDecoderMode(mode: String) {
            runOnUiThread {
                val m = mode.trim().lowercase()
                videoDecoderMode = if (m == "hw" || m == "sw") m else "auto"
                try {
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit()
                        .putString(KEY_DEC_MODE, videoDecoderMode)
                        .apply()
                } catch (_: Exception) {}
                if (isPlayingActive && currentPlayUrl.isNotEmpty()) {
                    currentPlaySeq++
                    val seekMs = if (cachedIsVod && cachedPositionSec > 1.0) (cachedPositionSec * 1000.0).toLong() else C.TIME_UNSET
                    tsMuxedTracks = emptyList()
                    tsActiveAudioIdx = 0
                    tsManualAudioSelected = false
                    tsSegmentInspected = false
                    tsSingleAudioConfirmed = false
                    tsNoPmtCount.set(0)
                    if (isVlcActive) {
                        val forceSw = (videoDecoderMode != "hw")
                        startVlcPlayback(
                            currentPlayUrl,
                            currentPlayReferer,
                            notifyFallback = false,
                            forceSwVlc = forceSw,
                            seekToMs = seekMs,
                            isVodStream = cachedIsVod
                        )
                    } else {
                        val wantSw = when (videoDecoderMode) {
                            "sw" -> true
                            "hw" -> false
                            else -> swVideoChannelKeys.contains(channelKeyFromUrl(currentPlayUrl))
                        }
                        hwTriedInSession = !wantSw
                        swTriedInSession = wantSw
                        vlcTriedInSession = false
                        pendingSwVideoKey = null
                        readyProbeStartPosMs = -1L
                        readyProbeStartWallMs = 0L
                        playInternal(currentPlayUrl, preferSoftwareVideo = wantSw, referer = currentPlayReferer, seekToMs = seekMs)
                    }
                }
            }
        }

        @JavascriptInterface
        fun getAppVersion(): String {
            return resolveAppVersion()
        }

        @JavascriptInterface
        fun notifyPortalReady() {
            hidePortalOverlays()
        }

        @JavascriptInterface
        fun checkApkUpdate() {
            val client = otaOkHttpClient ?: okHttpClient ?: return
            submitIoTask {
                try {
                    val req = Request.Builder()
                        .url(APK_UPDATE_URL)
                        .head()
                        .header("Cache-Control", "no-cache")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@submitIoTask
                        val lastModHeader = resp.header("Last-Modified") ?: ""
                        val etagHeader = (resp.header("ETag") ?: "").trim()
                        val contentLen = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        val serverLastModMs = parseHttpDateMs(lastModHeader)

                        val pkgInfo = packageManager.getPackageInfo(packageName, 0)
                        val installedAtMs = pkgInfo.lastUpdateTime
                        val curVerCode = PackageInfoCompat.getLongVersionCode(pkgInfo)
                        val installedApkBytes = try { File(applicationInfo.sourceDir).length() } catch (_: Exception) { -1L }

                        val rawSig = "$lastModHeader|$etagHeader|$contentLen"
                        val contentSig = if (etagHeader.isNotEmpty() || contentLen > 0L) "$etagHeader|$contentLen" else ""
                        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        val savedVer = prefs.getLong(KEY_UPD_BASE_VER, -1L)
                        val savedInstalledAt = prefs.getLong(KEY_UPD_INSTALLED_AT, -1L)
                        val savedSig = prefs.getString(KEY_UPD_BASE_SIG, "") ?: ""

                        val hasUpdate: Boolean = if (contentLen > 0L && installedApkBytes > 0L && installedApkBytes == contentLen) {
                            // Exact installed APK byte-size matches server binary — immune to clock skew & same-versionCode re-installs
                            prefs.edit()
                                .putLong(KEY_UPD_BASE_VER, curVerCode)
                                .putLong(KEY_UPD_INSTALLED_AT, installedAtMs)
                                .apply { if (contentSig.isNotEmpty()) putString(KEY_UPD_BASE_SIG, contentSig) }
                                .apply()
                            false
                        } else if (contentSig.isNotEmpty()) {
                            if (savedVer != curVerCode || savedInstalledAt != installedAtMs || savedSig.isEmpty()) {
                                // Record baseline for newly installed build (including same-versionCode overwrite)
                                prefs.edit()
                                    .putLong(KEY_UPD_BASE_VER, curVerCode)
                                    .putLong(KEY_UPD_INSTALLED_AT, installedAtMs)
                                    .putString(KEY_UPD_BASE_SIG, contentSig)
                                    .apply()
                                installedAtMs > 1_700_000_000_000L &&
                                    serverLastModMs > 1_700_000_000_000L &&
                                    serverLastModMs > installedAtMs + 300_000L
                            } else {
                                savedSig != contentSig
                            }
                        } else if (installedAtMs > 1_700_000_000_000L && serverLastModMs > 1_700_000_000_000L) {
                            serverLastModMs > installedAtMs + 300_000L
                        } else {
                            false
                        }

                        val sizeMb = if (contentLen > 0L) String.format(Locale.US, "%.1f", contentLen / (1024.0 * 1024.0)) else ""
                        val jsSize = JSONObject.quote(sizeMb)
                        val jsSig = JSONObject.quote(rawSig)
                        evalJs("if(window.onAndroidApkUpdateAvailable)onAndroidApkUpdateAvailable($hasUpdate,$jsSize,$jsSig);")
                    }
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun startApkUpdate() {
            if (!isApkDownloading.compareAndSet(false, true)) return
            val client = otaOkHttpClient ?: okHttpClient ?: run {
                isApkDownloading.set(false)
                return
            }
            submitIoTask {
                val updDir = File(cacheDir, "updates")
                val tmpFile = File(updDir, "ottgeo-update.tmp")
                try {
                    val req = Request.Builder()
                        .url(APK_UPDATE_URL)
                        .header("Cache-Control", "no-cache")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body
                        if (!resp.isSuccessful || body == null) {
                            val err = JSONObject.quote("სერვერიდან ფაილის გადმოწერა ვერ მოხერხდა (${resp.code})")
                            evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(0,$err,true);")
                            return@submitIoTask
                        }
                        val total = body.contentLength()
                        if (total > MAX_APK_BYTES) {
                            val err = JSONObject.quote("ფაილის ზომა აღემატება დასაშვებ ლიმიტს")
                            evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(0,$err,true);")
                            return@submitIoTask
                        }
                        if (!updDir.exists()) updDir.mkdirs()
                        val apkFile = File(updDir, "ottgeo-update.apk")

                        var readTotal = 0L
                        body.byteStream().use { input ->
                            FileOutputStream(tmpFile).use { output ->
                                val buf = ByteArray(16384)
                                var lastPct = -1
                                var n: Int
                                while (input.read(buf).also { n = it } != -1) {
                                    readTotal += n
                                    if (readTotal > MAX_APK_BYTES) {
                                        throw IllegalStateException("APK exceeds size limit")
                                    }
                                    output.write(buf, 0, n)
                                    if (total > 0L) {
                                        val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 99)
                                        if (pct >= lastPct + 3 || pct == 99) {
                                            lastPct = pct
                                            val st = JSONObject.quote("გადმოწერა: $pct%")
                                            evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress($pct,$st,false);")
                                        }
                                    }
                                }
                                output.flush()
                            }
                        }

                        if (total > 0L && readTotal != total) {
                            tmpFile.delete()
                            val err = JSONObject.quote("გადმოწერა არასრულად დასრულდა — სცადეთ ხელახლა")
                            evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(0,$err,true);")
                            return@submitIoTask
                        }

                        val hasZipMagic = tmpFile.length() > 1_000_000L && tmpFile.inputStream().use {
                            it.read() == 0x50 && it.read() == 0x4B
                        }
                        if (!hasZipMagic || !verifyDownloadedApkSignature(tmpFile)) {
                            tmpFile.delete()
                            val err = JSONObject.quote("APK ფაილის ვალიდაცია/ხელმოწერა ვერ დადასტურდა")
                            evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(0,$err,true);")
                            return@submitIoTask
                        }
                        if (apkFile.exists()) apkFile.delete()
                        if (!tmpFile.renameTo(apkFile)) {
                            tmpFile.copyTo(apkFile, overwrite = true)
                            tmpFile.delete()
                        }
                        if (!apkFile.exists() || apkFile.length() <= 1_000_000L) {
                            val err = JSONObject.quote("ფაილის შენახვა ვერ მოხერხდა")
                            evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(0,$err,true);")
                            return@submitIoTask
                        }

                        val doneMsg = JSONObject.quote("გადმოწერა დასრულდა — იხსნება ინსტალატორი...")
                        evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(100,$doneMsg,false);")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                launchApkInstaller(apkFile)
                            }
                        }
                    }
                } catch (_: Exception) {
                    try { tmpFile.delete() } catch (_: Exception) {}
                    val err = JSONObject.quote("ქსელის შეცდომა გადმოწერისას")
                    evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(0,$err,true);")
                } finally {
                    isApkDownloading.set(false)
                }
            }
        }

        @JavascriptInterface
        fun exitApp() {
            runOnUiThread {
                performCleanExit()
            }
        }

        @JavascriptInterface
        fun clearSwCache() {
            runOnUiThread {
                swVideoChannelKeys.clear()
                vlcVideoChannelKeys.clear()
                try {
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit()
                        .remove(KEY_SW_VIDEO)
                        .remove(KEY_VLC_VIDEO_TTL)
                        .remove(LEGACY_KEY_VLC_VIDEO)
                        .apply()
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun hasVlcKey(url: String): Boolean {
            return try {
                isVlcKeyActive(channelKeyFromUrl(url.trim()))
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun playVlc(url: String) {
            playVlcWithHeaders(url, "")
        }

        @JavascriptInterface
        fun playVlcWithHeaders(url: String, referer: String) {
            playVlcInternalBridge(url, referer, isVodStream = false)
        }

        @JavascriptInterface
        fun playVlcVod(url: String, referer: String) {
            playVlcInternalBridge(url, referer, isVodStream = true)
        }

        private fun playVlcInternalBridge(url: String, referer: String, isVodStream: Boolean) {
            val trimmed = url.trim()
            if (!isSafePublicHttpUrl(trimmed)) {
                runOnUiThread {
                    val msg = JSONObject.quote("არასწორი ან დაბლოკილი სტრიმის მისამართი (URL BLOCKED)")
                    evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
                }
                return
            }
            val cleanRef = sanitizeVlcOptionUrl(referer)
            runOnUiThread {
                currentPlaySeq++
                activePreparedSeq = -1
                hwFreezeCheckSeq = -1
                isPlayingActive = true
                lastAspectRatio = 0f
                val prevUrl = currentPlayUrl
                currentPlayUrl = trimmed
                currentPlayReferer = cleanRef
                if (prevUrl != trimmed) {
                    vlcRebufferBoostMs = 0
                }
                cachedIsVod = isVodStream
                jsPaused = false
                needsReprepareOnResume = false
                resumePositionMs = C.TIME_UNSET
                tsMuxedTracks = emptyList()
                tsActiveAudioIdx = 0
                tsManualAudioSelected = false
                tsSegmentInspected = false
                tsSingleAudioConfirmed = false
                tsNoPmtCount.set(0)
                vlcTriedInSession = true
                val forceSw = (videoDecoderMode != "hw")
                if (!startVlcPlayback(trimmed, cleanRef, notifyFallback = false, forceSwVlc = forceSw, isVodStream = isVodStream)) {
                    stopVlcOnFatalError()
                    val msg = JSONObject.quote("სტრიმი მიუწვდომელია (VLC INIT)")
                    evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
                }
            }
        }

        @JavascriptInterface
        fun play(url: String) {
            playWithHeaders(url, "")
        }

        @JavascriptInterface
        fun playWithHeaders(url: String, referer: String) {
            val trimmed = url.trim()
            if (!isSafePublicHttpUrl(trimmed)) {
                runOnUiThread {
                    val msg = JSONObject.quote("არასწორი ან დაბლოკილი სტრიმის მისამართი (URL BLOCKED)")
                    evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
                }
                return
            }
            val cleanRef = sanitizeHttpHeaderValue(referer)?.takeIf { isSafePublicHttpUrl(it) }
            runOnUiThread {
                currentPlaySeq++
                isPlayingActive = true
                currentPlayUrl = trimmed
                currentPlayReferer = cleanRef
                cachedIsVod = false
                jsPaused = false
                needsReprepareOnResume = false
                resumePositionMs = C.TIME_UNSET
                tsMuxedTracks = emptyList()
                tsActiveAudioIdx = 0
                tsManualAudioSelected = false
                tsSegmentInspected = false
                tsSingleAudioConfirmed = false
                tsNoPmtCount.set(0)
                val chKey = channelKeyFromUrl(trimmed)
                if (videoDecoderMode == "auto" && isVlcKeyActive(chKey)) {
                    vlcTriedInSession = true
                    if (startVlcPlayback(trimmed, cleanRef, notifyFallback = false, forceSwVlc = true)) {
                        return@runOnUiThread
                    }
                    vlcTriedInSession = false
                }
                vlcTriedInSession = false
                val wantSw = when (videoDecoderMode) {
                    "sw" -> true
                    "hw" -> false
                    else -> swVideoChannelKeys.contains(chKey)
                }
                hwTriedInSession = !wantSw
                swTriedInSession = wantSw
                pendingSwVideoKey = null
                readyProbeStartPosMs = -1L
                readyProbeStartWallMs = 0L
                playInternal(trimmed, preferSoftwareVideo = wantSw, referer = cleanRef)
            }
        }

        @JavascriptInterface
        fun stop() {
            runOnUiThread {
                cancelPendingSurfaceCallbacks()
                currentPlaySeq++
                activePreparedSeq = -1
                hwFreezeCheckSeq = -1
                hwTriedInSession = false
                swTriedInSession = false
                vlcTriedInSession = false
                pendingSwVideoKey = null
                readyProbeStartPosMs = -1L
                readyProbeStartWallMs = 0L
                stoppedByLifecycle = false
                needsReprepareOnResume = false
                resumePositionMs = C.TIME_UNSET
                mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                mainHandler.removeCallbacks(telemetryTicker)
                stopVlcInternal()
                isPlayingActive = false
                firstFrameRendered = false
                currentPlayUrl = ""
                currentPlayReferer = null
                lastAspectRatio = 0f
                cachedIsVod = false
                jsPaused = false
                tsMuxedTracks = emptyList()
                tsActiveAudioIdx = 0
                tsManualAudioSelected = false
                tsSegmentInspected = false
                tsSingleAudioConfirmed = false
                tsNoPmtCount.set(0)
                cachedBufferSec = 0.0
                cachedPositionSec = 0.0
                cachedDurationSec = 0.0
                cachedFps = 0f
                cachedAudioTracksJson = "[]"
                try {
                    exoPlayer?.stop()
                    exoPlayer?.clearMediaItems()
                } catch (_: Exception) {}
                setNativeVideoLayerActive(false)
            }
        }

        @JavascriptInterface
        fun pause() {
            runOnUiThread {
                jsPaused = true
                try {
                    if (isVlcActive) {
                        val vp = vlcPlayer
                        val seq = activeVlcSeq
                        if (vp != null && seq > 0) {
                            submitVlcTask {
                                if (seq == activeVlcSeq && isVlcActive) {
                                    try { vp.pause() } catch (_: Exception) {}
                                }
                            }
                        }
                    } else {
                        exoPlayer?.pause()
                    }
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun resume() {
            runOnUiThread {
                jsPaused = false
                val savedSeekMs = if (cachedIsVod && resumePositionMs > 0L) resumePositionMs else C.TIME_UNSET
                try {
                    if (isVlcActive) {
                        if (needsReprepareOnResume && currentPlayUrl.isNotEmpty()) {
                            needsReprepareOnResume = false
                            currentPlaySeq++
                            startVlcPlayback(
                                currentPlayUrl,
                                currentPlayReferer,
                                notifyFallback = false,
                                forceSwVlc = vlcUsedSoftwareDecode,
                                seekToMs = savedSeekMs,
                                isVodStream = cachedIsVod
                            )
                        } else {
                            requestVlcAudioFocus()
                            val vp = vlcPlayer
                            val seq = activeVlcSeq
                            if (vp != null && seq > 0) {
                                submitVlcTask {
                                    if (seq == activeVlcSeq && isVlcActive && !jsPaused) {
                                        try { vp.play() } catch (_: Exception) {}
                                    }
                                }
                            }
                        }
                    } else {
                        val p = exoPlayer
                        if ((needsReprepareOnResume || p?.playbackState == Player.STATE_IDLE) && currentPlayUrl.isNotEmpty()) {
                            needsReprepareOnResume = false
                            currentPlaySeq++
                            playInternal(
                                currentPlayUrl,
                                preferSoftwareVideo = playerUsesSoftwareVideo,
                                referer = currentPlayReferer,
                                seekToMs = savedSeekMs
                            )
                        } else {
                            p?.play()
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun setUserPaused(paused: Boolean) {
            jsPaused = paused
        }

        @JavascriptInterface
        fun setPip(pip: Boolean) {
            applyPipBounds(pip)
        }

        @JavascriptInterface
        fun setPipRect(leftFrac: Float, topFrac: Float, widthFrac: Float, heightFrac: Float) {
            applyPipRect(leftFrac, topFrac, widthFrac, heightFrac)
        }

        @JavascriptInterface
        fun setAspect(mode: String) {
            runOnUiThread {
                currentResizeMode = when (mode.lowercase()) {
                    "zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    "full" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
                videoAspectFrame.resizeMode = currentResizeMode
                if (isVlcActive) applyVlcScaleMode()
            }
        }

        @JavascriptInterface
        fun setPlaybackSpeed(speed: Float) {
            if (!speed.isFinite()) return
            val s = speed.coerceIn(0.25f, 3.0f)
            runOnUiThread {
                if (isVlcActive) {
                    val vp = vlcPlayer ?: return@runOnUiThread
                    val seq = activeVlcSeq
                    if (seq > 0) {
                        submitVlcTask {
                            if (seq == activeVlcSeq && isVlcActive) {
                                try { vp.rate = s } catch (_: Exception) {}
                            }
                        }
                    }
                } else {
                    try { exoPlayer?.setPlaybackSpeed(s) } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        fun getBufferSec(): Double {
            return cachedBufferSec
        }

        @JavascriptInterface
        fun getCurrentPositionSec(): Double {
            return cachedPositionSec
        }

        @JavascriptInterface
        fun getDurationSec(): Double {
            return cachedDurationSec
        }

        @JavascriptInterface
        fun seekTo(sec: Double) {
            if (!sec.isFinite() || sec < 0.0) return
            runOnUiThread {
                if (isVlcActive) {
                    val vp = vlcPlayer ?: return@runOnUiThread
                    val seq = activeVlcSeq
                    val requestedMs = (sec * 1000.0).toLong().coerceAtLeast(0L)
                    cachedPositionSec = requestedMs / 1000.0
                    resumePositionMs = requestedMs
                    if (seq > 0) {
                        submitVlcTask {
                            if (seq != activeVlcSeq || !isVlcActive) return@submitVlcTask
                            try {
                                var targetMs = requestedMs
                                val durMs = vp.length
                                if (durMs > 1000L) targetMs = targetMs.coerceAtMost(durMs - 1000L)
                                vp.time = targetMs
                                cachedPositionSec = targetMs / 1000.0
                                resumePositionMs = targetMs
                            } catch (_: Exception) {}
                        }
                    }
                    return@runOnUiThread
                }
                val p = exoPlayer ?: return@runOnUiThread
                try {
                    var targetMs = (sec * 1000.0).toLong().coerceAtLeast(0L)
                    val durMs = p.duration
                    if (durMs > 1000L && durMs != C.TIME_UNSET) {
                        targetMs = targetMs.coerceAtMost(durMs - 1000L)
                    }
                    p.seekTo(targetMs)
                    cachedPositionSec = targetMs / 1000.0
                    resumePositionMs = targetMs
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun getFps(): Float {
            return cachedFps
        }

        @JavascriptInterface
        fun getAudioTracks(): String {
            return cachedAudioTracksJson
        }

        @JavascriptInterface
        fun setPreferredAudioLanguage(langCode: String) {
            runOnUiThread {
                val clean = langCode.trim().lowercase().ifEmpty { "rus" }
                preferredAudioLang = clean
                val player = exoPlayer ?: return@runOnUiThread
                if (!currentPlayIsHls || (tsSegmentInspected && tsMuxedTracks.size <= 1)) {
                    val b = player.trackSelectionParameters.buildUpon()
                    b.setPreferredAudioLanguage(clean)
                    player.trackSelectionParameters = b.build()
                }
            }
        }

        @JavascriptInterface
        fun setAudioTrack(index: Int) {
            runOnUiThread {
                if (isVlcActive) {
                    val vp = vlcPlayer ?: return@runOnUiThread
                    val seq = activeVlcSeq
                    if (seq > 0) {
                        submitVlcTask {
                            if (seq != activeVlcSeq || !isVlcActive) return@submitVlcTask
                            val tracks = try { vp.audioTracks?.filter { it.id >= 0 } } catch (_: Exception) { null }
                                ?: return@submitVlcTask
                            if (index in tracks.indices) {
                                val targetId = tracks[index].id
                                try { vp.audioTrack = targetId } catch (_: Exception) {}
                                refreshCachedVlcAudioTracks(vp, overrideActiveTrackId = targetId)
                                mainHandler.post {
                                    if (seq == activeVlcSeq && isVlcActive) {
                                        evalJs("if(window.onAndroidAudioTracksChanged)onAndroidAudioTracksChanged();")
                                    }
                                }
                            }
                        }
                    }
                    return@runOnUiThread
                }
                val player = exoPlayer ?: return@runOnUiThread
                val muxTracks = tsMuxedTracks
                if (muxTracks.size > 1 && index in muxTracks.indices) {
                    if (index == tsActiveAudioIdx && tsManualAudioSelected) {
                        return@runOnUiThread
                    }
                    tsActiveAudioIdx = index
                    tsManualAudioSelected = true
                    refreshCachedAudioTracks(player)
                    evalJs("if(window.onAndroidAudioTracksChanged)onAndroidAudioTracksChanged();")
                    if (currentPlayUrl.isNotEmpty()) {
                        val seekMs = if (cachedIsVod && cachedPositionSec > 1.0) (cachedPositionSec * 1000.0).toLong() else C.TIME_UNSET
                        currentPlaySeq++
                        hwTriedInSession = !playerUsesSoftwareVideo
                        swTriedInSession = playerUsesSoftwareVideo
                        pendingSwVideoKey = null
                        readyProbeStartPosMs = -1L
                        readyProbeStartWallMs = 0L
                        mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                        playInternal(
                            currentPlayUrl,
                            preferSoftwareVideo = playerUsesSoftwareVideo,
                            referer = currentPlayReferer,
                            seekToMs = seekMs
                        )
                    }
                    return@runOnUiThread
                }
                val groups = player.currentTracks.groups
                var cur = 0
                for (g in groups) {
                    if (g.type != C.TRACK_TYPE_AUDIO) continue
                    for (i in 0 until g.length) {
                        if (cur == index) {
                            val override = TrackSelectionOverride(g.mediaTrackGroup, listOf(i))
                            player.trackSelectionParameters = player.trackSelectionParameters
                                .buildUpon()
                                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                                .addOverride(override)
                                .build()
                            refreshCachedAudioTracks(player, overrideSelectedIndex = index)
                            evalJs("if(window.onAndroidAudioTracksChanged)onAndroidAudioTracksChanged();")
                            return@runOnUiThread
                        }
                        cur++
                    }
                }
            }
        }

        @JavascriptInterface
        fun enterPip(): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isTelevisionDevice() && !isFinishing && !isDestroyed &&
                packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
            ) {
                runOnUiThread {
                    try {
                        val params = PictureInPictureParams.Builder()
                            .setAspectRatio(Rational(16, 9))
                            .build()
                        enterPictureInPictureMode(params)
                    } catch (_: Exception) {}
                }
                return true
            }
            return false
        }
    }
}
