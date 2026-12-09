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
            backendMode = DetectionBackendMode.FORCE_2D_FACE,
            headsUpEnabled = false,
            headsCallEnabled = true,
            lockscreenRevealEnabled = true,
            lockscreenRevealMode = LockscreenRevealMode.CONTINUOUS_GUARD,
            lockscreenRevealOtp = true,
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
        assertEquals(DetectionBackendMode.FORCE_2D_FACE, restored.backendMode)
        assertEquals(false, restored.headsUpEnabled)
        assertEquals(true, restored.headsCallEnabled)
        assertEquals(true, restored.lockscreenRevealEnabled)
        assertEquals(LockscreenRevealMode.CONTINUOUS_GUARD, restored.lockscreenRevealMode)
        assertEquals(true, restored.lockscreenRevealOtp)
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
    fun backendModeDefaultsToForce2dFaceWhilePreservingAllWireValues() {
        val emptyPrefs = InMemorySharedPreferences()
        assertEquals(DetectionBackendMode.FORCE_2D_FACE, ConfigSnapshot().backendMode)
        assertEquals(DetectionBackendMode.FORCE_2D_FACE, AntiPeepConfig.from(emptyPrefs).backendMode)
        assertEquals(DetectionBackendMode.FORCE_2D_FACE, AntiPeepConfig.from(null).backendMode)
        assertEquals(DetectionBackendMode.FORCE_2D_FACE, DetectionBackendMode.fromWire(null))
        assertEquals(DetectionBackendMode.FORCE_2D_FACE, DetectionBackendMode.fromWire("unknown"))

        // Existing saved wire values remain fully compatible across upgrades
        assertEquals(DetectionBackendMode.AUTO, DetectionBackendMode.fromWire("auto"))
        assertEquals(DetectionBackendMode.FORCE_2D_FACE, DetectionBackendMode.fromWire("force_2d"))
        assertEquals(DetectionBackendMode.NATIVE_AON_ONLY, DetectionBackendMode.fromWire("native_only"))

        emptyPrefs.edit().putString(AntiPeepConfig.KEY_BACKEND_MODE, "auto").apply()
        assertEquals(DetectionBackendMode.AUTO, AntiPeepConfig.from(emptyPrefs).backendMode)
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
