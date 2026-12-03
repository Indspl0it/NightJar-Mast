package dev.nightjar.mast.store.publicdata

import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import org.robolectric.RuntimeEnvironment
import dev.nightjar.mast.store.api.DataPackRow
import dev.nightjar.mast.store.api.DownloadRow
import dev.nightjar.mast.store.api.MapRegionRow
import dev.nightjar.mast.store.api.TileBoxRow
import dev.nightjar.mast.store.api.TowerRow

/** A test-only database with the public-data tables. */
@Database(
    entities = [
        TowerPackEntity::class,
        TowerEntity::class,
        DataPackEntity::class,
        TileBoxEntity::class,
        MapRegionEntity::class,
        DownloadEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class PublicDataTestDatabase : RoomDatabase() {
    abstract fun towerDao(): RoomTowerDao

    abstract fun dataPackDao(): RoomDataPackDao

    abstract fun mapRegionDao(): RoomMapRegionDao

    abstract fun downloadLogDao(): RoomDownloadLogDao

    /** Writes a withdrawn tower pack row with SQL, so a test can check the pack foreign key. */
    fun insertTowerPack(id: Long) {
        openHelper.writableDatabase.execSQL(
            "INSERT INTO tower_packs (id, source, mcc, version, row_count, sha256, state, imported_ms) " +
                "VALUES (?, 'operator', 1, '2025-01-01', 0, 'sha', 'active', 100)",
            arrayOf<Any>(id),
        )
    }

    companion object {
        /** An in-memory database with foreign keys on, as in the production database. */
        fun create(): PublicDataTestDatabase =
            Room.inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(),
                PublicDataTestDatabase::class.java,
            )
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

// Synthetic rows. Test network 001-01 only, no real identifiers or places.

internal fun tower(
    cid: Long,
    radio: String = "lte",
    area: Long = 100,
    lat: Double? = 10.0,
    lon: Double? = 20.0,
    source: String = TowerRow.SOURCE_OWN,
) = TowerRow(
    radio = radio,
    mcc = 1,
    mnc = 1,
    area = area,
    cid = cid,
    source = source,
    lat = lat,
    lon = lon,
    rangeM = 500,
    samples = 3,
    firstSeenMs = 1_000,
    lastSeenMs = 2_000,
    trust = "{\"seen_before\":true}",
)

internal fun dataPack(key: String = "tiles:box:1", version: Int = 1, state: String = "active") = DataPackRow(
    kind = "tiles_box",
    packKey = key,
    version = version,
    sha256 = "00".repeat(32),
    sizeBytes = 1_024,
    path = "packs/$key/$version",
    state = state,
    installedMs = 5_000,
)

internal fun box(state: String = "planned", west: Double = 10.0) = TileBoxRow(
    west = west,
    south = 20.0,
    east = west + 0.5,
    north = 20.5,
    zmin = 8,
    zmax = 14,
    kind = "wide",
    tileCount = 100,
    state = state,
    createdMs = 7_000,
)

internal fun mapRegion(
    id: String = "in-karnataka",
    build: String = "20261201",
    state: String = MapRegionRow.STATE_PENDING,
) = MapRegionRow(
    id = id,
    build = build,
    name = "Karnataka",
    country = "IN",
    west = 74.0,
    south = 11.5,
    east = 78.5,
    north = 18.5,
    bytes = 1_000,
    sha256 = "ab".repeat(32),
    state = state,
    createdMs = 9_000,
    fileName = "$build.pmtiles",
)

internal fun download(tsMs: Long, jobId: String = "job-1") = DownloadRow(
    tsMs = tsMs,
    jobId = jobId,
    purpose = "tiles",
    host = "tiles.example.test",
    path = "/12/1/2.png",
    bytesIn = 2_048,
    status = 200,
    durationMs = 40,
    regionBox = "10.0,20.0,10.5,20.5",
)
