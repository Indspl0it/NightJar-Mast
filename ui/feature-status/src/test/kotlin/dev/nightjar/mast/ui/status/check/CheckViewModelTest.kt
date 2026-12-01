package dev.nightjar.mast.ui.status.check

import app.cash.turbine.test
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.read.CheckDetail
import dev.nightjar.mast.core.api.read.CheckDetailReader
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.ui.status.check.vm.CheckHero
import dev.nightjar.mast.ui.status.check.vm.CheckMuteControl
import dev.nightjar.mast.ui.status.check.vm.CheckUiState
import dev.nightjar.mast.ui.status.check.vm.CheckViewModel
import dev.nightjar.mast.ui.status.check.vm.MuteChoice
import dev.nightjar.mast.ui.status.check.vm.MuteSheetViewModel
import dev.nightjar.mast.ui.status.check.vm.MuteStep
import dev.nightjar.mast.ui.status.vm.StatusFixtures
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class CheckViewModelTest {
    private val fx = StatusFixtures
    private val cf = CheckFixtures

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private class Details(initial: CheckDetail) : CheckDetailReader {
        val state = MutableStateFlow(initial)
        override fun check(kind: CheckKind): Flow<CheckDetail> = state
    }

    private class Incidents(private val items: List<Incident>) : IncidentReader {
        override fun incident(id: IncidentId): Flow<Incident?> = flowOf(items.firstOrNull { it.id == id })
        override fun incidents(span: TimeSpan): Flow<List<Incident>> = flowOf(items)
        override fun recent(limit: Int): Flow<List<Incident>> = flowOf(items)
    }

    private class Mute(var saved: Boolean = true) : CheckMuteControl {
        val calls = mutableListOf<Pair<CheckKind, Long?>>()
        val unmutes = mutableListOf<CheckKind>()
        override suspend fun mute(kind: CheckKind, untilMs: Long?): Boolean {
            calls += kind to untilMs
            return saved
        }

        override suspend fun unmute(kind: CheckKind): Boolean {
            unmutes += kind
            return saved
        }
    }

    private fun vm(reader: CheckDetailReader?, incidents: IncidentReader? = null, mute: CheckMuteControl? = null) =
        CheckViewModel(
            reader = reader,
            incidents = incidents,
            journal = null,
            features = null,
            baseline = null,
            verdicts = null,
            muteControl = mute,
            clock = { fx.NOW_MS },
            zone = { fx.ZONE },
        )

    @Test
    fun withoutAReaderTheScreenIsUnavailableNotClear() = runTest {
        val model = vm(null)
        model.uiState.test {
            assertIs<CheckUiState.Loading>(awaitItem().ui)
            model.show("identity")
            var item = awaitItem().ui
            while (item is CheckUiState.Loading) item = awaitItem().ui
            assertEquals(CheckUiState.Unavailable(CheckKind.IDENTITY_REQUESTS), item)
        }
    }

    @Test
    fun theDetailReachesTheScreenWithItsIncidents() = runTest {
        val detail = cf.detail(incidents = listOf(IncidentId(1), IncidentId(2)))
        val model = vm(Details(detail), Incidents(cf.INCIDENTS))
        model.uiState.test {
            awaitItem()
            model.show("identity")
            var item = awaitItem().ui
            while (item !is CheckUiState.Ready || item.model.incidents.size != 2) item = awaitItem().ui
            assertEquals(CheckHero.CLEAR, item.model.hero)
            assertEquals(2, item.model.runningCount)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aBrokenReaderIsUnavailable() = runTest {
        val broken = object : CheckDetailReader {
            override fun check(kind: CheckKind): Flow<CheckDetail> = flow { error("store down") }
        }
        val model = vm(broken)
        model.uiState.test {
            awaitItem()
            model.show("encryption")
            var item = awaitItem().ui
            while (item is CheckUiState.Loading) item = awaitItem().ui
            assertIs<CheckUiState.Unavailable>(item)
        }
    }

    @Test
    fun withoutAMuteControlThereIsNoMuteRow() = runTest {
        val model = vm(Details(cf.detail()))
        model.uiState.test {
            awaitItem()
            model.show("identity")
            var item = awaitItem().ui
            while (item !is CheckUiState.Ready) item = awaitItem().ui
            assertEquals(false, item.model.canMute)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aFailedUnmuteIsShownAndTheMuteStays() = runTest {
        val mute = Mute(saved = false)
        val model = vm(Details(cf.detail()), mute = mute)
        model.uiState.test {
            awaitItem()
            model.show("identity")
            var item = awaitItem()
            while (item.ui !is CheckUiState.Ready) item = awaitItem()
            model.unmute()
            while (!item.unmuteFailed) item = awaitItem()
            assertEquals(listOf(CheckKind.IDENTITY_REQUESTS), mute.unmutes)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun anUnknownKeyShowsNothingAndDoesNotCrash() = runTest {
        val model = vm(Details(cf.detail()))
        model.uiState.test {
            assertIs<CheckUiState.Loading>(awaitItem().ui)
            model.show("not-a-check")
            expectNoEvents()
        }
    }

    // The mute sheet.

    private fun sheet(mute: CheckMuteControl?) = MuteSheetViewModel(mute, { fx.NOW_MS }, { fx.ZONE })

    @Test
    fun theSheetSavesTheChosenEndAndClosesOnSuccess() = runTest {
        val mute = Mute()
        val model = sheet(mute)
        model.show("identity")
        model.choose(MuteChoice.UNTIL_TOMORROW)
        model.save()
        assertEquals(MuteStep.DONE, model.uiState.value.step)
        assertEquals(
            listOf<Pair<CheckKind, Long?>>(CheckKind.IDENTITY_REQUESTS to fx.TODAY.plusDays(1).atStartOfDay(fx.ZONE).toInstant().toEpochMilli()),
            mute.calls,
        )
    }

    @Test
    fun untilIUnmuteSavesNoEndTime() = runTest {
        val mute = Mute()
        val model = sheet(mute)
        model.show("encryption")
        model.choose(MuteChoice.UNTIL_UNMUTED)
        model.save()
        assertEquals(listOf<Pair<CheckKind, Long?>>(CheckKind.ENCRYPTION to null), mute.calls)
    }

    @Test
    fun aFailedSaveStaysOpenAndIsNotRetried() = runTest {
        val mute = Mute(saved = false)
        val model = sheet(mute)
        model.show("identity")
        model.save()
        assertEquals(MuteStep.FAILED, model.uiState.value.step)
        assertEquals(1, mute.calls.size)
    }

    @Test
    fun aSecondTapWhileSavingDoesNotSaveTwice() = runTest {
        val gate = CompletableDeferred<Boolean>()
        val calls = mutableListOf<Long?>()
        val slow = object : CheckMuteControl {
            override suspend fun mute(kind: CheckKind, untilMs: Long?): Boolean {
                calls += untilMs
                return gate.await()
            }

            override suspend fun unmute(kind: CheckKind): Boolean = true
        }
        val model = sheet(slow)
        model.show("identity")
        model.save()
        assertEquals(MuteStep.SAVING, model.uiState.value.step)
        model.save()
        model.choose(MuteChoice.UNTIL_UNMUTED)
        assertEquals(MuteChoice.ONE_HOUR, model.uiState.value.choice, "the choice is locked while saving")
        gate.complete(true)
        assertEquals(1, calls.size)
        assertEquals(MuteStep.DONE, model.uiState.value.step)
    }

    @Test
    fun withoutAControlTheSheetIsNotAvailableAndSavesNothing() = runTest {
        val model = sheet(null)
        model.show("identity")
        assertEquals(false, model.uiState.value.available)
        model.save()
        assertEquals(MuteStep.IDLE, model.uiState.value.step)
        assertTrue(model.uiState.value.kind != null)
    }
}
