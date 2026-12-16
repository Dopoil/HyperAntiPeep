package io.github.hyperantipeep.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.hyperantipeep.data.HyperOsDiagnostics
import io.github.hyperantipeep.service.XposedServiceManager
import io.github.hyperantipeep.ui.components.AppPickerSheet
import io.github.hyperantipeep.ui.tabs.DiagnosticsTab
import io.github.hyperantipeep.ui.tabs.OverviewTab
import io.github.hyperantipeep.ui.tabs.StrategyTab
import io.github.hyperantipeep.ui.theme.HyperAntiPeepTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class ControlPanelTab(
    val label: String,
    val icon: ImageVector,
) {
    OVERVIEW("总览", Icons.Rounded.Shield),
    STRATEGY("调优", Icons.Rounded.Tune),
    DIAGNOSTICS("诊断", Icons.Rounded.MonitorHeart),
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        XposedServiceManager.init(applicationContext)

        setContent {
            HyperAntiPeepTheme {
                HyperAntiPeepControlPanel()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HyperAntiPeepControlPanel() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val serviceState by XposedServiceManager.serviceState.collectAsState()
    val config by XposedServiceManager.configState.collectAsState()

    var currentTab by rememberSaveable { mutableStateOf(ControlPanelTab.OVERVIEW) }
    var showAppPicker by rememberSaveable { mutableStateOf(false) }
    var envSnapshot by remember {
        mutableStateOf(
            HyperOsDiagnostics.inspect(
                context = context,
                queryBridge = false,
                includeConflictScan = false,
            )
        )
    }

    val refreshEnvironment: (Boolean) -> Unit = { forceConflictRefresh ->
        val scanConflicts = currentTab == ControlPanelTab.DIAGNOSTICS
        coroutineScope.launch {
            envSnapshot = withContext(Dispatchers.IO) {
                HyperOsDiagnostics.inspect(
                    context = context,
                    queryBridge = true,
                    includeConflictScan = scanConflicts,
                    forceRefreshConflicts = forceConflictRefresh,
                )
            }
        }
    }

    LaunchedEffect(
        currentTab,
        serviceState.connected,
        serviceState.activeScopes,
        serviceState.runningTargets,
    ) {
        if (currentTab == ControlPanelTab.DIAGNOSTICS || currentTab == ControlPanelTab.OVERVIEW) {
            val scanConflicts = currentTab == ControlPanelTab.DIAGNOSTICS
            envSnapshot = withContext(Dispatchers.IO) {
                HyperOsDiagnostics.inspect(
                    context = context,
                    queryBridge = true,
                    includeConflictScan = scanConflicts,
                    forceRefreshConflicts = false,
                )
            }
        }
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                XposedServiceManager.refreshServiceState()
                refreshEnvironment(false)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(serviceState.lastScopeMessage) {
        val msg = serviceState.lastScopeMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        XposedServiceManager.clearScopeMessage()
    }

    val showMessage: (String) -> Unit = { message ->
        coroutineScope.launch {
            snackbarHostState.showSnackbar(message)
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "澎湃防偷窥 Pro",
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        bottomBar = {
            NavigationBar {
                ControlPanelTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = currentTab == tab,
                        onClick = { currentTab = tab },
                        icon = {
                            Icon(
                                imageVector = tab.icon,
                                contentDescription = tab.label,
                            )
                        },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when (currentTab) {
                ControlPanelTab.OVERVIEW -> {
                    OverviewTab(
                        config = config,
                        serviceState = serviceState,
                        envSnapshot = envSnapshot,
                        onUpdateConfig = { transform -> XposedServiceManager.updateConfig(transform) },
                        onOpenAppPicker = { showAppPicker = true },
                        onNavigateDiagnostics = { currentTab = ControlPanelTab.DIAGNOSTICS },
                        onShowMessage = showMessage,
                    )
                }

                ControlPanelTab.STRATEGY -> {
                    StrategyTab(
                        config = config,
                        onUpdateConfig = { transform -> XposedServiceManager.updateConfig(transform) },
                        onShowMessage = showMessage,
                    )
                }

                ControlPanelTab.DIAGNOSTICS -> {
                    DiagnosticsTab(
                        config = config,
                        serviceState = serviceState,
                        envSnapshot = envSnapshot,
                        onRefresh = {
                            XposedServiceManager.refreshServiceState()
                            refreshEnvironment(true)
                            showMessage("已刷新框架与系统环境状态")
                        },
                        onRequestMissingScopes = {
                            XposedServiceManager.requestScopes(serviceState.missingAllScopes)
                        },
                        onUpdateConfig = { transform -> XposedServiceManager.updateConfig(transform) },
                        onResetDefaults = {
                            XposedServiceManager.resetToDefaults()
                            showMessage("已恢复全部默认配置")
                        },
                        onShowMessage = showMessage,
                    )
                }
            }
        }
    }

    if (showAppPicker) {
        AppPickerSheet(
            filterMode = config.appFilterMode,
            selectedPackages = config.filteredPackages,
            onSelectionChanged = { updated ->
                XposedServiceManager.updateConfig { it.copy(filteredPackages = updated) }
            },
            onDismiss = { showAppPicker = false },
        )
    }
}
