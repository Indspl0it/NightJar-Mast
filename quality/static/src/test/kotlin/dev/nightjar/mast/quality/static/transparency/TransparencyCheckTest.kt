package dev.nightjar.mast.quality.static.transparency

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import org.junit.Test
import java.io.File

class TransparencyCheckTest {

    private val root by lazy { TransparencyCheck.repositoryRoot() }
    private val path = "core/detection/src/main/assets/analyzers/silent-call.yaml"
    private val keys = setOf("silent_call_innocent_1")

    // The real descriptors.

    @Test
    fun `every descriptor has sources, a changelog entry for its version and a resolving false-positive note`() {
        val keys = TransparencyCheck.stringKeys(root)
        val files = TransparencyCheck.descriptorFiles(root)
        assertThat(files).isNotEmpty()
        val problems = files.flatMap { (path, text) ->
            val (descriptor, problem) = TransparencyCheck.decode(path, text)
            listOfNotNull(problem) + descriptor?.let { TransparencyCheck.descriptorProblems(path, it, keys) }.orEmpty()
        }
        assertWithMessage("Transparency problems:\n" + problems.joinToString("\n")).that(problems).isEmpty()
    }

    @Test
    fun `every descriptor whose logic changed since the merge base has a new version and changelog entry`() {
        val git = GitBase.open(root)
        val problems = TransparencyCheck.descriptorFiles(root).flatMap { (path, text) ->
            val (descriptor, problem) = TransparencyCheck.decode(path, text)
            if (descriptor == null) return@flatMap listOfNotNull(problem)
            val folder = TransparencyCheck.implementationFolder(descriptor)
            val implementationChanged = folder != null && git.changedUnder(folder)
            TransparencyCheck.compare(path, git.textAt(path), text, descriptor, implementationChanged)
        }
        assertWithMessage("Changes without a version bump (base ${git.commit}):\n" + problems.joinToString("\n"))
            .that(problems).isEmpty()
    }

    @Test
    fun `every Kotlin analyzer has an implementation folder that exists`() {
        val folders = TransparencyCheck.descriptorFiles(root).mapNotNull { (path, text) ->
            TransparencyCheck.decode(path, text).first?.let { TransparencyCheck.implementationFolder(it) }
        }
        assertWithMessage("No Kotlin analyzer found, so the implementation part of the check is empty")
            .that(folders).isNotEmpty()
        val missing = folders.filterNot { File(root, it).isDirectory }
        assertWithMessage("Implementation folders that do not exist").that(missing).isEmpty()
    }

    // Sources, changelog and false-positive note.

    @Test
    fun `the synthetic descriptor passes`() {
        assertThat(TransparencyCheck.descriptorProblems(path, base(), keys)).isEmpty()
    }

    @Test
    fun `empty sources fail`() {
        assertThat(problems(base().copy(sources = emptyList())).single()).contains("sources")
    }

    @Test
    fun `a changelog without an entry for the current version fails`() {
        assertThat(problems(base().copy(version = 2)).single()).contains("no entry for version 2")
    }

    @Test
    fun `a missing false-positive note fails`() {
        val descriptor = base().let { it.copy(strings = it.strings.copy(innocentCauses = emptyList())) }
        assertThat(problems(descriptor).single()).contains("innocentCauses")
    }

    @Test
    fun `a false-positive note that does not resolve fails`() {
        val found = TransparencyCheck.descriptorProblems(path, base(), emptySet()).map { it.problem }
        assertThat(found.single()).contains("@string/silent_call_innocent_1")
    }

    // Version bump against the merge base.

    @Test
    fun `a descriptor edit without a version bump fails`() {
        val edited = BASE.replace("after: 10m", "after: 5m")
        val found = TransparencyCheck.compare(path, BASE, edited, decode(edited), implementationChanged = false)
        assertThat(found).hasSize(2)
        assertThat(found[0].problem).contains("transitions")
        assertThat(found[0].problem).contains("raise it above 1")
        assertThat(found[1].problem).contains("no new entry for version 1")
    }

    @Test
    fun `a gate or signal edit without a version bump fails`() {
        val gates = BASE.replace("gates: []", "gates: [roaming_foreign_plmn]")
        val signals = BASE.replace("class: MEDIUM", "class: WEAK")
        for (edited in listOf(gates, signals)) {
            val found = TransparencyCheck.compare(path, BASE, edited, decode(edited), false)
            assertWithMessage(edited).that(found).isNotEmpty()
        }
        assertThat(TransparencyCheck.logicChanges(base(), decode(gates))).containsExactly("gates")
        assertThat(TransparencyCheck.logicChanges(base(), decode(signals))).containsExactly("signals")
    }

    @Test
    fun `a version bump with a new changelog entry passes`() {
        val edited = bump(BASE.replace("after: 10m", "after: 5m"))
        assertThat(TransparencyCheck.compare(path, BASE, edited, decode(edited), false)).isEmpty()
    }

    @Test
    fun `a version bump without a new changelog entry fails`() {
        // The decoder refuses this form, so the descriptor is built by copy.
        val edited = BASE.replace("after: 10m", "after: 5m")
        val found = TransparencyCheck.compare(path, BASE, edited, decode(edited).copy(version = 2), false)
        assertThat(found.map { it.problem }.single()).contains("no new entry for version 2")
    }

    @Test
    fun `a Kotlin implementation change without a version bump fails`() {
        val found = TransparencyCheck.compare(path, BASE, BASE, base(), implementationChanged = true)
        assertThat(found.first().problem).contains("Kotlin implementation")
        val bumped = bump(BASE)
        assertThat(TransparencyCheck.compare(path, BASE, bumped, decode(bumped), true)).isEmpty()
    }

    @Test
    fun `a text-only edit such as sources needs no bump`() {
        val edited = BASE.replace("NDSS 2019", "NDSS Symposium 2019")
        assertThat(TransparencyCheck.compare(path, BASE, edited, decode(edited), false)).isEmpty()
    }

    @Test
    fun `a new descriptor needs no bump`() {
        assertThat(TransparencyCheck.compare(path, null, BASE, base(), true)).isEmpty()
    }

    @Test
    fun `an old form that no longer decodes counts every text change`() {
        val oldText = BASE.replace("kind: sequence", "kind: retired_kind")
        assertThat(TransparencyCheck.compare(path, oldText, BASE, base(), false)).isNotEmpty()
        val bumped = bump(BASE)
        assertThat(TransparencyCheck.compare(path, oldText, bumped, decode(bumped), false)).isEmpty()
        val noVersion = oldText.replace("version: 1\n", "")
        assertThat(TransparencyCheck.compare(path, noVersion, bumped, decode(bumped), false).single().problem)
            .contains("cannot be read")
    }

    @Test
    fun `the implementation folder is the package of the Kotlin class`() {
        val plain = base().copy(implementation = "kotlin:a.b.SilentCallAnalyzer")
        val nested = base().copy(implementation = "kotlin:a.b_c.Outer.Inner")
        assertThat(TransparencyCheck.implementationFolder(plain)).isEqualTo("core/detection/src/main/kotlin/a/b")
        assertThat(TransparencyCheck.implementationFolder(nested)).isEqualTo("core/detection/src/main/kotlin/a/b_c")
        assertThat(TransparencyCheck.implementationFolder(base())).isNull()
    }

    @Test
    fun `the base branch list is tried in order and an unknown branch stops the check`() {
        assertThat(GitBase.DEFAULT_BASES).containsExactly("origin/main", "main", "dev-integration").inOrder()
        val failure = runCatching { GitBase.open(root, mapOf(GitBase.BASE_ENV to "no-such-branch-for-test")) }
        assertThat(failure.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
    }

    private fun decode(text: String): AnalyzerDescriptor = AnalyzerDescriptorYaml.decode(text)

    private fun base(): AnalyzerDescriptor = decode(BASE)

    private fun problems(descriptor: AnalyzerDescriptor): List<String> =
        TransparencyCheck.descriptorProblems(path, descriptor, keys).map { it.problem }

    private fun bump(text: String): String = text.replace("version: 1\n", "version: 2\n").replace(
        "changelog:\n",
        "changelog:\n  - { version: 2, date: \"2026-11-23\", change: \"Shorter wait.\" }\n",
    )

    private companion object {
        val BASE = """
            id: silent_call
            version: 1
            feature_id: silent_call
            kind: sequence
            requires:
              all: [obs.call.precise_state]
            unavailable:
              - { state: unavailable, reason: "@string/silent_call_unavailable_no_source" }
            min_install_level: L1
            tiers: [T1, T2, T3, T4, T5]
            consumes: [CallStateChanged]
            min_confidence: MEDIUM
            default_enabled: true
            severity_out: [LOW]
            states: [idle, one_release]
            transitions:
              - from: idle
                on: CallStateChanged
                if: "event.direction == MT && event.state == DISCONNECTED && event.emergency == false"
                to: one_release
              - from: one_release
                on: CallStateChanged
                if: "event.direction == MT && event.state == DISCONNECTED && event.emergency == false"
                emit: { reason: silent_call_pattern, severity: LOW }
                to: idle
              - from: one_release
                after: 10m
                to: idle
            signals:
              - { key: silent_call_pattern, raw: LOW, class: MEDIUM, incident_type: LOCATION_REQUESTED }
            gates: []
            fp_note: "@string/silent_call_fp_note"
            strings:
              title: "@string/silent_call_title"
              summary: "@string/silent_call_summary"
              innocentCauses: ["@string/silent_call_innocent_1"]
              whatToDo: ["@string/silent_call_todo_1"]
            sources:
              - ref: "Hussain et al., Privacy Attacks to the 4G and 5G Cellular Paging Protocols, NDSS 2019"
                url: "https://www.ndss-symposium.org/"
            changelog:
              - { version: 1, date: "2026-11-22", change: "First version." }
            budget_ms: 2
        """.trimIndent() + "\n"
    }
}
