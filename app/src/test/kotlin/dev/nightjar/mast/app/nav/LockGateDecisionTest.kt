package dev.nightjar.mast.app.nav

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import dev.nightjar.mast.store.lock.AuthResult
import dev.nightjar.mast.store.lock.LockState
import org.junit.Test
import kotlin.test.assertEquals

class LockGateDecisionTest {

    @Test
    fun lockedColdStartComposesNoContent() {
        assertEquals(
            LockGateDecision(composeContent = false, covered = true),
            lockGateDecision(LockState.Locked, openedBefore = false),
        )
    }

    @Test
    fun relockCoversButKeepsTheContent() {
        assertEquals(
            LockGateDecision(composeContent = true, covered = true),
            lockGateDecision(LockState.Locked, openedBefore = true),
        )
    }

    @Test
    fun theOpenedBeforeFlagIsSavedWithTheInstanceState() {
        val saver = GateMemory.Saver
        val scope = androidx.compose.runtime.saveable.SaverScope { true }
        for (flag in listOf(false, true)) {
            val saved = with(saver) { scope.save(GateMemory().apply { openedBefore = flag }) }
            assertEquals(flag, saved)
            assertEquals(flag, saver.restore(flag)?.openedBefore)
        }
    }

    @Test
    fun offAndUnlockedShowTheContent() {
        for (opened in listOf(false, true)) {
            assertEquals(LockGateDecision(true, false), lockGateDecision(LockState.Off, opened))
            assertEquals(LockGateDecision(true, false), lockGateDecision(LockState.Unlocked, opened))
        }
    }

    @Test
    fun cancelCodesMapToCancelled() {
        listOf(
            BiometricPrompt.ERROR_USER_CANCELED,
            BiometricPrompt.ERROR_NEGATIVE_BUTTON,
            BiometricPrompt.ERROR_CANCELED,
        ).forEach { assertEquals(AuthResult.Cancelled, authResultForPromptError(it), "code $it") }
    }

    @Test
    fun missingHardwareOrCredentialMapsToUnavailable() {
        listOf(
            BiometricPrompt.ERROR_HW_NOT_PRESENT,
            BiometricPrompt.ERROR_HW_UNAVAILABLE,
            BiometricPrompt.ERROR_NO_BIOMETRICS,
            BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL,
            BiometricPrompt.ERROR_SECURITY_UPDATE_REQUIRED,
        ).forEach { assertEquals(AuthResult.Unavailable, authResultForPromptError(it), "code $it") }
    }

    @Test
    fun lockoutTimeoutAndUnknownCodesNeverUnlock() {
        listOf(
            BiometricPrompt.ERROR_LOCKOUT,
            BiometricPrompt.ERROR_LOCKOUT_PERMANENT,
            BiometricPrompt.ERROR_TIMEOUT,
            BiometricPrompt.ERROR_UNABLE_TO_PROCESS,
            BiometricPrompt.ERROR_NO_SPACE,
            BiometricPrompt.ERROR_VENDOR,
            -1,
            0,
            Int.MAX_VALUE,
        ).forEach { assertEquals(AuthResult.Failed, authResultForPromptError(it), "code $it") }
    }

    @Test
    fun onlySuccessIsReady() {
        assertEquals(CredentialSetup.READY, credentialSetupFor(BiometricManager.BIOMETRIC_SUCCESS))
    }

    @Test
    fun noEnrolledCredentialAsksForEnrolment() {
        assertEquals(CredentialSetup.ENROLL, credentialSetupFor(BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED))
    }

    @Test
    fun unknownStatusLetsThePromptTry() {
        assertEquals(CredentialSetup.TRY, credentialSetupFor(BiometricManager.BIOMETRIC_STATUS_UNKNOWN))
    }

    @Test
    fun busyHardwareLetsThePromptTry() {
        assertEquals(CredentialSetup.TRY, credentialSetupFor(BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE))
    }

    @Test
    fun onlyReadyAndTryCanPrompt() {
        assertEquals(
            setOf(CredentialSetup.READY, CredentialSetup.TRY),
            CredentialSetup.entries.filter { it.canPrompt }.toSet(),
        )
    }

    @Test
    fun tryOffersSecurityThenSettings() {
        assertEquals(listOf(ACTION_SECURITY_SETTINGS, ACTION_SETTINGS), settingsActionsFor(CredentialSetup.TRY))
    }

    @Test
    fun unavailablePromptForTrySwitchesToScreenLockSetup() {
        assertEquals(CredentialSetup.SET_SCREEN_LOCK, setupAfterPrompt(CredentialSetup.TRY, AuthResult.Unavailable))
    }

    @Test
    fun otherPromptResultsKeepTheSetupState() {
        val results = listOf(null, AuthResult.Success, AuthResult.Cancelled, AuthResult.Failed)
        for (setup in CredentialSetup.entries) {
            for (result in results) {
                assertEquals(setup, setupAfterPrompt(setup, result), "setup $setup result $result")
            }
        }
        for (setup in CredentialSetup.entries - CredentialSetup.TRY) {
            assertEquals(setup, setupAfterPrompt(setup, AuthResult.Unavailable), "setup $setup")
        }
    }

    @Test
    fun everyOtherResultAsksForAScreenLock() {
        listOf(
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE,
            BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED,
            BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED,
            Int.MIN_VALUE,
            Int.MAX_VALUE,
        ).forEach { assertEquals(CredentialSetup.SET_SCREEN_LOCK, credentialSetupFor(it), "status $it") }
    }

    @Test
    fun enrolmentTriesTheEnrolScreenThenSecurityThenSettings() {
        assertEquals(
            listOf(ACTION_BIOMETRIC_ENROLL, ACTION_SECURITY_SETTINGS, ACTION_SETTINGS),
            settingsActionsFor(CredentialSetup.ENROLL),
        )
    }

    @Test
    fun screenLockTriesSecurityThenSettings() {
        assertEquals(
            listOf(ACTION_SECURITY_SETTINGS, ACTION_SETTINGS),
            settingsActionsFor(CredentialSetup.SET_SCREEN_LOCK),
        )
    }

    @Test
    fun readyNeedsNoSettingsScreen() {
        assertEquals(emptyList(), settingsActionsFor(CredentialSetup.READY))
    }

    @Test
    fun settingsActionsMatchThePlatformValues() {
        assertEquals("android.settings.BIOMETRIC_ENROLL", ACTION_BIOMETRIC_ENROLL)
        assertEquals("android.settings.SECURITY_SETTINGS", ACTION_SECURITY_SETTINGS)
        assertEquals("android.settings.SETTINGS", ACTION_SETTINGS)
    }

    @Test
    fun lockAcceptsStrongBiometricOrDeviceCredentialOnly() {
        assertEquals(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL,
            LOCK_AUTHENTICATORS,
        )
    }
}
