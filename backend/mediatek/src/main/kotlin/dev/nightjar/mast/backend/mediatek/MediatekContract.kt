package dev.nightjar.mast.backend.mediatek

import dev.nightjar.mast.dal.api.capability.CapabilityId

/**
 * The contract that a MediaTek backend must meet. This module is a stub: it advertises no
 * capability and emits no event. A contributor who implements MediaTek support starts here.
 *
 * ## What the bridge must supply (root bridge)
 *
 * - **Log transport:** the CCCI character devices that the MediaTek modem logger reads. The node
 *   names change between SoC generations, so the device profile names the node; the transport
 *   never guesses one. The bridge opens it as root with bounded reads and never opens a network
 *   socket for it.
 * - **Log codec:** ELT, the MediaTek modem trace format. The codec checks every length field
 *   against the bytes that remain, has golden-frame tests from scrubbed captures and a fuzz
 *   target, and gives one record per trace message to the decoders.
 * - **Command codec:** AT commands on the modem command channel, for state queries only. The codec
 *   sends only a closed list of read commands with a timeout on each, parses only their replies,
 *   and never passes caller text to the modem.
 *
 * ## Normalized events per source
 *
 * | Source | Content | Normalized events |
 * |---|---|---|
 * | ELT traces, LTE and NR | RRC and NAS over-the-air messages | `RrcEventObserved`, `RedirectObserved`, `SecurityModeObserved`, `PagingObserved`, `NasProcedureObserved`, `IdentityRequested`, `RejectReceived` |
 * | ELT traces, GSM and WCDMA | RR, RRC and MM/GMM messages | `SecurityModeObserved` (A5 and UMTS ciphering), `RedirectObserved`, `IdentityRequested`, `RejectReceived` |
 * | AT registration replies (`+CREG`, `+CEREG`, `+C5GREG`) | registration state and area | `RegistrationState`, `NetTypeChanged` |
 * | AT cell and signal replies | serving cell and signal | `CellObserved` |
 * | Other ELT traces | modem debug text | none with a schema: [MediatekVendorEvents.generic] only |
 *
 * A message whose content has no field in the contract yet goes out as a `GenericEvent` from
 * [MediatekVendorEvents.generic], never as a guessed typed event.
 *
 * ## Capabilities to advertise when implemented
 *
 * [FUTURE_CAPABILITIES] lists the catalog IDs that a working MediaTek backend would report. The
 * stub advertises none of them: its probe returns an empty map.
 */
public object MediatekContract {
    /** The family of character devices that carries the modem logs. */
    public const val TRANSPORT_FAMILY: String = "ccci"

    /** The name of the log codec that the bridge needs. */
    public const val LOG_CODEC: String = "elt"

    /** The name of the command codec that the bridge needs. */
    public const val COMMAND_CODEC: String = "at"

    /** The capability IDs that a working MediaTek backend would advertise. */
    public val FUTURE_CAPABILITIES: Set<CapabilityId> = setOf(
        "obs.cell.serving",
        "obs.cell.neighbours",
        "obs.cell.signal",
        "obs.net_type.current",
        "obs.reg.state",
        "obs.rrc.security_mode",
        "obs.rrc.redirect",
        "obs.rrc.ue_capability_enquiry",
        "obs.nas.security_mode",
        "obs.nas.identity_request",
        "obs.nas.reject",
        "obs.nas.attach",
        "obs.gsm.cipher_state",
        "obs.paging.identity",
        "obs.ota.plaintext",
    ).map(::CapabilityId).toSet()
}
