package io.github.hyperantipeep.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import io.github.hyperantipeep.diagnostics.DiagnosticConflictReport
import io.github.hyperantipeep.diagnostics.LspModuleConflictDetector
import io.github.hyperantipeep.xposed.engine.AntiPeepBinderClient
import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol
import java.util.concurrent.ConcurrentHashMap

enum class FaceRecognitionStatus {
    ENROLLED_READY,
    SUPPORTED_NOT_ENROLLED,
    SUPPORTED_PENDING_VERIFICATION,
    UNAVAILABLE,
}

enum class LockscreenNotificationPolicy {
    HIDE_CONTENT,
    SHOW_CONTENT,
    DISABLED,
    UNKNOWN,
}

enum class LockscreenFaceUnlockConflictState {
    NO_FACE_ENROLLED,
    DISABLED,
    ENABLED_CONFLICT,
    UNKNOWN,
}

enum class HardwareAonStatus {
    NATIVE_AON_PRESENT,
    FACE_2D_ONLY,
    HARDWARE_AON_UNVERIFIED,
    UNKNOWN,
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
    val faceStatusVerifiedByBridge: Boolean = false,
    val hardwareAonStatus: HardwareAonStatus = HardwareAonStatus.UNKNOWN,
    val nativeHeadsUpSwitchState: Int,
    val nativeLockscreenFaceUnlockState: Int,
    val lockscreenFaceStayOnScreen: Int = -1,
    val lockscreenShowNotifications: Int,
    val lockscreenAllowPrivateNotifications: Int,
    val conflictReport: DiagnosticConflictReport = DiagnosticConflictReport.EMPTY,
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

    val lockscreenFaceUnlockConflict: LockscreenFaceUnlockConflictState
        get() = HyperOsDiagnostics.resolveLockscreenFaceUnlockConflict(
            rawLockSetting = nativeLockscreenFaceUnlockState,
            faceStatus = faceRecognitionStatus,
        )

    val isNativeLockscreenFaceUnlockEnabled: Boolean
        get() = lockscreenFaceUnlockConflict == LockscreenFaceUnlockConflictState.ENABLED_CONFLICT

    val lockscreenNotificationPolicy: LockscreenNotificationPolicy
        get() = HyperOsDiagnostics.resolveLockscreenNotificationPolicy(
            showNotifications = lockscreenShowNotifications,
            allowPrivate = lockscreenAllowPrivateNotifications,
        )

    val lockscreenRedactsByDefault: Boolean
        get() = lockscreenNotificationPolicy == LockscreenNotificationPolicy.HIDE_CONTENT
}

/**
 * Environment probes and settings shortcuts tailored for Xiaomi HyperOS 3 & 4.
 *
 * Uses a two-tier face enrollment probe:
 * 1. Authoritative live query over our read-only `system_server -> SystemUI` diagnostic bridge
 *    (`OP_GET_DIAGNOSTIC_FACE_STATUS`), which reads HyperOS's live `MiuiFaceManager` / `FaceManager`
 *    enrollment state on both TEE (HyperOS 3 & 4) and non-TEE devices and updates immediately after
 *    post-install enrollment or template deletion.
 * 2. Safe unprivileged fallback when the module is not yet active or awaiting reboot.
 */
object HyperOsDiagnostics {
    private const val SETTING_HEADS_UP_HIDE_SENSITIVE = "heads_up_hide_sensitive_feature"
    private const val SETTING_FACE_UNLOCK_HAS_FEATURE = "face_unlock_has_feature"
    private const val SETTING_FACE_UNLOCK_VALID_FEATURE = "face_unlock_valid_feature"
    private const val SETTING_FACE_UNLOCK_LOCKSCREEN_TYPO = "face_unlcok_apply_for_lock"
    private const val SETTING_FACE_UNLOCK_LOCKSCREEN_STD = "face_unlock_apply_for_lock"
    private const val SETTING_FACE_UNLOCK_STAY_SCREEN = "face_unlock_success_stay_screen"
    private const val SETTING_LOCK_SCREEN_SHOW_NOTIFS = "lock_screen_show_notifications"
    private const val SETTING_LOCK_SCREEN_ALLOW_PRIVATE = "lock_screen_allow_private_notifications"

    private const val PKG_MIUI_FACE = "com.miui.face"
    private const val PKG_XIAOMI_AON = "com.xiaomi.aon"
    private const val PKG_NOTIFICATION_CENTER = "com.miui.notification"
    private const val ACTIVITY_FLOAT_NOTIFICATIONS =
        "miui.notification.management.activity.FloatNotificationsActivity"
    private const val ACTIVITY_NOTIFICATION_DISPLAY =
        "miui.notification.management.activity.NotificationDisplaySettingsActivity"
    private const val ACTIVITY_LOCKSCREEN_NOTIFICATIONS =
        "miui.notification.management.activity.LockScreenNotificationsActivity"
    private const val ACTION_MIUI_LOCKSCREEN_NOTIFS =
        "miui.settings.LOCK_SCREEN_NOTIFICATION_SETTINGS"
    private const val ACTION_ANDROID_FACE_SETTINGS = "android.settings.FACE_SETTINGS"
    private const val FEATURE_BIOMETRICS_FACE = "android.hardware.biometrics.face"
    private const val PER_USER_UID_RANGE = 100_000

    private val AON_FACE_SYSTEM_PROPS = listOf(
        "ro.miui.support.aon.facev2",
        "ro.miui.support.aon.face",
    )

    private val HYPER_OS_VERSION_REGEX = Regex("""^OS(\d+\.\d+\.\d+)(?:\.\d+)?""")
    private val HYPER_OS_SHORT_REGEX = Regex("""^OS(\d+\.\d+)""")
    private val localConflictApkCache = ConcurrentHashMap<String, LspModuleConflictDetector.ApkScanCacheEntry>()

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

    fun resolveFaceRecognitionStatusPure(
        bridgeFaceStatus: Int,
        hasFeatureSetting: Int,
        validFeatureSetting: Int,
        hasFaceHardware: Boolean,
        isTeeHint: Boolean,
        biometricNoneEnrolled: Boolean,
    ): FaceRecognitionStatus {
        when (bridgeFaceStatus) {
            AntiPeepProtocol.FACE_DIAG_ENROLLED -> return FaceRecognitionStatus.ENROLLED_READY
            AntiPeepProtocol.FACE_DIAG_NOT_ENROLLED -> return FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED
            AntiPeepProtocol.FACE_DIAG_UNAVAILABLE -> return FaceRecognitionStatus.UNAVAILABLE
        }

        if (!isTeeHint && hasFeatureSetting > 0 && validFeatureSetting != 0) {
            return FaceRecognitionStatus.ENROLLED_READY
        }
        if (!hasFaceHardware) {
            return FaceRecognitionStatus.UNAVAILABLE
        }
        if (biometricNoneEnrolled) {
            return FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED
        }
        if (isTeeHint) {
            return FaceRecognitionStatus.SUPPORTED_PENDING_VERIFICATION
        }
        return FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED
    }

    fun resolveLockscreenNotificationPolicy(
        showNotifications: Int,
        allowPrivate: Int,
    ): LockscreenNotificationPolicy {
        return when {
            showNotifications == 0 -> LockscreenNotificationPolicy.DISABLED
            showNotifications == 1 && allowPrivate == 0 -> LockscreenNotificationPolicy.HIDE_CONTENT
            showNotifications == 1 && allowPrivate == 1 -> LockscreenNotificationPolicy.SHOW_CONTENT
            else -> LockscreenNotificationPolicy.UNKNOWN
        }
    }

    fun resolveLockscreenFaceUnlockConflict(
        rawLockSetting: Int,
        faceStatus: FaceRecognitionStatus,
    ): LockscreenFaceUnlockConflictState {
        if (faceStatus == FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED ||
            faceStatus == FaceRecognitionStatus.UNAVAILABLE
        ) {
            return LockscreenFaceUnlockConflictState.NO_FACE_ENROLLED
        }
        return when (rawLockSetting) {
            0 -> LockscreenFaceUnlockConflictState.DISABLED
            1 -> LockscreenFaceUnlockConflictState.ENABLED_CONFLICT
            else -> LockscreenFaceUnlockConflictState.UNKNOWN
        }
    }

    fun resolveHardwareAonStatusPure(
        bridgeHwState: Int,
        hasAonPackage: Boolean,
        aonFacePropSupported: Boolean,
    ): HardwareAonStatus {
        return when (bridgeHwState) {
            AntiPeepProtocol.HW_STATE_NATIVE_AON_PRESENT -> HardwareAonStatus.NATIVE_AON_PRESENT
            AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT -> HardwareAonStatus.FACE_2D_ONLY
            else -> when {
                hasAonPackage && aonFacePropSupported -> HardwareAonStatus.HARDWARE_AON_UNVERIFIED
                !hasAonPackage && !aonFacePropSupported -> HardwareAonStatus.FACE_2D_ONLY
                else -> HardwareAonStatus.UNKNOWN
            }
        }
    }

    fun inspect(
        context: Context,
        queryBridge: Boolean = true,
        includeConflictScan: Boolean = queryBridge,
        forceRefreshConflicts: Boolean = false,
    ): HyperOsEnvironmentSnapshot {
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

        val myUserId = (Process.myUid() / PER_USER_UID_RANGE).coerceAtLeast(0)
        val bridgeFaceStatus = if (queryBridge) {
            runCatching { AntiPeepBinderClient.getDiagnosticFaceStatus(myUserId, context) }
                .getOrDefault(AntiPeepProtocol.FACE_DIAG_UNKNOWN)
        } else {
            AntiPeepProtocol.FACE_DIAG_UNKNOWN
        }
        val bridgeHwState = if (queryBridge) {
            runCatching { AntiPeepBinderClient.getHardwareState(context) }
                .getOrDefault(AntiPeepProtocol.HW_STATE_UNKNOWN)
        } else {
            AntiPeepProtocol.HW_STATE_UNKNOWN
        }

        val faceStatus = resolveFaceRecognitionStatus(context, bridgeFaceStatus)
        val hardwareAonStatus = resolveHardwareAonStatus(context, bridgeHwState)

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

        val faceStayScreen = runCatching {
            Settings.Secure.getInt(cr, SETTING_FACE_UNLOCK_STAY_SCREEN, -1)
        }.getOrDefault(-1)

        val lockShow = runCatching {
            Settings.Secure.getInt(cr, SETTING_LOCK_SCREEN_SHOW_NOTIFS, -1)
        }.getOrDefault(-1)

        val lockPrivate = runCatching {
            Settings.Secure.getInt(cr, SETTING_LOCK_SCREEN_ALLOW_PRIVATE, -1)
        }.getOrDefault(-1)

        val conflictReport = if (includeConflictScan) {
            inspectConflictDiagnostics(
                context = context,
                queryBridge = queryBridge,
                forceRefresh = forceRefreshConflicts,
            )
        } else {
            DiagnosticConflictReport.EMPTY
        }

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
            faceStatusVerifiedByBridge = bridgeFaceStatus != AntiPeepProtocol.FACE_DIAG_UNKNOWN,
            hardwareAonStatus = hardwareAonStatus,
            nativeHeadsUpSwitchState = nativeHeadsUp,
            nativeLockscreenFaceUnlockState = faceLock,
            lockscreenFaceStayOnScreen = faceStayScreen,
            lockscreenShowNotifications = lockShow,
            lockscreenAllowPrivateNotifications = lockPrivate,
            conflictReport = conflictReport,
        )
    }

    private fun inspectConflictDiagnostics(
        context: Context,
        queryBridge: Boolean,
        forceRefresh: Boolean,
    ): DiagnosticConflictReport {
        if (queryBridge) {
            val fromBridge = runCatching {
                AntiPeepBinderClient.scanConflictDiagnostics(
                    context = context,
                    forceRefresh = forceRefresh,
                )
            }.getOrNull()
            if (fromBridge != null) {
                return fromBridge
            }
        }
        val localModules = runCatching {
            LspModuleConflictDetector.scanInstalledModules(
                context = context,
                selfPackageName = context.packageName,
                apkCache = localConflictApkCache,
            )
        }.getOrDefault(emptyList())
        return DiagnosticConflictReport(
            modules = localModules,
            scannedViaSystemBridge = false,
        )
    }

    private fun resolveFaceRecognitionStatus(
        context: Context,
        bridgeFaceStatus: Int,
    ): FaceRecognitionStatus {
        val cr = context.contentResolver
        val hasFeature = runCatching {
            Settings.Secure.getInt(cr, SETTING_FACE_UNLOCK_HAS_FEATURE, -1)
        }.getOrDefault(-1)
        val validFeature = runCatching {
            Settings.Secure.getInt(cr, SETTING_FACE_UNLOCK_VALID_FEATURE, 1)
        }.getOrDefault(1)

        val pm = context.packageManager
        val hasSystemFeatureFace = runCatching {
            pm.hasSystemFeature(FEATURE_BIOMETRICS_FACE)
        }.getOrDefault(false)
        val hasMiuiFacePkg = isPackageInstalled(pm, PKG_MIUI_FACE)
        val hasService = runCatching {
            context.getSystemService("miui_face") != null || context.getSystemService("face") != null
        }.getOrDefault(false)
        val hasMiFaceRegProp = readSystemProperty("persist.vendor.miface.registration.scenes")
            ?.trim().orEmpty().isNotEmpty()

        val hasFaceHardware = hasSystemFeatureFace || hasMiuiFacePkg || hasService || hasMiFaceRegProp
        val isTeeHint = hasSystemFeatureFace || (hasMiFaceRegProp && !hasMiuiFacePkg)
        val biometricNoneEnrolled = isBiometricNoneEnrolled(context)

        return resolveFaceRecognitionStatusPure(
            bridgeFaceStatus = bridgeFaceStatus,
            hasFeatureSetting = hasFeature,
            validFeatureSetting = validFeature,
            hasFaceHardware = hasFaceHardware,
            isTeeHint = isTeeHint,
            biometricNoneEnrolled = biometricNoneEnrolled,
        )
    }

    private fun resolveHardwareAonStatus(
        context: Context,
        bridgeHwState: Int,
    ): HardwareAonStatus {
        if (bridgeHwState != AntiPeepProtocol.HW_STATE_UNKNOWN) {
            return resolveHardwareAonStatusPure(
                bridgeHwState = bridgeHwState,
                hasAonPackage = false,
                aonFacePropSupported = false,
            )
        }
        val hasAonPkg = isPackageInstalled(context.packageManager, PKG_XIAOMI_AON)
        val aonProp = AON_FACE_SYSTEM_PROPS.any { key ->
            val raw = readSystemProperty(key)?.trim().orEmpty()
            raw == "1" || raw.equals("true", ignoreCase = true)
        }
        return resolveHardwareAonStatusPure(
            bridgeHwState = bridgeHwState,
            hasAonPackage = hasAonPkg,
            aonFacePropSupported = aonProp,
        )
    }

    private fun isBiometricNoneEnrolled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching {
            val bm = context.getSystemService(BiometricManager::class.java) ?: return@runCatching false
            bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
                BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED
        }.getOrDefault(false)
    }

    private fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
            true
        }.getOrDefault(false)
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
            Intent(ACTION_MIUI_LOCKSCREEN_NOTIFS),
            Intent().setComponent(ComponentName(PKG_NOTIFICATION_CENTER, ACTIVITY_NOTIFICATION_DISPLAY)),
            Intent(Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        return launchFirstResolvable(context, candidates)
    }

    fun openFaceEnrollSettings(context: Context): Boolean {
        val candidates = buildList {
            add(Intent(ACTION_ANDROID_FACE_SETTINGS))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(Intent(Settings.ACTION_BIOMETRIC_ENROLL))
            }
            add(Intent(Settings.ACTION_SECURITY_SETTINGS))
            add(Intent(Settings.ACTION_SETTINGS))
        }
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
