package dev.nightjar.mast.store.lock

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppLockManagerTest {
    private val clock = FakeLockClock(1_000L)
    private val authenticator = FakeAuthenticator()

    private fun TestScope.manager(
        enabled: Boolean = true,
        delay: RelockDelay = RelockDelay.ONE_MINUTE,
    ) = AppLockManager(
        settings = InMemoryAppLockSettings(enabled, delay),
        authenticator = authenticator,
        clock = clock,
        ioDispatcher = StandardTestDispatcher(testScheduler),
        scope = backgroundScope,
    ).also {
        // The manager reads the stored setting in a coroutine. Let it read the first value.
        runCurrent()
    }

    @Test
    fun lockOffStartsOffAndNeverPrompts() = runTest {
        val m = manager(enabled = false)
        assertThat(m.state.value).isEqualTo(LockState.Off)
        assertThat(m.requireFreshAuth(SensitiveOperation.WIPE)).isTrue()
        assertThat(authenticator.requests).isEmpty()
    }

    @Test
    fun lockOnStartsLockedAndStaysHiddenUntilAuthSucceeds() = runTest {
        val m = manager()
        assertThat(m.state.value).isEqualTo(LockState.Locked)
        authenticator.result = AuthResult.Failed
        assertThat(m.unlock()).isFalse()
        assertThat(m.state.value).isEqualTo(LockState.Locked)
        authenticator.result = AuthResult.Cancelled
        assertThat(m.unlock()).isFalse()
        assertThat(m.state.value).isEqualTo(LockState.Locked)
        authenticator.result = AuthResult.Unavailable
        assertThat(m.unlock()).isFalse()
        assertThat(m.state.value).isEqualTo(LockState.Locked)
        authenticator.result = AuthResult.Success
        assertThat(m.unlock()).isTrue()
        assertThat(m.state.value).isEqualTo(LockState.Unlocked)
        assertThat(authenticator.requests.last()).isEqualTo(AuthPurpose.Unlock)
    }

    @Test
    fun returnBeforeOneMinuteKeepsAppOpen() = runTest {
        val m = manager()
        m.unlock()
        m.onBackground()
        clock.advance(59_999L)
        m.onForeground()
        assertThat(m.state.value).isEqualTo(LockState.Unlocked)
    }

    @Test
    fun returnAfterOneMinuteLocksApp() = runTest {
        val m = manager()
        m.unlock()
        m.onBackground()
        clock.advance(60_000L)
        m.onForeground()
        assertThat(m.state.value).isEqualTo(LockState.Locked)
    }

    @Test
    fun immediateDelayLocksOnEveryReturn() = runTest {
        val m = manager(delay = RelockDelay.IMMEDIATELY)
        m.unlock()
        m.onBackground()
        m.onForeground()
        assertThat(m.state.value).isEqualTo(LockState.Locked)
    }

    @Test
    fun fiveMinuteDelayWaitsFiveMinutes() = runTest {
        val m = manager(delay = RelockDelay.FIVE_MINUTES)
        m.unlock()
        m.onBackground()
        clock.advance(299_999L)
        m.onForeground()
        assertThat(m.state.value).isEqualTo(LockState.Unlocked)
        m.onBackground()
        clock.advance(300_000L)
        m.onForeground()
        assertThat(m.state.value).isEqualTo(LockState.Locked)
    }

    @Test
    fun relockDelayDefaultIsOneMinute() {
        assertThat(RelockDelay.DEFAULT).isEqualTo(RelockDelay.ONE_MINUTE)
        assertThat(InMemoryAppLockSettings().relockDelay.value).isEqualTo(RelockDelay.ONE_MINUTE)
    }

    @Test
    fun stateEmitsLockedThenUnlockedThenLocked() = runTest {
        val m = manager()
        m.state.test {
            assertThat(awaitItem()).isEqualTo(LockState.Locked)
            m.unlock()
            assertThat(awaitItem()).isEqualTo(LockState.Unlocked)
            m.onBackground()
            clock.advance(61_000L)
            m.onForeground()
            assertThat(awaitItem()).isEqualTo(LockState.Locked)
        }
    }

    @Test
    fun secureWindowIsRequiredOnlyWhileLockIsOn() = runTest {
        val m = manager(enabled = false)
        assertThat(m.secureWindowRequired.value).isFalse()
        m.enable()
        assertThat(m.secureWindowRequired.value).isTrue()
        assertThat(m.state.value).isEqualTo(LockState.Unlocked)
        assertThat(manager().secureWindowRequired.value).isTrue()
    }

    @Test
    fun everySensitiveOperationNeedsAuthWhenNoRecentAuth() = runTest {
        for (op in SensitiveOperation.values()) {
            val m = manager()
            authenticator.requests.clear()
            assertThat(m.requireFreshAuth(op)).isTrue()
            assertThat(authenticator.requests).containsExactly(AuthPurpose.Operation(op))
        }
    }

    @Test
    fun authWithinThirtySecondsIsReused() = runTest {
        val m = manager()
        m.unlock()
        authenticator.requests.clear()
        clock.advance(30_000L)
        assertThat(m.requireFreshAuth(SensitiveOperation.WIPE)).isTrue()
        assertThat(authenticator.requests).isEmpty()
    }

    @Test
    fun authOlderThanThirtySecondsPromptsAgain() = runTest {
        val m = manager()
        m.unlock()
        authenticator.requests.clear()
        clock.advance(30_001L)
        assertThat(m.requireFreshAuth(SensitiveOperation.UNREDACTED_EXPORT)).isTrue()
        assertThat(authenticator.requests).hasSize(1)
    }

    @Test
    fun failedAuthRefusesOperation() = runTest {
        val m = manager()
        authenticator.result = AuthResult.Failed
        assertThat(m.requireFreshAuth(SensitiveOperation.WIPE)).isFalse()
    }

    @Test
    fun lockingForgetsFreshAuth() = runTest {
        val m = manager(delay = RelockDelay.IMMEDIATELY)
        m.unlock()
        m.onBackground()
        m.onForeground()
        authenticator.requests.clear()
        assertThat(m.requireFreshAuth(SensitiveOperation.WIPE)).isTrue()
        assertThat(authenticator.requests).hasSize(1)
    }

    @Test
    fun turningLockOffNeedsFreshAuth() = runTest {
        val m = manager()
        authenticator.result = AuthResult.Cancelled
        assertThat(m.disable()).isFalse()
        assertThat(m.state.value).isEqualTo(LockState.Locked)
        authenticator.result = AuthResult.Success
        assertThat(m.disable()).isTrue()
        assertThat(m.state.value).isEqualTo(LockState.Off)
        assertThat(m.secureWindowRequired.value).isFalse()
        assertThat(authenticator.requests.last())
            .isEqualTo(AuthPurpose.Operation(SensitiveOperation.DISABLE_APP_LOCK))
    }

    @Test
    fun backgroundAndForegroundNeverPromptSoBackgroundWorkIsNeverBlocked() = runTest {
        val m = manager()
        m.onBackground()
        clock.advance(10 * 60_000L)
        m.onForeground()
        assertThat(m.state.value).isEqualTo(LockState.Locked)
        assertThat(authenticator.requests).isEmpty()
    }

    @Test
    fun relockDelayChangeIsStored() = runTest {
        val settings = InMemoryAppLockSettings(enabled = true)
        val m = AppLockManager(settings, authenticator, clock, StandardTestDispatcher(testScheduler), backgroundScope)
        m.setRelockDelay(RelockDelay.FIVE_MINUTES)
        assertThat(settings.relockDelay.value).isEqualTo(RelockDelay.FIVE_MINUTES)
        assertThat(m.relockDelay.value).isEqualTo(RelockDelay.FIVE_MINUTES)
    }

    @Test
    fun staysLockedUntilFirstSettingsValueArrives() = runTest {
        val settings = LateSettings()
        val m = AppLockManager(settings, authenticator, clock, StandardTestDispatcher(testScheduler), backgroundScope)
        assertThat(m.state.value).isEqualTo(LockState.Locked)
        assertThat(m.secureWindowRequired.value).isTrue()
        settings.emit(true)
        runCurrent()
        assertThat(m.state.value).isEqualTo(LockState.Locked)
        assertThat(m.secureWindowRequired.value).isTrue()
    }

    @Test
    fun lateValueOffOpensAppWithoutPrompt() = runTest {
        val settings = LateSettings()
        val m = AppLockManager(settings, authenticator, clock, StandardTestDispatcher(testScheduler), backgroundScope)
        assertThat(m.state.value).isEqualTo(LockState.Locked)
        settings.emit(false)
        runCurrent()
        assertThat(m.state.value).isEqualTo(LockState.Off)
        assertThat(m.secureWindowRequired.value).isFalse()
        assertThat(m.unlock()).isTrue()
        assertThat(authenticator.requests).isEmpty()
    }

    @Test
    fun laterSettingChangesAreFollowed() = runTest {
        val settings = LateSettings()
        val m = AppLockManager(settings, authenticator, clock, StandardTestDispatcher(testScheduler), backgroundScope)
        settings.emit(false)
        runCurrent()
        settings.emit(true)
        runCurrent()
        assertThat(m.state.value).isEqualTo(LockState.Unlocked)
        settings.emit(false)
        runCurrent()
        assertThat(m.state.value).isEqualTo(LockState.Off)
    }

    /** Settings whose enabled flag has no value until the test emits one. */
    private class LateSettings : AppLockSettings {
        private val flow = MutableSharedFlow<Boolean>(replay = 1)
        override val enabled: Flow<Boolean> = flow
        override val relockDelay: StateFlow<RelockDelay> = MutableStateFlow(RelockDelay.DEFAULT)

        suspend fun emit(value: Boolean) = flow.emit(value)

        override suspend fun setEnabled(enabled: Boolean) = flow.emit(enabled)

        override suspend fun setRelockDelay(delay: RelockDelay) = Unit
    }
}
