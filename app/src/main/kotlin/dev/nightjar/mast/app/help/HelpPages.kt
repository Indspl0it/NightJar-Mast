package dev.nightjar.mast.app.help

/**
 * The help pages that ship in the APK, and how page names, asset paths and the repository links of
 * the docs map to each other.
 *
 * The build copies `docs/user/<name>.md` to the asset `help/user/<name>.md`, `docs/compat/matrix.md`
 * to `help/compat/matrix.md`, and each screenshot that a page links to `help/images/<repository path>`.
 * Only names on the list open. A name never becomes a free file path, so a page name from an intent
 * cannot read any other asset.
 */
object HelpPages {
    /** The page that opens when an intent names no page or an unknown one. */
    const val DEFAULT_PAGE: String = "install"

    /** The page name of the compatibility matrix. */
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

    /** The asset folder of the user guide. */
    const val USER_DIR: String = "help/user"

    /** The asset folder of the screenshots. */
    const val IMAGE_DIR: String = "help/images"

    /** The repository folder of the user guide, which the relative links in the pages start from. */
    private val USER_REPO_DIR = listOf("docs", "user")

    /** The longest link that the viewer reads. Longer links are not followed. */
    private const val MAX_LINK_LENGTH = 512

    /** True when [page] is a page that ships in the APK. */
    fun isKnown(page: String?): Boolean = page != null && page in ALL

    /** The asset path of [page], or null when the page does not ship in the APK. */
    fun assetFor(page: String): String? = when {
        page == COMPAT_MATRIX -> "help/compat/matrix.md"
        page in USER_PAGES -> "$USER_DIR/$page.md"
        else -> null
    }

    /**
     * The page that a link in a user guide page opens, or null when the link is not a bundled page.
     * A link such as `privacy.md`, `./privacy.md` or `privacy.md#app-lock` opens `privacy`. The link
     * to `../compat/matrix.md` opens the compatibility matrix.
     */
    fun pageForLink(target: String): String? {
        val path = repoPath(target) ?: return null
        return when {
            path == "docs/compat/matrix.md" -> COMPAT_MATRIX
            path.startsWith("docs/user/") && path.endsWith(".md") ->
                path.removePrefix("docs/user/").removeSuffix(".md").takeIf { it in USER_PAGES }
            else -> null
        }
    }

    /**
     * The asset path of an image that a user guide page links, or null when the link is not a
     * local PNG, JPEG or WebP file inside the repository. A web address never maps, so no image
     * loads from the network.
     */
    fun imageAssetFor(target: String): String? {
        val path = repoPath(target) ?: return null
        val lower = path.lowercase()
        val image = lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp")
        return if (image) "$IMAGE_DIR/$path" else null
    }

    /**
     * The repository path of [target], a link written in a page of `docs/user`. Returns null for a
     * web address, an absolute path, a path that leaves the repository, an empty path, a path with a
     * backslash or a control character, or a link that is too long. A fragment (`#part`) or a query is
     * dropped.
     */
    fun repoPath(target: String): String? {
        if (target.isEmpty() || target.length > MAX_LINK_LENGTH) return null
        if (target.any { it.isISOControl() || it == '\\' }) return null
        if (SCHEME.containsMatchIn(target) || target.startsWith("/")) return null
        val bare = target.substringBefore('#').substringBefore('?')
        if (bare.isEmpty()) return null
        val parts = ArrayDeque(USER_REPO_DIR)
        for (segment in bare.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (parts.isEmpty()) return null else parts.removeLast()
                else -> parts.addLast(segment)
            }
        }
        if (parts.isEmpty()) return null
        return parts.joinToString("/")
    }

    /** A URI scheme such as `https:`, `file:` or `content:`. */
    private val SCHEME = Regex("""^[A-Za-z][A-Za-z0-9+.\-]*:""")
}
