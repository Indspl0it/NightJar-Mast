package dev.nightjar.mast.app.e2e.t5

import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.Blocker
import dev.nightjar.mast.backend.bridgeclient.health.BridgeConnection
import dev.nightjar.mast.backend.bridgeclient.health.DiagDetection
import dev.nightjar.mast.backend.bridgeclient.health.DiagProbe
import dev.nightjar.mast.backend.bridgeclient.health.RootAccess
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.feature.Cost
import dev.nightjar.mast.core.api.feature.CostImpact
import dev.nightjar.mast.core.api.feature.FeatureCategory
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureKind
import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.feature.Presets
import dev.nightjar.mast.core.api.feature.Revert
import dev.nightjar.mast.core.api.feature.RevertType
import dev.nightjar.mast.core.api.feature.Shield
import dev.nightjar.mast.core.api.feature.ShieldGroup
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.InstallState
import dev.nightjar.mast.dal.registry.capability.MergeInputs
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.dal.registry.capability.ProviderInput
import dev.nightjar.mast.dal.registry.capability.ProviderKind
import dev.nightjar.mast.detection.runtime.exec.ActivationInputs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ProbeReport
import java.io.File

/** Capability IDs and plug-in names of the end-to-end test. All values are synthetic. */
internal object T5Ids {
    const val AOSP: String = "aosp"
    const val BRIDGE: String = "bridgeclient"

    /** Encrypted modem log metadata. Only the DIAG stream of the bridge gives it. */
    val LOG_META = CapabilityId("obs.meta.rrc_nas")
    val LOG_UMID = CapabilityId("obs.meta.umid")
    val LOG_IDENTITY_REQUEST = CapabilityId("obs.nas.identity_request")
    val LOG_REJECT = CapabilityId("obs.nas.reject")
    val F3_MAP = CapabilityId("data.f3_map")
    val RAW_DIAG = CapabilityId("obs.raw.diag")

    /** Bridge capabilities that use QMI or EFS2, not DIAG. */
    val EFS_READ = CapabilityId("obs.efs.read")
    val QMI_CONSOLE = CapabilityId("obs.qmi.console")

    val ROOT = CapabilityId("sys.root")

    /** Framework capabilities. Every phone has them, with or without root. */
    val SERVING = CapabilityId("obs.cell.serving")
    val REG_STATE = CapabilityId("obs.reg.state")
    val NET_TYPE = CapabilityId("obs.net_type.current")

    /** The analyzer that needs the modem log, and the one that needs only the framework. */
    const val LOG_ANALYZER: String = "imsi_exposure_ratio"

    /** The blockers of the modem log analyzer while its three NAS log capabilities are unavailable. */
    val LOG_ANALYZER_BLOCKERS: List<Blocker> = listOf(LOG_IDENTITY_REQUEST, LOG_REJECT, LOG_META)
        .map { Blocker(BlockReason.CAPABILITY_UNAVAILABLE, it.value) }
    const val FRAMEWORK_ANALYZER: String = "cloned_cell"
}

/** A root check whose answer the test changes, for example when the user grants root later. */
internal class SwitchableRootAccess(@Volatile var result: RootCheck) : RootAccess {
    @Volatile
    var checks: Int = 0
        private set

    override suspend fun check(): RootCheck {
        checks = if (checks == Int.MAX_VALUE) checks else checks + 1
        return result
    }
}

/**
 * A bridge connection without a bridge. [start] counts the calls and sets the health that
 * [healthOnStart] gives, as the real connection loop does after the launcher started the bridge.
 */
internal class FakeBridgeConnection(
    @Volatile var healthOnStart: BridgeHealth = BridgeHealth(BridgeState.UP, sessionId = 1L),
) : BridgeConnection {
    private val state = MutableStateFlow(BridgeHealth.INITIAL)

    @Volatile
    var starts: Int = 0
        private set

    override val health: StateFlow<BridgeHealth> = state.asStateFlow()

    override fun start() {
        starts = if (starts == Int.MAX_VALUE) starts else starts + 1
        state.value = healthOnStart
    }

    override suspend fun stop() {
        state.value = BridgeHealth(BridgeState.STOPPED)
    }

    /** Sets the connection health, for example when the bridge comes up after a restart. */
    fun emit(health: BridgeHealth) {
        state.value = health
    }
}

/** A DIAG probe without a bridge. It returns [report] and counts the calls. */
internal class FakeDiagProbe(@Volatile var report: ProbeReport? = WITH_DIAG) : DiagProbe {
    @Volatile
    var probes: Int = 0
        private set

    override suspend fun probe(): ProbeReport? {
        probes = if (probes == Int.MAX_VALUE) probes else probes + 1
        return report
    }

    companion object {
        /** The modem lists the DIAG service and the DIAG device opens. */
        val WITH_DIAG: ProbeReport = ProbeReport(
            qrtr_services = listOf(ProbeReport.QrtrService(service = DiagDetection.DIAG_QRTR_SERVICE)),
            diag_reachable = true,
            efs_readable = true,
        )

        /** The bridge runs, but the modem has no DIAG service. QMI and EFS2 still answer. */
        val WITHOUT_DIAG: ProbeReport = ProbeReport(
            qrtr_services = emptyList(),
            diag_reachable = false,
            efs_readable = true,
        )
    }
}

/**
 * The capability registry of the test with its two backends.
 *
 * The framework backend is always a provider. The bridge backend is a fake: it claims its probed
 * capabilities while the bridge connection is up and removes them when the connection is not up,
 * as a backend that probes the bridge does. The bridge absence states reach the registry only
 * through the real app wiring.
 */
internal class T5Pipeline(installLevel: InstallLevel = InstallLevel.L1) {
    val registry = CapabilityRegistry(
        MergeInputs(
            providers = listOf(aospProvider()),
            install = InstallState(level = installLevel, hookLoaded = false),
        ),
    )

    /** Makes the fake bridge backend follow [health]. Runs until the collecting job is cancelled. */
    suspend fun followBridgeBackend(health: StateFlow<BridgeHealth>) {
        health.collect { value ->
            if (value.state == BridgeState.UP) putBridgeClaims() else registry.removeProvider(T5Ids.BRIDGE)
        }
    }

    /** Adds the bridge backend claims, for example a stale probe result from an earlier run. */
    fun putBridgeClaims() {
        registry.putProvider(provider(T5Ids.BRIDGE, BRIDGE_PROBED))
    }

    /** The current capability map in the form that analyzer activation reads. */
    fun activationInputs(): ActivationInputs {
        val merged = registry.availability.value
        val reach = LinkedHashMap(FRAMEWORK_REACH)
        // Modem log metadata arrives only while the bridge supplies it.
        if (merged[T5Ids.LOG_META]?.isUsable == true) reach[ENCRYPTED_LOG_META] = Confidence.CONFIDENCE_MEDIUM
        // The two NAS log events arrive only while the bridge supplies them.
        if (merged[T5Ids.LOG_IDENTITY_REQUEST]?.isUsable == true) reach[IDENTITY_REQUESTED] = Confidence.CONFIDENCE_MEDIUM
        if (merged[T5Ids.LOG_REJECT]?.isUsable == true) reach[REJECT_RECEIVED] = Confidence.CONFIDENCE_MEDIUM
        return ActivationInputs(
            capabilities = merged.mapValues { it.value.availability },
            reachableConfidence = reach,
            providedEventTypes = PROVIDED_EVENT_TYPES,
        )
    }

    companion object {
        const val ENCRYPTED_LOG_META: String = "EncryptedLogMeta"
        const val IDENTITY_REQUESTED: String = "IdentityRequested"
        const val REJECT_RECEIVED: String = "RejectReceived"
        const val CELL_OBSERVED: String = "CellObserved"
        const val REGISTRATION_STATE: String = "RegistrationState"
        const val NET_TYPE_CHANGED: String = "NetTypeChanged"

        /** What the bridge probe confirms when the bridge is up with DIAG, QMI and EFS2. */
        val BRIDGE_PROBED: Map<CapabilityId, Availability> = listOf(
            T5Ids.ROOT,
            T5Ids.LOG_META,
            T5Ids.LOG_UMID,
            T5Ids.LOG_IDENTITY_REQUEST,
            T5Ids.LOG_REJECT,
            T5Ids.F3_MAP,
            T5Ids.RAW_DIAG,
            T5Ids.EFS_READ,
            T5Ids.QMI_CONSOLE,
        ).associateWith { available() }

        /** The events that each capability supplies. It does not change with the bridge state. */
        val PROVIDED_EVENT_TYPES: Map<CapabilityId, Set<String>> = mapOf(
            T5Ids.SERVING to setOf(CELL_OBSERVED),
            T5Ids.REG_STATE to setOf(REGISTRATION_STATE),
            T5Ids.NET_TYPE to setOf(NET_TYPE_CHANGED),
            T5Ids.LOG_META to setOf(ENCRYPTED_LOG_META),
            T5Ids.LOG_UMID to setOf(ENCRYPTED_LOG_META),
            T5Ids.LOG_IDENTITY_REQUEST to setOf(IDENTITY_REQUESTED),
            T5Ids.LOG_REJECT to setOf(REJECT_RECEIVED),
        )

        /** The confidence that the framework backend reaches for its events. */
        private val FRAMEWORK_REACH: Map<String, Confidence> = mapOf(
            CELL_OBSERVED to Confidence.CONFIDENCE_HIGH,
            REGISTRATION_STATE to Confidence.CONFIDENCE_HIGH,
            NET_TYPE_CHANGED to Confidence.CONFIDENCE_HIGH,
        )

        fun available(): Availability = Availability(
            status = AvailabilityStatus.AVAILABLE,
            reasonKey = MergeReasons.AVAILABLE,
            requiredLevel = null,
            confidence = AvailabilityConfidence.PROBED,
        )

        private fun aospProvider(): ProviderInput =
            provider(T5Ids.AOSP, listOf(T5Ids.SERVING, T5Ids.REG_STATE, T5Ids.NET_TYPE).associateWith { available() })

        private fun provider(id: String, claims: Map<CapabilityId, Availability>): ProviderInput = ProviderInput(
            meta = PluginMeta(
                id = id,
                version = 1,
                apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
                requires = emptySet(),
                provides = claims.keys,
            ),
            kind = ProviderKind.BACKEND,
            claims = claims,
        )
    }
}

/** Reads the bundled analyzer descriptors from the source tree, the same files the app ships. */
internal object BundledAnalyzers {
    private const val ANALYZER_DIR = "core/detection/src/main/assets/analyzers"
    private const val MAX_FILES = 512
    private const val MAX_FILE_BYTES = 256L * 1024L

    /** The folder with the analyzer descriptors, found from the working directory upwards. */
    fun directory(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val candidate = File(dir, ANALYZER_DIR)
            if (candidate.isDirectory) return candidate
            dir = dir.parentFile
        }
        error("$ANALYZER_DIR not found above ${File("").absolutePath}")
    }

    /** Every bundled descriptor, by file name, in name order. */
    fun all(): Map<String, AnalyzerDescriptor> {
        val files = directory().listFiles { file -> file.isFile && file.name.endsWith(".yaml") && !file.name.startsWith(".") }
            ?: error("The analyzer folder cannot be listed.")
        check(files.size <= MAX_FILES) { "More than $MAX_FILES analyzer files." }
        val out = LinkedHashMap<String, AnalyzerDescriptor>()
        for (file in files.sortedBy { it.name }) {
            check(file.length() <= MAX_FILE_BYTES) { "${file.name} is larger than $MAX_FILE_BYTES bytes." }
            out[file.name] = AnalyzerDescriptorYaml.decode(file.readText(Charsets.UTF_8))
        }
        return out
    }

    /** The bundled descriptor with analyzer ID [id]. */
    fun byId(id: String): AnalyzerDescriptor =
        all().values.firstOrNull { it.id == id } ?: error("No bundled analyzer has the ID $id.")

    /** The feature of [descriptor], for feature resolution: same capabilities, level and strings. */
    fun featureOf(descriptor: AnalyzerDescriptor): FeatureDescriptor = FeatureDescriptor(
        id = descriptor.featureId,
        kind = FeatureKind.DETECTOR,
        category = FeatureCategory.CIPHER,
        title = descriptor.strings.title,
        summary = descriptor.strings.summary,
        requires = descriptor.requires,
        minInstallLevel = descriptor.minInstallLevel ?: InstallLevel.L1,
        status = FeatureStatus.FEASIBLE,
        perSim = false,
        cost = Cost(descriptor.strings.summary, CostImpact.NONE),
        revert = Revert(RevertType.NONE, descriptor.strings.summary),
        presets = Presets(PresetValue.Off, PresetValue.On, PresetValue.On),
        shield = Shield(visible = false, group = ShieldGroup.COMMON, order = 0),
        analyzerIds = listOf(descriptor.id),
    )
}
