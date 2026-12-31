package io.github.hyperantipeep.ui.tabs

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.hyperantipeep.BuildConfig
import io.github.hyperantipeep.config.AccentColorOption
import io.github.hyperantipeep.config.BottomBarStyle
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.ThemeMode
import io.github.hyperantipeep.config.UiAppearanceSnapshot
import io.github.hyperantipeep.ui.theme.LocalGlassBackdrop
import io.github.hyperantipeep.ui.theme.LocalIsDarkUi
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

private const val SETTINGS_GITHUB_REPO_URL = "https://github.com/Dopoil/HyperAntiPeep"

@Composable
fun SettingsTab(
    config: ConfigSnapshot,
    appearance: UiAppearanceSnapshot,
    bottomBarPadding: Dp,
    onUpdateConfig: ((ConfigSnapshot) -> ConfigSnapshot) -> Unit,
    onUpdateAppearance: ((UiAppearanceSnapshot) -> UiAppearanceSnapshot) -> Unit,
    onResetConfigDefaults: () -> Unit,
    onResetAppearanceDefaults: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val isDark = LocalIsDarkUi.current
    val rootBackdrop = LocalGlassBackdrop.current
    val scrollBehavior = MiuixScrollBehavior()
    val shaderSupported = isRuntimeShaderSupported()
    val useTopGlass = appearance.enableTopBarBlur && shaderSupported
    val topBarBackdrop = if (useTopGlass) {
        rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    } else {
        null
    }
    val popupBackdrop = rootBackdrop ?: topBarBackdrop

    var showResetConfigDialog by remember { mutableStateOf(false) }

    val themeModeItems = remember { ThemeMode.entries.map { it.label } }
    val accentItems = remember { AccentColorOption.entries.map { it.label } }
    val bottomBarItems = remember { BottomBarStyle.entries.map { it.label } }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            if (useTopGlass) {
                GlassTopAppBar(
                    title = "设置",
                    subtitle = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    progressiveBlur = true,
                    backdrop = topBarBackdrop,
                    scrollBehavior = scrollBehavior,
                )
            } else {
                TopAppBar(
                    title = "设置",
                    subtitle = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    scrollBehavior = scrollBehavior,
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(if (topBarBackdrop != null) Modifier.layerBackdrop(topBarBackdrop) else Modifier),
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .overScrollVertical()
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
                contentPadding = PaddingValues(
                    top = innerPadding.calculateTopPadding() + 4.dp,
                    bottom = bottomBarPadding + 20.dp,
                ),
            ) {
                item(key = "theme_section_title") {
                    SmallTitle(text = "主题与外观")
                }

                item(key = "theme_section_card") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp),
                    ) {
                        GlassDropdownPreference(
                            title = "主题模式",
                            summary = "切换浅色、深色或自动跟随系统深浅色",
                            items = themeModeItems,
                            selectedIndex = ThemeMode.entries.indexOf(appearance.themeMode).coerceAtLeast(0),
                            backdrop = popupBackdrop,
                            onSelectedIndexChange = { idx ->
                                ThemeMode.entries.getOrNull(idx)?.let { next ->
                                    onUpdateAppearance { it.copy(themeMode = next) }
                                }
                            },
                        )

                        if (isDark && !appearance.accentColor.usesMonetEngine) {
                            SwitchPreference(
                                title = "纯黑深色背景",
                                summary = "深色模式下采用纯黑 OLED 底色，贴合澎湃原生深色观感",
                                checked = appearance.pureBlackDark,
                                onCheckedChange = { checked ->
                                    onUpdateAppearance { it.copy(pureBlackDark = checked) }
                                },
                            )
                        }

                        GlassDropdownPreference(
                            title = "主题强调色",
                            summary = if (appearance.accentColor == AccentColorOption.MONET_SYSTEM) {
                                "根据当前壁纸动态生成莫奈配色"
                            } else {
                                "自定义界面高亮与交互主色调"
                            },
                            items = accentItems,
                            selectedIndex = AccentColorOption.entries.indexOf(appearance.accentColor).coerceAtLeast(0),
                            backdrop = popupBackdrop,
                            onSelectedIndexChange = { idx ->
                                AccentColorOption.entries.getOrNull(idx)?.let { next ->
                                    onUpdateAppearance { it.copy(accentColor = next) }
                                }
                            },
                        )
                    }
                }

                item(key = "glass_section_title") {
                    SmallTitle(text = "悬浮底栏与玻璃质感")
                }

                item(key = "glass_section_card") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp),
                    ) {
                        GlassDropdownPreference(
                            title = "悬浮底栏风格",
                            summary = appearance.bottomBarStyle.summary,
                            items = bottomBarItems,
                            selectedIndex = BottomBarStyle.entries.indexOf(appearance.bottomBarStyle).coerceAtLeast(0),
                            backdrop = popupBackdrop,
                            onSelectedIndexChange = { idx ->
                                BottomBarStyle.entries.getOrNull(idx)?.let { next ->
                                    onUpdateAppearance { it.copy(bottomBarStyle = next) }
                                }
                            },
                        )

                        if (shaderSupported) {
                            SwitchPreference(
                                title = "顶栏渐进玻璃模糊",
                                summary = "页面滑动时在标题栏后方叠加实时渐进模糊",
                                checked = appearance.enableTopBarBlur,
                                onCheckedChange = { checked ->
                                    onUpdateAppearance { it.copy(enableTopBarBlur = checked) }
                                },
                            )

                            SwitchPreference(
                                title = "澎湃超椭圆圆角",
                                summary = "为卡片、弹窗与悬浮胶囊启用连续曲率圆角（Squircle）",
                                checked = appearance.enableSquircle,
                                onCheckedChange = { checked ->
                                    onUpdateAppearance { it.copy(enableSquircle = checked) }
                                },
                            )
                        }
                    }
                }

                item(key = "maintenance_section_title") {
                    SmallTitle(text = "调试与维护")
                }

                item(key = "maintenance_section_card") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp),
                    ) {
                        SwitchPreference(
                            title = "详细调试日志",
                            summary = "向 LSPosed 日志输出识别耗时、相机状态、暗光补光、YuNet 人脸计数与 Hook 命中详情",
                            checked = config.debugLog,
                            onCheckedChange = { checked ->
                                onUpdateConfig { it.copy(debugLog = checked) }
                            },
                        )

                        ArrowPreference(
                            title = "恢复默认功能配置",
                            summary = "重置防护开关、暗光补光、时序滑块与分应用过滤名单",
                            onClick = { showResetConfigDialog = true },
                            holdDownState = showResetConfigDialog,
                        )

                        ArrowPreference(
                            title = "重置外观与玻璃偏好",
                            summary = "恢复澎湃蓝默认配色与悬浮液态玻璃底栏",
                            onClick = {
                                onResetAppearanceDefaults()
                                onShowMessage("已恢复默认界面外观")
                            },
                        )
                    }
                }

                item(key = "about_section_title") {
                    SmallTitle(text = "关于澎湃防偷窥 Pro")
                }

                item(key = "about_section_card") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp),
                    ) {
                        SettingsInfoRow("版本号", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                        SettingsInfoRow("模块包名", BuildConfig.APPLICATION_ID)
                        SettingsInfoRow("作者维护", "酷安 @Aharon")
                        SettingsInfoRow("GitHub", "@Dopoil")
                        SettingsInfoRow("开源协议", "GNU GPL v3.0")
                        SettingsInfoRow("框架规范", "libxposed API 101 / 102")
                        SettingsInfoRow("端侧模型", "OpenCV YuNet FP16 (MIT)")
                        SettingsInfoRow("界面框架", "Miuix (Apache-2.0)")

                        ArrowPreference(
                            title = "访问 GitHub 开源仓库",
                            summary = SETTINGS_GITHUB_REPO_URL,
                            onClick = {
                                runCatching {
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(SETTINGS_GITHUB_REPO_URL)).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                }.onFailure {
                                    onShowMessage("无法打开外部链接，请手动访问 $SETTINGS_GITHUB_REPO_URL")
                                }
                            },
                        )
                    }
                }

                item(key = "settings_bottom_spacer") {
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }

    GlassDialog(
        show = showResetConfigDialog,
        backdrop = popupBackdrop,
        title = "恢复默认功能配置？",
        summary = "将重置全部防偷窥开关、暗光柔光补光、调优滑块与分应用过滤名单，但不会改变 LSPosed 中的作用域勾选。",
        onDismissRequest = { showResetConfigDialog = false },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GlassDialogButton(
                onClick = { showResetConfigDialog = false },
                modifier = Modifier.weight(1f),
            ) {
                Text(text = "取消", style = MiuixTheme.textStyles.button)
            }
            GlassDialogButton(
                onClick = {
                    showResetConfigDialog = false
                    onResetConfigDefaults()
                },
                modifier = Modifier.weight(1f),
                role = GlassDialogButtonRole.Primary,
            ) {
                Text(text = "确认重置", style = MiuixTheme.textStyles.button)
            }
        }
    }
}

@Composable
private fun SettingsInfoRow(
    title: String,
    value: String,
) {
    BasicComponent(
        title = title,
        endActions = {
            Text(
                text = value,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End,
            )
        },
    )
}
