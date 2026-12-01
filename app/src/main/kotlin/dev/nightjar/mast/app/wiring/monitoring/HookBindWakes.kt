package dev.nightjar.mast.app.wiring.monitoring

import dev.nightjar.mast.hook.host.HookProcessInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * One value each time a hooked process links to the app (a session that was not linked before).
 *
 * A hooked process binds to the app: the bind starts the app process when it is gone, and a bind by
 * a system process lifts the app out of the background. A monitoring service start that Android
 * refused can work then, so the monitoring controller takes each such bind as a wake event. A
 * process that leaves, or the first list (the links that were there before the controller
 * started), gives no value; the app start already tries once.
 *
 * The set of known sessions holds only the sessions that are linked now, so it stays bounded.
 */
fun hookBinds(processes: Flow<List<HookProcessInfo>>): Flow<Unit> = flow {
    var known: Set<Long>? = null
    processes.collect { list ->
        val now = list.mapTo(HashSet()) { it.sessionId }
        val before = known
        known = now
        if (before != null && now.any { it !in before }) emit(Unit)
    }
}
