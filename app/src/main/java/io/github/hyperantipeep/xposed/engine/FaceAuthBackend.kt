package io.github.hyperantipeep.xposed.engine

import android.content.Context
import android.hardware.face.BaseMiuiFaceManager
import android.hardware.face.FaceManager
import android.os.Binder
import android.os.CancellationSignal
import android.os.Handler
import android.os.PowerManager
import io.github.hyperantipeep.xposed.ModuleLog

interface CancelHandle {
    val isCanceled: Boolean
    fun cancel()
}

interface FaceAuthListener {
    fun onSucceeded()
    fun onFailed()
    fun onError(errorCode: Int, errString: CharSequence?)
    fun onMultiFaceHint() = Unit
}

interface FaceAuthBackend {
    fun hasEnrolledFaces(userId: Int): Boolean
    fun resolveEffectiveUserId(requestedUserId: Int): Int
    fun isInteractive(): Boolean
    fun authenticate(userId: Int, listener: FaceAuthListener): CancelHandle
}

private class SignalCancelHandle(private val signal: CancellationSignal) : CancelHandle {
    override val isCanceled: Boolean
        get() = signal.isCanceled

    override fun cancel() {
        runCatching {
            if (!signal.isCanceled) {
                signal.cancel()
            }
        }
    }
}

private object AlreadyCanceledHandle : CancelHandle {
    override val isCanceled: Boolean = true
    override fun cancel() = Unit
}

/**
 * Production 2D face authentication backend for HyperOS running inside {@code system_server}.
 *
 * Uses HyperOS's {@code "miui_face"} ({@link BaseMiuiFaceManager} backed by
 * {@code miui.face.FaceService}) as primary path, with transparent fallback to standard
 * {@code "face"} ({@link FaceManager}) on devices where AOSP FaceManager is active.
 */
class MiuiFaceAuthBackend(
    private val context: Context,
    private val handler: Handler,
) : FaceAuthBackend {

    private sealed class ResolvedManager {
        data class Miui(val manager: BaseMiuiFaceManager) : ResolvedManager()
        data class Standard(val manager: FaceManager) : ResolvedManager()
    }

    @Volatile
    private var cachedManager: ResolvedManager? = null

    @Volatile
    private var cachedPowerManager: PowerManager? = null

    private inline fun <T> withSystemIdentity(block: () -> T): T {
        val token = Binder.clearCallingIdentity()
        return try {
            block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun resolveManager(): ResolvedManager? {
        cachedManager?.let { return it }
        val resolved = runCatching {
            // Prefer a dedicated MiuiFaceManager instance so our mToken / mAuthenticationCallback
            // never collide with SystemUI's shared ContextImpl singleton used for lockscreen unlock.
            val directMiui = instantiateMiuiFaceManagerDirectly()
            if (directMiui != null) {
                ModuleLog.i("Resolved dedicated HyperOS MiuiFaceManager instance")
                return@runCatching ResolvedManager.Miui(directMiui)
            }
            val miuiSvc = context.getSystemService(MIUI_FACE_SERVICE) as? BaseMiuiFaceManager
            if (miuiSvc != null) {
                ModuleLog.i("Resolved HyperOS face service via Context.getSystemService(\"$MIUI_FACE_SERVICE\")")
                return@runCatching ResolvedManager.Miui(miuiSvc)
            }
            val stdSvc = context.getSystemService(STD_FACE_SERVICE) as? FaceManager
            if (stdSvc != null) {
                ModuleLog.i("Resolved standard FaceManager via Context.getSystemService(\"$STD_FACE_SERVICE\")")
                return@runCatching ResolvedManager.Standard(stdSvc)
            }
            null
        }.onFailure { tr ->
            ModuleLog.e("Failed to resolve HyperOS face manager", tr)
        }.getOrNull()

        if (resolved != null) {
            cachedManager = resolved
        }
        return resolved
    }

    private fun instantiateMiuiFaceManagerDirectly(): BaseMiuiFaceManager? {
        return runCatching {
            val clazz = Class.forName("android.hardware.face.MiuiFaceManager")
            val ifaceClass = runCatching { Class.forName("android.hardware.face.IFaceService") }.getOrNull()
            val ctor = if (ifaceClass != null) {
                clazz.getDeclaredConstructor(Context::class.java, ifaceClass)
            } else {
                clazz.declaredConstructors.firstOrNull { it.parameterCount == 2 }
            } ?: return@runCatching null
            ctor.isAccessible = true
            ctor.newInstance(context, null) as? BaseMiuiFaceManager
        }.getOrNull()
    }

    private fun getPowerManager(): PowerManager? {
        cachedPowerManager?.let { return it }
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null) cachedPowerManager = pm
            pm
        }.getOrNull()
    }

    private fun hasEnrolledRaw(mgr: ResolvedManager, userId: Int): Boolean {
        return when (mgr) {
            is ResolvedManager.Miui -> {
                try {
                    mgr.manager.hasEnrolledTemplates(userId)
                } catch (_: NoSuchMethodError) {
                    runCatching { mgr.manager.hasEnrolledTemplates() }.getOrDefault(false)
                } catch (tr: Throwable) {
                    ModuleLog.w("MiuiFaceManager.hasEnrolledTemplates($userId) failed", tr)
                    false
                }
            }
            is ResolvedManager.Standard -> {
                try {
                    mgr.manager.hasEnrolledTemplates(userId)
                } catch (_: NoSuchMethodError) {
                    runCatching { !mgr.manager.getEnrolledFaces(userId).isNullOrEmpty() }.getOrDefault(false)
                } catch (tr: Throwable) {
                    ModuleLog.w("FaceManager.hasEnrolledTemplates($userId) failed", tr)
                    false
                }
            }
        }
    }

    override fun hasEnrolledFaces(userId: Int): Boolean {
        return withSystemIdentity {
            val mgr = resolveManager() ?: return@withSystemIdentity false
            if (hasEnrolledRaw(mgr, userId)) return@withSystemIdentity true
            if (userId == AntiPeepProtocol.XSPACE_USER_ID) {
                return@withSystemIdentity hasEnrolledRaw(mgr, 0)
            }
            false
        }
    }

    override fun resolveEffectiveUserId(requestedUserId: Int): Int {
        return withSystemIdentity {
            val mgr = resolveManager() ?: return@withSystemIdentity requestedUserId
            if (requestedUserId == AntiPeepProtocol.XSPACE_USER_ID &&
                !hasEnrolledRaw(mgr, requestedUserId) &&
                hasEnrolledRaw(mgr, 0)
            ) {
                return@withSystemIdentity 0
            }
            requestedUserId
        }
    }

    override fun isInteractive(): Boolean {
        return withSystemIdentity {
            runCatching { getPowerManager()?.isInteractive ?: true }.getOrDefault(true)
        }
    }

    override fun authenticate(userId: Int, listener: FaceAuthListener): CancelHandle {
        val signal = CancellationSignal()
        return withSystemIdentity {
            val mgr = resolveManager()
            if (mgr == null) {
                handler.post {
                    listener.onError(AntiPeepProtocol.FACE_ERROR_HW_UNAVAILABLE, "HyperOS face service unavailable")
                }
                return@withSystemIdentity AlreadyCanceledHandle
            }

            val callback = object : FaceManager.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: FaceManager.AuthenticationResult?) {
                    listener.onSucceeded()
                }

                override fun onAuthenticationFailed() {
                    listener.onFailed()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    listener.onError(errorCode, errString)
                }

                override fun onAuthenticationAcquired(acquireInfo: Int) {
                    if (acquireInfo == AntiPeepProtocol.MIUI_FACE_ACQUIRED_MULTI_FACE) {
                        listener.onMultiFaceHint()
                    }
                }
            }

            try {
                when (mgr) {
                    is ResolvedManager.Miui -> {
                        try {
                            mgr.manager.authenticate(null, signal, 0, callback, handler, userId)
                        } catch (_: NoSuchMethodError) {
                            if (!invokeAuthenticateByReflection(mgr.manager, signal, callback, handler, userId)) {
                                throw NoSuchMethodError("No compatible MiuiFaceManager.authenticate overload")
                            }
                        }
                    }
                    is ResolvedManager.Standard -> {
                        try {
                            mgr.manager.authenticate(null, signal, callback, handler, userId)
                        } catch (_: NoSuchMethodError) {
                            if (!invokeAuthenticateByReflection(mgr.manager, signal, callback, handler, userId)) {
                                throw NoSuchMethodError("No compatible FaceManager.authenticate overload")
                            }
                        }
                    }
                }
                SignalCancelHandle(signal)
            } catch (tr: Throwable) {
                ModuleLog.e("Face authenticate(userId=$userId) threw", tr)
                handler.post {
                    listener.onError(AntiPeepProtocol.FACE_ERROR_HW_UNAVAILABLE, tr.message)
                }
                AlreadyCanceledHandle
            }
        }
    }

    /**
     * Multi-overload reflection fallback for future HyperOS / Android 16–17 `FaceManager`
     * signature shifts (e.g., flag parameter insertion/removal or `FaceAuthenticateOptions`).
     */
    private fun invokeAuthenticateByReflection(
        managerObj: Any,
        signal: CancellationSignal,
        callback: FaceManager.AuthenticationCallback,
        cbHandler: Handler,
        userId: Int,
    ): Boolean {
        val methods = managerObj.javaClass.methods.filter { it.name == "authenticate" }
        for (method in methods) {
            val params = method.parameterTypes
            val mappedArgs = arrayOfNulls<Any?>(params.size)
            var matched = true
            var intIdx = 0
            for (i in params.indices) {
                val p = params[i]
                when {
                    CancellationSignal::class.java.isAssignableFrom(p) -> mappedArgs[i] = signal
                    p.isAssignableFrom(callback.javaClass) -> mappedArgs[i] = callback
                    Handler::class.java.isAssignableFrom(p) -> mappedArgs[i] = cbHandler
                    p == Int::class.javaPrimitiveType || p == Int::class.javaObjectType -> {
                        // First int in 6-arg MIUI signature is flags=0, last int is userId
                        val remainingInts = params.drop(i + 1).count {
                            it == Int::class.javaPrimitiveType || it == Int::class.javaObjectType
                        }
                        mappedArgs[i] = if (remainingInts == 0 && (intIdx > 0 || params.size == 5)) userId else 0
                        intIdx++
                    }
                    p.name.contains("CryptoObject") -> mappedArgs[i] = null
                    p.name.contains("FaceAuthenticateOptions") -> {
                        val opts = buildFaceAuthenticateOptions(p, userId)
                        if (opts == null) {
                            matched = false
                            break
                        }
                        mappedArgs[i] = opts
                    }
                    else -> {
                        matched = false
                        break
                    }
                }
            }
            if (!matched) continue
            val ok = runCatching {
                method.isAccessible = true
                method.invoke(managerObj, *mappedArgs)
                true
            }.getOrDefault(false)
            if (ok) {
                ModuleLog.i("Resolved fallback face authenticate signature (${params.joinToString { it.simpleName }})")
                return true
            }
        }
        return false
    }

    private fun buildFaceAuthenticateOptions(optionsClass: Class<*>, userId: Int): Any? {
        return runCatching {
            val builderClass = Class.forName("${optionsClass.name}\$Builder", false, optionsClass.classLoader)
            val builder = builderClass.getDeclaredConstructor().newInstance()
            runCatching {
                builderClass.getMethod("setUserId", Int::class.javaPrimitiveType).invoke(builder, userId)
            }
            runCatching {
                builderClass.getMethod("setOpPackageName", String::class.java)
                    .invoke(builder, context.opPackageName)
            }
            builderClass.getMethod("build").invoke(builder)
        }.getOrNull()
    }

    companion object {
        private const val MIUI_FACE_SERVICE = "miui_face"
        private const val STD_FACE_SERVICE = "face"
    }
}
