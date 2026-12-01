package dev.nightjar.mast.dal.api.model

import nightjar.contract.v1.NetType

/**
 * A set of network types that a SIM is allowed to use.
 *
 * @property types The allowed network types. The value [NetType.NET_TYPE_UNSPECIFIED] is not
 *   allowed in the set.
 * @since apiLevel 1
 */
public data class NetTypeSet(public val types: Set<NetType>) {
    init {
        require(NetType.NET_TYPE_UNSPECIFIED !in types) { "A network type set cannot contain an unknown type" }
    }

    /** True when the set allows [type]. */
    public operator fun contains(type: NetType): Boolean = type in types

    /** A copy of this set without [type]. */
    public operator fun minus(type: NetType): NetTypeSet = NetTypeSet(types - type)

    /** A copy of this set with [type]. */
    public operator fun plus(type: NetType): NetTypeSet = NetTypeSet(types + type)
}

/**
 * Why the allowed network types change. Each reason is a separate layer, and the device applies
 * the intersection of all layers.
 *
 * @since apiLevel 1
 */
public enum class NetTypeReason {
    /** The user selected the network types. */
    USER,

    /** A power-saving rule limits the network types. */
    POWER,

    /** The carrier limits the network types. */
    CARRIER,

    /** The system switch that allows or blocks 2G. */
    ENABLE_2G,

    /** A device policy limits the network types. */
    USER_RESTRICTIONS,
}

/**
 * The state of the system notifications for network transparency.
 *
 * A null value means that the backend cannot tell the state.
 *
 * @property identifierDisclosure True when the system reports a network request for a permanent
 *   identifier.
 * @property securityAlgorithms True when the system reports a connection without encryption or
 *   integrity protection.
 * @since apiLevel 1
 */
public data class TransparencyState(public val identifierDisclosure: Boolean?, public val securityAlgorithms: Boolean?)

/**
 * The radio bands that a SIM is allowed to use, per network type.
 *
 * A null set means that the network type has no band limit. Band numbers follow the 3GPP band
 * numbers of each network type.
 *
 * @property gsmBands The allowed GSM bands, or null for no limit.
 * @property umtsBands The allowed UMTS bands, or null for no limit.
 * @property lteBands The allowed LTE bands, or null for no limit.
 * @property nrBands The allowed NR bands, or null for no limit.
 * @since apiLevel 1
 */
public data class BandPreference(
    public val gsmBands: Set<Int>? = null,
    public val umtsBands: Set<Int>? = null,
    public val lteBands: Set<Int>? = null,
    public val nrBands: Set<Int>? = null,
) {
    /** True when no network type has a band limit. */
    public val isUnrestricted: Boolean
        get() = gsmBands == null && umtsBands == null && lteBands == null && nrBands == null

    public companion object {
        /** No band limit for any network type. */
        public val UNRESTRICTED: BandPreference = BandPreference()
    }
}

/**
 * The power state of the cellular radio.
 *
 * @since apiLevel 1
 */
public enum class RadioPowerState {
    /** The radio is on. */
    ON,

    /** The radio is off, but airplane mode is off. */
    OFF,

    /** Airplane mode is on. */
    AIRPLANE_MODE,

    /** The radio is not available, for example during a modem restart. */
    UNAVAILABLE,

    /** The backend cannot tell the state. */
    UNKNOWN,
}
