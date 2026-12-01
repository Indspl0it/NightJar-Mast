package dev.nightjar.mast.app.help

import android.content.Intent
import android.net.Uri

/**
 * Builds the intents that open help pages in the browser. It never opens a connection itself: the
 * browser does. A blank or unusable base address gives no pages and no intents, so every Help entry
 * point stays hidden.
 */
class HelpLoader(baseUrl: String?) {

    private val base: String? = HelpPages.normalisedBase(baseUrl)

    /** True when the build has a usable help address. */
    val available: Boolean get() = base != null

    /** The pages to list, in reading order. Empty when the help is not available. */
    fun pages(): List<String> = if (available) HelpPages.ALL else emptyList()

    /** The web address of [page], or null when the help is not available or the page is unknown. */
    fun urlFor(page: String?): String? = HelpPages.urlFor(base, page)

    /** The intent that opens [page] in the browser, or null when there is no address for it. */
    fun intentFor(page: String?): Intent? {
        val url = urlFor(page) ?: return null
        return Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
    }
}
