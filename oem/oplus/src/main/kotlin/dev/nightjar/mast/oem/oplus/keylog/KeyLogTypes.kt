package dev.nightjar.mast.oem.oplus.keylog

/**
 * The OPLUS key-log type numbers that the device profile names, from `oem.oplus.keylog_types`.
 *
 * A null number means the profile does not name that kind, so no event of that kind is
 * published. The numbers come only from the profile. No type number is built into the app.
 *
 * @property fakeBsBlocked The type of "the modem blocked a fake base station", or null.
 * @property frequentPaging The type of "frequent paging on the SIM that is not the data SIM", or null.
 */
data class KeyLogTypes(val fakeBsBlocked: Int?, val frequentPaging: Int?) {
    init {
        require(fakeBsBlocked == null || fakeBsBlocked >= 0) { "fakeBsBlocked must be null or >= 0: $fakeBsBlocked" }
        require(frequentPaging == null || frequentPaging >= 0) {
            "frequentPaging must be null or >= 0: $frequentPaging"
        }
        require(fakeBsBlocked == null || fakeBsBlocked != frequentPaging) {
            "one key-log type cannot mean two kinds: $fakeBsBlocked"
        }
    }

    /** True when the profile names no kind. */
    val isEmpty: Boolean get() = fakeBsBlocked == null && frequentPaging == null

    /** The kind of key-log [type], or null when the profile names no kind for it. */
    fun kindOf(type: Int): KeyLogKind? = when (type) {
        fakeBsBlocked -> KeyLogKind.FAKE_BS_BLOCKED
        frequentPaging -> KeyLogKind.FREQUENT_PAGING
        else -> null
    }

    /** True when the profile names [kind]. */
    fun names(kind: KeyLogKind): Boolean = when (kind) {
        KeyLogKind.FAKE_BS_BLOCKED -> fakeBsBlocked != null
        KeyLogKind.FREQUENT_PAGING -> frequentPaging != null
    }

    companion object {
        /** Profile item name of the fake-base-station type. */
        const val KEY_FAKE_BS_BLOCKED: String = "fake_bs_blocked"

        /** Profile item name of the frequent-paging type. */
        const val KEY_FREQUENT_PAGING: String = "frequent_paging"

        /** A value that names no kind. The extension then publishes no key-log event. */
        val NONE: KeyLogTypes = KeyLogTypes(null, null)

        /**
         * Reads the `keylog_types` item of the profile. [ids] is the item name to number map, or
         * null when the profile has no such item.
         *
         * A value outside 0..[Int.MAX_VALUE] is ignored, because the key log carries a signed
         * 32-bit type. When both kinds name the same number, the profile is ambiguous and both
         * kinds are ignored: an unclear mapping must not turn into an alarm. Other item names
         * are ignored.
         */
        fun fromProfile(ids: Map<String, Long>?): KeyLogTypes {
            if (ids == null) return NONE
            val fake = ids[KEY_FAKE_BS_BLOCKED]?.toTypeOrNull()
            val paging = ids[KEY_FREQUENT_PAGING]?.toTypeOrNull()
            if (fake != null && fake == paging) return NONE
            return KeyLogTypes(fake, paging)
        }

        private fun Long.toTypeOrNull(): Int? = if (this in 0L..Int.MAX_VALUE.toLong()) toInt() else null
    }
}

/** The key-log kinds that the extension turns into normalized events. */
enum class KeyLogKind {
    /** The modem blocked a fake base station. The errcode is its ARFCN. */
    FAKE_BS_BLOCKED,

    /** Frequent paging on the SIM that is not the data SIM. */
    FREQUENT_PAGING,
}
