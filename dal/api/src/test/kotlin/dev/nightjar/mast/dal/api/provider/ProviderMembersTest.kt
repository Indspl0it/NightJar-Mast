package dev.nightjar.mast.dal.api.provider

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.Plugin
import org.junit.Test
import kotlin.reflect.KClass
import kotlin.reflect.full.isSubclassOf

/**
 * Checks that each device layer provider interface exposes exactly the agreed members, and that
 * each one is a plug-in.
 */
class ProviderMembersTest {

    @Test
    fun everyProviderIsAPlugin() {
        PROVIDER_INTERFACES.forEach { type ->
            assertThat(type.java.isInterface).isTrue()
            assertThat(type.isSubclassOf(Plugin::class)).isTrue()
        }
    }

    @Test
    fun observationProviderHasExactlyTheAgreedMembers() = assertMembers(
        ObservationProvider::class,
        "val backendId: String",
        "suspend probe(ctx: ProbeContext): Map<CapabilityId, Availability>",
        "suspend start(config: ObservationConfig): Unit",
        "suspend stop(): Unit",
        "events(): Flow<NormalizedEvent>",
        "val health: StateFlow<ProviderHealth>",
    )

    @Test
    fun modemCommandChannelHasExactlyTheAgreedMembers() = assertMembers(
        ModemCommandChannel::class,
        "val state: StateFlow<ChannelState>",
        "suspend execute(command: ModemCommand, timeout: Duration): CommandOutcome",
    )

    @Test
    fun modemCommandChannelTimeoutHasADefault() {
        val execute = ModemCommandChannel::class.members.single { it.name == "execute" }
        val timeout = execute.valueParameters.single { it.name == "timeout" }
        assertThat(timeout.isOptional).isTrue()
    }

    @Test
    fun nvStoreHasExactlyTheAgreedMembers() = assertMembers(
        NvStore::class,
        "allowList(): List<NvAllowListEntry>",
        "suspend read(path: String): NvReadResult",
        "suspend stat(path: String): NvStat?",
        "suspend list(dir: String): List<NvEntry>",
        "suspend write(path: String, bytes: ByteArray, expectPrev: ExpectPrev, txn: TxnId): ControlResult",
        "suspend delete(path: String, expectPrev: ExpectPrev, txn: TxnId): ControlResult",
    )

    @Test
    fun radioPolicyProviderHasExactlyTheAgreedMembers() = assertMembers(
        RadioPolicyProvider::class,
        "suspend allowedNetTypes(sim: SimSlot): NetTypeSet",
        "suspend setAllowedNetTypes(sim: SimSlot, netTypes: NetTypeSet, reason: NetTypeReason, txn: TxnId): " +
            "ControlResult",
        "suspend nullCipherAllowed(): Boolean?",
        "suspend setNullCipherAllowed(allowed: Boolean, txn: TxnId): ControlResult",
        "suspend transparency(): TransparencyState",
        "suspend setTransparency(identifierDisclosure: Boolean, securityAlgorithms: Boolean, txn: TxnId): " +
            "ControlResult",
        "suspend n1Mode(sim: SimSlot): Boolean?",
        "suspend setN1Mode(sim: SimSlot, enabled: Boolean, txn: TxnId): ControlResult",
        "suspend bandPreference(sim: SimSlot): BandPreference",
        "suspend setBandPreference(sim: SimSlot, pref: BandPreference, txn: TxnId): ControlResult",
        "suspend radioPower(): RadioPowerState",
        "suspend setAirplaneMode(on: Boolean, txn: TxnId): ControlResult",
        "suspend requestReselection(sim: SimSlot, txn: TxnId): ControlResult",
        "suspend avoidCell(sim: SimSlot, cell: CellKey, duration: Duration, txn: TxnId): ControlResult",
        "suspend clearAvoidCell(sim: SimSlot, cell: CellKey, txn: TxnId): ControlResult",
        "suspend restartModem(txn: TxnId): ControlResult",
    )

    @Test
    fun modemInfoProviderHasExactlyTheAgreedMembers() = assertMembers(
        ModemInfoProvider::class,
        "suspend buildInfo(): ModemBuildInfo",
        "val modemState: StateFlow<ModemRunState>",
        "suspend qdbStatus(): QdbStatus",
    )

    @Test
    fun simProviderHasExactlyTheAgreedMembers() = assertMembers(
        SimProvider::class,
        "val slots: StateFlow<List<SimInfo>>",
        "suspend readEf(sim: SimSlot, ef: ElementaryFile): EfReadResult",
        "suspend homePlmn(sim: SimSlot): Plmn?",
        "suspend suciProvisioning(sim: SimSlot): SuciProvisioning?",
        "suspend esimProfiles(): List<EsimProfile>",
        "suspend carrierPrivilegedPackages(sim: SimSlot): List<CarrierPrivilegeObserved>",
    )

    @Test
    fun locationControlProviderHasExactlyTheAgreedMembers() = assertMembers(
        LocationControlProvider::class,
        "suspend state(): LocationControlState",
        "suspend setSupl(config: SuplConfig, txn: TxnId): ControlResult",
        "suspend setXtra(enabled: Boolean, txn: TxnId): ControlResult",
        "suspend setLppEnabled(enabled: Boolean, txn: TxnId): ControlResult",
        "suspend setMdtDisabled(disabled: Boolean, txn: TxnId): ControlResult",
        "suspend setLegacyKnob(knob: String, value: ByteArray, txn: TxnId): ControlResult",
        "appliesLive(control: LocationControl): Boolean",
    )

    @Test
    fun oemExtensionHasExactlyTheAgreedMembers() = assertMembers(
        OemExtension::class,
        "val vendor: String",
        "matches(profile: DeviceProfileView): Boolean",
        "suspend probe(ctx: ProbeContext): Map<CapabilityId, Availability>",
        "events(): Flow<NormalizedEvent>",
        "actions(): List<Plugin>",
        "uiContributionIds(): Set<String>",
    )

    private fun assertMembers(type: KClass<*>, vararg expected: String) {
        val actual = type.members
            .filter { it.name !in INHERITED_MEMBER_NAMES }
            .map { it.signature() }

        assertThat(actual).containsExactlyElementsIn(expected.toList())
    }

    private companion object {
        /** Members from [Plugin] and [Any], which every interface inherits. */
        val INHERITED_MEMBER_NAMES: Set<String> = setOf("meta", "equals", "hashCode", "toString")
    }
}
