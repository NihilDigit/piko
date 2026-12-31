package dev.piko.shared.state

/** Platform-neutral BitTorrent v1 infohash parser used by Android, desktop, and iOS file pickers. */
object TorrentMagnetParser {
    const val MAX_TORRENT_BYTES: Int = 16 * 1024 * 1024
    private const val MAX_BENCODE_DEPTH = 64
    private const val MAX_LENGTH_DIGITS = 9
    private val HEX = "0123456789ABCDEF"
    private val HASH_HEX = "0123456789abcdef"

    /** Return a v1 magnet link, or null for malformed, oversized, or v2-only torrents. */
    fun fromBytes(bytes: ByteArray): String? {
        if (bytes.isEmpty() || bytes.size > MAX_TORRENT_BYTES || bytes[0] != 'd'.code.toByte()) return null
        return runCatching {
            val scanner = Scanner(bytes)
            scanner.pos = 1
            var infoStart: Int? = null
            var infoEnd: Int? = null
            var name: String? = null
            while (scanner.pos < bytes.size && bytes[scanner.pos] != 'e'.code.toByte()) {
                val key = String(scanner.readString(), Charsets.UTF_8)
                val valueStart = scanner.pos
                if (key == "info") {
                    name = scanner.findNameInInfo()
                    scanner.pos = valueStart
                }
                scanner.skipValue(depth = 1)
                if (key == "info") {
                    infoStart = valueStart
                    infoEnd = scanner.pos
                }
            }
            require(scanner.pos < bytes.size && bytes[scanner.pos] == 'e'.code.toByte()) {
                "Unterminated top-level torrent dictionary"
            }
            val start = infoStart ?: return null
            val end = infoEnd ?: return null
            val hash = sha1(bytes, start, end)
            val hex = hash.joinToString("") { byte ->
                val value = byte.toInt() and 0xFF
                "${HASH_HEX[value ushr 4]}${HASH_HEX[value and 0x0F]}"
            }
            val displayName = name?.let { "&dn=${encodeComponent(it)}" }.orEmpty()
            "magnet:?xt=urn:btih:$hex$displayName"
        }.getOrNull()
    }

    private fun encodeComponent(value: String): String = buildString {
        value.encodeToByteArray().forEach { byte ->
            val code = byte.toInt() and 0xFF
            if (code in 'a'.code..'z'.code || code in 'A'.code..'Z'.code || code in '0'.code..'9'.code || code == '-'.code || code == '.'.code || code == '_'.code || code == '~'.code) {
                append(code.toChar())
            } else {
                append('%')
                append(HEX[code ushr 4])
                append(HEX[code and 0x0F])
            }
        }
    }

    /** SHA-1 of the original bencoded info bytes; decoding and re-encoding would change the hash. */
    private fun sha1(bytes: ByteArray, start: Int, endExclusive: Int): ByteArray {
        val length = endExclusive - start
        val paddedLength = ((length + 9 + 63) / 64) * 64
        val padded = ByteArray(paddedLength)
        bytes.copyInto(padded, destinationOffset = 0, startIndex = start, endIndex = endExclusive)
        padded[length] = 0x80.toByte()
        val bitLength = length.toLong() * 8L
        for (index in 0 until 8) padded[paddedLength - 1 - index] = (bitLength ushr (index * 8)).toByte()

        var h0 = 0x67452301
        var h1 = 0xEFCDAB89.toInt()
        var h2 = 0x98BADCFE.toInt()
        var h3 = 0x10325476
        var h4 = 0xC3D2E1F0.toInt()
        val words = IntArray(80)
        var offset = 0
        while (offset < padded.size) {
            for (index in 0 until 16) {
                val position = offset + index * 4
                words[index] = ((padded[position].toInt() and 0xFF) shl 24) or
                    ((padded[position + 1].toInt() and 0xFF) shl 16) or
                    ((padded[position + 2].toInt() and 0xFF) shl 8) or
                    (padded[position + 3].toInt() and 0xFF)
            }
            for (index in 16 until 80) {
                words[index] = rotateLeft(words[index - 3] xor words[index - 8] xor words[index - 14] xor words[index - 16], 1)
            }
            var a = h0
            var b = h1
            var c = h2
            var d = h3
            var e = h4
            for (index in 0 until 80) {
                val (function, constant) = when (index) {
                    in 0..19 -> ((b and c) or (b.inv() and d)) to 0x5A827999
                    in 20..39 -> (b xor c xor d) to 0x6ED9EBA1
                    in 40..59 -> ((b and c) or (b and d) or (c and d)) to 0x8F1BBCDC.toInt()
                    else -> (b xor c xor d) to 0xCA62C1D6.toInt()
                }
                val next = rotateLeft(a, 5) + function + e + constant + words[index]
                e = d
                d = c
                c = rotateLeft(b, 30)
                b = a
                a = next
            }
            h0 += a
            h1 += b
            h2 += c
            h3 += d
            h4 += e
            offset += 64
        }

        val digest = ByteArray(20)
        val state = intArrayOf(h0, h1, h2, h3, h4)
        state.forEachIndexed { index, word ->
            val position = index * 4
            digest[position] = (word ushr 24).toByte()
            digest[position + 1] = (word ushr 16).toByte()
            digest[position + 2] = (word ushr 8).toByte()
            digest[position + 3] = word.toByte()
        }
        return digest
    }

    private fun rotateLeft(value: Int, bits: Int): Int = (value shl bits) or (value ushr (32 - bits))

    private class Scanner(private val bytes: ByteArray) {
        var pos = 0

        fun readString(): ByteArray {
            val (start, length) = parseLength()
            pos = start + length
            return bytes.copyOfRange(start, pos)
        }

        private fun parseLength(): Pair<Int, Int> {
            var colon = -1
            val limit = minOf(bytes.size, pos + MAX_LENGTH_DIGITS + 1)
            for (index in pos until limit) {
                if (bytes[index] == ':'.code.toByte()) {
                    colon = index
                    break
                }
            }
            require(colon > pos) { "Missing or empty bencode string length" }
            if (colon - pos > 1 && bytes[pos] == '0'.code.toByte()) {
                error("Leading zero in bencode string length")
            }
            var length = 0
            for (index in pos until colon) {
                val digit = bytes[index].toInt() - '0'.code
                require(digit in 0..9) { "Invalid bencode string length digit" }
                length = length * 10 + digit
            }
            val start = colon + 1
            require(length <= bytes.size - start) { "String length exceeds remaining torrent bytes" }
            return start to length
        }

        fun skipValue(depth: Int) {
            require(depth < MAX_BENCODE_DEPTH) { "Bencode nesting depth exceeds $MAX_BENCODE_DEPTH" }
            require(pos < bytes.size) { "Unexpected end of torrent while skipping value" }
            when (bytes[pos].toInt().toChar()) {
                'i' -> skipInteger()
                'l', 'd' -> {
                    pos++
                    while (pos < bytes.size && bytes[pos] != 'e'.code.toByte()) skipValue(depth + 1)
                    require(pos < bytes.size && bytes[pos] == 'e'.code.toByte()) { "Unterminated bencode container" }
                    pos++
                }
                else -> readString()
            }
        }

        private fun skipInteger() {
            pos++
            val start = pos
            if (pos < bytes.size && bytes[pos] == '-'.code.toByte()) pos++
            val digitStart = pos
            while (pos < bytes.size && bytes[pos] != 'e'.code.toByte()) {
                val character = bytes[pos].toInt().toChar()
                require(character in '0'..'9') { "Invalid character in bencode integer" }
                pos++
            }
            require(pos > digitStart && pos < bytes.size && bytes[pos] == 'e'.code.toByte()) {
                "Malformed or unterminated bencode integer"
            }
            if (bytes[start] == '-'.code.toByte()) {
                require(bytes[digitStart] != '0'.code.toByte()) { "Negative zero in bencode integer" }
            } else if (pos - digitStart > 1) {
                require(bytes[digitStart] != '0'.code.toByte()) { "Leading zero in bencode integer" }
            }
            pos++
        }

        fun findNameInInfo(): String? {
            if (pos >= bytes.size || bytes[pos] != 'd'.code.toByte()) return null
            pos++
            while (pos < bytes.size && bytes[pos] != 'e'.code.toByte()) {
                val key = String(readString(), Charsets.UTF_8)
                require(pos < bytes.size) { "Unexpected end of info dictionary" }
                if (key == "name" && bytes[pos].toInt().toChar() in '0'..'9') {
                    return String(readString(), Charsets.UTF_8)
                }
                skipValue(depth = 2)
            }
            return null
        }
    }
}
