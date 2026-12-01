package dev.nightjar.mast.enforcement.snapshot

import kotlin.coroutines.CoroutineContext

/**
 * Marks a coroutine that puts a stock value back. A put-back starts no snapshot, so it needs no
 * snapshot report. A change that moves a setting away from stock is the other kind: it starts the
 * snapshot of its scope and records its old value first. No change waits for either.
 *
 * The runtime and the journal reverter run every revert with this element, so a mechanism below
 * them (the root binder invoker, for one) can tell the two kinds apart without a new parameter.
 */
object PutBack : CoroutineContext.Element, CoroutineContext.Key<PutBack> {
    override val key: CoroutineContext.Key<*> get() = this
}
