package ai.muse.gadgeteverywhere

/**
 * Pure session logic for [VoiceActivity]:
 * - Adaptive Japanese-aware auto-send grace period with partial-result/RMS silence back-calculation,
 *   provisional hold on early speech onset (`onBeginningOfSpeech` / relative `onRmsChanged`), confirmed
 *   cancellation on partial text, and CJK/Latin transcript merging.
 * - Error 7 (`ERROR_NO_MATCH`) handling when auto-send is ON: sends non-empty partial transcript via the auto-send path,
 *   or restarts listening after [RETRY_NO_MATCH_DELAY_MS] up to [MAX_EMPTY_NO_MATCH_RESTARTS] consecutive empty retries.
 * - Bounded auto-retry on `SpeechRecognizer.ERROR_RECOGNIZER_BUSY` (8) with growing backoff (4 retries) and
 *   `ERROR_SERVER_DISCONNECTED` (11, max 2 retries at 600 ms), sharing the per-session cap of [MAX_RETRIES] (4).
 * - Minimum cooldown gap before starting a recognizer after the previous session ended or errored.
 */
internal class VoiceInputSession {
    enum class TranscriptEnding {
        COMPLETE,
        MID_SENTENCE,
        NEUTRAL,
    }

    companion object {
        const val COMPLETE_SILENCE_MS = 2000L
        const val POSSIBLY_COMPLETE_SILENCE_MS = 1600L
        const val MIN_SPEECH_LENGTH_MS = 1200L
        const val GRACE_PERIOD_MS = 1500L

        const val TARGET_COMPLETE_SILENCE_MS = 2800L
        const val TARGET_NEUTRAL_SILENCE_MS = 3100L
        const val TARGET_INCOMPLETE_SILENCE_MS = 3600L
        const val MIN_GRACE_MS = 900L
        const val MAX_GRACE_MS = 2000L
        const val MAX_OBSERVED_SILENCE_MS = 3000L
        const val PROVISIONAL_HOLD_MS = 1500L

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
        const val RMS_VOICE_DELTA_DB = 6.0f
        const val RMS_VOICE_HANGOVER_MS = 200L
        const val RMS_MIN_VARIANCE_DB = 1.5f
        const val RMS_CONSECUTIVE_REQUIRED = 2
        const val RMS_SUSTAINED_MS = 150L
        const val RMS_WARMUP_MS = 150L

        private val COMPLETE_EXACT = setOf("はい", "いいえ")
        private val COMPLETE_SUFFIXES = listOf(
            "ました", "でした", "ません", "ください", "でしょう", "ましょう",
            "こんにちは", "こんばんは", "ありがとう", "おはよう",
            "です", "ます",
        )
        private val COMPLETE_SINGLE_CHARS = setOf('た', 'だ', 'よ', 'ね', 'か')
        private val COMPLETE_PUNCTUATION = setOf('。', '？', '！', '?', '!', '.')

        private val MID_SENTENCE_SUFFIXES = listOf(
            "けれども", "けれど", "ながら", "えーと", "えっと",
            "けど", "ので", "から", "のに", "なら", "たら", "たり", "とか", "って",
        )
        private val MID_SENTENCE_SINGLE_CHARS = setOf(
            'は', 'が', 'を', 'に', 'へ', 'と', 'で', 'も', 'し', 'て', 'ば',
        )
        private val MID_SENTENCE_PUNCTUATION = setOf('、', ',', '…')

        /** Classifies whether [transcript] ends in a complete utterance, mid-sentence particle/conjunction, or neutral form. */
        fun classifyTranscriptEnding(transcript: String): TranscriptEnding {
            val trimmed = transcript.trim()
            if (trimmed.isEmpty()) return TranscriptEnding.NEUTRAL

            if (trimmed.endsWith("...") || trimmed.last() in MID_SENTENCE_PUNCTUATION) {
                return TranscriptEnding.MID_SENTENCE
            }
            if (trimmed.last() in COMPLETE_PUNCTUATION) {
                return TranscriptEnding.COMPLETE
            }
            if (trimmed in COMPLETE_EXACT || COMPLETE_SUFFIXES.any { trimmed.endsWith(it) }) {
                return TranscriptEnding.COMPLETE
            }
            if (MID_SENTENCE_SUFFIXES.any { trimmed.endsWith(it) }) {
                return TranscriptEnding.MID_SENTENCE
            }
            if (trimmed.last() in MID_SENTENCE_SINGLE_CHARS) {
                return TranscriptEnding.MID_SENTENCE
            }
            if (trimmed.last() in COMPLETE_SINGLE_CHARS) {
                return TranscriptEnding.COMPLETE
            }
            return TranscriptEnding.NEUTRAL
        }

        /** Returns the target total silence wait (recognizer silence + app grace) for [ending]. */
        fun targetTotalSilenceMs(ending: TranscriptEnding): Long = when (ending) {
            TranscriptEnding.COMPLETE -> TARGET_COMPLETE_SILENCE_MS
            TranscriptEnding.MID_SENTENCE -> TARGET_INCOMPLETE_SILENCE_MS
            TranscriptEnding.NEUTRAL -> TARGET_NEUTRAL_SILENCE_MS
        }

        /**
         * Computes the clamped app-side grace period in `[MIN_GRACE_MS, MAX_GRACE_MS]` from the transcript ending
         * and [observedSilenceMs] (falling back to [POSSIBLY_COMPLETE_SILENCE_MS] when no activity timestamp was observed).
         */
        fun computeGracePeriodMs(transcript: String, observedSilenceMs: Long? = null): Long {
            val targetMs = targetTotalSilenceMs(classifyTranscriptEnding(transcript))
            val observedMs = (observedSilenceMs ?: POSSIBLY_COMPLETE_SILENCE_MS)
                .coerceIn(0L, MAX_OBSERVED_SILENCE_MS)
            return (targetMs - observedMs).coerceIn(MIN_GRACE_MS, MAX_GRACE_MS)
        }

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
        /** Hold [mergedText] for [graceMs] (derived from [ending] and observed silence) while listening for continuation speech. */
        data class StartGracePeriod(
            val mergedText: String,
            val graceMs: Long,
            val ending: TranscriptEnding,
        ) : FinalAction()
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
        /** Continuation recognizer failed after grace was cancelled or placed on provisional hold; send accumulated text instead of losing it. */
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
    var provisionalGraceHold: Boolean = false
        private set
    var continuationActive: Boolean = false
        private set

    private var graceStartedAtMs: Long = 0L
    private var graceReadyForSpeech: Boolean = false
    private var rmsBaseline: Float? = null
    private var rmsLoudStreak: Int = 0
    private var rmsLoudStartedAtMs: Long = 0L

    private var lastPartialText: String = ""
    private var lastPartialChangeMs: Long? = null
    private var activeNoiseFloor: Float? = null
    private var activeRmsSamples: Int = 0
    private var activeRmsMin: Float = 0f
    private var activeRmsMax: Float = 0f
    private var activeLoudStreak: Int = 0
    private var lastVoiceActiveMs: Long? = null
    private var lastVoiceRawMs: Long? = null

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
        provisionalGraceHold = false
        continuationActive = false
        resetTurnActivity()
        resetGraceRms(seedBaseline = null)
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
        provisionalGraceHold = false
        continuationActive = false
        resetTurnActivity()
        resetGraceRms(seedBaseline = null)
    }

    fun onReadyForSpeech() {
        if (inGracePeriod) graceReadyForSpeech = true
    }

    /**
     * Handles speech onset (`onBeginningOfSpeech`) during the grace period.
     * Places the grace countdown on a single bounded [PROVISIONAL_HOLD_MS] hold pending partial text confirmation
     * and returns the hold duration in milliseconds, or null if not in grace or already on provisional hold.
     */
    fun onBeginningOfSpeech(): Long? {
        if (!inGracePeriod || provisionalGraceHold) return null
        provisionalGraceHold = true
        seedActiveNoiseFloorFromGrace()
        resetGraceRmsStreak()
        return PROVISIONAL_HOLD_MS
    }

    /**
     * Evaluates an RMS level update:
     * - Outside grace (and during provisional hold), tracks a rolling noise floor and relative voice activity
     *   (`noiseFloor + RMS_VOICE_DELTA_DB` with [RMS_VOICE_HANGOVER_MS] hangover) for silence back-calculation.
     * - During grace, after [onReadyForSpeech] or [RMS_WARMUP_MS], sustained rise above the relative noise floor
     *   for [RMS_SUSTAINED_MS] and at least [RMS_CONSECUTIVE_REQUIRED] samples returns [PROVISIONAL_HOLD_MS] once
     *   to hold auto-send until partial text confirms continuation.
     */
    fun onRmsChanged(rms: Float, nowMs: Long): Long? {
        if (!rms.isFinite()) return null
        if (!inGracePeriod) {
            if (sessionActive) {
                recordActiveRms(rms, nowMs)
            }
            return null
        }
        if (provisionalGraceHold) {
            recordActiveRms(rms, nowMs)
            return null
        }
        if (!graceReadyForSpeech && nowMs - graceStartedAtMs < RMS_WARMUP_MS) {
            val baseline = rmsBaseline
            if (baseline == null) {
                if (rms < RMS_SPEECH_THRESHOLD_DB) rmsBaseline = rms
            } else if (rms < baseline) {
                rmsBaseline = baseline * 0.5f + rms * 0.5f
            }
            return null
        }
        val baseline = rmsBaseline
        val threshold = if (baseline == null) RMS_SPEECH_THRESHOLD_DB
                        else baseline + RMS_VOICE_DELTA_DB
        if (rms >= threshold) {
            if (rmsLoudStreak == 0) {
                rmsLoudStartedAtMs = nowMs
            }
            rmsLoudStreak++
            val sustainedMs = nowMs - rmsLoudStartedAtMs
            if (rmsLoudStreak >= RMS_CONSECUTIVE_REQUIRED && sustainedMs >= RMS_SUSTAINED_MS) {
                provisionalGraceHold = true
                seedActiveNoiseFloorFromGrace(voiceNowMs = nowMs, speechRms = rms)
                resetGraceRmsStreak()
                return PROVISIONAL_HOLD_MS
            }
        } else {
            resetGraceRmsStreak()
            rmsBaseline = when {
                baseline == null -> rms
                rms < baseline -> baseline * 0.5f + rms * 0.5f
                else -> baseline * 0.85f + rms * 0.15f
            }
        }
        return null
    }

    fun onPartialResult(partial: String, nowMs: Long? = null): PartialResult {
        val trimmed = partial.trim()
        if (trimmed.isEmpty()) {
            // Do not wipe accumulated text or cancel grace on an empty partial callback.
            val display = if (accumulatedTranscript.isEmpty()) "" else null
            return PartialResult(displayText = display, cancelledGrace = false)
        }
        emptyNoMatchCount = 0
        val cancelledGrace = if (inGracePeriod) {
            inGracePeriod = false
            provisionalGraceHold = false
            seedActiveNoiseFloorFromGrace()
            resetGraceRms(seedBaseline = null)
            true
        } else {
            false
        }
        if (trimmed != lastPartialText) {
            lastPartialText = trimmed
            if (nowMs != null) {
                lastPartialChangeMs = nowMs
            }
        }
        val display = if (accumulatedTranscript.isEmpty()) partial else mergeTranscripts(accumulatedTranscript, partial)
        return PartialResult(displayText = display, cancelledGrace = cancelledGrace)
    }

    fun onFinalResult(text: String, autoSendEnabled: Boolean, nowMs: Long): FinalAction {
        markRecognizerEnded(nowMs)
        val trimmed = text.trim()
        val hadAccumulated = accumulatedTranscript.isNotEmpty()
        val merged = mergeTranscripts(accumulatedTranscript, text)
        val lastActivityMs = currentLastActivityMs()
        val carryNoiseFloor = if (activeRmsSamples >= 2) activeNoiseFloor else null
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

        val observedSilenceMs = lastActivityMs?.let { (nowMs - it).coerceIn(0L, MAX_OBSERVED_SILENCE_MS) }
        val ending = classifyTranscriptEnding(merged)
        val graceMs = computeGracePeriodMs(merged, observedSilenceMs)

        accumulatedTranscript = merged
        inGracePeriod = true
        provisionalGraceHold = false
        continuationActive = true
        graceStartedAtMs = nowMs
        graceReadyForSpeech = false
        resetTurnActivity()
        resetGraceRms(seedBaseline = carryNoiseFloor)
        return FinalAction.StartGracePeriod(mergedText = merged, graceMs = graceMs, ending = ending)
    }

    /** Called when the grace timer (or provisional hold) fires without resumed speech. Returns the accumulated transcript to send. */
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
        if (inGracePeriod && !provisionalGraceHold) {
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

    private fun recordActiveRms(rms: Float, nowMs: Long) {
        activeRmsSamples++
        if (activeRmsSamples == 1) {
            activeRmsMin = rms
            activeRmsMax = rms
            activeNoiseFloor = rms
            return
        }
        if (rms < activeRmsMin) activeRmsMin = rms
        if (rms > activeRmsMax) activeRmsMax = rms
        val floor = activeNoiseFloor ?: rms
        val threshold = floor + RMS_VOICE_DELTA_DB
        if (rms >= threshold) {
            val prevRaw = lastVoiceRawMs
            val inHangover = prevRaw != null && nowMs >= prevRaw && (nowMs - prevRaw) <= RMS_VOICE_HANGOVER_MS
            activeLoudStreak++
            if (inHangover || activeLoudStreak >= RMS_CONSECUTIVE_REQUIRED) {
                lastVoiceActiveMs = nowMs
                lastVoiceRawMs = nowMs
            }
        } else {
            activeLoudStreak = 0
            activeNoiseFloor = if (rms < floor) floor * 0.5f + rms * 0.5f else floor * 0.92f + rms * 0.08f
        }
    }

    private fun currentLastActivityMs(): Long? {
        val rmsHasVariance = activeRmsSamples >= 2 && (activeRmsMax - activeRmsMin) >= RMS_MIN_VARIANCE_DB
        val voiceMs = if (rmsHasVariance) lastVoiceActiveMs else null
        val partialMs = lastPartialChangeMs
        return when {
            voiceMs != null && partialMs != null -> maxOf(voiceMs, partialMs)
            voiceMs != null -> voiceMs
            else -> partialMs
        }
    }

    private fun seedActiveNoiseFloorFromGrace(voiceNowMs: Long? = null, speechRms: Float? = null) {
        val baseline = rmsBaseline
        if (activeRmsSamples == 0 && baseline != null) {
            activeNoiseFloor = baseline
            activeRmsMin = baseline
            activeRmsMax = baseline
            activeRmsSamples = 1
        }
        if (speechRms != null && activeRmsSamples > 0) {
            if (speechRms < activeRmsMin) activeRmsMin = speechRms
            if (speechRms > activeRmsMax) activeRmsMax = speechRms
            activeRmsSamples++
        }
        if (voiceNowMs != null) {
            lastVoiceActiveMs = voiceNowMs
            lastVoiceRawMs = voiceNowMs
        }
    }

    private fun resetTurnActivity() {
        lastPartialText = ""
        lastPartialChangeMs = null
        activeNoiseFloor = null
        activeRmsSamples = 0
        activeRmsMin = 0f
        activeRmsMax = 0f
        activeLoudStreak = 0
        lastVoiceActiveMs = null
        lastVoiceRawMs = null
    }

    private fun resetGraceRms(seedBaseline: Float?) {
        rmsBaseline = seedBaseline
        resetGraceRmsStreak()
    }

    private fun resetGraceRmsStreak() {
        rmsLoudStreak = 0
        rmsLoudStartedAtMs = 0L
    }
}
