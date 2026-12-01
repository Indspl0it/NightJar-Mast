package dev.nightjar.mast.store.export.bundle

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShareHelperTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun exportFile(name: String = "nightjar-evidence-20261123-0930.zip"): File =
        File(ShareHelper.exportDir(context).apply { mkdirs() }, name).apply { writeText("zip") }

    @Test
    fun `an export file gets a chooser around a send intent with read access only`() {
        val chooser = ShareHelper.shareIntent(context, exportFile())

        assertThat(chooser.action).isEqualTo(Intent.ACTION_CHOOSER)
        @Suppress("DEPRECATION")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertThat(send?.action).isEqualTo(Intent.ACTION_SEND)
        assertThat(send?.type).isEqualTo(ShareHelper.ZIP_MIME)
        @Suppress("DEPRECATION")
        val uri = send?.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        assertThat(uri?.scheme).isEqualTo("content")
        assertThat(uri?.authority).isEqualTo(ShareHelper.AUTHORITY)
        // The path that the file provider maps back to cacheDir/exports/<name>.
        assertThat(uri?.path).isEqualTo("/exports/nightjar-evidence-20261123-0930.zip")
        val flags = send?.flags ?: 0
        assertThat(flags and Intent.FLAG_GRANT_READ_URI_PERMISSION).isNotEqualTo(0)
        assertThat(flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION).isEqualTo(0)
    }

    @Test
    fun `a file outside the export folder is refused`() {
        val outside = File(context.cacheDir, "secret.zip").apply { writeText("x") }
        val failure = runCatching { ShareHelper.shareIntent(context, outside) }.exceptionOrNull()
        assertThat(failure).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a missing export file is refused`() {
        val missing = File(ShareHelper.exportDir(context), "gone.zip")
        val failure = runCatching { ShareHelper.shareIntent(context, missing) }.exceptionOrNull()
        assertThat(failure).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `only content URIs of the export provider can be shared`() {
        for (uri in listOf(Uri.parse("file:///sdcard/x.zip"), Uri.parse("content://other.app/x.zip"), Uri.parse("https://example.invalid/x"))) {
            val failure = runCatching { ShareHelper.shareIntent(uri) }.exceptionOrNull()
            assertThat(failure).isInstanceOf(IllegalArgumentException::class.java)
        }
    }
}
