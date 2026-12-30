package net.ottgeo.tv

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import android.view.View
import androidx.annotation.OptIn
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
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.AspectRatioFrameLayout
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Unified, HW-first Live TV & VOD playback engine for Android TV.
 *
 * Deterministic escalation ladder (no Exo SW rebuild thrashing, no ping-pong loops):
 *   play(url):    EXO_HW  ->  VLC_HW  ->  VLC_SW  ->  onError
 *   playVlc(url): VLC_HW  ->  VLC_SW  ->  onError
 *
 * Every zap increments [sessionId] so stale ExoPlayer, LibVLC, OkHttp, or watchdog callbacks
 * from previous channels are discarded immediately.
 */
@OptIn(UnstableApi::class)
class LiveTvEngine(
    private val context: Context,
    private val videoAspectFrame: AspectRatioFrameLayout,
    private val exoSurfaceView: SurfaceView,
    private val vlcVideoLayout: VLCVideoLayout,
    private val onLayerChange: (nativeActive: Boolean, vlcActive: Boolean) -> Unit,
    private val onReady: (width: Int, height: Int) -> Unit,
    private val onBuffering: (isBuffering: Boolean) -> Unit,
    private val onEnded: () -> Unit,
    private val onFallback: (newMode: PlaybackMode) -> Unit,
    private val onError: (message: String) -> Unit,
    private val onAudioTracksChanged: () -> Unit
) {
    enum class PlaybackMode { EXO_HW, VLC_HW, VLC_SW }
    enum class DecoderPref { AUTO, HW, SW }

    interface Telemetry {
        val bufferSec: Double
        val positionSec: Double
        val durationSec: Double
        val fps: Float
        val audioTracksJson: String
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val modeCache = ChannelModeCache(context)
    private val lowRam: Boolean = StreamSecurity.isLowRamDevice(context)

    val okHttpClient: OkHttpClient
    private val hlsOkHttpClient: OkHttpClient
    private val hlsMediaSourceFactory: HlsMediaSource.Factory
    private val defaultMediaSourceFactory: DefaultMediaSourceFactory
    private lateinit var tsRewriter: TsAudioPidRewriter

    private var exoPlayer: ExoPlayer? = null
    private var libVlc: LibVLC? = null
    private var vlcPlayer: VlcMediaPlayer? = null

    @Volatile var decoderPref: DecoderPref = DecoderPref.AUTO
        private set
    @Volatile var isPlaying: Boolean = false
        private set
    @Volatile var jsPaused: Boolean = false
    @Volatile var activeMode: PlaybackMode = PlaybackMode.EXO_HW
        private set

    @Volatile private var sessionId: Long = 0L
    @Volatile private var currentUrl: String = ""
    @Volatile private var currentReferer: String? = null
    @Volatile private var currentIsHls: Boolean = false
    @Volatile private var preferredAudioLang: String = "rus"
    @Volatile private var firstFrameRendered: Boolean = false
    @Volatile private var vlcIsBuffering: Boolean = false
    @Volatile private var stoppedByLifecycle: Boolean = false
    @Volatile private var allowAutoFallback: Boolean = true
    @Volatile private var pendingCacheSave: Boolean = false
    @Volatile private var startedFromCache: Boolean = false

    private var currentResizeMode: Int = AspectRatioFrameLayout.RESIZE_MODE_FIT
    private var lastAspectRatio: Float = 0f
    private var lastReportedW: Int = -1
    private var lastReportedH: Int = -1

    private var readyProbeStartPosMs: Long = -1L
    private var readyProbeElapsedMs: Long = 0L

    @Volatile private var cachedBufferSec: Double = 0.0
    @Volatile private var cachedPositionSec: Double = 0.0
    @Volatile private var cachedDurationSec: Double = 0.0
    @Volatile private var cachedFps: Float = 0f
    @Volatile private var cachedAudioTracksJson: String = "[]"

    val telemetry = object : Telemetry {
        override val bufferSec: Double get() = cachedBufferSec
        override val positionSec: Double get() = cachedPositionSec
        override val durationSec: Double get() = cachedDurationSec
        override val fps: Float get() = cachedFps
        override val audioTracksJson: String get() = cachedAudioTracksJson
    }

    private val exoVideoHangRunnable = Runnable { checkExoVideoHang() }
    private val vlcWatchdogRunnable = Runnable { handleVlcWatchdogTimeout() }
    private val telemetryTicker = object : Runnable {
        override fun run() {
            if (!isPlaying) return
            sampleTelemetry()
            mainHandler.postDelayed(this, TELEMETRY_INTERVAL_MS)
        }
    }

    init {
        decoderPref = loadDecoderPref()

        val sharedPool = ConnectionPool(8, 5, TimeUnit.MINUTES)
        okHttpClient = OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()

        tsRewriter = TsAudioPidRewriter(
            onSingleAudioDetected = { cbSession, pref ->
                mainHandler.post {
                    if (!::tsRewriter.isInitialized || cbSession != sessionId || activeMode != PlaybackMode.EXO_HW) return@post
                    val p = exoPlayer ?: return@post
                    if (tsRewriter.muxedLangs.size <= 1 && !tsRewriter.manualAudioSelected && pref.isNotEmpty()) {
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
            },
            onMuxedTracksChanged = { cbSession, _ ->
                mainHandler.post {
                    if (cbSession != sessionId || activeMode != PlaybackMode.EXO_HW) return@post
                    exoPlayer?.let { refreshExoAudioTracks(it) }
                    onAudioTracksChanged()
                }
            }
        )

        hlsOkHttpClient = okHttpClient.newBuilder()
            .addInterceptor(tsRewriter.createInterceptor())
            .build()

        val tsFlags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES
        val errorPolicy = DefaultLoadErrorHandlingPolicy(4)
        hlsMediaSourceFactory = HlsMediaSource.Factory(
            OkHttpDataSource.Factory(hlsOkHttpClient).setUserAgent(USER_AGENT)
        )
            .setExtractorFactory(DefaultHlsExtractorFactory(tsFlags, false))
            .setAllowChunklessPreparation(true)
            .setLoadErrorHandlingPolicy(errorPolicy)

        defaultMediaSourceFactory = DefaultMediaSourceFactory(
            OkHttpDataSource.Factory(okHttpClient).setUserAgent(USER_AGENT),
            DefaultExtractorsFactory().setTsExtractorFlags(tsFlags)
        ).setLoadErrorHandlingPolicy(errorPolicy)

        buildExoPlayer()
    }

    // -------------------------------------------------------------------------
    // Public control API (call on main thread)
    // -------------------------------------------------------------------------

    fun play(url: String, referer: String?) {
        val cleanUrl = url.trim()
        if (!StreamSecurity.isSafePublicHttpUrl(cleanUrl)) return
        val cleanRef = referer?.trim()?.takeIf { it.isNotEmpty() && StreamSecurity.isSafePublicHttpUrl(it) }

        val key = StreamSecurity.channelKeyFromUrl(cleanUrl)
        val cached = if (decoderPref == DecoderPref.AUTO) modeCache.get(key) else null

        val initialMode = when (decoderPref) {
            DecoderPref.SW -> PlaybackMode.VLC_SW
            DecoderPref.HW -> PlaybackMode.EXO_HW
            DecoderPref.AUTO -> when (cached) {
                ChannelModeCache.CachedMode.VLC_SW -> PlaybackMode.VLC_SW
                ChannelModeCache.CachedMode.VLC_HW -> PlaybackMode.VLC_HW
                null -> PlaybackMode.EXO_HW
            }
        }
        val canFallback = (decoderPref == DecoderPref.AUTO)
        startSession(
            url = cleanUrl,
            referer = cleanRef,
            mode = initialMode,
            allowFallback = canFallback,
            fromCache = (cached != null),
            resetTs = true
        )
    }

    fun playVlc(url: String, referer: String?) {
        val cleanUrl = url.trim()
        if (!StreamSecurity.isSafePublicHttpUrl(cleanUrl)) return
        val cleanRef = referer?.trim()?.takeIf { it.isNotEmpty() && StreamSecurity.isSafePublicHttpUrl(it) }

        val key = StreamSecurity.channelKeyFromUrl(cleanUrl)
        val cached = if (decoderPref == DecoderPref.AUTO) modeCache.get(key) else null

        val initialMode = when (decoderPref) {
            DecoderPref.SW -> PlaybackMode.VLC_SW
            DecoderPref.HW -> PlaybackMode.VLC_HW
            DecoderPref.AUTO -> if (cached == ChannelModeCache.CachedMode.VLC_SW) {
                PlaybackMode.VLC_SW
            } else {
                PlaybackMode.VLC_HW // HW-first even for direct VLC / MPEG-TS requests!
            }
        }
        val canFallback = (decoderPref == DecoderPref.AUTO)
        startSession(
            url = cleanUrl,
            referer = cleanRef,
            mode = initialMode,
            allowFallback = canFallback,
            fromCache = (cached == ChannelModeCache.CachedMode.VLC_SW),
            resetTs = true
        )
    }

    fun stop() {
        sessionId++
        cancelTimers()
        isPlaying = false
        jsPaused = false
        firstFrameRendered = false
        stoppedByLifecycle = false
        pendingCacheSave = false
        startedFromCache = false
        currentUrl = ""
        currentReferer = null
        resetTelemetry()
        tsRewriter.resetForSession(sessionId)
        stopVlcInternal()
        stopExoInternal()
        onLayerChange(false, false)
    }

    fun pause() {
        try {
            if (isVlcMode(activeMode)) vlcPlayer?.pause()
            else exoPlayer?.pause()
        } catch (_: Exception) {}
    }

    fun resume() {
        try {
            if (isVlcMode(activeMode)) vlcPlayer?.play()
            else exoPlayer?.play()
        } catch (_: Exception) {}
    }

    fun onActivityPause() {
        try {
            if (isVlcMode(activeMode)) vlcPlayer?.pause()
            else {
                exoPlayer?.playWhenReady = false
                exoPlayer?.pause()
            }
        } catch (_: Exception) {}
    }

    fun onActivityStop() {
        cancelTimers()
        try {
            if (isPlaying) {
                stoppedByLifecycle = true
                firstFrameRendered = false
            }
            if (isVlcMode(activeMode)) vlcPlayer?.stop()
            else {
                exoPlayer?.playWhenReady = false
                exoPlayer?.stop()
            }
        } catch (_: Exception) {}
    }

    fun onActivityResume(sleptMs: Long) {
        if (!isPlaying) return
        val needsRestart = sleptMs >= STANDBY_RECONNECT_MS ||
            stoppedByLifecycle ||
            (!isVlcMode(activeMode) && exoPlayer?.playbackState == Player.STATE_IDLE)

        if (!isVlcMode(activeMode)) {
            try {
                exoPlayer?.setVideoSurfaceView(exoSurfaceView)
            } catch (_: Exception) {}
        }

        if (jsPaused) {
            onLayerChange(true, isVlcMode(activeMode))
            return
        }

        if (needsRestart && currentUrl.isNotEmpty()) {
            stoppedByLifecycle = false
            sessionId++
            tsRewriter.advanceSessionKeepState(sessionId)
            launchMode(currentUrl, currentReferer, activeMode, isEscalation = false)
        } else {
            onLayerChange(true, isVlcMode(activeMode))
            try {
                if (isVlcMode(activeMode)) vlcPlayer?.play()
                else exoPlayer?.play()
            } catch (_: Exception) {}
            scheduleTelemetry()
        }
    }

    fun setAspect(mode: String) {
        currentResizeMode = when (mode.lowercase()) {
            "zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            "full" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        videoAspectFrame.resizeMode = currentResizeMode
        if (isVlcMode(activeMode)) applyVlcScaleMode()
    }

    fun seekTo(sec: Double) {
        if (!sec.isFinite() || sec < 0.0) return
        if (isVlcMode(activeMode)) {
            val vp = vlcPlayer ?: return
            try {
                var targetMs = (sec * 1000.0).toLong().coerceAtLeast(0L)
                val durMs = vp.length
                if (durMs > 1000L) targetMs = targetMs.coerceAtMost(durMs - 1000L)
                vp.time = targetMs
                cachedPositionSec = targetMs / 1000.0
            } catch (_: Exception) {}
            return
        }
        val p = exoPlayer ?: return
        try {
            var targetMs = (sec * 1000.0).toLong().coerceAtLeast(0L)
            val durMs = p.duration
            if (durMs > 1000L && durMs != C.TIME_UNSET) {
                targetMs = targetMs.coerceAtMost(durMs - 1000L)
            }
            p.seekTo(targetMs)
            cachedPositionSec = targetMs / 1000.0
        } catch (_: Exception) {}
    }

    fun setDecoderMode(mode: String) {
        val clean = mode.trim().lowercase()
        decoderPref = when (clean) {
            "hw" -> DecoderPref.HW
            "sw" -> DecoderPref.SW
            else -> DecoderPref.AUTO
        }
        try {
            prefs.edit().putString(KEY_DEC_MODE, getDecoderModeString()).apply()
        } catch (_: Exception) {}

        if (isPlaying && currentUrl.isNotEmpty()) {
            play(currentUrl, currentReferer)
        }
    }

    fun getDecoderModeString(): String = when (decoderPref) {
        DecoderPref.HW -> "hw"
        DecoderPref.SW -> "sw"
        DecoderPref.AUTO -> "auto"
    }

    fun hasVlcKey(url: String): Boolean {
        return try {
            modeCache.hasVlcKey(StreamSecurity.channelKeyFromUrl(url))
        } catch (_: Exception) {
            false
        }
    }

    fun clearModeCache() {
        modeCache.clear()
    }

    fun setPreferredAudioLanguage(langCode: String) {
        val clean = langCode.trim().lowercase().ifEmpty { "rus" }
        preferredAudioLang = clean
        tsRewriter.preferredAudioLang = clean
        val player = exoPlayer ?: return
        if (activeMode == PlaybackMode.EXO_HW && (!currentIsHls || (tsRewriter.segmentInspected && tsRewriter.muxedLangs.size <= 1))) {
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setPreferredAudioLanguage(clean)
                .build()
        }
    }

    fun setAudioTrack(index: Int) {
        if (isVlcMode(activeMode)) {
            val vp = vlcPlayer ?: return
            val tracks = vp.audioTracks?.filter { it.id >= 0 } ?: return
            if (index in tracks.indices) {
                vp.audioTrack = tracks[index].id
                refreshVlcAudioTracks(vp)
                onAudioTracksChanged()
            }
            return
        }

        val player = exoPlayer ?: return
        val muxLangs = tsRewriter.muxedLangs
        if (muxLangs.size > 1 && index in muxLangs.indices) {
            if (index == tsRewriter.activeAudioIdx && tsRewriter.manualAudioSelected) return
            tsRewriter.selectManualAudioTrack(index)
            refreshExoAudioTracks(player)
            onAudioTracksChanged()
            if (currentUrl.isNotEmpty()) {
                // Keep muxed audio metadata across restart for the selected PID
                sessionId++
                tsRewriter.advanceSessionKeepState(sessionId)
                startExoPlayback(currentUrl, currentReferer, keepTsAudio = true)
            }
            return
        }

        var cur = 0
        for (g in player.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until g.length) {
                if (cur == index) {
                    val override = TrackSelectionOverride(g.mediaTrackGroup, listOf(i))
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                        .addOverride(override)
                        .build()
                    refreshExoAudioTracks(player)
                    onAudioTracksChanged()
                    return
                }
                cur++
            }
        }
    }

    fun release() {
        sessionId++
        cancelTimers()
        isPlaying = false
        try {
            vlcPlayer?.stop()
            vlcPlayer?.detachViews()
            vlcPlayer?.release()
            libVlc?.release()
        } catch (_: Exception) {}
        vlcPlayer = null
        libVlc = null
        try {
            exoPlayer?.clearVideoSurfaceView(exoSurfaceView)
            exoPlayer?.release()
        } catch (_: Exception) {}
        exoPlayer = null
        try {
            okHttpClient.dispatcher.cancelAll()
            okHttpClient.connectionPool.evictAll()
        } catch (_: Exception) {}
    }

    // -------------------------------------------------------------------------
    // Session orchestration & deterministic escalation
    // -------------------------------------------------------------------------

    private fun startSession(
        url: String,
        referer: String?,
        mode: PlaybackMode,
        allowFallback: Boolean,
        fromCache: Boolean,
        resetTs: Boolean
    ) {
        sessionId++
        cancelTimers()
        isPlaying = true
        jsPaused = false
        stoppedByLifecycle = false
        currentUrl = url
        currentReferer = referer
        allowAutoFallback = allowFallback
        startedFromCache = fromCache
        pendingCacheSave = (mode != PlaybackMode.EXO_HW && allowFallback)
        if (resetTs) {
            tsRewriter.resetForSession(sessionId)
        }
        launchMode(url, referer, mode, isEscalation = false)
    }

    private fun launchMode(
        url: String,
        referer: String?,
        mode: PlaybackMode,
        isEscalation: Boolean
    ) {
        cancelTimers()
        activeMode = mode
        firstFrameRendered = false
        lastReportedW = -1
        lastReportedH = -1
        readyProbeStartPosMs = -1L
        readyProbeElapsedMs = 0L
        resetTelemetry()

        val startedOk = if (isVlcMode(mode)) {
            startVlcPlayback(url, referer, useHw = (mode == PlaybackMode.VLC_HW))
        } else {
            startExoPlayback(url, referer, keepTsAudio = false)
            true
        }

        if (!startedOk) {
            escalateOrFail(
                expectedSession = sessionId,
                failedMode = mode,
                allowEscalate = allowAutoFallback,
                errorLabel = "სტრიმი მიუწვდომელია (VLC INIT)"
            )
            return
        }

        if (isEscalation) {
            onFallback(mode)
        }
        scheduleTelemetry()
    }

    private fun escalateOrFail(
        expectedSession: Long,
        failedMode: PlaybackMode,
        allowEscalate: Boolean,
        errorLabel: String
    ) {
        if (!isPlaying || expectedSession != sessionId) return
        cancelTimers()

        val key = StreamSecurity.channelKeyFromUrl(currentUrl)
        if (startedFromCache && key.isNotEmpty()) {
            // Cached mode failed on this channel: clear stale cache entry
            modeCache.remove(key)
            startedFromCache = false
        }

        if (allowEscalate && currentUrl.isNotEmpty()) {
            val nextMode = when (failedMode) {
                PlaybackMode.EXO_HW -> PlaybackMode.VLC_HW
                PlaybackMode.VLC_HW -> PlaybackMode.VLC_SW
                PlaybackMode.VLC_SW -> null
            }
            if (nextMode != null) {
                sessionId++
                pendingCacheSave = true
                launchMode(currentUrl, currentReferer, nextMode, isEscalation = true)
                return
            }
        }

        if (isVlcMode(failedMode)) {
            stopVlcInternal()
        }
        onError(errorLabel)
    }

    private fun commitVideoReady(expectedSession: Long, width: Int, height: Int) {
        if (!isPlaying || expectedSession != sessionId) return
        val wasFirst = !firstFrameRendered
        firstFrameRendered = true
        readyProbeStartPosMs = -1L
        readyProbeElapsedMs = 0L
        mainHandler.removeCallbacks(exoVideoHangRunnable)
        mainHandler.removeCallbacks(vlcWatchdogRunnable)

        if (wasFirst && pendingCacheSave && decoderPref == DecoderPref.AUTO && width > 0 && height > 0) {
            pendingCacheSave = false
            val key = StreamSecurity.channelKeyFromUrl(currentUrl)
            when (activeMode) {
                PlaybackMode.VLC_HW -> modeCache.put(key, ChannelModeCache.CachedMode.VLC_HW)
                PlaybackMode.VLC_SW -> modeCache.put(key, ChannelModeCache.CachedMode.VLC_SW)
                PlaybackMode.EXO_HW -> modeCache.remove(key)
            }
        }

        if (wasFirst) {
            onBuffering(false)
            refreshActiveAudioTracks()
        }
        if (wasFirst || (width > 0 && height > 0 && (width != lastReportedW || height != lastReportedH))) {
            lastReportedW = width
            lastReportedH = height
            onReady(width, height)
        }
    }

    // -------------------------------------------------------------------------
    // ExoPlayer (primary HW video + Jellyfin FFmpeg audio)
    // -------------------------------------------------------------------------

    private fun buildExoPlayer() {
        stopExoInternal()
        try {
            exoPlayer?.clearVideoSurfaceView(exoSurfaceView)
            exoPlayer?.release()
        } catch (_: Exception) {}

        val renderersFactory = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
            .setAllowedVideoJoiningTimeMs(4000L)

        // Relaxed constraints allow 1080i50 / 1080p50 / mixed-codec IPTV streams on Amlogic/Rockchip boxes
        val trackSelector = DefaultTrackSelector(context)
        trackSelector.setParameters(
            trackSelector.buildUponParameters()
                .setExceedVideoConstraintsIfNecessary(true)
                .setExceedRendererCapabilitiesIfNecessary(true)
                .setAllowAudioMixedMimeTypeAdaptiveness(true)
                .setAllowAudioMixedSampleRateAdaptiveness(true)
                .setAllowAudioMixedChannelCountAdaptiveness(true)
                .setAllowVideoMixedMimeTypeAdaptiveness(true)
                .setAllowVideoNonSeamlessAdaptiveness(true)
        )

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (lowRam) 10000 else 14000,
                if (lowRam) 30000 else 55000,
                1500,
                if (lowRam) 4000 else 4500
            )
            .setBackBuffer(if (lowRam) 3000 else 6000, true)
            .setTargetBufferBytes(if (lowRam) 40 * 1024 * 1024 else 72 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val player = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setHandleAudioBecomingNoisy(true)
            .build()

        player.setAudioAttributes(audioAttrs, true)
        player.setWakeMode(C.WAKE_MODE_NETWORK)
        player.setVideoSurfaceView(exoSurfaceView)

        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (!isCurrentExoCallbackValid(player)) return
                val durMs = player.duration
                tsRewriter.isVod = (durMs > 0L && durMs != C.TIME_UNSET && !player.isCurrentMediaItemLive)
                val vs = player.videoSize
                val w = if (vs.width > 0) vs.width else 0
                val h = if (vs.height > 0) vs.height else 0
                commitVideoReady(sessionId, w, h)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (!isCurrentExoCallbackValid(player)) return
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val ratio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                    if (ratio > 0f && abs(ratio - lastAspectRatio) > 0.01f) {
                        lastAspectRatio = ratio
                        videoAspectFrame.setAspectRatio(ratio)
                    }
                    if (firstFrameRendered) {
                        commitVideoReady(sessionId, videoSize.width, videoSize.height)
                    }
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (!isCurrentExoCallbackValid(player)) return
                refreshExoAudioTracks(player)
                onAudioTracksChanged()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!isCurrentExoCallbackValid(player)) return
                when (playbackState) {
                    Player.STATE_BUFFERING -> onBuffering(true)
                    Player.STATE_READY -> {
                        val durMs = player.duration
                        tsRewriter.isVod = (durMs > 0L && durMs != C.TIME_UNSET && !player.isCurrentMediaItemLive)
                        refreshExoAudioTracks(player)
                        if (firstFrameRendered) {
                            mainHandler.removeCallbacks(exoVideoHangRunnable)
                            onBuffering(false)
                        } else if (allowAutoFallback && player.playWhenReady) {
                            readyProbeStartPosMs = player.currentPosition.coerceAtLeast(0L)
                            readyProbeElapsedMs = 0L
                            mainHandler.removeCallbacks(exoVideoHangRunnable)
                            mainHandler.postDelayed(exoVideoHangRunnable, EXO_HANG_POLL_MS)
                        }
                    }
                    Player.STATE_ENDED -> {
                        mainHandler.removeCallbacks(exoVideoHangRunnable)
                        onBuffering(false)
                        onEnded()
                    }
                    else -> {}
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!isCurrentExoCallbackValid(player)) return
                mainHandler.removeCallbacks(exoVideoHangRunnable)
                val errSession = sessionId
                val httpCode = findHttpResponseCode(error)
                val label = if (httpCode != null) {
                    "სტრიმი მიუწვდომელია (Exo HTTP $httpCode)"
                } else {
                    "სტრიმი მიუწვდომელია (Exo ${error.errorCodeName})"
                }
                // Only escalate to LibVLC on decoder/format errors — fail fast on dead HTTP/network URLs!
                val shouldEscalate = allowAutoFallback && isVideoDecoderError(error) && httpCode == null
                mainHandler.post {
                    escalateOrFail(errSession, PlaybackMode.EXO_HW, shouldEscalate, label)
                }
            }
        })

        exoPlayer = player
    }

    private fun startExoPlayback(url: String, referer: String?, keepTsAudio: Boolean) {
        stopVlcInternal()
        val player = exoPlayer ?: run {
            buildExoPlayer()
            exoPlayer ?: return
        }

        if (!keepTsAudio) {
            tsRewriter.isVod = false
        }
        onLayerChange(true, false)
        videoAspectFrame.resizeMode = currentResizeMode

        val lower = url.lowercase()
        val isHls = lower.contains(".m3u8") || lower.contains("m3u8?")
        currentIsHls = isHls

        val itemBuilder = MediaItem.Builder().setUri(Uri.parse(url)).setTag(sessionId)
        if (isHls) itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        val mediaItem = itemBuilder.build()

        val mediaSource = if (referer != null) {
            val refUri = Uri.parse(referer)
            val reqProps = mapOf("Referer" to referer, "Origin" to "${refUri.scheme}://${refUri.authority}")
            val tsFlags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES
            val errorPolicy = DefaultLoadErrorHandlingPolicy(4)
            if (isHls) {
                HlsMediaSource.Factory(
                    OkHttpDataSource.Factory(hlsOkHttpClient)
                        .setUserAgent(USER_AGENT)
                        .setDefaultRequestProperties(reqProps)
                )
                    .setExtractorFactory(DefaultHlsExtractorFactory(tsFlags, false))
                    .setAllowChunklessPreparation(true)
                    .setLoadErrorHandlingPolicy(errorPolicy)
                    .createMediaSource(mediaItem)
            } else {
                DefaultMediaSourceFactory(
                    OkHttpDataSource.Factory(okHttpClient)
                        .setUserAgent(USER_AGENT)
                        .setDefaultRequestProperties(reqProps),
                    DefaultExtractorsFactory().setTsExtractorFlags(tsFlags)
                )
                    .setLoadErrorHandlingPolicy(errorPolicy)
                    .createMediaSource(mediaItem)
            }
        } else if (isHls) {
            hlsMediaSourceFactory.createMediaSource(mediaItem)
        } else {
            defaultMediaSourceFactory.createMediaSource(mediaItem)
        }

        val cleanParams = player.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
        if (!isHls && preferredAudioLang.isNotEmpty()) {
            cleanParams.setPreferredAudioLanguage(preferredAudioLang)
        } else {
            cleanParams.setPreferredAudioLanguage(null)
        }
        player.trackSelectionParameters = cleanParams.build()
        player.setMediaSource(mediaSource)
        player.prepare()
        player.playWhenReady = true
    }

    private fun stopExoInternal() {
        mainHandler.removeCallbacks(exoVideoHangRunnable)
        try {
            exoPlayer?.stop()
            exoPlayer?.clearMediaItems()
        } catch (_: Exception) {}
    }

    private fun isCurrentExoCallbackValid(player: Player): Boolean {
        if (!isPlaying || activeMode != PlaybackMode.EXO_HW) return false
        val tag = player.currentMediaItem?.localConfiguration?.tag
        return tag == null || tag == sessionId
    }

    private fun checkExoVideoHang() {
        if (!isPlaying || activeMode != PlaybackMode.EXO_HW || firstFrameRendered || jsPaused) return
        val p = exoPlayer ?: return
        if (!p.playWhenReady || p.playbackState != Player.STATE_READY) {
            readyProbeStartPosMs = -1L
            readyProbeElapsedMs = 0L
            return
        }
        readyProbeElapsedMs += EXO_HANG_POLL_MS
        val curPosMs = p.currentPosition.coerceAtLeast(0L)
        val audioWithoutVideo = readyProbeStartPosMs >= 0L && (curPosMs - readyProbeStartPosMs) >= EXO_AUDIO_ADV_MS
        if (!audioWithoutVideo && readyProbeElapsedMs < EXO_HANG_MAX_MS) {
            mainHandler.postDelayed(exoVideoHangRunnable, EXO_HANG_POLL_MS)
            return
        }
        escalateOrFail(
            expectedSession = sessionId,
            failedMode = PlaybackMode.EXO_HW,
            allowEscalate = allowAutoFallback,
            errorLabel = "ვიდეო გამოსახულება ვერ ჩაირთო (Exo NO_VIDEO)"
        )
    }

    // -------------------------------------------------------------------------
    // LibVLC (HW-first fallback for 1080i / MPEG-TS / MP2 / exotic codecs)
    // -------------------------------------------------------------------------

    private fun ensureVlcInitialized(): VlcMediaPlayer? {
        vlcPlayer?.let { return it }
        return try {
            val baseCacheMs = if (lowRam) VLC_SW_CACHE_LOW_RAM_MS else VLC_HW_CACHE_MS
            val opts = ArrayList<String>().apply {
                add("--network-caching=$baseCacheMs")
                add("--live-caching=$baseCacheMs")
                add("--file-caching=2000")
                add("--no-stats")
                add("--no-osd")
                add("--no-snapshot-preview")
                add("--http-user-agent=$USER_AGENT")
                add("--http-reconnect")
            }
            val vlc = LibVLC(context, opts)
            val vp = VlcMediaPlayer(vlc)
            vp.setEventListener { ev ->
                val evSession = sessionId
                val evType = ev.type
                val evBuf = ev.buffering
                val evVout = ev.voutCount
                mainHandler.post {
                    handleVlcEvent(vp, evSession, evType, evBuf, evVout)
                }
            }
            libVlc = vlc
            vlcPlayer = vp
            vp
        } catch (_: Exception) {
            null
        }
    }

    private fun handleVlcEvent(
        vp: VlcMediaPlayer,
        evSession: Long,
        evType: Int,
        evBuffering: Float,
        evVoutCount: Int
    ) {
        if (!isPlaying || !isVlcMode(activeMode) || evSession != sessionId) return
        when (evType) {
            VlcMediaPlayer.Event.Buffering -> {
                val pct = evBuffering.coerceIn(0f, 100f)
                val cacheSec = activeVlcCacheMs() / 1000.0
                cachedBufferSec = (pct / 100.0) * cacheSec
                val isBuf = pct < 100f
                if (isBuf != vlcIsBuffering || !firstFrameRendered) {
                    vlcIsBuffering = isBuf
                    onBuffering(isBuf)
                }
            }
            VlcMediaPlayer.Event.Playing -> {
                vlcIsBuffering = false
                if (cachedBufferSec <= 0.0) cachedBufferSec = activeVlcCacheMs() / 1000.0
                sampleVlcFps(vp)
                refreshVlcAudioTracks(vp)
                onAudioTracksChanged()
                checkVlcVideoReady(vp, evSession)
            }
            VlcMediaPlayer.Event.Vout -> {
                if (evVoutCount > 0) {
                    sampleVlcFps(vp)
                    checkVlcVideoReady(vp, evSession)
                }
            }
            VlcMediaPlayer.Event.TimeChanged -> {
                val tMs = vp.time
                val lMs = vp.length
                if (tMs >= 0L) cachedPositionSec = tMs / 1000.0
                if (lMs > 0L) cachedDurationSec = lMs / 1000.0
                if (!vlcIsBuffering && cachedBufferSec <= 0.0) {
                    cachedBufferSec = activeVlcCacheMs() / 1000.0
                }
                if (cachedFps <= 0f) sampleVlcFps(vp)
                if (!firstFrameRendered) {
                    checkVlcVideoReady(vp, evSession)
                }
            }
            VlcMediaPlayer.Event.EndReached -> {
                mainHandler.removeCallbacks(vlcWatchdogRunnable)
                onBuffering(false)
                onEnded()
            }
            VlcMediaPlayer.Event.EncounteredError -> {
                mainHandler.removeCallbacks(vlcWatchdogRunnable)
                val failed = activeMode
                val canEsc = allowAutoFallback && failed == PlaybackMode.VLC_HW
                escalateOrFail(
                    expectedSession = evSession,
                    failedMode = failed,
                    allowEscalate = canEsc,
                    errorLabel = "სტრიმი მიუწვდომელია (VLC ERROR)"
                )
            }
        }
    }

    private fun checkVlcVideoReady(vp: VlcMediaPlayer, expectedSession: Long) {
        try {
            val vt = vp.currentVideoTrack
            if (vt != null && vt.width > 0 && vt.height > 0) {
                commitVideoReady(expectedSession, vt.width, vt.height)
            }
        } catch (_: Exception) {}
    }

    private fun startVlcPlayback(url: String, referer: String?, useHw: Boolean): Boolean {
        stopExoInternal()
        val vp = ensureVlcInitialized() ?: return false
        val vlc = libVlc ?: return false

        vlcIsBuffering = true
        onLayerChange(true, true)

        try {
            vp.stop()
            vp.detachViews()
            vp.attachViews(vlcVideoLayout, null, false, false)
            applyVlcScaleMode()

            val cacheMs = activeVlcCacheMs()
            val media = Media(vlc, Uri.parse(url))
            // HW-first: VLC_HW enables MediaCodec hardware decoding without forced SW inside LibVLC;
            // VLC_SW uses pure FFmpeg software decoding with safe deinterlacing.
            media.setHWDecoderEnabled(useHw, false)
            media.addOption(":network-caching=$cacheMs")
            media.addOption(":live-caching=$cacheMs")
            media.addOption(":http-user-agent=$USER_AGENT")
            media.addOption(":http-reconnect")
            if (useHw) {
                media.addOption(":deinterlace=0")
            } else {
                media.addOption(":avcodec-threads=0")
                media.addOption(":deinterlace=1")
                media.addOption(":deinterlace-mode=${if (lowRam) "blend" else "yadif"}")
                if (lowRam) media.addOption(":avcodec-fast")
            }
            if (referer != null) {
                media.addOption(":http-referrer=$referer")
            }
            vp.media = media
            media.release()
            vp.play()
        } catch (_: Exception) {
            stopVlcInternal()
            return false
        }

        val timeoutMs = if (useHw) VLC_HW_START_TIMEOUT_MS else VLC_SW_START_TIMEOUT_MS
        mainHandler.postDelayed(vlcWatchdogRunnable, timeoutMs)
        return true
    }

    private fun stopVlcInternal() {
        mainHandler.removeCallbacks(vlcWatchdogRunnable)
        vlcIsBuffering = false
        try {
            vlcPlayer?.stop()
            vlcPlayer?.detachViews()
        } catch (_: Exception) {}
        vlcVideoLayout.visibility = View.INVISIBLE
    }

    private fun handleVlcWatchdogTimeout() {
        if (!isPlaying || !isVlcMode(activeMode) || firstFrameRendered || jsPaused) return
        val failed = activeMode
        val canEsc = allowAutoFallback && failed == PlaybackMode.VLC_HW
        escalateOrFail(
            expectedSession = sessionId,
            failedMode = failed,
            allowEscalate = canEsc,
            errorLabel = if (failed == PlaybackMode.VLC_HW) {
                "ვიდეო გამოსახულება ვერ ჩაირთო (VLC HW NO_VIDEO)"
            } else {
                "ვიდეო გამოსახულება ვერ ჩაირთო (VLC NO_VIDEO)"
            }
        )
    }

    private fun applyVlcScaleMode() {
        val vp = vlcPlayer ?: return
        vp.videoScale = when (currentResizeMode) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> VlcMediaPlayer.ScaleType.SURFACE_FIT_SCREEN
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> VlcMediaPlayer.ScaleType.SURFACE_FILL
            else -> VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT
        }
    }

    private fun activeVlcCacheMs(): Int {
        return if (activeMode == PlaybackMode.VLC_HW) {
            if (lowRam) VLC_HW_CACHE_LOW_RAM_MS else VLC_HW_CACHE_MS
        } else {
            if (lowRam) VLC_SW_CACHE_LOW_RAM_MS else VLC_SW_CACHE_MS
        }
    }

    // -------------------------------------------------------------------------
    // Unified telemetry & audio tracks
    // -------------------------------------------------------------------------

    private fun scheduleTelemetry() {
        mainHandler.removeCallbacks(telemetryTicker)
        mainHandler.postDelayed(telemetryTicker, TELEMETRY_INTERVAL_MS)
    }

    private fun cancelTimers() {
        mainHandler.removeCallbacks(exoVideoHangRunnable)
        mainHandler.removeCallbacks(vlcWatchdogRunnable)
        mainHandler.removeCallbacks(telemetryTicker)
    }

    private fun resetTelemetry() {
        cachedBufferSec = 0.0
        cachedPositionSec = 0.0
        cachedDurationSec = 0.0
        cachedFps = 0f
        cachedAudioTracksJson = "[]"
    }

    private fun sampleTelemetry() {
        if (isVlcMode(activeMode)) {
            val vp = vlcPlayer ?: return
            try {
                val tMs = vp.time
                val lMs = vp.length
                if (tMs >= 0L) cachedPositionSec = tMs / 1000.0
                if (lMs > 0L) cachedDurationSec = lMs / 1000.0
                if (!vlcIsBuffering && cachedBufferSec <= 0.0) {
                    cachedBufferSec = activeVlcCacheMs() / 1000.0
                }
                if (cachedFps <= 0f) sampleVlcFps(vp)
            } catch (_: Exception) {}
            return
        }
        val p = exoPlayer ?: return
        try {
            val fwdMs = (p.bufferedPosition - p.currentPosition).coerceAtLeast(0L)
            cachedBufferSec = fwdMs / 1000.0
            cachedPositionSec = p.currentPosition.coerceAtLeast(0L) / 1000.0
            val durMs = p.duration
            cachedDurationSec = if (durMs > 0L && durMs != C.TIME_UNSET) durMs / 1000.0 else 0.0
            val vf = p.videoFormat
            if (vf != null && vf.frameRate > 0f) cachedFps = vf.frameRate
        } catch (_: Exception) {}
    }

    private fun sampleVlcFps(vp: VlcMediaPlayer) {
        try {
            val vt = vp.currentVideoTrack
            if (vt != null && vt.frameRateDen > 0) {
                val f = vt.frameRateNum.toFloat() / vt.frameRateDen.toFloat()
                if (f in 1f..120f) cachedFps = f
            }
        } catch (_: Exception) {}
    }

    private fun refreshActiveAudioTracks() {
        if (isVlcMode(activeMode)) {
            vlcPlayer?.let { refreshVlcAudioTracks(it) }
        } else {
            exoPlayer?.let { refreshExoAudioTracks(it) }
        }
    }

    private fun refreshVlcAudioTracks(vp: VlcMediaPlayer) {
        try {
            val out = JSONArray()
            val curId = vp.audioTrack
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

    private fun refreshExoAudioTracks(player: ExoPlayer) {
        try {
            val muxLangs = tsRewriter.muxedLangs
            if (muxLangs.size > 1) {
                val out = JSONArray()
                for (i in muxLangs.indices) {
                    val o = JSONObject()
                    o.put("lang", muxLangs[i])
                    o.put("label", "")
                    o.put("codec", "AAC")
                    o.put("channels", "2.0")
                    o.put("bitrateKbps", 0)
                    o.put("active", i == tsRewriter.activeAudioIdx)
                    out.put(o)
                }
                cachedAudioTracksJson = out.toString()
                return
            }
            val arr = JSONArray()
            for (g in player.currentTracks.groups) {
                if (g.type != C.TRACK_TYPE_AUDIO) continue
                for (i in 0 until g.length) {
                    val fmt = g.getTrackFormat(i)
                    val obj = JSONObject()
                    obj.put("lang", fmt.language ?: "")
                    obj.put("label", fmt.label ?: "")
                    obj.put("codec", formatAudioCodecName(fmt.sampleMimeType, fmt.codecs))
                    obj.put("channels", formatChannelLayout(fmt.channelCount))
                    obj.put("bitrateKbps", if (fmt.bitrate > 0) (fmt.bitrate / 1000) else 0)
                    obj.put("active", g.isTrackSelected(i))
                    arr.put(obj)
                }
            }
            cachedAudioTracksJson = arr.toString()
        } catch (_: Exception) {}
    }

    private fun loadDecoderPref(): DecoderPref {
        return try {
            when (prefs.getString(KEY_DEC_MODE, "auto") ?: "auto") {
                "hw" -> DecoderPref.HW
                "sw" -> DecoderPref.SW
                else -> DecoderPref.AUTO
            }
        } catch (_: Exception) {
            DecoderPref.AUTO
        }
    }

    private fun isVlcMode(mode: PlaybackMode): Boolean =
        mode == PlaybackMode.VLC_HW || mode == PlaybackMode.VLC_SW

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
            if (cur is HttpDataSource.InvalidResponseCodeException) return cur.responseCode
            cur = cur.cause
            depth++
        }
        return null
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

    private fun formatChannelLayout(ch: Int): String = when {
        ch >= 8 -> "7.1"
        ch == 6 -> "5.1"
        ch == 2 -> "2.0"
        ch == 1 -> "1.0"
        ch > 0 -> "${ch}ch"
        else -> ""
    }

    companion object {
        private const val PREFS_NAME = "ottgeo_prefs"
        private const val KEY_DEC_MODE = "video_dec_mode"
        private const val USER_AGENT = "OTT-Play/1.0 (Linux; Android)"

        private const val STANDBY_RECONNECT_MS = 10_000L
        private const val TELEMETRY_INTERVAL_MS = 1_000L

        private const val EXO_HANG_POLL_MS = 400L
        private const val EXO_AUDIO_ADV_MS = 1_800L
        private const val EXO_HANG_MAX_MS = 5_000L

        private const val VLC_HW_CACHE_MS = 2_500
        private const val VLC_HW_CACHE_LOW_RAM_MS = 3_500
        private const val VLC_SW_CACHE_MS = 3_000
        private const val VLC_SW_CACHE_LOW_RAM_MS = 4_500

        private const val VLC_HW_START_TIMEOUT_MS = 4_500L
        private const val VLC_SW_START_TIMEOUT_MS = 7_000L
    }
}
