package dev.nightjar.mast.hook.core

import com.google.common.truth.Truth.assertThat
import java.lang.reflect.Member
import org.junit.Test

/** A renamed or missing target is skipped, marked unresolved and reported. The plug-in goes on. */
class UnresolvedTargetTest {

    private val h = Harness()
    private val telephony = FakeTelephony::class.java.name

    /**
     * Runs [block] as the plug-in install. The runtime catches anything the install throws, so an
     * assertion that fails inside [block] shows up as a failure report; this helper fails on it.
     */
    private fun install(block: (HookSink) -> Unit) {
        h.start(TestPlugin("resolver", onInstall = { _, sink -> block(sink) }))
        assertThat(h.reporter.of<HookReport.Failed>()).isEmpty()
    }

    @Test
    fun missingClassIsUnresolvedAndThePluginHooksTheRest() {
        install { sink ->
            assertThat(sink.findMethod("com.android.internal.telephony.Renamed", "dial", String::class.java)).isNull()
            sink.safeHook(sink.findMethod(telephony, "dial", String::class.java)!!, callback())
        }

        assertThat(h.reporter.of<HookReport.Unresolved>().single())
            .isEqualTo(
                HookReport.Unresolved("resolver", "com.android.internal.telephony.Renamed#dial", "ClassNotFoundException"),
            )
        assertThat(h.reporter.of<HookReport.Installed>().single()).isEqualTo(HookReport.Installed("resolver", 1, 1))
        assertThat(h.runtime.stateOf("resolver")!!.unresolvedCount).isEqualTo(1)
    }

    @Test
    fun missingMethodIsUnresolved() {
        install { sink -> assertThat(sink.findMethod(telephony, "dialRenamed", String::class.java)).isNull() }

        assertThat(h.reporter.of<HookReport.Unresolved>().single().reason).isEqualTo("NoSuchMethodException")
    }

    @Test
    fun wrongParameterTypesAreUnresolved() {
        install { sink -> assertThat(sink.findMethod(telephony, "dial", Long::class.javaPrimitiveType!!)).isNull() }

        assertThat(h.reporter.of<HookReport.Unresolved>()).hasSize(1)
    }

    @Test
    fun overloadIsChosenByParameterTypes() {
        var found: Member? = null
        install { sink -> found = sink.findMethod(telephony, "dial", "java.lang.String", "int") }

        assertThat(found).isEqualTo(FakeTelephony::class.java.getDeclaredMethod("dial", String::class.java, Int::class.javaPrimitiveType))
    }

    @Test
    fun arrayParameterNamesResolve() {
        var found: Member? = null
        install { sink -> found = sink.findMethod(telephony, "fill", "byte[]", "java.lang.String[]") }

        assertThat(found).isNotNull()
        assertThat(h.reporter.of<HookReport.Unresolved>()).isEmpty()
    }

    @Test
    fun unknownParameterClassIsUnresolvedWithItsPosition() {
        install { sink -> assertThat(sink.findMethod(telephony, "dial", "com.example.Missing")).isNull() }

        assertThat(h.reporter.of<HookReport.Unresolved>().single().reason).isEqualTo("parameter 0: ClassNotFoundException")
    }

    @Test
    fun parameterThatIsNeitherClassNorNameIsUnresolved() {
        install { sink -> assertThat(sink.findMethod(telephony, "dial", 42)).isNull() }

        assertThat(h.reporter.of<HookReport.Unresolved>().single().reason)
            .isEqualTo("parameter 0: not a Class or a class name")
    }

    @Test
    fun voidArrayIsUnresolved() {
        install { sink -> assertThat(sink.findMethod(telephony, "dial", "void[]")).isNull() }

        assertThat(h.reporter.of<HookReport.Unresolved>().single().reason).isEqualTo("parameter 0: IllegalArgumentException")
    }

    @Test
    fun blankNamesAreUnresolved() {
        install { sink ->
            assertThat(sink.findMethod("", "dial")).isNull()
            assertThat(sink.findMethod(telephony, " ")).isNull()
        }

        assertThat(h.reporter.of<HookReport.Unresolved>().map { it.reason })
            .containsExactly("blank class name", "blank method name")
    }

    @Test
    fun inheritedMethodIsFoundOnTheSuperclass() {
        var found: Member? = null
        install { sink -> found = sink.findMethod(telephony, "inherited", Int::class.javaPrimitiveType!!) }

        assertThat(found?.declaringClass).isEqualTo(FakeTelephonyBase::class.java)
    }

    @Test
    fun constructorResolvesAndMissingConstructorIsUnresolved() {
        install { sink ->
            assertThat(sink.findConstructor(telephony)).isNotNull()
            assertThat(sink.findConstructor(telephony, "int")).isNull()
        }

        assertThat(h.reporter.of<HookReport.Unresolved>().single().target).isEqualTo("$telephony#<init>")
    }

    @Test
    fun abstractMethodIsNotHooked() {
        install { sink ->
            val method = sink.findMethod(FakeAbstractService::class.java.name, "abstractCall")!!
            assertThat(sink.safeHook(method, callback())).isFalse()
        }

        assertThat(h.reporter.of<HookReport.Unresolved>().single().reason).isEqualTo("abstract method")
        assertThat(h.backend.installed).isEmpty()
    }

    @Test
    fun fieldIsNotAHookTarget() {
        install { sink ->
            val field = FakeTelephony::class.java.getDeclaredField("dialled")
            assertThat(sink.safeHook(field, callback())).isFalse()
        }

        assertThat(h.reporter.of<HookReport.Unresolved>().single().reason).isEqualTo("not a method or constructor")
    }

    @Test
    fun backendInstallFailureIsUnresolvedNotThrown() {
        h.backend.failInstall = IllegalArgumentException("cannot hook")

        install { sink -> assertThat(sink.safeHook(DIAL, callback())).isFalse() }

        assertThat(h.reporter.of<HookReport.Unresolved>().single().reason)
            .isEqualTo("install failed: IllegalArgumentException")
        assertThat(h.reporter.of<HookReport.Installed>().single()).isEqualTo(HookReport.Installed("resolver", 0, 1))
    }

    @Test
    fun pluginCanMarkItsOwnTargetUnresolved() {
        install { sink -> sink.markUnresolved("vendor field", "absent") }

        assertThat(h.reporter.of<HookReport.Unresolved>().single())
            .isEqualTo(HookReport.Unresolved("resolver", "vendor field", "absent"))
    }

    @Test
    fun lookupDoesNotRunStaticInitializers() {
        StaticInitFlag.ran = false

        install { sink -> assertThat(sink.findMethod(FakeInitProbe::class.java.name, "touch")).isNotNull() }

        assertThat(StaticInitFlag.ran).isFalse()
    }
}
