package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.LockscreenRevealMode
import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockscreenRevealStateMachineTest {

    private fun lockscreenEnv(
        hasNotifs: Boolean = true,
        nativeFaceUnlock: Boolean = false,
        showing: Boolean = true,
        occluded: Boolean = false,
        interactive: Boolean = true,
        dozing: Boolean = false,
        mode: LockscreenRevealMode = LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF,
        enabled: Boolean = true,
    ): LockscreenRevealStateMachine.Environment {
        return LockscreenRevealStateMachine.Environment(
            keyguardShowing = showing,
            keyguardOccluded = occluded,
            interactive = interactive,
            dozing = dozing,
            hasEligibleRedactedNotifs = hasNotifs,
            nativeFaceUnlockActive = nativeFaceUnlock,
            config = ConfigSnapshot(
                masterEnabled = true,
                lockscreenRevealEnabled = enabled,
                lockscreenRevealMode = mode,
            ),
        )
    }

    @Test
    fun onceUntilScreenOffRevealsAndStopsCameraImmediatelyThenInstantHidesOnScreenOff() {
        val sm = LockscreenRevealStateMachine()
        val env = lockscreenEnv(mode = LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF)

        val start = sm.onEnvironmentChanged(env)
        assertEquals(LockscreenRevealStateMachine.State.CHECKING, start.newState)
        assertTrue(start.startSession)
        assertTrue(start.armTimeoutWatchdog)
        assertFalse(start.isRevealed)

        // Unmatched face keeps checking
        val notOwner = sm.onVerdict(AntiPeepProtocol.VERDICT_NOT_OWNER, env.config)
        assertEquals(LockscreenRevealStateMachine.State.CHECKING, notOwner.newState)
        assertFalse(notOwner.isRevealed)

        // Owner alone reveals and immediately stops camera session + watchdog
        val revealed = sm.onVerdict(AntiPeepProtocol.VERDICT_OWNER_ALONE, env.config)
        assertEquals(LockscreenRevealStateMachine.State.REVEALED_ONCE, revealed.newState)
        assertTrue(revealed.isRevealed)
        assertTrue(revealed.revealChanged)
        assertTrue(revealed.stopSession)
        assertTrue(revealed.cancelTimeoutWatchdog)

        // Screen off resets to IDLE with instant zero-animation hide
        val off = sm.onScreenOff()
        assertEquals(LockscreenRevealStateMachine.State.IDLE, off.newState)
        assertFalse(off.isRevealed)
        assertTrue(off.revealChanged)
        assertTrue(off.instantHide)
    }

    @Test
    fun continuousGuardKeepsSessionRunningAndFlipsOnPeeperApproachAndDeparture() {
        val sm = LockscreenRevealStateMachine()
        val env = lockscreenEnv(mode = LockscreenRevealMode.CONTINUOUS_GUARD)

        val start = sm.onEnvironmentChanged(env)
        assertTrue(start.startSession)

        // Owner alone -> revealed, watchdog canceled, session stays RUNNING (stopSession == false)
        val revealed = sm.onVerdict(AntiPeepProtocol.VERDICT_OWNER_ALONE, env.config)
        assertEquals(LockscreenRevealStateMachine.State.REVEALED_GUARDING, revealed.newState)
        assertTrue(revealed.isRevealed)
        assertTrue(revealed.revealChanged)
        assertFalse(revealed.stopSession)
        assertTrue(revealed.cancelTimeoutWatchdog)

        // Peeper approaches -> immediately re-redacts
        val peeper = sm.onVerdict(AntiPeepProtocol.VERDICT_MULTI_FACE, env.config)
        assertEquals(LockscreenRevealStateMachine.State.HIDDEN_GUARDING, peeper.newState)
        assertFalse(peeper.isRevealed)
        assertTrue(peeper.revealChanged)
        assertFalse(peeper.stopSession)

        // Peeper leaves -> owner alone reveals again
        val aloneAgain = sm.onVerdict(AntiPeepProtocol.VERDICT_OWNER_ALONE, env.config)
        assertEquals(LockscreenRevealStateMachine.State.REVEALED_GUARDING, aloneAgain.newState)
        assertTrue(aloneAgain.isRevealed)
        assertTrue(aloneAgain.revealChanged)

        // Unlocking stops camera cleanly
        val unlocked = sm.onEnvironmentChanged(env.copy(keyguardShowing = false))
        assertEquals(LockscreenRevealStateMachine.State.IDLE, unlocked.newState)
        assertTrue(unlocked.stopSession)
    }

    @Test
    fun avoidsCameraWhenNoRedactedNotifsOrNativeFaceUnlockEnabledOrOccluded() {
        val sm = LockscreenRevealStateMachine()

        // No redacted notifications -> stays IDLE, zero camera activation
        val noNotif = sm.onEnvironmentChanged(lockscreenEnv(hasNotifs = false))
        assertEquals(LockscreenRevealStateMachine.State.IDLE, noNotif.newState)
        assertFalse(noNotif.startSession)

        // Native Xiaomi lockscreen face unlock enabled -> yields completely
        val nativeFace = sm.onEnvironmentChanged(lockscreenEnv(nativeFaceUnlock = true))
        assertEquals(LockscreenRevealStateMachine.State.IDLE, nativeFace.newState)
        assertFalse(nativeFace.startSession)

        // Keyguard occluded (e.g. lockscreen camera) -> stays IDLE
        val occluded = sm.onEnvironmentChanged(lockscreenEnv(occluded = true))
        assertEquals(LockscreenRevealStateMachine.State.IDLE, occluded.newState)
        assertFalse(occluded.startSession)
    }

    @Test
    fun authTimeoutStopsSessionUntilNextScreenWakeAndLiveModeSwitchWorks() {
        val sm = LockscreenRevealStateMachine()
        val envOnce = lockscreenEnv(mode = LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF)

        sm.onEnvironmentChanged(envOnce)
        val timedOut = sm.onAuthTimeout()
        assertEquals(LockscreenRevealStateMachine.State.TIMED_OUT, timedOut.newState)
        assertTrue(timedOut.stopSession)
        assertFalse(timedOut.isRevealed)

        // Staying on same lit screen does NOT restart camera after timeout
        val sameWake = sm.onEnvironmentChanged(envOnce)
        assertEquals(LockscreenRevealStateMachine.State.TIMED_OUT, sameWake.newState)
        assertFalse(sameWake.startSession)

        // Screen off + wake resets TIMED_OUT -> CHECKING
        sm.onScreenOff()
        val nextWake = sm.onEnvironmentChanged(envOnce)
        assertEquals(LockscreenRevealStateMachine.State.CHECKING, nextWake.newState)
        assertTrue(nextWake.startSession)

        // Live switch ONCE -> CONTINUOUS while already revealed restarts guarding session
        sm.onVerdict(AntiPeepProtocol.VERDICT_OWNER_ALONE, envOnce.config)
        assertEquals(LockscreenRevealStateMachine.State.REVEALED_ONCE, sm.state)

        val switched = sm.onEnvironmentChanged(lockscreenEnv(mode = LockscreenRevealMode.CONTINUOUS_GUARD))
        assertEquals(LockscreenRevealStateMachine.State.REVEALED_GUARDING, switched.newState)
        assertTrue(switched.startSession)
        assertTrue(switched.isRevealed)
    }

    @Test
    fun redactionTypeEligibilityRespectsAndroid17OtpToggle() {
        val otpProtected = ConfigSnapshot(
            masterEnabled = true,
            lockscreenRevealEnabled = true,
            lockscreenRevealOtp = false,
        )
        assertFalse(
            LockscreenRevealStateMachine.isRedactionTypeEligible(
                LockscreenRevealStateMachine.REDACTION_TYPE_NONE,
                otpProtected,
            )
        )
        assertTrue(
            LockscreenRevealStateMachine.isRedactionTypeEligible(
                LockscreenRevealStateMachine.REDACTION_TYPE_PUBLIC,
                otpProtected,
            )
        )
        assertFalse(
            LockscreenRevealStateMachine.isRedactionTypeEligible(
                LockscreenRevealStateMachine.REDACTION_TYPE_OTP,
                otpProtected,
            )
        )

        val otpRevealAllowed = otpProtected.copy(lockscreenRevealOtp = true)
        assertTrue(
            LockscreenRevealStateMachine.isRedactionTypeEligible(
                LockscreenRevealStateMachine.REDACTION_TYPE_OTP,
                otpRevealAllowed,
            )
        )

        val featureDisabled = otpRevealAllowed.copy(lockscreenRevealEnabled = false)
        assertFalse(
            LockscreenRevealStateMachine.isRedactionTypeEligible(
                LockscreenRevealStateMachine.REDACTION_TYPE_PUBLIC,
                featureDisabled,
            )
        )
        assertFalse(
            LockscreenRevealStateMachine.isRedactionTypeEligible(
                LockscreenRevealStateMachine.REDACTION_TYPE_OTP,
                featureDisabled,
            )
        )
    }
}
