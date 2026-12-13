package dev.nightjar.mast.hook.plugins.aosp.iradio.control

import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.payload.ipc.HookCommandHandler
import dev.nightjar.mast.hook.payload.ipc.HookCommandRegistry
import dev.nightjar.mast.hook.payload.ipc.HookCommandReply
import dev.nightjar.mast.hook.payload.ipc.HookCommandStatus
import dev.nightjar.mast.hook.payload.ipc.HookCommands
import java.io.ByteArrayOutputStream

/**
 * The command kinds and wire format of the privileged radio policy calls.
 *
 * Payloads:
 * - [KIND_SET_ALLOWED_2G]: 2 bytes, slot (0..7) then allowed (0 or 1).
 * - [KIND_READ_ALLOWED_2G]: 1 byte, slot (0..7). It reads only; it has no revert. Answer OK:
 *   text(subscription ID), text(mask), text(loaded: "1", "0", or empty when not known).
 * - [KIND_REQUIRE_CIPHER], [KIND_IDENTIFIER_TRANSPARENCY], [KIND_SECURITY_ALGORITHMS_UPDATED],
 *   [KIND_N1_MODE]: 1 byte, 0 or 1.
 * - A revert sends the same payload with the kind plus HookCommandKinds.REVERT_FLAG.
 *
 * Answers:
 * - Applied: OK, result = text(prior) then text(now).
 * - Refused for bad input, or a bad payload: INVALID.
 * - Unsupported: UNSUPPORTED, result = text(reason).
 * - Failed: FAILED, result = text(reason) then text(prior), with an empty prior when not known.
 *
 * text(s) is a 2-byte big-endian length, then the UTF-8 bytes of s.
 */
object PrivilegedCommands {
    const val KIND_SET_ALLOWED_2G: Int = 1101
    const val KIND_REQUIRE_CIPHER: Int = 1102
    const val KIND_IDENTIFIER_TRANSPARENCY: Int = 1103
    const val KIND_SECURITY_ALGORITHMS_UPDATED: Int = 1104
    const val KIND_N1_MODE: Int = 1105
    const val KIND_READ_ALLOWED_2G: Int = 1106

    private const val MAX_TEXT = 0xFFFF

    /**
     * Registers one handler and one revert handler per kind with [registry]. A revert (the kind
     * with the revert flag) takes the same payload. Returns the kinds now held.
     */
    fun registerAll(registry: HookCommandRegistry, calls: () -> PrivilegedCalls): List<Int> {
        val handlers = mapOf(
            KIND_SET_ALLOWED_2G to allowed2G(calls),
            KIND_REQUIRE_CIPHER to toggle(calls) { c, on -> c.requireCipher(on) },
            KIND_IDENTIFIER_TRANSPARENCY to toggle(calls) { c, on -> c.setIdentifierTransparency(on) },
            KIND_SECURITY_ALGORITHMS_UPDATED to toggle(calls) { c, on -> c.setSecurityAlgorithmsUpdated(on) },
            KIND_N1_MODE to toggle(calls) { c, on -> c.setN1Mode(on) },
            KIND_READ_ALLOWED_2G to readAllowed2G(calls),
        )
        for ((kind, handler) in handlers) {
            registry.register(kind, revert = handler, handler = handler)
        }
        return registry.kinds().filter { it in handlers.keys }
    }

    private fun allowed2G(calls: () -> PrivilegedCalls) = HookCommandHandler { payload ->
        val slot = payload.getOrNull(0)?.toInt()
        val allowed = flag(payload, 1)
        if (payload.size != 2 || slot == null || allowed == null) {
            HookCommandReply.invalid()
        } else {
            reply(calls().setAllowed2G(slot, allowed))
        }
    }

    private fun readAllowed2G(calls: () -> PrivilegedCalls) = HookCommandHandler { payload ->
        val slot = payload.getOrNull(0)?.toInt()
        if (payload.size != 1 || slot == null) {
            HookCommandReply.invalid()
        } else {
            when (val result = calls().readAllowed2G(slot)) {
                is Allowed2gReadResult.Read -> HookCommandReply.ok(
                    texts(
                        result.value.subId.toString(),
                        result.value.mask.toString(),
                        when (result.value.loaded) {
                            true -> "1"
                            false -> "0"
                            null -> ""
                        },
                    ),
                )
                is Allowed2gReadResult.Unsupported -> HookCommandReply(HookCommandStatus.UNSUPPORTED, texts(result.reason))
                is Allowed2gReadResult.Failed -> HookCommandReply(HookCommandStatus.FAILED, texts(result.reason, ""))
            }
        }
    }

    /** The wire answer of [result]. */
    fun reply(result: PrivilegedResult): HookCommandReply = when (result) {
        is PrivilegedResult.Applied -> HookCommandReply.ok(texts(result.prior, result.now))
        is PrivilegedResult.Refused -> HookCommandReply.invalid()
        is PrivilegedResult.Unsupported -> HookCommandReply(HookCommandStatus.UNSUPPORTED, texts(result.reason))
        is PrivilegedResult.Failed -> HookCommandReply(HookCommandStatus.FAILED, texts(result.reason, result.prior.orEmpty()))
    }

    private fun toggle(calls: () -> PrivilegedCalls, run: (PrivilegedCalls, Boolean) -> PrivilegedResult) =
        HookCommandHandler { payload ->
            val on = flag(payload, 0)
            if (payload.size != 1 || on == null) HookCommandReply.invalid() else reply(run(calls(), on))
        }

    private fun flag(payload: ByteArray, index: Int): Boolean? = when (payload.getOrNull(index)?.toInt()) {
        0 -> false
        1 -> true
        else -> null
    }

    private fun texts(vararg values: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (value in values) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            val size = bytes.size.coerceAtMost(MAX_TEXT)
            out.write(size ushr 8 and 0xFF)
            out.write(size and 0xFF)
            out.write(bytes, 0, size)
        }
        return out.toByteArray()
    }
}

/**
 * Registers the privileged radio policy calls with the hook command channel in the phone process.
 * It hooks nothing.
 */
@NjHook
class PrivilegedCommandsPlugin internal constructor(
    private val registry: HookCommandRegistry,
    private val calls: () -> PrivilegedCalls,
) : HookPlugin {
    constructor() : this(HookCommands.registry, { PrivilegedCalls.process })

    override val id: String = ID
    override val scope: HookScope = HookScope.PHONE

    override val needsNoHook: Boolean = true

    override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = true

    override fun install(classLoader: ClassLoader, sink: HookSink) {
        PrivilegedCommands.registerAll(registry, calls)
    }

    internal companion object {
        const val ID: String = "iradio_privileged_calls"
    }
}
