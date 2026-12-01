package dev.nightjar.mast.ui.map.cell

import android.content.Context
import dev.nightjar.mast.ui.map.R

/**
 * Carrier names by PLMN ("mcc-mnc"), from the bundled list `res/raw/plmn_names.csv`. The list is data:
 * a new carrier is a new line, not new code. A PLMN that is not in the list has no name, and the
 * screens then show the PLMN itself.
 */
internal class PlmnNames private constructor(private val names: Map<String, String>) {

    /** The carrier name of [plmn] ("mcc-mnc"), or null when the list has none. */
    fun nameOf(plmn: String?): String? = plmn?.let { names[normalise(it)] }

    companion object {
        /** Parses the list text: one "mcc-mnc,name" per line. A blank line, a comment line and a broken line are skipped. */
        fun parse(text: String): PlmnNames {
            val map = HashMap<String, String>()
            for (line in text.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val comma = trimmed.indexOf(',')
                if (comma <= 0) continue
                val key = normalise(trimmed.substring(0, comma))
                val name = trimmed.substring(comma + 1).trim()
                if (name.isEmpty() || !KEY.matches(key)) continue
                map.putIfAbsent(key, name)
            }
            return PlmnNames(map)
        }

        private val KEY = Regex("""\d{3}-\d{2,3}""")

        /** The key of "mcc-mnc" text: digits and one dash, an MNC of one digit gets a leading zero. */
        fun normalise(plmn: String): String {
            val parts = plmn.trim().split('-')
            if (parts.size != 2) return plmn.trim()
            val mnc = if (parts[1].length == 1) "0${parts[1]}" else parts[1]
            return "${parts[0]}-$mnc"
        }

        @Volatile
        private var cached: PlmnNames? = null

        /** The bundled list. It is read once. A list that cannot be read gives an empty one. */
        fun bundled(context: Context): PlmnNames {
            cached?.let { return it }
            val loaded = try {
                context.resources.openRawResource(R.raw.plmn_names).bufferedReader(Charsets.UTF_8).use { parse(it.readText()) }
            } catch (_: java.io.IOException) {
                PlmnNames(emptyMap())
            } catch (_: android.content.res.Resources.NotFoundException) {
                PlmnNames(emptyMap())
            }
            cached = loaded
            return loaded
        }
    }
}
