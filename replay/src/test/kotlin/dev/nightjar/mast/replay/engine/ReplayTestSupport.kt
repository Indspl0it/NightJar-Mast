package dev.nightjar.mast.replay.engine

import dev.nightjar.mast.core.api.fixtures.FixtureReader
import kotlinx.coroutines.flow.asFlow
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.Source
import java.io.ByteArrayOutputStream
import java.io.File

// Shared helpers of the replay engine tests. The Gradle unit test runs in the module folder, so
// the asset folders of the detection and correlation modules are one level up.

internal const val SECOND_NS: Long = 1_000_000_000L
internal const val MINUTE_NS: Long = 60L * SECOND_NS
internal const val BASE_WALL_MS: Long = 1_795_000_000_000L

/** The analyzer that the timer tests run: an identity request, then a forcing reject within 2 minutes. */
internal const val FORCING_REJECT: String = "imsi_forcing_reject"
// A finding signal key is the analyzer id, a dot and the descriptor signal key.
internal const val AFTER_REQUEST: String = "$FORCING_REJECT.reject_after_identity_request"

internal val assetRoots: List<File> = listOf(
    File("../core/detection/src/main/assets"),
    File("../core/correlation/src/main/assets"),
)

/** The version of the shipped [FORCING_REJECT] descriptor, read from its file, so a new version needs no edit. */
internal val FORCING_REJECT_VERSION: Int by lazy {
    val text = File(assetRoots[0], "analyzers/imsi-forcing-reject.yaml").readText()
    checkNotNull(Regex("(?m)^version: ([0-9]+)$").find(text)) { "No version line in the descriptor." }
        .groupValues[1].toInt()
}

/** The installed descriptors, cards and rules of the app, read from the module folders. */
internal fun appParts(archived: (String, Int) -> String? = { _, _ -> null }): ReplayParts =
    ReplayParts.fromDirectories(assetRoots, archivedDescriptor = archived)

internal fun envelope(seq: Long, tsNs: Long, sim: Int = 0): NormalizedEvent = NormalizedEvent(
    seq = seq,
    ts_elapsed_ns = tsNs,
    sim = sim,
    source = Source.SOURCE_QMI,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = BASE_WALL_MS + tsNs / 1_000_000L,
)

internal fun identityRequest(seq: Long, tsNs: Long, sim: Int = 0): NormalizedEvent =
    envelope(seq, tsNs, sim).copy(identity_requested = IdentityRequested(identity_type = IdentityType.IDENTITY_TYPE_IMSI))

internal fun reject(seq: Long, tsNs: Long, cause: Int = 7, sim: Int = 0): NormalizedEvent =
    envelope(seq, tsNs, sim).copy(reject_received = RejectReceived(cause = cause))

internal fun sourceOf(vararg inputs: ReplayInput): ReplaySource = ReplaySource { inputs.asList().asFlow() }

internal fun eventsOf(vararg events: NormalizedEvent): ReplaySource =
    ReplaySource { events.map { ReplayInput.Event(it) }.asFlow() }

internal fun only(id: String): ReplaySelection = ReplaySelection(analyzers = listOf(AnalyzerPin(id)))

internal fun ReplayResult.signalKeys(): List<String> = findings.map { it.signalKey }

/** The proto3 JSON line reader of the fixtures: an event line gives one event, the context line none. */
internal val fixtureLines = EventLineDecoder { line -> FixtureReader.parseEvents(line).events.singleOrNull() }

/** [frames] as length-delimited protobuf, as the bridge host decoder writes it. */
internal fun delimited(vararg frames: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    for (frame in frames) {
        var length = frame.size
        while (length >= 0x80) {
            out.write((length and 0x7F) or 0x80)
            length = length ushr 7
        }
        out.write(length)
        out.write(frame)
    }
    return out.toByteArray()
}
