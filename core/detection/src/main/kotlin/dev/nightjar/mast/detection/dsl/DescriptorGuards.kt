package dev.nightjar.mast.detection.dsl

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor

/**
 * The compiled expressions of one analyzer descriptor.
 *
 * @property transitionGuards The compiled `if` of each transition, in the order of
 *   [AnalyzerDescriptor.transitions]. Null for a transition without `if`.
 * @property transitionSeverities The compiled `emit.severity` of each transition, in the same
 *   order. Null for a transition without `emit`.
 * @property predicate The compiled `predicate`, or null when the descriptor has none.
 * @property emitSeverity The compiled top-level `emit.severity`, or null when there is no `emit`.
 */
data class DescriptorGuards(
    val transitionGuards: List<CompiledGuard?>,
    val transitionSeverities: List<CompiledSeverity?>,
    val predicate: CompiledGuard?,
    val emitSeverity: CompiledSeverity?,
) {
    /**
     * An expression of a descriptor that did not compile.
     *
     * @property path Where the expression is in the descriptor, for example `transitions[1].if`.
     * @property error Why it did not compile.
     */
    data class Problem(val path: String, val error: GuardCompileError) {
        override fun toString(): String = "$path: $error"
    }

    /** The result of [compile]: all expressions compiled, or every problem found. */
    sealed interface Result {
        /** Every expression compiled. */
        data class Ok(val guards: DescriptorGuards) : Result

        /** One or more expressions did not compile. The list is in descriptor order. Never empty. */
        data class Failed(val problems: List<Problem>) : Result
    }

    companion object {
        /**
         * Compiles every guard and severity expression of [descriptor] against [schema]. A
         * transition `if` and `emit.severity` see the transition's `on` event. A transition with
         * `after` only has no event. The top-level `predicate` and `emit.severity` see every type in
         * `consumes`. This function never throws for a bad expression. It returns every problem
         * with its path, so the loader can reject the descriptor with its file name.
         */
        fun compile(descriptor: AnalyzerDescriptor, schema: GuardSchema): Result {
            val problems = mutableListOf<Problem>()
            val guards = ArrayList<CompiledGuard?>(descriptor.transitions.size)
            val severities = ArrayList<CompiledSeverity?>(descriptor.transitions.size)

            descriptor.transitions.forEachIndexed { index, transition ->
                val eventTypes = transition.event?.let { setOf(it) } ?: emptySet()
                guards += transition.guard?.let { text ->
                    collect("transitions[$index].if", GuardCompiler.condition(text, schema, eventTypes), problems)
                }
                severities += transition.emit?.let { emit ->
                    collect(
                        "transitions[$index].emit.severity",
                        GuardCompiler.severity(emit.severity, schema, eventTypes),
                        problems,
                    )
                }
            }

            val consumed = descriptor.consumes.toSet()
            val predicate = descriptor.predicate?.let { text ->
                collect("predicate", GuardCompiler.condition(text, schema, consumed), problems)
            }
            val emitSeverity = descriptor.emit?.let { emit ->
                collect("emit.severity", GuardCompiler.severity(emit.severity, schema, consumed), problems)
            }

            return if (problems.isEmpty()) {
                Result.Ok(DescriptorGuards(guards, severities, predicate, emitSeverity))
            } else {
                Result.Failed(problems.toList())
            }
        }

        private fun <T> collect(path: String, result: GuardCompileResult<T>, problems: MutableList<Problem>): T? =
            when (result) {
                is GuardCompileResult.Ok -> result.value
                is GuardCompileResult.Failed -> {
                    problems += Problem(path, result.error)
                    null
                }
            }
    }
}
