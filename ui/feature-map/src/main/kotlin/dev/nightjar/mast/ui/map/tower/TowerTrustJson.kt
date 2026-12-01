package dev.nightjar.mast.ui.map.tower

/**
 * The `trust` column of a `towers` row: a JSON object of trust stages. This reads and writes only
 * the user stage, `"user":"trusted"` or `"user":"untrusted"`, and the MNC digit stage that goes with
 * it, and keeps every other stage as it is. The user stage holds one choice at a time. Pure, for tests.
 */
object TowerTrustJson {
    private const val USER_KEY = "\"user\""
    private const val TRUSTED = "\"trusted\""
    private const val UNTRUSTED = "\"untrusted\""
    private val USER_STAGE = Regex("\"user\"\\s*:\\s*\"[^\"]*\"")
    private val USER_TRUSTED = Regex("\"user\"\\s*:\\s*\"trusted\"")
    private val USER_UNTRUSTED = Regex("\"user\"\\s*:\\s*\"untrusted\"")
    private const val MNC_DIGITS_KEY = "\"mnc_digits\""
    private val MNC_DIGITS_STAGE = Regex("\"mnc_digits\"\\s*:\\s*([23])")

    /** True when [trust] holds the user stage "trusted". */
    fun userTrusted(trust: String?): Boolean = trust != null && USER_TRUSTED.containsMatchIn(trust)

    /** The user's choice in [trust]. A missing or unknown user stage is [UserChoice.NONE]. */
    fun userChoice(trust: String?): UserChoice = when {
        userTrusted(trust) -> UserChoice.TRUSTED
        userUntrusted(trust) -> UserChoice.UNTRUSTED
        else -> UserChoice.NONE
    }

    /** True when [trust] holds the user stage "untrusted". */
    fun userUntrusted(trust: String?): Boolean = trust != null && USER_UNTRUSTED.containsMatchIn(trust)

    /**
     * [trust] with the user stage set to "trusted". A missing, blank or non-object value becomes
     * an object with only the user stage.
     */
    fun withUserTrusted(trust: String?): String = withUserStage(trust, TRUSTED)

    /** [trust] with the user stage set to "untrusted". It replaces a "trusted" choice. */
    fun withUserUntrusted(trust: String?): String = withUserStage(trust, UNTRUSTED)

    /**
     * The number of digits of the MNC that the user's mark was made on (2 or 3), or null when the
     * mark has none. The tower row keeps the MNC as a number, so a leading zero and the digit count
     * are lost; this stage keeps the count, so the mark names the same cell key as the tower screen.
     */
    fun mncDigits(trust: String?): Int? =
        trust?.let { MNC_DIGITS_STAGE.find(it)?.groupValues?.get(1)?.toIntOrNull() }

    /** [trust] with the MNC digit stage set to [digits] (2 or 3). Other stages stay. */
    fun withMncDigits(trust: String?, digits: Int): String {
        require(digits == 2 || digits == 3) { "An MNC has 2 or 3 digits." }
        return withStage(trust, MNC_DIGITS_STAGE, "$MNC_DIGITS_KEY:$digits")
    }

    private fun withUserStage(trust: String?, value: String): String = withStage(trust, USER_STAGE, "$USER_KEY:$value")

    private fun withStage(trust: String?, existing: Regex, stage: String): String {
        val text = trust?.trim().orEmpty()
        if (!text.startsWith("{") || !text.endsWith("}")) return "{$stage}"
        if (existing.containsMatchIn(text)) return existing.replace(text, stage)
        val inner = text.substring(1, text.length - 1).trim()
        return if (inner.isEmpty()) "{$stage}" else "{$stage,$inner}"
    }

    /**
     * [trust] without the user stage (either choice), so the user's choice is removed and every
     * other stage stays.
     * Null when no other stage is left, or when [trust] is not an object.
     */
    fun withoutUserTrusted(trust: String?): String? {
        val text = trust?.trim().orEmpty()
        if (!text.startsWith("{") || !text.endsWith("}")) return null
        val inner = text.substring(1, text.length - 1)
        // The MNC digit stage belongs to the user's mark, so it goes with the mark.
        val kept = splitStages(inner).filterNot {
            USER_STAGE.matchEntire(it.trim()) != null || MNC_DIGITS_STAGE.matchEntire(it.trim()) != null
        }
        return if (kept.isEmpty()) null else "{" + kept.joinToString(",") { it.trim() } + "}"
    }

    /** The top-level `"key":value` parts of an object body. A comma inside a string or a nested value stays. */
    private fun splitStages(inner: String): List<String> {
        val parts = ArrayList<String>()
        var depth = 0
        var inString = false
        var escaped = false
        val current = StringBuilder()
        for (c in inner) {
            when {
                escaped -> {
                    escaped = false
                    current.append(c)
                }
                inString && c == '\\' -> {
                    escaped = true
                    current.append(c)
                }
                c == '"' -> {
                    inString = !inString
                    current.append(c)
                }
                inString -> current.append(c)
                c == '{' || c == '[' -> {
                    depth++
                    current.append(c)
                }
                c == '}' || c == ']' -> {
                    depth--
                    current.append(c)
                }
                c == ',' && depth == 0 -> {
                    parts += current.toString()
                    current.clear()
                }
                else -> current.append(c)
            }
        }
        if (current.isNotBlank()) parts += current.toString()
        return parts.filter { it.isNotBlank() }
    }
}
