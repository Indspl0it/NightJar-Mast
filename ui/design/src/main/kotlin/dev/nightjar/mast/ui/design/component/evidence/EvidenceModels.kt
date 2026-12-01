package dev.nightjar.mast.ui.design.component.evidence

import androidx.compose.runtime.Immutable
import java.util.Locale

/**
 * Normalized event type IDs that have their own renderer in this module.
 *
 * The screen maps each normalized modem or policy event to one of these IDs, or passes its own ID.
 * An ID that has no renderer shows as plain key and value rows.
 */
object EvidenceEventTypes {
    /** The network releases the radio connection (LTE or NR RRC). */
    const val RRC_RELEASE: String = "rrc_release"

    /** The phone asks to register in a new location area or tracking area. */
    const val LOCATION_UPDATE: String = "location_update"

    /** The network asks the phone for one of its identities. */
    const val IDENTITY_REQUEST: String = "identity_request"

    /** The phone sends an identity to the network. */
    const val IDENTITY_RESPONSE: String = "identity_response"

    /** The network tells the phone which cipher to use, or that it uses none. */
    const val CIPHER_MODE_COMMAND: String = "cipher_mode_command"

    /** NightJar changed a setting because of a policy. */
    const val POLICY_ACTION: String = "policy_action"
}

/** Field keys that the built-in renderers read. Other keys show only in the key and value rows. */
object EvidenceFieldKeys {
    /** On an identity request: the identity that the network asks for, for example `IMSI`. */
    const val IDENTITY_TYPE: String = "identity_type"

    /** On a cipher mode command: the cipher, for example `A5/1`, `EEA2` or `SC=0`. */
    const val ALGORITHM: String = "algorithm"
}

/** Who sent the message that an evidence row shows. */
enum class EvidenceDirection {
    /** The network sent it to the phone. */
    FromNetwork,

    /** The phone sent it to the network. */
    FromPhone,

    /** NightJar did it on this phone. */
    ByNightJar,

    /** The source did not say. */
    Unknown,
}

/**
 * One decoded field of an evidence event.
 *
 * @property key the technical field name, for example `cause`. It shows as given.
 * @property value the decoded value. Null or blank means the decoder could not read it, and the row
 * shows "Unknown".
 */
@Immutable
data class EvidenceField(val key: String, val value: String?)

/**
 * One event on the evidence screen, as plain UI fields.
 *
 * @property type the normalized event type ID, for example [EvidenceEventTypes.RRC_RELEASE]. An ID
 * without a renderer shows as key and value rows.
 * @property atMillis when the modem saw the event, in milliseconds since the epoch. Null, zero or a
 * negative value shows "Time unknown".
 * @property layer the protocol layer as the decoder names it, for example `LTE RRC`. Null or blank
 * leaves it out.
 * @property sizeBytes the message size in bytes. Null or a negative value leaves it out.
 * @property fields the decoded fields in decoder order. Identity values are masked before they show.
 * @property label the decoded message name or the localized action title, when the source gives
 * one. It replaces the default title of the renderer.
 * @property highlighted true for the key event of the incident. The row gets the `surface3`
 * background and TalkBack says that it is the key event.
 */
@Immutable
data class EvidenceEvent(
    val type: String,
    val atMillis: Long?,
    val layer: String? = null,
    val sizeBytes: Int? = null,
    val fields: List<EvidenceField> = emptyList(),
    val label: String? = null,
    val highlighted: Boolean = false,
)

/** The most fields that the key and value renderer shows. It counts the rest in one line. */
internal const val MAX_EVIDENCE_FIELDS: Int = 12

/** The most characters of one text value that a row shows. Longer text ends with an ellipsis. */
internal const val MAX_EVIDENCE_TEXT: Int = 120

/** How many last characters of an identity value stay visible after masking. */
internal const val MASK_KEEP: Int = 4

/**
 * Tokens that mark a key as a subscriber or device identity, anywhere in the normalized key (lower
 * case, letters and digits only). `imeisv` contains `imei`. Values of such keys are always masked.
 */
private val IDENTITY_KEY_TOKENS: List<String> = listOf(
    "imsi", "imei", "msisdn", "iccid", "msin", "tmsi", "guti", "supi", "suci", "ueid", "ueidentity",
    "mobileidentity", "phonenumber", "identityvalue",
)

/** True when [key] names a field that holds an identity value, such as an IMSI or an IMEI. */
internal fun isIdentityKey(key: String): Boolean {
    val normalized = key.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
    if (normalized.isEmpty()) return false
    return normalized == "identity" || IDENTITY_KEY_TOKENS.any { normalized.contains(it) }
}

/*
 * A run of six or more digits, or of eight or more hex characters, can be an IMSI, IMEI, MSISDN,
 * ICCID, TMSI or GUTI. The hex branch comes first, so a long digit run matches it as one run.
 */
private val SENSITIVE_RUN = Regex("[0-9A-Fa-f]{8,}|[0-9]{6,}")

/**
 * Masks every run of six or more digits or eight or more hex characters in [text], whatever the
 * key: `IMSI 001010000000001` gives `IMSI ***...0001`. Other text stays as it is.
 */
internal fun maskSensitiveRuns(text: String): String = SENSITIVE_RUN.replace(text) { maskIdentifier(it.value) }

/**
 * Text that is safe to show: trimmed, every identity-like run masked, then cut to
 * [MAX_EVIDENCE_TEXT]. Masking comes before the cut, so a cut never leaves part of a run unmasked.
 * Null when [text] is null or blank.
 */
internal fun safeText(text: String?): String? =
    text?.trim()?.takeIf { it.isNotEmpty() }?.let { boundText(maskSensitiveRuns(it)) }

/**
 * The shown form of a field value: the whole value masked when [key] is an identity key, else
 * [safeText]. Null when the value is null or blank.
 */
internal fun safeValue(key: String, value: String?): String? {
    val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (isIdentityKey(key)) maskIdentifier(trimmed) else safeText(trimmed)
}

/**
 * Masks an identity value: only the last [MASK_KEEP] characters stay, as in `***...0001`. A value
 * with [MASK_KEEP] characters or fewer shows only the mask.
 */
internal fun maskIdentifier(value: String): String {
    val trimmed = value.trim()
    return if (trimmed.length <= MASK_KEEP) MASK else MASK + trimmed.takeLast(MASK_KEEP)
}

private const val MASK = "***..."

/** Cuts [text] to [MAX_EVIDENCE_TEXT] characters and ends a cut text with an ellipsis. */
internal fun boundText(text: String): String =
    if (text.length <= MAX_EVIDENCE_TEXT) text else text.take(MAX_EVIDENCE_TEXT - 1) + ELLIPSIS

private const val ELLIPSIS = "…"

/**
 * The value of the first field whose key is [key], ignoring case, as clean text. Null when there is
 * no such field or its value is blank. An identity value comes back masked, and so does every
 * identity-like run of digits or hex characters in any value.
 */
internal fun EvidenceEvent.fieldText(key: String): String? {
    val field = fields.firstOrNull { it.key.trim().equals(key, ignoreCase = true) } ?: return null
    return safeValue(field.key, field.value)
}

/** One shown key and value pair. A null [value] means the decoder could not read it. */
@Immutable
internal data class EvidencePair(val key: String, val value: String?)

/**
 * The key and value pairs that the generic renderer shows: at most [MAX_EVIDENCE_FIELDS] fields in
 * decoder order, identity values and identity-like runs masked (in keys too), long text cut, blank
 * keys dropped.
 *
 * @property pairs the shown pairs.
 * @property hidden how many fields are not shown because of the limit.
 */
@Immutable
internal data class EvidencePairs(val pairs: List<EvidencePair>, val hidden: Int)

internal fun evidencePairs(fields: List<EvidenceField>): EvidencePairs {
    val usable = fields.filter { it.key.isNotBlank() }
    val shown = usable.take(MAX_EVIDENCE_FIELDS).map { field ->
        val key = safeText(field.key) ?: field.key
        EvidencePair(key, safeValue(field.key, field.value))
    }
    return EvidencePairs(shown, hidden = usable.size - shown.size)
}

/**
 * The renderer for [type]: the exact ID first, then the trimmed lower-case ID, then
 * [GenericKeyValueRenderer]. A blank or unknown type never fails.
 */
fun rendererFor(type: String, renderers: Map<String, EvidenceRenderer>): EvidenceRenderer =
    renderers[type]
        ?: renderers[type.trim().lowercase(Locale.ROOT)]
        ?: GenericKeyValueRenderer
