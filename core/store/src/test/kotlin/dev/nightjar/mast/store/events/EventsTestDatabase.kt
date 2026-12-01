package dev.nightjar.mast.store.events

import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.PinReason
import dev.nightjar.mast.store.api.PinRow
import dev.nightjar.mast.store.api.RawCodec
import dev.nightjar.mast.store.api.RawFrameRow
import dev.nightjar.mast.store.api.RawSliceRow
import dev.nightjar.mast.store.api.RawSliceState
import dev.nightjar.mast.store.api.SimRow
import dev.nightjar.mast.store.incidents.IncidentEntity
import org.robolectric.RuntimeEnvironment

/**
 * A test-only database with the core, events and raw-evidence tables. The incidents table is
 * present because slices, pins and pinned events refer to it. Tests write incident rows with SQL,
 * so they depend on the schema columns only.
 */
@Database(
    entities = [
        SchemaMetaEntity::class,
        SimEntity::class,
        EventEntity::class,
        RawFrameEntity::class,
        RawSliceEntity::class,
        PinEntity::class,
        PinnedEventEntity::class,
        IncidentEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class EventsTestDatabase : RoomDatabase() {
    abstract fun eventDao(): RoomEventDao

    abstract fun rawDao(): RoomRawDao

    abstract fun pinDao(): RoomPinDao

    /** Writes an incident row with the given id and the minimum schema columns. */
    fun insertIncident(id: Long) {
        openHelper.writableDatabase.execSQL(
            "INSERT INTO incidents (id, kind, verdict, verdict_max, verdict_pre_gate, state, signature_hash, " +
                "opened_ms, last_ms, fold_count, rule_version) " +
                "VALUES (?, 'forced_2g', 1, 1, 1, 'open', 'sig', 100, 200, 1, '1')",
            arrayOf<Any>(id),
        )
    }

    fun deleteIncident(id: Long) {
        openHelper.writableDatabase.execSQL("DELETE FROM incidents WHERE id = ?", arrayOf<Any>(id))
    }

    companion object {
        /** An in-memory database with foreign keys on, as in the production database. */
        fun create(): EventsTestDatabase =
            Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), EventsTestDatabase::class.java)
                .addCallback(
                    object : RoomDatabase.Callback() {
                        override fun onOpen(db: SupportSQLiteDatabase) {
                            db.execSQL("PRAGMA foreign_keys = ON")
                        }
                    },
                )
                .build()
    }
}

// Synthetic rows. Test network 001-01 only, no real identifiers.

internal fun sim(hash: String = "hash-a") =
    SimRow(iccidHash = hash, iccidTail = "0001", homePlmn = "001-01", chipColor = "sim_a", firstSeenMs = 0, lastSeenMs = 0)

internal fun event(
    seq: Long,
    tsMs: Long,
    simId: Long? = null,
    type: Int = 1,
    bootId: String = "boot-1",
    cellKey: String? = null,
) = EventRow(
    bootId = bootId,
    source = 1,
    seq = seq,
    tsElapsedNs = tsMs * 1_000_000,
    tsMs = tsMs,
    simId = simId,
    confidence = 0,
    backend = "qualcomm",
    type = type,
    schemaVersion = 1,
    payload = Blob.of(byteArrayOf(seq.toByte())),
    cellKey = cellKey,
)

internal fun frame(rawRef: Long, tsMs: Long, bootId: String = "boot-1") = RawFrameRow(
    bootId = bootId,
    rawRef = rawRef,
    tsMs = tsMs,
    codec = RawCodec.DIAG_HDLC,
    logCode = 0xB0C0,
    bytes = Blob.of(byteArrayOf(0x7E, rawRef.toByte(), 0x7E)),
)

internal fun slice(fromMs: Long, toMs: Long, sizeBytes: Long = 100, incidentId: Long? = null, createdMs: Long = toMs) =
    RawSliceRow(
        kind = "qmdl",
        fromMs = fromMs,
        toMs = toMs,
        fileName = "slice-$fromMs.bin",
        sizeBytes = sizeBytes,
        sha256 = "00".repeat(32),
        incidentId = incidentId,
        reason = if (incidentId == null) "on_demand" else "incident",
        state = RawSliceState.WRITING,
        createdMs = createdMs,
    )

internal fun pin(fromMs: Long, toMs: Long, incidentId: Long? = null, simId: Long? = null) = PinRow(
    incidentId = incidentId,
    fromMs = fromMs,
    toMs = toMs,
    simId = simId,
    reason = if (incidentId == null) PinReason.USER else PinReason.INCIDENT_WINDOW,
    createdMs = fromMs,
)
