package dev.nightjar.mast.hook.entry

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ScopedLoadDispatcherTest {

    private class Launch(val scope: HookScope, val packageName: String, val classLoader: ClassLoader)

    private val launches = mutableListOf<Launch>()
    private val logs = mutableListOf<String>()
    private val classLoader: ClassLoader = javaClass.classLoader!!

    private fun dispatcher(onLaunch: () -> Unit = {}) = ScopedLoadDispatcher(
        launcher = { scope, pkg, loader ->
            onLaunch()
            launches += Launch(scope, pkg, loader)
        },
        log = { logs += it },
    )

    @Test
    fun scopedMainProcessStartsTheLauncherOnceWithItsScope() {
        val started = dispatcher().onLoad("com.android.phone", "com.android.phone", classLoader)

        assertThat(started).isTrue()
        assertThat(launches).hasSize(1)
        assertThat(launches.single().scope).isEqualTo(HookScope.PHONE)
        assertThat(launches.single().packageName).isEqualTo("com.android.phone")
        assertThat(launches.single().classLoader).isSameInstanceAs(classLoader)
    }

    @Test
    fun theAppsOwnPackageMarksTheAppAndStartsNoPlugin() {
        val marked = mutableListOf<ClassLoader>()
        val dispatcher = ScopedLoadDispatcher(
            launcher = { scope, pkg, loader -> launches += Launch(scope, pkg, loader) },
            log = { logs += it },
            onSelf = { marked += it },
        )

        val started = dispatcher.onLoad(ScopedLoadDispatcher.MODULE_PACKAGE, ScopedLoadDispatcher.MODULE_PACKAGE, classLoader)

        assertThat(started).isFalse()
        assertThat(launches).isEmpty()
        assertThat(marked).containsExactly(classLoader)
    }

    @Test
    fun aFailingSelfMarkNeverEscapes() {
        val dispatcher = ScopedLoadDispatcher(
            launcher = { scope, pkg, loader -> launches += Launch(scope, pkg, loader) },
            log = { logs += it },
            onSelf = { error("no field") },
        )

        assertThat(dispatcher.onLoad(ScopedLoadDispatcher.MODULE_PACKAGE, ScopedLoadDispatcher.MODULE_PACKAGE, classLoader)).isFalse()
        assertThat(dispatcher.onLoad(ScopedLoadDispatcher.MODULE_PACKAGE, ScopedLoadDispatcher.MODULE_PACKAGE, null)).isFalse()
        assertThat(launches).isEmpty()
    }

    @Test
    fun otherPackagesNeverMarkTheApp() {
        val marked = mutableListOf<ClassLoader>()
        val dispatcher = ScopedLoadDispatcher(
            launcher = { scope, pkg, loader -> launches += Launch(scope, pkg, loader) },
            log = { logs += it },
            onSelf = { marked += it },
        )

        dispatcher.onLoad("com.android.phone", "com.android.phone", classLoader)
        dispatcher.onLoad("com.example.app", "com.example.app", classLoader)

        assertThat(marked).isEmpty()
    }

    @Test
    fun processOutsideTheScopeNeverReachesTheLauncher() {
        val started = dispatcher().onLoad("com.example.app", "com.example.app", classLoader)

        assertThat(started).isFalse()
        assertThat(launches).isEmpty()
    }

    @Test
    fun sideProcessNeverReachesTheLauncher() {
        val started = dispatcher().onLoad("com.android.phone", "com.android.phone:ims", classLoader)

        assertThat(started).isFalse()
        assertThat(launches).isEmpty()
    }

    @Test
    fun missingClassLoaderNeverReachesTheLauncher() {
        assertThat(dispatcher().onLoad("com.android.phone", "com.android.phone", null)).isFalse()
        assertThat(launches).isEmpty()
    }

    @Test
    fun launcherExceptionIsCaughtAndLogged() {
        val started = dispatcher { throw IllegalStateException("boom") }
            .onLoad("android", "android", classLoader)

        assertThat(started).isFalse()
        assertThat(logs).hasSize(1)
        assertThat(logs.single()).contains("IllegalStateException")
    }

    @Test
    fun launcherErrorIsCaughtToo() {
        val started = dispatcher { throw NoClassDefFoundError("missing") }
            .onLoad("android", "android", classLoader)

        assertThat(started).isFalse()
        assertThat(logs).hasSize(1)
    }
}
