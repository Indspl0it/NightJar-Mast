package dev.nightjar.mast.app.wiring.places

import dev.nightjar.mast.policy.triggers.place.FilePlaceStore
import dev.nightjar.mast.policy.triggers.place.GeoPoint
import dev.nightjar.mast.policy.triggers.place.Outline
import dev.nightjar.mast.policy.triggers.place.Place
import dev.nightjar.mast.policy.triggers.place.PlaceTarget
import dev.nightjar.mast.ui.protect.rules.places.City
import dev.nightjar.mast.ui.protect.rules.places.CityArea
import dev.nightjar.mast.ui.protect.rules.places.CityIndex
import dev.nightjar.mast.ui.protect.rules.places.CityPlaceRequest
import dev.nightjar.mast.ui.protect.rules.places.CityPlaceWriter
import dev.nightjar.mast.ui.protect.rules.places.PlaceAddResult
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The boundary of a city from the downloaded map data. */
interface CityBoundarySource {
    /** The corners of the city boundary, or null when the map data has no boundary for [city]. */
    suspend fun boundaryOf(city: City): List<GeoPoint>?
}

/**
 * Boundaries of cities in GeoJSON files of the downloaded map data, one file for each city, in one
 * folder: `<country>-<region>-<name>.geojson` with the three parts in lower case ASCII and every run of
 * other characters turned into one dash (see [slug]). A file holds a Polygon, a MultiPolygon, a
 * Feature or a FeatureCollection; the outer ring with the largest area is the boundary. A missing,
 * too large or not valid file means there is no boundary. Nothing here makes a network request.
 */
class FileCityBoundarySource(
    private val folder: File,
    private val io: CoroutineDispatcher,
) : CityBoundarySource {

    override suspend fun boundaryOf(city: City): List<GeoPoint>? = withContext(io) {
        val file = File(folder, slug(city) + EXTENSION)
        try {
            when {
                !file.isFile -> null
                file.length() > MAX_BYTES -> null
                else -> parse(file.readText(Charsets.UTF_8))
            }
        } catch (_: IOException) {
            null
        }
    }

    companion object {
        const val EXTENSION: String = ".geojson"

        /** The largest boundary file that is read. */
        const val MAX_BYTES: Long = 8L * 1024 * 1024

        /** The file name part for [city]: country, region and name, joined by dashes. */
        fun slug(city: City): String =
            listOf(city.country, city.region, city.name)
                .joinToString("-") { part -> CityIndex.fold(part).replace(Regex("[^a-z0-9]+"), "-").trim('-') }
                .replace(Regex("-{2,}"), "-")

        /** The largest outer ring in [json] (GeoJSON), or null when there is none that makes a valid outline. */
        fun parse(json: String): List<GeoPoint>? {
            val rings = ArrayList<List<GeoPoint>>()
            try {
                collect(JSONObject(json), rings, depth = 0)
            } catch (_: JSONException) {
                return null
            }
            return rings
                .map { Outline.dropClosingCorner(it) }
                .filter { Outline.isValid(Outline.thin(it, Place.MAX_OUTLINE_POINTS)) }
                .maxByOrNull { Outline.areaM2(it) }
        }

        private fun collect(node: JSONObject, out: MutableList<List<GeoPoint>>, depth: Int) {
            if (depth > MAX_DEPTH) return
            when (node.optString("type")) {
                "FeatureCollection" -> node.optJSONArray("features")?.let { features ->
                    for (i in 0 until features.length()) features.optJSONObject(i)?.let { collect(it, out, depth + 1) }
                }
                "Feature" -> node.optJSONObject("geometry")?.let { collect(it, out, depth + 1) }
                "Polygon" -> node.optJSONArray("coordinates")?.let { outerRing(it)?.let(out::add) }
                "MultiPolygon" -> node.optJSONArray("coordinates")?.let { polygons ->
                    for (i in 0 until polygons.length()) polygons.optJSONArray(i)?.let { outerRing(it)?.let(out::add) }
                }
            }
        }

        /** The first ring of a polygon (the outer ring) as points, or null. GeoJSON order is longitude, latitude. */
        private fun outerRing(polygon: JSONArray): List<GeoPoint>? {
            val ring = polygon.optJSONArray(0) ?: return null
            val points = ArrayList<GeoPoint>(ring.length())
            for (i in 0 until ring.length()) {
                val pair = ring.optJSONArray(i) ?: return null
                if (pair.length() < 2) return null
                val lon = pair.optDouble(0, Double.NaN)
                val lat = pair.optDouble(1, Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) return null
                points += GeoPoint(lat, lon)
            }
            return points
        }

        private const val MAX_DEPTH = 4
    }
}

/**
 * Saves a city from the city search as a place in the place store of the place trigger. The place is
 * named after the city and marked as a city. With the boundary the place keeps the outline of the
 * city; with a radius it is a circle around the city centre.
 */
class StoreCityPlaceWriter(
    private val store: FilePlaceStore,
    private val boundaries: CityBoundarySource,
) : CityPlaceWriter {

    override suspend fun hasBoundary(city: City): Boolean = boundaries.boundaryOf(city) != null

    override suspend fun add(request: CityPlaceRequest): PlaceAddResult {
        val city = request.city
        val target = PlaceTarget.ToLevel(request.level)
        val name = Place.cleanName(city.name)
        val id = when (val area = request.area) {
            CityArea.Boundary -> {
                val ring = boundaries.boundaryOf(city) ?: return PlaceAddResult.NoBoundary
                // Checked before the store gives an ID, so a ring that is not valid never reaches the store.
                if (Place.withOutline(PROBE_ID, ring, target) == null) return PlaceAddResult.NoBoundary
                store.addWithFreeId { freeId ->
                    requireNotNull(Place.withOutline(freeId, ring, target, name = name, city = true)) { "The boundary is not valid." }
                }
            }
            is CityArea.Radius -> store.addWithFreeId { freeId ->
                Place(
                    id = freeId,
                    lat = city.lat,
                    lon = city.lon,
                    radiusM = area.metres.toDouble().coerceIn(Place.MIN_RADIUS_M, Place.MAX_RADIUS_M),
                    target = target,
                    enabled = true,
                    name = name,
                    city = true,
                )
            }
        }
        return if (id != null) PlaceAddResult.Saved(id) else PlaceAddResult.Full
    }

    private companion object {
        const val PROBE_ID = "probe"
    }
}
