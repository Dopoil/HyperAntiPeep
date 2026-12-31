package io.github.hyperantipeep.xposed.engine

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Detected face in upright input pixel coordinates (`[0..width] x [0..height]`).
 */
internal data class YuNetFace(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val score: Float,
)

/**
 * Unpacked NHWC (`[H_s * W_s * C]`) head tensors matching ONNX Runtime output layout.
 */
internal class YuNetRawOutputs(
    val inputWidth: Int,
    val inputHeight: Int,
    val cls8: FloatArray,
    val cls16: FloatArray,
    val cls32: FloatArray,
    val obj8: FloatArray,
    val obj16: FloatArray,
    val obj32: FloatArray,
    val bbox8: FloatArray,
    val bbox16: FloatArray,
    val bbox32: FloatArray,
)

/**
 * Pure-Kotlin multi-threaded YuNet (`face_detection_yunet_2023mar`) inference engine.
 *
 * Uses zero Android framework APIs so unit tests run directly on the JVM and hook code runs
 * inside `system_server` without native `.so` dependencies.
 */
internal class YuNetFaceDetector(
    private val model: YuNetModel,
    workerThreads: Int = DEFAULT_WORKERS,
) : AutoCloseable {

    private val threadCount: Int = workerThreads.coerceIn(1, MAX_WORKERS)
    private val executor: ExecutorService? = if (threadCount > 1) {
        var nextId = 1
        Executors.newFixedThreadPool(threadCount - 1) { runnable ->
            Thread(runnable, "YuNetWorker-${nextId++}").apply {
                isDaemon = true
            }
        }
    } else {
        null
    }

    private val workspaceLocal = ThreadLocal<Workspace?>()

    override fun close() {
        executor?.shutdownNow()
        workspaceLocal.remove()
    }

    fun detectFromBgrNchw(
        bgrNchw: FloatArray,
        width: Int,
        height: Int,
        scoreThreshold: Float = DEFAULT_SCORE_THRESHOLD,
        nmsThreshold: Float = DEFAULT_NMS_THRESHOLD,
    ): List<YuNetFace> {
        val raw = forwardRaw(bgrNchw, width, height)
        return decodeAndNms(raw, scoreThreshold = scoreThreshold, nmsThreshold = nmsThreshold)
    }

    fun forwardRaw(bgrNchw: FloatArray, width: Int, height: Int): YuNetRawOutputs {
        require(width >= 32 && height >= 32 && width % 32 == 0 && height % 32 == 0) {
            "YuNet dimensions must be positive multiples of 32, got ${width}x${height}"
        }
        val expectedInputSize = 3 * width * height
        require(bgrNchw.size == expectedInputSize) {
            "Expected BGR NCHW size $expectedInputSize for ${width}x${height}, got ${bgrNchw.size}"
        }

        val ws = acquireWorkspace(width, height)
        val h2 = height ushr 1
        val w2 = width ushr 1
        val h4 = height ushr 2
        val w4 = width ushr 2
        val h8 = height ushr 3
        val w8 = width ushr 3
        val h16 = height ushr 4
        val w16 = width ushr 4
        val h32 = height ushr 5
        val w32 = width ushr 5

        // Stage 0: stem (stride 2) + b0_c2 + MaxPool2x2 -> [16, H/4, W/4]
        conv3x3Stride2Pad1(bgrNchw, inH = height, inW = width, layer = model.stem, output = ws.buf16s2a, relu = true)
        conv1x1(ws.buf16s2a, h2, w2, model.b0c2Pw, ws.buf16s2b)
        conv3x3DepthwisePad1(ws.buf16s2b, h2, w2, model.b0c2Dw, ws.buf16s2a, relu = true)
        maxPool2x2(ws.buf16s2a, 16, h2, w2, ws.buf16s4)

        // Stage 1: b1_c1 + b1_c2 -> [32, H/4, W/4]
        conv1x1(ws.buf16s4, h4, w4, model.b1c1Pw, ws.buf16s4b)
        conv3x3DepthwisePad1(ws.buf16s4b, h4, w4, model.b1c1Dw, ws.buf16s4, relu = true)
        conv1x1(ws.buf16s4, h4, w4, model.b1c2Pw, ws.buf32s4a)
        conv3x3DepthwisePad1(ws.buf32s4a, h4, w4, model.b1c2Dw, ws.buf32s4b, relu = true)

        // Stage 2: b2_c1 + b2_c2 + MaxPool2x2 -> [64, H/8, W/8]
        conv1x1(ws.buf32s4b, h4, w4, model.b2c1Pw, ws.buf32s4a)
        conv3x3DepthwisePad1(ws.buf32s4a, h4, w4, model.b2c1Dw, ws.buf32s4b, relu = true)
        conv1x1(ws.buf32s4b, h4, w4, model.b2c2Pw, ws.buf64s4a)
        conv3x3DepthwisePad1(ws.buf64s4a, h4, w4, model.b2c2Dw, ws.buf64s4b, relu = true)
        maxPool2x2(ws.buf64s4b, 64, h4, w4, ws.buf64s8a)

        // Stage 3: b3_c1 + b3_c2 -> C3 [64, H/8, W/8]
        conv1x1(ws.buf64s8a, h8, w8, model.b3c1Pw, ws.buf64s8b)
        conv3x3DepthwisePad1(ws.buf64s8b, h8, w8, model.b3c1Dw, ws.buf64s8a, relu = true)
        conv1x1(ws.buf64s8a, h8, w8, model.b3c2Pw, ws.buf64s8b)
        conv3x3DepthwisePad1(ws.buf64s8b, h8, w8, model.b3c2Dw, ws.bufC3, relu = true)

        // Stage 4: MaxPool2x2(C3) + b4_c1 + b4_c2 -> C4 [64, H/16, W/16]
        maxPool2x2(ws.bufC3, 64, h8, w8, ws.buf64s16a)
        conv1x1(ws.buf64s16a, h16, w16, model.b4c1Pw, ws.buf64s16b)
        conv3x3DepthwisePad1(ws.buf64s16b, h16, w16, model.b4c1Dw, ws.buf64s16a, relu = true)
        conv1x1(ws.buf64s16a, h16, w16, model.b4c2Pw, ws.buf64s16b)
        conv3x3DepthwisePad1(ws.buf64s16b, h16, w16, model.b4c2Dw, ws.bufC4, relu = true)

        // Stage 5: MaxPool2x2(C4) + b5_c1 + b5_c2 -> C5 [64, H/32, W/32]
        maxPool2x2(ws.bufC4, 64, h16, w16, ws.buf64s32a)
        conv1x1(ws.buf64s32a, h32, w32, model.b5c1Pw, ws.buf64s32b)
        conv3x3DepthwisePad1(ws.buf64s32b, h32, w32, model.b5c1Dw, ws.buf64s32a, relu = true)
        conv1x1(ws.buf64s32a, h32, w32, model.b5c2Pw, ws.buf64s32b)
        conv3x3DepthwisePad1(ws.buf64s32b, h32, w32, model.b5c2Dw, ws.buf64s32a, relu = true)

        // FPN Neck: P5 [64, H/32, W/32], P4 [64, H/16, W/16], P3 [64, H/8, W/8]
        conv1x1(ws.buf64s32a, h32, w32, model.neck2Pw, ws.buf64s32b)
        conv3x3DepthwisePad1(ws.buf64s32b, h32, w32, model.neck2Dw, ws.bufP5, relu = true)

        resizeNearest2x(ws.bufP5, 64, h32, w32, ws.buf64s16a)
        addInPlace(ws.buf64s16a, ws.bufC4, 64 * h16 * w16)
        conv1x1(ws.buf64s16a, h16, w16, model.neck1Pw, ws.buf64s16b)
        conv3x3DepthwisePad1(ws.buf64s16b, h16, w16, model.neck1Dw, ws.bufP4, relu = true)

        resizeNearest2x(ws.bufP4, 64, h16, w16, ws.buf64s8a)
        addInPlace(ws.buf64s8a, ws.bufC3, 64 * h8 * w8)
        conv1x1(ws.buf64s8a, h8, w8, model.neck0Pw, ws.buf64s8b)
        conv3x3DepthwisePad1(ws.buf64s8b, h8, w8, model.neck0Dw, ws.bufP3, relu = true)

        // Detection heads (no ReLU; Sigmoid on cls and obj only)
        val cls8 = runHead(ws.bufP3, h8, w8, model.cls0Pw, model.cls0Dw, ws.headPw8, ws.headDw8, applySigmoid = true)
        val cls16 = runHead(ws.bufP4, h16, w16, model.cls1Pw, model.cls1Dw, ws.headPw16, ws.headDw16, applySigmoid = true)
        val cls32 = runHead(ws.bufP5, h32, w32, model.cls2Pw, model.cls2Dw, ws.headPw32, ws.headDw32, applySigmoid = true)

        val obj8 = runHead(ws.bufP3, h8, w8, model.obj0Pw, model.obj0Dw, ws.headPw8, ws.headDw8, applySigmoid = true)
        val obj16 = runHead(ws.bufP4, h16, w16, model.obj1Pw, model.obj1Dw, ws.headPw16, ws.headDw16, applySigmoid = true)
        val obj32 = runHead(ws.bufP5, h32, w32, model.obj2Pw, model.obj2Dw, ws.headPw32, ws.headDw32, applySigmoid = true)

        val bbox8 = runHead(ws.bufP3, h8, w8, model.bbox0Pw, model.bbox0Dw, ws.headPw8, ws.headDw8, applySigmoid = false)
        val bbox16 = runHead(ws.bufP4, h16, w16, model.bbox1Pw, model.bbox1Dw, ws.headPw16, ws.headDw16, applySigmoid = false)
        val bbox32 = runHead(ws.bufP5, h32, w32, model.bbox2Pw, model.bbox2Dw, ws.headPw32, ws.headDw32, applySigmoid = false)

        return YuNetRawOutputs(
            inputWidth = width,
            inputHeight = height,
            cls8 = cls8,
            cls16 = cls16,
            cls32 = cls32,
            obj8 = obj8,
            obj16 = obj16,
            obj32 = obj32,
            bbox8 = bbox8,
            bbox16 = bbox16,
            bbox32 = bbox32,
        )
    }

    private fun runHead(
        input: FloatArray,
        h: Int,
        w: Int,
        pw: ConvLayer,
        dw: ConvLayer,
        tmpPw: FloatArray,
        tmpDw: FloatArray,
        applySigmoid: Boolean,
    ): FloatArray {
        conv1x1(input, h, w, pw, tmpPw)
        conv3x3DepthwisePad1(tmpPw, h, w, dw, tmpDw, relu = false)
        val outC = dw.outC
        val spatial = h * w
        val out = FloatArray(outC * spatial)
        if (outC == 1) {
            if (applySigmoid) {
                for (i in 0 until spatial) {
                    out[i] = fastSigmoid(tmpDw[i])
                }
            } else {
                System.arraycopy(tmpDw, 0, out, 0, spatial)
            }
        } else {
            var dst = 0
            for (i in 0 until spatial) {
                for (c in 0 until outC) {
                    val v = tmpDw[c * spatial + i]
                    out[dst++] = if (applySigmoid) fastSigmoid(v) else v
                }
            }
        }
        return out
    }

    private fun parallelForRange(
        total: Int,
        minWorkPerTask: Int,
        workUnitCost: Int,
        task: (start: Int, end: Int) -> Unit,
    ) {
        val pool = executor
        if (pool == null || total < 2 || total.toLong() * workUnitCost < minWorkPerTask.toLong()) {
            task(0, total)
            return
        }
        val chunks = min(threadCount, total)
        val step = (total + chunks - 1) / chunks
        val futures = ArrayList<Future<*>>(chunks - 1)
        for (c in 0 until chunks - 1) {
            val start = c * step
            val end = min(total, start + step)
            if (start < end) {
                futures.add(pool.submit(Callable { task(start, end) }))
            }
        }
        val lastStart = (chunks - 1) * step
        if (lastStart < total) {
            task(lastStart, total)
        }
        for (f in futures) {
            f.get()
        }
    }

    private fun conv1x1(
        input: FloatArray,
        h: Int,
        w: Int,
        layer: ConvLayer,
        output: FloatArray,
    ) {
        val inC = layer.inC
        val outC = layer.outC
        val spatial = h * w
        val weights = layer.weights
        val bias = layer.bias

        parallelForRange(outC, MIN_WORK_CONV1X1, inC * spatial) { startOc, endOc ->
            val spatial4 = spatial and 3.inv()
            val fullInC4 = inC and 3.inv()
            for (oc in startOc until endOc) {
                val outBase = oc * spatial
                val b = bias[oc]
                val wBase = oc * inC

                var i = 0
                while (i < spatial) {
                    output[outBase + i] = b
                    i++
                }

                var ic = 0
                while (ic < fullInC4) {
                    val in0 = ic * spatial
                    val in1 = (ic + 1) * spatial
                    val in2 = (ic + 2) * spatial
                    val in3 = (ic + 3) * spatial
                    val w0 = weights[wBase + ic]
                    val w1 = weights[wBase + ic + 1]
                    val w2 = weights[wBase + ic + 2]
                    val w3 = weights[wBase + ic + 3]

                    var idx = 0
                    while (idx < spatial4) {
                        output[outBase + idx] += input[in0 + idx] * w0 + input[in1 + idx] * w1 + input[in2 + idx] * w2 + input[in3 + idx] * w3
                        output[outBase + idx + 1] += input[in0 + idx + 1] * w0 + input[in1 + idx + 1] * w1 + input[in2 + idx + 1] * w2 + input[in3 + idx + 1] * w3
                        output[outBase + idx + 2] += input[in0 + idx + 2] * w0 + input[in1 + idx + 2] * w1 + input[in2 + idx + 2] * w2 + input[in3 + idx + 2] * w3
                        output[outBase + idx + 3] += input[in0 + idx + 3] * w0 + input[in1 + idx + 3] * w1 + input[in2 + idx + 3] * w2 + input[in3 + idx + 3] * w3
                        idx += 4
                    }
                    while (idx < spatial) {
                        output[outBase + idx] += input[in0 + idx] * w0 + input[in1 + idx] * w1 + input[in2 + idx] * w2 + input[in3 + idx] * w3
                        idx++
                    }
                    ic += 4
                }
                while (ic < inC) {
                    val inBase = ic * spatial
                    val wt = weights[wBase + ic]
                    var idx = 0
                    while (idx < spatial) {
                        output[outBase + idx] += input[inBase + idx] * wt
                        idx++
                    }
                    ic++
                }
            }
        }
    }

    private fun conv3x3DepthwisePad1(
        input: FloatArray,
        h: Int,
        w: Int,
        layer: ConvLayer,
        output: FloatArray,
        relu: Boolean,
    ) {
        val channels = layer.outC
        val spatial = h * w
        val weights = layer.weights
        val bias = layer.bias

        parallelForRange(channels, MIN_WORK_DW3X3, 9 * spatial) { startC, endC ->
            for (c in startC until endC) {
                val base = c * spatial
                val kBase = c * 9
                val b = bias[c]

                val k00 = weights[kBase + 0]
                val k01 = weights[kBase + 1]
                val k02 = weights[kBase + 2]
                val k10 = weights[kBase + 3]
                val k11 = weights[kBase + 4]
                val k12 = weights[kBase + 5]
                val k20 = weights[kBase + 6]
                val k21 = weights[kBase + 7]
                val k22 = weights[kBase + 8]

                if (h < 3 || w < 3) {
                    for (y in 0 until h) {
                        for (x in 0 until w) {
                            var sum = b
                            for (ky in -1..1) {
                                val iy = y + ky
                                if (iy in 0 until h) {
                                    val rowOff = base + iy * w
                                    val kRow = kBase + (ky + 1) * 3
                                    for (kx in -1..1) {
                                        val ix = x + kx
                                        if (ix in 0 until w) {
                                            sum += input[rowOff + ix] * weights[kRow + kx + 1]
                                        }
                                    }
                                }
                            }
                            output[base + y * w + x] = if (relu && sum < 0f) 0f else sum
                        }
                    }
                    continue
                }

                // Top row (y = 0)
                run {
                    val row0 = base
                    val row1 = base + w
                    for (x in 0 until w) {
                        var sum = b +
                            input[row0 + x] * k11 +
                            input[row1 + x] * k21
                        if (x > 0) {
                            sum += input[row0 + x - 1] * k10 + input[row1 + x - 1] * k20
                        }
                        if (x + 1 < w) {
                            sum += input[row0 + x + 1] * k12 + input[row1 + x + 1] * k22
                        }
                        output[row0 + x] = if (relu && sum < 0f) 0f else sum
                    }
                }

                // Interior rows (1 .. h - 2)
                for (y in 1 until h - 1) {
                    val rPrev = base + (y - 1) * w
                    val rCurr = base + y * w
                    val rNext = base + (y + 1) * w

                    run {
                        val sum = b +
                            input[rPrev] * k01 + input[rPrev + 1] * k02 +
                            input[rCurr] * k11 + input[rCurr + 1] * k12 +
                            input[rNext] * k21 + input[rNext + 1] * k22
                        output[rCurr] = if (relu && sum < 0f) 0f else sum
                    }

                    var x = 1
                    while (x < w - 1) {
                        val sum = b +
                            input[rPrev + x - 1] * k00 + input[rPrev + x] * k01 + input[rPrev + x + 1] * k02 +
                            input[rCurr + x - 1] * k10 + input[rCurr + x] * k11 + input[rCurr + x + 1] * k12 +
                            input[rNext + x - 1] * k20 + input[rNext + x] * k21 + input[rNext + x + 1] * k22
                        output[rCurr + x] = if (relu && sum < 0f) 0f else sum
                        x++
                    }

                    run {
                        val rx = w - 1
                        val sum = b +
                            input[rPrev + rx - 1] * k00 + input[rPrev + rx] * k01 +
                            input[rCurr + rx - 1] * k10 + input[rCurr + rx] * k11 +
                            input[rNext + rx - 1] * k20 + input[rNext + rx] * k21
                        output[rCurr + rx] = if (relu && sum < 0f) 0f else sum
                    }
                }

                // Bottom row (y = h - 1)
                run {
                    val rPrev = base + (h - 2) * w
                    val rCurr = base + (h - 1) * w
                    for (x in 0 until w) {
                        var sum = b +
                            input[rPrev + x] * k01 +
                            input[rCurr + x] * k11
                        if (x > 0) {
                            sum += input[rPrev + x - 1] * k00 + input[rCurr + x - 1] * k10
                        }
                        if (x + 1 < w) {
                            sum += input[rPrev + x + 1] * k02 + input[rCurr + x + 1] * k12
                        }
                        output[rCurr + x] = if (relu && sum < 0f) 0f else sum
                    }
                }
            }
        }
    }

    private fun conv3x3Stride2Pad1(
        input: FloatArray,
        inH: Int,
        inW: Int,
        layer: ConvLayer,
        output: FloatArray,
        relu: Boolean,
    ) {
        val outC = layer.outC
        val inC = layer.inC
        val outH = inH ushr 1
        val outW = inW ushr 1
        val inSpatial = inH * inW
        val outSpatial = outH * outW
        val weights = layer.weights
        val bias = layer.bias

        parallelForRange(outC, MIN_WORK_STRIDE2, inC * 9 * outSpatial) { startOc, endOc ->
            for (oc in startOc until endOc) {
                val outBase = oc * outSpatial
                val b = bias[oc]
                val wOcBase = oc * inC * 9

                for (oy in 0 until outH) {
                    val syBase = oy * 2 - 1
                    val outRow = outBase + oy * outW
                    for (ox in 0 until outW) {
                        val sxBase = ox * 2 - 1
                        var sum = b
                        for (ic in 0 until inC) {
                            val inChanBase = ic * inSpatial
                            val kChanBase = wOcBase + ic * 9
                            for (ky in 0 until 3) {
                                val iy = syBase + ky
                                if (iy in 0 until inH) {
                                    val inRow = inChanBase + iy * inW
                                    val kRow = kChanBase + ky * 3
                                    for (kx in 0 until 3) {
                                        val ix = sxBase + kx
                                        if (ix in 0 until inW) {
                                            sum += input[inRow + ix] * weights[kRow + kx]
                                        }
                                    }
                                }
                            }
                        }
                        output[outRow + ox] = if (relu && sum < 0f) 0f else sum
                    }
                }
            }
        }
    }

    private fun maxPool2x2(
        input: FloatArray,
        channels: Int,
        inH: Int,
        inW: Int,
        output: FloatArray,
    ) {
        val outH = inH ushr 1
        val outW = inW ushr 1
        val inSpatial = inH * inW
        val outSpatial = outH * outW
        for (c in 0 until channels) {
            val inBase = c * inSpatial
            val outBase = c * outSpatial
            for (oy in 0 until outH) {
                val r0 = inBase + (oy shl 1) * inW
                val r1 = r0 + inW
                val dstRow = outBase + oy * outW
                for (ox in 0 until outW) {
                    val sx = ox shl 1
                    val m0 = max(input[r0 + sx], input[r0 + sx + 1])
                    val m1 = max(input[r1 + sx], input[r1 + sx + 1])
                    output[dstRow + ox] = max(m0, m1)
                }
            }
        }
    }

    private fun resizeNearest2x(
        input: FloatArray,
        channels: Int,
        inH: Int,
        inW: Int,
        output: FloatArray,
    ) {
        val outH = inH shl 1
        val outW = inW shl 1
        val inSpatial = inH * inW
        val outSpatial = outH * outW
        for (c in 0 until channels) {
            val inBase = c * inSpatial
            val outBase = c * outSpatial
            for (y in 0 until inH) {
                val srcRow = inBase + y * inW
                val dstRow0 = outBase + (y shl 1) * outW
                val dstRow1 = dstRow0 + outW
                for (x in 0 until inW) {
                    val v = input[srcRow + x]
                    val dx = x shl 1
                    output[dstRow0 + dx] = v
                    output[dstRow0 + dx + 1] = v
                    output[dstRow1 + dx] = v
                    output[dstRow1 + dx + 1] = v
                }
            }
        }
    }

    private fun addInPlace(target: FloatArray, addend: FloatArray, length: Int) {
        for (i in 0 until length) {
            target[i] += addend[i]
        }
    }

    private fun acquireWorkspace(width: Int, height: Int): Workspace {
        val existing = workspaceLocal.get()
        if (existing != null && existing.width == width && existing.height == height) {
            return existing
        }
        return Workspace(width, height).also { workspaceLocal.set(it) }
    }

    private class Workspace(val width: Int, val height: Int) {
        private val s2 = (width ushr 1) * (height ushr 1)
        private val s4 = (width ushr 2) * (height ushr 2)
        private val s8 = (width ushr 3) * (height ushr 3)
        private val s16 = (width ushr 4) * (height ushr 4)
        private val s32 = (width ushr 5) * (height ushr 5)

        val buf16s2a = FloatArray(16 * s2)
        val buf16s2b = FloatArray(16 * s2)

        val buf16s4 = FloatArray(16 * s4)
        val buf16s4b = FloatArray(16 * s4)
        val buf32s4a = FloatArray(32 * s4)
        val buf32s4b = FloatArray(32 * s4)
        val buf64s4a = FloatArray(64 * s4)
        val buf64s4b = FloatArray(64 * s4)

        val buf64s8a = FloatArray(64 * s8)
        val buf64s8b = FloatArray(64 * s8)
        val bufC3 = FloatArray(64 * s8)
        val bufP3 = FloatArray(64 * s8)

        val buf64s16a = FloatArray(64 * s16)
        val buf64s16b = FloatArray(64 * s16)
        val bufC4 = FloatArray(64 * s16)
        val bufP4 = FloatArray(64 * s16)

        val buf64s32a = FloatArray(64 * s32)
        val buf64s32b = FloatArray(64 * s32)
        val bufP5 = FloatArray(64 * s32)

        val headPw8 = FloatArray(4 * s8)
        val headDw8 = FloatArray(4 * s8)
        val headPw16 = FloatArray(4 * s16)
        val headDw16 = FloatArray(4 * s16)
        val headPw32 = FloatArray(4 * s32)
        val headDw32 = FloatArray(4 * s32)
    }

    companion object {
        const val DEFAULT_WORKERS: Int = 3
        private const val MAX_WORKERS: Int = 6
        const val DEFAULT_SCORE_THRESHOLD: Float = 0.55f
        const val DEFAULT_NMS_THRESHOLD: Float = 0.30f
        private const val DEFAULT_LOW_LIGHT_MEAN_Y: Float = 68f
        private const val TOP_K: Int = 5000

        private const val MIN_WORK_CONV1X1 = 8192
        private const val MIN_WORK_DW3X3 = 8192
        private const val MIN_WORK_STRIDE2 = 8192

        private val IDENTITY_FLOAT_LUT = FloatArray(256) { it.toFloat() }
        private val ADAPTIVE_LUT_SCRATCH = ThreadLocal.withInitial { FloatArray(256) }

        private data class LumaStats(
            val meanY: Float,
            val p02: Int,
            val p98: Int,
        )

        private fun fastSigmoid(x: Float): Float {
            if (x <= -88f) return 0f
            if (x >= 88f) return 1f
            return 1f / (1f + exp(-x))
        }

        fun decodeAndNms(
            raw: YuNetRawOutputs,
            scoreThreshold: Float = DEFAULT_SCORE_THRESHOLD,
            nmsThreshold: Float = DEFAULT_NMS_THRESHOLD,
            keepTopK: Int = 750,
        ): List<YuNetFace> {
            val wF = raw.inputWidth.toFloat()
            val hF = raw.inputHeight.toFloat()
            val candidates = ArrayList<YuNetFace>(64)

            collectScaleCandidates(8, raw.inputWidth ushr 3, raw.inputHeight ushr 3, raw.cls8, raw.obj8, raw.bbox8, wF, hF, scoreThreshold, candidates)
            collectScaleCandidates(16, raw.inputWidth ushr 4, raw.inputHeight ushr 4, raw.cls16, raw.obj16, raw.bbox16, wF, hF, scoreThreshold, candidates)
            collectScaleCandidates(32, raw.inputWidth ushr 5, raw.inputHeight ushr 5, raw.cls32, raw.obj32, raw.bbox32, wF, hF, scoreThreshold, candidates)

            if (candidates.isEmpty()) return emptyList()

            candidates.sortByDescending { it.score }
            val limit = min(candidates.size, TOP_K)
            val kept = ArrayList<YuNetFace>(min(limit, keepTopK))
            val suppressed = BooleanArray(limit)

            for (i in 0 until limit) {
                if (suppressed[i]) continue
                val a = candidates[i]
                kept.add(a)
                if (kept.size >= keepTopK) break

                val areaA = (a.x2 - a.x1) * (a.y2 - a.y1)
                for (j in i + 1 until limit) {
                    if (suppressed[j]) continue
                    val b = candidates[j]
                    val ix1 = max(a.x1, b.x1)
                    val iy1 = max(a.y1, b.y1)
                    val ix2 = min(a.x2, b.x2)
                    val iy2 = min(a.y2, b.y2)
                    val iw = max(0f, ix2 - ix1)
                    val ih = max(0f, iy2 - iy1)
                    if (iw <= 0f || ih <= 0f) continue
                    val inter = iw * ih
                    val areaB = (b.x2 - b.x1) * (b.y2 - b.y1)
                    val union = areaA + areaB - inter
                    if (union > 0f && inter / union > nmsThreshold) {
                        suppressed[j] = true
                    }
                }
            }

            return kept
        }

        private fun collectScaleCandidates(
            stride: Int,
            cols: Int,
            rows: Int,
            cls: FloatArray,
            obj: FloatArray,
            bbox: FloatArray,
            maxW: Float,
            maxH: Float,
            scoreThreshold: Float,
            out: MutableList<YuNetFace>,
        ) {
            val sF = stride.toFloat()
            val count = rows * cols
            for (idx in 0 until count) {
                val clsVal = cls[idx].coerceIn(0f, 1f)
                val objVal = obj[idx].coerceIn(0f, 1f)
                val score = sqrt(clsVal * objVal)
                if (score < scoreThreshold) continue

                val r = idx / cols
                val c = idx - r * cols
                val bOff = idx shl 2
                val dx = bbox[bOff]
                val dy = bbox[bOff + 1]
                val dw = bbox[bOff + 2].coerceIn(-10f, 10f)
                val dh = bbox[bOff + 3].coerceIn(-10f, 10f)

                val cx = (c + dx) * sF
                val cy = (r + dy) * sF
                val bw = exp(dw) * sF
                val bh = exp(dh) * sF

                val x1 = (cx - bw * 0.5f).coerceIn(0f, maxW)
                val y1 = (cy - bh * 0.5f).coerceIn(0f, maxH)
                val x2 = (cx + bw * 0.5f).coerceIn(0f, maxW)
                val y2 = (cy + bh * 0.5f).coerceIn(0f, maxH)
                if (x2 > x1 && y2 > y1) {
                    out.add(YuNetFace(x1 = x1, y1 = y1, x2 = x2, y2 = y2, score = score))
                }
            }
        }

        fun yuv420ToUprightBgrNchw(
            yPlane: ByteArray,
            uPlane: ByteArray,
            vPlane: ByteArray,
            srcW: Int,
            srcH: Int,
            yRowStride: Int,
            yPixelStride: Int,
            uvRowStride: Int,
            uvPixelStride: Int,
            rotationCw: Int,
            dstW: Int,
            dstH: Int,
            applyLowLightGamma: Boolean = true,
            lowLightMeanY: Float = DEFAULT_LOW_LIGHT_MEAN_Y,
            outBgrNchw: FloatArray? = null,
        ): FloatArray {
            val planeSize = dstW * dstH
            val out = outBgrNchw ?: FloatArray(3 * planeSize)
            require(out.size == 3 * planeSize) {
                "Expected output buffer size ${3 * planeSize}, got ${out.size}"
            }

            val rot = ((rotationCw % 360) + 360) % 360
            require(rot == 0 || rot == 90 || rot == 180 || rot == 270) {
                "Unsupported rotationCw: $rotationCw"
            }

            val lut = if (applyLowLightGamma) {
                val stats = sampleLumaStats(yPlane, srcW, srcH, yRowStride, yPixelStride)
                if (stats.meanY < lowLightMeanY) {
                    LowLightPolicy.buildAdaptiveLowLightLut(
                        meanY = stats.meanY,
                        p02 = stats.p02,
                        p98 = stats.p98,
                        lowLightThreshold = lowLightMeanY,
                        outLut = ADAPTIVE_LUT_SCRATCH.get(),
                    )
                } else {
                    IDENTITY_FLOAT_LUT
                }
            } else {
                IDENTITY_FLOAT_LUT
            }

            val bOff = 0
            val gOff = planeSize
            val rOff = planeSize shl 1

            val sxMap: IntArray
            val syMap: IntArray
            when (rot) {
                0 -> {
                    sxMap = IntArray(dstW) { dx -> ((dx * srcW) / dstW).coerceIn(0, srcW - 1) }
                    syMap = IntArray(dstH) { dy -> ((dy * srcH) / dstH).coerceIn(0, srcH - 1) }
                }
                90 -> {
                    sxMap = IntArray(dstH) { dy -> ((dy * srcW) / dstH).coerceIn(0, srcW - 1) }
                    syMap = IntArray(dstW) { dx -> (((dstW - 1 - dx) * srcH) / dstW).coerceIn(0, srcH - 1) }
                }
                180 -> {
                    sxMap = IntArray(dstW) { dx -> (((dstW - 1 - dx) * srcW) / dstW).coerceIn(0, srcW - 1) }
                    syMap = IntArray(dstH) { dy -> (((dstH - 1 - dy) * srcH) / dstH).coerceIn(0, srcH - 1) }
                }
                else -> {
                    sxMap = IntArray(dstH) { dy -> (((dstH - 1 - dy) * srcW) / dstH).coerceIn(0, srcW - 1) }
                    syMap = IntArray(dstW) { dx -> ((dx * srcH) / dstW).coerceIn(0, srcH - 1) }
                }
            }

            val orthogonal = (rot == 90 || rot == 270)
            for (dy in 0 until dstH) {
                val dstRow = dy * dstW
                for (dx in 0 until dstW) {
                    val sx = if (orthogonal) sxMap[dy] else sxMap[dx]
                    val sy = if (orthogonal) syMap[dx] else syMap[dy]

                    val yVal = yPlane[sy * yRowStride + sx * yPixelStride].toInt() and 0xFF
                    val uvOff = (sy ushr 1) * uvRowStride + (sx ushr 1) * uvPixelStride
                    val uDiff = (uPlane[uvOff].toInt() and 0xFF) - 128
                    val vDiff = (vPlane[uvOff].toInt() and 0xFF) - 128

                    val rInt = (yVal + ((359 * vDiff) shr 8)).coerceIn(0, 255)
                    val gInt = (yVal - ((88 * uDiff + 183 * vDiff) shr 8)).coerceIn(0, 255)
                    val bInt = (yVal + ((454 * uDiff) shr 8)).coerceIn(0, 255)

                    val idx = dstRow + dx
                    out[bOff + idx] = lut[bInt]
                    out[gOff + idx] = lut[gInt]
                    out[rOff + idx] = lut[rInt]
                }
            }

            return out
        }

        private fun sampleLumaStats(
            yPlane: ByteArray,
            srcW: Int,
            srcH: Int,
            yRowStride: Int,
            yPixelStride: Int,
        ): LumaStats {
            val hist = IntArray(256)
            val stepY = max(1, srcH / 16)
            val stepX = max(1, srcW / 16)
            var sum = 0L
            var count = 0
            var sy = 0
            while (sy < srcH) {
                val rowOff = sy * yRowStride
                var sx = 0
                while (sx < srcW) {
                    val v = yPlane[rowOff + sx * yPixelStride].toInt() and 0xFF
                    hist[v]++
                    sum += v
                    count++
                    sx += stepX
                }
                sy += stepY
            }
            if (count == 0) return LumaStats(meanY = 128f, p02 = 0, p98 = 255)
            val mean = sum.toFloat() / count.toFloat()
            val targetLow = max(1, (count * 2) / 100)
            val targetHigh = max(1, (count * 98) / 100)
            var acc = 0
            var p02 = 0
            var p98 = 255
            var foundLow = false
            for (v in 0..255) {
                acc += hist[v]
                if (!foundLow && acc >= targetLow) {
                    p02 = v
                    foundLow = true
                }
                if (acc >= targetHigh) {
                    p98 = v
                    break
                }
            }
            return LumaStats(meanY = mean, p02 = p02, p98 = p98)
        }
    }
}
