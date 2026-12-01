package dev.nightjar.mast.app.wiring.policy3

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.CanonicalValue
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.reconcile.diff.DesiredEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * The encoding of one action's mechanism: converts a feature value (for example `on`) to the
 * canonical value of the mechanism. The action defines it next to its own value format. It returns
 * null for a value that it cannot encode.
 */
fun interface MechanismEncoding {
    fun encode(featureValue: String): String?
}

/**
 * The standing value of a feature that incidents turn on: `suggest` and `auto:<trigger>` mean "off
 * until an incident asks for it". The incident overlay then sets `on` for its time. Every other
 * value stays as it is.
 */
fun standingValue(featureValue: String): String =
    if (featureValue == "suggest" || featureValue.startsWith("auto:")) "off" else featureValue

/**
 * [DesiredEncoder] from the mechanism encoding of each action, keyed by the action ID.
 *
 * It refuses (returns null), so the reconciler plans nothing and reports the value as not encoded:
 * - an action without an encoding: no bytes are guessed;
 * - an entry for another feature than the action's;
 * - an entry that is not a feature value, for example `unavailable:…`, `suspended:emergency` or a
 *   held value: those produce no plan;
 * - an encoding that fails, or that gives text that is not lower-case hexadecimal bytes of at most
 *   [MAX_CANONICAL_LENGTH] characters (the journal keeps only that form).
 */
class CatalogDesiredEncoder(private val encodings: Map<String, MechanismEncoding>) : DesiredEncoder {
    private val warned = ConcurrentHashMap.newKeySet<String>()

    override fun encode(action: ActionPlugin, entry: DesiredStateEntry): String? {
        val id = action.meta.id
        if (entry.featureId != action.featureId) return null
        val encoding = encodings[id]
        if (encoding == null) {
            if (warned.add(id)) NjLog.w(TAG, "The action $id has no mechanism encoding; its values are not planned.")
            return null
        }
        val value = FeatureValue.parse(entry.value) ?: return null
        val canonical = try {
            encoding.encode(value.wire)
        } catch (e: RuntimeException) {
            NjLog.w(TAG, "The mechanism encoding of $id failed.", e)
            null
        } ?: return null
        val valid = canonical.length <= MAX_CANONICAL_LENGTH && CanonicalValue.isHexBytes(canonical)
        if (!valid) NjLog.w(TAG, "The mechanism encoding of $id gave a value that is not canonical.")
        return canonical.takeIf { valid }
    }

    private companion object {
        const val TAG: String = "NjDesiredEncoder"

        /** The longest canonical value that the encoder passes on: 4 KiB of bytes. */
        const val MAX_CANONICAL_LENGTH: Int = 8_192
    }
}
