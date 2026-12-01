package dev.nightjar.mast.detection.runtime.compile

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.Analyzer
import org.junit.Test

class AnalyzerCompilerTest {

    private val compiler = CompileFixtures.compiler()

    private fun problems(result: CompileResult): List<LoadProblem> = when (result) {
        is CompileResult.Ok -> throw AssertionError("The descriptor compiled, but it must not.")
        is CompileResult.Failed -> result.problems
    }

    @Test
    fun eachDeclarativeKindBuildsItsMatcher() {
        assertThat(CompileFixtures.compiled(CompileFixtures.IDENTITY_REQUEST_SEQUENCE)).isInstanceOf(CompiledSequence::class.java)
        assertThat(CompileFixtures.compiled(CompileFixtures.SIGNATURE)).isInstanceOf(CompiledSignature::class.java)
        assertThat(CompileFixtures.compiled(CompileFixtures.RATE)).isInstanceOf(CompiledRate::class.java)
        val rate = CompileFixtures.compiled(CompileFixtures.RATE) as CompiledRate
        assertThat(rate.matcher.spec.baseline).isEqualTo("identity_exposure_hourly")
    }

    @Test
    fun compiledAnalyzerKnowsItsSourceAndConsumedTypes() {
        val analyzer = CompileFixtures.compiled(CompileFixtures.IDENTITY_REQUEST_SEQUENCE)
        assertThat(analyzer.id).isEqualTo("identity_request_sequence")
        assertThat(analyzer.source).isEqualTo("test.yaml")
        assertThat(analyzer.accepts("SecurityModeObserved")).isTrue()
        assertThat(analyzer.accepts("PagingObserved")).isFalse()
    }

    @Test
    fun kotlinDescriptorBindsToTheMapEntryWithTheSameId() {
        val analyzer = ClonedCellTestAnalyzer()
        val compiled = CompileFixtures.compiled(CompileFixtures.KOTLIN_CONSISTENCY, mapOf("cloned_cell" to analyzer))
        assertThat(compiled).isInstanceOf(CompiledKotlin::class.java)
        assertThat((compiled as CompiledKotlin).analyzer).isSameInstanceAs(analyzer)
    }

    @Test
    fun kotlinDescriptorWithoutBindingIsRejected() {
        val result = compiler.compile(CompileFixtures.decode(CompileFixtures.KOTLIN_CONSISTENCY), "a.yaml", emptyMap())
        assertThat(problems(result).map { it.path }).containsExactly("implementation")
    }

    @Test
    fun kotlinBindingOfAnotherClassIsRejected() {
        val result = compiler.compile(
            CompileFixtures.decode(CompileFixtures.KOTLIN_CONSISTENCY),
            "a.yaml",
            mapOf("cloned_cell" to OtherTestAnalyzer()),
        )
        assertThat(problems(result).single().message).contains("OtherTestAnalyzer")
    }

    @Test
    fun kotlinBindingWithAnotherIdOrVersionIsRejected() {
        val file = CompileFixtures.decode(CompileFixtures.KOTLIN_CONSISTENCY)
        val wrongId: Analyzer = ClonedCellTestAnalyzer(own = file.copy(id = "other_cell"))
        assertThat(problems(compiler.compile(file, "a.yaml", mapOf("cloned_cell" to wrongId))).map { it.path })
            .containsExactly("id")
        val wrongVersion: Analyzer = ClonedCellTestAnalyzer(own = file.copy(version = 3))
        assertThat(problems(compiler.compile(file, "a.yaml", mapOf("cloned_cell" to wrongVersion))).map { it.path })
            .containsExactly("version")
    }

    @Test
    fun kotlinAnalyzerThatThrowsFromItsDescriptorIsRejectedNotACrash() {
        val broken = ClonedCellTestAnalyzer(failure = IllegalStateException("not ready"))
        val result = compiler.compile(CompileFixtures.decode(CompileFixtures.KOTLIN_CONSISTENCY), "a.yaml", mapOf("cloned_cell" to broken))
        assertThat(problems(result).single().message).contains("not ready")
    }

    @Test
    fun declarativeDescriptorWithAKotlinBindingIsRejected() {
        val result = compiler.compile(
            CompileFixtures.decode(CompileFixtures.SIGNATURE),
            "a.yaml",
            mapOf("null_cipher" to ClonedCellTestAnalyzer()),
        )
        assertThat(problems(result).map { it.path }).containsExactly("implementation")
    }

    @Test
    fun declarativeHealthOrConsistencyNeedsAKotlinImplementation() {
        val result = compiler.compile(CompileFixtures.decode(CompileFixtures.DECLARATIVE_HEALTH), "a.yaml", emptyMap())
        val problem = problems(result).single()
        assertThat(problem.path).isEqualTo("implementation")
        assertThat(problem.message).contains("health")
    }

    @Test
    fun guardThatFailsTheTypeCheckIsRejectedWithItsPath() {
        val yaml = CompileFixtures.replaceLine(
            CompileFixtures.IDENTITY_REQUEST_SEQUENCE,
            "if:",
            "if: \"event.no_such_field == IMSI\"",
        )
        val result = compiler.compile(CompileFixtures.decode(yaml), "a.yaml", emptyMap())
        val problem = problems(result).single()
        assertThat(problem.path).isEqualTo("transitions[1].if")
        assertThat(problem.toString()).startsWith("transitions[1].if: Position ")
    }

    @Test
    fun severityThatFailsTheTypeCheckIsRejectedWithItsPath() {
        val yaml = CompileFixtures.replaceLine(
            CompileFixtures.SIGNATURE,
            "emit:",
            "emit: { reason: null_cipher_selected, severity: \"event.enc_alg ? HIGH : LOW\" }",
        )
        val result = compiler.compile(CompileFixtures.decode(yaml), "a.yaml", emptyMap())
        assertThat(problems(result).map { it.path }).containsExactly("emit.severity")
    }

    @Test
    fun sequenceOverTheStateOrTransitionLimitIsRejected() {
        val base = CompileFixtures.decode(CompileFixtures.TIMERS)
        val manyStates = base.copy(states = base.states + (1..AnalyzerCompiler.MAX_STATES).map { "extra_$it" })
        assertThat(problems(compiler.compile(manyStates, "a.yaml", emptyMap())).map { it.path }).containsExactly("states")

        val manyTransitions = base.copy(transitions = List(AnalyzerCompiler.MAX_TRANSITIONS + 1) { base.transitions.first() })
        assertThat(problems(compiler.compile(manyTransitions, "a.yaml", emptyMap())).map { it.path })
            .containsExactly("transitions")
    }

    @Test
    fun sequenceWithAStateThatIsNotListedIsRejectedNotACrash() {
        // The descriptor rules catch this at decode. The compiler still refuses a descriptor
        // that skipped them.
        val base = CompileFixtures.decode(CompileFixtures.TIMERS)
        val broken = base.copy(transitions = listOf(base.transitions.first().copy(to = "nowhere")) + base.transitions.drop(1))
        assertThat(problems(compiler.compile(broken, "a.yaml", emptyMap())).map { it.path }).containsExactly("transitions[0].to")
    }
}
