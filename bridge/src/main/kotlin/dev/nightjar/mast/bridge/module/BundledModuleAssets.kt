package dev.nightjar.mast.bridge.module

import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Finds the boot module zip in the app assets and its expected sha256 in a sidecar file next to
 * it (`<zip>.sha256`, in `sha256sum` format: the hex hash, then optional text).
 *
 * The version comes from the zip's `module.prop`. [ModuleInstaller] then checks the zip against
 * the sidecar hash before it stages anything, so a zip that does not match never installs.
 */
public object BundledModuleAssets {
    /** The asset path of the module zip. */
    public const val ZIP_ASSET: String = "module/nightjar-mast.zip"

    /** The asset path of the sidecar hash file. */
    public const val SHA_ASSET: String = "$ZIP_ASSET.sha256"

    /** The result of [load]. */
    public sealed interface Loaded {
        /** The module zip and its hash are present and readable. */
        public data class Ready(val module: BundledModule) : Loaded

        /** This build has no module zip. */
        public data object MissingZip : Loaded

        /** The zip is present, but the sidecar hash file is not. */
        public data object MissingHash : Loaded

        /** The sidecar file does not start with a sha256. */
        public data object BadHash : Loaded

        /** The zip has no `module.prop` with a valid `versionCode`, or the zip cannot be read. */
        public data object BadModuleProp : Loaded
    }

    /**
     * Loads the module. [open] opens an asset by path, or returns null when it is absent (the app
     * passes the asset manager). Never throws for a missing or broken asset.
     */
    public fun load(open: (String) -> InputStream?): Loaded {
        val hashText = readSmall(open, SHA_ASSET)
        // The zip and its module.prop are two checks: a zip without a top-level module.prop is a
        // bad module, not a missing zip.
        val prop = try {
            val zip = open(ZIP_ASSET) ?: return Loaded.MissingZip
            zip.use { readModuleProp(it) }
        } catch (e: IOException) {
            return Loaded.BadModuleProp
        } catch (e: IllegalArgumentException) {
            return Loaded.BadModuleProp
        }
        if (hashText == null) return Loaded.MissingHash
        val sha = hashText.trim().substringBefore(' ').substringBefore('\t').trim().lowercase()
        if (!SHA256.matches(sha)) return Loaded.BadHash
        val values = parseProp(prop ?: return Loaded.BadModuleProp)
        val code = values["versionCode"]?.toLongOrNull()?.takeIf { it >= 0 } ?: return Loaded.BadModuleProp
        val name = values["version"].orEmpty().filter { !it.isISOControl() }.take(MAX_VERSION_NAME_CHARS)
        val module = BundledModule(
            sha256 = sha,
            versionCode = code,
            versionName = name,
            contentId = values["contentId"]?.trim()?.lowercase()?.takeIf { SHA256.matches(it) },
            open = { open(ZIP_ASSET) ?: throw IOException("module zip asset is gone") },
        )
        return Loaded.Ready(module)
    }

    private val SHA256 = Regex("[0-9a-f]{64}")
    private const val MAX_SIDECAR_BYTES = 512
    private const val MAX_PROP_BYTES = 8 * 1024
    private const val MAX_ENTRIES = 4_096
    private const val MAX_VERSION_NAME_CHARS = 64

    /** The first [MAX_SIDECAR_BYTES] bytes of an asset as text, or null when it is absent or unreadable. */
    private fun readSmall(open: (String) -> InputStream?, path: String): String? = try {
        open(path)?.use { input -> String(input.readNBytes(MAX_SIDECAR_BYTES), Charsets.UTF_8) }
    } catch (e: IOException) {
        null
    }

    /** The text of the zip's top-level `module.prop`, or null when it has none. Bounded in size and entry count. */
    private fun readModuleProp(input: InputStream): String? {
        ZipInputStream(input).use { zip ->
            var count = 0
            while (count < MAX_ENTRIES) {
                val entry = zip.nextEntry ?: return null
                count++
                if (!entry.isDirectory && entry.name == "module.prop") {
                    val bytes = zip.readNBytes(MAX_PROP_BYTES + 1)
                    return if (bytes.size > MAX_PROP_BYTES) null else String(bytes, Charsets.UTF_8)
                }
            }
            return null
        }
    }

    private fun parseProp(text: String): Map<String, String> {
        val values = HashMap<String, String>()
        text.lineSequence().take(MAX_ENTRIES).forEach { line ->
            val key = line.substringBefore('=', missingDelimiterValue = "").trim()
            if (key.isNotEmpty() && key !in values) values[key] = line.substringAfter('=').trim()
        }
        return values
    }
}
