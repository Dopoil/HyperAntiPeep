package io.github.hyperantipeep.ui.tabs

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.hyperantipeep.config.AntiPeepConfig
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.LowLightFillMode
import io.github.hyperantipeep.config.TuningPreset
import io.github.hyperantipeep.ui.components.MiuixDivider
import io.github.hyperantipeep.ui.components.MiuixNoticeBanner
import io.github.hyperantipeep.ui.components.MiuixPageScaffold
import io.github.hyperantipeep.ui.components.MiuixSliderPreferenceRow
import io.github.hyperantipeep.ui.components.StatusPill
import io.github.hyperantipeep.ui.components.StatusTone
import io.github.hyperantipeep.ui.components.resolveToneColors
import io.github.hyperantipeep.ui.theme.LocalGlassBackdrop
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

@Composable
fun StrategyTab(
    config: ConfigSnapshot,
    bottomBarPadding: Dp,
    onUpdateConfig: ((ConfigSnapshot) -> ConfigSnapshot) -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val activePreset = config.matchingPreset()
    val enabled = config.masterEnabled
    val backdrop = LocalGlassBackdrop.current
    var previewFillBrightness by remember(config.lowLightFillMaxBrightness) {
        mutableIntStateOf(config.lowLightFillMaxBrightness)
    }

    val fillModeItems = remember {
        listOf(
            "仅锁屏",
            "锁屏与悬浮",
            "关闭",
        )
    }

    val presetSubtitle = when (activePreset) {
        TuningPreset.FAST -> "当前预设：极速响应"
        TuningPreset.BALANCED -> "当前预设：均衡推荐"
        TuningPreset.POWER_SAVING -> "当前预设：省电优先"
        null -> "当前预设：自定义参数"
    }

    MiuixPageScaffold(
        title = "调优",
        subtitle = presetSubtitle,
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
            item(key = "presets_title") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(end = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    SmallTitle(
                        text = "一键响应预设",
                        modifier = Modifier.weight(1f),
                    )
                    StatusPill(
                        text = when (activePreset) {
                            TuningPreset.FAST -> "极速"
                            TuningPreset.BALANCED -> "均衡"
                            TuningPreset.POWER_SAVING -> "省电"
                            null -> "自定义"
                        },
                        tone = StatusTone.ACCENT,
                    )
                }
            }

            item(key = "presets_row") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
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

            item(key = "low_light_title") {
                SmallTitle(text = "极暗光识别优化")
            }

            item(key = "low_light_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                ) {
                    val selectedFillIdx = when (config.lowLightFillMode) {
                        LowLightFillMode.LOCKSCREEN_ONLY -> 0
                        LowLightFillMode.LOCKSCREEN_AND_HEADS_UP -> 1
                        LowLightFillMode.OFF -> 2
                    }
                    GlassDropdownPreference(
                        title = "屏幕补光",
                        summary = when (config.lowLightFillMode) {
                            LowLightFillMode.LOCKSCREEN_ONLY ->
                                "默认推荐 · 极暗光（< 5 lux）锁屏验脸时渐进抬升屏幕亮度，轻触暗屏可手动重扫"
                            LowLightFillMode.LOCKSCREEN_AND_HEADS_UP ->
                                "锁屏与悬浮通知在极暗光下均启用渐进屏幕补光，亮室绝不误触发"
                            LowLightFillMode.OFF ->
                                "关闭屏幕补光；底层暗光曝光延展、Camera2 +EV 与 YuNet 自适应增强仍保持开启"
                        },
                        items = fillModeItems,
                        selectedIndex = selectedFillIdx,
                        enabled = enabled,
                        backdrop = backdrop,
                        onSelectedIndexChange = { idx ->
                            val next = when (idx) {
                                0 -> LowLightFillMode.LOCKSCREEN_ONLY
                                1 -> LowLightFillMode.LOCKSCREEN_AND_HEADS_UP
                                else -> LowLightFillMode.OFF
                            }
                            onUpdateConfig { it.copy(lowLightFillMode = next) }
                        },
                    )

                    AnimatedVisibility(visible = config.lowLightFillMode != LowLightFillMode.OFF) {
                        Column {
                            MiuixDivider()
                            MiuixSliderPreferenceRow(
                                title = "补光亮度上限",
                                summary = "从当前屏幕亮度平滑爬升至上限，验明机主瞬间停升并无感恢复原亮度",
                                value = config.lowLightFillMaxBrightness,
                                valueRange = AntiPeepConfig.LOW_LIGHT_FILL_BRIGHTNESS_RANGE,
                                stepSize = 1,
                                unit = "%",
                                enabled = enabled,
                                showStepTicks = false,
                                pillToneForValue = { v ->
                                    if (v > AntiPeepConfig.LOW_LIGHT_FILL_HIGH_BRIGHTNESS_WARNING_THRESHOLD) {
                                        StatusTone.WARNING
                                    } else {
                                        StatusTone.ACCENT
                                    }
                                },
                                onValuePreview = { previewFillBrightness = it },
                                onValueCommitted = { next ->
                                    onUpdateConfig { it.copy(lowLightFillMaxBrightness = next) }
                                },
                            )

                            AnimatedVisibility(
                                visible = previewFillBrightness >
                                    AntiPeepConfig.LOW_LIGHT_FILL_HIGH_BRIGHTNESS_WARNING_THRESHOLD,
                            ) {
                                MiuixNoticeBanner(
                                    icon = Icons.Rounded.WarningAmber,
                                    text = "高亮度护眼提醒：当前上限超过 65%，在全黑环境下可能瞬间刺眼或引发眼部不适，仅建议贴深色防窥膜或远距场景按需调高。虽已启用渐进爬坡与认出即停，但由此产生的视觉刺激需由用户自行评估承担。",
                                    tone = StatusTone.WARNING,
                                    modifier = Modifier.padding(bottom = 4.dp),
                                )
                            }

                            MiuixDivider()
                            SwitchPreference(
                                title = "暖白柔光环",
                                summary = "深色壁纸或深色模式推荐开启，主动点亮屏边补光；浅色壁纸可关闭，仅抬升屏幕亮度",
                                checked = config.lowLightHaloEnabled,
                                enabled = enabled,
                                onCheckedChange = { checked ->
                                    onUpdateConfig { it.copy(lowLightHaloEnabled = checked) }
                                },
                            )

                            AnimatedVisibility(visible = config.lowLightHaloEnabled) {
                                Column {
                                    MiuixDivider()
                                    MiuixSliderPreferenceRow(
                                        title = "柔光环宽度",
                                        summary = "四周贴合屏边的暖白光带物理宽度，随亮度爬坡柔和入场并自适应各尺寸屏幕",
                                        value = config.lowLightHaloWidthDp,
                                        valueRange = AntiPeepConfig.LOW_LIGHT_HALO_WIDTH_DP_RANGE,
                                        stepSize = 1,
                                        unit = "dp",
                                        enabled = enabled,
                                        showStepTicks = false,
                                        onValueCommitted = { next ->
                                            onUpdateConfig { it.copy(lowLightHaloWidthDp = next) }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item(key = "timing_sliders_title") {
                SmallTitle(text = "精细时序调优")
            }

            item(key = "timing_sliders_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                ) {
                    MiuixSliderPreferenceRow(
                        title = "持续复检周期",
                        summary = "机主确认后触发下一轮注视复检的基础间隔；越小越灵敏，越大越省电",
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

                    MiuixDivider()

                    MiuixSliderPreferenceRow(
                        title = "指数退避上限",
                        summary = "连续识别失败或无人注视时，复检间隔逐步拉长至该上限以降低发热（不低于复检周期）",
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

                    MiuixDivider()

                    MiuixSliderPreferenceRow(
                        title = "离屏回遮宽限",
                        summary = "机主短暂移开视线或低头眨眼时的容忍缓冲，防止横幅高频闪烁；旁人窥视零宽限秒藏",
                        value = config.hideGraceMs,
                        valueRange = AntiPeepConfig.HIDE_GRACE_RANGE,
                        stepSize = 100,
                        unit = "ms",
                        enabled = enabled,
                        onValueCommitted = { next ->
                            onUpdateConfig { it.copy(hideGraceMs = next) }
                        },
                    )

                    MiuixDivider()

                    MiuixSliderPreferenceRow(
                        title = "首次验证超时",
                        summary = "正常光线下单次 2D 人脸请求的最长等待时长；极暗光下将自动放宽至 4000ms",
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

            item(key = "behavior_summary_title") {
                SmallTitle(text = "当前运行特征")
            }

            item(key = "behavior_summary_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    val haloDesc = if (config.lowLightHaloEnabled) {
                        "暖白柔光环 ${config.lowLightHaloWidthDp} dp"
                    } else {
                        "纯屏幕亮度爬坡"
                    }
                    val fillDesc = when (config.lowLightFillMode) {
                        LowLightFillMode.OFF -> "关闭屏幕补光（仅启用底层暗光曝光与 YuNet 自适应增强）"
                        LowLightFillMode.LOCKSCREEN_ONLY ->
                            "仅锁屏渐进补光（上限 ${config.lowLightFillMaxBrightness}%，$haloDesc）"
                        LowLightFillMode.LOCKSCREEN_AND_HEADS_UP ->
                            "锁屏与悬浮渐进补光（上限 ${config.lowLightFillMaxBrightness}%，$haloDesc）"
                    }
                    Text(
                        text = buildString {
                            append("• 首次唤醒将在 ${config.initialTimeoutMs} ms 内完成机主核验（极暗光自动延展至 3400 ms）；\n")
                            append("• 展开后按 ${config.recheckIntervalMs} ms → ${config.backoffMaxMs} ms 动态退避复检；\n")
                            append("• 视线短暂离开宽限 ${config.hideGraceMs} ms 后自动回遮，多人脸窥视零宽限瞬时隐藏；\n")
                            append("• 极暗光补光策略：$fillDesc。")
                        },
                        style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 20.sp),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }

            item(key = "strategy_bottom_spacer") {
                Spacer(modifier = Modifier.height(12.dp))
            }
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
    val (accentBg, accentFg) = resolveToneColors(StatusTone.ACCENT)
    val bg = if (selected) accentBg else MiuixTheme.colorScheme.surfaceContainer
    val fg = if (selected) accentFg else MiuixTheme.colorScheme.onSurface
    val border = if (selected) {
        BorderStroke(1.5.dp, MiuixTheme.colorScheme.primary)
    } else {
        BorderStroke(0.8.dp, MiuixTheme.colorScheme.dividerLine)
    }

    Surface(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.5f)
            .clickable(enabled = enabled, onClick = onClick),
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
                    tint = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = title,
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.SemiBold,
                    color = fg,
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = caption,
                style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 16.sp),
                color = if (selected) {
                    fg.copy(alpha = 0.85f)
                } else {
                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                },
            )
        }
    }
}
