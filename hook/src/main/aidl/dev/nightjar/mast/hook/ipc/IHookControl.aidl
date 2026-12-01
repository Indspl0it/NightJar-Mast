package dev.nightjar.mast.hook.ipc;

/**
 * The hook process's side of the hook channel. The hook process gives it to the app in
 * IHookSink.register(). Only the NightJar app may call it: the hook process checks that the caller
 * UID is the app's UID and that the app is signed with the same certificate as the module APK.
 * Calls from any other caller have no effect.
 *
 * Every call is one-way, so the app never waits for a hooked process.
 */
oneway interface IHookControl {
    /**
     * Runtime kill switches. allOff set to true makes every hook pass-through. offHookIds is the
     * complete list of hook ids that must be pass-through.
     */
    void setKillSwitches(boolean allOff, in String[] offHookIds);

    /** The current policy snapshot as protobuf bytes. Hooks decide from it without a round trip. */
    void setPolicySnapshot(in byte[] snapshot);

    /** The user's decision for the operation that onConfirmRequest() announced. */
    void release(long confirmId, boolean allow);

    /**
     * Runs one command of a hook plug-in. requestId is greater than 0 and names the request in
     * the answer. kind names the command. payload holds its protobuf arguments. The hook process
     * answers with IHookSink.onCommandResult(requestId, status, result).
     */
    void runCommand(long requestId, int kind, in byte[] payload);
}
