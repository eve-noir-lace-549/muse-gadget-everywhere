package ai.muse.gadgeteverywhere

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

/**
 * Pure state machine for the hands-free voice loop:
 * auto-sent voice transcript -> wait for next media.play -> wait for reply playback (and any streamed chunks) to end -> reopen listening.
 */
internal class VoiceLoopMachine {
    enum class State { IDLE, WAITING_FOR_MEDIA, PLAYING_REPLY, WAITING_FOR_CHUNK, REOPENING }

    var state: State = State.IDLE
        private set
    private var sendToken: Long = 0L
    private var activeSendToken: Long = 0L
    private var activeJobId: String? = null
    private var streamFinal: Boolean = true

    /** Arms the loop for an auto-sent voice transcript. Returns a token for [onSendFinished]. */
    fun arm(): Long {
        val token = ++sendToken
        activeSendToken = token
        activeJobId = null
        streamFinal = true
        state = State.WAITING_FOR_MEDIA
        return token
    }

    /**
     * Called when [ChatClient.send] completes for [token].
     * If sending failed and no reply media has started yet, disarm so later unrelated playback won't reopen listening.
     */
    fun onSendFinished(token: Long, ok: Boolean) {
        if (!ok && state == State.WAITING_FOR_MEDIA && activeSendToken == token) {
            disarm()
        }
    }

    /**
     * Called when `media.play` begins a playback job.
     * Returns true if the loop now tracks [jobId] (and any pending timers should be cancelled).
     */
    fun onMediaPlay(jobId: String, enabled: Boolean, streamFinal: Boolean = true): Boolean {
        if (!enabled) {
            disarm()
            return false
        }
        return when (state) {
            State.WAITING_FOR_MEDIA, State.PLAYING_REPLY, State.WAITING_FOR_CHUNK, State.REOPENING -> {
                activeJobId = jobId
                this.streamFinal = streamFinal
                state = State.PLAYING_REPLY
                true
            }
            State.IDLE -> false
        }
    }

    /**
     * Called when `media.enqueue` appends a chunk to [jobId] (either while playing or resuming after an underrun).
     * Returns true if [jobId] is tracked (and any pending chunk-wait timeout should be cancelled).
     */
    fun onMediaChunkEnqueued(jobId: String, enabled: Boolean, streamFinal: Boolean): Boolean {
        if (!enabled) {
            disarm()
            return false
        }
        if (activeJobId != jobId) return false
        return when (state) {
            State.PLAYING_REPLY, State.WAITING_FOR_CHUNK -> {
                if (streamFinal) this.streamFinal = true
                state = State.PLAYING_REPLY
                true
            }
            else -> false
        }
    }

    /**
     * Called when playback reaches the end of [jobId] (or when a stream waiting at STATE_ENDED is finalized).
     * Returns true if the loop should schedule reopening the listening screen.
     */
    fun onMediaEnded(jobId: String, enabled: Boolean, streamFinal: Boolean = this.streamFinal): Boolean {
        if (!enabled) {
            disarm()
            return false
        }
        if (activeJobId != jobId) return false
        return when (state) {
            State.PLAYING_REPLY -> {
                if (streamFinal) {
                    activeJobId = null
                    this.streamFinal = true
                    state = State.REOPENING
                    true
                } else {
                    this.streamFinal = false
                    state = State.WAITING_FOR_CHUNK
                    false
                }
            }
            State.WAITING_FOR_CHUNK -> {
                if (streamFinal) {
                    activeJobId = null
                    this.streamFinal = true
                    state = State.REOPENING
                    true
                } else {
                    false
                }
            }
            else -> false
        }
    }

    /**
     * Called when `media.control(action="finish")` marks [jobId] final.
     * Returns true if playback was already waiting at STATE_ENDED and reopening should be scheduled now.
     */
    fun onMediaFinish(jobId: String, enabled: Boolean): Boolean {
        if (!enabled) {
            disarm()
            return false
        }
        if (activeJobId != jobId) return false
        return when (state) {
            State.PLAYING_REPLY -> {
                streamFinal = true
                false
            }
            State.WAITING_FOR_CHUNK -> {
                activeJobId = null
                streamFinal = true
                state = State.REOPENING
                true
            }
            else -> false
        }
    }

    /** Called when waiting for the next streaming chunk times out; returns to IDLE without reopening the mic. */
    fun onChunkWaitTimeout(jobId: String): Boolean {
        if (state == State.WAITING_FOR_CHUNK && activeJobId == jobId) {
            disarm()
            return true
        }
        return false
    }

    fun isWaitingForChunk(jobId: String): Boolean = state == State.WAITING_FOR_CHUNK && activeJobId == jobId

    /** Called when playback stops or fails for [jobId] before finishing naturally. */
    fun onMediaAborted(jobId: String): Boolean {
        if ((state == State.PLAYING_REPLY || state == State.WAITING_FOR_CHUNK) && activeJobId == jobId) {
            disarm()
            return true
        }
        return false
    }

    /** Called when the scheduled reopen is about to execute. Returns true only if still in REOPENING and [enabled]. */
    fun consumeReopen(enabled: Boolean): Boolean {
        val shouldReopen = enabled && state == State.REOPENING
        disarm()
        return shouldReopen
    }

    fun disarm() {
        state = State.IDLE
        activeJobId = null
        streamFinal = true
    }
}

/** Coordinates auto-sending transcripts and reopening [VoiceActivity] after reply audio played via `media.play` ends. */
object VoiceLoop {
    const val SETTING = "voice_auto_send"
    private const val REOPEN_DELAY_MS = 300L
    internal const val CHUNK_WAIT_TIMEOUT_MS = 20_000L

    private val lock = Any()
    private val machine = VoiceLoopMachine()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var pendingReopen: Runnable? = null
    private var pendingChunkTimeout: Runnable? = null

    fun enabled(context: Context): Boolean = try {
        AppSettings.read(context).optBoolean(SETTING, false)
    } catch (_: Exception) {
        false
    }

    fun setEnabled(context: Context, on: Boolean) {
        AppSettings.write(context, AppSettings.read(context).put(SETTING, on))
        if (!on) disarm()
    }

    fun arm(): Long = synchronized(lock) {
        cancelTimersLocked()
        machine.arm()
    }

    fun onSendFinished(token: Long, ok: Boolean) = synchronized(lock) {
        machine.onSendFinished(token, ok)
    }

    fun onMediaPlay(context: Context, jobId: String, streamFinal: Boolean = true) {
        val on = enabled(context)
        synchronized(lock) {
            if (machine.onMediaPlay(jobId, on, streamFinal) || !on) cancelTimersLocked()
        }
    }

    fun onMediaChunkEnqueued(context: Context, jobId: String, streamFinal: Boolean) {
        val on = enabled(context)
        synchronized(lock) {
            if (machine.onMediaChunkEnqueued(jobId, on, streamFinal)) cancelChunkTimeoutLocked()
            else if (!on) cancelTimersLocked()
        }
    }

    fun onMediaEnded(context: Context, jobId: String, streamFinal: Boolean = true) {
        val app = context.applicationContext
        val on = enabled(app)
        var reopenRunnable: Runnable? = null
        var timeoutRunnable: Runnable? = null
        synchronized(lock) {
            val wasWaiting = machine.isWaitingForChunk(jobId)
            if (machine.onMediaEnded(jobId, on, streamFinal)) {
                cancelTimersLocked()
                reopenRunnable = createReopenRunnableLocked(app)
            } else if (!wasWaiting && machine.isWaitingForChunk(jobId)) {
                cancelChunkTimeoutLocked()
                timeoutRunnable = createChunkTimeoutRunnableLocked(jobId)
            } else if (!on) {
                cancelTimersLocked()
            }
        }
        reopenRunnable?.let { main.postDelayed(it, REOPEN_DELAY_MS) }
        timeoutRunnable?.let { main.postDelayed(it, CHUNK_WAIT_TIMEOUT_MS) }
    }

    fun onMediaFinish(context: Context, jobId: String) {
        val app = context.applicationContext
        val on = enabled(app)
        val reopenRunnable = synchronized(lock) {
            if (machine.onMediaFinish(jobId, on)) {
                cancelTimersLocked()
                createReopenRunnableLocked(app)
            } else {
                if (!on) cancelTimersLocked()
                null
            }
        }
        reopenRunnable?.let { main.postDelayed(it, REOPEN_DELAY_MS) }
    }

    fun onChunkWaitTimeout(jobId: String) = synchronized(lock) {
        if (machine.onChunkWaitTimeout(jobId)) cancelChunkTimeoutLocked()
    }

    fun onMediaAborted(jobId: String) = synchronized(lock) {
        if (machine.onMediaAborted(jobId)) cancelChunkTimeoutLocked()
    }

    fun disarm() = synchronized(lock) {
        cancelTimersLocked()
        machine.disarm()
    }

    private fun createReopenRunnableLocked(app: Context): Runnable = object : Runnable {
        override fun run() {
            val stillOn = enabled(app)
            val shouldReopen = synchronized(lock) {
                if (pendingReopen !== this) return@synchronized false
                pendingReopen = null
                machine.consumeReopen(stillOn)
            }
            if (shouldReopen) reopenListening(app)
        }
    }.also { pendingReopen = it }

    private fun createChunkTimeoutRunnableLocked(jobId: String): Runnable = object : Runnable {
        override fun run() {
            synchronized(lock) {
                if (pendingChunkTimeout !== this) return
                pendingChunkTimeout = null
                machine.onChunkWaitTimeout(jobId)
            }
        }
    }.also { pendingChunkTimeout = it }

    private fun cancelTimersLocked() {
        cancelReopenLocked()
        cancelChunkTimeoutLocked()
    }

    private fun cancelReopenLocked() {
        pendingReopen?.let { main.removeCallbacks(it) }
        pendingReopen = null
    }

    private fun cancelChunkTimeoutLocked() {
        pendingChunkTimeout?.let { main.removeCallbacks(it) }
        pendingChunkTimeout = null
    }

    private fun reopenListening(app: Context) {
        val bridge = DeviceBridge.current ?: return
        if (Ringer.ringing.isNotEmpty() || IncomingCall.ringing != null || CallSession.isActive()) return
        if (!bridge.canPresent()) return
        if (!Hardware.micAvailable(app) || !Hardware.recognizerAvailable(app)) return
        val intent = Intent(app, VoiceActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(VoiceActivity.EXTRA_AUTO_LISTEN, true)
        try {
            app.startActivity(intent)
        } catch (_: RuntimeException) {
            return
        }
        val screen = bridge.museScreen.get()
        if (screen is DisplayActivity && bridge.screen.optString("mode") == "media") {
            screen.closeMuseScreen()
        }
    }
}
