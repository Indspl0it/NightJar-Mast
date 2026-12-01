package dev.nightjar.mast.dal.api.model

/**
 * The run state of the modem.
 *
 * @since apiLevel 1
 */
public enum class ModemRunState {
    /** The modem runs. */
    RUNNING,

    /** The modem stopped because of a crash and is not running again yet. */
    CRASHED,

    /** The modem is off. */
    OFFLINE,

    /** The backend cannot tell the state. */
    UNKNOWN,
}

/**
 * The state of the modem message database that decodes modem debug strings.
 *
 * @since apiLevel 1
 */
public enum class QdbStatus {
    /** A database that matches the modem build is installed. */
    MATCHED,

    /** The installed database does not match the modem build. */
    MISMATCHED,

    /** No database is installed, and the firmware does not contain one. */
    MISSING,

    /** No database is installed, but the firmware contains one that NightJar can extract. */
    EXTRACTABLE,
}
