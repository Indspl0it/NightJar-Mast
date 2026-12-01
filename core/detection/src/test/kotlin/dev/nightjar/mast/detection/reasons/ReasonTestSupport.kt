package dev.nightjar.mast.detection.reasons

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Reads the real analyzer descriptors and string files of this module, for the reason tests. */
internal object ReasonTestSupport {

    /** Every bundled analyzer descriptor. */
    val descriptors: List<AnalyzerDescriptor> by lazy {
        File("src/main/assets/analyzers").listFiles().orEmpty()
            .filter { it.name.endsWith(".yaml") }
            .sortedBy { it.name }
            .map { AnalyzerDescriptorYaml.decode(it.readText()) }
    }

    /** Every reason key that a bundled descriptor lists in its signals. */
    val signalReasons: Set<String> by lazy {
        descriptors.flatMap { d -> d.signals.map { it.key } }.toSet()
    }

    /** The text of every string resource of the module, by key, as the app shows it. */
    val strings: Map<String, String> by lazy {
        val factory = DocumentBuilderFactory.newInstance()
        val result = linkedMapOf<String, String>()
        for (file in File("src/main/res/values").listFiles().orEmpty().filter { it.name.endsWith(".xml") }) {
            val nodes = factory.newDocumentBuilder().parse(file).getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val node = nodes.item(i)
                val name = node.attributes.getNamedItem("name").nodeValue
                result[name] = node.textContent.replace("\\'", "'").replace("\\\"", "\"")
            }
        }
        result
    }

    /** A source over [strings]. */
    val source: ReasonStringSource = ReasonStringSource { strings[it] }

    /** The count of printf placeholders in [template], not counting `%%`. */
    fun placeholderCount(template: String): Int =
        Regex("%(?:[0-9]+\\$)?[-#+ 0,(]*[0-9]*(?:\\.[0-9]+)?[sSdfeEgG]").findAll(template).count()
}
