package dev.nightjar.mast.ui.design.component.evidence

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.component.kit.NjMonoEntry
import dev.nightjar.mast.ui.design.component.kit.NjMonoGrid
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/*
 * Raw event row geometry (Incident technical mockup, kit `.raw .r`): a time column, a source column
 * and the event, all in mono. 5 dp vertical padding, 8 dp start padding after a 3 dp marker strip,
 * 6 dp column gap. The columns are wider than the mockup's 70 and 52 px because the mono text is
 * 13 sp here (the design language minimum), not 11 px.
 */
private val RAW_PADDING_VERTICAL = 5.dp
private val RAW_PADDING_START = 11.dp
private val RAW_MARKER = 3.dp
private val RAW_GAP = 6.dp
private val RAW_TIME_WIDTH = 92.dp
private val RAW_SOURCE_WIDTH = 64.dp

/** Test tag of every evidence row. */
const val EVIDENCE_ROW_TAG: String = "evidence_row"

/** Test tag of the key and value grid that [GenericKeyValueRenderer] draws. */
const val EVIDENCE_FIELDS_TAG: String = "evidence_fields"

/**
 * Draws one evidence event. The screen picks the renderer by the normalized event type with
 * [rendererFor]. Modules add renderers through a `Map<String, EvidenceRenderer>` multibinding keyed
 * by the event type ID, and the screen joins that map with [defaultEvidenceRenderers].
 *
 * A renderer never throws on bad data. Absent values show as "Unknown" and identity values show
 * masked.
 */
@Stable
interface EvidenceRenderer {
    /** Draws [event] as one row, with times and sizes from [format]. */
    @Composable
    fun Content(event: EvidenceEvent, format: EvidenceFormat, modifier: Modifier)
}

/**
 * Evidence row (the "Raw events" list of the Incident technical view): picks the renderer for the event
 * type from [renderers] and draws [event]. An unknown or blank type falls back to
 * [GenericKeyValueRenderer], which shows the decoded fields as key and value rows.
 */
@Composable
fun EvidenceRow(
    event: EvidenceEvent,
    modifier: Modifier = Modifier,
    renderers: Map<String, EvidenceRenderer> = defaultEvidenceRenderers,
    format: EvidenceFormat = rememberEvidenceFormat(),
) {
    rendererFor(event.type, renderers).Content(event, format, modifier)
}

/**
 * Header of the raw event list (kit `.raw .h`): "Time", "Source" and "Event" over the three columns,
 * in 13 sp `text3`.
 */
@Composable
fun EvidenceHeader(modifier: Modifier = Modifier) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Row(
        modifier = modifier.fillMaxWidth().padding(start = RAW_PADDING_START, bottom = RAW_PADDING_VERTICAL),
        horizontalArrangement = Arrangement.spacedBy(RAW_GAP),
    ) {
        Text(stringResource(R.string.design_evidence_col_time), style = type.rowSub, color = colors.text3, modifier = Modifier.width(RAW_TIME_WIDTH))
        Text(stringResource(R.string.design_evidence_col_source), style = type.rowSub, color = colors.text3, modifier = Modifier.width(RAW_SOURCE_WIDTH))
        Text(stringResource(R.string.design_evidence_col_event), style = type.rowSub, color = colors.text3, modifier = Modifier.weight(1f))
    }
}

/**
 * The shared layout of an evidence row (kit `.raw .r`): the [time] column, the [source] column (the
 * protocol layer, or the direction when the layer is not known), then the message [title] and an
 * optional technical [meta] part (the cipher, the size). All text is mono. Use it in custom renderers
 * so that every row has the same look.
 *
 * The key event ([highlighted]) has a 3 dp `text1` strip at the start and its text in `text1`, semi
 * bold; other rows read in `text2`, the source in `text3`. No fill and no severity hue.
 *
 * TalkBack reads the row as one item: the direction ([directionLabel]) with the source, the title, the
 * technical part and, on the key event, "Key event of this incident".
 *
 * @param details optional content under the title, for example key and value rows.
 */
@Composable
fun EvidenceLine(
    time: String,
    source: String,
    directionLabel: String,
    title: String,
    meta: String?,
    highlighted: Boolean,
    modifier: Modifier = Modifier,
    details: (@Composable () -> Unit)? = null,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val keyEvent = stringResource(R.string.design_evidence_key_event)
    val strip = colors.text1
    val ink = if (highlighted) colors.text1 else colors.text2
    val mono = if (highlighted) type.mono.copy(fontWeight = FontWeight.SemiBold) else type.mono
    val spokenSource = stringResource(R.string.design_evidence_source_spoken, directionLabel, source)
    Row(
        modifier = modifier
            .testTag(EVIDENCE_ROW_TAG)
            .fillMaxWidth()
            .drawBehind {
                if (highlighted) {
                    val w = RAW_MARKER.toPx()
                    val x = if (layoutDirection == LayoutDirection.Rtl) size.width - w else 0f
                    drawRect(strip, topLeft = Offset(x, 0f), size = Size(w, size.height))
                }
            }
            .semantics(mergeDescendants = true) {
                if (highlighted) stateDescription = keyEvent
            }
            .padding(start = RAW_PADDING_START, top = RAW_PADDING_VERTICAL, bottom = RAW_PADDING_VERTICAL),
        horizontalArrangement = Arrangement.spacedBy(RAW_GAP),
        verticalAlignment = Alignment.Top,
    ) {
        Text(text = time, style = mono, color = ink, modifier = Modifier.width(RAW_TIME_WIDTH))
        Text(
            text = source.withWrapPoints(),
            style = type.mono,
            color = colors.text3,
            modifier = Modifier
                .width(RAW_SOURCE_WIDTH)
                .semantics { contentDescription = spokenSource },
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title.withWrapPoints(), style = mono, color = ink)
            if (!meta.isNullOrBlank()) {
                Text(text = meta.withWrapPoints(), style = type.mono, color = colors.text3)
            }
            if (details != null) details()
        }
    }
}

/** The short source word of each direction, used when the event names no protocol layer. */
@Composable
internal fun directionSource(direction: EvidenceDirection): String = stringResource(
    when (direction) {
        EvidenceDirection.FromNetwork -> R.string.design_evidence_source_network
        EvidenceDirection.FromPhone -> R.string.design_evidence_source_phone
        EvidenceDirection.ByNightJar -> R.string.design_evidence_source_nightjar
        EvidenceDirection.Unknown -> R.string.design_kit_no_value
    },
)

/** What TalkBack reads for the direction. */
@Composable
internal fun directionLabel(direction: EvidenceDirection): String = stringResource(
    when (direction) {
        EvidenceDirection.FromNetwork -> R.string.design_evidence_from_network
        EvidenceDirection.FromPhone -> R.string.design_evidence_from_phone
        EvidenceDirection.ByNightJar -> R.string.design_evidence_by_nightjar
        EvidenceDirection.Unknown -> R.string.design_evidence_direction_unknown
    },
)

/** The time column: the clock time with milliseconds, or "Time unknown". */
@Composable
internal fun evidenceTime(event: EvidenceEvent, format: EvidenceFormat): String =
    format.time(event.atMillis) ?: stringResource(R.string.design_evidence_time_unknown)

/** The source column: the layer, else [fallbackLayer], else the short word of [direction]. */
@Composable
internal fun evidenceSource(event: EvidenceEvent, direction: EvidenceDirection, fallbackLayer: String? = null): String =
    safeText(event.layer) ?: fallbackLayer ?: directionSource(direction)

/** The technical part after the title: [last] (for example the cipher), else the size, else none. */
@Composable
internal fun evidenceDetail(event: EvidenceEvent, format: EvidenceFormat, last: String?): String? =
    last ?: format.bytes(event.sizeBytes)?.let { stringResource(R.string.design_evidence_size_bytes, it) }

/**
 * Default renderer for event types without their own renderer: the label or "Other modem event", the
 * size, then the event type and up to twelve decoded fields as key and value rows. More fields show as
 * "And n more fields". Absent values show "Unknown" and identity values show masked.
 */
object GenericKeyValueRenderer : EvidenceRenderer {
    @Composable
    override fun Content(event: EvidenceEvent, format: EvidenceFormat, modifier: Modifier) {
        val unknown = stringResource(R.string.design_evidence_value_unknown)
        val pairs = evidencePairs(event.fields)
        val entries = buildList {
            add(NjMonoEntry(stringResource(R.string.design_evidence_field_type), safeText(event.type) ?: unknown))
            pairs.pairs.forEach { add(NjMonoEntry(it.key, it.value ?: unknown)) }
        }
        val more = if (pairs.hidden > 0) {
            pluralStringResource(R.plurals.design_evidence_more_fields, pairs.hidden, pairs.hidden)
        } else {
            null
        }
        EvidenceLine(
            time = evidenceTime(event, format),
            source = evidenceSource(event, EvidenceDirection.Unknown),
            directionLabel = directionLabel(EvidenceDirection.Unknown),
            title = safeText(event.label) ?: stringResource(R.string.design_evidence_title_other),
            meta = evidenceDetail(event, format, last = null),
            highlighted = event.highlighted,
            modifier = modifier,
            details = {
                Column(
                    modifier = Modifier.padding(top = NjMastTheme.spacing.s),
                    verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
                ) {
                    NjMonoGrid(entries = entries, modifier = Modifier.testTag(EVIDENCE_FIELDS_TAG))
                    if (more != null) {
                        Text(text = more, style = NjMastTheme.type.rowSub, color = NjMastTheme.colors.text2)
                    }
                }
            },
        )
    }
}

/**
 * A renderer for one known message: a fixed direction, a default title, an optional part that
 * replaces the size after the title, and an optional fixed layer name. The event label replaces the
 * default title only when [useLabel] is true, and always with identity-like runs masked.
 */
private class MessageRenderer(
    private val direction: EvidenceDirection,
    private val title: @Composable (EvidenceEvent) -> String,
    private val last: (EvidenceEvent) -> String? = { null },
    private val fallbackLayer: @Composable () -> String? = { null },
    private val useLabel: Boolean = true,
) : EvidenceRenderer {
    @Composable
    override fun Content(event: EvidenceEvent, format: EvidenceFormat, modifier: Modifier) {
        val label = if (useLabel) safeText(event.label) else null
        EvidenceLine(
            time = evidenceTime(event, format),
            source = evidenceSource(event, direction, fallbackLayer()),
            directionLabel = directionLabel(direction),
            title = label ?: title(event),
            meta = evidenceDetail(event, format, last(event)),
            highlighted = event.highlighted,
            modifier = modifier,
        )
    }
}

private val rrcReleaseRenderer: EvidenceRenderer = MessageRenderer(
    direction = EvidenceDirection.FromNetwork,
    title = { stringResource(R.string.design_evidence_title_rrc_release) },
)

private val locationUpdateRenderer: EvidenceRenderer = MessageRenderer(
    direction = EvidenceDirection.FromPhone,
    title = { stringResource(R.string.design_evidence_title_location_update) },
)

private val identityRequestRenderer: EvidenceRenderer = MessageRenderer(
    direction = EvidenceDirection.FromNetwork,
    title = { event ->
        val identity = event.fieldText(EvidenceFieldKeys.IDENTITY_TYPE)
        if (identity == null) {
            stringResource(R.string.design_evidence_title_identity_request)
        } else {
            stringResource(R.string.design_evidence_title_identity_request_for, identity)
        }
    },
)

/*
 * The identity response never shows the identity value, only the size of the message. It ignores
 * the event label, because a source can put the identity in it.
 */
private val identityResponseRenderer: EvidenceRenderer = MessageRenderer(
    direction = EvidenceDirection.FromPhone,
    title = { stringResource(R.string.design_evidence_title_identity_response) },
    useLabel = false,
)

private val cipherModeRenderer: EvidenceRenderer = MessageRenderer(
    direction = EvidenceDirection.FromNetwork,
    title = { stringResource(R.string.design_evidence_title_cipher_mode) },
    last = { event -> event.fieldText(EvidenceFieldKeys.ALGORITHM) },
)

private val policyActionRenderer: EvidenceRenderer = MessageRenderer(
    direction = EvidenceDirection.ByNightJar,
    title = { stringResource(R.string.design_evidence_title_policy_action) },
    fallbackLayer = { stringResource(R.string.design_evidence_layer_policy) },
)

/**
 * The renderers for the known evidence event types: RRC release, location update, identity request,
 * identity response, cipher mode command and policy action. Join module renderers over this map;
 * a module renderer for the same ID replaces the default one.
 */
val defaultEvidenceRenderers: Map<String, EvidenceRenderer> = mapOf(
    EvidenceEventTypes.RRC_RELEASE to rrcReleaseRenderer,
    EvidenceEventTypes.LOCATION_UPDATE to locationUpdateRenderer,
    EvidenceEventTypes.IDENTITY_REQUEST to identityRequestRenderer,
    EvidenceEventTypes.IDENTITY_RESPONSE to identityResponseRenderer,
    EvidenceEventTypes.CIPHER_MODE_COMMAND to cipherModeRenderer,
    EvidenceEventTypes.POLICY_ACTION to policyActionRenderer,
)

/** A zero-width space: an invisible place where a line may break. */
private const val WRAP_POINT = "​"

/**
 * [this] with a wrap point after each underscore and slash. A technical name such as
 * "registration_state" then breaks between its parts at a large font size, not in the middle of a
 * part. The text looks the same, and TalkBack does not read the wrap point.
 */
internal fun String.withWrapPoints(): String = replace("_", "_$WRAP_POINT").replace("/", "/$WRAP_POINT")
