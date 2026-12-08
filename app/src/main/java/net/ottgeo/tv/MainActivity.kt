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
    private var isPipMode = false
    private var isPlayingActive = false
    private var firstFrameRendered = false

    @Volatile private var cachedBufferSec: Double = 0.0
    @Volatile private var cachedFps: Float = 0f

    private val mainHandler = Handler(Looper.getMainLooper())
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
        playerView = findViewById(R.id.player_view)
        webView = findViewById(R.id.web_view)

        initExoPlayer()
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
    private fun initExoPlayer() {
        val okHttp = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .build()

        val dataSourceFactory = OkHttpDataSource.Factory(okHttp)
            .setUserAgent("OTT-Play/1.0")

        // Software FFmpeg audio fallback (AC-3, E-AC-3, MP2, DTS) + hardware decoder fallback for Amlogic/Rockchip TV boxes
        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15000, // minBufferMs (stable on 7 Mbps & 16+ Mbps)
                45000, // maxBufferMs
                1200,  // bufferForPlaybackMs (fast zapping)
                3500   // bufferForPlaybackAfterRebufferMs (no micro-stutter loop)
            )
            .build()

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()

        exoPlayer?.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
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
                firstFrameRendered = true
                evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                val vs = exoPlayer?.videoSize
                val w = vs?.width ?: 0
                val h = vs?.height ?: 0
                evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady($w,$h);")
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (firstFrameRendered && videoSize.width > 0 && videoSize.height > 0) {
                    evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady(${videoSize.width},${videoSize.height});")
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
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
                firstFrameRendered = false
                val msg = JSONObject.quote("სტრიმი მიუწვდომელია")
                evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
            }
        })

        playerView.player = exoPlayer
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
        ws.userAgentString = ws.userAgentString + " OTTGeoAndroid/1.3"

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
                // Portrait mobile layout matches CSS @media (max-width: 820px) and (orientation: portrait)
                lp.leftMargin = 0
                lp.topMargin = (totalH * 0.064f).toInt()
                lp.width = totalW
                lp.height = (totalH * 0.28f).toInt()
            } else {
                // Landscape TV / Tablet / Mobile PiP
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
        fun play(url: String) {
            runOnUiThread {
                isPlayingActive = true
                firstFrameRendered = false
                cachedBufferSec = 0.0
                cachedFps = 0f
                val player = exoPlayer ?: return@runOnUiThread
                val builder = MediaItem.Builder().setUri(Uri.parse(url))
                val lower = url.lowercase()
                if (lower.contains(".m3u8")) {
                    builder.setMimeType(MimeTypes.APPLICATION_M3U8)
                } else if (lower.endsWith(".ts") || lower.contains("/mpegts")) {
                    builder.setMimeType(MimeTypes.VIDEO_MP2T)
                }
                player.setMediaItem(builder.build())
                player.prepare()
                player.playWhenReady = true
            }
        }

        @JavascriptInterface
        fun stop() {
            runOnUiThread {
                isPlayingActive = false
                firstFrameRendered = false
                cachedBufferSec = 0.0
                cachedFps = 0f
                exoPlayer?.stop()
                exoPlayer?.clearMediaItems()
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
