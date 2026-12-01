package dev.nightjar.mast.contract.gaps

import nightjar.contract.v1.HookManifest
import nightjar.contract.v1.PolicySnapshot
import okio.ByteString
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Round trips of the messages between the app and the hook module: the hook manifest (hook to
 * app) and the policy snapshot (app to hook). Unset values must read as unknown, so that a hook
 * without a valid policy only observes and the app never counts an unknown hook as installed.
 */
class HookMessagesRoundTripTest {

    @Test
    fun manifestFieldsUseTheirNumbers() {
        assertRoundTrip(HookManifest.ADAPTER, HookManifest(protocol_version = 1), "0801")
        assertRoundTrip(HookManifest.ADAPTER, HookManifest(manifest_version = 2L), "1802")
        assertRoundTrip(HookManifest.ADAPTER, HookManifest(process_start_elapsed_ns = 5L), "2005")
        assertRoundTrip(HookManifest.ADAPTER, HookManifest(sdk_int = 35), "3823")
        assertRoundTrip(
            HookManifest.Hook.ADAPTER,
            HookManifest.Hook(state = HookManifest.Hook.State.STATE_SWITCHED_OFF),
            "1004",
        )
        assertRoundTrip(HookManifest.Hook.ADAPTER, HookManifest.Hook(failures_total = 1L), "3001")
    }

    @Test
    fun fullManifestRoundTrips() {
        val manifest = HookManifest(
            protocol_version = 1,
            process_name = "com.android.phone",
            manifest_version = 3L,
            process_start_elapsed_ns = 12_000_000_000L,
            hooks = listOf(
                HookManifest.Hook(
                    hook_id = "stk_policy",
                    state = HookManifest.Hook.State.STATE_INSTALLED,
                    capabilities = listOf("obs.stk.framework"),
                    installed_targets = 2,
                ),
                HookManifest.Hook(
                    hook_id = "wap_push_guard",
                    state = HookManifest.Hook.State.STATE_UNRESOLVED,
                    unresolved_targets = 1,
                ),
            ),
            module_version = "1.0",
            sdk_int = 35,
        )
        val decoded = HookManifest.ADAPTER.decode(HookManifest.ADAPTER.encode(manifest))
        assertEquals(manifest, decoded)
        assertEquals(listOf("stk_policy", "wap_push_guard"), decoded.hooks.map { it.hook_id })
    }

    @Test
    fun hookWithoutStateIsUnknown() {
        val hook = HookManifest.Hook.ADAPTER.decode(ByteString.EMPTY)
        assertEquals(HookManifest.Hook.State.STATE_UNSPECIFIED, hook.state)
        assertTrue(hook.capabilities.isEmpty())
    }

    @Test
    fun everyHookStateRoundTrips() {
        for (state in HookManifest.Hook.State.entries) {
            val hook = HookManifest.Hook(hook_id = "stk_policy", state = state)
            assertEquals(hook, HookManifest.Hook.ADAPTER.decode(HookManifest.Hook.ADAPTER.encode(hook)))
        }
    }

    @Test
    fun snapshotFieldsUseTheirNumbers() {
        assertRoundTrip(PolicySnapshot.ADAPTER, PolicySnapshot(version = 1L), "0801")
        assertRoundTrip(PolicySnapshot.ADAPTER, PolicySnapshot(created_elapsed_ns = 3L), "1003")
        assertRoundTrip(PolicySnapshot.ADAPTER, PolicySnapshot(confirm_timeout_ms = 1000), "28e807")
        assertRoundTrip(
            PolicySnapshot.HookPolicy.ADAPTER,
            PolicySnapshot.HookPolicy(hook_id = "a", mode = PolicySnapshot.Mode.MODE_BLOCK),
            "0a01611003",
        )
        assertRoundTrip(PolicySnapshot.Param.ADAPTER, PolicySnapshot.Param(key = "k", value_ = "v"), "0a016b120176")
    }

    @Test
    fun fullSnapshotRoundTrips() {
        val snapshot = PolicySnapshot(
            version = 4L,
            created_elapsed_ns = 9_000_000_000L,
            hooks = listOf(
                PolicySnapshot.HookPolicy(
                    hook_id = "stk_policy",
                    mode = PolicySnapshot.Mode.MODE_CONFIRM,
                    params = listOf(PolicySnapshot.Param(key = "commands", value_ = "send_sms,setup_call")),
                ),
                PolicySnapshot.HookPolicy(hook_id = "wap_push_guard", mode = PolicySnapshot.Mode.MODE_OBSERVE),
            ),
            confirm_timeout_ms = 30_000,
        )
        assertEquals(snapshot, PolicySnapshot.ADAPTER.decode(PolicySnapshot.ADAPTER.encode(snapshot)))
    }

    @Test
    fun emptySnapshotMeansObserve() {
        val snapshot = PolicySnapshot.ADAPTER.decode(ByteString.EMPTY)
        assertEquals(0L, snapshot.version)
        assertTrue(snapshot.hooks.isEmpty())
        val policy = PolicySnapshot.HookPolicy.ADAPTER.decode(ByteString.EMPTY)
        assertEquals(PolicySnapshot.Mode.MODE_UNSPECIFIED, policy.mode)
    }
}
