package ai.muse.gadgeteverywhere

/**
 * Pure session logic for [VoiceActivity]:
 * - Auto-send grace period with resumed-speech detection (partial results, beginning of speech, RMS) and transcript merging.
 * - Error 7 (`ERROR_NO_MATCH`) handling when auto-send is ON: sends non-empty partial transcript via the auto-send path,
 *   or restarts listening after [RETRY_NO_MATCH_DELAY_MS] up to [MAX_EMPTY_NO_MATCH_RESTARTS] consecutive empty retries.
 * - Bounded auto-retry on `SpeechRecognizer.ERROR_RECOGNIZER_BUSY` (8) with growing backoff (4 retries) and
 *   `ERROR_SERVER_DISCONNECTED` (11, max 2 retries at 600 ms), sharing the per-session cap of [MAX_RETRIES] (4).
 * - Minimum cooldown gap before starting a recognizer after the previous session ended or errored.
 */
internal class VoiceInputSession {
    companion object {
        const val COMPLETE_SILENCE_MS = 2800L
        const val POSSIBLY_COMPLETE_SILENCE_MS = 2500L
        const val MIN_SPEECH_LENGTH_MS = 3000L
        const val GRACE_PERIOD_MS = 1200L
        const val RETRY_DELAY_MS = 600L
        val RETRY_BUSY_DELAYS_MS = longArrayOf(1500L, 3000L, 5000L, 8000L)
        const val RETRY_NO_MATCH_DELAY_MS = 800L
        const val MIN_RECOGNIZER_GAP_MS = 400L
        const val MAX_RETRIES = 4
        const val MAX_DISCONNECTED_RETRIES = 2
        const val MAX_EMPTY_NO_MATCH_RESTARTS = 3

        // Matches SpeechRecognizer.ERROR_NO_MATCH (7), ERROR_RECOGNIZER_BUSY (8), and
        // ERROR_SERVER_DISCONNECTED (11, API 31+); kept as plain constants for pure JVM tests and minSdk 24.
        const val ERROR_NO_MATCH = 7
        const val ERROR_RECOGNIZER_BUSY = 8
        const val ERROR_SERVER_DISCONNECTED = 11

        const val RMS_SPEECH_THRESHOLD_DB = 5.0f
        const val RMS_DELTA_ABOVE_BASELINE_DB = 3.5f
        const val RMS_CONSECUTIVE_REQUIRED = 2
        const val RMS_WARMUP_MS = 150L

        /**
         * Returns the retry backoff delay for recoverable recognizer errors (`8` / `11`) at 0-based [errorAttempt],
         * or null when the error is not a recoverable recognizer error.
         */
        fun retryDelayFor(error: Int, errorAttempt: Int = 0): Long? = when (error) {
            ERROR_RECOGNIZER_BUSY -> RETRY_BUSY_DELAYS_MS[errorAttempt.coerceIn(0, RETRY_BUSY_DELAYS_MS.lastIndex)]
            ERROR_SERVER_DISCONNECTED -> RETRY_DELAY_MS
            else -> null
        }

        fun isRecoverableRecognizerError(error: Int): Boolean =
            error == ERROR_RECOGNIZER_BUSY || error == ERROR_SERVER_DISCONNECTED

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
        /** Retry recognition with a fresh recognizer after [delayMs]. */
        data class Retry(val error: Int, val attempt: Int, val maxRetries: Int, val delayMs: Long) : ErrorAction()
        /** Empty error 7 (`ERROR_NO_MATCH`) while auto-send loop is armed; restart listening after [delayMs]. */
        data class RestartNoMatch(val attempt: Int, val maxRestarts: Int, val delayMs: Long) : ErrorAction()
        /** Non-empty transcript on error 7 (`ERROR_NO_MATCH`) while auto-send is ON; send through the normal auto-send path. */
        data class SendPartial(val text: String) : ErrorAction()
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
    var sessionActive: Boolean = false
        private set
    var retryCount: Int = 0
        private set
    var busyRetryCount: Int = 0
        private set
    var disconnectedRetryCount: Int = 0
        private set
    var emptyNoMatchCount: Int = 0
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
    /** Elapsed-realtime timestamp when the previous recognizer session ended, errored, or was cancelled. */
    private var lastSessionEndedAtMs: Long? = null

    /** Records when a recognizer session ended, errored, or was cancelled so the next start respects [MIN_RECOGNIZER_GAP_MS]. */
    fun markRecognizerEnded(nowMs: Long) {
        lastSessionEndedAtMs = nowMs
    }

    /** Returns how many milliseconds remain before [MIN_RECOGNIZER_GAP_MS] has elapsed since the previous session ended/errored. */
    fun remainingStartGapMs(nowMs: Long): Long {
        val endedAt = lastSessionEndedAtMs ?: return 0L
        val elapsed = nowMs - endedAt
        return if (elapsed < 0L) 0L else (MIN_RECOGNIZER_GAP_MS - elapsed).coerceAtLeast(0L)
    }

    /** Updates the grace-period RMS warmup reference once a delayed continuation recognizer starts listening. */
    fun onContinuationStarted(nowMs: Long) {
        if (inGracePeriod && !graceReadyForSpeech) {
            graceStartedAtMs = nowMs
        }
    }

    /** Starts a fresh user-initiated or auto-listen recognition turn. */
    fun beginNewListen() {
        sessionActive = true
        listenRequested = true
        retryCount = 0
        busyRetryCount = 0
        disconnectedRetryCount = 0
        emptyNoMatchCount = 0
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
        sessionActive = false
        listenRequested = false
        retryCount = 0
        busyRetryCount = 0
        disconnectedRetryCount = 0
        emptyNoMatchCount = 0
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
        emptyNoMatchCount = 0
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
        markRecognizerEnded(nowMs)
        val trimmed = text.trim()
        val hadAccumulated = accumulatedTranscript.isNotEmpty()
        val merged = mergeTranscripts(accumulatedTranscript, text)
        retryCount = 0
        busyRetryCount = 0
        disconnectedRetryCount = 0
        emptyNoMatchCount = 0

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

    fun onError(
        error: Int,
        autoSendEnabled: Boolean,
        nowMs: Long? = null,
        currentTranscript: String = "",
    ): ErrorAction {
        if (nowMs != null) markRecognizerEnded(nowMs)
        if (inGracePeriod) {
            return ErrorAction.IgnoreDuringGrace
        }
        val trimmedTranscript = currentTranscript.trim()
        if (continuationActive && accumulatedTranscript.isNotEmpty()) {
            val saved = if (error == ERROR_NO_MATCH && autoSendEnabled) {
                trimmedTranscript.ifEmpty { accumulatedTranscript }
            } else {
                accumulatedTranscript
            }
            cancel()
            return if (autoSendEnabled) ErrorAction.FinishWithAccumulated(saved)
                   else ErrorAction.ReviewAccumulated(saved)
        }
        if (error == ERROR_NO_MATCH && autoSendEnabled) {
            if (sessionActive && trimmedTranscript.isNotEmpty()) {
                cancel()
                return ErrorAction.SendPartial(trimmedTranscript)
            }
            if (listenRequested && emptyNoMatchCount < MAX_EMPTY_NO_MATCH_RESTARTS) {
                emptyNoMatchCount++
                return ErrorAction.RestartNoMatch(
                    attempt = emptyNoMatchCount,
                    maxRestarts = MAX_EMPTY_NO_MATCH_RESTARTS,
                    delayMs = RETRY_NO_MATCH_DELAY_MS,
                )
            }
            cancel()
            return ErrorAction.ShowError(error)
        }
        if (listenRequested && retryCount < MAX_RETRIES) {
            when (error) {
                ERROR_RECOGNIZER_BUSY -> {
                    val delayMs = retryDelayFor(error, busyRetryCount)!!
                    busyRetryCount++
                    retryCount++
                    return ErrorAction.Retry(
                        error = error,
                        attempt = retryCount,
                        maxRetries = MAX_RETRIES,
                        delayMs = delayMs,
                    )
                }
                ERROR_SERVER_DISCONNECTED -> if (disconnectedRetryCount < MAX_DISCONNECTED_RETRIES) {
                    val delayMs = retryDelayFor(error, disconnectedRetryCount)!!
                    disconnectedRetryCount++
                    retryCount++
                    return ErrorAction.Retry(
                        error = error,
                        attempt = disconnectedRetryCount,
                        maxRetries = MAX_DISCONNECTED_RETRIES,
                        delayMs = delayMs,
                    )
                }
            }
        }
        cancel()
        return ErrorAction.ShowError(error)
    }

    private fun resetRms() {
        rmsBaseline = null
        rmsLoudStreak = 0
    }
}
