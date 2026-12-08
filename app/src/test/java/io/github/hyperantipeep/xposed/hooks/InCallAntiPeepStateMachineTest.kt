package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class InCallAntiPeepStateMachineTest {

    private val enabledCfg = ConfigSnapshot(masterEnabled = true, headsCallEnabled = true)

    @Test
    fun ringingFloatingCallStartsFailClosedRevealsForOwnerRehidesForPeeperAndStopsOnAnswer() {
        val sm = InCallAntiPeepStateMachine()

        // Incoming ringing call while unlocked -> starts session fail-closed
        val start = sm.onCallUpdate(
            callId = "call_1",
            callState = InCallAntiPeepStateMachine.CALL_STATE_INCOMING,
            isAnswering = false,
            isKeyguardLocked = false,
            config = enabledCfg,
        )
        assertTrue(start.startSession)
        assertTrue(start.shouldHide)
        assertTrue(sm.shouldHideNow(enabledCfg))

        // Duplicate notification update for same ringing call does NOT restart session
        val dup = sm.onCallUpdate("call_1", InCallAntiPeepStateMachine.CALL_STATE_INCOMING, false, false, enabledCfg)
        assertFalse(dup.startSession)
        assertTrue(dup.shouldHide)

        // Owner verified alone -> reveals & triggers resendNotification
        val owner = sm.onVerdict(AntiPeepProtocol.VERDICT_OWNER_ALONE, enabledCfg)
        assertFalse(owner.shouldHide)
        assertTrue(owner.triggerResend)
        assertFalse(sm.shouldHideNow(enabledCfg))

        // Peeper walks up mid-ring -> immediately masks caller identity & triggers resendNotification
        val peeper = sm.onVerdict(AntiPeepProtocol.VERDICT_MULTI_FACE, enabledCfg)
        assertTrue(peeper.shouldHide)
        assertTrue(peeper.triggerResend)
        assertTrue(sm.shouldHideNow(enabledCfg))

        // User answers call (isAnswering = true) -> immediately tears down camera session
        val answered = sm.onCallUpdate("call_1", InCallAntiPeepStateMachine.CALL_STATE_INCOMING, true, false, enabledCfg)
        assertTrue(answered.stopSession)
        assertFalse(sm.isActive)
        assertFalse(sm.shouldHideNow(enabledCfg))
    }

    @Test
    fun skipsLockedScreenAndFailsOpenOnErrorOrLiveDisable() {
        val sm = InCallAntiPeepStateMachine()

        // Locked keyguard (full-screen InCallActivity) -> never starts floating anti-peep
        val locked = sm.onCallUpdate("call_2", InCallAntiPeepStateMachine.CALL_STATE_INCOMING, false, true, enabledCfg)
        assertFalse(locked.startSession)
        assertFalse(sm.isActive)

        // Start call-waiting ringing call -> engine error fails open so caller identity is visible
        sm.onCallUpdate("call_3", InCallAntiPeepStateMachine.CALL_STATE_CALL_WAITING, false, false, enabledCfg)
        val err = sm.onError(AntiPeepProtocol.ERROR_FACE_NOT_ENROLLED)
        assertFalse(err.shouldHide)
        assertTrue(err.triggerResend)
        assertFalse(sm.shouldHideNow(enabledCfg))

        // Live disable while hidden stops session and redraws revealed
        sm.onCallEnded()
        sm.onCallUpdate("call_4", InCallAntiPeepStateMachine.CALL_STATE_INCOMING, false, false, enabledCfg)
        val disabled = sm.onConfigChanged(enabledCfg.copy(headsCallEnabled = false))
        assertTrue(disabled.stopSession)
        assertTrue(disabled.triggerResend)
        assertFalse(sm.isActive)
    }

    @Test
    fun localizedRedactedStringsReturnExpectedCopy() {
        assertEquals("新来电", InCallAntiPeepStateMachine.redactedTitle(Locale.SIMPLIFIED_CHINESE))
        assertEquals("已隐藏来电信息", InCallAntiPeepStateMachine.redactedSubtitle(Locale.SIMPLIFIED_CHINESE))
        assertEquals("Incoming call", InCallAntiPeepStateMachine.redactedTitle(Locale.US))
        assertEquals("Caller info hidden", InCallAntiPeepStateMachine.redactedSubtitle(Locale.US))
    }

    @Test
    fun filtersOs4AiReplyDecisionsOnlyWhileRedacted() {
        val decisions = listOf("放门口", "放快递柜")
        assertEquals(
            emptyList<String>(),
            InCallAntiPeepStateMachine.filterAiReplyDecisions(decisions, shouldHide = true),
        )
        assertEquals(
            decisions,
            InCallAntiPeepStateMachine.filterAiReplyDecisions(decisions, shouldHide = false),
        )
        assertEquals(
            emptyList<String>(),
            InCallAntiPeepStateMachine.filterAiReplyDecisions<String>(null, shouldHide = true),
        )
    }
}
