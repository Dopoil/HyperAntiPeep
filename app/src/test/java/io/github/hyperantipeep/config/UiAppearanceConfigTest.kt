package io.github.hyperantipeep.config

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiAppearanceConfigTest {

    @Test
    fun appearanceRoundTripsAndHandlesUnknownWireValuesGracefully() {
        val prefs = InMemorySharedPreferences()

        // Defaults on empty/null prefs
        val empty = UiAppearancePrefs.from(prefs)
        assertEquals(ThemeMode.SYSTEM, empty.themeMode)
        assertTrue(empty.pureBlackDark)
        assertEquals(AccentColorOption.HYPER_BLUE, empty.accentColor)
        assertEquals(BottomBarStyle.LIQUID_GLASS, empty.bottomBarStyle)
        assertTrue(empty.enableTopBarBlur)
        assertTrue(empty.enableSquircle)
        assertEquals(empty, UiAppearancePrefs.from(null))

        // Full custom round-trip
        val custom = UiAppearanceSnapshot(
            themeMode = ThemeMode.DARK,
            pureBlackDark = false,
            accentColor = AccentColorOption.VIOLET,
            bottomBarStyle = BottomBarStyle.FROSTED_GLASS,
            enableTopBarBlur = false,
            enableSquircle = false,
        )
        UiAppearancePrefs.writeTo(prefs.edit(), custom).apply()
        assertEquals(custom, UiAppearancePrefs.from(prefs))

        // Unknown wire strings safely fall back to defaults
        prefs.edit()
            .putString(UiAppearancePrefs.KEY_THEME_MODE, "future_mode")
            .putString(UiAppearancePrefs.KEY_ACCENT_COLOR, "future_color")
            .putString(UiAppearancePrefs.KEY_BOTTOM_BAR_STYLE, "future_bar")
            .apply()
        val fallback = UiAppearancePrefs.from(prefs)
        assertEquals(ThemeMode.SYSTEM, fallback.themeMode)
        assertEquals(AccentColorOption.HYPER_BLUE, fallback.accentColor)
        assertEquals(BottomBarStyle.LIQUID_GLASS, fallback.bottomBarStyle)
        assertFalse(fallback.pureBlackDark)
    }

    @Test
    fun accentMonetEngineFlagDistinguishesHyperBlueFromDynamicOptions() {
        assertFalse(AccentColorOption.HYPER_BLUE.usesMonetEngine)
        assertTrue(AccentColorOption.MONET_SYSTEM.usesMonetEngine)
        assertTrue(AccentColorOption.VIOLET.usesMonetEngine)
        assertEquals(null, AccentColorOption.MONET_SYSTEM.seedColorArgb)
        assertEquals(0xFF7C4DFFL, AccentColorOption.VIOLET.seedColorArgb)
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearFlag = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toMutableSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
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
