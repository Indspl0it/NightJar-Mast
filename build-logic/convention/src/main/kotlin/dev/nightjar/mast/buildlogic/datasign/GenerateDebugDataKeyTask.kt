package dev.nightjar.mast.buildlogic.datasign

import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

/**
 * Creates the debug data key of this checkout if it does not exist. The file lives under `build/`
 * at the repository root, which Git ignores. Debug builds sign with it and embed its public key;
 * release builds never see it.
 */
abstract class GenerateDebugDataKeyTask : DefaultTask() {
    @get:OutputFile
    abstract val keyFile: RegularFileProperty

    @TaskAction
    fun generate() {
        // The bridge build can create the same key first; both use the same file.
        DataSigningKeys.ensureDebugKey(keyFile.get().asFile)
    }
}
