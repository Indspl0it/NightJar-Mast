package dev.nightjar.mast.app.help

/**
 * The help pages and the web address of each one.
 *
 * The pages are on a website. A page opens at `<base>/<page>`, where the base is the build property
 * `nightjar.helpBaseUrl`. Only names on the list open. A name never becomes a free path, so a page
 * name from an intent cannot build any other address.
 */
object HelpPages {
    /** The page names that stay stable between releases. */
    const val COMPAT_MATRIX: String = "compat-matrix"

    /** The user guide pages, in reading order. */
    val USER_PAGES: List<String> = listOf(
        "install",
        "first-run",
        "status",
        "incidents",
        "protect",
        "lockdown",
        "safety",
        "export",
        "privacy",
        "self-tests",
        "troubleshooting",
        "glossary",
    )

    /** Every page that opens: the user guide and the compatibility matrix. */
    val ALL: List<String> = USER_PAGES + COMPAT_MATRIX

    /** The longest base address that is accepted. */
    private const val MAX_BASE_LENGTH = 512

    /** True when [page] is on the list. */
    fun isKnown(page: String?): Boolean = page != null && page in ALL

    /**
     * The normalised base address: [base] without surrounding blanks and without a trailing slash.
     * Returns null when it is blank, too long, has a blank or control character inside, or does not
     * start with `https://` or `http://` followed by a host.
     */
    fun normalisedBase(base: String?): String? {
        val trimmed = base?.trim()?.trimEnd('/') ?: return null
        if (trimmed.isEmpty() || trimmed.length > MAX_BASE_LENGTH) return null
        if (trimmed.any { it.isISOControl() || it.isWhitespace() || it == '\\' }) return null
        val host = when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed.substring("https://".length)
            trimmed.startsWith("http://", ignoreCase = true) -> trimmed.substring("http://".length)
            else -> return null
        }
        return trimmed.takeIf { host.isNotEmpty() && !host.startsWith("/") }
    }

    /**
     * The address of [page] on the site at [base], or null when the base is blank or not usable, or
     * the page is not on the list.
     */
    fun urlFor(base: String?, page: String?): String? {
        val root = normalisedBase(base) ?: return null
        if (!isKnown(page)) return null
        return "$root/$page"
    }
}
