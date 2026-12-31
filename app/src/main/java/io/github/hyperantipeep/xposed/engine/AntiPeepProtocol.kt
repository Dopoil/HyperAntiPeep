package io.github.hyperantipeep.xposed.engine

import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.TargetScope

/**
 * Protocol constants, Binder IPC contract, and HyperOS face service error mappings
 * for the unified HyperOS Anti-Peep engine.
 */
object AntiPeepProtocol {
    /** System service hosting our SELinux-safe piggyback Binder transaction channel inside system_server. */
    const val CARRIER_SERVICE_NAME = "security"

    /** Fallback system_server Binder service if a future HyperOS release renames or drops `"security"`. */
    const val FALLBACK_CARRIER_SERVICE_NAME = "activity"

    /** Custom transaction code inside IBinder.FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION. */
    const val BRIDGE_TX_CODE = 0x00484150

    const val INTERFACE_DESCRIPTOR = "io.github.hyperantipeep.IHyperAntiPeepService"
    const val CALLBACK_DESCRIPTOR = "io.github.hyperantipeep.IHyperAntiPeepCallback"
    const val ENGINE_HOST_DESCRIPTOR = "io.github.hyperantipeep.IHyperAntiPeepEngineHost"

    // Bridge sub-operations multiplexed under BRIDGE_TX_CODE (clients <-> system_server)
    const val OP_PING = 1
    const val OP_HAS_ENROLLED_FACES = 2
    const val OP_GET_HARDWARE_STATE = 3
    const val OP_START_SESSION = 4
    const val OP_CANCEL_SESSION = 5
    const val OP_REGISTER_ENGINE_HOST = 6
    const val OP_GET_DIAGNOSTIC_FACE_STATUS = 7
    const val OP_SCAN_CONFLICT_MODULES = 8

    // Engine host transaction codes (system_server relay -> SystemUI engine host)
    const val HOST_OP_HAS_ENROLLED_FACES = 1
    const val HOST_OP_START_SESSION = 2
    const val HOST_OP_CANCEL_SESSION = 3
    const val HOST_OP_GET_FACE_DIAGNOSTIC_STATUS = 4
    const val HOST_OP_GET_RUNTIME_DIAGNOSTICS = 5

    // Callback transaction codes (from system_server -> client Binder)
    const val CB_ON_VERDICT = 1
    const val CB_ON_ERROR = 2

    // Hardware AON availability state reported by OP_GET_HARDWARE_STATE
    const val HW_STATE_UNKNOWN = 0
    const val HW_STATE_NATIVE_AON_PRESENT = 1
    const val HW_STATE_NATIVE_AON_ABSENT = 2

    // Tri-state diagnostic face enrollment status reported by OP_GET_DIAGNOSTIC_FACE_STATUS
    const val FACE_DIAG_UNKNOWN = 0
    const val FACE_DIAG_ENROLLED = 1
    const val FACE_DIAG_NOT_ENROLLED = 2
    const val FACE_DIAG_UNAVAILABLE = 3

    // Verification verdicts delivered to clients
    const val VERDICT_OWNER_ALONE = 0
    const val VERDICT_NOT_OWNER = 1
    const val VERDICT_MULTI_FACE = 2

    // Engine error codes delivered via CB_ON_ERROR
    const val ERROR_CANCELED = -5
    const val ERROR_PREEMPTED = -6
    const val ERROR_HW_UNAVAILABLE = -10
    const val ERROR_CAMERA_OPEN_FAILED = -11
    const val ERROR_FACE_NOT_ENROLLED = -12

    // android.hardware.face.MiuiFaceConstants (verified on HyperOS 3.0.3 miui-framework.jar)
    const val MIUI_FACE_ERROR_CANCELED = 2000
    const val MIUI_FACE_ERROR_SERVICE_BUSY = 2001
    const val MIUI_FACE_ERROR_SERVICE_IDLE = 2002
    const val MIUI_FACE_ERROR_TIMEOUT = 2003
    const val MIUI_FACE_ERROR_BINDER_CALL = 2100
    const val MIUI_FACE_ACQUIRED_MULTI_FACE = 27
    const val MIUI_FACE_ACQUIRED_DARKLIGHT = 30
    const val MIUI_FACE_ACQUIRED_OPEN_CAMERA_FAIL = 1000

    // Standard android.hardware.biometrics.BiometricFaceConstants acquired codes
    const val FACE_ACQUIRED_INSUFFICIENT = 1
    const val FACE_ACQUIRED_TOO_BRIGHT = 2
    const val FACE_ACQUIRED_TOO_DARK = 3

    // Standard android.hardware.biometrics.BiometricFaceConstants
    const val FACE_ERROR_HW_UNAVAILABLE = 1
    const val FACE_ERROR_UNABLE_TO_PROCESS = 2
    const val FACE_ERROR_TIMEOUT = 3
    const val FACE_ERROR_NO_SPACE = 4
    const val FACE_ERROR_CANCELED = 5
    const val FACE_ERROR_UNABLE_TO_REMOVE = 6
    const val FACE_ERROR_LOCKOUT = 7
    const val FACE_ERROR_VENDOR = 8
    const val FACE_ERROR_LOCKOUT_PERMANENT = 9
    const val FACE_ERROR_USER_CANCELED = 10
    const val FACE_ERROR_NOT_ENROLLED = 11
    const val FACE_ERROR_HW_NOT_PRESENT = 12

    /** HyperOS Dual Apps (应用双开 / XSpace) user ID. */
    const val XSPACE_USER_ID = 999

    const val MAX_EXTERNAL_PREEMPTIONS = 3
    const val MIN_PREEMPT_COOLDOWN_MS = 1500L

    /**
     * Minimum cooldown after actively canceling an in-flight face attempt (watchdog timeout or
     * rapid session switch). Covers asynchronous TEE secure camera disconnect (~250-333ms on
     * SM8750 / HyperOS 4 `mifaced`) so the next attempt does not collide with `miface-camera` mutex.
     */
    const val SELF_CANCEL_RETRY_FLOOR_MS = 450L

    /**
     * Minimum recheck interval after a successful TEE secure camera auth so aggressive user tuning
     * (e.g. 200ms slider or 350ms FAST preset) does not collide with asynchronous disconnect.
     */
    const val TEE_SUCCESS_RECHECK_FLOOR_MS = 400L

    /**
     * Maximum consecutive transient `FACE_ERROR_HW_UNAVAILABLE (1)` retries before escalating to
     * fatal `ERROR_HW_UNAVAILABLE` fail-open.
     */
    const val MAX_TRANSIENT_HW_UNAVAILABLE = 3

    // Time-sliced Camera2 hybrid multi-face probe timing constants
    const val MULTI_FACE_RELEASE_GAP_MS = 100L

    /** Initial gap before Camera2 multi-face probe on TEE secure camera devices (~250-320ms disconnect). */
    const val MULTI_FACE_TEE_RELEASE_GAP_MS = 320L

    const val MULTI_FACE_CAMERA_BUSY_RETRY_DELAY_MS = 100L
    const val MULTI_FACE_MAX_BUSY_RETRIES = 3
    const val MULTI_FACE_RECENT_PEEPER_WINDOW_MS = 3_000L
    const val MULTI_FACE_BUSY_COOLDOWN_MS = 10_000L
    const val MULTI_FACE_PERMISSION_COOLDOWN_MS = 60_000L

    /** Auto-sleep timeout when lockscreen wakes with no owner face present. */
    const val LOCKSCREEN_AUTH_TIMEOUT_MS = 5_000L

    /** Tighter watchdog timeout used during presence rechecks after the owner is already verified. */
    const val RECHECK_ATTEMPT_TIMEOUT_MS = 500L

    /** Extended watchdogs used when ambient lux or HAL feedback confirms extreme low light. */
    const val LOW_LIGHT_INITIAL_TIMEOUT_MS = 4_000L
    const val LOW_LIGHT_HIGH_CAP_INITIAL_TIMEOUT_MS = 4_800L
    const val LOW_LIGHT_RECHECK_TIMEOUT_MS = 1_000L

    /** Accelerated follow-up poll delay when a multi-face probe observes zero faces mid-session. */
    const val RECHECK_NO_FACE_FAST_POLL_MS = 100L

    fun isLowLightAcquiredHint(code: Int, helpString: CharSequence? = null): Boolean {
        if (code == FACE_ACQUIRED_TOO_DARK || code == MIUI_FACE_ACQUIRED_DARKLIGHT) {
            return true
        }
        val text = helpString?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return false
        return text.contains("太暗") ||
            text.contains("过暗") ||
            text.contains("暗光") ||
            text.contains("光线不足") ||
            text.contains("光线较暗") ||
            text.contains("too dark", ignoreCase = true) ||
            text.contains("low light", ignoreCase = true) ||
            text.contains("dark light", ignoreCase = true)
    }

    fun isCallerAllowed(config: ConfigSnapshot, opPackageName: String?): Boolean {
        if (!config.masterEnabled) return false
        return when (opPackageName) {
            TargetScope.SYSTEM_UI.packageName -> config.headsUpEnabled || config.lockscreenRevealEnabled
            TargetScope.INCALL_UI.packageName -> config.headsCallEnabled
            else -> true
        }
    }

    fun isTimeoutError(errorCode: Int): Boolean {
        return errorCode == FACE_ERROR_TIMEOUT || errorCode == MIUI_FACE_ERROR_TIMEOUT
    }

    fun isPreemptOrCancelError(errorCode: Int): Boolean {
        return errorCode == FACE_ERROR_CANCELED ||
            errorCode == FACE_ERROR_USER_CANCELED ||
            errorCode == MIUI_FACE_ERROR_CANCELED ||
            errorCode == MIUI_FACE_ERROR_SERVICE_BUSY
    }

    fun isTransientHwUnavailableError(errorCode: Int): Boolean {
        return errorCode == FACE_ERROR_HW_UNAVAILABLE
    }

    fun computeHwUnavailableRetryDelayMs(consecutiveCount: Int): Long {
        return when {
            consecutiveCount <= 1 -> 450L
            consecutiveCount == 2 -> 700L
            else -> 1_000L
        }
    }

    fun isFatalFaceError(errorCode: Int): Boolean {
        return when (errorCode) {
            FACE_ERROR_LOCKOUT,
            FACE_ERROR_LOCKOUT_PERMANENT,
            FACE_ERROR_NOT_ENROLLED,
            FACE_ERROR_HW_NOT_PRESENT,
            -> true
            else -> false
        }
    }

    fun mapFaceErrorToEngineError(errorCode: Int): Int {
        return when (errorCode) {
            FACE_ERROR_NOT_ENROLLED -> ERROR_FACE_NOT_ENROLLED
            FACE_ERROR_CANCELED,
            FACE_ERROR_USER_CANCELED,
            MIUI_FACE_ERROR_CANCELED,
            MIUI_FACE_ERROR_SERVICE_BUSY,
            -> ERROR_PREEMPTED
            else -> ERROR_HW_UNAVAILABLE
        }
    }

    fun computeRetryDelayMs(
        consecutiveFailures: Int,
        inGraceWindow: Boolean,
        config: ConfigSnapshot,
    ): Long {
        val maxBackoff = config.backoffMaxMs.toLong().coerceAtLeast(200L)
        if (inGraceWindow) {
            return minOf(200L, maxBackoff)
        }
        return when {
            consecutiveFailures <= 1 -> minOf(150L, maxBackoff)
            consecutiveFailures == 2 -> minOf(280L, maxBackoff)
            consecutiveFailures == 3 -> minOf(450L, maxBackoff)
            else -> maxBackoff
        }
    }
}
