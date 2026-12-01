package dev.nightjar.mast.hook.ipc;

import dev.nightjar.mast.hook.ipc.IHookControl;
import dev.nightjar.mast.hook.ipc.IHookSession;

/**
 * The app's side of the hook channel. The app's exported HookSinkService returns it for the
 * intent action dev.nightjar.mast.HOOK_SINK. Hooked processes call it.
 *
 * Only register() waits for an answer. It returns the session binder of that process. Every call
 * after it goes through the session and is one-way, so a slow or stopped app can never block a
 * thread of a hooked process. Several hooked processes can share a UID, and a one-way call carries
 * no process ID, so the session binder is what names the process. The app checks the caller
 * identity on every call.
 */
interface IHookSink {
    /** Version of this protocol. The hook process checks it against its own copy. */
    const int PROTOCOL_VERSION = 1;

    /** The value that the Kotlin side reports when the app refuses the hook process. */
    const int REGISTER_REJECTED = -1;

    /** Status values for onCommandResult(). */
    const int COMMAND_OK = 0;
    /** No plug-in in the hook process handles the kind. */
    const int COMMAND_UNSUPPORTED = 1;
    // Status 2 is reserved and never sent.
    /** The command ran and failed, or its result was too large. */
    const int COMMAND_FAILED = 3;
    /** The payload is missing, too large or not valid for the kind. */
    const int COMMAND_INVALID = 4;
    /** Too many commands wait in the hook process. Nothing ran. */
    const int COMMAND_BUSY = 5;

    /**
     * Registers one hooked process. control is the process's IHookControl endpoint.
     * processName is the name of the hooked process. hookManifest holds the ids of the hook
     * plug-ins that installed in that process. Returns the session of the process, or null when
     * the app refuses it. The process sends every later call through the session.
     */
    IHookSession register(IHookControl control, String processName, in String[] hookManifest);
}
