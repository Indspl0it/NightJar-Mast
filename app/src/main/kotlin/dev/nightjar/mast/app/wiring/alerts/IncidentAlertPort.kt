package dev.nightjar.mast.app.wiring.alerts

import dev.nightjar.mast.replay.pipeline.correlation.NotificationIntentPort
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.core.api.service.control.Notifier
import dev.nightjar.mast.correlation.notify.IntentKind
import dev.nightjar.mast.correlation.notify.NotificationIntent

/**
 * Hands the notification intents of the correlator to the incident [Notifier] of the alerts module.
 *
 * - A heads-up intent is posted as an alert that is not quiet. The notifier still makes it silent
 *   unless the verdict is a threat.
 * - A silent intent (also a heads-up held back by the per-SIM limit) is posted as a quiet alert.
 * - A back-to-normal intent resolves the alert of the incident.
 *
 * The intent carries the incident type. An intent without it names the type only through the title
 * key of its card, so [typeOfTitle] maps it back. A key that no card has gives the texts of the
 * integrity type.
 */
internal class IncidentAlertPort(
    private val notifier: Notifier,
    private val typeOfTitle: (String) -> IncidentType?,
) : NotificationIntentPort {

    override suspend fun deliver(intent: NotificationIntent) {
        when (intent.kind) {
            IntentKind.BACK_TO_NORMAL -> notifier.resolve(intent.incidentId)
            IntentKind.HEADS_UP, IntentKind.SILENT -> notifier.post(
                AlertRequest(
                    incidentId = intent.incidentId,
                    type = intent.incidentType ?: typeOfTitle(intent.titleKey) ?: IncidentType.DEVICE_INTEGRITY,
                    verdict = intent.verdict,
                    sim = intent.sim,
                    openedMs = intent.atMs.coerceAtLeast(0L),
                    quiet = intent.kind != IntentKind.HEADS_UP,
                ),
            )
        }
    }
}
