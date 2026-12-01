package dev.nightjar.mast.core.api.fixtures

import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.Verdict
import nightjar.contract.v1.NormalizedEvent
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path

/**
 * Reads the three fixture forms. Every problem gives a [FixtureFormatException] with the file name
 * and the 1-based line number (for a frames file: the frame number and byte offset in the text).
 */
public object FixtureReader {
    /** Reads the analyzer fixture [name] from [dir]. */
    public fun readAnalyzer(dir: Path, name: String): AnalyzerFixture {
        val eventsName = name + FixtureFiles.EVENTS
        val expectedName = name + FixtureFiles.EXPECTED
        return AnalyzerFixture(
            name = name,
            events = parseEvents(readText(dir.resolve(eventsName), eventsName), eventsName),
            expected = parseExpected(readText(dir.resolve(expectedName), expectedName), expectedName),
        )
    }

    /** Reads the pipeline replay fixture [name] from [dir]. */
    public fun readPipeline(dir: Path, name: String): PipelineFixture {
        val incidentsName = name + FixtureFiles.INCIDENTS
        return PipelineFixture(
            analyzer = readAnalyzer(dir, name),
            incidents = parseIncidents(readText(dir.resolve(incidentsName), incidentsName), incidentsName),
        )
    }

    /** Reads the backend fixture [name] from [dir]. */
    public fun readBackend(dir: Path, name: String): BackendFixture {
        val framesName = name + FixtureFiles.FRAMES
        val eventsName = name + FixtureFiles.EVENTS
        return BackendFixture(
            name = name,
            frames = parseFrames(
                readBytes(dir.resolve(framesName), framesName, FixtureFiles.MAX_FRAMES_BYTES),
                framesName,
            ),
            events = parseEvents(readText(dir.resolve(eventsName), eventsName), eventsName),
        )
    }

    /**
     * Parses an events file: one `NormalizedEvent` per line in proto3 JSON, with an optional first
     * line `{"context": {...}}`. A final line feed is allowed. An empty line elsewhere is an error.
     */
    public fun parseEvents(text: String, file: String? = null): EventsFile {
        if (text.length > FixtureFiles.MAX_TEXT_BYTES) throw tooLarge(file)
        val lines = text.split('\n').let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }
        var context: Map<String, FixtureValue>? = null
        val events = ArrayList<NormalizedEvent>(lines.size)
        lines.forEachIndexed { index, raw ->
            val number = index + 1
            val line = raw.removeSuffix("\r")
            if (line.length > FixtureFiles.MAX_LINE_CHARS) {
                throw FixtureFormatException(file, number, "line is longer than the limit")
            }
            if (line.isBlank()) throw FixtureFormatException(file, number, "empty line")
            val value = try {
                FixtureJson.parse(line)
            } catch (e: ValueProblem) {
                throw FixtureFormatException(file, number, "not valid JSON: ${e.message}", e)
            }
            val contextValue = contextOf(value)
            if (contextValue != null) {
                if (index != 0) throw FixtureFormatException(file, number, "the context line must be the first line")
                context = contextValue
                return@forEachIndexed
            }
            events += try {
                ProtoJson.decode(NormalizedEvent::class.java, value)
            } catch (e: ValueProblem) {
                throw FixtureFormatException(file, number, "not a valid event: ${e.message}", e)
            }
        }
        return EventsFile(context, events)
    }

    private fun contextOf(value: FixtureValue): Map<String, FixtureValue>? {
        val obj = value as? FixtureValue.Obj ?: return null
        if (obj.fields.keys != setOf("context")) return null
        val inner = obj.fields["context"] as? FixtureValue.Obj ?: return null
        return inner.fields
    }

    /**
     * Parses an expected file: a `findings:` list. Each entry has `analyzer`, `version`, `reason`,
     * `severity` (HIGH, LOW or INFO) and `evidence_seqs`. `findings: []` is a negative fixture.
     */
    public fun parseExpected(text: String, file: String? = null): List<ExpectedFinding> {
        val root = rootMapping(text, file, "findings")
        val list = seqOf(root, "findings", file)
        return list.items.map { node ->
            val entry = entryOf(node, file, setOf("analyzer", "version", "reason", "severity", "evidence_seqs"))
            ExpectedFinding(
                analyzer = name(entry, "analyzer", file),
                version = int(entry, "version", file, min = 1),
                reason = name(entry, "reason", file),
                severity = enumOf(entry, "severity", file) { RawSeverity.entries.firstOrNull { e -> e.name == it } },
                evidenceSeqs = longs(entry, "evidence_seqs", file),
            )
        }
    }

    /**
     * Parses an incidents file: an `incidents:` list. Each entry has `type` (an incident type name),
     * `verdict` (a verdict name), `fold_count` and `gates` (gate IDs).
     */
    public fun parseIncidents(text: String, file: String? = null): List<ExpectedIncident> {
        val root = rootMapping(text, file, "incidents")
        val list = seqOf(root, "incidents", file)
        return list.items.map { node ->
            val entry = entryOf(node, file, setOf("type", "verdict", "fold_count", "gates"))
            ExpectedIncident(
                type = enumOf(entry, "type", file) { IncidentType.entries.firstOrNull { e -> e.name == it } },
                verdict = enumOf(entry, "verdict", file) { Verdict.entries.firstOrNull { e -> e.name == it } },
                foldCount = int(entry, "fold_count", file, min = 1),
                gates = seqOf(entry, "gates", file).items.map { g ->
                    val id = (g as? YamlScalar)?.content
                        ?: throw FixtureFormatException(file, g.line, "a gate must be a gate ID")
                    GateId.entries.firstOrNull { it.id == id }
                        ?: throw FixtureFormatException(file, g.line, "unknown gate \"$id\"")
                },
            )
        }
    }

    /**
     * Parses a frames file: each frame is a 4-byte big-endian length followed by that many bytes.
     */
    public fun parseFrames(bytes: ByteArray, file: String? = null): List<ByteArray> {
        if (bytes.size > FixtureFiles.MAX_FRAMES_BYTES) throw tooLarge(file)
        val frames = ArrayList<ByteArray>()
        var offset = 0
        while (offset < bytes.size) {
            val frameNumber = frames.size + 1
            if (bytes.size - offset < 4) {
                throw FixtureFormatException(file, 0, "frame $frameNumber at byte $offset: truncated length")
            }
            val length = ((bytes[offset].toLong() and 0xFF) shl 24) or ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
                ((bytes[offset + 2].toLong() and 0xFF) shl 8) or (bytes[offset + 3].toLong() and 0xFF)
            if (length > FixtureFiles.MAX_FRAME_BYTES) {
                throw FixtureFormatException(
                    file,
                    0,
                    "frame $frameNumber at byte $offset: length $length is larger than the limit",
                )
            }
            val start = offset + 4
            if (bytes.size - start < length) {
                throw FixtureFormatException(file, 0, "frame $frameNumber at byte $offset: truncated frame")
            }
            frames += bytes.copyOfRange(start, start + length.toInt())
            offset = start + length.toInt()
        }
        return frames
    }

    // -----------------------------------------------------------------------------------------
    // Helpers.

    private fun readBytes(path: Path, file: String, limit: Int): ByteArray {
        try {
            val size = Files.size(path)
            if (size > limit) throw FixtureFormatException(file, 0, "file is larger than the limit")
            return Files.readAllBytes(path)
        } catch (e: IOException) {
            throw FixtureFormatException(file, 0, "cannot be read: ${e.message}", e)
        }
    }

    private fun readText(path: Path, file: String): String {
        val bytes = readBytes(path, file, FixtureFiles.MAX_TEXT_BYTES)
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString().removePrefix("﻿")
        } catch (e: CharacterCodingException) {
            throw FixtureFormatException(file, 0, "not valid UTF-8", e)
        }
    }

    private fun tooLarge(file: String?) = FixtureFormatException(file, 0, "file is larger than the limit")

    private fun rootMapping(text: String, file: String?, key: String): YamlMap {
        if (text.length > FixtureFiles.MAX_TEXT_BYTES) throw tooLarge(file)
        val root = try {
            FixtureYaml.parse(text)
        } catch (e: YamlProblem) {
            throw FixtureFormatException(file, e.line, e.message ?: "not valid YAML", e)
        }
        if (root == null || root is YamlNull) throw FixtureFormatException(file, 0, "empty file, expected \"$key:\"")
        val mapping = root as? YamlMap ?: throw FixtureFormatException(file, root.line, "expected \"$key:\"")
        for ((name, node) in mapping.entries) {
            if (name.content != key) throw FixtureFormatException(file, node.line, "unknown key \"${name.content}\"")
        }
        return mapping
    }

    private fun YamlMap.child(key: String): YamlNode? = entries.entries.firstOrNull { it.key.content == key }?.value

    private fun seqOf(mapping: YamlMap, key: String, file: String?): YamlList {
        val node = mapping.child(key) ?: throw FixtureFormatException(file, mapping.line, "missing \"$key\"")
        return node as? YamlList ?: throw FixtureFormatException(file, node.line, "\"$key\" must be a list")
    }

    private fun entryOf(node: YamlNode, file: String?, keys: Set<String>): YamlMap {
        val entry = node as? YamlMap ?: throw FixtureFormatException(file, node.line, "a list entry must be a mapping")
        for ((name, value) in entry.entries) {
            if (name.content !in keys) throw FixtureFormatException(file, value.line, "unknown key \"${name.content}\"")
        }
        for (key in keys) {
            if (entry.child(key) == null) throw FixtureFormatException(file, entry.line, "missing \"$key\"")
        }
        return entry
    }

    /** The text of the single value [key] of [entry], and its line. */
    private fun scalar(entry: YamlMap, key: String, file: String?): Pair<String, Int> {
        val node = entry.child(key) ?: throw FixtureFormatException(file, entry.line, "missing \"$key\"")
        val scalar = node as? YamlScalar
            ?: throw FixtureFormatException(file, node.line, "\"$key\" must be a single value")
        return scalar.content to scalar.line
    }

    private val NAME = Regex("^[a-z][a-z0-9_]{0,127}$")

    private fun name(entry: YamlMap, key: String, file: String?): String {
        val (s, line) = scalar(entry, key, file)
        if (!NAME.matches(s)) {
            throw FixtureFormatException(file, line, "\"$key\" must be a lower snake case name: \"$s\"")
        }
        return s
    }

    private fun int(entry: YamlMap, key: String, file: String?, min: Int): Int {
        val (text, line) = scalar(entry, key, file)
        val n = text.toIntOrNull() ?: throw FixtureFormatException(file, line, "\"$key\" must be an integer")
        if (n < min) throw FixtureFormatException(file, line, "\"$key\" must be $min or more")
        return n
    }

    private fun longs(entry: YamlMap, key: String, file: String?): List<Long> {
        val node = entry.child(key) ?: throw FixtureFormatException(file, entry.line, "missing \"$key\"")
        val seq = node as? YamlList ?: throw FixtureFormatException(file, node.line, "\"$key\" must be a list")
        return seq.items.map { item ->
            val n = (item as? YamlScalar)?.content?.toLongOrNull()
                ?: throw FixtureFormatException(file, item.line, "\"$key\" must hold integers")
            if (n < 0) throw FixtureFormatException(file, item.line, "\"$key\" cannot hold a negative number")
            n
        }
    }

    private fun <E> enumOf(entry: YamlMap, key: String, file: String?, lookup: (String) -> E?): E {
        val (name, line) = scalar(entry, key, file)
        return lookup(name) ?: throw FixtureFormatException(file, line, "\"$key\" has an unknown value \"$name\"")
    }
}
