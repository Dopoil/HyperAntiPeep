package io.github.hyperantipeep.ui.tabs

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.hyperantipeep.BuildConfig
import io.github.hyperantipeep.config.AppFilterMode
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.LockscreenRevealMode
import io.github.hyperantipeep.config.MultiFaceStrategy
import io.github.hyperantipeep.data.HyperOsDiagnostics
import io.github.hyperantipeep.data.HyperOsEnvironmentSnapshot
import io.github.hyperantipeep.data.LockscreenNotificationPolicy
import io.github.hyperantipeep.service.XposedServiceState
import io.github.hyperantipeep.ui.components.MiuixNoticeBanner
import io.github.hyperantipeep.ui.components.MiuixPageScaffold
import io.github.hyperantipeep.ui.components.StatusPill
import io.github.hyperantipeep.ui.components.StatusTone
import io.github.hyperantipeep.ui.components.resolveToneColors
import io.github.hyperantipeep.ui.theme.LocalGlassBackdrop
import io.github.hyperantipeep.ui.theme.LocalIsDarkUi
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

private val LOCKSCREEN_TIMEOUT_VALUES = listOf(5_000, 8_000, 10_000)

@Composable
fun OverviewTab(
    config: ConfigSnapshot,
    serviceState: XposedServiceState,
    envSnapshot: HyperOsEnvironmentSnapshot,
    bottomBarPadding: Dp,
    onUpdateConfig: ((ConfigSnapshot) -> ConfigSnapshot) -> Unit,
    onOpenAppPicker: () -> Unit,
    onNavigateDiagnostics: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val backdrop = LocalGlassBackdrop.current
    val masterOn = config.masterEnabled

    val lockscreenModeItems = remember {
        listOf("亮屏解锁一次", "持续离屏回遮")
    }
    val lockscreenTimeoutItems = remember {
        listOf("5 秒", "8 秒", "10 秒")
    }
    val multiFaceStrategyItems = remember {
        listOf("严格双检", "极速优先")
    }
    val appFilterItems = remember {
        listOf("全部应用", "仅保护所选", "排除所选")
    }

    val headerSubtitle = remember(serviceState.connected, config.masterEnabled) {
        when {
            !serviceState.connected -> "v${BuildConfig.VERSION_NAME} · 模块未激活"
            !config.masterEnabled -> "v${BuildConfig.VERSION_NAME} · 防护已暂停"
            else -> "v${BuildConfig.VERSION_NAME} · 2D 人脸 + YuNet 防护中"
        }
    }

    MiuixPageScaffold(
        title = "澎湃防偷窥 Pro",
        subtitle = headerSubtitle,
    ) { innerPadding, scrollBehavior ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .overScrollVertical()
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = innerPadding.calculateTopPadding() + 6.dp,
                bottom = bottomBarPadding + 20.dp,
            ),
        ) {
            item(key = "hero_status") {
                HeroStatusCard(
                    config = config,
                    serviceState = serviceState,
                    onToggleMaster = { checked ->
                        onUpdateConfig { it.copy(masterEnabled = checked) }
                    },
                    onNavigateDiagnostics = onNavigateDiagnostics,
                )
            }

            item(key = "protection_scenes_title") {
                SmallTitle(text = "核心防护场景")
            }

            item(key = "protection_scenes_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                ) {
                    SwitchPreference(
                        title = "悬浮通知防偷窥",
                        summary = "拦截锁屏外横幅通知内容，仅验证机主且无旁人窥视时实时展开",
                        checked = config.headsUpEnabled,
                        enabled = masterOn,
                        onCheckedChange = { checked ->
                            onUpdateConfig { it.copy(headsUpEnabled = checked) }
                        },
                    )

                    AnimatedVisibility(visible = config.headsUpEnabled) {
                        val nativeStateLabel = when (envSnapshot.nativeHeadsUpSwitchState) {
                            1 -> "系统原生防偷窥开关：已开启"
                            0 -> "系统原生防偷窥开关：未开启（建议点此前往开启）"
                            else -> "前往系统「悬浮通知样式设置」联动开关"
                        }
                        ArrowPreference(
                            title = "通知样式设置",
                            summary = nativeStateLabel,
                            onClick = {
                                if (!HyperOsDiagnostics.openFloatNotificationSettings(context)) {
                                    onShowMessage("无法直接打开系统通知样式设置，请手动前往设置")
                                }
                            },
                        )
                    }

                    SwitchPreference(
                        title = "悬浮来电防偷窥",
                        summary = "覆盖标准悬浮来电横幅与超级岛焦点来电，未验明机主前隐藏来电人与号码",
                        checked = config.headsCallEnabled,
                        enabled = masterOn,
                        onCheckedChange = { checked ->
                            onUpdateConfig { it.copy(headsCallEnabled = checked) }
                        },
                    )

                    SwitchPreference(
                        title = "锁屏人脸展开通知",
                        summary = "保持锁屏不解锁，识别机主后以原生动效平滑展开隐藏敏感通知",
                        checked = config.lockscreenRevealEnabled,
                        enabled = masterOn,
                        onCheckedChange = { checked ->
                            onUpdateConfig { it.copy(lockscreenRevealEnabled = checked) }
                        },
                    )

                    AnimatedVisibility(visible = config.lockscreenRevealEnabled) {
                        Column {
                            val modeIndex = if (config.lockscreenRevealMode == LockscreenRevealMode.CONTINUOUS_GUARD) 1 else 0
                            GlassDropdownPreference(
                                title = "锁屏展开策略",
                                summary = if (modeIndex == 0) {
                                    "识别机主后保持展开直至息屏，省电且流畅"
                                } else {
                                    "展开后持续复检视野；机主移开或旁人凑近时自动回遮"
                                },
                                items = lockscreenModeItems,
                                selectedIndex = modeIndex,
                                enabled = masterOn,
                                backdrop = backdrop,
                                onSelectedIndexChange = { idx ->
                                    val next = if (idx == 1) {
                                        LockscreenRevealMode.CONTINUOUS_GUARD
                                    } else {
                                        LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF
                                    }
                                    onUpdateConfig { it.copy(lockscreenRevealMode = next) }
                                },
                            )

                            SwitchPreference(
                                title = "同步展开验证码通知",
                                summary = "关闭时在锁屏保持系统敏感验证码保护（OS 4+ 生效）；开启后仅验明机主独处时展开",
                                checked = config.lockscreenRevealOtp,
                                enabled = masterOn,
                                onCheckedChange = { checked ->
                                    onUpdateConfig { it.copy(lockscreenRevealOtp = checked) }
                                },
                            )

                            val timeoutIndex = when {
                                config.lockscreenAuthTimeoutMs <= 6_500 -> 0
                                config.lockscreenAuthTimeoutMs <= 9_000 -> 1
                                else -> 2
                            }
                            GlassDropdownPreference(
                                title = "锁屏休眠窗口",
                                summary = "亮屏超时未见机主即休眠省电；轻触锁屏（含双击息屏防抖）或来新消息自动重扫",
                                items = lockscreenTimeoutItems,
                                selectedIndex = timeoutIndex,
                                enabled = masterOn,
                                backdrop = backdrop,
                                onSelectedIndexChange = { idx ->
                                    val timeoutMs = LOCKSCREEN_TIMEOUT_VALUES.getOrElse(idx) { 5_000 }
                                    onUpdateConfig { it.copy(lockscreenAuthTimeoutMs = timeoutMs) }
                                },
                            )

                            if (envSnapshot.isNativeLockscreenFaceUnlockEnabled) {
                                MiuixNoticeBanner(
                                    icon = Icons.Rounded.WarningAmber,
                                    text = "检测到系统已启用「锁屏人脸解锁」：系统原生人脸解锁运行期间本模块会自动避让前摄，建议在安全设置中关闭或开启“解锁后停留在锁屏”。",
                                    tone = StatusTone.WARNING,
                                )
                            } else if (envSnapshot.lockscreenNotificationPolicy == LockscreenNotificationPolicy.DISABLED) {
                                MiuixNoticeBanner(
                                    icon = Icons.Rounded.WarningAmber,
                                    text = "检测到系统已关闭锁屏通知显示，锁屏人脸展开无法生效。请前往锁屏通知设置改为「显示通知但隐藏内容」。",
                                    tone = StatusTone.ERROR,
                                    actionLabel = "锁屏通知设置",
                                    onAction = {
                                        if (!HyperOsDiagnostics.openLockscreenNotificationSettings(context)) {
                                            onShowMessage("无法直接打开系统锁屏通知设置")
                                        }
                                    },
                                )
                            } else if (!envSnapshot.lockscreenRedactsByDefault) {
                                MiuixNoticeBanner(
                                    icon = Icons.Rounded.Info,
                                    text = "提示：请确认系统「锁屏通知」已设为“显示通知但隐藏内容”，以获得最自然的锁屏防偷窥体验。",
                                    tone = StatusTone.ACCENT,
                                    actionLabel = "锁屏通知设置",
                                    onAction = {
                                        if (!HyperOsDiagnostics.openLockscreenNotificationSettings(context)) {
                                            onShowMessage("无法直接打开系统锁屏通知设置")
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            item(key = "multiface_title") {
                SmallTitle(text = "端侧 AI 多人脸双检")
            }

            item(key = "multiface_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                ) {
                    SwitchPreference(
                        title = "端侧 YuNet 多人脸防偷窥",
                        summary = "前置 4:3 全画幅抓拍 + 纯 Kotlin FP16 卷积推理，检测到 2 张及以上人脸立即隐藏",
                        checked = config.multiFaceEnabled,
                        enabled = masterOn,
                        onCheckedChange = { checked ->
                            onUpdateConfig { it.copy(multiFaceEnabled = checked) }
                        },
                    )

                    AnimatedVisibility(visible = config.multiFaceEnabled && masterOn) {
                        val strategyIdx = if (config.multiFaceStrategy == MultiFaceStrategy.FAST_OPTIMISTIC) 1 else 0
                        GlassDropdownPreference(
                            title = "多人脸校验策略",
                            summary = if (strategyIdx == 0) {
                                "先确认仅 1 张人脸再展开，杜绝旁人同屏瞬间泄露，安全级别最高"
                            } else {
                                "机主通过后立即展开并紧随抓拍复核；发现旁人则在百毫秒内快速回遮"
                            },
                            items = multiFaceStrategyItems,
                            selectedIndex = strategyIdx,
                            enabled = masterOn,
                            backdrop = backdrop,
                            onSelectedIndexChange = { idx ->
                                val next = if (idx == 1) {
                                    MultiFaceStrategy.FAST_OPTIMISTIC
                                } else {
                                    MultiFaceStrategy.STRICT
                                }
                                onUpdateConfig { it.copy(multiFaceStrategy = next) }
                            },
                        )
                    }
                }
            }

            item(key = "app_filter_title") {
                SmallTitle(text = "分应用防护范围")
            }

            item(key = "app_filter_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                ) {
                    val filterIdx = when (config.appFilterMode) {
                        AppFilterMode.ALL -> 0
                        AppFilterMode.ONLY_SELECTED -> 1
                        AppFilterMode.EXCLUDE_SELECTED -> 2
                    }
                    GlassDropdownPreference(
                        title = "应用过滤模式",
                        summary = when (config.appFilterMode) {
                            AppFilterMode.ALL -> "对所有应用发出的悬浮与锁屏通知统一启用防偷窥"
                            AppFilterMode.ONLY_SELECTED -> "白名单模式：仅保护下方勾选的高敏应用（最省电推荐）"
                            AppFilterMode.EXCLUDE_SELECTED -> "黑名单模式：除下方勾选应用外，其余应用均受保护"
                        },
                        items = appFilterItems,
                        selectedIndex = filterIdx,
                        enabled = masterOn,
                        backdrop = backdrop,
                        onSelectedIndexChange = { idx ->
                            val next = when (idx) {
                                1 -> AppFilterMode.ONLY_SELECTED
                                2 -> AppFilterMode.EXCLUDE_SELECTED
                                else -> AppFilterMode.ALL
                            }
                            onUpdateConfig { it.copy(appFilterMode = next) }
                        },
                    )

                    AnimatedVisibility(visible = config.appFilterMode != AppFilterMode.ALL) {
                        val count = config.filteredPackages.size
                        val actionSubtitle = when {
                            count == 0 && config.appFilterMode == AppFilterMode.ONLY_SELECTED ->
                                "当前尚未勾选任何应用，点击选择需要重点保护的应用"
                            count == 0 ->
                                "当前未排除任何应用，点击勾选无需防偷窥的应用"
                            else ->
                                "已配置 $count 个应用，修改通过 RemotePreferences 实时生效"
                        }
                        ArrowPreference(
                            title = if (config.appFilterMode == AppFilterMode.ONLY_SELECTED) {
                                "已保护应用名单"
                            } else {
                                "已排除应用名单"
                            },
                            summary = actionSubtitle,
                            enabled = masterOn,
                            onClick = onOpenAppPicker,
                            endActions = {
                                StatusPill(
                                    text = "$count",
                                    tone = StatusTone.ACCENT,
                                )
                            },
                        )
                    }
                }
            }

            item(key = "overview_bottom_spacer") {
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun HeroStatusCard(
    config: ConfigSnapshot,
    serviceState: XposedServiceState,
    onToggleMaster: (Boolean) -> Unit,
    onNavigateDiagnostics: () -> Unit,
) {
    val isDark = LocalIsDarkUi.current
    val cs = MiuixTheme.colorScheme
    val active = serviceState.connected
    val missingReq = serviceState.missingRequiredScopes.size
    val tone = when {
        !active -> StatusTone.ERROR
        !config.masterEnabled -> StatusTone.NEUTRAL
        missingReq > 0 -> StatusTone.WARNING
        else -> StatusTone.ACCENT
    }
    val (_, toneFg) = resolveToneColors(tone)
    val accentGlow = when (tone) {
        StatusTone.ACCENT -> cs.primary
        StatusTone.WARNING -> toneFg
        StatusTone.ERROR -> toneFg
        StatusTone.NEUTRAL, StatusTone.POSITIVE -> cs.onSurfaceVariantSummary
    }

    val shape = RoundedCornerShape(22.dp)
    val glowStartAlpha = when {
        tone == StatusTone.NEUTRAL -> if (isDark) 0.06f else 0.03f
        isDark -> 0.18f
        else -> 0.10f
    }
    val glowMidAlpha = when {
        tone == StatusTone.NEUTRAL -> if (isDark) 0.02f else 0.01f
        isDark -> 0.06f
        else -> 0.035f
    }
    val bgBrush = Brush.linearGradient(
        colorStops = arrayOf(
            0.0f to accentGlow.copy(alpha = glowStartAlpha),
            0.48f to accentGlow.copy(alpha = glowMidAlpha),
            1.0f to Color.Transparent,
        ),
        start = Offset(0f, 0f),
        end = Offset(900f, 340f),
    )
    val borderBrush = Brush.linearGradient(
        colors = listOf(
            accentGlow.copy(alpha = if (tone == StatusTone.NEUTRAL) 0.14f else if (isDark) 0.34f else 0.22f),
            cs.dividerLine.copy(alpha = if (isDark) 0.35f else 0.45f),
        ),
        start = Offset(0f, 0f),
        end = Offset(900f, 320f),
    )
    val iconBadgeBg = Brush.linearGradient(
        colors = listOf(
            accentGlow.copy(alpha = if (isDark) 0.24f else 0.14f),
            accentGlow.copy(alpha = if (isDark) 0.10f else 0.06f),
        ),
    )
    val iconTint = if (tone == StatusTone.NEUTRAL) cs.onSurfaceVariantSummary else accentGlow

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .border(width = 0.8.dp, brush = borderBrush, shape = shape),
        cornerRadius = 22.dp,
        colors = CardDefaults.defaultColors(color = cs.surfaceContainer),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(bgBrush)
                .padding(horizontal = 18.dp, vertical = 16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(iconBadgeBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = when {
                            !active -> Icons.Rounded.WarningAmber
                            config.masterEnabled -> Icons.Rounded.Shield
                            else -> Icons.Rounded.Face
                        },
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(23.dp),
                    )
                }
                Spacer(modifier = Modifier.width(13.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when {
                            !active -> "模块尚未激活"
                            !config.masterEnabled -> "防偷窥保护已暂停"
                            missingReq > 0 -> "模块已连接 · 缺少关键作用域"
                            else -> "防偷窥引擎运行中"
                        },
                        style = MiuixTheme.textStyles.title4,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface,
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = when {
                            !active -> "请在 LSPosed 管理器中启用本模块并勾选作用域"
                            else -> buildString {
                                append(serviceState.frameworkName.ifBlank { "LSPosed" })
                                if (serviceState.frameworkVersion.isNotBlank()) {
                                    append(" ")
                                    append(serviceState.frameworkVersion)
                                }
                                append(" · API ")
                                append(serviceState.apiVersion)
                                append(" · 作用域 ")
                                append(serviceState.activeScopeCount)
                                append("/")
                                append(serviceState.totalScopeCount)
                            }
                        },
                        style = MiuixTheme.textStyles.footnote1,
                        color = cs.onSurfaceVariantSummary,
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Switch(
                    checked = config.masterEnabled,
                    onCheckedChange = onToggleMaster,
                )
            }

            if (!active || missingReq > 0) {
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Button(
                        onClick = onNavigateDiagnostics,
                        colors = ButtonDefaults.buttonColorsPrimary(),
                        insideMargin = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = cs.onPrimary,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (!active) "查看激活诊断" else "补全缺失作用域",
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.onPrimary,
                        )
                    }
                }
            }
        }
    }
}
