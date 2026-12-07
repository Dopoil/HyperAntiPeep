package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.config.TargetScope
import io.github.hyperantipeep.xposed.HookRegistry
import io.github.hyperantipeep.xposed.HookReport
import io.github.hyperantipeep.xposed.ModuleLog
import io.github.libxposed.api.XposedModule

/**
 * Unlocks HyperOS's native "通知防偷窥" (`notification_aon_sensitive`) toggle inside
 * `com.miui.notification` (`NotificationDisplaySetting`) by overriding
 * `miui.util.FeatureParser.getBoolean("support_multiple_faces_aon", false)`.
 *
 * Leaving `support_owner_faces_aon` untouched ensures toggling the switch writes directly to
 * `Settings.Global.heads_up_hide_sensitive_feature` without invoking hardware-AON enrollment UI.
 */
object NotificationCenterHooks : ScopeHookHandler {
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
        return HookReport(
            scope = scope,
            attempted = 1,
            succeeded = if (ok) 1 else 0,
            failedIds = failed,
        )
    }
}
