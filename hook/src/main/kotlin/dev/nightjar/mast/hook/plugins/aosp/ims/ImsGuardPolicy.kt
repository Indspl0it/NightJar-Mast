package dev.nightjar.mast.hook.plugins.aosp.ims

import nightjar.contract.v1.PolicySnapshot

/** An IMS user setting that the guard can hold. [wire] is its name in the policy parameters. */
enum class ImsSetting(val wire: String) {
    /** Wi-Fi calling: the `wfc_ims_enabled` value of a subscription. */
    WIFI_CALLING("wfc"),

    /** VoLTE (advanced calling): the `volte_vt_enabled` value of a subscription. */
    VOLTE("volte"),
    ;

    companion object {
        /** The setting with the wire name [wire], or null. */
        fun ofWire(wire: String): ImsSetting? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * What the app holds now, from its policy snapshot. Immutable: the plug-in swaps the whole value.
 *
 * @property held The value that NightJar holds for each setting and SIM slot.
 * @property writerUids The binder caller uids of NightJar's own writers (the root helper and the
 *   app). A write that comes in from them always passes.
 */
data class ImsHolds(
    val held: Map<Pair<ImsSetting, Int>, Boolean> = emptyMap(),
    val writerUids: Set<Int> = emptySet(),
) {
    /** The held value of [setting] on [slot], or null when NightJar holds none. */
    fun heldOf(setting: ImsSetting, slot: Int): Boolean? = held[setting to slot]
}

/**
 * The IMS setting holds that the app's policy snapshot asks for, in the entry of
 * [ImsSettingGuardPlugin.ID].
 *
 * Parameters:
 * - `hold.<setting>.<slot>.<owner>` = `1` or `0`: the owner (one NightJar feature on one SIM)
 *   holds the setting on that SIM slot at on or off. When two owners disagree, the owner that sorts
 *   first wins, so the result does not depend on the order of the parameters.
 * - `writer_uids` = comma-separated uids of NightJar's own writers.
 *
 * A malformed parameter is ignored. A snapshot without the entry holds nothing.
 */
object ImsGuardPolicy {
    /** The prefix of a hold parameter. */
    const val HOLD_PREFIX: String = "hold."

    /** The parameter with NightJar's writer uids. */
    const val WRITER_UIDS: String = "writer_uids"

    /** The value of a held "on". */
    const val ON: String = "1"

    /** The value of a held "off". */
    const val OFF: String = "0"

    /** The highest SIM slot that a hold may name. */
    private const val MAX_SLOT = 7

    /** The holds now. */
    @Volatile
    var current: ImsHolds = ImsHolds()
        private set

    /** The holds that [snapshot] asks for. */
    fun holdsOf(snapshot: PolicySnapshot): ImsHolds {
        val entry = snapshot.hooks.firstOrNull { it.hook_id == ImsSettingGuardPlugin.ID } ?: return ImsHolds()
        val byOwner = sortedMapOf<String, MutableMap<Pair<ImsSetting, Int>, Boolean>>()
        var writers: Set<Int> = emptySet()
        for (param in entry.params) {
            if (param.key == WRITER_UIDS) {
                writers = param.value_.split(',').mapNotNullTo(HashSet()) { it.trim().toIntOrNull()?.takeIf { uid -> uid >= 0 } }
                continue
            }
            if (!param.key.startsWith(HOLD_PREFIX)) continue
            val parts = param.key.removePrefix(HOLD_PREFIX).split('.', limit = 3)
            if (parts.size != 3) continue
            val setting = ImsSetting.ofWire(parts[0]) ?: continue
            val slot = parts[1].toIntOrNull()?.takeIf { it in 0..MAX_SLOT } ?: continue
            val owner = parts[2].takeIf { it.isNotEmpty() } ?: continue
            val value = when (param.value_) {
                ON -> true
                OFF -> false
                else -> continue
            }
            byOwner.getOrPut(owner) { HashMap() }[setting to slot] = value
        }
        val held = HashMap<Pair<ImsSetting, Int>, Boolean>()
        for (values in byOwner.values) {
            for ((key, value) in values) held.putIfAbsent(key, value)
        }
        return ImsHolds(held, writers)
    }

    /** Sets [current] from [snapshot]. Returns true when the holds changed. */
    fun apply(snapshot: PolicySnapshot): Boolean {
        val next = holdsOf(snapshot)
        if (next == current) return false
        current = next
        return true
    }

    /**
     * One log text for [holds]: each held setting as `<setting>.<slot>=<0|1>`, sorted, and the writer
     * uids. Setting codes and uids only, never an identifier. `none` when nothing is held.
     */
    fun describe(holds: ImsHolds): String {
        val settings = holds.held.entries
            .map { (key, value) -> "${key.first.wire}.${key.second}=${if (value) ON else OFF}" }
            .sorted()
        val text = if (settings.isEmpty()) "none" else settings.joinToString(" ")
        return "$text writers=${holds.writerUids.sorted().joinToString(",")}"
    }
}
