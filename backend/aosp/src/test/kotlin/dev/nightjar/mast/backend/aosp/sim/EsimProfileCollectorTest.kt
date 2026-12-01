package dev.nightjar.mast.backend.aosp.sim

import dev.nightjar.mast.backend.aosp.inputs.FrameworkInputs
import dev.nightjar.mast.backend.aosp.nfw.EventStamper
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.SimChanged
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EsimProfileCollectorTest {

    // Synthetic ICCIDs and card IDs only.
    private val physical = "Row: 0 _id=1, icc_id=8900101000000000001, sim_id=0, is_embedded=0, profile_class=-1, card_id=8900101000000000001"
    private val operational = "Row: 1 _id=4, icc_id=8900101000000000004, sim_id=1, is_embedded=1, profile_class=2, card_id=EUICC1"
    private val testProfile = "Row: 2 _id=5, icc_id=8900101000000000005, sim_id=-1, is_embedded=1, profile_class=0, card_id=EUICC1"
    private val unset = "Row: 3 _id=6, icc_id=8900101000000000006, sim_id=-1, is_embedded=1, profile_class=-1, card_id=EUICC2"

    private fun table(vararg rows: String) = rows.joinToString("\n")

    @Test
    fun parseKeepsOnlyEmbeddedRowsWithTheirClassAndSlot() {
        val rows = assertNotNull(EsimProfileCollector.parse(table(physical, operational, testProfile, unset)))

        assertEquals(setOf(4, 5, 6), rows.keys)
        assertEquals(1, rows.getValue(4).slot)
        assertEquals(-1, rows.getValue(5).slot)
        assertEquals(SimChanged.ProfileClass.PROFILE_CLASS_OPERATIONAL, rows.getValue(4).profileClass)
        assertEquals(SimChanged.ProfileClass.PROFILE_CLASS_TEST, rows.getValue(5).profileClass)
        assertEquals(SimChanged.ProfileClass.PROFILE_CLASS_UNSPECIFIED, rows.getValue(6).profileClass)
    }

    @Test
    fun anErrorTextIsAFailedReadAndNoResultIsAnEmptyTable() {
        assertNull(EsimProfileCollector.parse("Error while accessing provider:telephony"))
        assertNull(EsimProfileCollector.parse(""))
        assertEquals(emptyMap(), EsimProfileCollector.parse("No result found."))
    }

    @Test
    fun badValuesAreSkippedNotFatal() {
        val rows = assertNotNull(
            EsimProfileCollector.parse(
                table(
                    "Row: 0 _id=abc, is_embedded=1, profile_class=0",
                    "Row: 1 _id=9, icc_id=NULL, sim_id=99, is_embedded=1, profile_class=7, card_id=NULL",
                ),
            ),
        )

        val only = rows.values.single()
        assertEquals(9, only.subId)
        assertNull(only.iccid)
        assertNull(only.cardId)
        assertEquals(-1, only.slot)
        assertEquals(SimChanged.ProfileClass.PROFILE_CLASS_UNSPECIFIED, only.profileClass)
    }

    @Test
    fun theBaselineReportsOnlyTestAndProvisioningProfiles() {
        val rows = EsimProfileCollector.parse(table(operational, testProfile, unset))!!

        val changes = EsimProfileCollector.changes(null, rows)

        assertEquals(listOf(5), changes.map { it.first.subId })
        assertEquals(SimChanged.Change.CHANGE_ESIM_PROFILE_ADDED, changes.single().second)
    }

    @Test
    fun laterReadsReportAddsDeletesAndANewTestClass() {
        val before = EsimProfileCollector.parse(table(operational, unset))!!
        val classSet = unset.replace("profile_class=-1", "profile_class=0")
        val now = EsimProfileCollector.parse(table(testProfile, classSet))!!

        val changes = EsimProfileCollector.changes(before, now)

        assertEquals(
            listOf(
                5 to SimChanged.Change.CHANGE_ESIM_PROFILE_ADDED,
                6 to SimChanged.Change.CHANGE_ESIM_PROFILE_ADDED,
                4 to SimChanged.Change.CHANGE_ESIM_PROFILE_DELETED,
            ),
            changes.map { it.first.subId to it.second },
        )
        assertTrue(EsimProfileCollector.changes(now, now).isEmpty())
    }

    @Test
    fun aDisabledProfileTakesTheSlotOfItsEuicc() {
        val rows = EsimProfileCollector.parse(table(operational, testProfile, unset))!!

        assertEquals(1, EsimProfileCollector.slotOf(rows.getValue(5), rows))
        // No enabled profile on that eUICC: the device slot.
        assertEquals(-1, EsimProfileCollector.slotOf(rows.getValue(6), rows))
    }

    @Test
    fun theFlowPublishesHashedProfilesAndKeepsTheTableOnAFailedRead() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val outputs = ArrayDeque(listOf<String?>(table(operational, testProfile), null, table(operational)))
        val triggers = MutableSharedFlow<Unit>()
        var seq = 0L
        val collector = EsimProfileCollector(
            reader = { outputs.removeFirstOrNull() },
            hasher = { "0123456789abcdef0123456789abcdef" },
            stamper = EventStamper(Source.SOURCE_FW, { ++seq }, { 5L }, { 7L }),
            triggers = { triggers },
            ioDispatcher = dispatcher,
            euiccEnabled = { true },
        )

        val events = mutableListOf<nightjar.contract.v1.NormalizedEvent>()
        val job = launch { collector.events().take(2).toList(events) }
        advanceUntilIdle()
        assertEquals(AvailabilityStatus.AVAILABLE, collector.probe().getValue(FrameworkInputs.ESIM_PROFILES).status)
        triggers.emit(Unit) // failed read: nothing changes
        advanceUntilIdle()
        triggers.emit(Unit) // the test profile is gone
        advanceUntilIdle()
        job.join()

        val added = events[0].sim_changed!!
        assertEquals(SimChanged.Change.CHANGE_ESIM_PROFILE_ADDED, added.change)
        assertEquals(SimChanged.ProfileClass.PROFILE_CLASS_TEST, added.profile_class)
        assertTrue(added.esim)
        assertEquals(16, added.iccid_hash!!.value_.size)
        assertEquals(1, events[0].sim)
        assertEquals(SimChanged.Change.CHANGE_ESIM_PROFILE_DELETED, events[1].sim_changed!!.change)
    }

    @Test
    fun probeIsUnavailableWithoutAnEuiccAndDegradedWithoutARead() {
        fun collector(enabled: Boolean, reader: SimInfoRootReader?) = EsimProfileCollector(
            reader = reader,
            hasher = { "0123456789abcdef0123456789abcdef" },
            stamper = EventStamper(Source.SOURCE_FW, { 1L }, { 5L }, { 7L }),
            triggers = { MutableSharedFlow() },
            ioDispatcher = StandardTestDispatcher(),
            euiccEnabled = { enabled },
        )

        assertEquals(
            AvailabilityStatus.UNAVAILABLE,
            collector(false, { "" }).probe().getValue(FrameworkInputs.ESIM_PROFILES).status,
        )
        assertEquals(
            AvailabilityStatus.DEGRADED,
            collector(true, null).probe().getValue(FrameworkInputs.ESIM_PROFILES).status,
        )
    }
}
