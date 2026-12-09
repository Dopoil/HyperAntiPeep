package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.DetectionBackendMode
import io.github.hyperantipeep.xposed.HookRegistry
import io.github.hyperantipeep.xposed.ModuleLog
import io.github.hyperantipeep.xposed.RemoteConfigClient
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * Unlocks HyperOS's built-in multi-face AON feature gate (`support_multiple_faces_aon`)
 * inside `com.android.systemui` and `com.miui.notification` so the native notification
 * anti-peep pipeline and Settings switch become active on devices using our 2D face engine.
 */
object FeatureFlagHooks {
    const val FEATURE_MULTIPLE_FACES_AON = "support_multiple_faces_aon"
    private const val FEATURE_PARSER_CLASS = "miui.util.FeatureParser"
    private const val MIUI_CONFIGS_CLASS = "com.miui.utils.configs.MiuiConfigs"
    private const val MIUI_CONFIGS_FIELD = "SUPPORT_MULTIPLE_FACES_AON"

    internal fun shouldOverrideFeatureFlag(
        featureKey: String?,
        config: ConfigSnapshot,
        allowWhenHeadsUpOff: Boolean,
    ): Boolean {
        if (featureKey != FEATURE_MULTIPLE_FACES_AON) return false
        if (!config.masterEnabled) return false
        if (config.backendMode == DetectionBackendMode.NATIVE_AON_ONLY) return false
        return allowWhenHeadsUpOff || config.headsUpEnabled
    }

    fun installFeatureParserHook(
        classLoader: ClassLoader,
        registry: HookRegistry,
        scopeTag: String,
        allowWhenHeadsUpOff: Boolean,
    ): Boolean {
        val parserClass = registry.findClass(FEATURE_PARSER_CLASS, classLoader)
        if (parserClass == null) {
            ModuleLog.w("[$scopeTag] $FEATURE_PARSER_CLASS not found")
            return false
        }
        val getBooleanMethods = registry.findAllMethodsByName(parserClass, "getBoolean")
            .filter { m ->
                m.returnType == Boolean::class.javaPrimitiveType &&
                    m.parameterCount in 1..2 &&
                    m.parameterTypes[0] == String::class.java
            }
        if (getBooleanMethods.isEmpty()) {
            ModuleLog.w("[$scopeTag] $FEATURE_PARSER_CLASS.getBoolean not found")
            return false
        }
        var anyHooked = false
        for (method in getBooleanMethods) {
            val ok = registry.hookProtected(
                method,
                "$scopeTag:FeatureParser.getBoolean/${method.parameterCount}",
                XposedInterface.Hooker { chain ->
                    val key = chain.getArg(0) as? String
                    val cfg = RemoteConfigClient.current
                    if (shouldOverrideFeatureFlag(key, cfg, allowWhenHeadsUpOff)) {
                        return@Hooker true
                    }
                    chain.proceed()
                },
            )
            if (ok) anyHooked = true
        }
        return anyHooked
    }

    /**
     * Updates the static `MiuiConfigs.SUPPORT_MULTIPLE_FACES_AON` field directly in case
     * `MiuiConfigs.<clinit>` already executed before `onPackageReady`.
     */
    fun syncMiuiConfigsFlag(
        classLoader: ClassLoader,
        registry: HookRegistry,
        enabled: Boolean,
    ): Boolean {
        val configsClass = registry.findClass(MIUI_CONFIGS_CLASS, classLoader) ?: return false
        val field = registry.findField(configsClass, MIUI_CONFIGS_FIELD) ?: return false
        return syncBooleanField(field, enabled)
    }

    internal fun syncBooleanField(field: Field, enabled: Boolean): Boolean {
        field.isAccessible = true
        val current = runCatching { field.getBoolean(null) }.getOrNull()
        if (current == enabled) {
            return true
        }
        val directResult = runCatching {
            field.setBoolean(null, enabled)
            true
        }
        if (directResult.isSuccess) return true

        val failure = directResult.exceptionOrNull()
        if (failure is IllegalAccessException && Modifier.isFinal(field.modifiers)) {
            val unfinalized = runCatching {
                val accessFlagsField = Field::class.java.getDeclaredField("accessFlags").apply {
                    isAccessible = true
                }
                accessFlagsField.setInt(field, field.modifiers and Modifier.FINAL.inv())
                field.setBoolean(null, enabled)
                true
            }.getOrDefault(false)
            if (unfinalized) return true
            ModuleLog.d(
                "[SystemUI] ${field.declaringClass.simpleName}.${field.name} is immutable static final " +
                    "(${failure.message}); relying on FeatureParser hook"
            )
            return false
        }

        ModuleLog.w("[SystemUI] Failed to update ${field.declaringClass.name}.${field.name}", failure)
        return false
    }
}
