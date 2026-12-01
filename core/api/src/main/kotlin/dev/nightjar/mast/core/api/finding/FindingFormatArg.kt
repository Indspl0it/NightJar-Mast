package dev.nightjar.mast.core.api.finding

import nightjar.contract.v1.NetType

/**
 * One typed format argument of a finding string.
 *
 * A finding string can have placeholders, for example "%1$d rejects in %2$s". The finding carries
 * one argument for each placeholder, in placeholder order. An argument never holds a raw
 * identifier: a subscriber identity, device identity, SIM serial number, phone number or cell
 * identity goes in only as [Masked] or [Hashed] text. The constructors refuse values that look
 * like a raw identifier, so a wrong producer fails in its own tests and not on a screen.
 *
 * @since apiLevel 1
 */
public sealed interface FindingFormatArg {
    /** The value to give to a format call: a [Long], a [Double] or a [String]. */
    public val formatValue: Any

    /**
     * A count of things, for example rejects or pages.
     *
     * @property value the count, from 0 to [MAX_PLAIN_NUMBER].
     */
    public data class Count(public val value: Long) : FindingFormatArg {
        init {
            require(value in 0..MAX_PLAIN_NUMBER) {
                "A count must be from 0 to $MAX_PLAIN_NUMBER: $value"
            }
        }

        override val formatValue: Any get() = value
    }

    /**
     * A whole number that is not a count, for example a reject cause or a signal level in dBm.
     *
     * @property value the number, from -[MAX_PLAIN_NUMBER] to [MAX_PLAIN_NUMBER].
     */
    public data class Number(public val value: Long) : FindingFormatArg {
        init {
            require(value in -MAX_PLAIN_NUMBER..MAX_PLAIN_NUMBER) {
                "A number must be from -$MAX_PLAIN_NUMBER to $MAX_PLAIN_NUMBER: $value"
            }
        }

        override val formatValue: Any get() = value
    }

    /**
     * A number with a fraction, for example a ratio.
     *
     * @property value a finite number.
     */
    public data class Decimal(public val value: Double) : FindingFormatArg {
        init {
            require(value.isFinite()) { "A decimal must be finite: $value" }
        }

        override val formatValue: Any get() = value
    }

    /**
     * A length of time. The format value is the number of whole seconds, so a placeholder such
     * as `%1$d` shows seconds. The UI can use [millis] to show a better unit.
     *
     * @property millis the length in milliseconds, from 0 to [MAX_DURATION_MS].
     */
    public data class Duration(public val millis: Long) : FindingFormatArg {
        init {
            require(millis in 0..MAX_DURATION_MS) {
                "A duration must be from 0 to $MAX_DURATION_MS ms: $millis"
            }
        }

        override val formatValue: Any get() = millis / MILLIS_PER_SECOND
    }

    /**
     * A network type. The format value is the short name without the enum prefix, for example
     * `NR_SA` or `GSM`. The UI can use [value] to show a translated name.
     *
     * @property value a known network type. [NetType.NET_TYPE_UNSPECIFIED] is not allowed: a
     *   producer that does not know the network type does not make this argument.
     */
    public data class NetworkType(public val value: NetType) : FindingFormatArg {
        init {
            require(value != NetType.NET_TYPE_UNSPECIFIED) { "A network type argument needs a known type." }
        }

        override val formatValue: Any get() = value.name.removePrefix(NET_TYPE_PREFIX)
    }

    /**
     * A masked identifier, for example `***0001`. Only the last [MAX_VISIBLE_CHARS] characters
     * of the identifier are visible.
     *
     * @property text the masked text: [MASK] followed by 1 to [MAX_VISIBLE_CHARS] letters or digits.
     */
    public data class Masked(public val text: String) : FindingFormatArg {
        init {
            require(MASKED_PATTERN.matches(text)) {
                "Masked text must be $MASK followed by 1 to $MAX_VISIBLE_CHARS letters or digits."
            }
        }

        override val formatValue: Any get() = text
    }

    /**
     * A hashed identifier, as lowercase hexadecimal text. The UI can show a short form.
     *
     * @property hex [MIN_HASH_HEX] to [MAX_HASH_HEX] lowercase hexadecimal characters.
     */
    public data class Hashed(public val hex: String) : FindingFormatArg {
        init {
            require(HASH_PATTERN.matches(hex)) {
                "A hash must be $MIN_HASH_HEX to $MAX_HASH_HEX lowercase hexadecimal characters."
            }
        }

        override val formatValue: Any get() = hex
    }

    /**
     * A fixed word from code, for example a procedure name such as `TAU`. It is not user text and
     * is not translated.
     *
     * @property value 1 to [MAX_TOKEN_CHARS] characters: letters, digits, `_`, `-` or `.`. It has
     *   at most [MAX_DIGIT_RUN] digits in a row, so it cannot hold a raw identifier.
     */
    public data class Token(public val value: String) : FindingFormatArg {
        init {
            require(TOKEN_PATTERN.matches(value)) {
                "A token must be 1 to $MAX_TOKEN_CHARS letters, digits, '_', '-' or '.'."
            }
            require(!LONG_DIGIT_RUN.containsMatchIn(value)) {
                "A token cannot have more than $MAX_DIGIT_RUN digits in a row."
            }
        }

        override val formatValue: Any get() = value
    }

    public companion object {
        /**
         * The largest plain number: 9 digits. Subscriber identities, device identities and phone
         * numbers have 10 or more digits, so they cannot go in as a plain number.
         */
        public const val MAX_PLAIN_NUMBER: Long = 999_999_999L

        /** The longest duration: 366 days. */
        public const val MAX_DURATION_MS: Long = 366L * 24 * 60 * 60 * 1000

        /** The mask in front of the visible characters of a masked identifier. */
        public const val MASK: String = "***"

        /** The most characters of a masked identifier that stay visible. */
        public const val MAX_VISIBLE_CHARS: Int = 4

        /** The shortest hash in hexadecimal characters. */
        public const val MIN_HASH_HEX: Int = 8

        /** The longest hash in hexadecimal characters (SHA-256). */
        public const val MAX_HASH_HEX: Int = 64

        /** The longest token. */
        public const val MAX_TOKEN_CHARS: Int = 32

        /** The most digits in a row in a token. */
        public const val MAX_DIGIT_RUN: Int = 4

        /** The most arguments of one finding. */
        public const val MAX_ARGS: Int = 9

        private const val MILLIS_PER_SECOND: Long = 1000L
        private const val NET_TYPE_PREFIX: String = "NET_TYPE_"

        private val MASKED_PATTERN = Regex("^\\*\\*\\*[A-Za-z0-9]{1,$MAX_VISIBLE_CHARS}$")
        private val HASH_PATTERN = Regex("^[0-9a-f]{$MIN_HASH_HEX,$MAX_HASH_HEX}$")
        private val TOKEN_PATTERN = Regex("^[A-Za-z0-9_.-]{1,$MAX_TOKEN_CHARS}$")
        private val LONG_DIGIT_RUN = Regex("[0-9]{${MAX_DIGIT_RUN + 1},}")

        /**
         * Checks a list of arguments for one finding. Returns null when the list is valid, or the
         * reason when it is not. A list is valid when it has at most [MAX_ARGS] arguments. Each
         * argument is already valid by construction.
         */
        public fun checkList(args: List<FindingFormatArg>): String? =
            if (args.size > MAX_ARGS) "A finding has at most $MAX_ARGS format arguments: ${args.size}" else null
    }
}
