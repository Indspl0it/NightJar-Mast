package dev.nightjar.mast.dal.api.model

import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.IdHash

/**
 * The state of one SIM slot. Identifiers are keyed hashes only, never raw values.
 *
 * @property slot The SIM slot.
 * @property present True when a SIM or an active eSIM profile is in the slot.
 * @property iccidHash The keyed hash of the card identifier, or null when no SIM is present.
 * @property imsiHash The keyed hash of the subscriber identity, or null when it cannot be read.
 * @property esim True when the slot holds an eSIM.
 * @since apiLevel 1
 */
public data class SimInfo(
    public val slot: SimSlot,
    public val present: Boolean,
    public val iccidHash: IdHash?,
    public val imsiHash: IdHash?,
    public val esim: Boolean,
)

/**
 * An elementary file on the SIM that NightJar reads. The list does not contain files that hold
 * authentication keys.
 *
 * @property fileId The file identifier from the SIM application specification.
 * @property parentDf The identifier of the dedicated file that holds the file, or null when the
 *   file is directly below the SIM application.
 * @since apiLevel 1
 */
public enum class ElementaryFile(public val fileId: Int, public val parentDf: Int?) {
    /** The table of services that the SIM supports. */
    UST(0x6F38, null),

    /** The table of services that the user enabled. */
    EST(0x6F56, null),

    /** The administrative data, which includes the length of the network code. */
    AD(0x6FAD, null),

    /** The list of forbidden networks. */
    FPLMN(0x6F7B, null),

    /** The operator list of preferred networks and their network types. */
    OPLMN_WACT(0x6F61, null),

    /** The interval for the search of the home network. */
    HPPLMN(0x6F31, null),

    /** The circuit-switched location information. */
    LOCI(0x6F7E, null),

    /** The packet-switched location information. */
    PS_LOCI(0x6F73, null),

    /** The LTE location information. */
    EPS_LOCI(0x6FE3, null),

    /** The 5G location information for 3GPP access. */
    FIVE_GS_LOCI(0x4F01, DF_5GS),

    /** The parameters that conceal the subscriber identity when the phone calculates it. */
    SUCI_CALC_INFO(0x4F07, DF_5GS),

    /** The routing indicator for the concealed subscriber identity. */
    ROUTING_INDICATOR(0x4F0A, DF_5GS),
}

/** The dedicated file for 5G parameters on the SIM. */
private const val DF_5GS: Int = 0x5FC0

/**
 * The result of a read of one SIM elementary file.
 *
 * @since apiLevel 1
 */
public sealed interface EfReadResult {
    /**
     * The file was read.
     *
     * @property bytes The file content.
     */
    public data class Present(public val bytes: ByteArray) : EfReadResult {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Present && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Present(bytes=${bytes.size} bytes)"
    }

    /** The SIM does not have the file. */
    public data object NotFound : EfReadResult

    /** The SIM refused access to the file. */
    public data object AccessDenied : EfReadResult

    /** This device or backend cannot read SIM files. */
    public data object Unsupported : EfReadResult

    /**
     * The read did not complete.
     *
     * @property error A short technical description for logs. It never contains an identifier.
     */
    public data class Error(public val error: String) : EfReadResult
}

/**
 * A public land mobile network identity: country code and network code.
 *
 * @property mcc The mobile country code: 3 digits.
 * @property mnc The mobile network code: 2 or 3 digits, leading zeros kept.
 * @since apiLevel 1
 */
public data class Plmn(public val mcc: String, public val mnc: String) {
    init {
        require(mcc.length == MCC_DIGITS && mcc.all(Char::isPlainDigit)) { "An MCC has 3 digits" }
        require(mnc.length in MNC_DIGITS && mnc.all(Char::isPlainDigit)) { "An MNC has 2 or 3 digits" }
    }

    /** The text form `<mcc>-<mnc>`, for example `001-01`. */
    override fun toString(): String = "$mcc-$mnc"

    private companion object {
        const val MCC_DIGITS: Int = 3
        val MNC_DIGITS: IntRange = 2..3
    }
}

private fun Char.isPlainDigit(): Boolean = this in '0'..'9'

/**
 * One profile on the eSIM.
 *
 * @property iccidHash The keyed hash of the profile card identifier.
 * @property providerName The name of the service provider, or null when the profile has none.
 * @property enabled True when the profile is active.
 * @property profileClass The class of the profile.
 * @since apiLevel 1
 */
public data class EsimProfile(
    public val iccidHash: IdHash,
    public val providerName: String?,
    public val enabled: Boolean,
    public val profileClass: ProfileClass,
) {
    /**
     * The class of an eSIM profile.
     *
     * @since apiLevel 1
     */
    public enum class ProfileClass {
        /** A test profile. */
        TEST,

        /** A provisioning profile that only downloads other profiles. */
        PROVISIONING,

        /** A normal subscription profile. */
        OPERATIONAL,

        /** The backend cannot tell the class. */
        UNKNOWN,
    }
}
