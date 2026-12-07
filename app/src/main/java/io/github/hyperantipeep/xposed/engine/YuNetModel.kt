package io.github.hyperantipeep.xposed.engine

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32

/**
 * Single convolutional layer parameters unpacked from `yunet_fp16.bin`.
 */
internal class ConvLayer(
    val name: String,
    val outC: Int,
    val inC: Int,
    val kH: Int,
    val kW: Int,
    val groups: Int,
    val weights: FloatArray,
    val bias: FloatArray,
)

/**
 * Pure-Kotlin unpacked weights container for OpenCV Zoo `face_detection_yunet_2023mar`
 * (detection branches only, 47 convolutional layers / 50,854 floats).
 */
internal class YuNetModel private constructor(
    val layers: Array<ConvLayer>,
) {
    // Backbone
    val stem: ConvLayer = layers[0]
    val b0c2Pw: ConvLayer = layers[1]
    val b0c2Dw: ConvLayer = layers[2]
    val b1c1Pw: ConvLayer = layers[3]
    val b1c1Dw: ConvLayer = layers[4]
    val b1c2Pw: ConvLayer = layers[5]
    val b1c2Dw: ConvLayer = layers[6]
    val b2c1Pw: ConvLayer = layers[7]
    val b2c1Dw: ConvLayer = layers[8]
    val b2c2Pw: ConvLayer = layers[9]
    val b2c2Dw: ConvLayer = layers[10]
    val b3c1Pw: ConvLayer = layers[11]
    val b3c1Dw: ConvLayer = layers[12]
    val b3c2Pw: ConvLayer = layers[13]
    val b3c2Dw: ConvLayer = layers[14]
    val b4c1Pw: ConvLayer = layers[15]
    val b4c1Dw: ConvLayer = layers[16]
    val b4c2Pw: ConvLayer = layers[17]
    val b4c2Dw: ConvLayer = layers[18]
    val b5c1Pw: ConvLayer = layers[19]
    val b5c1Dw: ConvLayer = layers[20]
    val b5c2Pw: ConvLayer = layers[21]
    val b5c2Dw: ConvLayer = layers[22]

    // FPN Neck
    val neck2Pw: ConvLayer = layers[23]
    val neck2Dw: ConvLayer = layers[24]
    val neck1Pw: ConvLayer = layers[25]
    val neck1Dw: ConvLayer = layers[26]
    val neck0Pw: ConvLayer = layers[27]
    val neck0Dw: ConvLayer = layers[28]

    // Classification heads (stride 8, 16, 32)
    val cls0Pw: ConvLayer = layers[29]
    val cls0Dw: ConvLayer = layers[30]
    val cls1Pw: ConvLayer = layers[31]
    val cls1Dw: ConvLayer = layers[32]
    val cls2Pw: ConvLayer = layers[33]
    val cls2Dw: ConvLayer = layers[34]

    // BBox heads (stride 8, 16, 32)
    val bbox0Pw: ConvLayer = layers[35]
    val bbox0Dw: ConvLayer = layers[36]
    val bbox1Pw: ConvLayer = layers[37]
    val bbox1Dw: ConvLayer = layers[38]
    val bbox2Pw: ConvLayer = layers[39]
    val bbox2Dw: ConvLayer = layers[40]

    // Objectness heads (stride 8, 16, 32)
    val obj0Pw: ConvLayer = layers[41]
    val obj0Dw: ConvLayer = layers[42]
    val obj1Pw: ConvLayer = layers[43]
    val obj1Dw: ConvLayer = layers[44]
    val obj2Pw: ConvLayer = layers[45]
    val obj2Dw: ConvLayer = layers[46]

    companion object {
        const val RESOURCE_PATH: String = "META-INF/antipeep/yunet_fp16.bin"
        private const val MAGIC: String = "YN16"
        private const val FORMAT_VERSION: Int = 1
        private const val EXPECTED_LAYER_COUNT: Int = 47
        private const val EXPECTED_TOTAL_FLOATS: Int = 50854

        val CANONICAL_LAYER_NAMES: Array<String> = arrayOf(
            "stem",
            "b0_c2_pw", "b0_c2_dw",
            "b1_c1_pw", "b1_c1_dw",
            "b1_c2_pw", "b1_c2_dw",
            "b2_c1_pw", "b2_c1_dw",
            "b2_c2_pw", "b2_c2_dw",
            "b3_c1_pw", "b3_c1_dw",
            "b3_c2_pw", "b3_c2_dw",
            "b4_c1_pw", "b4_c1_dw",
            "b4_c2_pw", "b4_c2_dw",
            "b5_c1_pw", "b5_c1_dw",
            "b5_c2_pw", "b5_c2_dw",
            "neck2_pw", "neck2_dw",
            "neck1_pw", "neck1_dw",
            "neck0_pw", "neck0_dw",
            "cls0_pw", "cls0_dw",
            "cls1_pw", "cls1_dw",
            "cls2_pw", "cls2_dw",
            "bbox0_pw", "bbox0_dw",
            "bbox1_pw", "bbox1_dw",
            "bbox2_pw", "bbox2_dw",
            "obj0_pw", "obj0_dw",
            "obj1_pw", "obj1_dw",
            "obj2_pw", "obj2_dw",
        )

        /**
         * Pure-Kotlin IEEE-754 binary16 (FP16) to binary32 (FP32) conversion without
         * relying on Android framework `android.util.Half` so JVM unit tests run identically.
         */
        fun halfToFloat(bits: Int): Float {
            val h = bits and 0xFFFF
            val sign = (h and 0x8000) shl 16
            val exp = (h ushr 10) and 0x1F
            var mant = h and 0x03FF
            val outBits = when (exp) {
                0 -> {
                    if (mant == 0) {
                        sign
                    } else {
                        var e = 127 - 15 + 1
                        while ((mant and 0x0400) == 0) {
                            mant = mant shl 1
                            e--
                        }
                        mant = mant and 0x03FF
                        sign or (e shl 23) or (mant shl 13)
                    }
                }
                0x1F -> sign or 0x7F800000 or (mant shl 13)
                else -> sign or ((exp + (127 - 15)) shl 23) or (mant shl 13)
            }
            return java.lang.Float.intBitsToFloat(outBits)
        }

        fun loadFromResources(
            classLoader: ClassLoader? = YuNetModel::class.java.classLoader,
        ): YuNetModel {
            val stream = classLoader?.getResourceAsStream(RESOURCE_PATH)
                ?: YuNetModel::class.java.getResourceAsStream("/$RESOURCE_PATH")
                ?: throw IllegalStateException("Missing YuNet weight resource: $RESOURCE_PATH")
            val bytes = stream.use(::readAllBytes)
            return loadFromBytes(bytes)
        }

        fun loadFromBytes(bytes: ByteArray): YuNetModel {
            require(bytes.size >= 20) {
                "YuNet weight blob too small: ${bytes.size} bytes"
            }
            val payloadLen = bytes.size - 4
            val crc = CRC32().apply { update(bytes, 0, payloadLen) }.value.toInt()
            val footerBuf = ByteBuffer.wrap(bytes, payloadLen, 4).order(ByteOrder.LITTLE_ENDIAN)
            val expectedCrc = footerBuf.int
            require(crc == expectedCrc) {
                "YuNet weight CRC32 mismatch: computed=0x${crc.toUInt().toString(16)} expected=0x${expectedCrc.toUInt().toString(16)}"
            }

            val buf = ByteBuffer.wrap(bytes, 0, payloadLen).order(ByteOrder.LITTLE_ENDIAN)
            val magicBytes = ByteArray(4)
            buf.get(magicBytes)
            val magic = String(magicBytes, StandardCharsets.US_ASCII)
            require(magic == MAGIC) { "Invalid YuNet weight magic: $magic" }

            val version = buf.int
            require(version == FORMAT_VERSION) { "Unsupported YuNet weight version: $version" }

            val layerCount = buf.int
            require(layerCount == EXPECTED_LAYER_COUNT) {
                "Unexpected YuNet layer count: $layerCount (expected $EXPECTED_LAYER_COUNT)"
            }

            val totalFloats = buf.int
            require(totalFloats == EXPECTED_TOTAL_FLOATS) {
                "Unexpected YuNet total float count: $totalFloats (expected $EXPECTED_TOTAL_FLOATS)"
            }

            var countedFloats = 0
            val layers = Array(layerCount) { index ->
                val nameLen = buf.short.toInt() and 0xFFFF
                require(nameLen in 1..256 && buf.remaining() >= nameLen + 10) {
                    "Corrupt layer header at index $index"
                }
                val nameBytes = ByteArray(nameLen)
                buf.get(nameBytes)
                val name = String(nameBytes, StandardCharsets.UTF_8)
                val expectedName = CANONICAL_LAYER_NAMES[index]
                require(name == expectedName) {
                    "Unexpected layer $index name '$name' (expected '$expectedName')"
                }

                val outC = buf.short.toInt() and 0xFFFF
                val inC = buf.short.toInt() and 0xFFFF
                val kH = buf.short.toInt() and 0xFFFF
                val kW = buf.short.toInt() and 0xFFFF
                val groups = buf.short.toInt() and 0xFFFF

                val weightCount = buf.int
                val expectedWeights = outC * inC * kH * kW
                require(weightCount == expectedWeights && buf.remaining() >= weightCount * 2 + 4) {
                    "Invalid weight count for $name: $weightCount (expected $expectedWeights)"
                }
                val weights = FloatArray(weightCount)
                for (w in 0 until weightCount) {
                    weights[w] = halfToFloat(buf.short.toInt())
                }

                val biasCount = buf.int
                require(biasCount == outC && buf.remaining() >= biasCount * 2) {
                    "Invalid bias count for $name: $biasCount (expected $outC)"
                }
                val bias = FloatArray(biasCount)
                for (b in 0 until biasCount) {
                    bias[b] = halfToFloat(buf.short.toInt())
                }

                countedFloats += weightCount + biasCount
                ConvLayer(
                    name = name,
                    outC = outC,
                    inC = inC,
                    kH = kH,
                    kW = kW,
                    groups = groups,
                    weights = weights,
                    bias = bias,
                )
            }

            require(countedFloats == totalFloats && !buf.hasRemaining()) {
                "YuNet weight stream trailing mismatch: counted=$countedFloats expected=$totalFloats remaining=${buf.remaining()}"
            }

            return YuNetModel(layers)
        }

        private fun readAllBytes(input: InputStream): ByteArray {
            val out = ByteArrayOutputStream(104 * 1024)
            val tmp = ByteArray(8192)
            while (true) {
                val n = input.read(tmp)
                if (n < 0) break
                out.write(tmp, 0, n)
            }
            return out.toByteArray()
        }
    }
}
