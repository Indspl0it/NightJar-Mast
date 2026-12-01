package dev.nightjar.mast.contract.ext

import com.google.common.truth.Truth.assertThat
import com.squareup.wire.Message
import nightjar.contract.v1.BackupRequest
import nightjar.contract.v1.BackupResult
import nightjar.contract.v1.DecoderStats
import nightjar.contract.v1.ExtAck
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.FileRead
import nightjar.contract.v1.FileReadResult
import nightjar.contract.v1.FirewallCommand
import nightjar.contract.v1.FirewallResult
import nightjar.contract.v1.FirewallRule
import nightjar.contract.v1.Frame
import nightjar.contract.v1.ModuleRequest
import nightjar.contract.v1.ModuleResult
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.OfflineDecodeRequest
import nightjar.contract.v1.OfflineDecodeResult
import nightjar.contract.v1.ProbeRequest
import nightjar.contract.v1.ProbeResult
import nightjar.contract.v1.QmdlChunk
import nightjar.contract.v1.QmdlWindowRequest
import nightjar.contract.v1.RawFrameRead
import nightjar.contract.v1.RawFrameReadResult
import nightjar.contract.v1.RawSource
import nightjar.contract.v1.RingClear
import nightjar.contract.v1.RingDrain
import nightjar.contract.v1.RingEvents
import nightjar.contract.v1.RingReplay
import nightjar.contract.v1.SnapshotBegin
import nightjar.contract.v1.SnapshotItem
import nightjar.contract.v1.SnapshotRecord
import nightjar.contract.v1.SnapshotStatus
import nightjar.contract.v1.SnapshotStatusRequest
import nightjar.contract.v1.SystemCommand
import nightjar.contract.v1.SystemCommandResult
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.junit.Test

/**
 * Round trip of every message of the IPC extension schema: each message alone and each one inside
 * a [Frame]. The Rust test of the IPC crate checks the same samples and the same golden bytes.
 */
class IpcExtRoundTripTest {

    private fun event(seq: Long) = NormalizedEvent(
        seq = seq,
        ts_elapsed_ns = 1_000L,
        sim = 0,
        ts_wall_ms = 1_700_000_000_000L,
        schema_minor = 1,
    )

    private fun command(requestId: Long) = SystemCommand(request_id = requestId, version = 1, txn_id = 77L)

    /** One sample of every system command variant, each with values that are not the defaults. */
    private val systemCommands: List<SystemCommand> = listOf(
        command(1).copy(allowed_network_types = SystemCommand.AllowedNetworkTypes(sim = 1, bitmask = 0b1_0110L)),
        command(2).copy(get_allowed_network_types = SystemCommand.GetAllowedNetworkTypes(sim = 0)),
        command(3).copy(airplane_mode = SystemCommand.AirplaneMode(on = true)),
        command(4).copy(
            diag_mdlog = SystemCommand.DiagMdlog(action = SystemCommand.DiagMdlog.Action.ACTION_START, file_size_mb = 64),
        ),
        command(5).copy(
            iptables = SystemCommand.Iptables(
                family = SystemCommand.Iptables.Family.FAMILY_V6,
                chain = "nj_out",
                op = SystemCommand.Iptables.Op.OP_APPEND_REJECT_UID,
                nflog_group = 3,
                uid = 10_123,
            ),
        ),
        command(7).copy(
            package_enable = SystemCommand.PackageEnable(
                package_name = "com.example.uploader",
                action = SystemCommand.PackageEnable.Action.ACTION_DISABLE_LOG_UPLOADER,
            ),
        ),
        command(8).copy(set_nightjar_prop = SystemCommand.SetNightjarProp(key = "persist.nightjar.mast.level", value_ = "l2")),
        command(9).copy(
            sepolicy_live = SystemCommand.SepolicyLive(
                provider = SystemCommand.RootProvider.ROOT_PROVIDER_MAGISK,
                ruleset = "allow nj_bridge self:qipcrtr_socket read",
            ),
        ),
        command(10).copy(
            module_install = SystemCommand.ModuleInstall(
                provider = SystemCommand.RootProvider.ROOT_PROVIDER_KERNEL_SU,
                staged_zip = "/data/local/tmp/nj-module.zip",
            ),
        ),
        command(11).copy(
            module_remove = SystemCommand.ModuleRemove(provider = SystemCommand.RootProvider.ROOT_PROVIDER_APATCH),
        ),
    )

    /** One sample of every extension message after the system commands. */
    private val otherMessages: List<Message<*, *>> = listOf(
        SystemCommandResult(
            request_id = -1L, // The largest uint64 value.
            version = 1,
            status = ExtStatus.EXT_STATUS_REFUSED,
            error_code = "refused",
            exit_code = -1,
            stdout = "line one\n".encodeUtf8(),
            stderr = byteArrayOf(0, -1, 7).toByteString(),
            truncated = true,
            prior_state = byteArrayOf(1, 2, 3).toByteString(),
        ),
        BackupRequest(request_id = 20L, version = 1, partitions = listOf("modemst1", "modemst2")),
        BackupResult(
            request_id = 20L,
            version = 1,
            status = ExtStatus.EXT_STATUS_OK,
            items = listOf(
                BackupResult.Item(
                    partition = "modemst1",
                    status = ExtStatus.EXT_STATUS_OK,
                    sha256 = ByteArray(32) { 0xAB.toByte() }.toByteString(),
                    size_bytes = 2_097_152L,
                    location = "backups/modemst1.img",
                ),
            ),
        ),
        FirewallCommand(
            request_id = 22L,
            version = 1,
            txn_id = 78L,
            op = FirewallCommand.Op.OP_REPLACE,
            rules = listOf(
                FirewallRule(
                    uid = 10_200,
                    network = FirewallRule.Network.NETWORK_MOBILE,
                    action = FirewallRule.Action.ACTION_BLOCK,
                ),
            ),
        ),
        FirewallResult(
            request_id = 22L,
            version = 1,
            status = ExtStatus.EXT_STATUS_OK,
            rules = listOf(
                FirewallRule(
                    uid = 10_201,
                    network = FirewallRule.Network.NETWORK_WIFI,
                    action = FirewallRule.Action.ACTION_ALLOW,
                ),
            ),
            attached = true,
        ),
        ProbeRequest(request_id = 24L, version = 1, timeout_ms = 5_000),
        ProbeResult(
            request_id = 24L,
            version = 1,
            status = ExtStatus.EXT_STATUS_TIMEOUT,
            error_code = "probe_timeout",
            report = "{\"tier\":\"T1\"}".encodeUtf8(),
        ),
        RingDrain(request_id = 26L, version = 1, from_seq = 100L, max_events = 500),
        RingReplay(request_id = 27L, version = 1, from_seq = 100L, to_seq = 200L, max_events = 50),
        RingEvents(
            request_id = 27L,
            version = 1,
            status = ExtStatus.EXT_STATUS_OK,
            events = listOf(event(100L), event(101L)),
            missing = 3L,
            last = true,
        ),
        RingClear(request_id = 29L, version = 1, up_to_seq = 99L),
        ExtAck(request_id = 29L, version = 1, status = ExtStatus.EXT_STATUS_BUSY, error_code = "ring_busy"),
        RawFrameRead(request_id = 31L, version = 1, boot_id = "boot-0001", raw_refs = listOf(0L, 1L, -1L)),
        RawFrameReadResult(
            request_id = 31L,
            version = 1,
            status = ExtStatus.EXT_STATUS_OK,
            items = listOf(
                RawFrameReadResult.Item(
                    raw_ref = 1L,
                    status = ExtStatus.EXT_STATUS_OK,
                    source = RawSource.RAW_SOURCE_F3,
                    data_ = "7e107d5e".decodeHex(),
                ),
                RawFrameReadResult.Item(
                    raw_ref = 2L,
                    status = ExtStatus.EXT_STATUS_NOT_FOUND,
                    source = RawSource.RAW_SOURCE_UNSPECIFIED,
                    data_ = ByteString.EMPTY,
                ),
            ),
        ),
        QmdlWindowRequest(
            request_id = 33L,
            version = 1,
            from_elapsed_ns = Long.MIN_VALUE,
            to_elapsed_ns = Long.MAX_VALUE,
            max_bytes = 8_388_608L,
        ),
        QmdlChunk(
            request_id = 33L,
            version = 1,
            status = ExtStatus.EXT_STATUS_OK,
            index = 4,
            data_ = ByteArray(300) { 1 }.toByteString(),
            last = false,
            total_bytes = 1_200L,
        ),
        FileRead(request_id = 35L, version = 1, path = "/vendor/etc/gps.conf", offset = 4_096L, max_bytes = 65_536),
        FileReadResult(
            request_id = 35L,
            version = 1,
            status = ExtStatus.EXT_STATUS_TOO_LARGE,
            error_code = "too_large",
            file_size = 9_000_000L,
            eof = false,
        ),
        OfflineDecodeRequest(
            request_id = 37L,
            version = 1,
            format = OfflineDecodeRequest.Format.FORMAT_QMDL2,
            index = 0,
            data_ = "10007e".decodeHex(),
            last = true,
        ),
        OfflineDecodeResult(
            request_id = 37L,
            version = 1,
            status = ExtStatus.EXT_STATUS_OK,
            events = listOf(event(1L)),
            stats = DecoderStats(window_ms = 1_000, f3_total = 10, f3_unmatched = 2, f3_stripped = 1, meta_total = 5),
            last = true,
        ),
        ModuleRequest(
            request_id = 41L,
            version = 1,
            txn_id = 80L,
            endpoint = ModuleRequest.Endpoint.ENDPOINT_OVERLAY,
            name = "gps_conf",
            values = mapOf("SUPL_HOST" to "supl.example", "SUPL_PORT" to "7275"),
        ),
        ModuleResult(
            request_id = 41L,
            version = 1,
            status = ExtStatus.EXT_STATUS_UNSUPPORTED,
            error_code = "no_module",
            module_present = false,
            readback = mapOf("état" to "ünïcode ✓"),
        ),
        SnapshotBegin(
            request_id = 43L,
            version = 1,
            scope = SnapshotBegin.Scope.SCOPE_SIM,
            sim_slot = 1,
            framework_items = listOf(
                SnapshotItem(
                    key = "toggle:n1_mode",
                    state = SnapshotItem.State.STATE_VALUE,
                    value_ = "true",
                    provenance = SnapshotItem.Provenance.PROVENANCE_LIVE,
                ),
                SnapshotItem(
                    key = "oplus_sa_mode",
                    state = SnapshotItem.State.STATE_UNKNOWN,
                    reason = "timeout",
                ),
            ),
            sim_serial_digits = "0123456789".encodeUtf8(),
        ),
        SnapshotRecord(
            request_id = 44L,
            version = 1,
            txn_id = 81L,
            item = SnapshotItem(
                key = "setting:global:assisted_gps_enabled",
                state = SnapshotItem.State.STATE_ABSENT,
                provenance = SnapshotItem.Provenance.PROVENANCE_JOURNAL,
            ),
            sim_slot = -1,
        ),
        SnapshotStatusRequest(request_id = 45L, version = 1),
        SnapshotStatus(
            request_id = 46L,
            version = 1,
            status = ExtStatus.EXT_STATUS_OK,
            state = SnapshotStatus.State.STATE_SEALED_PARTIAL,
            origin = SnapshotStatus.Origin.ORIGIN_AFTER_EARLIER_INSTALL,
            generation = 7L,
            unknown_items = listOf(
                SnapshotItem(key = "oplus_sa_mode", state = SnapshotItem.State.STATE_UNKNOWN, reason = "timeout"),
            ),
            sim_key_prefixes = listOf("a1b2", "c3d4"),
            open_journal_entries = 2,
        ),
    )

    private val allMessages: List<Message<*, *>> = systemCommands + otherMessages

    /** Wraps [message] in the [Frame] body that carries its type. */
    private fun frameOf(message: Message<*, *>): Frame = when (message) {
        is SystemCommand -> Frame(system_command = message)
        is SystemCommandResult -> Frame(system_command_result = message)
        is BackupRequest -> Frame(backup_request = message)
        is BackupResult -> Frame(backup_result = message)
        is FirewallCommand -> Frame(firewall_command = message)
        is FirewallResult -> Frame(firewall_result = message)
        is ProbeRequest -> Frame(probe_request = message)
        is ProbeResult -> Frame(probe_result = message)
        is RingDrain -> Frame(ring_drain = message)
        is RingReplay -> Frame(ring_replay = message)
        is RingEvents -> Frame(ring_events = message)
        is RingClear -> Frame(ring_clear = message)
        is ExtAck -> Frame(ext_ack = message)
        is RawFrameRead -> Frame(raw_frame_read = message)
        is RawFrameReadResult -> Frame(raw_frame_read_result = message)
        is QmdlWindowRequest -> Frame(qmdl_window_request = message)
        is QmdlChunk -> Frame(qmdl_chunk = message)
        is FileRead -> Frame(file_read = message)
        is FileReadResult -> Frame(file_read_result = message)
        is OfflineDecodeRequest -> Frame(offline_decode_request = message)
        is OfflineDecodeResult -> Frame(offline_decode_result = message)
        is ModuleRequest -> Frame(module_request = message)
        is ModuleResult -> Frame(module_result = message)
        is SnapshotBegin -> Frame(snapshot_begin = message)
        is SnapshotRecord -> Frame(snapshot_record = message)
        is SnapshotStatusRequest -> Frame(snapshot_status_request = message)
        is SnapshotStatus -> Frame(snapshot_status = message)
        else -> throw IllegalArgumentException("not an extension message: ${message::class.simpleName}")
    }

    /** The field number of the first key in [bytes]: the body number of an encoded frame. */
    private fun firstTag(bytes: ByteArray): Int {
        val key = Buffer().write(bytes).readVarint()
        return key ushr 3
    }

    private fun Buffer.readVarint(): Int {
        var result = 0
        var shift = 0
        while (shift < 32) {
            val b = readByte().toInt()
            result = result or ((b and 0x7F) shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
        }
        throw IllegalStateException("The key varint is longer than 5 bytes")
    }

    @Test
    fun everyExtensionMessageRoundTripsAlone() {
        for (message in allMessages) {
            @Suppress("UNCHECKED_CAST")
            val adapter = message.adapter as com.squareup.wire.ProtoAdapter<Message<*, *>>
            assertThat(adapter.decode(adapter.encode(message))).isEqualTo(message)
        }
    }

    @Test
    fun everySystemCommandVariantRoundTrips() {
        assertThat(systemCommands).hasSize(10)
        for (command in systemCommands) {
            assertThat(SystemCommand.ADAPTER.decode(command.encode())).isEqualTo(command)
        }
        // Each sample sets a different variant of the command group.
        val variants = systemCommands.map { cmd ->
            listOfNotNull(
                cmd.allowed_network_types, cmd.get_allowed_network_types, cmd.airplane_mode, cmd.diag_mdlog,
                cmd.iptables, cmd.package_enable, cmd.set_nightjar_prop, cmd.sepolicy_live,
                cmd.module_install, cmd.module_remove,
            ).single()::class
        }
        assertThat(variants.toSet()).hasSize(10)
    }

    @Test
    fun everyExtensionMessageRoundTripsInsideAFrame() {
        for (message in allMessages) {
            val frame = frameOf(message)
            assertThat(Frame.ADAPTER.decode(frame.encode())).isEqualTo(frame)
        }
    }

    @Test
    fun theSamplesCoverEveryExtensionBodyNumber() {
        val tags = allMessages.map { firstTag(frameOf(it).encode()) }.toSet()

        assertThat(tags).isEqualTo((FIRST_EXT_TAG..LAST_EXT_TAG).toSet() - RESERVED_EXT_TAGS)
    }

    @Test
    fun defaultMessagesRoundTripAsEmptyBytes() {
        assertThat(ExtAck().encode()).isEmpty()
        assertThat(SystemCommand.ADAPTER.decode(SystemCommand().encode())).isEqualTo(SystemCommand())
        assertThat(ModuleResult.ADAPTER.decode(ModuleResult().encode())).isEqualTo(ModuleResult())
        assertThat(OfflineDecodeResult.ADAPTER.decode(OfflineDecodeResult().encode())).isEqualTo(OfflineDecodeResult())
    }

    @Test
    fun extAckHasTheSharedGoldenBytes() {
        val ack = ExtAck(request_id = 1L, version = 1, status = ExtStatus.EXT_STATUS_OK, error_code = "x")
        val golden = "080110011801220178".decodeHex()

        assertThat(ack.encodeByteString()).isEqualTo(golden)
        assertThat(ExtAck.ADAPTER.decode(golden)).isEqualTo(ack)
    }

    @Test
    fun unsignedValuesAboveTheSignedRangeSurvive() {
        val read = RawFrameRead(request_id = Long.MIN_VALUE, version = -1, raw_refs = listOf(-1L, Long.MIN_VALUE))

        val back = RawFrameRead.ADAPTER.decode(read.encode())

        assertThat(back.request_id).isEqualTo(Long.MIN_VALUE)
        assertThat(back.version).isEqualTo(-1)
        assertThat(back.raw_refs).containsExactly(-1L, Long.MIN_VALUE).inOrder()
    }

    private companion object {
        const val FIRST_EXT_TAG = 18
        const val LAST_EXT_TAG = 46

        /** The body numbers of the removed USB requests. They are reserved and never used again. */
        val RESERVED_EXT_TAGS = setOf(39, 40)
    }
}
