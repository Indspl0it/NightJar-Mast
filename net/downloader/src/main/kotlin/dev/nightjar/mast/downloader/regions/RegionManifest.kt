package dev.nightjar.mast.downloader.regions

import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot

/** One map region of the manifest. Every value was checked by [RegionManifest.parse]. */
public class ManifestRegion internal constructor(
    public val id: String,
    public val name: String,
    public val country: String,
    public val bounds: GeoBox,
    /** The outer rings of the outline: each ring is a flat array of longitude, latitude pairs, closed. */
    internal val rings: List<DoubleArray>,
    /** The size of the file in bytes. */
    public val bytes: Long,
    /** The SHA-256 of the file as 64 lower-case hex digits. */
    public val sha256: String,
    /** The build of the file: 1 to 9 digits. */
    public val build: String,
    public val maxZoom: Int,
) {
    /** True when the point lies inside the outline. The bounds are a quick test first. */
    public fun contains(lat: Double, lon: Double): Boolean {
        if (!bounds.contains(lat, lon)) return false
        return rings.any { pointInRing(lon, lat, it) }
    }

    /** The distance in kilometres from the point to the outline. Zero inside. */
    public fun distanceKm(lat: Double, lon: Double): Double {
        if (contains(lat, lon)) return 0.0
        // A local flat projection around the point: exact enough for a border rule of 25 km.
        val kmPerDegLat = KM_PER_DEGREE
        val kmPerDegLon = KM_PER_DEGREE * cos(lat * PI / HALF_TURN_DEGREES).coerceAtLeast(MIN_COS)
        var best = Double.POSITIVE_INFINITY
        for (ring in rings) {
            var i = 0
            while (i + 3 < ring.size) {
                val ax = (ring[i] - lon) * kmPerDegLon
                val ay = (ring[i + 1] - lat) * kmPerDegLat
                val bx = (ring[i + 2] - lon) * kmPerDegLon
                val by = (ring[i + 3] - lat) * kmPerDegLat
                best = minOf(best, distanceToSegment(ax, ay, bx, by))
                i += 2
            }
        }
        return best
    }

    /** The rough area of the bounds, to pick the smaller of two overlapping regions. */
    internal val boundsArea: Double get() = (bounds.north - bounds.south) * (bounds.east - bounds.west)

    private companion object {
        const val KM_PER_DEGREE = 111.195
        const val HALF_TURN_DEGREES = 180.0
        const val MIN_COS = 0.01

        fun pointInRing(lon: Double, lat: Double, ring: DoubleArray): Boolean {
            var inside = false
            var i = 0
            while (i + 3 < ring.size) {
                val x1 = ring[i]
                val y1 = ring[i + 1]
                val x2 = ring[i + 2]
                val y2 = ring[i + 3]
                if ((y1 > lat) != (y2 > lat) && lon < x1 + (lat - y1) * (x2 - x1) / (y2 - y1)) inside = !inside
                i += 2
            }
            return inside
        }

        /** The distance from the origin to the segment a-b. */
        fun distanceToSegment(ax: Double, ay: Double, bx: Double, by: Double): Double {
            val dx = bx - ax
            val dy = by - ay
            val lengthSquared = dx * dx + dy * dy
            if (lengthSquared == 0.0) return hypot(ax, ay)
            val t = (-(ax * dx + ay * dy) / lengthSquared).coerceIn(0.0, 1.0)
            return hypot(ax + t * dx, ay + t * dy)
        }
    }
}

/** Why a manifest was not accepted. The log holds this name only. */
public enum class ManifestProblem {
    /** The manifest or its signature is larger than the limit. */
    TooLarge,

    /** The signature does not match the manifest, or the app has no usable public key. */
    BadSignature,

    /** The manifest is not valid JSON, or a field has the wrong type. */
    BadJson,

    /** The manifest has another schema number. */
    UnknownSchema,

    /** A value is outside its limit: an id, a size, a hash, a bound or an outline. */
    BadValue,
}

/** The result of [RegionManifest.parse]. */
public sealed interface ManifestResult {
    public data class Valid(val manifest: RegionManifest) : ManifestResult

    public data class Invalid(val problem: ManifestProblem) : ManifestResult
}

/**
 * The signed list of map regions. A manifest is accepted whole or not at all: one bad field
 * rejects it. The limits here are the limits of the host tool that writes the manifest.
 */
public class RegionManifest private constructor(
    /** The build of the manifest: digits. */
    public val build: String,
    public val regions: List<ManifestRegion>,
) {
    private val byId: Map<String, ManifestRegion> = regions.associateBy { it.id }

    /** The region with [id], or null. */
    public fun region(id: String): ManifestRegion? = byId[id]

    @Serializable
    private class Doc(val schema: Int, val build: String, val regions: List<RegionDoc>)

    @Serializable
    private class RegionDoc(
        val id: String,
        val name: String,
        val country: String,
        val bbox: List<Double>,
        val polygon: List<List<List<Double>>>,
        val bytes: Long,
        val sha256: String,
        val build: String,
        val maxzoom: Int,
        val path: String,
    )

    public companion object {
        public const val SCHEMA: Int = 1
        public const val MAX_MANIFEST_BYTES: Int = 8 * 1024 * 1024
        public const val SIGNATURE_BYTES: Int = 64
        public const val MAX_REGIONS: Int = 2000
        public const val MAX_NAME_CHARS: Int = 80
        public const val MAX_RINGS: Int = 256
        public const val MAX_POINTS_PER_REGION: Int = 50_000
        /** The most that one region file may be: the size limit of all region files, so a region that fits is never refused later. */
        public const val MAX_REGION_BYTES: Long = RegionMapController.DEFAULT_CAP_BYTES
        public const val MAX_ZOOM: Int = 15

        private val SLUG = Regex("[a-z0-9]([a-z0-9-]{0,46}[a-z0-9])?")
        private val BUILD = Regex("[0-9]{1,9}")
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val COUNTRY = Regex("[A-Z]{2}")
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Checks [signature] over the exact bytes of [manifest], then reads the manifest. The check
         * comes first: nothing is parsed from bytes that the key did not sign.
         */
        public fun parse(manifest: ByteArray, signature: ByteArray, key: PublicKey?): ManifestResult {
            if (manifest.size > MAX_MANIFEST_BYTES || signature.size > SIGNATURE_BYTES) {
                return ManifestResult.Invalid(ManifestProblem.TooLarge)
            }
            if (key == null || !verify(key, manifest, signature)) {
                return ManifestResult.Invalid(ManifestProblem.BadSignature)
            }
            val doc = try {
                json.decodeFromString(Doc.serializer(), manifest.toString(Charsets.UTF_8))
            } catch (e: kotlinx.serialization.SerializationException) {
                return ManifestResult.Invalid(ManifestProblem.BadJson)
            } catch (e: IllegalArgumentException) {
                return ManifestResult.Invalid(ManifestProblem.BadJson)
            }
            if (doc.schema != SCHEMA) return ManifestResult.Invalid(ManifestProblem.UnknownSchema)
            if (!BUILD.matches(doc.build) || doc.regions.isEmpty() || doc.regions.size > MAX_REGIONS) {
                return ManifestResult.Invalid(ManifestProblem.BadValue)
            }
            val seen = HashSet<String>()
            val regions = ArrayList<ManifestRegion>(doc.regions.size)
            for (entry in doc.regions) {
                val region = regionOf(entry) ?: return ManifestResult.Invalid(ManifestProblem.BadValue)
                if (!seen.add(region.id)) return ManifestResult.Invalid(ManifestProblem.BadValue)
                regions += region
            }
            return ManifestResult.Valid(RegionManifest(doc.build, regions))
        }

        /** The Ed25519 public key of [spkiBase64] (X.509 SubjectPublicKeyInfo, base64), or null when it is not usable. */
        public fun publicKey(spkiBase64: String): PublicKey? = try {
            val der = Base64.getMimeDecoder().decode(spkiBase64.trim())
            KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(der))
        } catch (e: java.security.GeneralSecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }

        private fun verify(key: PublicKey, data: ByteArray, signature: ByteArray): Boolean = try {
            Signature.getInstance("Ed25519").run {
                initVerify(key)
                update(data)
                verify(signature)
            }
        } catch (e: java.security.GeneralSecurityException) {
            false
        }

        @Suppress("CyclomaticComplexMethod", "ReturnCount")
        private fun regionOf(entry: RegionDoc): ManifestRegion? {
            if (!SLUG.matches(entry.id) || !BUILD.matches(entry.build) || !COUNTRY.matches(entry.country)) return null
            if (entry.name.isBlank() || entry.name.length > MAX_NAME_CHARS) return null
            if (entry.bytes <= 0 || entry.bytes > MAX_REGION_BYTES || !SHA256.matches(entry.sha256)) return null
            if (entry.maxzoom !in 0..MAX_ZOOM) return null
            if (entry.path != "regions/${entry.id}/${entry.build}.pmtiles") return null
            if (entry.bbox.size != 4 || entry.bbox.any { !it.isFinite() }) return null
            val (west, south, east, north) = entry.bbox
            if (west < -180.0 || east > 180.0 || south < -90.0 || north > 90.0 || west > east || south > north) return null
            if (entry.polygon.isEmpty() || entry.polygon.size > MAX_RINGS) return null
            var points = 0
            val rings = ArrayList<DoubleArray>(entry.polygon.size)
            for (ring in entry.polygon) {
                if (ring.size < 4) return null
                points += ring.size
                if (points > MAX_POINTS_PER_REGION) return null
                val flat = DoubleArray(ring.size * 2)
                for ((i, point) in ring.withIndex()) {
                    if (point.size != 2) return null
                    val lon = point[0]
                    val lat = point[1]
                    if (!lon.isFinite() || !lat.isFinite()) return null
                    if (lon < west || lon > east || lat < south || lat > north) return null
                    flat[i * 2] = lon
                    flat[i * 2 + 1] = lat
                }
                if (flat[0] != flat[flat.size - 2] || flat[1] != flat[flat.size - 1]) return null
                rings += flat
            }
            return ManifestRegion(
                id = entry.id,
                name = entry.name,
                country = entry.country,
                bounds = GeoBox(south = south, west = west, north = north, east = east),
                rings = rings,
                bytes = entry.bytes,
                sha256 = entry.sha256,
                build = entry.build,
                maxZoom = entry.maxzoom,
            )
        }
    }
}
