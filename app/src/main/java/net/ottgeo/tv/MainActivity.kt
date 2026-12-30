package net.ottgeo.tv

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.app.UiModeManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Rational
import android.view.Gravity
import android.view.KeyEvent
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
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import okhttp3.Request
import org.json.JSONObject
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Thin Android TV Activity shell: manages WebView portal, PiP layout, OTA APK updates,
 * and delegates all Live TV / VOD playback to [LiveTvEngine].
 */
@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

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

    private lateinit var engine: LiveTvEngine

    private var portalLoadFinished = false
    private var portalHasError = false
    private var pausedAtMs: Long = 0L
    private var isWebViewRecreating = false
    private var isPipMode = false

    @Volatile private var isApkDownloading: Boolean = false
    @Volatile private var pendingInstallApk: File? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bootTimeoutRunnable = Runnable {
        if (!portalLoadFinished && !portalHasError) {
            showPortalError(
                "სერვერი არ პასუხობს (დრო ამოიწურა)",
                "შეამოწმეთ ინტერნეტი ან DNS პარამეტრები (1.1.1.1 / 8.8.8.8)"
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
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
        btnExit.setOnClickListener { finishAffinity() }

        engine = LiveTvEngine(
            context = this,
            videoAspectFrame = videoAspectFrame,
            exoSurfaceView = exoSurfaceView,
            vlcVideoLayout = vlcVideoLayout,
            onLayerChange = { nativeActive, vlcActive ->
                setNativeVideoLayerActive(nativeActive, vlcActive)
                if (nativeActive && isPipMode) {
                    vlcVideoLayout.layoutParams = FrameLayout.LayoutParams(videoAspectFrame.layoutParams)
                    vlcVideoLayout.requestLayout()
                }
            },
            onReady = { w, h ->
                evalJs("if(window.onAndroidPlayerReady)onAndroidPlayerReady($w,$h);")
            },
            onBuffering = { isBuf ->
                evalJs("if(window.onAndroidPlayerBuffering)onAndroidPlayerBuffering($isBuf);")
            },
            onEnded = {
                evalJs("if(window.onAndroidPlayerEnded)onAndroidPlayerEnded();")
            },
            onFallback = { newMode ->
                val label = when (newMode) {
                    LiveTvEngine.PlaybackMode.VLC_HW -> "⚡ VLC HW ძრავა ჩაირთო"
                    LiveTvEngine.PlaybackMode.VLC_SW -> "⚡ VLC SW ძრავა ჩაირთო (1080i)"
                    LiveTvEngine.PlaybackMode.EXO_HW -> "⚡ ExoPlayer HW ძრავა ჩაირთო"
                }
                val jsLabel = JSONObject.quote(label)
                evalJs("if(window.onAndroidPlayerSwFallback)onAndroidPlayerSwFallback();if(window.showToast)showToast($jsLabel);")
            },
            onError = { message ->
                val q = JSONObject.quote(message)
                evalJs("if(window.onAndroidPlayerError)onAndroidPlayerError($q);")
            },
            onAudioTracksChanged = {
                evalJs("if(window.onAndroidAudioTracksChanged)onAndroidAudioTracksChanged();")
            }
        )

        initWebView()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (errorOverlay.visibility == View.VISIBLE || splashOverlay.visibility == View.VISIBLE) {
                    finishAffinity()
                    return
                }
                evalJs("if(window.handleBackAction){handleBackAction();}")
            }
        })
    }

    // -------------------------------------------------------------------------
    // Window, PiP & native surface compositing
    // -------------------------------------------------------------------------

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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && engine.isPlaying && !isTelevisionDevice()) {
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
        val isVlc = engine.activeMode != LiveTvEngine.PlaybackMode.EXO_HW
        if (isInPictureInPictureMode && engine.isPlaying) {
            webView.visibility = View.GONE
            applyPipBounds(false)
        } else {
            webView.visibility = View.VISIBLE
            setNativeVideoLayerActive(engine.isPlaying, isVlc)
            applyPipBounds(isPipMode)
        }
    }

    /**
     * Dynamically toggles WebView software compositing + transparent root ONLY while native video is active
     * so transparent UI overlays draw cleanly above SurfaceView / VLCVideoLayout on all Android TV boxes.
     */
    private fun setNativeVideoLayerActive(active: Boolean, vlcActive: Boolean) {
        if (active) {
            rootContainer.setBackgroundColor(Color.TRANSPARENT)
            if (vlcActive) {
                exoSurfaceView.visibility = View.INVISIBLE
                videoAspectFrame.visibility = View.INVISIBLE
                vlcVideoLayout.visibility = View.VISIBLE
            } else {
                vlcVideoLayout.visibility = View.INVISIBLE
                videoAspectFrame.visibility = View.VISIBLE
                exoSurfaceView.visibility = View.VISIBLE
            }
            webView.setBackgroundColor(Color.TRANSPARENT)
            if (webView.layerType != View.LAYER_TYPE_SOFTWARE) {
                webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            }
        } else {
            vlcVideoLayout.visibility = View.INVISIBLE
            exoSurfaceView.visibility = View.INVISIBLE
            videoAspectFrame.visibility = View.INVISIBLE
            rootContainer.setBackgroundColor(Color.parseColor("#050912"))
            if (webView.layerType != View.LAYER_TYPE_NONE) {
                webView.setLayerType(View.LAYER_TYPE_NONE, null)
            }
            webView.setBackgroundColor(Color.TRANSPARENT)
        }
    }

    private fun applyPipRect(leftFrac: Float, topFrac: Float, widthFrac: Float, heightFrac: Float) {
        if (!leftFrac.isFinite() || !topFrac.isFinite() || !widthFrac.isFinite() || !heightFrac.isFinite()) return
        val lf = leftFrac.coerceIn(0f, 0.95f)
        val tf = topFrac.coerceIn(0f, 0.95f)
        val wf = widthFrac.coerceIn(0.05f, 1f - lf)
        val hf = heightFrac.coerceIn(0.05f, 1f - tf)
        isPipMode = true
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

    // -------------------------------------------------------------------------
    // WebView portal & crash recovery
    // -------------------------------------------------------------------------

    private fun loadPortal() {
        mainHandler.removeCallbacks(bootTimeoutRunnable)
        portalLoadFinished = false
        portalHasError = false
        errorOverlay.visibility = View.GONE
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

    private fun showPortalError(title: String, detail: String) {
        runOnUiThread {
            mainHandler.removeCallbacks(bootTimeoutRunnable)
            portalHasError = true
            splashOverlay.visibility = View.GONE
            errorTitleText.text = title
            errorDetailText.text = detail
            errorOverlay.visibility = View.VISIBLE
            btnRetry.post { btnRetry.requestFocus() }
        }
    }

    private fun hidePortalOverlays() {
        runOnUiThread {
            mainHandler.removeCallbacks(bootTimeoutRunnable)
            if (portalHasError) return@runOnUiThread
            portalLoadFinished = true
            errorOverlay.visibility = View.GONE
            splashOverlay.visibility = View.GONE
            webView.setBackgroundColor(Color.TRANSPARENT)
            webView.requestFocus()
        }
    }

    private fun mapWebErrorDetail(errorCode: Int): Pair<String, String> = when (errorCode) {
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

    private fun recreateWebViewAfterCrash() {
        if (isWebViewRecreating || isFinishing || isDestroyed) return
        isWebViewRecreating = true
        runOnUiThread {
            try {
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
                rootContainer.addView(fresh, if (idx >= 0) idx else 1)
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

    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebView() {
        webView.setBackgroundColor(Color.TRANSPARENT)
        val ws = webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.mediaPlaybackRequiresUserGesture = false
        // CRITICAL (v2.6.1 rule): upstream IPTV origins are HTTP-only; required for HLS.js XHR playback
        ws.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        ws.allowFileAccess = false
        ws.allowContentAccess = false
        ws.cacheMode = WebSettings.LOAD_DEFAULT
        val appVer = resolveAppVersion()
        if (!ws.userAgentString.contains("OTTGeoAndroid/")) {
            ws.userAgentString = ws.userAgentString + " OTTGeoAndroid/$appVer"
        }

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                !StreamSecurity.isAllowedPortalUrl(request?.url?.toString())

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean =
                !StreamSecurity.isAllowedPortalUrl(url)

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (StreamSecurity.isAllowedPortalUrl(url)) {
                    portalHasError = false
                    mainHandler.removeCallbacks(bootTimeoutRunnable)
                    mainHandler.postDelayed(bootTimeoutRunnable, BOOT_TIMEOUT_MS)
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && request?.isForMainFrame == true) {
                    val (title, detail) = mapWebErrorDetail(error?.errorCode ?: -1)
                    showPortalError(title, detail)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M && StreamSecurity.isAllowedPortalUrl(failingUrl)) {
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
                if (StreamSecurity.isAllowedPortalUrl(error?.url)) {
                    showPortalError(
                        "უსაფრთხო კავშირის შეცდომა (SSL)",
                        "შეამოწმეთ ტელევიზორის თარიღი/დრო ან DNS (1.1.1.1 / 8.8.8.8)"
                    )
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!portalHasError && StreamSecurity.isAllowedPortalUrl(url)) {
                    mainHandler.postDelayed({ hidePortalOverlays() }, 120L)
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                recreateWebViewAfterCrash()
                return true
            }
        }
        webView.addJavascriptInterface(AndroidBridge(), "OTTAndroid")
        loadPortal()
    }

    private fun evalJs(js: String) {
        webView.post { webView.evaluateJavascript(js, null) }
    }

    // -------------------------------------------------------------------------
    // Activity lifecycle & remote keys
    // -------------------------------------------------------------------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN) {
            if (errorOverlay.visibility == View.VISIBLE || splashOverlay.visibility == View.VISIBLE) {
                finishAffinity()
                return true
            }
            evalJs("if(window.handleBackAction){handleBackAction();}")
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        super.onPause()
        pausedAtMs = System.currentTimeMillis()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip) {
            engine.onActivityPause()
            try {
                webView.onPause()
            } catch (_: Exception) {}
        }
    }

    override fun onStop() {
        super.onStop()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip) {
            engine.onActivityStop()
            try {
                webView.pauseTimers()
            } catch (_: Exception) {}
        }
    }

    override fun onResume() {
        super.onResume()
        try {
            webView.resumeTimers()
            webView.onResume()
        } catch (_: Exception) {}
        val sleptMs = if (pausedAtMs > 0L) (System.currentTimeMillis() - pausedAtMs).coerceAtLeast(0L) else 0L
        pausedAtMs = 0L
        hideSystemBars()

        val pendingApk = pendingInstallApk
        if (pendingApk != null && pendingApk.exists()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                pendingInstallApk = null
                launchApkInstaller(pendingApk)
            }
        }

        engine.onActivityResume(sleptMs)

        if (portalLoadFinished && sleptMs >= STANDBY_RECONNECT_MS) {
            evalJs("if(window.onAndroidAppResume)onAndroidAppResume($sleptMs);")
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(bootTimeoutRunnable)
        engine.release()
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // OTA APK updater (150 MB cap + ZIP magic verification)
    // -------------------------------------------------------------------------

    private fun resolveAppVersion(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "2.7.0"
        } catch (_: Exception) {
            "2.7.0"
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

    private fun launchApkInstaller(apkFile: File) {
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
            try {
                val fallback = Intent(Intent.ACTION_VIEW, Uri.parse(APK_UPDATE_URL))
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(fallback)
            } catch (_: Exception) {
                val err = JSONObject.quote("ინსტალატორის გახსნა ვერ მოხერხდა")
                evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(0,$err,true);")
            }
        }
    }

    // -------------------------------------------------------------------------
    // Thin JS Bridge (100% compatible with msx.ottgeo.net.js)
    // -------------------------------------------------------------------------

    inner class AndroidBridge {

        @JavascriptInterface
        fun isTv(): Boolean = isTelevisionDevice()

        @JavascriptInterface
        fun getEngineName(): String = "ExoPlayer"

        @JavascriptInterface
        fun getVideoDecoderMode(): String = engine.getDecoderModeString()

        @JavascriptInterface
        fun setVideoDecoderMode(mode: String) {
            runOnUiThread { engine.setDecoderMode(mode) }
        }

        @JavascriptInterface
        fun getAppVersion(): String = resolveAppVersion()

        @JavascriptInterface
        fun notifyPortalReady() = hidePortalOverlays()

        @JavascriptInterface
        fun checkApkUpdate() {
            val client = engine.okHttpClient
            Thread {
                try {
                    val req = Request.Builder()
                        .url(APK_UPDATE_URL)
                        .head()
                        .header("Cache-Control", "no-cache")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@Thread
                        val lastModHeader = resp.header("Last-Modified") ?: ""
                        val etagHeader = (resp.header("ETag") ?: "").trim()
                        val contentLen = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        val serverLastModMs = parseHttpDateMs(lastModHeader)

                        val pkgInfo = packageManager.getPackageInfo(packageName, 0)
                        val installedAtMs = pkgInfo.lastUpdateTime
                        val curVerCode = PackageInfoCompat.getLongVersionCode(pkgInfo)

                        val rawSig = "$lastModHeader|$etagHeader|$contentLen"
                        val fallbackSig = "$etagHeader|$contentLen"
                        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

                        val hasUpdate: Boolean = if (installedAtMs > 1_700_000_000_000L && serverLastModMs > 1_700_000_000_000L) {
                            serverLastModMs > installedAtMs + 300_000L
                        } else if (fallbackSig != "|-1" && fallbackSig != "|") {
                            val savedVer = prefs.getLong(KEY_UPD_BASE_VER, -1L)
                            val savedSig = prefs.getString(KEY_UPD_BASE_SIG, "") ?: ""
                            if (savedVer != curVerCode || savedSig.isEmpty()) {
                                prefs.edit()
                                    .putLong(KEY_UPD_BASE_VER, curVerCode)
                                    .putString(KEY_UPD_BASE_SIG, fallbackSig)
                                    .apply()
                                false
                            } else {
                                savedSig != fallbackSig
                            }
                        } else {
                            false
                        }

                        val sizeMb = if (contentLen > 0L) String.format(Locale.US, "%.1f", contentLen / (1024.0 * 1024.0)) else ""
                        val jsSize = JSONObject.quote(sizeMb)
                        val jsSig = JSONObject.quote(rawSig)
                        evalJs("if(window.onAndroidApkUpdateAvailable)onAndroidApkUpdateAvailable($hasUpdate,$jsSize,$jsSig);")
                    }
                } catch (_: Exception) {}
            }.start()
        }

        @JavascriptInterface
        fun startApkUpdate() {
            if (isApkDownloading) return
            val client = engine.okHttpClient
            isApkDownloading = true
            Thread {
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
                            return@Thread
                        }
                        val total = body.contentLength()
                        if (total > MAX_APK_BYTES) {
                            val err = JSONObject.quote("ფაილის ზომა აღემატება დასაშვებ ლიმიტს")
                            evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(0,$err,true);")
                            return@Thread
                        }
                        val updDir = File(cacheDir, "updates")
                        if (!updDir.exists()) updDir.mkdirs()
                        val apkFile = File(updDir, "ottgeo-update.apk")
                        val tmpFile = File(updDir, "ottgeo-update.tmp")

                        body.byteStream().use { input ->
                            FileOutputStream(tmpFile).use { output ->
                                val buf = ByteArray(16384)
                                var readTotal = 0L
                                var lastPct = -1
                                var n: Int
                                while (input.read(buf).also { n = it } != -1) {
                                    readTotal += n
                                    if (readTotal > MAX_APK_BYTES) throw IllegalStateException("APK exceeds size limit")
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

                        val validApk = tmpFile.length() > 1_000_000L && tmpFile.inputStream().use {
                            it.read() == 0x50 && it.read() == 0x4B
                        }
                        if (!validApk) {
                            tmpFile.delete()
                            val err = JSONObject.quote("ფაილი დაზიანებულია — სცადეთ მოგვიანებით")
                            evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(0,$err,true);")
                            return@Thread
                        }
                        if (apkFile.exists()) apkFile.delete()
                        tmpFile.renameTo(apkFile)

                        val doneMsg = JSONObject.quote("გადმოწერა დასრულდა — იხსნება ინსტალატორი...")
                        evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(100,$doneMsg,false);")
                        runOnUiThread { launchApkInstaller(apkFile) }
                    }
                } catch (_: Exception) {
                    val err = JSONObject.quote("ქსელის შეცდომა გადმოწერისას")
                    evalJs("if(window.onAndroidApkUpdateProgress)onAndroidApkUpdateProgress(0,$err,true);")
                } finally {
                    isApkDownloading = false
                }
            }.start()
        }

        @JavascriptInterface
        fun exitApp() {
            runOnUiThread {
                engine.release()
                finishAffinity()
            }
        }

        @JavascriptInterface
        fun clearSwCache() {
            runOnUiThread { engine.clearModeCache() }
        }

        @JavascriptInterface
        fun hasVlcKey(url: String): Boolean = engine.hasVlcKey(url)

        @JavascriptInterface
        fun playVlc(url: String) = playVlcWithHeaders(url, "")

        @JavascriptInterface
        fun playVlcWithHeaders(url: String, referer: String) {
            runOnUiThread { engine.playVlc(url, referer) }
        }

        @JavascriptInterface
        fun play(url: String) = playWithHeaders(url, "")

        @JavascriptInterface
        fun playWithHeaders(url: String, referer: String) {
            runOnUiThread { engine.play(url, referer) }
        }

        @JavascriptInterface
        fun stop() {
            runOnUiThread { engine.stop() }
        }

        @JavascriptInterface
        fun pause() {
            runOnUiThread { engine.pause() }
        }

        @JavascriptInterface
        fun resume() {
            runOnUiThread { engine.resume() }
        }

        @JavascriptInterface
        fun setUserPaused(paused: Boolean) {
            engine.jsPaused = paused
        }

        @JavascriptInterface
        fun setPip(pip: Boolean) = applyPipBounds(pip)

        @JavascriptInterface
        fun setPipRect(leftFrac: Float, topFrac: Float, widthFrac: Float, heightFrac: Float) =
            applyPipRect(leftFrac, topFrac, widthFrac, heightFrac)

        @JavascriptInterface
        fun setAspect(mode: String) {
            runOnUiThread { engine.setAspect(mode) }
        }

        @JavascriptInterface
        fun getBufferSec(): Double = engine.telemetry.bufferSec

        @JavascriptInterface
        fun getCurrentPositionSec(): Double = engine.telemetry.positionSec

        @JavascriptInterface
        fun getDurationSec(): Double = engine.telemetry.durationSec

        @JavascriptInterface
        fun seekTo(sec: Double) {
            runOnUiThread { engine.seekTo(sec) }
        }

        @JavascriptInterface
        fun getFps(): Float = engine.telemetry.fps

        @JavascriptInterface
        fun getAudioTracks(): String = engine.telemetry.audioTracksJson

        @JavascriptInterface
        fun setPreferredAudioLanguage(langCode: String) {
            runOnUiThread { engine.setPreferredAudioLanguage(langCode) }
        }

        @JavascriptInterface
        fun setAudioTrack(index: Int) {
            runOnUiThread { engine.setAudioTrack(index) }
        }

        @JavascriptInterface
        fun enterPip(): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isTelevisionDevice() &&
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

    companion object {
        private const val PORTAL_URL = "https://msx.ottgeo.net/app"
        private const val PREFS_NAME = "ottgeo_prefs"
        private const val APK_UPDATE_URL = "https://ottgeo.net/ottgeo.apk"
        private const val KEY_UPD_BASE_VER = "apk_upd_base_ver"
        private const val KEY_UPD_BASE_SIG = "apk_upd_base_sig"
        private const val BOOT_TIMEOUT_MS = 15_000L
        private const val STANDBY_RECONNECT_MS = 10_000L
        private const val MAX_APK_BYTES = 150_000_000L
    }
}
