package dev.nightjar.mast.backend.samsung

import dev.nightjar.mast.dal.api.capability.CapabilityId

/**
 * The contract that a Samsung Shannon backend must meet. This module is a stub: it advertises no
 * capability and emits no event. A contributor who implements Shannon support starts here.
 *
 * ## What the bridge must supply (root bridge)
 *
 * - **Transport:** the modem DIAG character device. The device profile names the node, and the
 *   transport never guesses one. The bridge opens it as root,
 *   reads and writes raw frames, and never opens a network socket for it. A new transport crate
 *   follows the same rules as the Qualcomm transports: bounded reads, a timeout on every request,
 *   and restore of every log setting on exit and after a modem restart.
 * - **Protocol codec:** SDM, the Samsung DIAG framing that the open-source SCAT tool decodes. The
 *   codec checks every length field against the bytes that remain, has golden-frame tests from
 *   scrubbed captures and a fuzz target, and gives one frame per SDM packet to the decoders.
 * - **Log enable:** SDM has its own commands to turn log groups on and off. The backend turns on
 *   only the groups below, and turns them off again on stop.
 *
 * ## Normalized events per SDM log group (SCAT names)
 *
 * | SDM log group | Content | Normalized events |
 * |---|---|---|
 * | Common data | basic cell info, signalling info | `CellObserved`, `NetTypeChanged`, `RegistrationState` |
 * | LTE data | RRC and NAS over-the-air messages | `RrcEventObserved`, `RedirectObserved`, `SecurityModeObserved`, `PagingObserved`, `NasProcedureObserved`, `IdentityRequested`, `RejectReceived` |
 * | NR data (newer modems) | NR RRC and 5GS NAS messages | the LTE set, with the NR network types |
 * | EDGE data | GSM RR and MM messages | `SecurityModeObserved` (A5 cipher mode), `CellObserved`, `RedirectObserved`, `IdentityRequested`, `RejectReceived` |
 * | HSPA data | WCDMA RRC and MM/GMM messages | `SecurityModeObserved`, `RedirectObserved`, `IdentityRequested`, `RejectReceived` |
 * | Trace data | modem debug text | none with a schema: [SamsungVendorEvents.generic] only |
 * | IP data | user data packets | never decoded and never kept |
 *
 * A message whose content has no field in the contract yet goes out as a `GenericEvent` from
 * [SamsungVendorEvents.generic], never as a guessed typed event. The bus passes generic events
 * through to storage.
 *
 * ## Capabilities to advertise when implemented
 *
 * [FUTURE_CAPABILITIES] lists the catalog IDs that a working Shannon backend would report from
 * its probe. The stub advertises none of them: its probe returns an empty map, so the registry
 * keeps the availability that the other backends report.
 */
public object ShannonContract {
    /** The name of the protocol codec that the bridge needs. */
    public const val CODEC: String = "sdm"

    /** The capability IDs that a working Shannon backend would advertise. */
    public val FUTURE_CAPABILITIES: Set<CapabilityId> = setOf(
        "obs.cell.serving",
        "obs.cell.neighbours",
        "obs.cell.signal",
        "obs.net_type.current",
        "obs.reg.state",
        "obs.rrc.security_mode",
        "obs.rrc.redirect",
        "obs.rrc.ue_capability_enquiry",
        "obs.rrc.measurement_config",
        "obs.nas.security_mode",
        "obs.nas.identity_request",
        "obs.nas.reject",
        "obs.nas.attach",
        "obs.nas.auth",
        "obs.gsm.cipher_state",
        "obs.paging.identity",
        "obs.ota.plaintext",
    ).map(::CapabilityId).toSet()
}
