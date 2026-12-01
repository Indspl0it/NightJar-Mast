package dev.nightjar.mast.hook.entry

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.DeviceInfo
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import org.junit.Test

class HookScopeDataTest {

    private fun device(maker: String, brand: String = maker) = DeviceInfo(maker, brand, "m", "d")

    @Test
    fun theGeneratedFileHasTheFormatTheHookReads() {
        val data = HookScopeData.parse(generated())

        assertThat(data).isNotSameInstanceAs(HookScopeData.EMPTY)
    }

    @Test
    fun theGeneratedFileHoldsTheSubsysPackageAndTheMakersOfTheOplusHooks() {
        val data = HookScopeData.parse(generated())

        assertThat(data.oemServicePackages).containsExactly("com.oplus.subsys")
        assertThat(data.armsHook("oplus_keylog", device("OnePlus"))).isTrue()
        assertThat(data.armsHook("oplus_subsys_radio", device("OnePlus"))).isTrue()
        assertThat(data.armsHook("oplus_keylog", device("Google"))).isFalse()
    }

    @Test
    fun theTestAssetOfTheModuleSaysTheSameAsTheGeneratedFile() {
        // The unit tests read src/test/resources/assets/hook-scopes.json as the module asset. A
        // change of a profile that changes the generated file must change that file too.
        val asset = File("src/test/resources/assets/hook-scopes.json").readText()

        assertThat(ScopeJson.parse(asset)).isEqualTo(ScopeJson.parse(generated()))
    }

    @Test
    fun everyScopePackageOfTheGeneratedFileIsInTheXposedScopeList() {
        val data = HookScopeData.parse(generated())
        val xml = File("src/main/res/values/xposed_scope.xml").readText()

        data.oemServicePackages.forEach { assertThat(xml).contains("<item>$it</item>") }
    }

    @Test
    fun aMakerOrABrandArmsAHookWithoutRegardToCaseOrSpaces() {
        val data = HookScopeData.parse("""{"format":1,"hook_makers":{"a_hook":["One Plus"]}}""")

        assertThat(data.armsHook("a_hook", device("ONEPLUS"))).isTrue()
        assertThat(data.armsHook("a_hook", DeviceInfo("other", " oneplus ", "m", "d"))).isTrue()
        assertThat(data.armsHook("a_hook", device("oneplusx"))).isFalse()
        assertThat(data.armsHook("other_hook", device("OnePlus"))).isFalse()
        assertThat(data.armsHook("a_hook", DeviceInfo("", "", "m", "d"))).isFalse()
    }

    @Test
    fun aMissingOrBrokenTextGivesNoScopeAndNoPlugIn() {
        listOf(
            "", "{", "[]", "null", "{}", "not json", "{\"format\":2,\"oem_service_packages\":[\"a.b\"]}",
            "{\"format\":1} trailing", "{\"format\":\"1\"}",
        ).forEach { text ->
            val data = HookScopeData.parse(text)
            assertThat(data.oemServicePackages).isEmpty()
            assertThat(data.makersOf("a_hook")).isEmpty()
        }
    }

    @Test
    fun valuesOfTheWrongKindAreDroppedAndTheRestIsKept() {
        val data = HookScopeData.parse(
            """
            {"format":1,
             "oem_service_packages":["com.oplus.subsys","not a package",7,"x.y","com.oplus.subsys"],
             "hook_makers":{"good_one":["OnePlus",3,"",null],"Bad Id":["x"],"empty_one":[],"wrong":"x"}}
            """.trimIndent(),
        )

        assertThat(data.oemServicePackages).containsExactly("com.oplus.subsys", "x.y").inOrder()
        assertThat(data.makersOf("good_one")).containsExactly("oneplus")
        assertThat(data.makersOf("Bad Id")).isEmpty()
        assertThat(data.makersOf("empty_one")).isEmpty()
        assertThat(data.makersOf("wrong")).isEmpty()
    }

    @Test
    fun theListsHaveHardCaps() {
        val packages = (1..40).joinToString(",") { "\"com.p$it.x\"" }
        val makers = (1..40).joinToString(",") { "\"maker$it\"" }
        val long = "m".repeat(65)

        val data = HookScopeData.parse(
            """{"format":1,"oem_service_packages":[$packages],"hook_makers":{"a_hook":[$makers,"$long"]}}""",
        )

        assertThat(data.oemServicePackages).hasSize(8)
        assertThat(data.makersOf("a_hook")).hasSize(16)
        assertThat(data.makersOf("a_hook")).doesNotContain(long)
    }

    @Test
    fun theAssetIsReadFromTheModuleLoaderAndIsOptional() {
        val withAsset = loaderWith(HookScopeData.ASSET_PATH, """{"format":1,"oem_service_packages":["a.b"]}""")
        val withoutAsset = loaderWith("other.txt", "x")

        assertThat(HookScopeData.load(withAsset).oemServicePackages).containsExactly("a.b")
        assertThat(HookScopeData.load(withoutAsset)).isSameInstanceAs(HookScopeData.EMPTY)
        assertThat(HookScopeData.load(null)).isSameInstanceAs(HookScopeData.EMPTY)
    }

    @Test
    fun anAssetOverTheLimitIsIgnored() {
        val big = """{"format":1,"oem_service_packages":["a.b"],"pad":"${"x".repeat(HookScopeData.MAX_BYTES)}"}"""

        assertThat(HookScopeData.load(loaderWith(HookScopeData.ASSET_PATH, big))).isSameInstanceAs(HookScopeData.EMPTY)
    }

    @Test
    fun aLoaderThatThrowsGivesNoData() {
        val throwing = object : ClassLoader() {
            override fun getResourceAsStream(name: String?): java.io.InputStream = throw IllegalStateException("x")
        }

        assertThat(HookScopeData.load(throwing)).isSameInstanceAs(HookScopeData.EMPTY)
    }

    @Test
    fun theScopeOfTheOemServiceFollowsTheData() {
        try {
            HookScopeData.replaceForTest(HookScopeData.parse("""{"format":1,"oem_service_packages":["com.new.radio"]}"""))

            assertThat(HookScope.OEM_SERVICE.packages).containsExactly("com.new.radio")
            assertThat(HookScope.forProcess("com.new.radio", "com.new.radio")).isEqualTo(HookScope.OEM_SERVICE)
            assertThat(HookScope.forProcess("com.oplus.subsys", "com.oplus.subsys")).isNull()
            assertThat(HookScope.allPackages).contains("com.new.radio")

            HookScopeData.replaceForTest(HookScopeData.EMPTY)

            assertThat(HookScope.OEM_SERVICE.packages).isEmpty()
            assertThat(HookScope.PHONE.packages).containsExactly("com.android.phone")
        } finally {
            HookScopeData.replaceForTest(null)
        }
    }

    private fun generated(): String = File("build/hook-scopes/hook-scopes.json").readText()

    /** A class loader that serves one resource, as the module APK does. */
    private fun loaderWith(path: String, text: String): ClassLoader {
        val bytes = text.toByteArray()
        return object : URLClassLoader(emptyArray<URL>(), null) {
            override fun getResourceAsStream(name: String?): java.io.InputStream? =
                if (name == path) ByteArrayInputStream(bytes) else null
        }
    }
}
