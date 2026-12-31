package io.github.hyperantipeep.xposed.engine

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Binder
import android.os.Handler
import android.os.SystemClock
import io.github.hyperantipeep.config.AntiPeepConfig
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.xposed.ModuleLog
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * On-demand ambient light reader active ONLY while an [AntiPeepEngine] verification session is
 * running (0% standby / idle sensor power usage).
 */
interface AmbientLightProvider {
    fun onSessionActiveChanged(active: Boolean)

    /** Latest ambient illuminance in lux, or null if unavailable / stale. */
    fun currentLux(): Float?

    /**
     * Registers a listener notified when a fresh ambient light sample arrives for an active
     * session (first sample of the session or whenever crossing a low-light threshold zone).
     */
    fun setOnLuxChangedListener(listener: ((Float) -> Unit)?) = Unit
}

/**
 * Snapshot pushed by [AntiPeepEngine] to SystemUI's fill-light coordinator whenever dark-light
 * status or verification progress changes.
 */
data class LowLightSignal(
    val active: Boolean,
    val needsOwnerVerification: Boolean,
    val ambientLux: Float?,
    val halLowLightHint: Boolean,
    val cameraMeanY: Float?,
    val ownerMatchedAwaitingMultiFace: Boolean = false,
    val verifiedGuardingActive: Boolean = false,
)

/**
 * Pure-JVM decision & signal-processing policy for extreme low-light recognition optimization.
 *
 * Strictly preserves owner-verification security (never skips face auth or multi-face peeper
 * checks); instead extends exposure headroom, lifts dark YuNet frames without amplifying covered-lens
 * noise, suppresses dark-frame false no-face re-hides after a fresh owner match, and drives the
 * gentle screen fill-light controller.
 */
internal object LowLightPolicy {
    const val LOW_LIGHT_LUX_THRESHOLD = 8.0f
    const val FILL_LIGHT_LUX_THRESHOLD = 5.0f
    const val FILL_LIGHT_HINT_MAX_LUX = 15.0f
    const val DIM_CAMERA_MEAN_Y = 45.0f
    const val EXTREME_DARK_CAMERA_MEAN_Y = 28.0f
    const val LOW_LIGHT_HINT_MEMORY_MS = 10_000L
    const val CAMERA_MEAN_Y_MEMORY_MS = 10_000L

    private const val MIN_STRETCH_SPAN = 16
    private const val MAX_STRETCH_P98 = 195
    private const val MIN_STRETCH_DIVISOR = 48f

    fun isLowLightCondition(
        ambientLux: Float?,
        recentLowLightHint: Boolean,
        recentMeanY: Float?,
    ): Boolean {
        if (recentLowLightHint) return true
        if (ambientLux != null && ambientLux >= 0f && ambientLux < LOW_LIGHT_LUX_THRESHOLD) {
            return true
        }
        if (recentMeanY != null && recentMeanY in 0f..<DIM_CAMERA_MEAN_Y) {
            return true
        }
        return false
    }

    fun resolveWatchdogTimeoutMs(
        config: ConfigSnapshot,
        isPresenceRecheck: Boolean,
        isLowLight: Boolean,
    ): Long {
        val configuredInitial = config.initialTimeoutMs.toLong()
        if (isPresenceRecheck) {
            val baseRecheck = minOf(configuredInitial, AntiPeepProtocol.RECHECK_ATTEMPT_TIMEOUT_MS)
            if (!isLowLight) return baseRecheck
            val lowLightRecheck = minOf(configuredInitial, AntiPeepProtocol.LOW_LIGHT_RECHECK_TIMEOUT_MS)
            return maxOf(baseRecheck, lowLightRecheck)
        }
        if (!isLowLight) return configuredInitial
        val lowLightFloorMs = if (
            config.lowLightFillMode != io.github.hyperantipeep.config.LowLightFillMode.OFF &&
            config.lowLightFillMaxBrightness > AntiPeepConfig.LOW_LIGHT_FILL_HIGH_BRIGHTNESS_WARNING_THRESHOLD
        ) {
            AntiPeepProtocol.LOW_LIGHT_HIGH_CAP_INITIAL_TIMEOUT_MS
        } else {
            AntiPeepProtocol.LOW_LIGHT_INITIAL_TIMEOUT_MS
        }
        return maxOf(configuredInitial, lowLightFloorMs)
            .coerceAtMost(AntiPeepConfig.INITIAL_TIMEOUT_RANGE.last.toLong())
    }

    /**
     * Prevents Stage 2 (Camera2 + YuNet) from causing a false re-hide immediately after Stage 1
     * (`MiuiFaceManager`) verified the owner in extreme darkness where YuNet cannot separate a
     * pitch-dark face from background (`faceCount == 0`). Multi-face (`>= 2`) is NEVER suppressed.
     *
     * Once Camera2 + YuNet has already detected at least one face (`sessionObservedYuNetFace = true`)
     * under the current session's lighting (e.g., active Scheme 3B sustaining glow where real faces
     * read `meanY ≈ 13..21, faceCount = 1`), a subsequent `faceCount == 0` is treated as genuine
     * face-away rather than dark-sensor blindness (single-frame dips remain guarded by `hideGraceMs`).
     */
    fun shouldSuppressDarkNoFaceRehide(
        frameMeanY: Float,
        ambientLux: Float?,
        recentLowLightHint: Boolean,
        sessionObservedYuNetFace: Boolean = false,
    ): Boolean {
        if (frameMeanY < 0f) return false
        if (sessionObservedYuNetFace) return false
        if (frameMeanY < EXTREME_DARK_CAMERA_MEAN_Y) return true
        return frameMeanY < DIM_CAMERA_MEAN_Y &&
            (recentLowLightHint || (ambientLux != null && ambientLux >= 0f && ambientLux < LOW_LIGHT_LUX_THRESHOLD))
    }

    fun computeCamera2LowLightAeCompensation(
        minStep: Int,
        maxStep: Int,
        stepNumerator: Int,
        stepDenominator: Int,
        targetEv: Float = 1.5f,
    ): Int {
        if (maxStep <= 0 || stepNumerator <= 0 || stepDenominator <= 0 || targetEv <= 0f) return 0
        val stepEv = stepNumerator.toFloat() / stepDenominator.toFloat()
        if (stepEv <= 0f) return 0
        val steps = (targetEv / stepEv).roundToInt()
        return steps.coerceIn(maxOf(0, minStep), maxStep)
    }

    /**
     * Chooses a variable Camera2 AE FPS range that lets the front sensor lengthen shutter exposure
     * in dark rooms (min FPS in 5..15) while keeping snappy preview cadence (max FPS >= 24).
     */
    fun selectLowLightFpsRange(availableRanges: List<Pair<Int, Int>>): Pair<Int, Int>? {
        val variable = availableRanges.filter { (low, high) ->
            low in 5..15 && high >= 24 && high > low
        }
        if (variable.isEmpty()) return null
        val preferred = variable.filter { (low, high) -> low >= 8 && high >= 30 }
        if (preferred.isNotEmpty()) {
            return preferred.minByOrNull { (low, high) -> low * 100 - high }
        }
        return variable.minByOrNull { (low, high) -> low * 100 - high }
    }

    fun computeAdaptiveGamma(
        meanY: Float,
        lowLightThreshold: Float = 68f,
    ): Float {
        if (meanY >= lowLightThreshold) return 1.0f
        if (meanY <= 20f) return 0.40f
        if (meanY <= 45f) {
            val t = (meanY - 20f) / 25f
            return 0.40f + t * (0.55f - 0.40f)
        }
        val denom = (lowLightThreshold - 45f).coerceAtLeast(1f)
        val t = ((meanY - 45f) / denom).coerceIn(0f, 1f)
        return 0.55f + t * (0.70f - 0.55f)
    }

    /**
     * Builds a 256-entry tone-mapping LUT combining adaptive gamma with noise-guarded percentile
     * contrast stretching. Uniform covered-lens black frames (`p98 - p02 < 16`) skip stretching so
     * thermal noise is never amplified into false faces.
     */
    fun buildAdaptiveLowLightLut(
        meanY: Float,
        p02: Int,
        p98: Int,
        lowLightThreshold: Float = 68f,
        outLut: FloatArray? = null,
    ): FloatArray {
        val lut = outLut?.takeIf { it.size == 256 } ?: FloatArray(256)
        if (meanY >= lowLightThreshold) {
            for (i in 0..255) lut[i] = i.toFloat()
            return lut
        }
        val gamma = computeAdaptiveGamma(meanY, lowLightThreshold).toDouble()
        val span = p98 - p02
        val applyStretch = span >= MIN_STRETCH_SPAN && p98 < MAX_STRETCH_P98
        val blackFloor = if (applyStretch) (p02 - 2).coerceAtLeast(0).toFloat() else 0f
        val whiteCeil = if (applyStretch) {
            maxOf(p98.toFloat(), blackFloor + MIN_STRETCH_DIVISOR).coerceAtMost(255f)
        } else {
            255f
        }
        val invRange = 1f / (whiteCeil - blackFloor).coerceAtLeast(1f)
        for (v in 0..255) {
            val norm = ((v.toFloat() - blackFloor) * invRange).coerceIn(0f, 1f)
            lut[v] = (255.0 * norm.toDouble().pow(gamma)).toFloat().coerceIn(0f, 255f)
        }
        return lut
    }
}

/**
 * Production Android `Sensor.TYPE_LIGHT` wrapper running on the engine background thread inside
 * `com.android.systemui`. Registers ONLY during active verification sessions and unregisters
 * immediately once idle.
 */
class SensorAmbientLightProvider(
    private val context: Context,
    private val handler: Handler,
) : AmbientLightProvider {

    @Volatile
    private var sensorManager: SensorManager? = null

    @Volatile
    private var lightSensor: Sensor? = null

    @Volatile
    private var sensorResolved: Boolean = false

    @Volatile
    private var registered: Boolean = false

    @Volatile
    private var latestLux: Float? = null

    @Volatile
    private var lastSampleAtMs: Long = 0L

    @Volatile
    private var onLuxChangedListener: ((Float) -> Unit)? = null

    private var sessionFirstSampleDelivered: Boolean = false
    private var lastReportedZone: Int = ZONE_UNKNOWN

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            val lux = event?.values?.firstOrNull() ?: return
            if (!lux.isNaN() && lux >= 0f) {
                latestLux = lux
                lastSampleAtMs = SystemClock.elapsedRealtime()
                val zone = classifyLuxZone(lux)
                if (registered && (!sessionFirstSampleDelivered || zone != lastReportedZone)) {
                    sessionFirstSampleDelivered = true
                    lastReportedZone = zone
                    onLuxChangedListener?.invoke(lux)
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    override fun setOnLuxChangedListener(listener: ((Float) -> Unit)?) {
        onLuxChangedListener = listener
    }

    private fun resolveSensor() {
        if (sensorResolved) return
        sensorResolved = true
        val token = Binder.clearCallingIdentity()
        try {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            sensorManager = sm
            lightSensor = sm?.getDefaultSensor(Sensor.TYPE_LIGHT)
        } catch (tr: Throwable) {
            ModuleLog.d("[SystemUI] Ambient light sensor lookup failed: ${tr.message}")
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun onSessionActiveChanged(active: Boolean) {
        resolveSensor()
        val sm = sensorManager ?: return
        val sensor = lightSensor ?: return
        if (active == registered) return
        val token = Binder.clearCallingIdentity()
        try {
            if (active) {
                sessionFirstSampleDelivered = false
                lastReportedZone = ZONE_UNKNOWN
                registered = sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI, handler)
            } else {
                sm.unregisterListener(listener)
                registered = false
                sessionFirstSampleDelivered = false
                lastReportedZone = ZONE_UNKNOWN
            }
        } catch (tr: Throwable) {
            registered = false
            ModuleLog.d("[SystemUI] Ambient light listener toggle(active=$active) failed: ${tr.message}")
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun currentLux(): Float? {
        val lux = latestLux ?: return null
        if (registered) return lux
        val age = (SystemClock.elapsedRealtime() - lastSampleAtMs).coerceAtLeast(0L)
        return if (age <= IDLE_CACHE_TTL_MS) lux else null
    }

    companion object {
        private const val IDLE_CACHE_TTL_MS = 15_000L
        private const val ZONE_UNKNOWN = -1
        private const val ZONE_EXTREME_DARK = 0
        private const val ZONE_LOW_LIGHT = 1
        private const val ZONE_DIM = 2
        private const val ZONE_BRIGHT = 3

        internal fun classifyLuxZone(lux: Float): Int {
            return when {
                lux <= LowLightPolicy.FILL_LIGHT_LUX_THRESHOLD -> ZONE_EXTREME_DARK
                lux < LowLightPolicy.LOW_LIGHT_LUX_THRESHOLD -> ZONE_LOW_LIGHT
                lux <= LowLightPolicy.FILL_LIGHT_HINT_MAX_LUX -> ZONE_DIM
                else -> ZONE_BRIGHT
            }
        }
    }
}
