package dev.nightjar.mast.buildlogic.datasign

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Transforms the merged assets of one variant. It copies every file to [outputAssets] and, next to
 * each data file, writes a detached Ed25519 signature (`<file>.sig`, the raw 64 bytes). It also
 * writes the public key (base64 SubjectPublicKeyInfo) to `security/data-signing.pub`. Files that
 * match a pattern of [exemptFile] get no signature. Ed25519 is deterministic, so equal inputs give
 * equal bytes. The key comes from [keyText] (release) or [keyFile] (debug). Without a key the task
 * copies the files unchanged, unless [required]. The key never reaches the log or the output.
 */
abstract class SignDataTask : DefaultTask() {
    /** The merged assets of the variant: the files of the app and of every library module. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputAssets: DirectoryProperty

    /** Patterns of files that ship without a signature. Optional. */
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val exemptFile: RegularFileProperty

    /** Debug key file, generated per checkout. Its content is an input. */
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val keyFile: RegularFileProperty

    /** The release key text. A secret: not an input itself, so only [keyId] tracks it. */
    @get:Internal
    abstract val keyText: Property<String>

    /** The public key of [keyText], so a changed key makes the task run again. */
    @get:Input
    @get:Optional
    abstract val keyId: Property<String>

    /** True: a missing key fails the task. False: it prints a warning and leaves the files unsigned. */
    @get:Input
    abstract val required: Property<Boolean>

    /** Names the missing key in the message. */
    @get:Input
    abstract val keyHint: Property<String>

    @get:OutputDirectory
    abstract val outputAssets: DirectoryProperty

    @TaskAction
    fun sign() {
        val text = (if (keyFile.isPresent) keyFile.get().asFile.readText() else keyText.orNull).orEmpty()
        val root = inputAssets.get().asFile
        val out = outputAssets.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        root.copyRecursively(out, overwrite = true)
        if (text.isBlank()) {
            val message = "No data signing key. Set ${keyHint.get()}. The data files stay unsigned."
            if (required.get()) throw GradleException(message)
            logger.warn("WARNING: $message")
            return
        }
        val privateKey = runCatching { Ed25519Keys.parsePrivateKey(text) }
            .getOrElse { throw GradleException("The data signing key is not valid (${it.javaClass.simpleName}).") }
        val publicKey = Ed25519Keys.publicKeyOf(text)
        val exempt = exemptFile.orNull?.asFile?.let { ExemptPatterns.read(it) }.orEmpty()

        var signed = 0
        root.walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { file ->
            val relative = file.relativeTo(root).invariantSeparatorsPath
            if (relative.endsWith(SIGNATURE_SUFFIX) || relative == PUBLIC_KEY_PATH || ExemptPatterns.matches(exempt, relative)) return@forEach
            val data = file.readBytes()
            val signature = Ed25519Keys.sign(privateKey, data)
            check(Ed25519Keys.verify(publicKey, data, signature)) { "The signature of $relative does not verify." }
            out.resolve(relative + SIGNATURE_SUFFIX).writeBytes(signature)
            signed++
        }
        out.resolve(PUBLIC_KEY_PATH).apply { parentFile.mkdirs() }.writeText(publicKey)
        logger.lifecycle("Signed $signed data files.")
    }

    companion object {
        const val SIGNATURE_SUFFIX: String = ".sig"
        const val PUBLIC_KEY_PATH: String = "security/data-signing.pub"
    }
}

/**
 * The exempt list: one pattern per line, `#` starts a comment. `*` and `?` match any text and any
 * one character, also across folders, like the release check. Paths are relative to `assets/`.
 */
internal object ExemptPatterns {
    fun read(file: File): List<Regex> = file.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map(::toRegex)

    fun matches(patterns: List<Regex>, path: String): Boolean = patterns.any { it.matches(path) }

    fun toRegex(pattern: String): Regex = Regex(
        pattern.map { c ->
            when (c) {
                '*' -> ".*"
                '?' -> "."
                else -> Regex.escape(c.toString())
            }
        }.joinToString(""),
    )
}
