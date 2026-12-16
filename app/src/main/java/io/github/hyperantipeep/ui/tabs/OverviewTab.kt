package io.github.hyperantipeep.ui.tabs

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Password
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.hyperantipeep.config.AppFilterMode
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.LockscreenRevealMode
import io.github.hyperantipeep.config.MultiFaceStrategy
import io.github.hyperantipeep.data.HyperOsDiagnostics
import io.github.hyperantipeep.data.HyperOsEnvironmentSnapshot
import io.github.hyperantipeep.data.LockscreenNotificationPolicy
import io.github.hyperantipeep.service.XposedServiceState
import io.github.hyperantipeep.ui.components.ActionPreferenceRow
import io.github.hyperantipeep.ui.components.CardDivider
import io.github.hyperantipeep.ui.components.SectionHeader
import io.github.hyperantipeep.ui.components.SegmentedChoiceSection
import io.github.hyperantipeep.ui.components.SegmentedOption
import io.github.hyperantipeep.ui.components.SettingsCard
import io.github.hyperantipeep.ui.components.StatusPill
import io.github.hyperantipeep.ui.components.SwitchPreferenceRow

@Composable
fun OverviewTab(
    config: ConfigSnapshot,
    serviceState: XposedServiceState,
    envSnapshot: HyperOsEnvironmentSnapshot,
    onUpdateConfig: ((ConfigSnapshot) -> ConfigSnapshot) -> Unit,
    onOpenAppPicker: () -> Unit,
    onNavigateDiagnostics: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val masterOn = config.masterEnabled

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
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

        item(key = "protection_scenes") {
            SectionHeader(
                title = "核心防护场景",
                subtitle = "所有开关修改均通过 RemotePreferences 实时生效，无需重启系统界面",
            )
            Spacer(modifier = Modifier.height(6.dp))
            SettingsCard {
                SwitchPreferenceRow(
                    icon = Icons.Rounded.NotificationsActive,
                    title = "悬浮通知防偷窥",
                    subtitle = "拦截锁屏外横幅通知内容，仅验证机主且无旁人窥视时实时展开",
                    checked = config.headsUpEnabled,
                    enabled = masterOn,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(headsUpEnabled = checked) }
                    },
                )
                if (config.headsUpEnabled) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 52.dp, end = 16.dp, bottom = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val nativeStateLabel = when (envSnapshot.nativeHeadsUpSwitchState) {
                            1 -> "系统原生防偷窥开关：已开启"
                            0 -> "系统原生防偷窥开关：未开启"
                            else -> "可在系统悬浮通知设置中联动开关"
                        }
                        Text(
                            text = nativeStateLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                if (!HyperOsDiagnostics.openFloatNotificationSettings(context)) {
                                    onShowMessage("无法直接打开系统通知样式设置，请手动前往设置")
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("通知样式设置")
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }

                CardDivider()

                SwitchPreferenceRow(
                    icon = Icons.Rounded.Call,
                    title = "悬浮来电防偷窥",
                    subtitle = "覆盖标准悬浮来电横幅与超级岛焦点来电，未验明机主前隐藏来电人与号码",
                    checked = config.headsCallEnabled,
                    enabled = masterOn,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(headsCallEnabled = checked) }
                    },
                )

                CardDivider()

                SwitchPreferenceRow(
                    icon = Icons.Rounded.LockOpen,
                    title = "锁屏人脸展开通知",
                    subtitle = "保持锁屏界面不解锁，识别到机主后以原生动效平滑展开隐藏的敏感通知",
                    checked = config.lockscreenRevealEnabled,
                    enabled = masterOn,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(lockscreenRevealEnabled = checked) }
                    },
                )

                AnimatedVisibility(visible = config.lockscreenRevealEnabled) {
                    Column {
                        SegmentedChoiceSection(
                            title = "锁屏展开策略",
                            options = listOf(
                                SegmentedOption(
                                    value = LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF,
                                    label = "亮屏解锁一次",
                                    description = "识别机主后保持展开直至息屏，省电且流畅，适合日常查看消息",
                                ),
                                SegmentedOption(
                                    value = LockscreenRevealMode.CONTINUOUS_GUARD,
                                    label = "持续离屏回遮",
                                    description = "展开后持续复检视野；机主移开视线或检测到旁人时自动回遮",
                                ),
                            ),
                            selected = config.lockscreenRevealMode,
                            enabled = masterOn,
                            onSelected = { mode ->
                                onUpdateConfig { it.copy(lockscreenRevealMode = mode) }
                            },
                        )

                        CardDivider()

                        SwitchPreferenceRow(
                            icon = Icons.Rounded.Password,
                            title = "同步展开验证码通知",
                            subtitle = "关闭时在锁屏保持系统敏感验证码保护（Android 16/17 澎湃 OS 4+ 生效）；开启后仅验证机主独处时同步展开",
                            checked = config.lockscreenRevealOtp,
                            enabled = masterOn,
                            onCheckedChange = { checked ->
                                onUpdateConfig { it.copy(lockscreenRevealOtp = checked) }
                            },
                        )

                        CardDivider()

                        val selectedLockscreenTimeout = when {
                            config.lockscreenAuthTimeoutMs <= 6_500 -> 5_000
                            config.lockscreenAuthTimeoutMs <= 9_000 -> 8_000
                            else -> 10_000
                        }
                        SegmentedChoiceSection(
                            title = "锁屏超时休眠窗口",
                            options = listOf(
                                SegmentedOption(
                                    value = 5_000,
                                    label = "5 秒",
                                    description = "默认省电 · 亮屏 5 秒未检测到机主即休眠；超时后轻触锁屏或收到新消息会自动重新扫描",
                                ),
                                SegmentedOption(
                                    value = 8_000,
                                    label = "8 秒",
                                    description = "均衡等待 · 亮屏后持续等待 8 秒再休眠，适合稍慢拿起查看；超时后轻触或新消息可重新唤醒",
                                ),
                                SegmentedOption(
                                    value = 10_000,
                                    label = "10 秒",
                                    description = "长等待 · 亮屏后持续等待 10 秒再休眠，略增待机功耗；超时后轻触或新消息仍可重新唤醒",
                                ),
                            ),
                            selected = selectedLockscreenTimeout,
                            enabled = masterOn,
                            onSelected = { timeoutMs ->
                                onUpdateConfig { it.copy(lockscreenAuthTimeoutMs = timeoutMs) }
                            },
                        )

                        if (envSnapshot.isNativeLockscreenFaceUnlockEnabled) {
                            InlineNoticeBanner(
                                icon = Icons.Rounded.WarningAmber,
                                text = "检测到系统已启用「锁屏人脸解锁」：为避免争夺前置相机，系统原生人脸解锁运行期间本模块会自动避让。建议在安全设置中关闭人脸解锁或开启“解锁后停留在锁屏”。",
                                isWarning = true,
                            )
                        } else if (envSnapshot.lockscreenNotificationPolicy == LockscreenNotificationPolicy.DISABLED) {
                            InlineNoticeBanner(
                                icon = Icons.Rounded.WarningAmber,
                                text = "检测到系统已关闭锁屏通知显示，锁屏人脸展开功能无法生效。请前往锁屏通知设置改为「显示通知但隐藏内容」。",
                                isWarning = true,
                                actionLabel = "锁屏通知设置",
                                onAction = {
                                    if (!HyperOsDiagnostics.openLockscreenNotificationSettings(context)) {
                                        onShowMessage("无法直接打开系统锁屏通知设置")
                                    }
                                },
                            )
                        } else if (!envSnapshot.lockscreenRedactsByDefault) {
                            InlineNoticeBanner(
                                icon = Icons.Rounded.Info,
                                text = "提示：请确认系统「锁屏通知」已设为“显示通知但隐藏内容”，以获得最自然的锁屏防偷窥体验。",
                                isWarning = false,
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

        item(key = "recognition_engine") {
            SectionHeader(
                title = "端侧 AI 多人脸双检",
                subtitle = "基于系统 2D 人脸核验机主，叠加端侧 YuNet FP16 广角多人脸检测拦截旁窥",
            )
            Spacer(modifier = Modifier.height(6.dp))
            SettingsCard {
                SwitchPreferenceRow(
                    icon = Icons.Rounded.Groups,
                    title = "端侧 YuNet 多人脸防偷窥",
                    subtitle = "前置 4:3 全画幅抓拍 + 纯 Kotlin FP16 卷积推理，检测到 2 张及以上人脸时立即隐藏",
                    checked = config.multiFaceEnabled,
                    enabled = masterOn,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(multiFaceEnabled = checked) }
                    },
                )

                AnimatedVisibility(visible = config.multiFaceEnabled && masterOn) {
                    SegmentedChoiceSection(
                        title = "多人脸校验策略",
                        options = listOf(
                            SegmentedOption(
                                value = MultiFaceStrategy.STRICT,
                                label = "严格双检",
                                description = "先确认仅 1 张人脸再展开，杜绝旁人同屏瞬间泄露，安全级别最高",
                            ),
                            SegmentedOption(
                                value = MultiFaceStrategy.FAST_OPTIMISTIC,
                                label = "极速优先",
                                description = "机主通过后立即展开并紧随抓拍复核；若发现旁人则在百毫秒内快速回遮",
                            ),
                        ),
                        selected = config.multiFaceStrategy,
                        enabled = masterOn,
                        onSelected = { strategy ->
                            onUpdateConfig { it.copy(multiFaceStrategy = strategy) }
                        },
                    )
                }
            }
        }

        item(key = "app_filter") {
            SectionHeader(
                title = "分应用防护范围",
                subtitle = "作用于悬浮通知与锁屏人脸展开，悬浮来电由上方独立开关控制",
            )
            Spacer(modifier = Modifier.height(6.dp))
            SettingsCard {
                SegmentedChoiceSection(
                    title = "应用过滤模式",
                    options = listOf(
                        SegmentedOption(
                            value = AppFilterMode.ALL,
                            label = "全部应用",
                            description = "对所有应用发出的悬浮与锁屏通知统一启用防偷窥保护",
                        ),
                        SegmentedOption(
                            value = AppFilterMode.ONLY_SELECTED,
                            label = "仅保护所选",
                            description = "白名单模式：仅对下方勾选的敏感应用（如社交、金融）开启防偷窥",
                        ),
                        SegmentedOption(
                            value = AppFilterMode.EXCLUDE_SELECTED,
                            label = "排除所选",
                            description = "黑名单模式：除下方勾选应用外，其余所有应用均受防偷窥保护",
                        ),
                    ),
                    selected = config.appFilterMode,
                    enabled = masterOn,
                    onSelected = { mode ->
                        onUpdateConfig { it.copy(appFilterMode = mode) }
                    },
                )

                AnimatedVisibility(visible = config.appFilterMode != AppFilterMode.ALL) {
                    Column {
                        CardDivider()
                        val count = config.filteredPackages.size
                        val actionSubtitle = when {
                            count == 0 && config.appFilterMode == AppFilterMode.ONLY_SELECTED ->
                                "当前尚未勾选任何应用，点击选择需要重点保护的应用"
                            count == 0 ->
                                "当前未排除任何应用，点击勾选无需防偷窥的应用"
                            else ->
                                "已配置 $count 个应用，点击查看或增删"
                        }
                        ActionPreferenceRow(
                            icon = Icons.Rounded.Apps,
                            title = if (config.appFilterMode == AppFilterMode.ONLY_SELECTED) {
                                "已保护应用名单"
                            } else {
                                "已排除应用名单"
                            },
                            subtitle = actionSubtitle,
                            enabled = masterOn,
                            onClick = onOpenAppPicker,
                            trailing = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    StatusPill(
                                        text = "$count",
                                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }

        item(key = "bottom_spacer") {
            Spacer(modifier = Modifier.height(12.dp))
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
    val active = serviceState.connected
    val missingReq = serviceState.missingRequiredScopes.size
    val containerColor = when {
        !active -> MaterialTheme.colorScheme.errorContainer
        !config.masterEnabled -> MaterialTheme.colorScheme.surfaceContainerHigh
        missingReq > 0 -> MaterialTheme.colorScheme.tertiaryContainer
        else -> MaterialTheme.colorScheme.primaryContainer
    }
    val contentColor = when {
        !active -> MaterialTheme.colorScheme.onErrorContainer
        !config.masterEnabled -> MaterialTheme.colorScheme.onSurface
        missingReq > 0 -> MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.onPrimaryContainer
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 18.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = when {
                        !active -> Icons.Rounded.WarningAmber
                        config.masterEnabled -> Icons.Rounded.Shield
                        else -> Icons.Rounded.Face
                    },
                    contentDescription = null,
                    modifier = Modifier.size(28.dp),
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when {
                            !active -> "模块尚未激活"
                            !config.masterEnabled -> "防偷窥保护已暂停"
                            missingReq > 0 -> "模块已连接 · 缺少关键作用域"
                            else -> "防偷窥引擎运行中"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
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
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor.copy(alpha = 0.85f),
                    )
                }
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
                    FilledTonalButton(onClick = onNavigateDiagnostics) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (!active) "查看激活诊断" else "补全缺失作用域")
                    }
                }
            }
        }
    }
}

@Composable
private fun InlineNoticeBanner(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    isWarning: Boolean,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val bg = if (isWarning) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
    } else {
        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
    }
    val fg = if (isWarning) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        shape = RoundedCornerShape(14.dp),
        color = bg,
        contentColor = fg,
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
            }
            if (actionLabel != null && onAction != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = onAction,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text(actionLabel)
                    }
                }
            }
        }
    }
}
