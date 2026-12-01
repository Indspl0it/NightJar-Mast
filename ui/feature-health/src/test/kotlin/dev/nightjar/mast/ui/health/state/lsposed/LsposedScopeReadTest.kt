package dev.nightjar.mast.ui.health.state.lsposed

import android.content.Context
import android.content.res.Resources
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The scope read of the LSPosed guide: the manifest entry and the string array it points at. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LsposedScopeReadTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun withMetaData(meta: Bundle?) {
        val info = shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName)
        info.applicationInfo!!.metaData = meta
    }

    @Test
    fun aResourceReferenceInTheManifestGivesItsId() {
        withMetaData(Bundle().apply { putInt("xposedscope", 0x7f030001) })

        assertThat(scopeResourceId(context.packageManager, context.packageName)).isEqualTo(0x7f030001)
    }

    @Test
    fun anAbsentEntryGivesNoId() {
        withMetaData(Bundle().apply { putString("other", "value") })

        assertThat(scopeResourceId(context.packageManager, context.packageName)).isNull()
    }

    @Test
    fun noMetaDataAtAllGivesNoId() {
        withMetaData(null)

        assertThat(scopeResourceId(context.packageManager, context.packageName)).isNull()
    }

    @Test
    fun anEntryThatIsNotAResourceReferenceGivesNoId() {
        withMetaData(Bundle().apply { putString("xposedscope", "com.example.phone") })

        assertThat(scopeResourceId(context.packageManager, context.packageName)).isNull()
    }

    @Test
    fun anUnknownPackageGivesNoId() {
        assertThat(scopeResourceId(context.packageManager, "dev.nightjar.missing")).isNull()
    }

    @Test
    fun theNamesAreTrimmedWithoutBlanksOrRepeats() {
        val names = scopeNames(1) { arrayOf(" com.example.phone ", "", "com.example.phone", "com.example.cell") }

        assertThat(names).containsExactly("com.example.phone", "com.example.cell").inOrder()
    }

    @Test
    fun anAbsentIdGivesNoNames() {
        assertThat(scopeNames(null) { error("must not load") }).isNull()
    }

    @Test
    fun aMissingArrayGivesNoNames() {
        assertThat(scopeNames(1) { throw Resources.NotFoundException() }).isNull()
    }

    @Test
    fun anEmptyOrBlankArrayGivesNoNames() {
        assertThat(scopeNames(1) { emptyArray() }).isNull()
        assertThat(scopeNames(1) { arrayOf(" ", "") }).isNull()
    }
}
