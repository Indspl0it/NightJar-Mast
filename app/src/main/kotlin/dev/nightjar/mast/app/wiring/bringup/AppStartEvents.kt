package dev.nightjar.mast.app.wiring.bringup

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn

/**
 * One value each time the app comes to the foreground (the process lifecycle `ON_START`). The
 * first value comes at once when the app is already in the foreground. No timer: the values come
 * from the lifecycle only. The observer is added and removed on the main thread.
 */
internal fun appStarts(): Flow<Unit> = callbackFlow {
    val lifecycle = ProcessLifecycleOwner.get().lifecycle
    val observer = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            trySend(Unit)
        }
    }
    lifecycle.addObserver(observer)
    awaitClose { lifecycle.removeObserver(observer) }
}.conflate().flowOn(Dispatchers.Main.immediate)

/**
 * One value each time the app leaves the foreground (the process lifecycle `ON_STOP`). No timer:
 * the values come from the lifecycle only. The observer is added and removed on the main thread.
 */
internal fun appStops(): Flow<Unit> = callbackFlow {
    val lifecycle = ProcessLifecycleOwner.get().lifecycle
    val observer = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) {
            trySend(Unit)
        }
    }
    lifecycle.addObserver(observer)
    awaitClose { lifecycle.removeObserver(observer) }
}.conflate().flowOn(Dispatchers.Main.immediate)
