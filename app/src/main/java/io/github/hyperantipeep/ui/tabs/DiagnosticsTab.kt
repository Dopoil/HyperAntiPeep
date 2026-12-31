package io.github.hyperantipeep.ui.tabs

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
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.hyperantipeep.BuildConfig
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
import io.github.hyperantipeep.ui.components.MiuixDivider
import io.github.hyperantipeep.ui.components.MiuixPageScaffold
import io.github.hyperantipeep.ui.components.StatusPill
import io.github.hyperantipeep.ui.components.StatusTone
import io.github.hyperantipeep.ui.components.resolveToneColors
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

@Composable
fun DiagnosticsTab(
    serviceState: XposedServiceState,
    envSnapshot: HyperOsEnvironmentSnapshot,
    bottomBarPadding: Dp,
    onRefresh: () -> Unit,
    onRequestMissingScopes: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current

    val subtitle = if (serviceState.connected) {
        "${serviceState.frameworkName.ifBlank { "LSPosed" }} · 作用域 ${serviceState.activeScopeCount}/${serviceState.totalScopeCount}"
    } else {
        "未检测到活跃框架"
    }

    MiuixPageScaffold(
        title = "诊断",
        subtitle = subtitle,
        actions = {
            IconButton(
                onClick = onRefresh,
                modifier = Modifier.padding(end = 8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "刷新状态",
                    tint = MiuixTheme.colorScheme.onSurface,
                )
            }
        },
    ) { innerPadding, scrollBehavior ->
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
            item(key = "framework_title") {
                SmallTitle(text = "LSPosed 框架与服务")
            }

            item(key = "framework_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                ) {
                    DiagStatusRow(
                        title = "XposedService 连接",
                        subtitle = if (serviceState.connected) {
                            "${serviceState.frameworkName} ${serviceState.frameworkVersion} (${serviceState.frameworkVersionCode}) · API ${serviceState.apiVersion}"
                        } else {
                            "未检测到活跃框架，请在 LSPosed 管理器中启用模块"
                        },
                        badgeText = if (serviceState.connected) "已连接" else "未连接",
                        tone = if (serviceState.connected) StatusTone.POSITIVE else StatusTone.ERROR,
                    )
                    MiuixDivider()
                    DiagStatusRow(
                        title = "RemotePreferences 同步",
                        subtitle = if (serviceState.remotePrefsBound) {
                            "配置修改实时广播至系统框架、系统界面与来电进程"
                        } else {
                            "当前处于本地预览缓存模式，启用模块后自动同步"
                        },
                        badgeText = if (serviceState.remotePrefsBound) "实时同步" else "本地缓存",
                        tone = if (serviceState.remotePrefsBound) StatusTone.POSITIVE else StatusTone.NEUTRAL,
                    )
                }
            }

            item(key = "scopes_title") {
                SmallTitle(text = "作用域检查 (${serviceState.activeScopeCount}/${serviceState.totalScopeCount})")
            }

            item(key = "scopes_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                ) {
                    TargetScope.entries.forEachIndexed { index, scope ->
                        if (index > 0) MiuixDivider()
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
                        MiuixDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            Button(
                                onClick = onRequestMissingScopes,
                                enabled = !serviceState.isRequestingScope,
                                colors = ButtonDefaults.buttonColorsPrimary(),
                                insideMargin = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                            ) {
                                if (serviceState.isRequestingScope) {
                                    InfiniteProgressIndicator(
                                        color = MiuixTheme.colorScheme.onPrimary,
                                        size = 16.dp,
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "正在申请作用域…",
                                        style = MiuixTheme.textStyles.footnote1,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MiuixTheme.colorScheme.onPrimary,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Rounded.Security,
                                        contentDescription = null,
                                        tint = MiuixTheme.colorScheme.onPrimary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "一键申请缺失的 ${missing.size} 项作用域",
                                        style = MiuixTheme.textStyles.footnote1,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MiuixTheme.colorScheme.onPrimary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item(key = "hyperos_env_title") {
                SmallTitle(text = "HyperOS 系统环境自检")
            }

            item(key = "hyperos_env_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                ) {
                    DiagSpecRow(
                        label = "设备型号",
                        primaryValue = envSnapshot.devicePrimaryTitle,
                        secondaryValue = envSnapshot.deviceSpecSubtitle,
                    )
                    MiuixDivider()
                    DiagSpecRow(
                        label = "系统版本",
                        primaryValue = envSnapshot.hyperOsDisplayVersion,
                        secondaryValue = envSnapshot.osSpecSubtitle,
                    )
                    MiuixDivider()

                    val (faceSubtitle, faceBadge, faceTone) = when (envSnapshot.faceRecognitionStatus) {
                        FaceRecognitionStatus.ENROLLED_READY -> Triple(
                            "已录入有效机主人脸数据，可供防偷窥引擎直接调用",
                            "已就绪",
                            StatusTone.POSITIVE,
                        )
                        FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED -> Triple(
                            "设备支持系统人脸识别，但尚未在「密码与安全」中录入人脸",
                            "未录入",
                            StatusTone.ERROR,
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
                            Triple(hint, "待激活检测", StatusTone.NEUTRAL)
                        }
                        FaceRecognitionStatus.UNAVAILABLE -> Triple(
                            "当前设备未检测到可用的系统人脸识别服务（miui_face / face）",
                            "不支持",
                            StatusTone.NEUTRAL,
                        )
                    }
                    DiagStatusRow(
                        title = "系统人脸识别",
                        subtitle = faceSubtitle,
                        badgeText = faceBadge,
                        tone = faceTone,
                    )
                    if (envSnapshot.faceRecognitionStatus == FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            Button(
                                onClick = {
                                    if (!HyperOsDiagnostics.openFaceEnrollSettings(context)) {
                                        onShowMessage("无法直接打开系统人脸录入设置，请手动前往「密码与安全」")
                                    }
                                },
                                insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = "前往录入人脸",
                                    style = MiuixTheme.textStyles.footnote1,
                                    fontWeight = FontWeight.Medium,
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                    }
                    MiuixDivider()

                    val (aonSub, aonBadge, aonTone) = when (envSnapshot.hardwareAonStatus) {
                        HardwareAonStatus.NATIVE_AON_PRESENT -> Triple(
                            "检测到本机配备原生硬件 AON 且系统已声明相关特性；本模块统一采用 2D 人脸 + YuNet 引擎以提供完整防偷窥功能",
                            "具备 AON",
                            StatusTone.POSITIVE,
                        )
                        HardwareAonStatus.FACE_2D_ONLY -> Triple(
                            "当前机型未配备或未启用原生通知 AON 硬件，本模块采用 2D 人脸与端侧 YuNet 引擎提供防护",
                            "纯 2D 机型",
                            StatusTone.NEUTRAL,
                        )
                        HardwareAonStatus.HARDWARE_AON_UNVERIFIED -> Triple(
                            "检测到本机存在 AON 系统组件，激活模块并重启后将进一步核验硬件与系统特性状态",
                            "待核验",
                            StatusTone.NEUTRAL,
                        )
                        HardwareAonStatus.UNKNOWN -> Triple(
                            "尚未连接系统框架桥接，激活模块并重启后可读取本机硬件 AON 能力探测结果",
                            "待检测",
                            StatusTone.NEUTRAL,
                        )
                    }
                    DiagStatusRow(
                        title = "原生硬件 AON 能力",
                        subtitle = aonSub,
                        badgeText = aonBadge,
                        tone = aonTone,
                    )
                    MiuixDivider()

                    val (headsUpSub, headsUpBadge, headsUpTone) = when (envSnapshot.nativeHeadsUpSwitchState) {
                        1 -> Triple(
                            "已启用系统原生防偷窥状态（heads_up_hide_sensitive_feature = 1）",
                            "已开启",
                            StatusTone.POSITIVE,
                        )
                        0 -> Triple(
                            "系统原生防偷窥开关处于关闭状态（可在通知样式设置中开启）",
                            "已关闭",
                            StatusTone.NEUTRAL,
                        )
                        else -> Triple(
                            "尚未写入系统开关项，悬浮通知到达时将自动同步初始化",
                            "未设置",
                            StatusTone.NEUTRAL,
                        )
                    }
                    DiagStatusRow(
                        title = "原生悬浮防偷窥开关",
                        subtitle = headsUpSub,
                        badgeText = headsUpBadge,
                        tone = headsUpTone,
                    )
                    MiuixDivider()

                    val (faceLockSub, faceLockBadge, faceLockTone) = when (envSnapshot.lockscreenFaceUnlockConflict) {
                        LockscreenFaceUnlockConflictState.NO_FACE_ENROLLED -> Triple(
                            "当前未录入系统人脸，不存在锁屏前置相机争夺冲突",
                            "无冲突",
                            StatusTone.NEUTRAL,
                        )
                        LockscreenFaceUnlockConflictState.DISABLED -> Triple(
                            "未开启系统锁屏人脸解锁，与本模块锁屏展开通知无相机冲突",
                            "无冲突",
                            StatusTone.POSITIVE,
                        )
                        LockscreenFaceUnlockConflictState.ENABLED_CONFLICT -> {
                            val sub = if (envSnapshot.lockscreenFaceStayOnScreen == 1) {
                                "系统已启用锁屏人脸解锁（已开启「解锁后停留在锁屏」），解锁期间模块会自动避让前摄"
                            } else {
                                "系统已启用锁屏人脸解锁，锁屏解锁期间模块会自动避让前摄"
                            }
                            Triple(sub, "已开启", StatusTone.WARNING)
                        }
                        LockscreenFaceUnlockConflictState.UNKNOWN -> Triple(
                            "未显式写入锁屏人脸解锁开关（部分系统默认开启），可按需在「密码与安全」中确认",
                            "未设置",
                            StatusTone.NEUTRAL,
                        )
                    }
                    DiagStatusRow(
                        title = "系统锁屏人脸解锁",
                        subtitle = faceLockSub,
                        badgeText = faceLockBadge,
                        tone = faceLockTone,
                    )
                    MiuixDivider()

                    val (lockPrivSub, lockPrivBadge, lockPrivTone) = when (envSnapshot.lockscreenNotificationPolicy) {
                        LockscreenNotificationPolicy.HIDE_CONTENT -> Triple(
                            "锁屏默认隐藏敏感通知内容，正视屏幕后由模块弹性展开",
                            "已隐藏",
                            StatusTone.POSITIVE,
                        )
                        LockscreenNotificationPolicy.SHOW_CONTENT -> Triple(
                            "锁屏当前直接显示通知明文，建议在系统锁屏通知设置中开启「显示通知但隐藏内容」",
                            "明文显示",
                            StatusTone.WARNING,
                        )
                        LockscreenNotificationPolicy.DISABLED -> Triple(
                            "系统已关闭锁屏通知显示，锁屏人脸展开通知不会触发",
                            "不显示通知",
                            StatusTone.WARNING,
                        )
                        LockscreenNotificationPolicy.UNKNOWN -> Triple(
                            "当前使用系统默认锁屏通知策略，可前往系统锁屏通知设置确认是否隐藏内容",
                            "系统默认",
                            StatusTone.NEUTRAL,
                        )
                    }
                    DiagStatusRow(
                        title = "锁屏通知隐私策略",
                        subtitle = lockPrivSub,
                        badgeText = lockPrivBadge,
                        tone = lockPrivTone,
                    )

                    val showNativeSwitchRuntimeAlert =
                        envSnapshot.conflictReport.runtimeSignals.hasNativeSwitchOffSkips &&
                            envSnapshot.nativeHeadsUpSwitchState == 0
                    val showConflictRiskSection =
                        envSnapshot.conflictReport.modules.isNotEmpty() ||
                            envSnapshot.conflictReport.runtimeSignals.hasImFocusAnomaly ||
                            showNativeSwitchRuntimeAlert
                    if (showConflictRiskSection) {
                        MiuixDivider()
                        ConflictRiskSection(
                            report = envSnapshot.conflictReport,
                            showNativeSwitchRuntimeAlert = showNativeSwitchRuntimeAlert,
                        )
                    }
                }
            }

            item(key = "diag_bottom_spacer") {
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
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
            tone = if (hasHighRisk) StatusTone.ERROR else StatusTone.WARNING,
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
    val (bg, fg) = resolveToneColors(StatusTone.ERROR)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = bg,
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
                    tint = fg,
                    modifier = Modifier.size(17.dp),
                )
                Text(
                    text = title,
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.SemiBold,
                    color = fg,
                )
            }
            Text(
                text = body,
                style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 19.sp),
                color = fg.copy(alpha = 0.92f),
            )
        }
    }
}

@Composable
private fun ConflictModuleCard(
    module: ConflictModuleInfo,
) {
    val severityTone = if (module.severity == ConflictSeverity.HIGH) {
        StatusTone.ERROR
    } else {
        StatusTone.WARNING
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MiuixTheme.colorScheme.surfaceContainerHigh,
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
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.SemiBold,
                        color = MiuixTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = module.packageName,
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                StatusPill(
                    text = module.severity.label,
                    tone = severityTone,
                )
            }

            Text(
                text = "关联链路：${module.domains.joinToString(" · ") { it.title }}",
                style = MiuixTheme.textStyles.footnote1,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.primary,
            )

            Text(
                text = "可能影响：${module.domains.joinToString("；") { it.impactSummary }}",
                style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 18.sp),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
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
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = primaryValue,
                style = MiuixTheme.textStyles.body1,
                fontWeight = FontWeight.SemiBold,
                color = MiuixTheme.colorScheme.onSurface,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (secondaryValue.isNotBlank()) {
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = secondaryValue,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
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
    tone: StatusTone,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 18.sp),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        StatusPill(
            text = badgeText,
            tone = tone,
        )
    }
}

@Composable
private fun ScopeStatusRow(
    scope: TargetScope,
    active: Boolean,
    runningTarget: RunningTargetInfo?,
) {
    val (_, posColor) = resolveToneColors(StatusTone.POSITIVE)
    val (_, errColor) = resolveToneColors(StatusTone.ERROR)
    val versionMismatch = runningTarget != null && isLoadedVersionOutdated(
        loadedVersionCode = runningTarget.loadedVersionCode,
        currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = if (active) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
            contentDescription = null,
            tint = when {
                active -> posColor
                scope.required -> errColor
                else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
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
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                StatusPill(
                    text = if (scope.required) "必需" else "推荐",
                    tone = StatusTone.NEUTRAL,
                )
            }
            Text(
                text = scope.packageName,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = scope.roleDescription,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            if (runningTarget != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (versionMismatch) {
                        "运行旧版本 vCode ${runningTarget.loadedVersionCode}（当前 ${BuildConfig.VERSION_CODE}），重启进程或设备后生效"
                    } else {
                        "进程运行中：${runningTarget.processName} (PID ${runningTarget.pid} · ${runningTarget.state})"
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (versionMismatch) errColor else posColor,
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        StatusPill(
            text = when {
                !active -> "未勾选"
                versionMismatch -> "待重启更新"
                else -> "已启用"
            },
            tone = when {
                versionMismatch -> StatusTone.WARNING
                active -> StatusTone.POSITIVE
                scope.required -> StatusTone.ERROR
                else -> StatusTone.NEUTRAL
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
