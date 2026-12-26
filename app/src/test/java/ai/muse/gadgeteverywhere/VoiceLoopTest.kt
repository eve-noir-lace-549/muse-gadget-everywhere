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
}
