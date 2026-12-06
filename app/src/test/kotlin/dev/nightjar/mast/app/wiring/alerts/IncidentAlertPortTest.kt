package dev.nightjar.mast.app.wiring.alerts

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.core.api.service.control.Notifier
import dev.nightjar.mast.correlation.notify.IntentKind
import dev.nightjar.mast.correlation.notify.NotificationIntent
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IncidentAlertPortTest {

    private class RecordingNotifier : Notifier {
        val posted = mutableListOf<AlertRequest>()
        val resolved = mutableListOf<IncidentId>()

        override suspend fun post(alert: AlertRequest) {
            posted += alert
        }

        override suspend fun resolve(incidentId: IncidentId) {
            resolved += incidentId
        }

        override suspend fun cancel(incidentId: IncidentId) = Unit
    }

    private val notifier = RecordingNotifier()
    private val port = IncidentAlertPort(notifier) { key ->
        if (key == "incident_type_forced_2g_title") IncidentType.FORCED_2G else null
    }

    private fun intent(kind: IntentKind, title: String = "incident_type_forced_2g_title") = NotificationIntent(
        kind = kind,
        incidentId = IncidentId(7),
        sim = SimSlot(0),
        simLabel = "sim_1",
        towerKey = "notify_tower_unknown",
        clusterKey = null,
        titleKey = title,
        action = "none",
        verdict = Verdict.LIKELY_ATTACK,
        limited = false,
        atMs = 1_000L,
    )

    @Test
    fun aHeadsUpIntentPostsAnAlertThatIsNotQuiet() = runTest {
        port.deliver(intent(IntentKind.HEADS_UP))

        val alert = notifier.posted.single()
        assertEquals(IncidentId(7), alert.incidentId)
        assertEquals(IncidentType.FORCED_2G, alert.type)
        assertEquals(Verdict.LIKELY_ATTACK, alert.verdict)
        assertEquals(false, alert.quiet)
    }

    @Test
    fun aSilentIntentPostsAQuietAlert() = runTest {
        port.deliver(intent(IntentKind.SILENT))
        assertEquals(true, notifier.posted.single().quiet)
    }

    @Test
    fun backToNormalResolvesTheAlert() = runTest {
        port.deliver(intent(IntentKind.BACK_TO_NORMAL))
        assertEquals(listOf(IncidentId(7)), notifier.resolved)
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun anUnknownTitleWithoutATypeUsesTheIntegrityTexts() = runTest {
        port.deliver(intent(IntentKind.SILENT, title = "incident_type_other_title"))
        assertEquals(IncidentType.DEVICE_INTEGRITY, notifier.posted.single().type)
    }

    @Test
    fun theTypeOfTheIntentWinsOverTheTitleKey() = runTest {
        port.deliver(
            intent(IntentKind.SILENT, title = "incident_type_other_title").copy(incidentType = IncidentType.SIM_COMMAND),
        )
        assertEquals(IncidentType.SIM_COMMAND, notifier.posted.single().type)
    }
}
