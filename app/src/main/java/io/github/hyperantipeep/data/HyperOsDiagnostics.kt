package io.github.hyperantipeep.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings

enum class FaceRecognitionStatus {
    ENROLLED_READY,
    SUPPORTED_NOT_ENROLLED,
    UNAVAILABLE,
}

data class HyperOsEnvironmentSnapshot(
    val marketName: String,
    val modelCode: String,
    val deviceCodename: String,
    val socModel: String,
    val androidRelease: String,
    val sdkInt: Int,
    val hyperOsDisplayVersion: String,
    val osBuildIncremental: String,
    val faceRecognitionStatus: FaceRecognitionStatus,
    val nativeHeadsUpSwitchState: Int,
    val nativeLockscreenFaceUnlockState: Int,
    val lockscreenShowNotifications: Int,
    val lockscreenAllowPrivateNotifications: Int,
) {
    val devicePrimaryTitle: String
        get() = marketName.ifBlank { modelCode.ifBlank { "未知设备" } }

    val deviceSpecSubtitle: String
        get() = listOfNotNull(
            modelCode.takeIf { it.isNotBlank() && !it.equals(marketName, ignoreCase = true) }?.let { "型号 $it" },
            deviceCodename.takeIf { it.isNotBlank() }?.let { "代号 $it" },
            socModel.takeIf { it.isNotBlank() },
        ).joinToString(" · ")

    val osSpecSubtitle: String
        get() = buildString {
            if (osBuildIncremental.isNotBlank()) {
                append(osBuildIncremental)
                append(" · ")
            }
            append("Android ")
            append(androidRelease)
            append(" (API ")
            append(sdkInt)
            append(")")
        }

    val isNativeHeadsUpSwitchEnabled: Boolean get() = nativeHeadsUpSwitchState == 1
    val isNativeLockscreenFaceUnlockEnabled: Boolean get() = nativeLockscreenFaceUnlockState == 1
    val lockscreenRedactsByDefault: Boolean
        get() = lockscreenShowNotifications == 1 && lockscreenAllowPrivateNotifications == 0
}

/**
 * Non-privileged read-only probes and settings shortcuts tailored for Xiaomi HyperOS.
 */
object HyperOsDiagnostics {
    private const val SETTING_HEADS_UP_HIDE_SENSITIVE = "heads_up_hide_sensitive_feature"
    private const val SETTING_FACE_UNLOCK_HAS_FEATURE = "face_unlock_has_feature"
    private const val SETTING_FACE_UNLOCK_VALID_FEATURE = "face_unlock_valid_feature"
    private const val SETTING_FACE_UNLOCK_LOCKSCREEN_TYPO = "face_unlcok_apply_for_lock"
    private const val SETTING_FACE_UNLOCK_LOCKSCREEN_STD = "face_unlock_apply_for_lock"
    private const val SETTING_LOCK_SCREEN_SHOW_NOTIFS = "lock_screen_show_notifications"
    private const val SETTING_LOCK_SCREEN_ALLOW_PRIVATE = "lock_screen_allow_private_notifications"

    private const val PKG_MIUI_FACE = "com.miui.face"
    private const val PKG_NOTIFICATION_CENTER = "com.miui.notification"
    private const val ACTIVITY_FLOAT_NOTIFICATIONS =
        "miui.notification.management.activity.FloatNotificationsActivity"
    private const val ACTIVITY_NOTIFICATION_DISPLAY =
        "miui.notification.management.activity.NotificationDisplaySettingsActivity"
    private const val ACTIVITY_LOCKSCREEN_NOTIFICATIONS =
        "miui.notification.management.activity.LockScreenNotificationsActivity"

    private val HYPER_OS_VERSION_REGEX = Regex("""^OS(\d+\.\d+\.\d+)(?:\.\d+)?""")
    private val HYPER_OS_SHORT_REGEX = Regex("""^OS(\d+\.\d+)""")

    fun formatHyperOsDisplayVersion(incremental: String?, versionName: String?): String {
        val inc = incremental?.trim().orEmpty()
        HYPER_OS_VERSION_REGEX.find(inc)?.groupValues?.getOrNull(1)?.let { ver ->
            return "HyperOS $ver"
        }
        val shortName = versionName?.trim().orEmpty()
        HYPER_OS_SHORT_REGEX.find(shortName)?.groupValues?.getOrNull(1)?.let { ver ->
            return "HyperOS $ver"
        }
        return shortName.ifBlank { inc.ifBlank { "HyperOS" } }
    }

    fun inspect(context: Context): HyperOsEnvironmentSnapshot {
        val cr = context.contentResolver

        val marketName = firstNonBlankProp(
            "ro.product.marketname",
            "ro.product.odm.marketname",
            "ro.product.vendor.marketname",
        )
        val modelCode = Build.MODEL?.trim().orEmpty()
        val deviceCodename = Build.DEVICE?.trim().orEmpty()
        val socModel = resolveSocModel()

        val osIncremental = firstNonBlankProp("ro.mi.os.version.incremental")
            .ifBlank { Build.VERSION.INCREMENTAL?.trim().orEmpty() }
            .ifBlank { Build.DISPLAY?.trim().orEmpty() }
        val osShortName = firstNonBlankProp("ro.mi.os.version.name")
        val hyperOsDisplay = formatHyperOsDisplayVersion(osIncremental, osShortName)

        val faceStatus = resolveFaceRecognitionStatus(context)

        val nativeHeadsUp = runCatching {
            Settings.Global.getInt(cr, SETTING_HEADS_UP_HIDE_SENSITIVE, -1)
        }.getOrDefault(-1)

        val faceLockPrimary = runCatching {
            Settings.Secure.getInt(cr, SETTING_FACE_UNLOCK_LOCKSCREEN_TYPO, -1)
        }.getOrDefault(-1)
        val faceLock = if (faceLockPrimary != -1) {
            faceLockPrimary
        } else {
            runCatching {
                Settings.Secure.getInt(cr, SETTING_FACE_UNLOCK_LOCKSCREEN_STD, -1)
            }.getOrDefault(-1)
        }

        val lockShow = runCatching {
            Settings.Secure.getInt(cr, SETTING_LOCK_SCREEN_SHOW_NOTIFS, -1)
        }.getOrDefault(-1)

        val lockPrivate = runCatching {
            Settings.Secure.getInt(cr, SETTING_LOCK_SCREEN_ALLOW_PRIVATE, -1)
        }.getOrDefault(-1)

        return HyperOsEnvironmentSnapshot(
            marketName = marketName,
            modelCode = modelCode,
            deviceCodename = deviceCodename,
            socModel = socModel,
            androidRelease = Build.VERSION.RELEASE ?: "?",
            sdkInt = Build.VERSION.SDK_INT,
            hyperOsDisplayVersion = hyperOsDisplay,
            osBuildIncremental = osIncremental,
            faceRecognitionStatus = faceStatus,
            nativeHeadsUpSwitchState = nativeHeadsUp,
            nativeLockscreenFaceUnlockState = faceLock,
            lockscreenShowNotifications = lockShow,
            lockscreenAllowPrivateNotifications = lockPrivate,
        )
    }

    private fun resolveFaceRecognitionStatus(context: Context): FaceRecognitionStatus {
        val cr = context.contentResolver
        val hasFeature = runCatching {
            Settings.Secure.getInt(cr, SETTING_FACE_UNLOCK_HAS_FEATURE, 0)
        }.getOrDefault(0)
        val validFeature = runCatching {
            Settings.Secure.getInt(cr, SETTING_FACE_UNLOCK_VALID_FEATURE, 1)
        }.getOrDefault(1)
        if (hasFeature > 0 && validFeature != 0) {
            return FaceRecognitionStatus.ENROLLED_READY
        }

        val hasFacePackage = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    PKG_MIUI_FACE,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(PKG_MIUI_FACE, 0)
            }
            true
        }.getOrDefault(false)
        val hasService = runCatching {
            context.getSystemService("miui_face") != null || context.getSystemService("face") != null
        }.getOrDefault(false)

        return if (hasFacePackage || hasService) {
            FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED
        } else {
            FaceRecognitionStatus.UNAVAILABLE
        }
    }

    private fun resolveSocModel(): String {
        val sdkSoc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL?.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
        } else {
            null
        }
        return sdkSoc ?: firstNonBlankProp("ro.soc.model", "ro.board.platform")
    }

    fun openFloatNotificationSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent().setComponent(ComponentName(PKG_NOTIFICATION_CENTER, ACTIVITY_NOTIFICATION_DISPLAY)),
            Intent().setComponent(ComponentName(PKG_NOTIFICATION_CENTER, ACTIVITY_FLOAT_NOTIFICATIONS)),
            Intent(Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        return launchFirstResolvable(context, candidates)
    }

    fun openLockscreenNotificationSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent().setComponent(ComponentName(PKG_NOTIFICATION_CENTER, ACTIVITY_LOCKSCREEN_NOTIFICATIONS)),
            Intent().setComponent(ComponentName(PKG_NOTIFICATION_CENTER, ACTIVITY_NOTIFICATION_DISPLAY)),
            Intent(Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        return launchFirstResolvable(context, candidates)
    }

    private fun launchFirstResolvable(context: Context, intents: List<Intent>): Boolean {
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val started = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (started) return true
        }
        return false
    }

    private fun firstNonBlankProp(vararg keys: String): String {
        for (key in keys) {
            val v = readSystemProperty(key)?.trim()
            if (!v.isNullOrEmpty()) return v
        }
        return ""
    }

    private fun readSystemProperty(key: String): String? {
        return runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            val method = clazz.getMethod("get", String::class.java, String::class.java)
            method.invoke(null, key, "") as? String
        }.getOrNull()
    }
}
