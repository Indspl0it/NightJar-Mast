package dev.nightjar.mast.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import dev.nightjar.mast.BuildConfig
import dev.nightjar.mast.app.deeplink.DeepLinkContext
import dev.nightjar.mast.app.deeplink.DeepLinkEntries
import dev.nightjar.mast.app.deeplink.DeepLinkEntry
import dev.nightjar.mast.app.deeplink.DeepLinkPendingIntents
import dev.nightjar.mast.app.deeplink.DeepLinkPlan
import dev.nightjar.mast.app.deeplink.DeepLinkRouter
import dev.nightjar.mast.app.di.BiometricAuthenticator
import dev.nightjar.mast.app.nav.ACTION_BIOMETRIC_ENROLL
import dev.nightjar.mast.app.nav.CredentialSetup
import dev.nightjar.mast.app.nav.LOCK_AUTHENTICATORS
import dev.nightjar.mast.app.nav.ShellDestinations
import dev.nightjar.mast.app.nav.ShellRoot
import dev.nightjar.mast.app.nav.routeCoverage
import dev.nightjar.mast.app.nav.settingsActionsFor
import dev.nightjar.mast.app.nav.setupAfterPrompt
import dev.nightjar.mast.app.wiring.settingsstores.themeIsDark
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.store.recovery.StoreRecovery
import dev.nightjar.mast.store.lock.AppLockManager
import dev.nightjar.mast.store.lock.LockState
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.design.theme.njSystemDark
import dev.nightjar.mast.ui.settings.home.SettingsPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * The single activity of the app. It hosts the app lock gate, the navigation host and the open
 * sheet (see [ShellRoot]).
 *
 * - Deep links: an entry (notification, tile, widget or link) is read once, on the first create or
 *   on a new intent, and only when it comes through the entry alias, which only this app can
 *   start. [DeepLinkRouter] plans its back stack. A sheet that needs the credential opens only
 *   after the user authenticates; a failed prompt opens the screens without the sheet. An entry
 *   that is not opened yet survives a rotation or process death.
 * - App lock: the activity reports foreground and background to [AppLockManager] and sets the
 *   secure window flag while the lock requires it.
 * - Biometric prompt: the activity connects itself to [BiometricAuthenticator].
 */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    @Inject
    lateinit var destinations: ShellDestinations

    @Inject
    lateinit var appLock: AppLockManager

    @Inject
    lateinit var authenticator: BiometricAuthenticator

    /**
     * The incident repository and the store recovery, both lazy: the activity builds neither the
     * database nor the recovery on the main thread, and only a deep link to an incident uses them.
     */
    @Inject
    lateinit var incidents: dagger.Lazy<IncidentStore>

    @Inject
    lateinit var storeRecovery: dagger.Lazy<StoreRecovery>

    @Inject
    @field:IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    @Inject
    lateinit var settings: SettingsPreferences

    /** The entry that waits for its plan to open, and the plan once it is ready. */
    private var pendingEntry: DeepLinkEntry? = null
    private val pendingDeepLink = mutableStateOf<DeepLinkPlan?>(null)
    private var planJob: Job? = null
    private val credentialSetup = mutableStateOf(CredentialSetup.SET_SCREEN_LOCK)
    private var unlockJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        authenticator.attach(this)
        credentialSetup.value = authenticator.credentialSetup()
        applySecureFlag(appLock.secureWindowRequired.value)
        appLock.secureWindowRequired.onEach(::applySecureFlag).launchIn(lifecycleScope)
        val entry = if (savedInstanceState == null) {
            DeepLinkEntries.fromIntent(intent, packageName)
        } else {
            // An entry that waited for the unlock survives a rotation or process death.
            DeepLinkEntries.fromIntent(savedInstanceState.getParcelable(KEY_PENDING_DEEP_LINK, Intent::class.java), packageName)
        }
        entry?.let(::openEntry)
        reportDestinationProblems()

        setContent {
            val prefs by settings.prefs.collectAsStateWithLifecycle(initialValue = null)
            NjMastTheme(dark = themeIsDark(prefs?.theme, njSystemDark())) {
                val lockState by appLock.state.collectAsStateWithLifecycle()
                ShellRoot(
                    destinations = destinations,
                    lockState = lockState,
                    credentialSetup = credentialSetup.value,
                    pendingDeepLink = pendingDeepLink.value,
                    onDeepLinkConsumed = {
                        pendingDeepLink.value = null
                        pendingEntry = null
                    },
                    onUnlock = ::requestUnlock,
                    onOpenSecuritySettings = ::openSecuritySettings,
                    onExit = ::finish,
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingEntry?.let { outState.putParcelable(KEY_PENDING_DEEP_LINK, DeepLinkPendingIntents.intent(this, it)) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        DeepLinkEntries.fromIntent(intent, packageName)?.let(::openEntry)
    }

    override fun onStart() {
        super.onStart()
        // The user may have set a screen lock in Settings while the app was in the background.
        credentialSetup.value = authenticator.credentialSetup()
        appLock.onForeground()
    }

    override fun onStop() {
        // A configuration change is not a trip to the background.
        if (!isChangingConfigurations) appLock.onBackground()
        super.onStop()
    }

    override fun onDestroy() {
        authenticator.detach(this, isChangingConfigurations)
        super.onDestroy()
    }

    /**
     * Plans [entry] and hands the plan to the shell. A newer entry replaces one that is still
     * being planned. The plan reads the app lock and the incident store.
     */
    private fun openEntry(entry: DeepLinkEntry) {
        pendingEntry = entry
        pendingDeepLink.value = null
        planJob?.cancel()
        planJob = lifecycleScope.launch {
            val incidentId = when (entry) {
                is DeepLinkEntry.Incident -> entry.incidentId
                is DeepLinkEntry.LockdownAction -> entry.incidentId
                else -> null
            }
            val stored = incidentId?.let { id -> incidentStored(id) }
            val context = DeepLinkContext(
                appLockOn = appLock.state.value != LockState.Off,
                incidentStored = { stored },
            )
            var plan = DeepLinkRouter.plan(entry, context)
            if (plan.unlockFirst && plan.sheet != null && !authenticateForSheet()) {
                // A failed prompt applies nothing: the screens open without the sheet.
                plan = plan.copy(sheet = null, unlockFirst = false)
            }
            pendingDeepLink.value = plan
        }
    }

    /**
     * True when the incident is stored, false when it is not, null when the store fails.
     *
     * A database recovery that an earlier process deferred runs (or is waited for) first, off the
     * main thread. So a deep link that opens before the store start task never reads the fresh,
     * still empty database and never calls a salvaged incident missing. The recovery itself is not
     * cancellable: a newer deep link or a closed activity cancels only the lookup, never a
     * recovery halfway through its steps.
     */
    private suspend fun incidentStored(id: Long): Boolean? = try {
        withContext(ioDispatcher) {
            withContext(NonCancellable) { storeRecovery.get().recoverPending() }
            incidents.get().get(IncidentId(id)) != null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The incident store cannot be read (${e::class.java.simpleName}).")
        null
    }

    /**
     * Asks for the credential before a sheet, only when the app is locked: the prompt unlocks it.
     * An app that is open already (or has no app lock) opens the sheet with no second prompt.
     */
    private suspend fun authenticateForSheet(): Boolean =
        if (appLock.state.value == LockState.Locked) appLock.unlock() else true

    /** Starts one unlock request. A request that is still open is not repeated. */
    private fun requestUnlock() {
        if (unlockJob?.isActive == true) return
        unlockJob = lifecycleScope.launch {
            val unlocked = appLock.unlock()
            // A prompt that finds no usable credential switches the cover to the setup text.
            if (!unlocked) {
                credentialSetup.value = setupAfterPrompt(credentialSetup.value, authenticator.lastResult)
            }
        }
    }

    /**
     * Opens the first settings screen that can set up a credential. A screen that this phone
     * does not have is skipped. The main settings screen is the last choice.
     */
    private fun openSecuritySettings() {
        for (action in settingsActionsFor(credentialSetup.value)) {
            val intent = Intent(action)
            if (action == ACTION_BIOMETRIC_ENROLL) {
                intent.putExtra(Settings.EXTRA_BIOMETRIC_AUTHENTICATORS_ALLOWED, LOCK_AUTHENTICATORS)
            }
            try {
                startActivity(intent)
                return
            } catch (ignored: ActivityNotFoundException) {
                NjLog.w(TAG, "No settings screen for $action.")
            }
        }
    }

    private fun applySecureFlag(secure: Boolean) {
        if (secure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    /** Logs refused feature graphs, and in debug builds every route without a destination. */
    private fun reportDestinationProblems() {
        destinations.problems.forEach { NjLog.w(TAG, it) }
        if (BuildConfig.DEBUG) {
            val coverage = routeCoverage(destinations)
            if (!coverage.complete) {
                NjLog.w(
                    TAG,
                    "Route list readable: ${coverage.routeListReadable}. " +
                        "Routes without a destination: ${coverage.missingRoutes}. " +
                        "Research routes without a destination: ${coverage.missingResearchRoutes}.",
                )
            }
            if (coverage.fallbackRoutes.isNotEmpty()) {
                NjLog.i(TAG, "Routes that open a fallback screen: ${coverage.fallbackRoutes}.")
            }
        }
    }

    private companion object {
        const val TAG = "NightJarShell"
        const val KEY_PENDING_DEEP_LINK = "pending_deep_link"
    }
}
