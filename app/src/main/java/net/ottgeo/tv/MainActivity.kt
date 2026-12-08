package net.ottgeo.tv

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.app.UiModeManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var vlcLayout: VLCVideoLayout
    private lateinit var webView: WebView
    private var libVLC: LibVLC? = null
    private var vlcPlayer: MediaPlayer? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private var isPipMode = false
    private var isPlayingActive = false
    private var videoOutReady = false
    private var usingSoftwareVideo = false
    private var currentPlayUrl: String = ""
    private var currentPlaySeq: Int = 0
    private val swVideoChannelKeys = HashSet<String>()

    @Volatile private var cachedBufferSec: Double = 0.0
    @Volatile private var cachedFps: Float = 0f
    @Volatile private var cachedAudioTracksJson: String = "[]"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hwFreezeCheckRunnable = Runnable {
        checkHardwareDecoderHang()
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (isPlayingActive) {
                try { vlcPlayer?.pause() } catch (_: Exception) {}
            }
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            if (isPlayingActive) {
                try { vlcPlayer?.play() } catch (_: Exception) {}
            }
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

    private fun channelKeyFromUrl(url: String): String {
        return url.substringBefore("?").lowercase()
    }

    private fun requestAudioFocusSafe() {
        try {
            val am = audioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(audioFocusListener)
                    .build()
                audioFocusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(audioFocusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
        } catch (_: Exception) {}
    }

    private fun abandonAudioFocusSafe() {
        try {
            val am = audioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(audioFocusListener)
            }
        } catch (_: Exception) {}
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        hideSystemBars()

        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        rootContainer = findViewById(R.id.root_container)
        vlcLayout = findViewById(R.id.vlc_video_layout)
        webView = findViewById(R.id.web_view)

        loadSwVideoKeys()
        initVlcPlayer()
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
        if (isInPictureInPictureMode && isPlayingActive) {
            webView.visibility = View.GONE
            applyPipBounds(false)
        } else {
            webView.visibility = View.VISIBLE
            applyPipBounds(isPipMode)
        }
    }

    private fun refreshCachedAudioTracks(mp: MediaPlayer) {
        try {
            val arr = JSONArray()
            val activeId = mp.audioTrack
            val tracks = mp.audioTracks
            if (tracks != null) {
                for (t in tracks) {
                    if (t.id == -1) continue
                    val obj = JSONObject()
                    obj.put("lang", "")
                    obj.put("label", t.name ?: "")
                    obj.put("active", t.id == activeId)
                    arr.put(obj)
                }
            }
            cachedAudioTracksJson = arr.toString()
        } catch (_: Exception) {}
    }

    private fun initVlcPlayer() {
        // Live IPTV optimized VLC flags (matching OTT-Play / DRM-Play behavior: drop late frames, fast reconnect, zero forced CPU yadif)
        val args = arrayListOf(
            "--drop-late-frames",
            "--skip-frames",
            "--network-caching=1800",
            "--live-caching=1800",
            "--clock-jitter=0",
            "--clock-synchro=0",
            "--http-reconnect",
            "--http-user-agent=OTT-Play/1.0",
            "--avcodec-fast"
        )
        val vlc = LibVLC(this, args)
        val mp = MediaPlayer(vlc)
        // useTextureView = true ensures 100% reliable compositing behind transparent WebView on Android 7-16 (Phone, TV & Box)
        mp.attachViews(vlcLayout, null, false, true)

        mp.setEventListener { event ->
            when (event.type) {
                MediaPlayer.Event.Buffering -> {
                    val pct = event.buffering
                    cachedBufferSec = (pct / 100.0) * 2.5
                    if (pct >= 100f) {
                        evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                    } else if (!videoOutReady) {
                        evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(true);")
                    }
                }
                MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESSelected -> {
                    if (isPlayingActive) refreshCachedAudioTracks(mp)
                }
                MediaPlayer.Event.Vout -> {
                    if (event.voutCount > 0 && isPlayingActive) {
                        videoOutReady = true
                        mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                        refreshCachedAudioTracks(mp)
                        var w = 1920
                        var h = 1080
                        try {
                            val vt = mp.currentVideoTrack
                            if (vt != null) {
                                if (vt.width > 0) w = vt.width
                                if (vt.height > 0) h = vt.height
                                if (vt.frameRateNum > 0 && vt.frameRateDen > 0) {
                                    cachedFps = vt.frameRateNum.toFloat() / vt.frameRateDen.toFloat()
                                }
                            }
                        } catch (_: Exception) {}
                        cachedBufferSec = 3.0
                        evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                        evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady($w,$h);")
                    }
                }
                MediaPlayer.Event.Playing -> {
                    if (isPlayingActive) {
                        cachedBufferSec = 3.0
                        refreshCachedAudioTracks(mp)
                        if (videoOutReady) {
                            var w = 0
                            var h = 0
                            try {
                                val vt = mp.currentVideoTrack
                                if (vt != null) { w = vt.width; h = vt.height }
                            } catch (_: Exception) {}
                            evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                            evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady($w,$h);")
                        }
                    }
                }
                MediaPlayer.Event.TimeChanged -> {
                    if (isPlayingActive && !videoOutReady && mp.time > 300L) {
                        videoOutReady = true
                        mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                        refreshCachedAudioTracks(mp)
                        var w = 1920
                        var h = 1080
                        try {
                            val vt = mp.currentVideoTrack
                            if (vt != null) {
                                if (vt.width > 0) w = vt.width
                                if (vt.height > 0) h = vt.height
                            }
                        } catch (_: Exception) {}
                        cachedBufferSec = 3.0
                        evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                        evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady($w,$h);")
                    }
                }
                MediaPlayer.Event.EndReached -> {
                    mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                    evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering(false);")
                    evalJs("if(window.onAndroidPlayerEnded)onAndroidPlayerEnded();")
                }
                MediaPlayer.Event.EncounteredError -> {
                    mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                    val errSeq = currentPlaySeq
                    if (!usingSoftwareVideo && currentPlayUrl.isNotEmpty() && isPlayingActive) {
                        mainHandler.post {
                            if (errSeq == currentPlaySeq && isPlayingActive) switchToSoftwareAndReplay()
                        }
                        return@setEventListener
                    }
                    val msg = JSONObject.quote("სტრიმი მიუწვდომელია (VLC)")
                    evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($msg);")
                }
            }
        }

        libVLC = vlc
        vlcPlayer = mp
    }

    private fun checkHardwareDecoderHang() {
        if (!isPlayingActive || videoOutReady || usingSoftwareVideo || currentPlayUrl.isEmpty()) return
        switchToSoftwareAndReplay()
    }

    private fun switchToSoftwareAndReplay() {
        val url = currentPlayUrl
        if (url.isEmpty() || !isPlayingActive) return
        usingSoftwareVideo = true
        swVideoChannelKeys.add(channelKeyFromUrl(url))
        saveSwVideoKeys()
        evalJs("if(window.onAndroidPlayerSwFallback){onAndroidPlayerSwFallback();}else if(window.showToast){showToast('⚡ VLC SW დეკოდერი ჩაირთო');}")
        playInternal(url, enableHw = false)
    }

    private fun playInternal(url: String, enableHw: Boolean) {
        val vlc = libVLC ?: return
        val mp = vlcPlayer ?: return
        videoOutReady = false
        usingSoftwareVideo = !enableHw
        cachedBufferSec = 0.0
        cachedFps = 0f
        cachedAudioTracksJson = "[]"

        requestAudioFocusSafe()
        try { mp.stop() } catch (_: Exception) {}

        val media = Media(vlc, Uri.parse(url))
        media.setHWDecoderEnabled(enableHw, false)
        media.addOption(":network-caching=1800")
        media.addOption(":live-caching=1800")
        media.addOption(":http-reconnect")
        if (!enableHw) {
            media.addOption(":deinterlace=-1")
        }
        mp.media = media
        media.release()
        mp.play()

        mainHandler.removeCallbacks(hwFreezeCheckRunnable)
        if (enableHw) {
            mainHandler.postDelayed(hwFreezeCheckRunnable, 3500L)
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
        ws.userAgentString = ws.userAgentString + " OTTGeoAndroid/2.0.2"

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

            val lp = vlcLayout.layoutParams as FrameLayout.LayoutParams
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
            vlcLayout.layoutParams = lp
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
        if (!inPip) {
            try { vlcPlayer?.pause() } catch (_: Exception) {}
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        if (isPlayingActive) {
            try { vlcPlayer?.play() } catch (_: Exception) {}
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(hwFreezeCheckRunnable)
        abandonAudioFocusSafe()
        try {
            vlcPlayer?.stop()
            vlcPlayer?.detachViews()
            vlcPlayer?.release()
        } catch (_: Exception) {}
        try { libVLC?.release() } catch (_: Exception) {}
        vlcPlayer = null
        libVLC = null
        super.onDestroy()
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun isTv(): Boolean {
            return isTelevisionDevice()
        }

        @JavascriptInterface
        fun getEngineName(): String {
            return "VLC"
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
                val wantSw = swVideoChannelKeys.contains(channelKeyFromUrl(url))
                playInternal(url, enableHw = !wantSw)
            }
        }

        @JavascriptInterface
        fun stop() {
            runOnUiThread {
                currentPlaySeq++
                mainHandler.removeCallbacks(hwFreezeCheckRunnable)
                isPlayingActive = false
                videoOutReady = false
                currentPlayUrl = ""
                cachedBufferSec = 0.0
                cachedFps = 0f
                cachedAudioTracksJson = "[]"
                abandonAudioFocusSafe()
                try { vlcPlayer?.stop() } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun pause() {
            runOnUiThread {
                try { vlcPlayer?.pause() } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun resume() {
            runOnUiThread {
                requestAudioFocusSafe()
                try { vlcPlayer?.play() } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun setPip(pip: Boolean) {
            applyPipBounds(pip)
        }

        @JavascriptInterface
        fun setAspect(mode: String) {
            runOnUiThread {
                vlcPlayer?.videoScale = when (mode.lowercase()) {
                    "zoom" -> MediaPlayer.ScaleType.SURFACE_FILL
                    "full" -> MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
                    else -> MediaPlayer.ScaleType.SURFACE_BEST_FIT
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
            return cachedAudioTracksJson
        }

        @JavascriptInterface
        fun setAudioTrack(index: Int) {
            runOnUiThread {
                val mp = vlcPlayer ?: return@runOnUiThread
                val tracks = mp.audioTracks ?: return@runOnUiThread
                var cur = 0
                for (t in tracks) {
                    if (t.id == -1) continue
                    if (cur == index) {
                        mp.audioTrack = t.id
                        refreshCachedAudioTracks(mp)
                        return@runOnUiThread
                    }
                    cur++
                }
            }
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
    }
}
