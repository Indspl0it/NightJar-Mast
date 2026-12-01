package dev.nightjar.mast.detection.analyzer_versioning.unit

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.detection.analyzers.support.AnalyzerFixtures
import dev.nightjar.mast.detection.analyzers.support.AnalyzerReplay
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.ContractFields
import dev.nightjar.mast.detection.incident_correlator.unit.stringTexts
import dev.nightjar.mast.detection.runtime.compile.AnalyzerCompiler
import dev.nightjar.mast.detection.runtime.compile.CompileResult
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.detection.versioning.DescriptorArchive
import dev.nightjar.mast.detection.versioning.Fingerprint
import dev.nightjar.mast.detection.versioning.InstalledDescriptor
import dev.nightjar.mast.detection.versioning.provenanceOf
import nightjar.contract.v1.NormalizedEvent
import org.junit.After
import org.junit.Test
import java.nio.file.Files
import java.util.Locale

/**
 * Re-scoring stored raw events with a changed analyzer version. The stored events replay through
 * version 1 and version 2 of one shipped descriptor. Each finding names its own version, the
 * descriptor archive keeps version 1 for the old findings after version 2 is installed, and the
 * raw events are the same bytes before and after.
 */
class RescoreConformanceTest {
    private val dir = Files.createTempDirectory("rescore").toFile()

    @After
    fun cleanUp() {
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
    }

    /**
     * The shipped descriptor as its first version: the version line is 1 and the changelog entries
     * of later versions are removed. The test then does not depend on the shipped version.
     */
    private val v1Text = BundledAnalyzers.text(STEM)
        .replace(Regex("(?m)^version: \\d+\\r?$"), "version: 1")
        .lines()
        .filterNot { Regex("^ {2}- \\{ version: (?!1,)\\d+,").containsMatchIn(it) }
        .joinToString("\n")

    /** Version 2 of the same descriptor: a new version line and a changelog entry for it. */
    private val v2Text: String by lazy {
        val versioned = v1Text.replace(Regex("(?m)^version: 1$"), "version: 2")
        check(versioned != v1Text) { "The test descriptor is not at version 1" }
        val entry = Regex("(?m)^  - \\{ version: 1, .*$").find(versioned) ?: error("No changelog entry for version 1")
        versioned.substring(0, entry.range.last + 1) +
            "\n  - { version: 2, date: \"2026-11-23\", change: \"Second version for the re-score test.\" }" +
            versioned.substring(entry.range.last + 1)
    }

    private fun compile(text: String): CompiledAnalyzer {
        val descriptor = AnalyzerDescriptorYaml.decode(text)
        return when (val result = AnalyzerCompiler(ContractFields.schema).compile(descriptor, "analyzers/$STEM.yaml", emptyMap())) {
            is CompileResult.Ok -> result.analyzer
            is CompileResult.Failed -> throw AssertionError("does not compile: ${result.problems}")
        }
    }

    private fun score(analyzer: CompiledAnalyzer, events: List<NormalizedEvent>): List<Finding> =
        AnalyzerReplay(analyzer).run(events).findings

    private fun hashOf(events: List<NormalizedEvent>): String =
        Fingerprint.sha256(events.fold(ByteArray(0)) { acc, e -> acc + NormalizedEvent.ADAPTER.encode(e) })

    @Test
    fun `a re-score with version 2 makes new findings linked to version 2 and keeps version 1`() {
        val events = AnalyzerFixtures.read(DETECTOR, FIXTURE).events.events
        val v1 = compile(v1Text)
        val v2 = compile(v2Text)
        assertThat(v2.descriptor.version).isEqualTo(2)
        assertThat(v2.descriptor.changelog.map { it.version }).containsExactly(1, 2).inOrder()

        val archive = DescriptorArchive(dir)
        archive.recordInstalled(listOf(InstalledDescriptor(DETECTOR, 1, v1Text)), nowMs = T0)
        val old = score(v1, events)
        assertThat(old).isNotEmpty()
        assertThat(old.map { it.analyzerVersion }.toSet()).containsExactly(1)

        // Version 2 is installed and the user re-scores the stored events.
        archive.recordInstalled(listOf(InstalledDescriptor(DETECTOR, 2, v2Text)), nowMs = T1)
        val new = score(v2, events)
        assertThat(new.map { it.analyzerVersion }.toSet()).containsExactly(2)
        assertThat(new.map { it.evidenceSeqs }).isEqualTo(old.map { it.evidenceSeqs })

        // The old findings still link to the version 1 text; the new ones to version 2.
        val oldLinks = archive.provenanceOf(old)
        val newLinks = archive.provenanceOf(new)
        assertThat(oldLinks.map { it.sha256 }.toSet()).containsExactly(Fingerprint.sha256(v1Text))
        assertThat(newLinks.map { it.sha256 }.toSet()).containsExactly(Fingerprint.sha256(v2Text))
        assertThat(archive.descriptorText(DETECTOR, 1, Fingerprint.sha256(v1Text))).isEqualTo(v1Text)
        assertThat(archive.entries().single { it.version == 1 }.retiredMs).isEqualTo(T1)
    }

    @Test
    fun `a re-score leaves the raw events unchanged`() {
        val events = AnalyzerFixtures.read(DETECTOR, FIXTURE).events.events
        val copy = events.toList()
        val before = hashOf(events)

        score(compile(v1Text), events)
        score(compile(v2Text), events)

        assertThat(hashOf(events)).isEqualTo(before)
        assertThat(events).isEqualTo(copy)
    }

    @Test
    fun `the incident detail line names the new and the old version`() {
        val text = stringTexts("analyzer_versioning").getValue("analyzer_versioning_rescored")

        assertThat(String.format(Locale.ROOT, text, 2, 1, "Threat"))
            .isEqualTo("Re-rated: rule v2 (was v1), Threat")
    }

    private companion object {
        const val STEM = "null-cipher"
        const val DETECTOR = "null_cipher"
        const val FIXTURE = "rrc_null_ciphering"
        const val T0 = 1_700_000_000_000L
        const val T1 = 1_700_000_600_000L
    }
}
