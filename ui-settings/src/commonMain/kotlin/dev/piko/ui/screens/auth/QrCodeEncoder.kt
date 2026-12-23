package dev.piko.ui.screens.auth

/**
 * Pure-Kotlin ISO/IEC 18004 QR Code matrix encoder (Byte mode, Error Correction Level M, Versions 1..12).
 *
 * Covers UTF-8 payloads up to 287 bytes (well above PikPak `/drive/qr-login` URLs at ~120 bytes)
 * with zero platform or third-party dependencies across Android, Desktop, and iOS.
 */
internal class QrCodeMatrix(
    val version: Int,
    val size: Int,
    private val modules: BooleanArray,
) {
    operator fun get(x: Int, y: Int): Boolean = modules[y * size + x]

    companion object {
        private data class VersionSpec(
            val version: Int,
            val ecPerBlock: Int,
            val g1Blocks: Int,
            val g1Data: Int,
            val g2Blocks: Int = 0,
            val g2Data: Int = 0,
            val alignmentCenters: IntArray,
        ) {
            val totalDataCodewords: Int get() = g1Blocks * g1Data + g2Blocks * g2Data
            val byteCapacity: Int get() = totalDataCodewords - if (version <= 9) 2 else 3
        }

        // ISO/IEC 18004 Table 9 (ECC Level M) & Annex E alignment pattern centers for Versions 1..12.
        private val VERSIONS = arrayOf(
            VersionSpec(1, ecPerBlock = 10, g1Blocks = 1, g1Data = 16, alignmentCenters = intArrayOf()),
            VersionSpec(2, ecPerBlock = 16, g1Blocks = 1, g1Data = 28, alignmentCenters = intArrayOf(6, 18)),
            VersionSpec(3, ecPerBlock = 26, g1Blocks = 1, g1Data = 44, alignmentCenters = intArrayOf(6, 22)),
            VersionSpec(4, ecPerBlock = 18, g1Blocks = 2, g1Data = 32, alignmentCenters = intArrayOf(6, 26)),
            VersionSpec(5, ecPerBlock = 24, g1Blocks = 2, g1Data = 43, alignmentCenters = intArrayOf(6, 30)),
            VersionSpec(6, ecPerBlock = 16, g1Blocks = 4, g1Data = 27, alignmentCenters = intArrayOf(6, 34)),
            VersionSpec(7, ecPerBlock = 18, g1Blocks = 4, g1Data = 31, alignmentCenters = intArrayOf(6, 22, 38)),
            VersionSpec(8, ecPerBlock = 22, g1Blocks = 2, g1Data = 38, g2Blocks = 2, g2Data = 39, alignmentCenters = intArrayOf(6, 24, 42)),
            VersionSpec(9, ecPerBlock = 22, g1Blocks = 3, g1Data = 36, g2Blocks = 2, g2Data = 37, alignmentCenters = intArrayOf(6, 26, 46)),
            VersionSpec(10, ecPerBlock = 26, g1Blocks = 4, g1Data = 43, g2Blocks = 1, g2Data = 44, alignmentCenters = intArrayOf(6, 28, 50)),
            VersionSpec(11, ecPerBlock = 30, g1Blocks = 1, g1Data = 50, g2Blocks = 4, g2Data = 51, alignmentCenters = intArrayOf(6, 30, 54)),
            VersionSpec(12, ecPerBlock = 22, g1Blocks = 6, g1Data = 36, g2Blocks = 2, g2Data = 37, alignmentCenters = intArrayOf(6, 32, 58)),
        )

        fun encode(text: String): QrCodeMatrix {
            val payload = text.encodeToByteArray()
            val spec = VERSIONS.firstOrNull { payload.size <= it.byteCapacity }
                ?: error("QR payload too long (${payload.size} bytes, max ${VERSIONS.last().byteCapacity})")
            val size = spec.version * 4 + 17
            val dataCodewords = encodeDataCodewords(payload, spec)
            val allCodewords = interleaveWithEcc(dataCodewords, spec)

            val isFunction = BooleanArray(size * size)
            val base = BooleanArray(size * size)
            drawFunctionPatterns(base, isFunction, spec, size)
            drawCodewords(base, isFunction, size, allCodewords)

            var bestMask = 0
            var bestPenalty = Int.MAX_VALUE
            var bestModules = base
            for (mask in 0..7) {
                val candidate = base.copyOf()
                applyMask(candidate, isFunction, size, mask)
                drawFormatBits(candidate, isFunction, size, mask)
                val penalty = computePenalty(candidate, size)
                if (penalty < bestPenalty) {
                    bestPenalty = penalty
                    bestMask = mask
                    bestModules = candidate
                }
            }
            // Ensure final format bits match bestMask (already applied on bestModules).
            @Suppress("UNUSED_VARIABLE")
            val chosen = bestMask
            return QrCodeMatrix(version = spec.version, size = size, modules = bestModules)
        }

        private fun encodeDataCodewords(payload: ByteArray, spec: VersionSpec): ByteArray {
            val totalBits = spec.totalDataCodewords * 8
            val bits = BitBuffer(totalBits)
            // Byte mode indicator (0100)
            bits.append(0b0100, 4)
            // Character count indicator (8 bits for V1..9, 16 bits for V10..12)
            bits.append(payload.size, if (spec.version <= 9) 8 else 16)
            for (b in payload) {
                bits.append(b.toInt() and 0xFF, 8)
            }
            // Terminator (up to 4 zero bits)
            bits.append(0, minOf(4, totalBits - bits.length))
            // Pad to byte boundary
            val padBits = (8 - (bits.length % 8)) % 8
            if (padBits > 0) bits.append(0, padBits)
            // Pad alternating 0xEC / 0x11 codewords
            var padToggle = true
            while (bits.length < totalBits) {
                bits.append(if (padToggle) 0xEC else 0x11, 8)
                padToggle = !padToggle
            }
            return bits.toByteArray()
        }

        private fun interleaveWithEcc(data: ByteArray, spec: VersionSpec): ByteArray {
            val totalBlocks = spec.g1Blocks + spec.g2Blocks
            val dataBlocks = ArrayList<ByteArray>(totalBlocks)
            val ecBlocks = ArrayList<ByteArray>(totalBlocks)
            val divisor = rsDivisor(spec.ecPerBlock)
            var offset = 0
            repeat(spec.g1Blocks) {
                val block = data.copyOfRange(offset, offset + spec.g1Data)
                offset += spec.g1Data
                dataBlocks += block
                ecBlocks += rsRemainder(block, divisor)
            }
            repeat(spec.g2Blocks) {
                val block = data.copyOfRange(offset, offset + spec.g2Data)
                offset += spec.g2Data
                dataBlocks += block
                ecBlocks += rsRemainder(block, divisor)
            }

            val maxDataLen = maxOf(spec.g1Data, spec.g2Data)
            val result = ByteArray(spec.totalDataCodewords + totalBlocks * spec.ecPerBlock)
            var out = 0
            for (i in 0 until maxDataLen) {
                for (block in dataBlocks) {
                    if (i < block.size) result[out++] = block[i]
                }
            }
            for (i in 0 until spec.ecPerBlock) {
                for (ec in ecBlocks) {
                    result[out++] = ec[i]
                }
            }
            return result
        }

        private fun drawFunctionPatterns(
            modules: BooleanArray,
            isFunction: BooleanArray,
            spec: VersionSpec,
            size: Int,
        ) {
            fun setFunc(x: Int, y: Int, dark: Boolean) {
                val idx = y * size + x
                modules[idx] = dark
                isFunction[idx] = true
            }

            // Timing patterns
            for (i in 0 until size) {
                setFunc(6, i, i % 2 == 0)
                setFunc(i, 6, i % 2 == 0)
            }

            // Three 7x7 finder patterns with 1-module white separators
            fun drawFinder(cx: Int, cy: Int) {
                for (dy in -4..4) {
                    for (dx in -4..4) {
                        val x = cx + dx
                        val y = cy + dy
                        if (x in 0 until size && y in 0 until size) {
                            val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                            setFunc(x, y, dist != 2 && dist != 4)
                        }
                    }
                }
            }
            drawFinder(3, 3)
            drawFinder(size - 4, 3)
            drawFinder(3, size - 4)

            // Alignment patterns
            val centers = spec.alignmentCenters
            for (i in centers.indices) {
                for (j in centers.indices) {
                    val isTopLeft = i == 0 && j == 0
                    val isTopRight = i == 0 && j == centers.lastIndex
                    val isBottomLeft = i == centers.lastIndex && j == 0
                    if (isTopLeft || isTopRight || isBottomLeft) continue
                    val cx = centers[j]
                    val cy = centers[i]
                    for (dy in -2..2) {
                        for (dx in -2..2) {
                            val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                            setFunc(cx + dx, cy + dy, dist != 1)
                        }
                    }
                }
            }

            // Reserve format information areas (values overwritten per mask)
            drawFormatBits(modules, isFunction, size, mask = 0)

            // Version information bits (Versions 7+)
            if (spec.version >= 7) {
                var rem = spec.version
                repeat(12) {
                    rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25)
                }
                val bits = (spec.version shl 12) or rem
                for (i in 0 until 18) {
                    val dark = ((bits ushr i) and 1) != 0
                    val a = size - 11 + (i % 3)
                    val b = i / 3
                    setFunc(a, b, dark)
                    setFunc(b, a, dark)
                }
            }
        }

        private fun drawFormatBits(
            modules: BooleanArray,
            isFunction: BooleanArray,
            size: Int,
            mask: Int,
        ) {
            fun setFunc(x: Int, y: Int, dark: Boolean) {
                val idx = y * size + x
                modules[idx] = dark
                isFunction[idx] = true
            }
            // ECC Level M format indicator is 0b00
            val data = (0 shl 3) or mask
            var rem = data
            repeat(10) {
                rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
            }
            val bits = ((data shl 10) or rem) xor 0x5412

            for (i in 0..5) setFunc(8, i, ((bits ushr i) and 1) != 0)
            setFunc(8, 7, ((bits ushr 6) and 1) != 0)
            setFunc(8, 8, ((bits ushr 7) and 1) != 0)
            setFunc(7, 8, ((bits ushr 8) and 1) != 0)
            for (i in 9..14) setFunc(14 - i, 8, ((bits ushr i) and 1) != 0)

            for (i in 0..7) setFunc(size - 1 - i, 8, ((bits ushr i) and 1) != 0)
            for (i in 8..14) setFunc(8, size - 15 + i, ((bits ushr i) and 1) != 0)
            setFunc(8, size - 8, true) // Mandatory dark module
        }

        private fun drawCodewords(
            modules: BooleanArray,
            isFunction: BooleanArray,
            size: Int,
            codewords: ByteArray,
        ) {
            var bitIndex = 0
            val totalBits = codewords.size * 8
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5
                for (vert in 0 until size) {
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    for (j in 0..1) {
                        val x = right - j
                        val idx = y * size + x
                        if (!isFunction[idx] && bitIndex < totalBits) {
                            val cw = codewords[bitIndex ushr 3].toInt() and 0xFF
                            val bit = (cw ushr (7 - (bitIndex and 7))) and 1
                            modules[idx] = bit != 0
                            bitIndex++
                        }
                    }
                }
                right -= 2
            }
        }

        private fun applyMask(
            modules: BooleanArray,
            isFunction: BooleanArray,
            size: Int,
            mask: Int,
        ) {
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val idx = y * size + x
                    if (isFunction[idx]) continue
                    val invert = when (mask) {
                        0 -> (x + y) % 2 == 0
                        1 -> y % 2 == 0
                        2 -> x % 3 == 0
                        3 -> (x + y) % 3 == 0
                        4 -> (x / 3 + y / 2) % 2 == 0
                        5 -> (x * y) % 2 + (x * y) % 3 == 0
                        6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                        7 -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                        else -> false
                    }
                    if (invert) modules[idx] = !modules[idx]
                }
            }
        }

        private fun computePenalty(modules: BooleanArray, size: Int): Int {
            var penalty = 0

            // Rule 1: runs of 5+ same-color modules in rows and columns
            for (y in 0 until size) {
                var runColor = modules[y * size]
                var runLen = 1
                for (x in 1 until size) {
                    val c = modules[y * size + x]
                    if (c == runColor) {
                        runLen++
                        if (runLen == 5) penalty += 3 else if (runLen > 5) penalty += 1
                    } else {
                        runColor = c
                        runLen = 1
                    }
                }
            }
            for (x in 0 until size) {
                var runColor = modules[x]
                var runLen = 1
                for (y in 1 until size) {
                    val c = modules[y * size + x]
                    if (c == runColor) {
                        runLen++
                        if (runLen == 5) penalty += 3 else if (runLen > 5) penalty += 1
                    } else {
                        runColor = c
                        runLen = 1
                    }
                }
            }

            // Rule 2: 2x2 blocks of same color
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

            // Rule 3: finder-like 1:1:3:1:1 patterns flanked by 4 light modules
            for (y in 0 until size) {
                var bits = 0
                for (x in 0 until size) {
                    bits = ((bits shl 1) and 0x7FF) or if (modules[y * size + x]) 1 else 0
                    if (x >= 10 && (bits == 0b00001011101 || bits == 0b10111010000)) {
                        penalty += 40
                    }
                }
            }
            for (x in 0 until size) {
                var bits = 0
                for (y in 0 until size) {
                    bits = ((bits shl 1) and 0x7FF) or if (modules[y * size + x]) 1 else 0
                    if (y >= 10 && (bits == 0b00001011101 || bits == 0b10111010000)) {
                        penalty += 40
                    }
                }
            }

            // Rule 4: balance of dark modules
            var dark = 0
            for (m in modules) if (m) dark++
            val total = size * size
            val k = kotlin.math.abs(dark * 20 - total * 10) / total
            penalty += k * 10

            return penalty
        }

        private fun rsDivisor(degree: Int): ByteArray {
            val result = ByteArray(degree)
            result[degree - 1] = 1
            var root = 1
            repeat(degree) {
                for (j in 0 until degree) {
                    result[j] = gfMul(result[j].toInt() and 0xFF, root).toByte()
                    if (j + 1 < degree) {
                        result[j] = (result[j].toInt() xor result[j + 1].toInt()).toByte()
                    }
                }
                root = gfMul(root, 0x02)
            }
            return result
        }

        private fun rsRemainder(data: ByteArray, divisor: ByteArray): ByteArray {
            val result = ByteArray(divisor.size)
            for (b in data) {
                val factor = (b.toInt() xor result[0].toInt()) and 0xFF
                for (i in 0 until result.size - 1) result[i] = result[i + 1]
                result[result.lastIndex] = 0
                for (i in divisor.indices) {
                    result[i] = (result[i].toInt() xor gfMul(divisor[i].toInt() and 0xFF, factor)).toByte()
                }
            }
            return result
        }

        private fun gfMul(x: Int, y: Int): Int {
            var z = 0
            for (i in 7 downTo 0) {
                z = (z shl 1) xor ((z ushr 7) * 0x11D)
                z = z xor (((y ushr i) and 1) * x)
            }
            return z
        }

        private class BitBuffer(capacityBits: Int) {
            private val bytes = ByteArray((capacityBits + 7) / 8)
            var length: Int = 0
                private set

            fun append(value: Int, bitCount: Int) {
                for (i in bitCount - 1 downTo 0) {
                    val bit = (value ushr i) and 1
                    if (bit != 0) {
                        val byteIdx = length ushr 3
                        val bitIdx = 7 - (length and 7)
                        bytes[byteIdx] = (bytes[byteIdx].toInt() or (1 shl bitIdx)).toByte()
                    }
                    length++
                }
            }

            fun toByteArray(): ByteArray = bytes
        }
    }
}
