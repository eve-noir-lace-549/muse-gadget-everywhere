package ai.muse.gadgeteverywhere

/**
 * Pure session logic for [VoiceActivity]:
 * - Auto-send grace period with resumed-speech detection (partial results, beginning of speech, RMS) and transcript merging.
 * - Bounded auto-retry on `SpeechRecognizer.ERROR_SERVER_DISCONNECTED` (11).
 */
internal class VoiceInputSession {
    companion object {
        const val COMPLETE_SILENCE_MS = 2800L
        const val POSSIBLY_COMPLETE_SILENCE_MS = 2500L
        const val MIN_SPEECH_LENGTH_MS = 3000L
        const val GRACE_PERIOD_MS = 1200L
        const val RETRY_DELAY_MS = 600L
        const val MAX_RETRIES = 2

        // Matches SpeechRecognizer.ERROR_SERVER_DISCONNECTED (API 31+); kept as a plain constant for minSdk 24.
        const val ERROR_SERVER_DISCONNECTED = 11

        const val RMS_SPEECH_THRESHOLD_DB = 5.0f
        const val RMS_DELTA_ABOVE_BASELINE_DB = 3.5f
        const val RMS_CONSECUTIVE_REQUIRED = 2
        const val RMS_WARMUP_MS = 150L

        /** Trims a configured destination chat session_id, returning null when blank (main chat). */
        fun normalizeSessionId(raw: String?): String? =
            raw?.trim()?.takeIf { it.isNotEmpty() }

        /** Joins two transcript segments naturally: no space between adjacent CJK characters, single space otherwise. */
        fun mergeTranscripts(existing: String, addition: String): String {
            val a = existing.trim()
            val b = addition.trim()
            if (a.isEmpty()) return b
            if (b.isEmpty()) return a
            return if (isCjk(a.last()) && isCjk(b.first())) a + b else "$a $b"
        }

        private fun isCjk(c: Char): Boolean = c in '\u3000'..'\u303F' ||
            c in '\u3040'..'\u309F' ||
            c in '\u30A0'..'\u30FF' ||
            c in '\u4E00'..'\u9FFF' ||
            c in '\uFF00'..'\uFFEF'
    }

    sealed class FinalAction {
        /** Show [displayText] and wait for manual review (auto-send OFF or empty initial result). */
        data class ShowReview(val displayText: String) : FinalAction()
        /** Hold [mergedText] for [GRACE_PERIOD_MS] while listening for continuation speech. */
        data class StartGracePeriod(val mergedText: String) : FinalAction()
        /** Continuation produced no new words; send the previously captured [mergedText] now. */
        data class SendNow(val mergedText: String) : FinalAction()
    }

    data class PartialResult(
        /** Merged text to show in the transcript field, or null to keep existing text untouched. */
        val displayText: String?,
        /** True if this partial result cancelled an active auto-send grace period. */
        val cancelledGrace: Boolean,
    )

    sealed class ErrorAction {
        /** Retry recognition with a fresh recognizer after [RETRY_DELAY_MS]. */
        data class Retry(val attempt: Int, val maxRetries: Int) : ErrorAction()
        /** Continuation recognizer failed during the grace window; let the grace timer send accumulated text. */
        object IgnoreDuringGrace : ErrorAction()
        /** Continuation recognizer failed after grace was cancelled; send accumulated text instead of losing it. */
        data class FinishWithAccumulated(val text: String) : ErrorAction()
        /** Continuation recognizer failed after auto-send was turned off; keep accumulated text for review. */
        data class ReviewAccumulated(val text: String) : ErrorAction()
        /** Terminal error: show the error code as before. */
        data class ShowError(val error: Int) : ErrorAction()
    }

    var listenRequested: Boolean = false
        private set
    var retryCount: Int = 0
        private set
    var accumulatedTranscript: String = ""
        private set
    var inGracePeriod: Boolean = false
        private set
    var continuationActive: Boolean = false
        private set

    private var graceStartedAtMs: Long = 0L
    private var graceReadyForSpeech: Boolean = false
    private var rmsBaseline: Float? = null
    private var rmsLoudStreak: Int = 0

    /** Starts a fresh user-initiated or auto-listen recognition turn. */
    fun beginNewListen() {
        listenRequested = true
        retryCount = 0
        accumulatedTranscript = ""
        inGracePeriod = false
        continuationActive = false
        resetRms()
    }

    /** User pressed "Finish listening" during active capture: allow final results, but do not auto-retry errors. */
    fun markUserStopped() {
        listenRequested = false
    }

    /** Cancels all pending session state (manual send, cancel/close, pause/stop, or unchecking auto-send). */
    fun cancel() {
        listenRequested = false
        retryCount = 0
        accumulatedTranscript = ""
        inGracePeriod = false
        continuationActive = false
        resetRms()
    }

    fun onReadyForSpeech() {
        if (inGracePeriod) graceReadyForSpeech = true
    }

    /** Returns true if speech onset cancelled an active grace period. */
    fun onBeginningOfSpeech(): Boolean {
        if (!inGracePeriod) return false
        inGracePeriod = false
        resetRms()
        return true
    }

    /**
     * Evaluates an RMS level update during the grace period.
     * Requires either [onReadyForSpeech] or [RMS_WARMUP_MS] elapsed, plus [RMS_CONSECUTIVE_REQUIRED]
     * consecutive samples above both [RMS_SPEECH_THRESHOLD_DB] and baseline + [RMS_DELTA_ABOVE_BASELINE_DB].
     * Returns true if sustained speech cancelled the grace period.
     */
    fun onRmsChanged(rms: Float, nowMs: Long): Boolean {
        if (!inGracePeriod) return false
        if (!graceReadyForSpeech && nowMs - graceStartedAtMs < RMS_WARMUP_MS) {
            if (rms < RMS_SPEECH_THRESHOLD_DB) {
                rmsBaseline = rmsBaseline?.let { minOf(it, rms) } ?: rms
            }
            return false
        }
        val baseline = rmsBaseline
        val threshold = if (baseline == null) RMS_SPEECH_THRESHOLD_DB
                        else maxOf(RMS_SPEECH_THRESHOLD_DB, baseline + RMS_DELTA_ABOVE_BASELINE_DB)
        if (rms >= threshold) {
            rmsLoudStreak++
            if (rmsLoudStreak >= RMS_CONSECUTIVE_REQUIRED) {
                inGracePeriod = false
                resetRms()
                return true
            }
        } else {
            rmsLoudStreak = 0
            rmsBaseline = if (baseline == null) rms else baseline * 0.8f + rms * 0.2f
        }
        return false
    }

    fun onPartialResult(partial: String): PartialResult {
        val trimmed = partial.trim()
        if (trimmed.isEmpty()) {
            // Do not wipe accumulated text or cancel grace on an empty partial callback.
            val display = if (accumulatedTranscript.isEmpty()) "" else null
            return PartialResult(displayText = display, cancelledGrace = false)
        }
        val cancelledGrace = if (inGracePeriod) {
            inGracePeriod = false
            resetRms()
            true
        } else {
            false
        }
        val display = if (accumulatedTranscript.isEmpty()) partial else mergeTranscripts(accumulatedTranscript, partial)
        return PartialResult(displayText = display, cancelledGrace = cancelledGrace)
    }

    fun onFinalResult(text: String, autoSendEnabled: Boolean, nowMs: Long): FinalAction {
        val trimmed = text.trim()
        val hadAccumulated = accumulatedTranscript.isNotEmpty()
        val merged = mergeTranscripts(accumulatedTranscript, text)
        retryCount = 0

        if (!autoSendEnabled) {
            cancel()
            return FinalAction.ShowReview(if (hadAccumulated) merged else text)
        }

        if (merged.isEmpty()) {
            cancel()
            return FinalAction.ShowReview("")
        }

        if (hadAccumulated && trimmed.isEmpty()) {
            cancel()
            return FinalAction.SendNow(merged)
        }

        accumulatedTranscript = merged
        inGracePeriod = true
        continuationActive = true
        graceStartedAtMs = nowMs
        graceReadyForSpeech = false
        resetRms()
        return FinalAction.StartGracePeriod(merged)
    }

    /** Called when the grace timer fires without resumed speech. Returns the accumulated transcript to send. */
    fun onGraceExpired(): String {
        val text = accumulatedTranscript
        cancel()
        return text
    }

    fun onError(error: Int, autoSendEnabled: Boolean): ErrorAction {
        if (inGracePeriod) {
            return ErrorAction.IgnoreDuringGrace
        }
        if (continuationActive && accumulatedTranscript.isNotEmpty()) {
            val saved = accumulatedTranscript
            cancel()
            return if (autoSendEnabled) ErrorAction.FinishWithAccumulated(saved)
                   else ErrorAction.ReviewAccumulated(saved)
        }
        if (error == ERROR_SERVER_DISCONNECTED && listenRequested && retryCount < MAX_RETRIES) {
            retryCount++
            return ErrorAction.Retry(attempt = retryCount, maxRetries = MAX_RETRIES)
        }
        cancel()
        return ErrorAction.ShowError(error)
    }

    private fun resetRms() {
        rmsBaseline = null
        rmsLoudStreak = 0
    }
}
