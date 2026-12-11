package dev.nightjar.mast.backend.iradio3.probe

import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class Hal3ProbeTest {

    /** Answers each getter from [answers]: a Boolean, or an exception to throw. */
    internal class FakeSurface(
        private val answers: Map<Hal3Api, Any> = emptyMap(),
        private val version: () -> Pair<Int, Int>? = { 2 to 2 },
    ) : Hal3ApiSurface {
        val reads = mutableListOf<Hal3Api>()

        override fun networkHalVersion(): Pair<Int, Int>? = version()

        override fun read(api: Hal3Api): Boolean {
            check(!api.setter) { "A setter was called" }
            reads += api
            return when (val answer = answers[api] ?: true) {
                is Boolean -> answer
                is Exception -> throw answer
                else -> error("Bad test answer")
            }
        }
    }

    private fun unsupported() = UnsupportedOperationException("unsupported by modem")

    @Test
    fun referenceDeviceModemRefusalGivesUnavailableWithThePhoneMakerReason() = runTest {
        // Recorded on the reference phone: both transparency getters throw, because the modem
        // refused the feature at boot. No setter was called.
        val surface = FakeSurface(
            mapOf(
                Hal3Api.IDENTIFIER_DISCLOSURE_GET to unsupported(),
                Hal3Api.NULL_CIPHER_NOTIFICATIONS_GET to unsupported(),
            ),
        )

        val report = Hal3Probe(surface, UnconfinedTestDispatcher(testScheduler)).run()
        val availability = hal3ObservationAvailability(report, routeAvailable = false)

        assertEquals(ApiResult.Throws("UnsupportedOperationException"), report.resultOf(Hal3Api.IDENTIFIER_DISCLOSURE_SET))
        assertEquals(ApiResult.Throws("UnsupportedOperationException"), report.resultOf(Hal3Api.NULL_CIPHER_NOTIFICATIONS_SET))
        for (capability in Hal3Capabilities.OBSERVATION.keys) {
            assertEquals(AvailabilityStatus.UNAVAILABLE, availability.getValue(capability).status)
            assertEquals(REASON_FEATURE_OFF_BY_PHONE_MAKER, availability.getValue(capability).reasonKey)
        }
    }

    @Test
    fun probeCallsOnlyGettersAndEachOnce() = runTest {
        val surface = FakeSurface()

        val report = Hal3Probe(surface, UnconfinedTestDispatcher(testScheduler)).run()

        assertEquals(Hal3Api.entries.filter { !it.setter }, surface.reads)
        assertEquals(Hal3Api.entries.toSet(), report.results.keys)
        assertEquals(ApiResult.NotCalled, report.resultOf(Hal3Api.NULL_CIPHER_AND_INTEGRITY_SET))
        assertEquals(2 to 2, report.networkHalVersion)
    }

    @Test
    fun getterAnswersAreRecorded() = runTest {
        val surface = FakeSurface(
            mapOf(
                Hal3Api.N1_MODE_GET to false,
                Hal3Api.NULL_CIPHER_AND_INTEGRITY_GET to true,
                Hal3Api.IDENTIFIER_DISCLOSURE_GET to SecurityException("no permission"),
            ),
        )

        val report = Hal3Probe(surface, UnconfinedTestDispatcher(testScheduler)).run()

        assertEquals(ApiResult.ReturnsDisabled, report.resultOf(Hal3Api.N1_MODE_GET))
        assertEquals(ApiResult.Works, report.resultOf(Hal3Api.NULL_CIPHER_AND_INTEGRITY_GET))
        assertEquals(ApiResult.Throws("SecurityException"), report.resultOf(Hal3Api.IDENTIFIER_DISCLOSURE_GET))
        assertEquals(ApiResult.Throws("SecurityException"), report.resultOf(Hal3Api.IDENTIFIER_DISCLOSURE_SET))
    }

    @Test
    fun recordedExceptionKeepsNoMessage() = runTest {
        val surface = FakeSurface(mapOf(Hal3Api.N1_MODE_GET to IllegalStateException("PLMN 00101 detail")))

        val report = Hal3Probe(surface, UnconfinedTestDispatcher(testScheduler)).run()

        assertEquals(ApiResult.Throws("IllegalStateException"), report.resultOf(Hal3Api.N1_MODE_GET))
        assertTrue("00101" !in report.toString())
    }

    @Test
    fun failingVersionReadGivesUnknownVersion() = runTest {
        val surface = FakeSurface(version = { throw IllegalStateException("binder") })

        assertNull(Hal3Probe(surface, UnconfinedTestDispatcher(testScheduler)).run().networkHalVersion)
    }

    @Test
    fun workingGetterNeedsARouteToBeAvailable() {
        val report = reportWith(Hal3Api.NULL_CIPHER_NOTIFICATIONS_GET to ApiResult.Works)
        val capability = Hal3Capabilities.SECURITY_ALGORITHMS

        assertEquals(AvailabilityStatus.AVAILABLE, hal3ObservationAvailability(report, true).getValue(capability).status)
        val noRoute = hal3ObservationAvailability(report, false).getValue(capability)
        assertEquals(AvailabilityStatus.NEEDS_INSTALL, noRoute.status)
        assertEquals(CapabilityReasons.NEEDS_LSPOSED, noRoute.reasonKey)
        assertEquals(InstallLevel.L3, noRoute.requiredLevel)
        assertEquals(AvailabilityStatus.UNVERIFIED, hal3ObservationAvailability(report, null).getValue(capability).status)
    }

    @Test
    fun eachGetterResultMapsToAnAvailability() {
        val capability = Hal3Capabilities.IDENTIFIER_DISCLOSURE
        fun statusFor(result: ApiResult) =
            hal3ObservationAvailability(reportWith(Hal3Api.IDENTIFIER_DISCLOSURE_GET to result), true).getValue(capability)

        assertEquals(AvailabilityStatus.UNAVAILABLE, statusFor(ApiResult.ReturnsDisabled).status)
        val security = statusFor(ApiResult.Throws(Hal3Exceptions.SECURITY))
        assertEquals(AvailabilityStatus.NEEDS_INSTALL, security.status)
        assertEquals(CapabilityReasons.NEEDS_BOOT_MODULE, security.reasonKey)
        assertEquals(InstallLevel.L2, security.requiredLevel)
        assertEquals(AvailabilityStatus.UNAVAILABLE, statusFor(ApiResult.Throws(Hal3Exceptions.NO_SUCH_METHOD)).status)
        assertEquals(AvailabilityStatus.UNVERIFIED, statusFor(ApiResult.Throws("IllegalStateException")).status)
    }

    @Test
    fun noReportIsNotProbed() {
        val availability = hal3ObservationAvailability(null, true)

        assertTrue(availability.values.all { it.reasonKey == CapabilityReasons.NOT_PROBED })
        assertTrue(hal3ControlAvailability(null).values.all { it.status == AvailabilityStatus.UNVERIFIED })
    }

    @Test
    fun controlsAreNeverAvailableFromTheProbe() {
        val working = hal3ControlAvailability(reportWith())
        assertTrue(working.values.all { it.status == AvailabilityStatus.UNVERIFIED })
        // The control needs root only: the catalog level of the capability, not the boot module.
        assertEquals(InstallLevel.L1, working.getValue(Hal3Capabilities.REQUIRE_CIPHER).requiredLevel)

        val refused = hal3ControlAvailability(
            reportWith(Hal3Api.NULL_CIPHER_AND_INTEGRITY_GET to ApiResult.Throws(Hal3Exceptions.UNSUPPORTED)),
        )
        assertEquals(AvailabilityStatus.UNAVAILABLE, refused.getValue(Hal3Capabilities.REQUIRE_CIPHER).status)
    }

    @Test
    fun reportNeedsEveryApi() {
        assertFailsWith<IllegalArgumentException> {
            Hal3ProbeReport(null, mapOf(Hal3Api.N1_MODE_GET to ApiResult.Works))
        }
    }

    @Test
    fun capabilitiesAreCatalogIds() {
        val all = Hal3Capabilities.OBSERVATION.keys + Hal3Capabilities.CONTROL.keys
        assertTrue(all.all { it in dev.nightjar.mast.dal.api.capability.CapabilityCatalog })
    }

    companion object {
        /** A report where every getter works and every setter was not called, with [overrides]. */
        internal fun reportWith(vararg overrides: Pair<Hal3Api, ApiResult>): Hal3ProbeReport {
            val results = Hal3Api.entries.associateWith { if (it.setter) ApiResult.NotCalled else ApiResult.Works }.toMutableMap()
            results.putAll(overrides)
            return Hal3ProbeReport(2 to 2, results)
        }
    }
}
