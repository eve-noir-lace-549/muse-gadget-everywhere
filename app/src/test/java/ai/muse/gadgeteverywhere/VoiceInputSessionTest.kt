package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for Japanese-aware adaptive grace, RMS/partial silence back-calculation, provisional hold, transcript merging, recognizer start gap, error 7 handling, and error 8 / 11 retry logic. */
class VoiceInputSessionTest {
    @Test fun endpointingAndGraceTimingsMatchConfiguredThresholds() {
        assertEquals(2000L, VoiceInputSession.COMPLETE_SILENCE_MS)
        assertEquals(1600L, VoiceInputSession.POSSIBLY_COMPLETE_SILENCE_MS)
        assertEquals(1200L, VoiceInputSession.MIN_SPEECH_LENGTH_MS)
        assertEquals(1500L, VoiceInputSession.GRACE_PERIOD_MS)
        assertEquals(2800L, VoiceInputSession.TARGET_COMPLETE_SILENCE_MS)
        assertEquals(3100L, VoiceInputSession.TARGET_NEUTRAL_SILENCE_MS)
        assertEquals(3600L, VoiceInputSession.TARGET_INCOMPLETE_SILENCE_MS)
        assertEquals(900L, VoiceInputSession.MIN_GRACE_MS)
        assertEquals(2000L, VoiceInputSession.MAX_GRACE_MS)
        assertEquals(1500L, VoiceInputSession.PROVISIONAL_HOLD_MS)
        assertTrue(VoiceInputSession.COMPLETE_SILENCE_MS >= VoiceInputSession.POSSIBLY_COMPLETE_SILENCE_MS)
        assertTrue(VoiceInputSession.MIN_GRACE_MS > VoiceInputSession.MIN_RECOGNIZER_GAP_MS + VoiceInputSession.RMS_WARMUP_MS)
        assertTrue(VoiceInputSession.GRACE_PERIOD_MS in VoiceInputSession.MIN_GRACE_MS..VoiceInputSession.MAX_GRACE_MS)
    }

    @Test fun classifyTranscriptEndingRecognizesCompleteMidSentenceAndNeutralForms() {
        val completeSamples = listOf(
            "明日の天気です",
            "ありがとうございます",
            "分かりました",
            "雨でした",
            "分かりません",
            "教えてください",
            "晴れでしょう",
            "行きましょう",
            "終わった",
            "晴れだ",
            "大丈夫ですよ",
            "いいですね",
            "天気はどうですか",
            "電気をつけて。",
            "明日雨？",
            "すごい！",
            "Are you ready?",
            "Done!",
            "Check the weather.",
            "はい",
            "いいえ",
            "こんにちは",
            "こんばんは",
            "ありがとう",
            "おはよう",
            "  明日の天気です  ",
        )
        for (sample in completeSamples) {
            assertEquals(
                "Expected COMPLETE for '$sample'",
                VoiceInputSession.TranscriptEnding.COMPLETE,
                VoiceInputSession.classifyTranscriptEnding(sample),
            )
        }

        val midSentenceSamples = listOf(
            "明日の天気は",
            "雨が",
            "電気を",
            "明日の朝に",
            "東京へ",
            "明日の天気と",
            "リビングで",
            "寒いから",
            "時間がないので",
            "雨だけど",
            "雨ですけど",
            "そうなんですが",
            "そうだけれど",
            "そうだけれども",
            "今日は雨だし",
            "電気をつけて",
            "明日の予定も",
            "雨が降れば",
            "行ったのに",
            "歩きながら",
            "もし晴れなら",
            "終わったら",
            "走ったり",
            "それとか",
            "昨日って",
            "えーと",
            "えっと",
            "明日の天気、",
            "明日の天気ですか、",
            "こんにちは、",
            "check the weather,",
            "えー…",
            "Wait...",
        )
        for (sample in midSentenceSamples) {
            assertEquals(
                "Expected MID_SENTENCE for '$sample'",
                VoiceInputSession.TranscriptEnding.MID_SENTENCE,
                VoiceInputSession.classifyTranscriptEnding(sample),
            )
        }

        val neutralSamples = listOf(
            "",
            "   ",
            "明日の天気",
            "タイマー",
            "check the weather",
            "どうしたの",
        )
        for (sample in neutralSamples) {
            assertEquals(
                "Expected NEUTRAL for '$sample'",
                VoiceInputSession.TranscriptEnding.NEUTRAL,
                VoiceInputSession.classifyTranscriptEnding(sample),
            )
        }
    }

    @Test fun computeGracePeriodMsAdjustsByEndingBackCalculationAndClamp() {
        // Without observed silence (falls back to POSSIBLY_COMPLETE_SILENCE_MS = 1600ms):
        assertEquals(1200L, VoiceInputSession.computeGracePeriodMs("明日の天気です", observedSilenceMs = null))
        assertEquals(1500L, VoiceInputSession.computeGracePeriodMs("明日の天気", observedSilenceMs = null))
        assertEquals(2000L, VoiceInputSession.computeGracePeriodMs("明日の天気は", observedSilenceMs = null))

        // Recognizer honored extras (~1800ms observed silence): total silence lands on 2.8s / 3.1s / 3.6s.
        assertEquals(1000L, VoiceInputSession.computeGracePeriodMs("明日の天気です", observedSilenceMs = 1800L))
        assertEquals(1300L, VoiceInputSession.computeGracePeriodMs("明日の天気", observedSilenceMs = 1800L))
        assertEquals(1800L, VoiceInputSession.computeGracePeriodMs("明日の天気は", observedSilenceMs = 1800L))

        // Backend ignored extras and cut early (~1200ms observed silence): grace expands up to maxGrace (2000ms).
        assertEquals(1600L, VoiceInputSession.computeGracePeriodMs("明日の天気です", observedSilenceMs = 1200L))
        assertEquals(1900L, VoiceInputSession.computeGracePeriodMs("明日の天気", observedSilenceMs = 1200L))
        assertEquals(2000L, VoiceInputSession.computeGracePeriodMs("明日の天気は", observedSilenceMs = 1200L))

        // Long recognizer wait (~2200ms observed silence): grace never drops below minGrace (900ms).
        assertEquals(900L, VoiceInputSession.computeGracePeriodMs("明日の天気です", observedSilenceMs = 2200L))
        assertEquals(900L, VoiceInputSession.computeGracePeriodMs("明日の天気", observedSilenceMs = 2200L))
        assertEquals(1400L, VoiceInputSession.computeGracePeriodMs("明日の天気は", observedSilenceMs = 2200L))

        // Negative or very large observed silence is clamped safely.
        assertEquals(2000L, VoiceInputSession.computeGracePeriodMs("明日の天気です", observedSilenceMs = -500L))
        assertEquals(900L, VoiceInputSession.computeGracePeriodMs("明日の天気は", observedSilenceMs = 5000L))
    }

    @Test fun partialResultTimingBackCalculatesGraceAndIgnoresDuplicatePartials() {
        val s = VoiceInputSession()
        s.beginNewListen()

        // Changed partials advance lastPartialChangeMs; duplicate partial does not.
        s.onPartialResult("明日の", nowMs = 1000L)
        s.onPartialResult("明日の天気です", nowMs = 1500L)
        s.onPartialResult("明日の天気です", nowMs = 2900L) // duplicate ignored

        // onFinalResult at 3300ms -> observedSilenceMs = 3300 - 1500 = 1800ms -> grace = 2800 - 1800 = 1000ms.
        val completeAction = s.onFinalResult("明日の天気です", autoSendEnabled = true, nowMs = 3300L)
        assertEquals(
            VoiceInputSession.FinalAction.StartGracePeriod(
                mergedText = "明日の天気です",
                graceMs = 1000L,
                ending = VoiceInputSession.TranscriptEnding.COMPLETE,
            ),
            completeAction,
        )

        // Mid-sentence utterance with early recognizer cutoff (1200ms silence) -> maxGrace 2000ms.
        val s2 = VoiceInputSession()
        s2.beginNewListen()
        s2.onPartialResult("明日の天気は", nowMs = 1000L)
        val midAction = s2.onFinalResult("明日の天気は", autoSendEnabled = true, nowMs = 2200L)
        assertEquals(
            VoiceInputSession.FinalAction.StartGracePeriod(
                mergedText = "明日の天気は",
                graceMs = 2000L,
                ending = VoiceInputSession.TranscriptEnding.MID_SENTENCE,
            ),
            midAction,
        )
    }

    @Test fun activeSpeechRmsTracksVoiceEndAndIgnoresFlatRms() {
        // Active speech RMS extends lastActivityMs past a lagging partial and works on negative dB scales.
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onPartialResult("明日の天気です", nowMs = 1000L)
        assertNull(s.onRmsChanged(-18.0f, nowMs = 500L))
        assertNull(s.onRmsChanged(-18.2f, nowMs = 600L))
        // Sustained voice above -18 + 6 = -12 dB at 1300..1500ms (with a brief 100ms syllable dip).
        assertNull(s.onRmsChanged(-10.0f, nowMs = 1200L))
        assertNull(s.onRmsChanged(-9.5f, nowMs = 1300L))
        assertNull(s.onRmsChanged(-16.0f, nowMs = 1400L)) // brief dip within 200ms hangover
        assertNull(s.onRmsChanged(-10.5f, nowMs = 1500L)) // hangover keeps voice active at 1500ms
        assertNull(s.onRmsChanged(-18.0f, nowMs = 1800L))

        // Final at 3100ms: max(voice=1500, partial=1000) = 1500 -> observedSilence = 1600 -> grace = 2800 - 1600 = 1200ms.
        val action = s.onFinalResult("明日の天気です", autoSendEnabled = true, nowMs = 3100L)
        assertEquals(
            VoiceInputSession.FinalAction.StartGracePeriod(
                mergedText = "明日の天気です",
                graceMs = 1200L,
                ending = VoiceInputSession.TranscriptEnding.COMPLETE,
            ),
            action,
        )

        // Flat RMS (constant 10.0 dB) must be ignored for both silence back-calculation and grace-period hold.
        val flat = VoiceInputSession()
        flat.beginNewListen()
        flat.onPartialResult("明日の天気です", nowMs = 1000L)
        assertNull(flat.onRmsChanged(10.0f, nowMs = 1200L))
        assertNull(flat.onRmsChanged(10.0f, nowMs = 2000L))
        assertNull(flat.onRmsChanged(10.0f, nowMs = 2600L))

        // Falls back to partial timing (2800 - 1000 = 1800ms silence -> 1000ms grace).
        val flatAction = flat.onFinalResult("明日の天気です", autoSendEnabled = true, nowMs = 2800L)
        assertEquals(
            VoiceInputSession.FinalAction.StartGracePeriod(
                mergedText = "明日の天気です",
                graceMs = 1000L,
                ending = VoiceInputSession.TranscriptEnding.COMPLETE,
            ),
            flatAction,
        )
        // Flat 10.0 dB during grace must NOT false-trigger provisional hold.
        flat.onReadyForSpeech()
        assertNull(flat.onRmsChanged(10.0f, nowMs = 3000L))
        assertNull(flat.onRmsChanged(10.0f, nowMs = 3100L))
        assertNull(flat.onRmsChanged(10.0f, nowMs = 3300L))
        assertFalse(flat.provisionalGraceHold)
        assertTrue(flat.inGracePeriod)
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
        assertEquals(
            VoiceInputSession.FinalAction.StartGracePeriod(
                mergedText = "今日の天気を教えて",
                graceMs = 2000L,
                ending = VoiceInputSession.TranscriptEnding.MID_SENTENCE,
            ),
            action,
        )
        assertTrue(s.inGracePeriod)
        assertFalse(s.provisionalGraceHold)
        assertTrue(s.continuationActive)

        val toSend = s.onGraceExpired()
        assertEquals("今日の天気を教えて", toSend)
        assertFalse(s.inGracePeriod)
        assertFalse(s.provisionalGraceHold)
        assertFalse(s.continuationActive)
        assertFalse(s.listenRequested)
    }

    @Test fun resumedSpeechViaPartialCancelsGraceAndMergesTranscripts() {
        val s = VoiceInputSession()
        s.beginNewListen()

        assertEquals(
            VoiceInputSession.FinalAction.StartGracePeriod(
                mergedText = "明日の天気と",
                graceMs = 2000L,
                ending = VoiceInputSession.TranscriptEnding.MID_SENTENCE,
            ),
            s.onFinalResult("明日の天気と", autoSendEnabled = true, nowMs = 1000L),
        )
        assertTrue(s.inGracePeriod)

        // Blank partial during grace must neither cancel grace nor wipe text.
        val blankPartial = s.onPartialResult("   ", nowMs = 1500L)
        assertNull(blankPartial.displayText)
        assertFalse(blankPartial.cancelledGrace)
        assertTrue(s.inGracePeriod)

        // Non-blank partial cancels grace and merges with accumulated transcript.
        val partial = s.onPartialResult("週末の", nowMs = 1800L)
        assertTrue(partial.cancelledGrace)
        assertEquals("明日の天気と週末の", partial.displayText)
        assertFalse(s.inGracePeriod)
        assertTrue(s.continuationActive)

        // Subsequent partial updates merged preview without re-triggering cancel.
        val partial2 = s.onPartialResult("週末の予定を教えてください", nowMs = 2200L)
        assertFalse(partial2.cancelledGrace)
        assertEquals("明日の天気と週末の予定を教えてください", partial2.displayText)

        // Second final result merges cleanly and switches to COMPLETE target (2800 - 1800 = 1000ms grace).
        val secondFinal = s.onFinalResult("週末の予定を教えてください", autoSendEnabled = true, nowMs = 4000L)
        assertEquals(
            VoiceInputSession.FinalAction.StartGracePeriod(
                mergedText = "明日の天気と週末の予定を教えてください",
                graceMs = 1000L,
                ending = VoiceInputSession.TranscriptEnding.COMPLETE,
            ),
            secondFinal,
        )
        assertTrue(s.inGracePeriod)

        assertEquals("明日の天気と週末の予定を教えてください", s.onGraceExpired())
    }

    @Test fun beginningOfSpeechStartsBoundedProvisionalHoldAndConfirmsOnPartial() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onFinalResult("hello", autoSendEnabled = true, nowMs = 1000L)
        assertTrue(s.inGracePeriod)
        assertFalse(s.provisionalGraceHold)

        // Speech onset pauses auto-send with a single bounded provisional hold; second call does not re-extend.
        assertEquals(VoiceInputSession.PROVISIONAL_HOLD_MS, s.onBeginningOfSpeech())
        assertTrue(s.inGracePeriod)
        assertTrue(s.provisionalGraceHold)
        assertNull(s.onBeginningOfSpeech())

        // Non-blank partial confirms cancellation of the grace/provisional timer.
        val partial = s.onPartialResult("world", nowMs = 1600L)
        assertTrue(partial.cancelledGrace)
        assertEquals("hello world", partial.displayText)
        assertFalse(s.inGracePeriod)
        assertFalse(s.provisionalGraceHold)

        val second = s.onFinalResult("world.", autoSendEnabled = true, nowMs = 3400L)
        assertEquals(
            VoiceInputSession.FinalAction.StartGracePeriod(
                mergedText = "hello world.",
                graceMs = 1000L,
                ending = VoiceInputSession.TranscriptEnding.COMPLETE,
            ),
            second,
        )

        // If provisional hold expires without any partial text (cough/bump), accumulated transcript still sends.
        assertEquals(VoiceInputSession.PROVISIONAL_HOLD_MS, s.onBeginningOfSpeech())
        assertTrue(s.inGracePeriod)
        assertEquals("hello world.", s.onGraceExpired())
        assertFalse(s.inGracePeriod)
        assertFalse(s.provisionalGraceHold)
    }

    @Test fun rmsSpeechStartsProvisionalHoldOnlyAfterWarmupAndSustainedRelativeRise() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onFinalResult("電気をつけて", autoSendEnabled = true, nowMs = 1000L)

        // Pop during warmup (< 150ms before readyForSpeech) does not trigger provisional hold.
        assertNull(s.onRmsChanged(8.0f, nowMs = 1050L))
        assertNull(s.onRmsChanged(8.0f, nowMs = 1100L))
        assertTrue(s.inGracePeriod)
        assertFalse(s.provisionalGraceHold)

        // Quiet ambient noise after warmup establishes baseline (~1.0 dB) and does not trigger hold.
        assertNull(s.onRmsChanged(0.5f, nowMs = 1200L))
        assertNull(s.onRmsChanged(1.0f, nowMs = 1250L))
        assertNull(s.onRmsChanged(1.5f, nowMs = 1300L))
        assertTrue(s.inGracePeriod)
        assertFalse(s.provisionalGraceHold)

        // Brief loud spike (< 150ms sustained) does not trigger hold.
        assertNull(s.onRmsChanged(8.5f, nowMs = 1350L))
        assertNull(s.onRmsChanged(8.5f, nowMs = 1420L))
        assertNull(s.onRmsChanged(1.0f, nowMs = 1460L))
        assertFalse(s.provisionalGraceHold)

        // Sustained speech (>= 150ms and >= 2 samples above baseline + 6 dB) triggers a single provisional hold.
        assertNull(s.onRmsChanged(8.0f, nowMs = 1500L))
        assertNull(s.onRmsChanged(8.2f, nowMs = 1580L))
        assertEquals(VoiceInputSession.PROVISIONAL_HOLD_MS, s.onRmsChanged(8.4f, nowMs = 1650L))
        assertTrue(s.inGracePeriod)
        assertTrue(s.provisionalGraceHold)
        // Further loud samples do not infinitely re-extend the hold.
        assertNull(s.onRmsChanged(8.5f, nowMs = 1800L))
        assertNull(s.onRmsChanged(8.5f, nowMs = 2000L))
    }

    @Test fun rmsAfterReadyForSpeechTriggersProvisionalHoldWithoutWaitingForWarmup() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onFinalResult("hello", autoSendEnabled = true, nowMs = 1000L)
        s.onReadyForSpeech()

        assertNull(s.onRmsChanged(6.0f, nowMs = 1020L))
        assertNull(s.onRmsChanged(6.5f, nowMs = 1100L))
        assertEquals(VoiceInputSession.PROVISIONAL_HOLD_MS, s.onRmsChanged(6.5f, nowMs = 1170L))
        assertTrue(s.inGracePeriod)
        assertTrue(s.provisionalGraceHold)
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

    @Test fun continuationErrorAfterProvisionalHoldOrCancelledGraceSendsAccumulatedOrMergedPartialTranscript() {
        val s = VoiceInputSession()
        s.beginNewListen()
        s.onFinalResult("音楽をかけて", autoSendEnabled = true, nowMs = 1000L)
        assertEquals(VoiceInputSession.PROVISIONAL_HOLD_MS, s.onBeginningOfSpeech())

        // No match (7) after false trigger during provisional hold must still deliver accumulated transcript immediately.
        assertEquals(
            VoiceInputSession.ErrorAction.FinishWithAccumulated("音楽をかけて"),
            s.onError(VoiceInputSession.ERROR_NO_MATCH, autoSendEnabled = true),
        )
        assertFalse(s.continuationActive)
        assertFalse(s.provisionalGraceHold)
        assertEquals("", s.accumulatedTranscript)

        // If continuation produced a partial before error 7, preserve and send the merged transcript.
        s.beginNewListen()
        s.onFinalResult("明日の天気と", autoSendEnabled = true, nowMs = 2000L)
        val partial = s.onPartialResult("週末の予定", nowMs = 2600L)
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
        assertEquals(VoiceInputSession.PROVISIONAL_HOLD_MS, s.onBeginningOfSpeech())

        assertEquals(
            VoiceInputSession.FinalAction.SendNow("おはよう"),
            s.onFinalResult("  ", autoSendEnabled = true, nowMs = 2000L),
        )
        assertFalse(s.inGracePeriod)
        assertFalse(s.provisionalGraceHold)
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

        // Pop 50ms after continuation mic opens (< 150ms warmup) does not trigger provisional hold.
        assertNull(s.onRmsChanged(8.0f, nowMs = 1450L))
        assertNull(s.onRmsChanged(8.0f, nowMs = 1500L))
        assertTrue(s.inGracePeriod)
        assertFalse(s.provisionalGraceHold)

        // Sustained speech (>= 150ms) after warmup triggers provisional hold.
        assertNull(s.onRmsChanged(6.0f, nowMs = 1560L))
        assertNull(s.onRmsChanged(6.2f, nowMs = 1640L))
        assertEquals(VoiceInputSession.PROVISIONAL_HOLD_MS, s.onRmsChanged(6.5f, nowMs = 1710L))
        assertTrue(s.inGracePeriod)
        assertTrue(s.provisionalGraceHold)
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
        assertFalse(s.provisionalGraceHold)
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
