package io.github.hyperantipeep.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.hyperantipeep.ui.theme.LocalIsDarkUi
import io.github.hyperantipeep.ui.theme.LocalUiAppearance
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.roundToInt

enum class StatusTone {
    POSITIVE,
    WARNING,
    ERROR,
    ACCENT,
    NEUTRAL,
}

@Composable
fun resolveToneColors(tone: StatusTone): Pair<Color, Color> {
    val isDark = LocalIsDarkUi.current
    val cs = MiuixTheme.colorScheme
    return when (tone) {
        StatusTone.POSITIVE -> if (isDark) {
            Color(0xFF123522) to Color(0xFF6FE89A)
        } else {
            Color(0xFFDDF6E6) to Color(0xFF0E7C3E)
        }

        StatusTone.WARNING -> if (isDark) {
            Color(0xFF3A280B) to Color(0xFFFFC566)
        } else {
            Color(0xFFFFF0D6) to Color(0xFFA86400)
        }

        StatusTone.ERROR -> if (isDark) {
            Color(0xFF3B1211) to Color(0xFFFF8E88)
        } else {
            Color(0xFFFFE4E2) to Color(0xFFC72520)
        }

        StatusTone.ACCENT -> cs.primary.copy(alpha = if (isDark) 0.22f else 0.14f) to cs.primary

        StatusTone.NEUTRAL -> cs.surfaceContainerHighest to cs.onSurfaceVariantSummary
    }
}

@Composable
fun MiuixPageScaffold(
    title: String,
    subtitle: String = "",
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable (innerPadding: PaddingValues, scrollBehavior: ScrollBehavior) -> Unit,
) {
    val appearance = LocalUiAppearance.current
    val scrollBehavior = MiuixScrollBehavior()
    val useTopGlass = appearance.enableTopBarBlur && isRuntimeShaderSupported()
    val topBarBackdrop = if (useTopGlass) {
        rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    } else {
        null
    }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            if (useTopGlass) {
                GlassTopAppBar(
                    title = title,
                    subtitle = subtitle,
                    progressiveBlur = true,
                    backdrop = topBarBackdrop,
                    actions = actions,
                    scrollBehavior = scrollBehavior,
                )
            } else {
                TopAppBar(
                    title = title,
                    subtitle = subtitle,
                    actions = actions,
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
            content(innerPadding, scrollBehavior)
        }
    }
}

@Composable
fun StatusPill(
    text: String,
    tone: StatusTone,
    modifier: Modifier = Modifier,
    minWidthReferenceText: String? = null,
    tabularNumbers: Boolean = false,
) {
    val (bg, fg) = resolveToneColors(tone)
    StatusPill(
        text = text,
        containerColor = bg,
        contentColor = fg,
        modifier = modifier,
        minWidthReferenceText = minWidthReferenceText,
        tabularNumbers = tabularNumbers,
    )
}

@Composable
fun StatusPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    minWidthReferenceText: String? = null,
    tabularNumbers: Boolean = false,
) {
    val pillTextStyle = if (tabularNumbers) {
        MiuixTheme.textStyles.footnote1.copy(fontFeatureSettings = "tnum")
    } else {
        MiuixTheme.textStyles.footnote1
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            if (minWidthReferenceText != null) {
                Text(
                    text = minWidthReferenceText,
                    style = pillTextStyle,
                    fontWeight = FontWeight.Medium,
                    color = Color.Transparent,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .alpha(0f)
                        .clearAndSetSemantics {},
                )
            }
            Text(
                text = text,
                style = pillTextStyle,
                fontWeight = FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
fun MiuixDivider(
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 16.dp,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding)
            .height(0.6.dp)
            .background(MiuixTheme.colorScheme.dividerLine),
    )
}

@Composable
fun MiuixNoticeBanner(
    icon: ImageVector,
    text: String,
    tone: StatusTone,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val (bg, fg) = resolveToneColors(tone)
    Surface(
        modifier = modifier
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
                    tint = fg,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = text,
                    style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 18.sp),
                    color = fg,
                    modifier = Modifier.weight(1f),
                )
            }
            if (actionLabel != null && onAction != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(fg.copy(alpha = 0.14f))
                            .clickable(onClick = onAction)
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = actionLabel,
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = FontWeight.SemiBold,
                            color = fg,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun MiuixSliderPreferenceRow(
    title: String,
    summary: String,
    value: Int,
    valueRange: IntRange,
    stepSize: Int,
    unit: String,
    enabled: Boolean,
    showStepTicks: Boolean = true,
    pillToneForValue: (Int) -> StatusTone = { StatusTone.ACCENT },
    onValuePreview: ((Int) -> Unit)? = null,
    onValueCommitted: (Int) -> Unit,
) {
    var sliderValue by remember(value) { mutableFloatStateOf(value.toFloat()) }
    LaunchedEffect(value) {
        sliderValue = value.toFloat()
        onValuePreview?.invoke(value)
    }

    val snappedInt = remember(sliderValue, stepSize, valueRange) {
        val raw = ((sliderValue / stepSize).roundToInt() * stepSize)
        raw.coerceIn(valueRange.first, valueRange.last)
    }

    val stepCount = remember(valueRange, stepSize, showStepTicks) {
        if (!showStepTicks) {
            0
        } else {
            val span = valueRange.last - valueRange.first
            ((span / stepSize) - 1).coerceAtLeast(0)
        }
    }

    val widestValueLabel = remember(valueRange, unit) {
        val maxDigits = maxOf(
            valueRange.first.toString().length,
            valueRange.last.toString().length,
        )
        "${"8".repeat(maxDigits)} $unit"
    }

    BasicComponent(
        title = title,
        summary = summary,
        enabled = enabled,
        modifier = Modifier.alpha(if (enabled) 1f else 0.55f),
        endActions = {
            StatusPill(
                text = "$snappedInt $unit",
                tone = pillToneForValue(snappedInt),
                minWidthReferenceText = widestValueLabel,
                tabularNumbers = true,
            )
        },
        bottomAction = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Spacer(modifier = Modifier.height(6.dp))
                Slider(
                    value = sliderValue.coerceIn(valueRange.first.toFloat(), valueRange.last.toFloat()),
                    onValueChange = { next ->
                        sliderValue = next
                        val previewVal = ((next / stepSize).roundToInt() * stepSize)
                            .coerceIn(valueRange.first, valueRange.last)
                        onValuePreview?.invoke(previewVal)
                    },
                    onValueChangeFinished = {
                        val finalVal = ((sliderValue / stepSize).roundToInt() * stepSize)
                            .coerceIn(valueRange.first, valueRange.last)
                        sliderValue = finalVal.toFloat()
                        onValuePreview?.invoke(finalVal)
                        if (finalVal != value) {
                            onValueCommitted(finalVal)
                        }
                    },
                    enabled = enabled,
                    valueRange = valueRange.first.toFloat()..valueRange.last.toFloat(),
                    steps = stepCount,
                    hapticEffect = SliderDefaults.SliderHapticEffect.Step,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "${valueRange.first} $unit",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        softWrap = false,
                    )
                    Text(
                        text = "${valueRange.last} $unit",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        },
    )
}
