package io.github.hyperantipeep.ui.tabs

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.hyperantipeep.config.AntiPeepConfig
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.TuningPreset
import io.github.hyperantipeep.ui.components.CardDivider
import io.github.hyperantipeep.ui.components.SectionHeader
import io.github.hyperantipeep.ui.components.SettingsCard
import io.github.hyperantipeep.ui.components.SliderPreferenceRow
import io.github.hyperantipeep.ui.components.StatusPill

@Composable
fun StrategyTab(
    config: ConfigSnapshot,
    onUpdateConfig: ((ConfigSnapshot) -> ConfigSnapshot) -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val activePreset = config.matchingPreset()
    val enabled = config.masterEnabled

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "presets") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionHeader(
                    title = "一键响应预设",
                    subtitle = "在识别速度、防抖稳定性与前置相机功耗之间快速切换",
                    modifier = Modifier.weight(1f),
                )
                StatusPill(
                    text = when (activePreset) {
                        TuningPreset.FAST -> "极速"
                        TuningPreset.BALANCED -> "均衡"
                        TuningPreset.POWER_SAVING -> "省电"
                        null -> "自定义"
                    },
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PresetTile(
                    icon = Icons.Rounded.Bolt,
                    title = "极速响应",
                    caption = "350ms 复检\n900ms 回遮",
                    selected = activePreset == TuningPreset.FAST,
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onUpdateConfig { it.withPreset(TuningPreset.FAST) }
                        onShowMessage("已应用「极速响应」预设")
                    },
                )
                PresetTile(
                    icon = Icons.Rounded.Tune,
                    title = "均衡推荐",
                    caption = "600ms 复检\n1200ms 回遮",
                    selected = activePreset == TuningPreset.BALANCED,
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onUpdateConfig { it.withPreset(TuningPreset.BALANCED) }
                        onShowMessage("已应用「均衡推荐」预设")
                    },
                )
                PresetTile(
                    icon = Icons.Rounded.BatteryChargingFull,
                    title = "省电优先",
                    caption = "1000ms 复检\n1600ms 回遮",
                    selected = activePreset == TuningPreset.POWER_SAVING,
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onUpdateConfig { it.withPreset(TuningPreset.POWER_SAVING) }
                        onShowMessage("已应用「省电优先」预设")
                    },
                )
            }
        }

        item(key = "timing_sliders") {
            SectionHeader(
                title = "精细时序调优",
                subtitle = "拖动松手后自动写入 RemotePreferences，下一次识别会话即刻生效",
            )
            Spacer(modifier = Modifier.height(6.dp))
            SettingsCard {
                SliderPreferenceRow(
                    title = "持续复检周期",
                    subtitle = "机主确认后触发下一轮注视复检的基础间隔；越小越灵敏，越大越省电",
                    value = config.recheckIntervalMs,
                    valueRange = AntiPeepConfig.RECHECK_RANGE,
                    stepSize = 50,
                    unit = "ms",
                    enabled = enabled,
                    onValueCommitted = { next ->
                        onUpdateConfig {
                            it.copy(
                                recheckIntervalMs = next,
                                backoffMaxMs = maxOf(it.backoffMaxMs, next),
                            )
                        }
                    },
                )

                CardDivider()

                SliderPreferenceRow(
                    title = "指数退避上限",
                    subtitle = "连续识别失败或无人注视时，复检间隔逐步拉长至该上限以降低发热（不低于复检周期）",
                    value = config.backoffMaxMs,
                    valueRange = AntiPeepConfig.BACKOFF_MAX_RANGE,
                    stepSize = 50,
                    unit = "ms",
                    enabled = enabled,
                    onValueCommitted = { next ->
                        onUpdateConfig {
                            it.copy(backoffMaxMs = maxOf(next, it.recheckIntervalMs))
                        }
                    },
                )

                CardDivider()

                SliderPreferenceRow(
                    title = "离屏回遮宽限",
                    subtitle = "机主短暂移开视线或低头眨眼时的容忍缓冲，防止横幅内容高频闪烁；检测到旁人时不受此延迟限制",
                    value = config.hideGraceMs,
                    valueRange = AntiPeepConfig.HIDE_GRACE_RANGE,
                    stepSize = 100,
                    unit = "ms",
                    enabled = enabled,
                    onValueCommitted = { next ->
                        onUpdateConfig { it.copy(hideGraceMs = next) }
                    },
                )

                CardDivider()

                SliderPreferenceRow(
                    title = "首次验证超时",
                    subtitle = "单次 2D 人脸识别请求等待硬件返回的最长时长；超时后进入退避复检",
                    value = config.initialTimeoutMs,
                    valueRange = AntiPeepConfig.INITIAL_TIMEOUT_RANGE,
                    stepSize = 100,
                    unit = "ms",
                    enabled = enabled,
                    onValueCommitted = { next ->
                        onUpdateConfig { it.copy(initialTimeoutMs = next) }
                    },
                )
            }
        }

        item(key = "behavior_summary") {
            SettingsCard(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                    Text(
                        text = "当前运行特征",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = buildString {
                            append("• 首次唤醒将在 ")
                            append(config.initialTimeoutMs)
                            append(" ms 内完成机主核验；\n")
                            append("• 展开后按 ")
                            append(config.recheckIntervalMs)
                            append(" ms → ")
                            append(config.backoffMaxMs)
                            append(" ms 动态退避复检；\n")
                            append("• 视线短暂离开宽限 ")
                            append(config.hideGraceMs)
                            append(" ms 后自动回遮，多人脸窥视则零宽限瞬时隐藏。")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item(key = "bottom_spacer") {
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun PresetTile(
    icon: ImageVector,
    title: String,
    caption: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val bg = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val fg = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val border = if (selected) {
        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }

    Surface(
        modifier = modifier.clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = bg,
        contentColor = fg,
        border = border,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.Start,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = caption,
                style = MaterialTheme.typography.bodySmall,
                color = fg.copy(alpha = 0.78f),
            )
        }
    }
}
