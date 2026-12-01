package dev.nightjar.mast.app.wiring.hook

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.provider.extra.HookAction
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyKind
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyRule
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyTable
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The hook policy that the hub accepted last, with the parameters of the hooks without a policy
 * kind.
 */
data class StoredHookPolicy(
    val table: HookPolicyTable,
    val params: Map<String, Map<String, String>> = emptyMap(),
    /**
     * The wall time of the boot when this was stored, in milliseconds (the clock now minus the
     * time since boot). Some parameters hold times of the since-boot clock, which starts again at
     * each boot, so they mean nothing after a reboot. 0 when it is not known.
     */
    val bootWallMs: Long = 0L,
)

/**
 * Keeps the accepted hook policy across app restarts. A hooked process keeps its snapshot when the
 * app restarts, so the app must remember what it holds: without it, every restart reads the
 * policy as "observe only" and the reconciler counts a drift.
 */
interface HookPolicyStore {
    /** The stored policy, or null when none is stored or it cannot be read. */
    fun load(): StoredHookPolicy?

    /** Stores [policy]. False when it cannot be stored. */
    fun save(policy: StoredHookPolicy): Boolean

    companion object {
        /** A store that keeps nothing. */
        val NONE: HookPolicyStore = object : HookPolicyStore {
            override fun load(): StoredHookPolicy? = null

            override fun save(policy: StoredHookPolicy): Boolean = true
        }
    }
}

/**
 * [HookPolicyStore] in one small text file. The file is written to a temporary file first and
 * moved in place, so a crash never leaves half a file. Lines:
 * - `v1`
 * - `version=<number>`, `default=<action>`
 * - `rule=<kind>\t<action>\t<match>` for each rule, in order
 * - `param=<hook id>\t<key>\t<value>` for each hook parameter
 *
 * Text fields are URL-encoded. A file that does not parse reads as no file.
 */
class FileHookPolicyStore(private val file: File) : HookPolicyStore {

    override fun load(): StoredHookPolicy? = try {
        if (!file.isFile || file.length() > MAX_BYTES) null else parse(file.readLines(Charsets.UTF_8))
    } catch (e: IOException) {
        NjLog.w(TAG, "The hook policy cannot be read (${e::class.java.simpleName}).")
        null
    }

    override fun save(policy: StoredHookPolicy): Boolean = try {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(format(policy), Charsets.UTF_8)
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        true
    } catch (e: IOException) {
        NjLog.w(TAG, "The hook policy cannot be stored (${e::class.java.simpleName}).")
        false
    }

    companion object {
        private const val TAG = "NjHookPolicyStore"
        private const val HEADER = "v1"
        private const val MAX_BYTES = 256L * 1024L

        /** The text of [policy]. */
        fun format(policy: StoredHookPolicy): String = buildString {
            appendLine(HEADER)
            appendLine("version=${policy.table.version}")
            appendLine("default=${policy.table.defaultAction.name}")
            appendLine("boot=${policy.bootWallMs}")
            for (rule in policy.table.rules) {
                appendLine("rule=${rule.kind.name}\t${rule.action.name}\t${enc(rule.match)}")
            }
            for ((hookId, params) in policy.params) {
                for ((key, value) in params) appendLine("param=${enc(hookId)}\t${enc(key)}\t${enc(value)}")
            }
        }

        /** The policy of [lines], or null when they do not parse. */
        @Suppress("ReturnCount")
        fun parse(lines: List<String>): StoredHookPolicy? {
            if (lines.firstOrNull() != HEADER) return null
            var version: Long? = null
            var default: HookAction? = null
            var bootWallMs = 0L
            val rules = ArrayList<HookPolicyRule>()
            val params = LinkedHashMap<String, LinkedHashMap<String, String>>()
            for (line in lines.drop(1)) {
                if (line.isEmpty()) continue
                val key = line.substringBefore('=', "")
                val value = line.substringAfter('=', "")
                when (key) {
                    "version" -> version = value.toLongOrNull() ?: return null
                    "default" -> default = actionOf(value) ?: return null
                    "boot" -> bootWallMs = value.toLongOrNull() ?: return null
                    "rule" -> {
                        val parts = value.split('\t')
                        if (parts.size != 3) return null
                        val kind = HookPolicyKind.entries.firstOrNull { it.name == parts[0] } ?: return null
                        val action = actionOf(parts[1]) ?: return null
                        rules += HookPolicyRule(kind, dec(parts[2]) ?: return null, action)
                    }
                    "param" -> {
                        val parts = value.split('\t')
                        if (parts.size != 3) return null
                        val hookId = dec(parts[0]) ?: return null
                        params.getOrPut(hookId) { LinkedHashMap() }[dec(parts[1]) ?: return null] = dec(parts[2]) ?: return null
                    }
                    else -> return null
                }
            }
            val table = runCatching {
                HookPolicyTable(version = version ?: return null, rules = rules, defaultAction = default ?: return null)
            }.getOrNull() ?: return null
            return StoredHookPolicy(table, params, bootWallMs)
        }

        private fun actionOf(name: String): HookAction? = HookAction.entries.firstOrNull { it.name == name }

        private fun enc(text: String): String = URLEncoder.encode(text, Charsets.UTF_8.name())

        private fun dec(text: String): String? = runCatching { URLDecoder.decode(text, Charsets.UTF_8.name()) }.getOrNull()
    }
}
