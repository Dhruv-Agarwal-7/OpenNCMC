package dev.nkmason.openncmc.nfc

private val HEX = "0123456789ABCDEF".toCharArray()

fun ByteArray.toHex(separator: String = " "): String {
    if (isEmpty()) return ""
    val sb = StringBuilder(size * 3)
    for (i in indices) {
        if (i > 0) sb.append(separator)
        val v = this[i].toInt() and 0xFF
        sb.append(HEX[v ushr 4])
        sb.append(HEX[v and 0x0F])
    }
    return sb.toString()
}

fun hexToBytes(hex: String): ByteArray {
    val clean = hex.replace(Regex("[\\s,;:]+"), "")
    require(clean.length % 2 == 0) { "Hex length must be even: $clean" }
    val out = ByteArray(clean.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(clean[i * 2], 16)
        val lo = Character.digit(clean[i * 2 + 1], 16)
        require(hi >= 0 && lo >= 0) { "Bad hex at $i" }
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

/** Best-effort single-pass TLV walker for simple constructed/flat tags. */
fun findTlv(data: ByteArray, tag: Int): ByteArray? {
    var i = 0
    while (i < data.size) {
        // Skip padding 00 / FF
        if (data[i].toInt() == 0x00 || data[i].toInt() == 0xFF) { i++; continue }
        val first = data[i].toInt() and 0xFF
        var tagLen = 1
        var currentTag = first
        if ((first and 0x1F) == 0x1F && i + 1 < data.size) {
            currentTag = (currentTag shl 8) or (data[i + 1].toInt() and 0xFF)
            tagLen = 2
        }
        val tStart = i
        i += tagLen
        if (i >= data.size) return null
        var len = 0
        val firstLen = data[i].toInt() and 0xFF
        i++
        if (firstLen and 0x80 == 0) {
            len = firstLen
        } else {
            val n = firstLen and 0x7F
            if (n == 0 || n > 4) return null
            for (k in 0 until n) {
                len = (len shl 8) or (data[i].toInt() and 0xFF)
                i++
            }
        }
        val valueStart = i
        val valueEnd = minOf(valueStart + len, data.size)
        if (currentTag == tag) return data.copyOfRange(valueStart, valueEnd)
        if (first and 0x20 != 0 && valueEnd > valueStart) {
            val nested = findTlv(data.copyOfRange(valueStart, valueEnd), tag)
            if (nested != null) return nested
        }
        i = valueEnd
        if (i == tStart) break
    }
    return null
}
