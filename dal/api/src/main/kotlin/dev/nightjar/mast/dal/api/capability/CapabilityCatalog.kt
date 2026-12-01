package dev.nightjar.mast.dal.api.capability

import dev.nightjar.mast.dal.api.capability.InstallLevel.L1
import dev.nightjar.mast.dal.api.capability.InstallLevel.L2
import dev.nightjar.mast.dal.api.capability.InstallLevel.L3

/**
 * The one catalog of capability IDs. Features declare the capabilities they need, backends declare
 * the capabilities they offer, and the registry reports "not available on this phone" for the rest.
 *
 * This file is a frozen contract. Adding, removing or renaming an ID outside `oem.<vendor>.*` is a
 * contract change.
 *
 * @since apiLevel 1
 */
public object CapabilityCatalog {
    /**
     * Every catalog entry, grouped by kind, in a stable order.
     *
     * @since apiLevel 1
     */
    public val entries: List<CapabilityDescriptor> =
        CatalogRows.sys + CatalogRows.obs + CatalogRows.ctl + CatalogRows.oem + CatalogRows.data +
            CatalogRows.ctx + CatalogRows.future

    private val byId: Map<CapabilityId, CapabilityDescriptor> = entries.associateBy { it.id }

    /**
     * Every catalog ID.
     *
     * @since apiLevel 1
     */
    public val ids: Set<CapabilityId> = byId.keys

    /**
     * Returns the entry for [id], or null when the catalog does not list it.
     *
     * @since apiLevel 1
     */
    public operator fun get(id: CapabilityId): CapabilityDescriptor? = byId[id]

    /**
     * True when the catalog lists [id].
     *
     * @since apiLevel 1
     */
    public operator fun contains(id: CapabilityId): Boolean = id in byId

    /**
     * Every entry of [kind], in catalog order.
     *
     * @since apiLevel 1
     */
    public fun ofKind(kind: CapabilityKind): List<CapabilityDescriptor> = entries.filter { it.kind == kind }

    /**
     * The availability that the registry reports for [id] when it starts, before any backend
     * declares or probes it. A `future.*` capability is unavailable with reason
     * [CapabilityReasons.FUTURE_STANDARD], because no network standard supplies it yet. Any other
     * capability is unverified with reason [CapabilityReasons.NOT_PROBED] until a probe runs.
     *
     * @throws IllegalArgumentException when the catalog does not list [id].
     * @since apiLevel 1
     */
    public fun initialAvailability(id: CapabilityId): Availability {
        val entry = requireNotNull(byId[id]) { "Not in the capability catalog: $id" }
        return if (id.kind == CapabilityKind.FUTURE) {
            Availability(
                status = AvailabilityStatus.UNAVAILABLE,
                reasonKey = CapabilityReasons.FUTURE_STANDARD,
                requiredLevel = null,
                confidence = AvailabilityConfidence.INFERRED,
            )
        } else {
            Availability(
                status = AvailabilityStatus.UNVERIFIED,
                reasonKey = CapabilityReasons.NOT_PROBED,
                requiredLevel = entry.minInstallLevel,
                confidence = AvailabilityConfidence.INFERRED,
            )
        }
    }

    /**
     * The description key for [id]: `cap_desc_` followed by the ID with dots replaced by underscores.
     *
     * @since apiLevel 1
     */
    public fun descriptionKeyFor(id: CapabilityId): String = descriptionKey(id)
}

private fun descriptionKey(id: CapabilityId): String = "cap_desc_" + id.value.replace('.', '_')

/** The catalog rows. Each list holds one kind. */
private object CatalogRows {
    private val EVERY = Tier.entries.toSet()
    private val OTA = setOf(Tier.T2)

    /** Rows that only the bridge supplies, from the modem diagnostic port, the modem log or QMI. */
    private val BRIDGE = setOf(Tier.T1, Tier.T2, Tier.T3)

    /** Identity and security rows that the bridge decodes or the Android radio interface 3.0 events report. */
    private val DECODED = setOf(Tier.T1, Tier.T2, Tier.T3, Tier.T4)

    private val HAL3 = setOf(Tier.T4)

    private fun cap(
        id: String,
        level: InstallLevel,
        tiers: Set<Tier>,
        radioWrite: Boolean = false,
    ): CapabilityDescriptor {
        val capabilityId = CapabilityId(id)
        return CapabilityDescriptor(
            id = capabilityId,
            minInstallLevel = level,
            typicalTiers = tiers,
            radioWrite = radioWrite,
            descriptionKey = descriptionKey(capabilityId),
        )
    }

    /** A control that changes modem or network behaviour. */
    private fun radioControl(id: String, level: InstallLevel, tiers: Set<Tier>): CapabilityDescriptor =
        cap(id, level, tiers, radioWrite = true)

    val sys: List<CapabilityDescriptor> = listOf(
        cap("sys.root", L1, EVERY),
        cap("sys.boot_module", L2, EVERY),
        cap("sys.lsposed.phone", L3, EVERY),
        cap("sys.priv_app", L2, EVERY),
        cap("sys.location_permission", L1, EVERY),
        cap("sys.notifications", L1, EVERY),
        cap("sys.biometric", L1, EVERY),
    )

    val obs: List<CapabilityDescriptor> = listOf(
        cap("obs.cell.serving", L1, EVERY),
        cap("obs.cell.neighbours", L1, EVERY),
        cap("obs.cell.signal", L1, EVERY),
        cap("obs.cell.timing_advance", L1, EVERY),
        cap("obs.cell.bandwidth", L1, EVERY),
        cap("obs.net_type.current", L1, EVERY),
        cap("obs.reg.state", L1, EVERY),
        cap("obs.radio.power", L1, EVERY),
        // Screen state and data-session activity (DeviceActivityChanged events).
        cap("obs.device.activity", L1, EVERY),
        cap("obs.sib.content", L1, OTA),
        cap("obs.sib.change_rate", L1, BRIDGE),
        cap("obs.rrc.redirect", L1, BRIDGE),
        cap("obs.rrc.security_mode", L1, DECODED),
        cap("obs.rrc.ue_capability_enquiry", L1, BRIDGE),
        cap("obs.rrc.measurement_config", L1, BRIDGE),
        cap("obs.rrc.mdt_config", L1, BRIDGE),
        cap("obs.rrc.inactive", L1, BRIDGE),
        cap("obs.rrc.rlf", L1, BRIDGE),
        cap("obs.rrc.handover", L1, BRIDGE),
        cap("obs.nas.identity_request", L1, DECODED),
        cap("obs.nas.identity_type", L1, DECODED),
        cap("obs.nas.attach", L1, BRIDGE),
        cap("obs.nas.auth", L1, BRIDGE),
        cap("obs.nas.security_mode", L1, DECODED),
        cap("obs.nas.cipher_alg", L1, DECODED),
        cap("obs.gsm.cipher_state", L1, DECODED),
        cap("obs.nas.reject", L1, BRIDGE),
        cap("obs.nas.detach", L1, BRIDGE),
        cap("obs.nas.guti_realloc", L1, BRIDGE),
        cap("obs.nas.nssai", L1, BRIDGE),
        cap("obs.nas.ursp", L1, BRIDGE),
        cap("obs.nas.sor", L1, BRIDGE),
        cap("obs.slicing.fw", L1, EVERY),
        cap("obs.paging.identity", L1, EVERY),
        cap("obs.loc.nfw", L1, EVERY),
        cap("obs.loc.cp_request", L1, EVERY),
        cap("obs.loc.supl_ni", L1, EVERY),
        cap("obs.loc.position", L1, EVERY),
        cap("obs.sim.identity", L1, EVERY),
        cap("obs.sim.files", L1, EVERY),
        cap("obs.sim.suci_profile", L1, EVERY),
        cap("obs.esim.profiles", L1, EVERY),
        cap("obs.carrier.privileges", L1, EVERY),
        cap("obs.call.precise_state", L1, EVERY),
        cap("obs.ss.forwarding_query", L1, EVERY),
        cap("obs.ussd.network_initiated", L3, EVERY),
        cap("obs.ims.registration", L1, EVERY),
        cap("obs.ims.ike", L1, EVERY),
        cap("obs.ims.volte_state", L1, EVERY),
        cap("obs.modem.remoteproc", L1, EVERY),
        cap("obs.modem.devcoredump", L1, EVERY),
        cap("obs.modem.crash_ring", L1, BRIDGE),
        cap("obs.modem.build", L1, EVERY),
        cap("obs.process.crash", L1, EVERY),
        cap("obs.meta.rrc_nas", L1, BRIDGE),
        cap("obs.meta.umid", L1, BRIDGE),
        cap("obs.ota.plaintext", L1, OTA),
        cap("obs.hal3.identifier_disclosure", L1, HAL3),
        cap("obs.hal3.security_algorithms", L1, HAL3),
        cap("obs.time.nitz", L1, EVERY),
        cap("obs.netname", L1, EVERY),
        cap("obs.audit.modem_clients", L1, EVERY),
        cap("obs.audit.ril_callers", L3, EVERY),
        cap("obs.egress.nflog", L2, EVERY),
        cap("obs.carrier.mgmt", L1, EVERY),
        cap("obs.throughput", L1, EVERY),
        cap("obs.ntn.cell", L1, EVERY),
        cap("obs.pipeline.health", L1, EVERY),
        cap("obs.raw.diag", L1, BRIDGE),
        cap("obs.raw.qmdl_capture", L1, BRIDGE),
        cap("obs.efs.read", L1, BRIDGE),
        cap("obs.qmi.console", L1, BRIDGE),
        cap("obs.call.log", L1, EVERY),
        cap("obs.device.motion", L1, EVERY),
        cap("obs.fw.package_permissions", L1, EVERY),
        cap("obs.fw.wifi_ssid", L1, EVERY),
        cap("obs.net.dns", L2, EVERY),
        cap("obs.okl.type70", L3, EVERY),
        cap("obs.okl.type141", L3, EVERY),
        cap("obs.ringbuffer.recent_events", L1, EVERY),
        cap("obs.nas.service_request", L1, BRIDGE),
        cap("obs.rrc.ue_info_request", L1, BRIDGE),
    )

    val ctl: List<CapabilityDescriptor> = listOf(
        radioControl("ctl.net_type.disable_2g", L1, EVERY),
        radioControl("ctl.net_type.disable_3g", L1, EVERY),
        radioControl("ctl.net_type.allowed_types", L1, EVERY),
        radioControl("ctl.cipher.require", L1, EVERY),
        radioControl("ctl.transparency.enable", L1, HAL3),
        radioControl("ctl.n1.mode", L1, EVERY),
        radioControl("ctl.nv.write", L1, BRIDGE),
        radioControl("ctl.nv.delete", L1, BRIDGE),
        radioControl("ctl.nv.write_live", L1, BRIDGE),
        cap("ctl.backup.partitions", L1, BRIDGE),
        radioControl("ctl.modem.restart", L1, BRIDGE),
        radioControl("ctl.radio.power", L1, EVERY),
        radioControl("ctl.reg.reselect", L1, EVERY),
        radioControl("ctl.band.preference", L1, EVERY),
        radioControl("ctl.cell.avoid", L1, EVERY),
        cap("ctl.diag.mask", L1, BRIDGE),
        radioControl("ctl.gps_conf.overlay", L2, EVERY),
        radioControl("ctl.location.mdt", L1, EVERY),
        radioControl("ctl.location.lpp", L1, EVERY),
        radioControl("ctl.location.supl_legacy", L1, EVERY),
        cap("ctl.firewall.egress", L1, EVERY),
        radioControl("ctl.ss.forwarding_set", L1, EVERY),
        radioControl("ctl.ims.volte", L1, EVERY),
        radioControl("ctl.ims.vowifi", L1, EVERY),
        radioControl("ctl.esim.confirm", L3, EVERY),
        cap("ctl.package.disable", L1, EVERY),
        cap("ctl.settings.bugreport_upload", L1, EVERY),
        radioControl("ctl.pdc.select", L1, BRIDGE),
        radioControl("ctl.qmi.write", L1, BRIDGE),
    )

    val oem: List<CapabilityDescriptor> = listOf(
        cap("oem.fakebs.blocked_event", L3, EVERY),
        cap("oem.paging.frequent_no_dds", L3, EVERY),
        radioControl("oem.redirect.ignore_23g", L3, EVERY),
        radioControl("oem.pseudocell.mode", L3, EVERY),
        radioControl("oem.ril.filter_arfcn", L3, EVERY),
        radioControl("oem.ril.lock_gsm_arfcn", L3, EVERY),
        radioControl("oem.ril.lock_lte_cell", L3, EVERY),
        radioControl("oem.nv.mdt_disable", L1, EVERY),
        cap("oem.ui.fakebs_history", L3, EVERY),
    )

    val data: List<CapabilityDescriptor> = listOf(
        cap("data.qdb.matched", L1, BRIDGE),
        cap("data.f3_map", L1, BRIDGE),
        cap("data.country_profile", L1, EVERY),
        cap("data.map_tiles", L1, EVERY),
        cap("data.suci_schemes", L1, EVERY),
        cap("data.carrier_signers", L1, EVERY),
        cap("data.cell_history", L1, EVERY),
        cap("data.trusted_wifi", L1, EVERY),
    )

    val ctx: List<CapabilityDescriptor> = listOf(
        cap("ctx.two_g_learned", L1, EVERY),
        cap("ctx.enforcement.own_net_type_change", L1, EVERY),
        cap("ctx.journal", L1, EVERY),
        // Two SIMs are active at the same time. A detector that compares two SIMs needs it, so
        // the detector is unavailable on a phone with one active SIM.
        cap("ctx.sim.dual_active", L1, EVERY),
    )

    val future: List<CapabilityDescriptor> = listOf(
        cap("future.cell_authenticity", L1, EVERY),
        cap("future.disallowed_net_type_hint", L1, EVERY),
        cap("future.sensing_config", L1, EVERY),
        cap("future.ai_model", L1, EVERY),
        cap("future.ntn_cell", L1, EVERY),
        cap("future.sidelink_id", L1, EVERY),
    )
}
