package dev.nightjar.mast.store.export.redact

/** Lower-case hex text of a byte field, in the form the collector writes it. */
internal object ByteHex {

    /**
     * The bytes of [text], or null when it is not lower-case hex of even length. The empty text gives
     * no bytes. Upper-case text is not accepted, because it would not come back the same.
     */
    fun decode(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            val hi = digit(text[2 * i])
            val lo = digit(text[2 * i + 1])
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun digit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        else -> -1
    }
}
