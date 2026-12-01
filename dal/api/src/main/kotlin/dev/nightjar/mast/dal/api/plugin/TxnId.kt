package dev.nightjar.mast.dal.api.plugin

/**
 * The ID of one enforcement journal transaction.
 *
 * Every method that changes modem, network or location state takes a [TxnId], so that each
 * change has a journal record, a backup and a one-tap revert. No mutating method exists without it.
 *
 * The ID is an unsigned 64-bit number stored in a [Long]. A negative [value] is a number above
 * [Long.MAX_VALUE]. [toText] and [parse] give the only text form for storage and logs.
 *
 * @since apiLevel 1
 */
@JvmInline
public value class TxnId(public val value: Long) {
    /**
     * Returns the only text form of this ID for storage and logs: the unsigned decimal number,
     * with no sign and no leading zeros. [parse] reads it back.
     *
     * @since apiLevel 1
     */
    public fun toText(): String = value.toULong().toString()

    public companion object {
        /**
         * Reads the text form that [toText] writes.
         *
         * Returns null when [text] is empty, contains a character that is not an ASCII digit
         * (sign, space, other digit scripts), has a leading zero before other digits, or is
         * larger than [ULong.MAX_VALUE].
         *
         * @since apiLevel 1
         */
        public fun parse(text: String): TxnId? {
            if (text.isEmpty() || text.any { it !in '0'..'9' }) return null
            if (text.length > 1 && text.first() == '0') return null
            val number = text.toULongOrNull() ?: return null
            return TxnId(number.toLong())
        }
    }
}
