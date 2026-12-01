package dev.nightjar.mast.dal.registry.chipset

import dev.nightjar.mast.dal.registry.profile.AssetRead
import dev.nightjar.mast.dal.registry.profile.DataSignatureVerifier
import dev.nightjar.mast.dal.registry.profile.Ed25519DataVerifier
import dev.nightjar.mast.dal.registry.profile.ProfileAssetSource

/**
 * The chipset families that the app knows, read from the `chipsets/<chipset>.json` assets.
 *
 * A file that cannot be read, fails its signature check or is not valid is left out and named in
 * [ChipsetCatalogLoad.rejected]. A phone of a family that is left out is treated like an unknown
 * phone: it gets the generic profile and the app reports what it cannot see. The catalog never throws.
 *
 * The catalog loads on first use, from the thread that asks, without a lock. Two threads can load
 * at the same time. The result is the same, so the second one is dropped.
 */
class ChipsetCatalog private constructor(private val loaded: Lazy<ChipsetCatalogLoad>) {

    /** The families, sorted by id. */
    val chipsets: List<ChipsetData> get() = loaded.value.chipsets

    /** The files that were left out, with the reason, for the Health screen and the log. */
    val rejected: List<String> get() = loaded.value.rejected

    /** The family with this id, or null. */
    fun get(chipset: String): ChipsetData? = chipsets.firstOrNull { it.chipset == chipset }

    /** The family that [maker], the value of the chipset maker property, belongs to, or null. */
    fun byMaker(maker: String?): ChipsetData? = chipsets.firstOrNull { it.matchesMaker(maker) }

    /** The family whose diagnostic QRTR service is in [services], or null. */
    fun byDiagService(services: Collection<Long>): ChipsetData? =
        chipsets.firstOrNull { data -> data.diagQrtrService?.let { it in services } == true }

    /** The family that uses [backend] as its modem backend, or null. */
    fun byBackend(backend: String): ChipsetData? = chipsets.firstOrNull { it.modemBackend == backend }

    /** The core QRTR services of every family that has a modem backend. */
    val supportedCoreServices: Set<Long>
        get() = chipsets.filter { it.hasModemBackend }.flatMapTo(LinkedHashSet()) { it.coreQrtrServices }

    companion object {
        /** A catalog that holds [chipsets]. The ids must differ. */
        fun of(chipsets: List<ChipsetData>): ChipsetCatalog {
            val rejected = ArrayList<String>()
            return ChipsetCatalog(lazyOf(ChipsetCatalogLoad(sorted(chipsets, rejected), rejected)))
        }

        /** A catalog with no family. Every phone is unknown. */
        val EMPTY: ChipsetCatalog = of(emptyList())

        /**
         * A catalog that calls [load] once, when it is first used. [load] must not throw. Use it so that
         * the asset reads do not run when the object graph is built.
         */
        fun lazily(load: () -> ChipsetCatalogLoad): ChipsetCatalog =
            ChipsetCatalog(lazy(LazyThreadSafetyMode.PUBLICATION) { load() })

        /**
         * Reads every `chipsets/<chipset>.json` file of [source]. With [requireSignature] true, a file
         * is used only when [verifier] accepts its `.sig` file. Without a verifier every file is rejected.
         */
        fun load(
            source: ProfileAssetSource,
            verifier: DataSignatureVerifier?,
            requireSignature: Boolean = true,
        ): ChipsetCatalogLoad {
            val rejected = ArrayList<String>()
            val parsed = ArrayList<ChipsetData>()
            val names = try {
                source.list(DIR)
            } catch (e: RuntimeException) {
                rejected += "$DIR: the folder could not be listed (${e.javaClass.simpleName})."
                emptyList()
            }
            names.filter { it.endsWith(SUFFIX) && it.length > SUFFIX.length }.sorted().forEachIndexed { index, name ->
                val file = "$DIR/$name"
                if (index >= MAX_FILES) {
                    rejected += "$file: there are more than $MAX_FILES files. This file is not read."
                    return@forEachIndexed
                }
                val bytes = readVerified(source, file, verifier, requireSignature, rejected) ?: return@forEachIndexed
                when (val result = ChipsetDataParser.parse(bytes, name.removeSuffix(SUFFIX))) {
                    is ChipsetParse.Ok -> parsed += result.data
                    is ChipsetParse.Bad -> rejected += "$file: ${result.problems.joinToString(" ")}"
                }
            }
            return ChipsetCatalogLoad(sorted(parsed, rejected), rejected)
        }

        /**
         * Reads the chipset files of [source] with the signing key in the assets
         * ([Ed25519DataVerifier.PUBLIC_KEY_ASSET]). Without a valid key every file is rejected.
         */
        fun loadWithBundledKey(source: ProfileAssetSource): ChipsetCatalogLoad {
            val keyRead = try {
                source.read(Ed25519DataVerifier.PUBLIC_KEY_ASSET, Ed25519DataVerifier.MAX_KEY_FILE_BYTES)
            } catch (e: RuntimeException) {
                AssetRead.Failed(e.javaClass.simpleName)
            }
            val verifier = (keyRead as? AssetRead.Bytes)?.let {
                Ed25519DataVerifier.fromPublicKeyText(it.bytes.toString(Charsets.UTF_8))
            }
            return load(source, verifier)
        }

        /** The asset folder of the chipset files. */
        const val DIR: String = "chipsets"

        /** The most chipset files that the loader reads. */
        const val MAX_FILES: Int = 32

        private const val SUFFIX = ".json"

        private fun readVerified(
            source: ProfileAssetSource,
            file: String,
            verifier: DataSignatureVerifier?,
            requireSignature: Boolean,
            rejected: MutableList<String>,
        ): ByteArray? {
            val bytes = when (val read = safeRead(source, file, ChipsetDataParser.MAX_FILE_BYTES)) {
                is AssetRead.Bytes -> read.bytes
                AssetRead.Absent -> return reject(rejected, file, "The file could not be found.")
                AssetRead.TooLarge -> return reject(rejected, file, "The file is larger than the limit.")
                is AssetRead.Failed -> return reject(rejected, file, "The file could not be read (${read.reason}).")
            }
            if (!requireSignature) return bytes
            val signature = when (val read = safeRead(source, file + Ed25519DataVerifier.SIGNATURE_SUFFIX, Ed25519DataVerifier.SIGNATURE_BYTES)) {
                is AssetRead.Bytes -> read.bytes
                AssetRead.Absent -> return reject(rejected, file, "The signature file is missing.")
                AssetRead.TooLarge -> return reject(rejected, file, "The signature file is not valid.")
                is AssetRead.Failed -> return reject(rejected, file, "The signature file could not be read (${read.reason}).")
            }
            val check = verifier
                ?: return reject(rejected, file, "The data signing key is missing or not valid, so the file cannot be checked.")
            val ok = try {
                signature.size == Ed25519DataVerifier.SIGNATURE_BYTES && check.verify(bytes, signature)
            } catch (e: RuntimeException) {
                false
            }
            return if (ok) bytes else reject(rejected, file, "The signature does not match the file.")
        }

        private fun reject(rejected: MutableList<String>, file: String, message: String): ByteArray? {
            rejected += "$file: $message"
            return null
        }

        private fun safeRead(source: ProfileAssetSource, path: String, maxBytes: Int): AssetRead = try {
            source.read(path, maxBytes)
        } catch (e: RuntimeException) {
            AssetRead.Failed(e.javaClass.simpleName)
        }

        /** Sorts by id. A repeated id keeps the first file and goes to [rejected]. */
        private fun sorted(chipsets: List<ChipsetData>, rejected: MutableList<String>): List<ChipsetData> {
            val seen = LinkedHashMap<String, ChipsetData>()
            chipsets.forEach { data ->
                if (seen.putIfAbsent(data.chipset, data) != null) {
                    rejected += "$DIR: the family ${data.chipset} is there twice. The second one is not used."
                }
            }
            return seen.values.sortedBy { it.chipset }
        }
    }
}

/**
 * The result of reading the chipset files.
 *
 * @property chipsets The families that were read, sorted by id.
 * @property rejected One line for each file that was left out, with the reason.
 */
class ChipsetCatalogLoad(val chipsets: List<ChipsetData>, val rejected: List<String>)
