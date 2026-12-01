package dev.nightjar.mast.app.wiring.firewall

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.dal.registry.profile.OemValue
import dev.nightjar.mast.portability.Profiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ProfileTelemetryTargetsTest {
    private val reference = Profiles.bundled("oneplus13-cph2649").profile
    private val qualcomm = Profiles.bundled(ProfileIds.GENERIC_QUALCOMM).profile
    private val aosp = Profiles.bundled(ProfileIds.GENERIC_AOSP).profile

    @Test
    fun `the reference profile lists its telemetry packages and the generic profiles list none`() {
        assertThat(ProfileTelemetryTargets.packagesOf(reference)).isNotEmpty()
        assertThat(ProfileTelemetryTargets.packagesOf(qualcomm)).isEmpty()
        assertThat(ProfileTelemetryTargets.packagesOf(aosp)).isEmpty()
        assertThat(ProfileTelemetryTargets.packagesOf(null)).isEmpty()
    }

    @Test
    fun `installed packages give their app uids and the rest is skipped`() = runTest {
        val profile = reference.copy(
            oem = mapOf(
                "oplus" to mapOf(
                    ProfileTelemetryTargets.ITEM to OemValue.Texts(
                        listOf("com.example.stats", "com.example.system", "com.example.absent", "not a package", "com.example.stats"),
                    ),
                ),
            ),
        )
        val installed = mapOf("com.example.stats" to 10_123, "com.example.system" to 1000)
        val targets = ProfileTelemetryTargets({ profile }, { installed[it] }, Dispatchers.Unconfined)

        assertThat(targets.uids()).containsExactly(10_123)
    }

    @Test
    fun `lists of every oem entry count and id maps are ignored`() {
        val profile = reference.copy(
            oem = mapOf(
                "b" to mapOf(ProfileTelemetryTargets.ITEM to OemValue.Texts(listOf("com.example.two"))),
                "a" to mapOf(
                    ProfileTelemetryTargets.ITEM to OemValue.Texts(listOf("com.example.one")),
                    "keylog_types" to OemValue.Ids(mapOf("x" to 1L)),
                ),
                "c" to mapOf(ProfileTelemetryTargets.ITEM to OemValue.Ids(mapOf("com" to 2L))),
            ),
        )

        assertThat(ProfileTelemetryTargets.packagesOf(profile))
            .containsExactly("com.example.one", "com.example.two").inOrder()
    }

    @Test
    fun `at most the package limit is read`() {
        val many = (0 until 100).map { "com.example.p$it" }
        val profile = reference.copy(oem = mapOf("oplus" to mapOf(ProfileTelemetryTargets.ITEM to OemValue.Texts(many))))

        assertThat(ProfileTelemetryTargets.packagesOf(profile)).hasSize(ProfileTelemetryTargets.MAX_PACKAGES)
    }
}
