package com.kevintv.firetv

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Native video playback (ExoPlayer) drawn behind the transparent web page. The page keeps its own
 * player controls; it drives this through the JS bridge and gets state back via window.__nv(event, state).
 * Streams go straight from the provider to the player, so MKV / AVI / TS all play without conversion.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerController(private val act: MainActivity, private val view: PlayerView) : Player.Listener {
    private class Session(val kind: String, val id: String, val ext: String, val live: Boolean) {
        var hls = false          // live only: fall back from the .ts stream to the .m3u8 one
        var attempts = 0
        var lastErrorAt = 0L
        var started = false
        var failed = false
    }

    private val h = Handler(Looper.getMainLooper())
    private var exo: ExoPlayer? = null
    private var sess: Session? = null
    private val tick = object : Runnable {
        override fun run() {
            if (sess != null) { push("timeupdate"); h.postDelayed(this, 500) }
        }
    }

    private fun player(): ExoPlayer {
        exo?.let { return it }
        val renderers = DefaultRenderersFactory(act)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)   // device decoders first, ffmpeg as fallback
            .setEnableDecoderFallback(true)
        val http = DefaultHttpDataSource.Factory().setUserAgent(Config.UA).setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10000).setReadTimeoutMs(15000)
        val extractors = DefaultExtractorsFactory()
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS)
            .setConstantBitrateSeekingEnabled(true)
        val sources = DefaultMediaSourceFactory(DefaultDataSource.Factory(act, http), extractors)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(2))
        // How much video is kept ahead of what's on screen. The stick has 1 GB of RAM shared with the page, so its
        // buffer stays modest; a Fire TV with more memory holds a lot more, which is what rides out a slow patch in
        // a high-bitrate movie. After a stall, playback waits for a few seconds of video instead of stuttering.
        val am = act.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val roomy = !am.isLowRamDevice && mem.totalMem >= 1400L * 1024 * 1024
        val bufferMb = if (roomy) (am.largeMemoryClass / 3).coerceIn(40, 128) else 40
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(if (roomy) 30_000 else 15_000, if (roomy) 120_000 else 40_000, 2_500, 6_000)
            .setTargetBufferBytes(bufferMb * 1024 * 1024).setPrioritizeTimeOverSizeThresholds(false).build()
        val tracks = DefaultTrackSelector(act)
        tracks.parameters = tracks.buildUponParameters().setPreferredAudioLanguage("en").build()
        val p = ExoPlayer.Builder(act, renderers).setMediaSourceFactory(sources).setLoadControl(load)
            .setTrackSelector(tracks).build()
        p.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        p.addListener(this)
        view.player = p
        exo = p
        return p
    }

    // ---------------------------------------------------------------- commands from the page (main thread)
    fun play(json: String) {
        val o = JSONObject(json)
        val s = Session(o.getString("kind"), o.getString("id"), o.optString("ext", "mp4"), o.optBoolean("live"))
        sess = s
        // Subtitle preference from the page: "off" (what the page sends until a language is picked with CC), or a language code.
        val subs = if (o.isNull("subs")) null else o.optString("subs")
        player().let { p ->
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subs == "off")
                .setPreferredTextLanguage(if (subs == null || subs == "off") null else subs)
                .build()
        }
        view.visibility = View.VISIBLE
        load(s, o.optDouble("at", 0.0))
        h.removeCallbacks(tick)
        h.postDelayed(tick, 500)
    }

    private fun load(s: Session, atSec: Double) {
        val url = Config.streamUrl(s.kind, s.id, if (s.hls) "m3u8" else s.ext)
        if (url == null) { fail(s, "setup", "no login"); return }
        val item = MediaItem.Builder().setUri(url).apply { if (s.hls) setMimeType(MimeTypes.APPLICATION_M3U8) }.build()
        val p = player()
        p.setMediaItem(item, if (!s.live && atSec > 0) (atSec * 1000).toLong() else C.TIME_UNSET)
        p.playWhenReady = true
        p.prepare()
    }

    fun stop() {
        sess = null
        h.removeCallbacks(tick)
        h.removeCallbacksAndMessages(RETRY)
        exo?.let { it.stop(); it.clearMediaItems() }
        view.visibility = View.GONE
        keepScreenOn(false)
    }

    fun pause() { exo?.pause() }
    fun resume() { if (sess != null) exo?.play() }
    fun seek(sec: Double) { if (sess?.live == false) exo?.seekTo((sec * 1000).toLong()) }
    /** "off", or "<group>:<track>" as listed to the page by pushTracks(). */
    fun subtitle(id: String) {
        val p = exo ?: return
        val b = p.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (id == "off") b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        else {
            val gi = id.substringBefore(':').toIntOrNull() ?: return
            val ti = id.substringAfter(':').toIntOrNull() ?: return
            val g = p.currentTracks.groups.getOrNull(gi) ?: return
            if (g.type != C.TRACK_TYPE_TEXT || ti >= g.length) return
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, ti))
        }
        p.trackSelectionParameters = b.build()
    }

    /** Tells the page which subtitle tracks this video has and which one is showing. */
    private fun pushTracks(tracks: Tracks) {
        val subs = JSONArray()
        val seen = HashMap<String, Int>()
        tracks.groups.forEachIndexed { gi, g ->
            if (g.type != C.TRACK_TYPE_TEXT) return@forEachIndexed
            for (ti in 0 until g.length) {
                if (!g.isTrackSupported(ti)) continue
                val f = g.getTrackFormat(ti)
                val lang = f.language?.takeIf { it != "und" }
                val name = lang?.let { Locale.forLanguageTag(it).displayLanguage.takeIf { n -> n.isNotBlank() && n != it } }
                var label = listOfNotNull(name, f.label?.takeIf { it.isNotBlank() && !it.equals(name, true) }).joinToString(" · ")
                    .ifEmpty { lang ?: "Subtitles" }
                val n = (seen[label] ?: 0) + 1
                seen[label] = n
                if (n > 1) label = "$label ($n)"
                subs.put(JSONObject().put("id", "$gi:$ti").put("label", label).put("lang", lang ?: JSONObject.NULL)
                    .put("on", g.isTrackSelected(ti)))
            }
        }
        push("tracks", JSONObject().put("subs", subs))
    }

    fun volume(v: Double) { exo?.volume = v.toFloat().coerceIn(0f, 1f) }
    fun release() { stop(); exo?.release(); exo = null }

    // ---------------------------------------------------------------- state back to the page
    private fun push(event: String, extra: JSONObject? = null) {
        val p = exo ?: return
        val o = extra ?: JSONObject()
        val dur = p.duration
        o.put("t", p.currentPosition / 1000.0)
        o.put("d", if (dur == C.TIME_UNSET || sess?.live == true) -1.0 else dur / 1000.0)
        o.put("b", p.bufferedPosition / 1000.0)
        o.put("paused", !p.playWhenReady)
        o.put("ready", when (p.playbackState) {
            Player.STATE_READY -> 4
            Player.STATE_BUFFERING -> if (sess?.started == true) 2 else 1
            else -> 0
        })
        o.put("w", p.videoSize.width)
        act.js("window.__nv&&__nv('$event',$o)")
    }

    /** [lingerMs]: when turning it off, hold the screen on that much longer first (a paused video). */
    private fun keepScreenOn(on: Boolean, lingerMs: Long = 0) {
        h.removeCallbacks(screenOff)
        if (on || lingerMs > 0) act.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!on && lingerMs > 0) h.postDelayed(screenOff, lingerMs)
    }
    private val screenOff = Runnable { act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

    private fun fail(s: Session, kind: String, detail: String) {
        if (s.failed) return
        s.failed = true
        Log.w("KevinTV", "Playback failed ($kind): ${Config.redact(detail)}")
        exo?.stop()
        keepScreenOn(false)
        push("error", JSONObject().put("err", kind).put("detail", Config.redact(detail)))
    }

    override fun onPlaybackStateChanged(state: Int) {
        val s = sess ?: return
        when (state) {
            Player.STATE_BUFFERING -> push("waiting")
            Player.STATE_READY -> if (!s.started) { s.started = true; push("loadedmetadata") }
            Player.STATE_ENDED -> if (s.live) retry(s, "stream ended") else push("ended")
            else -> {}
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        // Paused (or stalled) with something still open: the TV stays awake for 10 minutes before its usual
        // screensaver / sleep timer is allowed to take over.
        val open = sess?.failed == false
        keepScreenOn(isPlaying, if (open) PAUSE_AWAKE_MS else 0)
        if (isPlaying && sess != null) push("playing")
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (sess != null) push(if (playWhenReady) "play" else "pause")
    }

    override fun onTracksChanged(tracks: Tracks) {
        val s = sess ?: return
        pushTracks(tracks)
        val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (video.isNotEmpty() && video.none { it.isSelected }) {
            val fmt = video.first().getTrackFormat(0)
            fail(s, "format", "video ${fmt.sampleMimeType} ${fmt.width}x${fmt.height} not supported by this device")
        } else if (audio.isNotEmpty() && audio.none { it.isSelected }) {
            act.js("window.__tv&&__tv.toast('This video\\'s sound format is not supported on this device.')")
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        val s = sess ?: return
        val detail = "${error.errorCodeName} ${error.cause?.javaClass?.simpleName ?: ""} ${error.cause?.message ?: ""}"
        val network = error.errorCode in 2000..2999
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            exo?.let { it.seekToDefaultPosition(); it.prepare() }
            return
        }
        // Live: retry, switching between the .ts and .m3u8 forms of the channel. Movies/episodes: a dropped
        // connection (e.g. after a long pause) is resumed where it was; a format problem is reported right away.
        if (s.live || network) retry(s, detail, if (network) "network" else "format")
        else fail(s, "format", detail)
    }

    private fun retry(s: Session, detail: String, kind: String = "network") {
        val now = System.currentTimeMillis()
        if (now - s.lastErrorAt > 60_000) s.attempts = 0
        s.lastErrorAt = now
        if (s.attempts >= 2) { fail(s, kind, detail); return }
        s.attempts++
        Log.i("KevinTV", "Retrying playback (${s.attempts}): ${Config.redact(detail)}")
        if (s.live) s.hls = !s.hls
        val at = (exo?.currentPosition ?: 0) / 1000.0
        h.postAtTime({ if (sess === s && !s.failed) load(s, at) }, RETRY, android.os.SystemClock.uptimeMillis() + 1200)
    }

    private companion object { val RETRY = Any(); const val PAUSE_AWAKE_MS = 10 * 60_000L }
}
