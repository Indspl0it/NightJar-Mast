package dev.nightjar.mast.quality.static.hook

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test

class HookStaticCheckTest {

    private val sources by lazy { HookChecks.readHookSources(HookChecks.repositoryRoot()) }

    // The real hook module.

    @Test
    fun `every Xposed callback in the hook module only forwards to SafeHook`() {
        val findings = HookChecks.wrapperFindings(sources)
        assertWithMessage("Callbacks outside the safeHook wrapper:\n" + findings.joinToString("\n"))
            .that(findings).isEmpty()
        assertWithMessage("Stale installer entries").that(HookChecks.staleInstallers(sources)).isEmpty()
    }

    @Test
    fun `the real module has at least one Xposed callback class, so the wrapper check is not empty`() {
        assertThat(sources.any { it.code.contains("XC_MethodHook()") }).isTrue()
    }

    @Test
    fun `phone-process code uses only the allowed modules`() {
        val closure = HookChecks.payloadClosure(sources)
        assertWithMessage("The payload package is missing, so the check would pass on nothing")
            .that(closure.map { it.packageName }).contains("dev.nightjar.mast.hook.payload.ipc")
        val findings = HookChecks.payloadFindings(closure)
        assertWithMessage("Phone-process code with a banned or unknown dependency:\n" + findings.joinToString("\n"))
            .that(findings).isEmpty()
    }

    @Test
    fun `the payload closure follows imported hook packages`() {
        val closure = HookChecks.payloadClosure(sources).map { it.packageName }.toSet()
        // The payload imports the hook core, so the core also loads into the phone process.
        assertThat(closure).contains("dev.nightjar.mast.hook.core")
    }

    // Seeded wrapper violations.

    @Test
    fun `a callback that does work itself fails`() {
        val seeded = kotlin(
            "plugins/sms/SmsHook.kt",
            """
            package dev.nightjar.mast.hook.plugins.sms
            import de.robv.android.xposed.XC_MethodHook
            class SmsHook(private val hook: SafeHook) : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.result = null
                }
            }
            """,
        )
        val findings = HookChecks.wrapperFindings(listOf(seeded), installers = emptySet())
        assertThat(findings.map { it.line }).containsExactly(4)
        assertThat(findings.single().problem).contains("beforeHookedMethod")
    }

    @Test
    fun `a callback that forwards and then does more work fails`() {
        val seeded = kotlin(
            "core/Extra.kt",
            """
            class Extra(private val hook: SafeHook) : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    hook.after(Frame(param))
                    log(param)
                }
            }
            """,
        )
        assertThat(HookChecks.wrapperFindings(listOf(seeded), emptySet())).hasSize(1)
    }

    @Test
    fun `an anonymous Kotlin callback object fails`() {
        val seeded = kotlin(
            "plugins/call/CallHook.kt",
            """
            val cb = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) { work(param) }
            }
            """,
        )
        assertThat(HookChecks.wrapperFindings(listOf(seeded), emptySet()).map { it.line }).containsExactly(2)
    }

    @Test
    fun `a Java callback and a replacement callback fail`() {
        val java = HookSource(
            "hook/src/main/java/dev/nightjar/mast/hook/plugins/J.java",
            """
            class J extends XC_MethodHook {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable { p.setResult(null); }
            }
            """.trimIndent(),
        )
        val replacement = kotlin(
            "plugins/R.kt",
            "val r = object : XC_MethodReplacement() {\n" +
                "    override fun replaceHookedMethod(p: MethodHookParam): Any? = null\n" +
                "}",
        )
        val findings = HookChecks.wrapperFindings(listOf(java, replacement), emptySet())
        assertThat(findings.map { it.path }).containsExactly(java.path, replacement.path)
    }

    @Test
    fun `a direct Xposed install outside the backend fails`() {
        val seeded = kotlin(
            "plugins/dial/DialHook.kt",
            """
            fun install(m: Member) {
                XposedHelpers.findAndHookMethod(cls, "dial", cb)
                XposedBridge.hookMethod(m, cb)
            }
            """,
        )
        val findings = HookChecks.wrapperFindings(listOf(seeded), emptySet())
        assertThat(findings.map { it.line }).containsExactly(2, 3).inOrder()
    }

    @Test
    fun `an adapter that only forwards to SafeHook passes`() {
        val adapter = kotlin(
            "core/Backend.kt",
            """
            private class Adapter(private val hook: SafeHook) : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    hook.before(Frame(param))
                }
                override fun afterHookedMethod(param: MethodHookParam) = hook.after(Frame(param))
            }
            private class Frame(private val param: XC_MethodHook.MethodHookParam)
            """,
        )
        assertThat(HookChecks.wrapperFindings(listOf(adapter), emptySet())).isEmpty()
    }

    @Test
    fun `a callback named only in a comment is not a finding`() {
        val text = "// class Bad : XC_MethodHook() { override fun beforeHookedMethod(p: P) { work() } }\nval ok = 1"
        assertThat(HookChecks.wrapperFindings(listOf(kotlin("core/C.kt", text)), emptySet())).isEmpty()
    }

    @Test
    fun `an installer entry whose file is gone is reported`() {
        val stale = HookChecks.staleInstallers(emptyList(), setOf("hook/src/main/kotlin/Gone.kt"))
        assertThat(stale).containsExactly("hook/src/main/kotlin/Gone.kt")
    }

    // Seeded payload violations.

    @Test
    fun `coroutines, Hilt and Room imports in the payload fail`() {
        val seeded = kotlin(
            "payload/ipc/Bad.kt",
            """
            package dev.nightjar.mast.hook.payload.ipc
            import kotlinx.coroutines.launch
            import dagger.hilt.android.AndroidEntryPoint
            import javax.inject.Inject
            import androidx.room.Dao
            import java.util.concurrent.Executors
            """,
        )
        val findings = HookChecks.payloadFindings(HookChecks.payloadClosure(listOf(seeded)))
        assertThat(findings.map { it.line }).containsExactly(2, 3, 4, 5).inOrder()
    }

    @Test
    fun `a full name of a banned namespace in code fails`() {
        val seeded = kotlin(
            "payload/ipc/Fqn.kt",
            """
            package dev.nightjar.mast.hook.payload.ipc
            fun run() { kotlinx.coroutines.runBlocking { } }
            """,
        )
        val findings = HookChecks.payloadFindings(HookChecks.payloadClosure(listOf(seeded)))
        assertThat(findings.map { it.line }).containsExactly(2)
    }

    @Test
    fun `an import of another NightJar module fails`() {
        val seeded = kotlin(
            "payload/ipc/Core.kt",
            """
            package dev.nightjar.mast.hook.payload.ipc
            import dev.nightjar.mast.detection.Analyzer
            import androidx.annotation.Keep
            """,
        )
        val findings = HookChecks.payloadFindings(HookChecks.payloadClosure(listOf(seeded)))
        assertThat(findings.map { it.line }).containsExactly(2, 3).inOrder()
    }

    @Test
    fun `a banned import in a hook package that the payload imports fails`() {
        val payload = kotlin(
            "payload/ipc/Uses.kt",
            """
            package dev.nightjar.mast.hook.payload.ipc
            import dev.nightjar.mast.hook.core.Helper
            """,
        )
        val core = kotlin(
            "core/Helper.kt",
            """
            package dev.nightjar.mast.hook.core
            import kotlinx.coroutines.flow.Flow
            """,
        )
        val findings = HookChecks.payloadFindings(HookChecks.payloadClosure(listOf(payload, core)))
        assertThat(findings.map { it.path }).containsExactly(core.path)
    }

    @Test
    fun `the host package is exempt, also when the payload imports it`() {
        val payload = kotlin(
            "payload/ipc/Uses.kt",
            """
            package dev.nightjar.mast.hook.payload.ipc
            import dev.nightjar.mast.hook.host.Bridge
            """,
        )
        val host = kotlin(
            "host/Bridge.kt",
            """
            package dev.nightjar.mast.hook.host
            import kotlinx.coroutines.launch
            """,
        )
        val closure = HookChecks.payloadClosure(listOf(payload, host))
        assertThat(closure.map { it.path }).containsExactly(payload.path)
        assertThat(HookChecks.payloadFindings(listOf(payload, host))).isEmpty()
    }

    @Test
    fun `allowed platform, contract and stub imports pass`() {
        val seeded = kotlin(
            "payload/ipc/Good.kt",
            """
            package dev.nightjar.mast.hook.payload.ipc
            import android.os.Binder
            import com.android.internal.telephony.Phone
            import java.util.concurrent.TimeUnit
            import kotlin.math.max
            import de.robv.android.xposed.XposedBridge
            import nightjar.contract.v1.NormalizedEvent
            import okio.ByteString
            """,
        )
        assertThat(HookChecks.payloadFindings(HookChecks.payloadClosure(listOf(seeded)))).isEmpty()
    }

    private fun kotlin(relative: String, text: String) =
        HookSource("hook/src/main/kotlin/dev/nightjar/mast/hook/$relative", text.trimIndent())
}
