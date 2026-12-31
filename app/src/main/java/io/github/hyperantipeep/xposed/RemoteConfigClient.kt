package io.github.hyperantipeep.xposed

import android.content.SharedPreferences
import android.os.SystemClock
import io.github.hyperantipeep.config.AntiPeepConfig
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Cross-process RemotePreferences reader for hooked scopes.
 *
 * Combines push change notifications with transparent on-read refresh so toggles, tuning sliders,
 * and per-app allow/deny lists propagate instantaneously without requiring a soft reboot.
 */
object RemoteConfigClient {
    private const val HOT_READ_REFRESH_INTERVAL_MS = 250L
    private const val REBIND_RETRY_INTERVAL_MS = 2_000L

    private val defaultClock: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
    }

    @Volatile
    private var cachedSnapshot: ConfigSnapshot = ConfigSnapshot()

    @Volatile
    private var lastSyncAtMs: Long = 0L

    @Volatile
    private var lastBindAttemptAtMs: Long = Long.MIN_VALUE

    @Volatile
    private var bindingInProgress: Boolean = false

    @Volatile
    var bound: Boolean = false
        private set

    @Volatile
    private var xposedRef: XposedInterface? = null

    @Volatile
    private var prefsRef: SharedPreferences? = null

    @Volatile
    private var prefsProvider: (() -> SharedPreferences?)? = null

    @Volatile
    private var clockMs: () -> Long = defaultClock

    private val listeners = CopyOnWriteArraySet<(ConfigSnapshot) -> Unit>()

    private val changeListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        val updated = refreshFromPrefs(prefs, forceNotify = true)
        ModuleLog.d(
            "RemotePreferences listener: key=$key master=${updated.masterEnabled} " +
                "filter=${updated.appFilterMode.wireValue}(${updated.filteredPackages.size})"
        )
    }

    /**
     * Returns the latest config snapshot (auto-refreshing from RemotePreferences at most once
     * every [HOT_READ_REFRESH_INTERVAL_MS] for high-frequency hooks).
     */
    val current: ConfigSnapshot
        get() {
            val now = runCatching { clockMs() }.getOrDefault(0L)
            if (now <= 0L || now - lastSyncAtMs >= HOT_READ_REFRESH_INTERVAL_MS) {
                return currentFresh()
            }
            return cachedSnapshot
        }

    /**
     * Immediately reads the latest live state from RemotePreferences with zero throttling.
     */
    fun currentFresh(): ConfigSnapshot {
        val prefs = resolvePrefs() ?: return cachedSnapshot
        return refreshFromPrefs(prefs, forceNotify = false)
    }

    fun addListener(listener: (ConfigSnapshot) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (ConfigSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun bind(xposed: XposedInterface): Boolean {
        xposedRef = xposed
        prefsProvider = { xposed.getRemotePreferences(AntiPeepConfig.PREFS_GROUP) }
        return bindInternal(forceRetry = true)
    }

    fun rebindIfNeeded(xposed: XposedInterface? = null): Boolean {
        if (xposed != null) {
            xposedRef = xposed
            prefsProvider = { xposed.getRemotePreferences(AntiPeepConfig.PREFS_GROUP) }
        }
        val existing = prefsRef
        if (existing != null) {
            refreshFromPrefs(existing, forceNotify = false)
            return true
        }
        return bindInternal(forceRetry = true)
    }

    fun diagnosticSummary(): String {
        val snap = cachedSnapshot
        return "bound=$bound mode=${snap.appFilterMode.wireValue} " +
            "listSize=${snap.filteredPackages.size} master=${snap.masterEnabled} " +
            "headsUp=${snap.headsUpEnabled} headsCall=${snap.headsCallEnabled} " +
            "lockscreen=${snap.lockscreenRevealEnabled} lockscreenOtp=${snap.lockscreenRevealOtp} " +
            "lockscreenTimeout=${snap.lockscreenAuthTimeoutMs}ms " +
            "lowLightFill=${snap.lowLightFillMode.wireValue}(${snap.lowLightFillMaxBrightness}%," +
            "halo=${snap.lowLightHaloEnabled}:${snap.lowLightHaloWidthDp}dp)"
    }

    internal fun bindProviderForTest(provider: () -> SharedPreferences?): Boolean {
        prefsProvider = provider
        return bindInternal(forceRetry = true)
    }

    internal fun setClockForTest(clock: () -> Long) {
        clockMs = clock
    }

    internal fun resetForTest() {
        cachedSnapshot = ConfigSnapshot()
        lastSyncAtMs = 0L
        lastBindAttemptAtMs = Long.MIN_VALUE
        bindingInProgress = false
        bound = false
        xposedRef = null
        prefsRef = null
        prefsProvider = null
        clockMs = defaultClock
        listeners.clear()
    }

    private fun resolvePrefs(): SharedPreferences? {
        prefsRef?.let { return it }
        if (bindingInProgress || prefsProvider == null) return null
        val now = runCatching { clockMs() }.getOrDefault(0L)
        val canRetry = lastBindAttemptAtMs == Long.MIN_VALUE ||
            now <= 0L ||
            now - lastBindAttemptAtMs >= REBIND_RETRY_INTERVAL_MS
        if (!canRetry) return null
        bindInternal(forceRetry = false)
        return prefsRef
    }

    private fun bindInternal(forceRetry: Boolean): Boolean {
        val existing = prefsRef
        if (existing != null) {
            refreshFromPrefs(existing, forceNotify = false)
            return bound
        }
        if (bindingInProgress) return false
        val provider = prefsProvider ?: return false
        val now = runCatching { clockMs() }.getOrDefault(0L)
        if (!forceRetry &&
            lastBindAttemptAtMs != Long.MIN_VALUE &&
            now > 0L &&
            now - lastBindAttemptAtMs < REBIND_RETRY_INTERVAL_MS
        ) {
            return false
        }

        bindingInProgress = true
        lastBindAttemptAtMs = now
        return try {
            val prefs = runCatching {
                provider.invoke()
            }.onFailure { tr ->
                ModuleLog.w("getRemotePreferences failed, keeping fallback snapshot", tr)
            }.getOrNull()

            if (prefs == null) {
                bound = false
                return false
            }

            prefsRef = prefs
            bound = true
            refreshFromPrefs(prefs, forceNotify = false)
            runCatching { prefs.registerOnSharedPreferenceChangeListener(changeListener) }
            true
        } finally {
            bindingInProgress = false
        }
    }

    private fun refreshFromPrefs(prefs: SharedPreferences, forceNotify: Boolean): ConfigSnapshot {
        val previous = cachedSnapshot
        val updated = runCatching {
            AntiPeepConfig.from(prefs)
        }.onFailure { tr ->
            ModuleLog.w("Failed to read RemotePreferences, preserving previous snapshot", tr)
        }.getOrNull() ?: return previous

        cachedSnapshot = updated
        lastSyncAtMs = runCatching { clockMs() }.getOrDefault(0L)
        if (forceNotify || updated != previous) {
            for (listener in listeners) {
                runCatching { listener(updated) }
            }
        }
        return updated
    }
}
