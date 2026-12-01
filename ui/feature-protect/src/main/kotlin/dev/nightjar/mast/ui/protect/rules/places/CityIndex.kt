package dev.nightjar.mast.ui.protect.rules.places

import java.text.Normalizer
import java.util.Locale

/**
 * One city of the offline city list.
 *
 * @property name The name of the city.
 * @property region The state or region, or an empty text.
 * @property country The country name.
 * @property lat The latitude of the city centre.
 * @property lon The longitude of the city centre.
 * @property population The number of people, or 0 when not known.
 */
data class City(
    val name: String,
    val region: String,
    val country: String,
    val lat: Double,
    val lon: Double,
    val population: Long,
)

/** The radius that a city gets from its population, and the radius choices. Pure. */
object CityAreas {
    /** The radius choices in metres, from small to large. */
    val LADDER_M: List<Int> = listOf(5_000, 10_000, 15_000, 25_000, 50_000)

    /** The radius of a city by population: 15 km from 3 million, 10 km from 1 million, else 5 km. */
    fun defaultRadiusM(population: Long): Int = when {
        population >= 3_000_000L -> 15_000
        population >= 1_000_000L -> 10_000
        else -> 5_000
    }

    /** Three radius choices: the default radius of the city and the next two larger steps. */
    fun choicesM(population: Long): List<Int> {
        val start = LADDER_M.indexOf(defaultRadiusM(population)).coerceAtLeast(0)
        return LADDER_M.drop(start).take(3)
    }
}

/**
 * The offline list of cities, searched by name. The list is a data file in the app (see
 * [CityIndex.parse]); a search never leaves the phone.
 */
class CityIndex private constructor(private val entries: List<Entry>) {

    private class Entry(val city: City, val keys: List<String>)

    /** The number of cities in the list. */
    val size: Int get() = entries.size

    /**
     * The cities whose name, or another name of the city, starts with [query] or has a word that starts
     * with it. Whole-name matches come first, then names that start with the query, then the other
     * matches; within one group the larger city comes first. An empty or one-letter query gives nothing.
     */
    fun search(query: String, limit: Int = MAX_RESULTS): List<City> {
        val q = fold(query)
        if (q.length < MIN_QUERY || limit <= 0) return emptyList()
        val scored = ArrayList<Pair<Int, City>>()
        for (entry in entries) {
            var best = NO_MATCH
            for (key in entry.keys) {
                val rank = when {
                    key == q -> EXACT
                    key.startsWith(q) -> PREFIX
                    key.split(' ', '-', '\'').any { it.startsWith(q) } -> WORD
                    else -> NO_MATCH
                }
                if (rank < best) best = rank
            }
            if (best != NO_MATCH) scored += best to entry.city
        }
        return scored
            .sortedWith(compareBy<Pair<Int, City>> { it.first }.thenByDescending { it.second.population }.thenBy { it.second.name })
            .take(limit)
            .map { it.second }
    }

    companion object {
        const val MAX_RESULTS: Int = 20
        private const val MIN_QUERY = 2
        private const val EXACT = 0
        private const val PREFIX = 1
        private const val WORD = 2
        private const val NO_MATCH = Int.MAX_VALUE

        /** The empty list. */
        val EMPTY: CityIndex = CityIndex(emptyList())

        /**
         * Parses the list text: one city per line with tab-separated columns name, ASCII name, other
         * names (separated by "|"), region, country, latitude, longitude and population. A comment
         * line (starting with "#"), a blank line and a line that is not valid are skipped.
         */
        fun parse(text: String): CityIndex {
            val out = ArrayList<Entry>()
            for (line in text.lineSequence()) {
                if (line.isBlank() || line.startsWith("#")) continue
                val c = line.split('\t')
                if (c.size < COLUMNS) continue
                val lat = c[5].toDoubleOrNull() ?: continue
                val lon = c[6].toDoubleOrNull() ?: continue
                if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) continue
                val name = c[0].trim()
                if (name.isEmpty()) continue
                val city = City(name, c[3].trim(), c[4].trim(), lat, lon, c[7].trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L)
                val keys = buildList {
                    add(fold(name))
                    if (c[1].isNotBlank()) add(fold(c[1]))
                    c[2].split('|').filter { it.isNotBlank() }.forEach { add(fold(it)) }
                }.distinct()
                out += Entry(city, keys)
            }
            return CityIndex(out)
        }

        private const val COLUMNS = 8

        /** [text] in lower case, without accents, with one space between words. */
        fun fold(text: String): String =
            Normalizer.normalize(text.trim(), Normalizer.Form.NFD)
                .filterNot { Character.getType(it) == Character.NON_SPACING_MARK.toInt() }
                .lowercase(Locale.ROOT)
                .replace(Regex("\\s+"), " ")
    }
}
