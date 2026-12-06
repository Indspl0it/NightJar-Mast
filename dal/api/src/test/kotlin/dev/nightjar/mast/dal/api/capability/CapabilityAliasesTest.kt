package dev.nightjar.mast.dal.api.capability

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.test.assertFailsWith

class CapabilityAliasesTest {

    private val serving = CapabilityId("obs.cell.serving")
    private val twoG = CapabilityId("ctx.two_g_learned")
    private val catalog = setOf(serving, twoG)

    private fun parse(aliases: String, withdrawn: String = ""): CapabilityAliases =
        CapabilityAliases.parse(aliases, withdrawn, catalog)

    private fun rejected(aliases: String, withdrawn: String = ""): String =
        assertFailsWith<IllegalArgumentException> { parse(aliases, withdrawn) }.message.orEmpty()

    // Bundled files

    @Test
    fun everyIndexedLabelIsACatalogEntryOrAnAliasOrWithdrawn() {
        val bundled = CapabilityAliases.load()

        val uncovered = INDEX_LABELS.filter { bundled.resolve(it) == null && !bundled.isWithdrawn(it) }

        assertThat(uncovered).isEmpty()
    }

    @Test
    fun bundledAliasesPointOnlyAtCatalogEntries() {
        val bundled = CapabilityAliases.load()

        bundled.aliases.forEach { (alias, target) ->
            assertThat(CapabilityCatalog.contains(target)).isTrue()
            val aliasAsId = CapabilityId.parseOrNull(alias)
            assertThat(aliasAsId != null && CapabilityCatalog.contains(aliasAsId)).isFalse()
        }
    }

    @Test
    fun bundledAliasesFoldTheKnownSynonyms() {
        val bundled = CapabilityAliases.load()
        val build = CapabilityId("obs.modem.build")
        val learned = CapabilityId("ctx.two_g_learned")

        assertThat(bundled.resolve("modem.build_id")).isEqualTo(build)
        assertThat(bundled.resolve("info.modem.build_id")).isEqualTo(build)
        assertThat(bundled.resolve("data.operator_2g")).isEqualTo(learned)
        assertThat(bundled.resolve("data.operator.two_g_table")).isEqualTo(learned)
        assertThat(bundled.resolve("data.operator_2g_table")).isEqualTo(learned)
        assertThat(bundled.resolve("bridge.running")).isEqualTo(CapabilityId("sys.root"))
    }

    @Test
    fun newCatalogEntryAndItsSynonymDoNotClash() {
        val bundled = CapabilityAliases.load()
        val history = CapabilityId("data.cell_history")

        assertThat(bundled.aliases).doesNotContainKey("data.cell_history")
        assertThat(bundled.resolve("data.cell_history")).isEqualTo(history)
        assertThat(bundled.resolve("obs.cell.history")).isEqualTo(history)
    }

    @Test
    fun bundledWithdrawnLabelsDoNotResolve() {
        val bundled = CapabilityAliases.load()
        val labels = listOf(
            "baseline.paging_rate",
            "data.celldb.offline",
            "data.cve_table",
            "future.cell_authenticity",
            "obs.cell.authenticity_verdict",
            "obs.paging.count",
            "obs.paging.followup",
            "obs.provider.access",
            "obs.pkg.providers",
            "oem.hook.provider_queries",
            "suite.sms.events",
            "obs.suite.sms_pp",
            "obs.suite.sms_silent",
            "obs.usb.config",
            "obs.usb.data_role",
            "ctl.usb.functions",
            "usb.configfs",
        )

        labels.forEach { label ->
            assertThat(bundled.isWithdrawn(label)).isTrue()
            assertThat(bundled.resolve(label)).isNull()
        }
    }

    // Resolution

    @Test
    fun catalogIdResolvesToItself() {
        assertThat(parse("").resolve("obs.cell.serving")).isEqualTo(serving)
    }

    @Test
    fun aliasResolvesToItsTarget() {
        assertThat(parse("obs.fw.cell = obs.cell.serving").resolve("obs.fw.cell")).isEqualTo(serving)
    }

    @Test
    fun unknownLabelResolvesToNull() {
        assertThat(parse("obs.fw.cell = obs.cell.serving").resolve("obs.fw.other")).isNull()
        assertThat(parse("").resolve("")).isNull()
    }

    @Test
    fun matchingIsCaseSensitive() {
        val aliases = parse("obs.fw.cell = obs.cell.serving")

        assertThat(aliases.resolve("OBS.CELL.SERVING")).isNull()
        assertThat(aliases.resolve("Obs.Fw.Cell")).isNull()
    }

    @Test
    fun withdrawnLabelIsReportedAndDoesNotResolve() {
        val aliases = parse("", "data.cve_table = Dropped.")

        assertThat(aliases.isWithdrawn("data.cve_table")).isTrue()
        assertThat(aliases.withdrawn["data.cve_table"]).isEqualTo("Dropped.")
        assertThat(aliases.resolve("data.cve_table")).isNull()
        assertThat(aliases.isWithdrawn("obs.cell.serving")).isFalse()
    }

    // Accepted syntax

    @Test
    fun emptyFilesGiveEmptyLists() {
        val aliases = parse("", "")

        assertThat(aliases.aliases).isEmpty()
        assertThat(aliases.withdrawn).isEmpty()
    }

    @Test
    fun commentsBlankLinesWindowsLineEndsAndByteOrderMarkAreAccepted() {
        val text = "\uFEFF# header\r\n\r\n  a.one = obs.cell.serving  \r\n# note\r\nb.two=ctx.two_g_learned\r\n"

        val aliases = parse(text)

        assertThat(aliases.aliases).containsExactly("a.one", serving, "b.two", twoG)
    }

    @Test
    fun withdrawnReasonKeepsEqualsSigns() {
        assertThat(parse("", "x.y = a = b").withdrawn["x.y"]).isEqualTo("a = b")
    }

    // Rejected data, one test per edge case

    @Test
    fun aliasChainIsRejected() {
        assertThat(rejected("a.one = b.two\nb.two = obs.cell.serving")).contains("points to the alias")
    }

    @Test
    fun aliasCycleIsRejected() {
        assertThat(rejected("a.one = b.two\nb.two = a.one")).contains("points to the alias")
    }

    @Test
    fun aliasToItselfIsRejected() {
        assertThat(rejected("a.one = a.one")).contains("points to the alias")
    }

    @Test
    fun aliasToUnknownIdIsRejected() {
        assertThat(rejected("a.one = obs.cell.unknown")).contains("not in the capability catalog")
    }

    @Test
    fun aliasToLabelOutsideTheIdPatternIsRejected() {
        assertThat(rejected("a.one = modem.build_id")).contains("not in the capability catalog")
    }

    @Test
    fun duplicateAliasIsRejected() {
        assertThat(rejected("a.one = obs.cell.serving\na.one = ctx.two_g_learned")).contains("duplicate label")
    }

    @Test
    fun duplicateAliasWithTheSameTargetIsRejected() {
        assertThat(rejected("a.one = obs.cell.serving\na.one = obs.cell.serving")).contains("duplicate label")
    }

    @Test
    fun aliasThatShadowsACatalogIdIsRejected() {
        assertThat(rejected("obs.cell.serving = ctx.two_g_learned")).contains("must not shadow")
    }

    @Test
    fun upperCaseAliasIsRejected() {
        assertThat(rejected("A.one = obs.cell.serving")).contains("not lower case")
    }

    @Test
    fun upperCaseTargetIsRejected() {
        assertThat(rejected("a.one = OBS.CELL.SERVING")).contains("not lower case")
    }

    @Test
    fun malformedLabelsAreRejected() {
        listOf("a..one", ".a", "a.", "a one", "a-one", "a:one", "a\\u0041").forEach { label ->
            assertThat(rejected("$label = obs.cell.serving")).contains("may contain only")
        }
    }

    @Test
    fun emptyLabelOrTargetIsRejected() {
        assertThat(rejected(" = obs.cell.serving")).contains("empty label")
        assertThat(rejected("a.one = ")).contains("empty target")
    }

    @Test
    fun lineWithoutSeparatorIsRejected() {
        assertThat(rejected("a.one obs.cell.serving")).contains("expected <label> = <value>")
    }

    @Test
    fun outOfOrderLinesAreRejected() {
        assertThat(rejected("b.two = obs.cell.serving\na.one = obs.cell.serving")).contains("alphabetical order")
    }

    @Test
    fun withdrawnLabelThatIsAnAliasIsRejected() {
        assertThat(rejected("a.one = obs.cell.serving", "a.one = Dropped.")).contains("is also an alias")
    }

    @Test
    fun withdrawnLabelThatIsACatalogIdIsRejected() {
        assertThat(rejected("", "obs.cell.serving = Dropped.")).contains("is a catalog ID")
    }

    @Test
    fun withdrawnLabelWithoutReasonIsRejected() {
        assertThat(rejected("", "x.y =")).contains("has no reason")
    }

    @Test
    fun duplicateWithdrawnLabelIsRejected() {
        assertThat(rejected("", "x.y = One.\nx.y = Two.")).contains("duplicate label")
    }

    @Test
    fun errorNamesTheFileAndTheLine() {
        assertThat(rejected("# header\n\na.one = obs.cell.unknown"))
            .startsWith("${CapabilityAliases.ALIASES_RESOURCE} line 3:")
        assertThat(rejected("", "\nX.y = Dropped."))
            .startsWith("${CapabilityAliases.WITHDRAWN_RESOURCE} line 2:")
    }

    private companion object {
        /** Every label in the capability label index. */
        val INDEX_LABELS = listOf(
            "baseline.identity_ratio", "baseline.meta_rate", "baseline.paging_rate", "baseline.reject_rate",
            "bridge.running", "cmd.fw.ss_interrogate", "ctl.cipher.require", "ctl.esim.confirm",
            "ctl.firewall", "ctl.gnss.conf", "ctl.ims.gate", "ctl.mmi.guard", "ctl.n1.disable", "ctl.n1mode",
            "ctl.nv.read", "ctl.nv.write", "ctl.qmi.request", "ctl.radio.power", "ctl.net_type.cmd_phone",
            "ctl.net_type.disable_2g", "ctl.stk.policy", "ctl.transparency", "ctl.wappush.guard",
            "ctx.enforcement.own_net_type_change", "ctx.journal", "ctx.two_g_learned",
            "data.carrier_signers", "data.cell_history", "data.celldb.offline", "data.cve_table",
            "data.mccmnc_table", "data.operator.two_g_table", "data.operator_2g", "data.trusted_wifi",
            "efs2.read", "efs2.write", "hook.cat_service", "hook.ims_call", "hook.loaded", "hook.lpa",
            "hook.mmi", "hook.wap_push", "ims.settings", "info.modem.build_id", "info.modem.crash_state",
            "modem.build_id", "module.installed", "module.iptables", "module.overlay", "module.privapp",
            "obs.as.security_mode", "obs.bridge.health", "obs.call.incoming", "obs.call.log",
            "obs.carrier.config", "obs.cell.authenticity_verdict",
            "obs.cell.history", "obs.cell.neighbour", "obs.cell.serving", "obs.cell.ta",
            "obs.cipher.null_marker", "obs.cipher.state_2g", "obs.data.throughput", "obs.device.motion",
            "obs.diag.log_mask_state", "obs.diag.raw", "obs.efs.read",
            "obs.euicc.profiles", "obs.f3", "obs.f3.cm.call_end", "obs.f3.decoded", "obs.f3.loc.cp_session",
            "obs.f3.loc.supl", "obs.f3.nas.mm_information", "obs.f3.rrc.conn_release",
            "obs.f3.rrc.dl_ota_event", "obs.f3.rrc.umid", "obs.fw.app_crash", "obs.fw.call_forwarding",
            "obs.fw.call_state", "obs.fw.cell", "obs.fw.cell_info",
            "obs.fw.cell_info.neighbours", "obs.fw.data_activity", "obs.fw.disconnect", "obs.fw.euicc",
            "obs.fw.ims_registration", "obs.fw.ims_ut", "obs.fw.network_type", "obs.fw.nitz",
            "obs.fw.operator_name", "obs.fw.package_permissions", "obs.fw.precise_call_state",
            "obs.fw.net_type", "obs.fw.service_state", "obs.fw.signal", "obs.fw.sim", "obs.fw.slicing",
            "obs.fw.sms_received", "obs.fw.stk", "obs.fw.subscription", "obs.fw.wap_push", "obs.fw.wifi_ssid",
            "obs.gsm.cipher", "obs.gsm.rrlp", "obs.hal.security_algorithm", "obs.hal3.identifier_disclosure",
            "obs.hal3.security_algorithm", "obs.hook.loaded", "obs.hook.mmi", "obs.hook.stk", "obs.hook.ussd",
            "obs.ims.call_state", "obs.ims.ike", "obs.ims.registration", "obs.loc.coarse", "obs.loc.gnss",
            "obs.loc.network", "obs.loc.nfw", "obs.meta", "obs.meta.0x9e", "obs.mmi", "obs.mmi.dialed",
            "obs.modem.build", "obs.modem.clients", "obs.modem.coredump", "obs.modem.crash",
            "obs.modem.remoteproc", "obs.nas.any", "obs.nas.attach", "obs.nas.auth", "obs.nas.auth_failure",
            "obs.nas.auth_reject", "obs.nas.detach", "obs.nas.guti", "obs.nas.guti_realloc",
            "obs.nas.identity_request", "obs.nas.nssai", "obs.nas.registration", "obs.nas.reject",
            "obs.nas.security_mode", "obs.nas.service_request", "obs.nas.smc", "obs.nas.sor", "obs.net.dns",
            "obs.nfw", "obs.nfw.location", "obs.ntn.state",
            "obs.okl.type141", "obs.okl.type70", "obs.ota.plaintext", "obs.ota.plaintext.lte_rrc",
            "obs.ota.plaintext.lte_sib", "obs.paging.count", "obs.paging.record",
            "obs.qmi.nas", "obs.qmi.nas.cell_location", "obs.qmi.nas.reject", "obs.qmi.nas.serving_system",
            "obs.qmi.request", "obs.qmi.uim", "obs.qmi.uim.card_status", "obs.qmi.uim.files",
            "obs.qmi.uim.hplmn", "obs.qmi.uim.suci_calc_info", "obs.reg.state",
            "obs.ringbuffer.recent_events", "obs.rrc.beam_failure", "obs.rrc.cell_barred",
            "obs.rrc.conn_release_redirect", "obs.rrc.connection_setup", "obs.rrc.inactive", "obs.rrc.mdt",
            "obs.rrc.meas_config_location", "obs.rrc.paging", "obs.rrc.rach", "obs.rrc.rlf",
            "obs.rrc.security_state", "obs.rrc.si_acq", "obs.rrc.si_change", "obs.rrc.sib",
            "obs.rrc.ue_cap_enquiry", "obs.rrc.ue_info_request", "obs.sec.algorithms", "obs.sec.null_anomaly",
            "obs.signal.strength", "obs.sim.carrier_privileges", "obs.sim.change", "obs.sim.second",
            "obs.sim.suci_scheme", "obs.sms.wap_push", "obs.stk", "obs.stk.bip_channel", "obs.stk.command",
            "obs.stk.proactive", "obs.suite.sms_pp", "obs.suite.sms_silent", "obs.sys.modem_clients",
            "obs.uim.files", "obs.usb.config", "obs.usb.data_role", "oem.fakebs.blocked_event",
            "oem.hook.ril_callers", "oem.oplus.ignore_23g_redirect",
            "oem.oplus.pseudo_cell", "oem.oplus.ril.filter_arfcn", "oem.oplus.ril.lock_lte_cell",
            "oem.paging.frequent_event", "oem.ril.arfcn_filter", "oem.ril.pseudo_cell", "pm.disable",
            "qmi.dms.opmode", "qmi.nas.band_pref", "qmi.pdc", "radio.allowed_types", "radio.n1_mode",
            "radio.null_cipher_pref", "radio.transparency", "suite.sms.events", "telephony.call_forwarding",
            "usb.configfs",
        )
    }
}
