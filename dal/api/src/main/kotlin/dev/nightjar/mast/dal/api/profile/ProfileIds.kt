package dev.nightjar.mast.dal.api.profile

/**
 * The identifiers of the device profiles that the app ships.
 *
 * A profile identifier is the file name of the profile without `.json`: lower case words joined by
 * hyphens.
 *
 * @since apiLevel 1
 */
public object ProfileIds {
    /** The profile for a Qualcomm phone that no device profile matches. It allows no NV writes. */
    public const val GENERIC_QUALCOMM: String = "generic-qualcomm"

    /** The profile for a phone with only the public Android interfaces. It allows no NV writes. */
    public const val GENERIC_AOSP: String = "generic-aosp"

    /** The reference device: OnePlus 13, model CPH2649. */
    public const val ONEPLUS13_CPH2649: String = "oneplus13-cph2649"

    /** The prefix of every generic profile identifier. */
    public const val GENERIC_PREFIX: String = "generic-"

    /** The generic profiles that the app ships. */
    public val GENERIC: Set<String> = setOf(GENERIC_QUALCOMM, GENERIC_AOSP)

    /**
     * True when [profileId] names a generic profile. Every identifier that starts with
     * [GENERIC_PREFIX] is generic, also one that a later version adds, so a new generic profile can
     * never allow NV writes by mistake.
     */
    public fun isGeneric(profileId: String): Boolean = profileId in GENERIC || profileId.startsWith(GENERIC_PREFIX)
}

/**
 * The identifiers of the chipset backends. A device profile names one of them as its chipset
 * backend.
 *
 * @since apiLevel 1
 */
public object BackendIds {
    /** The Qualcomm backend: the root bridge to the modem. */
    public const val QUALCOMM: String = "qualcomm"

    /** The backend that uses only the public Android interfaces. */
    public const val AOSP: String = "aosp"

    /** The backend that uses the radio HAL version 3 interfaces. */
    public const val IRADIO3: String = "iradio3"

    /** The Samsung backend. */
    public const val SAMSUNG: String = "samsung"

    /** The MediaTek backend. */
    public const val MEDIATEK: String = "mediatek"

    /** Every known backend identifier. */
    public val ALL: Set<String> = setOf(QUALCOMM, AOSP, IRADIO3, SAMSUNG, MEDIATEK)

    /** True when [backendId] is a known backend identifier. */
    public fun isKnown(backendId: String): Boolean = backendId in ALL
}
