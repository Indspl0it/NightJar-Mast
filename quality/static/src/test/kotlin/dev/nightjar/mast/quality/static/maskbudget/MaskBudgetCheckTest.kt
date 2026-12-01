package dev.nightjar.mast.quality.static.maskbudget

import com.google.common.truth.Truth.assertWithMessage
import java.io.File
import org.junit.Test

/** Every bundled device profile keeps its standard mask set within its all-level SSID budget. */
class MaskBudgetCheckTest {

    private val profiles: List<File> = profileFiles()

    @Test
    fun bundledProfilesAreFound() {
        assertWithMessage("no device profiles under profiles/src/main/assets/devices").that(profiles).isNotEmpty()
    }

    @Test
    fun everyStandardMaskSetStaysWithinItsBudget() {
        val problems = profiles.mapNotNull { file ->
            val masks = try {
                MaskSetReader.read(file.readText(), file.name)
            } catch (error: MaskSetException) {
                return@mapNotNull error.message
            }
            val budget = MaskBudgets.byProfile[masks.profileId]
                ?: return@mapNotNull "${file.name}: profile ${masks.profileId} has no mask budget in MaskBudgets"
            val over = MaskBudget.overBudget(masks.standard, budget)
            if (over.isEmpty()) {
                null
            } else {
                "${file.name}: all levels on for ${MaskBudget.describe(over)} outside the budget"
            }
        }
        assertWithMessage("standard mask sets over budget:\n" + problems.joinToString("\n")).that(problems).isEmpty()
    }

    @Test
    fun everyBudgetBelongsToABundledProfile() {
        // A budget for a removed profile would silently pre-approve a new profile with that id.
        val ids = profiles.mapNotNull { file ->
            runCatching { MaskSetReader.read(file.readText(), file.name).profileId }.getOrNull()
        }
        val stale = MaskBudgets.byProfile.keys - ids.toSet()
        assertWithMessage("remove these budgets or add their profiles").that(stale).isEmpty()
    }

    private fun profileFiles(): List<File> {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        val root = dir ?: error("no repository root above ${System.getProperty("user.dir")}")
        return File(root, "profiles/src/main/assets/devices").listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".json") }
            .sortedBy { it.name }
    }
}
