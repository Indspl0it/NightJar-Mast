package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import java.io.InputStream
import java.io.OutputStream

/**
 * Starts the uid-0 helper process. Only the bridge launcher of the app may start a process, so
 * the app binds this interface to it. The implementation runs only the fixed text that
 * [RootHelperCommand.build] gives for the installed APK, for example
 * `CLASSPATH=/data/app/.../base.apk app_process / <main class>`, as one long-lived process for all
 * calls ([RootHelperCommand.streamScript]). It passes no caller text to the shell.
 *
 * The implementation also reads and drops the standard error of the process, so that a full pipe
 * can never stop the helper.
 */
fun interface RootHelperLauncher {
    /** Starts a new helper. Returns null when root is refused or the start fails. */
    suspend fun start(): RootHelperProcess?
}

/** A running helper process: its standard input and output. */
interface RootHelperProcess {
    /** The standard input of the helper. The invoker writes request frames here. */
    val requests: OutputStream

    /** The standard output of the helper. The invoker reads response frames here. */
    val responses: InputStream

    /** True while the process runs. */
    fun isAlive(): Boolean

    /** Stops the process and closes its streams. A blocked read then ends. It never throws. */
    fun destroy()
}

/**
 * The framing of the helper protocol for code outside this module, for example a
 * [RootHelperProcess] that passes frames on: each message is its length as a varint, then the
 * message bytes.
 */
object RootBinderFrames {
    /** Writes [message] as one frame. [message] has 1 to 256 bytes. */
    fun write(output: OutputStream, message: ByteArray) {
        RootBinderWire.writeFrame(output, message)
    }

    /**
     * Reads one frame. Returns null at a clean end of the stream.
     *
     * @throws java.io.IOException for a broken or too long frame.
     */
    fun read(input: InputStream): ByteArray? = RootBinderWire.readFrame(input)
}

/** The one command that starts the helper. */
object RootHelperCommand {
    /** The class whose static `main` the helper runs. */
    val MAIN_CLASS: String = RootBinderMain::class.java.name

    // An installed APK: /data/app/<one or two folder levels>/base.apk, with no shell characters.
    private val APK_PATH: Regex = Regex("""/data/app(/[A-Za-z0-9._=+~-]{1,128}){1,2}/base\.apk""")
    private val CLASS_NAME: Regex = Regex("""[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*""")

    /**
     * The shell text that starts the helper from [apkPath]. The text holds only the APK path, the
     * fixed `app_process` call and [MAIN_CLASS].
     *
     * @throws IllegalArgumentException when [apkPath] is not the path of an installed APK.
     */
    fun build(apkPath: String): String {
        require(APK_PATH.matches(apkPath) && ".." !in apkPath) { "Not the path of an installed APK." }
        check(CLASS_NAME.matches(MAIN_CLASS)) { "The helper class name is not valid." }
        return "CLASSPATH=$apkPath app_process / $MAIN_CLASS"
    }

    /**
     * The shell text that starts one long-lived helper in stream mode from [apkPath]: it exports
     * the class path and replaces the shell with `app_process` (`exec`), so the helper reads the
     * rest of the standard input as request frames. The standard error of the helper is dropped.
     * The text holds only the validated APK path, the fixed `app_process` call and [MAIN_CLASS].
     *
     * @throws IllegalArgumentException when [apkPath] is not the path of an installed APK.
     */
    fun streamScript(apkPath: String): String {
        build(apkPath)
        return "export CLASSPATH=$apkPath\nexec app_process / $MAIN_CLASS 2>/dev/null\n"
    }

    /** The argument that starts the one-shot mode of the helper. */
    const val ONCE_FLAG: String = "--once"

    /** The start of the answer line of the one-shot mode. */
    const val ONCE_PREFIX: String = "NJRB1 "

    private const val HEX_DIGITS: String = "0123456789abcdef"
    private const val NIBBLE_BITS: Int = 4
    private const val NIBBLE_MASK: Int = 0x0F

    /**
     * The shell text that runs the helper once for the request [message]: the [build] text, then
     * [ONCE_FLAG] and the message as lower-case hex, then a line end. The text holds no other
     * characters, so no caller text can reach the shell.
     *
     * @throws IllegalArgumentException when [apkPath] is not valid or [message] is empty or longer
     *   than [RootBinderWire.MAX_FRAME].
     */
    fun onceScript(apkPath: String, message: ByteArray): String {
        require(message.size in 1..RootBinderWire.MAX_FRAME) { "Not a valid request message." }
        return build(apkPath) + " " + ONCE_FLAG + " " + hexOf(message) + "\n"
    }

    /** The answer line of the one-shot mode for the response [message]. */
    fun onceLine(message: ByteArray): String = ONCE_PREFIX + hexOf(message)

    /**
     * The response message in the shell [output] of a one-shot run: the last line that starts with
     * [ONCE_PREFIX]. Other lines (for example warnings of `app_process`) are ignored. Returns null
     * when no line holds a valid message.
     */
    fun onceAnswerOf(output: String): ByteArray? {
        val line = output.lineSequence().map { it.trim() }.lastOrNull { it.startsWith(ONCE_PREFIX) } ?: return null
        val message = bytesOfHex(line.substring(ONCE_PREFIX.length)) ?: return null
        return message.takeIf { it.size in 1..RootBinderWire.MAX_FRAME }
    }

    internal fun hexOf(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt()
            out.append(HEX_DIGITS[(value shr NIBBLE_BITS) and NIBBLE_MASK])
            out.append(HEX_DIGITS[value and NIBBLE_MASK])
        }
        return out.toString()
    }

    /** Reads lower-case hex of whole bytes, at most [RootBinderWire.MAX_FRAME] bytes. Null otherwise. */
    internal fun bytesOfHex(text: String): ByteArray? {
        if (text.isEmpty() || text.length % 2 != 0 || text.length > RootBinderWire.MAX_FRAME * 2) return null
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            val high = HEX_DIGITS.indexOf(text[2 * i])
            val low = HEX_DIGITS.indexOf(text[2 * i + 1])
            if (high < 0 || low < 0) return null
            out[i] = ((high shl NIBBLE_BITS) or low).toByte()
        }
        return out
    }
}
