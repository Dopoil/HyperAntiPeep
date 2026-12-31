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

    @Test
    fun timedOutRetryWakesImmediatelyOnFirstInteractionAndEnforcesCooldown() {
        val sm = LockscreenRevealStateMachine()
        val env = lockscreenEnv(mode = LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF)

        sm.onEnvironmentChanged(env)
        assertEquals(LockscreenRevealStateMachine.State.CHECKING, sm.state)
        sm.onAuthTimeout()
        assertEquals(LockscreenRevealStateMachine.State.TIMED_OUT, sm.state)

        // First touch/new-notif retry starts immediately with zero delay
        val firstRetry = sm.onTimedOutRetry(env, nowMs = 5_100L)
        assertEquals(LockscreenRevealStateMachine.State.CHECKING, firstRetry.newState)
        assertTrue(firstRetry.startSession)
        assertTrue(firstRetry.armTimeoutWatchdog)

        // Repeated retry while already CHECKING is a no-op
        val whileChecking = sm.onTimedOutRetry(env, nowMs = 5_200L)
        assertEquals(LockscreenRevealStateMachine.State.CHECKING, whileChecking.newState)
        assertFalse(whileChecking.startSession)

        // Fast engine error drops back into TIMED_OUT; retry within 2000ms cooldown is throttled
        sm.onEngineError(AntiPeepProtocol.ERROR_HW_UNAVAILABLE)
        assertEquals(LockscreenRevealStateMachine.State.TIMED_OUT, sm.state)
        val throttled = sm.onTimedOutRetry(env, nowMs = 6_900L)
        assertEquals(LockscreenRevealStateMachine.State.TIMED_OUT, throttled.newState)
        assertFalse(throttled.startSession)

        // Once 2000ms cooldown has elapsed, retry succeeds again
        val secondRetry = sm.onTimedOutRetry(env, nowMs = 7_100L)
        assertEquals(LockscreenRevealStateMachine.State.CHECKING, secondRetry.newState)
        assertTrue(secondRetry.startSession)
        assertTrue(secondRetry.armTimeoutWatchdog)

        // Screen off resets cooldown for the next wake cycle
        sm.onScreenOff()
        sm.onEnvironmentChanged(env)
        sm.onAuthTimeout()
        val afterScreenOff = sm.onTimedOutRetry(env, nowMs = 7_300L)
        assertEquals(LockscreenRevealStateMachine.State.CHECKING, afterScreenOff.newState)
        assertTrue(afterScreenOff.startSession)
    }

    @Test
    fun timedOutRetryGuardsNonInteractiveLockscreenAndClearsToIdleWhenNotifsDismissed() {
        val sm = LockscreenRevealStateMachine()
        val env = lockscreenEnv()

        sm.onEnvironmentChanged(env)
        sm.onAuthTimeout()
        assertEquals(LockscreenRevealStateMachine.State.TIMED_OUT, sm.state)

        // Double-tap-to-sleep turned screen non-interactive before debounce fired -> never wake camera
        assertFalse(sm.onTimedOutRetry(env.copy(interactive = false), nowMs = 6_000L).startSession)
        assertFalse(sm.onTimedOutRetry(env.copy(dozing = true), nowMs = 6_000L).startSession)
        assertFalse(sm.onTimedOutRetry(env.copy(keyguardShowing = false), nowMs = 6_000L).startSession)
        assertFalse(sm.onTimedOutRetry(env.copy(nativeFaceUnlockActive = true), nowMs = 6_000L).startSession)
        assertFalse(sm.onTimedOutRetry(env.copy(hasEligibleRedactedNotifs = false), nowMs = 6_000L).startSession)

        // Dismissing all lockscreen notifications exits TIMED_OUT -> IDLE so next arrival starts fresh
        val cleared = sm.onEnvironmentChanged(env.copy(hasEligibleRedactedNotifs = false))
        assertEquals(LockscreenRevealStateMachine.State.IDLE, cleared.newState)
        val freshArrival = sm.onEnvironmentChanged(env)
        assertEquals(LockscreenRevealStateMachine.State.CHECKING, freshArrival.newState)
        assertTrue(freshArrival.startSession)
    }

    @Test
    fun newOrUpdatedEntryDetectionHandlesSameKeyWeChatUpdatesWithoutFalseWakes() {
        val baseline = mapOf(
            "0|com.tencent.mm|100|null|10341" to 1_700_000_001_000L,
            "0|com.tencent.mobileqq|200|null|10342" to 1_700_000_002_000L,
        )

        // Identical list or fewer items after dismissal -> NO wake
        assertFalse(LockscreenRevealStateMachine.hasNewOrUpdatedEntry(baseline, baseline))
        assertFalse(
            LockscreenRevealStateMachine.hasNewOrUpdatedEntry(
                baseline,
                mapOf("0|com.tencent.mm|100|null|10341" to 1_700_000_001_000L),
            )
        )
        assertFalse(LockscreenRevealStateMachine.hasNewOrUpdatedEntry(baseline, emptyMap()))

        // Brand-new notification key -> WAKE
        assertTrue(
            LockscreenRevealStateMachine.hasNewOrUpdatedEntry(
                baseline,
                baseline + ("0|com.eg.android.AlipayGphone|300|null|10343" to 1_700_000_005_000L),
            )
        )

        // WeChat reuses the exact same notification key with a newer postTime -> WAKE
        assertTrue(
            LockscreenRevealStateMachine.hasNewOrUpdatedEntry(
                baseline,
                mapOf(
                    "0|com.tencent.mm|100|null|10341" to 1_700_000_009_000L,
                    "0|com.tencent.mobileqq|200|null|10342" to 1_700_000_002_000L,
                ),
            )
        )
    }

    @Test
    fun stage2TimeoutGraceAndDarkRevealUserActivityRenewalAreStrictlyBounded() {
        // Stage 2 timeout grace: granted ONLY once when CHECKING and Stage 1 already matched
        assertTrue(
            LockscreenRevealStateMachine.shouldGrantStage2TimeoutGrace(
                currentState = LockscreenRevealStateMachine.State.CHECKING,
                stage2FreezeActive = true,
                graceAlreadyGranted = false,
            )
        )
        assertFalse(
            LockscreenRevealStateMachine.shouldGrantStage2TimeoutGrace(
                currentState = LockscreenRevealStateMachine.State.CHECKING,
                stage2FreezeActive = true,
                graceAlreadyGranted = true,
            )
        )
        assertFalse(
            LockscreenRevealStateMachine.shouldGrantStage2TimeoutGrace(
                currentState = LockscreenRevealStateMachine.State.CHECKING,
                stage2FreezeActive = false,
                graceAlreadyGranted = false,
            )
        )
        assertFalse(
            LockscreenRevealStateMachine.shouldGrantStage2TimeoutGrace(
                currentState = LockscreenRevealStateMachine.State.REVEALED_GUARDING,
                stage2FreezeActive = true,
                graceAlreadyGranted = false,
            )
        )

        // Single zero-WakeLock PowerManager.userActivity renewal on first dark-room reveal only
        assertTrue(
            LockscreenRevealStateMachine.shouldExtendLockscreenTimeoutOnReveal(
                previousState = LockscreenRevealStateMachine.State.CHECKING,
                newState = LockscreenRevealStateMachine.State.REVEALED_GUARDING,
                fillLightActive = true,
                alreadyExtendedThisWake = false,
            )
        )
        assertTrue(
            LockscreenRevealStateMachine.shouldExtendLockscreenTimeoutOnReveal(
                previousState = LockscreenRevealStateMachine.State.CHECKING,
                newState = LockscreenRevealStateMachine.State.REVEALED_ONCE,
                fillLightActive = true,
                alreadyExtendedThisWake = false,
            )
        )
        // Bright rooms (fillLightActive == false), repeat renewals, or mid-session re-reveals NEVER extend
        assertFalse(
            LockscreenRevealStateMachine.shouldExtendLockscreenTimeoutOnReveal(
                previousState = LockscreenRevealStateMachine.State.CHECKING,
                newState = LockscreenRevealStateMachine.State.REVEALED_GUARDING,
                fillLightActive = false,
                alreadyExtendedThisWake = false,
            )
        )
        assertFalse(
            LockscreenRevealStateMachine.shouldExtendLockscreenTimeoutOnReveal(
                previousState = LockscreenRevealStateMachine.State.CHECKING,
                newState = LockscreenRevealStateMachine.State.REVEALED_GUARDING,
                fillLightActive = true,
                alreadyExtendedThisWake = true,
            )
        )
        assertFalse(
            LockscreenRevealStateMachine.shouldExtendLockscreenTimeoutOnReveal(
                previousState = LockscreenRevealStateMachine.State.HIDDEN_GUARDING,
                newState = LockscreenRevealStateMachine.State.REVEALED_GUARDING,
                fillLightActive = true,
                alreadyExtendedThisWake = false,
            )
        )
    }
}
