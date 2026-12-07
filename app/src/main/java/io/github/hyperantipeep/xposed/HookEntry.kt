package io.github.hyperantipeep.xposed

import io.github.hyperantipeep.BuildConfig
import io.github.hyperantipeep.config.TargetScope
import io.github.hyperantipeep.xposed.hooks.InCallUiHooks
import io.github.hyperantipeep.xposed.hooks.NotificationCenterHooks
import io.github.hyperantipeep.xposed.hooks.ScopeHookHandler
import io.github.hyperantipeep.xposed.hooks.SystemServerHooks
import io.github.hyperantipeep.xposed.hooks.SystemUiHooks
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

class HookEntry : XposedModule() {

    @Volatile
    private var processName: String = ""

    private val scopeHandlers: Map<TargetScope, ScopeHookHandler> = mapOf(
        TargetScope.SYSTEM_UI to SystemUiHooks,
        TargetScope.NOTIFICATION_CENTER to NotificationCenterHooks,
        TargetScope.INCALL_UI to InCallUiHooks,
    )

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        processName = param.processName
        ModuleLog.attach(this)
        val remoteBound = RemoteConfigClient.bind(this)
        ModuleLog.i(
            "Loaded v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
                "in process=${param.processName} isSystemServer=${param.isSystemServer} " +
                "remotePrefs=$remoteBound master=${RemoteConfigClient.current.masterEnabled}"
        )
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        // Always install the lightweight system_server relay regardless of current masterEnabled
        // so re-enabling the module live never requires a full reboot.
        val report = SystemServerHooks.install(this, param.classLoader, HookRegistry(this))
        if (report.failedIds.isEmpty()) {
            ModuleLog.i("Installed ${report.summary}")
        } else {
            ModuleLog.w("Installed ${report.summary}")
        }
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (!RemoteConfigClient.bound) {
            RemoteConfigClient.rebindIfNeeded(this)
        }
        val scope = TargetScope.fromPackageName(param.packageName) ?: return
        val handler = scopeHandlers[scope] ?: return
        val report = handler.install(this, param.classLoader, HookRegistry(this))
        if (report.failedIds.isEmpty()) {
            ModuleLog.i("Installed ${report.summary}")
        } else {
            ModuleLog.w("Installed ${report.summary}")
        }
    }
}
