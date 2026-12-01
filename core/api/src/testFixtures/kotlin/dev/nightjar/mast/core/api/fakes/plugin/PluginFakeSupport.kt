package dev.nightjar.mast.core.api.fakes.plugin

import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta

/**
 * One recorded call on a core plug-in fake.
 *
 * @property method The name of the called interface method, for example `apply`.
 * @property args The arguments in declaration order. Byte arrays are copies taken at call time, so
 *   compare them with [ByteArray.contentEquals].
 */
public data class PluginCall(public val method: String, public val args: List<Any?>)

/**
 * The ordered log of every call on one core plug-in fake. It is safe to use from more than one
 * coroutine.
 */
public class PluginCallLog {
    private val lock = Any()
    private val entries = mutableListOf<PluginCall>()

    /** All calls in call order. The list is a snapshot. */
    public val calls: List<PluginCall>
        get() = synchronized(lock) { entries.toList() }

    /** The calls of [method] in call order. */
    public fun callsTo(method: String): List<PluginCall> = calls.filter { it.method == method }

    /** The names of the called methods in call order. */
    public fun methods(): List<String> = calls.map { it.method }

    /** Removes all recorded calls. */
    public fun clear() {
        synchronized(lock) { entries.clear() }
    }

    internal fun record(method: String, vararg args: Any?) {
        val copies = args.map { if (it is ByteArray) it.copyOf() else it }
        synchronized(lock) { entries.add(PluginCall(method, copies)) }
    }
}

/**
 * Registration data for a core plug-in fake that supports the current core API level only.
 *
 * @throws IllegalArgumentException when [id] is blank.
 */
public fun pluginFakeMeta(
    id: String,
    requires: Set<CapabilityId> = emptySet(),
    provides: Set<CapabilityId> = emptySet(),
): PluginMeta {
    require(id.isNotBlank()) { "A plug-in needs an ID." }
    return PluginMeta(
        id = id,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = requires.toSet(),
        provides = provides.toSet(),
    )
}

/** [this] plus one, clamped at [Long.MAX_VALUE] instead of an overflow. */
internal fun Long.saturatingInc(): Long = if (this == Long.MAX_VALUE) this else this + 1
