package dev.nightjar.mast.correlation.types

import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.correlation.verdict.CountedSignal
import dev.nightjar.mast.correlation.verdict.VerdictEngine
import dev.nightjar.mast.correlation.verdict.VerdictSignal
import dev.nightjar.mast.correlation.verdict.signalOf
import dev.nightjar.mast.correlation.verdict.verdictFinding
import java.io.File

/** The card files of the module, read from the source tree. The unit test runs in the module folder. */
internal fun shippedCardFiles(): List<CardFile> =
    requireNotNull(File("src/main/assets/incident-types").listFiles()) { "The card folder is missing." }
        .filter { it.name.endsWith(".yaml") }
        .map { CardFile(it.name, it.readText()) }

internal val SHIPPED: CardLoadResult by lazy { IncidentTypeCardLoader.load(shippedCardFiles()) }

internal val selector: IncidentTypeSelector by lazy { IncidentTypeSelector(SHIPPED.cards) }

internal const val MINUTE_MS: Long = 60_000L
internal const val NS_PER_MS: Long = 1_000_000L

/** One signal of [type] with the key [key]. [atMin] is minutes after the test start. */
internal fun sig(
    key: String,
    signalClass: SignalClass,
    type: IncidentType,
    tags: List<String> = emptyList(),
    atMin: Long = 0L,
    cell: String? = null,
): VerdictSignal = VerdictSignal(
    signalOf(
        verdictFinding(
            key = key,
            signalClass = signalClass,
            cell = cell,
            tags = tags,
            atNs = atMin * MINUTE_MS * NS_PER_MS,
            incidentType = type,
        ),
    ),
)

/** The counted form of one signal, for nearby signals of other incidents. */
internal fun counted(signal: VerdictSignal): CountedSignal = VerdictEngine.evaluate(listOf(signal)).counted.single()

/** The wall-clock time in ms of a signal made with [sig] at [atMin]. */
internal fun epochMs(atMin: Long): Long = 1_700_000_000_000L + atMin * MINUTE_MS
