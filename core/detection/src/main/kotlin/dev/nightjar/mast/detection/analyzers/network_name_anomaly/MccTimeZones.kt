package dev.nightjar.mast.detection.analyzers.network_name_anomaly

/**
 * The UTC offsets that a network can send in a time zone update in one country. The time-jump
 * analyzer uses this table for its country check.
 *
 * @property mcc the mobile country code, 3 digits.
 * @property quarterHours every valid offset in quarter hours, daylight saving offsets included,
 *   because the network time zone field holds the offset with daylight saving applied.
 */
internal data class MccTimeZones(val mcc: String, val quarterHours: Set<Int>) {
    companion object {
        /** The valid offsets of [mcc], or null when the country is not in the table (not known). */
        fun of(mcc: String): MccTimeZones? = BY_MCC[mcc]

        /** The smallest offset that any country uses: UTC-12. */
        const val MIN_QUARTER_HOURS: Int = -48

        /** The largest offset that any country uses: UTC+14. */
        const val MAX_QUARTER_HOURS: Int = 56

        // Offsets in hours, written as "h" or "h:mm". Each entry lists standard and daylight
        // saving offsets. Countries with several zones list all of them. A country that changed
        // its offset in recent years keeps the old offset too, because old network software still
        // sends it. Sources: the IANA time zone database and ITU-T E.212 country codes.
        private val ENTRIES: List<Pair<List<String>, String>> = listOf(
            listOf("202") to "2 3", // Greece
            listOf("204", "206", "212", "213", "216", "218", "219", "220", "222", "228") to "1 2",
            listOf("230", "231", "232", "260", "262", "266", "270", "276", "278", "293") to "1 2",
            listOf("294", "295", "297", "238", "240", "242") to "1 2",
            listOf("208") to "1 2", // France (mainland)
            listOf("214") to "0 1 2", // Spain, Canary Islands
            listOf("226", "244", "246", "247", "248", "255", "259", "280", "284") to "2 3",
            listOf("234", "235", "272") to "0 1", // United Kingdom, Ireland
            listOf("250") to "2 3 4 5 6 7 8 9 10 11 12", // Russia
            listOf("257", "286") to "3", // Belarus, Turkey
            listOf("268") to "-1 0 1", // Portugal, Azores
            listOf("274") to "0", // Iceland
            listOf("282", "283") to "4", // Georgia, Armenia
            listOf("288") to "0 1", // Faroe Islands
            listOf("290") to "-4 -3 -2 -1 0", // Greenland
            listOf("302") to "-8 -7 -6 -5 -4 -3:30 -3 -2:30", // Canada
            listOf("308") to "-3 -2", // Saint Pierre and Miquelon
            listOf("310", "311", "312", "313", "314", "315", "316") to "-10 -9 -8 -7 -6 -5 -4 10", // United States
            listOf("330") to "-4", // Puerto Rico
            listOf("334") to "-8 -7 -6 -5", // Mexico
            listOf("338", "346") to "-5", // Jamaica, Cayman Islands
            listOf("340") to "-4 -3", // French Antilles, French Guiana
            listOf("342", "344", "348", "352", "354", "356", "358", "360", "362", "363") to "-4",
            listOf("365", "366", "370", "374") to "-4",
            listOf("350") to "-4 -3", // Bermuda
            listOf("364", "368", "372", "376") to "-5 -4", // Bahamas, Cuba, Haiti, Turks and Caicos
            listOf("400") to "4", // Azerbaijan
            listOf("401") to "5 6", // Kazakhstan
            listOf("402", "470") to "6", // Bhutan, Bangladesh
            listOf("404", "405", "406", "413") to "5:30", // India, Sri Lanka
            listOf("410", "434", "436", "438", "472") to "5",
            listOf("412") to "4:30", // Afghanistan
            listOf("414") to "6:30", // Myanmar
            listOf("415", "425", "602") to "2 3", // Lebanon, Israel and Palestine, Egypt
            listOf("416", "417") to "2 3", // Jordan, Syria
            listOf("418", "419", "420", "421", "426", "427") to "3",
            listOf("422", "424") to "4", // Oman, United Arab Emirates
            listOf("428") to "7 8", // Mongolia
            listOf("429") to "5:45", // Nepal
            listOf("432") to "3:30 4:30", // Iran
            listOf("437") to "6", // Kyrgyzstan
            listOf("440", "441", "450", "467") to "9", // Japan, South Korea, North Korea
            listOf("452", "456", "457", "520") to "7", // Vietnam, Cambodia, Laos, Thailand
            listOf("454", "455", "460", "461", "466", "502", "515", "525", "528") to "8",
            listOf("505") to "8 8:45 9:30 10 10:30 11", // Australia
            listOf("510") to "7 8 9", // Indonesia
            listOf("514", "552") to "9", // Timor-Leste, Palau
            listOf("530") to "12 12:45 13 13:45", // New Zealand, Chatham Islands
            listOf("536", "551") to "12", // Nauru, Marshall Islands
            listOf("537", "550") to "10 11", // Papua New Guinea, Micronesia
            listOf("539") to "13", // Tonga
            listOf("540", "541", "546") to "11", // Solomon Islands, Vanuatu, New Caledonia
            listOf("542") to "12 13", // Fiji
            listOf("544") to "-11", // American Samoa
            listOf("545") to "12 13 14", // Kiribati
            listOf("547") to "-10 -9:30 -9", // French Polynesia
            listOf("548") to "-10", // Cook Islands
            listOf("549") to "13 14", // Samoa
            listOf("603", "605", "614", "616", "621", "622", "623", "624", "627", "628") to "1",
            listOf("629", "631") to "1", // Congo, Angola
            listOf("604") to "0 1", // Morocco
            listOf("606", "634", "635", "642", "643", "645", "648", "650", "651", "652") to "2",
            listOf("653", "655") to "2", // Eswatini, South Africa
            listOf("607", "608", "609", "610", "611", "612", "613", "615", "618", "619") to "0",
            listOf("620", "626", "632") to "0", // Ghana, Sao Tome, Guinea-Bissau
            listOf("617", "633") to "4", // Mauritius, Seychelles
            listOf("625") to "-1", // Cape Verde
            listOf("630") to "1 2", // DR Congo
            listOf("636", "637", "638", "639", "640", "641", "646", "654", "657") to "3",
            listOf("647") to "3 4", // Reunion, Mayotte
            listOf("649") to "1 2", // Namibia
            listOf("659") to "2 3", // South Sudan
            listOf("702", "704", "706", "708", "710", "712") to "-6", // Central America
            listOf("714", "716", "732") to "-5", // Panama, Peru, Colombia
            listOf("722", "746", "748", "750") to "-3", // Argentina, Suriname, Uruguay, Falklands
            listOf("724") to "-5 -4 -3 -2", // Brazil
            listOf("730") to "-6 -5 -4 -3", // Chile, Easter Island
            listOf("734") to "-4:30 -4", // Venezuela
            listOf("736", "738") to "-4", // Bolivia, Guyana
            listOf("740") to "-6 -5", // Ecuador, Galapagos
            listOf("744") to "-4 -3", // Paraguay
        )

        private val BY_MCC: Map<String, MccTimeZones> = buildMap {
            for ((mccs, offsets) in ENTRIES) {
                val quarters = offsets.split(' ').filter { it.isNotEmpty() }.map(::toQuarterHours).toSet()
                for (mcc in mccs) {
                    // A code listed twice keeps both lists: the union is still valid.
                    val old = get(mcc)?.quarterHours.orEmpty()
                    put(mcc, MccTimeZones(mcc, old + quarters))
                }
            }
        }

        /** "5:30" to 22, "-3:30" to -14, "8" to 32. */
        private fun toQuarterHours(text: String): Int {
            val negative = text.startsWith("-")
            val parts = text.removePrefix("-").split(':')
            val hours = parts[0].toInt()
            val minutes = if (parts.size > 1) parts[1].toInt() else 0
            val quarters = hours * QUARTERS_PER_HOUR + minutes / MINUTES_PER_QUARTER
            return if (negative) -quarters else quarters
        }

        private const val QUARTERS_PER_HOUR = 4
        private const val MINUTES_PER_QUARTER = 15
    }
}
