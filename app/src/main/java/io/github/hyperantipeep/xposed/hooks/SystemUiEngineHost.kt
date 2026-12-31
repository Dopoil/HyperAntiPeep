package io.github.hyperantipeep.xposed.hooks

import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import io.github.hyperantipeep.diagnostics.LspModuleConflictDetector
import io.github.hyperantipeep.xposed.ModuleLog
import io.github.hyperantipeep.xposed.RemoteConfigClient
import io.github.hyperantipeep.xposed.engine.AntiPeepBinderClient
import io.github.hyperantipeep.xposed.engine.AntiPeepEngine
import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol
import io.github.hyperantipeep.xposed.engine.BinderClientCallback
import io.github.hyperantipeep.xposed.engine.Camera2MultiFaceProbe
import io.github.hyperantipeep.xposed.engine.DirectClientCallback
import io.github.hyperantipeep.xposed.engine.HandlerEngineScheduler
import io.github.hyperantipeep.xposed.engine.MiuiFaceAuthBackend
import io.github.hyperantipeep.xposed.engine.SensorAmbientLightProvider

/**
 * Pure single-flight, exponential-backoff, and circuit-breaker gate for asynchronous
 * `SystemUI -> system_server` engine host registration.
 *
 * Prevents hot-path UI callbacks on SystemUI's 120Hz main thread from ever performing synchronous
 * Binder IPC or spamming retries when the `system_server` bridge is temporarily unavailable.
 */
internal class BridgeRegistrationGate(
    private val maxFastRetries: Int = DEFAULT_MAX_FAST_RETRIES,
    private val baseRetryDelayMs: Long = DEFAULT_BASE_RETRY_DELAY_MS,
    private val circuitBreakerCooldownMs: Long = DEFAULT_CIRCUIT_BREAKER_COOLDOWN_MS,
) {
    data class FailureAction(
        val retryDelayMs: Long?,
        val shouldLogWarning: Boolean,
        val circuitOpened: Boolean,
        val attemptNumber: Int,
    )

    @Volatile
    var isRegistered: Boolean = false
        private set

    private var inFlight: Boolean = false
    private var consecutiveFailures: Int = 0
    private var nextAllowedAtMs: Long = 0L
    private var loggedFirstFailure: Boolean = false
    private var loggedCircuitOpen: Boolean = false

    fun tryAcquire(nowMs: Long): Boolean {
        if (isRegistered) return false
        synchronized(this) {
            if (isRegistered || inFlight || nowMs < nextAllowedAtMs) return false
            inFlight = true
            return true
        }
    }

    fun onDispatchAborted() {
        synchronized(this) {
            inFlight = false
        }
    }

    fun onSucceeded() {
        synchronized(this) {
            isRegistered = true
            inFlight = false
            consecutiveFailures = 0
            nextAllowedAtMs = 0L
            loggedFirstFailure = false
            loggedCircuitOpen = false
        }
    }

    fun onFailed(nowMs: Long): FailureAction {
        synchronized(this) {
            inFlight = false
            val attempt = ++consecutiveFailures
            return if (attempt <= maxFastRetries) {
                val shift = (attempt - 1).coerceAtMost(5)
                val delayMs = baseRetryDelayMs shl shift
                nextAllowedAtMs = nowMs + delayMs
                val logWarn = !loggedFirstFailure
                loggedFirstFailure = true
                FailureAction(
                    retryDelayMs = delayMs,
                    shouldLogWarning = logWarn,
                    circuitOpened = false,
                    attemptNumber = attempt,
                )
            } else {
                nextAllowedAtMs = nowMs + circuitBreakerCooldownMs
                val logCircuit = !loggedCircuitOpen
                loggedCircuitOpen = true
                FailureAction(
                    retryDelayMs = null,
                    shouldLogWarning = logCircuit,
                    circuitOpened = true,
                    attemptNumber = attempt,
                )
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_FAST_RETRIES = 6
        const val DEFAULT_BASE_RETRY_DELAY_MS = 1_000L
        const val DEFAULT_CIRCUIT_BREAKER_COOLDOWN_MS = 60_000L
    }
}

/**
 * Hosts the unified [AntiPeepEngine] inside `com.android.systemui` (`u:r:system_app:s0`,
 * `CAMERA` + `USE_BIOMETRIC_INTERNAL` granted; supports both shared `uid=1000` on HyperOS 3/4.0.5
 * and dedicated SystemUI UIDs on Android 17 / HyperOS 4.0.8+).
 *
 * Why `com.android.systemui` is the canonical HyperOS execution host:
 * - On HyperOS 3 SELinux policy, `miui.face.FaceService` (`u:object_r:miui_face_service:s0`)
 *   permits `{ find, call }` from `system_app` (`com.android.systemui`, `com.miui.face`),
 *   whereas `system_server` is denied `{ find }`.
 * - `com.android.systemui` holds `SYSTEM_FIXED` `CAMERA` permission for Camera2 + YuNet
 *   wide-FoV multi-face verification.
 * - Heads-up and lockscreen controllers invoke this host directly in-process (zero IPC), while
 *   remote scopes (`com.android.incallui`) reach it through the SELinux-safe `system_server`
 *   relay registered asynchronously via [AntiPeepProtocol.OP_REGISTER_ENGINE_HOST].
 */
object SystemUiEngineHost {
    private val lock = Any()
    private val registrationGate = BridgeRegistrationGate()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var engine: AntiPeepEngine? = null

    @Volatile
    private var engineHandler: Handler? = null

    val isReadyAndRegistered: Boolean
        get() = engine != null && registrationGate.isRegistered

    private val hostBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            return when (code) {
                AntiPeepProtocol.HOST_OP_HAS_ENROLLED_FACES,
                AntiPeepProtocol.HOST_OP_START_SESSION,
                AntiPeepProtocol.HOST_OP_CANCEL_SESSION,
                AntiPeepProtocol.HOST_OP_GET_FACE_DIAGNOSTIC_STATUS,
                AntiPeepProtocol.HOST_OP_GET_RUNTIME_DIAGNOSTICS,
                -> handleRemoteRelayTransact(code, data, reply)
                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    fun ensureStarted(context: Context?): AntiPeepEngine? {
        if (context != null && appContext == null) {
            appContext = context.applicationContext ?: context
        }
        val existing = engine
        if (existing != null) {
            if (!registrationGate.isRegistered) {
                scheduleBridgeRegistrationIfNeeded()
            }
            return existing
        }
        val ctx = appContext ?: return null

        synchronized(lock) {
            engine?.let {
                if (!registrationGate.isRegistered) {
                    scheduleBridgeRegistrationIfNeeded()
                }
                return it
            }
            val thread = HandlerThread("HyperAntiPeepEngine", Process.THREAD_PRIORITY_DEFAULT).apply {
                isDaemon = true
                start()
            }
            val handler = Handler(thread.looper)
            engineHandler = handler
            val backend = MiuiFaceAuthBackend(ctx, handler)
            val multiFaceProbe = Camera2MultiFaceProbe(ctx, handler)
            val ambientLightProvider = SensorAmbientLightProvider(ctx, handler)
            val scheduler = HandlerEngineScheduler(handler)
            ScreenFillLightController.ensureInitialized(ctx)
            val created = AntiPeepEngine(
                backend = backend,
                scheduler = scheduler,
                configProvider = { RemoteConfigClient.currentFresh() },
                multiFaceProbe = multiFaceProbe,
                ambientLightProvider = ambientLightProvider,
                lowLightObserver = { signal ->
                    ScreenFillLightController.onEngineLowLightSignal(signal)
                },
            )
            RemoteConfigClient.addListener { updated ->
                created.onConfigChanged(updated)
            }
            engine = created
            ModuleLog.i("[SystemUI] AntiPeepEngine initialized in system_app (model=${Build.MODEL}, uid=${Process.myUid()})")
            scheduleBridgeRegistrationIfNeeded()
            return created
        }
    }

    fun postBackground(action: () -> Unit): Boolean {
        val handler = engineHandler ?: return false
        return handler.post(action)
    }

    fun startLocalSession(
        context: Context?,
        token: IBinder,
        userId: Int,
        opPackageName: String,
        listener: AntiPeepBinderClient.SessionListener,
    ): Boolean {
        val eng = ensureStarted(context) ?: return false
        eng.startSession(token, DirectClientCallback(listener), userId, opPackageName)
        return true
    }

    fun cancelLocalSession(token: IBinder, opPackageName: String) {
        engine?.cancelSession(token, opPackageName)
    }

    private fun scheduleBridgeRegistrationIfNeeded() {
        val handler = engineHandler ?: return
        val nowMs = SystemClock.elapsedRealtime()
        if (!registrationGate.tryAcquire(nowMs)) return

        val posted = handler.post {
            val ok = AntiPeepBinderClient.registerEngineHost(hostBinder)
            if (ok) {
                registrationGate.onSucceeded()
                ModuleLog.i("[SystemUI] Registered AntiPeepEngine host with system_server relay")
                return@post
            }
            val failure = registrationGate.onFailed(SystemClock.elapsedRealtime())
            if (failure.circuitOpened) {
                if (failure.shouldLogWarning) {
                    ModuleLog.w(
                        "[SystemUI] Engine host registration failed ${failure.attemptNumber} times; " +
                            "entering ${BridgeRegistrationGate.DEFAULT_CIRCUIT_BREAKER_COOLDOWN_MS}ms cooldown " +
                            "(ensure system_server scope is active and rebooted)"
                    )
                }
            } else {
                val delayMs = failure.retryDelayMs ?: BridgeRegistrationGate.DEFAULT_BASE_RETRY_DELAY_MS
                if (failure.shouldLogWarning) {
                    ModuleLog.w(
                        "[SystemUI] Engine host registration deferred (attempt=${failure.attemptNumber}, " +
                            "retry=${delayMs}ms)"
                    )
                } else {
                    ModuleLog.d(
                        "[SystemUI] Engine host registration retry scheduled " +
                            "(attempt=${failure.attemptNumber}, retry=${delayMs}ms)"
                    )
                }
                handler.postDelayed({ scheduleBridgeRegistrationIfNeeded() }, delayMs)
            }
        }
        if (!posted) {
            registrationGate.onDispatchAborted()
        }
    }

    private fun handleRemoteRelayTransact(code: Int, data: Parcel, reply: Parcel?): Boolean {
        val callingUid = Binder.getCallingUid()
        if (callingUid != Process.SYSTEM_UID && callingUid != Process.ROOT_UID) {
            ModuleLog.w("[SystemUI] Rejected unauthorized engine host caller uid=$callingUid")
            reply?.writeException(SecurityException("Unauthorized engine host caller uid=$callingUid"))
            return true
        }
        return try {
            data.enforceInterface(AntiPeepProtocol.ENGINE_HOST_DESCRIPTOR)
            when (code) {
                AntiPeepProtocol.HOST_OP_HAS_ENROLLED_FACES -> {
                    val userId = data.readInt()
                    val hasFaces = ensureStarted(null)?.hasEnrolledFaces(userId) == true
                    reply?.writeNoException()
                    reply?.writeInt(if (hasFaces) 1 else 0)
                }
                AntiPeepProtocol.HOST_OP_GET_FACE_DIAGNOSTIC_STATUS -> {
                    val userId = data.readInt()
                    val status = ensureStarted(null)?.queryDiagnosticFaceStatus(userId)
                        ?: AntiPeepProtocol.FACE_DIAG_UNKNOWN
                    reply?.writeNoException()
                    reply?.writeInt(status)
                }
                AntiPeepProtocol.HOST_OP_GET_RUNTIME_DIAGNOSTICS -> {
                    val encoded = LspModuleConflictDetector.encodeRuntimeSignals(
                        HeadsUpAntiPeepController.snapshotRuntimeDiagnostics()
                    )
                    reply?.writeNoException()
                    reply?.writeString(encoded)
                }
                AntiPeepProtocol.HOST_OP_START_SESSION -> {
                    val token = data.readStrongBinder()
                    val callbackBinder = data.readStrongBinder()
                    val userId = data.readInt()
                    val opPackageName = data.readString()
                    val eng = ensureStarted(null)
                    if (token == null || callbackBinder == null || eng == null) {
                        reply?.writeNoException()
                        reply?.writeInt(0)
                    } else {
                        val callback = BinderClientCallback(token, callbackBinder)
                        eng.startSession(token, callback, userId, opPackageName)
                        reply?.writeNoException()
                        reply?.writeInt(1)
                    }
                }
                AntiPeepProtocol.HOST_OP_CANCEL_SESSION -> {
                    val token = data.readStrongBinder()
                    val opPackageName = data.readString()
                    if (token != null) {
                        engine?.cancelSession(token, opPackageName)
                    }
                    reply?.writeNoException()
                }
            }
            true
        } catch (tr: Throwable) {
            ModuleLog.e("[SystemUI] Engine host relay transact failed (code=$code)", tr)
            runCatching { reply?.writeException(Exception(tr.message ?: tr.javaClass.simpleName)) }
            true
        }
    }
}
