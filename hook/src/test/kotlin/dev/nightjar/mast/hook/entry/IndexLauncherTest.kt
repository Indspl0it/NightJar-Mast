package dev.nightjar.mast.hook.entry

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class IndexLauncherTest {

    private val logs = mutableListOf<String>()
    private val classLoader: ClassLoader = javaClass.classLoader!!

    class FakeIndex {
        fun start(packageName: String, loader: ClassLoader) {
            started += packageName to loader
        }

        companion object {
            val started = mutableListOf<Pair<String, ClassLoader>>()
        }
    }

    @Test
    fun missingIndexLogsNoPluginsAndDoesNotThrow() {
        IndexLauncher({ logs += it }, indexClassName = "dev.nightjar.mast.hook.NoSuchIndex")
            .launch(HookScope.PHONE, "com.android.phone", classLoader)

        assertThat(logs).containsExactly("NightJar Mast: no plug-ins in com.android.phone")
    }

    @Test
    fun presentIndexReceivesThePackageAndClassLoader() {
        FakeIndex.started.clear()

        IndexLauncher({ logs += it }, indexClassName = FakeIndex::class.java.name)
            .launch(HookScope.PHONE, "com.android.phone", classLoader)

        assertThat(FakeIndex.started).containsExactly("com.android.phone" to classLoader)
        assertThat(logs).isEmpty()
    }

    @Test
    fun missingIndexThroughTheDispatcherIsLoggedAndReportsStarted() {
        val dispatcher = ScopedLoadDispatcher(
            IndexLauncher({ logs += it }, indexClassName = "dev.nightjar.mast.hook.NoSuchIndex"),
            { logs += it },
        )

        assertThat(dispatcher.onLoad("android", "android", classLoader)).isTrue()
        assertThat(logs).hasSize(1)
    }
}
