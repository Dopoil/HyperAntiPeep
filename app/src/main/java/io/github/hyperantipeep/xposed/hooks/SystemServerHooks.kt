package io.github.hyperantipeep.xposed.hooks

import android.annotation.SuppressLint
import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import io.github.hyperantipeep.config.TargetScope
import io.github.hyperantipeep.xposed.HookRegistry
import io.github.hyperantipeep.xposed.HookReport
import io.github.hyperantipeep.xposed.ModuleLog
import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap

/**
 * {@code system_server} hooks for HyperOS:
 * 1. Piggybacks an SELinux-safe Binder IPC channel on {@code miui.security.ISecurityManager$Stub}
 *    (hosted by {@code com.miui.server.SecurityManagerService}, registered as {@code "security"})
 *    under custom transaction code [AntiPeepProtocol.BRIDGE_TX_CODE].
 * 2. Authorizes callers strictly by privileged UID ({@code SYSTEM_UID}, {@code PHONE_UID},
 *    {@code ROOT_UID}) or verified target system package ({@code com.android.incallui},
 *    {@code com.android.systemui}, {@code com.miui.notification}) and enforces
 *    [AntiPeepProtocol.INTERFACE_DESCRIPTOR].
 * 3. Acts as an SELinux-compliant Binder relay between remote privileged scopes (e.g.,
 *    {@code com.android.incallui} in {@code priv_app}) and the unified {@code AntiPeepEngine}
 *    hosted inside {@code com.android.systemui} ({@code system_app}, which natively owns
 *    SELinux access to {@code miui.face.FaceService} and {@code CAMERA}).
 * 4. Dynamically probes whether the device ships native HyperOS AON hardware
 *    ({@code vendor.xiaomi.hardware.aon.IAlwaysOn} + {@code com.xiaomi.aon}) vs. 2D-only camera.
 */
object SystemServerHooks : ScopeHookHandler {
    private const val SECURITY_MANAGER_STUB_CLASS = "miui.security.ISecurityManager\$Stub"
    private const val SECURITY_MANAGER_SERVICE_CLASS = "com.miui.server.SecurityManagerService"
    private const val FALLBACK_AM_STUB_CLASS = "android.app.IActivityManager\$Stub"
    private const val FALLBACK_AM_SERVICE_CLASS = "com.android.server.am.ActivityManagerService"
    private const val AON_HAL_DESCRIPTOR = "vendor.xiaomi.hardware.aon.IAlwaysOn"
    private const val AON_SERVICE_PACKAGE = "com.xiaomi.aon"

    private val ALLOWED_CLIENT_PACKAGES = setOf(
        "android",
        TargetScope.SYSTEM_UI.packageName,
        TargetScope.INCALL_UI.packageName,
        TargetScope.NOTIFICATION_CENTER.packageName,
    )

    override val scope: TargetScope = TargetScope.SYSTEM

    private data class RelayedSession(
        val relayToken: Binder,
        val clientCallbackBinder: IBinder,
        val opPackageName: String?,
        val unlinkClientDeath: (() -> Unit)?,
    )

    @Volatile
    private var cachedContext: Context? = null

    @Volatile
    private var cachedRegistry: HookRegistry? = null

    @Volatile
    private var hardwareAonState: Int = AntiPeepProtocol.HW_STATE_UNKNOWN

    @Volatile
    private var loggedHardwareProbe: Boolean = false

    @Volatile
    private var engineHostBinder: IBinder? = null

    private var engineHostUnlinkDeath: (() -> Unit)? = null

    private val hostLock = Any()
    private val authorizedUidCache = ConcurrentHashMap.newKeySet<Int>()
    private val relayedSessions = ConcurrentHashMap<IBinder, RelayedSession>()

    override fun install(
        module: XposedModule,
        classLoader: ClassLoader,
        registry: HookRegistry,
    ): HookReport {
        cachedRegistry = registry
        var attempted = 0
        var succeeded = 0
        val failed = mutableListOf<String>()

        val carrierCandidates = listOf(
            "SecurityManager" to listOf(SECURITY_MANAGER_STUB_CLASS, SECURITY_MANAGER_SERVICE_CLASS),
            "ActivityManagerFallback" to listOf(FALLBACK_AM_STUB_CLASS, FALLBACK_AM_SERVICE_CLASS),
        )
        var resolvedName: String? = null
        var stubClass: Class<*>? = null
        for ((name, classes) in carrierCandidates) {
            val found = registry.findClassAny(classes, classLoader)
            if (found != null) {
                resolvedName = name
                stubClass = found
                break
            }
        }
        if (stubClass == null || resolvedName == null) {
            ModuleLog.w("[system_server] All Binder carrier classes missing")
            failed += "SystemServer:Carrier_missing"
            return HookReport(scope, 1, 0, failed)
        }

        // Hook onTransact(int code, Parcel data, Parcel reply, int flags)
        attempted++
        val onTransact = registry.findMethod(
            stubClass,
            "onTransact",
            Int::class.javaPrimitiveType!!,
            Parcel::class.java,
            Parcel::class.java,
            Int::class.javaPrimitiveType!!,
        )
        val hookId = "SystemServer:$resolvedName.onTransact"
        if (registry.hookProtected(
                onTransact,
                hookId,
                XposedInterface.Hooker { chain ->
                    val code = chain.getArg(0) as? Int
                    if (code != AntiPeepProtocol.BRIDGE_TX_CODE) {
                        return@Hooker chain.proceed()
                    }
                    val data = chain.getArg(1) as? Parcel ?: return@Hooker false
                    val reply = chain.getArg(2) as? Parcel
                    handleBridgeTransact(chain.thisObject, data, reply)
                },
            )
        ) {
            succeeded++
        } else {
            failed += hookId
        }

        return HookReport(scope, attempted, succeeded, failed)
    }

    private fun handleBridgeTransact(serviceObj: Any?, data: Parcel, reply: Parcel?): Boolean {
        val callingUid = Binder.getCallingUid()
        if (!isAuthorizedCallerUid(serviceObj, callingUid)) {
            ModuleLog.w("[system_server] Rejected unauthorized bridge caller uid=$callingUid")
            reply?.writeException(SecurityException("Unauthorized HyperAntiPeep caller uid=$callingUid"))
            return true
        }

        return try {
            data.enforceInterface(AntiPeepProtocol.INTERFACE_DESCRIPTOR)
            val op = data.readInt()
            when (op) {
                AntiPeepProtocol.OP_PING -> {
                    reply?.writeNoException()
                    reply?.writeInt(1)
                }
                AntiPeepProtocol.OP_REGISTER_ENGINE_HOST -> {
                    if (callingUid != Process.SYSTEM_UID && callingUid != Process.ROOT_UID) {
                        ModuleLog.w("[system_server] Rejected host registration from uid=$callingUid")
                        reply?.writeException(SecurityException("Only system_app may register engine host"))
                    } else {
                        val host = data.readStrongBinder()
                        val registered = registerEngineHost(host)
                        reply?.writeNoException()
                        reply?.writeInt(if (registered) 1 else 0)
                    }
                }
                AntiPeepProtocol.OP_HAS_ENROLLED_FACES -> {
                    val userId = data.readInt()
                    val hasFaces = relayHasEnrolledFaces(userId)
                    reply?.writeNoException()
                    reply?.writeInt(if (hasFaces) 1 else 0)
                }
                AntiPeepProtocol.OP_GET_HARDWARE_STATE -> {
                    val state = probeNativeAonHardware(serviceObj)
                    reply?.writeNoException()
                    reply?.writeInt(state)
                }
                AntiPeepProtocol.OP_START_SESSION -> {
                    val clientToken = data.readStrongBinder()
                    val clientCallback = data.readStrongBinder()
                    val userId = data.readInt()
                    val opPackageName = data.readString()
                    val started = if (clientToken == null || clientCallback == null) {
                        false
                    } else {
                        relayStartSession(clientToken, clientCallback, userId, opPackageName)
                    }
                    reply?.writeNoException()
                    reply?.writeInt(if (started) 1 else 0)
                }
                AntiPeepProtocol.OP_CANCEL_SESSION -> {
                    val clientToken = data.readStrongBinder()
                    val opPackageName = data.readString()
                    if (clientToken != null) {
                        relayCancelSession(clientToken, opPackageName)
                    }
                    reply?.writeNoException()
                }
                else -> {
                    ModuleLog.w("[system_server] Unknown bridge op=$op")
                    reply?.writeException(IllegalArgumentException("Unknown HyperAntiPeep op=$op"))
                }
            }
            true
        } catch (tr: Throwable) {
            ModuleLog.e("[system_server] Bridge transaction failed", tr)
            runCatching { reply?.writeException(Exception(tr.message ?: tr.javaClass.simpleName)) }
            true
        }
    }

    internal fun isPrivilegedCallerUid(uid: Int): Boolean {
        return uid == Process.SYSTEM_UID ||
            uid == Process.PHONE_UID ||
            uid == Process.ROOT_UID
    }

    private fun isAuthorizedCallerUid(serviceObj: Any?, uid: Int): Boolean {
        if (isPrivilegedCallerUid(uid) || authorizedUidCache.contains(uid)) {
            return true
        }
        val ctx = resolveContext(serviceObj) ?: return false
        val identity = Binder.clearCallingIdentity()
        return try {
            val pkgs = runCatching { ctx.packageManager.getPackagesForUid(uid) }.getOrNull()
            val allowed = pkgs?.any { it in ALLOWED_CLIENT_PACKAGES } == true
            if (allowed) {
                authorizedUidCache.add(uid)
                ModuleLog.i("[system_server] Authorized scope bridge caller uid=$uid pkgs=${pkgs?.joinToString()}")
            }
            allowed
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun registerEngineHost(host: IBinder?): Boolean {
        if (host == null) return false
        synchronized(hostLock) {
            engineHostUnlinkDeath?.invoke()
            engineHostUnlinkDeath = null
            engineHostBinder = host
            val recipient = IBinder.DeathRecipient {
                val orphaned = mutableListOf<RelayedSession>()
                synchronized(hostLock) {
                    if (engineHostBinder === host) {
                        engineHostBinder = null
                        engineHostUnlinkDeath = null
                        val it = relayedSessions.entries.iterator()
                        while (it.hasNext()) {
                            orphaned += it.next().value
                            it.remove()
                        }
                        ModuleLog.w("[system_server] SystemUI engine host died; cleared ${orphaned.size} relayed session(s)")
                    }
                }
                for (session in orphaned) {
                    session.unlinkClientDeath?.invoke()
                    forwardErrorToClient(session.clientCallbackBinder, AntiPeepProtocol.ERROR_HW_UNAVAILABLE)
                }
            }
            val linked = runCatching {
                host.linkToDeath(recipient, 0)
                var done = false
                {
                    if (!done) {
                        done = true
                        runCatching { host.unlinkToDeath(recipient, 0) }
                    }
                }
            }.getOrNull()
            engineHostUnlinkDeath = linked
            ModuleLog.i("[system_server] Registered SystemUI AntiPeepEngine host")
            return true
        }
    }

    private fun relayHasEnrolledFaces(userId: Int): Boolean {
        val host = engineHostBinder ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        val identity = Binder.clearCallingIdentity()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.ENGINE_HOST_DESCRIPTOR)
            data.writeInt(userId)
            val ok = host.transact(AntiPeepProtocol.HOST_OP_HAS_ENROLLED_FACES, data, reply, 0)
            if (!ok) return false
            reply.readException()
            reply.readInt() == 1
        } catch (tr: Throwable) {
            ModuleLog.w("[system_server] relayHasEnrolledFaces failed: ${tr.message}")
            false
        } finally {
            Binder.restoreCallingIdentity(identity)
            data.recycle()
            reply.recycle()
        }
    }

    private fun relayStartSession(
        clientToken: IBinder,
        clientCallbackBinder: IBinder,
        userId: Int,
        opPackageName: String?,
    ): Boolean {
        val host = engineHostBinder
        if (host == null) {
            ModuleLog.w("[system_server] relayStartSession failed: SystemUI engine host not registered")
            return false
        }

        // Cancel any previous relayed session for the same client token
        relayedSessions.remove(clientToken)?.let { old ->
            old.unlinkClientDeath?.invoke()
            sendHostCancel(host, old.relayToken, old.opPackageName)
        }

        val relayToken = Binder()
        val relayCallback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                return when (code) {
                    AntiPeepProtocol.CB_ON_VERDICT -> {
                        data.enforceInterface(AntiPeepProtocol.CALLBACK_DESCRIPTOR)
                        val faceCount = data.readInt()
                        val verdict = data.readInt()
                        val vFlags = data.readInt()
                        forwardVerdictToClient(clientCallbackBinder, faceCount, verdict, vFlags)
                        true
                    }
                    AntiPeepProtocol.CB_ON_ERROR -> {
                        data.enforceInterface(AntiPeepProtocol.CALLBACK_DESCRIPTOR)
                        val err = data.readInt()
                        forwardErrorToClient(clientCallbackBinder, err)
                        true
                    }
                    else -> super.onTransact(code, data, reply, flags)
                }
            }
        }

        val recipient = IBinder.DeathRecipient {
            relayCancelSession(clientToken, opPackageName)
        }
        val unlink: (() -> Unit)? = runCatching {
            clientToken.linkToDeath(recipient, 0)
            var done = false
            {
                if (!done) {
                    done = true
                    runCatching { clientToken.unlinkToDeath(recipient, 0) }
                }
            }
        }.getOrNull()

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        val identity = Binder.clearCallingIdentity()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.ENGINE_HOST_DESCRIPTOR)
            data.writeStrongBinder(relayToken)
            data.writeStrongBinder(relayCallback)
            data.writeInt(userId)
            data.writeString(opPackageName)
            val ok = host.transact(AntiPeepProtocol.HOST_OP_START_SESSION, data, reply, 0)
            if (!ok) {
                unlink?.invoke()
                return false
            }
            reply.readException()
            val started = reply.readInt() == 1
            if (started) {
                relayedSessions[clientToken] = RelayedSession(
                    relayToken = relayToken,
                    clientCallbackBinder = clientCallbackBinder,
                    opPackageName = opPackageName,
                    unlinkClientDeath = unlink,
                )
            } else {
                unlink?.invoke()
            }
            started
        } catch (tr: Throwable) {
            unlink?.invoke()
            ModuleLog.w("[system_server] relayStartSession failed: ${tr.message}")
            false
        } finally {
            Binder.restoreCallingIdentity(identity)
            data.recycle()
            reply.recycle()
        }
    }

    private fun relayCancelSession(clientToken: IBinder, opPackageName: String?) {
        val entry = relayedSessions.remove(clientToken) ?: return
        entry.unlinkClientDeath?.invoke()
        val host = engineHostBinder ?: return
        sendHostCancel(host, entry.relayToken, opPackageName ?: entry.opPackageName)
    }

    private fun sendHostCancel(host: IBinder, relayToken: IBinder, opPackageName: String?) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        val identity = Binder.clearCallingIdentity()
        try {
            data.writeInterfaceToken(AntiPeepProtocol.ENGINE_HOST_DESCRIPTOR)
            data.writeStrongBinder(relayToken)
            data.writeString(opPackageName)
            host.transact(AntiPeepProtocol.HOST_OP_CANCEL_SESSION, data, reply, 0)
            reply.readException()
        } catch (tr: Throwable) {
            ModuleLog.d("[system_server] sendHostCancel failed: ${tr.message}")
        } finally {
            Binder.restoreCallingIdentity(identity)
            data.recycle()
            reply.recycle()
        }
    }

    private fun forwardVerdictToClient(
        clientCallback: IBinder,
        faceCount: Int,
        verdict: Int,
        flags: Int,
    ) {
        val out = Parcel.obtain()
        val identity = Binder.clearCallingIdentity()
        try {
            out.writeInterfaceToken(AntiPeepProtocol.CALLBACK_DESCRIPTOR)
            out.writeInt(faceCount)
            out.writeInt(verdict)
            out.writeInt(flags)
            clientCallback.transact(AntiPeepProtocol.CB_ON_VERDICT, out, null, IBinder.FLAG_ONEWAY)
        } catch (tr: Throwable) {
            ModuleLog.d("[system_server] forwardVerdictToClient failed: ${tr.message}")
        } finally {
            Binder.restoreCallingIdentity(identity)
            out.recycle()
        }
    }

    private fun forwardErrorToClient(clientCallback: IBinder, errorCode: Int) {
        val out = Parcel.obtain()
        val identity = Binder.clearCallingIdentity()
        try {
            out.writeInterfaceToken(AntiPeepProtocol.CALLBACK_DESCRIPTOR)
            out.writeInt(errorCode)
            clientCallback.transact(AntiPeepProtocol.CB_ON_ERROR, out, null, IBinder.FLAG_ONEWAY)
        } catch (tr: Throwable) {
            ModuleLog.d("[system_server] forwardErrorToClient failed: ${tr.message}")
        } finally {
            Binder.restoreCallingIdentity(identity)
            out.recycle()
        }
    }

    private fun resolveContext(serviceObj: Any?): Context? {
        cachedContext?.let { return it }
        if (serviceObj == null) return null
        val reg = cachedRegistry ?: return null
        val ctx = reg.getFieldValue(serviceObj, "mContext") as? Context
            ?: reg.getFieldValueByPredicate(serviceObj) { Context::class.java.isAssignableFrom(it.type) } as? Context
        if (ctx != null) {
            cachedContext = ctx
        }
        return ctx
    }

    private fun probeNativeAonHardware(serviceObj: Any?): Int {
        val cached = hardwareAonState
        if (cached != AntiPeepProtocol.HW_STATE_UNKNOWN) return cached

        val identity = Binder.clearCallingIdentity()
        return try {
            val declaredHal = queryDeclaredAonHalInstances()
            val ctx = resolveContext(serviceObj)
            val hasAonPackage = if (ctx != null) {
                runCatching {
                    ctx.packageManager.getPackageInfo(AON_SERVICE_PACKAGE, 0) != null
                }.getOrDefault(false)
            } else {
                false
            }
            val resolved = if (hasAonPackage && (declaredHal?.isNotEmpty() == true)) {
                AntiPeepProtocol.HW_STATE_NATIVE_AON_PRESENT
            } else {
                AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT
            }
            hardwareAonState = resolved

            if (!loggedHardwareProbe) {
                loggedHardwareProbe = true
                ModuleLog.i(
                    "[system_server] Hardware AON probe: model=${Build.MODEL} " +
                        "declaredHal=${declaredHal?.size ?: -1} aonPkg=$hasAonPackage state=$resolved"
                )
            }
            resolved
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    private fun queryDeclaredAonHalInstances(): Array<String>? {
        return runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val method = smClass.getDeclaredMethod("getDeclaredInstances", String::class.java).apply {
                isAccessible = true
            }
            @Suppress("UNCHECKED_CAST")
            (method.invoke(null, AON_HAL_DESCRIPTOR) as? Array<String>) ?: emptyArray()
        }.getOrNull()
    }
}
