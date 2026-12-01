package dev.nightjar.mast.app.wiring.bridge

import android.content.SharedPreferences
import nightjar.contract.v1.MaskSet
import java.util.concurrent.atomic.AtomicReference

/**
 * Keeps the mask set that the user applied in the Research log mask editor, so it stays after a
 * restart of the app or the bridge.
 */
interface AppliedMaskSetStore {
    /**
     * The stored set, or null when none is stored or the stored value is not a named set. The first
     * read can wait for the disk, so call it on an I/O thread.
     */
    fun read(): MaskSet?

    /** Stores [set], or removes the stored set when [set] is null. Returns at once; the disk write is asynchronous. */
    fun write(set: MaskSet?)
}

/** [AppliedMaskSetStore] over a [SharedPreferences] file. [prefs] loads the file on first use, not on creation. */
class SharedPreferencesAppliedMaskSetStore(prefs: () -> SharedPreferences) : AppliedMaskSetStore {
    private val file by lazy(prefs)

    override fun read(): MaskSet? {
        val name = file.getString(KEY, null) ?: return null
        val set = try {
            MaskSet.valueOf(name)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return set.takeIf { it in STORABLE_SETS }
    }

    override fun write(set: MaskSet?) {
        require(set == null || set in STORABLE_SETS) { "Only a named mask set can be stored." }
        file.edit().apply { if (set == null) remove(KEY) else putString(KEY, set.name) }.apply()
    }

    companion object {
        const val FILE = "nightjar_bridge_mask_set"
        private const val KEY = "applied_mask_set"
    }
}

/** The sets that the bridge applies by name. A custom mask is never stored. */
private val STORABLE_SETS = setOf(MaskSet.MASK_SET_MINIMAL, MaskSet.MASK_SET_STANDARD, MaskSet.MASK_SET_RESEARCH)

/**
 * The production [BridgeMaskSetSource]. It gives the mask set that the user applied in the Research
 * editor, and [BridgeMaskSelection.DEFAULT] when none is applied. The next bridge session then starts
 * with that set, also after a restart.
 *
 * The value is kept in memory. The store is read once, on the first [current] call (an I/O thread
 * in the session values source), and written without a lock: [apply] and [clear] set the memory
 * value first, so a read that runs at the same time never overwrites a newer set.
 */
class AppliedMaskSets(private val store: AppliedMaskSetStore) : BridgeMaskSetSource {
    private val cached = AtomicReference<BridgeMaskSelection?>(null)

    override fun current(): BridgeMaskSelection {
        cached.get()?.let { return it }
        val loaded = try {
            store.read()?.let { BridgeMaskSelection(it) }
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            null
        } ?: BridgeMaskSelection.DEFAULT
        // A set that [apply] stored while the read ran wins.
        cached.compareAndSet(null, loaded)
        return cached.get() ?: loaded
    }

    /** The user applied [set]. The next bridge session starts with it. */
    fun apply(set: MaskSet) {
        require(set in STORABLE_SETS) { "Only a named mask set can be applied." }
        cached.set(BridgeMaskSelection(set))
        store.write(set)
    }

    /** The user put the original mask back. The next bridge session starts with the default set. */
    fun clear() {
        cached.set(BridgeMaskSelection.DEFAULT)
        store.write(null)
    }
}
