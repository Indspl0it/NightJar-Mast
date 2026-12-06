package dev.nightjar.mast.downloader.tiles.fetch

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.downloader.audit.AuditedRequests
import dev.nightjar.mast.downloader.audit.RequestBlockedException
import dev.nightjar.mast.downloader.leak.RunningTileJobs
import dev.nightjar.mast.downloader.model.DownloadTarget
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.downloader.model.TileBoxJob
import dev.nightjar.mast.downloader.tiles.plan.BoxKind
import dev.nightjar.mast.downloader.tiles.plan.BoxPlan
import dev.nightjar.mast.downloader.tiles.plan.BoxPlanner
import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import dev.nightjar.mast.downloader.tiles.plan.RequestPacer
import dev.nightjar.mast.downloader.tiles.plan.TileCoord
import dev.nightjar.mast.store.api.DataPackDao
import dev.nightjar.mast.store.api.DataPackRow
import dev.nightjar.mast.store.api.TileBoxRow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

/** The end state of one run of [TileFetchJob]. */
public sealed interface TileFetchResult {
    /** Every tile of the box is fetched or was empty at the source. The box is an active pack. */
    public data class Complete(val boxId: Long, val storedTiles: Int, val bytes: Long) : TileFetchResult

    /** The run stopped. The box keeps its stored tiles, and the next run resumes from them. */
    public data class Failed(val boxId: Long, val reason: FailReason, val doneTiles: Int) : TileFetchResult
}

/** Why a run stopped before the box was complete. */
public enum class FailReason {
    /** No `tile_boxes` row has the id. */
    NoSuchBox,

    /** The allow-list has no host or path for map tiles. */
    NotAllowed,

    /** The network failed or the server refused the request after every retry. */
    Network,

    /** A tile was larger than [TileFetchJob.MAX_TILE_BYTES]. The source is not trusted for this box. */
    TileTooLarge,

    /** The tile file could not be written. */
    Storage,

    /**
     * The box reached [TileFetchJob.maxBytes], the size limit of one download. The box is marked
     * partial and is not fetched again.
     */
    SizeLimit,

    /**
     * The tile host answered "not found" for the world tile (zoom 0), which every tile source has.
     * The tile path in the allow-list does not match the host, so the box is not stored as empty.
     */
    SourceMissing,
}

/**
 * Fetches every tile of one planned box into one MBTiles file under `tilesDir`. It never fetches
 * per viewport: the plan is the whole box, in shuffled order, paced by [RequestPacer]. Every URL
 * comes from the allow-list through [JobUrls], and every request goes through [client], which
 * holds the request auditor. A run that stops leaves the stored tiles in place; the next run skips
 * them, so an interrupted job resumes. Progress is kept in the `tile_boxes` row.
 *
 * The map style, fonts and sprites are bundled assets, so this job fetches tiles only.
 */
public class TileFetchJob(
    private val client: OkHttpClient,
    private val urls: JobUrls,
    private val dao: DataPackDao,
    private val tilesDir: File,
    private val sinkFactory: (File) -> TileSink = { MbTilesFile.open(it) },
    private val pacer: RequestPacer = RequestPacer(),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Where a run lists its box for the leak scanner, which allows only tiles of running boxes. */
    private val running: RunningTileJobs? = null,
    /** Most bytes one box may download: the tile host's limit for one offline download. */
    private val maxBytes: Long = BoxPlanner.MAX_BYTES_PER_DOWNLOAD,
    /** Takes one log line: fixed text, enums and counts only. It never gets a position or an identifier. */
    private val log: (String) -> Unit = { NjLog.i(TAG, it) },
) {

    /** Adds a `tile_boxes` row in the planned state for [plan] and returns its id. Nothing is fetched. */
    public suspend fun register(plan: BoxPlan): Long = dao.insertBox(
        TileBoxRow(
            west = plan.box.west,
            south = plan.box.south,
            east = plan.box.east,
            north = plan.box.north,
            zmin = plan.zooms.first,
            zmax = plan.zooms.last,
            kind = rowKind(plan.kind),
            cityKey = null,
            tileCount = plan.tileCount,
            state = STATE_PLANNED,
            createdMs = clock(),
        ),
    )

    /** The file that holds the tiles of box [boxId]. */
    public fun fileFor(boxId: Long): File = File(tilesDir, "box-$boxId.mbtiles")

    /**
     * Fetches the missing tiles of box [boxId]. Safe to call again after a failure or a cancel.
     * [onProgress] gets the count of finished tiles each time the progress is saved.
     */
    public suspend fun run(boxId: Long, onProgress: (Int) -> Unit = {}): TileFetchResult {
        val row = dao.box(boxId) ?: return TileFetchResult.Failed(boxId, FailReason.NoSuchBox, 0)
        val plan = planFor(row)
        val file = fileFor(boxId)
        val sink = try {
            withContext(io) { sinkFactory(file) }
        } catch (e: IOException) {
            return fail(row, FailReason.Storage, row.doneCount)
        } catch (e: RuntimeException) {
            return fail(row, FailReason.Storage, row.doneCount)
        }
        // The world tile is listed too: the leak scanner allows a tile only inside a running box.
        val worldToken = running?.addWorldTile()
        val token = running?.add(plan)
        try {
            return sink.use { fetchAll(row, plan, it, file, onProgress) }
        } finally {
            if (token != null) running?.remove(token)
            if (worldToken != null) running?.remove(worldToken)
        }
    }

    private suspend fun fetchAll(
        row: TileBoxRow,
        plan: BoxPlan,
        sink: TileSink,
        file: File,
        onProgress: (Int) -> Unit,
    ): TileFetchResult {
        var done = 0
        var current = row.copy(state = STATE_FETCHING)
        dao.updateBox(current)
        // Bytes of this download so far: the tiles a previous run stored, then each new body.
        var received = withContext(io) { MbTilesFile.sizeOnDisk(file) }
        try {
            withContext(io) { writeMetadata(sink, plan) }
            // The host is trusted once this box holds a real tile. Until then a "not found" answer
            // may mean a wrong tile path, so the first one is checked against the world tile.
            var hostVerified = withContext(io) { sink.tileCount() } > 0
            var notFound = 0
            val session = pacer.newSession(random)
            var lastOffset = -1L
            for (tile in plan.tiles) {
                if (withContext(io) { sink.has(tile) }) {
                    done++
                    continue
                }
                val offset = session.nextOffsetMs()
                if (lastOffset >= 0) sleep(offset - lastOffset)
                lastOffset = offset
                when (val outcome = fetchTile(tile)) {
                    is Outcome.Data -> {
                        if (received + outcome.bytes.size > maxBytes) return partial(current, done, file)
                        withContext(io) { sink.put(tile, outcome.bytes) }
                        received += outcome.bytes.size
                        hostVerified = true
                        done++
                    }

                    Outcome.Empty -> done++

                    Outcome.NotFound -> {
                        if (tile.z == WORLD_ZOOM) return sourceMissing(current, done, "world tile")
                        if (!hostVerified) {
                            val probe = probeHost()
                            if (probe != null) {
                                return if (probe == FailReason.SourceMissing) {
                                    sourceMissing(current, done, "probe")
                                } else {
                                    log("Tile probe stopped the box: $probe")
                                    fail(current, probe, done)
                                }
                            }
                            hostVerified = true
                            log("Tile host answers the world tile; not-found tiles count as empty")
                        }
                        notFound++
                        done++
                    }

                    is Outcome.Stop -> return fail(current, outcome.reason, done)
                }
                if (done % PROGRESS_EVERY == 0) {
                    current = current.copy(doneCount = done, bytes = MbTilesFile.sizeOnDisk(file))
                    dao.updateBox(current)
                    onProgress(done)
                }
            }
            log("Box fetched: $done tiles done, $notFound not found")
        } catch (e: CancellationException) {
            log("Box fetch cancelled at $done tiles")
            withContext(NonCancellable) { dao.updateBox(current.copy(state = STATE_PLANNED, doneCount = done)) }
            throw e
        } catch (e: IOException) {
            return fail(current, FailReason.Storage, done)
        } catch (e: RuntimeException) {
            return fail(current, FailReason.Storage, done)
        }
        val stored = withContext(io) {
            sink.checkpoint()
            sink.tileCount()
        }
        return complete(current, plan, file, done, stored)
    }

    private suspend fun complete(row: TileBoxRow, plan: BoxPlan, file: File, done: Int, stored: Int): TileFetchResult {
        val bytes = file.length()
        dao.updateBox(row.copy(state = STATE_COMPLETE, doneCount = done, bytes = bytes, lastUsedMs = clock()))
        val key = packKey(row.id)
        val previous = dao.packs(key)
        previous.filter { it.state == PACK_ACTIVE }.forEach { dao.setPackState(it.id, PACK_PREVIOUS) }
        val sha = withContext(io) { sha256(file) }
        dao.insertPack(
            DataPackRow(
                kind = plan.kind.dbValue,
                packKey = key,
                version = (previous.maxOfOrNull { it.version } ?: 0) + 1,
                sha256 = sha,
                sizeBytes = bytes,
                path = file.absolutePath,
                state = PACK_ACTIVE,
                installedMs = clock(),
            ),
        )
        return TileFetchResult.Complete(row.id, stored, bytes)
    }

    /** Stops the box at the size limit: it keeps its stored tiles and is not fetched again. */
    private suspend fun partial(row: TileBoxRow, done: Int, file: File): TileFetchResult {
        withContext(NonCancellable) {
            dao.updateBox(row.copy(state = STATE_PARTIAL, doneCount = done, bytes = MbTilesFile.sizeOnDisk(file)))
        }
        return TileFetchResult.Failed(row.id, FailReason.SizeLimit, done)
    }

    private suspend fun fail(row: TileBoxRow, reason: FailReason, done: Int): TileFetchResult {
        log("Box stopped: $reason at $done tiles")
        withContext(NonCancellable) { dao.updateBox(row.copy(state = STATE_FAILED, doneCount = done)) }
        return TileFetchResult.Failed(row.id, reason, done)
    }

    private suspend fun sourceMissing(row: TileBoxRow, done: Int, where: String): TileFetchResult {
        log("Tile host has no world tile ($where): the tile path does not match the host")
        return fail(row, FailReason.SourceMissing, done)
    }

    /**
     * One request for the world tile. Null: the host answered with a tile, so its tile path is right.
     * Otherwise the reason to stop the box. The world tile is never stored.
     */
    private suspend fun probeHost(): FailReason? = when (val outcome = fetchTile(TileCoord(WORLD_ZOOM, 0, 0))) {
        is Outcome.Data -> null
        Outcome.Empty, Outcome.NotFound -> FailReason.SourceMissing
        is Outcome.Stop -> outcome.reason
    }

    private sealed interface Outcome {
        class Data(val bytes: ByteArray) : Outcome
        data object Empty : Outcome

        /** HTTP 404: the host has no such tile. It is empty only when the host is known to be right. */
        data object NotFound : Outcome
        class Stop(val reason: FailReason) : Outcome
    }

    /**
     * One request for [tile]. A failure stops the box with [FailReason.Network]: there is no retry
     * and no backoff here. The box keeps its stored tiles and its state is failed, so the next run
     * of the box (an event: the fetch gate opens, a new place is planned, the app starts)
     * continues from the saved progress.
     */
    private suspend fun fetchTile(tile: TileCoord): Outcome {
        val job = TileBoxJob.of(tile.z, tile.x..tile.x, tile.y..tile.y) ?: return Outcome.Stop(FailReason.NotAllowed)
        val target = urls.targetsFor(job).singleOrNull() ?: return Outcome.Stop(FailReason.NotAllowed)
        return fetchOnce(target) ?: Outcome.Stop(FailReason.Network)
    }

    /** One request. Null means a network or server failure. */
    private suspend fun fetchOnce(target: DownloadTarget): Outcome? = withContext(io) {
        try {
            client.newCall(AuditedRequests.forTarget(target)).execute().use { response ->
                when {
                    response.code == HTTP_NO_CONTENT -> Outcome.Empty
                    response.code == HTTP_NOT_FOUND -> Outcome.NotFound
                    response.isSuccessful -> readBody(response.body?.source())
                    response.code == HTTP_TOO_MANY || response.code >= HTTP_SERVER_ERROR -> null
                    else -> Outcome.Stop(FailReason.Network)
                }
            }
        } catch (e: RequestBlockedException) {
            // The auditor refused the request (host, path or leak check). A retry sends the same
            // request again, so it is refused again: stop the box at once.
            Outcome.Stop(FailReason.NotAllowed)
        } catch (e: IOException) {
            null
        }
    }

    private fun readBody(source: okio.BufferedSource?): Outcome {
        if (source == null) return Outcome.Empty
        // Ask for one byte more than the cap, so a body that is too large is seen without reading it all.
        if (source.request(MAX_TILE_BYTES + 1L)) return Outcome.Stop(FailReason.TileTooLarge)
        val bytes = source.readByteArray()
        return if (bytes.isEmpty()) Outcome.Empty else Outcome.Data(bytes)
    }

    private fun writeMetadata(sink: TileSink, plan: BoxPlan) {
        val box = plan.box
        sink.putMetadata("name", "nightjar-${plan.kind.dbValue}")
        sink.putMetadata("format", "pbf")
        sink.putMetadata("type", "baselayer")
        sink.putMetadata("version", "1")
        sink.putMetadata("bounds", "${box.west},${box.south},${box.east},${box.north}")
        sink.putMetadata("minzoom", plan.zooms.first.toString())
        sink.putMetadata("maxzoom", plan.zooms.last.toString())
        sink.putMetadata("attribution", ATTRIBUTION)
    }

    private fun planFor(row: TileBoxRow): BoxPlan = BoxPlanner.planArea(
        kind = boxKind(row.kind),
        box = GeoBox(south = row.south, west = row.west, north = row.north, east = row.east),
        zooms = row.zmin..row.zmax,
        random = random,
    )

    public companion object {
        /**
         * Largest accepted tile body, after the HTTP client removed the transfer compression. Low
         * zoom vector tiles of a whole-planet source are large: a zoom 2 or 3 tile of the
         * OpenFreeMap planet is about 1.5 MB. A cap of 1 MB failed every box at those tiles, so no
         * map was ever stored. 4 MB leaves room for them and still stops a body that is not a tile.
         */
        public const val MAX_TILE_BYTES: Int = 4 shl 20

        public const val STATE_PLANNED: String = "planned"
        public const val STATE_FETCHING: String = "fetching"
        public const val STATE_COMPLETE: String = "complete"
        public const val STATE_FAILED: String = "failed"

        /** The box stopped at the size limit of one download. It is not fetched again. */
        public const val STATE_PARTIAL: String = "partial"

        internal const val PROGRESS_EVERY = 50
        private const val PACK_ACTIVE = "active"
        private const val PACK_PREVIOUS = "previous"
        private const val ROW_WIDE = "wide"
        private const val ROW_AUTO = "auto"
        private const val TAG = "NjTileFetch"
        private const val WORLD_ZOOM = 0
        private const val HTTP_NO_CONTENT = 204
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_TOO_MANY = 429
        private const val HTTP_SERVER_ERROR = 500

        /** The attribution that the tile host asks for. The map shows the same text. */
        public const val ATTRIBUTION: String = "OpenFreeMap © OpenMapTiles Data from OpenStreetMap"

        /** The `data_packs` key of box [boxId]. */
        public fun packKey(boxId: Long): String = "tiles:box:$boxId"

        internal fun rowKind(kind: BoxKind): String = when (kind) {
            BoxKind.TilesBox -> ROW_WIDE
            BoxKind.AutoBox -> ROW_AUTO
        }

        internal fun boxKind(rowKind: String): BoxKind = when (rowKind) {
            ROW_AUTO -> BoxKind.AutoBox
            else -> BoxKind.TilesBox
        }

        private fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private const val BUFFER_BYTES = 64 * 1024
    }
}
