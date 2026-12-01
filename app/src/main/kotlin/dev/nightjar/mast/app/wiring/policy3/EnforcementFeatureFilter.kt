package dev.nightjar.mast.app.wiring.policy3

import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.FeatureKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Tells the reconciler which desired features are protective features (kind enforcement), so it
 * reports a wanted protective feature that no action applies, and not a detector.
 *
 * - A feature that the catalogue lists: true only for kind enforcement.
 * - A feature that the catalogue does not list (for example a detector key of a preset): false.
 * - No catalogue, or it cannot be read: true, so nothing is hidden. The next call reads it again.
 */
class EnforcementFeatureFilter(private val source: FeatureDescriptorSource?) {
    private val lock = Mutex()

    @Volatile
    private var kinds: Map<String, FeatureKind>? = null

    suspend fun isEnforcement(featureId: String): Boolean {
        val known = kinds ?: load() ?: return true
        return known[featureId] == FeatureKind.ENFORCEMENT
    }

    private suspend fun load(): Map<String, FeatureKind>? = lock.withLock {
        kinds ?: read()?.also { kinds = it }
    }

    private suspend fun read(): Map<String, FeatureKind>? = try {
        source?.descriptors()?.associate { it.id to it.kind }?.takeIf { it.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        null
    }
}
