package org.jellyfin.mobile.player.mpv

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import androidx.core.content.getSystemService
import dev.jdtech.mpv.MPVLib
import dev.jdtech.mpv.MPVLib.MpvEvent
import dev.jdtech.mpv.MPVLib.MpvFormat
import org.json.JSONArray
import org.json.JSONException
import timber.log.Timber
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Thin wrapper around libmpv ([MPVLib]).
 *
 * - Every libmpv call runs on a single background thread, so a busy mpv core never blocks the UI thread.
 * - Every libmpv callback is reposted to the main thread before reaching [Listener].
 */
class MpvController(context: Context) : MPVLib.EventObserver, MPVLib.LogObserver, SurfaceHolder.Callback {
    interface Listener {
        fun onFileLoaded() {}
        fun onPlaybackRestart() {}
        fun onEndFile(reason: Int, error: Int) {}
        fun onPositionChanged(seconds: Double) {}
        fun onDurationChanged(seconds: Double) {}
        fun onPauseChanged(paused: Boolean) {}
        fun onBufferingChanged(buffering: Boolean) {}
        fun onTracksChanged(tracks: List<MpvTrack>) {}
        fun onHwdecChanged(hwdec: String) {}
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mpv-calls")
    }
    private val mpv: MPVLib = MPVLib.create(appContext) ?: throw IllegalStateException("MPVLib.create failed")

    @Volatile
    private var released = false

    @Volatile
    private var pendingSubtitles: List<ExternalSubtitle> = emptyList()

    var listener: Listener? = null

    var hwdecMode: String = HWDEC_DEFAULT
        private set

    init {
        val configDir = File(appContext.filesDir, "mpv").apply { mkdirs() }
        val cacheDir = File(appContext.cacheDir, "mpv").apply { mkdirs() }

        with(mpv) {
            requestLogMessages("warn")
            setOptionString("config", "no")
            setOptionString("config-dir", configDir.path)
            setOptionString("gpu-shader-cache-dir", cacheDir.path)
            setOptionString("icc-cache-dir", cacheDir.path)
            setOptionString("profile", "fast")
            setOptionString("vo", VIDEO_OUTPUT)
            setOptionString("gpu-context", "android")
            setOptionString("opengl-es", "yes")
            setOptionString("hwdec", hwdecMode)
            setOptionString("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")
            setOptionString("ao", "audiotrack,opensles")
            setOptionString("audio-set-media-role", "yes")
            // mbedtls cannot read the Android CA store
            setOptionString("tls-verify", "no")
            setOptionString("cache", "yes")
            setOptionString("cache-pause-initial", "yes")
            setOptionString("demuxer-max-bytes", "64MiB")
            setOptionString("demuxer-max-back-bytes", "32MiB")
            setOptionString("sub-scale-with-window", "yes")
            setOptionString("sub-use-margins", "no")
            setOptionString("force-window", "no")
            setOptionString("keep-open", "always")
            setOptionString("save-position-on-quit", "no")
            setOptionString("ytdl", "no")
            setOptionString("input-default-bindings", "no")
            init()
        }

        mpv.addObserver(this)
        mpv.addLogObserver(this)
        mpv.observeProperty("time-pos", MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("duration", MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("pause", MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("paused-for-cache", MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("seeking", MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("track-list", MpvFormat.MPV_FORMAT_STRING)
        mpv.observeProperty("hwdec-current", MpvFormat.MPV_FORMAT_STRING)

        appContext.getSystemService<AudioManager>()?.generateAudioSessionId()?.let { sessionId ->
            mpv.setPropertyInt("audiotrack-session-id", sessionId)
        }
    }

    private fun call(block: MPVLib.() -> Unit) {
        if (released) return
        try {
            executor.execute {
                if (!released) {
                    try {
                        mpv.block()
                    } catch (e: IllegalStateException) {
                        Timber.w(e, "mpv call failed")
                    }
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            Timber.w(e, "mpv executor already shut down")
        }
    }

    /**
     * Load [url]. [headers] are sent with every HTTP request (stream and external subtitles).
     */
    fun load(url: String, startSeconds: Double, headers: List<String>, subtitles: List<ExternalSubtitle>, playWhenReady: Boolean) {
        pendingSubtitles = subtitles
        call {
            setOptionString("http-header-fields", headers.joinToString(","))
            setPropertyBoolean("pause", !playWhenReady)
            val options = buildList {
                if (startSeconds > 0) add("start=$startSeconds")
            }.joinToString(",")
            if (options.isEmpty()) {
                command(arrayOf("loadfile", url, "replace"))
            } else {
                // loadfile <url> <flags> <index> <options> (mpv >= 0.38)
                command(arrayOf("loadfile", url, "replace", "-1", options))
            }
        }
    }

    fun setPaused(paused: Boolean) = call { setPropertyBoolean("pause", paused) }

    fun togglePause() = call { command(arrayOf("cycle", "pause")) }

    fun seekTo(seconds: Double) = call { command(arrayOf("seek", seconds.toString(), "absolute")) }

    fun seekBy(seconds: Double) = call { command(arrayOf("seek", seconds.toString(), "relative")) }

    fun setSpeed(speed: Double) = call { setPropertyDouble("speed", speed) }

    fun selectAudio(id: Int?) = call { setPropertyString("aid", id?.toString() ?: "no") }

    fun selectSubtitle(id: Int?) = call { setPropertyString("sid", id?.toString() ?: "no") }

    fun setHwdec(mode: String) {
        hwdecMode = mode
        call { setPropertyString("hwdec", mode) }
    }

    /** Cycle between "fit", "crop to fill" and "stretch". */
    fun setVideoScale(mode: VideoScale) = call {
        when (mode) {
            VideoScale.FIT -> {
                setPropertyDouble("panscan", 0.0)
                setPropertyString("keepaspect", "yes")
            }
            VideoScale.CROP -> {
                setPropertyString("keepaspect", "yes")
                setPropertyDouble("panscan", 1.0)
            }
            VideoScale.STRETCH -> {
                setPropertyDouble("panscan", 0.0)
                setPropertyString("keepaspect", "no")
            }
        }
    }

    fun stop() = call { command(arrayOf("stop")) }

    /** Log decoding statistics (codec, hardware decoder, dropped frames) to logcat. */
    fun logStats() = call {
        Timber.tag("MpvStats").i(
            "codec=%s hwdec=%s size=%sx%s fps=%s vo-drops=%s decoder-drops=%s cache=%ss",
            getPropertyString("video-codec"),
            getPropertyString("hwdec-current"),
            getPropertyInt("width"),
            getPropertyInt("height"),
            getPropertyString("estimated-vf-fps"),
            getPropertyInt("frame-drop-count"),
            getPropertyInt("decoder-frame-drop-count"),
            getPropertyString("demuxer-cache-duration"),
        )
    }

    fun release() {
        if (released) return
        released = true
        mpv.removeObserver(this)
        mpv.removeLogObserver(this)
        listener = null
        executor.execute {
            try {
                mpv.destroy()
            } catch (e: IllegalStateException) {
                Timber.w(e, "mpv destroy failed")
            }
        }
        executor.shutdown()
    }

    // SurfaceHolder.Callback: these must run synchronously, mpv must have let go of the surface
    // before surfaceDestroyed returns.
    override fun surfaceCreated(holder: SurfaceHolder) {
        runBlockingOnMpvThread {
            attachSurface(holder.surface)
            setOptionString("force-window", "yes")
            setOptionString("vo", VIDEO_OUTPUT)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        call { setPropertyString("android-surface-size", "${width}x$height") }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        runBlockingOnMpvThread {
            setOptionString("vo", "null")
            setOptionString("force-window", "no")
            detachSurface()
        }
    }

    private fun runBlockingOnMpvThread(block: MPVLib.() -> Unit) {
        if (released) return
        val latch = CountDownLatch(1)
        call {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(SURFACE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            Timber.w("mpv did not handle the surface change in time")
        }
    }

    // MPVLib.EventObserver (called on the native event thread)
    override fun event(eventId: Int) {
        when (eventId) {
            MpvEvent.MPV_EVENT_FILE_LOADED -> {
                val subtitles = pendingSubtitles
                pendingSubtitles = emptyList()
                call {
                    for (subtitle in subtitles) {
                        // "auto" keeps the current track selection, it is applied by the view model
                        command(arrayOf("sub-add", subtitle.url, "auto", subtitle.title, subtitle.language))
                    }
                }
                mainHandler.post { listener?.onFileLoaded() }
            }
            MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> mainHandler.post { listener?.onPlaybackRestart() }
        }
    }

    override fun eventEndFile(reason: Int, error: Int) {
        mainHandler.post { listener?.onEndFile(reason, error) }
    }

    override fun eventProperty(property: String, value: Double) {
        mainHandler.post {
            when (property) {
                "time-pos" -> listener?.onPositionChanged(value)
                "duration" -> listener?.onDurationChanged(value)
            }
        }
    }

    override fun eventProperty(property: String, value: Boolean) {
        mainHandler.post {
            when (property) {
                "pause" -> listener?.onPauseChanged(value)
                "paused-for-cache", "seeking" -> listener?.onBufferingChanged(value)
            }
        }
    }

    override fun eventProperty(property: String, value: String) {
        when (property) {
            "track-list" -> {
                val tracks = parseTracks(value)
                mainHandler.post { listener?.onTracksChanged(tracks) }
            }
            "hwdec-current" -> mainHandler.post { listener?.onHwdecChanged(value) }
        }
    }

    override fun logMessage(prefix: String, level: Int, text: String) {
        Timber.tag("mpv").i("[%s] %s", prefix, text.trimEnd())
    }

    private fun parseTracks(json: String): List<MpvTrack> = try {
        val array = JSONArray(json)
        (0 until array.length()).map { i ->
            val track = array.getJSONObject(i)
            MpvTrack(
                id = track.getInt("id"),
                type = track.getString("type"),
                title = track.optString("title").takeIf { it.isNotEmpty() },
                language = track.optString("lang").takeIf { it.isNotEmpty() },
                codec = track.optString("codec").takeIf { it.isNotEmpty() },
                isExternal = track.optBoolean("external"),
                ffIndex = if (track.has("ff-index")) track.getInt("ff-index") else null,
                isSelected = track.optBoolean("selected"),
                isDefault = track.optBoolean("default"),
                channels = track.optInt("demux-channel-count").takeIf { it > 0 },
            )
        }
    } catch (e: JSONException) {
        Timber.e(e, "Failed to parse mpv track list")
        emptyList()
    }

    enum class VideoScale { FIT, CROP, STRETCH }

    companion object {
        const val HWDEC_DEFAULT = "mediacodec"
        const val HWDEC_COPY = "mediacodec-copy"
        const val HWDEC_SOFTWARE = "no"
        private const val VIDEO_OUTPUT = "gpu"
        private const val SURFACE_TIMEOUT_MS = 2000L
    }
}

data class ExternalSubtitle(
    val url: String,
    val title: String,
    val language: String,
)

data class MpvTrack(
    val id: Int,
    val type: String,
    val title: String?,
    val language: String?,
    val codec: String?,
    val isExternal: Boolean,
    val ffIndex: Int?,
    val isSelected: Boolean,
    val isDefault: Boolean,
    val channels: Int?,
) {
    fun displayName(): String = buildString {
        append(title ?: language ?: "#$id")
        if (title != null && language != null) append(" [").append(language).append(']')
        if (codec != null) append(" (").append(codec).append(')')
        if (channels != null) append(' ').append(channels).append("ch")
    }
}
