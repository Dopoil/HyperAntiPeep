package io.github.hyperantipeep.xposed

import android.util.Log
import io.github.libxposed.api.XposedInterface

object ModuleLog {
    private const val TAG = "HyperAntiPeep"

    @Volatile
    private var xposed: XposedInterface? = null

    fun attach(xposedInterface: XposedInterface) {
        xposed = xposedInterface
    }

    fun d(msg: String) {
        if (!RemoteConfigClient.current.debugLog) return
        write(Log.DEBUG, msg, null)
    }

    fun i(msg: String) {
        write(Log.INFO, msg, null)
    }

    fun w(msg: String, tr: Throwable? = null) {
        write(Log.WARN, msg, tr)
    }

    fun e(msg: String, tr: Throwable? = null) {
        write(Log.ERROR, msg, tr)
    }

    private fun write(priority: Int, msg: String, tr: Throwable?) {
        val xp = xposed
        if (xp != null) {
            runCatching {
                if (tr != null) xp.log(priority, TAG, msg, tr)
                else xp.log(priority, TAG, msg)
            }
        }
        val debugEnabled = RemoteConfigClient.current.debugLog
        if (priority >= Log.WARN || xp == null) {
            runCatching {
                if (tr != null) Log.println(priority, TAG, "$msg\n${Log.getStackTraceString(tr)}")
                else Log.println(priority, TAG, msg)
            }
        } else if (debugEnabled) {
            runCatching {
                val prefix = if (priority == Log.INFO) "[I] " else "[D] "
                if (tr != null) Log.println(Log.WARN, TAG, "$prefix$msg\n${Log.getStackTraceString(tr)}")
                else Log.println(Log.WARN, TAG, "$prefix$msg")
            }
        }
    }
}
