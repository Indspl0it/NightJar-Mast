package dev.nightjar.mast.correlation.types

import android.content.res.AssetManager
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import java.io.IOException

/** A special condition that a card can require before its incident reaches Threat. */
public enum class CardCondition(public val key: String) {
    /** A strong signal from another incident on the same SIM and cluster within 30 min. */
    LINKED_STRONG("linked_strong"),

    /** A strong signal with the downgrade tag, in this incident or a linked one within 30 min. */
    DOWNGRADE_STRONG("downgrade_strong"),

    /** A restart is strong only when it repeats on the same cluster within 24 h. */
    REPEAT_SAME_CLUSTER("repeat_same_cluster"),
    ;

    public companion object {
        /** The condition with [key], or null. */
        public fun fromKey(key: String): CardCondition? = entries.firstOrNull { it.key == key }
    }
}

/**
 * One entry of the `feeds` list: a match term and the class it feeds with.
 *
 * A term matches a signal when it equals one of the behaviour tags of the signal, its phenomenon,
 * the first part of its phenomenon (before the first dot), its signal key or the key of its
 * incident type.
 */
public data class CardFeed(public val term: String, public val signalClass: SignalClass)

/**
 * One incident-type card.
 *
 * @property id the card ID, which is also the file name without `.yaml`.
 * @property incidentType the incident type that the card stands for.
 * @property titleKey the string key of the title.
 * @property harmlessKey the string key of the "Could it be harmless?" text.
 * @property actionKey the string key of the label of the default action.
 * @property defaultAction the action name of the default action, or [NO_ACTION].
 * @property requires the special condition, or null.
 * @property feeds the signals that feed the card.
 * @property order the place of the card in the fixed table order, from 0.
 */
public data class IncidentTypeCard(
    public val id: String,
    public val incidentType: IncidentType,
    public val titleKey: String,
    public val harmlessKey: String,
    public val actionKey: String,
    public val defaultAction: String,
    public val requires: CardCondition?,
    public val feeds: List<CardFeed>,
    public val order: Int,
) {
    /** True when the card has no default action. */
    public val hasAction: Boolean get() = defaultAction != NO_ACTION

    public companion object {
        /** The default action value of a card without an action. */
        public const val NO_ACTION: String = "none"
    }
}

/** Why a card file gave no card. The other files still load. */
public data class CardError(public val file: String, public val line: Int, public val message: String)

/** The cards that loaded, in table order, and the files that did not. */
public data class CardLoadResult(public val cards: List<IncidentTypeCard>, public val errors: List<CardError>)

/** One card file: its name and its text. */
public data class CardFile(public val name: String, public val text: String)

/**
 * Loads incident-type cards from the YAML files in [ASSET_DIR].
 *
 * A file holds one card:
 *
 * ```yaml
 * id: forced-onto-2g
 * type: forced_2g
 * title: incident_type_forced_onto_2g_title
 * harmless: incident_type_forced_onto_2g_harmless
 * action: incident_type_forced_onto_2g_action
 * default_action: block_2g
 * requires: downgrade_strong
 * feeds:
 *   - downgrade: medium
 *   - downgrade: strong
 * ```
 *
 * `requires` is optional. Every other key is required. A file with an unknown key, an unknown value
 * or a broken shape gives no card and one [CardError]: a card that the app cannot read never
 * applies. The loader never throws, reads at most [MAX_FILES] files and at most [MAX_CHARS]
 * characters of each file.
 */
public object IncidentTypeCardLoader {
    /** The asset folder of the card files. */
    public const val ASSET_DIR: String = "incident-types"
    public const val MAX_FILES: Int = 32
    public const val MAX_CHARS: Int = 16_384
    public const val MAX_FEEDS: Int = 64

    /** The card IDs in table order. A card ID not in this list is refused. */
    public val TABLE_ORDER: List<String> = listOf(
        "forced-onto-2g",
        "encryption-switched-off",
        "asked-for-sim-id",
        "untrusted-tower",
        "locked-out",
        "network-asked-location",
        "sim-command-alert",
        "call-forwarding-changed",
        "modem-crashed",
        "service-dropped",
        "device-integrity",
    )

    /** The action names that a card may give as its default action. */
    public val ACTIONS: Set<String> = setOf(
        IncidentTypeCard.NO_ACTION,
        "block_2g",
        "block_3g",
        "require_encryption",
        "radio_kill_switch",
        "avoid_suspect_cell",
        "lpp_gating",
        "supl_xtra_control",
        "forwarding_revert",
        "crash_cell_quarantine",
    )

    private val KEYS = setOf("id", "type", "title", "harmless", "action", "default_action", "requires", "feeds")
    private val REQUIRED = KEYS - "requires"
    private val STRING_KEY = Regex("[a-z][a-z0-9_]*")
    private val TERM = Regex("[a-z0-9_.]+")
    private val FEED_CLASSES = setOf(SignalClass.STRONG, SignalClass.MEDIUM, SignalClass.WEAK)

    /** Loads [files]. The result is in table order. */
    public fun load(files: List<CardFile>): CardLoadResult {
        val errors = ArrayList<CardError>()
        val cards = LinkedHashMap<String, IncidentTypeCard>()
        val sorted = files.sortedBy { it.name }
        sorted.drop(MAX_FILES).forEach { errors += CardError(it.name, 0, "More than $MAX_FILES card files.") }
        for (file in sorted.take(MAX_FILES)) {
            when (val parsed = parse(file)) {
                is Parsed.Error -> errors += parsed.error
                is Parsed.Ok -> if (parsed.card.id in cards) {
                    errors += CardError(file.name, 0, "The card '${parsed.card.id}' is already loaded.")
                } else {
                    cards[parsed.card.id] = parsed.card
                }
            }
        }
        return CardLoadResult(cards.values.sortedBy { it.order }, errors)
    }

    /** Loads every `.yaml` file in [ASSET_DIR]. A missing folder gives no card and no error. */
    public fun fromAssets(assets: AssetManager): CardLoadResult {
        val names = try {
            assets.list(ASSET_DIR).orEmpty().filter { it.endsWith(".yaml") }.sorted()
        } catch (e: IOException) {
            return CardLoadResult(emptyList(), listOf(CardError(ASSET_DIR, 0, "The folder cannot be read.")))
        }
        val files = ArrayList<CardFile>()
        val errors = ArrayList<CardError>()
        for (name in names.take(MAX_FILES)) {
            try {
                val text = assets.open("$ASSET_DIR/$name").use { input ->
                    String(input.readNBytes(MAX_CHARS + 1), Charsets.UTF_8)
                }
                files += CardFile(name, text)
            } catch (e: IOException) {
                errors += CardError(name, 0, "The file cannot be read.")
            }
        }
        names.drop(MAX_FILES).forEach { errors += CardError(it, 0, "More than $MAX_FILES card files.") }
        val loaded = load(files)
        return CardLoadResult(loaded.cards, errors + loaded.errors)
    }

    private sealed interface Parsed {
        data class Ok(val card: IncidentTypeCard) : Parsed

        data class Error(val error: CardError) : Parsed
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    private fun parse(file: CardFile): Parsed {
        fun error(message: String, line: Int = 0) = Parsed.Error(CardError(file.name, line, message))
        if (file.text.length > MAX_CHARS) return error("The file is longer than $MAX_CHARS characters.")
        val scalars = LinkedHashMap<String, String>()
        val feeds = ArrayList<CardFeed>()
        var inFeeds = false
        file.text.lines().forEachIndexed { index, raw ->
            val number = index + 1
            val line = stripComment(raw).trimEnd()
            if (line.isBlank()) return@forEachIndexed
            if (line.contains('\t')) return error("Tabs are not allowed.", number)
            val indented = line.first() == ' '
            val body = line.trim()
            if (indented) {
                if (!inFeeds) return error("Only 'feeds' holds a list.", number)
                if (!body.startsWith("- ")) return error("A feed is a line '- term: class'.", number)
                val entry = body.removePrefix("- ").trim()
                val colon = entry.indexOf(':')
                if (colon <= 0) return error("A feed is a line '- term: class'.", number)
                val term = entry.substring(0, colon).trim()
                val classKey = entry.substring(colon + 1).trim()
                if (!TERM.matches(term)) return error("The feed term '$term' is not a lower-case word.", number)
                val signalClass = SignalClass.fromKey(classKey)?.takeIf { it in FEED_CLASSES }
                    ?: return error("The feed class '$classKey' is not strong, medium or weak.", number)
                val feed = CardFeed(term, signalClass)
                if (feed in feeds) return error("The feed '$term: $classKey' is listed twice.", number)
                if (feeds.size >= MAX_FEEDS) return error("More than $MAX_FEEDS feeds.", number)
                feeds += feed
                return@forEachIndexed
            }
            val colon = body.indexOf(':')
            if (colon <= 0) return error("A line is 'key: value'.", number)
            val key = body.substring(0, colon).trim()
            val value = body.substring(colon + 1).trim()
            if (key !in KEYS) return error("Unknown key '$key'.", number)
            if (key in scalars || (key == "feeds" && inFeeds)) return error("The key '$key' is listed twice.", number)
            if (key == "feeds") {
                if (value.isNotEmpty()) return error("'feeds' must be a list.", number)
                if (feeds.isNotEmpty()) return error("The key 'feeds' is listed twice.", number)
                inFeeds = true
                scalars[key] = ""
            } else {
                if (value.isEmpty()) return error("The key '$key' has no value.", number)
                inFeeds = false
                scalars[key] = value
            }
        }
        val missing = REQUIRED - scalars.keys
        if (missing.isNotEmpty()) return error("Missing keys: ${missing.sorted().joinToString()}.")
        val id = scalars.getValue("id")
        val order = TABLE_ORDER.indexOf(id)
        if (order < 0) return error("Unknown card '$id'.")
        if (file.name != "$id.yaml") return error("The file name must be '$id.yaml'.")
        val typeKey = scalars.getValue("type")
        val type = IncidentType.fromKey(typeKey)?.takeIf { it != IncidentType.INFO_ONLY }
            ?: return error("Unknown incident type '$typeKey'.")
        val strings = listOf("title", "harmless", "action").associateWith { scalars.getValue(it) }
        strings.forEach { (key, value) ->
            if (!STRING_KEY.matches(value)) return error("The '$key' string key '$value' is not a lower-case word.")
        }
        val action = scalars.getValue("default_action")
        if (action !in ACTIONS) return error("Unknown action '$action'.")
        val requires = scalars["requires"]?.let {
            CardCondition.fromKey(it) ?: return error("Unknown condition '$it'.")
        }
        if (feeds.isEmpty()) return error("The card has no feeds.")
        return Parsed.Ok(
            IncidentTypeCard(
                id = id,
                incidentType = type,
                titleKey = strings.getValue("title"),
                harmlessKey = strings.getValue("harmless"),
                actionKey = strings.getValue("action"),
                defaultAction = action,
                requires = requires,
                feeds = feeds.toList(),
                order = order,
            ),
        )
    }

    /** Removes a comment that starts with `#` at the line start or after a space. */
    private fun stripComment(line: String): String {
        if (line.trimStart().startsWith("#")) return ""
        val at = line.indexOf(" #")
        return if (at >= 0) line.substring(0, at) else line
    }
}
