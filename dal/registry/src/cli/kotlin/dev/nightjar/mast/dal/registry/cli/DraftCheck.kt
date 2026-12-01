package dev.nightjar.mast.dal.registry.cli

import dev.nightjar.mast.dal.registry.lint.JsonArray
import dev.nightjar.mast.dal.registry.lint.JsonBoolean
import dev.nightjar.mast.dal.registry.lint.JsonNull
import dev.nightjar.mast.dal.registry.lint.JsonNumber
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonParseException
import dev.nightjar.mast.dal.registry.lint.JsonParser
import dev.nightjar.mast.dal.registry.lint.JsonString
import dev.nightjar.mast.dal.registry.lint.JsonValue

/** A pulled draft that passed the checks of the CLI. */
class CheckedDraft(val profileId: String, val profile: JsonObject, val document: ByteArray)

/** The result of [DraftCheck.check]. */
sealed interface DraftCheckResult {
    class Accepted(val draft: CheckedDraft) : DraftCheckResult

    /** The draft is refused. [message] says why, in words for the contributor. */
    class Refused(val message: String) : DraftCheckResult
}

/**
 * Checks a pulled draft before the CLI writes it.
 *
 * - The bridge must be trusted in both the status and the draft. A missing or unreadable value
 *   counts as not trusted: the CLI refuses a draft made with an unsigned or debug-key bridge on a
 *   release build.
 * - The document must be a draft of this format with a `profile` object whose id is a profile id,
 *   and the id must be the one in the status, so a draft of an older run is never written.
 */
object DraftCheck {
    const val FORMAT: Long = 1
    const val KIND: String = "nightjar_probe_draft"
    // The id pattern of the profile linter. The id is also a file name, so it has no path parts.
    private val PROFILE_ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")

    fun check(status: DraftStatus, document: ByteArray): DraftCheckResult {
        if (status.bridgeTrusted != true) return refused(BRIDGE_REFUSAL)
        val root = try {
            JsonParser().parse(document)
        } catch (e: JsonParseException) {
            return refused("The draft is not valid JSON: ${e.message}")
        }
        if (root !is JsonObject) return refused("The draft is not a JSON object.")
        if ((root.members["format"] as? JsonNumber)?.asLong != FORMAT) {
            return refused("The draft format is not $FORMAT. Use a probe CLI of the same app version.")
        }
        if ((root.members["kind"] as? JsonString)?.value != KIND) return refused("The file is not a probe draft.")
        val profile = root.members["profile"] as? JsonObject ?: return refused("The draft has no profile part.")
        val probe = root.members["probe"] as? JsonObject ?: return refused("The draft has no probe part.")
        val bridge = probe.members["bridge"] as? JsonObject
        if ((bridge?.members?.get("trusted") as? JsonBoolean)?.value != true) return refused(BRIDGE_REFUSAL)
        val id = (profile.members["profile"] as? JsonString)?.value
        if (id == null || !PROFILE_ID.matches(id)) return refused("The draft profile has no valid profile id.")
        if (status.profileId != id) return refused("The draft does not belong to the run that the status names.")
        return DraftCheckResult.Accepted(CheckedDraft(id, profile, document))
    }

    private fun refused(message: String) = DraftCheckResult.Refused(message)

    private const val BRIDGE_REFUSAL =
        "The app reports a bridge without a known release signature on a release build. " +
            "The CLI does not write such a draft."
}

/** Writes a JSON tree with two-space indentation and a final line break. Keys keep their order. */
object CliJson {
    fun write(value: JsonValue): String = StringBuilder().also { write(it, value, 0) }.append('\n').toString()

    private fun write(out: StringBuilder, value: JsonValue, indent: Int) {
        when (value) {
            is JsonObject -> {
                if (value.members.isEmpty()) {
                    out.append("{}")
                    return
                }
                out.append("{\n")
                value.members.entries.forEachIndexed { i, (key, member) ->
                    pad(out, indent + 1)
                    string(out, key)
                    out.append(": ")
                    write(out, member, indent + 1)
                    if (i < value.members.size - 1) out.append(',')
                    out.append('\n')
                }
                pad(out, indent)
                out.append('}')
            }
            is JsonArray -> {
                if (value.items.isEmpty()) {
                    out.append("[]")
                    return
                }
                out.append("[\n")
                value.items.forEachIndexed { i, item ->
                    pad(out, indent + 1)
                    write(out, item, indent + 1)
                    if (i < value.items.size - 1) out.append(',')
                    out.append('\n')
                }
                pad(out, indent)
                out.append(']')
            }
            is JsonString -> string(out, value.value)
            is JsonNumber -> out.append(value.text)
            is JsonBoolean -> out.append(value.value)
            JsonNull -> out.append("null")
        }
    }

    private fun string(out: StringBuilder, s: String) {
        out.append('"')
        for (ch in s) {
            when {
                ch == '"' -> out.append("\\\"")
                ch == '\\' -> out.append("\\\\")
                ch == '\n' -> out.append("\\n")
                ch == '\r' -> out.append("\\r")
                ch == '\t' -> out.append("\\t")
                ch < ' ' || ch == ' ' || ch == ' ' -> out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                else -> out.append(ch)
            }
        }
        out.append('"')
    }

    private fun pad(out: StringBuilder, indent: Int) {
        repeat(indent) { out.append("  ") }
    }
}
