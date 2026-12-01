package dev.nightjar.mast.core.api.fakes.service

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.control.BridgeControl
import dev.nightjar.mast.core.api.service.control.EnforcementControl
import dev.nightjar.mast.core.api.service.control.Notifier
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.core.api.service.detection.BaselineQuery
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.core.api.service.detection.ContextService
import dev.nightjar.mast.core.api.service.detection.CorrelationRule
import dev.nightjar.mast.core.api.service.detection.FindingSink
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.IncidentFeed
import dev.nightjar.mast.core.api.service.detection.ProbeOutcome
import dev.nightjar.mast.core.api.service.detection.ProbeService
import dev.nightjar.mast.core.api.service.detection.RecorderControl
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.service.platform.DownloadRefuseReason
import dev.nightjar.mast.core.api.service.platform.DownloadRequest
import dev.nightjar.mast.core.api.service.platform.DownloadResult
import dev.nightjar.mast.core.api.service.platform.Downloader
import dev.nightjar.mast.core.api.service.platform.ExportFormat
import dev.nightjar.mast.core.api.service.platform.Exporter
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.core.api.service.platform.SignedDataVerifier
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The contract checks that every service fake must pass. */
class ServiceFakeContractTest {
    @get:Rule
    val tmp = TemporaryFolder()

    // ---- Every interface has a fake ----------------------------------------------------------

    @Test
    fun everyServiceInterfaceHasAFake() {
        // Each line compiles only when the fake implements the interface.
        val capabilityRegistry: CapabilityRegistry = FakeCapabilityRegistry()
        val probeService: ProbeService = FakeProbeService { ProbeOutcome(true, null, emptySet(), emptyList(), 0, 0) }
        val contextService: ContextService = FakeContextService()
        val baselineQuery: BaselineQuery = FakeBaselineQuery()
        val findingSink: FindingSink = FakeFindingSink()
        val incidentFeed: IncidentFeed = FakeIncidentFeed()
        val correlationRule: CorrelationRule = FakeCorrelationRule()
        val healthRegistry: HealthRegistry = FakeHealthRegistry()
        val recorderControl: RecorderControl = FakeRecorderControl()
        val policyEngine: PolicyEngineApi = FakePolicyEngine()
        val reconciler: ReconcilerApi = FakeReconciler()
        val enforcementControl: EnforcementControl = FakeEnforcementControl()
        val notifier: Notifier = FakeNotifier()
        val bridgeControl: BridgeControl = FakeBridgeControl()
        val exporter: Exporter = FakeExporter()
        val exportFormat: ExportFormat = FakeExportFormat()
        val downloader: Downloader = FakeDownloader(setOf("example.org"))
        val preferenceStore: PreferenceStore = FakePreferenceStore()
        val clock: Clock = FakeClock()
        val verifier: SignedDataVerifier = FakeSignedDataVerifier()
        val fakes = listOf(
            capabilityRegistry, probeService, contextService, baselineQuery, findingSink, incidentFeed,
            correlationRule, healthRegistry, recorderControl, policyEngine, reconciler,
            enforcementControl, notifier, bridgeControl, exporter, exportFormat, downloader, preferenceStore,
            clock, verifier,
        )
        assertThat(fakes.map { it::class }.toSet()).hasSize(20)
    }

    // ---- The downloader refuses hosts outside the allow-list and logs it ---------------------

    private fun request(url: String) = DownloadRequest(
        url = url,
        jobId = "job-1",
        purpose = "region",
        destination = tmp.root.resolve("out.bin"),
        maxBytes = 1_000,
    )

    @Test
    fun aHostOutsideTheAllowListIsRefusedWithoutAConnectionAndLogged() = runTest {
        val downloader = FakeDownloader(setOf("Data.Example.org"))

        for (url in listOf("https://evil.example.net/a", "https://sub.data.example.org/a", "https://example.org/a")) {
            assertThat(downloader.fetch(request(url))).isEqualTo(DownloadResult.Refused(DownloadRefuseReason.HOST_NOT_ALLOWED))
        }

        assertThat(downloader.connections).isEqualTo(0)
        assertThat(downloader.logEntries).hasSize(3)
        assertThat(downloader.logEntries.map { it.blockedReason }.toSet()).containsExactly("host_not_allowed")
        assertThat(downloader.logEntries.first().host).isEqualTo("evil.example.net")
        assertThat(tmp.root.resolve("out.bin").exists()).isFalse()
    }

    @Test
    fun theHostMatchIgnoresCase() = runTest {
        val downloader = FakeDownloader(setOf("Data.Example.org"))
        downloader.respond("https://DATA.example.ORG/a", FakeResponse.Body(byteArrayOf(1)))

        assertThat(downloader.allowList()).containsExactly("data.example.org")
        assertThat(downloader.fetch(request("https://DATA.example.ORG/a"))).isInstanceOf(DownloadResult.Done::class.java)
    }

    @Test
    fun aNonHttpsAddressIsRefusedAndLogged() = runTest {
        val downloader = FakeDownloader(setOf("data.example.org"))

        for (url in listOf("http://data.example.org/a", "ftp://data.example.org/a", "not a url", "https:///a")) {
            assertThat(downloader.fetch(request(url))).isEqualTo(DownloadResult.Refused(DownloadRefuseReason.NOT_HTTPS))
        }
        assertThat(downloader.connections).isEqualTo(0)
        assertThat(downloader.logEntries.map { it.blockedReason }.toSet()).containsExactly("not_https")
    }

    @Test
    fun downloadsOffRefusesAllowedHostsToo() = runTest {
        val downloader = FakeDownloader(setOf("data.example.org"))
        downloader.downloadsAllowed = false

        assertThat(downloader.fetch(request("https://data.example.org/a")))
            .isEqualTo(DownloadResult.Refused(DownloadRefuseReason.NOT_ALLOWED_NOW))
        assertThat(downloader.connections).isEqualTo(0)
    }

    @Test
    fun theLogFlowEmitsRefusedAndCompletedRequests() = runTest {
        val downloader = FakeDownloader(setOf("data.example.org"))
        downloader.respond("https://data.example.org/a", FakeResponse.Body(byteArrayOf(1, 2)))
        downloader.fetch(request("https://other.example.org/a"))

        downloader.log().test {
            assertThat(awaitItem().blockedReason).isEqualTo("host_not_allowed")
            downloader.fetch(request("https://data.example.org/a"))
            val entry = awaitItem()
            assertThat(entry.status).isEqualTo(200)
            assertThat(entry.bytesIn).isEqualTo(2L)
            assertThat(entry.blockedReason).isNull()
            assertThat(entry.path).isEqualTo("/a")
        }
    }
}
