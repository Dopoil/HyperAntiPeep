package io.github.hyperantipeep.xposed.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.abs

class YuNetFaceDetectorTest {

    @Test
    fun loadsPackedFp16WeightsWithValidCrcAndLayerLayout() {
        val model = YuNetModel.loadFromResources()
        assertEquals(47, model.layers.size)
        assertEquals("stem", model.stem.name)
        assertEquals(16, model.stem.outC)
        assertEquals(3, model.stem.inC)
        assertEquals(3, model.stem.kH)
        assertEquals(3, model.stem.kW)
        assertEquals("obj2_dw", model.obj2Dw.name)

        // Verify IEEE-754 FP16 decoder edge values
        assertEquals(0f, YuNetModel.halfToFloat(0x0000), 0f)
        assertEquals(1f, YuNetModel.halfToFloat(0x3C00), 0f)
        assertEquals(-2f, YuNetModel.halfToFloat(0xC000), 0f)
        assertEquals(0.5f, YuNetModel.halfToFloat(0x3800), 0f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun corruptedWeightBlobFailsCrcCheck() {
        val stream = javaClass.classLoader!!.getResourceAsStream(YuNetModel.RESOURCE_PATH)
        assertNotNull(stream)
        val bytes = stream!!.use { it.readBytes() }
        bytes[100] = (bytes[100].toInt() xor 0xFF).toByte()
        YuNetModel.loadFromBytes(bytes)
    }

    @Test
    fun forwardRawMatchesGoldenOnnxReferenceInSingleAndMultiThreadModes() {
        val fixtureStream = javaClass.classLoader!!.getResourceAsStream("yunet_golden_96x128.bin")
        assertNotNull("Missing golden fixture yunet_golden_96x128.bin", fixtureStream)
        val bytes = fixtureStream!!.use { it.readBytes() }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        val magic = ByteArray(4).also { buf.get(it) }
        assertEquals("YG01", String(magic, StandardCharsets.US_ASCII))
        val height = buf.int
        val width = buf.int
        val channels = buf.int
        assertEquals(128, height)
        assertEquals(96, width)
        assertEquals(3, channels)

        val input = FloatArray(channels * height * width) { buf.float }

        fun readGoldenPair(): Pair<FloatArray, FloatArray> {
            val count = buf.int
            val first = FloatArray(count) { buf.float }
            val second = FloatArray(count) { buf.float }
            return first to second
        }

        val (cls8Fp32, cls8Fp16) = readGoldenPair()
        val (cls16Fp32, cls16Fp16) = readGoldenPair()
        val (cls32Fp32, cls32Fp16) = readGoldenPair()
        val (obj8Fp32, obj8Fp16) = readGoldenPair()
        val (obj16Fp32, obj16Fp16) = readGoldenPair()
        val (obj32Fp32, obj32Fp16) = readGoldenPair()
        val (bbox8Fp32, bbox8Fp16) = readGoldenPair()
        val (bbox16Fp32, bbox16Fp16) = readGoldenPair()
        val (bbox32Fp32, bbox32Fp16) = readGoldenPair()
        assertFalse(buf.hasRemaining())

        val model = YuNetModel.loadFromResources()
        YuNetFaceDetector(model, workerThreads = 1).use { single ->
            YuNetFaceDetector(model, workerThreads = 3).use { multi ->
                val outSingle = single.forwardRaw(input, width, height)
                val outMulti = multi.forwardRaw(input, width, height)

                // Exact FP16-dequantized reference (matches our FP16 weights closely)
                assertTensorClose("cls8_fp16", cls8Fp16, outSingle.cls8, maxTol = 1e-3f)
                assertTensorClose("cls16_fp16", cls16Fp16, outSingle.cls16, maxTol = 1e-3f)
                assertTensorClose("cls32_fp16", cls32Fp16, outSingle.cls32, maxTol = 1e-3f)
                assertTensorClose("obj8_fp16", obj8Fp16, outSingle.obj8, maxTol = 1e-3f)
                assertTensorClose("obj16_fp16", obj16Fp16, outSingle.obj16, maxTol = 1e-3f)
                assertTensorClose("obj32_fp16", obj32Fp16, outSingle.obj32, maxTol = 1e-3f)
                assertTensorClose("bbox8_fp16", bbox8Fp16, outSingle.bbox8, maxTol = 5e-3f)
                assertTensorClose("bbox16_fp16", bbox16Fp16, outSingle.bbox16, maxTol = 5e-3f)
                assertTensorClose("bbox32_fp16", bbox32Fp16, outSingle.bbox32, maxTol = 5e-3f)

                // Original FP32 ONNX reference (bounded by FP16 quantization noise)
                assertTensorClose("cls8_fp32", cls8Fp32, outSingle.cls8, maxTol = 2e-3f)
                assertTensorClose("obj8_fp32", obj8Fp32, outSingle.obj8, maxTol = 2e-3f)
                assertTensorClose("bbox8_fp32", bbox8Fp32, outSingle.bbox8, maxTol = 1e-2f)

                // Single-threaded and multi-threaded inference must match bit-accurately (within 1e-6)
                assertTensorClose("mt_cls8", outSingle.cls8, outMulti.cls8, maxTol = 1e-6f)
                assertTensorClose("mt_obj16", outSingle.obj16, outMulti.obj16, maxTol = 1e-6f)
                assertTensorClose("mt_bbox32", outSingle.bbox32, outMulti.bbox32, maxTol = 1e-6f)
            }
        }
    }

    @Test
    fun decodeAndNmsSuppressesOverlappingAndKeepsDisjointFaces() {
        val raw = YuNetRawOutputs(
            inputWidth = 64,
            inputHeight = 64,
            cls8 = FloatArray(64),
            cls16 = FloatArray(16).apply {
                this[0] = 0.90f // face A at cell (0,0)
                this[1] = 0.70f // overlapping duplicate of face A
                this[15] = 0.85f // disjoint face B at cell (3,3)
            },
            cls32 = FloatArray(4),
            obj8 = FloatArray(64),
            obj16 = FloatArray(16).apply {
                this[0] = 0.90f
                this[1] = 0.70f
                this[15] = 0.85f
            },
            obj32 = FloatArray(4),
            bbox8 = FloatArray(64 * 4),
            bbox16 = FloatArray(16 * 4).apply {
                // cell (0,0): center=(8,8), size=16x16 -> [0,0,16,16]
                this[0] = 0.5f; this[1] = 0.5f; this[2] = 0f; this[3] = 0f
                // cell (1,0): shifted left onto [2,0,18,16], high IoU with [0,0,16,16]
                this[4] = -0.375f; this[5] = 0.5f; this[6] = 0f; this[7] = 0f
                // cell (3,3): center=(56,56), size=16x16 -> [48,48,64,64]
                this[15 * 4] = 0.5f; this[15 * 4 + 1] = 0.5f; this[15 * 4 + 2] = 0f; this[15 * 4 + 3] = 0f
            },
            bbox32 = FloatArray(4 * 4),
        )

        val faces = YuNetFaceDetector.decodeAndNms(raw, scoreThreshold = 0.5f, nmsThreshold = 0.3f)
        assertEquals(2, faces.size)
        assertEquals(0.90f, faces[0].score, 1e-4f)
        assertEquals(0.85f, faces[1].score, 1e-4f)
    }

    @Test
    fun yuv420ToUprightBgrHandles270RotationAndLowLightGamma() {
        val srcW = 4
        val srcH = 2
        val y = byteArrayOf(
            40, 40, 40, 40,
            40, 40, 40, 40,
        )
        val u = byteArrayOf(128.toByte(), 128.toByte())
        val v = byteArrayOf(128.toByte(), 128.toByte())

        val bgr = YuNetFaceDetector.yuv420ToUprightBgrNchw(
            yPlane = y,
            uPlane = u,
            vPlane = v,
            srcW = srcW,
            srcH = srcH,
            yRowStride = srcW,
            yPixelStride = 1,
            uvRowStride = srcW / 2,
            uvPixelStride = 1,
            rotationCw = 270,
            dstW = 2,
            dstH = 4,
            applyLowLightGamma = true,
            lowLightMeanY = 68f,
        )
        assertEquals(3 * 2 * 4, bgr.size)
        // Low-light gamma (0.70) lifts luma 40 well above 40
        assertTrue("Expected gamma-lifted pixel > 65, got ${bgr[0]}", bgr[0] > 65f)
    }

    @Test
    fun multiFaceGeometryPreviewSelectionAndCrossDetectorFusion() {
        // Xiaomi 12S front sensor activeArray is 3264x2448 (4:3); prefers 640x480 full-FoV over 16:9 1280x720
        val chosen = MultiFaceGeometry.selectPreviewDim(
            candidates = listOf(
                MultiFaceGeometry.Dim(1920, 1080),
                MultiFaceGeometry.Dim(1280, 720),
                MultiFaceGeometry.Dim(640, 480),
                MultiFaceGeometry.Dim(320, 240),
            ),
            activeWidth = 3264,
            activeHeight = 2448,
        )
        assertEquals(MultiFaceGeometry.Dim(640, 480), chosen)

        // 640x480 rotated 270 CW (portrait) -> 192x256 YuNet input
        val yunetDim = MultiFaceGeometry.computeYuNetInputDim(640, 480, rotationCw = 270)
        assertEquals(MultiFaceGeometry.Dim(192, 256), yunetDim)
        assertEquals(270, MultiFaceGeometry.frontCameraUprightRotationCw(270, 0))
        assertEquals(0, MultiFaceGeometry.frontCameraUprightRotationCw(270, 1))

        // ISP finds owner on left; YuNet finds disjoint bystander on right -> immediate multi-face
        val ispOwner = listOf(MultiFaceGeometry.NormRect(0.10f, 0.20f, 0.35f, 0.55f))
        val yunetHits = listOf(
            MultiFaceGeometry.YuNetNormHit(MultiFaceGeometry.NormRect(0.65f, 0.25f, 0.85f, 0.55f), score = 0.56f),
        )
        val decision = MultiFaceGeometry.evaluateFusionPass(
            hits = yunetHits,
            ispBoxes = ispOwner,
            prevSoftMultiConfirmCount = 0,
            prevDisjointSoftConfirmCount = 0,
        )
        assertEquals(2, decision.confirmedMultiFaceCount)
    }

    private fun assertTensorClose(name: String, expected: FloatArray, actual: FloatArray, maxTol: Float) {
        assertEquals("$name size mismatch", expected.size, actual.size)
        var maxDiff = 0f
        for (i in expected.indices) {
            val diff = abs(expected[i] - actual[i])
            if (diff > maxDiff) maxDiff = diff
        }
        assertTrue("$name maxDiff=$maxDiff exceeded tolerance $maxTol", maxDiff <= maxTol)
    }
}
