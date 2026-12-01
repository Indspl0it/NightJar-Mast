package dev.nightjar.mast.hook.payload.ipc

import java.security.MessageDigest

/** Finds the module APK that the hook code came from, and digests signing certificates. */
internal object ModuleApk {
    private const val JAR_FILE_PREFIX = "jar:file:"
    private const val ENTRY_SEPARATOR = "!/"

    /**
     * The path of the module APK, from the class loader that loaded the hook code. The loader
     * serves the module's own `AndroidManifest.xml` as a `jar:file:` resource of that APK.
     * Returns null when the path cannot be found. The caller check then trusts no app.
     */
    fun pathOf(loader: ClassLoader?): String? = try {
        apkPathFromResourceUrl(loader?.getResource("AndroidManifest.xml")?.toString())
    } catch (_: Throwable) {
        null
    }

    /**
     * The APK path in a resource URL such as `jar:file:/data/app/x/base.apk!/AndroidManifest.xml`.
     * Returns null for any other form, for a path that is not absolute, or for a path that does not
     * name an `.apk` file. Percent escapes are decoded. A plus sign stays a plus sign.
     */
    fun apkPathFromResourceUrl(url: String?): String? {
        if (url == null || !url.startsWith(JAR_FILE_PREFIX)) return null
        val end = url.indexOf(ENTRY_SEPARATOR)
        if (end < 0) return null
        val path = percentDecode(url.substring(JAR_FILE_PREFIX.length, end)) ?: return null
        if (!path.startsWith("/") || !path.endsWith(".apk") || path.contains('\u0000')) return null
        return path
    }

    /** SHA-256 of [bytes] as lower-case hex. */
    fun sha256Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(HEX_DIGITS[value ushr 4]).append(HEX_DIGITS[value and 0x0F])
        }
        return out.toString()
    }

    /** Decodes `%XX` escapes as UTF-8. Returns null for a broken escape. */
    private fun percentDecode(text: String): String? {
        if ('%' !in text) return text
        val bytes = java.io.ByteArrayOutputStream(text.length)
        var index = 0
        while (index < text.length) {
            if (text[index] == '%') {
                if (index + 2 >= text.length) return null
                val high = Character.digit(text[index + 1], 16)
                val low = Character.digit(text[index + 2], 16)
                if (high < 0 || low < 0) return null
                bytes.write((high shl 4) or low)
                index += 3
            } else {
                // Copy the plain run up to the next escape in one piece, so surrogate pairs stay whole.
                val next = text.indexOf('%', index).let { if (it < 0) text.length else it }
                val encoded = text.substring(index, next).toByteArray(Charsets.UTF_8)
                bytes.write(encoded, 0, encoded.size)
                index = next
            }
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    private const val HEX_DIGITS = "0123456789abcdef"
}
