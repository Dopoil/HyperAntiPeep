package io.github.hyperantipeep.xposed.engine

import android.annotation.SuppressLint
import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import io.github.hyperantipeep.diagnostics.DiagnosticConflictReport
import io.github.hyperantipeep.diagnostics.LspModuleConflictDetector
import io.github.hyperantipeep.xposed.ModuleLog

interface AntiPeepClientCallback {
    fun onVerdict(faceCount: Int, verdict: Int, flags: Int = 0): Boolean
    fun onError(errorCode: Int): Boolean
    fun attachDeathRecipient(onDied: () -> Unit): (() -> Unit)?
}

/**
 * Zero-IPC in-process callback adapter for controllers co-located with [AntiPeepEngine]
 * inside `com.android.systemui`.
 */
class DirectClientCallback(
    private val listener: AntiPeepBinderClient.SessionListener,
) : AntiPeepClientCallback {
    override fun onVerdict(faceCount: Int, verdict: Int, flags: Int): Boolean {
        return runCatching {
            listener.onVerdict(faceCount, verdict, flags)
            true
        }.getOrDefault(false)
    }

    override fun onError(errorCode: Int): Boolean {
        return runCatching {
            listener.onError(errorCode)
            true
        }.getOrDefault(false)
    }

    override fun attachDeathRecipient(onDied: () -> Unit): (() -> Unit)? = {}
}

/**
 * Server-side Binder callback wrapper used inside {@code system_server} to push verdicts
 * back to hooked clients ({@code com.android.systemui}, {@code com.android.incallui}).
 */
class BinderClientCallback(
    private val token: IBinder,
    private val callbackBinder: IBinder,
) : AntiPeepClientCallback {

    override fun onVerdict(faceCount: Int, verdict: Int, flags: Int): Boolean {
        val data = Parcel.obtain()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.CALLBACK_DESCRIPTOR)
            data.writeInt(faceCount)
            data.writeInt(verdict)
            data.writeInt(flags)
            callbackBinder.transact(AntiPeepProtocol.CB_ON_VERDICT, data, null, IBinder.FLAG_ONEWAY)
        } catch (tr: Throwable) {
            ModuleLog.d("Callback onVerdict failed (client dead?): ${tr.message}")
            false
        } finally {
            data.recycle()
        }
    }

    override fun onError(errorCode: Int): Boolean {
        val data = Parcel.obtain()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.CALLBACK_DESCRIPTOR)
            data.writeInt(errorCode)
            callbackBinder.transact(AntiPeepProtocol.CB_ON_ERROR, data, null, IBinder.FLAG_ONEWAY)
        } catch (tr: Throwable) {
            ModuleLog.d("Callback onError failed (client dead?): ${tr.message}")
            false
        } finally {
            data.recycle()
        }
    }

    override fun attachDeathRecipient(onDied: () -> Unit): (() -> Unit)? {
        val recipient = IBinder.DeathRecipient { onDied() }
        return try {
            token.linkToDeath(recipient, 0)
            var unlinked = false
            {
                if (!unlinked) {
                    unlinked = true
                    runCatching { token.unlinkToDeath(recipient, 0) }
                }
            }
        } catch (tr: Throwable) {
            ModuleLog.d("Token linkToDeath failed: ${tr.message}")
            null
        }
    }
}

/**
 * Client-side IPC helper used by hooked HyperOS system apps ({@code SystemUI}, {@code InCallUI})
 * to talk to the unified {@link AntiPeepEngine} inside {@code system_server} through the
 * SELinux-permitted {@code "security"} carrier service.
 */
object AntiPeepBinderClient {

    interface SessionListener {
        fun onVerdict(faceCount: Int, verdict: Int, flags: Int)
        fun onError(errorCode: Int)
    }

    @Volatile
    private var resolvedCarrierName: String? = null

    @SuppressLint("PrivateApi", "BlockedPrivateApi")
    private fun lookupServiceBinder(serviceName: String, context: Context? = null): IBinder? {
        val direct = runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val getService = sm.getDeclaredMethod("getService", String::class.java).apply {
                isAccessible = true
            }
            getService.invoke(null, serviceName) as? IBinder
        }.getOrNull()
        if (direct != null) return direct
        if (context == null) return null

        // Fallback for untrusted_app if hidden ServiceManager.getService is ever restricted:
        // unwrap the underlying IBinder from the system manager returned by Context.getSystemService.
        val fromManager = runCatching {
            val mgr = context.getSystemService(serviceName) ?: return@runCatching null
            if (mgr is IBinder) return@runCatching mgr
            if (mgr is IInterface) return@runCatching mgr.asBinder()
            var cur: Class<*>? = mgr.javaClass
            while (cur != null && cur != Any::class.java) {
                for (field in cur.declaredFields) {
                    if (IBinder::class.java.isAssignableFrom(field.type) ||
                        IInterface::class.java.isAssignableFrom(field.type)
                    ) {
                        field.isAccessible = true
                        val value = field.get(mgr)
                        when (value) {
                            is IBinder -> return@runCatching value
                            is IInterface -> return@runCatching value.asBinder()
                        }
                    }
                }
                cur = cur.superclass
            }
            null
        }.getOrNull()
        if (fromManager != null) return fromManager

        if (serviceName == AntiPeepProtocol.FALLBACK_CARRIER_SERVICE_NAME) {
            return runCatching {
                val amClass = Class.forName("android.app.ActivityManager")
                val getService = amClass.getDeclaredMethod("getService").apply { isAccessible = true }
                (getService.invoke(null) as? IInterface)?.asBinder()
            }.getOrNull()
        }
        return null
    }

    private fun pingBinder(remote: IBinder): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.INTERFACE_DESCRIPTOR)
            data.writeInt(AntiPeepProtocol.OP_PING)
            val ok = remote.transact(AntiPeepProtocol.BRIDGE_TX_CODE, data, reply, 0)
            if (!ok) return false
            reply.readException()
            reply.readInt() == 1
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun getCarrierBinder(context: Context? = null, requireVerifiedPing: Boolean = false): IBinder? {
        val cachedName = resolvedCarrierName
        if (cachedName != null) {
            val binder = lookupServiceBinder(cachedName, context)
            if (binder != null && binder.isBinderAlive && (!requireVerifiedPing || pingBinder(binder))) {
                return binder
            }
            resolvedCarrierName = null
        }

        val primary = lookupServiceBinder(AntiPeepProtocol.CARRIER_SERVICE_NAME, context)
        if (primary != null && pingBinder(primary)) {
            resolvedCarrierName = AntiPeepProtocol.CARRIER_SERVICE_NAME
            return primary
        }

        val fallback = lookupServiceBinder(AntiPeepProtocol.FALLBACK_CARRIER_SERVICE_NAME, context)
        if (fallback != null && pingBinder(fallback)) {
            resolvedCarrierName = AntiPeepProtocol.FALLBACK_CARRIER_SERVICE_NAME
            ModuleLog.i("AntiPeepBinderClient switched to fallback carrier service '${AntiPeepProtocol.FALLBACK_CARRIER_SERVICE_NAME}'")
            return fallback
        }

        return if (requireVerifiedPing) null else (primary ?: fallback)
    }

    fun ping(): Boolean {
        val remote = getCarrierBinder() ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.INTERFACE_DESCRIPTOR)
            data.writeInt(AntiPeepProtocol.OP_PING)
            val ok = remote.transact(AntiPeepProtocol.BRIDGE_TX_CODE, data, reply, 0)
            if (!ok) return false
            reply.readException()
            reply.readInt() == 1
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun hasEnrolledFaces(userId: Int): Boolean {
        val remote = getCarrierBinder() ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.INTERFACE_DESCRIPTOR)
            data.writeInt(AntiPeepProtocol.OP_HAS_ENROLLED_FACES)
            data.writeInt(userId)
            val ok = remote.transact(AntiPeepProtocol.BRIDGE_TX_CODE, data, reply, 0)
            if (!ok) return false
            reply.readException()
            reply.readInt() == 1
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun getHardwareState(context: Context? = null): Int {
        val remote = getCarrierBinder(
            context = context,
            requireVerifiedPing = context != null,
        ) ?: return AntiPeepProtocol.HW_STATE_UNKNOWN
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.INTERFACE_DESCRIPTOR)
            data.writeInt(AntiPeepProtocol.OP_GET_HARDWARE_STATE)
            val ok = remote.transact(AntiPeepProtocol.BRIDGE_TX_CODE, data, reply, 0)
            if (!ok) return AntiPeepProtocol.HW_STATE_UNKNOWN
            reply.readException()
            reply.readInt()
        } catch (_: Throwable) {
            AntiPeepProtocol.HW_STATE_UNKNOWN
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun getDiagnosticFaceStatus(userId: Int, context: Context? = null): Int {
        val remote = getCarrierBinder(
            context = context,
            requireVerifiedPing = true,
        ) ?: return AntiPeepProtocol.FACE_DIAG_UNKNOWN
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.INTERFACE_DESCRIPTOR)
            data.writeInt(AntiPeepProtocol.OP_GET_DIAGNOSTIC_FACE_STATUS)
            data.writeInt(userId)
            val ok = remote.transact(AntiPeepProtocol.BRIDGE_TX_CODE, data, reply, 0)
            if (!ok) return AntiPeepProtocol.FACE_DIAG_UNKNOWN
            reply.readException()
            reply.readInt()
        } catch (_: Throwable) {
            AntiPeepProtocol.FACE_DIAG_UNKNOWN
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun scanConflictDiagnostics(
        context: Context? = null,
        forceRefresh: Boolean = false,
    ): DiagnosticConflictReport? {
        val remote = getCarrierBinder(
            context = context,
            requireVerifiedPing = true,
        ) ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.INTERFACE_DESCRIPTOR)
            data.writeInt(AntiPeepProtocol.OP_SCAN_CONFLICT_MODULES)
            data.writeInt(if (forceRefresh) 1 else 0)
            val ok = remote.transact(AntiPeepProtocol.BRIDGE_TX_CODE, data, reply, 0)
            if (!ok) return null
            reply.readException()
            LspModuleConflictDetector.decodeReport(
                raw = reply.readString(),
                scannedViaSystemBridge = true,
            )
        } catch (_: Throwable) {
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun startSession(
        token: IBinder,
        userId: Int,
        opPackageName: String,
        listener: SessionListener,
    ): Boolean {
        val remote = getCarrierBinder() ?: return false
        val callbackBinder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                return when (code) {
                    AntiPeepProtocol.CB_ON_VERDICT -> {
                        data.enforceInterface(AntiPeepProtocol.CALLBACK_DESCRIPTOR)
                        val faceCount = data.readInt()
                        val verdict = data.readInt()
                        val vFlags = data.readInt()
                        listener.onVerdict(faceCount, verdict, vFlags)
                        true
                    }
                    AntiPeepProtocol.CB_ON_ERROR -> {
                        data.enforceInterface(AntiPeepProtocol.CALLBACK_DESCRIPTOR)
                        val err = data.readInt()
                        listener.onError(err)
                        true
                    }
                    else -> super.onTransact(code, data, reply, flags)
                }
            }
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.INTERFACE_DESCRIPTOR)
            data.writeInt(AntiPeepProtocol.OP_START_SESSION)
            data.writeStrongBinder(token)
            data.writeStrongBinder(callbackBinder)
            data.writeInt(userId)
            data.writeString(opPackageName)
            val ok = remote.transact(AntiPeepProtocol.BRIDGE_TX_CODE, data, reply, 0)
            if (!ok) return false
            reply.readException()
            reply.readInt() == 1
        } catch (tr: Throwable) {
            ModuleLog.w("AntiPeepBinderClient.startSession failed: ${tr.message}")
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun registerEngineHost(hostBinder: IBinder): Boolean {
        val remote = getCarrierBinder() ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.INTERFACE_DESCRIPTOR)
            data.writeInt(AntiPeepProtocol.OP_REGISTER_ENGINE_HOST)
            data.writeStrongBinder(hostBinder)
            val ok = remote.transact(AntiPeepProtocol.BRIDGE_TX_CODE, data, reply, 0)
            if (!ok) return false
            reply.readException()
            reply.readInt() == 1
        } catch (tr: Throwable) {
            ModuleLog.d("AntiPeepBinderClient.registerEngineHost failed: ${tr.message}")
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun cancelSession(token: IBinder, opPackageName: String): Boolean {
        val remote = getCarrierBinder() ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(AntiPeepProtocol.INTERFACE_DESCRIPTOR)
            data.writeInt(AntiPeepProtocol.OP_CANCEL_SESSION)
            data.writeStrongBinder(token)
            data.writeString(opPackageName)
            val ok = remote.transact(AntiPeepProtocol.BRIDGE_TX_CODE, data, reply, 0)
            if (!ok) return false
            reply.readException()
            true
        } catch (tr: Throwable) {
            ModuleLog.d("AntiPeepBinderClient.cancelSession failed: ${tr.message}")
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
