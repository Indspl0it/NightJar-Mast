package dev.nightjar.mast.app.wiring.readmodels

import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.read.ShieldState
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.MergedAvailability
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.research.nv.EfsEntry
import dev.nightjar.mast.research.nv.EfsFailure
import dev.nightjar.mast.research.nv.EfsReadException
import dev.nightjar.mast.research.nv.EfsReader
import dev.nightjar.mast.research.nv.NvFormat
import dev.nightjar.mast.research.qmi.QmiClient
import dev.nightjar.mast.research.qmi.QmiRefusal
import dev.nightjar.mast.research.qmi.QmiRefusedException
import dev.nightjar.mast.research.qmi.QmiTlvCodec
import dev.nightjar.mast.research.qmi.Tlv
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * [ProtectionStateReader] on the policy store, the feature descriptors and
 * the capability registry.
 *
 * - A shield is available when every capability it needs all of is usable and, when it lists
 *   alternatives, at least one of them is usable. A capability with no merged entry is not usable.
 * - A shield that the device data of this phone does not support ([unsupported]) is not available,
 *   whatever its capabilities say. Example: a modem setting feature that the modem setting map of
 *   the device profile does not name has no file to change on this phone.
 * - A shield is on when the policy wants a value other than "off" for it, for the device or any
 *   SIM. With no desired entry it is off.
 * - The counts that NightJar does not track yet (blocked attempts, places, locked modem settings)
 *   are 0, and the week chart is empty.
 *
 * @param unsupported The features that the device data of this phone does not support. It is read
 *   again at each change of the capabilities, the descriptors or the policy, so a source that loads
 *   late counts at the next event. A read that fails counts as none: nothing is hidden by a guess.
 */
class RegistryProtectionStateReader(
    private val descriptors: FeatureDescriptorSource,
    private val registry: CapabilityRegistry,
    private val policies: PolicyStateStore,
    private val clock: () -> Long,
    private val unsupported: suspend () -> Set<String> = { emptySet() },
) : ProtectionStateReader {
    override fun state(): Flow<ProtectionState> {
        val features = flow { emit(descriptors.descriptors()) }.catch { emit(emptyList()) }
        val levels = policies.observe().onStart { emit(emptyList()) }.catch { emit(emptyList()) }
        // Every policy commit writes the desired values and then the state row, so a new state
        // list means new desired values: read them at once. No timer runs.
        val desired = merge(
            flow { emit(policies.desired()) }.catch { },
            policies.observe().drop(1).map { policies.desired() }.catch { },
        ).onStart { emit(emptyList()) }
        return combine(features, registry.availability, desired, levels) { list, merged, wanted, states ->
            ProtectionState(
                policies = states.distinctBy { it.sim },
                shields = shields(list, merged, wanted, unsupportedNow()),
                updatedMs = clock().coerceAtLeast(0L),
            )
        }.distinctUntilChanged { a, b -> a.copy(updatedMs = 0) == b.copy(updatedMs = 0) }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun unsupportedNow(): Set<String> = try {
        unsupported()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "The features that this phone does not support cannot be read (${e.javaClass.simpleName}).")
        emptySet()
    }

    companion object {
        private const val OFF = "off"
        private const val TAG = "NjProtectState"

        /**
         * One device-wide shield per descriptor. A feature in [unsupported] is not available. Pure, for
         * tests.
         */
        fun shields(
            features: List<FeatureDescriptor>,
            merged: Map<CapabilityId, MergedAvailability>,
            desired: List<DesiredStateEntry>,
            unsupported: Set<String> = emptySet(),
        ): List<ShieldState> = features.distinctBy { it.id }.filter { it.id.isNotBlank() }.map { feature ->
            ShieldState(
                featureId = feature.id,
                enabled = desired.any { it.featureId == feature.id && !it.value.equals(OFF, ignoreCase = true) },
                available = feature.id !in unsupported && met(feature.requires, merged),
            )
        }

        /** True when [requirement] is met by the usable capabilities in [merged]. */
        fun met(requirement: CapabilityRequirement, merged: Map<CapabilityId, MergedAvailability>): Boolean {
            // The one availability check, shared with the policy merge (CapabilityRequirement.firstUnmet).
            return requirement.firstUnmet { id -> merged[id]?.isUsable == true } == null
        }
    }
}

/**
 * [QmiClient] on the read-only QMI request command of the bridge. The bridge sends only messages on
 * its read allow-list. A refused, failed or timed-out command throws [IOException]; the console
 * shows it as an error. A QMI failure inside a delivered response is returned as bytes: the
 * console reads the result TLV.
 */
class BridgeQmiClient(
    private val send: suspend (service: Int, messageId: Int, tlvs: ByteArray) -> CommandOutcome,
) : QmiClient {
    override suspend fun request(service: Int, messageId: Int, tlvs: List<Tlv>): ByteArray =
        payloadOf(send(service, messageId, QmiTlvCodec.encode(tlvs)))
}

/**
 * The console reason of a bridge refusal code, or null for a code that the console has no reason for. The
 * codes are the ones of the bridge read path and writer: a message off the read list or a service the
 * bridge does not know, research mode off, and a modem read that is already running.
 */
internal fun qmiRefusalOf(code: String): QmiRefusal? = when {
    code == "message_not_allowed" || code == "service_not_allowed" -> QmiRefusal.NOT_ALLOWED
    code.contains("research_mode_off") -> QmiRefusal.LOCKED
    code == "qmi_busy" || code == "read_busy" -> QmiRefusal.BUSY
    else -> null
}

/** The payload of a successful command, else [IOException] with the outcome kind. */
internal fun payloadOf(outcome: CommandOutcome): ByteArray = when (outcome) {
    is CommandOutcome.Success -> outcome.payload
    is CommandOutcome.Refused -> throw qmiRefusalOf(outcome.detail)?.let { QmiRefusedException(it, outcome.detail) }
        ?: IOException("refused: ${outcome.reason}")
    is CommandOutcome.Failed -> throw IOException("failed: ${outcome.error}")
    CommandOutcome.Timeout -> throw IOException("timeout")
    CommandOutcome.Unsupported -> throw IOException("unsupported")
}

/**
 * [EfsReader] on the read-only EFS commands of the bridge. The bridge checks every path against
 * its read allow-list. A command that does not succeed throws [EfsReadException] with the reason
 * (see [efsFailureOf]), and the NV explorer shows that reason.
 */
class BridgeEfsReader(
    private val list: suspend (String) -> CommandOutcome,
    private val read: suspend (String, Int) -> CommandOutcome,
) : EfsReader {
    override suspend fun list(path: String): List<EfsEntry> {
        if (!NvFormat.isSafePath(path)) throw EfsReadException(EfsFailure.NOT_ALLOWED, "unsafe path")
        val payload = efsPayloadOf(list.invoke(path))
        return parseListing(path, payload) ?: throw EfsReadException(EfsFailure.FAILED, "bad listing")
    }

    override suspend fun read(path: String, maxBytes: Int): ByteArray {
        if (!NvFormat.isSafePath(path) || maxBytes < 0) {
            throw EfsReadException(EfsFailure.NOT_ALLOWED, "bad read request")
        }
        return efsPayloadOf(read.invoke(path, maxBytes))
    }

    companion object {
        /** Length of the listing header: entry count, skipped count, stopped-early flag. */
        const val HEADER_LEN: Int = 9

        /** Fixed part of one entry: type byte, five 32-bit values, name length byte. */
        const val ENTRY_FIXED_LEN: Int = 22

        /** The most entries read from one listing. */
        const val MAX_ENTRIES: Int = 1_024

        private const val TYPE_DIRECTORY = 1

        /** The bridge code for a request that its DIAG allow-list refused. Nothing was sent. */
        private const val DIAG_REFUSED = "diag_refused"

        /** The bridge codes for a modem that is not reachable. */
        private val NO_ANSWER_CODES = setOf("modem_unavailable", "modem_timeout")

        /** The bridge codes for a modem that answered with an error. */
        private val MODEM_ERROR_CODES = setOf("modem_rejected", "modem_errno")

        /** The bridge code for a path that does not exist. */
        private const val NOT_FOUND = "not_found"

        /** The payload of a successful command, else [EfsReadException] with the reason. */
        fun efsPayloadOf(outcome: CommandOutcome): ByteArray = when (outcome) {
            is CommandOutcome.Success -> outcome.payload
            else -> throw EfsReadException(efsFailureOf(outcome), outcome.toString())
        }

        /**
         * The reason of a command that did not succeed:
         * - a refusal by the path allow-list or the DIAG allow-list: [EfsFailure.NOT_ALLOWED];
         * - any other refusal (bridge not connected, queue full) and a timeout: [EfsFailure.NO_ANSWER];
         * - an unsupported command: [EfsFailure.NOT_SUPPORTED];
         * - a failure with a known bridge code: the reason of that code, else [EfsFailure.FAILED].
         */
        fun efsFailureOf(outcome: CommandOutcome): EfsFailure = when (outcome) {
            is CommandOutcome.Success -> EfsFailure.FAILED
            is CommandOutcome.Refused -> when {
                outcome.reason == RefuseReason.NOT_ALLOW_LISTED || outcome.reason == RefuseReason.NEVER_TOUCH ->
                    EfsFailure.NOT_ALLOWED
                outcome.detail == DIAG_REFUSED -> EfsFailure.NOT_ALLOWED
                else -> EfsFailure.NO_ANSWER
            }
            CommandOutcome.Timeout -> EfsFailure.NO_ANSWER
            CommandOutcome.Unsupported -> EfsFailure.NOT_SUPPORTED
            is CommandOutcome.Failed -> when (outcome.error) {
                in NO_ANSWER_CODES -> EfsFailure.NO_ANSWER
                in MODEM_ERROR_CODES -> EfsFailure.MODEM_REFUSED
                NOT_FOUND -> EfsFailure.NOT_FOUND
                else -> EfsFailure.FAILED
            }
        }

        /**
         * Parses the bridge listing of [dir]. Returns null when the bytes do not match the format:
         * a short header, an entry that runs past the end, or a name that is not a plain name.
         */
        fun parseListing(dir: String, bytes: ByteArray): List<EfsEntry>? {
            if (bytes.size < HEADER_LEN) return null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val count = buffer.int.toLong() and 0xFFFF_FFFFL
            buffer.int // skipped names
            buffer.get() // stopped early
            if (count > MAX_ENTRIES) return null
            val out = ArrayList<EfsEntry>(count.toInt())
            repeat(count.toInt()) {
                if (buffer.remaining() < ENTRY_FIXED_LEN) return null
                val type = buffer.get().toInt() and 0xFF
                buffer.int // mode
                val size = buffer.int.toLong() and 0xFFFF_FFFFL
                buffer.int // access time
                buffer.int // data change time
                buffer.int // attribute change time
                val nameLen = buffer.get().toInt() and 0xFF
                if (buffer.remaining() < nameLen) return null
                val nameBytes = ByteArray(nameLen)
                buffer.get(nameBytes)
                val name = String(nameBytes, Charsets.UTF_8)
                if (name.isEmpty() || name.contains('/') || name.any { it.isISOControl() }) return@repeat
                val isDir = type == TYPE_DIRECTORY
                out += EfsEntry(name = name, path = NvFormat.child(dir, name), isDirectory = isDir, size = if (isDir) null else size)
            }
            return out
        }
    }
}
