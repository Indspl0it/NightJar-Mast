package dev.nightjar.mast.dal.registry.compat

import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.dal.registry.resolve.FeatureMatrix

/**
 * One feature whose bundled cell and live cell do not say the same.
 *
 * @property featureId The feature id.
 * @property bundled The bundled cell, or null when the bundled row has no cell for the feature.
 * @property measured The live cell, or null when the live matrix has no row for the feature.
 */
data class CompatDifference(val featureId: String, val bundled: CompatCell?, val measured: CompatCell?)

/**
 * The compatibility view for this phone.
 *
 * @property profileId The profile in use, or null when none is selected.
 * @property measured The live registry matrix, as cells, by feature id.
 * @property bundled The generated row for [profileId], or null when the bundle has none.
 * @property differences The features where [bundled] and [measured] differ, by feature id. Empty
 *   when there is no bundled row.
 * @property bundleProblem Why the bundled matrix could not be read, or null.
 */
data class DeviceCompatibility(
    val profileId: String?,
    val measured: Map<String, CompatCell>,
    val bundled: CompatRow?,
    val differences: List<CompatDifference>,
    val bundleProblem: String?,
)

/**
 * The in-app compatibility matrix: the live registry matrix of this phone next to the row that the
 * build generated for its profile, so the screen can show where declared and measured differ.
 *
 * @param bundledBytes Reads the bundled asset [CompatJson.ASSET_PATH]. Null when it is absent.
 *   It may throw on I/O errors.
 * @param liveMatrix The current registry feature matrix.
 * @param statusOf The maturity of a feature, from its descriptor, or null when unknown.
 * @param profileId The id of the profile in use, or null.
 */
class CompatibilityMatrix(
    private val bundledBytes: () -> ByteArray?,
    private val liveMatrix: () -> FeatureMatrix,
    private val statusOf: (String) -> FeatureStatus?,
    private val profileId: () -> String?,
) {
    private val lock = Any()
    private var cached: Result<CompatMatrixFile?>? = null

    /** The live matrix plus the bundled row for this profile. Never throws for bad bundled data. */
    fun forThisDevice(): DeviceCompatibility {
        val id = profileId()
        val measured = liveMatrix().rows.associate { row ->
            row.featureId to CompatCells.fromResolution(row.resolution, statusOf(row.featureId))
        }
        val file = bundled()
        val problem = file.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
        val row = id?.let { pid -> file.getOrNull()?.rows?.firstOrNull { it.profileId == pid } }
        return DeviceCompatibility(
            profileId = id,
            measured = measured,
            bundled = row,
            differences = if (row == null) emptyList() else differences(row.cells, measured),
            bundleProblem = problem,
        )
    }

    /**
     * The probe report text for this phone, for `profiles/probe-reports/<profile>.json`, or null
     * when no profile is selected. It holds feature cells only, no phone or SIM identifier.
     */
    fun probeReport(): String? {
        val id = profileId() ?: return null
        val cells = liveMatrix().rows.associate { row ->
            row.featureId to CompatCells.fromResolution(row.resolution, statusOf(row.featureId))
        }
        return CompatJson.writeReport(id, cells)
    }

    /** The bundled file is read once. A failed read is kept too: the asset does not change at run time. */
    private fun bundled(): Result<CompatMatrixFile?> = synchronized(lock) {
        cached ?: read().also { cached = it }
    }

    private fun read(): Result<CompatMatrixFile?> = try {
        val bytes = bundledBytes()
        Result.success(bytes?.let { CompatJson.readMatrix(it) })
    } catch (e: IllegalArgumentException) {
        Result.failure(e)
    } catch (e: java.io.IOException) {
        Result.failure(e)
    } catch (e: SecurityException) {
        Result.failure(e)
    }

    companion object {
        /** The features where [bundled] and [measured] differ, sorted by feature id. */
        fun differences(bundled: Map<String, CompatCell>, measured: Map<String, CompatCell>): List<CompatDifference> =
            (bundled.keys + measured.keys).toSortedSet().mapNotNull { id ->
                val b = bundled[id]
                val m = measured[id]
                if (b != null && m != null && b.sameOutcome(m)) null else CompatDifference(id, b, m)
            }
    }
}
