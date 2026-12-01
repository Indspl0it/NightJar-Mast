package dev.nightjar.mast.app.wiring.oem

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.oem.oplus.ext.OplusExtension
import dev.nightjar.mast.oem.oplus.ext.OplusProfileFacts
import dev.nightjar.mast.oem.oplus.ext.OplusProfileSource
import dev.nightjar.mast.oem.oplus.keylog.KeyLogTypes
import dev.nightjar.mast.oem.oplus.ril.OplusScenes
import dev.nightjar.mast.portability.Profiles
import org.junit.Test

class OplusSourcesModuleTest {
    private val view = DeviceProfileView(
        profileId = "test-profile",
        manufacturer = "TestMaker",
        model = "TEST-1",
        device = "test",
        sdkInt = 35,
    )

    @Test
    fun `the matched profile is read once`() {
        var reads = 0
        val matched = MatchedDeviceProfile {
            reads++
            null
        }
        assertThat(matched.view).isNull()
        assertThat(matched.profile).isNull()
        assertThat(reads).isEqualTo(1)
    }

    @Test
    fun `a failing profile read counts as no match and is not retried`() {
        var reads = 0
        val matched = MatchedDeviceProfile {
            reads++
            error("unreadable assets")
        }
        assertThat(matched.view).isNull()
        assertThat(matched.view).isNull()
        assertThat(reads).isEqualTo(1)
    }

    @Test
    fun `no matched profile gives no OPLUS facts`() {
        assertThat(oplusFactsOf(null, "test-profile")).isNull()
    }

    @Test
    fun `the reference profile claims only the scene methods and names the redirect scene`() {
        val reference = Profiles.bundled("oneplus13-cph2649").profile

        val facts = oplusFactsOf(reference, reference.profile)!!

        assertThat(facts.subsysMethods).containsExactly("sendSceneMode", "getSceneMode")
        assertThat(OplusScenes.ignoreRedirectScene(facts)).isEqualTo(102)
        assertThat(oplusFactsOf(reference, "another-profile")).isNull()
    }

    @Test
    fun `a generic profile claims no subsys method`() {
        val qualcomm = Profiles.bundled(ProfileIds.GENERIC_QUALCOMM).profile

        val facts = oplusFactsOf(qualcomm, qualcomm.profile)!!

        assertThat(facts.subsysMethods).isEmpty()
        assertThat(facts.sceneIds).isEmpty()
    }

    @Test
    fun `an OPLUS profile activates the extension, so the Health card can show`() {
        val facts = OplusProfileFacts(OplusExtension.VENDOR, KeyLogTypes.NONE)
        val source = OplusProfileSource { id -> facts.takeIf { id == view.profileId } }
        val extension = OplusExtension(source, hooks = null, hookEvents = null, elapsedNanos = { 0L })

        assertThat(extension.matches(view)).isTrue()
        assertThat(extension.active.value).isEqualTo(facts)
    }

    @Test
    fun `a profile of another OEM leaves the extension inactive`() {
        val source = OplusProfileSource { OplusProfileFacts("other", KeyLogTypes.NONE) }
        val extension = OplusExtension(source, hooks = null, hookEvents = null, elapsedNanos = { 0L })

        assertThat(extension.matches(view)).isFalse()
        assertThat(extension.active.value).isNull()
    }
}
