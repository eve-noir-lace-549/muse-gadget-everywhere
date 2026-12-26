package ai.muse.gadgeteverywhere

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/** Main-looper-owned playback and speech, with observable asynchronous jobs. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class NativeMedia(private val context: Context, private val emit: (String, JSONObject) -> Unit) {
    val player: ExoPlayer = ExoPlayer.Builder(context).build().apply {
        setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        setHandleAudioBecomingNoisy(true)
    }
    private val mediaSession = MediaSession.Builder(context, player).build()
    private var mediaJob = ""
    private var mediaError: String? = null
    private var streamFinal = true
    private var endedDispatched = false
    private var chunkWaitTimedOut = false
    private var tts: TextToSpeech? = null
    @Volatile private var speechReady = false
    @Volatile private var speechState = "initializing"
    @Volatile private var speechJob = ""
    private val main = Handler(Looper.getMainLooper())
    /** What to do once an engine that had to be started again is ready, or has failed. */
    @Volatile private var waiting: (() -> Unit)? = null
    private var silentChecks = 0
    /**
     * Hey Muse listens again once nothing is being said. This asks the engine and waits for no callback, so there is one way out
     * for all: a text that is done, failed, was stopped, refused or replaced by a newer one, and an engine that died without a word.
     * Twice in a row, because a text takes a moment to begin, and its sound one to die away.
     */
    private val speechWatch = object : Runnable {
        override fun run() {
            silentChecks = if (tts?.isSpeaking == true) 0 else silentChecks + 1
            if (silentChecks < 2) main.postDelayed(this, SPEECH_CHECK_MS) else WakeWord.resume(WakeWord.SPEECH)
        }
    }

    /** An engine that has just started can take a text and say for a while that it does not speak, so this is asked for again at the first sound. */
    private fun pauseWhileItSpeaks() {
        WakeWord.pause(WakeWord.SPEECH)
        silentChecks = 0
        main.removeCallbacks(speechWatch); main.postDelayed(speechWatch, SPEECH_CHECK_MS)
    }

    private val mediaResume = Runnable { WakeWord.resume(WakeWord.MEDIA) }
    private val chunkWaitTimeout = Runnable {
        if (!streamFinal && !chunkWaitTimedOut && player.playbackState == Player.STATE_ENDED) {
            chunkWaitTimedOut = true
            endedDispatched = true
            VoiceLoop.onChunkWaitTimeout(mediaJob)
            mediaChanged()
        }
    }

    /** Sound is meant to come out: it is asked to play, and is playing or about to. Paused, ended, idle and failed are not. */
    private fun sounding() = player.playWhenReady && (player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_READY)

    /** Waiting for a follow-up streamed chunk after an underrun; keep wake-word paused until chunk, finish, abort, or timeout. */
    private fun awaitingChunk() = !streamFinal && !chunkWaitTimedOut && mediaError == null && mediaJob.isNotEmpty() &&
        player.mediaItemCount > 0 && player.playbackState == Player.STATE_ENDED

    /**
     * Hey Muse listens again a second after the sound stops, and not while it plays. It reads the player and never a callback's
     * argument, so a callback and a command can come in either order, and the next item of a queue or a short loss of audio focus
     * (which stop and start the sound again at once) cannot leave it listening or paused for good.
     */
    private fun mediaChanged() {
        main.removeCallbacks(mediaResume)
        if (sounding() || awaitingChunk()) WakeWord.pause(WakeWord.MEDIA) else main.postDelayed(mediaResume, MEDIA_QUIET_MS)
    }

    private fun fireEndedOnce() {
        if (endedDispatched || mediaJob.isEmpty() || mediaError != null) return
        endedDispatched = true
        emit("media.ended", status())
        VoiceLoop.onMediaEnded(context, mediaJob, streamFinal = true)
    }

    init {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) {
                    if (streamFinal) {
                        main.removeCallbacks(chunkWaitTimeout)
                        fireEndedOnce()
                    } else {
                        chunkWaitTimedOut = false
                        main.removeCallbacks(chunkWaitTimeout)
                        main.postDelayed(chunkWaitTimeout, VoiceLoop.CHUNK_WAIT_TIMEOUT_MS)
                        VoiceLoop.onMediaEnded(context, mediaJob, streamFinal = false)
                    }
                }
                GadgetService.playbackActive(player.playWhenReady && state != Player.STATE_ENDED && state != Player.STATE_IDLE)
                mediaChanged()
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                GadgetService.playbackActive(isPlaying || player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
                mediaChanged()
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = mediaChanged()
            override fun onPlayerError(error: PlaybackException) {
                main.removeCallbacks(chunkWaitTimeout)
                mediaError = error.errorCodeName
                emit("media.error", JSONObject().put("job_id", mediaJob).put("error", mediaError))
                VoiceLoop.onMediaAborted(mediaJob)
                mediaChanged()
            }
        })
        startEngine()
    }

    /** Also again: Android drops an engine for good when it is updated or stopped by force. One that only crashed comes back by itself. */
    private fun startEngine() {
        try { tts?.shutdown() } catch (e: RuntimeException) { Log.w("NativeMedia", "speech engine: ${e.javaClass.simpleName}") }
        speechReady = false
        speechState = if (waiting != null) "queued" else "initializing"
        tts = speechEngine(context) { code ->   // can come before this returns
            speechReady = code == TextToSpeech.SUCCESS
            speechState = if (!speechReady) "unavailable" else if (waiting != null) "queued" else "ready"
            waiting?.let { next -> main.post { if (waiting === next) { waiting = null; next() } } }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {
                if (id != speechJob) return
                speechState = "speaking"; GadgetService.playbackActive(true, "speech")
                main.post { if (id == speechJob) pauseWhileItSpeaks() }
            }
            override fun onDone(id: String) {
                if (id == speechJob) { speechState = "completed"; GadgetService.playbackActive(false, "speech") }
                emit("speech.completed", JSONObject().put("job_id", id))
            }
            @Deprecated("Deprecated in Android")
            override fun onError(id: String) {
                if (id == speechJob) { speechState = "error"; GadgetService.playbackActive(false, "speech") }
                emit("speech.error", JSONObject().put("job_id", id))
            }
        })
    }

    fun play(params: JSONObject): JSONObject {
        val urls = mutableListOf(params.getString("url"))
        val queue = params.optJSONArray("queue") ?: JSONArray()
        require(queue.length() <= 50) { "queue limit is 50" }
        for (i in 0 until queue.length()) urls.add(queue.getString(i))
        val items = urls.mapIndexed { index, source ->
            val builder = MediaItem.Builder().setUri(DeviceBridge.resourceUri(context, source))
                .setMediaId(source)
            if (params.has("mime")) builder.setMimeType(params.getString("mime"))
            if (index == 0 && params.has("subtitle")) {
                val subtitle = params.getString("subtitle")
                val mime = if (subtitle.substringBefore('?').endsWith(".srt")) "application/x-subrip" else "text/vtt"
                builder.setSubtitleConfigurations(listOf(MediaItem.SubtitleConfiguration.Builder(
                    DeviceBridge.resourceUri(context, subtitle),
                ).setMimeType(mime).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()))
            }
            builder.build()
        }
        mediaJob = UUID.randomUUID().toString()
        mediaError = null
        streamFinal = params.optBoolean("final", true)
        endedDispatched = false
        chunkWaitTimedOut = false
        main.removeCallbacks(chunkWaitTimeout)
        startPlaying { player.setMediaItems(items); player.prepare() }
        VoiceLoop.onMediaPlay(context, mediaJob, streamFinal)
        return status().put("dispatch", "accepted")
    }

    fun enqueue(params: JSONObject): JSONObject {
        require(mediaJob.isNotEmpty() && player.mediaItemCount > 0) { "no active media job" }
        require(mediaError == null) { "media playback failed" }
        val requestedJob = params.optString("job_id", "")
        if (requestedJob.isNotEmpty()) require(requestedJob == mediaJob) { "media job mismatch" }
        val source = params.getString("url")
        val builder = MediaItem.Builder().setUri(DeviceBridge.resourceUri(context, source))
            .setMediaId(source)
        if (params.has("mime")) builder.setMimeType(params.getString("mime"))
        val item = builder.build()
        val isFinal = params.optBoolean("final", false)
        val wasEnded = player.playbackState == Player.STATE_ENDED
        val newIndex = player.mediaItemCount
        main.removeCallbacks(chunkWaitTimeout)
        chunkWaitTimedOut = false
        if (isFinal) streamFinal = true
        player.addMediaItem(item)
        if (wasEnded) {
            endedDispatched = false
            startPlaying { player.seekTo(newIndex, 0L); player.prepare() }
        }
        VoiceLoop.onMediaChunkEnqueued(context, mediaJob, streamFinal)
        return status().put("dispatch", "accepted")
    }

    private fun finishStream() {
        main.removeCallbacks(chunkWaitTimeout)
        streamFinal = true
        if (mediaJob.isEmpty() || mediaError != null) return
        if (player.playbackState == Player.STATE_ENDED) {
            fireEndedOnce()
            mediaChanged()
        } else {
            VoiceLoop.onMediaFinish(context, mediaJob)
        }
    }

    /**
     * Paused before the first sound. Whatever happens next, the pause is ended by what the player then is: failing in [prepare] or
     * play, or a play that changes nothing (an ended or failed item), would otherwise leave no callback to end it.
     */
    private fun startPlaying(prepare: () -> Unit) {
        main.removeCallbacks(mediaResume)
        WakeWord.pause(WakeWord.MEDIA)
        try { prepare(); player.play() } catch (e: Throwable) { mediaChanged(); throw e }
        mediaChanged()
    }

    fun control(params: JSONObject): JSONObject {
        when (params.getString("action")) {
            "pause" -> player.pause()
            "resume" -> { require(player.mediaItemCount > 0) { "no media loaded" }; startPlaying {} }
            "stop" -> {
                main.removeCallbacks(chunkWaitTimeout)
                streamFinal = true
                endedDispatched = false
                chunkWaitTimedOut = false
                VoiceLoop.onMediaAborted(mediaJob)
                player.stop()
                player.clearMediaItems()
                mediaChanged()
            }
            "finish" -> finishStream()
            "next" -> { require(player.hasNextMediaItem()) { "no next item" }; player.seekToNextMediaItem() }
            "previous" -> { require(player.hasPreviousMediaItem()) { "no previous item" }; player.seekToPreviousMediaItem() }
            "seek" -> {
                val seconds = params.getDouble("value")
                require(seconds.isFinite() && seconds >= 0 && seconds <= 604800) { "invalid seek position" }
                require(player.isCurrentMediaItemSeekable) { "current stream is not seekable" }
                player.seekTo((seconds * 1000).toLong())
            }
            "volume" -> {
                val value = params.getDouble("value")
                require(value.isFinite() && value in 0.0..1.0) { "volume must be 0..1" }
                player.volume = value.toFloat()
            }
            else -> error("unknown media action")
        }
        return status()
    }

    fun status(): JSONObject {
        val queueSize = player.mediaItemCount
        val index = player.currentMediaItemIndex
        val remaining = maxOf(0, queueSize - 1 - index)
        return JSONObject().put("job_id", mediaJob)
            .put("state", when {
                mediaError != null -> "error"
                player.playbackState == Player.STATE_BUFFERING -> "buffering"
                player.playbackState == Player.STATE_ENDED -> "ended"
                player.isPlaying -> "playing"
                player.playbackState == Player.STATE_READY -> "paused"
                else -> "idle"
            }).put("position_s", player.currentPosition / 1000.0)
            .put("duration_s", if (player.duration >= 0) player.duration / 1000.0 else JSONObject.NULL)
            .put("queue_size", queueSize).put("index", index)
            .put("remaining_items", remaining).put("stream_final", streamFinal)
            .put("volume", player.volume.toDouble()).put("error", mediaError ?: JSONObject.NULL)
    }

    fun speak(params: JSONObject): JSONObject {
        if (speechState == "unavailable") startEngine()   // for the next text, if this one comes too early
        require(speechReady) { "TTS engine unavailable or still initializing; install a voice in Android settings" }
        val text = params.getString("text")
        require(text.isNotBlank() && text.length <= TextToSpeech.getMaxSpeechInputLength()) { "speech text is empty or too long" }
        val locale = Locale.forLanguageTag(params.optString("language", Locale.getDefault().toLanguageTag()))
        val rate = params.optDouble("rate", 1.0)
        require(rate.isFinite() && rate in 0.5..2.0) { "rate must be 0.5..2.0" }
        val job = UUID.randomUUID().toString()
        if (hasLanguage(locale) || tts?.voices != null) { say(job, text, locale, rate); return speechStatus() }
        // Not even a list of voices: the engine is gone, not the language.
        speechJob = job
        waiting = {
            try {
                require(speechReady) { "TTS engine did not start" }
                say(job, text, locale, rate)
            } catch (e: IllegalArgumentException) {
                Log.w("NativeMedia", "after a new start of the speech engine: ${e.message}")
                speechState = if (speechReady) "error" else "unavailable"
                emit("speech.error", JSONObject().put("job_id", job))
            }
        }
        startEngine()
        return speechStatus()
    }

    private fun hasLanguage(locale: Locale) = (tts?.isLanguageAvailable(locale) ?: -1) >= TextToSpeech.LANG_AVAILABLE

    private fun say(job: String, text: String, locale: Locale, rate: Double) {
        require(hasLanguage(locale)) { "requested TTS language is unavailable" }
        tts?.language = locale
        tts?.setSpeechRate(rate.toFloat())
        speechJob = job
        speechState = "queued"
        pauseWhileItSpeaks()   // before the first sound
        require(tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, job) == TextToSpeech.SUCCESS) { "TTS rejected the utterance" }
    }

    fun speechStatus(): JSONObject = JSONObject().put("ready", speechReady).put("state", speechState)
        .put("job_id", speechJob).put("engine", tts?.defaultEngine ?: JSONObject.NULL)
        .put("language", tts?.voice?.locale?.toLanguageTag() ?: JSONObject.NULL)

    fun stopSpeech(): JSONObject {
        waiting = null
        tts?.stop()
        speechState = "stopped"
        GadgetService.playbackActive(false, "speech")
        return speechStatus()
    }

    fun close() {
        VoiceLoop.disarm()
        waiting = null
        speechJob = ""   // a first sound that comes now pauses nothing
        tts?.stop()
        tts?.shutdown()
        main.removeCallbacks(speechWatch)
        WakeWord.resume(WakeWord.SPEECH)
        mediaSession.release()
        player.release()
        main.removeCallbacks(chunkWaitTimeout)
        main.removeCallbacks(mediaResume)
        WakeWord.resume(WakeWord.MEDIA)
        GadgetService.playbackActive(false)
        GadgetService.playbackActive(false, "speech")
    }

    companion object {
        private const val SPEECH_CHECK_MS = 500L
        private const val MEDIA_QUIET_MS = 1000L
        /** The device's speech engine; tests swap in one that they control. */
        @Volatile internal var speechEngine: (Context, TextToSpeech.OnInitListener) -> TextToSpeech = { context, ready -> TextToSpeech(context, ready) }
    }
}
