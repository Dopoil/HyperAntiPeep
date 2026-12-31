package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.config.TargetScope
import io.github.hyperantipeep.xposed.HookRegistry
import io.github.hyperantipeep.xposed.HookReport
import io.github.hyperantipeep.xposed.ModuleLog
import io.github.hyperantipeep.xposed.RemoteConfigClient
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

/**
 * `com.android.systemui` hooks for HyperOS 3.
 *
 * Stage 2 (Heads-up notification anti-peep):
 * - Unlocks `support_multiple_faces_aon` (`FeatureParser` + `MiuiConfigs.SUPPORT_MULTIPLE_FACES_AON`).
 * - Bridges `MiAONManager` (`bind`, `startAONFaceCheck`, `endAONFaceCheck`) to `AntiPeepBinderClient`.
 * - Enforces per-app allow/deny filter & eligibility policy in `HeadsUpSensitiveManager.shouldApplyAON`.
 * - Tracks pinned heads-up banners via `BaseHeadsUpManager` (`showNotification`, `onEntryRemoved`)
 *   for continuous real-time hide/reveal and immediate camera teardown when dismissed.
 * - Ensures `FLAG_CONTENT_VIEW_PUBLIC` is inflated in `HeadsUpViewBinder.bindHeadsUpView`.
 *
 * Stage 3 (Lockscreen face-reveal notifications without unlocking):
 * - Hooks `NotificationLockscreenUserManagerImpl.needsRedaction(NotificationEntry)` to reveal
 *   eligible non-AppLock notifications once the owner is verified alone on the lockscreen.
 * - Hooks `SensitiveContentCoordinatorImpl.onBeforeRenderList*` to track active redacted lockscreen
 *   entries and trigger native 360ms cross-fade + stack animations via `invalidateList`.
 * - Hooks `NotificationRowBinderImpl.inflateContentViews` to keep `FLAG_CONTENT_VIEW_PUBLIC`
 *   inflated for eligible entries even while revealed.
 * - Hooks `KeyguardStateControllerImpl.notifyKeyguardState` and `StatusBarStateControllerImpl.setState`
 *   to drive clean wake/unlock/occlude lifecycle transitions.
 */
object SystemUiHooks : ScopeHookHandler {
    private val SYSTEM_UI_APP_CANDIDATES = listOf(
        "com.android.systemui.SystemUIApplication",
        "com.android.systemui.application.impl.SystemUIApplicationImpl",
    )
    private const val MI_AON_MANAGER_CLASS = "com.miui.systemui.aon.MiAONManager"
    private val HEADS_UP_SENSITIVE_MGR_CANDIDATES = listOf(
        "com.android.systemui.statusbar.notification.aon.HeadsUpSensitiveManager",
        "com.miui.systemui.notification.aon.HeadsUpSensitiveManager",
    )
    private const val HEADS_UP_SENSITIVE_PURGE_RUNNABLE_CLASS =
        "com.android.systemui.statusbar.notification.aon.HeadsUpSensitiveManager\$runnable\$1"
    private val BASE_HEADS_UP_MGR_CANDIDATES = listOf(
        "com.android.systemui.statusbar.policy.BaseHeadsUpManager",
        "com.android.systemui.statusbar.notification.headsup.HeadsUpManagerImpl",
        "com.android.systemui.statusbar.phone.HeadsUpManagerPhone",
    )
    private val HEADS_UP_VIEW_BINDER_CANDIDATES = listOf(
        "com.android.systemui.statusbar.notification.interruption.HeadsUpViewBinder",
        "com.android.systemui.statusbar.notification.headsup.HeadsUpViewBinder",
    )
    private val HEADS_UP_COORDINATOR_CANDIDATES = listOf(
        "com.android.systemui.statusbar.notification.collection.coordinator.HeadsUpCoordinator",
    )
    private const val HEADS_UP_CHANGED_LISTENER_CLASS =
        "com.android.systemui.statusbar.notification.collection.coordinator.HeadsUpCoordinator\$mOnHeadsUpChangedListener\$1"
    private val SENSITIVE_CONTENT_COORDINATOR_CANDIDATES = listOf(
        "com.android.systemui.statusbar.notification.collection.coordinator.SensitiveContentCoordinatorImpl",
        "com.miui.systemui.notification.collection.coordinator.MiuiSensitiveContentCoordinatorImpl",
    )
    private val LOCKSCREEN_USER_MGR_CANDIDATES = listOf(
        "com.android.systemui.statusbar.NotificationLockscreenUserManagerImpl",
        "com.miui.systemui.statusbar.MiuiNotificationLockscreenUserManagerImpl",
    )
    private const val KEYGUARD_STATE_CTRL_CLASS =
        "com.android.systemui.statusbar.policy.KeyguardStateControllerImpl"
    private const val STATUS_BAR_STATE_CTRL_CLASS =
        "com.android.systemui.statusbar.StatusBarStateControllerImpl"
    private const val NOTIF_ROW_BINDER_CLASS =
        "com.android.systemui.statusbar.notification.collection.inflation.NotificationRowBinderImpl"
    private const val PREPARATION_COORDINATOR_CLASS =
        "com.android.systemui.statusbar.notification.collection.coordinator.PreparationCoordinator"
    private val SHADE_WINDOW_VIEW_CANDIDATES = listOf(
        "com.android.systemui.shade.NotificationShadeWindowView",
        "com.android.systemui.statusbar.phone.NotificationShadeWindowView",
    )
    private val NOTIF_STACK_LAYOUT_CANDIDATES = listOf(
        "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout",
    )

    override val scope: TargetScope = TargetScope.SYSTEM_UI

    override fun install(
        module: XposedModule,
        classLoader: ClassLoader,
        registry: HookRegistry,
    ): HookReport {
        HeadsUpAntiPeepController.ensureConfigListenerRegistered()
        LockscreenRevealController.ensureInitialized()

        var attempted = 0
        var succeeded = 0
        val failed = mutableListOf<String>()

        fun track(id: String, ok: Boolean) {
            attempted++
            if (ok) succeeded++ else failed += id
        }

        // === Stage 2: Heads-up anti-peep ===

        // 0. Early application context bootstrap -> starts AntiPeepEngine & registers system_server relay
        val sysUiAppClass = registry.findClassAny(SYSTEM_UI_APP_CANDIDATES, classLoader)
        if (sysUiAppClass != null) {
            ModuleLog.d("[SystemUI] Resolved application class: ${sysUiAppClass.name}")
        }
        track(
            "SystemUI:SystemUIApplication.onCreate",
            registry.hookProtected(
                registry.findMethod(sysUiAppClass, "onCreate"),
                "SystemUI:SystemUIApplication.onCreate",
                XposedInterface.Hooker { chain ->
                    val res = chain.proceed()
                    val appCtx = chain.thisObject as? android.content.Context
                    if (appCtx != null) {
                        HeadsUpAntiPeepController.captureContext(appCtx)
                        LockscreenRevealController.captureContext(appCtx)
                    }
                    res
                },
            ),
        )

        // 1. FeatureParser + MiuiConfigs unlock
        val featureOk = FeatureFlagHooks.installFeatureParserHook(
            classLoader = classLoader,
            registry = registry,
            scopeTag = "SystemUI",
            allowWhenHeadsUpOff = true,
        )
        track("SystemUI:FeatureParser.getBoolean", featureOk)
        val cfg = RemoteConfigClient.current
        if (FeatureFlagHooks.shouldOverrideFeatureFlag(
                FeatureFlagHooks.FEATURE_MULTIPLE_FACES_AON,
                cfg,
                allowWhenHeadsUpOff = true,
            )
        ) {
            val patched = FeatureFlagHooks.syncMiuiConfigsFlag(classLoader, registry, true)
            ModuleLog.i("[SystemUI] MiuiConfigs.SUPPORT_MULTIPLE_FACES_AON sync=$patched")
        }

        // 2. MiAONManager bridge (bind / startAONFaceCheck / endAONFaceCheck)
        //    On HyperOS 4, R8 inlines startAONFaceCheck into HeadsUpSensitiveManager.requestAonResult
        //    and endAONFaceCheck into static HeadsUpSensitiveManager.access$unregisterAONResultListener.
        val aonClass = registry.findClass(MI_AON_MANAGER_CLASS, classLoader)
        val hsmClass = registry.findClassAny(HEADS_UP_SENSITIVE_MGR_CANDIDATES, classLoader)
        track(
            "SystemUI:MiAONManager.bind",
            registry.hookProtected(
                registry.findMethod(aonClass, "bind"),
                "SystemUI:MiAONManager.bind",
                XposedInterface.Hooker { chain ->
                    val target = chain.thisObject
                    if (target != null && HeadsUpAntiPeepController.onMiAonBind(target)) {
                        return@Hooker null
                    }
                    chain.proceed()
                },
            ),
        )
        val startAonMethod = registry.findMethod(aonClass, "startAONFaceCheck")
        val directStartAonHooked = if (startAonMethod != null) {
            registry.hookProtected(
                startAonMethod,
                "SystemUI:MiAONManager.startAONFaceCheck",
                XposedInterface.Hooker { chain ->
                    val target = chain.thisObject
                    if (target != null && HeadsUpAntiPeepController.onStartAonFaceCheck(target)) {
                        return@Hooker null
                    }
                    chain.proceed()
                },
            )
        } else {
            false
        }

        val endAonMethod = registry.findMethod(aonClass, "endAONFaceCheck")
        var endAonHooked = if (endAonMethod != null) {
            registry.hookProtected(
                endAonMethod,
                "SystemUI:MiAONManager.endAONFaceCheck",
                XposedInterface.Hooker { chain ->
                    val target = chain.thisObject
                    if (target != null && HeadsUpAntiPeepController.onEndAonFaceCheck(target)) {
                        return@Hooker null
                    }
                    chain.proceed()
                },
            )
        } else {
            false
        }
        if (!endAonHooked && hsmClass != null) {
            val inlinedUnregister = registry.findMethod(
                hsmClass,
                "access\$unregisterAONResultListener",
                hsmClass,
            )
            if (inlinedUnregister != null) {
                endAonHooked = registry.hookProtected(
                    inlinedUnregister,
                    "SystemUI:HeadsUpSensitiveManager.access\$unregisterAONResultListener",
                    XposedInterface.Hooker { chain ->
                        val mgr = chain.getArg(0)
                        if (mgr != null && HeadsUpAntiPeepController.onInlinedUnregisterAonListener(mgr)) {
                            return@Hooker null
                        }
                        chain.proceed()
                    },
                )
                if (endAonHooked) {
                    ModuleLog.i(
                        "[SystemUI] MiAONManager.endAONFaceCheck inlined -> bridged via " +
                            "HeadsUpSensitiveManager.access\$unregisterAONResultListener"
                    )
                }
            }
        }
        track("SystemUI:MiAONManager.endAONFaceCheck", endAonHooked)

        // 3. HeadsUpSensitiveManager hooks (shouldApplyAON / requestAonResult / purge runnable)
        val shouldApplyMethods = registry.findAllMethodsByName(hsmClass, "shouldApplyAON")
            .filter { it.parameterCount >= 1 }
        var shouldApplyHooked = false
        for (m in shouldApplyMethods) {
            if (registry.hookProtected(
                    m,
                    "SystemUI:HeadsUpSensitiveManager.shouldApplyAON/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val mgr = chain.thisObject
                        val entry = chain.getArg(0)
                        if (mgr != null) {
                            return@Hooker HeadsUpAntiPeepController.evaluateShouldApplyAon(mgr, entry)
                        }
                        chain.proceed()
                    },
                )
            ) {
                shouldApplyHooked = true
            }
        }
        track("SystemUI:HeadsUpSensitiveManager.shouldApplyAON", shouldApplyHooked)

        val requestAonMethods = registry.findAllMethodsByName(hsmClass, "requestAonResult")
            .filter { it.parameterCount >= 1 }
        var requestAonHooked = false
        for (m in requestAonMethods) {
            if (registry.hookProtected(
                    m,
                    "SystemUI:HeadsUpSensitiveManager.requestAonResult/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val mgr = chain.thisObject
                        val entry = chain.getArg(0)
                        if (mgr != null) {
                            if (!directStartAonHooked &&
                                HeadsUpAntiPeepController.onInlinedRequestAonResult(mgr, entry)
                            ) {
                                return@Hooker null
                            }
                            HeadsUpAntiPeepController.onRequestAonResult(mgr, entry)
                        }
                        chain.proceed()
                    },
                )
            ) {
                requestAonHooked = true
            }
        }
        if (!directStartAonHooked && requestAonHooked) {
            ModuleLog.i(
                "[SystemUI] MiAONManager.startAONFaceCheck inlined -> bridged via " +
                    "HeadsUpSensitiveManager.requestAonResult"
            )
        }
        track("SystemUI:MiAONManager.startAONFaceCheck", directStartAonHooked || requestAonHooked)
        track("SystemUI:HeadsUpSensitiveManager.requestAonResult", requestAonHooked)

        val purgeClass = registry.findClass(HEADS_UP_SENSITIVE_PURGE_RUNNABLE_CLASS, classLoader)
            ?: hsmClass?.declaredClasses?.firstOrNull { Runnable::class.java.isAssignableFrom(it) }
        track(
            "SystemUI:HeadsUpSensitiveManager.purgeRunnable",
            registry.hookProtected(
                registry.findMethod(purgeClass, "run"),
                "SystemUI:HeadsUpSensitiveManager.purgeRunnable",
                XposedInterface.Hooker { chain ->
                    if (HeadsUpAntiPeepController.shouldSuppressPurgeRunnable()) {
                        return@Hooker null
                    }
                    chain.proceed()
                },
            ),
        )

        // 4. Heads-up manager live tracking (showNotification / onEntryAdded fallback, onEntryRemoved + releaseAll)
        val hunMgrClass = registry.findClassAny(BASE_HEADS_UP_MGR_CANDIDATES, classLoader)
        val showMethods = registry.findAllMethodsByName(hunMgrClass, "showNotification")
            .filter { it.parameterCount >= 1 }
        var showHooked = false
        for (m in showMethods) {
            if (registry.hookProtected(
                    m,
                    "SystemUI:HeadsUpManager.showNotification/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val entry = chain.getArg(0)
                        val res = chain.proceed()
                        HeadsUpAntiPeepController.onHeadsUpShown(entry)
                        res
                    },
                )
            ) {
                showHooked = true
            }
        }
        if (!showHooked) {
            // HyperOS 4 inlines showNotification into HeadsUpCoordinatorInjectorImpl and calls
            // HeadsUpManagerImpl.onEntryAdded(HeadsUpEntry, PinnedStatus).
            val addedMethods = registry.findAllMethodsByName(hunMgrClass, "onEntryAdded")
                .filter { it.parameterCount >= 1 }
            for (m in addedMethods) {
                if (registry.hookProtected(
                        m,
                        "SystemUI:HeadsUpManager.onEntryAdded/${m.parameterCount}",
                        XposedInterface.Hooker { chain ->
                            val headsUpEntry = chain.getArg(0)
                            val res = chain.proceed()
                            HeadsUpAntiPeepController.onHeadsUpShown(headsUpEntry)
                            res
                        },
                    )
                ) {
                    showHooked = true
                }
            }
            if (showHooked) {
                ModuleLog.i("[SystemUI] HeadsUpManager.showNotification inlined -> bridged via onEntryAdded")
            }
        }
        track("SystemUI:BaseHeadsUpManager.showNotification", showHooked)

        val removeEntryMethods = registry.findAllMethodsByName(hunMgrClass, "onEntryRemoved")
            .filter { it.parameterCount >= 1 }
        var removeHooked = false
        for (m in removeEntryMethods) {
            if (registry.hookProtected(
                    m,
                    "SystemUI:HeadsUpManager.onEntryRemoved/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val headsUpEntry = chain.getArg(0)
                        val res = chain.proceed()
                        HeadsUpAntiPeepController.onHeadsUpRemoved(headsUpEntry)
                        res
                    },
                )
            ) {
                removeHooked = true
            }
        }
        // Optional supplementary eviction hooks for Android 16 / 17 HeadsUpManagerImpl resilience
        for (m in registry.findAllMethodsByName(hunMgrClass, "removeNotification").filter { it.parameterCount >= 1 }) {
            registry.hookProtected(
                m,
                "SystemUI:HeadsUpManager.removeNotification/${m.parameterCount}",
                XposedInterface.Hooker { chain ->
                    val keyOrEntry = chain.getArg(0)
                    val res = chain.proceed()
                    if (res == null || res == true) {
                        HeadsUpAntiPeepController.onHeadsUpRemoved(keyOrEntry)
                    }
                    res
                },
            )
            if (!removeHooked) removeHooked = true
        }
        for (clearName in listOf("releaseAllImmediately", "unpinAll")) {
            for (m in registry.findAllMethodsByName(hunMgrClass, clearName)) {
                registry.hookProtected(
                    m,
                    "SystemUI:HeadsUpManager.$clearName/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val res = chain.proceed()
                        HeadsUpAntiPeepController.onAllHeadsUpCleared(clearName)
                        res
                    },
                )
            }
        }
        // Track same-key rapid-fire heads-up updates routed through updateNotification(key, alertAgain)
        for (m in registry.findAllMethodsByName(hunMgrClass, "updateNotification").filter { it.parameterCount >= 1 }) {
            registry.hookProtected(
                m,
                "SystemUI:HeadsUpManager.updateNotification/${m.parameterCount}",
                XposedInterface.Hooker { chain ->
                    val mgr = chain.thisObject
                    val keyOrEntry = chain.getArg(0)
                    val alertAgain = (chain.args.getOrNull(1) as? Boolean) ?: true
                    val res = chain.proceed()
                    HeadsUpAntiPeepController.onHeadsUpUpdated(mgr, keyOrEntry, alertAgain)
                    res
                },
            )
        }
        track("SystemUI:BaseHeadsUpManager.onEntryRemoved", removeHooked)

        // 4b. Guard HyperOS HeadsUpCoordinator$mOnHeadsUpChangedListener$1.onHeadsUpStateChanged
        //     against its buggy `applyAon2HeadsUp` early-return that prematurely calls
        //     `unbindHeadsUpView` -> `abortBindCallback` on arrival & retraction.
        val coordClass = registry.findClassAny(HEADS_UP_COORDINATOR_CANDIDATES, classLoader)
        val hunChangedListenerClass = registry.findClass(HEADS_UP_CHANGED_LISTENER_CLASS, classLoader)
            ?: coordClass?.declaredClasses?.firstOrNull { cls ->
                cls.interfaces.any { it.simpleName == "OnHeadsUpChangedListener" } ||
                    registry.findAllMethodsByName(cls, "onHeadsUpStateChanged").any { it.parameterCount == 2 }
            }
        val stateChangedMethods = registry.findAllMethodsByName(hunChangedListenerClass, "onHeadsUpStateChanged")
            .filter { it.parameterCount >= 2 }
        var stateChangedGuarded = false
        for (m in stateChangedMethods) {
            if (registry.hookProtected(
                    m,
                    "SystemUI:HeadsUpCoordinator.onHeadsUpStateChanged/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        HeadsUpAntiPeepController.enterHeadsUpStateChangedGuard()
                        try {
                            chain.proceed()
                        } finally {
                            HeadsUpAntiPeepController.exitHeadsUpStateChangedGuard()
                        }
                    },
                )
            ) {
                stateChangedGuarded = true
            }
        }
        if (stateChangedGuarded) {
            ModuleLog.i(
                "[SystemUI] Guarded ${hunChangedListenerClass?.simpleName}.onHeadsUpStateChanged " +
                    "against premature applyAon2HeadsUp unbind"
            )
        }

        // Track explicit cancelHeadsUpBind so abandoned binds release pending-bind guard immediately
        for (m in registry.findAllMethodsByName(coordClass, "cancelHeadsUpBind").filter { it.parameterCount >= 1 }) {
            registry.hookProtected(
                m,
                "SystemUI:HeadsUpCoordinator.cancelHeadsUpBind/${m.parameterCount}",
                XposedInterface.Hooker { chain ->
                    val entry = chain.getArg(0)
                    val res = chain.proceed()
                    HeadsUpAntiPeepController.onPendingHeadsUpBindCanceled(entry)
                    res
                },
            )
        }

        // 5. HeadsUpViewBinder: guarantee FLAG_CONTENT_VIEW_PUBLIC is inflated for protected banners,
        //    record in-flight binds, and prevent stale unbindHeadsUpView from aborting fresh binds.
        val viewBinderClass = registry.findClassAny(HEADS_UP_VIEW_BINDER_CANDIDATES, classLoader)
        val bindMethods = registry.findAllMethodsByName(viewBinderClass, "bindHeadsUpView")
            .filter { it.parameterCount >= 1 }
        var bindHooked = false
        for (m in bindMethods) {
            if (registry.hookProtected(
                    m,
                    "SystemUI:HeadsUpViewBinder.bindHeadsUpView/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val binder = chain.thisObject
                        val entry = chain.getArg(0)
                        if (binder != null && entry != null &&
                            HeadsUpAntiPeepController.shouldEnsurePublicContentView(entry)
                        ) {
                            ensurePublicViewRequired(binder, entry)
                            HeadsUpAntiPeepController.onPendingHeadsUpBind(entry, source = "bindHeadsUpView")
                        }
                        chain.proceed()
                    },
                )
            ) {
                bindHooked = true
            }
        }
        for (m in registry.findAllMethodsByName(viewBinderClass, "unbindHeadsUpView").filter { it.parameterCount >= 1 }) {
            registry.hookProtected(
                m,
                "SystemUI:HeadsUpViewBinder.unbindHeadsUpView/${m.parameterCount}",
                XposedInterface.Hooker { chain ->
                    val entry = chain.getArg(0)
                    if (HeadsUpAntiPeepController.shouldSuppressUnbindHeadsUpView(entry)) {
                        return@Hooker null
                    }
                    chain.proceed()
                },
            )
        }
        if (!bindHooked) {
            // HyperOS 4 inlines HeadsUpViewBinder.bindHeadsUpView into HeadsUpCoordinator.bindForAsyncHeadsUp(PostedEntry)
            val asyncBindMethods = registry.findAllMethodsByName(coordClass, "bindForAsyncHeadsUp")
                .filter { it.parameterCount >= 1 }
            for (m in asyncBindMethods) {
                if (registry.hookProtected(
                        m,
                        "SystemUI:HeadsUpCoordinator.bindForAsyncHeadsUp/${m.parameterCount}",
                        XposedInterface.Hooker { chain ->
                            val coordinator = chain.thisObject
                            val postedEntry = chain.getArg(0)
                            if (coordinator != null && postedEntry != null) {
                                val entry = HookRegistry.getFieldValue(postedEntry, "entry")
                                    ?: NotificationCompatExtractor.unwrapEntry(postedEntry)
                                val binder = HookRegistry.getFieldValue(coordinator, "mHeadsUpViewBinder")
                                    ?: HookRegistry.getFieldValueByPredicate(coordinator) { field ->
                                        field.type.simpleName.contains("HeadsUpViewBinder")
                                    }
                                if (binder != null && entry != null &&
                                    HeadsUpAntiPeepController.shouldEnsurePublicContentView(entry)
                                ) {
                                    ensurePublicViewRequired(binder, entry)
                                    HeadsUpAntiPeepController.onPendingHeadsUpBind(entry, source = "bindForAsyncHeadsUp")
                                }
                            }
                            chain.proceed()
                        },
                    )
                ) {
                    bindHooked = true
                }
            }
            if (bindHooked) {
                ModuleLog.i(
                    "[SystemUI] HeadsUpViewBinder.bindHeadsUpView inlined -> bridged via " +
                        "HeadsUpCoordinator.bindForAsyncHeadsUp"
                )
            }
        }
        track("SystemUI:HeadsUpViewBinder.bindHeadsUpView", bindHooked)

        // 6. SensitiveContentCoordinatorImpl capture & render pass tracking (shared by Stages 2 & 3)
        val sccClass = registry.findClassAny(SENSITIVE_CONTENT_COORDINATOR_CANDIDATES, classLoader)
        val attachMethod = registry.findAllMethodsByName(sccClass, "attach").firstOrNull()
        track(
            "SystemUI:SensitiveContentCoordinatorImpl.attach",
            registry.hookProtected(
                attachMethod,
                "SystemUI:SensitiveContentCoordinatorImpl.attach",
                XposedInterface.Hooker { chain ->
                    HeadsUpAntiPeepController.captureSensitiveCoordinator(chain.thisObject)
                    LockscreenRevealController.captureSensitiveCoordinator(chain.thisObject)
                    chain.proceed()
                },
            ),
        )

        // === Stage 3: Lockscreen face-reveal notifications ===

        // 7. SensitiveContentCoordinatorImpl.onBeforeRenderList* (track redacted lockscreen set)
        val onBeforeRenderMethod = registry.findMethodsMatching(sccClass) { method ->
            method.name.startsWith("onBeforeRenderList") &&
                method.parameterCount == 1 &&
                List::class.java.isAssignableFrom(method.parameterTypes[0])
        }.firstOrNull()
        track(
            "SystemUI:SensitiveContentCoordinatorImpl.onBeforeRenderList",
            registry.hookProtected(
                onBeforeRenderMethod,
                "SystemUI:SensitiveContentCoordinatorImpl.onBeforeRenderList",
                XposedInterface.Hooker { chain ->
                    LockscreenRevealController.beginSensitiveRenderPass(chain.thisObject)
                    try {
                        chain.proceed()
                    } finally {
                        LockscreenRevealController.endSensitiveRenderPass()
                    }
                },
            ),
        )

        // 8. NotificationLockscreenUserManagerImpl: needsRedaction (Android 15) + getRedactionType (Android 16/17)
        val lockscreenMgrClass = registry.findClassAny(LOCKSCREEN_USER_MGR_CANDIDATES, classLoader)
        var redactionHooked = false
        for (m in registry.findAllMethodsByName(lockscreenMgrClass, "needsRedaction")
            .filter { it.parameterCount >= 1 && it.returnType == Boolean::class.javaPrimitiveType }
        ) {
            if (registry.hookProtected(
                    m,
                    "SystemUI:NotificationLockscreenUserManagerImpl.needsRedaction/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        LockscreenRevealController.captureLockscreenUserManager(chain.thisObject)
                        val entry = chain.getArg(0)
                        val nativeResult = (chain.proceed() as? Boolean) ?: false
                        LockscreenRevealController.filterNeedsRedaction(entry, nativeResult)
                    },
                )
            ) {
                redactionHooked = true
            }
        }
        for (m in registry.findAllMethodsByName(lockscreenMgrClass, "getRedactionType")
            .filter { it.parameterCount >= 1 && it.returnType == Int::class.javaPrimitiveType }
        ) {
            if (registry.hookProtected(
                    m,
                    "SystemUI:NotificationLockscreenUserManagerImpl.getRedactionType/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        LockscreenRevealController.captureLockscreenUserManager(chain.thisObject)
                        val entry = chain.getArg(0)
                        val nativeType = (chain.proceed() as? Int) ?: 0
                        LockscreenRevealController.filterRedactionType(entry, nativeType)
                    },
                )
            ) {
                redactionHooked = true
            }
        }
        track("SystemUI:NotificationLockscreenUserManagerImpl.redaction", redactionHooked)

        // 9. Inflation guards: preserve FLAG_CONTENT_VIEW_PUBLIC (mPublicLayout) during lockscreen reveal
        //    - HyperOS 3 calls needsRedaction inside NotificationRowBinderImpl.inflateContentViews.
        //    - HyperOS 4 (Android 17) computes NotifUiAdjustment.redactionType via getRedactionType
        //      inside PreparationCoordinator.inflateRequiredNotifViews before calling inflateContentViews.
        val rowBinderClass = registry.findClass(NOTIF_ROW_BINDER_CLASS, classLoader)
        val inflateMethods = registry.findAllMethodsByName(rowBinderClass, "inflateContentViews")
        var inflateHooked = false
        for (m in inflateMethods) {
            if (registry.hookProtected(
                    m,
                    "SystemUI:NotificationRowBinderImpl.inflateContentViews/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        LockscreenRevealController.enterInflation()
                        try {
                            val res = chain.proceed()
                            // Secondary safeguard for future Android builds if a caller bypasses
                            // PreparationCoordinator and passes Params(redactionType = 0).
                            val binder = chain.thisObject
                            val entry = chain.args.firstOrNull()
                            val params = chain.args.getOrNull(1)
                            if (binder != null && entry != null && params != null &&
                                LockscreenRevealController.isTrackedProtectedEntry(entry)
                            ) {
                                val redactionType = HookRegistry.getFieldValue(params, "redactionType") as? Int
                                if (redactionType == 0) {
                                    ensurePublicViewRequired(binder, entry)
                                }
                            }
                            res
                        } finally {
                            LockscreenRevealController.exitInflation()
                        }
                    },
                )
            ) {
                inflateHooked = true
            }
        }
        track("SystemUI:NotificationRowBinderImpl.inflateContentViews", inflateHooked)

        val prepCoordClass = registry.findClass(PREPARATION_COORDINATOR_CLASS, classLoader)
        val prepInflateMethods = registry.findAllMethodsByName(prepCoordClass, "inflateRequiredNotifViews")
        for (m in prepInflateMethods) {
            val guarded = registry.hookProtected(
                m,
                "SystemUI:PreparationCoordinator.inflateRequiredNotifViews/${m.parameterCount}",
                XposedInterface.Hooker { chain ->
                    LockscreenRevealController.enterInflation()
                    try {
                        chain.proceed()
                    } finally {
                        LockscreenRevealController.exitInflation()
                    }
                },
            )
            if (guarded) {
                ModuleLog.d("[SystemUI] Guarded PreparationCoordinator.inflateRequiredNotifViews/${m.parameterCount}")
            }
        }

        // 10. KeyguardStateControllerImpl.notifyKeyguardState (all boolean overloads)
        val kgStateClass = registry.findClass(KEYGUARD_STATE_CTRL_CLASS, classLoader)
        val notifyKgMethods = registry.findAllMethodsByName(kgStateClass, "notifyKeyguardState")
            .filter {
                it.parameterCount >= 2 &&
                    it.parameterTypes[0] == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }
        var kgHooked = false
        for (m in notifyKgMethods) {
            if (registry.hookProtected(
                    m,
                    "SystemUI:KeyguardStateControllerImpl.notifyKeyguardState/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val showing = (chain.getArg(0) as? Boolean) ?: false
                        val occluded = (chain.getArg(1) as? Boolean) ?: false
                        val res = chain.proceed()
                        LockscreenRevealController.onKeyguardStateChanged(chain.thisObject, showing, occluded)
                        res
                    },
                )
            ) {
                kgHooked = true
            }
        }
        track("SystemUI:KeyguardStateControllerImpl.notifyKeyguardState", kgHooked)

        // 11. StatusBarStateControllerImpl.setState + setIsDozing/setDozing
        val sbStateClass = registry.findClass(STATUS_BAR_STATE_CTRL_CLASS, classLoader)
        val setStateMethods = registry.findAllMethodsByName(sbStateClass, "setState")
            .filter { it.parameterCount >= 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType }
        var sbHooked = false
        for (m in setStateMethods) {
            if (registry.hookProtected(
                    m,
                    "SystemUI:StatusBarStateControllerImpl.setState/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val newState = (chain.getArg(0) as? Int) ?: 0
                        val res = chain.proceed()
                        LockscreenRevealController.onStatusBarStateChanged(chain.thisObject, newState)
                        res
                    },
                )
            ) {
                sbHooked = true
            }
        }
        for (dozeName in listOf("setIsDozing", "setDozing")) {
            for (m in registry.findAllMethodsByName(sbStateClass, dozeName)
                .filter { it.parameterCount >= 1 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType }
            ) {
                registry.hookProtected(
                    m,
                    "SystemUI:StatusBarStateControllerImpl.$dozeName/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val res = chain.proceed()
                        val curState = (HookRegistry.getFieldValue(chain.thisObject, "mState") as? Int) ?: 1
                        LockscreenRevealController.onStatusBarStateChanged(chain.thisObject, curState)
                        res
                    },
                )
            }
        }
        track("SystemUI:StatusBarStateControllerImpl.setState", sbHooked)

        // 12. Optional zero-overhead lockscreen touch re-trigger after TIMED_OUT sleep
        val shadeWindowClass = registry.findClassAny(SHADE_WINDOW_VIEW_CANDIDATES, classLoader)
        var touchRetryHooked = false
        val dispatchTouchMethod = registry.findMethod(
            shadeWindowClass,
            "dispatchTouchEvent",
            android.view.MotionEvent::class.java,
        )
        if (dispatchTouchMethod != null && registry.hookProtected(
                dispatchTouchMethod,
                "SystemUI:NotificationShadeWindowView.dispatchTouchEvent",
                XposedInterface.Hooker { chain ->
                    if (LockscreenRevealController.isAwaitingTimedOutRetry ||
                        LockscreenRevealController.isAwaitingLockscreenScan
                    ) {
                        LockscreenRevealController.onLockscreenTouchEvent(
                            chain.getArg(0) as? android.view.MotionEvent
                        )
                    }
                    chain.proceed()
                },
            )
        ) {
            touchRetryHooked = true
            ModuleLog.i(
                "[SystemUI] Installed lockscreen timeout touch-retry hook on ${shadeWindowClass?.simpleName}"
            )
        }
        if (!touchRetryHooked) {
            val stackClass = registry.findClassAny(NOTIF_STACK_LAYOUT_CANDIDATES, classLoader)
            val interceptMethod = registry.findMethod(
                stackClass,
                "onInterceptTouchEvent",
                android.view.MotionEvent::class.java,
            )
            if (interceptMethod != null && registry.hookProtected(
                    interceptMethod,
                    "SystemUI:NotificationStackScrollLayout.onInterceptTouchEvent",
                    XposedInterface.Hooker { chain ->
                        if (LockscreenRevealController.isAwaitingTimedOutRetry ||
                            LockscreenRevealController.isAwaitingLockscreenScan
                        ) {
                            LockscreenRevealController.onLockscreenTouchEvent(
                                chain.getArg(0) as? android.view.MotionEvent
                            )
                        }
                        chain.proceed()
                    },
                )
            ) {
                ModuleLog.i(
                    "[SystemUI] Installed fallback lockscreen timeout touch-retry hook on ${stackClass?.simpleName}"
                )
            }
        }

        return HookReport(scope, attempted, succeeded, failed)
    }

    private fun ensurePublicViewRequired(holder: Any, entry: Any) {
        runCatching {
            val stage = HookRegistry.getFieldValue(holder, "mStage")
                ?: HookRegistry.getFieldValue(holder, "mRowContentBindStage")
                ?: HookRegistry.getFieldValueByPredicate(holder) { field ->
                    field.type.simpleName.contains("RowContentBindStage") ||
                        HookRegistry.findMethodByArity(field.type, "getStageParams", 1) != null
                }
                ?: return
            val getParams = HookRegistry.findMethodByArity(stage.javaClass, "getStageParams", 1) ?: return
            val params = getParams.invoke(stage, entry) ?: return
            val requireViews = HookRegistry.findMethod(
                params.javaClass,
                "requireContentViews",
                Int::class.javaPrimitiveType!!,
            ) ?: return
            requireViews.invoke(params, HeadsUpAntiPeepPolicy.FLAG_CONTENT_VIEW_PUBLIC)
        }.onFailure { tr ->
            ModuleLog.d("[SystemUI] ensurePublicViewRequired skipped: ${tr.message}")
        }
    }
}
