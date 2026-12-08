package io.github.hyperantipeep.xposed.hooks

import android.app.KeyguardManager
import android.content.Context
import android.os.Binder
import android.os.Handler
import android.os.Looper
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.TargetScope
import io.github.hyperantipeep.xposed.HookRegistry
import io.github.hyperantipeep.xposed.HookReport
import io.github.hyperantipeep.xposed.ModuleLog
import io.github.hyperantipeep.xposed.RemoteConfigClient
import io.github.hyperantipeep.xposed.engine.AntiPeepBinderClient
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `com.android.incallui` hooks for HyperOS 3+ floating incoming call anti-peep.
 *
 * Covers both standard floating heads-up banners (`StatusBarHeadsUpView`,
 * `StatusBarMultiIncomingHeadsUpView`) and HyperOS Focus / Dynamic Island incoming calls
 * (`FocusNotificationIncomingView`, `FocusNotificationMultiIncomingView`,
 * `miui.focus.rv.island.expand`), all of which flow through `StatusBarNotifier`:
 * - Multi-overload hooking across `buildAndSendNotification`, `getContentTitle`, `getContentText`,
 *   `getFocusContentText`, `addPersonReference`, `cancelInCall`, `cancelHeadsUp`, and `onStateChange`
 *   to remain resilient across future HyperOS / Android 16–17 parameter shifts.
 * - Multi-arity fallback for `resendNotification` / `updateNotification` live redraws.
 */
object InCallUiHooks : ScopeHookHandler {
    private val STATUS_BAR_NOTIFIER_CANDIDATES = listOf(
        "com.android.incallui.StatusBarNotifier",
        "com.android.incallui.MiuiStatusBarNotifier",
    )
    private const val FOCUS_AI_ASSIST_VIEW_CLASS =
        "com.android.incallui.FocusNotificationIncomingAiAssistView"
    private const val OP_PACKAGE = "com.android.incallui"

    override val scope: TargetScope = TargetScope.INCALL_UI

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val stateLock = Any()
    private val stateMachine = InCallAntiPeepStateMachine()
    private val currentBuildRinging = ThreadLocal.withInitial { false }
    private val configListenerRegistered = AtomicBoolean(false)

    @Volatile
    private var notifierRef: Any? = null

    @Volatile
    private var contextRef: Context? = null

    @Volatile
    private var resendMethod: Method? = null

    @Volatile
    private var callGetIdMethod: Method? = null

    @Volatile
    private var callGetStateMethod: Method? = null

    @Volatile
    private var callIsAnsweringMethod: Method? = null

    @Volatile
    private var callStateIsRingingMethod: Method? = null

    @Volatile
    private var callStateProbed: Boolean = false

    // Main-thread guarded state
    private var activeSessionToken: Binder? = null
    private var isResending: Boolean = false

    override fun install(
        module: XposedModule,
        classLoader: ClassLoader,
        registry: HookRegistry,
    ): HookReport {
        ensureConfigListener()

        var attempted = 0
        var succeeded = 0
        val failed = mutableListOf<String>()

        fun track(id: String, ok: Boolean) {
            attempted++
            if (ok) succeeded++ else failed += id
        }

        val sbnClass = registry.findClassAny(STATUS_BAR_NOTIFIER_CANDIDATES, classLoader)
        if (sbnClass == null) {
            ModuleLog.w("[InCallUI] StatusBarNotifier class not found")
            return HookReport(scope, 1, 0, listOf("InCallUI:StatusBarNotifier_missing"))
        }

        resendMethod = resolveResendMethod(sbnClass, registry)

        // 1. buildAndSendNotification (all overloads for HyperOS / Android 16-17 resilience)
        val buildMethods = registry.findAllMethodsByName(sbnClass, "buildAndSendNotification")
            .filter { it.parameterCount >= 1 }
        var buildHooked = false
        for (m in buildMethods) {
            if (registry.hookProtected(
                    m,
                    "InCallUI:StatusBarNotifier.buildAndSendNotification/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val notifier = chain.thisObject
                        val args = chain.args
                        val call = findCallArg(args) ?: args.firstOrNull()
                        captureNotifier(notifier)

                        val callId = extractCallId(call)
                        val callState = extractCallState(call)
                        val isAnswering = extractIsAnswering(call)
                        val keyguardLocked = isKeyguardLocked()
                        val cfg = RemoteConfigClient.currentFresh()

                        val ringingEligible = isRingingCallState(callState, call?.javaClass?.classLoader) &&
                            !isAnswering && !keyguardLocked
                        onCallNotificationUpdate(callId, callState, isAnswering, keyguardLocked, cfg)

                        val prevFlag = currentBuildRinging.get() ?: false
                        currentBuildRinging.set(ringingEligible)
                        try {
                            chain.proceed()
                        } finally {
                            currentBuildRinging.set(prevFlag)
                        }
                    },
                )
            ) {
                buildHooked = true
            }
        }
        track("InCallUI:StatusBarNotifier.buildAndSendNotification", buildHooked)

        // 2. getContentTitle (all String-returning overloads)
        val titleMethods = registry.findAllMethodsByName(sbnClass, "getContentTitle")
            .filter { CharSequence::class.java.isAssignableFrom(it.returnType) }
        var titleHooked = false
        for (m in titleMethods) {
            if (registry.hookProtected(
                    m,
                    "InCallUI:StatusBarNotifier.getContentTitle/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val call = findCallArg(chain.args)
                        if (shouldRedactCallTitleOrText(call)) {
                            return@Hooker InCallAntiPeepStateMachine.redactedTitle()
                        }
                        chain.proceed()
                    },
                )
            ) {
                titleHooked = true
            }
        }
        track("InCallUI:StatusBarNotifier.getContentTitle", titleHooked)

        // 3. getContentText & optional getFocusContentText (all CharSequence-returning overloads)
        val textMethods = registry.findAllMethodsByName(sbnClass, "getContentText")
            .filter { CharSequence::class.java.isAssignableFrom(it.returnType) }
        var textHooked = false
        for (m in textMethods) {
            if (registry.hookProtected(
                    m,
                    "InCallUI:StatusBarNotifier.getContentText/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        if (shouldRedactCurrentBuild()) {
                            return@Hooker InCallAntiPeepStateMachine.redactedSubtitle()
                        }
                        chain.proceed()
                    },
                )
            ) {
                textHooked = true
            }
        }
        for (m in registry.findAllMethodsByName(sbnClass, "getFocusContentText")
            .filter { CharSequence::class.java.isAssignableFrom(it.returnType) }
        ) {
            registry.hookProtected(
                m,
                "InCallUI:StatusBarNotifier.getFocusContentText/${m.parameterCount}",
                XposedInterface.Hooker { chain ->
                    if (shouldRedactCurrentBuild()) {
                        return@Hooker InCallAntiPeepStateMachine.redactedSubtitle()
                    }
                    chain.proceed()
                },
            )
        }
        track("InCallUI:StatusBarNotifier.getContentText", textHooked)

        // 4. addPersonReference (all overloads -> suppress contact URI leak while redacted)
        val addPersonMethods = registry.findAllMethodsByName(sbnClass, "addPersonReference")
        var addPersonHooked = false
        for (m in addPersonMethods) {
            if (registry.hookProtected(
                    m,
                    "InCallUI:StatusBarNotifier.addPersonReference/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val call = findCallArg(chain.args)
                        if (shouldRedactCallTitleOrText(call)) {
                            return@Hooker null
                        }
                        chain.proceed()
                    },
                )
            ) {
                addPersonHooked = true
            }
        }
        track("InCallUI:StatusBarNotifier.addPersonReference", addPersonHooked)

        // 5. cancelInCall (all overloads)
        var cancelInCallHooked = false
        for (m in registry.findAllMethodsByName(sbnClass, "cancelInCall")) {
            if (registry.hookProtected(
                    m,
                    "InCallUI:StatusBarNotifier.cancelInCall/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val res = chain.proceed()
                        onCallEnded("cancelInCall")
                        res
                    },
                )
            ) {
                cancelInCallHooked = true
            }
        }
        track("InCallUI:StatusBarNotifier.cancelInCall", cancelInCallHooked)

        // 6. cancelHeadsUp (all overloads)
        var cancelHeadsUpHooked = false
        for (m in registry.findAllMethodsByName(sbnClass, "cancelHeadsUp")) {
            if (registry.hookProtected(
                    m,
                    "InCallUI:StatusBarNotifier.cancelHeadsUp/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val res = chain.proceed()
                        onCallEnded("cancelHeadsUp")
                        res
                    },
                )
            ) {
                cancelHeadsUpHooked = true
            }
        }
        track("InCallUI:StatusBarNotifier.cancelHeadsUp", cancelHeadsUpHooked)

        // 7. onStateChange (all overloads -> tear down when leaving INCOMING)
        var stateChangeHooked = false
        for (m in registry.findAllMethodsByName(sbnClass, "onStateChange").filter { it.parameterCount >= 2 }) {
            if (registry.hookProtected(
                    m,
                    "InCallUI:StatusBarNotifier.onStateChange/${m.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        captureNotifier(chain.thisObject)
                        val newState = chain.getArg(1)
                        val res = chain.proceed()
                        if (newState != null && !isIncomingPresenterState(newState)) {
                            onCallEnded("onStateChange:$newState")
                        }
                        res
                    },
                )
            ) {
                stateChangeHooked = true
            }
        }
        track("InCallUI:StatusBarNotifier.onStateChange", stateChangeHooked)

        // 8. Optional HyperOS 4 leak guard: suppress FocusNotificationIncomingSummaryView
        //    (contact profile & AI call summary) while redacted, routing cleanly to the standard
        //    FocusNotificationIncomingView; restored automatically on resendNotification after reveal.
        for (m in registry.findAllMethodsByName(sbnClass, "shouldShowContactProfileSummary")
            .filter { it.returnType == Boolean::class.javaPrimitiveType }
        ) {
            val ok = registry.hookProtected(
                m,
                "InCallUI:StatusBarNotifier.shouldShowContactProfileSummary/${m.parameterCount}",
                XposedInterface.Hooker { chain ->
                    val call = findCallArg(chain.args)
                    if (shouldRedactCurrentBuild() || shouldRedactCallTitleOrText(call)) {
                        return@Hooker false
                    }
                    chain.proceed()
                },
            )
            if (ok) {
                ModuleLog.i("[InCallUI] Guarded OS4 contact profile summary (${m.parameterCount} args)")
            }
        }

        // 9. Optional HyperOS 4 leak guard: hide yellow-page AI quick reply buttons while redacted
        //    so caller category is not indirectly leaked; restores automatically on resendNotification.
        val aiAssistViewClass = registry.findClass(FOCUS_AI_ASSIST_VIEW_CLASS, classLoader)
        for (m in registry.findAllMethodsByName(aiAssistViewClass, "setAiReplyDecisions")
            .filter { it.parameterCount >= 1 && List::class.java.isAssignableFrom(it.parameterTypes[0]) }
        ) {
            val ok = registry.hookProtected(
                m,
                "InCallUI:FocusNotificationIncomingAiAssistView.setAiReplyDecisions/${m.parameterCount}",
                XposedInterface.Hooker { chain ->
                    if (shouldRedactCurrentBuild()) {
                        val modifiedArgs = chain.args.toTypedArray()
                        @Suppress("UNCHECKED_CAST")
                        modifiedArgs[0] = InCallAntiPeepStateMachine.filterAiReplyDecisions(
                            modifiedArgs[0] as? List<Any?>,
                            shouldHide = true,
                        )
                        return@Hooker chain.proceed(modifiedArgs)
                    }
                    chain.proceed()
                },
            )
            if (ok) {
                ModuleLog.i("[InCallUI] Guarded OS4 AI assist quick-reply decisions (${m.parameterCount} args)")
            }
        }

        return HookReport(scope, attempted, succeeded, failed)
    }

    private fun resolveResendMethod(sbnClass: Class<*>, registry: HookRegistry): Method? {
        val boolType = Boolean::class.javaPrimitiveType!!
        return registry.findMethod(sbnClass, "resendNotification", boolType, boolType, boolType)
            ?: registry.findMethod(sbnClass, "resendNotification", boolType, boolType)
            ?: registry.findMethod(sbnClass, "resendNotification", boolType)
            ?: registry.findMethod(sbnClass, "resendNotification")
            ?: registry.findMethod(sbnClass, "updateNotification")
    }

    private fun ensureConfigListener() {
        if (!configListenerRegistered.compareAndSet(false, true)) return
        RemoteConfigClient.addListener { updated ->
            mainHandler.post {
                val action = synchronized(stateLock) { stateMachine.onConfigChanged(updated) }
                applyActionLocked(action, "config_changed")
            }
        }
    }

    private fun captureNotifier(notifier: Any?) {
        if (notifier == null) return
        notifierRef = notifier
        if (contextRef == null) {
            contextRef = (HookRegistry.getFieldValue(notifier, "mContext") as? Context)
                ?: (HookRegistry.getFieldValue(notifier, "context") as? Context)
        }
    }

    private fun shouldRedactCallTitleOrText(call: Any?): Boolean {
        val cfg = RemoteConfigClient.currentFresh()
        val shouldHide = synchronized(stateLock) { stateMachine.shouldHideNow(cfg) }
        if (!shouldHide) return false
        if (call != null) {
            val state = extractCallState(call)
            if (!isRingingCallState(state, call.javaClass.classLoader)) return false
            if (extractIsAnswering(call)) return false
        } else if (currentBuildRinging.get() != true) {
            return false
        }
        return true
    }

    private fun shouldRedactCurrentBuild(): Boolean {
        if (currentBuildRinging.get() != true) return false
        val cfg = RemoteConfigClient.currentFresh()
        return synchronized(stateLock) { stateMachine.shouldHideNow(cfg) }
    }

    private fun onCallNotificationUpdate(
        callId: String?,
        callState: Int,
        isAnswering: Boolean,
        isKeyguardLocked: Boolean,
        config: ConfigSnapshot,
    ) {
        // Update state machine synchronously so getContentTitle/getContentText in the same
        // buildAndSendNotification call immediately observe fail-closed state on any thread.
        val action = synchronized(stateLock) {
            stateMachine.onCallUpdate(
                callId = callId,
                callState = callState,
                isAnswering = isAnswering,
                isKeyguardLocked = isKeyguardLocked,
                config = config,
            )
        }
        if (action.startSession || action.stopSession || action.triggerResend) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                applyActionLocked(action, "callUpdate(state=$callState)")
            } else {
                mainHandler.post { applyActionLocked(action, "callUpdate(state=$callState)") }
            }
        }
    }

    private fun onCallEnded(reason: String) {
        val action = synchronized(stateLock) { stateMachine.onCallEnded() }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyActionLocked(action, reason)
        } else {
            mainHandler.post { applyActionLocked(action, reason) }
        }
    }

    private fun applyActionLocked(action: InCallAntiPeepStateMachine.Action, reason: String) {
        if (action.stopSession) {
            stopSessionLocked(reason)
        }
        if (action.startSession) {
            startSessionLocked()
        }
        if (action.triggerResend) {
            triggerResendLocked(reason)
        }
    }

    private fun startSessionLocked() {
        if (activeSessionToken != null) return
        val token = Binder()
        activeSessionToken = token

        val listener = object : AntiPeepBinderClient.SessionListener {
            override fun onVerdict(faceCount: Int, verdict: Int, flags: Int) {
                mainHandler.post {
                    if (activeSessionToken !== token) return@post
                    val cfg = RemoteConfigClient.currentFresh()
                    val action = synchronized(stateLock) { stateMachine.onVerdict(verdict, cfg) }
                    applyActionLocked(action, "verdict=$verdict(faces=$faceCount)")
                }
            }

            override fun onError(errorCode: Int) {
                mainHandler.post {
                    if (activeSessionToken !== token) return@post
                    activeSessionToken = null
                    val action = synchronized(stateLock) { stateMachine.onError(errorCode) }
                    applyActionLocked(action, "engine_error=$errorCode")
                }
            }
        }

        val started = AntiPeepBinderClient.startSession(
            token = token,
            userId = resolveCurrentUserId(),
            opPackageName = OP_PACKAGE,
            listener = listener,
        )
        if (!started) {
            activeSessionToken = null
            ModuleLog.w("[InCallUI] AntiPeepBinderClient.startSession failed; failing open")
            val action = synchronized(stateLock) { stateMachine.onError(-10) }
            applyActionLocked(action, "ipc_start_failed")
        } else {
            ModuleLog.i("[InCallUI] Started floating incoming call anti-peep session")
        }
    }

    private fun stopSessionLocked(reason: String) {
        val token = activeSessionToken ?: return
        activeSessionToken = null
        AntiPeepBinderClient.cancelSession(token, OP_PACKAGE)
        ModuleLog.d("[InCallUI] Stopped incoming call anti-peep session ($reason)")
    }

    private fun triggerResendLocked(reason: String) {
        if (isResending) return
        val notifier = notifierRef ?: return
        val resend = resendMethod ?: return
        isResending = true
        try {
            val args = Array<Any?>(resend.parameterCount) { false }
            resend.invoke(notifier, *args)
            ModuleLog.d("[InCallUI] Redrew floating call notification ($reason)")
        } catch (tr: Throwable) {
            ModuleLog.w("[InCallUI] resendNotification failed", tr)
        } finally {
            isResending = false
        }
    }

    private fun findCallArg(args: List<Any?>): Any? {
        for (arg in args) {
            if (arg == null) continue
            val name = arg.javaClass.name
            if (name.endsWith(".Call") || name.contains("DialerCall") || name.contains("InCall")) {
                if (HookRegistry.findMethod(arg.javaClass, "getState") != null) {
                    return arg
                }
            }
        }
        return null
    }

    private fun isRingingCallState(callState: Int, classLoader: ClassLoader?): Boolean {
        if (InCallAntiPeepStateMachine.isRingingState(callState)) return true
        if (!callStateProbed && classLoader != null) {
            callStateProbed = true
            val stateClass = HookRegistry.findClass("com.android.incallui.Call\$State", classLoader)
            callStateIsRingingMethod = HookRegistry.findMethod(
                stateClass,
                "isRinging",
                Int::class.javaPrimitiveType!!,
            )
        }
        val method = callStateIsRingingMethod ?: return false
        return runCatching { (method.invoke(null, callState) as? Boolean) ?: false }.getOrDefault(false)
    }

    private fun resolveCurrentUserId(): Int {
        return runCatching {
            val uhClass = Class.forName("android.os.UserHandle")
            val myUserId = uhClass.getMethod("myUserId")
            ((myUserId.invoke(null) as? Int) ?: 0).coerceAtLeast(0)
        }.getOrDefault(0)
    }

    private fun isKeyguardLocked(): Boolean {
        val ctx = contextRef ?: return false
        return runCatching {
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km?.isKeyguardLocked == true
        }.getOrDefault(false)
    }

    private fun isIncomingPresenterState(inCallStateObj: Any): Boolean {
        val isIncoming = HookRegistry.findMethod(inCallStateObj.javaClass, "isIncoming")
        if (isIncoming != null) {
            val res = runCatching { isIncoming.invoke(inCallStateObj) as? Boolean }.getOrNull()
            if (res != null) return res
        }
        return inCallStateObj.toString().equals("INCOMING", ignoreCase = true)
    }

    private fun extractCallId(call: Any?): String? {
        if (call == null) return null
        val method = callGetIdMethod
            ?: HookRegistry.findMethod(call.javaClass, "getId")?.also { callGetIdMethod = it }
            ?: return null
        return runCatching { method.invoke(call) as? String }.getOrNull()
    }

    private fun extractCallState(call: Any?): Int {
        if (call == null) return -1
        val method = callGetStateMethod
            ?: HookRegistry.findMethod(call.javaClass, "getState")?.also { callGetStateMethod = it }
            ?: return -1
        return runCatching { (method.invoke(call) as? Int) ?: -1 }.getOrDefault(-1)
    }

    private fun extractIsAnswering(call: Any?): Boolean {
        if (call == null) return false
        val method = callIsAnsweringMethod
            ?: HookRegistry.findMethod(call.javaClass, "isAnswering")?.also { callIsAnsweringMethod = it }
            ?: return false
        return runCatching { (method.invoke(call) as? Boolean) ?: false }.getOrDefault(false)
    }
}
