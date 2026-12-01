package dev.nightjar.mast.oem.oplus.samode

/** Runs one root shell script. The app binds it to the root shell of the bridge launcher. */
fun interface OplusRootShell {
    /**
     * The output of [script] when it ended with exit code 0, else null. It never throws.
     *
     * @param asUid null to run [script] as root, or the uid that runs it. With a uid, [script] is
     *   one command line; the root shell of the app switches to that uid.
     */
    suspend fun run(script: String, asUid: Int?): String?
}

/**
 * Keeps the 5G mode of a SIM slot outside the app, before NightJar changes it. The app binds it to
 * the stock snapshot of the bridge, which puts the mode back after an uninstall.
 */
fun interface OplusPriorRecorder {
    /** True only when [mode] of [slot] is kept. A mode that is not kept is still changed, and the log says so. */
    suspend fun record(slot: Int, mode: Int): Boolean

    companion object {
        /** Keeps nothing and says yes, for tests and builds without a bridge. */
        val NONE: OplusPriorRecorder = object : OplusPriorRecorder {
            override suspend fun record(slot: Int, mode: Int): Boolean = true
        }
    }
}

/** Gives the 5G mode configuration of this phone, or null when its profile has none. */
fun interface OplusSaModeConfigSource {
    fun config(): OplusSaModeConfig?
}

/** Reads and sets the OPLUS 5G mode of one SIM slot. */
interface OplusSaModePort {
    /** The 5G mode of [slot] as the modem reports it, or null when it cannot be read. */
    suspend fun read(slot: Int): Int?

    /** Sets [mode] on [slot]. True when the service took it. The caller reads the mode back. */
    suspend fun write(slot: Int, mode: Int): Boolean
}

/** [OplusSaModePort] over the root shell, with the service values of [source]. */
class ShellOplusSaModePort(
    private val shell: OplusRootShell,
    private val source: OplusSaModeConfigSource,
) : OplusSaModePort {
    override suspend fun read(slot: Int): Int? {
        val config = source.config() ?: return null
        if (slot !in 0..OplusSaModeConfig.MAX_SLOT) return null
        val out = shell.run(config.readCommand(slot), asUid = config.readerUid) ?: return null
        return OplusSaModeConfig.resultOf(out)?.takeIf { config.isMode(it) }
    }

    override suspend fun write(slot: Int, mode: Int): Boolean {
        val config = source.config() ?: return false
        if (slot !in 0..OplusSaModeConfig.MAX_SLOT || !config.isMode(mode)) return false
        val out = shell.run(config.writeScript(slot, mode), asUid = null) ?: return false
        return OplusSaModeConfig.resultOf(out) == 1
    }
}
