package dev.nightjar.mast.core.api.analyzer.descriptor

import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** The checks behind [AnalyzerDescriptor.problems]. */
internal object AnalyzerDescriptorRules {
    private val DATE_PATTERN = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")

    fun check(d: AnalyzerDescriptor): List<AnalyzerDescriptorProblem> {
        val p = Problems()
        p.pluginId("id", d.id)
        p.pluginId("feature_id", d.featureId)
        if (d.version < 1) p.add("version", "The version must be 1 or more.")
        checkInputs(d, p)
        checkSignals(d, p)
        checkStringsAndSources(d, p)
        checkChangelog(d, p)
        if (d.budgetMs !in 1..AnalyzerDescriptor.MAX_BUDGET_MS) {
            p.add("budget_ms", "The budget must be from 1 to ${AnalyzerDescriptor.MAX_BUDGET_MS} ms.")
        }
        val implementation = d.implementation
        if (implementation != null && !AnalyzerDescriptor.IMPLEMENTATION_PATTERN.matches(implementation)) {
            p.add("implementation", "\"$implementation\" is not kotlin: followed by a fully qualified class name.")
        }
        checkKind(d, p)
        return p.list
    }

    private fun checkInputs(d: AnalyzerDescriptor, p: Problems) {
        if (d.consumes.isEmpty()) p.add("consumes", "Name at least one event type.")
        d.consumes.forEachIndexed { i, type ->
            if (EventTypeNames.typeOf(type) == null) {
                p.add("consumes[$i]", "\"$type\" is not a known event type. Use a contract body name such as IdentityRequested.")
            }
        }
        p.unique("consumes", d.consumes)
        if (d.severityOut.isEmpty()) p.add("severity_out", "Name at least one severity.")
        p.unique("severity_out", d.severityOut.map { it.name })
        p.unique("gates", d.gates.map { it.id })
        p.unique("optional", d.optional.map { it.value })
        d.optional.forEachIndexed { i, capability ->
            if (capability in d.requires.all) {
                p.add("optional[$i]", "\"${capability.value}\" is also in requires.all. A capability is required or optional, not both.")
            }
        }
        p.unique("unavailable", d.unavailable.map { it.state.name.lowercase() })
    }

    private fun checkSignals(d: AnalyzerDescriptor, p: Problems) {
        d.signals.forEachIndexed { i, signal ->
            if (!AnalyzerDescriptor.NAME_PATTERN.matches(signal.key)) {
                p.add("signals[$i].key", "The reason \"${signal.key}\" is not lower snake case.")
            }
            if (signal.raw !in d.severityOut) {
                p.add("signals[$i].raw", "The severity ${signal.raw.name} is not in severity_out.")
            }
        }
        p.unique("signals", d.signals.map { it.key })
        val shorthand = d.signalClass != null && d.incidentType != null
        if (d.signalClass != null && d.incidentType == null) {
            p.add("incident_type", "signal_class and incident_type must be given together.")
        }
        if (d.signalClass == null && d.incidentType != null) {
            p.add("signal_class", "signal_class and incident_type must be given together.")
        }
        if (d.signals.isEmpty() && !shorthand) {
            if (d.implementation != null) {
                p.add("signal_class", "A Kotlin analyzer without signals must give signal_class and incident_type.")
            } else {
                p.add("signals", "Give at least one signals entry, or the shorthand pair signal_class and incident_type.")
            }
        }
        val keys = d.signals.map { it.key }.toSet()

        // Every emit in the file must resolve an incident type: a signals entry or the shorthand
        // pair. A finding without an incident type would be dropped at run time.
        if (!shorthand) {
            d.transitions.forEachIndexed { i, t ->
                val reason = t.emit?.reason
                if (reason != null && reason !in keys) p.add("transitions[$i].emit", noIncidentType(reason))
            }
            val reason = d.emit?.reason
            if (reason != null && reason !in keys) p.add("emit", noIncidentType(reason))
        }

        // Without a Kotlin implementation, every reason comes from an emit in this file, so a
        // signals entry that no emit uses is a typing error.
        if (d.implementation == null) {
            val emitted = (d.transitions.mapNotNull { it.emit?.reason } + listOfNotNull(d.emit?.reason)).toSet()
            d.signals.forEachIndexed { i, signal ->
                if (signal.key !in emitted) p.add("signals[$i].key", "No emit uses the reason \"${signal.key}\".")
            }
        }
    }

    private fun noIncidentType(reason: String): String =
        "The reason \"$reason\" has no incident type. Add a signals entry for it, or give signal_class and incident_type."

    private fun checkStringsAndSources(d: AnalyzerDescriptor, p: Problems) {
        p.unique("strings.innocentCauses", d.strings.innocentCauses.map { it.value })
        p.unique("strings.whatToDo", d.strings.whatToDo.map { it.value })
        if (d.sources.isEmpty()) p.add("sources", "Name at least one source.")
        d.sources.forEachIndexed { i, source ->
            if (source.ref.isBlank()) p.add("sources[$i].ref", "The citation must not be empty.")
            val url = source.url
            if (url != null && !AnalyzerDescriptor.URL_PATTERN.matches(url)) {
                p.add("sources[$i].url", "Use an HTTPS link without spaces.")
            }
        }
    }

    private fun checkChangelog(d: AnalyzerDescriptor, p: Problems) {
        if (d.changelog.isEmpty()) {
            p.add("changelog", "Add one entry for each version.")
            return
        }
        d.changelog.forEachIndexed { i, entry ->
            if (entry.version < 1) p.add("changelog[$i].version", "The version must be 1 or more.")
            if (entry.version > d.version) {
                p.add("changelog[$i].version", "Version ${entry.version} is newer than the analyzer version ${d.version}.")
            }
            if (!isDate(entry.date)) p.add("changelog[$i].date", "\"${entry.date}\" is not a date in the form YYYY-MM-DD.")
            if (entry.change.isBlank()) p.add("changelog[$i].change", "Say what changed.")
        }
        p.unique("changelog", d.changelog.map { it.version.toString() })
        if (d.version >= 1 && d.changelog.none { it.version == d.version }) {
            p.add("changelog", "Add an entry for the current version ${d.version}.")
        }
    }

    private fun isDate(text: String): Boolean {
        if (!DATE_PATTERN.matches(text)) return false
        return try {
            LocalDate.parse(text)
            true
        } catch (e: DateTimeParseException) {
            false
        }
    }

    private fun checkKind(d: AnalyzerDescriptor, p: Problems) {
        val dsl = d.implementation == null
        when (d.kind) {
            AnalyzerKind.SEQUENCE -> checkSequence(d, p, dsl)
            AnalyzerKind.RATE -> checkRate(d, p, dsl)
            AnalyzerKind.SIGNATURE -> {
                if (dsl && d.predicate == null) p.add("predicate", "A signature analyzer without an implementation needs a predicate.")
                if (dsl && d.emit == null) p.add("emit", "A signature analyzer without an implementation needs emit.")
            }
            AnalyzerKind.CONSISTENCY, AnalyzerKind.HEALTH -> Unit
        }
        d.predicate?.let { p.guard("predicate", it) }
        d.emit?.let { checkEmit(d, p, "emit", it) }

        // Fields that belong to another kind.
        if (d.kind != AnalyzerKind.SEQUENCE) {
            if (d.states.isNotEmpty()) p.add("states", "Only a sequence analyzer has states.")
            if (d.transitions.isNotEmpty()) p.add("transitions", "Only a sequence analyzer has transitions.")
        }
        if (d.kind != AnalyzerKind.RATE) {
            if (d.metric != null) p.add("metric", "Only a rate analyzer has a metric.")
            if (d.baseline != null) p.add("baseline", "Only a rate analyzer has a baseline.")
            if (d.test != null) p.add("test", "Only a rate analyzer has a test.")
            if (d.threshold != null) p.add("threshold", "Only a rate analyzer has a threshold.")
        }
        if (d.kind != AnalyzerKind.SIGNATURE && d.predicate != null) {
            p.add("predicate", "Only a signature analyzer has a predicate. A sequence analyzer uses transition guards.")
        }
        if (d.kind != AnalyzerKind.RATE && d.kind != AnalyzerKind.SIGNATURE && d.emit != null) {
            p.add("emit", "Only rate and signature analyzers have a top-level emit.")
        }
    }

    private fun checkSequence(d: AnalyzerDescriptor, p: Problems, dsl: Boolean) {
        if (d.states.isEmpty()) p.add("states", "A sequence analyzer needs at least one state.")
        d.states.forEachIndexed { i, state ->
            if (!AnalyzerDescriptor.NAME_PATTERN.matches(state)) p.add("states[$i]", "\"$state\" is not lower snake case.")
        }
        p.unique("states", d.states)
        if (d.transitions.isEmpty()) p.add("transitions", "A sequence analyzer needs at least one transition.")
        d.transitions.forEachIndexed { i, t ->
            val base = "transitions[$i]"
            if (t.from !in d.states) p.add("$base.from", "\"${t.from}\" is not in states.")
            if (t.to !in d.states) p.add("$base.to", "\"${t.to}\" is not in states.")
            val event = t.event
            if (event == null && t.after == null) {
                p.add(base, "A transition needs on, after or both.")
            }
            if (event != null && event !in d.consumes) p.add("$base.on", "\"$event\" is not in consumes.")
            t.guard?.let { p.guard("$base.if", it) }
            t.emit?.let { checkEmit(d, p, "$base.emit", it) }
        }
        if (dsl && d.transitions.isNotEmpty() && d.transitions.none { it.emit != null }) {
            p.add("transitions", "A sequence analyzer without an implementation needs at least one transition with emit.")
        }
    }

    private fun checkRate(d: AnalyzerDescriptor, p: Problems, dsl: Boolean) {
        val metric = d.metric
        if (metric == null) {
            p.add("metric", "A rate analyzer needs a metric.")
        } else if (!AnalyzerDescriptor.NAME_PATTERN.matches(metric)) {
            p.add("metric", "\"$metric\" is not lower snake case.")
        }
        val baseline = d.baseline
        if (baseline == null) {
            p.add("baseline", "A rate analyzer needs a baseline.")
        } else if (!AnalyzerDescriptor.NAME_PATTERN.matches(baseline)) {
            p.add("baseline", "\"$baseline\" is not lower snake case.")
        }
        val test = d.test
        if (test == null) p.add("test", "A rate analyzer needs a test.")
        val threshold = d.threshold
        when {
            threshold == null -> p.add("threshold", "A rate analyzer needs a threshold.")
            !threshold.isFinite() -> p.add("threshold", "The threshold must be a finite number.")
            test == RateTest.POISSON || test == RateTest.BINOMIAL ->
                if (threshold <= 0.0 || threshold >= 1.0) {
                    val testName = if (test == RateTest.POISSON) "poisson" else "binomial"
                    p.add("threshold", "A $testName threshold is a probability more than 0 and less than 1.")
                }
            else -> if (threshold <= 0.0) p.add("threshold", "The threshold must be more than 0.")
        }
        if (dsl && d.emit == null) p.add("emit", "A rate analyzer without an implementation needs emit.")
    }

    private fun checkEmit(d: AnalyzerDescriptor, p: Problems, path: String, emit: Emit) {
        if (!AnalyzerDescriptor.NAME_PATTERN.matches(emit.reason)) {
            p.add("$path.reason", "The reason \"${emit.reason}\" is not lower snake case.")
        }
        val leaves = try {
            emit.severity.leaves()
        } catch (e: GuardExprException) {
            p.add("$path.severity", e.message.orEmpty())
            return
        }
        leaves.filter { it !in d.severityOut }.forEach { severity ->
            p.add("$path.severity", "The severity ${severity.name} is not in severity_out.")
        }
    }

    private class Problems {
        val list = mutableListOf<AnalyzerDescriptorProblem>()

        fun add(path: String, message: String) {
            list += AnalyzerDescriptorProblem(path, message)
        }

        fun pluginId(path: String, value: String) {
            if (!FeatureDescriptor.ID_PATTERN.matches(value)) {
                add(path, "\"$value\" is not lower snake case.")
            } else if (FeatureDescriptor.REQUIREMENT_NUMBER_PATTERN.containsMatchIn(value)) {
                add(path, "\"$value\" looks like a requirement number. Use a descriptive name.")
            }
        }

        fun unique(path: String, values: List<String>) {
            values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.forEach { value ->
                add(path, "\"$value\" occurs more than one time.")
            }
        }

        fun guard(path: String, text: String) {
            try {
                GuardExpr.parse(text)
            } catch (e: GuardExprException) {
                add(path, e.message.orEmpty())
            }
        }
    }
}
