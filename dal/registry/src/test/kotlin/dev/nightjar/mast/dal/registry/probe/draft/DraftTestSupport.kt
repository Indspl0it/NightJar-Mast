package dev.nightjar.mast.dal.registry.probe.draft

import dev.nightjar.mast.dal.api.fakes.FakeNvStore
import dev.nightjar.mast.dal.registry.chipset.ChipsetTestData
import dev.nightjar.mast.dal.registry.lint.JsonArray
import dev.nightjar.mast.dal.registry.lint.JsonBoolean
import dev.nightjar.mast.dal.registry.lint.JsonNumber
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonParser
import dev.nightjar.mast.dal.registry.lint.JsonString
import dev.nightjar.mast.dal.registry.lint.JsonValue
import dev.nightjar.mast.dal.registry.lint.LintFixtures
import dev.nightjar.mast.dal.registry.probe.checks.ProbeRig
import kotlinx.coroutines.awaitCancellation

/** Synthetic values for the draft tests. */
internal object DraftFixtures {
    const val MANUFACTURER: String = "TestMaker"
    const val MODEL: String = "TM-1"
    const val FINGERPRINT: String = "TestMaker/tm1_eea/tm1:15/TEST.1/42:user/release-keys"
    const val BUILD_ID: String = "TEST.1"
    const val QDB_PATH: String = "image/testplatform/qdsp6m.qdb"
    const val MODEM_BUILD: String = "TEST.MODEM.1.0-00042"

    /** Files of a small synthetic modem file tree. */
    val EFS_FILES: Map<String, ByteArray> = mapOf(
        "/nv/item_files/modem/lte/rrc/feature_x" to byteArrayOf(1),
        "/nv/item_files/modem/lte/rrc/cap/deep/deeper/too_deep" to byteArrayOf(1),
        "/nv/item_files/ims/setting" to byteArrayOf(0),
        "/nv/item_files/rfnv/cal_1" to byteArrayOf(9),
        "/nv/item_files/mcfg/config" to byteArrayOf(9),
    )

    val SERVICE_LINES: List<String> = listOf(
        "Found 4 services:",
        "0\tvendor.qti.hardware.radio.qcrilhook.IQtiOemHook/oemhook0: " +
            "[vendor.qti.hardware.radio.qcrilhook.IQtiOemHook]",
        "1\tphone: [com.android.internal.telephony.ITelephony]",
        "2\tvendor.testmaker.hardware.radio.IRadioExt/slot1: [vendor.testmaker.hardware.radio.IRadioExt]",
        "3\textphone: [org.codeaurora.internal.IExtTelephony]",
    )

    val VINTF: List<VintfHal> = listOf(
        VintfHal("vendor.qti.hardware.radio.ims", listOf("IImsRadio/imsradio0")),
        VintfHal("android.hardware.radio", listOf("IRadio/slot1")),
    )
}

/** An in-memory [DraftSources]. A method name in [hang] suspends; one in [throwOn] throws. */
internal class FakeDraftSources : DraftSources {
    var services: List<String>? = DraftFixtures.SERVICE_LINES
    var vintf: List<VintfHal>? = DraftFixtures.VINTF
    var qdb: QdbIdentity? = QdbIdentity(
        guid = LintFixtures.MAIN_GUID,
        sha256 = LintFixtures.MAIN_SHA256,
        buildId = DraftFixtures.MODEM_BUILD,
        path = DraftFixtures.QDB_PATH,
    )
    var bridge: BridgeIntegrity? = BridgeIntegrity(releaseSigned = true, debugKey = false)
    override var appDebuggable: Boolean = false
    val hang: MutableSet<String> = mutableSetOf()
    val throwOn: MutableSet<String> = mutableSetOf()

    private suspend fun <T> answer(method: String, value: T): T {
        if (method in hang) awaitCancellation()
        if (method in throwOn) throw IllegalStateException("injected failure in $method")
        return value
    }

    override suspend fun serviceList(): List<String>? = answer("serviceList", services)

    override suspend fun vintfHals(): List<VintfHal>? = answer("vintfHals", vintf)

    override suspend fun qdbIdentity(): QdbIdentity? = answer("qdbIdentity", qdb)

    override suspend fun bridgeIntegrity(): BridgeIntegrity? = answer("bridgeIntegrity", bridge)
}

/** The fakes for one draft test. The probe fakes come from the capability probe tests. */
internal class DraftRig {
    val probeRig = ProbeRig()
    val draftSources = FakeDraftSources()
    val efsStore = FakeNvStore(files = DraftFixtures.EFS_FILES)
    var maps: Map<String, String> = mapOf(LintFixtures.MAIN_SHA256 to LintFixtures.MAP_ID)

    init {
        probeRig.sources.properties[ProbeDrafter.PROP_MANUFACTURER] = DraftFixtures.MANUFACTURER
        probeRig.sources.properties[ProbeDrafter.PROP_MODEL] = DraftFixtures.MODEL
        probeRig.sources.properties[ProbeDrafter.PROP_FINGERPRINT] = DraftFixtures.FINGERPRINT
        probeRig.sources.properties[ProbeDrafter.PROP_BUILD_ID] = DraftFixtures.BUILD_ID
    }

    fun drafter(f3MapForDigest: (String) -> String? = { maps[it] }): ProbeDrafter = ProbeDrafter(
        probe = probeRig.probe(),
        probeSources = probeRig.sources,
        draftSources = draftSources,
        efsLister = EfsLister.of(efsStore),
        chipsets = ChipsetTestData.bundled(),
        f3MapForDigest = f3MapForDigest,
        clockMs = { ProbeRig.START_MS },
    )
}

/** Small JSON readers for the assertions. */
internal object J {
    fun parse(text: String): JsonObject = JsonParser().parse(text.toByteArray()) as JsonObject

    fun JsonValue?.o(key: String): JsonObject = (this as JsonObject)[key] as JsonObject

    fun JsonValue?.a(key: String): JsonArray = (this as JsonObject)[key] as JsonArray

    fun JsonValue?.s(key: String): String? = ((this as JsonObject)[key] as? JsonString)?.value

    fun JsonValue?.n(key: String): Long? = ((this as JsonObject)[key] as? JsonNumber)?.asLong

    fun JsonValue?.b(key: String): Boolean? = ((this as JsonObject)[key] as? JsonBoolean)?.value

    fun JsonArray.texts(): List<String> = items.map { (it as JsonString).value }
}
