package dev.nightjar.mast.core.api.model.detection

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A gate: a context check that can lower or hold back a verdict.
 *
 * Each gate serialises as its lower snake_case [id]. Analyzer descriptors and stored findings use
 * the same IDs.
 *
 * @since apiLevel 1
 */
@Serializable
public enum class GateId(public val id: String) {
    /** The phone is in the short window after it attaches to the network. */
    @SerialName("attach_window")
    ATTACH_WINDOW("attach_window"),

    /** The SIM is roaming on a foreign network. */
    @SerialName("roaming_foreign_plmn")
    ROAMING_FOREIGN_PLMN("roaming_foreign_plmn"),

    /** The phone learned that 2G is normal for this network at this place. */
    @SerialName("two_g_normal_here")
    TWO_G_NORMAL_HERE("two_g_normal_here"),

    /** The place is a known coverage hole. */
    @SerialName("coverage_hole")
    COVERAGE_HOLE("coverage_hole"),

    /** The second SIM saw the same thing on another network. */
    @SerialName("second_sim_witness")
    SECOND_SIM_WITNESS("second_sim_witness"),

    /** The phone arrived in a new country or region a short time ago. */
    @SerialName("arrival")
    ARRIVAL("arrival"),

    /** The phone is on an aircraft or a ship network. */
    @SerialName("inflight_maritime")
    INFLIGHT_MARITIME("inflight_maritime"),

    /** The SIM is on its home network. */
    @SerialName("home_network")
    HOME_NETWORK("home_network"),

    /** The phone did not come back from a long disconnection a short time ago. */
    @SerialName("not_recent_long_disconnect")
    NOT_RECENT_LONG_DISCONNECT("not_recent_long_disconnect"),

    /** The phone knows this area from its own history. */
    @SerialName("familiar_area")
    FAMILIAR_AREA("familiar_area"),
    ;

    public companion object {
        /** Returns the gate with this [id], or null when no gate has it. */
        public fun fromId(id: String): GateId? = entries.firstOrNull { it.id == id }
    }
}
