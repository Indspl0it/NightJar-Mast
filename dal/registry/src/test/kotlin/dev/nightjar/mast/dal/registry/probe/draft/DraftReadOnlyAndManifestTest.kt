package dev.nightjar.mast.dal.registry.probe.draft

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Source checks for the draft code: it holds no write path, and its service is not exported.
 * Gradle runs unit tests in the module folder, so the paths are relative to it.
 */
class DraftReadOnlyAndManifestTest {

    private val sourceDir = File("src/main/kotlin/dev/nightjar/mast/dal/registry/probe/draft")
    private val manifest = File("src/main/AndroidManifest.xml")

    /** Text that would mean a write path, a raw process, a network socket or a file content read. */
    private val forbidden = listOf(
        "store.write(", "store.delete(", "Store.write", "Store.delete", "guardedWrite", "EfsRead", "ServiceRead",
        "PartitionBackup", "ExpectPrev", "TxnId", "Runtime.getRuntime", "ProcessBuilder", "java.net", "Socket",
        "store.read(", "store.stat(",
    )

    @Test
    fun `the draft code holds no write path`() {
        val files = sourceDir.listFiles { f -> f.name.endsWith(".kt") }.orEmpty()
        assertThat(files).isNotEmpty()
        for (file in files) {
            val code = file.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }
            for (token in forbidden) {
                assertWithMessage("${file.name} uses $token").that(code.filter { token in it }).isEmpty()
            }
        }
    }

    @Test
    fun `the only modem file store call is list`() {
        val walker = File(sourceDir, "EfsTreeWalker.kt").readText()

        assertThat(walker).contains("store.list(dir)")
        assertThat(Regex("store\\.(\\w+)\\(").findAll(walker).map { it.groupValues[1] }.toSet()).containsExactly("list")
    }

    @Test
    fun `the draft service is not exported and runs as a special-use foreground service`() {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val services = doc.getElementsByTagName("service")
        val service = (0 until services.length).map { services.item(it) as Element }
            .single { it.getAttributeNS(androidNs, "name").endsWith(".ProbeDraftService") }

        assertThat(service.getAttributeNS(androidNs, "name"))
            .isEqualTo("dev.nightjar.mast.dal.registry.probe.draft.ProbeDraftService")
        assertThat(service.getAttributeNS(androidNs, "exported")).isEqualTo("false")
        assertThat(service.getAttributeNS(androidNs, "foregroundServiceType")).isEqualTo("specialUse")
        assertThat(service.getAttributeNS(androidNs, "permission")).isEmpty()
        val permissions = doc.getElementsByTagName("uses-permission")
        val names = (0 until permissions.length)
            .map { (permissions.item(it) as Element).getAttributeNS(androidNs, "name") }
        assertThat(names).containsExactly(
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
        )
    }
}
