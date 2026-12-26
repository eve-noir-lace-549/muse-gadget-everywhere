package ai.muse.gadgeteverywhere

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

/**
 * Pure state machine for the phase-1 hands-free voice loop:
 * auto-sent voice transcript -> wait for next media.play -> wait for that playback to end -> reopen listening.
 */
internal class VoiceLoopMachine {
    enum class State { IDLE, WAITING_FOR_MEDIA, PLAYING_REPLY, REOPENING }

    var state: State = State.IDLE
        private set
    private var sendToken: Long = 0L
    private var activeSendToken: Long = 0L
    private var activeJobId: String? = null

    /** Arms the loop for an auto-sent voice transcript. Returns a token for [onSendFinished]. */
    fun arm(): Long {
        val token = ++sendToken
        activeSendToken = token
        activeJobId = null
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
     * Returns true if the loop now tracks [jobId] (and any pending reopen should be cancelled).
     */
    fun onMediaPlay(jobId: String, enabled: Boolean): Boolean {
        if (!enabled) {
            disarm()
            return false
        }
        return when (state) {
            State.WAITING_FOR_MEDIA, State.PLAYING_REPLY, State.REOPENING -> {
                activeJobId = jobId
                state = State.PLAYING_REPLY
                true
            }
            State.IDLE -> false
        }
    }

    /**
     * Called when playback reaches the end of [jobId].
     * Returns true if the loop should schedule reopening the listening screen.
     */
    fun onMediaEnded(jobId: String, enabled: Boolean): Boolean {
        if (!enabled) {
            disarm()
            return false
        }
        if (state == State.PLAYING_REPLY && activeJobId == jobId) {
            activeJobId = null
            state = State.REOPENING
            return true
        }
        return false
    }

    /** Called when playback stops or fails for [jobId] before finishing naturally. */
    fun onMediaAborted(jobId: String) {
        if (state == State.PLAYING_REPLY && activeJobId == jobId) {
            disarm()
        }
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
    }
}

/** Coordinates auto-sending transcripts and reopening [VoiceActivity] after reply audio played via `media.play` ends. */
object VoiceLoop {
    const val SETTING = "voice_auto_send"
    private const val REOPEN_DELAY_MS = 300L

    private val lock = Any()
    private val machine = VoiceLoopMachine()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var pendingReopen: Runnable? = null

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
        cancelReopenLocked()
        machine.arm()
    }

    fun onSendFinished(token: Long, ok: Boolean) = synchronized(lock) {
        machine.onSendFinished(token, ok)
    }

    fun onMediaPlay(context: Context, jobId: String) {
        val on = enabled(context)
        synchronized(lock) {
            if (machine.onMediaPlay(jobId, on)) cancelReopenLocked()
        }
    }

    fun onMediaEnded(context: Context, jobId: String) {
        val app = context.applicationContext
        val on = enabled(app)
        val runnable = synchronized(lock) {
            if (!machine.onMediaEnded(jobId, on)) return
            cancelReopenLocked()
            object : Runnable {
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
        }
        main.postDelayed(runnable, REOPEN_DELAY_MS)
    }

    fun onMediaAborted(jobId: String) = synchronized(lock) {
        machine.onMediaAborted(jobId)
    }

    fun disarm() = synchronized(lock) {
        cancelReopenLocked()
        machine.disarm()
    }

    private fun cancelReopenLocked() {
        pendingReopen?.let { main.removeCallbacks(it) }
        pendingReopen = null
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
