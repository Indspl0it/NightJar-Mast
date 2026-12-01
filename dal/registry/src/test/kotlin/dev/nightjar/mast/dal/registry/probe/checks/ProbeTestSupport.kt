package dev.nightjar.mast.dal.registry.probe.checks

import dev.nightjar.mast.dal.api.fakes.FakeModemCommandChannel
import dev.nightjar.mast.dal.api.fakes.FakeModemInfoProvider
import dev.nightjar.mast.dal.api.fakes.FakeNvStore
import dev.nightjar.mast.dal.api.fakes.FakeSimProvider
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.model.NvAllowListEntry
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.provider.ModemCommand
import dev.nightjar.mast.dal.registry.chipset.ChipsetTestData
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.LogCodeRange
import dev.nightjar.mast.dal.registry.profile.NvApplies
import dev.nightjar.mast.dal.registry.profile.NvRevert
import dev.nightjar.mast.dal.registry.profile.OtaLogs
import dev.nightjar.mast.dal.registry.profile.ProfileMaskSet
import dev.nightjar.mast.dal.registry.profile.ProfileMaskSets
import dev.nightjar.mast.dal.registry.profile.ProfileMatch
import dev.nightjar.mast.dal.registry.profile.ProfileNvItem
import dev.nightjar.mast.dal.registry.profile.ProfileQdb
import dev.nightjar.mast.dal.registry.profile.ProfileTransports
import dev.nightjar.mast.dal.registry.profile.QdbSource
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import nightjar.contract.v1.ModemBuildInfo
import kotlin.time.TimeSource

/**
 * An in-memory [ProbeSources]. Each answer is a plain field. A method name in [hang] suspends until
 * the caller cancels. A method name in [throwOn] throws. [calls] records each method name.
 * Synthetic values only.
 */
internal class FakeProbeSources : ProbeSources {
    var root: Boolean? = true
    val properties: MutableMap<String, String?> = mutableMapOf(
        CapabilityProbe.PROP_SOC_MANUFACTURER to "QTI",
        CapabilityProbe.PROP_BOARD_PLATFORM to "testplatform",
    )
    var qrtr: Set<Long>? = setOf(4097L, 21L, 36L, 100L)
    var frames: Flow<OtaLogFrame> = emptyFlow()
    var radio: RadioInterfaceInfo? = RadioInterfaceInfo(
        "3.0",
        mapOf("cellularIdentifierDisclosure" to ApiResult.WORKS, "securityAlgorithmUpdate" to ApiResult.WORKS),
    )
    var hookLoaded: Boolean? = true
    var keyLogHandler: Boolean? = true
    var writerReachable: Boolean? = true
    var moduleService: Boolean? = true
    var heartbeat: HookHeartbeat? = HookHeartbeat.Received(ageMs = 1_000L)

    val hang: MutableSet<String> = mutableSetOf()
    val throwOn: MutableSet<String> = mutableSetOf()
    val calls: MutableList<String> = mutableListOf()

    private suspend fun <T> answer(method: String, value: T): T {
        synchronized(calls) { calls.add(method) }
        if (method in hang) awaitCancellation()
        if (method in throwOn) throw IllegalStateException("injected failure in $method")
        return value
    }

    override suspend fun rootGranted(): Boolean? = answer("rootGranted", root)

    override suspend fun systemProperty(name: String): String? = answer("systemProperty", properties[name])

    override suspend fun qrtrServices(): Set<Long>? = answer("qrtrServices", qrtr)

    override fun otaLogFrames(): Flow<OtaLogFrame> {
        synchronized(calls) { calls.add("otaLogFrames") }
        if ("otaLogFrames" in hang) return flow { awaitCancellation() }
        if ("otaLogFrames" in throwOn) return flow { throw IllegalStateException("injected stream failure") }
        return frames
    }

    override suspend fun radioInterface(): RadioInterfaceInfo? = answer("radioInterface", radio)

    override suspend fun oemHookLoaded(): Boolean? = answer("oemHookLoaded", hookLoaded)

    override suspend fun oemKeyLogHandlerResolved(): Boolean? = answer("oemKeyLogHandlerResolved", keyLogHandler)

    override suspend fun guardedWriterReachable(): Boolean? = answer("guardedWriterReachable", writerReachable)

    override suspend fun moduleServicePresent(): Boolean? = answer("moduleServicePresent", moduleService)

    override suspend fun hookHeartbeat(): HookHeartbeat? = answer("hookHeartbeat", heartbeat)

    /** Makes every method hang. */
    fun hangAll() {
        hang += listOf(
            "rootGranted", "systemProperty", "qrtrServices", "otaLogFrames", "radioInterface", "oemHookLoaded",
            "oemKeyLogHandlerResolved", "guardedWriterReachable", "moduleServicePresent", "hookHeartbeat",
        )
    }
}

/** Synthetic profile data for the probe tests. */
internal object ProbeFixtures {
    const val NV_PATH_A: String = "/nv/item_files/test/feature_a"
    const val NV_PATH_B: String = "/nv/item_files/test/feature_b"

    /** A synthetic extended build identifier. */
    const val BUILD_ID: String = "TEST.MODEM.1.0-00042"

    /** A plain LTE radio message frame. */
    val PLAIN_LTE_RRC: OtaLogFrame = OtaLogFrame(0xB0C0, wrapped = false)

    /** An encrypted container that holds an LTE network message. */
    val WRAPPED_LTE_NAS: OtaLogFrame = OtaLogFrame(0xB0EC, wrapped = true)

    /** A frame that says nothing about the radio log mode. */
    val UNRELATED: OtaLogFrame = OtaLogFrame(0x1234, wrapped = false)

    private val maskSet = ProfileMaskSet(
        base = null,
        ssidRanges = emptyList(),
        ssids = emptyList(),
        logCodes = listOf(LogCodeRange(0xB0C0, 0xB0C0)),
    )

    fun profile(
        id: String = "test-maker-tm1",
        oemExtension: String? = "testext",
        tierHint: String? = "reference",
        qrtrServices: Map<String, Long> = mapOf("test_service" to 100L),
        nvPaths: List<String> = listOf(NV_PATH_A, NV_PATH_B),
    ): DeviceProfile = DeviceProfile(
        schemaVersion = 1,
        profile = id,
        version = 1,
        match = ProfileMatch("TestMaker", listOf("TM-1"), emptyList()),
        chipset = "test_chipset",
        backend = "test_backend",
        oemExtension = oemExtension,
        tierHint = tierHint,
        transports = ProfileTransports(
            diag = "qrtr",
            diagCmd = null,
            dci = null,
            logOrder = listOf("qrtr"),
            knownModemClients = emptyList(),
        ),
        qrtrServices = qrtrServices,
        qdb = ProfileQdb(QdbSource.MODEM_PARTITION, "image/qdsp6m.qdb", "test-modem-1.0", emptyList()),
        otaLogs = OtaLogs.UNKNOWN,
        maskSets = ProfileMaskSets(minimal = maskSet, standard = maskSet, research = maskSet),
        nvAllowList = nvPaths.map {
            ProfileNvItem(
                path = it,
                encoding = "u8_bool",
                maxBytes = 1,
                writable = true,
                applies = NvApplies.ON_MODEM_RESTART,
                revert = NvRevert.RESTORE_PREV,
            )
        },
        backupPartitions = emptyList(),
        gpsConf = emptyList(),
        oem = emptyMap(),
        quirks = emptyList(),
    )

    fun writableEntry(path: String = NV_PATH_A): NvAllowListEntry =
        NvAllowListEntry(path, writable = true, maxBytes = 1, appliesLive = false)

    fun twoSims(): List<SimInfo> = listOf(
        SimInfo(SimSlot(0), present = true, iccidHash = null, imsiHash = null, esim = false),
        SimInfo(SimSlot(1), present = false, iccidHash = null, imsiHash = null, esim = false),
    )
}

/** The fakes for one probe test, all answering "works" by default. */
internal class ProbeRig {
    val sources = FakeProbeSources()
    val channel = FakeModemCommandChannel()
    val modemInfo = FakeModemInfoProvider(
        buildInfo = ModemBuildInfo(ext_build_id = ProbeFixtures.BUILD_ID, baseband_version = "TEST-1.0"),
    )
    val nvStore = FakeNvStore(
        files = mapOf(ProbeFixtures.NV_PATH_A to byteArrayOf(1)),
        allowList = listOf(ProbeFixtures.writableEntry()),
    )
    val sims = FakeSimProvider(ProbeFixtures.twoSims())

    init {
        channel.respond(ModemCommand.Verno, CommandOutcome.Success("TEST VERNO".toByteArray()))
        val empty = CommandOutcome.Success(ByteArray(0))
        channel.respond(ModemCommand.ApplyMaskSet(OtaLogModeCheck.STANDARD_MASK_SET), empty)
        channel.respond(ModemCommand.RestoreMasks, empty)
    }

    fun probe(timing: ProbeTiming = ProbeTiming(), timeSource: TimeSource = TimeSource.Monotonic): CapabilityProbe =
        CapabilityProbe(
            sources,
            channel,
            modemInfo,
            nvStore,
            sims,
            ChipsetTestData.bundled(),
            timing,
            clockMs = { START_MS },
            timeSource = timeSource,
        )

    companion object {
        /** A fixed wall-clock start for the reports. */
        const val START_MS: Long = 1_000L
    }
}
