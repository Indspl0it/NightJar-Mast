package dev.nightjar.mast.ui.surface.router

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Checks the module manifest: each exported component needs a permission that only the system
 * holds, so another app cannot start the router, bind the tile or send to the widget receiver.
 */
class SurfaceManifestTest {

    private val application: Element by lazy {
        val file = File(MANIFEST_PATH)
        check(file.isFile) { "Run the test from the module directory. Missing: ${file.absolutePath}" }
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val root = factory.newDocumentBuilder().parse(file).documentElement
        children(root, "application").single()
    }

    @Test
    fun routerCannotBeStartedByAnotherApp() {
        val router = component("activity", ".router.SurfaceRouterActivity")
        assertThat(attr(router, "exported")).isEqualTo("true")
        assertThat(attr(router, "permission")).isEqualTo(BIND_QUICK_SETTINGS_TILE)
    }

    @Test
    fun routerHasNoUiAndStaysOutOfRecents() {
        val router = component("activity", ".router.SurfaceRouterActivity")
        assertThat(attr(router, "excludeFromRecents")).isEqualTo("true")
        assertThat(attr(router, "noHistory")).isEqualTo("true")
        assertThat(attr(router, "taskAffinity")).isEqualTo("")
        assertThat(attr(router, "theme")).isEqualTo("@android:style/Theme.NoDisplay")
    }

    @Test
    fun routerAcceptsOnlyTheTilePreferencesActionAndNoLinks() {
        val router = component("activity", ".router.SurfaceRouterActivity")
        val filters = children(router, "intent-filter")
        assertThat(filters).hasSize(1)
        val actions = children(filters.single(), "action").map { attr(it, "name") }
        assertThat(actions).containsExactly("android.service.quicksettings.action.QS_TILE_PREFERENCES")
        assertThat(children(filters.single(), "data")).isEmpty()
    }

    @Test
    fun tileServiceIsBoundOnlyBySystemUiAndIsAnActiveTile() {
        val tile = component("service", ".tile.NightJarTileService")
        assertThat(attr(tile, "exported")).isEqualTo("true")
        assertThat(attr(tile, "permission")).isEqualTo(BIND_QUICK_SETTINGS_TILE)
        val actions = children(tile, "intent-filter")
            .flatMap { children(it, "action") }
            .map { attr(it, "name") }
        assertThat(actions).containsExactly("android.service.quicksettings.action.QS_TILE")
        val activeTile = children(tile, "meta-data").single { attr(it, "name") == ACTIVE_TILE }
        assertThat(attr(activeTile, "value")).isEqualTo("true")
    }

    @Test
    fun widgetReceiverAcceptsBroadcastsOnlyFromTheSystem() {
        val receiver = component("receiver", ".widget.NightJarWidgetReceiver")
        assertThat(attr(receiver, "exported")).isEqualTo("true")
        assertThat(attr(receiver, "permission")).isEqualTo("android.permission.BIND_APPWIDGET")
        val actions = children(receiver, "intent-filter")
            .flatMap { children(it, "action") }
            .map { attr(it, "name") }
        assertThat(actions).containsExactly("android.appwidget.action.APPWIDGET_UPDATE")
        val provider = children(receiver, "meta-data").single { attr(it, "name") == "android.appwidget.provider" }
        assertThat(attr(provider, "resource")).isEqualTo("@xml/nightjar_widget_info")
    }

    @Test
    fun everyExportedComponentNeedsAPermission() {
        val components = COMPONENT_TAGS.flatMap { children(application, it) }
        assertThat(components).isNotEmpty()
        components.filter { attr(it, "exported") == "true" }.forEach {
            assertThat(attr(it, "permission")).isNotEmpty()
        }
    }

    @Test
    fun everyComponentStatesExportedExplicitly() {
        COMPONENT_TAGS.flatMap { children(application, it) }.forEach {
            assertThat(attr(it, "exported")).isAnyOf("true", "false")
        }
    }

    @Test
    fun noComponentOfThisModuleClaimsTheDeepLinkScheme() {
        val schemes = COMPONENT_TAGS.flatMap { children(application, it) }
            .flatMap { children(it, "intent-filter") }
            .flatMap { children(it, "data") }
            .map { attr(it, "scheme") }
        assertThat(schemes).doesNotContain("nightjar-mast")
    }

    private fun component(tag: String, name: String): Element =
        children(application, tag).single { attr(it, "name") == name }

    private fun children(parent: Element, tag: String): List<Element> {
        val nodes = parent.childNodes
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }.filter { it.tagName == tag }
    }

    private fun attr(element: Element, name: String): String = element.getAttributeNS(ANDROID_NS, name)

    private companion object {
        const val MANIFEST_PATH = "src/main/AndroidManifest.xml"
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val BIND_QUICK_SETTINGS_TILE = "android.permission.BIND_QUICK_SETTINGS_TILE"
        const val ACTIVE_TILE = "android.service.quicksettings.ACTIVE_TILE"
        val COMPONENT_TAGS = listOf("activity", "activity-alias", "service", "receiver", "provider")
    }
}
