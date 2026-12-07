package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.config.TargetScope
import io.github.hyperantipeep.xposed.HookRegistry
import io.github.hyperantipeep.xposed.HookReport
import io.github.libxposed.api.XposedModule

interface ScopeHookHandler {
    val scope: TargetScope

    fun install(
        module: XposedModule,
        classLoader: ClassLoader,
        registry: HookRegistry,
    ): HookReport
}
