package dev.nightjar.mast.downloader.regions

/** A position that the app already has, for the map. The accuracy is in metres. */
public class RegionFix(public val lat: Double, public val lon: Double, public val accuracyMetres: Double)

/** The answer of [RegionLocator.locate]. */
public sealed interface LocatedRegion {
    /** The position lies inside the outline of [region]. */
    public data class Inside(val region: ManifestRegion) : LocatedRegion

    /** The position lies on a border or at sea, and [region] is the nearest outline within [RegionLocator.BORDER_KM]. */
    public data class Near(val region: ManifestRegion, val distanceKm: Double) : LocatedRegion

    /** No outline holds the position or lies near it (open sea, or a place with no region in the manifest). */
    public data object None : LocatedRegion

    /** The position cannot be used: it is not a position, or its accuracy is worse than [RegionLocator.MAX_ACCURACY_METRES]. */
    public data object Ignored : LocatedRegion
}

/**
 * Finds the region of a position, fully offline, from a verified [RegionManifest].
 *
 * - A fix with an accuracy above 2 km is ignored: it could name the wrong region.
 * - A bounds test comes before the outline test, so most regions cost one comparison.
 * - Inside two outlines (overlapping borders), the region with the smaller bounds wins, then the id.
 * - On a border or at sea, the nearest outline within 25 km wins.
 */
public class RegionLocator(private val manifest: RegionManifest) {

    /** The region of [fix]. */
    public fun locate(fix: RegionFix): LocatedRegion {
        if (!isUsable(fix)) return LocatedRegion.Ignored

        val inside = manifest.regions.filter { it.contains(fix.lat, fix.lon) }
            .minWithOrNull(compareBy<ManifestRegion>({ it.boundsArea }, { it.id }))
        if (inside != null) return LocatedRegion.Inside(inside)

        // Only regions whose bounds reach within the border distance can hold an outline that near.
        val margin = BORDER_KM / KM_PER_DEGREE
        var nearest: ManifestRegion? = null
        var nearestKm = Double.POSITIVE_INFINITY
        for (region in manifest.regions) {
            val b = region.bounds
            if (fix.lat < b.south - margin || fix.lat > b.north + margin) continue
            if (fix.lon < b.west - margin * lonScale(fix.lat) || fix.lon > b.east + margin * lonScale(fix.lat)) continue
            val km = region.distanceKm(fix.lat, fix.lon)
            if (km < nearestKm || (km == nearestKm && nearest != null && region.id < nearest.id)) {
                nearest = region
                nearestKm = km
            }
        }
        return if (nearest != null && nearestKm <= BORDER_KM) LocatedRegion.Near(nearest, nearestKm) else LocatedRegion.None
    }

    private fun lonScale(lat: Double): Double =
        1.0 / Math.cos(Math.toRadians(lat)).coerceAtLeast(MIN_COS)

    public companion object {
        /** True when [fix] is a position with an accuracy that names a region. */
        public fun isUsable(fix: RegionFix): Boolean =
            fix.lat.isFinite() && fix.lon.isFinite() && fix.accuracyMetres.isFinite() &&
                fix.lat in -MAX_LAT..MAX_LAT && fix.lon in -MAX_LON..MAX_LON &&
                fix.accuracyMetres <= MAX_ACCURACY_METRES

        /** A fix with a worse accuracy is ignored. */
        public const val MAX_ACCURACY_METRES: Double = 2_000.0

        /** The distance from an outline within which a position on a border or at sea still counts as that region. */
        public const val BORDER_KM: Double = 25.0

        private const val KM_PER_DEGREE = 111.195
        private const val MAX_LAT = 90.0
        private const val MAX_LON = 180.0
        private const val MIN_COS = 0.01
    }
}
