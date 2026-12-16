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
import android.os.Message
import android.os.SystemClock
import android.provider.Settings
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.diagnostics.LspModuleConflictDetector
import io.github.hyperantipeep.diagnostics.RuntimeDiagnosticSignals
import io.github.hyperantipeep.xposed.HookRegistry
import io.github.hyperantipeep.xposed.ModuleLog
import io.github.hyperantipeep.xposed.RemoteConfigClient
import io.github.hyperantipeep.xposed.engine.AntiPeepBinderClient
import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure decision logic for HyperOS heads-up anti-peep so all branching is directly unit-tested.
 */
internal object HeadsUpAntiPeepPolicy {
    const val SETTINGS_KEY_HEADS_UP_AON = "heads_up_hide_sensitive_feature"
    const val AON_MSG_FACE_RESULT = 112
    const val AON_RESULT_ARRAY_LEN = 14
    const val AON_RESULT_FACE_COUNT_INDEX = 6
    const val FLAG_CONTENT_VIEW_PUBLIC = 8

    fun isHeadsUpProtectionActive(config: ConfigSnapshot): Boolean {
        return config.masterEnabled && config.headsUpEnabled
    }

    /**
     * Evaluates whether a heads-up notification entry should undergo our real-time anti-peep check.
     *
     * @param nativeSettingValue Value of `Settings.Global.heads_up_hide_sensitive_feature`
     *   (`1` = enabled, `0` = explicitly disabled in System Settings, `-1` = unset).
     */
    fun isEntryEligible(
        config: ConfigSnapshot,
        packageName: String?,
        isKeyguardShowing: Boolean,
        isFocusNotification: Boolean,
        hasProgressBar: Boolean,
        nativeSettingValue: Int,
    ): Boolean {
        if (!config.shouldProtectHeadsUpPackage(packageName)) return false
        if (nativeSettingValue == 0) return false
        if (isKeyguardShowing) return false
        if (isFocusNotification || hasProgressBar) return false
        return true
    }

    fun verdictToShouldHide(verdict: Int): Boolean {
        return verdict != AntiPeepProtocol.VERDICT_OWNER_ALONE
    }

    /**
     * Builds the `int[14]` payload expected by HyperOS `MiAONManager$mHandler$1` (`what = 112`),
     * where `payload[6] > 1` sets `HeadsUpSensitiveManager.shouldHide = true`.
     */
    fun buildSyntheticAonResult(shouldHide: Boolean): IntArray {
        return IntArray(AON_RESULT_ARRAY_LEN).apply {
            this[AON_RESULT_FACE_COUNT_INDEX] = if (shouldHide) 2 else 1
        }
    }
}

/**
 * Runtime coordinator inside `com.android.systemui` that bridges HyperOS's native heads-up
 * sensitivity pipeline (`MiAONManager` / `HeadsUpSensitiveManager` / `BaseHeadsUpManager` /
 * `SensitiveContentCoordinatorImpl` / `MiuiExpandableNotificationRow`) to our unified
 * 2D face + YuNet [SystemUiEngineHost].
 *
 * Key properties:
 * - Fail-closed on initial arrival (content stays redacted until owner is verified alone).
 * - Live real-time hide & reveal while any protected heads-up banner remains pinned on screen
 *   (supports bystander walk-up mid-banner and owner return without flickering).
 * - Immediate camera session teardown as soon as the last protected heads-up banner dismisses.
 * - Zero interference with Xiaomi AppLock (`entry.hideSensitiveByAppLock`).
 */
object HeadsUpAntiPeepController {
    private const val DISMISS_CLEANUP_DELAY_MS = 550L
    private const val MAX_TRACKED_ENTRY_AGE_MS = 35_000L
    private const val STALE_SWEEP_INTERVAL_MS = 10_000L
    private const val OP_PACKAGE = "com.android.systemui"

    private class TrackedHeadsUpEntry(
        val entryRef: WeakReference<Any>,
        val addedAtMs: Long,
    )

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val listenerRegistered = AtomicBoolean(false)
    private val screenReceiverRegistered = AtomicBoolean(false)

    @Volatile
    private var contextRef: Context? = null

    @Volatile
    private var keyguardManagerRef: KeyguardManager? = null

    @Volatile
    private var miAonManagerRef: Any? = null

    @Volatile
    private var headsUpSensitiveManagerRef: Any? = null

    @Volatile
    private var sensitiveCoordinatorRef: Any? = null

    @Volatile
    private var initializedDefaultSetting: Boolean = false

    // Lightweight lock-free runtime self-diagnostic counters (read-only via SystemUI engine host)
    private val imFocusSkipCounter = AtomicInteger(0)
    @Volatile
    private var lastImFocusSkippedPackage: String = ""
    private val nativeSwitchOffSkipCounter = AtomicInteger(0)

    // Main-thread guarded state
    private val activeHeadsUpEntries = LinkedHashMap<String, TrackedHeadsUpEntry>()
    private var activeSessionToken: Binder? = null
    private var activeSessionUserId: Int = 0
    private var pendingUserIdHint: Int = 0
    private var latestShouldHide: Boolean? = null

    // Cached reflection method
    @Volatile
    private var invalidateListMethod: Method? = null

    private val staleSweepRunnable = object : Runnable {
        override fun run() {
            pruneStaleEntriesLocked("periodic_sweep")
            if (activeHeadsUpEntries.isNotEmpty()) {
                mainHandler.postDelayed(this, STALE_SWEEP_INTERVAL_MS)
            }
        }
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                onAllHeadsUpCleared("screen_off")
            }
        }
    }

    fun ensureConfigListenerRegistered() {
        if (!listenerRegistered.compareAndSet(false, true)) return
        RemoteConfigClient.addListener { updated ->
            mainHandler.post { onLiveConfigChanged(updated) }
        }
    }

    private fun isHeadsUpActive(config: ConfigSnapshot = RemoteConfigClient.current): Boolean {
        return HeadsUpAntiPeepPolicy.isHeadsUpProtectionActive(config)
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
            keyguardManagerRef = runCatching {
                app.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            }.getOrNull()
        }
        SystemUiEngineHost.ensureStarted(contextRef)
        registerScreenOffReceiverIfNeeded()
    }

    private fun registerScreenOffReceiverIfNeeded() {
        val ctx = contextRef ?: return
        if (!screenReceiverRegistered.compareAndSet(false, true)) return
        runCatching {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(screenOffReceiver, filter)
            }
        }.onFailure { tr ->
            screenReceiverRegistered.set(false)
            ModuleLog.d("[SystemUI] Heads-up screen-off receiver registration skipped: ${tr.message}")
        }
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

    fun onMiAonBind(aonManager: Any): Boolean {
        miAonManagerRef = aonManager
        captureContext(HookRegistry.getFieldValue(aonManager, "context") as? Context)
        HookRegistry.setFieldValue(aonManager, "serviceConnected", true)
        HookRegistry.setFieldValue(aonManager, "aonServiceRebindTimes", 0)
        ensureNativeSettingInitialized(aonManager)
        ModuleLog.i("[SystemUI] MiAONManager bound to unified 2D Face + YuNet engine")
        return true
    }

    fun onHeadsUpSensitiveManagerSeen(manager: Any) {
        headsUpSensitiveManagerRef = manager
        captureContext(HookRegistry.getFieldValue(manager, "context") as? Context)
        val aon = HookRegistry.getFieldValue(manager, "aonManager")
        if (aon != null) {
            miAonManagerRef = aon
        }
        ensureNativeSettingInitialized(manager)
    }

    fun evaluateShouldApplyAon(manager: Any, entry: Any?): Boolean {
        onHeadsUpSensitiveManagerSeen(manager)
        val cfg = RemoteConfigClient.currentFresh()
        if (!isHeadsUpActive(cfg) || entry == null) {
            return false
        }

        val context = (HookRegistry.getFieldValue(manager, "context") as? Context) ?: contextRef
        val nativeSetting = readNativeSetting(context)

        val keyguardController = HookRegistry.getFieldValue(manager, "keyguardStateController")
        val isKeyguardShowing = (HookRegistry.getFieldValue(keyguardController, "mShowing") as? Boolean)
            ?: resolveKeyguardLockedFallback()

        val sbn = NotificationCompatExtractor.extractStatusBarNotification(entry)
        val pkg = NotificationCompatExtractor.extractPackageName(entry)
        val isFocus = NotificationCompatExtractor.isFocusNotification(entry, sbn)
        val hasProgress = NotificationCompatExtractor.hasProgressBar(sbn)

        val eligible = HeadsUpAntiPeepPolicy.isEntryEligible(
            config = cfg,
            packageName = pkg,
            isKeyguardShowing = isKeyguardShowing,
            isFocusNotification = isFocus,
            hasProgressBar = hasProgress,
            nativeSettingValue = nativeSetting,
        )
        recordRuntimeSkipObservation(
            config = cfg,
            packageName = pkg,
            eligible = eligible,
            isKeyguardShowing = isKeyguardShowing,
            isFocusNotification = isFocus,
            nativeSettingValue = nativeSetting,
        )
        if (eligible && context != null) {
            // Keep HyperOS's cached boolean aligned so internal checks stay consistent
            HookRegistry.setFieldValue(manager, "isFeatureOnSettings", true)
        }
        return eligible
    }

    private fun recordRuntimeSkipObservation(
        config: ConfigSnapshot,
        packageName: String?,
        eligible: Boolean,
        isKeyguardShowing: Boolean,
        isFocusNotification: Boolean,
        nativeSettingValue: Int,
    ) {
        if (nativeSettingValue == 1) {
            nativeSwitchOffSkipCounter.set(0)
        }
        if (eligible || isKeyguardShowing || !config.shouldProtectHeadsUpPackage(packageName)) return
        if (nativeSettingValue == 0) {
            nativeSwitchOffSkipCounter.incrementAndGet()
            return
        }
        if (isFocusNotification && LspModuleConflictDetector.isKnownImPackage(packageName)) {
            lastImFocusSkippedPackage = packageName.orEmpty()
            imFocusSkipCounter.incrementAndGet()
        }
    }

    fun snapshotRuntimeDiagnostics(): RuntimeDiagnosticSignals {
        return RuntimeDiagnosticSignals(
            imFocusSkipCount = imFocusSkipCounter.get(),
            lastImFocusPackage = lastImFocusSkippedPackage,
            nativeSwitchOffSkipCount = nativeSwitchOffSkipCounter.get(),
        )
    }

    fun shouldEnsurePublicContentView(entry: Any?): Boolean {
        val cfg = RemoteConfigClient.currentFresh()
        if (!isHeadsUpActive(cfg)) return false
        val pkg = NotificationCompatExtractor.extractPackageName(entry) ?: return false
        return cfg.shouldProtectHeadsUpPackage(pkg)
    }

    fun onRequestAonResult(manager: Any, entry: Any?) {
        onHeadsUpSensitiveManagerSeen(manager)
        if (!isHeadsUpActive()) return
        val userId = NotificationCompatExtractor.extractUserId(entry)
        runOnMain {
            pendingUserIdHint = userId
        }
    }

    /**
     * HyperOS 4 R8-inlined takeover for `HeadsUpSensitiveManager.requestAonResult(NotificationEntry)`
     * when `MiAONManager.startAONFaceCheck()` is absent (inlined directly into `requestAonResult`).
     *
     * Always short-circuits native `IMiAON.registerListener` / `dispatchFaceCheckFailed` so heads-up
     * notifications run strictly on our unified 2D face + YuNet engine (or fail open when disabled).
     */
    fun onInlinedRequestAonResult(manager: Any, entry: Any?): Boolean {
        onHeadsUpSensitiveManagerSeen(manager)
        val cfg = RemoteConfigClient.currentFresh()
        if (!isHeadsUpActive(cfg)) {
            runOnMain {
                HookRegistry.setFieldValue(manager, "shouldHide", java.lang.Boolean.FALSE)
                dispatchSyntheticResultToMiAonLocked(shouldHide = false)
            }
            return true
        }

        val userId = NotificationCompatExtractor.extractUserId(entry)
        val aonManager = HookRegistry.getFieldValue(manager, "aonManager") ?: miAonManagerRef
        if (aonManager != null) {
            miAonManagerRef = aonManager
        }

        val existingShouldHide = HookRegistry.getFieldValue(manager, "shouldHide")
        if (existingShouldHide != null) {
            refreshPurgeRunnable(manager)
            runOnMain {
                pendingUserIdHint = userId
                startOrKeepSessionLocked(userId)
            }
            return true
        }

        if (aonManager != null) {
            val listener = HookRegistry.getFieldValue(manager, "aonResultListener")
            @Suppress("UNCHECKED_CAST")
            val listeners = HookRegistry.getFieldValue(aonManager, "mAONResultListeners") as? MutableSet<Any>
            if (listener != null && listeners != null && !listeners.contains(listener)) {
                runCatching { listeners.add(listener) }
            }
        }

        val now = System.currentTimeMillis()
        HookRegistry.setFieldValue(manager, "headsUpWaitUntil", now + 500L)
        if (aonManager != null) {
            HookRegistry.setFieldValue(aonManager, "serviceConnected", true)
            HookRegistry.setFieldValue(aonManager, "startTime", now)
            HookRegistry.setFieldValue(aonManager, "faceCheckListenerRegistered", true)
        }

        runOnMain {
            pendingUserIdHint = userId
            if (activeHeadsUpEntries.isEmpty() && latestShouldHide == null) {
                latestShouldHide = true
                HookRegistry.setFieldValue(manager, "shouldHide", java.lang.Boolean.TRUE)
                dispatchSyntheticResultToMiAonLocked(shouldHide = true)
            } else if (HookRegistry.getFieldValue(manager, "shouldHide") == null) {
                val effective = latestShouldHide ?: true
                HookRegistry.setFieldValue(manager, "shouldHide", java.lang.Boolean.valueOf(effective))
                dispatchSyntheticResultToMiAonLocked(shouldHide = effective)
            }
            startOrKeepSessionLocked(userId)
        }
        return true
    }

    /**
     * HyperOS 4 R8-inlined takeover for static
     * `HeadsUpSensitiveManager.access$unregisterAONResultListener(HeadsUpSensitiveManager)`
     * when `MiAONManager.endAONFaceCheck()` is absent.
     */
    fun onInlinedUnregisterAonListener(manager: Any): Boolean {
        onHeadsUpSensitiveManagerSeen(manager)
        val aonManager = HookRegistry.getFieldValue(manager, "aonManager") ?: miAonManagerRef
        if (aonManager != null) {
            miAonManagerRef = aonManager
        }
        val listener = HookRegistry.getFieldValue(manager, "aonResultListener")

        runOnMain {
            if (!isHeadsUpActive() || activeHeadsUpEntries.isEmpty()) {
                if (aonManager != null && listener != null) {
                    @Suppress("UNCHECKED_CAST")
                    val listeners = HookRegistry.getFieldValue(aonManager, "mAONResultListeners") as? MutableSet<Any>
                    runCatching { listeners?.remove(listener) }
                }
                stopSessionLocked("inlined_unregister_idle")
                if (aonManager != null) {
                    HookRegistry.setFieldValue(aonManager, "faceCheckListenerRegistered", false)
                    HookRegistry.setFieldValue(aonManager, "startTime", 0L)
                    HookRegistry.setFieldValue(aonManager, "resultTime", Long.MAX_VALUE)
                }
            } else {
                ModuleLog.d(
                    "[SystemUI] Keeping live anti-peep session active on inlined unregister " +
                        "(pinnedHeadsUp=${activeHeadsUpEntries.size})"
                )
            }
        }
        return true
    }

    private fun refreshPurgeRunnable(manager: Any) {
        val handler = HookRegistry.getFieldValue(manager, "mHandler") as? Handler ?: return
        val runnable = HookRegistry.getFieldValue(manager, "runnable") as? Runnable ?: return
        val delay = (HookRegistry.getFieldValue(manager, "DELAY_PURGE_AON_RESULT") as? Long) ?: 1_000L
        runCatching {
            handler.removeCallbacks(runnable)
            handler.postDelayed(runnable, delay)
        }
    }

    fun onStartAonFaceCheck(aonManager: Any): Boolean {
        miAonManagerRef = aonManager
        val cfg = RemoteConfigClient.currentFresh()
        if (!isHeadsUpActive(cfg)) {
            runOnMain {
                headsUpSensitiveManagerRef?.let { mgr ->
                    HookRegistry.setFieldValue(mgr, "shouldHide", java.lang.Boolean.FALSE)
                }
                dispatchSyntheticResultToMiAonLocked(shouldHide = false)
            }
            return true
        }

        HookRegistry.setFieldValue(aonManager, "serviceConnected", true)
        HookRegistry.setFieldValue(aonManager, "startTime", System.currentTimeMillis())
        HookRegistry.setFieldValue(aonManager, "faceCheckListenerRegistered", true)

        runOnMain {
            if (activeHeadsUpEntries.isEmpty() && latestShouldHide == null) {
                // Fail-closed on fresh heads-up arrival and release HyperOS's 500ms pre-display
                // stall immediately as hidden so the banner pops down with 0ms lag, never leaks
                // plaintext before verification, and smoothly spring-expands once verified.
                latestShouldHide = true
                headsUpSensitiveManagerRef?.let { mgr ->
                    HookRegistry.setFieldValue(mgr, "shouldHide", java.lang.Boolean.TRUE)
                }
                dispatchSyntheticResultToMiAonLocked(shouldHide = true)
            }
            startOrKeepSessionLocked(pendingUserIdHint)
        }
        return true
    }

    fun onEndAonFaceCheck(aonManager: Any): Boolean {
        miAonManagerRef = aonManager
        runOnMain {
            if (!isHeadsUpActive() || activeHeadsUpEntries.isEmpty()) {
                stopSessionLocked("endAONFaceCheck_idle")
                HookRegistry.setFieldValue(aonManager, "faceCheckListenerRegistered", false)
                HookRegistry.setFieldValue(aonManager, "startTime", 0L)
                HookRegistry.setFieldValue(aonManager, "resultTime", Long.MAX_VALUE)
            } else {
                ModuleLog.d(
                    "[SystemUI] Keeping live anti-peep session active " +
                        "(pinnedHeadsUp=${activeHeadsUpEntries.size})"
                )
            }
        }
        return true
    }

    /**
     * Suppresses HyperOS's 1000ms `DELAY_PURGE_AON_RESULT` timer while any protected heads-up
     * banner is still displayed so real-time anti-peep stays active for the full banner duration.
     */
    fun shouldSuppressPurgeRunnable(): Boolean {
        if (!isHeadsUpActive()) return false
        return activeHeadsUpEntries.isNotEmpty()
    }

    fun onHeadsUpShown(rawEntry: Any?) {
        if (rawEntry == null || !isHeadsUpActive()) return
        val entry = NotificationCompatExtractor.unwrapEntry(rawEntry) ?: rawEntry
        val manager = headsUpSensitiveManagerRef
        val eligible = if (manager != null) {
            evaluateShouldApplyAon(manager, entry)
        } else {
            // Standalone fallback if HeadsUpSensitiveManager is renamed or absent on future HyperOS/Android
            val cfg = RemoteConfigClient.currentFresh()
            val sbn = NotificationCompatExtractor.extractStatusBarNotification(entry)
            val pkg = NotificationCompatExtractor.extractPackageName(entry)
            HeadsUpAntiPeepPolicy.isEntryEligible(
                config = cfg,
                packageName = pkg,
                isKeyguardShowing = resolveKeyguardLockedFallback(),
                isFocusNotification = NotificationCompatExtractor.isFocusNotification(entry, sbn),
                hasProgressBar = NotificationCompatExtractor.hasProgressBar(sbn),
                nativeSettingValue = readNativeSetting(contextRef),
            )
        }
        if (!eligible) return

        val key = NotificationCompatExtractor.extractKey(entry)
            ?: NotificationCompatExtractor.extractKey(rawEntry)
            ?: return
        val userId = NotificationCompatExtractor.extractUserId(entry)

        runOnMain {
            pruneStaleEntriesLocked("onHeadsUpShown")
            val alreadyTrackedSameEntry = activeHeadsUpEntries[key]?.entryRef?.get() === entry
            activeHeadsUpEntries[key] = TrackedHeadsUpEntry(
                entryRef = WeakReference(entry),
                addedAtMs = SystemClock.elapsedRealtime(),
            )
            pendingUserIdHint = userId
            startOrKeepSessionLocked(userId)
            mainHandler.removeCallbacks(staleSweepRunnable)
            mainHandler.postDelayed(staleSweepRunnable, STALE_SWEEP_INTERVAL_MS)

            val hideNow = latestShouldHide ?: true
            if (alreadyTrackedSameEntry && !hideNow) {
                // Entry is already tracked and revealed; avoid flashing it back to hidden on re-entry.
                applyHideStateToEntryLocked(entry, shouldHide = false, animated = false)
            } else {
                // Always land fail-closed on initial frame; if owner was already verified during
                // pre-display inflation, bloom open smoothly with our 120Hz spring right after attach.
                applyHideStateToEntryLocked(entry, shouldHide = true, animated = false)
                if (!hideNow) {
                    mainHandler.postDelayed(
                        {
                            val tracked = activeHeadsUpEntries[key]?.entryRef?.get()
                            if (tracked !== entry || latestShouldHide != false) return@postDelayed
                            val row = NotificationCompatExtractor.extractRow(entry) as? android.view.View
                            if (row != null && (!row.isAttachedToWindow || row.height <= 0)) {
                                row.post {
                                    if (activeHeadsUpEntries[key]?.entryRef?.get() === entry && latestShouldHide == false) {
                                        applyHideStateToEntryLocked(entry, shouldHide = false, animated = true)
                                    }
                                }
                            } else {
                                applyHideStateToEntryLocked(entry, shouldHide = false, animated = true)
                            }
                        },
                        80L,
                    )
                }
            }
            ModuleLog.d(
                "[SystemUI] Heads-up tracked: key=$key userId=$userId hideNow=$hideNow " +
                    "reentry=$alreadyTrackedSameEntry active=${activeHeadsUpEntries.size}"
            )
        }
    }

    fun onHeadsUpRemoved(headsUpEntryOrKey: Any?) {
        if (headsUpEntryOrKey == null) return
        val entry = NotificationCompatExtractor.unwrapEntry(headsUpEntryOrKey)
        val key = (headsUpEntryOrKey as? String)
            ?: NotificationCompatExtractor.extractKey(entry)
            ?: NotificationCompatExtractor.extractKey(headsUpEntryOrKey)
            ?: return

        runOnMain {
            val removed = activeHeadsUpEntries.remove(key)?.entryRef?.get() ?: return@runOnMain
            // Delay clearing AON flags until the heads-up exit animation (~350-450ms) completes
            // so a still-hidden banner never flashes un-redacted while sliding away.
            mainHandler.postDelayed(
                {
                    if (key !in activeHeadsUpEntries) {
                        val realAppLock = NotificationRevealAnimator.isRealAppLockHidden(removed)
                        NotificationCompatExtractor.setSensitiveFlag(removed, "hideSensitiveByAON", false)
                        NotificationCompatExtractor.setSensitiveFlag(removed, "hideSensitiveByAppLock", realAppLock)
                    }
                },
                DISMISS_CLEANUP_DELAY_MS,
            )
            teardownIfNoActiveHeadsUpLocked("headsUpDismissed")
            ModuleLog.d("[SystemUI] Heads-up removed: key=$key remaining=${activeHeadsUpEntries.size}")
        }
    }

    fun onAllHeadsUpCleared(reason: String) {
        runOnMain {
            if (activeHeadsUpEntries.isEmpty() && activeSessionToken == null) return@runOnMain
            val snapshot = activeHeadsUpEntries.values.mapNotNull { it.entryRef.get() }
            activeHeadsUpEntries.clear()
            mainHandler.removeCallbacks(staleSweepRunnable)
            for (entry in snapshot) {
                val realAppLock = NotificationRevealAnimator.isRealAppLockHidden(entry)
                NotificationCompatExtractor.setSensitiveFlag(entry, "hideSensitiveByAON", false)
                NotificationCompatExtractor.setSensitiveFlag(entry, "hideSensitiveByAppLock", realAppLock)
            }
            teardownIfNoActiveHeadsUpLocked(reason)
            ModuleLog.d("[SystemUI] Cleared all tracked heads-up entries ($reason)")
        }
    }

    private fun pruneStaleEntriesLocked(reason: String) {
        if (activeHeadsUpEntries.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        var pruned = 0
        val it = activeHeadsUpEntries.entries.iterator()
        while (it.hasNext()) {
            val tracked = it.next().value
            val entry = tracked.entryRef.get()
            val expired = now - tracked.addedAtMs > MAX_TRACKED_ENTRY_AGE_MS
            val rowDetached = if (entry != null && now - tracked.addedAtMs > 4_000L) {
                val row = NotificationCompatExtractor.extractRow(entry) as? android.view.View
                row != null && !row.isAttachedToWindow
            } else {
                false
            }
            if (entry == null || expired || rowDetached) {
                it.remove()
                pruned++
            }
        }
        if (pruned > 0) {
            ModuleLog.d("[SystemUI] Pruned $pruned stale heads-up entry(s) ($reason)")
            teardownIfNoActiveHeadsUpLocked("stale_pruned:$reason")
        }
    }

    private fun teardownIfNoActiveHeadsUpLocked(reason: String) {
        if (activeHeadsUpEntries.isNotEmpty()) return
        mainHandler.removeCallbacks(staleSweepRunnable)
        latestShouldHide = null
        headsUpSensitiveManagerRef?.let { mgr ->
            HookRegistry.setFieldValue(mgr, "shouldHide", null)
        }
        stopSessionLocked(reason)
        miAonManagerRef?.let { aon ->
            HookRegistry.setFieldValue(aon, "faceCheckListenerRegistered", false)
            HookRegistry.setFieldValue(aon, "startTime", 0L)
            HookRegistry.setFieldValue(aon, "resultTime", Long.MAX_VALUE)
        }
    }

    private fun startOrKeepSessionLocked(userId: Int) {
        if (activeSessionToken != null) {
            if (activeSessionUserId == userId) return
            stopSessionLocked("userSwitch")
        }

        val token = Binder()
        activeSessionToken = token
        activeSessionUserId = userId

        val listener = object : AntiPeepBinderClient.SessionListener {
            override fun onVerdict(faceCount: Int, verdict: Int, flags: Int) {
                mainHandler.post {
                    if (activeSessionToken !== token) return@post
                    handleVerdictLocked(faceCount, verdict)
                }
            }

            override fun onError(errorCode: Int) {
                mainHandler.post {
                    if (activeSessionToken !== token) return@post
                    handleErrorLocked(errorCode)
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
            ModuleLog.w("[SystemUI] SystemUiEngineHost.startLocalSession failed; failing open")
            activeSessionToken = null
            handleFailOpenLocked("local_engine_start_failed")
        } else {
            ModuleLog.d("[SystemUI] Started anti-peep heads-up session userId=$userId")
        }
    }

    private fun stopSessionLocked(reason: String) {
        val token = activeSessionToken ?: return
        activeSessionToken = null
        SystemUiEngineHost.cancelLocalSession(token, OP_PACKAGE)
        ModuleLog.d("[SystemUI] Stopped anti-peep heads-up session ($reason)")
    }

    private fun handleVerdictLocked(faceCount: Int, verdict: Int) {
        val shouldHide = HeadsUpAntiPeepPolicy.verdictToShouldHide(verdict)
        val changed = latestShouldHide != shouldHide
        latestShouldHide = shouldHide

        headsUpSensitiveManagerRef?.let { mgr ->
            HookRegistry.setFieldValue(mgr, "shouldHide", java.lang.Boolean.valueOf(shouldHide))
        }

        // Unblock any entry currently waiting in HyperOS's 500ms pre-display stall queue
        dispatchSyntheticResultToMiAonLocked(shouldHide)

        // Update all currently visible pinned heads-up banners live with 120Hz soft-spring motion.
        // Because NotificationRevealAnimator already synchronizes mSensitive & mShowingPublic on
        // the live row, avoid an immediate pipeline invalidation that could clobber the animation.
        pruneStaleEntriesLocked("verdict")
        if (activeHeadsUpEntries.isNotEmpty()) {
            for (tracked in activeHeadsUpEntries.values) {
                val entry = tracked.entryRef.get() ?: continue
                applyHideStateToEntryLocked(entry, shouldHide, animated = changed)
            }
        }

        ModuleLog.d(
            "[SystemUI] Heads-up verdict: faces=$faceCount verdict=$verdict " +
                "shouldHide=$shouldHide active=${activeHeadsUpEntries.size}"
        )
    }

    private fun handleErrorLocked(errorCode: Int) {
        activeSessionToken = null
        when (errorCode) {
            AntiPeepProtocol.ERROR_CANCELED -> {
                ModuleLog.d("[SystemUI] Anti-peep session canceled (screen off)")
                latestShouldHide = null
            }
            else -> {
                ModuleLog.w("[SystemUI] Anti-peep engine error=$errorCode; failing open for heads-up")
                handleFailOpenLocked("engine_error_$errorCode")
            }
        }
    }

    private fun handleFailOpenLocked(reason: String) {
        latestShouldHide = false
        headsUpSensitiveManagerRef?.let { mgr ->
            HookRegistry.setFieldValue(mgr, "shouldHide", java.lang.Boolean.FALSE)
        }
        dispatchSyntheticResultToMiAonLocked(shouldHide = false)
        if (activeHeadsUpEntries.isNotEmpty()) {
            for (tracked in activeHeadsUpEntries.values) {
                val entry = tracked.entryRef.get() ?: continue
                applyHideStateToEntryLocked(entry, shouldHide = false, animated = true)
            }
            requestSensitivePipelineInvalidation()
        }
        ModuleLog.d("[SystemUI] Fail-open applied ($reason)")
    }

    private fun onLiveConfigChanged(updated: ConfigSnapshot) {
        if (!isHeadsUpActive(updated)) {
            if (activeHeadsUpEntries.isNotEmpty() || activeSessionToken != null || latestShouldHide != null) {
                tearDownCustomHeadsUpStateLocked("config_disabled")
            }
        } else {
            miAonManagerRef?.let { aon ->
                HookRegistry.setFieldValue(aon, "serviceConnected", true)
                HookRegistry.setFieldValue(aon, "aonServiceRebindTimes", 0)
            }
        }
    }

    private fun tearDownCustomHeadsUpStateLocked(reason: String) {
        stopSessionLocked(reason)
        mainHandler.removeCallbacks(staleSweepRunnable)
        if (activeHeadsUpEntries.isNotEmpty()) {
            for (tracked in activeHeadsUpEntries.values) {
                val entry = tracked.entryRef.get() ?: continue
                applyHideStateToEntryLocked(entry, shouldHide = false, animated = true)
            }
            activeHeadsUpEntries.clear()
            requestSensitivePipelineInvalidation()
        }
        latestShouldHide = null
        headsUpSensitiveManagerRef?.let { mgr ->
            HookRegistry.setFieldValue(mgr, "shouldHide", null)
        }
        miAonManagerRef?.let { aon ->
            HookRegistry.setFieldValue(aon, "faceCheckListenerRegistered", false)
            HookRegistry.setFieldValue(aon, "startTime", 0L)
            HookRegistry.setFieldValue(aon, "resultTime", Long.MAX_VALUE)
        }
    }

    private fun dispatchSyntheticResultToMiAonLocked(shouldHide: Boolean) {
        val mgr = headsUpSensitiveManagerRef
        val waiting = HookRegistry.getFieldValue(mgr, "entriesWaitForAONResult") as? Collection<*>
        if (waiting.isNullOrEmpty()) return

        val aon = miAonManagerRef ?: return
        val mHandler = HookRegistry.getFieldValue(aon, "mHandler") as? Handler ?: return
        val payload = HeadsUpAntiPeepPolicy.buildSyntheticAonResult(shouldHide)
        Message.obtain(mHandler, HeadsUpAntiPeepPolicy.AON_MSG_FACE_RESULT, payload).sendToTarget()
    }

    private fun applyHideStateToEntryLocked(entry: Any, shouldHide: Boolean, animated: Boolean) {
        val realAppLock = NotificationRevealAnimator.isRealAppLockHidden(entry)
        val effectiveHide = shouldHide || realAppLock
        NotificationCompatExtractor.setSensitiveFlag(entry, "hideSensitiveByAON", shouldHide)
        // HyperOS 3 mirrors hideSensitiveByAON into hideSensitiveByAppLock on NotificationEntry
        // (and HyperOS 4 mirrors both onto entry.mSbn / ExpandedNotification); keep them aligned.
        NotificationCompatExtractor.setSensitiveFlag(entry, "hideSensitiveByAppLock", effectiveHide)

        val row = NotificationCompatExtractor.extractRow(entry) ?: return
        NotificationRevealAnimator.applySensitiveState(
            rowObj = row,
            shouldHide = effectiveHide,
            isHeadsUp = true,
            animated = animated,
            sensitiveHiddenInGeneral = false,
        )
    }

    private fun requestSensitivePipelineInvalidation() {
        val coord = sensitiveCoordinatorRef ?: return
        val method = invalidateListMethod ?: return
        runCatching {
            if (method.parameterCount == 1) {
                method.invoke(coord, "HyperAntiPeep")
            } else {
                method.invoke(coord)
            }
        }
    }

    private fun resolveKeyguardLockedFallback(): Boolean {
        val km = keyguardManagerRef ?: return false
        return runCatching { km.isKeyguardLocked }.getOrDefault(false)
    }

    private fun ensureNativeSettingInitialized(holder: Any) {
        if (initializedDefaultSetting) return
        val context = HookRegistry.getFieldValue(holder, "context") as? Context ?: return
        initializedDefaultSetting = true
        runCatching {
            val cr = context.contentResolver
            val current = Settings.Global.getInt(cr, HeadsUpAntiPeepPolicy.SETTINGS_KEY_HEADS_UP_AON, -1)
            if (current == -1) {
                val cfg = RemoteConfigClient.current
                if (cfg.masterEnabled && cfg.headsUpEnabled) {
                    Settings.Global.putInt(cr, HeadsUpAntiPeepPolicy.SETTINGS_KEY_HEADS_UP_AON, 1)
                    ModuleLog.i("[SystemUI] Initialized Settings.Global.${HeadsUpAntiPeepPolicy.SETTINGS_KEY_HEADS_UP_AON}=1")
                }
            }
        }.onFailure { tr ->
            ModuleLog.d("[SystemUI] Could not initialize default native heads-up AON setting: ${tr.message}")
        }
    }

    private fun readNativeSetting(context: Context?): Int {
        if (context == null) return 1
        return runCatching {
            Settings.Global.getInt(
                context.contentResolver,
                HeadsUpAntiPeepPolicy.SETTINGS_KEY_HEADS_UP_AON,
                -1,
            )
        }.getOrDefault(-1)
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }
}
