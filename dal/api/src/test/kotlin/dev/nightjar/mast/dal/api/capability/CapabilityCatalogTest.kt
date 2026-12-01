package dev.nightjar.mast.dal.api.capability

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.Properties
import kotlin.test.assertFailsWith

class CapabilityCatalogTest {

    private val strings: Properties = Properties().apply {
        val stream = checkNotNull(CapabilityCatalog::class.java.getResourceAsStream("/capability-strings.properties"))
        stream.reader(Charsets.UTF_8).use { load(it) }
    }

    @Test
    fun catalogHoldsExactlyTheExpectedIds() {
        val actual = CapabilityCatalog.entries.map { it.id.value }

        assertThat(actual).containsNoDuplicates()
        assertThat(actual).containsExactlyElementsIn(EXPECTED_IDS)
    }

    @Test
    fun withdrawnIdsAreAbsent() {
        WITHDRAWN_IDS.forEach { id ->
            assertThat(CapabilityCatalog.contains(CapabilityId(id))).isFalse()
        }
    }

    @Test
    fun everyEntryHasKindLevelTiersAndDescriptionKey() {
        CapabilityCatalog.entries.forEach { entry ->
            assertThat(entry.kind.prefix).isEqualTo(entry.id.value.substringBefore('.'))
            assertThat(entry.typicalTiers).isNotEmpty()
            assertThat(entry.descriptionKey).isEqualTo("cap_desc_" + entry.id.value.replace('.', '_'))
            assertThat(strings.getProperty(entry.descriptionKey)).isNotEmpty()
        }
    }

    @Test
    fun stringsFileHoldsNoUnusedDescriptionKeys() {
        val used = CapabilityCatalog.entries.map { it.descriptionKey }.toSet()
        val declared = strings.stringPropertyNames().filter { it.startsWith("cap_desc_") }

        assertThat(declared).containsExactlyElementsIn(used)
    }

    @Test
    fun stringsFileHoldsEveryReasonKey() {
        assertThat(CapabilityReasons.all).containsExactly(
            "cap_reason_needs_root",
            "cap_reason_needs_boot_module",
            "cap_reason_needs_lsposed",
            "cap_reason_t2_only",
            "cap_reason_qdb_mismatch",
            "cap_reason_not_probed",
            "cap_reason_future_standard",
            "cap_reason_unverified",
            "cap_reason_oem_absent",
            "cap_reason_bridge_api_mismatch",
        )
        CapabilityReasons.all.forEach { key -> assertThat(strings.getProperty(key)).isNotEmpty() }
    }

    @Test
    fun installLevelsMatchTheCatalogTable() {
        assertThat(levelOf("sys.root")).isEqualTo(InstallLevel.L1)
        assertThat(levelOf("sys.boot_module")).isEqualTo(InstallLevel.L2)
        assertThat(levelOf("sys.priv_app")).isEqualTo(InstallLevel.L2)
        assertThat(levelOf("sys.lsposed.phone")).isEqualTo(InstallLevel.L3)
        assertThat(levelOf("obs.egress.nflog")).isEqualTo(InstallLevel.L2)
        assertThat(levelOf("obs.audit.ril_callers")).isEqualTo(InstallLevel.L3)
        assertThat(levelOf("obs.net.dns")).isEqualTo(InstallLevel.L2)
        assertThat(levelOf("obs.okl.type70")).isEqualTo(InstallLevel.L3)
        assertThat(levelOf("obs.okl.type141")).isEqualTo(InstallLevel.L3)
        assertThat(levelOf("ctx.journal")).isEqualTo(InstallLevel.L1)
    }

    @Test
    fun onlyRadioChangingControlsAreRadioWrites() {
        val noRadio = setOf(
            "ctl.backup.partitions",
            "ctl.diag.mask",
            "ctl.firewall.egress",
            "ctl.package.disable",
            "ctl.settings.bugreport_upload",
        )
        CapabilityCatalog.ofKind(CapabilityKind.CTL).forEach { entry ->
            assertThat(entry.radioWrite).isEqualTo(entry.id.value !in noRadio)
        }
        listOf(CapabilityKind.SYS, CapabilityKind.OBS, CapabilityKind.DATA, CapabilityKind.CTX, CapabilityKind.FUTURE)
            .flatMap { CapabilityCatalog.ofKind(it) }
            .forEach { entry -> assertThat(entry.radioWrite).isFalse() }
    }

    @Test
    fun availabilityCarriesStatusReasonLevelAndConfidence() {
        assertThat(AvailabilityStatus.entries.map { it.name }).containsExactly(
            "AVAILABLE",
            "UNAVAILABLE",
            "NEEDS_INSTALL",
            "NEEDS_PERMISSION",
            "UNVERIFIED",
            "DEGRADED",
        ).inOrder()
        assertThat(AvailabilityConfidence.entries.map { it.name })
            .containsExactly("PROBED", "DECLARED", "INFERRED").inOrder()
        assertThat(InstallLevel.entries.map { it.name }).containsExactly("L1", "L2", "L3").inOrder()

        val availability = Availability(
            status = AvailabilityStatus.NEEDS_INSTALL,
            reasonKey = CapabilityReasons.forMissingLevel(InstallLevel.L3),
            requiredLevel = InstallLevel.L3,
            confidence = AvailabilityConfidence.DECLARED,
        )
        assertThat(availability.status).isEqualTo(AvailabilityStatus.NEEDS_INSTALL)
        assertThat(availability.reasonKey).isEqualTo("cap_reason_needs_lsposed")
        assertThat(availability.requiredLevel).isEqualTo(InstallLevel.L3)
        assertThat(availability.confidence).isEqualTo(AvailabilityConfidence.DECLARED)
        assertThat(availability.copy(requiredLevel = null).requiredLevel).isNull()
    }

    @Test
    fun futureIdsStartUnavailableWithTheFutureStandardReason() {
        val future = CapabilityCatalog.ofKind(CapabilityKind.FUTURE)

        assertThat(future.map { it.id.value }).containsExactly(
            "future.cell_authenticity",
            "future.disallowed_net_type_hint",
            "future.sensing_config",
            "future.ai_model",
            "future.ntn_cell",
            "future.sidelink_id",
        )
        future.forEach { entry ->
            val availability = CapabilityCatalog.initialAvailability(entry.id)
            assertThat(availability.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            assertThat(availability.reasonKey).isEqualTo(CapabilityReasons.FUTURE_STANDARD)
            assertThat(availability.requiredLevel).isNull()
        }
    }

    @Test
    fun otherIdsStartUnverifiedUntilProbed() {
        val availability = CapabilityCatalog.initialAvailability(CapabilityId("sys.lsposed.phone"))

        assertThat(availability.status).isEqualTo(AvailabilityStatus.UNVERIFIED)
        assertThat(availability.reasonKey).isEqualTo(CapabilityReasons.NOT_PROBED)
        assertThat(availability.requiredLevel).isEqualTo(InstallLevel.L3)
    }

    @Test
    fun unknownIdsHaveNoInitialAvailability() {
        assertFailsWith<IllegalArgumentException> {
            CapabilityCatalog.initialAvailability(CapabilityId("oem.oplus.not_listed"))
        }
    }

    @Test
    fun bridgeOnlyRowsNeedTheDiagnosticPortTiers() {
        val bridgeTiers = setOf(Tier.T1, Tier.T2, Tier.T3)
        listOf(
            "obs.raw.diag", "obs.raw.qmdl_capture", "obs.efs.read", "obs.qmi.console", "obs.modem.crash_ring",
            "obs.meta.rrc_nas", "obs.meta.umid", "ctl.nv.write", "ctl.nv.delete", "ctl.nv.write_live",
            "ctl.backup.partitions", "ctl.modem.restart", "ctl.diag.mask",
            "ctl.pdc.select", "ctl.qmi.write", "data.qdb.matched", "data.f3_map",
        ).forEach { id -> assertThat(tiersOf(id)).isEqualTo(bridgeTiers) }

        // The band preference is the framework call of the root helper, so it needs no bridge tier.
        assertThat(tiersOf("ctl.band.preference")).isEqualTo(tiersOf("ctl.cell.avoid"))

        listOf(
            "obs.sib.change_rate", "obs.rrc.redirect", "obs.rrc.ue_capability_enquiry",
            "obs.rrc.measurement_config", "obs.rrc.mdt_config", "obs.rrc.inactive", "obs.rrc.rlf",
            "obs.rrc.handover", "obs.nas.attach", "obs.nas.auth", "obs.nas.reject", "obs.nas.detach",
            "obs.nas.guti_realloc", "obs.nas.nssai", "obs.nas.ursp", "obs.nas.sor",
        ).forEach { id -> assertThat(tiersOf(id)).isEqualTo(bridgeTiers) }

        val radioInterfaceTiers = setOf(Tier.T1, Tier.T2, Tier.T3, Tier.T4)
        listOf(
            "obs.rrc.security_mode",
            "obs.nas.identity_request",
            "obs.nas.identity_type",
            "obs.nas.security_mode",
            "obs.nas.cipher_alg",
            "obs.gsm.cipher_state",
        ).forEach { id -> assertThat(tiersOf(id)).isEqualTo(radioInterfaceTiers) }

        assertThat(tiersOf("obs.sib.content")).containsExactly(Tier.T2)
        assertThat(tiersOf("obs.ota.plaintext")).containsExactly(Tier.T2)
        assertThat(tiersOf("obs.cell.serving")).isEqualTo(Tier.entries.toSet())
    }

    @Test
    fun idPatternRejectsMalformedIds() {
        listOf("", "obs", "obs.", "OBS.cell", "net.cell", "obs.cell-serving", "obs..cell").forEach { bad ->
            assertThat(CapabilityId.parseOrNull(bad)).isNull()
            assertFailsWith<IllegalArgumentException> { CapabilityId(bad) }
        }
        assertThat(CapabilityId("oem.oplus.new_event").kind).isEqualTo(CapabilityKind.OEM)
    }

    @Test
    fun requirementNeedsAllAndOneOfAny() {
        val root = CapabilityId("sys.root")
        val ota = CapabilityId("obs.ota.plaintext")
        val hal3 = CapabilityId("obs.hal3.identifier_disclosure")
        val requirement = CapabilityRequirement(all = setOf(root), any = setOf(ota, hal3))

        assertThat(requirement.ids).containsExactly(root, ota, hal3)
        assertThat(requirement.isSatisfiedBy(setOf(root, hal3))).isTrue()
        assertThat(requirement.isSatisfiedBy(setOf(root))).isFalse()
        assertThat(requirement.isSatisfiedBy(setOf(ota, hal3))).isFalse()
        assertThat(CapabilityRequirement(all = setOf(root)).isSatisfiedBy(setOf(root))).isTrue()
    }

    private fun tiersOf(id: String): Set<Tier>? = CapabilityCatalog[CapabilityId(id)]?.typicalTiers

    private fun levelOf(id: String): InstallLevel? = CapabilityCatalog[CapabilityId(id)]?.minInstallLevel

    private companion object {
        val WITHDRAWN_IDS = listOf(
            "obs.suite.sms",
            "obs.suite.emergency",
            "data.operator_2g_table",
            "data.cve_table",
            "data.tower_db",
            "obs.usb.config",
            "ctl.usb.functions",
        )

        val EXPECTED_IDS = listOf(
            "sys.root", "sys.boot_module", "sys.lsposed.phone", "sys.priv_app", "sys.location_permission",
            "sys.notifications", "sys.biometric",
            "obs.cell.serving", "obs.cell.neighbours", "obs.cell.signal", "obs.cell.timing_advance",
            "obs.cell.bandwidth", "obs.net_type.current", "obs.reg.state", "obs.radio.power", "obs.sib.content",
            "obs.sib.change_rate", "obs.rrc.redirect", "obs.rrc.security_mode", "obs.rrc.ue_capability_enquiry",
            "obs.rrc.measurement_config", "obs.rrc.mdt_config", "obs.rrc.inactive", "obs.rrc.rlf",
            "obs.rrc.handover", "obs.nas.identity_request", "obs.nas.identity_type", "obs.nas.attach",
            "obs.nas.auth", "obs.nas.security_mode", "obs.nas.cipher_alg", "obs.gsm.cipher_state",
            "obs.nas.reject", "obs.nas.detach", "obs.nas.guti_realloc", "obs.nas.nssai", "obs.nas.ursp",
            "obs.nas.sor", "obs.slicing.fw", "obs.paging.identity",
            "obs.loc.nfw", "obs.loc.cp_request", "obs.loc.supl_ni", "obs.loc.position",
            "obs.sim.identity", "obs.sim.files", "obs.sim.suci_profile",
            "obs.esim.profiles", "obs.carrier.privileges", "obs.call.precise_state",
            "obs.ss.forwarding_query", "obs.ussd.network_initiated",
            "obs.ims.registration", "obs.ims.ike", "obs.ims.volte_state", "obs.modem.remoteproc",
            "obs.modem.devcoredump", "obs.modem.crash_ring", "obs.modem.build", "obs.process.crash",
            "obs.meta.rrc_nas", "obs.meta.umid", "obs.ota.plaintext", "obs.hal3.identifier_disclosure",
            "obs.hal3.security_algorithms", "obs.time.nitz", "obs.netname", "obs.audit.modem_clients",
            "obs.audit.ril_callers", "obs.egress.nflog",
            "obs.carrier.mgmt", "obs.throughput", "obs.ntn.cell", "obs.pipeline.health",
            "obs.raw.diag", "obs.raw.qmdl_capture", "obs.efs.read", "obs.qmi.console",
            "obs.call.log", "obs.device.motion", "obs.fw.package_permissions",
            "obs.fw.wifi_ssid", "obs.net.dns", "obs.okl.type70", "obs.okl.type141",
            "obs.ringbuffer.recent_events", "obs.nas.service_request", "obs.rrc.ue_info_request",
            "ctl.net_type.disable_2g", "ctl.net_type.disable_3g", "ctl.net_type.allowed_types",
            "ctl.cipher.require", "ctl.transparency.enable", "ctl.n1.mode", "ctl.nv.write", "ctl.nv.delete",
            "ctl.nv.write_live", "ctl.backup.partitions", "ctl.modem.restart", "ctl.radio.power",
            "ctl.reg.reselect", "ctl.band.preference", "ctl.cell.avoid", "ctl.diag.mask",
            "ctl.gps_conf.overlay", "ctl.location.mdt", "ctl.location.lpp", "ctl.location.supl_legacy",
            "ctl.firewall.egress", "ctl.ss.forwarding_set",
            "ctl.ims.volte", "ctl.ims.vowifi",
            "ctl.esim.confirm", "ctl.package.disable", "ctl.settings.bugreport_upload",
            "ctl.pdc.select", "ctl.qmi.write",
            "oem.fakebs.blocked_event", "oem.paging.frequent_no_dds", "oem.redirect.ignore_23g",
            "oem.pseudocell.mode", "oem.ril.filter_arfcn", "oem.ril.lock_gsm_arfcn", "oem.ril.lock_lte_cell",
            "oem.nv.mdt_disable", "oem.ui.fakebs_history",
            "data.qdb.matched", "data.f3_map", "data.country_profile", "data.map_tiles", "data.suci_schemes",
            "data.carrier_signers", "data.cell_history", "data.trusted_wifi",
            "ctx.two_g_learned", "ctx.enforcement.own_net_type_change", "ctx.journal",
            "ctx.sim.dual_active", "obs.device.activity",
            "future.cell_authenticity", "future.disallowed_net_type_hint", "future.sensing_config",
            "future.ai_model", "future.ntn_cell", "future.sidelink_id",
        )
    }
}
