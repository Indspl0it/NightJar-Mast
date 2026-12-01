package dev.nightjar.mast.hook.payload.health

import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookReport
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source

/** The health state of one hook plug-in, as Health shows it. */
enum class HookHealthState(val wire: String) {
    /** Installed, and at least one target works or it needs no target. */
    ACTIVE("active"),

    /** Every target of the plug-in is missing on this firmware. */
    UNRESOLVED("unresolved"),

    /** The plug-in switched itself off after failures, or it did not load. */
    DISABLED("disabled"),

    /** A kill switch turned the plug-in into pass-through. */
    KILLED("killed"),
}

/** The state of one target (one method, class or lookup) of a plug-in. */
enum class TargetHealthState(val wire: String) {
    /** The target is hooked. */
    INSTALLED("installed"),

    /** The target is missing or cannot be hooked. The reason says why. */
    UNRESOLVED("unresolved"),
}

/** One target of a plug-in. [reason] is empty for an installed target. */
data class ManifestTarget(val target: String, val state: TargetHealthState, val reason: String = "")

/**
 * One plug-in line of the manifest. [failures] is the total since the process started. [targets]
 * lists each target with its own state, so a plug-in with one working and one missing target shows both.
 */
data class ManifestEntry(
    val hookId: String,
    val state: HookHealthState,
    val failures: Long,
    val targets: List<ManifestTarget> = emptyList(),
)

/** Who sends the manifest: the hooked process, the API level and the device maker. */
data class ProcessIdentity(val process: String, val apiLevel: Int, val oem: String)

/** The hook manifest of one process. */
data class HookManifest(val identity: ProcessIdentity, val hooks: List<ManifestEntry>)

/**
 * Builds the manifest from the hook framework reports. Not thread safe: one reporter thread owns it.
 *
 * State rules, strongest first: disabled (self-disabled or did not load), killed (kill switch),
 * unresolved (installed nothing and at least one target was missing), active. A plug-in that
 * installed nothing and named no missing target is reported as unresolved by the runtime, so
 * it never shows as active. Each target keeps its own state.
 */
class HookManifestModel {
    private class Tracked {
        var hooks = 0
        var unresolved = 0
        var failures = 0L
        var disabled = false
        val targets = LinkedHashMap<String, ManifestTarget>()

        /** True after the install report: further hooks are late ones that the install report did not count. */
        var lateHooks = false

        /** Keeps the newest state of [target]. A full list keeps what it has. */
        fun target(target: String, state: TargetHealthState, reason: String) {
            val name = target.take(MAX_TARGET_CHARS)
            // A plug-in that hooks late (when the device profile arrives) has now done something.
            if (state == TargetHealthState.INSTALLED) targets.remove(HookReport.NO_HOOK_TARGET)
            if (name !in targets && targets.size >= MAX_TARGETS) return
            targets[name] = ManifestTarget(name, state, cleanReason(reason))
        }
    }

    private val tracked = LinkedHashMap<String, Tracked>()

    /** Applies one report. Reports for ids that are not hook ids (class names) are left out. */
    fun apply(report: HookReport) {
        when (report) {
            is HookReport.Installed -> entry(report.hookId)?.apply {
                hooks = report.hooks.coerceAtLeast(0)
                unresolved = report.unresolved.coerceAtLeast(0)
                lateHooks = true
            }
            is HookReport.Unresolved -> entry(report.hookId)?.apply {
                if (unresolved < Int.MAX_VALUE) unresolved++
                target(report.target, TargetHealthState.UNRESOLVED, report.reason)
            }
            is HookReport.Hooked -> entry(report.hookId)?.apply {
                val before = targets[report.target.take(MAX_TARGET_CHARS)]?.state
                target(report.target, TargetHealthState.INSTALLED, report.note)
                // A hook that arrives after the install report (late, from the device profile) counts at once.
                if (before != TargetHealthState.INSTALLED && lateHooks) hooks++
                if (before == TargetHealthState.UNRESOLVED && unresolved > 0) unresolved--
            }
            is HookReport.Failed -> entry(report.hookId)?.apply {
                if (failures < Long.MAX_VALUE) failures++
            }
            is HookReport.Disabled -> entry(report.hookId)?.disabled = true
            // A duplicate id must not overwrite the plug-in that loaded under that id.
            is HookReport.Skipped -> if (report.hookId !in tracked) entry(report.hookId)?.disabled = true
            is HookReport.BackgroundDropped -> Unit
        }
    }

    /** The manifest now. [isKilled] reads the kill switches; a failing read counts as not killed. */
    fun snapshot(identity: ProcessIdentity, isKilled: (String) -> Boolean): HookManifest {
        val hooks = tracked.entries
            .sortedBy { it.key }
            .map { (id, t) -> ManifestEntry(id, stateOf(id, t, isKilled), t.failures, t.targets.values.toList()) }
        return HookManifest(identity, hooks)
    }

    private fun stateOf(id: String, t: Tracked, isKilled: (String) -> Boolean): HookHealthState {
        val killed = try {
            isKilled(id)
        } catch (_: Throwable) {
            false
        }
        return when {
            t.disabled -> HookHealthState.DISABLED
            killed -> HookHealthState.KILLED
            t.hooks == 0 && t.unresolved > 0 -> HookHealthState.UNRESOLVED
            else -> HookHealthState.ACTIVE
        }
    }

    private fun entry(hookId: String): Tracked? {
        if (hookId == CHANNEL_REPORT_ID || !HookPlugin.ID_PATTERN.matches(hookId)) return null
        tracked[hookId]?.let { return it }
        if (tracked.size >= MAX_HOOKS) return null
        return Tracked().also { tracked[hookId] = it }
    }

    companion object {
        /** Most plug-ins in one manifest. The same limit applies to the channel manifest. */
        const val MAX_HOOKS: Int = 256

        /** Most targets that the manifest lists for one plug-in. */
        const val MAX_TARGETS: Int = 16

        /** Longest target name in the manifest. */
        const val MAX_TARGET_CHARS: Int = 120

        /** Longest reason text in the manifest. */
        const val MAX_REASON_CHARS: Int = 80

        /** A reason without the separators of the wire form, cut to [MAX_REASON_CHARS]. */
        internal fun cleanReason(reason: String): String =
            reason.replace(';', ',').replace('\n', ' ').trim().take(MAX_REASON_CHARS)

        /** Reports about the channel itself use this id. It is not a plug-in. */
        private const val CHANNEL_REPORT_ID = "hook_channel"
    }
}

/** Encodes a [HookManifest] as an event for the hook channel. */
object HookManifestEvents {
    /** The generic event type of the manifest. */
    const val TYPE: String = "hook_manifest"

    private const val BACKEND = "hook"

    private const val FIELD_PREFIX = "hook."

    /**
     * The health state of each plug-in in a manifest event, by hook id. Null when [event] is not a
     * manifest event. A field with an unknown state, or an id that is not valid, is left out. At
     * most [HookManifestModel.MAX_HOOKS] plug-ins. The app reads this too, so the hub can keep the
     * states before any observation run starts.
     */
    fun statesOf(event: NormalizedEvent): Map<String, HookHealthState>? {
        val body = event.generic_event ?: return null
        if (body.type != TYPE) return null
        val states = LinkedHashMap<String, HookHealthState>()
        for ((key, value) in body.fields) {
            if (states.size >= HookManifestModel.MAX_HOOKS) break
            if (!key.startsWith(FIELD_PREFIX)) continue
            val id = key.removePrefix(FIELD_PREFIX)
            if (!HookPlugin.ID_PATTERN.matches(id)) continue
            val wire = value.substringBefore(';')
            val state = HookHealthState.entries.firstOrNull { it.wire == wire } ?: continue
            states[id] = state
        }
        return states
    }

    /**
     * One framework event of the hook backend with a generic body: process, api, oem, hook_count
     * and one field per plug-in, `hook.<id>` = `<state>;failures=<n>`. It carries no identifier.
     * [seq] defaults to the elapsed time, which grows across all producers of the process.
     */
    fun toEvent(
        manifest: HookManifest,
        elapsedNanos: Long,
        wallMillis: Long,
        seq: Long = elapsedNanos,
    ): NormalizedEvent {
        val fields = LinkedHashMap<String, String>()
        fields["process"] = manifest.identity.process
        fields["api"] = manifest.identity.apiLevel.toString()
        fields["oem"] = manifest.identity.oem
        fields["hook_count"] = manifest.hooks.size.toString()
        for (entry in manifest.hooks) {
            fields["hook.${entry.hookId}"] = "${entry.state.wire};failures=${entry.failures}"
            // One line per target: `<installed|unresolved>;<target>;<reason>`. The target name and the
            // reason are class and method names and fixed texts, never identifiers or messages.
            entry.targets.forEachIndexed { index, target ->
                fields["hook.${entry.hookId}.t$index"] =
                    "${target.state.wire};${target.target.replace(';', ',')};${target.reason}"
            }
        }
        return NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = elapsedNanos,
            sim = -1,
            source = Source.SOURCE_FW,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = BACKEND,
            ts_wall_ms = wallMillis,
            generic_event = GenericEvent(type = TYPE, fields = fields),
        )
    }
}

/**
 * Sends the manifest of this process. Each [reportNow] drains the hook reports, updates the model
 * and sends the full manifest when one of these is true:
 * - It differs from the last one that the channel accepted, or none was accepted yet.
 * - The channel opened a new app session since the last accepted send ([connections] changed).
 *   An app that starts again gets the current manifest at once.
 * - The channel dropped events and has room again ([markResend]). The manifest may be among them.
 *
 * It runs on events only: a new hook report, a kill switch change and a new app session. Nothing
 * calls it on a timer. A send that the channel refuses stays due, and the next event sends it.
 *
 * The app's 60 s "LSPosed module not loaded" timer also accepts register() from the phone
 * process as proof that the module loaded: register() carries the installed plug-in ids, and it
 * comes before any manifest event.
 *
 * [drain] removes the reports it returns. This reporter is the only reader of the report buffer:
 * the reports are also in the Xposed log, and their content travels to the app in the manifest.
 *
 * [reportNow] never throws. It runs on one thread only.
 */
class HookManifestReporter(
    private val drain: () -> List<HookReport>,
    private val isKilled: (String) -> Boolean,
    private val identity: () -> ProcessIdentity,
    private val send: (NormalizedEvent) -> Boolean,
    private val elapsedNanos: () -> Long,
    private val wallMillis: () -> Long,
    private val connections: () -> Long = { 0L },
) {
    private val model = HookManifestModel()
    private var lastAccepted: HookManifest? = null
    private var lastSeq = Long.MIN_VALUE
    private var lastConnections = 0L

    /** Set from any thread: the channel lost events, so the next [reportNow] sends the manifest again. */
    @Volatile
    private var resend = false

    /** The channel dropped events and has room again. The next [reportNow] sends the manifest once more. */
    fun markResend() {
        resend = true
    }

    /** Drains, updates and sends when needed. Returns true when a manifest was sent now. */
    fun reportNow(): Boolean {
        try {
            if (resend) {
                resend = false
                lastAccepted = null
            }
            val reports = try {
                drain()
            } catch (_: Throwable) {
                emptyList()
            }
            for (report in reports) model.apply(report)
            val manifest = model.snapshot(identity(), isKilled)
            val sessions = try {
                connections()
            } catch (_: Throwable) {
                lastConnections
            }
            val now = elapsedNanos()
            if (manifest == lastAccepted && sessions == lastConnections) return false
            // The seq never goes backwards, even when the clock reads the same value twice.
            val seq = if (lastSeq == Long.MIN_VALUE || now > lastSeq) now else lastSeq + 1
            val event = HookManifestEvents.toEvent(manifest, now, wallMillis(), seq)
            val accepted = try {
                send(event)
            } catch (_: Throwable) {
                false
            }
            if (accepted) {
                lastAccepted = manifest
                lastSeq = seq
                lastConnections = sessions
            }
            return accepted
        } catch (_: Throwable) {
            return false
        }
    }
}
