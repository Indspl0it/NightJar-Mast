package dev.nightjar.mast.dal.api.provider

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import kotlin.reflect.KClass
import kotlin.reflect.KType

/**
 * Checks that no type of the device layer API, and no member of a provider interface, names a
 * vendor, a chipset or a transport.
 *
 * The test starts at the provider interfaces and follows every type in their signatures, the
 * nested types and the subtypes of sealed types, so a new model type is checked without a change
 * to this test.
 */
class VendorNeutralNamesTest {

    private val reachable: Set<KClass<*>> = collectReachableTypes()

    @Test
    fun everyModelTypeIsReachableFromTheProviders() {
        val names = reachable.mapNotNull { it.simpleName }

        assertThat(names).containsAtLeastElementsIn(EXPECTED_MODEL_TYPES)
    }

    @Test
    fun noTypeNamesAVendorChipsetOrTransport() {
        reachable.forEach { type ->
            val name = type.simpleName ?: return@forEach
            assertWithMessage("Type ${type.qualifiedName} names a vendor, chipset or transport")
                .that(words(name).intersect(BANNED_WORDS))
                .isEmpty()
        }
    }

    @Test
    fun noProviderMemberNamesAVendorChipsetOrTransport() {
        PROVIDER_INTERFACES.forEach { type ->
            type.members.forEach { member ->
                val names = listOf(member.name) + member.valueParameters.mapNotNull { it.name }
                names.forEach { name ->
                    assertWithMessage("${type.simpleName}.$name names a vendor, chipset or transport")
                        .that(words(name).intersect(BANNED_WORDS))
                        .isEmpty()
                }
            }
        }
    }

    @Test
    fun wordSplitFindsABannedWordInACamelCaseName() {
        assertThat(words("QmiRead")).contains("qmi")
        assertThat(words("readQualcommNv")).contains("qualcomm")
        assertThat(words("DIAG_MASK")).contains("diag")
    }

    private fun collectReachableTypes(): Set<KClass<*>> {
        val seen = mutableSetOf<KClass<*>>()
        val queue = ArrayDeque<KClass<*>>(PROVIDER_INTERFACES + ModemCommand::class)
        while (queue.isNotEmpty()) {
            val type = queue.removeFirst()
            if (!type.isOwnType() || !seen.add(type)) continue
            type.members.forEach { member ->
                member.returnType.classes().forEach(queue::addLast)
                member.valueParameters.forEach { param -> param.type.classes().forEach(queue::addLast) }
            }
            type.nestedClasses.forEach(queue::addLast)
            type.sealedSubclasses.forEach(queue::addLast)
        }
        return seen
    }

    private fun KType.classes(): List<KClass<*>> {
        val own = listOfNotNull(classifier as? KClass<*>)
        return own + arguments.flatMap { it.type?.classes().orEmpty() }
    }

    private fun KClass<*>.isOwnType(): Boolean = qualifiedName?.startsWith(OWN_PACKAGE) == true

    private companion object {
        const val OWN_PACKAGE = "dev.nightjar.mast.dal.api."

        /** Vendor, chipset and transport words, all lower case. */
        val BANNED_WORDS: Set<String> = setOf(
            // Vendors and device families.
            "qualcomm", "qcom", "mediatek", "mtk", "samsung", "google", "pixel", "oplus", "oneplus", "oppo",
            "realme", "xiaomi", "huawei", "unisoc", "spreadtrum", "hisilicon", "iradio",
            // Chipsets and modem families.
            "snapdragon", "msm", "sdm", "exynos", "shannon", "kirin", "balong", "dimensity", "helio", "tensor",
            // Transports and IPC.
            "qmi", "qrtr", "diag", "hdlc", "hidl", "aidl", "binder", "ril", "qmuxd", "ccci",
        )

        val EXPECTED_MODEL_TYPES: List<String> = listOf(
            "ProbeContext", "ObservationConfig", "MaskSet", "ProviderHealth", "ChannelState", "CommandOutcome",
            "NvAllowListEntry", "NvReadResult", "NvStat", "NvEntry", "ExpectPrev", "NetTypeSet", "NetTypeReason",
            "TransparencyState", "BandPreference", "RadioPowerState", "ModemRunState", "QdbStatus", "SimInfo",
            "ElementaryFile", "EfReadResult", "Plmn", "EsimProfile", "LocationControlState", "SuplConfig",
            "LocationControl",
        )

        /** Splits a camel-case or snake-case name into lower-case words. */
        fun words(name: String): Set<String> = name.split('_')
            .flatMap { part -> part.split(Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")) }
            .filter { it.isNotEmpty() }
            .map { it.lowercase() }
            .toSet()
    }
}
