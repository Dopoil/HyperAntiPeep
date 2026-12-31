package io.github.hyperantipeep.xposed.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.PointF
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.display.DisplayManager
import android.media.FaceDetector
import android.media.Image
import android.media.ImageReader
import android.os.Binder
import android.os.Handler
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Display
import android.view.Surface
import io.github.hyperantipeep.xposed.ModuleLog
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

sealed class MultiFaceResult {
    data class SingleOrNoFace(
        val faceCount: Int,
        val meanY: Float = -1f,
    ) : MultiFaceResult()
    data class MultiFaceDetected(val faceCount: Int) : MultiFaceResult()
    data class Unavailable(
        val reason: String,
        val isPermissionError: Boolean = false,
        val isRetryableBusy: Boolean = false,
    ) : MultiFaceResult()
}

interface MultiFaceProbe {
    fun isSupported(): Boolean
    fun probe(onResult: (MultiFaceResult) -> Unit): CancelHandle
    fun probe(isLowLightHint: Boolean, onResult: (MultiFaceResult) -> Unit): CancelHandle = probe(onResult)
}

/**
 * Pure-JVM geometry, rotation, contrast LUT, and cross-detector fusion helpers for hybrid
 * multi-face detection.
 */
internal object MultiFaceGeometry {
    data class Dim(val width: Int, val height: Int)
    data class NormPoint(val x: Float, val y: Float)

    data class NormRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
    }

    /** Shadow-lifting gamma LUT (gamma = 0.62) to reveal dimmer distant bystanders behind a screen-lit owner. */
    val SHADOW_LIFT_LUT: IntArray = IntArray(256) { i ->
        (255.0 * (i / 255.0).pow(0.62)).roundToInt().coerceIn(0, 255)
    }

    fun selectPreviewDim(
        candidates: List<Dim>,
        activeWidth: Int,
        activeHeight: Int,
    ): Dim {
        if (candidates.isEmpty()) return Dim(640, 480)
        val sensorRatio = if (activeWidth > 0 && activeHeight > 0) {
            activeWidth.toDouble() / activeHeight.toDouble()
        } else {
            4.0 / 3.0
        }

        val nativeFullFov = candidates.filter { dim ->
            if (dim.width !in 480..1280 || dim.height < 360) return@filter false
            if (dim.width % 2 != 0 || dim.height % 2 != 0) return@filter false
            val ratio = dim.width.toDouble() / dim.height.toDouble()
            abs(ratio - sensorRatio) <= 0.06
        }
        if (nativeFullFov.isNotEmpty()) {
            val vgaOrAbove = nativeFullFov.filter { it.width >= 640 && it.height >= 480 }
            if (vgaOrAbove.isNotEmpty()) {
                return vgaOrAbove.minByOrNull { it.width * it.height } ?: vgaOrAbove.first()
            }
            return nativeFullFov.maxByOrNull { it.width * it.height } ?: nativeFullFov.first()
        }

        val medium = candidates.filter {
            it.width >= 480 && it.height >= 360 && it.width % 2 == 0 && it.height % 2 == 0
        }
        if (medium.isNotEmpty()) {
            return medium.minByOrNull { abs(it.width * it.height - 640 * 480) } ?: medium.first()
        }

        return candidates.maxByOrNull { it.width * it.height } ?: Dim(640, 480)
    }

    fun computeYuNetInputDim(
        srcW: Int,
        srcH: Int,
        rotationCw: Int,
        targetLongEdge: Int = 256,
    ): Dim {
        if (srcW < 64 || srcH < 64) return Dim(0, 0)
        val rot = ((rotationCw % 360) + 360) % 360
        val swapped = rot == 90 || rot == 270
        val upW = if (swapped) srcH else srcW
        val upH = if (swapped) srcW else srcH
        val longEdge = maxOf(upW, upH)
        val scale = targetLongEdge.toDouble() / longEdge.toDouble()
        val dstW = ((upW * scale) / 32.0).roundToInt().times(32).coerceAtLeast(64)
        val dstH = ((upH * scale) / 32.0).roundToInt().times(32).coerceAtLeast(64)
        return Dim(dstW, dstH)
    }

    fun computeSwTargetDim(srcW: Int, srcH: Int, maxLongEdge: Int = 1024): Dim {
        if (srcW < 64 || srcH < 64) return Dim(0, 0)
        val longEdge = maxOf(srcW, srcH)
        val scale = if (longEdge > maxLongEdge) maxLongEdge.toDouble() / longEdge.toDouble() else 1.0
        val w = ((srcW * scale).roundToInt() / 2) * 2
        val h = ((srcH * scale).roundToInt() / 2) * 2
        return if (w >= 64 && h >= 64) Dim(w, h) else Dim(0, 0)
    }

    fun frontCameraUprightRotationCw(sensorOrientation: Int, displayRotation: Int): Int {
        val displayDegrees = when (displayRotation) {
            1 -> 90
            2 -> 180
            3 -> 270
            else -> 0
        }
        return ((sensorOrientation + displayDegrees) % 360 + 360) % 360
    }

    fun rotateSensorRectToUpright(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        activeWidth: Int,
        activeHeight: Int,
        rotationCw: Int,
    ): NormRect? {
        if (activeWidth <= 0 || activeHeight <= 0) return null
        val nx1 = (left.toFloat() / activeWidth.toFloat()).coerceIn(0f, 1f)
        val ny1 = (top.toFloat() / activeHeight.toFloat()).coerceIn(0f, 1f)
        val nx2 = (right.toFloat() / activeWidth.toFloat()).coerceIn(0f, 1f)
        val ny2 = (bottom.toFloat() / activeHeight.toFloat()).coerceIn(0f, 1f)

        val corners = listOf(
            rotateNormPoint(nx1, ny1, rotationCw),
            rotateNormPoint(nx2, ny1, rotationCw),
            rotateNormPoint(nx1, ny2, rotationCw),
            rotateNormPoint(nx2, ny2, rotationCw),
        )
        return NormRect(
            left = corners.minOf { it.x },
            top = corners.minOf { it.y },
            right = corners.maxOf { it.x },
            bottom = corners.maxOf { it.y },
        )
    }

    private fun rotateNormPoint(nx: Float, ny: Float, rotationCw: Int): NormPoint {
        return when (rotationCw) {
            90 -> NormPoint(1f - ny, nx)
            180 -> NormPoint(1f - nx, 1f - ny)
            270 -> NormPoint(ny, 1f - nx)
            else -> NormPoint(nx, ny)
        }
    }

    fun isPointDisjointFromAny(point: NormPoint, ispBoxes: List<NormRect>): Boolean {
        if (ispBoxes.isEmpty()) return false
        for (box in ispBoxes) {
            val padX = maxOf(box.width * 0.35f, 0.06f)
            val padY = maxOf(box.height * 0.35f, 0.06f)
            val insideX = point.x >= (box.left - padX) && point.x <= (box.right + padX)
            val insideY = point.y >= (box.top - padY) && point.y <= (box.bottom + padY)
            if (insideX && insideY) return false
        }
        return true
    }

    fun computeIoU(a: NormRect, b: NormRect): Float {
        val ix1 = maxOf(a.left, b.left)
        val iy1 = maxOf(a.top, b.top)
        val ix2 = minOf(a.right, b.right)
        val iy2 = minOf(a.bottom, b.bottom)
        val iw = (ix2 - ix1).coerceAtLeast(0f)
        val ih = (iy2 - iy1).coerceAtLeast(0f)
        if (iw <= 0f || ih <= 0f) return 0f
        val inter = iw * ih
        val union = a.width * a.height + b.width * b.height - inter
        return if (union <= 0f) 0f else inter / union
    }

    fun isBoxDisjointFromAny(
        box: NormRect,
        ispBoxes: List<NormRect>,
        maxIoU: Float = 0.15f,
    ): Boolean {
        if (ispBoxes.isEmpty()) return false
        val center = NormPoint(
            x = (box.left + box.right) * 0.5f,
            y = (box.top + box.bottom) * 0.5f,
        )
        if (!isPointDisjointFromAny(center, ispBoxes)) return false
        for (isp in ispBoxes) {
            if (computeIoU(box, isp) >= maxIoU) return false
        }
        return true
    }

    data class YuNetNormHit(
        val rect: NormRect,
        val score: Float,
    )

    data class FusionPassDecision(
        val confirmedMultiFaceCount: Int,
        val highConfCount: Int,
        val softConfCount: Int,
        val nextSoftMultiConfirmCount: Int,
        val nextDisjointSoftConfirmCount: Int,
    )

    fun evaluateFusionPass(
        hits: List<YuNetNormHit>,
        ispBoxes: List<NormRect>,
        prevSoftMultiConfirmCount: Int,
        prevDisjointSoftConfirmCount: Int,
        highScoreThreshold: Float = 0.58f,
        softScoreThreshold: Float = 0.46f,
        disjointHighScoreThreshold: Float = 0.55f,
    ): FusionPassDecision {
        val highConfCount = hits.count { it.score >= highScoreThreshold }
        val softConfCount = hits.count { it.score >= softScoreThreshold }
        val nextSoftMultiConfirmCount = if (softConfCount >= 2) {
            prevSoftMultiConfirmCount + 1
        } else {
            prevSoftMultiConfirmCount
        }
        var nextDisjointSoftConfirmCount = prevDisjointSoftConfirmCount

        if (highConfCount >= 2) {
            return FusionPassDecision(
                confirmedMultiFaceCount = highConfCount,
                highConfCount = highConfCount,
                softConfCount = softConfCount,
                nextSoftMultiConfirmCount = nextSoftMultiConfirmCount,
                nextDisjointSoftConfirmCount = nextDisjointSoftConfirmCount,
            )
        }

        if (nextSoftMultiConfirmCount >= 2) {
            return FusionPassDecision(
                confirmedMultiFaceCount = maxOf(softConfCount, 2),
                highConfCount = highConfCount,
                softConfCount = softConfCount,
                nextSoftMultiConfirmCount = nextSoftMultiConfirmCount,
                nextDisjointSoftConfirmCount = nextDisjointSoftConfirmCount,
            )
        }

        if (ispBoxes.isNotEmpty() && hits.isNotEmpty()) {
            val disjointHigh = hits.count { hit ->
                hit.score >= disjointHighScoreThreshold && isBoxDisjointFromAny(hit.rect, ispBoxes)
            }
            if (disjointHigh >= 1) {
                return FusionPassDecision(
                    confirmedMultiFaceCount = ispBoxes.size + disjointHigh,
                    highConfCount = highConfCount,
                    softConfCount = softConfCount,
                    nextSoftMultiConfirmCount = nextSoftMultiConfirmCount,
                    nextDisjointSoftConfirmCount = nextDisjointSoftConfirmCount,
                )
            }
            val disjointSoft = hits.count { hit ->
                hit.score >= softScoreThreshold && isBoxDisjointFromAny(hit.rect, ispBoxes)
            }
            if (disjointSoft >= 1) {
                nextDisjointSoftConfirmCount++
                if (nextDisjointSoftConfirmCount >= 2) {
                    return FusionPassDecision(
                        confirmedMultiFaceCount = ispBoxes.size + disjointSoft,
                        highConfCount = highConfCount,
                        softConfCount = softConfCount,
                        nextSoftMultiConfirmCount = nextSoftMultiConfirmCount,
                        nextDisjointSoftConfirmCount = nextDisjointSoftConfirmCount,
                    )
                }
            }
        }

        return FusionPassDecision(
            confirmedMultiFaceCount = 0,
            highConfCount = highConfCount,
            softConfCount = softConfCount,
            nextSoftMultiConfirmCount = nextSoftMultiConfirmCount,
            nextDisjointSoftConfirmCount = nextDisjointSoftConfirmCount,
        )
    }
}

/**
 * Time-sliced Camera2 hybrid multi-face counter running inside {@code system_server}.
 *
 * Combines full-FoV 4:3 Camera2 stream + hardware ISP {@code STATISTICS_FACE_DETECT_MODE}
 * with pure-Kotlin multi-threaded YuNet CNN (`192x256` BGR) and cross-detector disjoint-box fusion.
 */
class Camera2MultiFaceProbe(
    private val context: Context,
    private val handler: Handler,
) : MultiFaceProbe {

    private data class FrontCameraSpec(
        val cameraId: String,
        val faceDetectMode: Int,
        val supportsFacePriorityScene: Boolean,
        val sensorOrientation: Int,
        val activeWidth: Int,
        val activeHeight: Int,
        val maxFaceCount: Int,
        val previewSize: Size,
        val lowLightAeCompensation: Int,
        val lowLightFpsRange: Range<Int>?,
    )

    private data class SwFaceHit(
        val center: MultiFaceGeometry.NormPoint,
        val confidence: Float,
    )

    private data class SwScanResult(
        val highConfCount: Int,
        val softConfCount: Int,
        val hits: List<SwFaceHit>,
    )

    private class YuvSnapshot(
        val y: ByteArray,
        val u: ByteArray,
        val v: ByteArray,
        val width: Int,
        val height: Int,
        val meanY: Float,
    )

    @Volatile
    private var cachedSpec: FrontCameraSpec? = null

    @Volatile
    private var specResolved: Boolean = false

    @Volatile
    private var loggedFirstProbe: Boolean = false

    private val detectorLock = Any()

    @Volatile
    private var cachedDetector: YuNetFaceDetector? = null

    @Volatile
    private var yunetLoadFailed: Boolean = false

    private var bgrBuffer: FloatArray? = null

    private val handlerExecutor = Executor { command -> handler.post(command) }

    private inline fun <T> withSystemIdentity(block: () -> T): T {
        val token = Binder.clearCallingIdentity()
        return try {
            block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun resolveSpec(): FrontCameraSpec? {
        if (specResolved) return cachedSpec
        return withSystemIdentity {
            val resolved = runCatching {
                val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                    ?: return@runCatching null
                var yunetOnlyFallback: FrontCameraSpec? = null
                for (id in cm.cameraIdList) {
                    val chars = cm.getCameraCharacteristics(id)
                    if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT) {
                        continue
                    }
                    val modes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
                        ?: IntArray(0)
                    val maxFaces = chars.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0
                    val chosenMode = when {
                        modes.any { it == CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL } ->
                            CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
                        modes.any { it == CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE } ->
                            CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
                        else -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
                    }

                    val sceneModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
                        ?: IntArray(0)
                    val supportsFacePriority = sceneModes.any {
                        it == CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY
                    }
                    val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
                    val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    val activeW = activeArray?.width() ?: 0
                    val activeH = activeArray?.height() ?: 0
                    val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val yuvSizes = streamMap?.getOutputSizes(ImageFormat.YUV_420_888)
                    if (yuvSizes.isNullOrEmpty()) continue
                    val previewDim = MultiFaceGeometry.selectPreviewDim(
                        candidates = yuvSizes.map { MultiFaceGeometry.Dim(it.width, it.height) },
                        activeWidth = activeW,
                        activeHeight = activeH,
                    )
                    val previewSize = Size(previewDim.width, previewDim.height)
                    val aeCompRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                    val aeCompStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
                    val lowLightAeComp = if (aeCompRange != null && aeCompStep != null) {
                        LowLightPolicy.computeCamera2LowLightAeCompensation(
                            minStep = aeCompRange.lower,
                            maxStep = aeCompRange.upper,
                            stepNumerator = aeCompStep.numerator,
                            stepDenominator = aeCompStep.denominator,
                        )
                    } else {
                        0
                    }
                    val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                        ?.map { it.lower to it.upper }
                        .orEmpty()
                    val lowLightFpsPair = LowLightPolicy.selectLowLightFpsRange(fpsRanges)
                    val lowLightFpsRange = lowLightFpsPair?.let { (lo, hi) -> Range(lo, hi) }
                    val spec = FrontCameraSpec(
                        cameraId = id,
                        faceDetectMode = chosenMode,
                        supportsFacePriorityScene = supportsFacePriority,
                        sensorOrientation = sensorOrientation,
                        activeWidth = activeW,
                        activeHeight = activeH,
                        maxFaceCount = maxFaces,
                        previewSize = previewSize,
                        lowLightAeCompensation = lowLightAeComp,
                        lowLightFpsRange = lowLightFpsRange,
                    )

                    if (chosenMode != CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF && maxFaces >= 2) {
                        ModuleLog.i(
                            "Camera2 multi-face probe ready: frontCameraId=$id mode=$chosenMode " +
                                "facePriority=$supportsFacePriority sensorOri=$sensorOrientation " +
                                "active=${activeW}x${activeH} maxFaces=$maxFaces " +
                                "size=${previewSize.width}x${previewSize.height} " +
                                "lowLightAe=+$lowLightAeComp lowLightFps=$lowLightFpsRange"
                        )
                        return@runCatching spec
                    }
                    if (yunetOnlyFallback == null) {
                        yunetOnlyFallback = spec
                    }
                }
                yunetOnlyFallback?.also { fb ->
                    ModuleLog.i(
                        "Camera2 multi-face probe using YuNet-only fallback: frontCameraId=${fb.cameraId} " +
                            "ispMode=${fb.faceDetectMode} maxFaces=${fb.maxFaceCount} " +
                            "size=${fb.previewSize.width}x${fb.previewSize.height}"
                    )
                }
            }.onFailure { tr ->
                ModuleLog.w("Failed to resolve front camera ISP face-detect spec", tr)
            }.getOrNull()

            cachedSpec = resolved
            specResolved = true
            resolved
        }
    }

    private fun currentDisplayRotation(): Int {
        return runCatching {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        }.getOrDefault(Surface.ROTATION_0)
    }

    private fun getOrLoadDetector(): YuNetFaceDetector? {
        cachedDetector?.let { return it }
        if (yunetLoadFailed) return null
        synchronized(detectorLock) {
            cachedDetector?.let { return it }
            if (yunetLoadFailed) return null
            val t0 = SystemClock.elapsedRealtime()
            val loaded = runCatching {
                val model = YuNetModel.loadFromResources(Camera2MultiFaceProbe::class.java.classLoader)
                YuNetFaceDetector(model, workerThreads = YuNetFaceDetector.DEFAULT_WORKERS)
            }.onFailure { tr ->
                yunetLoadFailed = true
                ModuleLog.w("YuNet model load failed; falling back to legacy FaceDetector", tr)
            }.getOrNull()
            if (loaded != null) {
                cachedDetector = loaded
                val dt = SystemClock.elapsedRealtime() - t0
                ModuleLog.i("YuNet AI multi-face detector ready (${dt}ms cold load, workers=${YuNetFaceDetector.DEFAULT_WORKERS})")
            }
            return loaded
        }
    }

    override fun isSupported(): Boolean = resolveSpec() != null

    override fun probe(onResult: (MultiFaceResult) -> Unit): CancelHandle {
        return probe(isLowLightHint = false, onResult = onResult)
    }

    override fun probe(
        isLowLightHint: Boolean,
        onResult: (MultiFaceResult) -> Unit,
    ): CancelHandle {
        val spec = resolveSpec()
        if (spec == null) {
            handler.post { onResult(MultiFaceResult.Unavailable("no_front_camera_face_detect")) }
            return object : CancelHandle {
                override val isCanceled: Boolean = true
                override fun cancel() = Unit
            }
        }

        val probeOpenAtMs = SystemClock.elapsedRealtime()
        var captureStartAtMs = 0L
        val finished = AtomicBoolean(false)
        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var imageReader: ImageReader? = null

        var imagesSeen = 0
        var framesSeen = 0
        var aeConverged = false
        var lastAeState = -1
        var ispMaxFaces = 0
        var swHighMaxFaces = 0
        var swSoftMultiConfirmCount = 0
        var disjointSoftConfirmCount = 0
        var checksDone = 0
        var lastCheckFrame = 0
        var totalYuNetMs = 0L
        var usedYuNet = false
        var lastObservedMeanY = -1f
        var latestIspRects: List<MultiFaceGeometry.NormRect> = emptyList()
        val effectiveTimeoutMs = if (isLowLightHint) LOW_LIGHT_PROBE_TIMEOUT_MS else PROBE_TIMEOUT_MS
        val effectiveAeFallbackFrames = if (isLowLightHint) {
            LOW_LIGHT_AE_WARMUP_FALLBACK_FRAMES
        } else {
            AE_WARMUP_FALLBACK_FRAMES
        }

        var wantYuvSnapshot = false
        var hasFreshYuv = false
        var latestYuv: YuvSnapshot? = null

        val rotationCw = MultiFaceGeometry.frontCameraUprightRotationCw(
            sensorOrientation = spec.sensorOrientation,
            displayRotation = currentDisplayRotation(),
        )
        var yunetDim = MultiFaceGeometry.computeYuNetInputDim(
            srcW = spec.previewSize.width,
            srcH = spec.previewSize.height,
            rotationCw = rotationCw,
        )

        lateinit var timeoutRunnable: Runnable

        fun closeResources() {
            handler.removeCallbacks(timeoutRunnable)
            val s = captureSession
            captureSession = null
            if (s != null) {
                runCatching { s.stopRepeating() }
                runCatching { s.abortCaptures() }
                runCatching { s.close() }
            }
            val cam = cameraDevice
            cameraDevice = null
            if (cam != null) {
                runCatching { cam.close() }
            }
            val reader = imageReader
            imageReader = null
            if (reader != null) {
                runCatching { reader.close() }
            }
            latestYuv = null
            hasFreshYuv = false
        }

        fun evaluateLegacySnapshot(yuv: YuvSnapshot, shadowLift: Boolean): Int {
            val scan = scanFacesFromLuma(
                luma = yuv.y,
                srcW = yuv.width,
                srcH = yuv.height,
                rotationCw = rotationCw,
                shadowLift = shadowLift,
            )
            checksDone++
            if (scan.highConfCount > swHighMaxFaces) swHighMaxFaces = scan.highConfCount
            if (scan.softConfCount >= 2) swSoftMultiConfirmCount++

            if (scan.highConfCount >= 2) return scan.highConfCount
            if (swSoftMultiConfirmCount >= 2) return maxOf(scan.softConfCount, 2)
            if (latestIspRects.isNotEmpty() && scan.hits.isNotEmpty()) {
                val disjointHigh = scan.hits.count { hit ->
                    hit.confidence >= SW_DISJOINT_HIGH_CONFIDENCE &&
                        MultiFaceGeometry.isPointDisjointFromAny(hit.center, latestIspRects)
                }
                if (disjointHigh >= 1) return latestIspRects.size + disjointHigh
                val disjointSoft = scan.hits.count { hit ->
                    hit.confidence >= SW_DISJOINT_SOFT_CONFIDENCE &&
                        MultiFaceGeometry.isPointDisjointFromAny(hit.center, latestIspRects)
                }
                if (disjointSoft >= 1) {
                    disjointSoftConfirmCount++
                    if (disjointSoftConfirmCount >= 2) return latestIspRects.size + disjointSoft
                }
            }
            return scan.highConfCount
        }

        fun evaluateSnapshot(forceShadowLift: Boolean): Int {
            val yuv = latestYuv ?: return 0
            latestYuv = null
            hasFreshYuv = false
            lastCheckFrame = framesSeen
            lastObservedMeanY = yuv.meanY
            if (yuv.width <= 0 || yuv.height <= 0) return 0

            val detector = getOrLoadDetector() ?: return evaluateLegacySnapshot(yuv, forceShadowLift)
            usedYuNet = true

            val dim = MultiFaceGeometry.computeYuNetInputDim(yuv.width, yuv.height, rotationCw)
            if (dim.width < 64 || dim.height < 64) return 0
            yunetDim = dim
            val neededBgr = 3 * dim.width * dim.height
            val bgr = bgrBuffer?.takeIf { it.size == neededBgr } ?: FloatArray(neededBgr).also { bgrBuffer = it }

            val faces = runCatching {
                val t0 = SystemClock.elapsedRealtime()
                val liftThreshold = if (forceShadowLift || isLowLightHint || yuv.meanY < SHADOW_LIFT_MEAN_Y) {
                    256f
                } else {
                    68f
                }
                YuNetFaceDetector.yuv420ToUprightBgrNchw(
                    yPlane = yuv.y,
                    uPlane = yuv.u,
                    vPlane = yuv.v,
                    srcW = yuv.width,
                    srcH = yuv.height,
                    yRowStride = yuv.width,
                    yPixelStride = 1,
                    uvRowStride = yuv.width ushr 1,
                    uvPixelStride = 1,
                    rotationCw = rotationCw,
                    dstW = dim.width,
                    dstH = dim.height,
                    applyLowLightGamma = true,
                    lowLightMeanY = liftThreshold,
                    outBgrNchw = bgr,
                )
                val detected = detector.detectFromBgrNchw(
                    bgrNchw = bgr,
                    width = dim.width,
                    height = dim.height,
                    scoreThreshold = YUNET_SOFT_SCORE,
                    nmsThreshold = YuNetFaceDetector.DEFAULT_NMS_THRESHOLD,
                )
                totalYuNetMs += (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
                detected
            }.onFailure { tr ->
                ModuleLog.d("YuNet inference error: ${tr.message}")
            }.getOrNull() ?: emptyList()

            val invW = 1f / dim.width.toFloat()
            val invH = 1f / dim.height.toFloat()
            val normHits = faces.map { face ->
                MultiFaceGeometry.YuNetNormHit(
                    rect = MultiFaceGeometry.NormRect(
                        left = (face.x1 * invW).coerceIn(0f, 1f),
                        top = (face.y1 * invH).coerceIn(0f, 1f),
                        right = (face.x2 * invW).coerceIn(0f, 1f),
                        bottom = (face.y2 * invH).coerceIn(0f, 1f),
                    ),
                    score = face.score,
                )
            }

            val decision = MultiFaceGeometry.evaluateFusionPass(
                hits = normHits,
                ispBoxes = latestIspRects,
                prevSoftMultiConfirmCount = swSoftMultiConfirmCount,
                prevDisjointSoftConfirmCount = disjointSoftConfirmCount,
                highScoreThreshold = YUNET_HIGH_SCORE,
                softScoreThreshold = YUNET_SOFT_SCORE,
                disjointHighScoreThreshold = YUNET_DISJOINT_HIGH_SCORE,
            )
            checksDone++
            swSoftMultiConfirmCount = decision.nextSoftMultiConfirmCount
            disjointSoftConfirmCount = decision.nextDisjointSoftConfirmCount
            if (decision.highConfCount > swHighMaxFaces) {
                swHighMaxFaces = decision.highConfCount
            }

            return if (decision.confirmedMultiFaceCount >= 2) {
                decision.confirmedMultiFaceCount
            } else {
                decision.highConfCount
            }
        }

        fun finish(result: MultiFaceResult?) {
            if (!finished.compareAndSet(false, true)) return
            val elapsed = SystemClock.elapsedRealtime() - probeOpenAtMs
            closeResources()
            if (result != null) {
                val engineTag = if (usedYuNet) {
                    "yunet(${yunetDim.width}x${yunetDim.height},${totalYuNetMs}ms)"
                } else {
                    "legacy_sw"
                }
                val summary = "MultiFace probe done (${elapsed}ms): engine=$engineTag " +
                    "size=${spec.previewSize.width}x${spec.previewSize.height} " +
                    "lowLight=$isLowLightHint meanY=${lastObservedMeanY.roundToInt()} " +
                    "frames=$framesSeen ae=$lastAeState(conv=$aeConverged) " +
                    "ispMax=$ispMaxFaces swHigh=$swHighMaxFaces swSoft2=$swSoftMultiConfirmCount " +
                    "disjoint2=$disjointSoftConfirmCount checks=$checksDone -> $result"
                if (!loggedFirstProbe) {
                    loggedFirstProbe = true
                    ModuleLog.i(summary)
                } else {
                    ModuleLog.d(summary)
                }
                onResult(result)
            }
        }

        timeoutRunnable = Runnable {
            if (finished.get()) return@Runnable
            var multiFacesFromTimeout = 0
            if (checksDone < MAX_YUNET_CHECKS && hasFreshYuv) {
                val count = evaluateSnapshot(forceShadowLift = true)
                if (count >= 2) multiFacesFromTimeout = count
            }
            val bestFaces = maxOf(ispMaxFaces, swHighMaxFaces, multiFacesFromTimeout)
            val result = when {
                bestFaces >= 2 -> MultiFaceResult.MultiFaceDetected(bestFaces)
                framesSeen > 0 -> MultiFaceResult.SingleOrNoFace(bestFaces, meanY = lastObservedMeanY)
                else -> MultiFaceResult.Unavailable("probe_timeout")
            }
            finish(result)
        }

        handler.postDelayed(timeoutRunnable, effectiveTimeoutMs)

        val captureCallback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                if (finished.get()) return
                val now = SystemClock.elapsedRealtime()
                if (captureStartAtMs == 0L) captureStartAtMs = now
                framesSeen++

                val aeState = result.get(CaptureResult.CONTROL_AE_STATE) ?: -1
                lastAeState = aeState
                if (!aeConverged) {
                    val stateReady = aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                        aeState == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                        aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
                    if ((stateReady && framesSeen >= MIN_AE_FRAMES) || framesSeen >= effectiveAeFallbackFrames) {
                        aeConverged = true
                    }
                }

                if (checksDone == 0 && !hasFreshYuv && !wantYuvSnapshot) {
                    wantYuvSnapshot = true
                }

                val ispFaces = result.get(CaptureResult.STATISTICS_FACES)
                val ispCount = ispFaces?.size ?: 0
                if (ispCount > ispMaxFaces) ispMaxFaces = ispCount
                if (ispFaces != null && ispFaces.isNotEmpty() && spec.activeWidth > 0 && spec.activeHeight > 0) {
                    latestIspRects = ispFaces.mapNotNull { face ->
                        val b = face.bounds ?: return@mapNotNull null
                        MultiFaceGeometry.rotateSensorRectToUpright(
                            left = b.left,
                            top = b.top,
                            right = b.right,
                            bottom = b.bottom,
                            activeWidth = spec.activeWidth,
                            activeHeight = spec.activeHeight,
                            rotationCw = rotationCw,
                        )
                    }
                }

                if (ispMaxFaces >= 2) {
                    finish(MultiFaceResult.MultiFaceDetected(ispMaxFaces))
                    return
                }

                if (aeConverged && !hasFreshYuv && !wantYuvSnapshot) {
                    val preBestFaces = maxOf(ispMaxFaces, swHighMaxFaces)
                    val armPass2 = checksDone == 1 && framesSeen >= lastCheckFrame + PASS2_FRAME_DELTA - 1
                    val armPass3 = checksDone == 2 &&
                        preBestFaces == 0 &&
                        framesSeen >= lastCheckFrame + RESCUE_FRAME_DELTA - 1
                    if (armPass2 || armPass3) {
                        wantYuvSnapshot = true
                    }
                }

                if (aeConverged && hasFreshYuv) {
                    val currentBest = maxOf(ispMaxFaces, swHighMaxFaces)
                    val shouldRunPass1 = checksDone == 0
                    val shouldRunPass2 = checksDone == 1 && framesSeen >= lastCheckFrame + PASS2_FRAME_DELTA
                    val shouldRunPass3 = checksDone == 2 &&
                        currentBest == 0 &&
                        framesSeen >= lastCheckFrame + RESCUE_FRAME_DELTA

                    if (shouldRunPass1 || shouldRunPass2 || shouldRunPass3) {
                        val forceShadowLift = when {
                            shouldRunPass1 -> false
                            shouldRunPass3 -> true
                            else -> (latestYuv?.meanY ?: 128f) < SHADOW_LIFT_MEAN_Y || currentBest == 0
                        }
                        val swMultiOrCount = evaluateSnapshot(forceShadowLift = forceShadowLift)
                        if (swMultiOrCount >= 2) {
                            finish(MultiFaceResult.MultiFaceDetected(swMultiOrCount))
                            return
                        }
                    }
                }

                val bestFaces = maxOf(ispMaxFaces, swHighMaxFaces)
                val captureElapsed = now - captureStartAtMs

                val confirmedSingleFace = bestFaces >= 1 &&
                    checksDone >= MIN_YUNET_CHECKS_TO_CONFIRM &&
                    captureElapsed >= MIN_ACTIVE_CAPTURE_MS
                val confirmedNoFace = bestFaces == 0 &&
                    checksDone >= MAX_YUNET_CHECKS &&
                    captureElapsed >= MIN_ACTIVE_CAPTURE_MS

                if (aeConverged && (confirmedSingleFace || confirmedNoFace)) {
                    finish(MultiFaceResult.SingleOrNoFace(bestFaces, meanY = lastObservedMeanY))
                }
            }
        }

        val stateCallback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (finished.get()) {
                    runCatching { camera.close() }
                    return
                }
                cameraDevice = camera
                try {
                    val reader = ImageReader.newInstance(
                        spec.previewSize.width,
                        spec.previewSize.height,
                        ImageFormat.YUV_420_888,
                        2,
                    ).apply {
                        setOnImageAvailableListener(
                            { r ->
                                runCatching {
                                    r.acquireLatestImage()?.use { img ->
                                        imagesSeen++
                                        if (imagesSeen >= MIN_AE_FRAMES && wantYuvSnapshot && !finished.get()) {
                                            wantYuvSnapshot = false
                                            val extracted = extractYuvSnapshot(img)
                                            if (extracted != null) {
                                                latestYuv = extracted
                                                hasFreshYuv = true
                                            }
                                        }
                                    }
                                }
                            },
                            handler,
                        )
                    }
                    imageReader = reader
                    val surface = reader.surface

                    val sessionCallback = object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (finished.get()) {
                                runCatching { session.close() }
                                return
                            }
                            captureSession = session
                            try {
                                val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(surface)
                                    if (spec.supportsFacePriorityScene) {
                                        set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE)
                                        set(
                                            CaptureRequest.CONTROL_SCENE_MODE,
                                            CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY,
                                        )
                                    } else {
                                        set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                                    }
                                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                                    set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
                                    set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, spec.faceDetectMode)
                                    if (isLowLightHint) {
                                        if (spec.lowLightAeCompensation > 0) {
                                            set(
                                                CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                                                spec.lowLightAeCompensation,
                                            )
                                        }
                                        spec.lowLightFpsRange?.let { fps ->
                                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                                        }
                                    }
                                }
                                session.setRepeatingRequest(req.build(), captureCallback, handler)
                            } catch (tr: Throwable) {
                                ModuleLog.w("Camera2 setRepeatingRequest failed: ${tr.message}")
                                finish(MultiFaceResult.Unavailable("repeating_request_failed"))
                            }
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            finish(MultiFaceResult.Unavailable("session_configure_failed"))
                        }
                    }

                    val config = SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        listOf(OutputConfiguration(surface)),
                        handlerExecutor,
                        sessionCallback,
                    )
                    camera.createCaptureSession(config)
                } catch (tr: Throwable) {
                    ModuleLog.w("Camera2 session setup failed: ${tr.message}")
                    finish(MultiFaceResult.Unavailable("session_setup_failed"))
                }
            }

            override fun onDisconnected(camera: CameraDevice) {
                finish(MultiFaceResult.Unavailable("camera_disconnected"))
            }

            override fun onError(camera: CameraDevice, error: Int) {
                val isBusy = error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE ||
                    error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE
                finish(MultiFaceResult.Unavailable("camera_device_error_$error", isRetryableBusy = isBusy))
            }
        }

        withSystemIdentity {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            if (cm == null) {
                handler.post { finish(MultiFaceResult.Unavailable("camera_manager_null")) }
            } else {
                try {
                    cm.openCamera(spec.cameraId, stateCallback, handler)
                } catch (se: SecurityException) {
                    ModuleLog.w("Camera2 openCamera denied: ${se.message}")
                    handler.post {
                        finish(MultiFaceResult.Unavailable("security_denied", isPermissionError = true))
                    }
                } catch (cae: CameraAccessException) {
                    val isBusy = cae.reason == CameraAccessException.CAMERA_IN_USE ||
                        cae.reason == CameraAccessException.MAX_CAMERAS_IN_USE
                    ModuleLog.d("Camera2 openCamera unavailable (reason=${cae.reason}, busy=$isBusy)")
                    handler.post {
                        finish(MultiFaceResult.Unavailable("camera_access_${cae.reason}", isRetryableBusy = isBusy))
                    }
                } catch (tr: Throwable) {
                    ModuleLog.w("Camera2 openCamera threw: ${tr.message}")
                    handler.post { finish(MultiFaceResult.Unavailable("camera_open_threw")) }
                }
            }
        }

        return object : CancelHandle {
            override val isCanceled: Boolean
                get() = finished.get()

            override fun cancel() {
                handler.post { finish(null) }
            }
        }
    }

    private fun extractYuvSnapshot(image: Image): YuvSnapshot? {
        val planes = image.planes
        if (planes.size < 3) return null
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0) return null

        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val uvW = width ushr 1
        val uvH = height ushr 1

        val yOut = ByteArray(width * height)
        val uOut = ByteArray(uvW * uvH)
        val vOut = ByteArray(uvW * uvH)

        val maxStride = maxOf(yPlane.rowStride, uPlane.rowStride, vPlane.rowStride)
        val scratchRow = ByteArray(maxStride)

        if (!copyPlaneToTightArray(yPlane, width, height, yOut, scratchRow)) return null
        if (!copyPlaneToTightArray(uPlane, uvW, uvH, uOut, scratchRow)) return null
        if (!copyPlaneToTightArray(vPlane, uvW, uvH, vOut, scratchRow)) return null

        val meanY = computeSparseMeanY(yOut, width, height)
        return YuvSnapshot(y = yOut, u = uOut, v = vOut, width = width, height = height, meanY = meanY)
    }

    private fun copyPlaneToTightArray(
        plane: Image.Plane,
        planeW: Int,
        planeH: Int,
        dst: ByteArray,
        scratchRow: ByteArray,
    ): Boolean {
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val buffer = plane.buffer
        buffer.rewind()
        val limit = buffer.limit()

        if (pixelStride == 1 && rowStride == planeW) {
            val count = minOf(dst.size, limit)
            buffer.get(dst, 0, count)
            return count == dst.size
        }

        for (row in 0 until planeH) {
            val rowStart = row * rowStride
            if (rowStart >= limit) break
            buffer.position(rowStart)
            val available = minOf(rowStride, limit - rowStart)
            buffer.get(scratchRow, 0, available)
            val dstRow = row * planeW
            if (pixelStride == 1) {
                System.arraycopy(scratchRow, 0, dst, dstRow, minOf(planeW, available))
            } else {
                var x = 0
                var srcIdx = 0
                while (x < planeW && srcIdx < available) {
                    dst[dstRow + x] = scratchRow[srcIdx]
                    x++
                    srcIdx += pixelStride
                }
            }
        }
        return true
    }

    private fun computeSparseMeanY(yPlane: ByteArray, width: Int, height: Int): Float {
        val stepY = maxOf(1, height / 12)
        val stepX = maxOf(1, width / 12)
        var sum = 0L
        var count = 0
        var y = 0
        while (y < height) {
            val rowOff = y * width
            var x = 0
            while (x < width) {
                sum += yPlane[rowOff + x].toInt() and 0xFF
                count++
                x += stepX
            }
            y += stepY
        }
        return if (count == 0) 128f else sum.toFloat() / count.toFloat()
    }

    private fun scanFacesFromLuma(
        luma: ByteArray,
        srcW: Int,
        srcH: Int,
        rotationCw: Int,
        shadowLift: Boolean,
    ): SwScanResult {
        if (luma.size < srcW * srcH) return SwScanResult(0, 0, emptyList())
        val target = MultiFaceGeometry.computeSwTargetDim(srcW, srcH, SW_TARGET_LONG_EDGE)
        val subW = target.width
        val subH = target.height
        if (subW < 64 || subH < 64) return SwScanResult(0, 0, emptyList())

        val swapped = rotationCw == 90 || rotationCw == 270
        val dstW = if (swapped) subH else subW
        val dstH = if (swapped) subW else subH
        val pixels = IntArray(dstW * dstH)
        val srcXTable = IntArray(subW) { sx -> (sx * srcW) / subW }
        val lut = if (shadowLift) MultiFaceGeometry.SHADOW_LIFT_LUT else null

        for (sy in 0 until subH) {
            val srcRow = ((sy * srcH) / subH) * srcW
            for (sx in 0 until subW) {
                val rawY = luma[srcRow + srcXTable[sx]].toInt() and 0xFF
                val yVal = if (lut != null) lut[rawY] else rawY
                val argb = (0xFF shl 24) or (yVal shl 16) or (yVal shl 8) or yVal
                val dx: Int
                val dy: Int
                when (rotationCw) {
                    90 -> {
                        dx = subH - 1 - sy
                        dy = sx
                    }
                    180 -> {
                        dx = subW - 1 - sx
                        dy = subH - 1 - sy
                    }
                    270 -> {
                        dx = sy
                        dy = subW - 1 - sx
                    }
                    else -> {
                        dx = sx
                        dy = sy
                    }
                }
                pixels[dy * dstW + dx] = argb
            }
        }

        val bitmap = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.RGB_565)
        return try {
            bitmap.setPixels(pixels, 0, dstW, 0, 0, dstW, dstH)
            val detector = FaceDetector(dstW, dstH, MAX_SW_FACES)
            val faces = arrayOfNulls<FaceDetector.Face>(MAX_SW_FACES)
            val found = detector.findFaces(bitmap, faces)
            var highCount = 0
            var softCount = 0
            val hits = ArrayList<SwFaceHit>(found.coerceAtLeast(0))
            val mid = PointF()
            for (i in 0 until found) {
                val f = faces[i] ?: continue
                val conf = f.confidence()
                val eyes = f.eyesDistance()
                if (eyes < SW_MIN_EYES_DISTANCE_PX) continue
                if (conf >= SW_SOFT_CONFIDENCE) {
                    softCount++
                    if (conf >= SW_HIGH_CONFIDENCE) {
                        highCount++
                    }
                    f.getMidPoint(mid)
                    hits += SwFaceHit(
                        center = MultiFaceGeometry.NormPoint(
                            x = (mid.x / dstW.toFloat()).coerceIn(0f, 1f),
                            y = (mid.y / dstH.toFloat()).coerceIn(0f, 1f),
                        ),
                        confidence = conf,
                    )
                }
            }
            SwScanResult(highConfCount = highCount, softConfCount = softCount, hits = hits)
        } catch (tr: Throwable) {
            ModuleLog.d("SW FaceDetector failed: ${tr.message}")
            SwScanResult(0, 0, emptyList())
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        private const val PROBE_TIMEOUT_MS = 1150L
        private const val LOW_LIGHT_PROBE_TIMEOUT_MS = 1550L
        private const val MIN_AE_FRAMES = 2
        private const val AE_WARMUP_FALLBACK_FRAMES = 3
        private const val LOW_LIGHT_AE_WARMUP_FALLBACK_FRAMES = 4
        private const val PASS2_FRAME_DELTA = 1
        private const val RESCUE_FRAME_DELTA = 2
        private const val MIN_YUNET_CHECKS_TO_CONFIRM = 2
        private const val MAX_YUNET_CHECKS = 3
        private const val MIN_ACTIVE_CAPTURE_MS = 90L

        private const val SHADOW_LIFT_MEAN_Y = 130f
        private const val YUNET_HIGH_SCORE = 0.58f
        private const val YUNET_SOFT_SCORE = 0.46f
        private const val YUNET_DISJOINT_HIGH_SCORE = 0.55f

        private const val MAX_SW_FACES = 4
        private const val SW_TARGET_LONG_EDGE = 1024
        private const val SW_HIGH_CONFIDENCE = 0.40f
        private const val SW_SOFT_CONFIDENCE = 0.34f
        private const val SW_DISJOINT_HIGH_CONFIDENCE = 0.50f
        private const val SW_DISJOINT_SOFT_CONFIDENCE = 0.42f
        private const val SW_MIN_EYES_DISTANCE_PX = 12f
    }
}
