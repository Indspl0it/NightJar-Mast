package dev.nightjar.mast.dal.registry.probe.checks

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.fakes.FakeFault
import dev.nightjar.mast.dal.api.fakes.FakeNvStore
import dev.nightjar.mast.dal.api.model.ChannelState
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.model.QdbStatus
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.provider.ModemCommand
import dev.nightjar.mast.dal.registry.chipset.ChipsetTestData
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.ModemBuildInfo
import org.junit.Test

/**
 * Each probe check records a result with evidence: supported when the fake confirms it, not
 * supported when the fake denies it, and unknown when the fake cannot tell, fails or hangs.
 */
class CapabilityProbeChecksTest {

    private val rig = ProbeRig()
    private val profile = ProbeFixtures.profile()

    private suspend fun run(): ProbeReport = rig.probe().run(profile)

    @Test
    fun allChecksSupportedWhenEverySourceConfirms() = runTest {
        rig.sources.frames = flowOf(ProbeFixtures.PLAIN_LTE_RRC)
        val report = run()
        for (check in ProbeCheck.entries) {
            assertThat(report.status(check)).isEqualTo(CheckStatus.SUPPORTED)
            assertThat(report.result(check).evidence).isNotEmpty()
        }
        assertThat(report.checks.map { it.check }).isEqualTo(ProbeCheck.entries)
        assertThat(report.facts.extBuildId).isEqualTo(ProbeFixtures.BUILD_ID)
        assertThat(report.facts.socManufacturer).isEqualTo("QTI")
        assertThat(report.facts.boardPlatform).isEqualTo("testplatform")
        assertThat(report.facts.qrtrFound).containsExactly(21L, 36L, 100L, 4097L).inOrder()
        assertThat(report.facts.qrtrMissing).isEmpty()
        assertThat(report.facts.qdbStatus).isEqualTo(QdbStatus.MATCHED)
        assertThat(report.facts.radioInterfaceVersion).isEqualTo("3.0")
        assertThat(report.facts.simSlots).isEqualTo(2)
        assertThat(report.facts.simPresent).isEqualTo(1)
        assertThat(report.facts.profileId).isEqualTo("test-maker-tm1")
        assertThat(report.limits).containsExactlyElementsIn(ProbeLimit.ALWAYS)
    }

    @Test
    fun rootRefusedIsNotSupportedAndNoAnswerIsUnknown() = runTest {
        rig.sources.root = false
        assertThat(run().status(ProbeCheck.ROOT)).isEqualTo(CheckStatus.NOT_SUPPORTED)
        rig.sources.root = null
        val report = run()
        assertThat(report.status(ProbeCheck.ROOT)).isEqualTo(CheckStatus.UNKNOWN)
        assertThat(report.limits).containsAtLeast(ProbeLimit.NO_ROOT, ProbeLimit.UNVERIFIED_CHECKS)
    }

    @Test
    fun chipsetFromSystemProperties() = runTest {
        rig.sources.properties[CapabilityProbe.PROP_SOC_MANUFACTURER] = "OtherMaker"
        assertThat(run().status(ProbeCheck.CHIPSET)).isEqualTo(CheckStatus.NOT_SUPPORTED)

        rig.sources.properties[CapabilityProbe.PROP_SOC_MANUFACTURER] = "qualcomm"
        assertThat(run().status(ProbeCheck.CHIPSET)).isEqualTo(CheckStatus.SUPPORTED)

        rig.sources.properties[CapabilityProbe.PROP_SOC_MANUFACTURER] = null
        val report = run()
        assertThat(report.status(ProbeCheck.CHIPSET)).isEqualTo(CheckStatus.UNKNOWN)
        assertThat(report.result(ProbeCheck.CHIPSET).evidence).contains("ro.soc.manufacturer=unset")
        assertThat(report.facts.boardPlatform).isEqualTo("testplatform")
    }

    @Test
    fun blankChipsetPropertyIsUnknown() = runTest {
        rig.sources.properties[CapabilityProbe.PROP_SOC_MANUFACTURER] = "   "
        assertThat(run().status(ProbeCheck.CHIPSET)).isEqualTo(CheckStatus.UNKNOWN)
    }

    @Test
    fun qrtrMapChecksCoreAndProfileServices() = runTest {
        rig.sources.qrtr = setOf(4097L, 21L, 36L)
        val partial = run()
        assertThat(partial.status(ProbeCheck.QRTR_SERVICES)).isEqualTo(CheckStatus.PARTIAL)
        assertThat(partial.facts.qrtrMissing).containsExactly(100L)

        rig.sources.qrtr = emptySet()
        assertThat(run().status(ProbeCheck.QRTR_SERVICES)).isEqualTo(CheckStatus.NOT_SUPPORTED)

        rig.sources.qrtr = null
        assertThat(run().status(ProbeCheck.QRTR_SERVICES)).isEqualTo(CheckStatus.UNKNOWN)
    }

    @Test
    fun qrtrWithoutProfileChecksCoreServicesOnly() = runTest {
        rig.sources.qrtr = setOf(4097L, 21L, 36L)
        val report = rig.probe().run(null)
        assertThat(report.status(ProbeCheck.QRTR_SERVICES)).isEqualTo(CheckStatus.SUPPORTED)
        assertThat(report.facts.profileId).isNull()
    }

    @Test
    fun diagNeedsAnAnsweredVersionRequest() = runTest {
        rig.channel.respond(ModemCommand.Verno, CommandOutcome.Unsupported)
        assertThat(run().status(ProbeCheck.DIAG)).isEqualTo(CheckStatus.NOT_SUPPORTED)

        rig.channel.respond(ModemCommand.Verno, CommandOutcome.Success(ByteArray(0)))
        assertThat(run().status(ProbeCheck.DIAG)).isEqualTo(CheckStatus.UNKNOWN)

        rig.channel.respond(ModemCommand.Verno, CommandOutcome.Failed("no reply"))
        assertThat(run().status(ProbeCheck.DIAG)).isEqualTo(CheckStatus.UNKNOWN)

        rig.channel.respond(ModemCommand.Verno, CommandOutcome.Success("V".toByteArray()))
        rig.channel.setState(ChannelState.DISCONNECTED)
        val report = run()
        assertThat(report.status(ProbeCheck.DIAG)).isEqualTo(CheckStatus.UNKNOWN)
        assertThat(report.result(ProbeCheck.DIAG).evidence).contains("refused")
    }

    @Test
    fun withoutDiagTheOtaLogCheckIsUnknownAndSendsNoMaskCommand() = runTest {
        rig.channel.respond(ModemCommand.Verno, CommandOutcome.Unsupported)
        val report = run()
        assertThat(report.status(ProbeCheck.OTA_LOG_MODE)).isEqualTo(CheckStatus.UNKNOWN)
        assertThat(report.facts.otaLogMode).isEqualTo(OtaLogMode.UNKNOWN)
        assertThat(report.facts.otaLogMode.effective).isEqualTo(OtaLogMode.ENCRYPTED)
        assertThat(rig.channel.commands()).containsExactly(ModemCommand.Verno)
    }

    @Test
    fun extBuildIdEmptyOrFailingIsUnknown() = runTest {
        rig.modemInfo.build = ModemBuildInfo(ext_build_id = "", baseband_version = "TEST-1.0")
        val empty = run()
        assertThat(empty.status(ProbeCheck.EXT_BUILD_ID)).isEqualTo(CheckStatus.UNKNOWN)
        assertThat(empty.facts.extBuildId).isNull()

        rig.modemInfo.build = ModemBuildInfo(ext_build_id = ProbeFixtures.BUILD_ID, baseband_version = "TEST-1.0")
        rig.modemInfo.faults.failNext("buildInfo", FakeFault.Failed())
        assertThat(run().status(ProbeCheck.EXT_BUILD_ID)).isEqualTo(CheckStatus.UNKNOWN)
    }

    @Test
    fun qdbStatusMapsToCheckStatus() = runTest {
        val expected = mapOf(
            QdbStatus.MATCHED to CheckStatus.SUPPORTED,
            QdbStatus.EXTRACTABLE to CheckStatus.PARTIAL,
            QdbStatus.MISMATCHED to CheckStatus.NOT_SUPPORTED,
            QdbStatus.MISSING to CheckStatus.NOT_SUPPORTED,
        )
        for ((qdb, status) in expected) {
            rig.modemInfo.qdb = qdb
            val report = run()
            assertThat(report.status(ProbeCheck.QDB)).isEqualTo(status)
            assertThat(report.facts.qdbStatus).isEqualTo(qdb)
        }
        rig.modemInfo.faults.failNext("qdbStatus", FakeFault.Unavailable)
        assertThat(run().status(ProbeCheck.QDB)).isEqualTo(CheckStatus.UNKNOWN)
    }

    @Test
    fun radioInterfaceRecordsEachApiResult() = runTest {
        rig.sources.radio = RadioInterfaceInfo("2.1", mapOf("a" to ApiResult.WORKS, "b" to ApiResult.NOT_SUPPORTED))
        val partial = run()
        assertThat(partial.status(ProbeCheck.RADIO_INTERFACE)).isEqualTo(CheckStatus.PARTIAL)
        assertThat(partial.facts.radioApis).containsExactly("a", ApiResult.WORKS, "b", ApiResult.NOT_SUPPORTED)

        rig.sources.radio = RadioInterfaceInfo("2.1", mapOf("a" to ApiResult.NOT_SUPPORTED))
        assertThat(run().status(ProbeCheck.RADIO_INTERFACE)).isEqualTo(CheckStatus.NOT_SUPPORTED)

        rig.sources.radio = RadioInterfaceInfo("2.1", mapOf("a" to ApiResult.FAILED))
        assertThat(run().status(ProbeCheck.RADIO_INTERFACE)).isEqualTo(CheckStatus.UNKNOWN)

        rig.sources.radio = RadioInterfaceInfo("2.1", emptyMap())
        assertThat(run().status(ProbeCheck.RADIO_INTERFACE)).isEqualTo(CheckStatus.UNKNOWN)

        rig.sources.radio = null
        assertThat(run().status(ProbeCheck.RADIO_INTERFACE)).isEqualTo(CheckStatus.UNKNOWN)
    }

    @Test
    fun radioInterfaceDropsBadNamesAndBoundsTheList() = runTest {
        val many = (1..50).associate { "api$it" to ApiResult.WORKS } + ("bad name!" to ApiResult.WORKS)
        rig.sources.radio = RadioInterfaceInfo("2.1", many)
        val report = run()
        assertThat(report.facts.radioApis.size).isEqualTo(ProbeFacts.MAX_RADIO_APIS)
        assertThat(report.facts.radioApis).doesNotContainKey("bad name!")
        assertThat(report.result(ProbeCheck.RADIO_INTERFACE).evidence).contains("dropped")
    }

    @Test
    fun oemExtensionNeedsHookAndKeyLogHandler() = runTest {
        rig.sources.keyLogHandler = false
        assertThat(run().status(ProbeCheck.OEM_EXTENSION)).isEqualTo(CheckStatus.PARTIAL)

        rig.sources.keyLogHandler = null
        assertThat(run().status(ProbeCheck.OEM_EXTENSION)).isEqualTo(CheckStatus.PARTIAL)

        rig.sources.hookLoaded = false
        val absent = run()
        assertThat(absent.status(ProbeCheck.OEM_EXTENSION)).isEqualTo(CheckStatus.NOT_SUPPORTED)
        assertThat(absent.limits).contains(ProbeLimit.NO_OEM_EXTENSION)

        rig.sources.hookLoaded = null
        assertThat(run().status(ProbeCheck.OEM_EXTENSION)).isEqualTo(CheckStatus.UNKNOWN)
    }

    @Test
    fun efsReadStatsAProfilePathAndNeverReadsContent() = runTest {
        val report = run()
        assertThat(report.status(ProbeCheck.EFS_READ)).isEqualTo(CheckStatus.SUPPORTED)
        assertThat(rig.nvStore.callLog.methods()).containsNoneOf("read", "write", "delete")
        assertThat(rig.nvStore.callLog.callsTo("stat")).isNotEmpty()
        // The evidence holds counts only, never a modem path.
        assertThat(report.result(ProbeCheck.EFS_READ).evidence).doesNotContain("/nv/")
    }

    @Test
    fun efsReadWithAbsentFilesOrNoProfileIsUnknown() = runTest {
        val absent = rig.probe().run(ProbeFixtures.profile(nvPaths = listOf("/nv/item_files/test/missing")))
        assertThat(absent.status(ProbeCheck.EFS_READ)).isEqualTo(CheckStatus.UNKNOWN)

        val noProfile = rig.probe().run(null)
        assertThat(noProfile.status(ProbeCheck.EFS_READ)).isEqualTo(CheckStatus.UNKNOWN)

        rig.nvStore.faults.failAlways("stat", FakeFault.Failed())
        val failing = run()
        assertThat(failing.status(ProbeCheck.EFS_READ)).isEqualTo(CheckStatus.UNKNOWN)
        assertThat(failing.limits).contains(ProbeLimit.NO_MODEM_FILES)
    }

    @Test
    fun efsReadTriesAtMostTheConfiguredNumberOfPaths() = runTest {
        val paths = (1..10).map { "/nv/item_files/test/missing_$it" }
        rig.probe().run(ProbeFixtures.profile(nvPaths = paths))
        assertThat(rig.nvStore.callLog.callsTo("stat").size).isEqualTo(ProbeTiming().maxEfsStatPaths)
    }

    @Test
    fun efsWriteReadinessSendsNoWrite() = runTest {
        val ready = run()
        assertThat(ready.status(ProbeCheck.EFS_WRITE_READY)).isEqualTo(CheckStatus.SUPPORTED)
        assertThat(rig.nvStore.callLog.methods()).containsNoneOf("write", "delete")
        assertThat(rig.nvStore.contentOf(ProbeFixtures.NV_PATH_A)?.toList()).isEqualTo(listOf(1.toByte()))
    }

    @Test
    fun efsWriteReadinessNeedsWriterProfileAndWritableEntry() = runTest {
        rig.sources.writerReachable = false
        assertThat(run().status(ProbeCheck.EFS_WRITE_READY)).isEqualTo(CheckStatus.NOT_SUPPORTED)

        rig.sources.writerReachable = null
        assertThat(run().status(ProbeCheck.EFS_WRITE_READY)).isEqualTo(CheckStatus.UNKNOWN)

        rig.sources.writerReachable = true
        assertThat(rig.probe().run(null).status(ProbeCheck.EFS_WRITE_READY)).isEqualTo(CheckStatus.NOT_SUPPORTED)

        val other = ProbeRig()
        val noWritableEntry = CapabilityProbe(
            other.sources, other.channel, other.modemInfo, FakeNvStore(), other.sims, ChipsetTestData.bundled(),
        )
        val report = noWritableEntry.run(profile)
        assertThat(report.status(ProbeCheck.EFS_WRITE_READY)).isEqualTo(CheckStatus.NOT_SUPPORTED)
        assertThat(report.limits).contains(ProbeLimit.NO_PROTECTIVE_WRITES)
    }

    @Test
    fun simCountCountsSlotsAndPresentSims() = runTest {
        rig.sims.setSlots(listOf(SimInfo(SimSlot(0), present = false, iccidHash = null, imsiHash = null, esim = false)))
        val none = run()
        assertThat(none.status(ProbeCheck.SIM_COUNT)).isEqualTo(CheckStatus.SUPPORTED)
        assertThat(none.facts.simSlots).isEqualTo(1)
        assertThat(none.facts.simPresent).isEqualTo(0)

        rig.sims.setSlots(emptyList())
        val unknown = run()
        assertThat(unknown.status(ProbeCheck.SIM_COUNT)).isEqualTo(CheckStatus.UNKNOWN)
        assertThat(unknown.facts.simSlots).isNull()
    }

    @Test
    fun installLevelsFromModuleServiceAndHookHeartbeat() = runTest {
        rig.sources.moduleService = false
        rig.sources.heartbeat = HookHeartbeat.Never
        val absent = run()
        assertThat(absent.status(ProbeCheck.INSTALL_L2)).isEqualTo(CheckStatus.NOT_SUPPORTED)
        assertThat(absent.status(ProbeCheck.INSTALL_L3)).isEqualTo(CheckStatus.NOT_SUPPORTED)
        assertThat(absent.limits).containsAtLeast(ProbeLimit.NO_BOOT_MODULE, ProbeLimit.NO_HOOK)

        rig.sources.moduleService = null
        rig.sources.heartbeat = null
        val unknown = run()
        assertThat(unknown.status(ProbeCheck.INSTALL_L2)).isEqualTo(CheckStatus.UNKNOWN)
        assertThat(unknown.status(ProbeCheck.INSTALL_L3)).isEqualTo(CheckStatus.UNKNOWN)
    }

    @Test
    fun hookHeartbeatAgeBoundaries() = runTest {
        val maxMs = ProbeTiming().hookHeartbeatMaxAge.inWholeMilliseconds
        rig.sources.heartbeat = HookHeartbeat.Received(maxMs)
        assertThat(run().status(ProbeCheck.INSTALL_L3)).isEqualTo(CheckStatus.SUPPORTED)

        rig.sources.heartbeat = HookHeartbeat.Received(maxMs + 1)
        assertThat(run().status(ProbeCheck.INSTALL_L3)).isEqualTo(CheckStatus.NOT_SUPPORTED)

        rig.sources.heartbeat = HookHeartbeat.Received(-1)
        assertThat(run().status(ProbeCheck.INSTALL_L3)).isEqualTo(CheckStatus.UNKNOWN)
    }

    @Test
    fun aThrowingSourceGivesUnknownNeverSupported() = runTest {
        rig.sources.throwOn += listOf("rootGranted", "qrtrServices", "radioInterface", "moduleServicePresent")
        val report = run()
        val failed = listOf(
            ProbeCheck.ROOT,
            ProbeCheck.QRTR_SERVICES,
            ProbeCheck.RADIO_INTERFACE,
            ProbeCheck.INSTALL_L2,
        )
        for (check in failed) {
            assertThat(report.status(check)).isEqualTo(CheckStatus.UNKNOWN)
            assertThat(report.result(check).evidence).contains("IllegalStateException")
            // The exception message never reaches the report.
            assertThat(report.result(check).evidence).doesNotContain("injected")
        }
        assertThat(report.status(ProbeCheck.CHIPSET)).isEqualTo(CheckStatus.SUPPORTED)
    }

    @Test
    fun aHangingSourceGivesUnknownAfterItsTimeout() = runTest {
        rig.sources.hang += "rootGranted"
        val report = run()
        assertThat(report.status(ProbeCheck.ROOT)).isEqualTo(CheckStatus.UNKNOWN)
        assertThat(report.result(ProbeCheck.ROOT).evidence).contains("timed out")
        assertThat(report.status(ProbeCheck.SIM_COUNT)).isEqualTo(CheckStatus.SUPPORTED)
    }
}
