package dev.nightjar.mast.ui.onboarding.nav

import androidx.compose.runtime.Composable
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.cash.turbine.test
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.SheetRoute
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.core.api.ui.NestedDestinationRegistry
import dev.nightjar.mast.core.api.ui.StateSlotKey
import dev.nightjar.mast.ui.onboarding.di.DataStoreFirstRunStore
import dev.nightjar.mast.ui.onboarding.di.FirstRunStore
import java.io.File
import java.nio.file.Files
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

class OnboardingNavTest {

    private val dir: File = Files.createTempDirectory("onboarding").toFile()

    @AfterTest
    fun cleanUp() {
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
    }

    // ---- Steps and back ------------------------------------------------------------------------

    @Test
    fun stepsGoWelcomeThenDeviceCheckThenLevel() {
        assertEquals(OnboardingStep.DEVICE_CHECK, OnboardingStep.WELCOME.next())
        assertEquals(OnboardingStep.LEVEL, OnboardingStep.DEVICE_CHECK.next())
        assertNull(OnboardingStep.LEVEL.next())
    }

    @Test
    fun backShowsThePreviousStepAndLeavesFromTheFirst() {
        val start = OnboardingStep.WELCOME
        assertEquals(OnboardingStep.DEVICE_CHECK, backTarget(OnboardingStep.LEVEL, start))
        assertEquals(OnboardingStep.WELCOME, backTarget(OnboardingStep.DEVICE_CHECK, start))
        // On Welcome the flow does not handle back: the shell closes the app.
        assertNull(backTarget(OnboardingStep.WELCOME, start))
        // A replay flow that starts on Level leaves on the first back.
        assertNull(backTarget(OnboardingStep.LEVEL, OnboardingStep.LEVEL))
    }

    // ---- First-run store and gate --------------------------------------------------------------

    @Test
    fun freshInstallShowsTheGateAndTheFlagHidesItForGood() = runTest {
        val store = DataStoreFirstRunStore(
            PreferenceDataStoreFactory.create(scope = backgroundScope) { File(dir, "a.preferences_pb") },
        )
        val gate = OnboardingGateSlot(store, backgroundScope)
        assertEquals(StateSlotKey.STATUS_CONTENT, gate.slot)
        gate.visible.test {
            assertTrue(awaitItem())
            store.markComplete()
            assertFalse(awaitItem())
        }
    }

    @Test
    fun flagSurvivesARestart() = runTest {
        val file = File(dir, "b.preferences_pb")
        val store = DataStoreFirstRunStore(PreferenceDataStoreFactory.create(scope = backgroundScope) { file })
        store.markComplete()
        assertTrue(file.length() > 0)
    }

    @Test
    fun gateMapsTheStoreValue() = runTest {
        val store = FakeFirstRunStore()
        val gate = OnboardingGateSlot(store, backgroundScope)
        assertTrue(gate.visible.first())
        store.state.value = true
        assertFalse(gate.visible.first())
    }

    // ---- Graph ---------------------------------------------------------------------------------

    @Test
    fun graphRegistersTheOnboardingRoutes() {
        val registry = RecordingRegistry()
        OnboardingGraph().register(registry)
        val expected: List<KClass<*>> = listOf(Route.Welcome::class, Route.DeviceCheck::class, Route.ChooseLevel::class, Route.Guide::class)
        assertEquals(expected, registry.screens)
    }

    private class FakeFirstRunStore : FirstRunStore {
        val state = MutableStateFlow(false)
        override val complete: Flow<Boolean> = state
        override suspend fun markComplete() {
            state.value = true
        }
    }

    private class RecordingRegistry : DestinationRegistry {
        val screens = mutableListOf<KClass<*>>()

        override fun <T : Route> screen(
            route: KClass<T>,
            content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
        ) {
            screens += route
        }

        override fun <T : SheetRoute> sheet(
            route: KClass<T>,
            content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
        ) = Unit

        override fun <T : Route> nested(
            route: KClass<T>,
            startDestination: ResearchRoute,
            builder: NestedDestinationRegistry.() -> Unit,
        ) = Unit
    }
}
