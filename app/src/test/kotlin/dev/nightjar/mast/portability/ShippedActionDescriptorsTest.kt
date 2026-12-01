package dev.nightjar.mast.portability

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.enforcement.descriptor.ActionDescriptorLoader
import dev.nightjar.mast.oem.oplus.pseudocell.OplusPseudoCellAction
import dev.nightjar.mast.oem.oplus.pseudocell.OplusPseudoCellModule
import org.junit.Test
import java.io.File

/**
 * The action descriptors of the whole app, read from every module folder the way the merged app
 * assets list them. The OPLUS actions live in the OEM module, so the count here proves that the
 * move lost none and that the enforcement runtime keeps no OEM action.
 */
class ShippedActionDescriptorsTest {

    private val result by lazy { ActionDescriptorLoader(ShippedFeatures.actionSource()).load() }

    @Test
    fun `every descriptor of every module loads with no problem`() {
        assertThat(result.listingError).isNull()
        assertWithMessage(result.rejected.flatMap { it.messages }.joinToString(separator = "\n"))
            .that(result.rejected)
            .isEmpty()
    }

    @Test
    fun `the descriptor count and the action ids stay the same after the move`() {
        // 26 descriptors stay in the enforcement runtime and 1 lives in the OEM module. The fake base
        // station list is a read feature with no action descriptor.
        assertThat(result.descriptors).hasSize(EXPECTED_DESCRIPTORS)
        assertThat(result.descriptors.map { it.id }.toSet()).hasSize(EXPECTED_DESCRIPTORS)
        assertThat(result.descriptors.map { it.id }).contains("oplus_pseudo_cell")
        assertThat(result.descriptors.map { it.id }).doesNotContain("oplus_fake_bs_list")
    }

    @Test
    fun `the enforcement runtime holds no OPLUS descriptor`() {
        val runtimeDir = File(RepoFiles.find(ShippedFeatures.ACTION_DIRS.first()).path)
        val names = runtimeDir.listFiles().orEmpty().map { it.name }
        assertThat(names.filter { it.startsWith("oplus") }).isEmpty()
        val featureDir = File(RepoFiles.find("core/enforcement/src/main/assets/features").path)
        assertThat(featureDir.listFiles().orEmpty().map { it.name }.filter { it.startsWith("oplus") }).isEmpty()
    }

    @Test
    fun `the pseudo cell plug-in of the OEM module matches its descriptor`() {
        val plugin = OplusPseudoCellModule.oplusPseudoCell()
        val descriptor = checkNotNull(result.descriptor(OplusPseudoCellAction.FEATURE_ID))

        assertThat(plugin.meta.id).isEqualTo(descriptor.id)
        assertThat(plugin.featureId).isEqualTo(descriptor.featureId)
    }

    private companion object {
        const val EXPECTED_DESCRIPTORS = 27
    }
}
