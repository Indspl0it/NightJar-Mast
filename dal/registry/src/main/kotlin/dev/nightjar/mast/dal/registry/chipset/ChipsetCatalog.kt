package dev.nightjar.mast.dal.registry.chipset

import dev.nightjar.mast.dal.registry.profile.AssetRead
import dev.nightjar.mast.dal.registry.profile.ProfileAssetSource

/**
 * The chipset families that the app knows, read from the `chipsets/<chipset>.json` assets.
 *
 * A file that cannot be read or is not valid is left out and named in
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

        /** Reads every `chipsets/<chipset>.json` file of [source]. */
        fun load(source: ProfileAssetSource): ChipsetCatalogLoad {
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
                val bytes = readFile(source, file, rejected) ?: return@forEachIndexed
                when (val result = ChipsetDataParser.parse(bytes, name.removeSuffix(SUFFIX))) {
                    is ChipsetParse.Ok -> parsed += result.data
                    is ChipsetParse.Bad -> rejected += "$file: ${result.problems.joinToString(" ")}"
                }
            }
            return ChipsetCatalogLoad(sorted(parsed, rejected), rejected)
        }

        /** The asset folder of the chipset files. */
        const val DIR: String = "chipsets"

        /** The most chipset files that the loader reads. */
        const val MAX_FILES: Int = 32

        private const val SUFFIX = ".json"

        private fun readFile(source: ProfileAssetSource, file: String, rejected: MutableList<String>): ByteArray? =
            when (val read = safeRead(source, file, ChipsetDataParser.MAX_FILE_BYTES)) {
                is AssetRead.Bytes -> read.bytes
                AssetRead.Absent -> reject(rejected, file, "The file could not be found.")
                AssetRead.TooLarge -> reject(rejected, file, "The file is larger than the limit.")
                is AssetRead.Failed -> reject(rejected, file, "The file could not be read (${read.reason}).")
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
