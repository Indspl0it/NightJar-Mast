package dev.nightjar.mast.dal.api.model

/**
 * One modem setting file that the device profile allows NightJar to read or change.
 *
 * @property path The absolute path of the setting file in the modem file system.
 * @property writable True when the profile allows a write or delete. False means read-only.
 * @property maxBytes The largest value size that a write can have.
 * @property appliesLive True when a change takes effect without a modem restart.
 * @since apiLevel 1
 */
public data class NvAllowListEntry(
    public val path: String,
    public val writable: Boolean,
    public val maxBytes: Int,
    public val appliesLive: Boolean,
) {
    init {
        require(maxBytes >= 0) { "maxBytes must not be negative: $maxBytes" }
    }
}

/**
 * The result of a read of one modem setting file.
 *
 * @since apiLevel 1
 */
public sealed interface NvReadResult {
    /**
     * The file exists.
     *
     * @property bytes The file content.
     */
    public data class Present(public val bytes: ByteArray) : NvReadResult {
        override fun equals(other: kotlin.Any?): Boolean =
            this === other || (other is Present && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Present(bytes=${bytes.size} bytes)"
    }

    /** The file does not exist. */
    public data object Absent : NvReadResult

    /**
     * The read did not complete.
     *
     * @property error A short technical description for logs. It never contains an identifier.
     */
    public data class Error(public val error: String) : NvReadResult
}

/**
 * The metadata of one modem setting file or directory.
 *
 * @property path The absolute path.
 * @property sizeBytes The file size. It is 0 for a directory.
 * @property isDirectory True for a directory.
 * @property mode The file mode bits as the modem file system reports them.
 * @since apiLevel 1
 */
public data class NvStat(
    public val path: String,
    public val sizeBytes: Long,
    public val isDirectory: Boolean,
    public val mode: Int,
)

/**
 * One entry of a modem file system directory.
 *
 * @property name The entry name without the directory.
 * @property path The absolute path.
 * @property isDirectory True for a directory.
 * @since apiLevel 1
 */
public data class NvEntry(public val name: String, public val path: String, public val isDirectory: Boolean)

/**
 * The value that a write or delete expects to find before it changes a file.
 *
 * The change is refused when the current value is different.
 *
 * @since apiLevel 1
 */
public sealed interface ExpectPrev {
    /** The file must not exist. */
    public data object Absent : ExpectPrev

    /** The current value is not known: the write goes ahead and the old value is not saved. */
    public data object Any : ExpectPrev

    /**
     * The file must contain exactly these bytes.
     *
     * @property bytes The expected content.
     */
    public data class Value(public val bytes: ByteArray) : ExpectPrev {
        override fun equals(other: kotlin.Any?): Boolean =
            this === other || (other is Value && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Value(bytes=${bytes.size} bytes)"
    }

    /**
     * The SHA-256 digest of the file content must be this value.
     *
     * @property digest The expected digest. Exactly 32 bytes.
     */
    public data class Sha256(public val digest: ByteArray) : ExpectPrev {
        init {
            require(digest.size == SHA256_BYTES) { "A SHA-256 digest has 32 bytes, not ${digest.size}" }
        }

        override fun equals(other: kotlin.Any?): Boolean =
            this === other || (other is Sha256 && digest.contentEquals(other.digest))

        override fun hashCode(): Int = digest.contentHashCode()

        override fun toString(): String = "Sha256"

        private companion object {
            const val SHA256_BYTES: Int = 32
        }
    }
}
