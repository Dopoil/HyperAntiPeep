package io.github.hyperantipeep.ui

import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.hyperantipeep.config.BottomBarStyle
import io.github.hyperantipeep.config.UiAppearanceManager
import io.github.hyperantipeep.config.UiAppearanceSnapshot
import io.github.hyperantipeep.data.HyperOsDiagnostics
import io.github.hyperantipeep.service.XposedServiceManager
import io.github.hyperantipeep.ui.components.AppPickerSheet
import io.github.hyperantipeep.ui.tabs.DiagnosticsTab
import io.github.hyperantipeep.ui.tabs.OverviewTab
import io.github.hyperantipeep.ui.tabs.SettingsTab
import io.github.hyperantipeep.ui.tabs.StrategyTab
import io.github.hyperantipeep.ui.theme.HyperAntiPeepTheme
import io.github.hyperantipeep.ui.theme.LocalGlassBackdrop
import io.github.hyperantipeep.ui.theme.LocalIsDarkUi
import io.github.hyperantipeep.ui.theme.resolveIsDarkTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.FloatingNavigationBar
import top.yukonga.miuix.kmp.basic.FloatingNavigationBarItem
import top.yukonga.miuix.kmp.basic.FloatingToolbarDefaults
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SnackbarHost
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurDefaults
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.material.EdgeStrokes
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.material.edgeStroke
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme

private enum class ControlPanelTab(
    val label: String,
    val icon: ImageVector,
) {
    OVERVIEW("总览", Icons.Rounded.Shield),
    STRATEGY("调优", Icons.Rounded.Tune),
    DIAGNOSTICS("诊断", Icons.Rounded.MonitorHeart),
    SETTINGS("设置", Icons.Rounded.Settings),
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        XposedServiceManager.init(applicationContext)
        UiAppearanceManager.init(applicationContext)

        setContent {
            val appearance by UiAppearanceManager.appearanceState.collectAsState()
            val isDark = resolveIsDarkTheme(appearance.themeMode)

            LaunchedEffect(isDark) {
                val barStyle = if (isDark) {
                    SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                } else {
                    SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
            }

            HyperAntiPeepTheme(appearance = appearance) {
                HyperAntiPeepControlPanel(appearance = appearance)
            }
        }
    }
}

@Composable
private fun HyperAntiPeepControlPanel(
    appearance: UiAppearanceSnapshot,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val serviceState by XposedServiceManager.serviceState.collectAsState()
    val config by XposedServiceManager.configState.collectAsState()

    val pagerState = rememberPagerState(
        initialPage = 0,
        pageCount = { ControlPanelTab.entries.size },
    )
    val currentTab = ControlPanelTab.entries[pagerState.currentPage.coerceIn(0, ControlPanelTab.entries.lastIndex)]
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

    val navigateToTab: (ControlPanelTab) -> Unit = { target ->
        coroutineScope.launch {
            pagerState.animateScrollToPage(target.ordinal)
        }
    }

    val shaderSupported = isRuntimeShaderSupported()
    val rootBackdrop = if (shaderSupported) {
        rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    } else {
        null
    }

    val glassNavItems = remember {
        ControlPanelTab.entries.map { tab ->
            GlassNavigationItem(
                icon = tab.icon,
                label = tab.label,
            )
        }
    }

    CompositionLocalProvider(LocalGlassBackdrop provides rootBackdrop) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MiuixTheme.colorScheme.surface,
            snackbarHost = {
                SnackbarHost(
                    state = snackbarHostState,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            },
            bottomBar = {
                FloatingControlBottomBar(
                    style = appearance.bottomBarStyle,
                    items = glassNavItems,
                    selectedIndex = pagerState.currentPage,
                    backdrop = rootBackdrop,
                    onSelect = { idx ->
                        ControlPanelTab.entries.getOrNull(idx)?.let(navigateToTab)
                    },
                )
            },
        ) { innerPadding ->
            val bottomBarClearance = innerPadding.calculateBottomPadding()
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (rootBackdrop != null) Modifier.layerBackdrop(rootBackdrop) else Modifier),
            ) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    beyondViewportPageCount = 1,
                ) { pageIndex ->
                    when (ControlPanelTab.entries[pageIndex]) {
                        ControlPanelTab.OVERVIEW -> {
                            OverviewTab(
                                config = config,
                                serviceState = serviceState,
                                envSnapshot = envSnapshot,
                                bottomBarPadding = bottomBarClearance,
                                onUpdateConfig = { transform -> XposedServiceManager.updateConfig(transform) },
                                onOpenAppPicker = { showAppPicker = true },
                                onNavigateDiagnostics = { navigateToTab(ControlPanelTab.DIAGNOSTICS) },
                                onShowMessage = showMessage,
                            )
                        }

                        ControlPanelTab.STRATEGY -> {
                            StrategyTab(
                                config = config,
                                bottomBarPadding = bottomBarClearance,
                                onUpdateConfig = { transform -> XposedServiceManager.updateConfig(transform) },
                                onShowMessage = showMessage,
                            )
                        }

                        ControlPanelTab.DIAGNOSTICS -> {
                            DiagnosticsTab(
                                serviceState = serviceState,
                                envSnapshot = envSnapshot,
                                bottomBarPadding = bottomBarClearance,
                                onRefresh = {
                                    XposedServiceManager.refreshServiceState()
                                    refreshEnvironment(true)
                                    showMessage("已刷新框架与系统环境状态")
                                },
                                onRequestMissingScopes = {
                                    XposedServiceManager.requestScopes(serviceState.missingAllScopes)
                                },
                                onShowMessage = showMessage,
                            )
                        }

                        ControlPanelTab.SETTINGS -> {
                            SettingsTab(
                                config = config,
                                appearance = appearance,
                                bottomBarPadding = bottomBarClearance,
                                onUpdateConfig = { transform -> XposedServiceManager.updateConfig(transform) },
                                onUpdateAppearance = { transform -> UiAppearanceManager.update(transform) },
                                onResetConfigDefaults = {
                                    XposedServiceManager.resetToDefaults()
                                    showMessage("已恢复全部默认功能配置")
                                },
                                onResetAppearanceDefaults = {
                                    UiAppearanceManager.resetToDefaults()
                                },
                                onShowMessage = showMessage,
                            )
                        }
                    }
                }
            }

            AppPickerSheet(
                show = showAppPicker,
                filterMode = config.appFilterMode,
                selectedPackages = config.filteredPackages,
                onSelectionChanged = { updated ->
                    XposedServiceManager.updateConfig { it.copy(filteredPackages = updated) }
                },
                onDismiss = { showAppPicker = false },
            )
        }
    }
}

@Composable
private fun FloatingControlBottomBar(
    style: BottomBarStyle,
    items: List<GlassNavigationItem>,
    selectedIndex: Int,
    backdrop: LayerBackdrop?,
    onSelect: (Int) -> Unit,
) {
    val isDark = LocalIsDarkUi.current
    val shaderSupported = isRuntimeShaderSupported()
    val blurReady = shaderSupported && backdrop != null

    when (style) {
        BottomBarStyle.LIQUID_GLASS -> {
            GlassNavigationBar(
                items = items,
                selectedIndex = selectedIndex,
                onSelect = onSelect,
                backdrop = if (blurReady) backdrop else null,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
            )
        }

        BottomBarStyle.FROSTED_GLASS -> {
            val radius = FloatingToolbarDefaults.CornerRadius
            val surfaceShape = remember(radius) { GlassShape(radius) }
            val stroke = if (isDark) EdgeStrokes.MiddleDark else EdgeStrokes.MiddleLight
            val barColor = if (blurReady) Color.Transparent else MiuixTheme.colorScheme.surfaceContainer

            FloatingNavigationBar(
                modifier = if (blurReady) {
                    Modifier
                        .textureBlur(
                            backdrop = backdrop,
                            shape = surfaceShape,
                            blurRadius = 25f,
                            colors = BlurDefaults.blurColors(
                                blendColors = listOf(
                                    BlendColorEntry(
                                        color = MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.65f),
                                    ),
                                ),
                            ),
                        )
                        .edgeStroke(surfaceShape, stroke)
                } else {
                    Modifier
                },
                color = barColor,
                cornerRadius = radius,
            ) {
                items.forEachIndexed { index, item ->
                    FloatingNavigationBarItem(
                        selected = selectedIndex == index,
                        onClick = { onSelect(index) },
                        icon = item.icon,
                        label = item.label.orEmpty(),
                    )
                }
            }
        }

        BottomBarStyle.SOLID_FLOATING -> {
            FloatingNavigationBar(
                color = MiuixTheme.colorScheme.surfaceContainer,
                cornerRadius = FloatingToolbarDefaults.CornerRadius,
            ) {
                items.forEachIndexed { index, item ->
                    FloatingNavigationBarItem(
                        selected = selectedIndex == index,
                        onClick = { onSelect(index) },
                        icon = item.icon,
                        label = item.label.orEmpty(),
                    )
                }
            }
        }
    }
}
