package dev.nightjar.mast.dal.registry.capability

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * Runs the probe of one backend or extension and turns the outcome into a [ProviderInput].
 *
 * - The probe returns: its map becomes the claims.
 * - The probe does not finish within [timeout]: no claims, so each provided capability counts as
 *   declared but not confirmed, and [ProviderInput.probeFailure] is [ProviderProbeFailure.TIMEOUT].
 * - The probe throws an exception or a linkage error (for example a missing class, method or
 *   native library): each provided capability is unavailable for this provider, reason probe
 *   failed, and [ProviderInput.probeFailure] is [ProviderProbeFailure.ERROR]. Other providers of
 *   the same capability are not affected.
 * - The calling coroutine is cancelled: the cancellation propagates.
 *
 * A zero or negative [timeout] counts as a timeout without calling [probe].
 */
suspend fun probeProvider(
    meta: PluginMeta,
    kind: ProviderKind,
    timeout: Duration,
    active: Boolean = true,
    probe: suspend () -> Map<CapabilityId, Availability>,
): ProviderInput {
    if (!active) return ProviderInput(meta = meta, kind = kind, active = false)
    if (!timeout.isPositive()) {
        return ProviderInput(meta = meta, kind = kind, probeFailure = ProviderProbeFailure.TIMEOUT)
    }
    return try {
        val claims = withTimeout(timeout) { probe() }
        ProviderInput(meta = meta, kind = kind, claims = claims)
    } catch (e: TimeoutCancellationException) {
        ProviderInput(meta = meta, kind = kind, probeFailure = ProviderProbeFailure.TIMEOUT)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        failedInput(meta, kind)
    } catch (e: LinkageError) {
        // A missing class, method or native library in a vendor or hidden API: the provider cannot
        // work on this phone, but the app must keep running.
        failedInput(meta, kind)
    }
}

private fun failedInput(meta: PluginMeta, kind: ProviderKind): ProviderInput {
    val failed = Availability(
        status = AvailabilityStatus.UNAVAILABLE,
        reasonKey = MergeReasons.PROBE_FAILED,
        requiredLevel = null,
        confidence = AvailabilityConfidence.PROBED,
    )
    return ProviderInput(
        meta = meta,
        kind = kind,
        claims = meta.provides.associateWith { failed },
        probeFailure = ProviderProbeFailure.ERROR,
    )
}
