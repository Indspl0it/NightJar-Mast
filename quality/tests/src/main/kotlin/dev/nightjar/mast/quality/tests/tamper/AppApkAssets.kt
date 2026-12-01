package dev.nightjar.mast.quality.tests.tamper

import dev.nightjar.mast.dal.registry.profile.AssetRead
import dev.nightjar.mast.dal.registry.profile.ProfileAssetSource
import dev.nightjar.mast.quality.tests.security.DeviceShell
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile

/** The package of the app under test. */
internal const val APP_PACKAGE: String = "dev.nightjar.mast"

/**
 * The asset files of the installed app APK, read-only. Asset paths map to the zip entries under
 * `assets/`. Every read is bounded, and no call throws.
 */
internal class ApkAssetSource private constructor(private val zip: ZipFile) : ProfileAssetSource, Closeable {

    override fun list(dir: String): List<String> = try {
        val prefix = "$ASSETS$dir/"
        zip.entries().asSequence()
            .map { it.name }
            .filter { it.startsWith(prefix) && it.length > prefix.length }
            .map { it.removePrefix(prefix) }
            .filter { '/' !in it }
            .toList()
    } catch (e: IllegalStateException) {
        emptyList()
    }

    override fun read(path: String, maxBytes: Int): AssetRead = try {
        val entry = zip.getEntry("$ASSETS$path")
        if (entry == null) AssetRead.Absent else zip.getInputStream(entry).use { bounded(it, maxBytes) }
    } catch (e: IOException) {
        AssetRead.Failed(e.javaClass.simpleName)
    } catch (e: IllegalStateException) {
        AssetRead.Failed(e.javaClass.simpleName)
    }

    override fun close() = zip.close()

    companion object {
        private const val ASSETS = "assets/"
        private const val PACKAGE_PREFIX = "package:"
        private const val BASE_APK = "base.apk"
        private const val MAX_OUTPUT = 200

        /** Opens the installed base APK of the app. Its path comes from `pm path` as the shell UID. */
        fun openApp(): ApkAssetSource {
            val output = DeviceShell.run("pm path $APP_PACKAGE")
            val path = output.lineSequence().map { it.trim() }
                .filter { it.startsWith(PACKAGE_PREFIX) }
                .map { it.removePrefix(PACKAGE_PREFIX) }
                .firstOrNull { it.endsWith(BASE_APK) }
                ?: throw AssertionError("The app $APP_PACKAGE is not installed: ${output.take(MAX_OUTPUT)}")
            return ApkAssetSource(ZipFile(File(path)))
        }

        /** Reads at most [maxBytes] bytes, or [AssetRead.TooLarge] when there is more. */
        private fun bounded(input: InputStream, maxBytes: Int): AssetRead {
            val out = input.readNBytes(maxBytes)
            return if (input.read() >= 0) AssetRead.TooLarge else AssetRead.Bytes(out)
        }
    }
}
