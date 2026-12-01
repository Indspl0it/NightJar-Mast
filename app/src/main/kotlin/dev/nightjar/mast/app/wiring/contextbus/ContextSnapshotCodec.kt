package dev.nightjar.mast.app.wiring.contextbus

import dev.nightjar.mast.context.state.AlgorithmKey
import dev.nightjar.mast.context.state.AttachTrigger
import dev.nightjar.mast.context.state.ContextRecord
import dev.nightjar.mast.context.state.ContextSnapshot
import dev.nightjar.mast.context.state.ContextTiming
import dev.nightjar.mast.context.state.Disconnect
import dev.nightjar.mast.context.state.OwnChangeSource
import dev.nightjar.mast.context.state.OwnNetTypeChange
import dev.nightjar.mast.context.state.RejectInfo
import dev.nightjar.mast.context.state.RejectProtection
import dev.nightjar.mast.context.state.SignalSample
import dev.nightjar.mast.context.state.Stamped
import dev.nightjar.mast.core.api.model.detection.Familiarity
import dev.nightjar.mast.core.api.model.detection.NegotiatedAlgorithms
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.SecurityState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.zip.CRC32

/**
 * Turns a [ContextSnapshot] into bytes and back, for the file of one SIM slot.
 *
 * Layout: a magic number, a format version, the fields of the snapshot in a fixed order, and a
 * CRC-32 of all bytes before it. Big-endian, as [DataOutputStream] writes.
 *
 * The home network is never written: the snapshot leaves it out, and the format has no field for
 * it. [decode] returns null for any input that is not a whole, valid snapshot of this format: a
 * wrong magic number or version, a bad checksum, a short or long input, a list over its cap, an
 * enum value that this app version does not know, or a value that the record refuses. A record
 * that cannot be read starts empty, which reads as unknown, never as safe.
 */
internal object ContextSnapshotCodec {

    /** The largest encoded snapshot. Larger input is refused before it is parsed. */
    const val MAX_BYTES: Int = 64 * 1024

    private const val MAGIC: Int = 0x4E4A4358
    private const val VERSION: Int = 2
    private const val CHECKSUM_BYTES: Int = 4
    private const val MAX_CELL_KEY_BYTES: Int = 1024
    private const val MAX_TEXT_CHARS: Int = 64
    private const val ABSENT: Byte = 0
    private const val PRESENT: Byte = 1
    private const val NO_ENUM: Int = -1

    fun encode(snapshot: ContextSnapshot): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeByte(VERSION)
            out.writeLong(snapshot.savedWallMs)
            out.writeLong(snapshot.savedElapsedNs)
            writeRecord(out, snapshot.record)
            out.flush()
        }
        val body = bytes.toByteArray()
        val crc = CRC32().apply { update(body) }.value.toInt()
        return ByteArrayOutputStream(body.size + CHECKSUM_BYTES).also { all ->
            all.write(body)
            DataOutputStream(all).use { it.writeInt(crc) }
        }.toByteArray()
    }

    fun decode(bytes: ByteArray): ContextSnapshot? {
        if (bytes.size <= CHECKSUM_BYTES || bytes.size > MAX_BYTES) return null
        val bodySize = bytes.size - CHECKSUM_BYTES
        val crc = CRC32().apply { update(bytes, 0, bodySize) }.value.toInt()
        val stored = DataInputStream(ByteArrayInputStream(bytes, bodySize, CHECKSUM_BYTES)).use { it.readInt() }
        if (crc != stored) return null
        return try {
            DataInputStream(ByteArrayInputStream(bytes, 0, bodySize)).use { input ->
                if (input.readInt() != MAGIC) return null
                if (input.readUnsignedByte() != VERSION) return null
                val savedWallMs = input.readLong()
                val savedElapsedNs = input.readLong()
                val record = readRecord(input) ?: return null
                // Trailing bytes mean another layout: refuse them.
                if (input.available() != 0) return null
                ContextSnapshot(record, savedWallMs, savedElapsedNs)
            }
        } catch (_: Exception) {
            // Short input, a value that the record refuses, or any other read error.
            null
        }
    }

    private fun writeRecord(out: DataOutputStream, r: ContextRecord) {
        out.writeInt(r.sim.index)
        // There is no field for the home network.
        writeStamped(out, r.servingPlmn) {
            out.writeUTF(it.mcc)
            out.writeUTF(it.mnc)
        }
        writeStamped(out, r.netType) { out.writeInt(it.value) }
        writeStamped(out, r.cellKey) { writeCellKey(out, it) }
        writeStamped(out, r.tac) { out.writeLong(it) }
        writeStamped(out, r.arfcn) { out.writeInt(it) }
        writeStamped(out, r.band) { out.writeUTF(it.take(MAX_TEXT_CHARS)) }
        writeStamped(out, r.rsrpDbm) { out.writeInt(it) }
        writeStamped(out, r.sinrDb) { out.writeDouble(it) }
        writeStamped(out, r.roaming) { out.writeBoolean(it) }
        writeStamped(out, r.countryMcc) { out.writeUTF(it.take(MAX_TEXT_CHARS)) }
        writeStamped(out, r.twoGPresence) { out.writeUTF(it.id) }
        writeStamped(out, r.securityState) { out.writeInt(it.value) }
        val algorithms = r.algorithms.entries.take(ContextTiming.MAX_ALGORITHM_ENTRIES)
        out.writeInt(algorithms.size)
        for ((key, stamped) in algorithms) {
            out.writeInt(key.layer.value)
            out.writeInt(key.netType.value)
            out.writeInt(stamped.value.cipher?.value ?: NO_ENUM)
            out.writeInt(stamped.value.integrity?.value ?: NO_ENUM)
            out.writeLong(stamped.atNs)
            out.writeBoolean(stamped.stale)
        }
        writeStamped(out, r.registrationState) { out.writeInt(it.value) }
        writeNullable(out, r.lastReject) { reject ->
            writeNullable(out, reject.cause) { out.writeInt(it) }
            out.writeInt(reject.protection?.ordinal ?: NO_ENUM)
            out.writeInt(reject.procedure?.value ?: NO_ENUM)
            out.writeLong(reject.atNs)
        }
        val disconnects = r.disconnects.takeLast(ContextTiming.MAX_DISCONNECTS)
        out.writeInt(disconnects.size)
        for (disconnect in disconnects) writeDisconnect(out, disconnect)
        out.writeLong(r.droppedDisconnects)
        writeNullable(out, r.lastLongDisconnect) { writeDisconnect(out, it) }
        writeStamped(out, r.familiarity) {
            out.writeInt(it.cellDaysSeen)
            out.writeBoolean(it.familiarArea)
            out.writeBoolean(it.familiarWifiInRange)
        }
        val signals = r.signalHistory.takeLast(ContextTiming.MAX_SIGNAL_SAMPLES)
        out.writeInt(signals.size)
        for (sample in signals) {
            out.writeLong(sample.atNs)
            out.writeInt(sample.rsrpDbm)
            out.writeInt(sample.netType.value)
        }
        writeNullable(out, r.lastHighNetTypeLossNs) { out.writeLong(it) }
        val changes = r.ownNetTypeChanges.takeLast(ContextTiming.MAX_OWN_CHANGES)
        out.writeInt(changes.size)
        for (change in changes) {
            out.writeLong(change.atNs)
            out.writeUTF(change.source.name)
        }
        writeStamped(out, r.lastAttachTrigger) { out.writeUTF(it.name) }
        writeNullable(out, r.lastEventNs) { out.writeLong(it) }
    }

    /** Reads a record, or returns null when a value is not known to this app version. */
    private fun readRecord(input: DataInputStream): ContextRecord? {
        val index = input.readInt()
        if (index < 0) return null
        val servingPlmn = readStamped(input) { Plmn(input.readUTF(), input.readUTF()) } ?: return null
        val netType = readStamped(input) { NetType.fromValue(input.readInt()) } ?: return null
        val cellKey = readStamped(input) { readCellKey(input) } ?: return null
        val tac = readStamped(input) { input.readLong() } ?: return null
        val arfcn = readStamped(input) { input.readInt() } ?: return null
        val band = readStamped(input) { readText(input) } ?: return null
        val rsrp = readStamped(input) { input.readInt() } ?: return null
        val sinr = readStamped(input) { input.readDouble().takeIf { it.isFinite() } } ?: return null
        val roaming = readStamped(input) { input.readBoolean() } ?: return null
        val countryMcc = readStamped(input) { readText(input) } ?: return null
        val twoG = readStamped(input) { TwoGPresence.fromId(input.readUTF()) } ?: return null
        val security = readStamped(input) { SecurityState.fromValue(input.readInt()) } ?: return null
        val algorithms = readAlgorithms(input) ?: return null
        val registration = readStamped(input) { RegistrationState.State.fromValue(input.readInt()) } ?: return null
        val lastReject = readNullable(input) { readReject(input) } ?: return null
        val disconnectCount = input.readInt()
        if (disconnectCount !in 0..ContextTiming.MAX_DISCONNECTS) return null
        val disconnects = ArrayList<Disconnect>(disconnectCount)
        repeat(disconnectCount) { disconnects += readDisconnect(input) ?: return null }
        val droppedDisconnects = input.readLong().takeIf { it >= 0L } ?: return null
        val lastLongDisconnect = readNullable(input) { readDisconnect(input) } ?: return null
        val familiarity = readStamped(input) {
            Familiarity(
                cellDaysSeen = input.readInt(),
                familiarArea = input.readBoolean(),
                familiarWifiInRange = input.readBoolean(),
            )
        } ?: return null
        val signalCount = input.readInt()
        if (signalCount !in 0..ContextTiming.MAX_SIGNAL_SAMPLES) return null
        val signals = ArrayList<SignalSample>(signalCount)
        repeat(signalCount) {
            val atNs = input.readLong()
            val dbm = input.readInt()
            val type = NetType.fromValue(input.readInt()) ?: return null
            signals += SignalSample(atNs, dbm, type)
        }
        val lastHighLoss = readNullable(input) { input.readLong() } ?: return null
        val changeCount = input.readInt()
        if (changeCount !in 0..ContextTiming.MAX_OWN_CHANGES) return null
        val changes = ArrayList<OwnNetTypeChange>(changeCount)
        repeat(changeCount) {
            val atNs = input.readLong()
            val source = enumByName<OwnChangeSource>(input.readUTF()) ?: return null
            changes += OwnNetTypeChange(atNs, source)
        }
        val attach = readStamped(input) { enumByName<AttachTrigger>(input.readUTF()) } ?: return null
        val lastEvent = readNullable(input) { input.readLong() } ?: return null
        return ContextRecord(
            sim = SimSlot(index),
            homePlmn = null,
            servingPlmn = servingPlmn.value,
            netType = netType.value,
            cellKey = cellKey.value,
            tac = tac.value,
            arfcn = arfcn.value,
            band = band.value,
            rsrpDbm = rsrp.value,
            sinrDb = sinr.value,
            roaming = roaming.value,
            countryMcc = countryMcc.value,
            twoGPresence = twoG.value,
            securityState = security.value,
            algorithms = algorithms,
            registrationState = registration.value,
            lastReject = lastReject.value,
            disconnects = disconnects,
            droppedDisconnects = droppedDisconnects,
            lastLongDisconnect = lastLongDisconnect.value,
            familiarity = familiarity.value,
            signalHistory = signals,
            lastHighNetTypeLossNs = lastHighLoss.value,
            ownNetTypeChanges = changes,
            lastAttachTrigger = attach.value,
            lastEventNs = lastEvent.value,
        )
    }

    private inline fun <reified E : Enum<E>> enumByName(name: String): E? =
        enumValues<E>().firstOrNull { it.name == name }

    private fun readAlgorithms(input: DataInputStream): Map<AlgorithmKey, Stamped<NegotiatedAlgorithms>>? {
        val count = input.readInt()
        if (count !in 0..ContextTiming.MAX_ALGORITHM_ENTRIES) return null
        val map = LinkedHashMap<AlgorithmKey, Stamped<NegotiatedAlgorithms>>(count)
        repeat(count) {
            val layer = Layer.fromValue(input.readInt()) ?: return null
            val net = NetType.fromValue(input.readInt()) ?: return null
            val cipherValue = input.readInt()
            val cipher = when (cipherValue) {
                NO_ENUM -> null
                else -> CipherAlg.fromValue(cipherValue) ?: return null
            }
            val integrityValue = input.readInt()
            val integrity = when (integrityValue) {
                NO_ENUM -> null
                else -> IntegrityAlg.fromValue(integrityValue) ?: return null
            }
            val atNs = input.readLong()
            val stale = input.readBoolean()
            map[AlgorithmKey(layer, net)] = Stamped(NegotiatedAlgorithms(cipher, integrity), atNs, stale)
        }
        return map
    }

    private fun readReject(input: DataInputStream): RejectInfo? {
        val cause = readNullable(input) { input.readInt() } ?: return null
        val protectionOrdinal = input.readInt()
        val protection = when (protectionOrdinal) {
            NO_ENUM -> null
            else -> RejectProtection.entries.getOrNull(protectionOrdinal) ?: return null
        }
        val procedureValue = input.readInt()
        val procedure = when (procedureValue) {
            NO_ENUM -> null
            else -> RejectReceived.Procedure.fromValue(procedureValue) ?: return null
        }
        return RejectInfo(cause.value, protection, procedure, input.readLong())
    }

    private fun writeCellKey(out: DataOutputStream, key: CellKey) {
        val bytes = CellKey.ADAPTER.encode(key)
        require(bytes.size <= MAX_CELL_KEY_BYTES) { "A cell key is too large to save." }
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun readCellKey(input: DataInputStream): CellKey? {
        val size = input.readInt()
        if (size !in 0..MAX_CELL_KEY_BYTES) return null
        val bytes = ByteArray(size)
        input.readFully(bytes)
        return CellKey.ADAPTER.decode(bytes)
    }

    private fun readText(input: DataInputStream): String? = input.readUTF().takeIf { it.length <= MAX_TEXT_CHARS }

    private fun writeDisconnect(out: DataOutputStream, disconnect: Disconnect) {
        out.writeLong(disconnect.startNs)
        writeNullable(out, disconnect.endNs) { out.writeLong(it) }
    }

    private fun readDisconnect(input: DataInputStream): Disconnect? {
        val start = input.readLong()
        val end = readNullable(input) { input.readLong() } ?: return null
        return Disconnect(start, end.value)
    }

    private inline fun <T : Any> writeStamped(out: DataOutputStream, stamped: Stamped<T>?, writeValue: (T) -> Unit) {
        if (stamped == null) {
            out.writeByte(ABSENT.toInt())
            return
        }
        out.writeByte(PRESENT.toInt())
        writeValue(stamped.value)
        out.writeLong(stamped.atNs)
        out.writeBoolean(stamped.stale)
    }

    private inline fun <T : Any> writeNullable(out: DataOutputStream, value: T?, writeValue: (T) -> Unit) {
        if (value == null) {
            out.writeByte(ABSENT.toInt())
            return
        }
        out.writeByte(PRESENT.toInt())
        writeValue(value)
    }

    /**
     * A field that was read. [value] is null for an absent field. The read itself returns null
     * when the field holds a value that this app version does not know.
     */
    private class Field<out T>(val value: T)

    private inline fun <T : Any> readStamped(input: DataInputStream, readValue: () -> T?): Field<Stamped<T>?>? =
        when (input.readByte()) {
            ABSENT -> Field(null)
            PRESENT -> {
                val value = readValue()
                val atNs = input.readLong()
                val stale = input.readBoolean()
                value?.let { Field(Stamped(it, atNs, stale)) }
            }
            else -> null
        }

    private inline fun <T : Any> readNullable(input: DataInputStream, readValue: () -> T?): Field<T?>? =
        when (input.readByte()) {
            ABSENT -> Field(null)
            PRESENT -> readValue()?.let { Field(it) }
            else -> null
        }
}
