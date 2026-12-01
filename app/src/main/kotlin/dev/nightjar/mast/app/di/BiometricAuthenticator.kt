package dev.nightjar.mast.app.di

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.R
import dev.nightjar.mast.app.nav.CredentialSetup
import dev.nightjar.mast.app.nav.LOCK_AUTHENTICATORS
import dev.nightjar.mast.app.nav.authResultForPromptError
import dev.nightjar.mast.app.nav.credentialSetupFor
import dev.nightjar.mast.store.lock.AuthPurpose
import dev.nightjar.mast.store.lock.AuthResult
import dev.nightjar.mast.store.lock.Authenticator
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * The [Authenticator] that shows the system biometric prompt. A strong biometric or the device
 * PIN, pattern or password is accepted.
 *
 * The prompt needs an activity. [MainActivity][dev.nightjar.mast.app.MainActivity] calls
 * [attach] in `onCreate` and [detach] in `onDestroy`. The prompt object is made in `onCreate`,
 * so the system reconnects an open prompt to the new activity after a configuration change, and
 * its result still reaches the waiting caller.
 *
 * Results:
 * - No attached activity, a finishing activity or saved fragment state: [AuthResult.Cancelled].
 * - No usable credential ([credentialSetup] cannot prompt): [AuthResult.Unavailable]. The lock
 *   cover then asks the user to set a screen lock.
 * - Unknown status or busy hardware ([CredentialSetup.TRY]): the prompt tries. Its errors map to
 *   cancelled, unavailable or failed, and only its success unlocks.
 * - A second request while a prompt is open: [AuthResult.Cancelled]. The lock manager allows only
 *   one request at a time, so this does not happen in normal use.
 * - Cancellation of the caller closes the prompt.
 *
 * All state is touched on the main thread only.
 */
@Singleton
class BiometricAuthenticator @Inject constructor(
    @ApplicationContext private val context: Context,
    @MainDispatcher private val mainDispatcher: CoroutineDispatcher,
) : Authenticator {

    private var host: PromptHost? = null
    private var pending: CancellableContinuation<AuthResult>? = null

    /** The result of the last [authenticate] call, or null before the first one. Main thread only. */
    internal var lastResult: AuthResult? = null
        private set

    override suspend fun authenticate(purpose: AuthPurpose): AuthResult = withContext(mainDispatcher) {
        val current = host
        val result = when {
            current == null -> AuthResult.Cancelled
            !current.canShow() || pending != null -> AuthResult.Cancelled
            // A ready or uncertain credential goes to the prompt. Only its success unlocks.
            !credentialSetup().canPrompt -> AuthResult.Unavailable
            else -> showPrompt(current, purpose)
        }
        lastResult = result
        result
    }

    /** Whether the phone has a credential that can unlock the app. Read it again on each start. */
    internal fun credentialSetup(): CredentialSetup =
        credentialSetupFor(BiometricManager.from(context).canAuthenticate(LOCK_AUTHENTICATORS))

    /** Connects the prompt to [activity]. Call from `onCreate`. */
    fun attach(activity: FragmentActivity) {
        host = PromptHost(activity)
    }

    /**
     * Disconnects [activity]. When the activity ends for good, a waiting caller gets
     * [AuthResult.Cancelled]. During a configuration change the caller keeps waiting for the
     * prompt, which the system moves to the new activity.
     */
    fun detach(activity: FragmentActivity, changingConfigurations: Boolean) {
        if (host?.activity !== activity) return
        host = null
        if (!changingConfigurations) finish(AuthResult.Cancelled)
    }

    private suspend fun showPrompt(current: PromptHost, purpose: AuthPurpose): AuthResult =
        suspendCancellableCoroutine { continuation ->
            pending = continuation
            continuation.invokeOnCancellation {
                // This can run on any thread. Close the prompt on the main thread.
                ContextCompat.getMainExecutor(context).execute {
                    if (pending === continuation) {
                        pending = null
                        host?.cancel()
                    }
                }
            }
            val shown = current.show(promptInfo(current.activity, purpose))
            if (!shown) finish(AuthResult.Failed)
        }

    private fun promptInfo(activity: FragmentActivity, purpose: AuthPurpose): BiometricPrompt.PromptInfo {
        val subtitle = when (purpose) {
            AuthPurpose.Unlock -> R.string.app_lock_prompt_subtitle_unlock
            is AuthPurpose.Operation -> R.string.app_lock_prompt_subtitle_confirm
        }
        return BiometricPrompt.PromptInfo.Builder()
            .setTitle(activity.getString(R.string.app_lock_prompt_title))
            .setSubtitle(activity.getString(subtitle))
            .setAllowedAuthenticators(LOCK_AUTHENTICATORS)
            .build()
    }

    /** Resumes the waiting caller one time. Later calls do nothing. */
    private fun finish(result: AuthResult) {
        val continuation = pending ?: return
        pending = null
        if (continuation.isActive) continuation.resume(result)
    }

    /** The prompt for one activity. Made in `onCreate`, as the biometric library requires. */
    private inner class PromptHost(val activity: FragmentActivity) {
        private val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    finish(AuthResult.Success)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    finish(authResultForPromptError(errorCode))
                }

                // onAuthenticationFailed reports one rejected attempt. The prompt stays open and
                // the user can try again, so the caller keeps waiting.
            },
        )

        fun canShow(): Boolean = !activity.isFinishing && !activity.isDestroyed &&
            !activity.supportFragmentManager.isStateSaved

        /** Shows the prompt. Returns false when the library refuses the request. */
        fun show(info: BiometricPrompt.PromptInfo): Boolean = try {
            prompt.authenticate(info)
            true
        } catch (ignored: IllegalArgumentException) {
            false
        } catch (ignored: IllegalStateException) {
            false
        }

        fun cancel() {
            prompt.cancelAuthentication()
        }
    }
}

/** Binds the biometric prompt as the app lock [Authenticator]. */
@Module
@InstallIn(SingletonComponent::class)
abstract class AuthenticatorModule {
    @Binds
    abstract fun authenticator(impl: BiometricAuthenticator): Authenticator
}
