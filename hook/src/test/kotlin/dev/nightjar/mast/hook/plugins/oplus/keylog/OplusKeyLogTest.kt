package dev.nightjar.mast.hook.plugins.oplus.keylog

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.entry.HookScopeData
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.concurrent.thread

class KeyLogTranslatorTest {
    @Test
    fun aRecordGivesOneRawEventWithTheFourIntegers() {
        val event = KeyLogTranslator.toRawEvent(KeyLogRecord(70, packedSlotAndNetworkType = 1, errcode = 975, isMessage = 0), 0, 100L, 7L)

        assertThat(event.source).isEqualTo(Source.SOURCE_OKL)
        assertThat(event.confidence).isEqualTo(Confidence.CONFIDENCE_HIGH)
        assertThat(event.backend).isEqualTo("oplus")
        assertThat(event.sim).isEqualTo(0)
        assertThat(event.seq).isEqualTo(100L)
        assertThat(event.ts_elapsed_ns).isEqualTo(100L)
        assertThat(event.ts_wall_ms).isEqualTo(7L)
        assertThat(event.fake_bs_blocked).isNull()
        assertThat(event.paging_observed).isNull()
        val raw = event.generic_event!!
        assertThat(raw.type).isEqualTo("oplus_keylog")
        assertThat(raw.fields).containsExactly(
            "type", "70",
            "errcode", "975",
            "packed_slot_and_network_type", "1",
            "is_message", "0",
        )
    }

    @Test
    fun everyTypeIsSentRawWithoutAMeaning() {
        // The hook has no type table: the app reads the type numbers from the device profile.
        for (type in listOf(0, 19, 70, 141, 220, -1, Int.MIN_VALUE, Int.MAX_VALUE)) {
            val event = KeyLogTranslator.toRawEvent(KeyLogRecord(type, 0, 0, 0), 0, 1L, 1L)

            assertThat(event.generic_event!!.fields["type"]).isEqualTo(type.toString())
            assertThat(event.fake_bs_blocked).isNull()
            assertThat(event.paging_observed).isNull()
        }
    }

    @Test
    fun theFieldNamesAreTheNamesTheAppReads() {
        assertThat(KeyLogTranslator.RAW_EVENT_TYPE).isEqualTo("oplus_keylog")
        assertThat(KeyLogTranslator.FIELD_TYPE).isEqualTo("type")
        assertThat(KeyLogTranslator.FIELD_ERRCODE).isEqualTo("errcode")
        assertThat(KeyLogTranslator.FIELD_PACKED).isEqualTo("packed_slot_and_network_type")
        assertThat(KeyLogTranslator.FIELD_IS_MESSAGE).isEqualTo("is_message")
    }

    @Test
    fun simComesFromThePhoneIdFirst() {
        val record = KeyLogRecord(70, packedSlotAndNetworkType = 10, errcode = 1, isMessage = 0)

        assertThat(KeyLogTranslator.simOf(record, phoneId = 0)).isEqualTo(0)
        assertThat(KeyLogTranslator.simOf(record, phoneId = null)).isEqualTo(1)
        assertThat(KeyLogTranslator.toRawEvent(record, null, 1L, 1L).sim).isEqualTo(1)
    }

    @Test
    fun invalidPhoneIdFallsBackToThePackedSlot() {
        // (29 and 31) is 29, so the packed slot is 2. A packed value of -1 gives 31, so slot 3.
        assertThat(KeyLogTranslator.simOf(KeyLogRecord(70, 29, 0, 0), phoneId = -1)).isEqualTo(2)
        assertThat(KeyLogTranslator.simOf(KeyLogRecord(70, 0, 0, 0), phoneId = 99)).isEqualTo(0)
        assertThat(KeyLogTranslator.simOf(KeyLogRecord(70, -1, 0, 0), phoneId = null)).isEqualTo(3)
    }

    @Test
    fun extremeValuesAreCarriedAsReported() {
        val event = KeyLogTranslator.toRawEvent(KeyLogRecord(70, Int.MIN_VALUE, -5, Int.MAX_VALUE), 0, Long.MAX_VALUE, 1L)

        assertThat(event.seq).isEqualTo(Long.MAX_VALUE)
        assertThat(event.generic_event!!.fields).containsEntry("errcode", "-5")
        assertThat(event.generic_event!!.fields).containsEntry("packed_slot_and_network_type", Int.MIN_VALUE.toString())
        assertThat(event.generic_event!!.fields).containsEntry("is_message", Int.MAX_VALUE.toString())
    }
}

class KeyLogCounterTest {
    @Test
    fun countsEachType() {
        val counter = KeyLogCounter()

        counter.count(19)
        counter.count(19)
        counter.count(230)

        assertThat(counter.countOf(19)).isEqualTo(2)
        assertThat(counter.countOf(230)).isEqualTo(1)
        assertThat(counter.countOf(70)).isEqualTo(0)
    }

    @Test
    fun distinctTypesAreBounded() {
        val counter = KeyLogCounter()

        repeat(KeyLogCounter.MAX_TYPES) { assertThat(counter.count(it)).isTrue() }
        repeat(20) { assertThat(counter.count(KeyLogCounter.MAX_TYPES + it)).isFalse() }
        assertThat(counter.count(0)).isTrue()

        assertThat(counter.typeCount).isEqualTo(KeyLogCounter.MAX_TYPES)
        assertThat(counter.overflowCount).isEqualTo(20)
        assertThat(counter.countOf(0)).isEqualTo(2)
    }

    @Test
    fun countingFromManyThreadsLosesNothing() {
        val counter = KeyLogCounter()

        val threads = (1..4).map { thread { repeat(1_000) { counter.count(19) } } }
        threads.forEach { it.join() }

        assertThat(counter.countOf(19)).isEqualTo(4_000)
    }
}

class OplusKeyLogPluginTest {
    private val plugin = OplusKeyLogPlugin()

    @Test
    fun runsInThePhoneProcessWithAValidId() {
        assertThat(plugin.scope).isEqualTo(HookScope.PHONE)
        assertThat(OplusKeyLogPlugin.ID).matches("[a-z][a-z0-9_]{0,63}")
    }

    private fun pluginFor(json: String): OplusKeyLogPlugin {
        val data = HookScopeData.parse(json)
        return OplusKeyLogPlugin({ }, { }, { device -> data.armsHook(OplusKeyLogPlugin.ID, device) })
    }

    @Test
    fun isArmedForTheMakersOfTheProfilesThatSendItsItems() {
        val armed = pluginFor(MAKERS)

        assertThat(armed.matches(DeviceInfo("OnePlus", "OnePlus", "CPH2649", "dev"), 35)).isTrue()
        assertThat(armed.matches(DeviceInfo("other", " onePlus ", "m", "d"), 35)).isTrue()
        assertThat(armed.matches(DeviceInfo(" One Plus ", "", "m", "d"), 35)).isTrue()
    }

    @Test
    fun aNewBrandOnlyNeedsItsMakerInTheProfileData() {
        assertThat(pluginFor(MAKERS).matches(DeviceInfo("realme", "realme", "m", "d"), 35)).isFalse()

        val withNewBrand = pluginFor(MAKERS.replace("\"OnePlus\"", "\"OnePlus\", \"realme\""))

        assertThat(withNewBrand.matches(DeviceInfo("realme", "realme", "m", "d"), 35)).isTrue()
        assertThat(withNewBrand.matches(DeviceInfo("other", "RealMe", "m", "d"), 35)).isTrue()
    }

    @Test
    fun doesNotMatchOtherDevicesOrWithoutProfileData() {
        val armed = pluginFor(MAKERS)

        assertThat(armed.matches(DeviceInfo("Google", "google", "Pixel", "d"), 35)).isFalse()
        assertThat(armed.matches(DeviceInfo("samsung", "samsung", "SM", "d"), 35)).isFalse()
        assertThat(armed.matches(DeviceInfo("", "", "", ""), 35)).isFalse()
        assertThat(armed.matches(DeviceInfo("oneplusfake", "oplusx", "m", "d"), 35)).isFalse()
        assertThat(pluginFor("{}").matches(DeviceInfo("OnePlus", "OnePlus", "m", "d"), 35)).isFalse()
    }

    @Test
    fun theDefaultPluginReadsTheProfileDataOfTheModule() {
        // The test asset has the OnePlus profile; a maker with no profile does not arm the plug-in.
        assertThat(plugin.matches(DeviceInfo("OnePlus", "OnePlus", "CPH2649", "dev"), 35)).isTrue()
        assertThat(plugin.matches(DeviceInfo("Google", "google", "Pixel", "d"), 35)).isFalse()
    }

    private companion object {
        const val MAKERS = """{"format":1,"hook_makers":{"oplus_keylog":["OnePlus"]}}"""
    }
}

/** Stands in for the key-log handler class of the phone process. */
class FakeKeyLogHandler {
    @Suppress("unused")
    val mPhoneId: Int = 1

    @Suppress("UNUSED_PARAMETER")
    fun handleKeyLog(bundle: android.os.Bundle) = Unit
}

class OplusKeyLogProfileTest {
    private class Sink : dev.nightjar.mast.hook.core.HookSink {
        val unresolved = mutableListOf<Pair<String, String>>()
        val hooked = mutableListOf<java.lang.reflect.Member>()
        override val hookId: String = OplusKeyLogPlugin.ID

        override fun findMethod(className: String, methodName: String, vararg parameterTypes: Any): java.lang.reflect.Method? =
            try {
                Class.forName(className).getDeclaredMethod(methodName, android.os.Bundle::class.java)
            } catch (e: ReflectiveOperationException) {
                unresolved += "$className#$methodName" to e.javaClass.simpleName
                null
            }

        override fun findConstructor(className: String, vararg parameterTypes: Any): java.lang.reflect.Constructor<*>? = null

        override fun safeHook(target: java.lang.reflect.Member, callback: dev.nightjar.mast.hook.core.HookCallback): Boolean {
            hooked += target
            return true
        }

        override fun background(work: () -> Unit): Boolean {
            work()
            return true
        }

        override fun markUnresolved(target: String, reason: String) {
            unresolved += target to reason
        }
    }

    private val sink = Sink()
    private val attached = mutableListOf<String>()
    private var applier: ((nightjar.contract.v1.PolicySnapshot) -> Unit)? = null
    private val plugin = OplusKeyLogPlugin({ applier = it }, { attached += it })
    private val good = "${FakeKeyLogHandler::class.java.name}#handleKeyLog"

    private fun send(handler: String?, loaderSource: String? = null) {
        val params = listOfNotNull(
            handler?.let { nightjar.contract.v1.PolicySnapshot.Param("handler", it) },
            loaderSource?.let { nightjar.contract.v1.PolicySnapshot.Param("loader_source", it) },
        )
        applier!!(
            nightjar.contract.v1.PolicySnapshot(
                version = 1,
                hooks = listOf(
                    nightjar.contract.v1.PolicySnapshot.HookPolicy(
                        hook_id = OplusKeyLogPlugin.ID,
                        mode = nightjar.contract.v1.PolicySnapshot.Mode.MODE_OBSERVE,
                        params = params,
                    ),
                ),
            ),
        )
    }

    @Test
    fun nothingIsHookedBeforeTheProfileNamesArrive() {
        plugin.install(javaClass.classLoader!!, sink)

        assertThat(sink.hooked).isEmpty()
        assertThat(sink.unresolved).isEmpty()
    }

    @Test
    fun theFirstNameThatResolvesIsHookedWhenTheNamesArrive() {
        plugin.install(javaClass.classLoader!!, sink)

        send("com.example.GoneHandler#handle|$good|com.example.OtherHandler#handle")

        assertThat(sink.hooked.map { it.name }).containsExactly("handleKeyLog")
        assertThat(sink.unresolved.map { it.first }).containsExactly("com.example.GoneHandler#handle")
        assertThat(attached).containsExactly(OplusKeyLogPlugin.ID)
    }

    @Test
    fun everyNameThatDoesNotResolveIsReportedWithItsReason() {
        plugin.install(javaClass.classLoader!!, sink)

        send("com.example.GoneHandler#handle|com.example.OtherHandler#handle")

        assertThat(sink.hooked).isEmpty()
        assertThat(sink.unresolved.map { it.first })
            .containsExactly("com.example.GoneHandler#handle", "com.example.OtherHandler#handle")
        assertThat(attached).isEmpty()
    }

    @Test
    fun aProfileWithoutNamesIsReportedOnce() {
        plugin.install(javaClass.classLoader!!, sink)

        send(null)
        send(null)

        assertThat(sink.unresolved).hasSize(1)
        assertThat(sink.unresolved.single().second).isEqualTo("the device profile names no key-log handler")
    }

    @Test
    fun aNameWithoutAMethodIsReported() {
        plugin.install(javaClass.classLoader!!, sink)

        send("com.example.OnlyAClass")

        assertThat(sink.unresolved.single()).isEqualTo("com.example.OnlyAClass" to "not a Class#method name")
    }

    @Test
    fun namesThatArriveLaterHookWhenTheFirstSnapshotHadNone() {
        plugin.install(javaClass.classLoader!!, sink)
        send(null)

        send(good)

        assertThat(sink.hooked.map { it.name }).containsExactly("handleKeyLog")
    }

    @Test
    fun theNamesAreResolvedInTheLoaderThatTheProfileSourceGives() {
        plugin.install(javaClass.classLoader!!, sink)

        send(good, loaderSource = "${dev.nightjar.mast.hook.core.FakeLoaderFactory::class.java.name}#LOADER")

        assertThat(sink.hooked.map { it.name }).containsExactly("handleKeyLog")
        assertThat(attached).containsExactly(OplusKeyLogPlugin.ID)
        assertThat(sink.unresolved).isEmpty()
    }

    @Test
    fun aLoaderSourceThatGivesNoLoaderYetLeavesTheHandlerWaitingAndSaysSo() {
        plugin.install(javaClass.classLoader!!, sink)

        send(good, loaderSource = "${dev.nightjar.mast.hook.core.FakeLoaderFactory::class.java.name}#createLoader")

        // The loader-creating method is hooked; the handler is not hooked until a loader appears.
        assertThat(sink.hooked.map { it.name }).containsExactly("createLoader")
        assertThat(attached).isEmpty()
        assertThat(sink.unresolved.single().second)
            .isEqualTo("waiting for the class loader that holds the key-log handler")
    }

    @Test
    fun aHookedPluginIgnoresLaterSnapshots() {
        plugin.install(javaClass.classLoader!!, sink)
        send(good)

        send("com.example.GoneHandler#handle")

        assertThat(sink.hooked).hasSize(1)
        assertThat(sink.unresolved.map { it.first }).doesNotContain("com.example.GoneHandler#handle")
    }
}
