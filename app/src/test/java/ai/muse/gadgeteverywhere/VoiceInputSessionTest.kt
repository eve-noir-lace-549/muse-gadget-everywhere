package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for voice input grace-period merging and error-11 auto-retry logic. */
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
            VoiceInputSession.ErrorAction.Retry(attempt = 1, maxRetries = 2),
            s.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = false),
        )
        assertEquals(
            VoiceInputSession.ErrorAction.Retry(attempt = 2, maxRetries = 2),
            s.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = false),
        )
        // Third consecutive error 11 must stop retrying and show the error.
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_SERVER_DISCONNECTED),
            s.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = false),
        )
        assertFalse(s.listenRequested)
        assertEquals(0, s.retryCount)
    }

    @Test fun error11DoesNotRetryWhenNotRequestedOrUserStopped() {
        val idle = VoiceInputSession()
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_SERVER_DISCONNECTED),
            idle.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = true),
        )

        val stopped = VoiceInputSession()
        stopped.beginNewListen()
        stopped.markUserStopped()
        assertEquals(
            VoiceInputSession.ErrorAction.ShowError(VoiceInputSession.ERROR_SERVER_DISCONNECTED),
            stopped.onError(VoiceInputSession.ERROR_SERVER_DISCONNECTED, autoSendEnabled = true),
        )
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
            VoiceInputSession.ErrorAction.Retry(1, 2),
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
