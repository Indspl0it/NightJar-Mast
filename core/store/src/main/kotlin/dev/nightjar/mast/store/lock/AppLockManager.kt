package dev.nightjar.mast.store.lock

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Lock state machine for the optional app lock.
 *
 * It only decides what the screens show and which actions need a fresh authentication.
 * It never touches the database key, so recording, detection and notifications keep running
 * while the app is locked. The shell calls [onForeground] and [onBackground] from its lifecycle.
 *
 * The state starts as [LockState.Locked] and stays so until the first real value of
 * [AppLockSettings.enabled] arrives, so a cold start never shows content by mistake.
 * The manager then follows every later value. [scope] runs that collection.
 */
class AppLockManager(
    private val settings: AppLockSettings,
    private val authenticator: Authenticator,
    private val clock: LockClock,
    private val ioDispatcher: CoroutineDispatcher,
    scope: CoroutineScope,
) {
    private val stateFlow = MutableStateFlow<LockState>(LockState.Locked)
    private val secureState = MutableStateFlow(stateFlow.value != LockState.Off)
    private val authMutex = Mutex()
    private val guard = Any()

    private var backgroundedAtMillis: Long? = null
    private var lastAuthAtMillis: Long? = null

    init {
        scope.launch { settings.enabled.collect { applyEnabled(it) } }
    }

    /** What the screens show. */
    val state: StateFlow<LockState> = stateFlow.asStateFlow()

    /** True when the shell must set the secure window flag on every app window. */
    val secureWindowRequired: StateFlow<Boolean> = secureState.asStateFlow()

    val relockDelay: StateFlow<RelockDelay> get() = settings.relockDelay

    /** Call when the app comes to the foreground. Locks the app when the relock delay has passed. */
    fun onForeground() {
        synchronized(guard) {
            val hiddenAt = backgroundedAtMillis
            backgroundedAtMillis = null
            if (stateFlow.value != LockState.Unlocked || hiddenAt == null) return
            val away = clock.elapsedMillis() - hiddenAt
            if (away >= settings.relockDelay.value.millis) lockLocked()
        }
    }

    /** Call when the last app window leaves the foreground. */
    fun onBackground() {
        synchronized(guard) { backgroundedAtMillis = clock.elapsedMillis() }
    }

    /** Asks the user to authenticate and opens the app on success. Returns true when it is unlocked. */
    suspend fun unlock(): Boolean {
        if (stateFlow.value == LockState.Off) return true
        val ok = authenticate(AuthPurpose.Unlock)
        if (!ok) return false
        synchronized(guard) {
            if (stateFlow.value == LockState.Locked) setState(LockState.Unlocked)
        }
        return true
    }

    /**
     * Returns true when [operation] may run. With the lock off it always may.
     * With the lock on, an authentication no older than [FRESH_AUTH_WINDOW_MILLIS] is enough.
     * Otherwise the user must authenticate now.
     */
    suspend fun requireFreshAuth(operation: SensitiveOperation): Boolean {
        if (stateFlow.value == LockState.Off) return true
        if (hasFreshAuth()) return true
        return authenticate(AuthPurpose.Operation(operation))
    }

    /** Turns the lock on. The app stays open for this session. */
    suspend fun enable() {
        withContext(ioDispatcher) { settings.setEnabled(true) }
        synchronized(guard) {
            if (stateFlow.value == LockState.Off) {
                setState(LockState.Unlocked)
                backgroundedAtMillis = null
                lastAuthAtMillis = null
            }
        }
    }

    /** Turns the lock off after a fresh authentication. Returns true when the lock is now off. */
    suspend fun disable(): Boolean {
        if (!requireFreshAuth(SensitiveOperation.DISABLE_APP_LOCK)) return false
        withContext(ioDispatcher) { settings.setEnabled(false) }
        synchronized(guard) {
            setState(LockState.Off)
            backgroundedAtMillis = null
            lastAuthAtMillis = null
        }
        return true
    }

    suspend fun setRelockDelay(delay: RelockDelay) {
        withContext(ioDispatcher) { settings.setRelockDelay(delay) }
    }

    private suspend fun authenticate(purpose: AuthPurpose): Boolean = authMutex.withLock {
        // Another caller may have authenticated while this one waited.
        if (purpose is AuthPurpose.Operation && hasFreshAuth()) return true
        val result = authenticator.authenticate(purpose)
        if (result != AuthResult.Success) return false
        synchronized(guard) { lastAuthAtMillis = clock.elapsedMillis() }
        true
    }

    private fun hasFreshAuth(): Boolean = synchronized(guard) {
        val at = lastAuthAtMillis ?: return false
        val age = clock.elapsedMillis() - at
        age in 0..FRESH_AUTH_WINDOW_MILLIS
    }

    private fun lockLocked() {
        setState(LockState.Locked)
        lastAuthAtMillis = null
    }

    private fun setState(next: LockState) {
        stateFlow.value = next
        secureState.value = next != LockState.Off
    }

    /** Follows the stored setting. Off opens the app. On keeps a locked app locked. */
    private fun applyEnabled(enabled: Boolean) {
        synchronized(guard) {
            if (!enabled) {
                setState(LockState.Off)
                backgroundedAtMillis = null
                lastAuthAtMillis = null
            } else if (stateFlow.value == LockState.Off) {
                setState(LockState.Unlocked)
            }
        }
    }

    companion object {
        const val FRESH_AUTH_WINDOW_MILLIS: Long = 30_000L
    }
}
