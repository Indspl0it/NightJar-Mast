package dev.nightjar.mast.dal.api.provider

import dev.nightjar.mast.dal.api.model.EfReadResult
import dev.nightjar.mast.dal.api.model.ElementaryFile
import dev.nightjar.mast.dal.api.model.EsimProfile
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.StateFlow
import nightjar.contract.v1.CarrierPrivilegeObserved
import nightjar.contract.v1.SuciProvisioning

/**
 * Reads the SIM cards, eSIM profiles and carrier privileges. It only reads.
 *
 * @since apiLevel 1
 */
public interface SimProvider : Plugin {
    /**
     * The state of each SIM slot. Identifiers are keyed hashes only. It serves the SIM identity
     * capability and the SIM change detection.
     */
    public val slots: StateFlow<List<SimInfo>>

    /** Reads one elementary file of the SIM in [sim]. It serves the SIM file capability. */
    public suspend fun readEf(sim: SimSlot, ef: ElementaryFile): EfReadResult

    /**
     * Reads the home network of the SIM in [sim], or null when it cannot be read. It serves the
     * roaming and home network checks. The value never leaves the device.
     */
    public suspend fun homePlmn(sim: SimSlot): Plmn?

    /**
     * Reads how the SIM in [sim] conceals the subscriber identity, or null when it cannot be read.
     * It serves the concealed identity capability.
     */
    public suspend fun suciProvisioning(sim: SimSlot): SuciProvisioning?

    /** Lists the eSIM profiles. It serves the eSIM profile capability. */
    public suspend fun esimProfiles(): List<EsimProfile>

    /**
     * Lists the apps that have carrier privileges for the SIM in [sim]. It serves the carrier
     * privilege capability.
     */
    public suspend fun carrierPrivilegedPackages(sim: SimSlot): List<CarrierPrivilegeObserved>
}
