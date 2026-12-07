package com.car.xiaoouscreen.remote

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream

/**
 * 纯 Kotlin 离线 QR Code 矩阵编码器（ISO/IEC 18004，支持 Version 1~8，ECC Level M，Byte UTF-8 模式）
 * 无外部第三方库依赖，零 R8 混淆风险，可直接输出高清位图或 Compose Canvas 模块矩阵。
 */
object QrCodeGenerator {

    data class QrMatrix(
        val size: Int,
        val modules: BooleanArray
    ) {
        fun get(x: Int, y: Int): Boolean = modules[y * size + x]
    }

    private data class VersionSpec(
        val version: Int,
        val size: Int,
        val totalCodewords: Int,
        val ecPerBlock: Int,
        val g1Blocks: Int,
        val g1Data: Int,
        val g2Blocks: Int,
        val g2Data: Int,
        val alignmentCenters: IntArray
    ) {
        val totalDataCodewords: Int get() = g1Blocks * g1Data + g2Blocks * g2Data
        val maxBytePayload: Int get() = totalDataCodewords - 2 // 4bit mode + 8bit count + 4bit terminator = 16 bits = 2 bytes
    }

    // ECC Level M (00) 版本参数表 (Version 1..8，最大支持 152 字节 URL)
    private val VERSION_SPECS = listOf(
        VersionSpec(1, 21, 26, 10, 1, 16, 0, 0, intArrayOf()),
        VersionSpec(2, 25, 44, 16, 1, 28, 0, 0, intArrayOf(6, 18)),
        VersionSpec(3, 29, 70, 26, 1, 44, 0, 0, intArrayOf(6, 22)),
        VersionSpec(4, 33, 100, 18, 2, 32, 0, 0, intArrayOf(6, 26)),
        VersionSpec(5, 37, 134, 24, 2, 43, 0, 0, intArrayOf(6, 30)),
        VersionSpec(6, 41, 172, 16, 4, 27, 0, 0, intArrayOf(6, 34)),
        VersionSpec(7, 45, 196, 18, 4, 31, 0, 0, intArrayOf(6, 22, 38)),
        VersionSpec(8, 49, 242, 22, 2, 38, 2, 39, intArrayOf(6, 24, 42))
    )

    // GF(256) 查找表，本原多项式 0x11D
    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if (x >= 256) x = x xor 0x11D
        }
        for (i in 255 until 512) {
            GF_EXP[i] = GF_EXP[i - 255]
        }
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return GF_EXP[GF_LOG[a] + GF_LOG[b]]
    }

    private fun rsGeneratorPoly(ecCount: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until ecCount) {
            val next = IntArray(poly.size + 1)
            val factor = GF_EXP[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], factor)
            }
            poly = next
        }
        return poly
    }

    private fun rsComputeEc(data: ByteArray, ecCount: Int): ByteArray {
        val gen = rsGeneratorPoly(ecCount)
        val rem = IntArray(ecCount)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecCount - 1)
            rem[ecCount - 1] = 0
            if (factor != 0) {
                for (j in 0 until ecCount) {
                    rem[j] = rem[j] xor gfMul(gen[j + 1], factor)
                }
            }
        }
        return ByteArray(ecCount) { rem[it].toByte() }
    }

    /**
     * 将输入文本编码为 QR 矩阵；若内容为空或超过容量返回 null
     */
    fun encode(content: String): QrMatrix? {
        if (content.isEmpty()) return null
        val rawBytes = content.toByteArray(Charsets.UTF_8)
        val spec = VERSION_SPECS.firstOrNull { rawBytes.size <= it.maxBytePayload } ?: return null

        val codewords = buildCodewords(rawBytes, spec)
        val size = spec.size
        val isFunction = BooleanArray(size * size)
        val baseModules = BooleanArray(size * size)

        drawFunctionPatterns(spec, baseModules, isFunction)
        placeDataBits(size, codewords, baseModules, isFunction)

        // 评估 8 种掩码并选择惩罚分最低的一种
        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestModules = baseModules

        for (mask in 0 until 8) {
            val candidate = baseModules.copyOf()
            applyMask(size, candidate, isFunction, mask)
            drawFormatBits(size, mask, candidate)
            if (spec.version >= 7) {
                drawVersionBits(spec.version, size, candidate)
            }
            val penalty = computePenalty(size, candidate)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMask = mask
                bestModules = candidate
            }
        }

        // 确保返回最优掩码矩阵
        if (bestMask < 0) return null
        return QrMatrix(size = size, modules = bestModules)
    }

    /**
     * 生成高清晰度 QR 位图（含 4 模块白边留白，无插值模糊）
     */
    fun createBitmap(content: String, targetSizePx: Int = 512): Bitmap? {
        val matrix = encode(content) ?: return null
        val quiet = 4
        val totalModules = matrix.size + quiet * 2
        val scale = (targetSizePx / totalModules).coerceAtLeast(4)
        val imgSize = totalModules * scale
        val pixels = IntArray(imgSize * imgSize) { Color.WHITE }

        val darkColor = Color.rgb(30, 41, 59) // 车规级深曜石色，对比度极高且适配浅色拟物风
        for (my in 0 until matrix.size) {
            for (mx in 0 until matrix.size) {
                if (matrix.get(mx, my)) {
                    val startX = (mx + quiet) * scale
                    val startY = (my + quiet) * scale
                    for (py in startY until startY + scale) {
                        val rowOffset = py * imgSize
                        for (px in startX until startX + scale) {
                            pixels[rowOffset + px] = darkColor
                        }
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, imgSize, imgSize, Bitmap.Config.ARGB_8888)
    }

    private fun buildCodewords(rawBytes: ByteArray, spec: VersionSpec): ByteArray {
        val bitOut = ByteArrayOutputStream()
        var bitBuf = 0
        var bitLen = 0

        fun pushBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                bitBuf = (bitBuf shl 1) or ((value ushr i) and 1)
                bitLen++
                if (bitLen == 8) {
                    bitOut.write(bitBuf)
                    bitBuf = 0
                    bitLen = 0
                }
            }
        }

        // Mode: Byte (0100), Count: 8 bits for V1..V9
        pushBits(0b0100, 4)
        pushBits(rawBytes.size, 8)
        for (b in rawBytes) {
            pushBits(b.toInt() and 0xFF, 8)
        }

        val dataCapacityBits = spec.totalDataCodewords * 8
        val remainingBits = dataCapacityBits - (bitOut.size() * 8 + bitLen)
        val termBits = minOf(4, remainingBits)
        if (termBits > 0) pushBits(0, termBits)
        if (bitLen > 0) pushBits(0, 8 - bitLen)

        var padToggle = 0
        while (bitOut.size() < spec.totalDataCodewords) {
            bitOut.write(if (padToggle % 2 == 0) 0xEC else 0x11)
            padToggle++
        }

        val dataBytes = bitOut.toByteArray()
        val numBlocks = spec.g1Blocks + spec.g2Blocks
        val dataBlocks = ArrayList<ByteArray>(numBlocks)
        val ecBlocks = ArrayList<ByteArray>(numBlocks)

        var offset = 0
        for (i in 0 until spec.g1Blocks) {
            val block = dataBytes.copyOfRange(offset, offset + spec.g1Data)
            offset += spec.g1Data
            dataBlocks.add(block)
            ecBlocks.add(rsComputeEc(block, spec.ecPerBlock))
        }
        for (i in 0 until spec.g2Blocks) {
            val block = dataBytes.copyOfRange(offset, offset + spec.g2Data)
            offset += spec.g2Data
            dataBlocks.add(block)
            ecBlocks.add(rsComputeEc(block, spec.ecPerBlock))
        }

        val result = ByteArray(spec.totalCodewords)
        var idx = 0
        val maxDataLen = maxOf(spec.g1Data, spec.g2Data)
        for (i in 0 until maxDataLen) {
            for (b in dataBlocks) {
                if (i < b.size) result[idx++] = b[i]
            }
        }
        for (i in 0 until spec.ecPerBlock) {
            for (ec in ecBlocks) {
                result[idx++] = ec[i]
            }
        }
        return result
    }

    private fun setFunctionModule(
        size: Int,
        x: Int,
        y: Int,
        dark: Boolean,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        val i = y * size + x
        modules[i] = dark
        isFunction[i] = true
    }

    private fun drawFinderPattern(
        size: Int,
        cx: Int,
        cy: Int,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        for (dy in -4..4) {
            for (dx in -4..4) {
                val x = cx + dx
                val y = cy + dy
                if (x !in 0 until size || y !in 0 until size) continue
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                val dark = dist != 2 && dist != 4
                setFunctionModule(size, x, y, dark, modules, isFunction)
            }
        }
    }

    private fun drawAlignmentPattern(
        size: Int,
        cx: Int,
        cy: Int,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        for (dy in -2..2) {
            for (dx in -2..2) {
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFunctionModule(size, cx + dx, cy + dy, dist != 1, modules, isFunction)
            }
        }
    }

    private fun drawFunctionPatterns(
        spec: VersionSpec,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        val size = spec.size
        // 定时线 (Timing Patterns)
        for (i in 0 until size) {
            setFunctionModule(size, 6, i, i % 2 == 0, modules, isFunction)
            setFunctionModule(size, i, 6, i % 2 == 0, modules, isFunction)
        }

        // 三个定位角 (Finder Patterns + Separators)
        drawFinderPattern(size, 3, 3, modules, isFunction)
        drawFinderPattern(size, size - 4, 3, modules, isFunction)
        drawFinderPattern(size, 3, size - 4, modules, isFunction)

        // 对齐图案 (Alignment Patterns)
        val centers = spec.alignmentCenters
        for (y in centers) {
            for (x in centers) {
                val overlapsFinder =
                    (x <= 8 && y <= 8) ||
                    (x >= size - 9 && y <= 8) ||
                    (x <= 8 && y >= size - 9)
                if (!overlapsFinder) {
                    drawAlignmentPattern(size, x, y, modules, isFunction)
                }
            }
        }

        // 预留 Format Info 区域
        for (i in 0..8) {
            if (i != 6) {
                setFunctionModule(size, 8, i, false, modules, isFunction)
                setFunctionModule(size, i, 8, false, modules, isFunction)
            }
        }
        for (i in size - 8 until size) {
            setFunctionModule(size, 8, i, false, modules, isFunction)
            setFunctionModule(size, i, 8, false, modules, isFunction)
        }
        // Dark Module
        setFunctionModule(size, 8, size - 8, true, modules, isFunction)

        // 预留 Version Info 区域 (V7+)
        if (spec.version >= 7) {
            for (i in 0 until 6) {
                for (j in 0 until 3) {
                    setFunctionModule(size, size - 11 + j, i, false, modules, isFunction)
                    setFunctionModule(size, i, size - 11 + j, false, modules, isFunction)
                }
            }
        }
    }

    private fun placeDataBits(
        size: Int,
        codewords: ByteArray,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        val totalBits = codewords.size * 8
        var bitIdx = 0
        var upward = true
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5 // 跳过垂直定时线
            for (vert in 0 until size) {
                val y = if (upward) size - 1 - vert else vert
                for (j in 0..1) {
                    val x = right - j
                    if (!isFunction[y * size + x]) {
                        val bit = if (bitIdx < totalBits) {
                            ((codewords[bitIdx ushr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else {
                            false
                        }
                        modules[y * size + x] = bit
                        bitIdx++
                    }
                }
            }
            upward = !upward
            right -= 2
        }
    }

    private fun applyMask(
        size: Int,
        modules: BooleanArray,
        isFunction: BooleanArray,
        mask: Int
    ) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                if (isFunction[y * size + x]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> ((y / 2) + (x / 3)) % 2 == 0
                    5 -> (x * y) % 2 + (x * y) % 3 == 0
                    6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                    7 -> (((x + y) % 2) + ((x * y) % 3)) % 2 == 0
                    else -> false
                }
                if (invert) {
                    modules[y * size + x] = !modules[y * size + x]
                }
            }
        }
    }

    private fun drawFormatBits(size: Int, mask: Int, modules: BooleanArray) {
        // ECC Level M = 00
        val data = (0b00 shl 3) or mask
        var rem = data
        for (i in 0 until 10) {
            rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
        }
        val bits = ((data shl 10) or rem) xor 0x5412

        // Copy 1: LSB (bit 0) 在 (8, 0) -> 拐角 (8, 8) -> MSB (bit 14) 在 (0, 8)
        for (i in 0..5) modules[i * size + 8] = ((bits ushr i) and 1) != 0
        modules[7 * size + 8] = ((bits ushr 6) and 1) != 0
        modules[8 * size + 8] = ((bits ushr 7) and 1) != 0
        modules[8 * size + 7] = ((bits ushr 8) and 1) != 0
        for (i in 9 until 15) modules[8 * size + (14 - i)] = ((bits ushr i) and 1) != 0

        // Copy 2: LSB..7 (bits 0..7) 在右侧 (size-1..size-8, 8)，bits 8..14 在左下角 (8, size-7..size-1)
        for (i in 0..7) modules[8 * size + (size - 1 - i)] = ((bits ushr i) and 1) != 0
        for (i in 8 until 15) modules[(size - 15 + i) * size + 8] = ((bits ushr i) and 1) != 0
        modules[(size - 8) * size + 8] = true
    }

    private fun drawVersionBits(version: Int, size: Int, modules: BooleanArray) {
        var rem = version
        for (i in 0 until 12) {
            rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25)
        }
        val bits = (version shl 12) or rem
        for (i in 0 until 18) {
            val bit = ((bits ushr i) and 1) != 0
            val a = size - 11 + (i % 3)
            val b = i / 3
            modules[b * size + a] = bit
            modules[a * size + b] = bit
        }
    }

    private fun computePenalty(size: Int, modules: BooleanArray): Int {
        var penalty = 0

        // N1: 行与列中连续 5+ 同色模块
        for (y in 0 until size) {
            var runColor = false
            var runLen = 0
            for (x in 0 until size) {
                val c = modules[y * size + x]
                if (x == 0 || c != runColor) {
                    runColor = c
                    runLen = 1
                } else {
                    runLen++
                    if (runLen == 5) penalty += 3 else if (runLen > 5) penalty += 1
                }
            }
        }
        for (x in 0 until size) {
            var runColor = false
            var runLen = 0
            for (y in 0 until size) {
                val c = modules[y * size + x]
                if (y == 0 || c != runColor) {
                    runColor = c
                    runLen = 1
                } else {
                    runLen++
                    if (runLen == 5) penalty += 3 else if (runLen > 5) penalty += 1
                }
            }
        }

        // N2: 2x2 同色块
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = modules[y * size + x]
                if (c == modules[y * size + x + 1] &&
                    c == modules[(y + 1) * size + x] &&
                    c == modules[(y + 1) * size + x + 1]
                ) {
                    penalty += 3
                }
            }
        }

        // N3: 类似定位符 1:1:3:1:1 比例图案
        fun countFinderLike(getBit: (Int) -> Boolean): Int {
            var count = 0
            for (i in 0..size - 11) {
                val p0 = getBit(i)
                if (p0 && !getBit(i + 1) && getBit(i + 2) && getBit(i + 3) && getBit(i + 4) &&
                    !getBit(i + 5) && getBit(i + 6) && !getBit(i + 7) && !getBit(i + 8) && !getBit(i + 9) && !getBit(i + 10)
                ) count += 40
                if (!p0 && !getBit(i + 1) && !getBit(i + 2) && !getBit(i + 3) && getBit(i + 4) &&
                    !getBit(i + 5) && getBit(i + 6) && getBit(i + 7) && getBit(i + 8) && !getBit(i + 9) && getBit(i + 10)
                ) count += 40
            }
            return count
        }
        for (y in 0 until size) {
            penalty += countFinderLike { x -> modules[y * size + x] }
        }
        for (x in 0 until size) {
            penalty += countFinderLike { y -> modules[y * size + x] }
        }

        // N4: 深色模块占比偏离 50%
        var darkCount = 0
        for (b in modules) if (b) darkCount++
        val total = size * size
        val k = kotlin.math.abs(darkCount * 20 - total * 10) / total
        penalty += k * 10

        return penalty
    }
}
