package dev.nightjar.mast.hook.payload.ipc

import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import java.util.concurrent.ConcurrentHashMap

/** What happened to one event that a hook gave to the channel. */
internal enum class SendResult {
    /** The event waits in the buffer for the app. */
    QUEUED,

    /** The event waits in the buffer. The buffer was full, so the oldest event was dropped. */
    QUEUED_DROPPED_OLDEST,

    /** The event source is not one that hooks produce. The event was not queued. */
    REJECTED_SOURCE,

    /** The event backend is not one that hooks produce. The event was not queued. */
    REJECTED_BACKEND,

    /** The encoded event is larger than the channel limit. The event was not queued. */
    REJECTED_TOO_LARGE,

    /** Encoding failed. The event was not queued. */
    FAILED,
}

/** Which events the hook channel accepts. */
internal object HookEventRules {
    /**
     * Sources that hooks produce: vendor key-log counters, framework state and non-framework
     * location.
     */
    val allowedSources: Set<Source> = setOf(
        Source.SOURCE_OKL,
        Source.SOURCE_FW,
        Source.SOURCE_NFW,
    )

    /** The generic hook backend, which every phone accepts. */
    const val HOOK_BACKEND: String = "hook"

    private val oemBackends: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Lets events of the OEM backend [name] pass. An OEM plug-in calls this when it installs, so the
     * shared rules hold no OEM name. A blank name is ignored.
     */
    fun allowBackend(name: String) {
        if (name.isNotBlank()) oemBackends += name
    }

    /** Backends that hooks produce: the generic hook backend and each backend that a plug-in allowed. */
    val allowedBackends: Set<String> get() = oemBackends + HOOK_BACKEND

    /** Why the channel refuses [event], or null when it accepts it. Checks only, no encoding. */
    fun refusal(event: NormalizedEvent): SendResult? = when {
        event.source !in allowedSources -> SendResult.REJECTED_SOURCE
        event.backend !in allowedBackends -> SendResult.REJECTED_BACKEND
        else -> null
    }
}
