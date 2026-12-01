package dev.nightjar.mast.app.nav

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import dev.nightjar.mast.store.lock.AuthResult

/**
 * Maps the error code of the system biometric prompt to an [AuthResult].
 *
 * Only a success unlocks anything. Every error, also an unknown code, maps to a result that keeps
 * the app locked.
 */
internal fun authResultForPromptError(errorCode: Int): AuthResult = when (errorCode) {
    BiometricPrompt.ERROR_USER_CANCELED,
    BiometricPrompt.ERROR_NEGATIVE_BUTTON,
    BiometricPrompt.ERROR_CANCELED,
    -> AuthResult.Cancelled

    BiometricPrompt.ERROR_HW_NOT_PRESENT,
    BiometricPrompt.ERROR_HW_UNAVAILABLE,
    BiometricPrompt.ERROR_NO_BIOMETRICS,
    BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL,
    BiometricPrompt.ERROR_SECURITY_UPDATE_REQUIRED,
    -> AuthResult.Unavailable

    else -> AuthResult.Failed
}

/** The credentials that unlock the app: a strong biometric or the device PIN, pattern or password. */
internal const val LOCK_AUTHENTICATORS: Int = BIOMETRIC_STRONG or DEVICE_CREDENTIAL

/** Whether the phone has a credential that can unlock the app. */
internal enum class CredentialSetup {
    /** A credential is ready. The prompt can show. */
    READY,

    /**
     * The status is unknown or the hardware is busy. The prompt can still try, and the cover
     * also offers the settings screen. Only a successful prompt opens the app.
     */
    TRY,

    /** No credential is enrolled. The biometric enrolment screen can set one up. */
    ENROLL,

    /** No usable credential. The user must set a screen lock. */
    SET_SCREEN_LOCK,
    ;

    /** True when the system prompt may show for this state. */
    val canPrompt: Boolean
        get() = this == READY || this == TRY
}

/**
 * Maps the result of `BiometricManager.canAuthenticate(LOCK_AUTHENTICATORS)` to
 * [CredentialSetup].
 *
 * Success is ready. An unknown status or busy hardware lets the prompt try. No enrolled
 * credential asks for enrolment. Every other result asks for a screen lock. The app stays locked
 * in all of these cases until a prompt succeeds: the lock is never weaker.
 */
internal fun credentialSetupFor(canAuthenticate: Int): CredentialSetup = when (canAuthenticate) {
    BiometricManager.BIOMETRIC_SUCCESS -> CredentialSetup.READY
    BiometricManager.BIOMETRIC_STATUS_UNKNOWN,
    BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE,
    -> CredentialSetup.TRY
    BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> CredentialSetup.ENROLL
    else -> CredentialSetup.SET_SCREEN_LOCK
}

/**
 * The setup state after a failed unlock attempt. When the prompt for [CredentialSetup.TRY]
 * reports [AuthResult.Unavailable], the phone has no usable credential after all, and the cover
 * asks for a screen lock. Every other case keeps [current]. The next app start reads the state
 * again.
 */
internal fun setupAfterPrompt(current: CredentialSetup, result: AuthResult?): CredentialSetup =
    if (current == CredentialSetup.TRY && result == AuthResult.Unavailable) {
        CredentialSetup.SET_SCREEN_LOCK
    } else {
        current
    }

/**
 * The settings screens that can set up a credential for [setup], in the order to try. The last
 * entry is the main settings screen, which every phone has. [CredentialSetup.READY] needs no
 * screen and gives an empty list.
 */
internal fun settingsActionsFor(setup: CredentialSetup): List<String> = when (setup) {
    CredentialSetup.READY -> emptyList()
    CredentialSetup.ENROLL -> listOf(ACTION_BIOMETRIC_ENROLL, ACTION_SECURITY_SETTINGS, ACTION_SETTINGS)
    CredentialSetup.TRY,
    CredentialSetup.SET_SCREEN_LOCK,
    -> listOf(ACTION_SECURITY_SETTINGS, ACTION_SETTINGS)
}

/** Values of `android.provider.Settings` actions, as plain strings so unit tests can use them. */
internal const val ACTION_BIOMETRIC_ENROLL: String = "android.settings.BIOMETRIC_ENROLL"
internal const val ACTION_SECURITY_SETTINGS: String = "android.settings.SECURITY_SETTINGS"
internal const val ACTION_SETTINGS: String = "android.settings.SETTINGS"
