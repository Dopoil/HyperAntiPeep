package io.github.hyperantipeep.service

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import io.github.hyperantipeep.config.AntiPeepConfig
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.TargetScope
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import java.util.concurrent.atomic.AtomicBoolean

data class RunningTargetInfo(
    val processName: String,
    val pid: Int,
    val state: String,
    val loadedVersionCode: Long,
)

data class XposedServiceState(
    val connected: Boolean = false,
    val frameworkName: String = "",
    val frameworkVersion: String = "",
    val frameworkVersionCode: Long = 0L,
    val apiVersion: Int = 0,
    val activeScopes: Set<TargetScope> = emptySet(),
    val rawScopes: List<String> = emptyList(),
    val runningTargets: List<RunningTargetInfo> = emptyList(),
    val remotePrefsBound: Boolean = false,
    val isRequestingScope: Boolean = false,
    val lastScopeMessage: String? = null,
) {
    val activeScopeCount: Int get() = activeScopes.size
    val totalScopeCount: Int get() = TargetScope.entries.size
    val missingRequiredScopes: List<TargetScope>
        get() = TargetScope.entries.filter { it.required && it !in activeScopes }
    val missingAllScopes: List<TargetScope>
        get() = TargetScope.entries.filter { it !in activeScopes }
}

/**
 * Manages the libxposed API 102 [XposedService] lifecycle, remote preferences persistence,
 * active scope inspection, and one-tap scope request workflow.
 */
object XposedServiceManager {
    private const val TAG = "HyperAntiPeepUI"
    private const val LOCAL_FALLBACK_PREFS = "hyper_antipeep_local_cache"

    private val initialized = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var serviceRef: XposedService? = null

    @Volatile
    private var remotePrefsRef: SharedPreferences? = null

    private val _serviceState = MutableStateFlow(XposedServiceState())
    val serviceState: StateFlow<XposedServiceState> = _serviceState.asStateFlow()

    private val _configState = MutableStateFlow(ConfigSnapshot())
    val configState: StateFlow<ConfigSnapshot> = _configState.asStateFlow()

    private val serviceListener = object : XposedServiceHelper.OnServiceListener {
        override fun onServiceBind(service: XposedService) {
            serviceRef = service
            val remotePrefs = runCatching {
                service.getRemotePreferences(AntiPeepConfig.PREFS_GROUP)
            }.onFailure { tr ->
                Log.w(TAG, "getRemotePreferences failed", tr)
            }.getOrNull()
            remotePrefsRef = remotePrefs

            if (remotePrefs != null) {
                val snapshot = AntiPeepConfig.from(remotePrefs)
                _configState.value = snapshot
                mirrorToLocalPrefs(snapshot)
            }

            publishServiceSnapshot(service, remotePrefsBound = remotePrefs != null)
        }

        override fun onServiceDied(service: XposedService) {
            if (serviceRef === service) {
                serviceRef = null
                remotePrefsRef = null
            }
            _serviceState.update {
                it.copy(
                    connected = false,
                    remotePrefsBound = false,
                    isRequestingScope = false,
                )
            }
        }
    }

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (initialized.compareAndSet(false, true)) {
            val localPrefs = app.getSharedPreferences(LOCAL_FALLBACK_PREFS, Context.MODE_PRIVATE)
            _configState.value = AntiPeepConfig.from(localPrefs)
            runCatching {
                XposedServiceHelper.registerListener(serviceListener)
            }.onFailure { tr ->
                Log.w(TAG, "XposedServiceHelper.registerListener failed", tr)
            }
        } else {
            refreshServiceState()
        }
    }

    fun refreshServiceState() {
        val service = serviceRef ?: return
        publishServiceSnapshot(service, remotePrefsBound = remotePrefsRef != null)
    }

    fun updateConfig(transform: (ConfigSnapshot) -> ConfigSnapshot): ConfigSnapshot {
        val updated = _configState.updateAndGet { current -> sanitize(transform(current)) }
        persistSnapshot(updated)
        return updated
    }

    fun resetToDefaults(): ConfigSnapshot {
        val defaults = ConfigSnapshot()
        _configState.value = defaults
        persistSnapshot(defaults)
        return defaults
    }

    fun clearScopeMessage() {
        _serviceState.update { it.copy(lastScopeMessage = null) }
    }

    fun requestScopes(
        scopes: List<TargetScope>,
        onResult: ((Boolean, String) -> Unit)? = null,
    ) {
        val service = serviceRef
        if (service == null) {
            val msg = "尚未连接到 LSPosed 服务，请先在 LSPosed 管理器中启用模块"
            _serviceState.update { it.copy(lastScopeMessage = msg, isRequestingScope = false) }
            onResult?.invoke(false, msg)
            return
        }
        val keys = scopes.map { it.scopeKey }.distinct()
        if (keys.isEmpty()) {
            val msg = "全部推荐作用域均已启用"
            _serviceState.update { it.copy(lastScopeMessage = msg, isRequestingScope = false) }
            onResult?.invoke(true, msg)
            return
        }

        _serviceState.update { it.copy(isRequestingScope = true, lastScopeMessage = null) }
        runCatching {
            service.requestScope(
                keys,
                object : XposedService.OnScopeEventListener {
                    override fun onScopeRequestApproved(approved: MutableList<String>) {
                        publishServiceSnapshot(service, remotePrefsBound = remotePrefsRef != null)
                        val msg = if (approved.isEmpty()) {
                            "作用域请求已处理，请确认勾选状态"
                        } else {
                            "已批准 ${approved.size} 项作用域，重启相关进程或设备后生效"
                        }
                        _serviceState.update {
                            it.copy(isRequestingScope = false, lastScopeMessage = msg)
                        }
                        onResult?.invoke(true, msg)
                    }

                    override fun onScopeRequestFailed(message: String) {
                        publishServiceSnapshot(service, remotePrefsBound = remotePrefsRef != null)
                        val msg = "作用域申请未通过：$message"
                        _serviceState.update {
                            it.copy(isRequestingScope = false, lastScopeMessage = msg)
                        }
                        onResult?.invoke(false, msg)
                    }
                },
            )
        }.onFailure { tr ->
            Log.w(TAG, "requestScope failed", tr)
            val msg = "发起作用域申请失败：${tr.message ?: tr.javaClass.simpleName}"
            _serviceState.update { it.copy(isRequestingScope = false, lastScopeMessage = msg) }
            onResult?.invoke(false, msg)
        }
    }

    private fun publishServiceSnapshot(service: XposedService, remotePrefsBound: Boolean) {
        val rawScopes = runCatching { service.scope.orEmpty() }.getOrDefault(emptyList())
        val activeScopes = rawScopes.mapNotNull { TargetScope.fromPackageName(it) }.toSet()
        val runningTargets = runCatching {
            service.runningTargets.orEmpty().map { target ->
                RunningTargetInfo(
                    processName = target.processName.orEmpty(),
                    pid = target.pid,
                    state = target.state?.name ?: "UNKNOWN",
                    loadedVersionCode = target.loadedVersionCode,
                )
            }
        }.getOrDefault(emptyList())

        _serviceState.update { current ->
            current.copy(
                connected = true,
                frameworkName = runCatching { service.frameworkName.orEmpty() }.getOrDefault(""),
                frameworkVersion = runCatching { service.frameworkVersion.orEmpty() }.getOrDefault(""),
                frameworkVersionCode = runCatching { service.frameworkVersionCode }.getOrDefault(0L),
                apiVersion = runCatching { service.apiVersion }.getOrDefault(0),
                activeScopes = activeScopes,
                rawScopes = rawScopes,
                runningTargets = runningTargets,
                remotePrefsBound = remotePrefsBound,
            )
        }
    }

    private fun sanitize(snapshot: ConfigSnapshot): ConfigSnapshot {
        val recheck = snapshot.recheckIntervalMs.coerceIn(
            AntiPeepConfig.RECHECK_RANGE.first,
            AntiPeepConfig.RECHECK_RANGE.last,
        )
        val backoffMax = maxOf(
            snapshot.backoffMaxMs.coerceIn(
                AntiPeepConfig.BACKOFF_MAX_RANGE.first,
                AntiPeepConfig.BACKOFF_MAX_RANGE.last,
            ),
            recheck,
        )
        val hideGrace = snapshot.hideGraceMs.coerceIn(
            AntiPeepConfig.HIDE_GRACE_RANGE.first,
            AntiPeepConfig.HIDE_GRACE_RANGE.last,
        )
        val initialTimeout = snapshot.initialTimeoutMs.coerceIn(
            AntiPeepConfig.INITIAL_TIMEOUT_RANGE.first,
            AntiPeepConfig.INITIAL_TIMEOUT_RANGE.last,
        )
        val lockscreenAuthTimeout = snapshot.lockscreenAuthTimeoutMs.coerceIn(
            AntiPeepConfig.LOCKSCREEN_AUTH_TIMEOUT_RANGE.first,
            AntiPeepConfig.LOCKSCREEN_AUTH_TIMEOUT_RANGE.last,
        )
        val lowLightBrightness = snapshot.lowLightFillMaxBrightness.coerceIn(
            AntiPeepConfig.LOW_LIGHT_FILL_BRIGHTNESS_RANGE.first,
            AntiPeepConfig.LOW_LIGHT_FILL_BRIGHTNESS_RANGE.last,
        )
        return snapshot.copy(
            lockscreenAuthTimeoutMs = lockscreenAuthTimeout,
            lowLightFillMaxBrightness = lowLightBrightness,
            recheckIntervalMs = recheck,
            backoffMaxMs = backoffMax,
            hideGraceMs = hideGrace,
            initialTimeoutMs = initialTimeout,
        )
    }

    private fun persistSnapshot(snapshot: ConfigSnapshot) {
        mirrorToLocalPrefs(snapshot)
        val remote = remotePrefsRef ?: return
        runCatching {
            AntiPeepConfig.writeTo(remote.edit(), snapshot).apply()
        }.onFailure { tr ->
            Log.w(TAG, "Failed writing RemotePreferences", tr)
        }
    }

    private fun mirrorToLocalPrefs(snapshot: ConfigSnapshot) {
        val ctx = appContext ?: return
        runCatching {
            val local = ctx.getSharedPreferences(LOCAL_FALLBACK_PREFS, Context.MODE_PRIVATE)
            AntiPeepConfig.writeTo(local.edit(), snapshot).apply()
        }
    }
}
