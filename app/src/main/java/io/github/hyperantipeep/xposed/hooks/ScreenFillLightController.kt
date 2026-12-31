package io.github.hyperantipeep.xposed.hooks

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.RoundedCorner
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import io.github.hyperantipeep.config.AntiPeepConfig
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.LowLightFillMode
import io.github.hyperantipeep.xposed.ModuleLog
import io.github.hyperantipeep.xposed.RemoteConfigClient
import io.github.hyperantipeep.xposed.engine.LowLightPolicy
import io.github.hyperantipeep.xposed.engine.LowLightSignal
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

enum class FillLightScene {
    NONE,
    LOCKSCREEN,
    HEADS_UP,
}

enum class FillLightAction {
    SHOW_NOW,
    SCHEDULE_DELAYED,
    KEEP_ACTIVE,
    DISMISS,
    IGNORE,
}

/**
 * Pure-JVM decision policy governing when, how smoothly, how brightly, and for how long the
 * low-light screen fill light (and optional adaptive warm-white perimeter halo) operates.
 *
 * Guarantees:
 * - Never activates in bright/normal rooms (`lux > 15`).
 * - Never dims an already-bright screen (`BRIGHTNESS_OVERRIDE_NONE` when current >= target).
 * - Ramps smoothly from the phone's actual current screen brightness up to the exact 1:1 user cap
 *   (`lowLightFillMaxBrightness / 100f`, 1% precision) and stops immediately on owner verification.
 * - Never blocks touch input or alters `Settings.System.SCREEN_BRIGHTNESS`.
 * - Enforces strict cooldown and hard maximum duration guards.
 */
internal object LowLightFillLightPolicy {
    const val AUTO_FILL_DELAY_MS = 350L
    const val RAMP_UP_PERCEPTUAL_VELOCITY = 0.295
    const val RAMP_UP_KNEE_MS = 300L
    const val MIN_RAMP_UP_DURATION_MS = 850L
    const val MAX_RAMP_UP_DURATION_MS = 3_500L
    const val RAMP_HOLD_BUFFER_MS = 1_300L
    const val RAMP_DOWN_PERCEPTUAL_VELOCITY = 0.26
    const val RAMP_DOWN_KNEE_MS = 480L
    const val MIN_RAMP_DOWN_DURATION_MS = 1_050L
    const val MAX_RAMP_DOWN_DURATION_MS = 2_800L
    const val SUSTAIN_TRANSITION_DURATION_MS = 600L
    const val RAMP_DOWN_RESCUE_EASE_DURATION_MS = 180L
    const val RAMP_DOWN_RESCUE_MIN_BRIGHTNESS = 0.08f
    const val RAMP_STEP_INTERVAL_MS = 16L
    const val MIN_BRIGHTNESS_UPDATE_DELTA = 0.00045f
    const val MIN_BRIGHTNESS_UPDATE_DELTA_FLOOR = 0.00006f
    const val RELATIVE_BRIGHTNESS_UPDATE_DELTA = 0.008f
    const val MAX_FILL_DURATION_MS = 3_600L
    const val MULTIFACE_FREEZE_EXTRA_WATCHDOG_MS = 2_400L
    const val MAX_SUSTAIN_DURATION_MS = 8_000L
    const val LOCKSCREEN_MAX_SUSTAIN_DURATION_MS = 5_000L
    const val HEADS_UP_MAX_SUSTAIN_DURATION_MS = 8_000L
    const val AUTO_FILL_COOLDOWN_MS = 8_000L
    const val MANUAL_FILL_COOLDOWN_MS = 1_500L
    const val DEFAULT_UNKNOWN_START_BRIGHTNESS = 0.05f
    const val MIN_EFFECTIVE_START_BRIGHTNESS = 0.002f
    const val MIN_LANDING_BRIGHTNESS = 0.0005f
    const val PERCEPTUAL_GAMMA = 2.4
    const val SUSTAIN_SOFT_FLOOR_CAP = 0.20f
    const val SUSTAIN_HARD_MAX_CAP = 0.30f
    const val SUSTAIN_COMFORT_RATIO = 0.85f
    const val SUSTAIN_HALO_ALPHA_RATIO = 0.35f
    const val MAX_HALO_SHORT_SIDE_RATIO = 0.30f

    fun isSceneAllowed(config: ConfigSnapshot, scene: FillLightScene): Boolean {
        if (!config.masterEnabled) return false
        return when (config.lowLightFillMode) {
            LowLightFillMode.OFF -> false
            LowLightFillMode.LOCKSCREEN_ONLY -> scene == FillLightScene.LOCKSCREEN
            LowLightFillMode.LOCKSCREEN_AND_HEADS_UP ->
                scene == FillLightScene.LOCKSCREEN || scene == FillLightScene.HEADS_UP
        }
    }

    fun isEnvironmentDarkEnoughForFill(
        ambientLux: Float?,
        halLowLightHint: Boolean,
        cameraMeanY: Float?,
        manualRequest: Boolean,
    ): Boolean {
        if (ambientLux != null && ambientLux >= 0f) {
            if (ambientLux > LowLightPolicy.FILL_LIGHT_HINT_MAX_LUX) return false
            if (ambientLux <= LowLightPolicy.FILL_LIGHT_LUX_THRESHOLD) return true
            return halLowLightHint ||
                manualRequest ||
                (cameraMeanY != null && cameraMeanY in 0f..<35f)
        }
        if (halLowLightHint) return true
        return cameraMeanY != null && cameraMeanY in 0f..<LowLightPolicy.EXTREME_DARK_CAMERA_MEAN_Y
    }

    fun evaluate(
        config: ConfigSnapshot,
        activeScene: FillLightScene,
        needsOwnerVerification: Boolean,
        interactive: Boolean,
        ambientLux: Float?,
        halLowLightHint: Boolean,
        cameraMeanY: Float?,
        manualRequest: Boolean,
        currentlyShowing: Boolean,
        nowMs: Long,
        lastAutoEndedAtMs: Long,
        lastManualEndedAtMs: Long,
        delayElapsed: Boolean = false,
        reversingRampDown: Boolean = false,
    ): FillLightAction {
        if (!interactive || !needsOwnerVerification || !isSceneAllowed(config, activeScene)) {
            return if (currentlyShowing) FillLightAction.DISMISS else FillLightAction.IGNORE
        }
        if (currentlyShowing) {
            return FillLightAction.KEEP_ACTIVE
        }
        if (!isEnvironmentDarkEnoughForFill(ambientLux, halLowLightHint, cameraMeanY, manualRequest)) {
            return FillLightAction.IGNORE
        }
        if (manualRequest) {
            val cooledDown = lastManualEndedAtMs <= 0L || (nowMs - lastManualEndedAtMs) >= MANUAL_FILL_COOLDOWN_MS
            return if (cooledDown) FillLightAction.SHOW_NOW else FillLightAction.IGNORE
        }
        val autoCooledDown = lastAutoEndedAtMs <= 0L || (nowMs - lastAutoEndedAtMs) >= AUTO_FILL_COOLDOWN_MS
        if (!autoCooledDown) return FillLightAction.IGNORE
        return if (halLowLightHint || delayElapsed || reversingRampDown) {
            FillLightAction.SHOW_NOW
        } else {
            FillLightAction.SCHEDULE_DELAYED
        }
    }

    /**
     * Determines whether ending a fill-light session should arm the 8-second anti-spam auto
     * cooldown. Unverified / timed-out / peeper-interrupted sessions arm cooldown so an idle
     * dark phone never pulses repeatedly; cleanly completed owner-verified sessions (e.g., a
     * heads-up banner finishing naturally) are exempt so back-to-back messages illuminate cleanly.
     */
    fun shouldApplyAutoCooldownOnDismiss(
        sessionVerifiedOwner: Boolean,
        endedByFailureOrTimeout: Boolean,
    ): Boolean {
        if (endedByFailureOrTimeout) return true
        return !sessionVerifiedOwner
    }

    /**
     * Exact 1:1 normalized hardware brightness cap (`0.20f..1.00f`) corresponding to the user's
     * 1%-precision slider setting.
     */
    fun computeMaxTargetBrightness(config: ConfigSnapshot): Float {
        val clampedPct = config.lowLightFillMaxBrightness.coerceIn(
            AntiPeepConfig.LOW_LIGHT_FILL_BRIGHTNESS_RANGE.first,
            AntiPeepConfig.LOW_LIGHT_FILL_BRIGHTNESS_RANGE.last,
        )
        return clampedPct / 100f
    }

    /**
     * Computes final `WindowManager.LayoutParams.screenBrightness` ceiling (`0.20f..1.00f`), or
     * [WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE] (`-1f`) if the display is already
     * brighter than or equal to the user's cap.
     */
    fun computeTargetScreenBrightness(
        config: ConfigSnapshot,
        scene: FillLightScene,
        currentScreenBrightness01: Float?,
    ): Float {
        if (!isSceneAllowed(config, scene)) {
            return WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        val target = computeMaxTargetBrightness(config)
        if (currentScreenBrightness01 != null && currentScreenBrightness01 >= target) {
            return WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        return target
    }

    /**
     * Returns whether attaching an overlay window does useful work (either lifting screen
     * brightness above current display level or drawing the warm-white perimeter halo).
     */
    fun shouldAttachOverlay(
        config: ConfigSnapshot,
        scene: FillLightScene,
        currentScreenBrightness01: Float?,
    ): Boolean {
        if (!isSceneAllowed(config, scene)) return false
        val needsBrightnessLift = computeTargetScreenBrightness(
            config = config,
            scene = scene,
            currentScreenBrightness01 = currentScreenBrightness01,
        ) >= 0f
        return needsBrightnessLift || config.lowLightHaloEnabled
    }

    /**
     * Converts raw hardware display brightness (`Display.getBrightnessInfo().brightness`) into the
     * normalized `[0..1]` normal-manual override coordinate space used by HyperOS
     * `WindowManager.LayoutParams.screenBrightness`, automatically adapting to each device's
     * `brightnessMinimum`, `brightnessMaximum`, and `hbmTransitionPoint` (e.g., `0.4999` on
     * Xiaomi 12S, `0.35..0.45` on high-peak HBM flagships, or `1.0` on non-HBM panels).
     */
    fun normalizeHardwareBrightnessToOverride01(
        rawBrightness: Float,
        brightnessMin: Float,
        brightnessMax: Float,
        hbmTransitionPoint: Float,
    ): Float? {
        if (rawBrightness.isNaN() || rawBrightness < 0f) return null
        val safeMin = if (!brightnessMin.isNaN() && brightnessMin in 0f..<1f) brightnessMin else 0f
        val validMax = !brightnessMax.isNaN() && brightnessMax in (safeMin + 0.01f)..1f
        val validHbm = !hbmTransitionPoint.isNaN() && hbmTransitionPoint in (safeMin + 0.01f)..1f
        val normalMax = when {
            validMax && validHbm -> min(brightnessMax, hbmTransitionPoint)
            validHbm -> hbmTransitionPoint
            validMax -> brightnessMax
            else -> 1f
        }
        val denom = (normalMax - safeMin).coerceAtLeast(0.01f)
        return ((rawBrightness - safeMin) / denom).coerceIn(0f, 1f)
    }

    private fun perceptualValue(linearBrightness01: Float): Double {
        return linearBrightness01.coerceIn(0f, 1f).toDouble().pow(1.0 / PERCEPTUAL_GAMMA)
    }

    /**
     * C1-continuous trapezoidal velocity profile returning normalized perceptual progress (`0..1`).
     * Accelerates smoothly from `0 -> v` over [kneeMs], cruises at strictly constant perceptual
     * speed `v` across the middle span, and decelerates smoothly from `v -> 0` over the final
     * [kneeMs] — making early brightening trajectory identical regardless of whether the user cap
     * is `20%`, `21%`, `66%`, or `100%`.
     */
    fun computeTrapezoidalFraction(
        elapsedMs: Float,
        totalDurationMs: Float,
        kneeMs: Float,
    ): Float {
        if (totalDurationMs <= 0f) return 1f
        val t = elapsedMs.coerceIn(0f, totalDurationMs)
        if (t <= 0f) return 0f
        if (t >= totalDurationMs) return 1f
        val k = min(kneeMs.coerceAtLeast(0f), totalDurationMs * 0.5f)
        val effectiveSpan = (totalDurationMs - k).coerceAtLeast(1f)
        return when {
            k <= 0f -> (t / totalDurationMs).coerceIn(0f, 1f)
            t < k -> ((0.5f * t * t / k) / effectiveSpan).coerceIn(0f, 1f)
            t <= totalDurationMs - k -> ((t - 0.5f * k) / effectiveSpan).coerceIn(0f, 1f)
            else -> {
                val r = totalDurationMs - t
                (1f - (0.5f * r * r / k) / effectiveSpan).coerceIn(0f, 1f)
            }
        }
    }

    /**
     * Resolves the scene-specific sustaining hold ceiling:
     * - Lockscreen uses [LOCKSCREEN_MAX_SUSTAIN_DURATION_MS] (`5000ms`) so our smooth ~1.6–2.5s
     *   ramp-down finishes cleanly BEFORE HyperOS's ~8s lockscreen auto-DIM (after single reveal
     *   `userActivity` renewal).
     * - Heads-up retains [HEADS_UP_MAX_SUSTAIN_DURATION_MS] (`8000ms`) since banners naturally
     *   auto-dismiss around ~5.5s.
     */
    fun resolveMaxSustainDurationMs(scene: FillLightScene): Long {
        return when (scene) {
            FillLightScene.LOCKSCREEN -> LOCKSCREEN_MAX_SUSTAIN_DURATION_MS
            FillLightScene.HEADS_UP -> HEADS_UP_MAX_SUSTAIN_DURATION_MS
            FillLightScene.NONE -> LOCKSCREEN_MAX_SUSTAIN_DURATION_MS
        }
    }

    /**
     * Weber-Fechner proportional step filter: allows ultra-fine updates down to `0.00006f` in
     * pitch-dark OLED low-nit regions (`0.0005..0.05`) where dark-adapted eyes detect small
     * absolute luminance steps, while capping at [MIN_BRIGHTNESS_UPDATE_DELTA] (`0.00045f`) in
     * brighter zones to keep binder traffic crisp and frame-accurate across onset/landing knees.
     */
    fun computeEffectiveBrightnessUpdateDelta(currentBrightness01: Float): Float {
        if (currentBrightness01 <= 0f) return MIN_BRIGHTNESS_UPDATE_DELTA_FLOOR
        return maxOf(
            MIN_BRIGHTNESS_UPDATE_DELTA_FLOOR,
            currentBrightness01 * RELATIVE_BRIGHTNESS_UPDATE_DELTA,
        ).coerceAtMost(MIN_BRIGHTNESS_UPDATE_DELTA)
    }

    /**
     * Continuously computes ramp-up duration (`850..3500ms`) for ANY starting brightness and ANY
     * 1%-step target cap (`20%..100%`) at a constant comfortable human-eye perceptual speed.
     */
    fun computeRampUpDurationMs(
        startBrightness01: Float?,
        maxTarget01: Float,
    ): Long {
        if (maxTarget01 <= 0f) return MIN_RAMP_UP_DURATION_MS
        val effectiveStart = (startBrightness01 ?: DEFAULT_UNKNOWN_START_BRIGHTNESS)
            .coerceIn(MIN_LANDING_BRIGHTNESS, maxTarget01)
        val deltaG = (perceptualValue(maxTarget01) - perceptualValue(effectiveStart)).coerceAtLeast(0.0)
        val rawMs = (deltaG / RAMP_UP_PERCEPTUAL_VELOCITY) * 1_000.0 + RAMP_UP_KNEE_MS
        return rawMs.roundToInt().toLong().coerceIn(MIN_RAMP_UP_DURATION_MS, MAX_RAMP_UP_DURATION_MS)
    }

    /**
     * Continuously computes ramp-down duration (`1050..2800ms`) from ANY current brightness back
     * to the exact pre-boost hardware baseline (down to [MIN_LANDING_BRIGHTNESS]) at a constant
     * soothing human-eye dark-adaptation speed.
     */
    fun computeRampDownDurationMs(
        fromBrightness01: Float,
        returnTargetBrightness01: Float?,
    ): Long {
        if (fromBrightness01 <= 0f) return MIN_RAMP_DOWN_DURATION_MS
        val target = (returnTargetBrightness01 ?: DEFAULT_UNKNOWN_START_BRIGHTNESS)
            .coerceIn(MIN_LANDING_BRIGHTNESS, fromBrightness01)
        val deltaG = (perceptualValue(fromBrightness01) - perceptualValue(target)).coerceAtLeast(0.0)
        val rawMs = (deltaG / RAMP_DOWN_PERCEPTUAL_VELOCITY) * 1_000.0 + RAMP_DOWN_KNEE_MS
        return rawMs.roundToInt().toLong().coerceIn(MIN_RAMP_DOWN_DURATION_MS, MAX_RAMP_DOWN_DURATION_MS)
    }

    /**
     * Computes intermediate `WindowManager.LayoutParams.screenBrightness` along a constant-velocity
     * trapezoidal perceptual (Gamma 2.4) ramp from [startBrightness01] up to [maxTarget01].
     * Never dims an already-brighter screen.
     */
    fun computeRampBrightness(
        startBrightness01: Float?,
        maxTarget01: Float,
        progress01: Float,
        totalDurationMs: Long = computeRampUpDurationMs(startBrightness01, maxTarget01),
    ): Float {
        if (maxTarget01 <= 0f) return WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (startBrightness01 != null && startBrightness01 >= maxTarget01) {
            return WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        val effectiveStart = (startBrightness01 ?: DEFAULT_UNKNOWN_START_BRIGHTNESS)
            .coerceIn(MIN_LANDING_BRIGHTNESS, maxTarget01)
        val p = progress01.coerceIn(0f, 1f)
        if (p <= 0f) return effectiveStart
        if (p >= 1f) return maxTarget01
        val durF = totalDurationMs.coerceAtLeast(1L).toFloat()
        val frac = computeTrapezoidalFraction(
            elapsedMs = p * durF,
            totalDurationMs = durF,
            kneeMs = RAMP_UP_KNEE_MS.toFloat(),
        )
        val gStart = perceptualValue(effectiveStart)
        val gEnd = perceptualValue(maxTarget01)
        val gNow = gStart + (gEnd - gStart) * frac.toDouble()
        return gNow.pow(PERCEPTUAL_GAMMA).toFloat().coerceIn(effectiveStart, maxTarget01)
    }

    /**
     * Computes intermediate `WindowManager.LayoutParams.screenBrightness` during a constant-velocity
     * trapezoidal perceptual (Gamma 2.4) ramp-down from [fromBrightness01] all the way to the exact
     * pre-boost baseline [returnTargetBrightness01] (down to [MIN_LANDING_BRIGHTNESS]), eliminating
     * any final step jump when `BRIGHTNESS_OVERRIDE_NONE` is released.
     */
    fun computeRampDownBrightness(
        fromBrightness01: Float,
        returnTargetBrightness01: Float?,
        progress01: Float,
        totalDurationMs: Long = computeRampDownDurationMs(fromBrightness01, returnTargetBrightness01),
    ): Float {
        if (fromBrightness01 <= 0f) return WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        val target = (returnTargetBrightness01 ?: DEFAULT_UNKNOWN_START_BRIGHTNESS)
            .coerceIn(MIN_LANDING_BRIGHTNESS, fromBrightness01)
        val p = progress01.coerceIn(0f, 1f)
        if (p <= 0f) return fromBrightness01
        if (p >= 1f) return target
        val durF = totalDurationMs.coerceAtLeast(1L).toFloat()
        val frac = computeTrapezoidalFraction(
            elapsedMs = p * durF,
            totalDurationMs = durF,
            kneeMs = RAMP_DOWN_KNEE_MS.toFloat(),
        )
        val gFrom = perceptualValue(fromBrightness01)
        val gTo = perceptualValue(target)
        val gNow = gFrom + (gTo - gFrom) * frac.toDouble()
        return gNow.pow(PERCEPTUAL_GAMMA).toFloat().coerceIn(target, fromBrightness01)
    }

    /**
     * Computes the steady brightness held for Stage 2 YuNet when Stage 1 matches mid-ramp.
     * During normal ramp-up, freezes at the exact matched level; when rescuing a late pickup
     * during `RAMPING_DOWN`, guarantees at least a gentle [RAMP_DOWN_RESCUE_MIN_BRIGHTNESS]
     * floor (clamped to the user's cap) so Stage 2 YuNet has usable illumination.
     */
    fun computeFreezeBrightnessOnMatch(
        currentBrightness01: Float,
        userMaxTarget01: Float,
        wasRampingDown: Boolean,
    ): Float {
        if (currentBrightness01 < 0f) return WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        val cap = if (userMaxTarget01 > 0f) userMaxTarget01 else 1f
        if (!wasRampingDown) return currentBrightness01.coerceAtMost(cap)
        val floor = minOf(RAMP_DOWN_RESCUE_MIN_BRIGHTNESS, cap)
        return maxOf(currentBrightness01, floor).coerceAtMost(cap)
    }

    /**
     * Scheme 3B sustaining-glow brightness cap: keeps the front camera illuminated just enough
     * for live continuous anti-peep rechecks after dark-room verification while never exceeding
     * the brightness that matched the owner, the user's configured cap, or a comfortable ceiling.
     */
    fun computeSustainingHoldBrightness(
        matchedBrightness01: Float,
        userMaxTarget01: Float,
        baselineBrightness01: Float?,
    ): Float {
        if (matchedBrightness01 <= 0f) return WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        val comfort = maxOf(
            minOf(matchedBrightness01, SUSTAIN_SOFT_FLOOR_CAP),
            matchedBrightness01 * SUSTAIN_COMFORT_RATIO,
        )
        val hold = minOf(matchedBrightness01, userMaxTarget01, SUSTAIN_HARD_MAX_CAP, comfort)
        if (baselineBrightness01 != null && baselineBrightness01 >= hold) {
            return WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        return hold.coerceAtLeast(MIN_EFFECTIVE_START_BRIGHTNESS)
    }

    /**
     * Softly attenuates the warm-white bezel halo during Scheme 3B sustaining hold (~35% rim)
     * so dark OLED wallpapers remain softly readable by the front camera without distracting eyes.
     */
    fun computeSustainingHaloAlpha(maxEdgeAlpha: Int): Int {
        if (maxEdgeAlpha <= 0) return 0
        return (maxEdgeAlpha * SUSTAIN_HALO_ALPHA_RATIO).roundToInt().coerceIn(0, maxEdgeAlpha)
    }

    fun computeHaloEdgeAlpha(config: ConfigSnapshot, scene: FillLightScene): Int {
        if (!config.lowLightHaloEnabled) return 0
        val minPct = AntiPeepConfig.LOW_LIGHT_FILL_BRIGHTNESS_RANGE.first
        val maxPct = AntiPeepConfig.LOW_LIGHT_FILL_BRIGHTNESS_RANGE.last
        val clamped = config.lowLightFillMaxBrightness.coerceIn(minPct, maxPct)
        val t = (clamped - minPct).toFloat() / (maxPct - minPct).coerceAtLeast(1).toFloat()
        return if (scene == FillLightScene.HEADS_UP) {
            (120f + t * (204f - 120f)).roundToInt().coerceIn(0, 255)
        } else {
            (148f + t * (232f - 148f)).roundToInt().coerceIn(0, 255)
        }
    }

    /**
     * Computes instantaneous warm-white perimeter halo alpha (`0..255`) synchronized with the
     * brightness ramp (`progress01` in `0f..1f`), breathing smoothly from 0 at launch.
     */
    fun computeRampHaloAlpha(maxEdgeAlpha: Int, progress01: Float): Int {
        if (maxEdgeAlpha <= 0) return 0
        val p = progress01.coerceIn(0f, 1f)
        if (p <= 0f) return 0
        // Smooth organic entrance: climbs softly over the first ~25% of the ramp and then deepens
        // proportionally with the remaining backlight climb up to maxEdgeAlpha.
        val curve = if (p < 0.25f) {
            val local = p / 0.25f
            val smooth = local * local * (3f - 2f * local)
            0.35f * smooth
        } else {
            val local = (p - 0.25f) / 0.75f
            0.35f + 0.65f * local
        }
        return (maxEdgeAlpha * curve).roundToInt().coerceIn(0, maxEdgeAlpha)
    }

    /**
     * Resolves physical halo band width in pixels from the user's `10..50 dp` preference while
     * safely clamping against ultra-narrow cover screens so the center always stays >= 40% clear.
     */
    fun computeHaloWidthPx(widthDp: Int, density: Float, shortSidePx: Int): Float {
        if (shortSidePx <= 0) return 0f
        val clampedDp = widthDp.coerceIn(
            AntiPeepConfig.LOW_LIGHT_HALO_WIDTH_DP_RANGE.first,
            AntiPeepConfig.LOW_LIGHT_HALO_WIDTH_DP_RANGE.last,
        )
        val safeDensity = density.coerceAtLeast(0.5f)
        val rawPx = clampedDp * safeDensity
        val maxAllowedPx = shortSidePx * MAX_HALO_SHORT_SIDE_RATIO
        return min(rawPx, maxAllowedPx).coerceAtLeast(1f)
    }

    /**
     * Pure-JVM concentric rounded-corner frame geometry ensuring uniform halo band thickness
     * (`bandPx`) around all 4 screen edges and mathematically C1-continuous circular arcs matching
     * each physical screen corner's real glass radius (`RoundedCorner.radius`).
     */
    data class HaloCornerRadii(
        val topLeft: Float,
        val topRight: Float,
        val bottomLeft: Float,
        val bottomRight: Float,
    )

    data class HaloFrameGeometry(
        val bandPx: Float,
        val topLeftExtent: Float,
        val topRightExtent: Float,
        val bottomLeftExtent: Float,
        val bottomRightExtent: Float,
    ) {
        fun innerStop(cornerExtent: Float): Float {
            if (cornerExtent <= 0f) return 0f
            return ((cornerExtent - bandPx) / cornerExtent).coerceIn(0f, 0.98f)
        }
    }

    fun computeHaloFrameGeometry(
        widthPx: Int,
        heightPx: Int,
        bandPx: Float,
        physicalCorners: HaloCornerRadii,
    ): HaloFrameGeometry {
        val wf = widthPx.toFloat().coerceAtLeast(1f)
        val hf = heightPx.toFloat().coerceAtLeast(1f)
        val maxSingle = min(wf, hf) * 0.48f
        val safeBand = bandPx.coerceIn(1f, maxSingle)

        var tl = maxOf(physicalCorners.topLeft.coerceAtLeast(0f), safeBand).coerceAtMost(maxSingle)
        var tr = maxOf(physicalCorners.topRight.coerceAtLeast(0f), safeBand).coerceAtMost(maxSingle)
        var bl = maxOf(physicalCorners.bottomLeft.coerceAtLeast(0f), safeBand).coerceAtMost(maxSingle)
        var br = maxOf(physicalCorners.bottomRight.coerceAtLeast(0f), safeBand).coerceAtMost(maxSingle)

        if (tl + tr > wf) {
            val scale = wf / (tl + tr)
            tl *= scale
            tr *= scale
        }
        if (bl + br > wf) {
            val scale = wf / (bl + br)
            bl *= scale
            br *= scale
        }
        if (tl + bl > hf) {
            val scale = hf / (tl + bl)
            tl *= scale
            bl *= scale
        }
        if (tr + br > hf) {
            val scale = hf / (tr + br)
            tr *= scale
            br *= scale
        }
        return HaloFrameGeometry(
            bandPx = min(safeBand, min(min(tl, tr), min(bl, br))).coerceAtLeast(1f),
            topLeftExtent = tl.coerceAtLeast(1f),
            topRightExtent = tr.coerceAtLeast(1f),
            bottomLeftExtent = bl.coerceAtLeast(1f),
            bottomRightExtent = br.coerceAtLeast(1f),
        )
    }
}

/**
 * Progressive low-light screen fill-light controller hosted inside `com.android.systemui`.
 *
 * - Ramps `WindowManager.LayoutParams.screenBrightness` smoothly from the device's actual dark-room
 *   brightness up to the user's exact 1%-step brightness cap (`20%..100%`) over `1200ms`.
 * - Optionally renders a unified, screen-adaptive, non-touch-blocking warm-white (`#FFF6E8`)
 *   4-edge perimeter halo (`10..50 dp`) that breathes in synchronously with brightness ramp-up.
 * - Immediately halts ramping and restores original system brightness the moment the owner's face
 *   is verified, lockscreen exits, or screen turns off — never mutating `Settings.System`.
 */
object ScreenFillLightController {
    private const val TYPE_SECURE_SYSTEM_OVERLAY = 2015
    private const val TYPE_STATUS_BAR_SUB_PANEL = 2017
    private const val TYPE_VOLUME_OVERLAY = 2020

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val configListenerRegistered = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var windowManagerRef: WindowManager? = null

    @Volatile
    private var powerManagerRef: PowerManager? = null

    @Volatile
    private var cachedMaxBrightnessSetting: Int = -1

    /**
     * Lock-free O(1) flag read by [LockscreenRevealController] when its auth timeout fires:
     * true ONLY while Stage 1 (`MiuiFaceManager`) has already verified the owner on the lockscreen
     * and the fill light is frozen waiting for Stage 2 YuNet to finish (~800ms).
     */
    @Volatile
    var isLockscreenStage2FreezeActive: Boolean = false
        private set

    /**
     * Lock-free O(1) flag read by [LockscreenRevealController] when transitioning from `CHECKING`
     * to `REVEALED_*`: true ONLY while dark-room fill light is actively illuminating the lockscreen,
     * allowing a single `PowerManager.userActivity()` renewal so HyperOS's ~8s auto-DIM never
     * cuts off reading or smooth ramp-down.
     */
    @Volatile
    var isLockscreenFillActive: Boolean = false
        private set

    private enum class OverlayPhase {
        IDLE,
        RAMPING_UP,
        FROZEN_FOR_MULTIFACE,
        SUSTAINING_HOLD,
        RAMPING_DOWN,
    }

    // Main-thread guarded state
    private var lockscreenAwaiting: Boolean = false
    private var lockscreenGuarding: Boolean = false
    private var headsUpAwaiting: Boolean = false
    private var headsUpGuarding: Boolean = false
    private var latestSignal: LowLightSignal = LowLightSignal(
        active = false,
        needsOwnerVerification = false,
        ambientLux = null,
        halLowLightHint = false,
        cameraMeanY = null,
    )
    private var activeOverlayView: SoftHaloFillView? = null
    private var activeOverlayScene: FillLightScene = FillLightScene.NONE
    private var lastOverlayScene: FillLightScene = FillLightScene.NONE
    private var lastDismissReason: String = ""
    private var sessionVerifiedOwner: Boolean = false
    private var overlayPhase: OverlayPhase = OverlayPhase.IDLE
    private var activeRampAnimator: ValueAnimator? = null
    private var activeSustainAnimator: ValueAnimator? = null
    private var activeDismissAnimator: ValueAnimator? = null
    private var delayedShowPending: Boolean = false
    private var activeBoostWasManual: Boolean = false
    private var lastAutoEndedAtMs: Long = 0L
    private var lastManualEndedAtMs: Long = 0L

    // Active progressive ramp state
    private var rampStartedAtMs: Long = 0L
    private var originalSystemBrightness01: Float? = null
    private var rampStartBrightness01: Float? = null
    private var rampMaxTargetBrightness01: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private var activeMaxEdgeAlpha: Int = 0
    private var lastAppliedBrightness01: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private var lastSubmittedWmBrightness01: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

    private val isShowingActiveOverlay: Boolean
        get() = overlayPhase == OverlayPhase.RAMPING_UP ||
            overlayPhase == OverlayPhase.FROZEN_FOR_MULTIFACE ||
            overlayPhase == OverlayPhase.SUSTAINING_HOLD

    private val delayedShowRunnable = Runnable {
        delayedShowPending = false
        evaluateLocked(manualRequest = false, delayElapsed = true, reason = "delayed_auto_trigger")
    }

    private val maxDurationShutoffRunnable = Runnable {
        val reason = if (overlayPhase == OverlayPhase.SUSTAINING_HOLD) {
            "sustain_max_duration_watchdog"
        } else {
            "max_duration_watchdog"
        }
        dismissOverlayLocked(instant = false, reason = reason)
    }

    fun ensureInitialized(context: Context?) {
        if (context != null && appContext == null) {
            val app = context.applicationContext ?: context
            appContext = app
            windowManagerRef = runCatching {
                app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            }.getOrNull()
            powerManagerRef = runCatching {
                app.getSystemService(Context.POWER_SERVICE) as? PowerManager
            }.getOrNull()
        }
        if (configListenerRegistered.compareAndSet(false, true)) {
            RemoteConfigClient.addListener { updated ->
                mainHandler.post {
                    if (!LowLightFillLightPolicy.isSceneAllowed(updated, resolveActiveSceneLocked())) {
                        dismissOverlayLocked(instant = false, reason = "config_changed")
                    }
                }
            }
        }
    }

    fun updateLockscreenState(
        awaitingVerification: Boolean,
        verifiedGuarding: Boolean,
        instantDismiss: Boolean = false,
    ) {
        runOnMain {
            if (lockscreenAwaiting == awaitingVerification &&
                lockscreenGuarding == verifiedGuarding &&
                !instantDismiss
            ) {
                return@runOnMain
            }
            lockscreenAwaiting = awaitingVerification
            lockscreenGuarding = verifiedGuarding
            if (instantDismiss && activeOverlayScene == FillLightScene.LOCKSCREEN) {
                dismissOverlayLocked(instant = true, reason = "lockscreen_instant_done")
            } else if (!awaitingVerification && !verifiedGuarding && activeOverlayScene == FillLightScene.LOCKSCREEN) {
                dismissOverlayLocked(instant = false, reason = "lockscreen_done")
            } else if (verifiedGuarding && canEnterSustainingHoldForSceneLocked(FillLightScene.LOCKSCREEN)) {
                enterSustainingHoldLocked(
                    scene = FillLightScene.LOCKSCREEN,
                    reason = "lockscreen_verified_guarding",
                )
            } else {
                evaluateLocked(
                    manualRequest = false,
                    reason = "lockscreen_state(await=$awaitingVerification,guard=$verifiedGuarding)",
                )
            }
        }
    }

    fun updateHeadsUpState(
        awaitingVerification: Boolean,
        verifiedGuarding: Boolean,
        instantDismiss: Boolean = false,
    ) {
        runOnMain {
            if (headsUpAwaiting == awaitingVerification &&
                headsUpGuarding == verifiedGuarding &&
                !instantDismiss
            ) {
                return@runOnMain
            }
            headsUpAwaiting = awaitingVerification
            headsUpGuarding = verifiedGuarding
            if (instantDismiss && activeOverlayScene == FillLightScene.HEADS_UP) {
                dismissOverlayLocked(instant = true, reason = "heads_up_instant_done")
            } else if (!awaitingVerification && !verifiedGuarding && activeOverlayScene == FillLightScene.HEADS_UP) {
                dismissOverlayLocked(instant = false, reason = "heads_up_done")
            } else if (verifiedGuarding && canEnterSustainingHoldForSceneLocked(FillLightScene.HEADS_UP)) {
                enterSustainingHoldLocked(
                    scene = FillLightScene.HEADS_UP,
                    reason = "heads_up_verified_guarding",
                )
            } else {
                evaluateLocked(
                    manualRequest = false,
                    reason = "heads_up_state(await=$awaitingVerification,guard=$verifiedGuarding)",
                )
            }
        }
    }

    fun requestManualBoost(scene: FillLightScene) {
        runOnMain {
            when (scene) {
                FillLightScene.LOCKSCREEN -> {
                    lockscreenAwaiting = true
                    lockscreenGuarding = false
                }
                FillLightScene.HEADS_UP -> {
                    headsUpAwaiting = true
                    headsUpGuarding = false
                }
                FillLightScene.NONE -> return@runOnMain
            }
            evaluateLocked(manualRequest = true, reason = "manual_boost($scene)")
        }
    }

    fun onEngineLowLightSignal(signal: LowLightSignal) {
        runOnMain {
            latestSignal = signal
            if (!signal.active) {
                dismissOverlayLocked(instant = false, reason = "engine_idle")
                return@runOnMain
            }
            if (signal.ownerMatchedAwaitingMultiFace &&
                (overlayPhase == OverlayPhase.RAMPING_UP || overlayPhase == OverlayPhase.RAMPING_DOWN)
            ) {
                freezeRampForMultiFaceLocked()
                return@runOnMain
            }
            if (signal.verifiedGuardingActive && !signal.needsOwnerVerification) {
                val targetScene = if (activeOverlayScene != FillLightScene.NONE) {
                    activeOverlayScene
                } else {
                    lastOverlayScene
                }
                if (isSceneGuardingLocked(targetScene) && canEnterSustainingHoldForSceneLocked(targetScene)) {
                    enterSustainingHoldLocked(
                        scene = targetScene,
                        reason = "engine_verified_guarding",
                    )
                } else if (overlayPhase == OverlayPhase.SUSTAINING_HOLD && !isSceneGuardingLocked(activeOverlayScene)) {
                    dismissOverlayLocked(instant = false, reason = "scene_no_longer_guarding")
                } else if (!isShowingActiveOverlay) {
                    cancelDelayedShowLocked()
                }
                return@runOnMain
            }
            if (!signal.needsOwnerVerification) {
                sessionVerifiedOwner = true
                dismissOverlayLocked(instant = false, reason = "engine_verified_once")
                return@runOnMain
            }
            // Engine reverted to needing owner verification (e.g., owner looked away or peeper
            // detected during Scheme 3B sustaining hold): end sustaining hold cleanly instead of
            // keeping the screen illuminated.
            if (overlayPhase == OverlayPhase.SUSTAINING_HOLD) {
                dismissOverlayLocked(instant = false, reason = "sustain_lost_owner_or_peeper")
                return@runOnMain
            }
            evaluateLocked(manualRequest = false, reason = "engine_signal")
        }
    }

    fun onScreenOff() {
        runOnMain {
            lockscreenAwaiting = false
            lockscreenGuarding = false
            headsUpAwaiting = false
            headsUpGuarding = false
            dismissOverlayLocked(instant = true, reason = "screen_off")
            // Explicit screen-off ends the current wake cycle; clear stale auto-cooldown so
            // the next deliberate wake in a dark room illuminates immediately.
            lastAutoEndedAtMs = 0L
        }
    }

    private fun resolveActiveSceneLocked(): FillLightScene {
        return when {
            lockscreenAwaiting || lockscreenGuarding -> FillLightScene.LOCKSCREEN
            headsUpAwaiting || headsUpGuarding -> FillLightScene.HEADS_UP
            else -> FillLightScene.NONE
        }
    }

    private fun isSceneGuardingLocked(scene: FillLightScene): Boolean {
        return when (scene) {
            FillLightScene.LOCKSCREEN -> lockscreenGuarding
            FillLightScene.HEADS_UP -> headsUpGuarding
            FillLightScene.NONE -> false
        }
    }

    private fun isSceneAwaitingLocked(scene: FillLightScene): Boolean {
        return when (scene) {
            FillLightScene.LOCKSCREEN -> lockscreenAwaiting
            FillLightScene.HEADS_UP -> headsUpAwaiting
            FillLightScene.NONE -> false
        }
    }

    private fun evaluateLocked(
        manualRequest: Boolean,
        reason: String,
        delayElapsed: Boolean = false,
    ) {
        val cfg = RemoteConfigClient.currentFresh()
        val scene = resolveActiveSceneLocked()
        val interactive = runCatching { powerManagerRef?.isInteractive ?: true }.getOrDefault(true)
        if (!interactive || !LowLightFillLightPolicy.isSceneAllowed(cfg, scene)) {
            if (isShowingActiveOverlay) {
                dismissOverlayLocked(instant = !interactive, reason = reason)
            } else {
                cancelDelayedShowLocked()
            }
            return
        }

        // Preserve active Scheme 3B sustaining hold while scene remains verified & guarding
        if (overlayPhase == OverlayPhase.SUSTAINING_HOLD) {
            if (isSceneGuardingLocked(activeOverlayScene) &&
                latestSignal.active &&
                !latestSignal.needsOwnerVerification
            ) {
                return
            }
            dismissOverlayLocked(instant = false, reason = "sustain_ended:$reason")
            return
        }

        val needsVerification = isSceneAwaitingLocked(scene) &&
            (latestSignal.needsOwnerVerification || manualRequest)
        val now = SystemClock.elapsedRealtime()
        val reversingRampDown = overlayPhase == OverlayPhase.RAMPING_DOWN && activeOverlayView != null

        val action = LowLightFillLightPolicy.evaluate(
            config = cfg,
            activeScene = scene,
            needsOwnerVerification = needsVerification,
            interactive = interactive,
            ambientLux = latestSignal.ambientLux,
            halLowLightHint = latestSignal.halLowLightHint,
            cameraMeanY = latestSignal.cameraMeanY,
            manualRequest = manualRequest,
            currentlyShowing = isShowingActiveOverlay,
            nowMs = now,
            lastAutoEndedAtMs = lastAutoEndedAtMs,
            lastManualEndedAtMs = lastManualEndedAtMs,
            delayElapsed = delayElapsed,
            reversingRampDown = reversingRampDown,
        )

        when (action) {
            FillLightAction.SHOW_NOW -> {
                cancelDelayedShowLocked()
                showOverlayLocked(cfg, scene, manualRequest, reason)
            }
            FillLightAction.SCHEDULE_DELAYED -> {
                if (!delayedShowPending) {
                    delayedShowPending = true
                    mainHandler.postDelayed(delayedShowRunnable, LowLightFillLightPolicy.AUTO_FILL_DELAY_MS)
                }
            }
            FillLightAction.KEEP_ACTIVE -> Unit
            FillLightAction.DISMISS -> {
                dismissOverlayLocked(instant = !interactive, reason = reason)
            }
            FillLightAction.IGNORE -> {
                cancelDelayedShowLocked()
            }
        }
    }

    private fun canEnterSustainingHoldForSceneLocked(scene: FillLightScene): Boolean {
        if (scene == FillLightScene.NONE || activeOverlayView == null) return false
        if (activeOverlayScene == scene &&
            (overlayPhase == OverlayPhase.RAMPING_UP || overlayPhase == OverlayPhase.FROZEN_FOR_MULTIFACE)
        ) {
            return true
        }
        // Boundary recovery: if max_duration_watchdog barely fired milliseconds before Stage 2
        // YuNet completed, recover seamlessly from RAMPING_DOWN into SUSTAINING_HOLD.
        return overlayPhase == OverlayPhase.RAMPING_DOWN &&
            lastOverlayScene == scene &&
            lastDismissReason == "max_duration_watchdog"
    }

    private fun syncStage2FreezeFlagLocked() {
        isLockscreenStage2FreezeActive =
            overlayPhase == OverlayPhase.FROZEN_FOR_MULTIFACE &&
            activeOverlayScene == FillLightScene.LOCKSCREEN
        val lockscreenOverlayPresent = activeOverlayView != null && (
            activeOverlayScene == FillLightScene.LOCKSCREEN ||
                (overlayPhase == OverlayPhase.RAMPING_DOWN && lastOverlayScene == FillLightScene.LOCKSCREEN)
            )
        isLockscreenFillActive = lockscreenOverlayPresent && overlayPhase != OverlayPhase.IDLE
    }

    private fun freezeRampForMultiFaceLocked() {
        val view = activeOverlayView ?: return
        val wasRampingDown = overlayPhase == OverlayPhase.RAMPING_DOWN
        if (overlayPhase != OverlayPhase.RAMPING_UP && !wasRampingDown) return

        val cfg = RemoteConfigClient.currentFresh()
        val scene = if (activeOverlayScene != FillLightScene.NONE) {
            activeOverlayScene
        } else {
            lastOverlayScene
        }
        if (wasRampingDown && !LowLightFillLightPolicy.isSceneAllowed(cfg, scene)) return

        activeRampAnimator?.cancel()
        activeRampAnimator = null
        activeSustainAnimator?.cancel()
        activeSustainAnimator = null
        activeDismissAnimator?.cancel()
        activeDismissAnimator = null

        overlayPhase = OverlayPhase.FROZEN_FOR_MULTIFACE
        activeOverlayScene = scene
        lastOverlayScene = scene
        sessionVerifiedOwner = true
        if (wasRampingDown) {
            // Clear premature watchdog cooldown stamp now that late-pickup Stage 1 succeeded
            lastAutoEndedAtMs = 0L
        }
        syncStage2FreezeFlagLocked()

        val curBri = lastAppliedBrightness01
        val userMaxBri = if (rampMaxTargetBrightness01 >= 0f) {
            rampMaxTargetBrightness01
        } else {
            LowLightFillLightPolicy.computeMaxTargetBrightness(cfg)
        }
        val freezeBri = LowLightFillLightPolicy.computeFreezeBrightnessOnMatch(
            currentBrightness01 = curBri,
            userMaxTarget01 = userMaxBri,
            wasRampingDown = wasRampingDown,
        )
        val curAlpha = view.currentHaloAlpha()
        val targetAlpha = if (wasRampingDown && cfg.lowLightHaloEnabled) {
            val effectiveMaxAlpha = if (activeMaxEdgeAlpha > 0) {
                activeMaxEdgeAlpha
            } else {
                LowLightFillLightPolicy.computeHaloEdgeAlpha(cfg, scene)
            }
            activeMaxEdgeAlpha = effectiveMaxAlpha
            maxOf(curAlpha, LowLightFillLightPolicy.computeSustainingHaloAlpha(effectiveMaxAlpha))
        } else {
            curAlpha
        }

        val needRescueLiftBri = wasRampingDown &&
            curBri >= 0f &&
            freezeBri > curBri + LowLightFillLightPolicy.MIN_BRIGHTNESS_UPDATE_DELTA
        val needRescueLiftAlpha = wasRampingDown && targetAlpha > curAlpha
        if (needRescueLiftBri || needRescueLiftAlpha) {
            var lastStepMs = 0L
            activeSustainAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = LowLightFillLightPolicy.RAMP_DOWN_RESCUE_EASE_DURATION_MS
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    if (overlayPhase != OverlayPhase.FROZEN_FOR_MULTIFACE || activeOverlayView !== view) {
                        return@addUpdateListener
                    }
                    val p = anim.animatedValue as Float
                    val smooth = p * p * (3f - 2f * p)
                    if (needRescueLiftAlpha) {
                        val nextAlpha = (curAlpha + (targetAlpha - curAlpha) * smooth)
                            .roundToInt()
                            .coerceIn(0, 255)
                        view.setHaloAlpha(nextAlpha)
                    }
                    if (needRescueLiftBri) {
                        val nowMs = SystemClock.elapsedRealtime()
                        if (p >= 1f || (nowMs - lastStepMs) >= LowLightFillLightPolicy.RAMP_STEP_INTERVAL_MS) {
                            lastStepMs = nowMs
                            val nextBri = (curBri + (freezeBri - curBri) * smooth).coerceIn(curBri, freezeBri)
                            lastAppliedBrightness01 = nextBri
                            updateViewBrightnessLocked(view, nextBri, force = (p >= 1f))
                        }
                    }
                }
                start()
            }
        }

        // Give Stage 2 YuNet probe guaranteed steady light without premature watchdog cutoff
        mainHandler.removeCallbacks(maxDurationShutoffRunnable)
        mainHandler.postDelayed(
            maxDurationShutoffRunnable,
            LowLightFillLightPolicy.MULTIFACE_FREEZE_EXTRA_WATCHDOG_MS,
        )
        ModuleLog.d(
            "[SystemUI] Low-light fill FROZEN for Stage 2 YuNet " +
                "(rescuedFromRampDown=$wasRampingDown, matchedBri=$curBri->$freezeBri, " +
                "haloAlpha=$curAlpha->$targetAlpha)"
        )
    }

    private fun enterSustainingHoldLocked(scene: FillLightScene, reason: String) {
        val view = activeOverlayView ?: return
        if (overlayPhase == OverlayPhase.SUSTAINING_HOLD) return
        val recoveringFromWatchdog = overlayPhase == OverlayPhase.RAMPING_DOWN &&
            lastDismissReason == "max_duration_watchdog"
        if (overlayPhase == OverlayPhase.RAMPING_DOWN && !recoveringFromWatchdog) return
        val cfg = RemoteConfigClient.currentFresh()
        if (!LowLightFillLightPolicy.isSceneAllowed(cfg, scene)) {
            dismissOverlayLocked(instant = false, reason = "sustain_disallowed")
            return
        }

        activeRampAnimator?.cancel()
        activeRampAnimator = null
        activeSustainAnimator?.cancel()
        activeSustainAnimator = null
        activeDismissAnimator?.cancel()
        activeDismissAnimator = null

        activeOverlayScene = scene
        lastOverlayScene = scene
        sessionVerifiedOwner = true
        if (recoveringFromWatchdog) {
            // Clear the premature watchdog cooldown stamp now that owner verification succeeded
            lastAutoEndedAtMs = 0L
        }

        val matchedBri = lastAppliedBrightness01
        val userMaxBri = if (rampMaxTargetBrightness01 >= 0f) {
            rampMaxTargetBrightness01
        } else {
            LowLightFillLightPolicy.computeMaxTargetBrightness(cfg)
        }
        val targetHoldBri = LowLightFillLightPolicy.computeSustainingHoldBrightness(
            matchedBrightness01 = matchedBri,
            userMaxTarget01 = userMaxBri,
            baselineBrightness01 = originalSystemBrightness01,
        )
        val startAlpha = view.currentHaloAlpha()
        val effectiveMaxAlpha = if (activeMaxEdgeAlpha > 0) {
            activeMaxEdgeAlpha
        } else {
            LowLightFillLightPolicy.computeHaloEdgeAlpha(cfg, scene)
        }
        activeMaxEdgeAlpha = effectiveMaxAlpha
        val targetHoldAlpha = if (cfg.lowLightHaloEnabled) {
            LowLightFillLightPolicy.computeSustainingHaloAlpha(effectiveMaxAlpha)
        } else {
            0
        }

        if (targetHoldBri < 0f && targetHoldAlpha <= 0) {
            dismissOverlayLocked(instant = false, reason = "sustain_not_needed")
            return
        }

        overlayPhase = OverlayPhase.SUSTAINING_HOLD
        syncStage2FreezeFlagLocked()
        val maxHoldMs = LowLightFillLightPolicy.resolveMaxSustainDurationMs(scene)
        mainHandler.removeCallbacks(maxDurationShutoffRunnable)
        mainHandler.postDelayed(maxDurationShutoffRunnable, maxHoldMs)

        val needBriEase = matchedBri >= 0f &&
            targetHoldBri >= 0f &&
            kotlin.math.abs(matchedBri - targetHoldBri) >=
            LowLightFillLightPolicy.computeEffectiveBrightnessUpdateDelta(targetHoldBri)
        val needAlphaEase = startAlpha != targetHoldAlpha

        if (needBriEase || needAlphaEase) {
            var lastStepMs = 0L
            activeSustainAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = LowLightFillLightPolicy.SUSTAIN_TRANSITION_DURATION_MS
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    if (overlayPhase != OverlayPhase.SUSTAINING_HOLD || activeOverlayView !== view) {
                        return@addUpdateListener
                    }
                    val p = anim.animatedValue as Float
                    val smooth = p * p * (3f - 2f * p)
                    if (needAlphaEase) {
                        val nextAlpha = (startAlpha + (targetHoldAlpha - startAlpha) * smooth)
                            .roundToInt()
                            .coerceIn(0, 255)
                        view.setHaloAlpha(nextAlpha)
                    }
                    if (needBriEase) {
                        val nowMs = SystemClock.elapsedRealtime()
                        if (p >= 1f || (nowMs - lastStepMs) >= LowLightFillLightPolicy.RAMP_STEP_INTERVAL_MS) {
                            lastStepMs = nowMs
                            val nextBri = LowLightFillLightPolicy.computeRampDownBrightness(
                                fromBrightness01 = matchedBri,
                                returnTargetBrightness01 = targetHoldBri,
                                progress01 = p,
                            )
                            lastAppliedBrightness01 = nextBri
                            updateViewBrightnessLocked(view, nextBri, force = (p >= 1f))
                        }
                    }
                }
                start()
            }
        }

        ModuleLog.d(
            "[SystemUI] Low-light fill SUSTAINING HOLD ($reason, scene=$scene, " +
                "bri=$matchedBri->$targetHoldBri, haloAlpha=$startAlpha->$targetHoldAlpha, " +
                "maxHold=${maxHoldMs}ms)"
        )
    }

    private fun cancelDelayedShowLocked() {
        delayedShowPending = false
        mainHandler.removeCallbacks(delayedShowRunnable)
    }

    private fun showOverlayLocked(
        cfg: ConfigSnapshot,
        scene: FillLightScene,
        manual: Boolean,
        reason: String,
    ) {
        val ctx = appContext ?: return
        val wm = windowManagerRef ?: return

        // If interrupting an active ramp-down, preserve the pre-boost baseline brightness and
        // seamlessly reverse upward from the current in-flight brightness/alpha without flashing.
        val interruptingRampDown = overlayPhase == OverlayPhase.RAMPING_DOWN && activeOverlayView != null
        val inFlightBri = if (interruptingRampDown && lastAppliedBrightness01 >= 0f) {
            lastAppliedBrightness01
        } else {
            null
        }
        val inFlightAlpha = if (interruptingRampDown) {
            activeOverlayView?.currentHaloAlpha() ?: 0
        } else {
            0
        }
        val preservedOriginal = if (interruptingRampDown) originalSystemBrightness01 else null

        val baselineBrightness = preservedOriginal ?: readCurrentScreenBrightness01(ctx)
        val effectiveStartBri = inFlightBri ?: baselineBrightness
        if (!LowLightFillLightPolicy.shouldAttachOverlay(cfg, scene, baselineBrightness)) {
            ModuleLog.d(
                "[SystemUI] Low-light fill skipped: display already bright enough ($baselineBrightness) " +
                    "and halo disabled"
            )
            return
        }

        activeRampAnimator?.cancel()
        activeRampAnimator = null
        activeSustainAnimator?.cancel()
        activeSustainAnimator = null
        activeDismissAnimator?.cancel()
        activeDismissAnimator = null
        overlayPhase = OverlayPhase.IDLE

        val maxTargetBrightness = LowLightFillLightPolicy.computeTargetScreenBrightness(
            config = cfg,
            scene = scene,
            currentScreenBrightness01 = baselineBrightness,
        )
        val initialBrightness = if (maxTargetBrightness >= 0f) {
            LowLightFillLightPolicy.computeRampBrightness(
                startBrightness01 = effectiveStartBri,
                maxTarget01 = maxTargetBrightness,
                progress01 = 0f,
            )
        } else {
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }

        val maxEdgeAlpha = LowLightFillLightPolicy.computeHaloEdgeAlpha(cfg, scene)
        val reusableView = if (interruptingRampDown) activeOverlayView else null
        val view: SoftHaloFillView
        val attachedWindowType: Int
        if (reusableView != null && reusableView.matchesConfig(cfg.lowLightHaloEnabled, cfg.lowLightHaloWidthDp)) {
            view = reusableView
            attachedWindowType = (view.layoutParams as? WindowManager.LayoutParams)?.type
                ?: TYPE_SECURE_SYSTEM_OVERLAY
            updateViewBrightnessLocked(view, initialBrightness, force = true)
        } else {
            detachViewLocked()
            val freshView = SoftHaloFillView(
                context = ctx,
                haloEnabled = cfg.lowLightHaloEnabled,
                widthDp = cfg.lowLightHaloWidthDp,
            ).apply {
                setHaloAlpha(inFlightAlpha)
            }
            val type = attachOverlayWithFallback(wm, freshView, initialBrightness)
            if (type == null) {
                ModuleLog.w("[SystemUI] Low-light fill overlay attach failed across all window types")
                return
            }
            view = freshView
            attachedWindowType = type
        }

        activeOverlayView = view
        activeOverlayScene = scene
        lastOverlayScene = scene
        lastDismissReason = ""
        sessionVerifiedOwner = false
        overlayPhase = OverlayPhase.RAMPING_UP
        syncStage2FreezeFlagLocked()
        activeBoostWasManual = manual
        rampStartedAtMs = SystemClock.elapsedRealtime()
        originalSystemBrightness01 = baselineBrightness
        rampStartBrightness01 = effectiveStartBri
        rampMaxTargetBrightness01 = maxTargetBrightness
        activeMaxEdgeAlpha = maxEdgeAlpha
        lastAppliedBrightness01 = initialBrightness
        lastSubmittedWmBrightness01 = initialBrightness

        val rampDurationMs = if (maxTargetBrightness >= 0f) {
            LowLightFillLightPolicy.computeRampUpDurationMs(
                startBrightness01 = effectiveStartBri,
                maxTarget01 = maxTargetBrightness,
            )
        } else {
            LowLightFillLightPolicy.MIN_RAMP_UP_DURATION_MS
        }

        val needsBrightnessRamp = maxTargetBrightness >= 0f
        val needsHaloRamp = cfg.lowLightHaloEnabled && maxEdgeAlpha > 0
        if (needsBrightnessRamp || needsHaloRamp) {
            val startAlpha = view.currentHaloAlpha()
            var lastBriStepTimeMs = SystemClock.elapsedRealtime()
            activeRampAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = rampDurationMs
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    if (overlayPhase != OverlayPhase.RAMPING_UP || activeOverlayView !== view) {
                        return@addUpdateListener
                    }
                    val progress = anim.animatedValue as Float
                    if (needsHaloRamp) {
                        val curveAlpha = LowLightFillLightPolicy.computeRampHaloAlpha(maxEdgeAlpha, progress)
                        val blended = if (startAlpha > 0) {
                            maxOf(curveAlpha, (startAlpha + (maxEdgeAlpha - startAlpha) * progress).roundToInt())
                        } else {
                            curveAlpha
                        }
                        view.setHaloAlpha(blended.coerceIn(0, maxEdgeAlpha))
                    }
                    if (needsBrightnessRamp) {
                        val nowMs = SystemClock.elapsedRealtime()
                        if (progress >= 1f || (nowMs - lastBriStepTimeMs) >= LowLightFillLightPolicy.RAMP_STEP_INTERVAL_MS) {
                            lastBriStepTimeMs = nowMs
                            val nextBri = LowLightFillLightPolicy.computeRampBrightness(
                                startBrightness01 = effectiveStartBri,
                                maxTarget01 = maxTargetBrightness,
                                progress01 = progress,
                                totalDurationMs = rampDurationMs,
                            )
                            lastAppliedBrightness01 = nextBri
                            updateViewBrightnessLocked(view, nextBri, force = (progress >= 1f))
                        }
                    }
                }
                start()
            }
        }

        val hardShutoffMs = maxOf(
            LowLightFillLightPolicy.MAX_FILL_DURATION_MS,
            rampDurationMs + LowLightFillLightPolicy.RAMP_HOLD_BUFFER_MS,
        )
        mainHandler.removeCallbacks(maxDurationShutoffRunnable)
        mainHandler.postDelayed(maxDurationShutoffRunnable, hardShutoffMs)

        ModuleLog.d(
            "[SystemUI] Low-light fill ON (scene=$scene, type=$attachedWindowType, manual=$manual, " +
                "reason=$reason, reverse=$interruptingRampDown, rampMs=$rampDurationMs, shutoffMs=$hardShutoffMs, " +
                "lux=${latestSignal.ambientLux}, normCurBri=$baselineBrightness, " +
                "startBri=$initialBrightness, maxBri=$maxTargetBrightness, " +
                "halo=${cfg.lowLightHaloEnabled}:${cfg.lowLightHaloWidthDp}dp, maxAlpha=$maxEdgeAlpha)"
        )
    }

    private fun dismissOverlayLocked(instant: Boolean, reason: String) {
        cancelDelayedShowLocked()
        activeRampAnimator?.cancel()
        activeRampAnimator = null
        mainHandler.removeCallbacks(maxDurationShutoffRunnable)

        val view = activeOverlayView
        val wasShowing = isShowingActiveOverlay
        val elapsedMs = if (wasShowing && rampStartedAtMs > 0L) {
            (SystemClock.elapsedRealtime() - rampStartedAtMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val fromBri = lastAppliedBrightness01
        val returnTargetBri = originalSystemBrightness01
        val endedByFailureOrTimeout = reason == "max_duration_watchdog" ||
            reason == "sustain_max_duration_watchdog" ||
            reason == "sustain_lost_owner_or_peeper" ||
            reason.startsWith("sustain_ended:")

        if (wasShowing) {
            val now = SystemClock.elapsedRealtime()
            if (activeBoostWasManual) {
                lastManualEndedAtMs = now
            } else if (LowLightFillLightPolicy.shouldApplyAutoCooldownOnDismiss(
                    sessionVerifiedOwner = sessionVerifiedOwner,
                    endedByFailureOrTimeout = endedByFailureOrTimeout,
                )
            ) {
                lastAutoEndedAtMs = now
            } else {
                // Cleanly completed owner-verified session (e.g. heads_up_done): allow immediate
                // back-to-back messages without tripping the 8-second anti-spam cooldown.
                lastAutoEndedAtMs = 0L
            }
            lastOverlayScene = activeOverlayScene
            lastDismissReason = reason
        }
        activeOverlayScene = FillLightScene.NONE
        sessionVerifiedOwner = false
        rampStartedAtMs = 0L
        rampStartBrightness01 = null
        rampMaxTargetBrightness01 = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

        activeSustainAnimator?.cancel()
        activeSustainAnimator = null

        if (view == null) {
            activeDismissAnimator?.cancel()
            activeDismissAnimator = null
            overlayPhase = OverlayPhase.IDLE
            syncStage2FreezeFlagLocked()
            originalSystemBrightness01 = null
            lastAppliedBrightness01 = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            lastSubmittedWmBrightness01 = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            return
        }

        if (instant) {
            activeDismissAnimator?.cancel()
            activeDismissAnimator = null
            overlayPhase = OverlayPhase.IDLE
            syncStage2FreezeFlagLocked()
            originalSystemBrightness01 = null
            lastAppliedBrightness01 = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            lastSubmittedWmBrightness01 = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            updateViewBrightnessLocked(view, WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, force = true)
            detachViewLocked()
            if (wasShowing) {
                ModuleLog.d(
                    "[SystemUI] Low-light fill OFF instant (reason=$reason, finalBri=$fromBri, " +
                        "elapsed=${elapsedMs}ms)"
                )
            }
            return
        }

        if (overlayPhase == OverlayPhase.RAMPING_DOWN && activeDismissAnimator?.isRunning == true) {
            return
        }

        val currentAlpha = view.currentHaloAlpha()
        val needsBrightnessRampDown = fromBri >= 0f &&
            (returnTargetBri == null ||
                fromBri > returnTargetBri + LowLightFillLightPolicy.computeEffectiveBrightnessUpdateDelta(returnTargetBri))
        val needsAlphaFade = currentAlpha > 4

        if (!needsBrightnessRampDown && !needsAlphaFade) {
            overlayPhase = OverlayPhase.IDLE
            syncStage2FreezeFlagLocked()
            originalSystemBrightness01 = null
            lastAppliedBrightness01 = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            lastSubmittedWmBrightness01 = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            updateViewBrightnessLocked(view, WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, force = true)
            detachViewLocked()
            if (wasShowing) {
                ModuleLog.d(
                    "[SystemUI] Low-light fill OFF immediate-clean (reason=$reason, finalBri=$fromBri, " +
                        "elapsed=${elapsedMs}ms)"
                )
            }
            return
        }

        // Smoothly ramp BOTH screen backlight (constant-velocity trapezoidal Gamma 2.4 curve) and
        // halo alpha back down to pre-boost baseline, releasing BRIGHTNESS_OVERRIDE_NONE only after
        // landing cleanly on the original display brightness.
        val rampDownDurationMs = if (needsBrightnessRampDown) {
            LowLightFillLightPolicy.computeRampDownDurationMs(
                fromBrightness01 = fromBri,
                returnTargetBrightness01 = returnTargetBri,
            )
        } else {
            LowLightFillLightPolicy.MIN_RAMP_DOWN_DURATION_MS
        }
        activeDismissAnimator?.cancel()
        overlayPhase = OverlayPhase.RAMPING_DOWN
        syncStage2FreezeFlagLocked()
        var lastBriStepTimeMs = 0L
        activeDismissAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = rampDownDurationMs
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                if (overlayPhase != OverlayPhase.RAMPING_DOWN || activeOverlayView !== view) return@addUpdateListener
                val p = anim.animatedValue as Float
                if (needsAlphaFade) {
                    val alphaFrac = LowLightFillLightPolicy.computeTrapezoidalFraction(
                        elapsedMs = p * rampDownDurationMs.toFloat(),
                        totalDurationMs = rampDownDurationMs.toFloat(),
                        kneeMs = LowLightFillLightPolicy.RAMP_DOWN_KNEE_MS.toFloat(),
                    )
                    view.setHaloAlpha((currentAlpha * (1f - alphaFrac)).roundToInt().coerceIn(0, 255))
                }
                if (needsBrightnessRampDown) {
                    val nowMs = SystemClock.elapsedRealtime()
                    if (p >= 1f || (nowMs - lastBriStepTimeMs) >= LowLightFillLightPolicy.RAMP_STEP_INTERVAL_MS) {
                        lastBriStepTimeMs = nowMs
                        val nextBri = LowLightFillLightPolicy.computeRampDownBrightness(
                            fromBrightness01 = fromBri,
                            returnTargetBrightness01 = returnTargetBri,
                            progress01 = p,
                            totalDurationMs = rampDownDurationMs,
                        )
                        lastAppliedBrightness01 = nextBri
                        updateViewBrightnessLocked(view, nextBri, force = (p >= 1f))
                    }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var canceled = false
                override fun onAnimationCancel(animation: Animator) {
                    canceled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (canceled) return
                    if (activeOverlayView === view && overlayPhase == OverlayPhase.RAMPING_DOWN) {
                        overlayPhase = OverlayPhase.IDLE
                        syncStage2FreezeFlagLocked()
                        activeDismissAnimator = null
                        originalSystemBrightness01 = null
                        lastAppliedBrightness01 = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                        lastSubmittedWmBrightness01 = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                        updateViewBrightnessLocked(
                            view,
                            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE,
                            force = true,
                        )
                        detachViewLocked()
                    }
                }
            })
            start()
        }
        if (wasShowing) {
            ModuleLog.d(
                "[SystemUI] Low-light fill ramping DOWN (reason=$reason, durMs=$rampDownDurationMs, " +
                    "fromBri=$fromBri -> targetBri=$returnTargetBri, elapsed=${elapsedMs}ms)"
            )
        }
    }

    private fun attachOverlayWithFallback(
        wm: WindowManager,
        view: View,
        initialBrightness: Float,
    ): Int? {
        val types = intArrayOf(
            TYPE_SECURE_SYSTEM_OVERLAY,
            TYPE_VOLUME_OVERLAY,
            TYPE_STATUS_BAR_SUB_PANEL,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        )
        for (windowType in types) {
            val lp = buildLayoutParams(windowType, initialBrightness)
            val ok = try {
                wm.addView(view, lp)
                true
            } catch (_: Throwable) {
                false
            }
            if (ok) return windowType
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun buildLayoutParams(windowType: Int, targetBrightness: Float): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            title = "HyperAntiPeepSoftFill"
            screenBrightness = targetBrightness
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun updateViewBrightnessLocked(
        view: View,
        brightness: Float,
        force: Boolean = false,
    ) {
        val wm = windowManagerRef ?: return
        val lp = view.layoutParams as? WindowManager.LayoutParams ?: return
        val minDelta = LowLightFillLightPolicy.computeEffectiveBrightnessUpdateDelta(brightness)
        if (!force &&
            brightness >= 0f &&
            lastSubmittedWmBrightness01 >= 0f &&
            kotlin.math.abs(brightness - lastSubmittedWmBrightness01) < minDelta
        ) {
            return
        }
        if (lp.screenBrightness == brightness) return
        lp.screenBrightness = brightness
        lastSubmittedWmBrightness01 = brightness
        try {
            wm.updateViewLayout(view, lp)
        } catch (_: Throwable) {
            // View may have detached concurrently
        }
    }

    private fun detachViewLocked() {
        val view = activeOverlayView ?: return
        activeOverlayView = null
        activeMaxEdgeAlpha = 0
        lastOverlayScene = FillLightScene.NONE
        lastDismissReason = ""
        val wm = windowManagerRef ?: return
        try {
            if (view.isAttachedToWindow) {
                wm.removeViewImmediate(view)
            } else {
                wm.removeView(view)
            }
        } catch (_: Throwable) {
            try {
                wm.removeView(view)
            } catch (_: Throwable) {
                // Already detached
            }
        }
    }

    private fun readCurrentScreenBrightness01(context: Context): Float? {
        // 1. Prefer Display.getBrightnessInfo() so raw hardware brightness is normalized against
        //    this device's actual [brightnessMinimum..min(brightnessMaximum, hbmTransitionPoint)]
        //    range — eliminating 50% start dips on HBM OLED panels (e.g., hbmTransitionPoint=0.4999).
        val fromBrightnessInfo = runCatching {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
                ?: return@runCatching null
            val display = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return@runCatching null
            val info = display.javaClass.getMethod("getBrightnessInfo").invoke(display) ?: return@runCatching null
            val cls = info.javaClass
            val raw = (cls.getField("brightness").get(info) as? Float) ?: return@runCatching null
            val minBri = runCatching { cls.getField("brightnessMinimum").get(info) as? Float }.getOrNull() ?: 0f
            val maxBri = runCatching { cls.getField("brightnessMaximum").get(info) as? Float }.getOrNull() ?: 1f
            val hbmPt = runCatching { cls.getField("hbmTransitionPoint").get(info) as? Float }.getOrNull() ?: maxBri
            LowLightFillLightPolicy.normalizeHardwareBrightnessToOverride01(
                rawBrightness = raw,
                brightnessMin = minBri,
                brightnessMax = maxBri,
                hbmTransitionPoint = hbmPt,
            )
        }.getOrNull()
        if (fromBrightnessInfo != null) return fromBrightnessInfo

        // 2. Fallback: DisplayManager.getBrightness(DEFAULT_DISPLAY)
        val dmBrightness = runCatching {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) ?: return@runCatching null
            val m = dm.javaClass.getMethod("getBrightness", Int::class.javaPrimitiveType)
            val v = m.invoke(dm, android.view.Display.DEFAULT_DISPLAY) as? Float
            if (v != null && !v.isNaN() && v in 0f..1f) v else null
        }.getOrNull()
        if (dmBrightness != null) return dmBrightness

        // 3. Fallback: Settings.System.SCREEN_BRIGHTNESS normalized by PowerManager's true hardware max
        return runCatching {
            val raw = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
            if (raw < 0) return@runCatching null
            val maxSetting = resolveMaxBrightnessSetting()
            val denom = when {
                maxSetting > 0 && raw <= maxSetting -> maxSetting.toFloat()
                raw <= 255 -> 255f
                raw <= 4095 -> 4095f
                else -> 16383f
            }
            (raw.toFloat() / denom).coerceIn(0f, 1f)
        }.getOrNull()
    }

    private fun resolveMaxBrightnessSetting(): Int {
        val cached = cachedMaxBrightnessSetting
        if (cached > 0) return cached
        val resolved = runCatching {
            val pm = powerManagerRef ?: return@runCatching -1
            val method = pm.javaClass.getMethod("getMaximumScreenBrightnessSetting")
            (method.invoke(pm) as? Int)?.takeIf { it > 0 } ?: -1
        }.getOrDefault(-1)
        if (resolved > 0) {
            cachedMaxBrightnessSetting = resolved
        }
        return resolved
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    /**
     * Renders a unified, eye-friendly warm-white (`#FFF6E8`, ~4500K) 4-edge perimeter soft halo
     * hugging all physical screen borders and concentric display R-corners (`RoundedCorner` API)
     * at an exact user-configurable width (`10..50 dp`), automatically adapting across any phone
     * corner curvature, aspect ratio, foldable screen, or orientation with mathematically seamless
     * corner joins and zero per-frame shader allocations.
     */
    private class SoftHaloFillView(
        context: Context,
        private val haloEnabled: Boolean,
        private val widthDp: Int,
    ) : View(context) {
        private val topPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bottomPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val leftPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val tlPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val trPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val blPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val brPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        private var cachedW = 0
        private var cachedH = 0
        private var cachedCorners: LowLightFillLightPolicy.HaloCornerRadii? = null
        private var geometry: LowLightFillLightPolicy.HaloFrameGeometry? = null
        private var haloAlpha = 0

        fun matchesConfig(enabled: Boolean, targetWidthDp: Int): Boolean {
            return haloEnabled == enabled && widthDp == targetWidthDp
        }

        fun currentHaloAlpha(): Int = haloAlpha

        fun setHaloAlpha(alpha: Int) {
            val clamped = alpha.coerceIn(0, 255)
            if (haloAlpha == clamped) return
            haloAlpha = clamped
            applyPaintAlpha(clamped)
            invalidate()
        }

        override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
            val resolved = resolvePhysicalCornerRadii(insets)
            if (cachedW > 0 && cachedH > 0 && resolved != cachedCorners) {
                rebuildShaders(cachedW, cachedH, resolved)
                invalidate()
            }
            return super.onApplyWindowInsets(insets)
        }

        private fun resolvePhysicalCornerRadii(
            insets: WindowInsets? = rootWindowInsets,
        ): LowLightFillLightPolicy.HaloCornerRadii {
            fun cornerRadius(position: Int): Float {
                val fromInsets = insets?.getRoundedCorner(position)?.radius
                if (fromInsets != null && fromInsets >= 0) return fromInsets.toFloat()
                val fromDisplay = display?.getRoundedCorner(position)?.radius
                if (fromDisplay != null && fromDisplay >= 0) return fromDisplay.toFloat()
                return 0f
            }
            return LowLightFillLightPolicy.HaloCornerRadii(
                topLeft = cornerRadius(RoundedCorner.POSITION_TOP_LEFT),
                topRight = cornerRadius(RoundedCorner.POSITION_TOP_RIGHT),
                bottomLeft = cornerRadius(RoundedCorner.POSITION_BOTTOM_LEFT),
                bottomRight = cornerRadius(RoundedCorner.POSITION_BOTTOM_RIGHT),
            )
        }

        private fun applyPaintAlpha(alpha: Int) {
            topPaint.alpha = alpha
            bottomPaint.alpha = alpha
            leftPaint.alpha = alpha
            rightPaint.alpha = alpha
            tlPaint.alpha = alpha
            trPaint.alpha = alpha
            blPaint.alpha = alpha
            brPaint.alpha = alpha
        }

        private fun buildCornerShader(cx: Float, cy: Float, extent: Float, innerStop: Float): RadialGradient {
            val span = (1f - innerStop).coerceAtLeast(0.02f)
            val colors: IntArray
            val stops: FloatArray
            if (innerStop > 0.001f) {
                colors = intArrayOf(
                    Color.argb(0, 255, 246, 232),
                    Color.argb(0, 255, 246, 232),
                    Color.argb(42, 255, 246, 232),
                    Color.argb(128, 255, 246, 232),
                    Color.argb(210, 255, 246, 232),
                    Color.argb(255, 255, 246, 232),
                )
                stops = floatArrayOf(
                    0f,
                    innerStop,
                    innerStop + 0.26f * span,
                    innerStop + 0.52f * span,
                    innerStop + 0.78f * span,
                    1f,
                )
            } else {
                colors = intArrayOf(
                    Color.argb(0, 255, 246, 232),
                    Color.argb(42, 255, 246, 232),
                    Color.argb(128, 255, 246, 232),
                    Color.argb(210, 255, 246, 232),
                    Color.argb(255, 255, 246, 232),
                )
                stops = floatArrayOf(0f, 0.26f, 0.52f, 0.78f, 1f)
            }
            return RadialGradient(cx, cy, extent, colors, stops, Shader.TileMode.CLAMP)
        }

        private fun rebuildShaders(
            w: Int,
            h: Int,
            corners: LowLightFillLightPolicy.HaloCornerRadii = resolvePhysicalCornerRadii(),
        ) {
            cachedW = w
            cachedH = h
            cachedCorners = corners
            val shortSide = min(w, h)
            val rawBand = LowLightFillLightPolicy.computeHaloWidthPx(
                widthDp = widthDp,
                density = resources.displayMetrics.density,
                shortSidePx = shortSide,
            )
            val geom = LowLightFillLightPolicy.computeHaloFrameGeometry(
                widthPx = w,
                heightPx = h,
                bandPx = rawBand,
                physicalCorners = corners,
            )
            geometry = geom
            val band = geom.bandPx
            val wf = w.toFloat()
            val hf = h.toFloat()

            // Smooth 5-stop cosine-eased feather from outer bezel (1.0) to transparent inner edge (0.0)
            val edgeColors = intArrayOf(
                Color.argb(255, 255, 246, 232),
                Color.argb(210, 255, 246, 232),
                Color.argb(128, 255, 246, 232),
                Color.argb(42, 255, 246, 232),
                Color.argb(0, 255, 246, 232),
            )
            val edgeStops = floatArrayOf(0f, 0.22f, 0.48f, 0.74f, 1f)

            topPaint.shader = LinearGradient(0f, 0f, 0f, band, edgeColors, edgeStops, Shader.TileMode.CLAMP)
            bottomPaint.shader = LinearGradient(0f, hf, 0f, hf - band, edgeColors, edgeStops, Shader.TileMode.CLAMP)
            leftPaint.shader = LinearGradient(0f, 0f, band, 0f, edgeColors, edgeStops, Shader.TileMode.CLAMP)
            rightPaint.shader = LinearGradient(wf, 0f, wf - band, 0f, edgeColors, edgeStops, Shader.TileMode.CLAMP)

            tlPaint.shader = buildCornerShader(
                cx = geom.topLeftExtent,
                cy = geom.topLeftExtent,
                extent = geom.topLeftExtent,
                innerStop = geom.innerStop(geom.topLeftExtent),
            )
            trPaint.shader = buildCornerShader(
                cx = wf - geom.topRightExtent,
                cy = geom.topRightExtent,
                extent = geom.topRightExtent,
                innerStop = geom.innerStop(geom.topRightExtent),
            )
            blPaint.shader = buildCornerShader(
                cx = geom.bottomLeftExtent,
                cy = hf - geom.bottomLeftExtent,
                extent = geom.bottomLeftExtent,
                innerStop = geom.innerStop(geom.bottomLeftExtent),
            )
            brPaint.shader = buildCornerShader(
                cx = wf - geom.bottomRightExtent,
                cy = hf - geom.bottomRightExtent,
                extent = geom.bottomRightExtent,
                innerStop = geom.innerStop(geom.bottomRightExtent),
            )

            applyPaintAlpha(haloAlpha)
        }

        override fun onDraw(canvas: Canvas) {
            if (!haloEnabled || haloAlpha <= 0) return
            val w = width
            val h = height
            if (w <= 0 || h <= 0) return
            if (w != cachedW || h != cachedH || geometry == null) {
                rebuildShaders(w, h)
            }
            val g = geometry ?: return
            val b = g.bandPx
            val wf = w.toFloat()
            val hf = h.toFloat()

            // 4 non-overlapping straight edge bands bounded strictly between the 4 concentric corners
            if (wf > g.topLeftExtent + g.topRightExtent) {
                canvas.drawRect(g.topLeftExtent, 0f, wf - g.topRightExtent, b, topPaint)
            }
            if (wf > g.bottomLeftExtent + g.bottomRightExtent) {
                canvas.drawRect(g.bottomLeftExtent, hf - b, wf - g.bottomRightExtent, hf, bottomPaint)
            }
            if (hf > g.topLeftExtent + g.bottomLeftExtent) {
                canvas.drawRect(0f, g.topLeftExtent, b, hf - g.bottomLeftExtent, leftPaint)
            }
            if (hf > g.topRightExtent + g.bottomRightExtent) {
                canvas.drawRect(wf - b, g.topRightExtent, wf, hf - g.bottomRightExtent, rightPaint)
            }

            // 4 concentric rounded corner quadrants seamlessly matching physical display glass R-corners
            canvas.drawRect(0f, 0f, g.topLeftExtent, g.topLeftExtent, tlPaint)
            canvas.drawRect(wf - g.topRightExtent, 0f, wf, g.topRightExtent, trPaint)
            canvas.drawRect(0f, hf - g.bottomLeftExtent, g.bottomLeftExtent, hf, blPaint)
            canvas.drawRect(wf - g.bottomRightExtent, hf - g.bottomRightExtent, wf, hf, brPaint)
        }
    }
}
