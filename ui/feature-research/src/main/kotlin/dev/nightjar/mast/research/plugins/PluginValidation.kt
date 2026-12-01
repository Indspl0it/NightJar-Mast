package dev.nightjar.mast.research.plugins

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorException
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog

/**
 * One problem in a plug-in file.
 *
 * @property line The 1-based line of the problem, or null when it has no place in the file.
 * @property path The YAML path of the field, or empty for the whole file.
 * @property message The checker message, in English.
 */
data class PluginProblem(val line: Int?, val path: String, val message: String)

/** The result of checking a plug-in file. */
sealed interface PluginCheck {
    data class Valid(val descriptor: AnalyzerDescriptor) : PluginCheck

    data class Invalid(val problems: List<PluginProblem>) : PluginCheck
}

/** The longest plug-in file accepted, in characters. */
const val MAX_PLUGIN_CHARS: Int = 256 * 1024

private val LINE_IN_MESSAGE = Regex("""\bline (\d+)""", RegexOption.IGNORE_CASE)

/**
 * Checks a plug-in file: the descriptor schema and rules (known event types, guard expressions,
 * budgets), then the plug-in rules: every capability ID is in the catalog, and the file names no
 * Kotlin class, because a plug-in is data only. It never throws.
 */
fun checkPlugin(text: String): PluginCheck {
    if (text.length > MAX_PLUGIN_CHARS) {
        return PluginCheck.Invalid(listOf(PluginProblem(null, "", "The file is larger than 256 KB.")))
    }
    if (text.isBlank()) return PluginCheck.Invalid(listOf(PluginProblem(null, "", "The file is empty.")))
    val descriptor = try {
        AnalyzerDescriptorYaml.decode(text)
    } catch (e: AnalyzerDescriptorException) {
        val problems = e.problems.map { PluginProblem(lineOf(text, it.path, it.message), it.path, it.message) }
        return PluginCheck.Invalid(problems)
    } catch (e: IllegalArgumentException) {
        return PluginCheck.Invalid(listOf(PluginProblem(null, "", e.message.orEmpty())))
    } catch (e: IllegalStateException) {
        return PluginCheck.Invalid(listOf(PluginProblem(null, "", e.message.orEmpty())))
    }
    val problems = mutableListOf<PluginProblem>()
    fun add(path: String, message: String) {
        problems += PluginProblem(lineOf(text, path, message), path, message)
    }
    descriptor.requires.all.forEach { id ->
        if (id !in CapabilityCatalog.ids) add("requires.all", "\"${id.value}\" is not a known capability ID.")
    }
    descriptor.requires.any.forEach { id ->
        if (id !in CapabilityCatalog.ids) add("requires.any", "\"${id.value}\" is not a known capability ID.")
    }
    descriptor.optional.forEach { id ->
        if (id !in CapabilityCatalog.ids) add("optional", "\"${id.value}\" is not a known capability ID.")
    }
    if (!FilePluginStore.PLUGIN_ID.matches(descriptor.id)) {
        add("id", "A plug-in ID has at most 64 characters: lower-case letters, digits and underscores.")
    }
    if (descriptor.implementation != null) {
        add("implementation", "A plug-in cannot name a Kotlin class. Remove the implementation field.")
    }
    return if (problems.isEmpty()) PluginCheck.Valid(descriptor) else PluginCheck.Invalid(problems)
}

/**
 * The 1-based line of the YAML [path] (for example `signals[1].raw`) in [text], or the line that
 * [message] names. Block-style keys and list items get their own line; a flow-style value
 * (`{ ... }` or `[ ... ]`) maps to the line of its key or item. When the full path has no line, the
 * nearest parent path is used. Null when nothing is found.
 */
fun lineOf(text: String, path: String, message: String = ""): Int? {
    val index = yamlLineIndex(text)
    var key = path.trim()
    while (key.isNotEmpty() && key != "<root>") {
        index[key]?.let { return it + 1 }
        val cut = maxOf(key.lastIndexOf('.'), key.lastIndexOf('['))
        if (cut <= 0) break
        key = key.substring(0, cut)
    }
    if (key.isNotEmpty()) index[key]?.let { return it + 1 }
    return LINE_IN_MESSAGE.find(message)?.groupValues?.get(1)?.toIntOrNull()
}

private class Frame(val indent: Int, val path: String, val awaitsBlock: Boolean)

private val KEY = Regex("""^["']?([A-Za-z_][A-Za-z0-9_]*)["']?\s*:(\s|$)""")

/** Maps each block-style path of [text] to its 0-based line. The first line of a path wins. */
internal fun yamlLineIndex(text: String): Map<String, Int> {
    val out = HashMap<String, Int>()
    val stack = ArrayDeque<Frame>()
    val counters = HashMap<String, Int>()
    text.lines().forEachIndexed { i, line ->
        val trimmed = line.trimStart(' ')
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("---")) return@forEachIndexed
        val indent = line.length - trimmed.length
        var body = trimmed
        val item = body == "-" || body.startsWith("- ")
        while (stack.isNotEmpty() && stack.last().indent >= indent) {
            // A list may sit at the same indent as its key.
            if (item && stack.last().indent == indent && stack.last().awaitsBlock) break
            stack.removeLast()
        }
        var pos = indent
        while (body == "-" || body.startsWith("- ")) {
            val parent = stack.lastOrNull()?.path.orEmpty()
            val n = counters[parent] ?: 0
            counters[parent] = n + 1
            val itemPath = "$parent[$n]"
            out.putIfAbsent(itemPath, i)
            stack.addLast(Frame(pos, itemPath, awaitsBlock = false))
            val rest = body.drop(1)
            val gap = rest.length - rest.trimStart(' ').length
            pos += 1 + gap
            body = rest.trimStart(' ')
        }
        val match = KEY.find(body) ?: return@forEachIndexed
        val name = match.groupValues[1]
        val parent = stack.lastOrNull()?.path.orEmpty()
        val keyPath = if (parent.isEmpty()) name else "$parent.$name"
        out.putIfAbsent(keyPath, i)
        val value = body.substring(match.range.last + 1).trim()
        if (value.isEmpty() || value.startsWith("#")) stack.addLast(Frame(pos, keyPath, awaitsBlock = true))
    }
    return out
}
