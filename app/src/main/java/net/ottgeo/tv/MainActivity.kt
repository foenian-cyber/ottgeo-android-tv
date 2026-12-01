package net.ottgeo.tv

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.app.UiModeManager
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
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

    companion object {
        private const val PORTAL_URL = "https://msx-portal.pages.dev/app"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        hideSystemBars()

        rootContainer = findViewById(R.id.root_container)
        playerView = findViewById(R.id.player_view)
        webView = findViewById(R.id.web_view)

        initExoPlayer()
        initWebView()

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
        return uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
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

    private fun initExoPlayer() {
        val okHttp = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()

        val dataSourceFactory = OkHttpDataSource.Factory(okHttp)
            .setUserAgent("OTTGeoAndroid/1.0 ExoPlayer")

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2500, 15000, 600, 1200)
            .build()

        exoPlayer = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setLoadControl(loadControl)
            .build()

        exoPlayer?.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(true);")
                    }
                    Player.STATE_READY -> {
                        evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                        val vs = exoPlayer?.videoSize
                        val w = vs?.width ?: 0
                        val h = vs?.height ?: 0
                        evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady($w,$h);")
                    }
                    Player.STATE_ENDED -> {
                        evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                    }
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady(${videoSize.width},${videoSize.height});")
                }
            }

            override fun onPlayerError(error: PlaybackException) {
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
        ws.userAgentString = ws.userAgentString + " OTTGeoAndroid/1.1"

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
        exoPlayer?.release()
        exoPlayer = null
        super.onDestroy()
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun play(url: String) {
            runOnUiThread {
                isPlayingActive = true
                val player = exoPlayer ?: return@runOnUiThread
                val builder = MediaItem.Builder().setUri(Uri.parse(url))
                val lower = url.lowercase()
                if (lower.contains(".m3u8")) {
                    builder.setMimeType(MimeTypes.APPLICATION_M3U8)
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
            var sec = 0.0
            val latch = java.util.concurrent.CountDownLatch(1)
            runOnUiThread {
                val p = exoPlayer
                if (p != null) {
                    sec = ((p.bufferedPosition - p.currentPosition).coerceAtLeast(0L)) / 1000.0
                }
                latch.countDown()
            }
            try { latch.await(150, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
            return sec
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
