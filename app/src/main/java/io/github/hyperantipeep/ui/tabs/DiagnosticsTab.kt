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
import androidx.compose.material.icons.rounded.WarningAmber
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
import io.github.hyperantipeep.data.HardwareAonStatus
import io.github.hyperantipeep.data.HyperOsDiagnostics
import io.github.hyperantipeep.data.HyperOsEnvironmentSnapshot
import io.github.hyperantipeep.data.LockscreenFaceUnlockConflictState
import io.github.hyperantipeep.data.LockscreenNotificationPolicy
import io.github.hyperantipeep.diagnostics.ConflictModuleInfo
import io.github.hyperantipeep.diagnostics.ConflictSeverity
import io.github.hyperantipeep.diagnostics.DiagnosticConflictReport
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
                Text("将重置全部功能开关、调优滑块与分应用过滤名单，但不会改变 LSPosed 中的作用域勾选。")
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
                    FaceRecognitionStatus.SUPPORTED_PENDING_VERIFICATION -> {
                        val bridgeScopesReady = serviceState.connected &&
                            TargetScope.SYSTEM in serviceState.activeScopes &&
                            TargetScope.SYSTEM_UI in serviceState.activeScopes
                        val hint = if (bridgeScopesReady) {
                            "设备采用 TEE 安全人脸架构，重启设备使系统框架与系统界面加载新版桥接后可实时读取录入状态"
                        } else {
                            "设备采用 TEE 安全人脸架构，激活模块、勾选「系统框架」与「系统界面」作用域并重启后可实时读取录入状态"
                        }
                        Triple(hint, "待激活检测", BadgeTone.NEUTRAL)
                    }
                    FaceRecognitionStatus.UNAVAILABLE -> Triple(
                        "当前设备未检测到可用的系统人脸识别服务（miui_face / face）",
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
                if (envSnapshot.faceRecognitionStatus == FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 18.dp, end = 12.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            onClick = {
                                if (!HyperOsDiagnostics.openFaceEnrollSettings(context)) {
                                    onShowMessage("无法直接打开系统人脸录入设置，请手动前往「密码与安全」")
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("前往录入人脸")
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

                val (aonSub, aonBadge, aonTone) = when (envSnapshot.hardwareAonStatus) {
                    HardwareAonStatus.NATIVE_AON_PRESENT -> Triple(
                        "检测到本机配备原生硬件 AON 且系统已声明相关特性；本模块统一采用 2D 人脸 + YuNet 引擎以提供完整防偷窥功能",
                        "具备 AON",
                        BadgeTone.POSITIVE,
                    )
                    HardwareAonStatus.FACE_2D_ONLY -> Triple(
                        "当前机型未配备或未启用原生通知 AON 硬件，本模块采用 2D 人脸与端侧 YuNet 引擎提供防护",
                        "纯 2D 机型",
                        BadgeTone.NEUTRAL,
                    )
                    HardwareAonStatus.HARDWARE_AON_UNVERIFIED -> Triple(
                        "检测到本机存在 AON 系统组件，激活模块并重启后将进一步核验硬件与系统特性状态",
                        "待核验",
                        BadgeTone.NEUTRAL,
                    )
                    HardwareAonStatus.UNKNOWN -> Triple(
                        "尚未连接系统框架桥接，激活模块并重启后可读取本机硬件 AON 能力探测结果",
                        "待检测",
                        BadgeTone.NEUTRAL,
                    )
                }
                DiagStatusRow(
                    title = "原生硬件 AON 能力",
                    subtitle = aonSub,
                    badgeText = aonBadge,
                    badgeTone = aonTone,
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

                val (faceLockSub, faceLockBadge, faceLockTone) = when (envSnapshot.lockscreenFaceUnlockConflict) {
                    LockscreenFaceUnlockConflictState.NO_FACE_ENROLLED -> Triple(
                        "当前未录入系统人脸，不存在锁屏前置相机争夺冲突",
                        "无冲突",
                        BadgeTone.NEUTRAL,
                    )
                    LockscreenFaceUnlockConflictState.DISABLED -> Triple(
                        "未开启系统锁屏人脸解锁，与本模块锁屏展开通知无相机冲突",
                        "无冲突",
                        BadgeTone.POSITIVE,
                    )
                    LockscreenFaceUnlockConflictState.ENABLED_CONFLICT -> {
                        val sub = if (envSnapshot.lockscreenFaceStayOnScreen == 1) {
                            "系统已启用锁屏人脸解锁（已开启「解锁后停留在锁屏」），解锁期间模块会自动避让前摄"
                        } else {
                            "系统已启用锁屏人脸解锁，锁屏解锁期间模块会自动避让前摄"
                        }
                        Triple(sub, "已开启", BadgeTone.WARNING)
                    }
                    LockscreenFaceUnlockConflictState.UNKNOWN -> Triple(
                        "未显式写入锁屏人脸解锁开关（部分系统默认开启），可按需在「密码与安全」中确认",
                        "未设置",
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

                val (lockPrivSub, lockPrivBadge, lockPrivTone) = when (envSnapshot.lockscreenNotificationPolicy) {
                    LockscreenNotificationPolicy.HIDE_CONTENT -> Triple(
                        "锁屏默认隐藏敏感通知内容，正视屏幕后由模块弹性展开",
                        "已隐藏",
                        BadgeTone.POSITIVE,
                    )
                    LockscreenNotificationPolicy.SHOW_CONTENT -> Triple(
                        "锁屏当前直接显示通知明文，建议在系统锁屏通知设置中开启「显示通知但隐藏内容」",
                        "明文显示",
                        BadgeTone.WARNING,
                    )
                    LockscreenNotificationPolicy.DISABLED -> Triple(
                        "系统已关闭锁屏通知显示，锁屏人脸展开通知不会触发",
                        "不显示通知",
                        BadgeTone.WARNING,
                    )
                    LockscreenNotificationPolicy.UNKNOWN -> Triple(
                        "当前使用系统默认锁屏通知策略，可前往系统锁屏通知设置确认是否隐藏内容",
                        "系统默认",
                        BadgeTone.NEUTRAL,
                    )
                }
                DiagStatusRow(
                    title = "锁屏通知隐私策略",
                    subtitle = lockPrivSub,
                    badgeText = lockPrivBadge,
                    badgeTone = lockPrivTone,
                )

                val showNativeSwitchRuntimeAlert =
                    envSnapshot.conflictReport.runtimeSignals.hasNativeSwitchOffSkips &&
                        envSnapshot.nativeHeadsUpSwitchState == 0
                val showConflictRiskSection =
                    envSnapshot.conflictReport.modules.isNotEmpty() ||
                        envSnapshot.conflictReport.runtimeSignals.hasImFocusAnomaly ||
                        showNativeSwitchRuntimeAlert
                if (showConflictRiskSection) {
                    CardDivider()
                    ConflictRiskSection(
                        report = envSnapshot.conflictReport,
                        showNativeSwitchRuntimeAlert = showNativeSwitchRuntimeAlert,
                    )
                }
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
private fun ConflictRiskSection(
    report: DiagnosticConflictReport,
    showNativeSwitchRuntimeAlert: Boolean,
) {
    val runtime = report.runtimeSignals
    val totalCount = report.modules.size +
        (if (runtime.hasImFocusAnomaly) 1 else 0) +
        (if (showNativeSwitchRuntimeAlert) 1 else 0)
    val hasHighRisk = report.modules.any { it.severity == ConflictSeverity.HIGH } ||
        runtime.hasImFocusAnomaly

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 14.dp),
    ) {
        DiagStatusRow(
            title = "LSPosed 同链路冲突风险",
            subtitle = "已检测到以下已安装且关联相同系统接口的模块或运行期跳过信号；若在 LSPosed 中启用对应功能，可能影响本模块表现，请按需排查取舍。",
            badgeText = "发现 $totalCount 项",
            badgeTone = if (hasHighRisk) BadgeTone.ERROR else BadgeTone.WARNING,
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (runtime.hasImFocusAnomaly) {
                RuntimeAlertCard(
                    title = "运行期实测 · 聊天通知被转为焦点/超级岛通知",
                    body = "本模块运行期间检测到来自 ${runtime.lastImFocusPackage} 的悬浮通知被标记为焦点/超级岛通知并跳过防偷窥（累计 ${runtime.imFocusSkipCount} 次）。建议检查第三方超级岛或焦点通知转发类模块是否开启了对该应用的转发。",
                )
            }

            if (showNativeSwitchRuntimeAlert) {
                RuntimeAlertCard(
                    title = "运行期实测 · 原生防偷窥开关关闭导致跳过",
                    body = "本模块运行期间有 ${runtime.nativeSwitchOffSkipCount} 次悬浮通知因系统原生「通知防偷窥」开关处于关闭状态而被跳过，请前往「通知样式设置」开启。",
                )
            }

            report.modules.forEach { module ->
                ConflictModuleCard(module = module)
            }
        }
    }
}

@Composable
private fun RuntimeAlertCard(
    title: String,
    body: String,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(17.dp),
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                lineHeight = 19.sp,
                color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.92f),
            )
        }
    }
}

@Composable
private fun ConflictModuleCard(
    module: ConflictModuleInfo,
) {
    val isHigh = module.severity == ConflictSeverity.HIGH
    val pillContainer = if (isHigh) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val pillContent = if (isHigh) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = module.appLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = module.packageName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                StatusPill(
                    text = module.severity.label,
                    containerColor = pillContainer,
                    contentColor = pillContent,
                )
            }

            Text(
                text = "关联链路：${module.domains.joinToString(" · ") { it.title }}",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
            )

            Text(
                text = "可能影响：${module.domains.joinToString("；") { it.impactSummary }}",
                style = MaterialTheme.typography.bodySmall,
                lineHeight = 19.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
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
                val versionMismatch = isLoadedVersionOutdated(
                    loadedVersionCode = runningTarget.loadedVersionCode,
                    currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (versionMismatch) {
                        "运行旧版本 vCode ${runningTarget.loadedVersionCode}（当前 ${BuildConfig.VERSION_CODE}），重启进程或设备后生效"
                    } else {
                        "进程运行中：${runningTarget.processName} (PID ${runningTarget.pid} · ${runningTarget.state})"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (versionMismatch) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.tertiary
                    },
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        val versionMismatch = runningTarget != null && isLoadedVersionOutdated(
            loadedVersionCode = runningTarget.loadedVersionCode,
            currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
        )
        StatusPill(
            text = when {
                !active -> "未勾选"
                versionMismatch -> "待重启更新"
                else -> "已启用"
            },
            containerColor = when {
                versionMismatch -> MaterialTheme.colorScheme.secondaryContainer
                active -> MaterialTheme.colorScheme.tertiaryContainer
                scope.required -> MaterialTheme.colorScheme.errorContainer
                else -> MaterialTheme.colorScheme.surfaceContainerHighest
            },
            contentColor = when {
                versionMismatch -> MaterialTheme.colorScheme.onSecondaryContainer
                active -> MaterialTheme.colorScheme.onTertiaryContainer
                scope.required -> MaterialTheme.colorScheme.onErrorContainer
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

internal fun isLoadedVersionOutdated(
    loadedVersionCode: Long,
    currentVersionCode: Long,
): Boolean {
    return loadedVersionCode > 0L && loadedVersionCode != currentVersionCode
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
