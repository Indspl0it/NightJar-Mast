package dev.nightjar.mast.app.wiring.alerts

import dev.nightjar.mast.alerts.content.AlertContent
import dev.nightjar.mast.alerts.content.AlertContentBuilder
import dev.nightjar.mast.alerts.content.AlertLevel
import dev.nightjar.mast.alerts.content.AnalyzerTexts
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Builds the glance content of an incident alert.
 *
 * The analyzer texts (the "Could it be harmless?" lines) come from the analyzer descriptors, by the
 * ID and version of each finding. The descriptors are read once, on [io], at the first alert. A
 * read that fails gives no analyzer texts, and is tried again at the next alert: the builder then
 * uses the default lines of the incident type. The tower phrase is left out (no tower facts).
 *
 * @param descriptors reads the analyzer descriptors (blocking).
 */
internal class IncidentAlertContent(
    private val descriptors: () -> (String, Int) -> AnalyzerDescriptor?,
    private val io: CoroutineDispatcher,
) {
    private val mutex = Mutex()

    /** Guarded by [mutex]. */
    private var lookup: ((String, Int) -> AnalyzerDescriptor?)? = null

    suspend fun build(incident: Incident, nowMs: Long): AlertContent {
        val find = lookup()
        val texts = AnalyzerTexts { analyzerId ->
            incident.signals
                .asSequence()
                .filter { it.analyzerId == analyzerId }
                .mapNotNull { find?.invoke(analyzerId, it.analyzerVersion) }
                .firstOrNull()
                ?.strings
        }
        return AlertContentBuilder(texts).build(incident, tower = null, nowMs = nowMs, level = AlertLevel.GLANCE)
    }

    private suspend fun lookup(): ((String, Int) -> AnalyzerDescriptor?)? = mutex.withLock {
        lookup ?: try {
            withContext(io) { descriptors() }.also { lookup = it }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The analyzer descriptors for alerts cannot be read.", e)
            null
        }
    }

    private companion object {
        const val TAG: String = "IncidentAlertContent"
    }
}
