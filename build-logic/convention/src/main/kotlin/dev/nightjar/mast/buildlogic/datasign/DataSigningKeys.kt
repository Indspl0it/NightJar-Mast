package dev.nightjar.mast.buildlogic.datasign

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files

/**
 * The data signing keys, for build scripts that must agree with the data signing of the app: the
 * bridge build pins the public key of the key that signs the profiles of the same build type.
 *
 * - Release: the private key in the environment variable [ENV_KEY]. Without it, the release key
 *   that the bridge has compiled in.
 * - Debug: the debug key of this checkout, in [DEBUG_KEY_PATH] below the root build folder.
 */
object DataSigningKeys {
    /** The environment variable that holds the release data signing key. */
    const val ENV_KEY: String = "NJ_DATA_SIGNING_KEY"

    /** The debug key of the checkout, relative to the root project build folder. */
    const val DEBUG_KEY_PATH: String = "nightjar/data-signing-debug.key"

    /** The public key of the private key in [keyText], as base64 SubjectPublicKeyInfo. */
    fun publicKeyOf(keyText: String): String = Ed25519Keys.publicKeyOf(keyText)

    /**
     * Creates the debug key in [file] when it does not exist, and returns its text. When two
     * tasks create it at the same time, the first file stays and both read it.
     */
    fun ensureDebugKey(file: File): String {
        if (file.isFile && file.length() > 0) return file.readText()
        file.parentFile.mkdirs()
        if (file.isFile) file.delete()
        val temp = File.createTempFile("data-signing-", ".tmp", file.parentFile)
        try {
            temp.writeText(Ed25519Keys.generatePrivateKeyText())
            try {
                Files.move(temp.toPath(), file.toPath())
            } catch (_: FileAlreadyExistsException) {
                // Another task wrote the key first: keep its key.
            }
        } finally {
            temp.delete()
        }
        return file.readText()
    }
}
