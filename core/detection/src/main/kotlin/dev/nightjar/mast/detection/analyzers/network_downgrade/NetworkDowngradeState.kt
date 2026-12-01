package dev.nightjar.mast.detection.analyzers.network_downgrade

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * One serving cell sample: the time, the event, the network type and the signal level.
 *
 * @property atNs the event time, in elapsed nanoseconds.
 * @property seq the sequence number of the event.
 * @property netType the proto value of the serving network type.
 * @property rsrp the RSRP in dBm, always in the valid range.
 * @property confidence the proto value of the event confidence.
 */
internal data class RsrpSample(
    val atNs: Long,
    val seq: Long,
    val netType: Int,
    val rsrp: Int,
    val confidence: Int,
)

/**
 * One NR standalone serving RSRP sample of the 5G standalone check.
 *
 * @property atNs the event time, in elapsed nanoseconds.
 * @property seq the sequence number of the event.
 * @property rsrp the RSRP in dBm, always in the valid range.
 * @property rank the rank of the event confidence: high 3, medium 2, low 1, unknown 0.
 */
internal data class NrSample(val atNs: Long, val seq: Long, val rsrp: Int, val rank: Int)

/**
 * The memory of the analyzer for one SIM.
 *
 * Shared by every check:
 * @property firstEventNs the time of the first event this state saw, or [NONE]. The own-change
 *   state is known only for moves at least the own-change window after it.
 * @property lastOwnChangeNs the time of the last change that NightJar or the user made, or [NONE].
 * @property openTxns the enforcement transactions that began and did not end yet.
 *
 * Signal check:
 * @property netType the proto value of the current serving network type, or 0 when not known.
 * @property downgraded true after a move to GSM or UMTS was checked, until the SIM is back on LTE
 *   or NR. One move gives at most one finding, also when several sources report it.
 * @property samples the serving cell samples of the look-back window, oldest first.
 * @property serviceLost true after a real loss of service (reason no service, no network type, or
 *   a registration state without service), until the SIM reports a known type again. While it is
 *   true, the "from" field of a change event does not give the start type.
 *
 * Operator 2G check:
 * @property lastRoaming the roaming state from the last registration event of this SIM:
 *   [ROAMING_UNKNOWN], [ROAMING_HOME] or [ROAMING_AWAY]. It covers a stale context roaming flag.
 *
 * 5G standalone check (its own view of the serving type, so its rules stay as they were):
 * @property saNetType the proto value of the last known serving network type, or 0 when not known.
 * @property onStandalone true while the SIM is registered on 5G standalone.
 * @property saLeft true after a move off 5G standalone was checked, until the SIM is back on it.
 * @property saCapable [CAPABLE] when the SIM profile says it can use 5G standalone, else [UNKNOWN].
 * @property saSamples the NR standalone RSRP samples of the look-back window, oldest first.
 */
internal data class NetworkDowngradeState(
    val firstEventNs: Long = NONE,
    val netType: Int = 0,
    val downgraded: Boolean = false,
    val lastOwnChangeNs: Long = NONE,
    val openTxns: List<Long> = emptyList(),
    val samples: List<RsrpSample> = emptyList(),
    val saNetType: Int = 0,
    val onStandalone: Boolean = false,
    val saLeft: Boolean = false,
    val saCapable: Int = UNKNOWN,
    val saSamples: List<NrSample> = emptyList(),
    val serviceLost: Boolean = false,
    val lastRoaming: Int = ROAMING_UNKNOWN,
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.writeLong(firstEventNs)
            out.writeInt(netType)
            out.writeBoolean(downgraded)
            out.writeLong(lastOwnChangeNs)
            out.writeInt(openTxns.size)
            openTxns.forEach { out.writeLong(it) }
            out.writeInt(samples.size)
            for (s in samples) {
                out.writeLong(s.atNs)
                out.writeLong(s.seq)
                out.writeInt(s.netType)
                out.writeInt(s.rsrp)
                out.writeInt(s.confidence)
            }
            out.writeInt(saNetType)
            out.writeBoolean(onStandalone)
            out.writeBoolean(saLeft)
            out.writeInt(saCapable)
            out.writeInt(saSamples.size)
            for (s in saSamples) {
                out.writeLong(s.atNs)
                out.writeLong(s.seq)
                out.writeInt(s.rsrp)
                out.writeInt(s.rank)
            }
            out.writeBoolean(serviceLost)
            out.writeInt(lastRoaming)
        }
        return bytes.toByteArray()
    }

    companion object {
        /** No time. */
        const val NONE: Long = Long.MIN_VALUE

        /** The SIM profile did not say that the SIM can use 5G standalone. */
        const val UNKNOWN: Int = 0

        /** The SIM profile says that the SIM can use 5G standalone. */
        const val CAPABLE: Int = 1

        /** The most open transactions kept. More open transactions keep the oldest ones. */
        const val MAX_OPEN_TXNS: Int = 16

        /** The most samples kept, in each sample list. */
        const val MAX_SAMPLES: Int = 64

        /** No registration event of this SIM said whether it is roaming. */
        const val ROAMING_UNKNOWN: Int = 0

        /** The last registration event of this SIM was on the home network. */
        const val ROAMING_HOME: Int = 1

        /** The last registration event of this SIM was a roaming registration. */
        const val ROAMING_AWAY: Int = 2

        private const val VERSION = 4

        /**
         * The state in [bytes], or a new state when [bytes] is empty, from another version or
         * broken. A broken checkpoint never makes the analyzer throw.
         */
        fun decode(bytes: ByteArray): NetworkDowngradeState {
            if (bytes.isEmpty()) return NetworkDowngradeState()
            return try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    if (input.readUnsignedByte() != VERSION) return NetworkDowngradeState()
                    val first = input.readLong()
                    val type = input.readInt()
                    val down = input.readBoolean()
                    val own = input.readLong()
                    val txns = List(count(input.readInt(), MAX_OPEN_TXNS)) { input.readLong() }
                    val samples = List(count(input.readInt(), MAX_SAMPLES)) {
                        RsrpSample(input.readLong(), input.readLong(), input.readInt(), input.readInt(), input.readInt())
                    }
                    val saType = input.readInt()
                    val onSa = input.readBoolean()
                    val left = input.readBoolean()
                    val capable = input.readInt()
                    require(capable == UNKNOWN || capable == CAPABLE) { "capability out of range: $capable" }
                    val saSamples = List(count(input.readInt(), MAX_SAMPLES)) {
                        NrSample(input.readLong(), input.readLong(), input.readInt(), input.readInt())
                    }
                    val lost = input.readBoolean()
                    val roaming = input.readInt()
                    require(roaming in ROAMING_UNKNOWN..ROAMING_AWAY) { "roaming out of range: $roaming" }
                    if (input.available() != 0) return NetworkDowngradeState()
                    NetworkDowngradeState(first, type, down, own, txns, samples, saType, onSa, left, capable, saSamples, lost, roaming)
                }
            } catch (_: IOException) {
                NetworkDowngradeState()
            } catch (_: IllegalArgumentException) {
                NetworkDowngradeState()
            }
        }

        private fun count(value: Int, max: Int): Int {
            require(value in 0..max) { "count out of range: $value" }
            return value
        }
    }
}
