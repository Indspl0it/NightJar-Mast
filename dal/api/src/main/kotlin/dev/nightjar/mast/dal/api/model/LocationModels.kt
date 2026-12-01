package dev.nightjar.mast.dal.api.model

/**
 * The state of the controls for network-assisted positioning.
 *
 * A null value means that the backend cannot tell the state.
 *
 * @property supl The configuration of the assisted positioning server (SUPL), or null when it
 *   cannot be read.
 * @property xtraEnabled True when the download of satellite orbit data (XTRA) is on.
 * @property lppEnabled True when the network can request the position through the positioning
 *   protocol (LPP).
 * @property mdtDisabled True when the modem does not send drive-test reports (MDT) with location.
 * @property legacyKnobsHex The legacy positioning settings that the device profile exposes. The
 *   key is the setting name, and the value is the current value in lower-case hexadecimal.
 * @since apiLevel 1
 */
public data class LocationControlState(
    public val supl: SuplConfig?,
    public val xtraEnabled: Boolean?,
    public val lppEnabled: Boolean?,
    public val mdtDisabled: Boolean?,
    public val legacyKnobsHex: Map<String, String> = emptyMap(),
)

/**
 * The configuration of the assisted positioning server (SUPL).
 *
 * @property enabled True when the phone uses assisted positioning.
 * @property host The server host name, or null for the carrier default.
 * @property port The server port, or null for the carrier default.
 * @property mode The positioning mode.
 * @since apiLevel 1
 */
public data class SuplConfig(
    public val enabled: Boolean,
    public val host: String?,
    public val port: Int?,
    public val mode: Mode,
) {
    init {
        require(port == null || port in PORTS) { "A port must be 1 to 65535: $port" }
    }

    /**
     * The assisted positioning mode.
     *
     * @since apiLevel 1
     */
    public enum class Mode {
        /** The phone calculates the position with assistance data from the server. */
        MS_BASED,

        /** The server calculates the position from measurements of the phone. */
        MS_ASSISTED,

        /** The phone can use both modes. */
        BOTH,
    }

    private companion object {
        val PORTS: IntRange = 1..65535
    }
}

/**
 * One control for network-assisted positioning.
 *
 * @since apiLevel 1
 */
public enum class LocationControl {
    /** The assisted positioning server (SUPL). */
    SUPL,

    /** The download of satellite orbit data (XTRA). */
    XTRA,

    /** Position requests from the network through the positioning protocol (LPP). */
    LPP,

    /** Drive-test reports (MDT) with location. */
    MDT,

    /** A legacy positioning setting from the device profile. */
    LEGACY_KNOB,
}
