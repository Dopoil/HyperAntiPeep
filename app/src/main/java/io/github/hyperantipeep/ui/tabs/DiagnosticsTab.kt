package io.github.hyperantipeep.ui.tabs

import android.content.Intent
import android.net.Uri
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
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.hyperantipeep.BuildConfig
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.TargetScope
import io.github.hyperantipeep.data.FaceRecognitionStatus
import io.github.hyperantipeep.data.HyperOsEnvironmentSnapshot
import io.github.hyperantipeep.service.RunningTargetInfo
import io.github.hyperantipeep.service.XposedServiceState
import io.github.hyperantipeep.ui.components.ActionPreferenceRow
import io.github.hyperantipeep.ui.components.CardDivider
import io.github.hyperantipeep.ui.components.SectionHeader
import io.github.hyperantipeep.ui.components.SettingsCard
import io.github.hyperantipeep.ui.components.StatusPill
import io.github.hyperantipeep.ui.components.SwitchPreferenceRow

private const val GITHUB_REPO_URL = "https://github.com/Dopoil/HyperAntiPeep"

@Composable
fun DiagnosticsTab(
    config: ConfigSnapshot,
    serviceState: XposedServiceState,
    envSnapshot: HyperOsEnvironmentSnapshot,
    onRefresh: () -> Unit,
    onRequestMissingScopes: () -> Unit,
    onUpdateConfig: ((ConfigSnapshot) -> ConfigSnapshot) -> Unit,
    onResetDefaults: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    var showResetDialog by remember { mutableStateOf(false) }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text("恢复默认配置？") },
            text = {
                Text("将重置全部功能开关、识别后端模式、调优滑块与分应用过滤名单，但不会改变 LSPosed 中的作用域勾选。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        onResetDefaults()
                    },
                ) {
                    Text("确认重置")
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text("取消")
                }
            },
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "framework_card") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionHeader(
                    title = "LSPosed 框架与服务",
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = onRefresh,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("刷新")
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            SettingsCard {
                DiagStatusRow(
                    title = "XposedService 连接",
                    subtitle = if (serviceState.connected) {
                        "${serviceState.frameworkName} ${serviceState.frameworkVersion} (${serviceState.frameworkVersionCode}) · API ${serviceState.apiVersion}"
                    } else {
                        "未检测到活跃框架，请在 LSPosed 管理器中启用模块"
                    },
                    badgeText = if (serviceState.connected) "已连接" else "未连接",
                    badgeTone = if (serviceState.connected) BadgeTone.POSITIVE else BadgeTone.ERROR,
                )
                CardDivider()
                DiagStatusRow(
                    title = "RemotePreferences 同步",
                    subtitle = if (serviceState.remotePrefsBound) {
                        "配置修改实时广播至系统框架、系统界面与来电进程"
                    } else {
                        "当前处于本地预览缓存模式，启用模块后自动同步"
                    },
                    badgeText = if (serviceState.remotePrefsBound) "实时同步" else "本地缓存",
                    badgeTone = if (serviceState.remotePrefsBound) BadgeTone.POSITIVE else BadgeTone.NEUTRAL,
                )
            }
        }

        item(key = "scopes_card") {
            SectionHeader(
                title = "作用域检查 (${serviceState.activeScopeCount}/${serviceState.totalScopeCount})",
                subtitle = "首次启用「系统框架」作用域后需重启设备一次以激活安全中继通道",
            )
            Spacer(modifier = Modifier.height(6.dp))
            SettingsCard {
                TargetScope.entries.forEachIndexed { index, scope ->
                    if (index > 0) CardDivider()
                    val isActive = scope in serviceState.activeScopes
                    val matchedTarget = findRunningTargetForScope(scope, serviceState.runningTargets)
                    ScopeStatusRow(
                        scope = scope,
                        active = isActive,
                        runningTarget = matchedTarget,
                    )
                }

                val missing = serviceState.missingAllScopes
                if (serviceState.connected && missing.isNotEmpty()) {
                    CardDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        Button(
                            onClick = onRequestMissingScopes,
                            enabled = !serviceState.isRequestingScope,
                        ) {
                            if (serviceState.isRequestingScope) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("正在申请作用域…")
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.Security,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("一键申请缺失的 ${missing.size} 项作用域")
                            }
                        }
                    }
                }
            }
        }

        item(key = "hyperos_env") {
            SectionHeader(
                title = "HyperOS 系统环境自检",
                subtitle = "探测机型规格、系统版本与人脸/锁屏策略，辅助排查潜在冲突",
            )
            Spacer(modifier = Modifier.height(6.dp))
            SettingsCard {
                DiagSpecRow(
                    label = "设备型号",
                    primaryValue = envSnapshot.devicePrimaryTitle,
                    secondaryValue = envSnapshot.deviceSpecSubtitle,
                )
                CardDivider()
                DiagSpecRow(
                    label = "系统版本",
                    primaryValue = envSnapshot.hyperOsDisplayVersion,
                    secondaryValue = envSnapshot.osSpecSubtitle,
                )
                CardDivider()

                val (faceSubtitle, faceBadge, faceTone) = when (envSnapshot.faceRecognitionStatus) {
                    FaceRecognitionStatus.ENROLLED_READY -> Triple(
                        "已录入有效机主人脸数据，可供防偷窥引擎直接调用",
                        "已就绪",
                        BadgeTone.POSITIVE,
                    )
                    FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED -> Triple(
                        "设备支持系统人脸识别，但尚未在「密码与安全」中录入人脸",
                        "未录入",
                        BadgeTone.ERROR,
                    )
                    FaceRecognitionStatus.UNAVAILABLE -> Triple(
                        "未检测到系统人脸识别组件（com.miui.face）",
                        "不支持",
                        BadgeTone.NEUTRAL,
                    )
                }
                DiagStatusRow(
                    title = "系统人脸识别",
                    subtitle = faceSubtitle,
                    badgeText = faceBadge,
                    badgeTone = faceTone,
                )
                CardDivider()

                val (headsUpSub, headsUpBadge, headsUpTone) = when (envSnapshot.nativeHeadsUpSwitchState) {
                    1 -> Triple(
                        "已启用系统原生防偷窥状态（heads_up_hide_sensitive_feature = 1）",
                        "已开启",
                        BadgeTone.POSITIVE,
                    )
                    0 -> Triple(
                        "系统原生防偷窥开关处于关闭状态（可在通知样式设置中开启）",
                        "已关闭",
                        BadgeTone.NEUTRAL,
                    )
                    else -> Triple(
                        "尚未写入系统开关项，悬浮通知到达时将自动同步初始化",
                        "未设置",
                        BadgeTone.NEUTRAL,
                    )
                }
                DiagStatusRow(
                    title = "原生悬浮防偷窥开关",
                    subtitle = headsUpSub,
                    badgeText = headsUpBadge,
                    badgeTone = headsUpTone,
                )
                CardDivider()

                val (faceLockSub, faceLockBadge, faceLockTone) = when (envSnapshot.nativeLockscreenFaceUnlockState) {
                    1 -> Triple(
                        "系统已启用锁屏人脸解锁，锁屏解锁期间模块会自动避让前摄",
                        "已开启",
                        BadgeTone.WARNING,
                    )
                    0 -> Triple(
                        "未开启系统锁屏人脸解锁，与本模块锁屏展开通知无相机冲突",
                        "无冲突",
                        BadgeTone.POSITIVE,
                    )
                    else -> Triple(
                        "未读取到锁屏人脸解锁状态，可按需检查系统安全设置",
                        "未知",
                        BadgeTone.NEUTRAL,
                    )
                }
                DiagStatusRow(
                    title = "系统锁屏人脸解锁",
                    subtitle = faceLockSub,
                    badgeText = faceLockBadge,
                    badgeTone = faceLockTone,
                )
                CardDivider()

                val (lockPrivSub, lockPrivBadge, lockPrivTone) = if (envSnapshot.lockscreenRedactsByDefault) {
                    Triple(
                        "锁屏默认隐藏敏感通知内容，正视屏幕后由模块弹性展开",
                        "已隐藏",
                        BadgeTone.POSITIVE,
                    )
                } else {
                    Triple(
                        "锁屏当前未默认隐藏通知内容，建议在系统锁屏通知设置中开启隐藏",
                        "明文显示",
                        BadgeTone.NEUTRAL,
                    )
                }
                DiagStatusRow(
                    title = "锁屏通知隐私策略",
                    subtitle = lockPrivSub,
                    badgeText = lockPrivBadge,
                    badgeTone = lockPrivTone,
                )
            }
        }

        item(key = "maintenance") {
            SectionHeader(
                title = "调试与维护",
                subtitle = "问题排查日志与默认参数重置",
            )
            Spacer(modifier = Modifier.height(6.dp))
            SettingsCard {
                SwitchPreferenceRow(
                    icon = Icons.Rounded.BugReport,
                    title = "详细调试日志",
                    subtitle = "向 LSPosed 日志输出识别耗时、相机状态、YuNet 人脸计数与 Hook 命中详情，日常使用建议关闭",
                    checked = config.debugLog,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(debugLog = checked) }
                    },
                )
                CardDivider()
                ActionPreferenceRow(
                    icon = Icons.Rounded.RestartAlt,
                    title = "恢复默认配置",
                    subtitle = "将所有开关、时序调优与分应用名单恢复为出厂推荐值",
                    onClick = { showResetDialog = true },
                )
            }
        }

        item(key = "about") {
            SectionHeader(
                title = "关于澎湃防偷窥 Pro",
                subtitle = "开源免费 · 面向小米澎湃 OS 深度构建",
            )
            Spacer(modifier = Modifier.height(6.dp))
            SettingsCard {
                AboutKeyValueRow("版本号", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                CardDivider()
                AboutKeyValueRow("模块包名", BuildConfig.APPLICATION_ID)
                CardDivider()
                AboutKeyValueRow("作者维护", "酷安 @Aharon")
                CardDivider()
                AboutKeyValueRow("GitHub", "@Dopoil")
                CardDivider()
                AboutKeyValueRow("开源协议", "GNU GPL v3.0")
                CardDivider()
                AboutKeyValueRow("框架规范", "libxposed API 101 / 102")
                CardDivider()
                AboutKeyValueRow("端侧 AI 模型", "OpenCV YuNet (MIT)")

                Spacer(modifier = Modifier.height(10.dp))

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        AboutNoticeBlock(
                            title = "项目简介",
                            body = "由「酷安 @Aharon」面向小米澎湃 OS 原生构建，提供 2D 人脸与端侧 YuNet AI 多人脸双检、悬浮通知防偷窥、锁屏人脸展开通知、悬浮来电防偷窥与 Material 3 控制台。",
                        )
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                        )
                        AboutNoticeBlock(
                            title = "开源与第三方声明",
                            body = "本项目遵循 GNU GPL v3.0 协议开源；内置 YuNet 人脸检测模型权重源自 OpenCV Zoo（MIT 协议，详见仓库 THIRD_PARTY_NOTICES.md）。",
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                FilledTonalButton(
                    onClick = {
                        runCatching {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_REPO_URL)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        }.onFailure {
                            onShowMessage("无法打开外部链接，请手动访问 $GITHUB_REPO_URL")
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "访问 GitHub 开源仓库",
                        maxLines = 1,
                    )
                }
            }
        }

        item(key = "bottom_spacer") {
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

private enum class BadgeTone {
    POSITIVE,
    WARNING,
    ERROR,
    NEUTRAL,
}

@Composable
private fun DiagSpecRow(
    label: String,
    primaryValue: String,
    secondaryValue: String,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = primaryValue,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (secondaryValue.isNotBlank()) {
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = secondaryValue,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.End,
            )
        }
    }
}

@Composable
private fun DiagStatusRow(
    title: String,
    subtitle: String,
    badgeText: String,
    badgeTone: BadgeTone,
) {
    val (container, content) = when (badgeTone) {
        BadgeTone.POSITIVE -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        BadgeTone.WARNING -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        BadgeTone.ERROR -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        BadgeTone.NEUTRAL -> MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        StatusPill(
            text = badgeText,
            containerColor = container,
            contentColor = content,
        )
    }
}

@Composable
private fun AboutKeyValueRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AboutNoticeBlock(
    title: String,
    body: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = body,
            style = MaterialTheme.typography.bodySmall,
            lineHeight = 19.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ScopeStatusRow(
    scope: TargetScope,
    active: Boolean,
    runningTarget: RunningTargetInfo?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = if (active) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
            contentDescription = null,
            tint = if (active) {
                MaterialTheme.colorScheme.tertiary
            } else if (scope.required) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier
                .padding(top = 2.dp)
                .size(20.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = scope.displayName,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                StatusPill(
                    text = if (scope.required) "必需" else "推荐",
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = scope.packageName,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = scope.roleDescription,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (runningTarget != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "进程运行中：${runningTarget.processName} (PID ${runningTarget.pid} · ${runningTarget.state})",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        StatusPill(
            text = if (active) "已启用" else "未勾选",
            containerColor = if (active) {
                MaterialTheme.colorScheme.tertiaryContainer
            } else if (scope.required) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHighest
            },
            contentColor = if (active) {
                MaterialTheme.colorScheme.onTertiaryContainer
            } else if (scope.required) {
                MaterialTheme.colorScheme.onErrorContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

private fun findRunningTargetForScope(
    scope: TargetScope,
    targets: List<RunningTargetInfo>,
): RunningTargetInfo? {
    return targets.firstOrNull { info ->
        val proc = info.processName
        when (scope) {
            TargetScope.SYSTEM -> proc == "system_server" || proc == "android" || proc == "system"
            else -> proc == scope.packageName || proc.startsWith("${scope.packageName}:")
        }
    }
}
