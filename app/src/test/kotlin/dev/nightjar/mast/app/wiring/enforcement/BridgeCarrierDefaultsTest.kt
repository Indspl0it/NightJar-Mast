package dev.nightjar.mast.app.wiring.enforcement

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.DeviceReadResult
import dev.nightjar.mast.dal.api.provider.extra.ModemConfig
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigId
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigProvider
import dev.nightjar.mast.enforcement.actions.nv_knob_explorer.CarrierDefault
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.McfgDefault
import nightjar.contract.v1.McfgDefaultsResult
import okio.ByteString.Companion.toByteString
import org.junit.Test

class BridgeCarrierDefaultsTest {
    private val id = ModemConfigId("0a0b0c0d")
    private val path = "/nv/item_files/modem/nas/mm5g_rej27_eplmns"

    private class Configs(
        var active: DeviceReadResult<ModemConfigId?>,
        var listed: DeviceReadResult<List<ModemConfig>> = DeviceReadResult.Known(emptyList()),
    ) : ModemConfigProvider {
        var activeReads = 0

        override val meta = PluginMeta("test_configs", 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), emptySet())

        override suspend fun configs() = listed

        override suspend fun activeConfig(): DeviceReadResult<ModemConfigId?> {
            activeReads++
            return active
        }

        override suspend fun select(
            id: ModemConfigId,
            expectedPrevious: ModemConfigId?,
            txn: TxnId,
        ): ControlResult = error("not used")

        override suspend fun revertSelection(
            previous: ModemConfigId,
            txn: TxnId,
        ): ControlResult = error("not used")
    }

    private fun answer(vararg defaults: McfgDefault) = CommandOutcome.Success(
        McfgDefaultsResult.ADAPTER.encode(McfgDefaultsResult(image_name = "Carrier_volte", defaults = defaults.toList())),
    )

    @Test
    fun aValueOfTheImageIsTheCarrierDefault() = runTest {
        val configs = Configs(DeviceReadResult.Known(id))
        val defaults = BridgeCarrierDefaults(
            configs,
            { _, _, _ -> answer(McfgDefault(path = path, present = true, value_ = byteArrayOf(7, 1).toByteString())) },
            { 0L },
        )

        assertThat(defaults.defaultOf(path)).isEqualTo(CarrierDefault.Value(byteArrayOf(7, 1)))
    }

    @Test
    fun aFileThatTheImageDoesNotSetIsNotSet() = runTest {
        val defaults = BridgeCarrierDefaults(
            Configs(DeviceReadResult.Known(id)),
            { _, _, _ -> answer(McfgDefault(path = path, present = false)) },
            { 0L },
        )

        assertThat(defaults.defaultOf(path)).isEqualTo(CarrierDefault.NotSet)
    }

    @Test
    fun theDescriptionAndTheVersionGoToTheBridgeAsOtherNames() = runTest {
        val configs = Configs(
            DeviceReadResult.Known(id),
            DeviceReadResult.Known(listOf(ModemConfig(id, "Carrier_volte", 0x0A011A32L))),
        )
        var seen: List<ByteArray> = emptyList()
        val defaults = BridgeCarrierDefaults(
            configs,
            { _, alts, _ -> seen = alts; answer(McfgDefault(path = path, present = false)) },
            { 0L },
        )

        defaults.defaultOf(path)

        assertThat(seen.map { it.toList() }).containsExactly(
            "Carrier_volte".toByteArray().toList(),
            listOf<Byte>(0x32, 0x1A, 0x01, 0x0A),
        ).inOrder()
    }

    @Test
    fun noActiveConfigurationGivesAnUnknownDefaultAndNoBridgeCall() = runTest {
        var calls = 0
        val defaults = BridgeCarrierDefaults(
            Configs(DeviceReadResult.Known(null)),
            { _, _, _ -> calls++; CommandOutcome.Timeout },
            { 0L },
        )

        assertThat(defaults.defaultOf(path)).isEqualTo(CarrierDefault.Unknown(BridgeCarrierDefaults.NO_ACTIVE))
        assertThat(calls).isEqualTo(0)
    }

    @Test
    fun aPhoneWithoutAnImageFolderGivesAnUnknownDefaultWithTheReason() = runTest {
        val defaults = BridgeCarrierDefaults(
            Configs(DeviceReadResult.Known(id)),
            { _, _, _ -> CommandOutcome.Unsupported },
            { 0L },
        )

        assertThat(defaults.defaultOf(path)).isEqualTo(CarrierDefault.Unknown("no_image_folder"))
    }

    @Test
    fun aFailureOfTheWholeConfigurationIsRememberedForAWhile() = runTest {
        var calls = 0
        var now = 0L
        val defaults = BridgeCarrierDefaults(
            Configs(DeviceReadResult.Known(id)),
            { _, _, _ -> calls++; CommandOutcome.Failed("image_not_found") },
            { now },
        )

        assertThat(defaults.defaultOf(path)).isEqualTo(CarrierDefault.Unknown("image_not_found"))
        assertThat(defaults.defaultOf("$path/2")).isEqualTo(CarrierDefault.Unknown("image_not_found"))
        assertThat(calls).isEqualTo(1)

        now = BridgeCarrierDefaults.FAILURE_TTL_MS + 1
        defaults.defaultOf(path)
        assertThat(calls).isEqualTo(2)
    }

    @Test
    fun aTimeoutIsNotRememberedAndTheActiveConfigurationIsReadOnceForAList() = runTest {
        val configs = Configs(DeviceReadResult.Known(id))
        var calls = 0
        val defaults = BridgeCarrierDefaults(configs, { _, _, _ -> calls++; CommandOutcome.Timeout }, { 0L })

        assertThat(defaults.defaultOf(path)).isEqualTo(CarrierDefault.Unknown("lookup_timeout"))
        defaults.defaultOf(path)

        assertThat(calls).isEqualTo(2)
        assertThat(configs.activeReads).isEqualTo(1)
    }
}
