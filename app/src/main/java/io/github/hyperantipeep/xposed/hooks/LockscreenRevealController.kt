package io.github.hyperantipeep.xposed.hooks

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import io.github.hyperantipeep.config.AntiPeepConfig
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.xposed.HookRegistry
import io.github.hyperantipeep.xposed.ModuleLog
import io.github.hyperantipeep.xposed.RemoteConfigClient
import io.github.hyperantipeep.xposed.engine.AntiPeepBinderClient
import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runtime coordinator inside `com.android.systemui` implementing lockscreen face-reveal
 * notifications without unlocking the device.
 *
 * Works natively with HyperOS 3's `NotificationLockscreenUserManagerImpl.needsRedaction`,
 * `SensitiveContentCoordinatorImpl`, and `ExpandableNotificationRow.setHideSensitiveAnimIfInitialized`
 * (native 360ms cross-fade + stack spring height animation), while strictly respecting:
 * - Xiaomi AppLock (`entry.hideSensitiveByAppLock`)
 * - Native HyperOS lockscreen face unlock (`face_unlcok_apply_for_lock`)
 * - Zero camera activation when no eligible redacted notifications exist on the lockscreen
 * - Instant zero-animation re-redaction on screen-off
 */
object LockscreenRevealController {
    private const val OP_PACKAGE = "com.android.systemui"
    private const val SETTING_FACE_UNLOCK_LOCKSCREEN_TYPO = "face_unlcok_apply_for_lock"
    private const val SETTING_FACE_UNLOCK_LOCKSCREEN_STD = "face_unlock_apply_for_lock"
    private const val REDACTION_TYPE_NONE = LockscreenRevealStateMachine.REDACTION_TYPE_NONE
    private const val TOUCH_RETRY_DEBOUNCE_MS = 180L

    /**
     * Lock-free O(1) fast-path flag checked by `NotificationShadeWindowView.dispatchTouchEvent`.
     * False 99.99% of the time so normal 120Hz touch dispatch incurs only a single volatile read.
     */
    @Volatile
    var isAwaitingTimedOutRetry: Boolean = false
        private set

    @Volatile
    var isAwaitingLockscreenScan: Boolean = false
        private set

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val stateMachine = LockscreenRevealStateMachine()
    private val inflationDepth = ThreadLocal.withInitial { 0 }
    private val screenReceiverRegistered = AtomicBoolean(false)
    private val configListenerRegistered = AtomicBoolean(false)
    private val pendingEnvEvalScheduled = AtomicBoolean(false)
    private val trackedProtectedKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var lastOtpRevealSetting: Boolean = false

    @Volatile
    private var contextRef: Context? = null

    @Volatile
    private var powerManagerRef: PowerManager? = null

    @Volatile
    private var keyguardManagerRef: KeyguardManager? = null

    @Volatile
    private var sensitiveCoordinatorRef: Any? = null

    @Volatile
    private var lockscreenUserManagerRef: WeakReference<Any>? = null

    @Volatile
    private var keyguardStateControllerRef: Any? = null

    @Volatile
    private var statusBarStateControllerRef: Any? = null

    @Volatile
    private var invalidateListMethod: Method? = null

    @Volatile
    private var updatePublicModeMethod: Method? = null

    @Volatile
    private var powerUserActivity3Method: Method? = null

    @Volatile
    private var powerUserActivity2Method: Method? = null

    @Volatile
    private var powerUserActivityResolved: Boolean = false

    // Main-thread guarded runtime state
    private val eligibleEntries = LinkedHashMap<String, WeakReference<Any>>()
    private val timedOutEntryPostTimes = LinkedHashMap<String, Long>()
    private var passBuffer: LinkedHashMap<String, WeakReference<Any>>? = null
    private var activeSessionToken: Binder? = null
    private var activeUserId: Int = 0
    private var keyguardShowing: Boolean = false
    private var keyguardOccluded: Boolean = false
    private var interactiveOverride: Boolean? = null
    private var stage2TimeoutGraceGranted: Boolean = false
    private var userActivityExtendedThisWake: Boolean = false

    private val timeoutRunnable = object : Runnable {
        override fun run() {
            if (LockscreenRevealStateMachine.shouldGrantStage2TimeoutGrace(
                    currentState = stateMachine.state,
                    stage2FreezeActive = ScreenFillLightController.isLockscreenStage2FreezeActive,
                    graceAlreadyGranted = stage2TimeoutGraceGranted,
                )
            ) {
                stage2TimeoutGraceGranted = true
                mainHandler.postDelayed(
                    this,
                    LockscreenRevealStateMachine.STAGE2_IN_FLIGHT_TIMEOUT_GRACE_MS,
                )
                ModuleLog.d(
                    "[SystemUI] Deferred lockscreen auth timeout by " +
                        "${LockscreenRevealStateMachine.STAGE2_IN_FLIGHT_TIMEOUT_GRACE_MS}ms " +
                        "(Stage 1 matched, awaiting Stage 2 YuNet)"
                )
                return
            }
            val timeoutMs = RemoteConfigClient.current.lockscreenAuthTimeoutMs
            val transition = stateMachine.onAuthTimeout()
            applyTransitionLocked(transition, reason = "lockscreen_timeout(${timeoutMs}ms)")
        }
    }

    private val touchRetryRunnable = Runnable {
        retryFromTimedOutLocked("lockscreen_touch", requestManualFillBoost = true)
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    mainHandler.post {
                        mainHandler.removeCallbacks(touchRetryRunnable)
                        ScreenFillLightController.onScreenOff()
                        interactiveOverride = false
                        userActivityExtendedThisWake = false
                        val transition = stateMachine.onScreenOff()
                        applyTransitionLocked(transition, reason = "screen_off")
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    mainHandler.post {
                        interactiveOverride = true
                        evaluateEnvironmentLocked("screen_on")
                    }
                }
                Intent.ACTION_USER_PRESENT -> {
                    mainHandler.post {
                        keyguardShowing = false
                        evaluateEnvironmentLocked("user_present")
                    }
                }
            }
        }
    }

    fun ensureInitialized() {
        if (configListenerRegistered.compareAndSet(false, true)) {
            lastOtpRevealSetting = RemoteConfigClient.current.lockscreenRevealOtp
            RemoteConfigClient.addListener { updated ->
                mainHandler.post {
                    val otpChanged = updated.lockscreenRevealOtp != lastOtpRevealSetting
                    lastOtpRevealSetting = updated.lockscreenRevealOtp
                    evaluateEnvironmentLocked("config_changed")
                    if (otpChanged && stateMachine.isRevealed) {
                        requestSensitivePipelineInvalidation("HyperAntiPeepOtpToggle")
                    }
                }
            }
        }
    }

    fun captureContext(context: Context?) {
        if (context == null) return
        if (contextRef != null &&
            SystemUiEngineHost.isReadyAndRegistered &&
            screenReceiverRegistered.get()
        ) {
            return
        }
        if (contextRef == null) {
            val app = context.applicationContext ?: context
            contextRef = app
            powerManagerRef = runCatching {
                app.getSystemService(Context.POWER_SERVICE) as? PowerManager
            }.getOrNull()
            keyguardManagerRef = runCatching {
                app.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            }.getOrNull()
        }
        SystemUiEngineHost.ensureStarted(contextRef)
        ScreenFillLightController.ensureInitialized(contextRef)
        registerScreenReceiverIfNeeded()
    }

    fun captureSensitiveCoordinator(coordinator: Any?) {
        if (coordinator == null) return
        sensitiveCoordinatorRef = coordinator
        captureContext(NotificationCompatExtractor.extractCoordinatorContext(coordinator))
        NotificationRevealAnimator.captureSensitiveControllerFromCoordinator(coordinator)
        if (invalidateListMethod == null) {
            invalidateListMethod = HookRegistry.findMethod(
                coordinator.javaClass,
                "invalidateList",
                String::class.java,
            ) ?: HookRegistry.findMethod(coordinator.javaClass, "invalidateList")
        }
    }

    fun captureLockscreenUserManager(manager: Any?) {
        if (manager == null) return
        if (lockscreenUserManagerRef?.get() !== manager) {
            lockscreenUserManagerRef = WeakReference(manager)
            captureContext(
                HookRegistry.getFieldValue(manager, "mContext") as? Context
                    ?: HookRegistry.getFieldValue(manager, "context") as? Context,
            )
            if (updatePublicModeMethod == null) {
                updatePublicModeMethod = HookRegistry.findMethod(manager.javaClass, "updatePublicMode")
            }
        }
    }

    fun onKeyguardStateChanged(controller: Any?, showing: Boolean, occluded: Boolean) {
        if (controller != null) {
            keyguardStateControllerRef = controller
            captureContext(HookRegistry.getFieldValue(controller, "mContext") as? Context)
        }
        runOnMain {
            keyguardShowing = showing
            keyguardOccluded = occluded
            evaluateEnvironmentLocked("keyguard_state(showing=$showing,occluded=$occluded)")
        }
    }

    fun onStatusBarStateChanged(controller: Any?, newState: Int) {
        if (controller != null) {
            statusBarStateControllerRef = controller
        }
        runOnMain {
            if (newState == 0) {
                // SHADE (unlocked): ensure keyguard showing reflects unlocked transition
                keyguardShowing = false
            }
            evaluateEnvironmentLocked("statusbar_state($newState)")
        }
    }

    /**
     * Called from the SystemUI shade window touch hook ONLY when [isAwaitingTimedOutRetry] is true.
     * Debounces `ACTION_DOWN` by [TOUCH_RETRY_DEBOUNCE_MS] (180ms) so double-tap-to-sleep cleanly
     * cancels before waking the front camera, while picking up and touching a dimming lockscreen
     * immediately restarts verification.
     */
    fun onLockscreenTouchEvent(event: MotionEvent?) {
        if (event == null || event.actionMasked != MotionEvent.ACTION_DOWN) return
        if (isAwaitingTimedOutRetry) {
            mainHandler.removeCallbacks(touchRetryRunnable)
            mainHandler.postDelayed(touchRetryRunnable, TOUCH_RETRY_DEBOUNCE_MS)
        } else if (isAwaitingLockscreenScan) {
            // In dark rooms, tapping the lockscreen while scanning requests a gentle fill boost
            ScreenFillLightController.requestManualBoost(FillLightScene.LOCKSCREEN)
        }
    }

    fun enterInflation() {
        inflationDepth.set((inflationDepth.get() ?: 0) + 1)
    }

    fun exitInflation() {
        val next = ((inflationDepth.get() ?: 0) - 1).coerceAtLeast(0)
        inflationDepth.set(next)
    }

    fun beginSensitiveRenderPass(coordinator: Any?) {
        captureSensitiveCoordinator(coordinator)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            passBuffer = LinkedHashMap()
        }
    }

    fun endSensitiveRenderPass() {
        if (Looper.myLooper() != Looper.getMainLooper()) return
        val collected = passBuffer ?: return
        passBuffer = null
        eligibleEntries.clear()
        eligibleEntries.putAll(collected)
        trackedProtectedKeys.clear()
        trackedProtectedKeys.addAll(collected.keys)
        evaluateEnvironmentLocked("render_pass(eligible=${eligibleEntries.size})")
    }

    /**
     * Thread-safe check used by `NotificationRowBinderImpl.inflateContentViews` safeguard to keep
     * `FLAG_CONTENT_VIEW_PUBLIC` required for lockscreen-protected entries even if an unknown
     * Android / HyperOS caller invokes inflation with `redactionType == 0`.
     */
    fun isTrackedProtectedEntry(entry: Any?): Boolean {
        if (entry == null) return false
        val key = NotificationCompatExtractor.extractKey(entry) ?: return false
        return key in trackedProtectedKeys
    }

    /**
     * Evaluates whether a natively-redacted lockscreen notification should be temporarily
     * un-redacted because the owner's face was verified alone on the lockscreen.
     *
     * @param nativeNeedsRedaction Result returned by HyperOS's original `needsRedaction(entry)`.
     * @return Effective `needsRedaction` value (`false` reveals the notification content).
     */
    fun filterNeedsRedaction(entry: Any?, nativeNeedsRedaction: Boolean): Boolean {
        if (!nativeNeedsRedaction || entry == null) return nativeNeedsRedaction
        val cfg = RemoteConfigClient.currentFresh()
        return if (shouldRevealRedactedEntry(entry, cfg)) false else true
    }

    /**
     * Android 16 / 17 `NotificationLockscreenUserManagerImpl.getRedactionType(EntryAdapter)` adapter.
     * Preserves non-zero redaction type during inflation, respects the user's OTP toggle for
     * `REDACTION_TYPE_OTP (2)`, and returns `REDACTION_TYPE_NONE (0)` once the owner is verified
     * alone on the lockscreen.
     */
    fun filterRedactionType(entry: Any?, nativeRedactionType: Int): Int {
        if (nativeRedactionType == REDACTION_TYPE_NONE || entry == null) return nativeRedactionType
        val cfg = RemoteConfigClient.currentFresh()
        if (!LockscreenRevealStateMachine.isRedactionTypeEligible(nativeRedactionType, cfg)) {
            return nativeRedactionType
        }
        return if (shouldRevealRedactedEntry(entry, cfg)) REDACTION_TYPE_NONE else nativeRedactionType
    }

    private fun shouldRevealRedactedEntry(entry: Any, cfg: ConfigSnapshot): Boolean {
        // During view inflation, always keep FLAG_CONTENT_VIEW_PUBLIC required so mPublicLayout
        // remains ready for instant re-redaction on peeper detection or screen-off.
        if ((inflationDepth.get() ?: 0) > 0) return false

        if (!cfg.masterEnabled || !cfg.lockscreenRevealEnabled) return false

        // Strictly respect Xiaomi AppLock — query the real AppLock controller directly so a stale
        // AON flag copied into entry.hideSensitiveByAppLock never blocks lockscreen reveal.
        if (NotificationRevealAnimator.isRealAppLockHidden(entry)) return false

        val pkg = NotificationCompatExtractor.extractPackageName(entry)
        if (!cfg.shouldProtectLockscreenPackage(pkg)) return false

        val key = NotificationCompatExtractor.extractKey(entry)
        if (key != null && Looper.myLooper() == Looper.getMainLooper()) {
            val targetMap = passBuffer ?: eligibleEntries
            targetMap[key] = WeakReference(entry)
            trackedProtectedKeys.add(key)
            activeUserId = NotificationCompatExtractor.extractUserId(entry)
        }

        if (stateMachine.isRevealed) {
            return true
        }

        scheduleDeferredEnvEval()
        return false
    }

    private fun scheduleDeferredEnvEval() {
        if (!pendingEnvEvalScheduled.compareAndSet(false, true)) return
        mainHandler.post {
            pendingEnvEvalScheduled.set(false)
            evaluateEnvironmentLocked("needs_redaction_probe")
        }
    }

    private fun buildCurrentEnvironmentLocked(): LockscreenRevealStateMachine.Environment {
        pruneDeadEligibleEntriesLocked()
        val cfg = RemoteConfigClient.currentFresh()
        return LockscreenRevealStateMachine.Environment(
            keyguardShowing = resolveKeyguardShowing(),
            keyguardOccluded = resolveKeyguardOccluded(),
            interactive = resolveInteractive(),
            dozing = resolveDozing(),
            hasEligibleRedactedNotifs = eligibleEntries.isNotEmpty(),
            nativeFaceUnlockActive = isNativeLockscreenFaceUnlockEnabled(),
            config = cfg,
        )
    }

    private fun evaluateEnvironmentLocked(reason: String) {
        val env = buildCurrentEnvironmentLocked()
        val transition = stateMachine.onEnvironmentChanged(env)
        applyTransitionLocked(transition, reason)

        if (stateMachine.state == LockscreenRevealStateMachine.State.TIMED_OUT &&
            env.hasEligibleRedactedNotifs
        ) {
            val currentPostTimes = snapshotEligiblePostTimesLocked()
            if (LockscreenRevealStateMachine.hasNewOrUpdatedEntry(timedOutEntryPostTimes, currentPostTimes)) {
                val retryTransition = stateMachine.onTimedOutRetry(env, SystemClock.elapsedRealtime())
                applyTransitionLocked(retryTransition, reason = "new_notification:$reason")
            }
        }
    }

    private fun retryFromTimedOutLocked(reason: String, requestManualFillBoost: Boolean = false) {
        if (stateMachine.state != LockscreenRevealStateMachine.State.TIMED_OUT) return
        val env = buildCurrentEnvironmentLocked()
        val transition = stateMachine.onTimedOutRetry(env, SystemClock.elapsedRealtime())
        applyTransitionLocked(transition, reason)
        if (requestManualFillBoost && transition.newState == LockscreenRevealStateMachine.State.CHECKING) {
            ScreenFillLightController.requestManualBoost(FillLightScene.LOCKSCREEN)
        }
    }

    private fun snapshotEligiblePostTimesLocked(): Map<String, Long> {
        val result = LinkedHashMap<String, Long>(eligibleEntries.size)
        for ((key, ref) in eligibleEntries) {
            val entry = ref.get() ?: continue
            result[key] = NotificationCompatExtractor.extractPostTime(entry)
        }
        return result
    }

    private fun applyTransitionLocked(
        transition: LockscreenRevealStateMachine.Transition,
        reason: String,
    ) {
        val lockscreenFillActiveBeforeTransition = ScreenFillLightController.isLockscreenFillActive
        if (transition.newState == LockscreenRevealStateMachine.State.IDLE) {
            userActivityExtendedThisWake = false
        }
        if (LockscreenRevealStateMachine.shouldExtendLockscreenTimeoutOnReveal(
                previousState = transition.previousState,
                newState = transition.newState,
                fillLightActive = lockscreenFillActiveBeforeTransition,
                alreadyExtendedThisWake = userActivityExtendedThisWake,
            )
        ) {
            userActivityExtendedThisWake = true
            extendLockscreenUserActivityOnceLocked()
        }

        isAwaitingTimedOutRetry = (transition.newState == LockscreenRevealStateMachine.State.TIMED_OUT)
        isAwaitingLockscreenScan = (transition.newState == LockscreenRevealStateMachine.State.CHECKING)
        val lockscreenVerifiedGuarding =
            transition.newState == LockscreenRevealStateMachine.State.REVEALED_GUARDING
        ScreenFillLightController.updateLockscreenState(
            awaitingVerification = isAwaitingLockscreenScan,
            verifiedGuarding = lockscreenVerifiedGuarding,
            instantDismiss = transition.instantHide,
        )
        if (transition.newState == LockscreenRevealStateMachine.State.TIMED_OUT) {
            if (transition.previousState != LockscreenRevealStateMachine.State.TIMED_OUT) {
                timedOutEntryPostTimes.clear()
                timedOutEntryPostTimes.putAll(snapshotEligiblePostTimesLocked())
            }
        } else {
            timedOutEntryPostTimes.clear()
            mainHandler.removeCallbacks(touchRetryRunnable)
        }

        if (transition.cancelTimeoutWatchdog) {
            mainHandler.removeCallbacks(timeoutRunnable)
            stage2TimeoutGraceGranted = false
        }
        if (transition.stopSession) {
            stopSessionLocked(reason)
        }
        if (transition.startSession) {
            startSessionLocked(activeUserId)
        }
        if (transition.armTimeoutWatchdog) {
            stage2TimeoutGraceGranted = false
            val timeoutMs = RemoteConfigClient.current.lockscreenAuthTimeoutMs
                .coerceIn(
                    AntiPeepConfig.LOCKSCREEN_AUTH_TIMEOUT_RANGE.first,
                    AntiPeepConfig.LOCKSCREEN_AUTH_TIMEOUT_RANGE.last,
                ).toLong()
            mainHandler.removeCallbacks(timeoutRunnable)
            mainHandler.postDelayed(timeoutRunnable, timeoutMs)
        }
        if (transition.revealChanged) {
            if (transition.instantHide) {
                forceInstantRedactTrackedEntriesLocked()
            } else {
                animateTrackedEntriesLocked(shouldHide = !transition.isRevealed)
            }
            requestSensitivePipelineInvalidation(
                if (transition.isRevealed) "HyperAntiPeepLockscreenReveal" else "HyperAntiPeepLockscreenHide"
            )
            ModuleLog.i(
                "[SystemUI] Lockscreen reveal=${transition.isRevealed} " +
                    "(${transition.previousState} -> ${transition.newState}, reason=$reason, " +
                    "instant=${transition.instantHide})"
            )
        } else if (transition.previousState != transition.newState) {
            ModuleLog.d(
                "[SystemUI] Lockscreen state ${transition.previousState} -> ${transition.newState} ($reason)"
            )
        }
    }

    private fun startSessionLocked(userId: Int) {
        if (activeSessionToken != null) return
        val token = Binder()
        activeSessionToken = token

        val listener = object : AntiPeepBinderClient.SessionListener {
            override fun onVerdict(faceCount: Int, verdict: Int, flags: Int) {
                mainHandler.post {
                    if (activeSessionToken !== token) return@post
                    val cfg = RemoteConfigClient.current
                    val transition = stateMachine.onVerdict(verdict, cfg)
                    applyTransitionLocked(transition, reason = "verdict=$verdict(faces=$faceCount)")
                }
            }

            override fun onError(errorCode: Int) {
                mainHandler.post {
                    if (activeSessionToken !== token) return@post
                    activeSessionToken = null
                    val transition = stateMachine.onEngineError(errorCode)
                    applyTransitionLocked(transition, reason = "engine_error=$errorCode")
                }
            }
        }

        val started = SystemUiEngineHost.startLocalSession(
            context = contextRef,
            token = token,
            userId = userId,
            opPackageName = OP_PACKAGE,
            listener = listener,
        )
        if (!started) {
            activeSessionToken = null
            val transition = stateMachine.onEngineError(AntiPeepProtocol.ERROR_HW_UNAVAILABLE)
            applyTransitionLocked(transition, reason = "local_engine_start_failed")
            ModuleLog.w("[SystemUI] Lockscreen anti-peep startLocalSession failed")
        } else {
            ModuleLog.d("[SystemUI] Started lockscreen reveal session userId=$userId")
        }
    }

    private fun stopSessionLocked(reason: String) {
        val token = activeSessionToken ?: return
        activeSessionToken = null
        SystemUiEngineHost.cancelLocalSession(token, OP_PACKAGE)
        ModuleLog.d("[SystemUI] Stopped lockscreen reveal session ($reason)")
    }

    private fun pruneDeadEligibleEntriesLocked() {
        val it = eligibleEntries.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value.get() == null) {
                trackedProtectedKeys.remove(entry.key)
                it.remove()
            }
        }
    }

    private fun animateTrackedEntriesLocked(shouldHide: Boolean) {
        pruneDeadEligibleEntriesLocked()
        for (ref in eligibleEntries.values) {
            val entry = ref.get() ?: continue
            val appLockHidden = NotificationRevealAnimator.isRealAppLockHidden(entry)
            val effectiveHide = shouldHide || appLockHidden
            val row = NotificationCompatExtractor.extractRow(entry) ?: continue
            NotificationRevealAnimator.applySensitiveState(
                rowObj = row,
                shouldHide = effectiveHide,
                isHeadsUp = false,
                animated = true,
                sensitiveHiddenInGeneral = true,
            )
        }
    }

    private fun forceInstantRedactTrackedEntriesLocked() {
        pruneDeadEligibleEntriesLocked()
        for (ref in eligibleEntries.values) {
            val entry = ref.get() ?: continue
            val row = NotificationCompatExtractor.extractRow(entry) ?: continue
            NotificationRevealAnimator.applySensitiveState(
                rowObj = row,
                shouldHide = true,
                isHeadsUp = false,
                animated = false,
                sensitiveHiddenInGeneral = true,
            )
        }
    }

    private fun requestSensitivePipelineInvalidation(reason: String) {
        val coord = sensitiveCoordinatorRef
        val method = invalidateListMethod
        if (coord != null && method != null) {
            val ok = runCatching {
                if (method.parameterCount == 1) {
                    method.invoke(coord, reason)
                } else {
                    method.invoke(coord)
                }
                true
            }.getOrDefault(false)
            if (ok) return
        }
        // Fallback for future Android / HyperOS builds if SensitiveContentCoordinatorImpl changes
        val mgr = lockscreenUserManagerRef?.get() ?: return
        val updateMethod = updatePublicModeMethod ?: return
        runCatching { updateMethod.invoke(mgr) }
    }

    private fun resolveKeyguardShowing(): Boolean {
        val ctrl = keyguardStateControllerRef
        if (ctrl != null) {
            val fromCtrl = HookRegistry.getFieldValue(ctrl, "mShowing") as? Boolean
            if (fromCtrl != null) return fromCtrl
        }
        val km = keyguardManagerRef
        if (km != null) {
            return runCatching { km.isKeyguardLocked }.getOrDefault(keyguardShowing)
        }
        return keyguardShowing
    }

    private fun resolveKeyguardOccluded(): Boolean {
        val ctrl = keyguardStateControllerRef ?: return keyguardOccluded
        return (HookRegistry.getFieldValue(ctrl, "mOccluded") as? Boolean) ?: keyguardOccluded
    }

    private fun extendLockscreenUserActivityOnceLocked() {
        val pm = powerManagerRef ?: return
        if (!powerUserActivityResolved) {
            powerUserActivityResolved = true
            powerUserActivity3Method = HookRegistry.findMethod(
                pm.javaClass,
                "userActivity",
                Long::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
            )
            if (powerUserActivity3Method == null) {
                powerUserActivity2Method = HookRegistry.findMethod(
                    pm.javaClass,
                    "userActivity",
                    Long::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!,
                )
            }
        }
        val nowUptime = SystemClock.uptimeMillis()
        val invoked = runCatching {
            val m3 = powerUserActivity3Method
            if (m3 != null) {
                // USER_ACTIVITY_EVENT_OTHER = 0, flags = 0 (mirrors native Gaze keep-awake, zero WakeLock)
                m3.invoke(pm, nowUptime, 0, 0)
                true
            } else {
                val m2 = powerUserActivity2Method ?: return@runCatching false
                m2.invoke(pm, nowUptime, false)
                true
            }
        }.onFailure { tr ->
            ModuleLog.d("[SystemUI] PowerManager.userActivity renewal skipped: ${tr.message}")
        }.getOrDefault(false)
        if (invoked) {
            ModuleLog.d(
                "[SystemUI] Extended lockscreen sleep clock once via PowerManager.userActivity " +
                    "(dark-room reading sync)"
            )
        }
    }

    private fun resolveInteractive(): Boolean {
        val pm = powerManagerRef
        if (pm != null) {
            return runCatching { pm.isInteractive }.getOrDefault(interactiveOverride ?: true)
        }
        return interactiveOverride ?: true
    }

    private fun resolveDozing(): Boolean {
        val ctrl = statusBarStateControllerRef ?: return false
        return (HookRegistry.getFieldValue(ctrl, "mIsDozing") as? Boolean) ?: false
    }

    private fun isNativeLockscreenFaceUnlockEnabled(): Boolean {
        val ctx = contextRef ?: return false
        return runCatching {
            val cr = ctx.contentResolver
            Settings.Secure.getInt(cr, SETTING_FACE_UNLOCK_LOCKSCREEN_TYPO, 0) == 1 ||
                Settings.Secure.getInt(cr, SETTING_FACE_UNLOCK_LOCKSCREEN_STD, 0) == 1
        }.getOrDefault(false)
    }

    private fun registerScreenReceiverIfNeeded() {
        val ctx = contextRef ?: return
        if (!screenReceiverRegistered.compareAndSet(false, true)) return
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(screenReceiver, filter)
            }
        }.onFailure { tr ->
            screenReceiverRegistered.set(false)
            ModuleLog.w("[SystemUI] Failed to register lockscreen screen receiver", tr)
        }
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }
}
