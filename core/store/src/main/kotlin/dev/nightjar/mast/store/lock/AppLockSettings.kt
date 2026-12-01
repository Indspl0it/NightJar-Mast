package dev.nightjar.mast.store.lock

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Where the app lock choices live. A preferences-backed implementation replaces the in-memory one. */
interface AppLockSettings {
    /** Emits nothing until the stored value is read. The manager stays locked until then. */
    val enabled: Flow<Boolean>
    val relockDelay: StateFlow<RelockDelay>

    suspend fun setEnabled(enabled: Boolean)

    suspend fun setRelockDelay(delay: RelockDelay)
}

/**
 * In-memory settings for tests and debug builds only. The value is lost when the process dies.
 * A release build must bind an implementation that persists the choice.
 */
class InMemoryAppLockSettings(
    enabled: Boolean = false,
    relockDelay: RelockDelay = RelockDelay.DEFAULT,
) : AppLockSettings {
    private val enabledState = MutableStateFlow(enabled)
    private val delayState = MutableStateFlow(relockDelay)

    override val enabled: Flow<Boolean> = enabledState.asStateFlow()
    override val relockDelay: StateFlow<RelockDelay> = delayState.asStateFlow()

    override suspend fun setEnabled(enabled: Boolean) {
        enabledState.value = enabled
    }

    override suspend fun setRelockDelay(delay: RelockDelay) {
        delayState.value = delay
    }
}
