package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for voice input grace-period merging, recognizer start gap, and error 8 / 11 auto-retry logic. */
class VoiceInputSessionTest {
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

    @Test fun continuationErrorAfterGraceCancelledSendsAccumulatedTranscript() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onFinalResult("音楽をかけて", autoSendEnabled = true, nowMs = 1000L)
        assertTrue(s.onBeginningOfSpeech())

        // No match (7) after false trigger must still deliver accumulated transcript.
        assertEquals(
            VoiceInputSession.ErrorAction.FinishWithAccumulated("音楽をかけて"),
            s.onError(7, autoSendEnabled = true),
        )
        assertFalse(s.continuationActive)
        assertEquals("", s.accumulatedTranscript)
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

    @Test fun error8RetriesWithLongerDelayAndSharesMaxTwoRetryBudgetWithError11() {
        val s = VoiceInputSession()
        s.beginNewListen()

        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_RECOGNIZER_BUSY,
                attempt = 1,
                maxRetries = 2,
                delayMs = VoiceInputSession.RETRY_BUSY_DELAY_MS,
            ),
            s.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true, nowMs = 1000L),
        )
        assertEquals(1200L, VoiceInputSession.RETRY_BUSY_DELAY_MS)
        assertEquals(600L, VoiceInputSession.RETRY_DELAY_MS)

        // Second retry can be error 11 and consumes the same max-2 budget.
        assertEquals(
            VoiceInputSession.ErrorAction.Retry(
                error = VoiceInputSession.ERROR_SERVER_DISCONNECTED,
                attempt = 2,
                maxRetries = 2,
                delayMs = VoiceInputSession.RETRY_DELAY_MS,
            ),
            s.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = true, nowMs = 2200L),
        )

        // Third error (8) stops retrying and shows the error.
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_RECOGNIZER_BUSY),
            s.onError(VoiceInputSession.ERROR_RECOGNIZER_BUSY, autoSendEnabled = true, nowMs = 2800L),
        )
        assertFalse(s.listenRequested)
        assertEquals(0, s.retryCount)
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

    @Test fun error7DoesNotAutoRetry() {
        val s = VoiceInputSession()
        s.beginNewListen()
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(7),
            s.onError(7, autoSendEnabled = true),
        )
        assertFalse(s.listenRequested)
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
        s.onFinalResult("テスト", autoSendEnabled = true, nowMs = 1000L)
        assertTrue(s.inGracePeriod)

        s.cancel()
        assertFalse(s.inGracePeriod)
        assertFalse(s.continuationActive)
        assertFalse(s.listenRequested)
        assertEquals(0, s.retryCount)
        assertEquals("", s.accumulatedTranscript)
    }
}
