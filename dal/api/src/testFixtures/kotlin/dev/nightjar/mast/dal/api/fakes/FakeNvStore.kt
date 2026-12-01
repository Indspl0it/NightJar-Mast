package dev.nightjar.mast.dal.api.fakes

import dev.nightjar.mast.dal.api.model.ExpectPrev
import dev.nightjar.mast.dal.api.model.NvAllowListEntry
import dev.nightjar.mast.dal.api.model.NvEntry
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.model.NvStat
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.NvStore
import kotlinx.coroutines.awaitCancellation
import java.util.TreeMap

/**
 * An in-memory [NvStore] that applies the guarded-writer checks in this order:
 * 1. The journal transaction is valid ([txnCheck]), else [RefuseReason.NO_TXN].
 * 2. The path is canonical, else [RefuseReason.NOT_ALLOW_LISTED].
 * 3. The path has a writable allow-list entry and the value fits its `maxBytes`, else
 *    [RefuseReason.NOT_ALLOW_LISTED].
 * 4. The current value matches the [ExpectPrev], else [RefuseReason.PREV_MISMATCH].
 *
 * The original value of a path is its value before the first applied change in this fake.
 *
 * An injected fault applies after check 1 and before the others. A refused or failed
 * change leaves the store unchanged, except [FakeFault.AppliedButReadBackDiffers]: after all checks
 * pass, the store keeps the corrupt read-back value (or the new value) and the call returns
 * [ControlResult.Failed] with [READ_BACK_MISMATCH_TEXT]. A write returns [ControlResult.Done] with the value read back.
 * Reads are not gated by the allow-list. Every call is recorded in [callLog].
 *
 * @param files The initial files, keyed by canonical absolute path.
 * @param allowList The allow-list of the device profile. Each path occurs once.
 */
public class FakeNvStore(
    files: Map<String, ByteArray> = emptyMap(),
    allowList: List<NvAllowListEntry> = emptyList(),
    override val meta: PluginMeta = fakeMeta("fake_nv_store"),
) : NvStore {
    private val lock = Any()
    private val store: MutableMap<String, ByteArray> = TreeMap<String, ByteArray>()
    private val entries: List<NvAllowListEntry> = allowList.toList()

    // The value of each path before its first applied change. A null value means "absent".
    private val originals = mutableMapOf<String, ByteArray?>()

    /** The calls on this fake. */
    public val callLog: FakeCallLog = FakeCallLog()

    /** The injected faults, keyed by method name. */
    public val faults: FakeFaults = FakeFaults(METHODS)

    /** The journal check. A transaction that fails it is refused with [RefuseReason.NO_TXN]. */
    @Volatile public var txnCheck: (TxnId) -> Boolean = DEFAULT_TXN_CHECK

    init {
        val duplicates = entries.groupBy { it.path }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "Each allow-list path occurs once: $duplicates" }
        entries.forEach { require(isCanonicalPath(it.path)) { "Not a canonical path: ${it.path}" } }
        files.forEach { (path, bytes) ->
            require(isCanonicalPath(path) && path != "/") { "Not a canonical file path: $path" }
            store[path] = bytes.copyOf()
        }
    }

    /** A copy of the current content of [path], or null when the file does not exist. */
    public fun contentOf(path: String): ByteArray? = synchronized(lock) { store[path]?.copyOf() }

    /** A copy of the original value of [path], the journal backup: null when the file was absent. */
    public fun originalOf(path: String): ByteArray? = synchronized(lock) { originalLocked(path)?.copyOf() }

    /** The paths of all files, sorted. */
    public fun paths(): List<String> = synchronized(lock) { store.keys.toList() }

    override fun allowList(): List<NvAllowListEntry> {
        callLog.record("allowList")
        return entries
    }

    override suspend fun read(path: String): NvReadResult {
        callLog.record("read", path)
        faults.take("read")?.let { fault ->
            if (fault == FakeFault.Hang) awaitCancellation()
            return NvReadResult.Error(fault.describe())
        }
        if (!isCanonicalPath(path)) return NvReadResult.Error("not a canonical path")
        val bytes = synchronized(lock) { store[path]?.copyOf() }
        return if (bytes == null) NvReadResult.Absent else NvReadResult.Present(bytes)
    }

    override suspend fun stat(path: String): NvStat? {
        callLog.record("stat", path)
        throwFault("stat")
        if (!isCanonicalPath(path)) return null
        return synchronized(lock) {
            val file = store[path]
            when {
                file != null -> NvStat(path, file.size.toLong(), isDirectory = false, mode = FILE_MODE)

                store.keys.any { it != path && isAtOrBelow(it, path) } ->
                    NvStat(path, 0L, isDirectory = true, mode = DIRECTORY_MODE)

                else -> null
            }
        }
    }

    override suspend fun list(dir: String): List<NvEntry> {
        callLog.record("list", dir)
        throwFault("list")
        if (!isCanonicalPath(dir)) return emptyList()
        val prefix = if (dir == "/") "/" else "$dir/"
        return synchronized(lock) {
            store.keys
                .filter { it.startsWith(prefix) }
                .map { it.removePrefix(prefix) }
                .groupBy { it.substringBefore('/') }
                .map { (name, rests) ->
                    NvEntry(name = name, path = prefix + name, isDirectory = rests.any { '/' in it })
                }
                .sortedBy { it.name }
        }
    }

    override suspend fun write(
        path: String,
        bytes: ByteArray,
        expectPrev: ExpectPrev,
        txn: TxnId,
    ): ControlResult {
        callLog.record("write", path, bytes, expectPrev, txn)
        val value = bytes.copyOf()
        guardChange(txn, txnCheck)?.let { return it }
        val fault = faults.take("write")
        if (fault != null && fault !is FakeFault.AppliedButReadBackDiffers) return fault.toControlResult()
        return synchronized(lock) {
            checkTarget(path, value.size) ?: checkCurrent(path, expectPrev) ?: run {
                rememberOriginal(path)
                if (fault is FakeFault.AppliedButReadBackDiffers) {
                    store[path] = fault.readBack ?: value
                    ControlResult.Failed(READ_BACK_MISMATCH_TEXT)
                } else {
                    store[path] = value
                    ControlResult.Done(readBack = store[path]?.copyOf())
                }
            }
        }
    }

    override suspend fun delete(path: String, expectPrev: ExpectPrev, txn: TxnId): ControlResult {
        callLog.record("delete", path, expectPrev, txn)
        guardChange(txn, txnCheck)?.let { return it }
        val fault = faults.take("delete")
        if (fault != null && fault !is FakeFault.AppliedButReadBackDiffers) return fault.toControlResult()
        return synchronized(lock) {
            checkTarget(path, size = 0) ?: checkCurrent(path, expectPrev) ?: run {
                rememberOriginal(path)
                val corrupt = (fault as? FakeFault.AppliedButReadBackDiffers)?.readBack
                if (corrupt != null) store[path] = corrupt else store.remove(path)
                if (fault is FakeFault.AppliedButReadBackDiffers) {
                    ControlResult.Failed(READ_BACK_MISMATCH_TEXT)
                } else {
                    ControlResult.Done(readBack = null)
                }
            }
        }
    }

    /** The original value of [path]: recorded before the first change, else the current value. Call under [lock]. */
    private fun originalLocked(path: String): ByteArray? =
        if (originals.containsKey(path)) originals[path] else store[path]

    /** Records the current value of [path] as its original, once. Call under [lock]. */
    private fun rememberOriginal(path: String) {
        if (!originals.containsKey(path)) originals[path] = store[path]?.copyOf()
    }

    private suspend fun throwFault(method: String) {
        val fault = faults.take(method) ?: return
        if (fault == FakeFault.Hang) awaitCancellation()
        throw FakeFaultException(fault, method)
    }

    /** Checks 2 and 3: path spelling, allow-list and size. Call under [lock]. */
    private fun checkTarget(path: String, size: Int): ControlResult? {
        if (!isCanonicalPath(path) || path == "/") {
            return ControlResult.Refused(RefuseReason.NOT_ALLOW_LISTED, "not a canonical file path")
        }
        val entry = entries.firstOrNull { it.path == path && it.writable }
            ?: return ControlResult.Refused(RefuseReason.NOT_ALLOW_LISTED, "the path is not writable")
        if (size > entry.maxBytes) {
            return ControlResult.Refused(
                RefuseReason.NOT_ALLOW_LISTED,
                "the value has $size bytes, the limit is ${entry.maxBytes}",
            )
        }
        return null
    }

    /** Check 4: the expected previous value. Call under [lock]. */
    private fun checkCurrent(path: String, expectPrev: ExpectPrev): ControlResult? {
        val current = store[path]
        val matches = when (expectPrev) {
            ExpectPrev.Absent -> current == null
            ExpectPrev.Any -> true
            is ExpectPrev.Value -> current != null && current.contentEquals(expectPrev.bytes)
            is ExpectPrev.Sha256 -> current != null && sha256(current).contentEquals(expectPrev.digest)
        }
        return if (matches) {
            null
        } else {
            ControlResult.Refused(RefuseReason.PREV_MISMATCH, "the current value is not the expected value")
        }
    }

    public companion object {
        /** The method names that accept faults. */
        public val METHODS: Set<String> = setOf("read", "stat", "list", "write", "delete")

        /** The mode bits that [stat] reports for a file: a regular file with mode 0644. */
        public const val FILE_MODE: Int = 0x81A4

        /** The mode bits that [stat] reports for a directory: a directory with mode 0755. */
        public const val DIRECTORY_MODE: Int = 0x41ED
    }
}
