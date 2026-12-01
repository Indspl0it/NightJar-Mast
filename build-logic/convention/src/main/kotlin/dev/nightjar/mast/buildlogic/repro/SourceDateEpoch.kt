package dev.nightjar.mast.buildlogic.repro

import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ProviderFactory
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject

/** Name of the environment variable that fixes the build time (seconds since 1970-01-01 UTC). */
internal const val SOURCE_DATE_EPOCH: String = "SOURCE_DATE_EPOCH"

private const val MAX_EPOCH_DIGITS = 12

/** A valid epoch value is a non-negative whole number of seconds. Returns it trimmed, or null. */
internal fun parseEpoch(text: String?): String? =
    text?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_EPOCH_DIGITS && it.all(Char::isDigit) }

/**
 * The build time for reproducible output: the environment variable [SOURCE_DATE_EPOCH] when set,
 * otherwise the commit time of HEAD (the tag commit in a release build). Empty when neither exists.
 */
internal abstract class SourceDateEpochSource : ValueSource<String, SourceDateEpochSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val repositoryDir: Property<File>
    }

    @get:Inject
    abstract val execOperations: ExecOperations

    override fun obtain(): String {
        parseEpoch(System.getenv(SOURCE_DATE_EPOCH))?.let { return it }
        val out = ByteArrayOutputStream()
        val result = runCatching {
            execOperations.exec {
                workingDir(parameters.repositoryDir.get())
                commandLine("git", "log", "-1", "--format=%ct", "HEAD")
                standardOutput = out
                errorOutput = ByteArrayOutputStream()
                isIgnoreExitValue = true
            }
        }.getOrNull()
        return if (result?.exitValue == 0) parseEpoch(out.toString(Charsets.UTF_8)).orEmpty() else ""
    }
}

internal fun ProviderFactory.sourceDateEpoch(repositoryDir: File): Provider<String> =
    of(SourceDateEpochSource::class.java) { parameters.repositoryDir.set(repositoryDir) }
