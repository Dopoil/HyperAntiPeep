package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.LockscreenRevealMode
import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol

/**
 * Pure JVM state machine governing lockscreen face-reveal notification privacy without
 * unlocking the device.
 *
 * Guarantees:
 * - Zero camera activation when no eligible redacted lockscreen notifications exist.
 * - Automatic yield when HyperOS native lockscreen face unlock (`face_unlcok_apply_for_lock`)
 *   is enabled to avoid competing for `miui.face.FaceService`.
 * - Strict 5s initial auto-stop watchdog when waking on a desk with no owner face present.
 * - Instant zero-animation re-redaction on screen-off so the next wake never flashes plaintext.
 * - Full support for both [LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF] and
 *   [LockscreenRevealMode.CONTINUOUS_GUARD].
 */
internal class LockscreenRevealStateMachine {

    enum class State {
        IDLE,
        CHECKING,
        REVEALED_ONCE,
        REVEALED_GUARDING,
        HIDDEN_GUARDING,
        TIMED_OUT,
    }

    data class Environment(
        val keyguardShowing: Boolean,
        val keyguardOccluded: Boolean,
        val interactive: Boolean,
        val dozing: Boolean,
        val hasEligibleRedactedNotifs: Boolean,
        val nativeFaceUnlockActive: Boolean,
        val config: ConfigSnapshot,
    )

    data class Transition(
        val previousState: State,
        val newState: State,
        val isRevealed: Boolean,
        val revealChanged: Boolean,
        val instantHide: Boolean = false,
        val startSession: Boolean = false,
        val stopSession: Boolean = false,
        val armTimeoutWatchdog: Boolean = false,
        val cancelTimeoutWatchdog: Boolean = false,
    )

    @Volatile
    var state: State = State.IDLE
        private set

    val isRevealed: Boolean
        get() = state == State.REVEALED_ONCE || state == State.REVEALED_GUARDING

    private var sessionActive: Boolean = false
    private var lastTimedOutRetryAtMs: Long = Long.MIN_VALUE

    fun onEnvironmentChanged(env: Environment): Transition {
        val prev = state
        val wasRevealed = isRevealed

        val featureActive = env.config.masterEnabled && env.config.lockscreenRevealEnabled
        val onVisibleLockscreen = env.keyguardShowing && !env.keyguardOccluded && env.interactive && !env.dozing

        if (!featureActive || !onVisibleLockscreen || env.nativeFaceUnlockActive) {
            val shouldStop = sessionActive
            sessionActive = false
            lastTimedOutRetryAtMs = Long.MIN_VALUE
            state = State.IDLE
            val instantHide = wasRevealed && (!env.interactive || env.dozing)
            return Transition(
                previousState = prev,
                newState = state,
                isRevealed = false,
                revealChanged = wasRevealed,
                instantHide = instantHide,
                stopSession = shouldStop,
                cancelTimeoutWatchdog = prev == State.CHECKING,
            )
        }

        // Still on lit, un-occluded lockscreen with feature enabled and no native face unlock conflict
        if (!env.hasEligibleRedactedNotifs) {
            // If notifications were all dismissed/cleared while checking, guarding, or timed out,
            // return cleanly to IDLE so a brand-new arrival wakes naturally.
            if (state == State.CHECKING ||
                state == State.HIDDEN_GUARDING ||
                state == State.REVEALED_GUARDING ||
                state == State.TIMED_OUT
            ) {
                val shouldStop = sessionActive
                sessionActive = false
                lastTimedOutRetryAtMs = Long.MIN_VALUE
                state = State.IDLE
                return Transition(
                    previousState = prev,
                    newState = state,
                    isRevealed = false,
                    revealChanged = wasRevealed,
                    stopSession = shouldStop,
                    cancelTimeoutWatchdog = prev == State.CHECKING,
                )
            }
            return noOpTransition()
        }

        // Handle live mode switch while already revealed
        if (state == State.REVEALED_ONCE && env.config.lockscreenRevealMode == LockscreenRevealMode.CONTINUOUS_GUARD) {
            state = State.REVEALED_GUARDING
            val needStart = !sessionActive
            sessionActive = true
            return Transition(
                previousState = prev,
                newState = state,
                isRevealed = true,
                revealChanged = false,
                startSession = needStart,
            )
        }
        if (state == State.REVEALED_GUARDING && env.config.lockscreenRevealMode == LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF) {
            state = State.REVEALED_ONCE
            val shouldStop = sessionActive
            sessionActive = false
            return Transition(
                previousState = prev,
                newState = state,
                isRevealed = true,
                revealChanged = false,
                stopSession = shouldStop,
            )
        }

        // Start verification if idle and there are eligible redacted lockscreen notifications
        if (state == State.IDLE) {
            state = State.CHECKING
            val needStart = !sessionActive
            sessionActive = true
            return Transition(
                previousState = prev,
                newState = state,
                isRevealed = false,
                revealChanged = false,
                startSession = needStart,
                armTimeoutWatchdog = true,
            )
        }

        return noOpTransition()
    }

    fun onVerdict(verdict: Int, config: ConfigSnapshot): Transition {
        val prev = state
        val wasRevealed = isRevealed
        val ownerAlone = verdict == AntiPeepProtocol.VERDICT_OWNER_ALONE

        return when (state) {
            State.CHECKING -> {
                if (!ownerAlone) {
                    noOpTransition()
                } else if (config.lockscreenRevealMode == LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF) {
                    state = State.REVEALED_ONCE
                    val shouldStop = sessionActive
                    sessionActive = false
                    Transition(
                        previousState = prev,
                        newState = state,
                        isRevealed = true,
                        revealChanged = !wasRevealed,
                        stopSession = shouldStop,
                        cancelTimeoutWatchdog = true,
                    )
                } else {
                    state = State.REVEALED_GUARDING
                    Transition(
                        previousState = prev,
                        newState = state,
                        isRevealed = true,
                        revealChanged = !wasRevealed,
                        cancelTimeoutWatchdog = true,
                    )
                }
            }
            State.REVEALED_GUARDING -> {
                if (ownerAlone) {
                    noOpTransition()
                } else {
                    state = State.HIDDEN_GUARDING
                    Transition(
                        previousState = prev,
                        newState = state,
                        isRevealed = false,
                        revealChanged = true,
                    )
                }
            }
            State.HIDDEN_GUARDING -> {
                if (!ownerAlone) {
                    noOpTransition()
                } else {
                    state = State.REVEALED_GUARDING
                    Transition(
                        previousState = prev,
                        newState = state,
                        isRevealed = true,
                        revealChanged = true,
                    )
                }
            }
            State.IDLE, State.REVEALED_ONCE, State.TIMED_OUT -> noOpTransition()
        }
    }

    fun onAuthTimeout(): Transition {
        val prev = state
        if (prev != State.CHECKING) return noOpTransition()
        val shouldStop = sessionActive
        sessionActive = false
        state = State.TIMED_OUT
        return Transition(
            previousState = prev,
            newState = state,
            isRevealed = false,
            revealChanged = false,
            stopSession = shouldStop,
            cancelTimeoutWatchdog = true,
        )
    }

    fun onEngineError(errorCode: Int): Transition {
        val prev = state
        val wasRevealed = isRevealed
        sessionActive = false
        state = if (errorCode == AntiPeepProtocol.ERROR_CANCELED) {
            State.IDLE
        } else {
            State.TIMED_OUT
        }
        return Transition(
            previousState = prev,
            newState = state,
            isRevealed = false,
            revealChanged = wasRevealed,
            stopSession = false,
            cancelTimeoutWatchdog = prev == State.CHECKING,
        )
    }

    /**
     * Re-arms a fresh lockscreen face scan from [State.TIMED_OUT] upon explicit user interaction
     * (e.g. tapping the dimming lockscreen after picking up the phone) or a new/updated lockscreen
     * notification arrival.
     *
     * First retry after entering [State.TIMED_OUT] starts with zero delay; subsequent retries are
     * throttled by [minCooldownMs] to prevent rapid camera churn if a transient error repeats.
     */
    fun onTimedOutRetry(
        env: Environment,
        nowMs: Long,
        minCooldownMs: Long = DEFAULT_TIMED_OUT_RETRY_COOLDOWN_MS,
    ): Transition {
        if (state != State.TIMED_OUT) return noOpTransition()
        val featureActive = env.config.masterEnabled && env.config.lockscreenRevealEnabled
        val onVisibleLockscreen = env.keyguardShowing && !env.keyguardOccluded && env.interactive && !env.dozing
        if (!featureActive || !onVisibleLockscreen || env.nativeFaceUnlockActive || !env.hasEligibleRedactedNotifs) {
            return noOpTransition()
        }
        if (lastTimedOutRetryAtMs != Long.MIN_VALUE && nowMs - lastTimedOutRetryAtMs < minCooldownMs) {
            return noOpTransition()
        }
        val prev = state
        lastTimedOutRetryAtMs = nowMs
        state = State.CHECKING
        val needStart = !sessionActive
        sessionActive = true
        return Transition(
            previousState = prev,
            newState = state,
            isRevealed = false,
            revealChanged = false,
            startSession = needStart,
            armTimeoutWatchdog = true,
        )
    }

    fun onScreenOff(): Transition {
        val prev = state
        val wasRevealed = isRevealed
        val shouldStop = sessionActive
        sessionActive = false
        lastTimedOutRetryAtMs = Long.MIN_VALUE
        state = State.IDLE
        return Transition(
            previousState = prev,
            newState = state,
            isRevealed = false,
            revealChanged = wasRevealed,
            instantHide = wasRevealed,
            stopSession = shouldStop,
            cancelTimeoutWatchdog = prev == State.CHECKING,
        )
    }

    private fun noOpTransition(): Transition {
        return Transition(
            previousState = state,
            newState = state,
            isRevealed = isRevealed,
            revealChanged = false,
        )
    }

    companion object {
        const val DEFAULT_TIMED_OUT_RETRY_COOLDOWN_MS = 2_000L
        const val STAGE2_IN_FLIGHT_TIMEOUT_GRACE_MS = 1_800L
        const val REDACTION_TYPE_NONE = 0
        const val REDACTION_TYPE_PUBLIC = 1
        const val REDACTION_TYPE_OTP = 2

        /**
         * Grants a single bounded grace extension when the lockscreen auth timeout fires right
         * while Stage 1 (`MiuiFaceManager`) has already verified the owner (e.g. a late pickup
         * rescued mid-ramp-down) and Stage 2 YuNet is completing (~800ms). Idle desks never
         * trigger this grace so standby power remains strictly bounded.
         */
        fun shouldGrantStage2TimeoutGrace(
            currentState: State,
            stage2FreezeActive: Boolean,
            graceAlreadyGranted: Boolean,
        ): Boolean {
            return currentState == State.CHECKING && stage2FreezeActive && !graceAlreadyGranted
        }

        /**
         * Determines whether transitioning to revealed on the lockscreen should issue a single
         * zero-WakeLock `PowerManager.userActivity()` renewal so HyperOS's fixed ~10s lockscreen
         * sleep clock (~8s auto-DIM) restarts from the moment dark-room notifications actually
         * reveal for reading, preventing abrupt system DIM from cutting off reading & ramp-down.
         */
        fun shouldExtendLockscreenTimeoutOnReveal(
            previousState: State,
            newState: State,
            fillLightActive: Boolean,
            alreadyExtendedThisWake: Boolean,
        ): Boolean {
            if (alreadyExtendedThisWake || !fillLightActive) return false
            return previousState == State.CHECKING &&
                (newState == State.REVEALED_GUARDING || newState == State.REVEALED_ONCE)
        }

        /**
         * Returns `true` when [currentPostTimes] contains either a brand-new notification key or
         * an existing key whose `StatusBarNotification.postTime` advanced (e.g. WeChat/QQ appending
         * a new message to the same notification key).
         */
        fun hasNewOrUpdatedEntry(
            baselinePostTimes: Map<String, Long>,
            currentPostTimes: Map<String, Long>,
        ): Boolean {
            for ((key, postTime) in currentPostTimes) {
                val baseline = baselinePostTimes[key] ?: return true
                if (postTime > baseline) return true
            }
            return false
        }

        /**
         * Determines whether a lockscreen notification with Android 16 / 17 [nativeRedactionType]
         * is eligible for lockscreen face-reveal under [config].
         *
         * - `0` (`REDACTION_TYPE_NONE`): already plaintext -> unmanaged.
         * - `1` (`REDACTION_TYPE_PUBLIC`): standard lockscreen redaction -> eligible when enabled.
         * - `2` (`REDACTION_TYPE_OTP`): Android 16 / 17 OTP/verification-code protection ->
         *   only eligible when the user enables [ConfigSnapshot.lockscreenRevealOtp].
         */
        fun isRedactionTypeEligible(nativeRedactionType: Int, config: ConfigSnapshot): Boolean {
            if (!config.masterEnabled || !config.lockscreenRevealEnabled) return false
            return when (nativeRedactionType) {
                REDACTION_TYPE_NONE -> false
                REDACTION_TYPE_OTP -> config.lockscreenRevealOtp
                else -> true
            }
        }
    }
}
