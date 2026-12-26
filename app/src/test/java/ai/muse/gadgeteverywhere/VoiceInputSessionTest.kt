package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for voice input grace-period merging, recognizer start gap, error 7 handling, and error 8 / 11 retry logic. */
class VoiceInputSessionTest {
    @Test fun endpointingAndGraceTimingsMatchConfiguredThresholds() {
        assertEquals(4500L, VoiceInputSession.COMPLETE_SILENCE_MS)
        assertEquals(4000L, VoiceInputSession.POSSIBLY_COMPLETE_SILENCE_MS)
        assertEquals(4000L, VoiceInputSession.MIN_SPEECH_LENGTH_MS)
        assertEquals(2200L, VoiceInputSession.GRACE_PERIOD_MS)
        assertTrue(VoiceInputSession.COMPLETE_SILENCE_MS >= VoiceInputSession.POSSIBLY_COMPLETE_SILENCE_MS)
        assertTrue(VoiceInputSession.GRACE_PERIOD_MS > VoiceInputSession.MIN_RECOGNIZER_GAP_MS + VoiceInputSession.RMS_WARMUP_MS)
    }

    @Test fun normalizeSessionIdReturnsNullWhenBlankAndTrimsValidIds() {
        assertNull(VoiceInputSession.normalizeSessionId(null))
        assertNull(VoiceInputSession.normalizeSessionId(""))
        assertNull(VoiceInputSession.normalizeSessionId("   \t\n  "))
        assertEquals("side-chat-1", VoiceInputSession.normalizeSessionId("side-chat-1"))
        assertEquals("550e8400-e29b-41d4-a716-446655440000", VoiceInputSession.normalizeSessionId("  550e8400-e29b-41d4-a716-446655440000 \n"))
    }

    @Test fun mergeTranscriptsJoinsCjkWithoutSpaceAndLatinWithSpace() {
        assertEquals("明日の天気と週末の予定", VoiceInputSession.mergeTranscripts("明日の天気と", "週末の予定"))
        assertEquals("明日、東京に行く", VoiceInputSession.mergeTranscripts("明日、", "東京に行く"))
        assertEquals("check the weather for tomorrow", VoiceInputSession.mergeTranscripts("check the weather", "for tomorrow"))
        assertEquals("明日の Muse", VoiceInputSession.mergeTranscripts("明日の", "Muse"))
        assertEquals("hello", VoiceInputSession.mergeTranscripts("", "  hello  "))
        assertEquals("hello", VoiceInputSession.mergeTranscripts("hello", "   "))
    }

    @Test fun autoSendOffShowsReviewImmediatelyWithoutGracePeriod() {
        val s = VoiceInputSession()
        s.beginNewListen()

        val partial = s.onPartialResult("hello")
        assertEquals("hello", partial.displayText)
        assertFalse(partial.cancelledGrace)

        val action = s.onFinalResult("hello world", autoSendEnabled = false, nowMs = 1000L)
        assertEquals(VoiceInputSession.FinalAction.ShowReview("hello world"), action)
        assertFalse(s.inGracePeriod)
        assertFalse(s.continuationActive)
        assertFalse(s.listenRequested)
    }

    @Test fun autoSendOnEntersGracePeriodAndSendsOnExpiry() {
        val s = VoiceInputSession()
        s.beginNewListen()

        val action = s.onFinalResult("今日の天気を教えて", autoSendEnabled = true, nowMs = 1000L)
        assertEquals(VoiceInputSession.FinalAction.StartGracePeriod("今日の天気を教えて"), action)
        assertTrue(s.inGracePeriod)
        assertTrue(s.continuationActive)

        val toSend = s.onGraceExpired()
        assertEquals("今日の天気を教えて", toSend)
        assertFalse(s.inGracePeriod)
        assertFalse(s.continuationActive)
        assertFalse(s.listenRequested)
    }

    @Test fun resumedSpeechViaPartialCancelsGraceAndMergesTranscripts() {
        val s = VoiceInputSession()
        s.beginNewListen()

        assertEquals(
            VoiceInputSession.FinalAction.StartGracePeriod("明日の天気と"),
            s.onFinalResult("明日の天気と", autoSendEnabled = true, nowMs = 1000L),
        )
        assertTrue(s.inGracePeriod)

        // Blank partial during grace must neither cancel grace nor wipe text.
        val blankPartial = s.onPartialResult("   ")
        assertNull(blankPartial.displayText)
        assertFalse(blankPartial.cancelledGrace)
        assertTrue(s.inGracePeriod)

        // Non-blank partial cancels grace and merges with accumulated transcript.
        val partial = s.onPartialResult("週末の")
        assertTrue(partial.cancelledGrace)
        assertEquals("明日の天気と週末の", partial.displayText)
        assertFalse(s.inGracePeriod)
        assertTrue(s.continuationActive)

        // Subsequent partial updates merged preview without re-triggering cancel.
        val partial2 = s.onPartialResult("週末の予定")
        assertFalse(partial2.cancelledGrace)
        assertEquals("明日の天気と週末の予定", partial2.displayText)

        // Second final result merges cleanly and starts a fresh grace period.
        val secondFinal = s.onFinalResult("週末の予定も教えて", autoSendEnabled = true, nowMs = 3500L)
        assertEquals(VoiceInputSession.FinalAction.StartGracePeriod("明日の天気と週末の予定も教えて"), secondFinal)
        assertTrue(s.inGracePeriod)

        assertEquals("明日の天気と週末の予定も教えて", s.onGraceExpired())
    }

    @Test fun beginningOfSpeechCancelsGracePeriod() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onFinalResult("hello", autoSendEnabled = true, nowMs = 1000L)
        assertTrue(s.inGracePeriod)

        assertTrue(s.onBeginningOfSpeech())
        assertFalse(s.inGracePeriod)
        assertFalse(s.onBeginningOfSpeech())

        val second = s.onFinalResult("world", autoSendEnabled = true, nowMs = 2500L)
        assertEquals(VoiceInputSession.FinalAction.StartGracePeriod("hello world"), second)
    }

    @Test fun rmsSpeechCancelsGraceOnlyAfterWarmupAndSustainedRise() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onFinalResult("電気をつけて", autoSendEnabled = true, nowMs = 1000L)

        // Pop during warmup (< 150ms before readyForSpeech) does not cancel grace.
        assertFalse(s.onRmsChanged(8.0f, nowMs = 1050L))
        assertFalse(s.onRmsChanged(8.0f, nowMs = 1100L))
        assertTrue(s.inGracePeriod)

        // Quiet ambient noise after warmup establishes baseline and does not cancel grace.
        assertFalse(s.onRmsChanged(0.5f, nowMs = 1200L))
        assertFalse(s.onRmsChanged(1.5f, nowMs = 1250L))
        assertFalse(s.onRmsChanged(3.0f, nowMs = 1300L))
        assertTrue(s.inGracePeriod)

        // Single brief loud spike does not cancel grace.
        assertFalse(s.onRmsChanged(6.5f, nowMs = 1350L))
        assertFalse(s.onRmsChanged(1.0f, nowMs = 1400L))
        assertTrue(s.inGracePeriod)

        // Two consecutive speech-level samples cancel grace.
        assertFalse(s.onRmsChanged(5.5f, nowMs = 1450L))
        assertTrue(s.onRmsChanged(6.2f, nowMs = 1500L))
        assertFalse(s.inGracePeriod)
    }

    @Test fun rmsAfterReadyForSpeechCancelsWithoutWaitingForWarmup() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onFinalResult("hello", autoSendEnabled = true, nowMs = 1000L)
        s.onReadyForSpeech()

        assertFalse(s.onRmsChanged(6.0f, nowMs = 1020L))
        assertTrue(s.onRmsChanged(6.5f, nowMs = 1050L))
        assertFalse(s.inGracePeriod)
    }

    @Test fun continuationErrorDuringGraceIsIgnoredSoGraceTimerStillSends() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onFinalResult("タイマーをセット", autoSendEnabled = true, nowMs = 1000L)

        assertEquals(
            VoiceInputSession.ErrorAction.IgnoreDuringGrace,
            s.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = true),
        )
        assertTrue(s.inGracePeriod)
        assertEquals("タイマーをセット", s.onGraceExpired())
    }

    @Test fun continuationErrorAfterGraceCancelledSendsAccumulatedOrMergedPartialTranscript() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onFinalResult("音楽をかけて", autoSendEnabled = true, nowMs = 1000L)
        assertTrue(s.onBeginningOfSpeech())

        // No match (7) after false trigger must still deliver accumulated transcript.
        assertEquals(
            VoiceInputSession.ErrorAction.FinishWithAccumulated("音楽をかけて"),
            s.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = true),
        )
        assertFalse(s.continuationActive)
        assertEquals("", s.accumulatedTranscript)

        // If continuation produced a partial before error 7, preserve and send the merged transcript.
        s.beginNewListen()
        s.onFinalResult("明日の天気と", autoSendEnabled = true, nowMs = 2000L)
        val partial = s.onPartialResult("週末の予定")
        assertTrue(partial.cancelledGrace)
        assertEquals("明日の天気と週末の予定", partial.displayText)
        assertEquals(
            VoiceInputSession.ErrorAction.FinishWithAccumulated("明日の天気と週末の予定"),
            s.onError(
                VoiceInputSession.ERROR_NO_MATCH,
                autoSendEnabled = true,
                nowMs = 3000L,
                currentTranscript = partial.displayText!!,
            ),
        )
    }

    @Test fun continuationEmptyFinalResultSendsAccumulatedTranscriptNow() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onFinalResult("おはよう", autoSendEnabled = true, nowMs = 1000L)
        assertTrue(s.onBeginningOfSpeech())

        assertEquals(
            VoiceInputSession.FinalAction.SendNow("おはよう"),
            s.onFinalResult("  ", autoSendEnabled = true, nowMs = 2000L),
        )
        assertFalse(s.inGracePeriod)
        assertFalse(s.continuationActive)
    }

    @Test fun error11RetriesUpToMaxTwoTimesWhenListeningWasRequested() {
        val s = VoiceInputSession()
        s.beginNewListen()

        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_SERVER_DISCONNECTED,
                attempt = 1,
                maxRetries = 2,
                delayMs = VoiceInputSession.RETRY_DELAY_MS,
            ),
            s.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = false, nowMs = 1000L),
        )
        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_SERVER_DISCONNECTED,
                attempt = 2,
                maxRetries = 2,
                delayMs = VoiceInputSession.RETRY_DELAY_MS,
            ),
            s.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = false, nowMs = 1600L),
        )
        // Third consecutive error 11 must stop retrying and show the error.
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_SERVER_DISCONNECTED),
            s.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = false, nowMs = 2200L),
        )
        assertFalse(s.listenRequested)
        assertEquals(0, s.retryCount)
    }

    @Test fun error8RetriesUpToFourTimesWithGrowingBackoff() {
        val s = VoiceInputSession()
        s.beginNewListen()

        assertEquals(listOf(1500L, 3000L, 5000L, 8000L), VoiceInputSession.RETRY_BUSY_DELAYS_MS.toList())
        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_RECOGNIZER_BUSY,
                attempt = 1,
                maxRetries = 4,
                delayMs = 1500L,
            ),
            s.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true, nowMs = 1000L),
        )
        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_RECOGNIZER_BUSY,
                attempt = 2,
                maxRetries = 4,
                delayMs = 3000L,
            ),
            s.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true, nowMs = 2500L),
        )
        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_RECOGNIZER_BUSY,
                attempt = 3,
                maxRetries = 4,
                delayMs = 5000L,
            ),
            s.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true, nowMs = 5500L),
        )
        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_RECOGNIZER_BUSY,
                attempt = 4,
                maxRetries = 4,
                delayMs = 8000L,
            ),
            s.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true, nowMs = 10500L),
        )
        // Fifth consecutive error 8 stops retrying and shows the error.
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_RECOGNIZER_BUSY),
            s.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true, nowMs = 18500L),
        )
        assertFalse(s.listenRequested)
        assertEquals(0, s.retryCount)
        assertEquals(0, s.busyRetryCount)
    }

    @Test fun error8AndError11ShareSessionMaxFourBudgetWhileKeepingError11CappedAtTwo() {
        // Error 11 consumes from the shared 4-retry session budget while remaining capped at 2 at 600ms.
        val s = VoiceInputSession()
        s.beginNewListen()

        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_SERVER_DISCONNECTED,
                attempt = 1,
                maxRetries = 2,
                delayMs = VoiceInputSession.RETRY_DELAY_MS,
            ),
            s.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = true, nowMs = 1000L),
        )
        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_SERVER_DISCONNECTED,
                attempt = 2,
                maxRetries = 2,
                delayMs = VoiceInputSession.RETRY_DELAY_MS,
            ),
            s.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = true, nowMs = 1600L),
        )
        // Remaining 2 session slots can still be used by error 8 with its own growing backoff starting at 1.5s.
        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_RECOGNIZER_BUSY,
                attempt = 3,
                maxRetries = 4,
                delayMs = 1500L,
            ),
            s.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true, nowMs = 2200L),
        )
        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_RECOGNIZER_BUSY,
                attempt = 4,
                maxRetries = 4,
                delayMs = 3000L,
            ),
            s.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true, nowMs = 3700L),
        )
        // Total session budget (4) is now exhausted.
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_RECOGNIZER_BUSY),
            s.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true, nowMs = 6700L),
        )
        assertFalse(s.listenRequested)
        assertEquals(0, s.retryCount)
        assertEquals(0, s.disconnectedRetryCount)

        // Reverse order: 3x error 8 + 1x error 11 exhausts the shared 4-retry session budget.
        val s2 = VoiceInputSession()
        s2.beginNewListen()
        assertEquals(1500L, (s2.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true) as VoiceInputSession.ErrorAction.Retry).delayMs)
        assertEquals(3000L, (s2.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true) as VoiceInputSession.ErrorAction.Retry).delayMs)
        assertEquals(5000L, (s2.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true) as VoiceInputSession.ErrorAction.Retry).delayMs)
        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_SERVER_DISCONNECTED,
                attempt = 1,
                maxRetries = 2,
                delayMs = VoiceInputSession.RETRY_DELAY_MS,
            ),
            s2.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = true),
        )
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_SERVER_DISCONNECTED),
            s2.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = true),
        )
    }

    @Test fun error8And11DoNotRetryWhenNotRequestedOrUserStopped() {
        val idle = VoiceInputSession()
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_SERVER_DISCONNECTED),
            idle.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = true),
        )
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_RECOGNIZER_BUSY),
            idle.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true),
        )

        val stopped = VoiceInputSession()
        stopped.beginNewListen()
        stopped.markUserStopped()
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_SERVER_DISCONNECTED),
            stopped.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = true),
        )

        val stoppedBusy = VoiceInputSession()
        stoppedBusy.beginNewListen()
        stoppedBusy.markUserStopped()
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_RECOGNIZER_BUSY),
            stoppedBusy.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true),
        )
    }

    @Test fun error8DuringGraceIsIgnoredSoGraceTimerStillSends() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onFinalResult("おはよう", autoSendEnabled = true, nowMs = 1000L)

        assertEquals(
            VoiceInputSession.ErrorAction.IgnoreDuringGrace,
            s.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true, nowMs = 1450L),
        )
        assertTrue(s.inGracePeriod)
        assertEquals("おはよう", s.onGraceExpired())
    }

    @Test fun minimumRecognizerGapEnforcedAfterEndErrorAndSurvivesCancel() {
        val s = VoiceInputSession()
        // Fresh session has no prior end timestamp -> zero delay.
        assertEquals(0L, s.remainingStartGapMs(1000L))

        // After final result, enforces 400ms gap even across cancel/beginNewListen.
        s.beginNewListen()
        s.onFinalResult("hello", autoSendEnabled = false, nowMs = 1000L)
        assertEquals(400L, s.remainingStartGapMs(1000L))
        assertEquals(250L, s.remainingStartGapMs(1150L))
        assertEquals(0L, s.remainingStartGapMs(1400L))

        // After an error, enforces 400ms gap for the next listen attempt.
        s.beginNewListen()
        s.onError(7, autoSendEnabled = false, nowMs = 2000L)
        s.beginNewListen()
        assertEquals(300L, s.remainingStartGapMs(2100L))
        assertEquals(0L, s.remainingStartGapMs(2400L))

        // Explicit markRecognizerEnded (e.g. manual cancel) also updates the cooldown.
        s.markRecognizerEnded(3000L)
        s.cancel()
        assertEquals(150L, s.remainingStartGapMs(3250L))
        assertEquals(0L, s.remainingStartGapMs(3500L))
    }

    @Test fun delayedContinuationStartResetsRmsWarmupReference() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onFinalResult("電気をつけて", autoSendEnabled = true, nowMs = 1000L)
        // Continuation starts after the 400ms recognizer cooldown gap.
        s.onContinuationStarted(1400L)

        // Pop 50ms after continuation mic opens (< 150ms warmup) does not cancel grace.
        assertFalse(s.onRmsChanged(8.0f, nowMs = 1450L))
        assertFalse(s.onRmsChanged(8.0f, nowMs = 1500L))
        assertTrue(s.inGracePeriod)

        // Sustained speech after warmup cancels grace.
        assertFalse(s.onRmsChanged(6.0f, nowMs = 1560L))
        assertTrue(s.onRmsChanged(6.5f, nowMs = 1600L))
        assertFalse(s.inGracePeriod)
    }

    @Test fun error7ManualModeKeepsCurrentBehavior() {
        val s = VoiceInputSession()
        s.beginNewListen()
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_NO_MATCH),
            s.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = false, currentTranscript = ""),
        )
        assertFalse(s.listenRequested)

        // Even with a non-empty transcript, manual mode (auto-send OFF) does not auto-send on error 7.
        s.beginNewListen()
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_NO_MATCH),
            s.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = false, currentTranscript = "partial text"),
        )
        assertFalse(s.listenRequested)
    }

    @Test fun error7WithNonEmptyTranscriptAndAutoSendOnSendsPartial() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onPartialResult("明日の天気")

        assertEquals(
            VoiceInputSession.ErrorAction.SendPartial("明日の天気"),
            s.onError(
                VoiceInputSession.ERROR_NO_MATCH,
                autoSendEnabled = true,
                nowMs = 1000L,
                currentTranscript = "  明日の天気  ",
            ),
        )
        assertFalse(s.sessionActive)
        assertFalse(s.listenRequested)

        // Still sends a non-empty partial if user tapped "Finish listening" before error 7 arrived.
        s.beginNewListen()
        s.onPartialResult("電気をつけて")
        s.markUserStopped()
        assertEquals(
            VoiceInputSession.ErrorAction.SendPartial("電気をつけて"),
            s.onError(
                VoiceInputSession.ERROR_NO_MATCH,
                autoSendEnabled = true,
                nowMs = 2000L,
                currentTranscript = "電気をつけて",
            ),
        )

        // Idle/cancelled session must not send stale transcript on stray error 7.
        val idle = VoiceInputSession()
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_NO_MATCH),
            idle.onError(
                VoiceInputSession.ERROR_NO_MATCH,
                autoSendEnabled = true,
                currentTranscript = "stale",
            ),
        )
    }

    @Test fun error7EmptyWithAutoSendArmedRestartsUpToThreeTimesThenStops() {
        val s = VoiceInputSession()
        s.beginNewListen()

        assertEquals(
            VoiceInputSession.ErrorAction.RestartNoMatch(attempt = 1, maxRestarts = 3, delayMs = 800L),
            s.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = true, nowMs = 1000L, currentTranscript = ""),
        )
        assertEquals(
            VoiceInputSession.ErrorAction.RestartNoMatch(attempt = 2, maxRestarts = 3, delayMs = 800L),
            s.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = true, nowMs = 1800L, currentTranscript = "   "),
        )
        assertEquals(
            VoiceInputSession.ErrorAction.RestartNoMatch(attempt = 3, maxRestarts = 3, delayMs = 800L),
            s.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = true, nowMs = 2600L, currentTranscript = ""),
        )
        // Fourth consecutive empty error 7 shows the error and stops.
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_NO_MATCH),
            s.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = true, nowMs = 3400L, currentTranscript = ""),
        )
        assertFalse(s.listenRequested)
        assertEquals(0, s.emptyNoMatchCount)
    }

    @Test fun error7EmptyDoesNotRestartWhenIdleOrUserStoppedAndResetsAfterSpeech() {
        val idle = VoiceInputSession()
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_NO_MATCH),
            idle.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = true, currentTranscript = ""),
        )

        val stopped = VoiceInputSession()
        stopped.beginNewListen()
        stopped.markUserStopped()
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_NO_MATCH),
            stopped.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = true, currentTranscript = ""),
        )

        // A non-empty partial after empty restarts resets the streak and sends on error 7.
        val s = VoiceInputSession()
        s.beginNewListen()
        assertEquals(
            VoiceInputSession.ErrorAction.RestartNoMatch(attempt = 1, maxRestarts = 3, delayMs = 800L),
            s.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = true, currentTranscript = ""),
        )
        assertEquals(1, s.emptyNoMatchCount)
        s.onPartialResult("おはよう")
        assertEquals(0, s.emptyNoMatchCount)
        assertEquals(
            VoiceInputSession.ErrorAction.SendPartial("おはよう"),
            s.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = true, currentTranscript = "おはよう"),
        )
    }

    @Test fun error7EmptyRestartBudgetIsIndependentFromError8RetryBudget() {
        val s = VoiceInputSession()
        s.beginNewListen()

        assertEquals(
            VoiceInputSession.ErrorAction.RestartNoMatch(attempt = 1, maxRestarts = 3, delayMs = 800L),
            s.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = true, currentTranscript = ""),
        )
        assertEquals(0, s.retryCount)
        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_RECOGNIZER_BUSY,
                attempt = 1,
                maxRetries = 4,
                delayMs = 1500L,
            ),
            s.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true, currentTranscript = ""),
        )
        assertEquals(1, s.emptyNoMatchCount)
        assertEquals(1, s.retryCount)
    }

    @Test fun cancelClearsGraceAndRetryState() {
        val s = VoiceInputSession()
        s.beginNewListen()
        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_SERVER_DISCONNECTED,
                attempt = 1,
                maxRetries = 2,
                delayMs = VoiceInputSession.RETRY_DELAY_MS,
            ),
            s.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = true),
        )
        assertEquals(
            VoiceInputSession.ErrorAction.RestartNoMatch(attempt = 1, maxRestarts = 3, delayMs = 800L),
            s.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = true, currentTranscript = ""),
        )
        s.onFinalResult("テスト", autoSendEnabled = true, nowMs = 1000L)
        assertTrue(s.inGracePeriod)

        s.cancel()
        assertFalse(s.inGracePeriod)
        assertFalse(s.continuationActive)
        assertFalse(s.listenRequested)
        assertFalse(s.sessionActive)
        assertEquals(0, s.retryCount)
        assertEquals(0, s.busyRetryCount)
        assertEquals(0, s.disconnectedRetryCount)
        assertEquals(0, s.emptyNoMatchCount)
        assertEquals("", s.accumulatedTranscript)
    }
}
