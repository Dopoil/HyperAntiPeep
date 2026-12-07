package io.github.hyperantipeep.xposed

import android.content.SharedPreferences
import io.github.hyperantipeep.config.AntiPeepConfig
import io.github.hyperantipeep.config.AppFilterMode
import io.github.hyperantipeep.config.DetectionBackendMode
import io.github.hyperantipeep.config.LockscreenRevealMode
import io.github.hyperantipeep.config.MultiFaceStrategy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RemoteConfigClientTest {

    private class FakeSharedPreferences : SharedPreferences {
        val map = linkedMapOf<String, Any?>()
        val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
        var throwOnKey: String? = null

        fun putAndNotify(key: String, value: Any?) {
            map[key] = value
            listeners.toList().forEach { it.onSharedPreferenceChanged(this, key) }
        }

        override fun getAll(): MutableMap<String, *> = map.toMutableMap()

        override fun getString(key: String?, defValue: String?): String? {
            if (key == throwOnKey) throw ClassCastException("bad type for $key")
            return (map[key] as? String) ?: defValue
        }

        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues

        override fun getInt(key: String?, defValue: Int): Int {
            if (key == throwOnKey) throw ClassCastException("bad type for $key")
            return (map[key] as? Int) ?: defValue
        }

        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean {
            if (key == throwOnKey) throw ClassCastException("bad type for $key")
            return (map[key] as? Boolean) ?: defValue
        }

        override fun contains(key: String?): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = throw UnsupportedOperationException()

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.remove(listener)
        }
    }

    @Before
    fun setUp() {
        RemoteConfigClient.resetForTest()
    }

    @After
    fun tearDown() {
        RemoteConfigClient.resetForTest()
    }

    @Test
    fun csvEncodeParseAndAppFilterRulesWorkCorrectly() {
        val csv = AntiPeepConfig.encodePackageListCsv(
            listOf(" com.tencent.mm ", "com.eg.android.AlipayGphone", "", "com.tencent.mm")
        )
        assertEquals("com.eg.android.AlipayGphone\ncom.tencent.mm", csv)
        assertEquals(
            setOf("com.eg.android.AlipayGphone", "com.tencent.mm"),
            AntiPeepConfig.parsePackageListCsv("com.tencent.mm, com.eg.android.AlipayGphone\n "),
        )

        val prefs = FakeSharedPreferences().apply {
            map[AntiPeepConfig.KEY_MASTER_ENABLED] = true
            map[AntiPeepConfig.KEY_HEADS_UP_ENABLED] = true
            map[AntiPeepConfig.KEY_LOCKSCREEN_REVEAL_ENABLED] = true
            map[AntiPeepConfig.KEY_LOCKSCREEN_REVEAL_MODE] = LockscreenRevealMode.CONTINUOUS_GUARD.wireValue
            map[AntiPeepConfig.KEY_BACKEND_MODE] = DetectionBackendMode.FORCE_2D_FACE.wireValue
            map[AntiPeepConfig.KEY_MULTI_FACE_STRATEGY] = MultiFaceStrategy.FAST_OPTIMISTIC.wireValue
            map[AntiPeepConfig.KEY_APP_FILTER_MODE] = AppFilterMode.ONLY_SELECTED.wireValue
            map[AntiPeepConfig.KEY_FILTERED_PACKAGES_CSV] = csv
            // Intentionally out-of-range values should clamp safely
            map[AntiPeepConfig.KEY_RECHECK_INTERVAL_MS] = 50
            map[AntiPeepConfig.KEY_BACKOFF_MAX_MS] = 100
        }

        val snap = AntiPeepConfig.from(prefs)
        assertEquals(DetectionBackendMode.FORCE_2D_FACE, snap.backendMode)
        assertEquals(LockscreenRevealMode.CONTINUOUS_GUARD, snap.lockscreenRevealMode)
        assertEquals(MultiFaceStrategy.FAST_OPTIMISTIC, snap.multiFaceStrategy)
        assertEquals(AntiPeepConfig.RECHECK_RANGE.first, snap.recheckIntervalMs)
        assertEquals(AntiPeepConfig.BACKOFF_MAX_RANGE.first, snap.backoffMaxMs)

        assertTrue(snap.shouldProtectHeadsUpPackage("com.tencent.mm"))
        assertFalse(snap.shouldProtectHeadsUpPackage("com.android.settings"))
        assertTrue(snap.shouldProtectLockscreenPackage("com.eg.android.AlipayGphone"))
        assertFalse(snap.shouldProtectLockscreenPackage(null))
    }

    @Test
    fun perKeyFaultIsolationAndHotReadThrottling() {
        var clock = 1_000L
        val prefs = FakeSharedPreferences().apply {
            map[AntiPeepConfig.KEY_MASTER_ENABLED] = true
            map[AntiPeepConfig.KEY_HEADS_UP_ENABLED] = true
            throwOnKey = AntiPeepConfig.KEY_HIDE_GRACE_MS
        }
        RemoteConfigClient.setClockForTest { clock }
        assertTrue(RemoteConfigClient.bindProviderForTest { prefs })
        assertTrue(RemoteConfigClient.bound)

        val initial = RemoteConfigClient.current
        assertTrue(initial.masterEnabled)
        assertEquals(AntiPeepConfig.DEFAULT_HIDE_GRACE_MS, initial.hideGraceMs)

        // Mutate without notification: throttled inside 250ms window, visible immediately via currentFresh()
        prefs.map[AntiPeepConfig.KEY_HEADS_UP_ENABLED] = false
        clock += 100L
        assertTrue(RemoteConfigClient.current.headsUpEnabled)
        assertFalse(RemoteConfigClient.currentFresh().headsUpEnabled)

        // Push notification delivers listener callback
        val observed = mutableListOf<Boolean>()
        RemoteConfigClient.addListener { observed.add(it.multiFaceEnabled) }
        prefs.putAndNotify(AntiPeepConfig.KEY_MULTI_FACE_ENABLED, true)
        assertEquals(listOf(true), observed)
    }
}
