package dev.nightjar.mast.dal.registry.probe.tier

import dev.nightjar.mast.dal.registry.probe.checks.CheckResult
import dev.nightjar.mast.dal.registry.probe.checks.CheckStatus
import dev.nightjar.mast.dal.registry.probe.checks.OtaLogMode
import dev.nightjar.mast.dal.registry.probe.checks.ProbeCheck
import dev.nightjar.mast.dal.registry.probe.checks.ProbeFacts
import dev.nightjar.mast.dal.registry.probe.checks.ProbeFixtures
import dev.nightjar.mast.dal.registry.probe.checks.ProbeLimit
import dev.nightjar.mast.dal.registry.probe.checks.ProbeReport
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.LoadedProfile
import dev.nightjar.mast.dal.registry.profile.ProfileSelection

/** Reports, selections and an in-memory store for the tier tests. Synthetic values only. */
internal object TierFixtures {
    const val PROFILE_ID: String = "test-maker-tm1"

    /**
     * A report where every check has [default] status, with [overrides] per check. The log mode
     * fact follows the log mode check unless [otaLogMode] is given.
     */
    fun report(
        default: CheckStatus = CheckStatus.SUPPORTED,
        overrides: Map<ProbeCheck, CheckStatus> = emptyMap(),
        otaLogMode: OtaLogMode? = null,
        profileId: String? = PROFILE_ID,
        extBuildId: String? = ProbeFixtures.BUILD_ID,
    ): ProbeReport {
        val checks = ProbeCheck.entries.map { CheckResult(it, overrides[it] ?: default, "evidence ${it.key}", 1) }
        val otaStatus = checks[ProbeCheck.OTA_LOG_MODE.ordinal].status
        val mode = otaLogMode ?: when (otaStatus) {
            CheckStatus.SUPPORTED -> OtaLogMode.PLAINTEXT
            CheckStatus.NOT_SUPPORTED -> OtaLogMode.ENCRYPTED
            else -> OtaLogMode.UNKNOWN
        }
        return ProbeReport(
            startedAtMs = 1_000L,
            durationMs = 5_000L,
            checks = checks,
            facts = ProbeFacts(profileId = profileId, extBuildId = extBuildId, otaLogMode = mode),
            limits = ProbeLimit.from(checks),
            commandsSent = listOf("verno"),
        )
    }

    fun selection(
        profile: DeviceProfile = ProbeFixtures.profile(id = PROFILE_ID),
        origin: ProfileSelection.Origin = ProfileSelection.Origin.MATCHED,
    ): ProfileSelection = ProfileSelection(
        profile = LoadedProfile("devices/$PROFILE_ID.json", profile),
        origin = origin,
        overrideSaved = false,
        problems = emptyList(),
    )
}

/** An in-memory [ProbeRecordStore]. [failReads] and [failWrites] make the calls throw. */
internal class FakeProbeRecordStore(var text: String? = null) : ProbeRecordStore {
    var failReads: Boolean = false
    var failWrites: Boolean = false
    var writes: Int = 0

    override suspend fun read(): String? {
        check(!failReads) { "injected read failure" }
        return text
    }

    override suspend fun write(text: String) {
        check(!failWrites) { "injected write failure" }
        writes++
        this.text = text
    }
}
