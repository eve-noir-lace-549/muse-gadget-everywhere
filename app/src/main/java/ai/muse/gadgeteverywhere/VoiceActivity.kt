package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import org.json.JSONObject

/** User-initiated speech input, with explicit local processing and send actions. */
class VoiceActivity : Activity(), RecognitionListener {
    companion object {
        const val EXTRA_AUTO_LISTEN = "auto_listen"
        const val PREFS = "voice_prefs"
        const val KEY_OFFLINE_ONLY = "offline_only"
        const val KEY_SESSION_ID = "session_id"

        /** Configured destination chat session_id, or null to use the main chat. Never log this value. */
        fun configuredSessionId(context: Context): String? =
            VoiceInputSession.normalizeSessionId(
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SESSION_ID, null),
            )

        /** Persists the destination chat session_id in SharedPreferences; blank clears it to use the main chat. */
        fun saveSessionId(context: Context, raw: String?) {
            val normalized = VoiceInputSession.normalizeSessionId(raw)
            val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            if (normalized == null) editor.remove(KEY_SESSION_ID) else editor.putString(KEY_SESSION_ID, normalized)
            check(editor.commit()) { "Could not save voice settings" }
        }
    }

    private var recognizer: SpeechRecognizer? = null
    private var recognizerOffline: Boolean? = null
    private var activeRecognizerToken = 0L
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val session = VoiceInputSession()
    private var pendingGraceSend: Runnable? = null
    private var pendingContinuationStart: Runnable? = null
    private var pendingRetry: Runnable? = null
    private var pendingRetryIsNoMatch = false
    private var pendingStartGap: Runnable? = null
    private var pendingStartHoldsWakeWord = false

    private lateinit var transcript: EditText
    private lateinit var status: TextView
    private lateinit var offline: CheckBox
    private lateinit var autoSend: CheckBox
    private lateinit var sendButton: Button
    /** What [status] says before anything is pressed. */
    private lateinit var ready: String
    private var listening = false
    /** Listen was pressed while a call was still ending, and goes on by itself once that is over. */
    private var waiting = false
    /** After that, or at once without a call: Hey Muse is letting go of the microphone. */
    private var starting = false
    private var autoListenPending = false
    private var sendSeq = 0
    private val callChanged: () -> Unit = { if (!callEnding()) { awaitCallEnd(false); startListening() } }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val (scroll, content) = Ui.screenFrame(this)
        content.addView(Ui.twoToneTitle(this, getString(R.string.voice_title), "", 28f))
        content.addView(Ui.bodyText(this).apply { text = getString(R.string.voice_help) })
        val voicePrefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val localAvailable = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        offline = CheckBox(this).apply {
            tag = KEY_OFFLINE_ONLY
            text = getString(R.string.voice_offline)
            setTextColor(getColor(R.color.ink))
            isChecked = localAvailable && voicePrefs.getBoolean(KEY_OFFLINE_ONLY, false)
            isEnabled = localAvailable
            setOnCheckedChangeListener { _, checked ->
                voicePrefs.edit().putBoolean(KEY_OFFLINE_ONLY, checked).apply()
            }
        }
        content.addView(offline)
        autoSend = CheckBox(this).apply {
            tag = VoiceLoop.SETTING
            text = getString(R.string.voice_auto_send)
            setTextColor(getColor(R.color.ink))
            isChecked = VoiceLoop.enabled(this@VoiceActivity)
            setOnClickListener {
                VoiceLoop.setEnabled(this@VoiceActivity, isChecked)
                if (!isChecked) {
                    if (session.inGracePeriod) {
                        cancelGraceToReview()
                    } else if (pendingRetry != null && pendingRetryIsNoMatch) {
                        cancelRetryTimer()
                        session.cancel()
                        ended()
                        status.text = ready
                    }
                }
            }
        }
        content.addView(autoSend)
        ready = getString(if (localAvailable) R.string.voice_local_ready else R.string.voice_engine_online)
        status = Ui.bodyText(this).apply { text = ready }
        content.addView(status)
        transcript = EditText(this).apply {
            hint = getString(R.string.voice_transcript)
            setTextColor(getColor(R.color.ink))
            setHintTextColor(getColor(R.color.ink_dim))
        }
        content.addView(transcript)
        val listen = Ui.primaryButton(this, getString(R.string.voice_listen)).apply { setOnClickListener { startListening() } }
        content.addView(listen)
        content.addView(Ui.secondaryButton(this, getString(R.string.voice_stop)).apply { setOnClickListener { stopListeningAction() } })
        sendButton = Ui.primaryButton(this, getString(R.string.voice_send)).apply {
            setOnClickListener { sendTranscript(auto = false) }
        }
        content.addView(sendButton)
        content.addView(Ui.secondaryButton(this, getString(R.string.voice_local_action)).apply {
            setOnClickListener {
                val heldWakeWord = hasPausedWakeWordForPending()
                cancelPendingTimers()
                session.cancel()
                if (listening) {
                    invalidateRecognizer()
                    recognizer?.cancel()
                    session.markRecognizerEnded(SystemClock.elapsedRealtime())
                    ended()
                } else if (heldWakeWord) {
                    ended()
                }
                giveUpStart()
                VoiceLoop.disarm()
                val text = transcript.text.toString().trim().lowercase()
                val action = mapOf("pause" to "pause", "暫停" to "pause", "resume" to "resume", "繼續" to "resume", "stop" to "stop", "停止" to "stop")[text]
                if (action != null) LocalClient.execute(this@VoiceActivity, "media.control", JSONObject().put("action", action)) { status.text = it.toString(2) }
                else if (text.startsWith("scene ") || text.startsWith("場景 ")) {
                    LocalClient.execute(this@VoiceActivity, "automation.run", JSONObject().put("id", text.substringAfter(' '))) { status.text = it.toString(2) }
                } else status.setText(R.string.voice_local_commands)
            }
        })
        content.addView(Ui.secondaryButton(this, getString(R.string.voice_cancel_close)).apply {
            tag = "voice_cancel_close"
            setOnClickListener { cancelAndClose() }
        })
        setContentView(scroll)
        listen.requestFocus()   // with a remote; the text field above it is for corrections
        if (state == null && intent?.getBooleanExtra(EXTRA_AUTO_LISTEN, false) == true) {
            autoListenPending = true
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_LISTEN, false)) {
            autoListenPending = true
        }
    }
    override fun onResume() {
        super.onResume()
        autoSend.isChecked = VoiceLoop.enabled(this)
        if (autoListenPending) {
            autoListenPending = false
            intent?.removeExtra(EXTRA_AUTO_LISTEN)
            if (VoiceLoop.enabled(this)) {
                val heldWakeWord = hasPausedWakeWordForPending()
                cancelPendingTimers()
                session.cancel()
                if (heldWakeWord) ended()
                sendSeq++
                sendButton.isEnabled = true
                transcript.setText("")
                startListening()
            }
        }
    }
    private fun stopListeningAction() {
        if (session.inGracePeriod) {
            finishGraceImmediately()
            return
        }
        val wasWaitingGap = pendingStartGap != null
        val heldWakeWord = hasPausedWakeWordForPending()
        if (waiting || starting || heldWakeWord || wasWaitingGap) {
            cancelPendingTimers()
            session.cancel()
            giveUpStart()
            if (heldWakeWord) {
                ended()
                status.text = ready
            } else if (wasWaitingGap) {
                status.text = ready
            }
            return
        }
        session.markUserStopped()
        recognizer?.stopListening()
    }
    private fun finishGraceImmediately() {
        val textToSend = session.onGraceExpired()
        cancelContinuationRecognizer()
        if (VoiceLoop.enabled(this) && textToSend.trim().isNotEmpty()) {
            if (transcript.text.toString().trim().isEmpty()) transcript.setText(textToSend)
            sendTranscript(auto = true)
        } else {
            status.setText(R.string.voice_review)
        }
    }
    private fun cancelGraceToReview() {
        session.cancel()
        cancelContinuationRecognizer()
        status.setText(R.string.voice_review)
    }
    private fun sendTranscript(auto: Boolean) {
        val heldWakeWord = hasPausedWakeWordForPending()
        cancelPendingTimers()
        session.cancel()
        if (listening) {
            invalidateRecognizer()
            recognizer?.cancel()
            session.markRecognizerEnded(SystemClock.elapsedRealtime())
            ended()
        } else if (heldWakeWord) {
            ended()
        }
        val text = transcript.text.toString().trim()
        if (text.isEmpty()) return
        giveUpStart()
        val seq = ++sendSeq
        val loopToken = if (auto && VoiceLoop.enabled(this)) VoiceLoop.arm() else {
            VoiceLoop.disarm()
            null
        }
        sendButton.isEnabled = false
        status.setText(R.string.chat_answering)
        DeviceBridge.current?.emit("voice.text", JSONObject().put("text", forScenes(text)))
        ChatClient.send(this@VoiceActivity, text, null, null, configuredSessionId(this@VoiceActivity)) { result ->
            val ok = result.optBoolean("ok")
            if (loopToken != null) VoiceLoop.onSendFinished(loopToken, ok)
            if (isDestroyed || seq != sendSeq) return@send
            sendButton.isEnabled = true
            if (listening) return@send
            status.text = if (ok) ChatClient.replyText(result).ifBlank { getString(R.string.chat_no_reply) }
                          else getString(R.string.chat_failed, ErrorText.safe(this@VoiceActivity, result.optString("error", getString(R.string.err_no_detail))))
        }
    }
    private fun cancelAndClose() {
        autoListenPending = false
        cancelPendingTimers()
        session.cancel()
        giveUpStart()
        invalidateRecognizer()
        if (listening) {
            recognizer?.cancel()
            session.markRecognizerEnded(SystemClock.elapsedRealtime())
        } else {
            recognizer?.cancel()
        }
        ended()
        VoiceLoop.disarm()
        finish()
    }
    private fun startListening(isRetry: Boolean = false) {
        if (listening || busyWithCall()) {
            if (isRetry) {
                if (!waiting) session.cancel()
                WakeWord.resume(WakeWord.SPEECH_SCREEN)
            }
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            session.cancel()
            if (isRetry) ended()
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (!Hardware.recognizerAvailable(this)) {
            session.cancel()
            if (isRetry) ended()
            status.setText(R.string.voice_unavailable)
            return
        }
        val hadHeldWakeWord = hasPausedWakeWordForPending()
        cancelPendingTimers()
        if (!isRetry) {
            if (VoiceLoop.enabled(this)) transcript.setText("")
            session.beginNewListen()
        }
        val gapMs = session.remainingStartGapMs(SystemClock.elapsedRealtime())
        if (gapMs > 0L) {
            scheduleStartAfterGap(gapMs, holdsWakeWord = isRetry || hadHeldWakeWord)
            return
        }
        beginListeningNow()
    }
    private fun beginListeningNow() {
        starting = true
        WakeWord.pause(WakeWord.SPEECH_SCREEN) { free ->
            starting = false
            if (listening) return@pause
            // One may have begun while the microphone was being freed.
            if (busyWithCall()) {
                if (!waiting) session.cancel()
            } else if (free) {
                recognize()
            } else {
                session.cancel()
                status.setText(R.string.chat_voice_mic_failed)
            }
            if (!listening) WakeWord.resume(WakeWord.SPEECH_SCREEN)
        }
    }
    private fun scheduleStartAfterGap(delayMs: Long, holdsWakeWord: Boolean) {
        cancelStartGapTimer()
        pendingStartHoldsWakeWord = holdsWakeWord
        val startRunnable = Runnable {
            pendingStartGap = null
            val heldWakeWord = pendingStartHoldsWakeWord
            pendingStartHoldsWakeWord = false
            if (isFinishing || isDestroyed || !session.listenRequested) {
                if (heldWakeWord) ended()
                return@Runnable
            }
            if (listening || busyWithCall()) {
                if (heldWakeWord) {
                    if (!waiting) session.cancel()
                    WakeWord.resume(WakeWord.SPEECH_SCREEN)
                }
                return@Runnable
            }
            beginListeningNow()
        }
        pendingStartGap = startRunnable
        mainHandler.postDelayed(startRunnable, delayMs)
    }
    /** A call has the microphone, and Android would take it away from the call. One that is only ending is waited for. */
    private fun busyWithCall(): Boolean {
        val ending = callEnding()
        awaitCallEnd(ending)
        if (!ending && !CallSession.isActive()) return false
        status.setText(if (ending) R.string.voice_call_ending else R.string.voice_in_call)
        return true
    }
    /** Hung up, but the engine is not done with it. */
    private fun callEnding() = CallSession.isActive() && !CallSession.isLive()
    private fun awaitCallEnd(wait: Boolean) {
        if (wait == waiting) return
        waiting = wait
        if (wait) CallSession.observe(callChanged) else CallSession.unobserve(callChanged)
    }
    /** Listen was pressed and the microphone is not open yet: once the user did something else it must not open by itself, nor the line promise it. */
    private fun giveUpStart() {
        if (!waiting && !starting) return
        awaitCallEnd(false)
        starting = false
        WakeWord.resume(WakeWord.SPEECH_SCREEN)   // and what waits for the microphone is dropped
        if (status.text.toString() == getString(R.string.voice_call_ending)) status.text = ready
    }
    private fun invalidateRecognizer(): Long = ++activeRecognizerToken
    private fun listenerFor(token: Long) = object : RecognitionListener {
        private fun current() = token == activeRecognizerToken && !isDestroyed
        override fun onResults(results: Bundle) { if (current()) this@VoiceActivity.onResults(results) }
        override fun onPartialResults(results: Bundle) { if (current()) this@VoiceActivity.onPartialResults(results) }
        override fun onError(error: Int) { if (current()) this@VoiceActivity.onError(error) }
        override fun onReadyForSpeech(params: Bundle?) { if (current()) this@VoiceActivity.onReadyForSpeech(params) }
        override fun onBeginningOfSpeech() { if (current()) this@VoiceActivity.onBeginningOfSpeech() }
        override fun onRmsChanged(rms: Float) { if (current()) this@VoiceActivity.onRmsChanged(rms) }
        override fun onBufferReceived(buffer: ByteArray?) { if (current()) this@VoiceActivity.onBufferReceived(buffer) }
        override fun onEndOfSpeech() { if (current()) this@VoiceActivity.onEndOfSpeech() }
        override fun onEvent(type: Int, params: Bundle?) { if (current()) this@VoiceActivity.onEvent(type, params) }
    }
    private fun createRecognizer(): SpeechRecognizer =
        if (offline.isChecked && Build.VERSION.SDK_INT >= 31) {
            recognizerOffline = true
            SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
        } else {
            recognizerOffline = false
            SpeechRecognizer.createSpeechRecognizer(this)
        }
    private fun buildRecognitionIntent(autoSendEnabled: Boolean): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, offline.isChecked)
            .apply {
                if (autoSendEnabled) {
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, VoiceInputSession.COMPLETE_SILENCE_MS)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, VoiceInputSession.POSSIBLY_COMPLETE_SILENCE_MS)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, VoiceInputSession.MIN_SPEECH_LENGTH_MS)
                }
            }
    private fun destroyRecognizer() {
        invalidateRecognizer()
        recognizer?.destroy()
        recognizer = null
        recognizerOffline = null
    }
    private fun recognize() {
        try {
            destroyRecognizer()
            val token = invalidateRecognizer()
            val instance = createRecognizer()
            recognizer = instance
            instance.setRecognitionListener(listenerFor(token))
            instance.startListening(buildRecognitionIntent(VoiceLoop.enabled(this)))
            listening = true
            status.setText(R.string.voice_recording)
        } catch (_: Exception) {
            destroyRecognizer()
            session.markRecognizerEnded(SystemClock.elapsedRealtime())
            session.cancel()
            listening = false
            status.setText(R.string.voice_unavailable)
        }
    }
    private fun scheduleGraceSend(delayMs: Long) {
        pendingGraceSend?.let { mainHandler.removeCallbacks(it) }
        val graceRunnable = Runnable {
            pendingGraceSend = null
            if (isFinishing || isDestroyed || !session.inGracePeriod) return@Runnable
            finishGraceImmediately()
        }
        pendingGraceSend = graceRunnable
        mainHandler.postDelayed(graceRunnable, delayMs)
    }
    private fun startGracePeriod(graceMs: Long) {
        cancelGraceTimers()
        scheduleGraceSend(graceMs)

        // Cancel any lingering recognizer state immediately so teardown overlaps with the cooldown gap.
        invalidateRecognizer()
        recognizer?.cancel()

        val continuationRunnable = Runnable {
            pendingContinuationStart = null
            if (isFinishing || isDestroyed || !session.inGracePeriod) return@Runnable
            if (busyWithCall()) {
                ended()
                return@Runnable
            }
            try {
                val token = invalidateRecognizer()
                val useOffline = offline.isChecked && Build.VERSION.SDK_INT >= 31
                val existing = recognizer
                val instance = if (existing != null && recognizerOffline == useOffline) {
                    existing.cancel()
                    existing
                } else {
                    existing?.destroy()
                    recognizer = null
                    recognizerOffline = null
                    createRecognizer().also { recognizer = it }
                }
                instance.setRecognitionListener(listenerFor(token))
                instance.startListening(buildRecognitionIntent(autoSendEnabled = true))
                session.onContinuationStarted(SystemClock.elapsedRealtime())
                listening = true
            } catch (_: Exception) {
                // Keep pendingGraceSend running so the already-captured transcript still auto-sends.
                session.markRecognizerEnded(SystemClock.elapsedRealtime())
                ended()
            }
        }
        pendingContinuationStart = continuationRunnable
        val delayMs = session.remainingStartGapMs(SystemClock.elapsedRealtime())
        if (delayMs > 0L) mainHandler.postDelayed(continuationRunnable, delayMs)
        else mainHandler.post(continuationRunnable)
    }
    private fun scheduleRetry(delayMs: Long, isNoMatch: Boolean = false) {
        cancelRetryTimer()
        pendingRetryIsNoMatch = isNoMatch
        val retryRunnable = Runnable {
            pendingRetry = null
            pendingRetryIsNoMatch = false
            if (isFinishing || isDestroyed || !session.listenRequested) {
                ended()
                return@Runnable
            }
            if (isNoMatch && !VoiceLoop.enabled(this)) {
                session.cancel()
                ended()
                status.text = ready
                return@Runnable
            }
            startListening(isRetry = true)
        }
        pendingRetry = retryRunnable
        mainHandler.postDelayed(retryRunnable, delayMs)
    }
    private fun hasPausedWakeWordForPending(): Boolean =
        pendingRetry != null || (pendingStartGap != null && pendingStartHoldsWakeWord)
    private fun cancelGraceTimers() {
        pendingGraceSend?.let { mainHandler.removeCallbacks(it) }
        pendingGraceSend = null
        pendingContinuationStart?.let { mainHandler.removeCallbacks(it) }
        pendingContinuationStart = null
    }
    private fun cancelRetryTimer() {
        pendingRetry?.let { mainHandler.removeCallbacks(it) }
        pendingRetry = null
        pendingRetryIsNoMatch = false
    }
    private fun cancelStartGapTimer() {
        pendingStartGap?.let { mainHandler.removeCallbacks(it) }
        pendingStartGap = null
        pendingStartHoldsWakeWord = false
    }
    private fun cancelPendingTimers() {
        cancelGraceTimers()
        cancelRetryTimer()
        cancelStartGapTimer()
    }
    private fun cancelContinuationRecognizer() {
        cancelGraceTimers()
        invalidateRecognizer()
        if (listening) {
            recognizer?.cancel()
            session.markRecognizerEnded(SystemClock.elapsedRealtime())
        }
        ended()
    }
    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 1 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startListening()
        else status.setText(R.string.voice_permission)
    }
    /** The recognizer is done with the microphone. */
    private fun ended() { listening = false; WakeWord.resume(WakeWord.SPEECH_SCREEN) }
    override fun onResults(results: Bundle) {
        cancelGraceTimers()
        val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        when (val action = session.onFinalResult(text, autoSendEnabled = VoiceLoop.enabled(this), nowMs = SystemClock.elapsedRealtime())) {
            is VoiceInputSession.FinalAction.ShowReview -> {
                ended()
                transcript.setText(action.displayText)
                status.setText(R.string.voice_review)
            }
            is VoiceInputSession.FinalAction.StartGracePeriod -> {
                transcript.setText(action.mergedText)
                status.setText(R.string.voice_grace_waiting)
                startGracePeriod(action.graceMs)
            }
            is VoiceInputSession.FinalAction.SendNow -> {
                ended()
                transcript.setText(action.mergedText)
                sendTranscript(auto = true)
            }
        }
    }
    override fun onPartialResults(results: Bundle) {
        val partial = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        val update = session.onPartialResult(partial, SystemClock.elapsedRealtime())
        if (update.cancelledGrace) {
            cancelGraceTimers()
            status.setText(R.string.voice_recording)
        }
        update.displayText?.let { transcript.setText(it) }
    }
    override fun onError(error: Int) {
        val currentTranscript = transcript.text.toString()
        when (val action = session.onError(
            error = error,
            autoSendEnabled = VoiceLoop.enabled(this),
            nowMs = SystemClock.elapsedRealtime(),
            currentTranscript = currentTranscript,
        )) {
            is VoiceInputSession.ErrorAction.Retry -> {
                listening = false
                destroyRecognizer()
                val statusRes = if (action.error == VoiceInputSession.ERROR_RECOGNIZER_BUSY) {
                    R.string.voice_retrying_busy
                } else {
                    R.string.voice_retrying
                }
                status.text = getString(statusRes, action.attempt, action.maxRetries)
                scheduleRetry(action.delayMs)
            }
            is VoiceInputSession.ErrorAction.RestartNoMatch -> {
                listening = false
                destroyRecognizer()
                status.text = getString(R.string.voice_retrying_no_match, action.attempt, action.maxRestarts)
                scheduleRetry(action.delayMs, isNoMatch = true)
            }
            VoiceInputSession.ErrorAction.IgnoreDuringGrace -> {
                // Continuation listener failed during the grace window; let the grace timer send accumulated text.
                if (VoiceInputSession.isRecoverableRecognizerError(error)) destroyRecognizer()
                ended()
            }
            is VoiceInputSession.ErrorAction.FinishWithAccumulated -> {
                cancelPendingTimers()
                if (VoiceInputSession.isRecoverableRecognizerError(error)) destroyRecognizer()
                else invalidateRecognizer()
                ended()
                transcript.setText(action.text)
                sendTranscript(auto = true)
            }
            is VoiceInputSession.ErrorAction.SendPartial -> {
                cancelPendingTimers()
                invalidateRecognizer()
                ended()
                transcript.setText(action.text)
                sendTranscript(auto = true)
            }
            is VoiceInputSession.ErrorAction.ReviewAccumulated -> {
                cancelPendingTimers()
                if (VoiceInputSession.isRecoverableRecognizerError(error)) destroyRecognizer()
                ended()
                transcript.setText(action.text)
                status.setText(R.string.voice_review)
            }
            is VoiceInputSession.ErrorAction.ShowError -> {
                cancelPendingTimers()
                if (VoiceInputSession.isRecoverableRecognizerError(error)) destroyRecognizer()
                ended()
                status.text = getString(R.string.voice_error, action.error)
            }
        }
    }
    override fun onReadyForSpeech(params: Bundle?) {
        session.onReadyForSpeech()
    }
    override fun onBeginningOfSpeech() {
        val holdMs = session.onBeginningOfSpeech()
        if (holdMs != null) {
            scheduleGraceSend(holdMs)
            status.setText(R.string.voice_recording)
        }
    }
    override fun onRmsChanged(rms: Float) {
        val holdMs = session.onRmsChanged(rms, SystemClock.elapsedRealtime())
        if (holdMs != null) {
            scheduleGraceSend(holdMs)
            status.setText(R.string.voice_recording)
        }
    }
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(type: Int, params: Bundle?) {}
    override fun onPause() {
        val heldWakeWord = hasPausedWakeWordForPending()
        val wasInGrace = session.inGracePeriod
        cancelPendingTimers()
        session.cancel()
        if (wasInGrace) {
            invalidateRecognizer()
            if (listening) {
                recognizer?.cancel()
                session.markRecognizerEnded(SystemClock.elapsedRealtime())
            }
            ended()
        } else if (heldWakeWord) {
            ended()
        }
        giveUpStart()
        super.onPause()
    }
    /** Gives up again, because a press can still arrive between the two. */
    override fun onStop() {
        cancelPendingTimers()
        session.cancel()
        giveUpStart()
        invalidateRecognizer()
        if (listening) {
            recognizer?.cancel()
            session.markRecognizerEnded(SystemClock.elapsedRealtime())
        } else {
            recognizer?.cancel()
        }
        ended()
        super.onStop()
    }
    override fun onDestroy() {
        cancelPendingTimers()
        session.cancel()
        invalidateRecognizer()
        if (isFinishing) VoiceLoop.disarm()
        recognizer?.destroy()
        recognizer = null
        super.onDestroy()
    }

    /** Scenes can answer a sent message at once, before Muse does. An event carries at most 8 KiB, and here up to 6 bytes a character. */
    private fun forScenes(text: String) = text.take(1000).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
}
