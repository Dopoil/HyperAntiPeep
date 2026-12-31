package io.github.hyperantipeep.xposed.engine

import android.content.Context
import android.hardware.face.BaseMiuiFaceManager
import android.hardware.face.FaceManager
import android.os.Binder
import android.os.CancellationSignal
import android.os.Handler
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import io.github.hyperantipeep.xposed.HookRegistry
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
    fun onLowLightHint(code: Int) = Unit
}

interface FaceAuthBackend {
    val isTeeSecureCamera: Boolean get() = false
    fun hasEnrolledFaces(userId: Int): Boolean
    fun queryDiagnosticFaceStatus(userId: Int): Int {
        return if (hasEnrolledFaces(userId)) {
            AntiPeepProtocol.FACE_DIAG_ENROLLED
        } else {
            AntiPeepProtocol.FACE_DIAG_NOT_ENROLLED
        }
    }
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
        data class Miui(val manager: BaseMiuiFaceManager, val isTee: Boolean) : ResolvedManager()
        data class Standard(val manager: FaceManager) : ResolvedManager()
    }

    @Volatile
    private var cachedManager: ResolvedManager? = null

    @Volatile
    private var cachedPowerManager: PowerManager? = null

    override val isTeeSecureCamera: Boolean
        get() = when (val mgr = cachedManager) {
            is ResolvedManager.Miui -> mgr.isTee
            is ResolvedManager.Standard -> true
            null -> false
        }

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
                val isTee = detectTeeSecureCamera(directMiui)
                ModuleLog.i("Resolved dedicated HyperOS MiuiFaceManager instance (tee=$isTee)")
                return@runCatching ResolvedManager.Miui(directMiui, isTee)
            }
            val miuiSvc = context.getSystemService(MIUI_FACE_SERVICE) as? BaseMiuiFaceManager
            if (miuiSvc != null) {
                val isTee = detectTeeSecureCamera(miuiSvc)
                ModuleLog.i("Resolved HyperOS face service via Context.getSystemService(\"$MIUI_FACE_SERVICE\") (tee=$isTee)")
                return@runCatching ResolvedManager.Miui(miuiSvc, isTee)
            }
            val stdSvc = context.getSystemService(STD_FACE_SERVICE) as? FaceManager
            if (stdSvc != null) {
                ModuleLog.i("Resolved standard FaceManager via Context.getSystemService(\"$STD_FACE_SERVICE\") (tee=true)")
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
            val stdFaceMgr = runCatching { context.getSystemService(STD_FACE_SERVICE) as? FaceManager }.getOrNull()
            createDedicatedMiuiFaceManager(clazz, context, stdFaceMgr) as? BaseMiuiFaceManager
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
                if (!mgr.isTee) {
                    // Non-TEE HyperOS devices store enrollment count in Settings.Secure and mirror
                    // it asynchronously into MiuiFaceManager via FaceObserver. Reading Settings.Secure
                    // directly avoids transient observer lag immediately after post-install enrollment
                    // or face template deletion.
                    val directSetting = readNonTeeEnrollmentSetting(userId)
                    if (directSetting != null) return directSetting
                } else if (userId > 0) {
                    // MiuiFaceManager.hasEnrolledTemplates(int) ignores userId and calls 0-arg
                    // mFaceManager.hasEnrolledTemplates(). For secondary users, query the underlying
                    // FaceManager with userId directly when available.
                    val innerFaceMgr = HookRegistry.getFieldValue(mgr.manager, "mFaceManager") as? FaceManager
                    if (innerFaceMgr != null) {
                        val userScoped = runCatching { innerFaceMgr.hasEnrolledTemplates(userId) }.getOrNull()
                        if (userScoped != null) return userScoped
                    }
                }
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
                    runCatching { mgr.manager.hasEnrolledTemplates() }.getOrElse {
                        runCatching { !mgr.manager.getEnrolledFaces(userId).isNullOrEmpty() }.getOrDefault(false)
                    }
                } catch (tr: Throwable) {
                    ModuleLog.w("FaceManager.hasEnrolledTemplates($userId) failed", tr)
                    false
                }
            }
        }
    }

    private fun readNonTeeEnrollmentSetting(userId: Int): Boolean? {
        val hasFeature = readSecureIntForUser(SETTING_FACE_UNLOCK_HAS_FEATURE, -1, userId)
        if (hasFeature < 0) return null
        val validFeature = readSecureIntForUser(SETTING_FACE_UNLOCK_VALID_FEATURE, 1, userId)
        return hasFeature > 0 && validFeature != 0
    }

    private fun readSecureIntForUser(key: String, defaultValue: Int, userId: Int): Int {
        val cr = context.contentResolver
        if (userId > 0) {
            val reflected = runCatching {
                val method = Settings.Secure::class.java.getMethod(
                    "getIntForUser",
                    android.content.ContentResolver::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
                method.invoke(null, cr, key, defaultValue, userId) as? Int
            }.getOrNull()
            if (reflected != null) return reflected
        }
        return runCatching { Settings.Secure.getInt(cr, key, defaultValue) }.getOrDefault(defaultValue)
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

    override fun queryDiagnosticFaceStatus(userId: Int): Int {
        return withSystemIdentity {
            val mgr = resolveManager() ?: return@withSystemIdentity AntiPeepProtocol.FACE_DIAG_UNAVAILABLE
            val enrolled = hasEnrolledRaw(mgr, userId) ||
                (userId == AntiPeepProtocol.XSPACE_USER_ID && hasEnrolledRaw(mgr, 0))
            if (enrolled) {
                AntiPeepProtocol.FACE_DIAG_ENROLLED
            } else {
                AntiPeepProtocol.FACE_DIAG_NOT_ENROLLED
            }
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

            val callback = createAuthenticationCallback(listener)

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
        private const val SETTING_FACE_UNLOCK_HAS_FEATURE = "face_unlock_has_feature"
        private const val SETTING_FACE_UNLOCK_VALID_FEATURE = "face_unlock_valid_feature"

        internal fun detectTeeSecureCamera(managerObj: Any?): Boolean {
            if (managerObj == null) return false
            val direct = HookRegistry.getFieldValue(managerObj, "isSupportTee") as? Boolean
            if (direct != null) return direct
            val prefixed = HookRegistry.getFieldValue(managerObj, "mIsSupportTee") as? Boolean
            return prefixed ?: false
        }

        private fun resolveFaceServiceInterface(
            ifaceClass: Class<*>,
            stdFaceManager: FaceManager?,
        ): Any? {
            if (stdFaceManager != null) {
                val fromField = HookRegistry.getFieldValue(stdFaceManager, "mService")
                if (fromField != null && ifaceClass.isInstance(fromField)) {
                    return fromField
                }
                val scanned = HookRegistry.getFieldValueByPredicate(stdFaceManager) { field ->
                    ifaceClass.isAssignableFrom(field.type)
                }
                if (scanned != null && ifaceClass.isInstance(scanned)) {
                    return scanned
                }
            }
            return runCatching {
                val sm = Class.forName("android.os.ServiceManager")
                val getService = sm.getDeclaredMethod("getService", String::class.java).apply {
                    isAccessible = true
                }
                val binder = getService.invoke(null, STD_FACE_SERVICE) as? IBinder ?: return@runCatching null
                val stubClass = Class.forName("${ifaceClass.name}\$Stub", false, ifaceClass.classLoader)
                val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
                asInterface.invoke(null, binder)
            }.getOrNull()
        }

        internal fun createDedicatedMiuiFaceManager(
            clazz: Class<*>,
            context: Context,
            stdFaceManager: FaceManager?,
        ): Any? {
            // 1. HyperOS 4 signature: MiuiFaceManager(Context, FaceManager)
            //    Passing the real FaceManager ensures TEE devices (support_tee_face_unlock=true,
            //    e.g., Xiaomi 15) delegate cleanly instead of hitting error 2100, while non-TEE
            //    devices still receive an isolated mToken / mAuthenticationCallback instance.
            val os4Ctor = runCatching {
                clazz.getDeclaredConstructor(Context::class.java, FaceManager::class.java)
            }.getOrNull()
            if (os4Ctor != null) {
                os4Ctor.isAccessible = true
                val instance = runCatching { os4Ctor.newInstance(context, stdFaceManager) }.getOrNull()
                if (instance != null) {
                    val isSupportTee = detectTeeSecureCamera(instance)
                    if (isSupportTee && stdFaceManager == null) {
                        ModuleLog.w(
                            "MiuiFaceManager requires TEE FaceManager but standard face service is null; " +
                                "falling back to system service lookup"
                        )
                        return null
                    }
                    return instance
                }
            }

            // 2. HyperOS 3 signature: MiuiFaceManager(Context, IFaceService)
            //    On HyperOS 3 TEE devices, BaseMiuiFaceManager.<init> executes
            //    `if (isSupportTee) mFaceManager = new FaceManager(context, service);`.
            //    Passing null leaves mFaceManager.mService == null and breaks hasEnrolledTemplates/auth.
            val ifaceClass = runCatching {
                Class.forName("android.hardware.face.IFaceService", false, clazz.classLoader)
            }.getOrNull()
            if (ifaceClass != null) {
                val os3Ctor = runCatching {
                    clazz.getDeclaredConstructor(Context::class.java, ifaceClass)
                }.getOrNull()
                if (os3Ctor != null) {
                    os3Ctor.isAccessible = true
                    val faceService = resolveFaceServiceInterface(ifaceClass, stdFaceManager)
                    val instance = runCatching { os3Ctor.newInstance(context, faceService) }.getOrNull()
                    if (instance != null) {
                        val isSupportTee = detectTeeSecureCamera(instance)
                        if (isSupportTee && faceService == null) {
                            ModuleLog.w(
                                "HyperOS 3 TEE MiuiFaceManager requires IFaceService but it is null; " +
                                    "falling back to system service lookup"
                            )
                            return null
                        }
                        return instance
                    }
                }
            }

            // 3. Generic 2-arg fallback for future Android / HyperOS constructor changes
            val fallbackCtor = clazz.declaredConstructors.firstOrNull { ctor ->
                val params = ctor.parameterTypes
                params.size == 2 && params[0].isAssignableFrom(Context::class.java)
            } ?: return null
            fallbackCtor.isAccessible = true
            val p1 = fallbackCtor.parameterTypes[1]
            val secondArg: Any? = when {
                p1 != Any::class.java && p1.isAssignableFrom(FaceManager::class.java) -> stdFaceManager
                ifaceClass != null && p1 != Any::class.java && p1.isAssignableFrom(ifaceClass) ->
                    resolveFaceServiceInterface(ifaceClass, stdFaceManager)
                else -> null
            }
            val instance = runCatching { fallbackCtor.newInstance(context, secondArg) }.getOrNull() ?: return null
            val isSupportTee = detectTeeSecureCamera(instance)
            if (isSupportTee && secondArg == null) {
                return null
            }
            return instance
        }

        internal fun createAuthenticationCallback(
            listener: FaceAuthListener,
        ): FaceManager.AuthenticationCallback {
            return object : FaceManager.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: FaceManager.AuthenticationResult?) {
                    listener.onSucceeded()
                }

                override fun onAuthenticationFailed() {
                    listener.onFailed()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    listener.onError(errorCode, errString)
                }

                override fun onAuthenticationHelp(helpCode: Int, helpString: CharSequence?) {
                    if (helpCode == AntiPeepProtocol.MIUI_FACE_ACQUIRED_MULTI_FACE) {
                        listener.onMultiFaceHint()
                    } else if (AntiPeepProtocol.isLowLightAcquiredHint(helpCode, helpString)) {
                        listener.onLowLightHint(helpCode)
                    }
                }

                override fun onAuthenticationAcquired(acquireInfo: Int) {
                    if (acquireInfo == AntiPeepProtocol.MIUI_FACE_ACQUIRED_MULTI_FACE) {
                        listener.onMultiFaceHint()
                    } else if (AntiPeepProtocol.isLowLightAcquiredHint(acquireInfo)) {
                        listener.onLowLightHint(acquireInfo)
                    }
                }
            }
        }
    }
}
