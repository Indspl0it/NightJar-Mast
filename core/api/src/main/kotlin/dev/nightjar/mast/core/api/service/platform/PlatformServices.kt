package dev.nightjar.mast.core.api.service.platform

import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * Converts a preference value to text and back.
 *
 * @since apiLevel 1
 */
public interface PrefCodec<T> {
    /** The text form of [value]. */
    public fun encode(value: T): String

    /** The value of [text], or null when the text is not a valid value. It never throws. */
    public fun decode(text: String): T?

    public companion object {
        /** A codec for true and false. */
        public val BOOLEAN: PrefCodec<Boolean> = object : PrefCodec<Boolean> {
            override fun encode(value: Boolean): String = value.toString()
            override fun decode(text: String): Boolean? = when (text) {
                "true" -> true
                "false" -> false
                else -> null
            }
        }

        /** A codec for 32-bit integers. */
        public val INT: PrefCodec<Int> = object : PrefCodec<Int> {
            override fun encode(value: Int): String = value.toString()
            override fun decode(text: String): Int? = text.toIntOrNull()
        }

        /** A codec for 64-bit integers. */
        public val LONG: PrefCodec<Long> = object : PrefCodec<Long> {
            override fun encode(value: Long): String = value.toString()
            override fun decode(text: String): Long? = text.toLongOrNull()
        }

        /** A codec for text. Every text is valid. */
        public val STRING: PrefCodec<String> = object : PrefCodec<String> {
            override fun encode(value: String): String = value
            override fun decode(text: String): String = text
        }

        /** A codec for the enum [values], by constant name. An unknown name is not valid. */
        public fun <E : Enum<E>> enumOf(values: List<E>): PrefCodec<E> = object : PrefCodec<E> {
            override fun encode(value: E): String = value.name
            override fun decode(text: String): E? = values.firstOrNull { it.name == text }
        }
    }
}

/**
 * A preference key. The module that owns a preference declares its key. No central list of keys
 * exists.
 *
 * @property name The key name: lower case letters, digits, underscores and dots, starting with a
 *   letter, at most 128 characters. Prefix it with the owning module, for example `alerts.quiet_hours`.
 * @property default The value when nothing is stored, or when the stored text is not valid.
 * @property codec The text form of the value.
 * @since apiLevel 1
 */
public class PrefKey<T>(
    public val name: String,
    public val default: T,
    public val codec: PrefCodec<T>,
) {
    init {
        require(NAME.matches(name)) { "\"$name\" is not a valid preference key name." }
    }

    /** The stored value of [text], or [default] when [text] is null or not valid. */
    public fun read(text: String?): T = text?.let(codec::decode) ?: default

    override fun equals(other: Any?): Boolean = other is PrefKey<*> && other.name == name

    override fun hashCode(): Int = name.hashCode()

    override fun toString(): String = "PrefKey($name)"

    private companion object {
        val NAME = Regex("^[a-z][a-z0-9_.]{0,127}$")
    }
}

/**
 * The app preferences.
 *
 * @since apiLevel 1
 */
public interface PreferenceStore {
    /** The value of [key]. It emits the current value and then every change. */
    public fun <T> get(key: PrefKey<T>): Flow<T>

    /** Stores [value] for [key]. */
    public suspend fun <T> set(key: PrefKey<T>, value: T)
}

/**
 * The time source of the core modules. Tests use a fake with manual advance.
 *
 * @since apiLevel 1
 */
public interface Clock {
    /** Monotonic nanoseconds since boot, including deep sleep. Use it for durations and timers. */
    public fun elapsedNs(): Long

    /** Wall-clock UTC epoch milliseconds. Use it only for display and records, never for durations. */
    public fun wallMs(): Long
}

/**
 * The result of a signature check.
 *
 * @since apiLevel 1
 */
public sealed interface Verification {
    /**
     * The signature matches a key that the app has built in. The caller may load the file.
     *
     * @property keyId The ID of the key that signed the file.
     */
    public data class Valid(public val keyId: String) : Verification

    /**
     * The signature does not match a built-in key, or the signature file is not valid. The caller
     * must not load the file.
     *
     * @property reason A short technical description.
     */
    public data class Invalid(public val reason: String) : Verification

    /**
     * The file or the signature cannot be read. The caller must not load the file.
     *
     * @property reason A short technical description.
     */
    public data class Unreadable(public val reason: String) : Verification
}

/**
 * Checks the signature of a data file, for example a tower database or a device profile update,
 * against the keys that the app has built in.
 *
 * The caller loads a file only after [Verification.Valid]. Every other result means: do not load.
 *
 * @since apiLevel 1
 */
public interface SignedDataVerifier {
    /** Checks [file] against the detached signature [sig]. It never throws. */
    public suspend fun verify(file: File, sig: File): Verification
}
