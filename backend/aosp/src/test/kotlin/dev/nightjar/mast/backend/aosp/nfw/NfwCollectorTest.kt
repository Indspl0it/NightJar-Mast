package dev.nightjar.mast.backend.aosp.nfw

import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.LocationRequest
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.junit.Test
import java.security.GeneralSecurityException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NfwCollectorTest {
    // A test hasher with the same output form as the store hasher: 32 hex characters.
    private val hasher = RequestorHasher { it.encodeUtf8().sha256().hex().take(32) }
    private val mapper = NfwMapper(hasher)

    @Test
    fun deliveryIsPublishedAsLocationRequestWithSourceNfw() = runTest {
        val source = FakeNfwSource(HookFreeAccess.EXPOSED, listOf(notification()))

        val events = collector(source).events().toList()

        val event = events.single()
        assertEquals(Source.SOURCE_NFW, event.source)
        assertEquals(Confidence.CONFIDENCE_MEDIUM, event.confidence)
        assertEquals("aosp", event.backend)
        assertEquals(-1, event.sim)
        val body = event.location_request!!
        assertEquals(LocationRequest.Protocol.PROTOCOL_SUPL_NI, body.protocol)
        assertEquals(LocationRequest.RequestorType.REQUESTOR_TYPE_CARRIER, body.requestor_type)
        assertTrue(body.responded)
        assertEquals(LocationRequest.LocationGranularity.LOCATION_GRANULARITY_GNSS, body.location_granularity)
    }

    @Test
    fun repeatedReportOfOneDeliveryGivesOneEvent() = runTest {
        val first = notification(elapsedNanos = 1_000_000_000L)
        val repeat = first.copy(elapsedNanos = 1_400_000_000L)
        val later = first.copy(elapsedNanos = 3_000_000_000L)
        val source = FakeNfwSource(HookFreeAccess.EXPOSED, listOf(first, repeat, later))

        val events = collector(source).events().toList()

        assertEquals(2, events.size)
    }

    @Test
    fun differentDeliveriesAreAllPublished() = runTest {
        val first = notification()
        val rejected = first.copy(responseType = NfwNotification.RESPONSE_REJECTED)
        val source = FakeNfwSource(HookFreeAccess.EXPOSED, listOf(first, rejected))

        val events = collector(source).events().toList()

        assertEquals(2, events.size)
        assertFalse(events[1].location_request!!.responded)
    }

    @Test
    fun exposedSourceProvidesTheCapability() = runTest {
        val probe = collector(FakeNfwSource(HookFreeAccess.EXPOSED, emptyList())).probe()

        assertEquals(AvailabilityStatus.AVAILABLE, probe.getValue(NfwCollector.CAPABILITY).status)
    }

    @Test
    fun frameworkSourceOnStockAndroidNeedsLsposed() = runTest {
        val probe = collector(FrameworkNfwSource()).probe()

        val availability = probe.getValue(NfwCollector.CAPABILITY)
        assertEquals(AvailabilityStatus.NEEDS_INSTALL, availability.status)
        assertEquals(CapabilityReasons.NEEDS_LSPOSED, availability.reasonKey)
        assertTrue(collector(FrameworkNfwSource()).events().toList().isEmpty())
    }

    @Test
    fun rawRequestorNeverLeavesTheCollector() = runTest {
        val requestor = "+00 0000 000 4321"
        val source = FakeNfwSource(HookFreeAccess.EXPOSED, listOf(notification(requestorId = requestor)))

        val event = collector(source).events().toList().single()

        val bytes = NormalizedEvent.ADAPTER.encode(event)
        assertTrue(bytes.toByteString().indexOf(requestor.encodeUtf8()) < 0)
        assertEquals("+** **** *** 4321", event.location_request!!.requestor_masked)
        assertEquals(expectedHash(requestor), event.location_request!!.requestor_hash)
    }

    @Test
    fun emergencyDeliveryIsMarkedAsEmergency() {
        val body = mapper.map(notification().copy(inEmergencyMode = true))

        assertTrue(body.emergency)
        assertTrue(body.in_emergency_mode)
    }

    @Test
    fun protocolAndRequestorClassesMap() {
        val controlPlane = mapper.map(
            notification().copy(
                protocolStack = NfwNotification.PROTOCOL_CTRL_PLANE,
                requestor = NfwNotification.REQUESTOR_GNSS_CHIPSET_VENDOR,
                responseType = NfwNotification.RESPONSE_ACCEPTED_NO_LOCATION,
            ),
        )
        val other = mapper.map(
            notification().copy(
                protocolStack = NfwNotification.PROTOCOL_OTHER,
                requestor = NfwNotification.REQUESTOR_OTHER,
            ),
        )

        assertEquals(LocationRequest.Protocol.PROTOCOL_CP_OTHER, controlPlane.protocol)
        assertEquals(LocationRequest.RequestorType.REQUESTOR_TYPE_OEM, controlPlane.requestor_type)
        assertFalse(controlPlane.responded)
        assertEquals(LocationRequest.LocationGranularity.LOCATION_GRANULARITY_NONE, controlPlane.location_granularity)
        assertEquals(LocationRequest.Protocol.PROTOCOL_NFW_UNSPECIFIED, other.protocol)
        assertEquals(LocationRequest.RequestorType.REQUESTOR_TYPE_UNSPECIFIED, other.requestor_type)
    }

    @Test
    fun missingRequestorFallsBackToTheProxyPackage() {
        val body = mapper.map(notification(requestorId = "  "))

        assertEquals("com.example.proxy", body.requestor_masked)
        assertEquals(expectedHash("com.example.proxy"), body.requestor_hash)
    }

    @Test
    fun deliveryWithoutAnyRequestorHasNoHash() {
        val body = mapper.map(notification(requestorId = null).copy(proxyAppPackage = null))

        assertEquals("", body.requestor_masked)
        assertEquals(null, body.requestor_hash)
    }

    @Test
    fun failingHasherGivesNoHashAndTheEventIsStillPublished() = runTest {
        val failing = NfwMapper { throw IllegalStateException("secret not ready") }
        val source = FakeNfwSource(
            HookFreeAccess.EXPOSED,
            listOf(notification(), notification(elapsedNanos = 9_000_000_000L)),
        )
        var seq = 0L
        val stamper = EventStamper(Source.SOURCE_NFW, { ++seq }, { 1L }, { 2L })

        val events = NfwCollector(source, failing, stamper).events().toList()

        assertEquals(2, events.size)
        assertEquals(null, events[0].location_request!!.requestor_hash)
    }

    @Test
    fun hasherWithSecurityErrorOrWrongOutputGivesNoHash() {
        val securityError = NfwMapper { throw GeneralSecurityException("no key") }
        val shortHash = NfwMapper { "abc" }
        val notHex = NfwMapper { "z".repeat(32) }

        listOf(securityError, shortHash, notHex).forEach {
            assertEquals(null, it.map(notification()).requestor_hash)
        }
    }

    private fun expectedHash(requestor: String) =
        IdHash(value_ = requestor.encodeUtf8().sha256().hex().take(32).decodeHex())

    private fun collector(source: NfwSource): NfwCollector {
        var seq = 0L
        return NfwCollector(source, mapper, EventStamper(Source.SOURCE_NFW, { ++seq }, { 1L }, { 2L }))
    }

    private fun notification(
        requestorId: String? = "carrier.example",
        elapsedNanos: Long = 1_000L,
    ) = NfwNotification(
        proxyAppPackage = "com.example.proxy",
        protocolStack = NfwNotification.PROTOCOL_SUPL,
        otherProtocolStackName = null,
        requestor = NfwNotification.REQUESTOR_CARRIER,
        requestorId = requestorId,
        responseType = NfwNotification.RESPONSE_ACCEPTED_LOCATION_PROVIDED,
        inEmergencyMode = false,
        cachedLocation = false,
        elapsedNanos = elapsedNanos,
    )

    private class FakeNfwSource(
        private val access: HookFreeAccess,
        private val items: List<NfwNotification>,
    ) : NfwSource {
        override suspend fun probe(): HookFreeAccess = access

        override fun notifications(): Flow<NfwNotification> = items.asFlow()
    }
}
