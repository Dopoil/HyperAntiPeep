package io.github.hyperantipeep.xposed.hooks

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import io.github.hyperantipeep.BuildConfig
import io.github.hyperantipeep.config.TargetScope
import io.github.hyperantipeep.diagnostics.ConflictModuleInfo
import io.github.hyperantipeep.diagnostics.DiagnosticConflictReport
import io.github.hyperantipeep.diagnostics.LspModuleConflictDetector
import io.github.hyperantipeep.diagnostics.RuntimeDiagnosticSignals
import io.github.hyperantipeep.xposed.HookRegistry
import io.github.hyperantipeep.xposed.HookReport
import io.github.hyperantipeep.xposed.ModuleLog
import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure decision logic for determining whether a device has BOTH functional native HyperOS AON
 * hardware AND stock heads-up anti-peep support out of the box.
 */
internal object HardwareAonProbePolicy {
    /**
     * Resolves [AntiPeepProtocol.HW_STATE_NATIVE_AON_PRESENT] vs
     * [AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT].
     *
     * @param hasAonPackage Whether `com.xiaomi.aon` is installed.
     * @param declaredHalCount Count from `ServiceManager.getDeclaredInstances(IAlwaysOn)`, or `null`
     *   if the hidden API threw / became restricted (e.g. Android 17 / HyperOS 4).
     * @param directHalPresent Whether `ServiceManager.isDeclared` / `checkService` found a live
     *   `vendor.xiaomi.hardware.aon.IAlwaysOn/{miaonservicehal,default}` instance.
     * @param aonFacePropSupported Whether `ro.miui.support.aon.facev2` or `ro.miui.support.aon.face`
     *   indicates AON face hardware support.
     * @param nativeHeadsUpAonFeatureEnabled Result of reading unhooked stock `FeatureParser`
     *   (`support_multiple_faces_aon || support_owner_faces_aon`) inside `system_server`, or `null`
     *   if `FeatureParser` could not be queried. Explicitly `false` prevents yielding to native AON
     *   on hardware-AON devices whose stock ROM disabled notification anti-peep.
     */
    fun resolveHardwareAonState(
        hasAonPackage: Boolean,
        declaredHalCount: Int?,
        directHalPresent: Boolean,
        aonFacePropSupported: Boolean,
        nativeHeadsUpAonFeatureEnabled: Boolean?,
    ): Int {
        if (!hasAonPackage) return AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT
        if (nativeHeadsUpAonFeatureEnabled == false) return AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT

        val hasHardwareEvidence = when {
            (declaredHalCount ?: 0) > 0 -> true
            directHalPresent -> true
            declaredHalCount == null && aonFacePropSupported -> true
            else -> false
        }
        return if (hasHardwareEvidence) {
            AntiPeepProtocol.HW_STATE_NATIVE_AON_PRESENT
        } else {
            AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT
        }
    }
}

/**
 * Pure access-control matrix for the `system_server` Binder bridge.
 *
 * - [CallerRole.SYSTEM_UI_HOST]: `SYSTEM_UID`/`ROOT_UID` or a verified system `com.android.systemui`
 *   running under a dedicated non-shared UID (Android 17 / HyperOS 4.0.8+); allowed all operations
 *   including [AntiPeepProtocol.OP_REGISTER_ENGINE_HOST].
 * - [CallerRole.PRIVILEGED_SCOPE]: `PHONE_UID` or verified target system scopes (`InCallUI`,
 *   `NotificationCenter`); allowed session/query operations but blocked from registering a host.
 * - [CallerRole.DIAGNOSTIC_APP]: our companion UI app (`io.github.dopoil.hyperantipeep`), strictly
 *   confined to read-only diagnostic queries.
 */
internal object BridgeAccessPolicy {
    enum class CallerRole {
        SYSTEM_UI_HOST,
        PRIVILEGED_SCOPE,
        DIAGNOSTIC_APP,
        UNAUTHORIZED,
    }

    fun isReadOnlyDiagnosticOp(op: Int): Boolean {
        return op == AntiPeepProtocol.OP_PING ||
            op == AntiPeepProtocol.OP_GET_HARDWARE_STATE ||
            op == AntiPeepProtocol.OP_GET_DIAGNOSTIC_FACE_STATUS ||
            op == AntiPeepProtocol.OP_SCAN_CONFLICT_MODULES
    }

    fun isOperationAllowed(role: CallerRole, op: Int): Boolean {
        return when (role) {
            CallerRole.SYSTEM_UI_HOST -> true
            CallerRole.PRIVILEGED_SCOPE -> op != AntiPeepProtocol.OP_REGISTER_ENGINE_HOST
            CallerRole.DIAGNOSTIC_APP -> isReadOnlyDiagnosticOp(op)
            CallerRole.UNAUTHORIZED -> false
        }
    }

    fun resolveRoleForPackages(
        isSystemOrRootUid: Boolean,
        isPhoneUid: Boolean,
        packagesForUid: Array<String>?,
        isSystemUiVerifiedSystemApp: Boolean,
        allowedClientPackages: Set<String>,
        systemUiPackage: String,
        diagnosticAppPackage: String,
    ): CallerRole {
        if (isSystemOrRootUid) return CallerRole.SYSTEM_UI_HOST
        if (packagesForUid?.any { it == systemUiPackage } == true && isSystemUiVerifiedSystemApp) {
            return CallerRole.SYSTEM_UI_HOST
        }
        if (isPhoneUid) return CallerRole.PRIVILEGED_SCOPE
        if (packagesForUid?.any { it in allowedClientPackages && it != systemUiPackage } == true) {
            return CallerRole.PRIVILEGED_SCOPE
        }
        if (packagesForUid?.any { it == diagnosticAppPackage } == true) {
            return CallerRole.DIAGNOSTIC_APP
        }
        return CallerRole.UNAUTHORIZED
    }
}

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
    private val AON_HAL_DIRECT_INSTANCES = listOf(
        "vendor.xiaomi.hardware.aon.IAlwaysOn/miaonservicehal",
        "vendor.xiaomi.hardware.aon.IAlwaysOn/default",
    )
    private val AON_FACE_SYSTEM_PROPS = listOf(
        "ro.miui.support.aon.facev2",
        "ro.miui.support.aon.face",
    )
    private val NATIVE_HEADS_UP_AON_FEATURE_KEYS = listOf(
        "support_multiple_faces_aon",
        "support_owner_faces_aon",
    )
    private const val AON_SERVICE_PACKAGE = "com.xiaomi.aon"

    private val ALLOWED_CLIENT_PACKAGES = setOf(
        "android",
        TargetScope.SYSTEM_UI.packageName,
        TargetScope.INCALL_UI.packageName,
        TargetScope.NOTIFICATION_CENTER.packageName,
    )
    private const val DIAGNOSTIC_APP_PACKAGE = BuildConfig.APPLICATION_ID
    private const val PER_USER_UID_RANGE = 100_000
    private const val CONFLICT_SCAN_CACHE_TTL_MS = 30_000L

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
    private val conflictScanLock = Any()
    private val conflictApkCache = ConcurrentHashMap<String, LspModuleConflictDetector.ApkScanCacheEntry>()
    @Volatile
    private var lastConflictScanAtMs: Long = 0L
    @Volatile
    private var cachedConflictModules: List<ConflictModuleInfo> = emptyList()
    private val hostRegistrarUidCache = ConcurrentHashMap.newKeySet<Int>()
    private val authorizedUidCache = ConcurrentHashMap.newKeySet<Int>()
    private val diagnosticUidCache = ConcurrentHashMap.newKeySet<Int>()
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
        val callerRole = resolveCallerRole(serviceObj, callingUid)
        if (callerRole == BridgeAccessPolicy.CallerRole.UNAUTHORIZED) {
            ModuleLog.w("[system_server] Rejected unauthorized bridge caller uid=$callingUid")
            reply?.writeException(SecurityException("Unauthorized HyperAntiPeep caller uid=$callingUid"))
            return true
        }

        return try {
            data.enforceInterface(AntiPeepProtocol.INTERFACE_DESCRIPTOR)
            val op = data.readInt()
            if (!BridgeAccessPolicy.isOperationAllowed(callerRole, op)) {
                ModuleLog.w("[system_server] Rejected op=$op from role=$callerRole uid=$callingUid")
                reply?.writeException(SecurityException("HyperAntiPeep op=$op not permitted for role=$callerRole"))
                return true
            }
            when (op) {
                AntiPeepProtocol.OP_PING -> {
                    reply?.writeNoException()
                    reply?.writeInt(1)
                }
                AntiPeepProtocol.OP_REGISTER_ENGINE_HOST -> {
                    val host = data.readStrongBinder()
                    val registered = registerEngineHost(host, callingUid)
                    reply?.writeNoException()
                    reply?.writeInt(if (registered) 1 else 0)
                }
                AntiPeepProtocol.OP_HAS_ENROLLED_FACES -> {
                    val userId = data.readInt()
                    val hasFaces = relayHasEnrolledFaces(userId)
                    reply?.writeNoException()
                    reply?.writeInt(if (hasFaces) 1 else 0)
                }
                AntiPeepProtocol.OP_GET_DIAGNOSTIC_FACE_STATUS -> {
                    val requestedUserId = data.readInt()
                    val effectiveUserId = if (callerRole == BridgeAccessPolicy.CallerRole.DIAGNOSTIC_APP) {
                        (callingUid / PER_USER_UID_RANGE).coerceAtLeast(0)
                    } else {
                        requestedUserId
                    }
                    val status = relayGetDiagnosticFaceStatus(effectiveUserId)
                    reply?.writeNoException()
                    reply?.writeInt(status)
                }
                AntiPeepProtocol.OP_GET_HARDWARE_STATE -> {
                    val state = probeNativeAonHardware(serviceObj)
                    reply?.writeNoException()
                    reply?.writeInt(state)
                }
                AntiPeepProtocol.OP_SCAN_CONFLICT_MODULES -> {
                    val forceRefresh = data.readInt() == 1
                    val encoded = buildConflictDiagnosticReport(serviceObj, forceRefresh)
                    reply?.writeNoException()
                    reply?.writeString(encoded)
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

    private fun isSystemOrRootUid(uid: Int): Boolean {
        return uid == Process.SYSTEM_UID || uid == Process.ROOT_UID
    }

    private fun isVerifiedSystemPackage(pm: PackageManager, packageName: String): Boolean {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            (info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        }.getOrDefault(false)
    }

    private fun resolveCallerRole(serviceObj: Any?, uid: Int): BridgeAccessPolicy.CallerRole {
        if (isSystemOrRootUid(uid) || hostRegistrarUidCache.contains(uid)) {
            return BridgeAccessPolicy.CallerRole.SYSTEM_UI_HOST
        }
        if (uid == Process.PHONE_UID || authorizedUidCache.contains(uid)) {
            return BridgeAccessPolicy.CallerRole.PRIVILEGED_SCOPE
        }
        if (diagnosticUidCache.contains(uid)) {
            return BridgeAccessPolicy.CallerRole.DIAGNOSTIC_APP
        }
        val ctx = resolveContext(serviceObj) ?: return BridgeAccessPolicy.CallerRole.UNAUTHORIZED
        val identity = Binder.clearCallingIdentity()
        return try {
            val pm = ctx.packageManager
            val pkgs = runCatching { pm.getPackagesForUid(uid) }.getOrNull()
            val hasSystemUiPkg = pkgs?.any { it == TargetScope.SYSTEM_UI.packageName } == true
            val verifiedSystemUi = hasSystemUiPkg && isVerifiedSystemPackage(pm, TargetScope.SYSTEM_UI.packageName)
            val role = BridgeAccessPolicy.resolveRoleForPackages(
                isSystemOrRootUid = false,
                isPhoneUid = false,
                packagesForUid = pkgs,
                isSystemUiVerifiedSystemApp = verifiedSystemUi,
                allowedClientPackages = ALLOWED_CLIENT_PACKAGES,
                systemUiPackage = TargetScope.SYSTEM_UI.packageName,
                diagnosticAppPackage = DIAGNOSTIC_APP_PACKAGE,
            )
            when (role) {
                BridgeAccessPolicy.CallerRole.SYSTEM_UI_HOST -> {
                    hostRegistrarUidCache.add(uid)
                    ModuleLog.i("[system_server] Authorized SystemUI engine host caller uid=$uid pkgs=${pkgs?.joinToString()}")
                }
                BridgeAccessPolicy.CallerRole.PRIVILEGED_SCOPE -> {
                    authorizedUidCache.add(uid)
                    ModuleLog.i("[system_server] Authorized scope bridge caller uid=$uid pkgs=${pkgs?.joinToString()}")
                }
                BridgeAccessPolicy.CallerRole.DIAGNOSTIC_APP -> {
                    diagnosticUidCache.add(uid)
                    ModuleLog.i("[system_server] Authorized read-only diagnostic caller uid=$uid")
                }
                BridgeAccessPolicy.CallerRole.UNAUTHORIZED -> Unit
            }
            role
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun registerEngineHost(host: IBinder?, callingUid: Int): Boolean {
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
            ModuleLog.i("[system_server] Registered SystemUI AntiPeepEngine host (uid=$callingUid)")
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

    private fun relayGetDiagnosticFaceStatus(userId: Int): Int {
        val host = engineHostBinder ?: return AntiPeepProtocol.FACE_DIAG_UNKNOWN
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        val identity = Binder.clearCallingIdentity()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.ENGINE_HOST_DESCRIPTOR)
            data.writeInt(userId)
            val ok = host.transact(AntiPeepProtocol.HOST_OP_GET_FACE_DIAGNOSTIC_STATUS, data, reply, 0)
            if (!ok) return AntiPeepProtocol.FACE_DIAG_UNKNOWN
            reply.readException()
            reply.readInt()
        } catch (tr: Throwable) {
            ModuleLog.w("[system_server] relayGetDiagnosticFaceStatus failed: ${tr.message}")
            AntiPeepProtocol.FACE_DIAG_UNKNOWN
        } finally {
            Binder.restoreCallingIdentity(identity)
            data.recycle()
            reply.recycle()
        }
    }

    private fun relayGetRuntimeDiagnostics(): RuntimeDiagnosticSignals {
        val host = engineHostBinder ?: return RuntimeDiagnosticSignals.EMPTY
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        val identity = Binder.clearCallingIdentity()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.ENGINE_HOST_DESCRIPTOR)
            val ok = host.transact(AntiPeepProtocol.HOST_OP_GET_RUNTIME_DIAGNOSTICS, data, reply, 0)
            if (!ok) return RuntimeDiagnosticSignals.EMPTY
            reply.readException()
            LspModuleConflictDetector.decodeRuntimeSignals(reply.readString())
        } catch (tr: Throwable) {
            ModuleLog.d("[system_server] relayGetRuntimeDiagnostics failed: ${tr.message}")
            RuntimeDiagnosticSignals.EMPTY
        } finally {
            Binder.restoreCallingIdentity(identity)
            data.recycle()
            reply.recycle()
        }
    }

    private fun buildConflictDiagnosticReport(serviceObj: Any?, forceRefresh: Boolean): String {
        val modules = scanConflictModulesCached(serviceObj, forceRefresh)
        val runtimeSignals = relayGetRuntimeDiagnostics()
        return LspModuleConflictDetector.encodeReport(
            DiagnosticConflictReport(
                modules = modules,
                runtimeSignals = runtimeSignals,
                scannedViaSystemBridge = true,
            )
        )
    }

    private fun scanConflictModulesCached(
        serviceObj: Any?,
        forceRefresh: Boolean,
    ): List<ConflictModuleInfo> {
        val now = SystemClock.elapsedRealtime()
        if (!forceRefresh && lastConflictScanAtMs > 0L && now - lastConflictScanAtMs < CONFLICT_SCAN_CACHE_TTL_MS) {
            return cachedConflictModules
        }
        val ctx = resolveContext(serviceObj) ?: return cachedConflictModules
        return synchronized(conflictScanLock) {
            val recheckNow = SystemClock.elapsedRealtime()
            if (!forceRefresh &&
                lastConflictScanAtMs > 0L &&
                recheckNow - lastConflictScanAtMs < CONFLICT_SCAN_CACHE_TTL_MS
            ) {
                return@synchronized cachedConflictModules
            }
            val identity = Binder.clearCallingIdentity()
            try {
                val scanned = LspModuleConflictDetector.scanInstalledModules(
                    context = ctx,
                    selfPackageName = DIAGNOSTIC_APP_PACKAGE,
                    apkCache = conflictApkCache,
                )
                cachedConflictModules = scanned
                lastConflictScanAtMs = SystemClock.elapsedRealtime()
                scanned
            } catch (tr: Throwable) {
                ModuleLog.w("[system_server] Conflict module scan failed: ${tr.message}")
                cachedConflictModules
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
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
            val (declaredHal, halErr) = queryDeclaredAonHalInstances()
            val directHal = probeDirectAonHalService()
            val aonFaceProp = probeAonFaceSystemProperty()
            val nativeFeature = probeNativeHeadsUpAonFeature()
            val ctx = resolveContext(serviceObj)
            val hasAonPackage = if (ctx != null) {
                runCatching {
                    ctx.packageManager.getPackageInfo(AON_SERVICE_PACKAGE, 0) != null
                }.getOrDefault(false)
            } else {
                false
            }
            val resolved = HardwareAonProbePolicy.resolveHardwareAonState(
                hasAonPackage = hasAonPackage,
                declaredHalCount = declaredHal?.size,
                directHalPresent = directHal,
                aonFacePropSupported = aonFaceProp,
                nativeHeadsUpAonFeatureEnabled = nativeFeature,
            )
            hardwareAonState = resolved

            if (!loggedHardwareProbe) {
                loggedHardwareProbe = true
                val errSuffix = halErr?.let { " halErr=$it" } ?: ""
                ModuleLog.i(
                    "[system_server] Hardware AON probe: model=${Build.MODEL} " +
                        "declaredHal=${declaredHal?.size ?: -1} directHal=$directHal " +
                        "aonProp=$aonFaceProp nativeFeat=$nativeFeature " +
                        "aonPkg=$hasAonPackage state=$resolved$errSuffix"
                )
            }
            resolved
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    private fun queryDeclaredAonHalInstances(): Pair<Array<String>?, String?> {
        return try {
            val smClass = Class.forName("android.os.ServiceManager")
            val method = smClass.getDeclaredMethod("getDeclaredInstances", String::class.java).apply {
                isAccessible = true
            }
            @Suppress("UNCHECKED_CAST")
            val result = (method.invoke(null, AON_HAL_DESCRIPTOR) as? Array<String>) ?: emptyArray()
            result to null
        } catch (tr: Throwable) {
            val cause = tr.cause ?: tr
            null to "${cause.javaClass.simpleName}:${cause.message ?: ""}"
        }
    }

    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    private fun probeDirectAonHalService(): Boolean {
        return runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val isDeclaredMethod = runCatching {
                smClass.getDeclaredMethod("isDeclared", String::class.java).apply { isAccessible = true }
            }.getOrNull()
            val checkServiceMethod = runCatching {
                smClass.getDeclaredMethod("checkService", String::class.java).apply { isAccessible = true }
            }.getOrNull()

            for (instanceName in AON_HAL_DIRECT_INSTANCES) {
                if (isDeclaredMethod != null) {
                    val declared = runCatching {
                        isDeclaredMethod.invoke(null, instanceName) as? Boolean
                    }.getOrNull()
                    if (declared == true) return@runCatching true
                }
                if (checkServiceMethod != null) {
                    val binder = runCatching {
                        checkServiceMethod.invoke(null, instanceName)
                    }.getOrNull()
                    if (binder != null) return@runCatching true
                }
            }
            false
        }.getOrDefault(false)
    }

    @SuppressLint("PrivateApi")
    private fun probeAonFaceSystemProperty(): Boolean {
        return runCatching {
            val spClass = Class.forName("android.os.SystemProperties")
            val getMethod = spClass.getMethod("get", String::class.java, String::class.java)
            AON_FACE_SYSTEM_PROPS.any { prop ->
                val raw = (getMethod.invoke(null, prop, "") as? String)?.trim().orEmpty()
                raw == "1" || raw.equals("true", ignoreCase = true)
            }
        }.getOrDefault(false)
    }

    /**
     * Reads stock unhooked HyperOS device feature flags inside `system_server` (where our
     * `FeatureFlagHooks` is never installed) to check whether the device natively enables
     * heads-up AON privacy notifications (`support_multiple_faces_aon` or `support_owner_faces_aon`).
     */
    @SuppressLint("PrivateApi")
    private fun probeNativeHeadsUpAonFeature(): Boolean? {
        return runCatching {
            val fpClass = Class.forName("miui.util.FeatureParser")
            val getBool = fpClass.getMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType)
            NATIVE_HEADS_UP_AON_FEATURE_KEYS.any { key ->
                (getBool.invoke(null, key, false) as? Boolean) == true
            }
        }.getOrNull()
    }
}
