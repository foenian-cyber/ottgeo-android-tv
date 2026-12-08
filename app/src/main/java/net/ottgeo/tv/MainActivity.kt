package net.ottgeo.tv

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.app.UiModeManager
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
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
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var webView: WebView
    private var exoPlayer: ExoPlayer? = null
    private var dataSourceFactory: OkHttpDataSource.Factory? = null
    private var isPipMode = false
    private var isPlayingActive = false
    private var firstFrameRendered = false
    private var usingSoftwareVideo = false
    private var currentPlayUrl: String = ""
    private var currentPlaySeq: Int = 0
    private val swVideoChannelKeys = HashSet<String>()

    @Volatile private var cachedBufferSec: Double = 0.0
    @Volatile private var cachedFps: Float = 0f

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hwFreezeCheckRunnable = Runnable {
        checkHardwareDecoderHang()
    }
    private val statsPoller = object : Runnable {
        override fun run() {
            val p = exoPlayer
            if (p != null && isPlayingActive) {
                cachedBufferSec = ((p.bufferedPosition - p.currentPosition).coerceAtLeast(0L)) / 1000.0
                val vf = p.videoFormat
                if (vf != null) {
                    if (vf.frameRate > 0f) cachedFps = vf.frameRate
                    if (vf.bitrate > 0) {
                        evalJs("if(window.onAndroidPlayerBitrate)onAndroidPlayerBitrate(${vf.bitrate});")
                    }
                }
            } else {
                cachedBufferSec = 0.0
            }
            mainHandler.postDelayed(this, 1000L)
        }
    }

    companion object {
        private const val PORTAL_URL = "https://msx.ottgeo.net/app"
        private const val PREFS_NAME = "ottgeo_prefs"
        private const val KEY_SW_VIDEO = "sw_video_keys"
    }

    private fun loadSwVideoKeys() {
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val saved = prefs.getStringSet(KEY_SW_VIDEO, null)
            if (saved != null) swVideoChannelKeys.addAll(saved)
        } catch (_: Exception) {}
    }

    private fun saveSwVideoKeys() {
        try {
            if (swVideoChannelKeys.size > 120) {
                val trimmed = swVideoChannelKeys.take(100)
                swVideoChannelKeys.clear()
                swVideoChannelKeys.addAll(trimmed)
            }
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putStringSet(KEY_SW_VIDEO, HashSet(swVideoChannelKeys))
                .apply()
        } catch (_: Exception) {}
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        hideSystemBars()

        rootContainer = findViewById(R.id.root_container)
        playerView = findViewById(R.id.player_view)
        playerView.visibility = View.INVISIBLE
        webView = findViewById(R.id.web_view)

        loadSwVideoKeys()
        initDataSource()
        initExoPlayer(preferSoftwareVideo = false)
        initWebView()
        mainHandler.postDelayed(statsPoller, 1000L)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("if(window.handleBackAction){handleBackAction();}", null)
            }
        })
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

    private fun channelKeyFromUrl(url: String): String {
        return url.substringBefore("?").lowercase()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hideSystemBars()
        if (isPipMode) {
            rootContainer.postDelayed({ applyPipBounds(true) }, 120L)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isPlayingActive && !isTelevisionDevice()) {
            if (packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
                enterPictureInPictureMode(params)
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            webView.visibility = View.GONE
            applyPipBounds(false)
        } else {
            webView.visibility = View.VISIBLE
            applyPipBounds(isPipMode)
        }
    }

    @OptIn(UnstableApi::class)
    private fun initDataSource() {
        val okHttp = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .build()

        dataSourceFactory = OkHttpDataSource.Factory(okHttp)
            .setUserAgent("OTT-Play/1.0")
    }

    @OptIn(UnstableApi::class)
    private fun initExoPlayer(preferSoftwareVideo: Boolean) {
        exoPlayer?.release()
        exoPlayer = null
        usingSoftwareVideo = preferSoftwareVideo

        val dsFactory = dataSourceFactory ?: run {
            initDataSource()
            dataSourceFactory!!
        }

        // Software FFmpeg audio fallback (AC-3, E-AC-3, MP2, DTS) + auto SW video selector for Amlogic 1080i50
        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)

        if (preferSoftwareVideo) {
            val swVideoSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                if (mimeType.startsWith("video/")) {
                    val sw = all.filter {
                        val n = it.name.lowercase()
                        n.startsWith("c2.android.") || n.startsWith("omx.google.") || n.contains(".sw.") || n.contains("ffmpeg")
                    }
                    if (sw.isNotEmpty()) sw else all
                } else {
                    all
                }
            }
            renderersFactory.setMediaCodecSelector(swVideoSelector)
        }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15000, 45000, 1200, 3500)
            .build()

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (exoPlayer !== player) return
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(true);")
                    }
                    Player.STATE_READY -> {
                        if (firstFrameRendered) {
                            evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                            val vs = exoPlayer?.videoSize
                            val w = vs?.width ?: 0
                            val h = vs?.height ?: 0
                            evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady($w,$h);")
                        }
                    }
                    Player.STATE_ENDED -> {
                        evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                        evalJs("if(window.onAndroidPlayerEnded)onAndroidPlayerEnded();")
                    }
                }
            }

            override fun onRenderedFirstFrame() {
                if (exoPlayer !== player) return
                firstFrameRendered = true
                mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                val vs = exoPlayer?.videoSize
                val w = vs?.width ?: 0
                val h = vs?.height ?: 0
                evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady($w,$h);")
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (exoPlayer !== player) return
                if (firstFrameRendered && videoSize.width > 0 && videoSize.height > 0) {
                    evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady(${videoSize.width},${videoSize.height});")
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (exoPlayer !== player) return
                val p = exoPlayer ?: return
                val vf = p.videoFormat
                if (vf != null) {
                    if (vf.frameRate > 0f) cachedFps = vf.frameRate
                    if (vf.bitrate > 0) {
                        evalJs("if(window.onAndroidPlayerBitrate)onAndroidPlayerBitrate(${vf.bitrate});")
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (exoPlayer !== player) return
                mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                firstFrameRendered = false
                if (!usingSoftwareVideo && currentPlayUrl.isNotEmpty() && isPlayingActive) {
                    switchToSoftwareVideoAndReplay()
                    return
                }
                val msg = JSONObject.quote("სტრიმი მიუწვდომელია (" + error.errorCodeName + ")")
                evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
            }
        })

        exoPlayer = player
        playerView.player = player
    }

    @OptIn(UnstableApi::class)
    private fun checkHardwareDecoderHang() {
        val p = exoPlayer ?: return
        if (!isPlayingActive || firstFrameRendered || usingSoftwareVideo || currentPlayUrl.isEmpty()) return
        val bufMs = (p.bufferedPosition - p.currentPosition).coerceAtLeast(0L)
        if (bufMs >= 1000L || p.playbackState == Player.STATE_READY) {
            switchToSoftwareVideoAndReplay()
        }
    }

    @OptIn(UnstableApi::class)
    private fun switchToSoftwareVideoAndReplay() {
        val url = currentPlayUrl
        if (url.isEmpty() || !isPlayingActive) return
        swVideoChannelKeys.add(channelKeyFromUrl(url))
        saveSwVideoKeys()
        evalJs("if(window.onAndroidPlayerSwFallback){onAndroidPlayerSwFallback();}else if(window.showToast){showToast('⚡ SW ვიდეო დეკოდერი ჩაირთო');}")
        initExoPlayer(preferSoftwareVideo = true)
        prepareAndPlayInternal(url)
    }

    @OptIn(UnstableApi::class)
    private fun prepareAndPlayInternal(url: String) {
        val player = exoPlayer ?: return
        val dsFactory = dataSourceFactory ?: return
        firstFrameRendered = false
        cachedBufferSec = 0.0
        cachedFps = 0f

        val lower = url.lowercase()
        val builder = MediaItem.Builder().setUri(Uri.parse(url))
        if (lower.contains(".m3u8")) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
            val hlsSource = HlsMediaSource.Factory(dsFactory)
                .setAllowChunklessPreparation(false)
                .createMediaSource(builder.build())
            player.setMediaSource(hlsSource)
        } else {
            if (lower.endsWith(".ts") || lower.contains("/mpegts")) {
                builder.setMimeType(MimeTypes.VIDEO_MP2T)
            }
            player.setMediaItem(builder.build())
        }
        player.prepare()
        player.playWhenReady = true

        mainHandler.removeCallbacks(hwFreezeCheckRunnable)
        if (!usingSoftwareVideo) {
            mainHandler.postDelayed(hwFreezeCheckRunnable, 3200L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebView() {
        webView.setBackgroundColor(Color.TRANSPARENT)
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)

        val ws = webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.mediaPlaybackRequiresUserGesture = false
        ws.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        ws.cacheMode = WebSettings.LOAD_DEFAULT
        ws.userAgentString = ws.userAgentString + " OTTGeoAndroid/1.3.5"

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                webView.requestFocus()
            }
        }
        webView.addJavascriptInterface(AndroidBridge(), "OTTAndroid")
        webView.loadUrl(PORTAL_URL)
        webView.requestFocus()
    }

    private fun evalJs(js: String) {
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun applyPipBounds(pip: Boolean) {
        isPipMode = pip
        rootContainer.post {
            val totalW = rootContainer.width
            val totalH = rootContainer.height
            if (totalW <= 0 || totalH <= 0) return@post

            val lp = playerView.layoutParams as FrameLayout.LayoutParams
            if (!pip) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                lp.leftMargin = 0
                lp.topMargin = 0
            } else if (totalH > totalW) {
                lp.leftMargin = 0
                lp.topMargin = (totalH * 0.064f).toInt()
                lp.width = totalW
                lp.height = (totalH * 0.28f).toInt()
            } else {
                lp.leftMargin = (totalW * 0.015f).toInt()
                lp.topMargin = (totalH * 0.072f).toInt()
                lp.width = (totalW * 0.355f).toInt()
                lp.height = (totalH * 0.37f).toInt()
            }
            playerView.layoutParams = lp
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN) {
            evalJs("if(window.handleBackAction){handleBackAction();}")
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        super.onPause()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip) exoPlayer?.pause()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        if (isPlayingActive) exoPlayer?.play()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(statsPoller)
        mainHandler.removeCallbacks(hwFreezeCheckRunnable)
        exoPlayer?.release()
        exoPlayer = null
        super.onDestroy()
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun isTv(): Boolean {
            return isTelevisionDevice()
        }

        @JavascriptInterface
        fun clearSwCache() {
            runOnUiThread {
                swVideoChannelKeys.clear()
                try {
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit()
                        .remove(KEY_SW_VIDEO)
                        .apply()
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun play(url: String) {
            runOnUiThread {
                currentPlaySeq++
                isPlayingActive = true
                currentPlayUrl = url
                playerView.visibility = View.VISIBLE
                val wantSw = swVideoChannelKeys.contains(channelKeyFromUrl(url))
                if (exoPlayer == null || usingSoftwareVideo != wantSw) {
                    initExoPlayer(preferSoftwareVideo = wantSw)
                }
                prepareAndPlayInternal(url)
            }
        }

        @JavascriptInterface
        fun stop() {
            runOnUiThread {
                mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                isPlayingActive = false
                firstFrameRendered = false
                currentPlayUrl = ""
                cachedBufferSec = 0.0
                cachedFps = 0f
                exoPlayer?.stop()
                exoPlayer?.clearMediaItems()
                playerView.visibility = View.INVISIBLE
            }
        }

        @JavascriptInterface
        fun pause() {
            runOnUiThread { exoPlayer?.pause() }
        }

        @JavascriptInterface
        fun resume() {
            runOnUiThread { exoPlayer?.play() }
        }

        @JavascriptInterface
        fun setPip(pip: Boolean) {
            applyPipBounds(pip)
        }

        @JavascriptInterface
        fun setAspect(mode: String) {
            runOnUiThread {
                playerView.resizeMode = when (mode.lowercase()) {
                    "zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    "full" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            }
        }

        @JavascriptInterface
        fun getBufferSec(): Double {
            return cachedBufferSec
        }

        @JavascriptInterface
        fun getFps(): Float {
            return cachedFps
        }

        @JavascriptInterface
        fun getAudioTracks(): String {
            val arr = JSONArray()
            val latch = java.util.concurrent.CountDownLatch(1)
            runOnUiThread {
                val p = exoPlayer
                if (p != null) {
                    val groups = p.currentTracks.groups
                    for (g in groups) {
                        if (g.type == C.TRACK_TYPE_AUDIO) {
                            for (i in 0 until g.length) {
                                val fmt = g.getTrackFormat(i)
                                val obj = JSONObject()
                                obj.put("lang", fmt.language ?: "")
                                obj.put("label", fmt.label ?: "")
                                obj.put("active", g.isTrackSelected(i))
                                arr.put(obj)
                            }
                        }
                    }
                }
                latch.countDown()
            }
            try { latch.await(200, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
            return arr.toString()
        }

        @JavascriptInterface
        fun enterPip(): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isTelevisionDevice() &&
                packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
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

        @JavascriptInterface
        fun setAudioTrack(index: Int) {
            runOnUiThread {
                val p = exoPlayer ?: return@runOnUiThread
                var cur = 0
                for (g in p.currentTracks.groups) {
                    if (g.type == C.TRACK_TYPE_AUDIO) {
                        for (i in 0 until g.length) {
                            if (cur == index) {
                                val params = p.trackSelectionParameters.buildUpon()
                                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                                    .build()
                                p.trackSelectionParameters = params
                                return@runOnUiThread
                            }
                            cur++
                        }
                    }
                }
            }
        }
    }
}
