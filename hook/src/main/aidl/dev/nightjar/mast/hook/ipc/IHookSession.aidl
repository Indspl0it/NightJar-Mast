package dev.nightjar.mast.hook.ipc;

/**
 * One registered hooked process, as the app holds it. register() on IHookSink returns it. The
 * hooked process sends events, manifest changes, confirmation requests and command answers through
 * it. All calls are one-way.
 *
 * The app keys the process by this binder and not by the UID: several hooked processes can share a
 * UID (the system server and an OEM service, the phone and the RIL tunnel), and a one-way call
 * carries no process ID. The app also checks that each call comes from the UID that registered.
 */
interface IHookSession {
    /** The set of installed hook plug-ins changed after register(). The list is complete. */
    oneway void onManifestChanged(in String[] hookManifest);

    /**
     * One event. normalizedEvent holds the protobuf bytes of one NormalizedEvent. channelSeq
     * starts at 1 and grows by 1 for each event that the hook process accepted, so a gap shows
     * events that the process dropped.
     */
    oneway void onEvent(long channelSeq, in byte[] normalizedEvent);

    /** The hook process dropped events while its buffer was full. droppedTotal is the total so far. */
    oneway void onEventsDropped(long droppedTotal);

    /**
     * A hook holds an operation back until the user decides. The app answers with
     * IHookControl.release(confirmId, allow). kind names the operation. details holds its
     * protobuf description.
     */
    oneway void onConfirmRequest(long confirmId, int kind, in byte[] details);

    /**
     * The answer to IHookControl.runCommand(). requestId is the id of that call. status is one of
     * the IHookSink COMMAND_ values. result holds the protobuf result of the command, empty when it
     * has none.
     */
    oneway void onCommandResult(long requestId, int status, in byte[] result);
}
