package com.hanson.phoenicxtv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import okhttp3.OkHttpClient
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Full-screen live playback.
 * Back returns to the channel list; Up/Down switch channel; OK shows the channel name.
 * Recovers by itself from network drops and frozen streams; shows a clear screen when a channel can't play.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlayerActivity : Activity() {

    private class Attempt(val url: String, val mimeType: String?)

    private var player: ExoPlayer? = null
    private lateinit var frame: FrameLayout
    private lateinit var surface: SurfaceView
    private lateinit var progress: ProgressBar
    private lateinit var info: TextView
    private lateinit var errorView: View
    private lateinit var errorTitle: TextView
    private lateinit var errorMessage: TextView
    private lateinit var errorDetail: TextView
    private lateinit var retryButton: Button
    private lateinit var subtitles: TextView
    private var hintShown = false          // "audio & subtitles available" hint shown for this channel
    private var dialog: AlertDialog? = null    // audio / subtitle menu currently open
    private var lastError: PlaybackException? = null
    private lateinit var shutter: View
    private lateinit var stats: TextView
    private var bandwidthMeter: DefaultBandwidthMeter? = null
    private var videoDecoderName: String? = null
    private var audioDecoderName: String? = null
    // Viewer's audio / subtitle choices, carried over to every new channel.
    private var prefAudioLang: String? = null
    private var prefTextLang: String? = null
    private var subtitlesOff = false
    private val handler = Handler(Looper.getMainLooper())

    private var channels: List<Channel> = emptyList()
    private var index = 0
    private var attempts: MutableList<Attempt> = ArrayList()
    private var current: Attempt? = null
    private var aspect = 0f

    // Stall watchdog state.
    private var hasPlayed = false          // the current channel has shown video at least once
    private var bufferingSince = 0L        // when the current buffering spell started (0 = not buffering)
    private var lastPosition = -1L
    private var frozenSince = 0L
    private var reconnects = 0
    // Data still arriving while "buffering"? (slow network — keep waiting instead of reconnecting)
    private var lastBuffered = -1L
    private var bufferProgressAt = 0L
    // Video frames actually drawn: catches a frozen picture while the sound keeps playing.
    private var lastRendered = -1
    private var renderedProgressAt = 0L
    private var videoFreezeFixes = 0
    private var patient = false            // set by Retry: wait longer for slow servers

    private val hideInfo = Runnable { info.visibility = View.GONE }
    private val startChannel = Runnable { play() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        frame = findViewById(R.id.frame)
        surface = findViewById(R.id.surface)
        progress = findViewById(R.id.progress)
        info = findViewById(R.id.info)
        errorView = findViewById(R.id.error)
        errorTitle = findViewById(R.id.error_title)
        errorMessage = findViewById(R.id.error_message)
        errorDetail = findViewById(R.id.error_detail)
        retryButton = findViewById(R.id.error_retry)
        subtitles = findViewById(R.id.subtitles)
        shutter = findViewById(R.id.shutter)
        stats = findViewById(R.id.stats)
        // Phone: long-press the picture for the info screen.
        frame.setOnLongClickListener { toggleStats(); true }

        val group = intent.getStringExtra(ChannelsActivity.EXTRA_GROUP) ?: ""
        val open = Store.openGroup
        channels = if (open != null && open.first == group) open.second
                   else Store.group(this, group)?.channels ?: emptyList()
        index = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, maxOf(0, channels.size - 1))
        val url = intent.getStringExtra(EXTRA_URL)
        if (url != null && channels.getOrNull(index)?.url != url) {
            val found = channels.indexOfFirst { it.url == url }
            if (found >= 0) index = found
        }
        if (channels.isEmpty()) { finish(); return }

        retryButton.setOnClickListener { patient = true; play() }
        findViewById<Button>(R.id.error_next).setOnClickListener { switchChannel(1) }
        findViewById<View>(R.id.error_close).setOnClickListener { finish() }
        // Tap on a phone: show the channel name.
        frame.setOnClickListener { onOk() }

        frame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> resizeSurface() }
        hideSystemBars()
    }

    override fun onStart() {
        super.onStart()
        if (channels.isEmpty()) return
        play()
        handler.removeCallbacks(watchdog)
        handler.post(watchdog)
    }

    /** A brand-new player for each channel (and each reconnect): no leftover state from the previous stream. */
    private fun createPlayer() {
        // Hardware decoders first; the bundled FFmpeg decoder steps in for audio the device cannot play.
        val renderers = AudioOnlyFfmpegRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            // If the device's first video/audio decoder fails to start, try the next one it has.
            .setEnableDecoderFallback(true)
        // Start (and resume after a network hiccup) as soon as 1–2 s of video is ready, keep up to 30 s
        // buffered ahead — but never more than 24 MB, so TV sticks with little memory don't slow down or hang
        // after playing for a long time.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15000, 30000, 1000, 2000)
            .setTargetBufferBytes(24 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        // Assume a decent connection at first so channels open in good quality,
        // but let the player step down quickly if the network can't keep up.
        val bandwidth = DefaultBandwidthMeter.Builder(this)
            .setInitialBitrateEstimate(6_000_000L)
            .build()
        bandwidthMeter = bandwidth
        val p = ExoPlayer.Builder(this, renderers)
            .setLoadControl(loadControl)
            .setBandwidthMeter(bandwidth)
            .build()
        p.setVideoSurfaceView(surface)
        // Behave like a proper media app on phones: pause other audio while playing,
        // and pause (not blast the speaker) when headphones are unplugged.
        p.setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
            true
        )
        p.setHandleAudioBecomingNoisy(true)
        // Keep Wi-Fi out of power-saving while a channel plays (some TV boxes slow it down during long playback).
        p.setWakeMode(C.WAKE_MODE_NETWORK)
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                progress.visibility =
                    if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                if (playbackState == Player.STATE_BUFFERING) {
                    if (bufferingSince == 0L) {
                        bufferingSince = now()
                        // A new loading pause: start the "is data still arriving?" clock from now.
                        lastBuffered = -1L
                        bufferProgressAt = now()
                    }
                } else {
                    bufferingSince = 0L
                }
                if (playbackState == Player.STATE_READY) {
                    hasPlayed = true
                    reconnects = 0
                    // Playing again after a pause: restart the frozen-picture clocks, otherwise the time spent
                    // loading would count as "frozen" and trigger a needless reconnect right after recovering.
                    lastPosition = -1L
                    frozenSince = now()
                    lastRendered = -1
                    renderedProgressAt = now()
                }
                // A live stream should never "end": treat it as a dropped connection.
                if (playbackState == Player.STATE_ENDED && current != null) scheduleReconnect()
            }

            override fun onTracksChanged(tracks: Tracks) {
                // Video the device can't decode (e.g. MPEG-2 from satellite feeds): say so instead of a black screen.
                val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                if (video.isNotEmpty() && video.none { g -> (0 until g.length).any { g.isTrackSupported(it) } }) {
                    val mime = video.first().getTrackFormat(0).sampleMimeType
                    hintShown = true
                    showInfo(channels[index].name + "\n" + getString(R.string.no_video, codecName(mime)), 12000)
                    return
                }
                // Tell the viewer once per channel when it has a choice of audio or subtitles.
                if (!hintShown && hasTrackChoices()) {
                    hintShown = true
                    showInfo(channels[index].name + "\n" + getString(R.string.tracks_hint), 5000)
                }
            }

            override fun onCues(cueGroup: CueGroup) {
                val text = cueGroup.cues.mapNotNull { it.text }.joinToString("\n")
                subtitles.text = text
                subtitles.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
            }

            override fun onRenderedFirstFrame() {
                shutter.visibility = View.GONE      // the new channel's picture is on screen
                lastRendered = -1
                renderedProgressAt = now()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    resizeSurface()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                onError(error)
            }
        })
        // Which decoders are really used — shown on the info screen (≡ / long-press).
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime, decoderName: String,
                initializedTimestampMs: Long, initializationDurationMs: Long
            ) { videoDecoderName = decoderName }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime, decoderName: String,
                initializedTimestampMs: Long, initializationDurationMs: Long
            ) { audioDecoderName = decoderName }
        })
        videoDecoderName = null
        audioDecoderName = null
        // Viewer's earlier audio / subtitle choices.
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(prefAudioLang)
            .setPreferredTextLanguage(prefTextLang)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitlesOff)
            .build()
        player = p
    }

    private fun releasePlayer() {
        player?.release()
        player = null
    }

    /**
     * A new, empty video surface. A surface that was drawn on by one decoder (e.g. the MPEG-2 software decoder)
     * can glitch or stay stuck when another decoder takes it over, so every channel gets a fresh one.
     */
    private fun freshSurface() {
        val old = surface
        val fresh = SurfaceView(this)
        fresh.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, android.view.Gravity.CENTER
        )
        frame.removeView(old)
        frame.addView(fresh, 0)
        surface = fresh
    }

    override fun onStop() {
        super.onStop()
        dialog?.dismiss()
        dialog = null
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(reconnectNow)
        handler.removeCallbacks(startChannel)
        releasePlayer()
    }

    // ---------------------------------------------------------------- playback

    private fun play() {
        handler.removeCallbacks(startChannel)
        handler.removeCallbacks(reconnectNow)
        val c = channels[index]
        setResult(RESULT_OK, Intent().putExtra(EXTRA_INDEX, index))
        releasePlayer()
        freshSurface()
        shutter.visibility = View.VISIBLE
        createPlayer()
        hideError()
        showInfo(c.name)
        hintShown = false
        clearSubtitles()
        aspect = 0f
        hasPlayed = false
        reconnects = 0
        videoFreezeFixes = 0
        lastError = null

        // Ways to open the channel, in order: as given → forced HLS (playlists without .m3u8) → the other extension.
        attempts = ArrayList()
        val url = c.url
        val lower = url.lowercase()
        val isDash = lower.contains(".mpd")
        attempts.add(Attempt(url, if (isDash) MimeTypes.APPLICATION_MPD else null))
        if (!lower.contains(".m3u8") && !isDash) attempts.add(Attempt(url, MimeTypes.APPLICATION_M3U8))
        when {
            lower.endsWith(".ts") -> attempts.add(Attempt(url.dropLast(3) + ".m3u8", null))
            lower.endsWith(".m3u8") -> attempts.add(Attempt(url.dropLast(5) + ".ts", null))
        }
        startNext()
    }

    private fun startNext() {
        val a = attempts.removeAt(0)
        current = a
        load(a)
    }

    private fun load(a: Attempt) {
        val p = player ?: return
        val c = channels[index]
        progress.visibility = View.VISIBLE
        bufferingSince = now()
        lastPosition = -1L
        frozenSince = now()
        lastBuffered = -1L
        bufferProgressAt = now()
        lastRendered = -1
        renderedProgressAt = now()

        val http = OkHttpDataSource.Factory(if (patient) patientClient else httpClient)
            .setUserAgent(c.userAgent ?: DEFAULT_UA)
        if (c.referer != null) http.setDefaultRequestProperties(mapOf("Referer" to c.referer))

        // Lenient MPEG-TS parsing for streams that lack clean access-unit markers.
        // (Starting on non-IDR keyframes is deliberately NOT enabled: it makes the first seconds blocky.)
        val extractors = DefaultExtractorsFactory()
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS)

        try {
            val item = MediaItem.Builder().setUri(a.url).setMimeType(a.mimeType)
                // Play live channels at exactly normal speed. (The player otherwise speeds up / slows down slightly
                // to stay near "live", which sounds and looks glitchy on many TV boxes.)
                .setLiveConfiguration(
                    MediaItem.LiveConfiguration.Builder().setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f).build()
                )
                .build()
            // Before a channel has played, fail fast so the next way of opening it is tried quickly;
            // once it has played, retry a few times to ride out a network blip.
            val retry = QuickRetryPolicy(if (hasPlayed) 3 else 1)
            val type = Util.inferContentTypeForUriAndMimeType(android.net.Uri.parse(a.url), a.mimeType)
            val source = if (type == C.CONTENT_TYPE_HLS) {
                HlsMediaSource.Factory(http)
                    // Read the first piece of the stream to find its tracks instead of trusting the playlist's
                    // CODECS list: many free channels list only the video codec, which otherwise means NO SOUND.
                    .setAllowChunklessPreparation(false)
                    // Default HLS stream reading (also shows closed captions the playlist forgot to declare).
                    // NOTE: don't force FLAG_DETECT_ACCESS_UNITS here — with interlaced H.264 (common on satellite
                    // restreams) it splits frames and the video freezes on Fire TV while the sound keeps playing.
                    .setExtractorFactory(DefaultHlsExtractorFactory())
                    .setLoadErrorHandlingPolicy(retry)
                    .createMediaSource(item)
            } else {
                DefaultMediaSourceFactory(http, extractors)
                    .setLoadErrorHandlingPolicy(retry)
                    .createMediaSource(item)
            }
            p.setMediaSource(source)
            p.prepare()
            p.playWhenReady = true
        } catch (e: Exception) {
            // A link the player can't even open (unknown format, bad address…): treat it as a failed attempt
            // and move on / show the error screen — never crash the app.
            handler.post {
                if (hasPlayed) scheduleReconnect() else tryNextOrFail(
                    PlaybackException(e.message, e, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)
                )
            }
        }
    }

    /**
     * Checks the player once a second and reconnects by itself when playback is stuck:
     * buffering for too long, or the picture frozen while the player claims to be playing.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            val p = player
            if (p == null) { handler.postDelayed(this, 1000); return }
            val t = now()
            if (p.playWhenReady && current != null) {
                when (p.playbackState) {
                    Player.STATE_BUFFERING -> {
                        if (hasPlayed) {
                            // Mid-play: reconnect only if NO new data has arrived for a while.
                            // Slow but moving data (e.g. a weak mobile network) just needs more time.
                            val buffered = p.bufferedPosition
                            if (buffered != lastBuffered) { lastBuffered = buffered; bufferProgressAt = t }
                            if (t - bufferProgressAt > STALL_RECONNECT_MS) {
                                bufferProgressAt = t
                                reconnect()
                            }
                        } else {
                            val limit = if (patient) PATIENT_START_LIMIT_MS else FIRST_START_LIMIT_MS
                            if (bufferingSince != 0L && t - bufferingSince > limit) {
                                bufferingSince = 0L
                                tryNextOrFail(null)
                            }
                        }
                    }
                    Player.STATE_READY -> {
                        if (p.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                            frozenSince = t      // the device is holding playback back — not a frozen stream
                            handler.postDelayed(this, 1000)
                            return
                        }
                        val pos = p.currentPosition
                        if (pos != lastPosition) {
                            lastPosition = pos
                            frozenSince = t
                        } else if (t - frozenSince > FROZEN_RECONNECT_MS) {
                            frozenSince = t
                            reconnect()
                            handler.postDelayed(this, 1000)
                            return
                        }
                        // Picture frozen while the sound plays on: the video decoder got stuck.
                        val counters = if (p.videoFormat != null) p.videoDecoderCounters else null
                        if (counters != null && p.isPlaying) {
                            counters.ensureUpdated()
                            val rendered = counters.renderedOutputBufferCount
                            if (rendered != lastRendered) {
                                lastRendered = rendered
                                renderedProgressAt = t
                            } else if (t - renderedProgressAt > VIDEO_FROZEN_MS) {
                                renderedProgressAt = t
                                if (videoFreezeFixes < MAX_VIDEO_FREEZE_FIXES) {
                                    videoFreezeFixes++
                                    reconnect()     // fresh player + fresh decoder
                                } else if (videoFreezeFixes == MAX_VIDEO_FREEZE_FIXES) {
                                    videoFreezeFixes++
                                    // Keeps freezing: the device can't keep up with this channel's video.
                                    showInfo(channels[index].name + "\n" + getString(R.string.video_struggling), 10000)
                                }
                            }
                        } else {
                            renderedProgressAt = t    // paused (e.g. a phone call) or no video: nothing to check
                        }
                    }
                }
            } else {
                // Paused (audio focus lost, headphones unplugged…): don't count the pause as a freeze.
                frozenSince = t
                renderedProgressAt = t
                bufferProgressAt = t
            }
            handler.postDelayed(this, 1000)
        }
    }

    private val reconnectNow = Runnable { reconnect() }

    private fun scheduleReconnect() {
        handler.removeCallbacks(reconnectNow)
        if (reconnects >= MAX_RECONNECTS) { giveUp(); return }
        // 1 s for the first few tries, then back off a little so a dead server isn't hammered.
        val delay = if (reconnects < 5) 1000L else 3000L
        handler.postDelayed(reconnectNow, delay)
    }

    /** Reloads the current stream from the live edge. */
    private fun reconnect() {
        val a = current ?: return
        if (reconnects >= MAX_RECONNECTS) { giveUp(); return }
        reconnects++
        showInfo(getString(R.string.player_reconnecting))
        releasePlayer()
        freshSurface()
        createPlayer()
        load(a)
    }

    /** The stream dropped and didn't come back after many tries: stop and show the error screen. */
    private fun giveUp() {
        handler.removeCallbacks(reconnectNow)
        current = null
        player?.stop()
        progress.visibility = View.GONE
        showError(lastError)
    }

    private fun onError(error: PlaybackException) {
        lastError = error
        // Fell behind the live window (e.g. after a long network pause): jump back to live.
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player?.seekToDefaultPosition()
            player?.prepare()
            return
        }
        // The channel was already playing: it's a network drop, keep reconnecting.
        if (hasPlayed) { scheduleReconnect(); return }
        tryNextOrFail(error)
    }

    /** Before the channel has ever played: try the next way of opening it, or show the error screen. */
    private fun tryNextOrFail(error: PlaybackException?) {
        if (attempts.isNotEmpty()) { startNext(); return }
        current = null
        player?.stop()
        progress.visibility = View.GONE
        showError(error)
    }

    /** Retries a failed network request after 1 s instead of the default growing delay. */
    private class QuickRetryPolicy(minRetries: Int) : DefaultLoadErrorHandlingPolicy(minRetries) {
        override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val d = super.getRetryDelayMsFor(info)
            return if (d == C.TIME_UNSET) d else 1000L
        }
    }

    // ---------------------------------------------------------------- error screen

    private fun showError(error: PlaybackException?) {
        var code = 0
        var timedOut = error == null
        var notFound = false
        var refused = false
        var cause: Throwable? = error?.cause
        while (cause != null) {
            if (cause is HttpDataSource.InvalidResponseCodeException) { code = cause.responseCode; break }
            if (cause is java.net.SocketTimeoutException) timedOut = true
            if (cause is java.net.UnknownHostException) notFound = true
            if (cause is java.net.ConnectException) refused = true
            cause = cause.cause
        }
        val e = error?.errorCode ?: 0
        val drm = e in 6000..6999   // PlaybackException.ERROR_CODE_DRM_*
        val (title, message) = when {
            drm -> R.string.err_drm_title to R.string.err_drm_msg
            code == 401 || code == 403 || code == 451 || code == 458 ->
                R.string.err_unavailable_title to R.string.err_unavailable_msg
            code == 404 || code == 410 ->
                R.string.err_offline_title to R.string.err_offline_msg
            code >= 500 ->
                R.string.err_server_title to R.string.err_server_msg
            notFound ->
                R.string.err_notfound_title to R.string.err_notfound_msg
            refused ->
                R.string.err_refused_title to R.string.err_refused_msg
            timedOut ||
                e == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                e == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ->
                R.string.err_network_title to R.string.err_network_msg
            e == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                e == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                e == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ->
                R.string.err_codec_title to R.string.err_codec_msg
            e == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                e == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                e == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
                e == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ->
                R.string.err_format_title to R.string.err_format_msg
            else -> R.string.err_unavailable_title to R.string.err_unavailable_msg
        }
        errorTitle.setText(title)
        errorMessage.setText(message)
        // Small technical hint underneath, useful when reporting a problem.
        errorDetail.text = when {
            code != 0 -> channels[index].name + " · HTTP " + code
            notFound -> channels[index].name + " · server not found"
            refused -> channels[index].name + " · connection refused"
            timedOut -> channels[index].name + " · no response from server" +
                (if (patient) " (waited 30 s)" else " — press Retry to wait longer")
            error != null -> channels[index].name + " · " +
                error.errorCodeName.removePrefix("ERROR_CODE_").lowercase().replace('_', ' ')
            else -> channels[index].name
        }
        info.visibility = View.GONE
        errorView.visibility = View.VISIBLE
        retryButton.requestFocus()
    }

    private fun hideError() {
        errorView.visibility = View.GONE
    }

    // ---------------------------------------------------------------- channel switching

    /**
     * Up/Down: the name changes instantly and the old stream stops at once, but the new channel only
     * starts loading once the remote has been still for a moment — so holding or tapping the button
     * quickly doesn't pile up connections.
     */
    private fun switchChannel(delta: Int) {
        if (channels.size < 2) return
        index = (index + delta + channels.size) % channels.size
        patient = false   // a new channel starts with the normal (quick) limits
        handler.removeCallbacks(startChannel)
        handler.removeCallbacks(reconnectNow)
        current = null
        releasePlayer()
        shutter.visibility = View.VISIBLE
        hideError()
        clearSubtitles()
        progress.visibility = View.VISIBLE
        setResult(RESULT_OK, Intent().putExtra(EXTRA_INDEX, index))
        showInfo(channels[index].name)
        handler.postDelayed(startChannel, SWITCH_DELAY_MS)
    }

    // ---------------------------------------------------------------- ui helpers

    private fun showInfo(text: String, durationMs: Long = 3000) {
        info.text = text
        info.visibility = View.VISIBLE
        handler.removeCallbacks(hideInfo)
        handler.postDelayed(hideInfo, durationMs)
    }

    // ---------------------------------------------------------------- audio & subtitles

    private class TrackOption(val label: String, val group: Tracks.Group, val index: Int, val selected: Boolean) {
        val format: Format get() = group.getTrackFormat(index)
    }

    /** OK on the remote / tap on the phone: audio & subtitle menu if the channel has choices, else the channel name. */
    private fun onOk() {
        if (hasTrackChoices()) openTracksMenu() else showInfo(channels[index].name)
    }

    private fun hasTrackChoices() =
        trackOptions(C.TRACK_TYPE_AUDIO).size > 1 || trackOptions(C.TRACK_TYPE_TEXT).isNotEmpty()

    private fun trackOptions(type: Int): List<TrackOption> {
        val p = player ?: return emptyList()
        val out = ArrayList<TrackOption>()
        for (g in p.currentTracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                out.add(TrackOption(trackLabel(g.getTrackFormat(i), out.size + 1, type), g, i, g.isTrackSelected(i)))
            }
        }
        // Same label twice (e.g. two "English" bitrates of one language) → number them so they can be told apart.
        val counts = out.groupingBy { it.label }.eachCount()
        val seen = HashMap<String, Int>()
        return out.map { o ->
            if ((counts[o.label] ?: 0) < 2) o
            else {
                val n = (seen[o.label] ?: 0) + 1
                seen[o.label] = n
                TrackOption(o.label + " (" + n + ")", o.group, o.index, o.selected)
            }
        }
    }

    private fun trackLabel(f: Format, n: Int, type: Int): String {
        val parts = ArrayList<String>()
        val lang = f.language
        if (lang != null && lang != "und" && lang != C.LANGUAGE_UNDETERMINED) {
            val name = Locale.forLanguageTag(lang).getDisplayLanguage(Locale.ENGLISH)
            parts.add(if (name.isNullOrBlank()) lang else name)
        }
        f.label?.let { l -> if (l.isNotBlank() && parts.none { it.equals(l, ignoreCase = true) }) parts.add(l) }
        if (type == C.TRACK_TYPE_AUDIO) {
            when (f.channelCount) {
                1 -> parts.add("Mono"); 2 -> parts.add("Stereo"); 6 -> parts.add("5.1"); 8 -> parts.add("7.1")
            }
        }
        if (type == C.TRACK_TYPE_TEXT && (f.sampleMimeType == MimeTypes.APPLICATION_CEA608 ||
                f.sampleMimeType == MimeTypes.APPLICATION_CEA708)) {
            parts.add("CC")
        }
        if (parts.isEmpty()) {
            return getString(if (type == C.TRACK_TYPE_AUDIO) R.string.tracks_audio_n else R.string.tracks_subtitle_n, n)
        }
        return parts.joinToString(" · ")
    }

    private fun subtitlesOn(): Boolean {
        val p = player ?: return false
        return !p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT) &&
            trackOptions(C.TRACK_TYPE_TEXT).any { it.selected }
    }

    private fun openTracksMenu() {
        val audio = trackOptions(C.TRACK_TYPE_AUDIO)
        val text = trackOptions(C.TRACK_TYPE_TEXT)
        val hasAudio = audio.size > 1
        val hasText = text.isNotEmpty()
        if (hasAudio && !hasText) { chooseAudio(audio); return }
        if (hasText && !hasAudio) { chooseSubtitles(text); return }

        val currentAudio = audio.firstOrNull { it.selected }?.label ?: "—"
        val currentText = if (subtitlesOn()) text.firstOrNull { it.selected }?.label ?: "—" else getString(R.string.tracks_off)
        val items = arrayOf(
            getString(R.string.tracks_audio) + "  ·  " + currentAudio,
            getString(R.string.tracks_subtitles) + "  ·  " + currentText
        )
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(channels[index].name)
            .setItems(items) { _, which ->
                if (which == 0) chooseAudio(trackOptions(C.TRACK_TYPE_AUDIO))
                else chooseSubtitles(trackOptions(C.TRACK_TYPE_TEXT))
            }
            .show()
    }

    private fun chooseAudio(options: List<TrackOption>) {
        if (options.isEmpty()) return
        val checked = options.indexOfFirst { it.selected }
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.tracks_audio)
            .setSingleChoiceItems(options.map { it.label }.toTypedArray(), checked) { d, which ->
                val o = options[which]
                val p = player
                if (p != null) {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setOverrideForType(TrackSelectionOverride(o.group.mediaTrackGroup, o.index))
                        // Remember the language so the next channels pick it too.
                        .setPreferredAudioLanguage(o.format.language)
                        .build()
                    prefAudioLang = o.format.language
                }
                d.dismiss()
            }
            .show()
    }

    private fun chooseSubtitles(options: List<TrackOption>) {
        val labels = arrayOf(getString(R.string.tracks_off)) + options.map { it.label }
        val checked = if (subtitlesOn()) options.indexOfFirst { it.selected } + 1 else 0
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.tracks_subtitles)
            .setSingleChoiceItems(labels, checked) { d, which ->
                val p = player
                if (p != null) {
                    val b = p.trackSelectionParameters.buildUpon()
                    if (which == 0) {
                        b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        subtitlesOff = true
                        clearSubtitles()
                    } else {
                        val o = options[which - 1]
                        b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(TrackSelectionOverride(o.group.mediaTrackGroup, o.index))
                            .setPreferredTextLanguage(o.format.language)
                        subtitlesOff = false
                        prefTextLang = o.format.language
                    }
                    p.trackSelectionParameters = b.build()
                }
                d.dismiss()
            }
            .show()
    }

    private fun codecName(mime: String?): String = when (mime) {
        MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
        MimeTypes.VIDEO_MPEG -> "MPEG-1"
        MimeTypes.VIDEO_H264 -> "H.264"
        MimeTypes.VIDEO_H265 -> "HEVC (H.265)"
        MimeTypes.VIDEO_VP9 -> "VP9"
        MimeTypes.VIDEO_AV1 -> "AV1"
        null -> "this"
        else -> mime.substringAfter('/').uppercase()
    }

    // ---------------------------------------------------------------- info screen (diagnostics)

    private val statsUpdater = object : Runnable {
        override fun run() {
            if (stats.visibility != View.VISIBLE) return
            stats.text = statsText()
            handler.postDelayed(this, 1000)
        }
    }

    private fun toggleStats() {
        if (stats.visibility == View.VISIBLE) {
            stats.visibility = View.GONE
            handler.removeCallbacks(statsUpdater)
        } else {
            stats.visibility = View.VISIBLE
            handler.removeCallbacks(statsUpdater)
            handler.post(statsUpdater)
        }
    }

    private fun statsText(): String {
        val p = player ?: return channels[index].name + "\n(starting…)"
        val sb = StringBuilder()
        sb.append(channels[index].name).append('\n')
        val v = p.videoFormat
        if (v != null) {
            sb.append("Video: ").append(codecName(v.sampleMimeType))
            if (v.width > 0) sb.append("  ").append(v.width).append('×').append(v.height)
            if (v.frameRate > 0) sb.append("  ").append(String.format(Locale.US, "%.0f fps", v.frameRate))
            if (v.bitrate > 0) sb.append("  ").append(String.format(Locale.US, "%.1f Mbps", v.bitrate / 1e6))
            sb.append('\n')
        } else sb.append("Video: none\n")
        val vd = videoDecoderName
        if (vd != null) {
            val software = vd.contains("ffmpeg", true) || vd.startsWith("c2.android", true) || vd.startsWith("OMX.google", true)
            sb.append("Decoder: ").append(vd).append(if (software) "  (software)" else "  (hardware)").append('\n')
        }
        val c = p.videoDecoderCounters
        if (c != null) {
            c.ensureUpdated()
            sb.append("Frames shown: ").append(c.renderedOutputBufferCount)
                .append("   dropped: ").append(c.droppedBufferCount)
                .append("   skipped: ").append(c.skippedOutputBufferCount).append('\n')
        }
        val a = p.audioFormat
        if (a != null) {
            sb.append("Audio: ").append(a.sampleMimeType?.substringAfter('/')?.uppercase() ?: "?")
            if (a.sampleRate > 0) sb.append("  ").append(a.sampleRate / 1000).append(" kHz")
            if (a.channelCount > 0) sb.append("  ").append(a.channelCount).append(" ch")
            audioDecoderName?.let { sb.append("  · ").append(it) }
            sb.append('\n')
        }
        val buffered = (p.bufferedPosition - p.currentPosition).coerceAtLeast(0) / 1000.0
        val state = when (p.playbackState) {
            Player.STATE_BUFFERING -> "loading"
            Player.STATE_READY -> if (p.isPlaying) "playing" else "paused"
            Player.STATE_ENDED -> "ended"
            else -> "idle"
        }
        sb.append(String.format(Locale.US, "Buffer: %.1f s   State: %s", buffered, state))
        bandwidthMeter?.let { sb.append(String.format(Locale.US, "   Net: %.1f Mbps", it.bitrateEstimate / 1e6)) }
        current?.let { sb.append('\n').append(if (Util.inferContentTypeForUriAndMimeType(android.net.Uri.parse(it.url), it.mimeType) == C.CONTENT_TYPE_HLS) "Stream: HLS" else "Stream: direct") }
        sb.append("\nVersion ").append(BuildConfig.VERSION_NAME)
        return sb.toString()
    }

    private fun clearSubtitles() {
        subtitles.text = ""
        subtitles.visibility = View.GONE
    }

    private fun resizeSurface() {
        if (aspect <= 0f || frame.width == 0 || frame.height == 0) return
        val w = frame.width
        val h = frame.height
        val lp = surface.layoutParams as FrameLayout.LayoutParams
        if (w.toFloat() / h > aspect) {
            lp.height = h
            lp.width = (h * aspect).toInt()
        } else {
            lp.width = w
            lp.height = (w / aspect).toInt()
        }
        if (lp.width != surface.width || lp.height != surface.height) surface.layoutParams = lp
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val errorShown = errorView.visibility == View.VISIBLE
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { switchChannel(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { switchChannel(1); return true }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> { toggleStats(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                // On the error screen OK presses the focused button.
                if (!errorShown) { onOk(); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN)
    }

    private fun now() = SystemClock.elapsedRealtime()

    override fun onDestroy() {
        handler.removeCallbacks(hideInfo)
        handler.removeCallbacks(statsUpdater)
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(reconnectNow)
        handler.removeCallbacks(startChannel)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_INDEX = "index"
        const val EXTRA_URL = "url"
        private const val MAX_RECONNECTS = 12            // ~25 s of reconnecting before showing the error screen
        private const val SWITCH_DELAY_MS = 350L        // wait this long after the last Up/Down press
        private const val STALL_RECONNECT_MS = 8000L    // no new data for this long mid-play → reconnect
        private const val VIDEO_FROZEN_MS = 6000L       // no new video frame for this long → reconnect
        private const val MAX_VIDEO_FREEZE_FIXES = 3    // per channel; after that just explain
        private const val FROZEN_RECONNECT_MS = 5000L   // picture not moving this long → reconnect
        private const val FIRST_START_LIMIT_MS = 12000L // channel never started → try next way / fail
        private const val PATIENT_START_LIMIT_MS = 30000L // same, after pressing Retry

        // Browser-like UA: some providers refuse unknown players.
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

        /** One shared client: keeps connections to the provider open between segments and channel switches. */
        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .retryOnConnectionFailure(true)
                .build()
        }

        /** Same connection pool, longer timeouts — used after pressing Retry on a slow server. */
        private val patientClient: OkHttpClient by lazy {
            httpClient.newBuilder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .build()
        }
    }
}

/**
 * Video: the device's own (hardware) decoders first. When the device can't decode a format — typically
 * MPEG-2 from satellite feeds — the bundled FFmpeg software decoder (MPEG-1/2 only) takes over.
 * Audio: device decoders first, then FFmpeg (AC-3, E-AC-3, DTS, MP2…).
 */
@UnstableApi
private class AudioOnlyFfmpegRenderersFactory(ctx: android.content.Context) : DefaultRenderersFactory(ctx) {
    override fun buildVideoRenderers(
        context: android.content.Context,
        extensionRendererMode: Int,
        mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: android.os.Handler,
        eventListener: androidx.media3.exoplayer.video.VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: java.util.ArrayList<androidx.media3.exoplayer.Renderer>,
    ) {
        super.buildVideoRenderers(
            context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
            eventHandler, eventListener, allowedVideoJoiningTimeMs, out
        )
        // Put exactly one FFmpeg video renderer at the very end, behind the hardware decoders.
        out.removeAll { it.javaClass.name.contains("FfmpegVideoRenderer") }
        try {
            out.add(
                androidx.media3.decoder.ffmpeg.ExperimentalFfmpegVideoRenderer(
                    allowedVideoJoiningTimeMs, eventHandler, eventListener, 50
                )
            )
        } catch (e: Throwable) {
            // Native library missing on this device: hardware decoders only.
        }
    }
}
