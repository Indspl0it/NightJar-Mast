package dev.nightjar.mast.detection.analyzers.egress_observation

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.rank
import nightjar.contract.v1.CarrierPrivilegeObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EgressObserved
import nightjar.contract.v1.NormalizedEvent
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import javax.inject.Inject

/**
 * Records, as information, each new network destination of a watched app and each app that has
 * carrier privileges.
 *
 * Inputs: the egress events of the boot module's NFLOG rules (the rules choose which apps are
 * watched, so no package name is in this code) and the carrier privilege events.
 *
 * - A new (app UID, host, port, protocol) gives one finding with the package, host, port, protocol,
 *   bytes and a cleartext HTTP mark. A destination already seen gives nothing.
 * - A new package with carrier privileges gives one finding with its rule source and its signer
 *   marks.
 * - The table keeps at most [MAX_UIDS] apps and [MAX_DESTINATIONS_PER_UID] destinations per app,
 *   as 64-bit hashes. When it is full, one finding says so and new destinations give nothing.
 *
 * A device-wide event reaches every SIM lane, so only the lane of the lowest SIM records it; no
 * finding is given twice.
 */
class EgressObservationAnalyzer @Inject constructor() : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(EgressObservationDescriptor.YAML) }

    override fun initialState(): ByteArray = EgressState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        if (!mine(event, ctx)) return AnalyzerStep.unchanged(state)
        if (rank(known(event.confidence)) < rank(MIN_CONFIDENCE)) return AnalyzerStep.unchanged(state)
        event.egress_observed?.let { return onEgress(it, event, ctx, EgressState.decode(state), state) }
        event.carrier_privilege_observed?.let { return onPrivilege(it, event, ctx, EgressState.decode(state), state) }
        return AnalyzerStep.unchanged(state)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** A tick does no work for this analyzer, so only an event can change the state. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun onEgress(
        egress: EgressObserved,
        event: NormalizedEvent,
        ctx: SimContext,
        current: EgressState,
        raw: ByteArray,
    ): AnalyzerStep {
        if (egress.host.isBlank() && egress.port == 0) return AnalyzerStep.unchanged(raw)
        val key = hash64("${egress.host.lowercase()}|${egress.port}|${egress.protocol.value}")
        val seen = current.destinations[egress.uid].orEmpty()
        if (key in seen) return AnalyzerStep.unchanged(raw)
        val full = (egress.uid !in current.destinations && current.destinations.size >= MAX_UIDS) ||
            seen.size >= MAX_DESTINATIONS_PER_UID
        if (full) {
            if (current.fullReported) return AnalyzerStep.unchanged(raw)
            val finding = finding(ctx, event, listOf(TABLE_FULL_TAG))
            return AnalyzerStep(current.copy(fullReported = true).encode(), listOf(finding))
        }
        val next = current.copy(destinations = current.destinations + (egress.uid to (seen + key)))
        val tags = listOfNotNull(
            UID_TAG + egress.uid,
            egress.package_.takeIf { it.isNotBlank() }?.let { PACKAGE_TAG + it.take(MAX_TAG_TEXT) },
            egress.host.takeIf { it.isNotBlank() }?.let { HOST_TAG + it.take(MAX_TAG_TEXT) },
            PORT_TAG + egress.port,
            PROTOCOL_TAG + egress.protocol.name.removePrefix("PROTOCOL_").lowercase(),
            BYTES_TAG + egress.bytes,
            CLEARTEXT_TAG.takeIf { egress.cleartext_http },
        )
        return AnalyzerStep(next.encode(), listOf(finding(ctx, event, tags)))
    }

    private fun onPrivilege(
        privilege: CarrierPrivilegeObserved,
        event: NormalizedEvent,
        ctx: SimContext,
        current: EgressState,
        raw: ByteArray,
    ): AnalyzerStep {
        if (privilege.package_.isBlank()) return AnalyzerStep.unchanged(raw)
        val key = hash64(privilege.package_)
        if (key in current.privileged) return AnalyzerStep.unchanged(raw)
        if (current.privileged.size >= MAX_PRIVILEGED) return AnalyzerStep.unchanged(raw)
        val tags = listOfNotNull(
            PRIVILEGE_TAG + privilege.package_.take(MAX_TAG_TEXT),
            RULE_TAG + privilege.rule_source.name.removePrefix("RULE_SOURCE_").lowercase(),
            TEST_KEY_TAG.takeIf { privilege.aosp_test_key },
            UNKNOWN_SIGNER_TAG.takeIf { privilege.unknown_signer },
            PRIVILEGED_STATE_TAG.takeIf { privilege.read_privileged_phone_state },
        )
        val next = current.copy(privileged = current.privileged + key)
        return AnalyzerStep(next.encode(), listOf(finding(ctx, event, tags)))
    }

    /**
     * An event of this SIM, or a device-wide event in the lane of the lowest SIM. When the other
     * SIM is not known, this lane is the only one.
     */
    private fun mine(event: NormalizedEvent, ctx: SimContext): Boolean = when (event.sim) {
        ctx.sim.index -> true
        DEVICE_SIM -> ctx.otherSim?.sim?.index?.let { it < 0 || it > ctx.sim.index } ?: true
        else -> false
    }

    private fun finding(ctx: SimContext, event: NormalizedEvent, tags: List<String>): Finding = Finding(
        analyzerId = ID,
        analyzerVersion = VERSION,
        sim = ctx.sim,
        rawSeverity = RawSeverity.INFO,
        signalClass = SignalClass.CORROBORATION,
        incidentType = IncidentType.INFO_ONLY,
        reason = REASON,
        signalKey = "$ID.$REASON",
        phenomenon = "$ID.$REASON",
        tags = tags,
        clusterKey = Finding.NO_CLUSTER,
        evidenceSeqs = listOf(event.seq),
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = known(event.confidence),
        cellKey = ctx.cellKey,
        tsElapsedNs = event.ts_elapsed_ns.coerceAtLeast(0L),
        tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
    )

    private fun known(confidence: Confidence): Confidence =
        if (confidence == Confidence.CONFIDENCE_UNSPECIFIED) Confidence.CONFIDENCE_LOW else confidence

    companion object {
        const val ID: String = "egress_observation"
        const val VERSION: Int = 3
        const val REASON: String = "egress_seen"

        const val UID_TAG: String = "uid:"
        const val PACKAGE_TAG: String = "package:"
        const val HOST_TAG: String = "host:"
        const val PORT_TAG: String = "port:"
        const val PROTOCOL_TAG: String = "protocol:"
        const val BYTES_TAG: String = "bytes:"
        const val CLEARTEXT_TAG: String = "cleartext_http"
        const val TABLE_FULL_TAG: String = "table_full"
        const val PRIVILEGE_TAG: String = "carrier_privilege:"
        const val RULE_TAG: String = "rule_source:"
        const val TEST_KEY_TAG: String = "aosp_test_key"
        const val UNKNOWN_SIGNER_TAG: String = "unknown_signer"
        const val PRIVILEGED_STATE_TAG: String = "read_privileged_phone_state"

        /** The most apps that the destination table keeps. */
        const val MAX_UIDS: Int = 32

        /** The most destinations per app. */
        const val MAX_DESTINATIONS_PER_UID: Int = 256

        /** The most packages with carrier privileges that the state keeps. */
        const val MAX_PRIVILEGED: Int = 64

        private const val MAX_TAG_TEXT: Int = 253
        private const val DEVICE_SIM: Int = -1
        private val MIN_CONFIDENCE = Confidence.CONFIDENCE_MEDIUM

        private val REQUIRES: Set<CapabilityId> = setOf(
            CapabilityId("obs.egress.nflog"),
            CapabilityId("obs.fw.package_permissions"),
        )

        /** FNV-1a, 64 bits, over the UTF-8 bytes of [text]. Stable across runs and versions. */
        internal fun hash64(text: String): Long {
            var hash = FNV_OFFSET
            for (byte in text.toByteArray(Charsets.UTF_8)) {
                hash = hash xor (byte.toLong() and BYTE_MASK)
                hash *= FNV_PRIME
            }
            return hash
        }

        private const val FNV_OFFSET: Long = -0x340d631b7bdddcdbL
        private const val FNV_PRIME: Long = 0x100000001b3L
        private const val BYTE_MASK: Long = 0xFF
    }
}

/** The seen destinations (hashes per app UID) and the seen packages with carrier privileges. */
internal data class EgressState(
    val destinations: Map<Int, Set<Long>> = emptyMap(),
    val privileged: Set<Long> = emptySet(),
    val fullReported: Boolean = false,
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeInt(destinations.size)
            for ((uid, keys) in destinations.toSortedMap()) {
                out.writeInt(uid)
                out.writeInt(keys.size)
                for (key in keys.sorted()) out.writeLong(key)
            }
            out.writeInt(privileged.size)
            for (key in privileged.sorted()) out.writeLong(key)
            out.writeBoolean(fullReported)
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 1

        /** Decodes [bytes]. A state that cannot be read gives the empty state. */
        fun decode(bytes: ByteArray): EgressState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val uids = input.readInt()
                require(uids in 0..EgressObservationAnalyzer.MAX_UIDS)
                val destinations = LinkedHashMap<Int, Set<Long>>()
                repeat(uids) {
                    val uid = input.readInt()
                    val count = input.readInt()
                    require(count in 0..EgressObservationAnalyzer.MAX_DESTINATIONS_PER_UID)
                    destinations[uid] = (0 until count).mapTo(LinkedHashSet()) { input.readLong() }
                }
                val privilegedCount = input.readInt()
                require(privilegedCount in 0..EgressObservationAnalyzer.MAX_PRIVILEGED)
                val privileged = (0 until privilegedCount).mapTo(LinkedHashSet()) { input.readLong() }
                EgressState(destinations, privileged, input.readBoolean()).also { require(input.read() == -1) }
            }
        } catch (_: Exception) {
            EgressState()
        }
    }
}
