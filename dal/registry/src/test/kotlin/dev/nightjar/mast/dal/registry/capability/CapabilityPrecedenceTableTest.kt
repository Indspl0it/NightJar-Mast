package dev.nightjar.mast.dal.registry.capability

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence.DECLARED
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence.PROBED
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus.AVAILABLE
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus.DEGRADED
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus.NEEDS_INSTALL
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus.UNAVAILABLE
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus.UNVERIFIED
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.FAKE_BS_EVENT
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.GPS_OVERLAY
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.NTN_CELL
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.ROOT
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.SERVING
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.SIB_CONTENT
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.avail
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.backend
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.inputs
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.meta
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.oem
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.profile
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** One row of the precedence table: the inputs, the capability to check and the expected result. */
internal data class PrecedenceCase(
    val name: String,
    val inputs: MergeInputs,
    val id: CapabilityId,
    val status: AvailabilityStatus,
    val reason: String,
    val providedBy: String? = null,
    val fallbacks: List<String> = emptyList(),
    val level: InstallLevel? = null,
    val decidedBy: DecisionSource,
) {
    override fun toString(): String = name
}

/**
 * The merge precedence as a table. Each row merges its inputs and checks status, reason key,
 * provider, fallbacks, required level and the deciding input of one capability.
 */
@RunWith(Parameterized::class)
internal class CapabilityPrecedenceTableTest(private val case: PrecedenceCase) {

    @Test
    fun mergeGivesTheExpectedRow() {
        val merged = CapabilityMerger.merge(case.inputs).availability[case.id]
        assertThat(merged).isNotNull()
        checkNotNull(merged)
        assertThat(merged.status).isEqualTo(case.status)
        assertThat(merged.availability.reasonKey).isEqualTo(case.reason)
        assertThat(merged.providedBy).isEqualTo(case.providedBy)
        assertThat(merged.fallbacks).containsExactlyElementsIn(case.fallbacks).inOrder()
        assertThat(merged.availability.requiredLevel).isEqualTo(case.level)
        assertThat(merged.decidedBy).isEqualTo(case.decidedBy)
    }

    @Test
    fun aProviderIsNamedOnlyForAUsableStatus() {
        val merged = checkNotNull(CapabilityMerger.merge(case.inputs).availability[case.id])
        if (!merged.isUsable) {
            assertThat(merged.providedBy).isNull()
            assertThat(merged.fallbacks).isEmpty()
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): List<Array<Any>> = PrecedenceTable.cases.map { arrayOf<Any>(it) }
    }
}

/** The rows. Unless a row says otherwise, everything is installed and the hook is loaded. */
internal object PrecedenceTable {
    private const val IRADIO = "iradio_api"

    val cases: List<PrecedenceCase> = listOf(
        PrecedenceCase(
            name = "no input mentions a capability: unavailable, not provided",
            inputs = inputs(),
            id = SERVING,
            status = UNAVAILABLE,
            reason = MergeReasons.NOT_PROVIDED,
            decidedBy = DecisionSource.CATALOG,
        ),
        PrecedenceCase(
            name = "future capability with no input: unavailable, future standard",
            inputs = inputs(),
            id = NTN_CELL,
            status = UNAVAILABLE,
            reason = CapabilityReasons.FUTURE_STANDARD,
            decidedBy = DecisionSource.CATALOG,
        ),
        PrecedenceCase(
            name = "one backend probes available",
            inputs = inputs(backend("bridge", SERVING to avail(AVAILABLE))),
            id = SERVING,
            status = AVAILABLE,
            reason = MergeReasons.AVAILABLE,
            providedBy = "bridge",
            decidedBy = DecisionSource.BACKEND,
        ),
        PrecedenceCase(
            name = "profile declares unavailable: beats a declared backend",
            inputs = inputs(
                backend("bridge", SERVING to avail(AVAILABLE, DECLARED)),
                profile = profile(SERVING to avail(UNAVAILABLE, DECLARED)),
            ),
            id = SERVING,
            status = UNAVAILABLE,
            reason = MergeReasons.UNAVAILABLE,
            decidedBy = DecisionSource.PROFILE,
        ),
        PrecedenceCase(
            name = "failed runtime probe overrides profile and backend",
            inputs = inputs(
                backend("bridge", SERVING to avail(AVAILABLE)),
                profile = profile(SERVING to avail(AVAILABLE, DECLARED)),
                runtime = mapOf(SERVING to RuntimeProbe(IRADIO, ProbeOutcome.Failed("cap_reason_iradio_threw"))),
            ),
            id = SERVING,
            status = UNAVAILABLE,
            reason = "cap_reason_iradio_threw",
            decidedBy = DecisionSource.RUNTIME_PROBE,
        ),
        PrecedenceCase(
            name = "failed runtime probe with an invalid reason uses probe failed",
            inputs = inputs(
                backend("bridge", SERVING to avail(AVAILABLE)),
                runtime = mapOf(SERVING to RuntimeProbe(IRADIO, ProbeOutcome.Failed("Not A Key!"))),
            ),
            id = SERVING,
            status = UNAVAILABLE,
            reason = MergeReasons.PROBE_FAILED,
            decidedBy = DecisionSource.RUNTIME_PROBE,
        ),
        PrecedenceCase(
            name = "OEM capability with the hook not loaded needs level L3",
            inputs = inputs(
                oem("oplus", FAKE_BS_EVENT to avail(AVAILABLE)),
                install = InstallState(InstallLevel.L3, hookLoaded = false),
            ),
            id = FAKE_BS_EVENT,
            status = NEEDS_INSTALL,
            reason = CapabilityReasons.NEEDS_LSPOSED,
            level = InstallLevel.L3,
            decidedBy = DecisionSource.LSPOSED_HOOK,
        ),
        PrecedenceCase(
            name = "OEM capability with the hook loaded comes from the extension",
            inputs = inputs(oem("oplus", FAKE_BS_EVENT to avail(AVAILABLE))),
            id = FAKE_BS_EVENT,
            status = AVAILABLE,
            reason = MergeReasons.AVAILABLE,
            providedBy = "oplus",
            decidedBy = DecisionSource.OEM_EXTENSION,
        ),
        PrecedenceCase(
            name = "provided without a claim reads unverified",
            inputs = inputs(oem("oplus", provides = setOf(FAKE_BS_EVENT))),
            id = FAKE_BS_EVENT,
            status = UNVERIFIED,
            reason = CapabilityReasons.UNVERIFIED,
            decidedBy = DecisionSource.OEM_EXTENSION,
        ),
        PrecedenceCase(
            name = "two providers: higher confidence provides, the other is the fallback",
            inputs = inputs(
                backend("alpha", SERVING to avail(AVAILABLE, DECLARED)),
                backend("zeta", SERVING to avail(AVAILABLE, PROBED)),
            ),
            id = SERVING,
            status = AVAILABLE,
            reason = MergeReasons.AVAILABLE,
            providedBy = "zeta",
            fallbacks = listOf("alpha"),
            decidedBy = DecisionSource.BACKEND,
        ),
        PrecedenceCase(
            name = "two providers in the other input order give the same row",
            inputs = inputs(
                backend("zeta", SERVING to avail(AVAILABLE, PROBED)),
                backend("alpha", SERVING to avail(AVAILABLE, DECLARED)),
            ),
            id = SERVING,
            status = AVAILABLE,
            reason = MergeReasons.AVAILABLE,
            providedBy = "zeta",
            fallbacks = listOf("alpha"),
            decidedBy = DecisionSource.BACKEND,
        ),
        PrecedenceCase(
            name = "equal confidence: available before degraded",
            inputs = inputs(
                backend("alpha", SERVING to avail(DEGRADED)),
                backend("zeta", SERVING to avail(AVAILABLE)),
            ),
            id = SERVING,
            status = AVAILABLE,
            reason = MergeReasons.AVAILABLE,
            providedBy = "zeta",
            fallbacks = listOf("alpha"),
            decidedBy = DecisionSource.BACKEND,
        ),
        PrecedenceCase(
            name = "equal claims: the name decides",
            inputs = inputs(
                backend("zeta", SERVING to avail(AVAILABLE)),
                backend("alpha", SERVING to avail(AVAILABLE)),
            ),
            id = SERVING,
            status = AVAILABLE,
            reason = MergeReasons.AVAILABLE,
            providedBy = "alpha",
            fallbacks = listOf("zeta"),
            decidedBy = DecisionSource.BACKEND,
        ),
        PrecedenceCase(
            name = "an unusable claim of higher confidence does not hide a usable provider",
            inputs = inputs(
                backend("alpha", SERVING to avail(UNAVAILABLE, PROBED)),
                backend("zeta", SERVING to avail(AVAILABLE, DECLARED)),
            ),
            id = SERVING,
            status = AVAILABLE,
            reason = MergeReasons.AVAILABLE,
            providedBy = "zeta",
            decidedBy = DecisionSource.BACKEND,
        ),
        PrecedenceCase(
            name = "no usable claim: the most confident claim decides",
            inputs = inputs(
                backend("alpha", SERVING to avail(UNAVAILABLE, DECLARED)),
                backend("zeta", SERVING to avail(UNVERIFIED, PROBED)),
            ),
            id = SERVING,
            status = UNVERIFIED,
            reason = CapabilityReasons.UNVERIFIED,
            decidedBy = DecisionSource.BACKEND,
        ),
        PrecedenceCase(
            name = "no usable claim and equal confidence: the most restrictive decides",
            inputs = inputs(
                backend("alpha", SERVING to avail(UNVERIFIED)),
                backend("zeta", SERVING to avail(UNAVAILABLE)),
            ),
            id = SERVING,
            status = UNAVAILABLE,
            reason = MergeReasons.UNAVAILABLE,
            decidedBy = DecisionSource.BACKEND,
        ),
        PrecedenceCase(
            name = "degraded runtime probe restricts an available backend",
            inputs = inputs(
                backend("bridge", SERVING to avail(AVAILABLE)),
                runtime = mapOf(SERVING to RuntimeProbe(IRADIO, ProbeOutcome.Degraded("cap_reason_one_sim_only"))),
            ),
            id = SERVING,
            status = DEGRADED,
            reason = "cap_reason_one_sim_only",
            providedBy = "bridge",
            decidedBy = DecisionSource.RUNTIME_PROBE,
        ),
        PrecedenceCase(
            name = "inconclusive runtime probe makes an available backend unverified",
            inputs = inputs(
                backend("bridge", SERVING to avail(AVAILABLE)),
                runtime = mapOf(SERVING to RuntimeProbe(IRADIO, ProbeOutcome.Inconclusive(""))),
            ),
            id = SERVING,
            status = UNVERIFIED,
            reason = MergeReasons.PROBE_INCONCLUSIVE,
            decidedBy = DecisionSource.RUNTIME_PROBE,
        ),
        PrecedenceCase(
            name = "passed runtime probe alone supplies the capability",
            inputs = inputs(runtime = mapOf(ROOT to RuntimeProbe("su_check", ProbeOutcome.Passed))),
            id = ROOT,
            status = AVAILABLE,
            reason = MergeReasons.AVAILABLE,
            providedBy = "su_check",
            decidedBy = DecisionSource.RUNTIME_PROBE,
        ),
        PrecedenceCase(
            name = "degraded runtime probe alone supplies a degraded capability",
            inputs = inputs(
                runtime = mapOf(ROOT to RuntimeProbe("su_check", ProbeOutcome.Degraded("cap_reason_slow_root"))),
            ),
            id = ROOT,
            status = DEGRADED,
            reason = "cap_reason_slow_root",
            providedBy = "su_check",
            decidedBy = DecisionSource.RUNTIME_PROBE,
        ),
        PrecedenceCase(
            name = "install level below the need: needs install",
            inputs = inputs(
                backend("bridge", GPS_OVERLAY to avail(AVAILABLE)),
                install = InstallState(InstallLevel.L1, hookLoaded = false),
            ),
            id = GPS_OVERLAY,
            status = NEEDS_INSTALL,
            reason = CapabilityReasons.NEEDS_BOOT_MODULE,
            level = InstallLevel.L2,
            decidedBy = DecisionSource.INSTALL_LEVEL,
        ),
        PrecedenceCase(
            name = "unknown install level never reads available",
            inputs = inputs(
                backend("bridge", SERVING to avail(AVAILABLE)),
                install = InstallState(level = null, hookLoaded = false),
            ),
            id = SERVING,
            status = UNVERIFIED,
            reason = MergeReasons.INSTALL_LEVEL_UNKNOWN,
            level = InstallLevel.L1,
            decidedBy = DecisionSource.INSTALL_LEVEL,
        ),
        PrecedenceCase(
            name = "plug-in outside the core API range is not merged",
            inputs = inputs(backend("future_bridge", SERVING to avail(AVAILABLE), apiLevels = 2..3)),
            id = SERVING,
            status = UNAVAILABLE,
            reason = MergeReasons.NOT_PROVIDED,
            decidedBy = DecisionSource.CATALOG,
        ),
        PrecedenceCase(
            name = "claim outside the provides list is ignored",
            inputs = inputs(
                ProviderInput(meta("bridge", emptySet()), ProviderKind.BACKEND, mapOf(SERVING to avail(AVAILABLE))),
            ),
            id = SERVING,
            status = UNAVAILABLE,
            reason = MergeReasons.NOT_PROVIDED,
            decidedBy = DecisionSource.CATALOG,
        ),
        PrecedenceCase(
            name = "inactive extension is not merged",
            inputs = inputs(oem("other_maker", FAKE_BS_EVENT to avail(AVAILABLE), active = false)),
            id = FAKE_BS_EVENT,
            status = UNAVAILABLE,
            reason = MergeReasons.NOT_PROVIDED,
            decidedBy = DecisionSource.CATALOG,
        ),
        PrecedenceCase(
            name = "profile declaration alone reads at best unverified",
            inputs = inputs(profile = profile(SERVING to avail(AVAILABLE, DECLARED))),
            id = SERVING,
            status = UNVERIFIED,
            reason = CapabilityReasons.UNVERIFIED,
            decidedBy = DecisionSource.PROFILE,
        ),
        PrecedenceCase(
            name = "profile declares degraded: restricts an available backend",
            inputs = inputs(
                backend("bridge", SERVING to avail(AVAILABLE)),
                profile = profile(SERVING to avail(DEGRADED, DECLARED)),
            ),
            id = SERVING,
            status = DEGRADED,
            reason = MergeReasons.DEGRADED,
            providedBy = "bridge",
            decidedBy = DecisionSource.PROFILE,
        ),
        PrecedenceCase(
            name = "encrypted modem logs: a plain-log capability is unavailable",
            inputs = inputs(
                backend("bridge", SIB_CONTENT to avail(AVAILABLE)),
                profile = profile(
                    SIB_CONTENT to avail(UNAVAILABLE, DECLARED, reason = CapabilityReasons.T2_ONLY),
                ),
            ),
            id = SIB_CONTENT,
            status = UNAVAILABLE,
            reason = CapabilityReasons.T2_ONLY,
            decidedBy = DecisionSource.PROFILE,
        ),
        PrecedenceCase(
            name = "duplicate plug-in name: the higher version is used",
            inputs = inputs(
                backend("bridge", SERVING to avail(UNAVAILABLE), version = 1),
                backend("bridge", SERVING to avail(AVAILABLE), version = 2),
            ),
            id = SERVING,
            status = AVAILABLE,
            reason = MergeReasons.AVAILABLE,
            providedBy = "bridge",
            decidedBy = DecisionSource.BACKEND,
        ),
        PrecedenceCase(
            name = "duplicate plug-in name and version: every copy is ignored",
            inputs = inputs(
                backend("bridge", SERVING to avail(AVAILABLE)),
                backend("bridge", SERVING to avail(AVAILABLE)),
            ),
            id = SERVING,
            status = UNAVAILABLE,
            reason = MergeReasons.NOT_PROVIDED,
            decidedBy = DecisionSource.CATALOG,
        ),
        PrecedenceCase(
            name = "needs-install claim without a level gets the catalog level",
            inputs = inputs(backend("bridge", GPS_OVERLAY to avail(NEEDS_INSTALL))),
            id = GPS_OVERLAY,
            status = NEEDS_INSTALL,
            reason = CapabilityReasons.NEEDS_BOOT_MODULE,
            level = InstallLevel.L2,
            decidedBy = DecisionSource.BACKEND,
        ),
        PrecedenceCase(
            name = "claim with an invalid reason key gets the default key of its status",
            inputs = inputs(backend("bridge", SERVING to avail(DEGRADED, reason = "  "))),
            id = SERVING,
            status = DEGRADED,
            reason = MergeReasons.DEGRADED,
            providedBy = "bridge",
            decidedBy = DecisionSource.BACKEND,
        ),
    )
}

/** Checks on the table itself. */
internal class PrecedenceTableShapeTest {
    @Test
    fun theTableHasAtLeastTwentyDistinctRows() {
        val names = PrecedenceTable.cases.map { it.name }
        assertThat(names.size).isAtLeast(20)
        assertThat(names.toSet()).hasSize(names.size)
    }
}
