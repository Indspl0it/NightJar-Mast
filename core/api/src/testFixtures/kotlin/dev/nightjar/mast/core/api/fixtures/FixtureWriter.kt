package dev.nightjar.mast.core.api.fixtures

import nightjar.contract.v1.NormalizedEvent
import java.nio.file.Files
import java.nio.file.Path

/**
 * Writes the three fixture forms in the format that [FixtureReader] reads. The output uses line
 * feeds only and ends with a line feed, so a written fixture reads back to equal values.
 */
public object FixtureWriter {
    /** Writes the analyzer fixture to [dir]. */
    public fun writeAnalyzer(dir: Path, fixture: AnalyzerFixture) {
        Files.createDirectories(dir)
        write(dir.resolve(fixture.name + FixtureFiles.EVENTS), eventsText(fixture.events))
        write(dir.resolve(fixture.name + FixtureFiles.EXPECTED), expectedText(fixture.expected))
    }

    /** Writes the pipeline replay fixture to [dir]. */
    public fun writePipeline(dir: Path, fixture: PipelineFixture) {
        writeAnalyzer(dir, fixture.analyzer)
        write(dir.resolve(fixture.analyzer.name + FixtureFiles.INCIDENTS), incidentsText(fixture.incidents))
    }

    /** Writes the backend fixture to [dir]. */
    public fun writeBackend(dir: Path, fixture: BackendFixture) {
        Files.createDirectories(dir)
        Files.write(dir.resolve(fixture.name + FixtureFiles.FRAMES), framesBytes(fixture.frames))
        write(dir.resolve(fixture.name + FixtureFiles.EVENTS), eventsText(fixture.events))
    }

    /** The text of an events file: the context line when present, then one event per line. */
    public fun eventsText(file: EventsFile): String = buildString {
        file.context?.let { context ->
            append(FixtureJson.write(FixtureValue.Obj(mapOf("context" to FixtureValue.Obj(context))))).append('\n')
        }
        for (event in file.events) append(eventLine(event)).append('\n')
    }

    /** One event as a proto3 JSON line, without the line feed. */
    public fun eventLine(event: NormalizedEvent): String = FixtureJson.write(ProtoJson.encode(event))

    /** The text of an expected file. */
    public fun expectedText(findings: List<ExpectedFinding>): String = FixtureYaml.write(
        FixtureValue.Obj(
            mapOf(
                "findings" to FixtureValue.Arr(
                    findings.map { f ->
                        FixtureValue.Obj(
                            linkedMapOf(
                                "analyzer" to FixtureValue.Str(f.analyzer),
                                "version" to FixtureValue.Num(f.version.toString()),
                                "reason" to FixtureValue.Str(f.reason),
                                "severity" to FixtureValue.Str(f.severity.name),
                                "evidence_seqs" to FixtureValue.Arr(
                                    f.evidenceSeqs.map { FixtureValue.Num(it.toString()) },
                                ),
                            ),
                        )
                    },
                ),
            ),
        ),
    )

    /** The text of an incidents file. */
    public fun incidentsText(incidents: List<ExpectedIncident>): String = FixtureYaml.write(
        FixtureValue.Obj(
            mapOf(
                "incidents" to FixtureValue.Arr(
                    incidents.map { i ->
                        FixtureValue.Obj(
                            linkedMapOf(
                                "type" to FixtureValue.Str(i.type.name),
                                "verdict" to FixtureValue.Str(i.verdict.name),
                                "fold_count" to FixtureValue.Num(i.foldCount.toString()),
                                "gates" to FixtureValue.Arr(i.gates.map { FixtureValue.Str(it.id) }),
                            ),
                        )
                    },
                ),
            ),
        ),
    )

    /** The bytes of a frames file: each frame as a 4-byte big-endian length and its bytes. */
    public fun framesBytes(frames: List<ByteArray>): ByteArray {
        val total = frames.sumOf { 4L + it.size }
        require(frames.all { it.size <= FixtureFiles.MAX_FRAME_BYTES }) { "A frame is larger than the limit." }
        require(total <= FixtureFiles.MAX_FRAMES_BYTES) { "The frames are larger than the file limit." }
        val out = ByteArray(total.toInt())
        var offset = 0
        for (frame in frames) {
            val n = frame.size
            out[offset] = (n ushr 24).toByte()
            out[offset + 1] = (n ushr 16).toByte()
            out[offset + 2] = (n ushr 8).toByte()
            out[offset + 3] = n.toByte()
            frame.copyInto(out, offset + 4)
            offset += 4 + n
        }
        return out
    }

    private fun write(path: Path, text: String) {
        Files.write(path, text.toByteArray(Charsets.UTF_8))
    }
}
