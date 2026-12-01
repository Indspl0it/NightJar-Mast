package dev.nightjar.mast.app.wiring.devexport

import dev.nightjar.mast.recorder.devexport.DevExportInfo
import dev.nightjar.mast.recorder.devexport.DevExportInfoSource
import dev.nightjar.mast.recorder.devexport.DevExportLock
import dev.nightjar.mast.recorder.devexport.DevExportLog
import dev.nightjar.mast.recorder.devexport.DevExportLogEntry
import dev.nightjar.mast.recorder.devexport.DevSlice
import dev.nightjar.mast.recorder.devexport.DevSliceSource
import dev.nightjar.mast.store.api.ExportRow
import dev.nightjar.mast.store.export.bundle.RawFileSource
import dev.nightjar.mast.store.export.redact.RedactionProfile
import kotlinx.coroutines.CancellationException

/**
 * The QMDL slices of a developer export, from the QMDL slice exporter of the store.
 *
 * The slices are always filtered: the SIM card and SIM manager frames are removed, also for an
 * unmasked export. Each slice gets its plain file name (`slice-<id>.qmdl`), without the `raw/`
 * folder of the evidence bundle.
 *
 * @param select gives the filtered slices of a window.
 */
class QmdlDevSliceSource(
    private val select: suspend (fromMs: Long, toMs: Long) -> List<RawFileSource>,
) : DevSliceSource {
    override suspend fun slices(fromMs: Long, toMs: Long): List<DevSlice> =
        select(fromMs, toMs).map { file -> DevSlice(file.path.substringAfterLast('/'), file.ts) { file.openStream() } }
}

/**
 * The manifest facts of a developer export. A fact that cannot be read is null: the modem build
 * when the modem does not answer, and the device profile, which the app does not read here. The
 * analyzer versions are not read here either, so the list is empty.
 */
class AppDevExportInfo(
    private val schemaVersion: Int,
    private val appVersion: () -> String,
    private val deviceModel: () -> String,
    private val modemBuild: suspend () -> String?,
    private val profile: () -> Pair<String, Int>? = { null },
) : DevExportInfoSource {
    override suspend fun info(): DevExportInfo {
        val matched = try {
            profile()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return build(matched)
    }

    private suspend fun build(matched: Pair<String, Int>?): DevExportInfo = DevExportInfo(
        schemaVersion = schemaVersion,
        appVersion = appVersion(),
        deviceModel = deviceModel(),
        modemBuild = try {
            modemBuild()?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        },
        profileId = matched?.first,
        profileVersion = matched?.second,
        analyzers = emptyMap(),
    )
}

/**
 * The app lock for an unmasked developer export.
 *
 * @param lockOn true when the app lock is on. Unknown counts as on.
 * @param freshAuth asks for a fresh authentication. Returns true when the user passed it.
 */
class AppDevExportLock(
    private val lockOn: () -> Boolean,
    private val freshAuth: suspend () -> Boolean,
) : DevExportLock {
    override suspend fun enabled(): Boolean = lockOn()

    override suspend fun authenticate(): Boolean = try {
        freshAuth()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}

/**
 * Records each developer export in the `exports` table. A masked export has the default redaction
 * value, an unmasked one the unredacted value. The zip can hold QMDL slices, so the row says that
 * it includes raw files.
 *
 * @param insert writes one row.
 */
class StoreDevExportLog(private val insert: suspend (ExportRow) -> Long) : DevExportLog {
    override suspend fun record(entry: DevExportLogEntry) {
        insert(
            ExportRow(
                tsMs = entry.atMs,
                kind = entry.kind,
                fromMs = entry.fromMs,
                toMs = entry.toMs,
                redaction = if (entry.redacted) RedactionProfile.DEFAULT.manifestValue else RedactionProfile.UNREDACTED.manifestValue,
                includesRaw = true,
                fileSha256 = entry.sha256,
                sizeBytes = entry.bytes,
            ),
        )
    }
}
