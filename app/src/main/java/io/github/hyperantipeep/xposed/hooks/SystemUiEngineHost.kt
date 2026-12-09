package io.github.hyperantipeep.xposed.hooks

import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.Process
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

/**
 * Hosts the unified [AntiPeepEngine] inside `com.android.systemui` (`u:r:system_app:s0`,
 * `uid=1000`, `CAMERA` + `USE_BIOMETRIC_INTERNAL` granted).
 *
 * Why `com.android.systemui` is the canonical HyperOS execution host:
 * - On HyperOS 3 SELinux policy, `miui.face.FaceService` (`u:object_r:miui_face_service:s0`)
 *   permits `{ find, call }` from `system_app` (`com.android.systemui`, `com.miui.face`),
 *   whereas `system_server` is denied `{ find }`.
 * - `com.android.systemui` holds `SYSTEM_FIXED` `CAMERA` permission for Camera2 + YuNet
 *   wide-FoV multi-face verification.
 * - Heads-up and lockscreen controllers invoke this host directly in-process (zero IPC), while
 *   remote scopes (`com.android.incallui`) reach it through the SELinux-safe `system_server`
 *   relay registered via [AntiPeepProtocol.OP_REGISTER_ENGINE_HOST].
 */
object SystemUiEngineHost {
    private val lock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var engine: AntiPeepEngine? = null

    @Volatile
    private var engineHandler: Handler? = null

    @Volatile
    private var registeredWithBridge: Boolean = false

    @Volatile
    private var registerRetryCount: Int = 0

    private const val MAX_REGISTER_RETRIES = 6

    private val hostBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            return when (code) {
                AntiPeepProtocol.HOST_OP_HAS_ENROLLED_FACES,
                AntiPeepProtocol.HOST_OP_START_SESSION,
                AntiPeepProtocol.HOST_OP_CANCEL_SESSION,
                AntiPeepProtocol.HOST_OP_GET_FACE_DIAGNOSTIC_STATUS,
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
            registerWithBridgeIfNeeded()
            return existing
        }
        val ctx = appContext ?: return null

        synchronized(lock) {
            engine?.let {
                registerWithBridgeIfNeeded()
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
            val scheduler = HandlerEngineScheduler(handler)
            val created = AntiPeepEngine(
                backend = backend,
                scheduler = scheduler,
                configProvider = { RemoteConfigClient.currentFresh() },
                multiFaceProbe = multiFaceProbe,
            )
            RemoteConfigClient.addListener { updated ->
                created.onConfigChanged(updated)
            }
            engine = created
            ModuleLog.i("[SystemUI] AntiPeepEngine initialized in system_app (model=${Build.MODEL})")
            registerWithBridgeIfNeeded()
            return created
        }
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

    private fun registerWithBridgeIfNeeded() {
        if (registeredWithBridge) return
        val ok = AntiPeepBinderClient.registerEngineHost(hostBinder)
        if (ok) {
            registeredWithBridge = true
            registerRetryCount = 0
            ModuleLog.i("[SystemUI] Registered AntiPeepEngine host with system_server relay")
            return
        }
        val attempt = ++registerRetryCount
        if (attempt <= MAX_REGISTER_RETRIES) {
            val delayMs = (1_000L shl (attempt - 1).coerceAtMost(3))
            engineHandler?.postDelayed({ registerWithBridgeIfNeeded() }, delayMs)
            ModuleLog.d("[SystemUI] Bridge host registration deferred (attempt=$attempt, retry=${delayMs}ms)")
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
