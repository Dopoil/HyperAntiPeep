package io.github.hyperantipeep.config

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AntiPeepConfigTest {

    @Test
    fun writeToAndFromRoundTripPreservesAllFieldsAndClampsBounds() {
        val prefs = InMemorySharedPreferences()
        val input = ConfigSnapshot(
            masterEnabled = false,
            headsUpEnabled = false,
            headsCallEnabled = true,
            lockscreenRevealEnabled = true,
            lockscreenRevealMode = LockscreenRevealMode.CONTINUOUS_GUARD,
            lockscreenRevealOtp = true,
            lockscreenAuthTimeoutMs = 8_000,
            lowLightFillMode = LowLightFillMode.LOCKSCREEN_AND_HEADS_UP,
            lowLightFillMaxBrightness = 67,
            lowLightHaloEnabled = false,
            lowLightHaloWidthDp = 36,
            recheckIntervalMs = 1500,
            backoffMaxMs = 900, // deliberately smaller than recheck -> must clamp to >= 1500
            hideGraceMs = 2400,
            initialTimeoutMs = 4200,
            appFilterMode = AppFilterMode.ONLY_SELECTED,
            filteredPackages = setOf("com.tencent.mm", "com.eg.android.AlipayGphone"),
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.FAST_OPTIMISTIC,
            debugLog = true,
        )

        AntiPeepConfig.writeTo(prefs.edit(), input).apply()
        val restored = AntiPeepConfig.from(prefs)

        assertEquals(false, restored.masterEnabled)
        assertEquals(false, restored.headsUpEnabled)
        assertEquals(true, restored.headsCallEnabled)
        assertEquals(true, restored.lockscreenRevealEnabled)
        assertEquals(LockscreenRevealMode.CONTINUOUS_GUARD, restored.lockscreenRevealMode)
        assertEquals(true, restored.lockscreenRevealOtp)
        assertEquals(8_000, restored.lockscreenAuthTimeoutMs)
        assertEquals(LowLightFillMode.LOCKSCREEN_AND_HEADS_UP, restored.lowLightFillMode)
        assertEquals(67, restored.lowLightFillMaxBrightness)
        assertEquals(false, restored.lowLightHaloEnabled)
        assertEquals(36, restored.lowLightHaloWidthDp)
        assertEquals(1500, restored.recheckIntervalMs)
        assertEquals(1500, restored.backoffMaxMs)
        assertEquals(2400, restored.hideGraceMs)
        assertEquals(4200, restored.initialTimeoutMs)
        assertEquals(AppFilterMode.ONLY_SELECTED, restored.appFilterMode)
        assertEquals(setOf("com.tencent.mm", "com.eg.android.AlipayGphone"), restored.filteredPackages)
        assertEquals(true, restored.multiFaceEnabled)
        assertEquals(MultiFaceStrategy.FAST_OPTIMISTIC, restored.multiFaceStrategy)
        assertEquals(true, restored.debugLog)
    }

    @Test
    fun tuningPresetsMatchAndDetectCustomDeviations() {
        for (preset in TuningPreset.entries) {
            val snap = ConfigSnapshot().withPreset(preset)
            assertEquals(preset, snap.matchingPreset())
        }
        val custom = ConfigSnapshot().copy(recheckIntervalMs = 750)
        assertNull(custom.matchingPreset())
    }

    @Test
    fun targetScopeMatchesBothSystemAndAndroidAliases() {
        assertEquals("system", TargetScope.SYSTEM.scopeKey)
        assertEquals("android", TargetScope.SYSTEM.packageName)
        assertTrue(TargetScope.SYSTEM.matches("system"))
        assertTrue(TargetScope.SYSTEM.matches("android"))
        assertFalse(TargetScope.SYSTEM.matches("com.android.systemui"))
        assertTrue(TargetScope.INCALL_UI.matches("com.android.incallui"))
    }

    @Test
    fun legacyBackendModeKeyInPrefsIsGracefullyIgnoredOnUpgrade() {
        val prefs = InMemorySharedPreferences()
        prefs.edit()
            .putString("backend_mode", "native_only")
            .putBoolean(AntiPeepConfig.KEY_MASTER_ENABLED, true)
            .putBoolean(AntiPeepConfig.KEY_HEADS_UP_ENABLED, true)
            .apply()

        val restored = AntiPeepConfig.from(prefs)
        assertTrue(restored.masterEnabled)
        assertTrue(restored.headsUpEnabled)
        assertTrue(restored.headsCallEnabled)
        assertEquals(AntiPeepConfig.DEFAULT_MULTI_FACE_ENABLED, restored.multiFaceEnabled)
    }

    @Test
    fun lockscreenAuthTimeoutDefaultsTo5sAndClampsOutOfRangeValues() {
        val emptyPrefs = InMemorySharedPreferences()
        assertEquals(5_000, ConfigSnapshot().lockscreenAuthTimeoutMs)
        assertEquals(5_000, AntiPeepConfig.from(emptyPrefs).lockscreenAuthTimeoutMs)

        // Too low clamps to 3_000
        AntiPeepConfig.writeTo(emptyPrefs.edit(), ConfigSnapshot(lockscreenAuthTimeoutMs = 500)).apply()
        assertEquals(3_000, AntiPeepConfig.from(emptyPrefs).lockscreenAuthTimeoutMs)

        // Too high clamps to 15_000
        AntiPeepConfig.writeTo(emptyPrefs.edit(), ConfigSnapshot(lockscreenAuthTimeoutMs = 60_000)).apply()
        assertEquals(15_000, AntiPeepConfig.from(emptyPrefs).lockscreenAuthTimeoutMs)

        // Valid presets round-trip verbatim
        for (presetMs in listOf(5_000, 8_000, 10_000)) {
            AntiPeepConfig.writeTo(emptyPrefs.edit(), ConfigSnapshot(lockscreenAuthTimeoutMs = presetMs)).apply()
            assertEquals(presetMs, AntiPeepConfig.from(emptyPrefs).lockscreenAuthTimeoutMs)
        }
    }

    @Test
    fun lowLightFillSettingsDefaultSafelyAndClampBrightnessAndHaloRanges() {
        val prefs = InMemorySharedPreferences()
        val defaults = AntiPeepConfig.from(prefs)
        assertEquals(LowLightFillMode.LOCKSCREEN_ONLY, defaults.lowLightFillMode)
        assertEquals(40, defaults.lowLightFillMaxBrightness)
        assertEquals(AntiPeepConfig.DEFAULT_LOW_LIGHT_FILL_MAX_BRIGHTNESS, defaults.lowLightFillMaxBrightness)
        assertEquals(65, AntiPeepConfig.LOW_LIGHT_FILL_HIGH_BRIGHTNESS_WARNING_THRESHOLD)
        assertTrue(defaults.lowLightHaloEnabled)
        assertEquals(24, defaults.lowLightHaloWidthDp)

        AntiPeepConfig.writeTo(
            prefs.edit(),
            ConfigSnapshot(
                lowLightFillMode = LowLightFillMode.OFF,
                lowLightFillMaxBrightness = 5,
                lowLightHaloEnabled = false,
                lowLightHaloWidthDp = 2,
            ),
        ).apply()
        val lowClamped = AntiPeepConfig.from(prefs)
        assertEquals(LowLightFillMode.OFF, lowClamped.lowLightFillMode)
        assertEquals(20, lowClamped.lowLightFillMaxBrightness)
        assertFalse(lowClamped.lowLightHaloEnabled)
        assertEquals(10, lowClamped.lowLightHaloWidthDp)

        AntiPeepConfig.writeTo(
            prefs.edit(),
            ConfigSnapshot(
                lowLightFillMode = LowLightFillMode.LOCKSCREEN_AND_HEADS_UP,
                lowLightFillMaxBrightness = 120,
                lowLightHaloEnabled = true,
                lowLightHaloWidthDp = 99,
            ),
        ).apply()
        val highClamped = AntiPeepConfig.from(prefs)
        assertEquals(LowLightFillMode.LOCKSCREEN_AND_HEADS_UP, highClamped.lowLightFillMode)
        assertEquals(100, highClamped.lowLightFillMaxBrightness)
        assertTrue(highClamped.lowLightHaloEnabled)
        assertEquals(50, highClamped.lowLightHaloWidthDp)
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            (map[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? MutableSet<String>) ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (map[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearFlag = false

            override fun putString(key: String?, value: String?) = apply {
                if (key != null) pending[key] = value
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toMutableSet()
            }

            override fun putInt(key: String?, value: Int) = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long) = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float) = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean) = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?) = apply {
                if (key != null) pending[key] = null
            }

            override fun clear() = apply { clearFlag = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearFlag) map.clear()
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }
}
