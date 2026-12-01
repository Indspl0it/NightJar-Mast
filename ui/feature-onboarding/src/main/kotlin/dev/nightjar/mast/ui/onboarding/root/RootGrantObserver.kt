package dev.nightjar.mast.ui.onboarding.root

import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckSource
import dev.nightjar.mast.ui.onboarding.check.model.ProbeSnapshot
import dev.nightjar.mast.ui.onboarding.check.model.RootState
import dev.nightjar.mast.ui.onboarding.di.OnboardingScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.Optional
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Asks the recorder to start. The frozen API has no recorder start call for screens yet, so this
 * module declares this local interface. The app binds it to the recorder controller's start, which
 * does nothing when the recorder already runs.
 */
fun interface RecorderStartRequest {
    /** Asks the recorder to start. Throws when the request fails. */
    suspend fun requestStart()
}

/**
 * Starts the recorder as soon as root is granted, so real data accumulates from the first minute,
 * also before the user taps Continue on Device check.
 *
 * - It follows the root state of the device check probe. Each change to [RootState.GRANTED] sends
 *   one start request at once. The same grant seen again (for example after "Try again") sends no
 *   new request. A grant after a refusal or a revoke is a new grant.
 * - A failed request has no timer retry. It is sent again when the probe reports a grant again, for
 *   example after "Try again" runs the probe again, while root stays granted.
 * - A probe that is still running or failed says nothing about root, so it changes nothing.
 *
 * Without a probe source or a start binding in this build, it does nothing.
 */
@Singleton
class RootGrantObserver internal constructor(
    private val source: DeviceCheckSource?,
    private val starter: RecorderStartRequest?,
    private val scope: CoroutineScope,
) {
    @Inject
    constructor(
        source: Optional<DeviceCheckSource>,
        starter: Optional<RecorderStartRequest>,
        @OnboardingScope scope: CoroutineScope,
    ) : this(source.orElse(null), starter.orElse(null), scope)

    private val lock = Any()
    private var job: Job? = null
    private val requests = AtomicLong(0L)
    private val failures = AtomicLong(0L)

    /** How many start requests were sent, failed ones included. */
    val requestCount: Long get() = requests.get()

    /** How many start requests failed. */
    val failureCount: Long get() = failures.get()

    /**
     * Starts to follow the root state. Returns false when it already follows it, or when this build
     * has no probe source or no start binding.
     */
    fun start(): Boolean {
        val probe = source ?: return false
        val start = starter ?: return false
        synchronized(lock) {
            if (job?.isActive == true) return false
            job = scope.launch { follow(probe, start) }
        }
        return true
    }

    /** Stops following the root state. */
    fun stop() {
        synchronized(lock) {
            job?.cancel()
            job = null
        }
    }

    private suspend fun follow(probe: DeviceCheckSource, start: RecorderStartRequest) {
        // The root state of the last probe result, and whether a start request is still owed for it.
        var last: RootState? = null
        var owed = false
        probe.probe
            .map { snapshot -> (snapshot as? ProbeSnapshot.Done)?.result?.root }
            .filterNotNull()
            .catch { error ->
                // A failed probe flow ends the watch. The device check shows the failure.
                if (error is CancellationException) throw error
                failures.incrementAndGet()
            }
            .collect { root ->
                // A change of root is a new grant, or the end of one. The same state again changes nothing,
                // except that a failed request is sent again.
                if (root != last) {
                    last = root
                    owed = root == RootState.GRANTED
                }
                if (owed && request(start)) owed = false
            }
    }

    /** One start request. True when it worked. */
    private suspend fun request(start: RecorderStartRequest): Boolean {
        requests.incrementAndGet()
        return try {
            start.requestStart()
            true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failures.incrementAndGet()
            false
        }
    }
}
