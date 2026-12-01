package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.app.wiring.replay.EngineReplayPipeline
import dev.nightjar.mast.recorder.replay.runner.ReplayAnalyzer
import dev.nightjar.mast.recorder.replay.runner.ReplaySegmentResult
import dev.nightjar.mast.research.replay.data.ImportedCapture
import dev.nightjar.mast.research.testrule.corpus.AnalyzerVersion
import dev.nightjar.mast.research.testrule.corpus.CaptureFormat
import dev.nightjar.mast.research.testrule.corpus.CorpusFinding
import dev.nightjar.mast.research.testrule.corpus.CorpusReplayRunner
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Replays an imported capture file. The bridge decodes the file offline, and each analyzer version
 * runs alone over the events in the isolated replay engine.
 */
fun interface CaptureFileReplay {
    /**
     * One result for each of [pins], in the same order.
     *
     * @throws CaptureDecodeException when the bridge gives no events.
     */
    suspend fun replay(capture: ImportedCapture, pins: List<ReplayAnalyzer>): List<ReplaySegmentResult>
}

/**
 * [CaptureFileReplay] over the bridge offline decode.
 *
 * @param open The plain bytes of the stored capture, or null when the stored file is gone.
 */
class BridgeCaptureFileReplay(
    private val events: BridgeCaptureEvents,
    private val open: (ImportedCapture) -> InputStream?,
    private val pipeline: EngineReplayPipeline,
) : CaptureFileReplay {
    override suspend fun replay(capture: ImportedCapture, pins: List<ReplayAnalyzer>): List<ReplaySegmentResult> =
        events.withEvents({ open(capture) ?: throw IOException("The stored capture is gone.") }) { source ->
            // The events start at the import time, so the findings read as a time of the day.
            val rebased = RebasedEventSource(source, capture.importedAtMs.coerceAtLeast(1L))
            pins.map { pin -> pipeline.replaySource(rebased, emptySet(), listOf(pin)) }
        }
}

/**
 * [CorpusReplayRunner] over the bridge offline decode: each stored QMDL trace is decoded and each
 * analyzer version runs alone over its events. The finding time is in trace milliseconds, on the
 * clock of the labels: the first event of the trace is at 0.
 *
 * A PCAP trace holds packets, not modem log frames, and the bridge has no decoder for it, so it
 * fails with `format_not_supported` and the screen shows a failed trace.
 */
class BridgeCorpusReplayRunner(
    private val descriptors: BundledDescriptors,
    private val events: BridgeCaptureEvents,
    private val pipeline: EngineReplayPipeline,
    private val io: CoroutineDispatcher,
) : CorpusReplayRunner {

    override suspend fun analyzers(): List<AnalyzerVersion> = withContext(io) {
        descriptors.all().map { descriptor ->
            AnalyzerVersion(descriptor.id, descriptor.version, descriptor.signals.mapTo(HashSet()) { it.key })
        }
    }

    override suspend fun replay(
        traceId: Long,
        format: CaptureFormat,
        capture: ByteArray,
        analyzers: List<AnalyzerVersion>,
    ): List<CorpusFinding> {
        if (format != CaptureFormat.QMDL) throw CaptureDecodeException(FORMAT_NOT_SUPPORTED)
        return events.withEvents({ ByteArrayInputStream(capture) }) { source ->
            // The first event is at the wall time BASE_MS, so a finding time minus BASE_MS is the
            // trace time. A base of 1 keeps every event time above 0, which the replay needs.
            val rebased = RebasedEventSource(source, BASE_MS)
            analyzers.flatMap { version ->
                val result = pipeline.replaySource(rebased, emptySet(), listOf(ReplayAnalyzer(version.analyzerId, version.version)))
                if (result.analyzers.none { it.id == version.analyzerId }) {
                    throw CaptureDecodeException(result.problems.firstOrNull() ?: ANALYZER_NOT_LOADED)
                }
                result.findings.map { finding ->
                    CorpusFinding(
                        traceId = traceId,
                        analyzerId = version.analyzerId,
                        analyzerVersion = version.version,
                        signalId = finding.reason,
                        atMs = (finding.tsEpochMs - BASE_MS).coerceAtLeast(0L),
                    )
                }
            }
        }
    }

    companion object {
        const val FORMAT_NOT_SUPPORTED: String = "format_not_supported"
        const val ANALYZER_NOT_LOADED: String = "analyzer_not_loaded"
        private const val BASE_MS = 1L
    }
}
