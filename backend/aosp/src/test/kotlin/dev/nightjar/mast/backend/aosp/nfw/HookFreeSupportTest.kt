package dev.nightjar.mast.backend.aosp.nfw

import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class HookFreeSupportTest {
    private val capability = CapabilityId("obs.loc.nfw")

    @Test
    fun exposedSourceProvidesTheCapability() {
        val availability = hookFreeAvailability(capability, HookFreeAccess.EXPOSED)

        assertEquals(AvailabilityStatus.AVAILABLE, availability.status)
        assertEquals(AvailabilityConfidence.PROBED, availability.confidence)
        assertEquals(CapabilityCatalog.descriptionKeyFor(capability), availability.reasonKey)
        assertNull(availability.requiredLevel)
    }

    @Test
    fun sourceThatIsNotExposedNeedsLsposed() {
        val availability = hookFreeAvailability(capability, HookFreeAccess.NOT_EXPOSED)

        assertEquals(AvailabilityStatus.NEEDS_INSTALL, availability.status)
        assertEquals(CapabilityReasons.NEEDS_LSPOSED, availability.reasonKey)
        assertEquals(InstallLevel.L3, availability.requiredLevel)
        assertEquals(AvailabilityConfidence.PROBED, availability.confidence)
    }

    @Test
    fun sourceWithoutDataIsUnverifiedAndNamesLsposed() {
        val availability = hookFreeAvailability(capability, HookFreeAccess.UNKNOWN)

        assertEquals(AvailabilityStatus.UNVERIFIED, availability.status)
        assertEquals(CapabilityReasons.NEEDS_LSPOSED, availability.reasonKey)
        assertEquals(InstallLevel.L3, availability.requiredLevel)
        assertEquals(AvailabilityConfidence.INFERRED, availability.confidence)
    }

    @Test
    fun probeThatTimesOutIsUnknown() = runTest {
        val access = probeSource(1.seconds) { awaitCancellation() }

        assertEquals(HookFreeAccess.UNKNOWN, access)
    }

    @Test
    fun probeWithSecurityErrorIsNotExposed() = runTest {
        val access = probeSource(1.seconds) { throw SecurityException("refused") }

        assertEquals(HookFreeAccess.NOT_EXPOSED, access)
    }

    @Test
    fun probeWithOtherErrorIsUnknown() = runTest {
        val access = probeSource(1.seconds) { throw IllegalStateException("broken") }

        assertEquals(HookFreeAccess.UNKNOWN, access)
    }

    @Test
    fun probePassesCancellationOn() = runTest {
        assertFailsWith<CancellationException> {
            probeSource(1.seconds) { throw CancellationException("caller stopped") }
        }
    }

    @Test
    fun envelopeCarriesSourceConfidenceBackendAndClocks() {
        var seq = 41L
        val stamper = EventStamper(Source.SOURCE_NFW, { ++seq }, { 7_000L }, { 9_000L })

        val event = stamper.envelope(sim = 1)

        assertEquals(42L, event.seq)
        assertEquals(7_000L, event.ts_elapsed_ns)
        assertEquals(9_000L, event.ts_wall_ms)
        assertEquals(1, event.sim)
        assertEquals(Source.SOURCE_NFW, event.source)
        assertEquals(Confidence.CONFIDENCE_MEDIUM, event.confidence)
        assertEquals("aosp", event.backend)
    }

    @Test
    fun envelopeUsesTheSourceWallTimeAndMapsUnknownSimToDevice() {
        val stamper = EventStamper(Source.SOURCE_FW, { 1L }, { 7_000L }, { 9_000L })

        val event = stamper.envelope(sim = -5, wallMs = 1_234L)

        assertEquals(-1, event.sim)
        assertEquals(1_234L, event.ts_wall_ms)
    }

    @Test
    fun sourceWallTimeMovesTheElapsedTimeBackByTheSameAge() {
        val stamper = EventStamper(Source.SOURCE_FW, { 1L }, { 10_000_000_000L }, { 100_000L })

        val event = stamper.envelope(sim = 0, wallMs = 98_000L)

        assertEquals(8_000_000_000L, event.ts_elapsed_ns)
        assertEquals(98_000L, event.ts_wall_ms)
    }

    @Test
    fun futureSourceTimeGivesNowAndVeryOldTimeGivesBoot() {
        val stamper = EventStamper(Source.SOURCE_FW, { 1L }, { 10_000_000_000L }, { 100_000L })

        assertEquals(10_000_000_000L, stamper.envelope(sim = 0, wallMs = 200_000L).ts_elapsed_ns)
        assertEquals(0L, stamper.envelope(sim = 0, wallMs = Long.MIN_VALUE).ts_elapsed_ns)
    }

    @Test
    fun maskKeepsOnlyTheLastFourDigits() {
        assertEquals("***********0001", maskDigits("001010000000001"))
        assertEquals("+**-***-0001", maskDigits("+00-000-0001"))
        assertEquals("1234", maskDigits("1234"))
        assertEquals("carrier.example", maskDigits("carrier.example"))
        assertEquals("", maskDigits(null))
    }

    @Test
    fun duplicateWithinTheWindowIsDropped() {
        val filter = RecentDuplicateFilter<String>(windowNanos = 100)

        assertFalse(filter.isDuplicate("a", 1_000))
        assertTrue(filter.isDuplicate("a", 1_050))
        assertFalse(filter.isDuplicate("b", 1_060))
    }

    @Test
    fun lateDuplicateThatArrivesOutOfOrderIsDropped() {
        val filter = RecentDuplicateFilter<String>(windowNanos = 100)

        assertFalse(filter.isDuplicate("a", 1_000))
        assertTrue(filter.isDuplicate("a", 950))
    }

    @Test
    fun repeatAfterTheWindowIsANewRecord() {
        val filter = RecentDuplicateFilter<String>(windowNanos = 100)

        assertFalse(filter.isDuplicate("a", 1_000))
        assertFalse(filter.isDuplicate("a", 1_100))
    }

    @Test
    fun filterForgetsTheOldestKeyAboveCapacity() {
        val filter = RecentDuplicateFilter<String>(windowNanos = 1_000, capacity = 2)

        filter.isDuplicate("a", 1)
        filter.isDuplicate("b", 2)
        filter.isDuplicate("c", 3)

        assertFalse(filter.isDuplicate("a", 4))
    }

    @Test
    fun filterRejectsInvalidSettings() {
        assertFailsWith<IllegalArgumentException> { RecentDuplicateFilter<String>(windowNanos = 0) }
        assertFailsWith<IllegalArgumentException> { RecentDuplicateFilter<String>(windowNanos = 1, capacity = 0) }
    }

    @Test
    fun invalidSubscriptionHasNoSlot() {
        assertNull(frameworkSlotOfSubscription(-1))
    }
}
