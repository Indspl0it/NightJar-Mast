package dev.nightjar.mast.hook.plugins.oplus.subsys

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

/** The kind of one argument of a [SubsysMethod], as the service method takes it. */
enum class SubsysArg {
    /** A 32-bit signed integer. */
    INT,

    /** A time in milliseconds, 0 or more, as a 64-bit integer. */
    DURATION_MS,

    /** A boolean, sent as 0 or 1. */
    BOOL,

    /** One 32-bit integer that the service takes as an `int[]` of one element (a scene ID list). */
    INT_LIST_OF_ONE,
}

/**
 * The `RadioService` methods of `com.oplus.subsys` that the hook may call, by name, with their
 * argument kinds in the order of the service method. The last service parameter, the result
 * `Message`, is not an argument: the hook adds it.
 *
 * @property methodName The service method name.
 * @property args The argument kinds, in order.
 * @property isRevert True when the method removes an earlier bar or lock. Only the revert path
 *   of the command runs it.
 * @property isRead True when the method only reads modem state. It runs on both paths.
 * @property exitArg For a method that both sets and undoes (the scene mode): the index of the
 *   argument whose value 0 undoes. With that value the call also runs on the revert path. Null
 *   for every other method.
 */
enum class SubsysMethod(
    val methodName: String,
    val args: List<SubsysArg>,
    val isRevert: Boolean,
    val isRead: Boolean = false,
    val exitArg: Int? = null,
) {
    /** `setBarCellOpt(rat, pci, arfcn, barTime)`: bars one cell for a time. */
    SET_BAR_CELL_OPT(
        "setBarCellOpt",
        listOf(SubsysArg.INT, SubsysArg.INT, SubsysArg.INT, SubsysArg.DURATION_MS),
        isRevert = false,
    ),

    /** `resetBarCell(rat, arfcn, pci)`: removes the bar of one cell. */
    RESET_BAR_CELL("resetBarCell", listOf(SubsysArg.INT, SubsysArg.INT, SubsysArg.INT), isRevert = true),

    /** `lockCellAndBand(rat, arfcn, pci, scs, band, enableGsm1900, lockMode, enforce)`. */
    LOCK_CELL_AND_BAND(
        "lockCellAndBand",
        List(7) { SubsysArg.INT } + SubsysArg.BOOL,
        isRevert = false,
    ),

    /** `unlockCellAndBand(rat)`: removes the cell and band lock. */
    UNLOCK_CELL_AND_BAND("unlockCellAndBand", listOf(SubsysArg.INT), isRevert = true),

    /** `sendSceneMode(scene, mode)`: enters (mode 1) or exits (mode 0) one modem scene. Exit is a revert. */
    SEND_SCENE_MODE("sendSceneMode", listOf(SubsysArg.INT, SubsysArg.INT), isRevert = false, exitArg = 1),

    /** `getSceneMode(int[] sceneIds)`: reads the state of one modem scene. */
    GET_SCENE_MODE("getSceneMode", listOf(SubsysArg.INT_LIST_OF_ONE), isRevert = false, isRead = true),
    ;

    /** True when a call with [args] may run on the revert path: a revert method, a read, or an exit. */
    fun runsOnRevertPath(args: List<Long>): Boolean =
        isRevert || isRead || (exitArg != null && args.getOrNull(exitArg) == 0L)

    /** True when a call may run on the forward path: every method except a pure revert. */
    fun runsOnForwardPath(): Boolean = !isRevert

    companion object {
        /** The method with the exact name [name], or null when it is not on the allow-list. */
        fun byName(name: String): SubsysMethod? = entries.firstOrNull { it.methodName == name }
    }
}

/**
 * One decoded subsys command.
 *
 * @property method The method.
 * @property slot The SIM slot index, 0 or 1. The service instance of slot `n` is radio `n`.
 * @property txn The journal transaction of the change, never 0.
 * @property args The argument values in the order of [SubsysMethod.args]. Each value is in the
 *   range of its kind.
 */
data class SubsysRadioCommand(val method: SubsysMethod, val slot: Int, val txn: Long, val args: List<Long>) {
    init {
        require(slot in 0..MAX_SLOT) { "Not a SIM slot: $slot" }
        require(txn != 0L) { "A subsys command needs a journal transaction" }
        require(args.size == method.args.size) { "${method.methodName} takes ${method.args.size} arguments" }
        method.args.zip(args).forEach { (kind, value) -> require(SubsysRadioWire.fits(kind, value)) { "Argument out of range" } }
    }

    companion object {
        /** The highest SIM slot index of the service. */
        const val MAX_SLOT: Int = 1
    }
}

/** The result of [SubsysRadioWire.decode]. */
sealed interface SubsysDecode {
    /** A valid command. */
    data class Valid(val command: SubsysRadioCommand) : SubsysDecode

    /** The payload is not a valid command: [reason] says why. Nothing runs. */
    data class Invalid(val reason: String) : SubsysDecode
}

/**
 * The payload of the subsys command, the same on the app side and the hook side:
 *
 * ```
 * u8   version (1)
 * u8   name length, 1 to 64
 * ...  method name, ASCII
 * u8   SIM slot, 0 or 1
 * i64  journal transaction, not 0
 * u8   argument count
 * i64  each argument, big-endian
 * ```
 *
 * The decoder accepts exactly that: no byte more, no byte less.
 */
object SubsysRadioWire {
    const val VERSION: Int = 1
    const val MAX_NAME_BYTES: Int = 64

    /** The largest payload: every field at its largest. */
    const val MAX_PAYLOAD_BYTES: Int = 1 + 1 + MAX_NAME_BYTES + 1 + 8 + 1 + 8 * 8

    /** True when [value] is in the range of [kind]. */
    fun fits(kind: SubsysArg, value: Long): Boolean = when (kind) {
        SubsysArg.INT -> value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
        SubsysArg.DURATION_MS -> value >= 0L
        SubsysArg.BOOL -> value == 0L || value == 1L
        SubsysArg.INT_LIST_OF_ONE -> value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
    }

    /** The payload of [command]. */
    fun encode(command: SubsysRadioCommand): ByteArray {
        val name = command.method.methodName.toByteArray(Charsets.US_ASCII)
        val buffer = ByteBuffer.allocate(1 + 1 + name.size + 1 + 8 + 1 + 8 * command.args.size)
        buffer.put(VERSION.toByte())
        buffer.put(name.size.toByte())
        buffer.put(name)
        buffer.put(command.slot.toByte())
        buffer.putLong(command.txn)
        buffer.put(command.args.size.toByte())
        command.args.forEach { buffer.putLong(it) }
        return buffer.array()
    }

    /** Decodes [payload]. Never throws. */
    fun decode(payload: ByteArray): SubsysDecode {
        if (payload.isEmpty() || payload.size > MAX_PAYLOAD_BYTES) return SubsysDecode.Invalid("size")
        return try {
            val buffer = ByteBuffer.wrap(payload)
            if (buffer.get().toInt() != VERSION) return SubsysDecode.Invalid("version")
            val nameLength = buffer.get().toInt() and 0xFF
            if (nameLength !in 1..MAX_NAME_BYTES) return SubsysDecode.Invalid("name")
            val nameBytes = ByteArray(nameLength).also { buffer.get(it) }
            if (nameBytes.any { it < 0x21 || it > 0x7E }) return SubsysDecode.Invalid("name")
            val name = String(nameBytes, Charsets.US_ASCII)
            val method = SubsysMethod.byName(name) ?: return SubsysDecode.Invalid("not_allowed")
            val slot = buffer.get().toInt() and 0xFF
            val txn = buffer.getLong()
            val count = buffer.get().toInt() and 0xFF
            if (count != method.args.size) return SubsysDecode.Invalid("argument_count")
            val args = List(count) { buffer.getLong() }
            if (buffer.hasRemaining()) return SubsysDecode.Invalid("trailing_bytes")
            if (slot > SubsysRadioCommand.MAX_SLOT) return SubsysDecode.Invalid("slot")
            if (txn == 0L) return SubsysDecode.Invalid("txn")
            if (method.args.zip(args).any { (kind, value) -> !fits(kind, value) }) return SubsysDecode.Invalid("argument_range")
            SubsysDecode.Valid(SubsysRadioCommand(method, slot, txn, args))
        } catch (e: BufferUnderflowException) {
            SubsysDecode.Invalid("truncated")
        }
    }
}
