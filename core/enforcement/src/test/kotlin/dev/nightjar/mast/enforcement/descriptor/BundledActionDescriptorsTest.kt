package dev.nightjar.mast.enforcement.descriptor

import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.io.File

/**
 * The CI check of every action descriptor that ships in the app: each `actions/<id>.yaml` file in
 * the module assets must load with no problem. A new action adds its file to the folder and this
 * test checks it with no change here.
 */
class BundledActionDescriptorsTest {

    // Gradle runs unit tests in the module folder.
    private val actionDir = File("src/main/assets/${ActionAssetSource.ACTION_DIR}")

    @Test
    fun everyBundledDescriptorIsValid() {
        assertWithMessage("The action asset folder is missing: ${actionDir.absolutePath}")
            .that(actionDir.isDirectory)
            .isTrue()
        val result = ActionDescriptorLoader(DirectoryActionSource(actionDir)).load()
        assertWithMessage("The action folder cannot be listed").that(result.listingError).isNull()
        assertWithMessage(result.rejected.flatMap { it.messages }.joinToString(separator = "\n"))
            .that(result.rejected)
            .isEmpty()
    }

    @Test
    fun theFolderHoldsOnlyDescriptorsAndTheSchema() {
        // A file that the glob does not match is never loaded. Only the schema may sit beside the
        // descriptors, so a misnamed descriptor (for example block_2g.yml) fails here.
        val others = actionDir.listFiles().orEmpty()
            .filter { it.isFile && !ActionDescriptorLoader.matchesGlob(it.name) }
            .map { it.name }
        assertWithMessage("Files that are not descriptors").that(others).containsExactly("schema.json")
    }
}
