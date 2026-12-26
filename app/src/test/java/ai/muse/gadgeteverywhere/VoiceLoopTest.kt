package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure state-machine tests for the phase-1 hands-free voice loop. */
class VoiceLoopTest {
    @Test fun fullLoopReopensAfterReplyPlaybackEnds() {
        val m = VoiceLoopMachine()
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)

        val token = m.arm()
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_MEDIA, m.state)

        assertTrue(m.onMediaPlay("job-1", enabled = true))
        assertEquals(VoiceLoopMachine.State.PLAYING_REPLY, m.state)

        m.onSendFinished(token, ok = true)
        assertEquals(VoiceLoopMachine.State.PLAYING_REPLY, m.state)

        assertTrue(m.onMediaEnded("job-1", enabled = true))
        assertEquals(VoiceLoopMachine.State.REOPENING, m.state)

        assertTrue(m.consumeReopen(enabled = true))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
    }

    @Test fun sendOkBeforeMediaPlayStillLoops() {
        val m = VoiceLoopMachine()
        val token = m.arm()
        m.onSendFinished(token, ok = true)
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_MEDIA, m.state)

        assertTrue(m.onMediaPlay("job-2", enabled = true))
        assertTrue(m.onMediaEnded("job-2", enabled = true))
        assertTrue(m.consumeReopen(enabled = true))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
    }

    @Test fun sendFailureBeforeMediaPlayDisarms() {
        val m = VoiceLoopMachine()
        val token = m.arm()
        m.onSendFinished(token, ok = false)
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
        assertFalse(m.onMediaPlay("job-3", enabled = true))
        assertFalse(m.onMediaEnded("job-3", enabled = true))
    }

    @Test fun lateSendFailureDoesNotDisarmActiveReplyPlayback() {
        val m = VoiceLoopMachine()
        val token = m.arm()
        assertTrue(m.onMediaPlay("job-4", enabled = true))
        m.onSendFinished(token, ok = false)
        assertEquals(VoiceLoopMachine.State.PLAYING_REPLY, m.state)
        assertTrue(m.onMediaEnded("job-4", enabled = true))
        assertTrue(m.consumeReopen(enabled = true))
    }

    @Test fun staleSendFailureDoesNotDisarmNewerTurn() {
        val m = VoiceLoopMachine()
        val first = m.arm()
        val second = m.arm()
        m.onSendFinished(first, ok = false)
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_MEDIA, m.state)
        m.onSendFinished(second, ok = false)
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
    }

    @Test fun unrelatedMediaPlayWhenIdleDoesNotReopen() {
        val m = VoiceLoopMachine()
        assertFalse(m.onMediaPlay("job-5", enabled = true))
        assertFalse(m.onMediaEnded("job-5", enabled = true))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
    }

    @Test fun turningSettingOffStopsLoopAtAnyStage() {
        val m = VoiceLoopMachine()
        m.arm()
        assertFalse(m.onMediaPlay("job-6", enabled = false))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)

        m.arm()
        assertTrue(m.onMediaPlay("job-7", enabled = true))
        assertFalse(m.onMediaEnded("job-7", enabled = false))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)

        m.arm()
        assertTrue(m.onMediaPlay("job-8", enabled = true))
        assertTrue(m.onMediaEnded("job-8", enabled = true))
        assertFalse(m.consumeReopen(enabled = false))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
    }

    @Test fun mediaStopOrErrorDisarmsCurrentJobOnly() {
        val m = VoiceLoopMachine()
        m.arm()
        assertTrue(m.onMediaPlay("job-9", enabled = true))
        m.onMediaAborted("other-job")
        assertEquals(VoiceLoopMachine.State.PLAYING_REPLY, m.state)

        m.onMediaAborted("job-9")
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
        assertFalse(m.onMediaEnded("job-9", enabled = true))
    }

    @Test fun followUpMediaPlayExtendsPlaybackAndCancelsReopen() {
        val m = VoiceLoopMachine()
        m.arm()
        assertTrue(m.onMediaPlay("job-a", enabled = true))
        assertTrue(m.onMediaEnded("job-a", enabled = true))
        assertEquals(VoiceLoopMachine.State.REOPENING, m.state)

        // A second clip arrives during the settle window.
        assertTrue(m.onMediaPlay("job-b", enabled = true))
        assertEquals(VoiceLoopMachine.State.PLAYING_REPLY, m.state)
        assertFalse(m.onMediaEnded("job-a", enabled = true))
        assertTrue(m.onMediaEnded("job-b", enabled = true))
        assertTrue(m.consumeReopen(enabled = true))
    }

    @Test fun disarmResetsAnyState() {
        val m = VoiceLoopMachine()
        m.arm()
        m.onMediaPlay("job-c", enabled = true)
        m.disarm()
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
        assertFalse(m.onMediaEnded("job-c", enabled = true))
        assertFalse(m.consumeReopen(enabled = true))
    }

    @Test fun streamPlayWithFinalFalseWaitsAtEndedUntilFinalChunk() {
        val m = VoiceLoopMachine()
        m.arm()
        assertTrue(m.onMediaPlay("stream-1", enabled = true, streamFinal = false))
        assertEquals(VoiceLoopMachine.State.PLAYING_REPLY, m.state)

        // Underrun: chunk 1 ended while streamFinal=false; do NOT reopen yet.
        assertFalse(m.onMediaEnded("stream-1", enabled = true, streamFinal = false))
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_CHUNK, m.state)
        assertTrue(m.isWaitingForChunk("stream-1"))
        assertFalse(m.consumeReopen(enabled = true))

        // Re-arm and run full underrun -> enqueue(final=true) -> ended -> reopen path.
        m.arm()
        assertTrue(m.onMediaPlay("stream-1", enabled = true, streamFinal = false))
        assertFalse(m.onMediaEnded("stream-1", enabled = true, streamFinal = false))
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_CHUNK, m.state)

        assertTrue(m.onMediaChunkEnqueued("stream-1", enabled = true, streamFinal = true))
        assertEquals(VoiceLoopMachine.State.PLAYING_REPLY, m.state)
        assertFalse(m.isWaitingForChunk("stream-1"))

        assertTrue(m.onMediaEnded("stream-1", enabled = true, streamFinal = true))
        assertEquals(VoiceLoopMachine.State.REOPENING, m.state)
        assertTrue(m.consumeReopen(enabled = true))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
    }

    @Test fun gaplessEnqueueFinalTrueReopensOnEnded() {
        val m = VoiceLoopMachine()
        m.arm()
        assertTrue(m.onMediaPlay("stream-2", enabled = true, streamFinal = false))
        assertTrue(m.onMediaChunkEnqueued("stream-2", enabled = true, streamFinal = false))
        assertEquals(VoiceLoopMachine.State.PLAYING_REPLY, m.state)

        assertTrue(m.onMediaChunkEnqueued("stream-2", enabled = true, streamFinal = true))
        assertEquals(VoiceLoopMachine.State.PLAYING_REPLY, m.state)

        // Stream finishes naturally with streamFinal=true.
        assertTrue(m.onMediaEnded("stream-2", enabled = true))
        assertEquals(VoiceLoopMachine.State.REOPENING, m.state)
        assertTrue(m.consumeReopen(enabled = true))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
    }

    @Test fun finishWhilePlayingReopensOnlyWhenEnded() {
        val m = VoiceLoopMachine()
        m.arm()
        assertTrue(m.onMediaPlay("stream-3", enabled = true, streamFinal = false))

        assertFalse(m.onMediaFinish("stream-3", enabled = true))
        assertEquals(VoiceLoopMachine.State.PLAYING_REPLY, m.state)

        assertTrue(m.onMediaEnded("stream-3", enabled = true))
        assertEquals(VoiceLoopMachine.State.REOPENING, m.state)
        assertTrue(m.consumeReopen(enabled = true))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
    }

    @Test fun finishWhileAlreadyEndedFiresEndedPathOnce() {
        val m = VoiceLoopMachine()
        m.arm()
        assertTrue(m.onMediaPlay("stream-4", enabled = true, streamFinal = false))
        assertFalse(m.onMediaEnded("stream-4", enabled = true, streamFinal = false))
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_CHUNK, m.state)

        // First finish triggers reopen; duplicate finish or ended does not fire again.
        assertTrue(m.onMediaFinish("stream-4", enabled = true))
        assertEquals(VoiceLoopMachine.State.REOPENING, m.state)
        assertFalse(m.onMediaFinish("stream-4", enabled = true))
        assertFalse(m.onMediaEnded("stream-4", enabled = true, streamFinal = true))

        assertTrue(m.consumeReopen(enabled = true))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
    }

    @Test fun endedWithStreamFinalTrueWhileWaitingFiresOnce() {
        val m = VoiceLoopMachine()
        m.arm()
        assertTrue(m.onMediaPlay("stream-4b", enabled = true, streamFinal = false))
        assertFalse(m.onMediaEnded("stream-4b", enabled = true, streamFinal = false))
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_CHUNK, m.state)

        assertTrue(m.onMediaEnded("stream-4b", enabled = true, streamFinal = true))
        assertEquals(VoiceLoopMachine.State.REOPENING, m.state)
        assertFalse(m.onMediaEnded("stream-4b", enabled = true, streamFinal = true))
        assertTrue(m.consumeReopen(enabled = true))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
    }

    @Test fun multipleUnderrunResumesTransitionCorrectly() {
        val m = VoiceLoopMachine()
        m.arm()
        assertTrue(m.onMediaPlay("stream-5", enabled = true, streamFinal = false))

        // First underrun, resumed with non-final chunk.
        assertFalse(m.onMediaEnded("stream-5", enabled = true, streamFinal = false))
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_CHUNK, m.state)
        assertTrue(m.onMediaChunkEnqueued("stream-5", enabled = true, streamFinal = false))
        assertEquals(VoiceLoopMachine.State.PLAYING_REPLY, m.state)

        // Second underrun, resumed with final chunk.
        assertFalse(m.onMediaEnded("stream-5", enabled = true, streamFinal = false))
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_CHUNK, m.state)
        assertTrue(m.onMediaChunkEnqueued("stream-5", enabled = true, streamFinal = true))
        assertEquals(VoiceLoopMachine.State.PLAYING_REPLY, m.state)

        assertTrue(m.onMediaEnded("stream-5", enabled = true, streamFinal = true))
        assertEquals(VoiceLoopMachine.State.REOPENING, m.state)
        assertTrue(m.consumeReopen(enabled = true))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
    }

    @Test fun chunkWaitTimeoutReturnsToIdleWithoutReopen() {
        val m = VoiceLoopMachine()
        m.arm()
        assertTrue(m.onMediaPlay("stream-6", enabled = true, streamFinal = false))
        assertFalse(m.onMediaEnded("stream-6", enabled = true, streamFinal = false))
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_CHUNK, m.state)

        // Unrelated job timeout is ignored.
        assertFalse(m.onChunkWaitTimeout("other-job"))
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_CHUNK, m.state)

        // Active job timeout returns cleanly to IDLE without reopening mic.
        assertTrue(m.onChunkWaitTimeout("stream-6"))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
        assertFalse(m.onMediaFinish("stream-6", enabled = true))
        assertFalse(m.onMediaEnded("stream-6", enabled = true, streamFinal = true))
        assertFalse(m.consumeReopen(enabled = true))
    }

    @Test fun stopOrErrorDuringChunkWaitDisarms() {
        val m = VoiceLoopMachine()
        m.arm()
        assertTrue(m.onMediaPlay("stream-7", enabled = true, streamFinal = false))
        assertFalse(m.onMediaEnded("stream-7", enabled = true, streamFinal = false))
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_CHUNK, m.state)

        assertFalse(m.onMediaAborted("other-job"))
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_CHUNK, m.state)

        assertTrue(m.onMediaAborted("stream-7"))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
        assertFalse(m.onMediaFinish("stream-7", enabled = true))
        assertFalse(m.onChunkWaitTimeout("stream-7"))
    }

    @Test fun turningSettingOffDuringChunkWaitDisarms() {
        val m = VoiceLoopMachine()
        m.arm()
        assertTrue(m.onMediaPlay("stream-8", enabled = true, streamFinal = false))
        assertFalse(m.onMediaEnded("stream-8", enabled = true, streamFinal = false))
        assertFalse(m.onMediaChunkEnqueued("stream-8", enabled = false, streamFinal = true))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)

        m.arm()
        assertTrue(m.onMediaPlay("stream-9", enabled = true, streamFinal = false))
        assertFalse(m.onMediaEnded("stream-9", enabled = true, streamFinal = false))
        assertFalse(m.onMediaFinish("stream-9", enabled = false))
        assertEquals(VoiceLoopMachine.State.IDLE, m.state)
    }

    @Test fun newMediaPlayDuringChunkWaitTracksNewJob() {
        val m = VoiceLoopMachine()
        m.arm()
        assertTrue(m.onMediaPlay("stream-10", enabled = true, streamFinal = false))
        assertFalse(m.onMediaEnded("stream-10", enabled = true, streamFinal = false))
        assertEquals(VoiceLoopMachine.State.WAITING_FOR_CHUNK, m.state)

        assertTrue(m.onMediaPlay("stream-11", enabled = true, streamFinal = true))
        assertEquals(VoiceLoopMachine.State.PLAYING_REPLY, m.state)
        assertFalse(m.onMediaFinish("stream-10", enabled = true))
        assertTrue(m.onMediaEnded("stream-11", enabled = true))
        assertEquals(VoiceLoopMachine.State.REOPENING, m.state)
        assertTrue(m.consumeReopen(enabled = true))
    }
}
