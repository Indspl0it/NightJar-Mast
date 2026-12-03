package dev.nightjar.mast.app.wiring.readmodels

import dev.nightjar.mast.app.wiring.readers.wakeUps
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.store.radio.TableChanges
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

private const val LOG_TAG = "StoreHistoryReaders"

/** One read result, so a null result is told apart from a failed read. */
private class Box<T>(val value: T)

/**
 * Runs [read] when the flow is collected and again after each change of one of [tables] (the Room
 * invalidation tracker tells the app) and after each value of [alsoOn] (for a read that also
 * depends on the clock: an app event), and emits each new result, null included. A read that
 * throws emits nothing that round (one warning line, no identifiers), so a failure never reads as
 * "nothing there"; the next change reads again. No timer runs.
 *
 * The first read is the exception when [onFirstFailure] is given: if it throws, the flow emits the
 * value that [onFirstFailure] makes from the failure, so the collector has something to show (a
 * screen that waits for every source would else wait for ever). The model of that value must say
 * "not read", never "nothing there". The next change reads again, and a later success replaces it.
 * A later failure keeps the last result, as without [onFirstFailure].
 *
 * A read that has started always completes: changes that arrive meanwhile merge into one more read
 * that runs after it (conflate, not cancel-and-restart), so a busy table cannot starve the reader.
 * The reads run on [context] (an injected dispatcher), never on the collector's thread.
 */
internal fun <T> TableChanges.readsOnChange(
    tables: Set<String>,
    alsoOn: Flow<Unit> = emptyFlow(),
    context: CoroutineContext = EmptyCoroutineContext,
    onFirstFailure: ((Exception) -> T)? = null,
    read: suspend () -> T,
): Flow<T> = flow {
    // One flag for each collection: the first read of this collector.
    var first = true
    emitAll(
        wakeUps(observe(tables), alsoOn)
            .map {
                val isFirst = first
                first = false
                try {
                    Box(read())
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    NjLog.w(LOG_TAG, "A history read failed (${e.javaClass.simpleName}); the last result stays.")
                    if (isFirst && onFirstFailure != null) Box(onFirstFailure(e)) else null
                }
            }
            .filterNotNull()
            .map { it.value }
            .distinctUntilChanged()
            .flowOn(context),
    )
}
