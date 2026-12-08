package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.config.TargetScope
import io.github.hyperantipeep.xposed.HookRegistry
import io.github.hyperantipeep.xposed.HookReport
import io.github.hyperantipeep.xposed.ModuleLog
import io.github.hyperantipeep.xposed.RemoteConfigClient
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

/**
 * Unlocks HyperOS's native "通知防偷窥" (`notification_aon_sensitive`) toggle inside
 * `com.miui.notification` (`NotificationDisplaySetting`) by overriding
 * `miui.util.FeatureParser.getBoolean("support_multiple_faces_aon", false)`.
 *
 * Also installs an optional hook on `miui.notification.common.util.SystemUtils.isAONFeaturedDevice()`
 * so Global / EEA / xiaomi.eu ROMs (`miui.os.Build.IS_INTERNATIONAL_BUILD == true`) display the
 * native toggle as well, without altering CN ROM or `support_owner_faces_aon` behavior.
 *
 * Leaving `support_owner_faces_aon` untouched ensures toggling the switch writes directly to
 * `Settings.Global.heads_up_hide_sensitive_feature` without invoking hardware-AON enrollment UI.
 */
object NotificationCenterHooks : ScopeHookHandler {
    private const val SYSTEM_UTILS_CLASS = "miui.notification.common.util.SystemUtils"

    override val scope: TargetScope = TargetScope.NOTIFICATION_CENTER

    override fun install(
        module: XposedModule,
        classLoader: ClassLoader,
        registry: HookRegistry,
    ): HookReport {
        val failed = mutableListOf<String>()
        val ok = FeatureFlagHooks.installFeatureParserHook(
            classLoader = classLoader,
            registry = registry,
            scopeTag = "NotificationCenter",
            allowWhenHeadsUpOff = true,
        )
        if (!ok) {
            failed += "NotificationCenter:FeatureParser.getBoolean"
        } else {
            ModuleLog.i("[NotificationCenter] Native notification anti-peep switch unlocked")
        }

        // Optional hook for Global / EEA / xiaomi.eu builds where SystemUtils.isAONFeaturedDevice()
        // short-circuits to false when miui.os.Build.IS_INTERNATIONAL_BUILD is true.
        val sysUtilsClass = registry.findClass(SYSTEM_UTILS_CLASS, classLoader)
        val isAonFeaturedMethod = registry.findMethod(sysUtilsClass, "isAONFeaturedDevice")
        if (isAonFeaturedMethod != null) {
            val intlUnlocked = registry.hookProtected(
                isAonFeaturedMethod,
                "NotificationCenter:SystemUtils.isAONFeaturedDevice",
                XposedInterface.Hooker { chain ->
                    val cfg = RemoteConfigClient.currentFresh()
                    if (FeatureFlagHooks.shouldOverrideFeatureFlag(
                            FeatureFlagHooks.FEATURE_MULTIPLE_FACES_AON,
                            cfg,
                            allowWhenHeadsUpOff = true,
                        )
                    ) {
                        return@Hooker true
                    }
                    chain.proceed()
                },
            )
            ModuleLog.d("[NotificationCenter] SystemUtils.isAONFeaturedDevice hook=$intlUnlocked")
        }

        return HookReport(
            scope = scope,
            attempted = 1,
            succeeded = if (ok) 1 else 0,
            failedIds = failed,
        )
    }
}
