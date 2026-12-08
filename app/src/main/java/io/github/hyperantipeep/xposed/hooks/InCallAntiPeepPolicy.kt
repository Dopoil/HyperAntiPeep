package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol
import java.util.Locale

/**
 * Pure JVM state machine and redaction policy for HyperOS 3 floating incoming calls
 * (`com.android.incallui` standard heads-up & Focus/Dynamic Island incoming call views).
 */
internal class InCallAntiPeepStateMachine {

    companion object {
        // Verified against com.android.incallui.Call$State.isRinging(I)Z in HyperOS 3.0.3 InCallUI.apk
        const val CALL_STATE_INCOMING = 4
        const val CALL_STATE_CALL_WAITING = 5

        fun isRingingState(callState: Int): Boolean {
            return callState == CALL_STATE_INCOMING || callState == CALL_STATE_CALL_WAITING
        }

        fun redactedTitle(locale: Locale = Locale.getDefault()): String {
            return if (locale.language.equals("zh", ignoreCase = true)) {
                "新来电"
            } else {
                "Incoming call"
            }
        }

        fun redactedSubtitle(locale: Locale = Locale.getDefault()): String {
            return if (locale.language.equals("zh", ignoreCase = true)) {
                "已隐藏来电信息"
            } else {
                "Caller info hidden"
            }
        }

        /**
         * Returns an empty list while [shouldHide] is true so HyperOS 4's
         * `FocusNotificationIncomingAiAssistView.setAiReplyDecisions` collapses its quick-reply
         * bar (`View.GONE`) without leaking caller category; returns [decisions] unchanged once revealed.
         */
        fun <T> filterAiReplyDecisions(decisions: List<T>?, shouldHide: Boolean): List<T>? {
            return if (shouldHide) emptyList() else decisions
        }
    }

    data class Action(
        val startSession: Boolean = false,
        val stopSession: Boolean = false,
        val triggerResend: Boolean = false,
        val shouldHide: Boolean = false,
    )

    @Volatile
    private var activeCallId: String? = null

    @Volatile
    private var sessionActive: Boolean = false

    @Volatile
    private var verdictShouldHide: Boolean? = null

    val isActive: Boolean
        get() = activeCallId != null

    /**
     * Current redaction polarity for a ringing call: fail-closed (`true`) while verdict is pending.
     */
    fun shouldHideNow(config: ConfigSnapshot): Boolean {
        if (!config.masterEnabled || !config.headsCallEnabled) return false
        if (activeCallId == null) return false
        return verdictShouldHide ?: true
    }

    fun onCallUpdate(
        callId: String?,
        callState: Int,
        isAnswering: Boolean,
        isKeyguardLocked: Boolean,
        config: ConfigSnapshot,
    ): Action {
        val eligible = config.masterEnabled &&
            config.headsCallEnabled &&
            !isKeyguardLocked &&
            !isAnswering &&
            !callId.isNullOrBlank() &&
            isRingingState(callState)

        if (!eligible) {
            return stopIfActive(triggerResendOnReveal = false)
        }

        val isNewCall = activeCallId != callId
        if (isNewCall) {
            activeCallId = callId
            verdictShouldHide = null
        }

        val needStart = !sessionActive
        if (needStart) {
            sessionActive = true
        }
        return Action(
            startSession = needStart,
            stopSession = false,
            triggerResend = false,
            shouldHide = verdictShouldHide ?: true,
        )
    }

    fun onVerdict(verdict: Int, config: ConfigSnapshot): Action {
        if (activeCallId == null) return Action()
        if (!config.masterEnabled || !config.headsCallEnabled) {
            return stopIfActive(triggerResendOnReveal = true)
        }

        val nextHide = verdict != AntiPeepProtocol.VERDICT_OWNER_ALONE
        val prevEffective = verdictShouldHide ?: true
        verdictShouldHide = nextHide
        return Action(
            triggerResend = nextHide != prevEffective,
            shouldHide = nextHide,
        )
    }

    fun onError(errorCode: Int): Action {
        val hadActive = activeCallId != null
        sessionActive = false
        if (!hadActive) return Action()

        val prevEffective = verdictShouldHide ?: true
        return if (errorCode == AntiPeepProtocol.ERROR_CANCELED) {
            activeCallId = null
            verdictShouldHide = null
            Action(stopSession = false, triggerResend = false, shouldHide = false)
        } else {
            // Fail-open on no enrolled face / camera contention so the user can see who is calling
            verdictShouldHide = false
            Action(
                stopSession = false,
                triggerResend = prevEffective,
                shouldHide = false,
            )
        }
    }

    fun onCallEnded(): Action {
        return stopIfActive(triggerResendOnReveal = false)
    }

    fun onConfigChanged(config: ConfigSnapshot): Action {
        if (activeCallId == null) return Action()
        if (!config.masterEnabled || !config.headsCallEnabled) {
            val wasHidden = verdictShouldHide ?: true
            return stopIfActive(triggerResendOnReveal = wasHidden)
        }
        return Action(shouldHide = verdictShouldHide ?: true)
    }

    private fun stopIfActive(triggerResendOnReveal: Boolean): Action {
        val wasSession = sessionActive
        val wasActive = activeCallId != null
        sessionActive = false
        activeCallId = null
        verdictShouldHide = null
        return Action(
            stopSession = wasSession,
            triggerResend = wasActive && triggerResendOnReveal,
            shouldHide = false,
        )
    }
}
