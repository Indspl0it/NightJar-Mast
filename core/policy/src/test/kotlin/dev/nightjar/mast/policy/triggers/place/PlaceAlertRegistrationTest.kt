package dev.nightjar.mast.policy.triggers.place

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The registration of the proximity alerts: the start state and the removal of old alerts. */
class PlaceAlertRegistrationTest {

    private class FakeAlerts(var point: PassivePoint? = null) : ProximityAlerts {
        var ids: Set<String> = emptySet()
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()

        override fun registeredIds(): Set<String> = ids

        override fun rememberIds(ids: Set<String>) {
            this.ids = ids
        }

        override fun add(place: Place) {
            added += place.id
        }

        override fun remove(placeId: String) {
            removed += placeId
        }

        override fun newestPassivePoint(): PassivePoint? = point
    }

    private fun pointNorth(metres: Double) = PassivePoint(CENTER_LAT + metres / M_PER_DEG, CENTER_LON)

    @Test
    fun aFixInsideSendsEnterAndAFixOutsideSendsExit() {
        val inside = FakeAlerts(pointNorth(10.0))
        assertThat(PlaceAlertRegistration(inside).start(listOf(place("park")))).containsExactly(PlaceTransition("park", true))

        val outside = FakeAlerts(pointNorth(5_000.0))
        assertThat(PlaceAlertRegistration(outside).start(listOf(place("park")))).containsExactly(PlaceTransition("park", false))
    }

    @Test
    fun withNoFixNothingIsSentUntilTheFirstAlert() {
        val alerts = FakeAlerts(point = null)

        assertThat(PlaceAlertRegistration(alerts).start(listOf(place("park")))).isEmpty()
        assertThat(alerts.added).containsExactly("park")
    }

    @Test
    fun registeringAgainRemovesTheAlertsOfDeletedPlacesAndKeepsOnlyTheCurrentOnes() {
        val alerts = FakeAlerts()
        val registration = PlaceAlertRegistration(alerts)
        registration.start(listOf(place("park"), place("home")))

        registration.start(listOf(place("park")))

        assertThat(alerts.removed).containsAtLeast("park", "home")
        assertThat(alerts.ids).containsExactly("park")
        assertThat(alerts.added.takeLast(1)).containsExactly("park")
    }

    @Test
    fun noPlaceRegistersNothingAndClearsTheOldAlerts() {
        val alerts = FakeAlerts()
        val registration = PlaceAlertRegistration(alerts)
        registration.start(listOf(place("park")))

        assertThat(registration.start(emptyList())).isEmpty()

        assertThat(alerts.ids).isEmpty()
        assertThat(alerts.added).containsExactly("park")
    }
}
