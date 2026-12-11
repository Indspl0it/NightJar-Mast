package dev.nightjar.mast.research.plugins

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.dal.api.capability.CapabilityId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PluginsTest {
    @get:Rule
    val temp = TemporaryFolder()

    // Line ends made plain: a checkout with CRLF line ends would stop withVersion from matching.
    private val template: String = File("src/main/assets/plugins/template.yaml").readText().replace("\r\n", "\n")

    private fun withVersion(version: Int) = template
        .replace("version: 1\n", "version: $version\n")
        .replace("{ version: 1,", "{ version: $version,")

    private class MemoryStore : PluginStore {
        val all = MutableStateFlow<List<StoredPlugin>>(emptyList())
        override fun plugins(): Flow<List<StoredPlugin>> = all
        override suspend fun put(id: String, yaml: String) {
            all.value = (all.value.filter { it.id != id } + StoredPlugin(id, yaml, false)).sortedBy { it.id }
        }
        override suspend fun remove(id: String): Boolean {
            val before = all.value.size
            all.value = all.value.filter { it.id != id }
            return all.value.size != before
        }
        override suspend fun setDisabled(id: String, disabled: Boolean) {
            all.value = all.value.map { if (it.id == id) it.copy(disabled = disabled) else it }
        }
    }

    private class Registry : LocalAnalyzerRegistry {
        val calls = mutableListOf<String>()
        override suspend fun register(descriptor: AnalyzerDescriptor, yaml: String, origin: String) {
            calls += "register:${descriptor.id}:$origin"
        }
        override suspend fun unregister(id: String) {
            calls += "unregister:$id"
        }
    }

    private val audit = mutableListOf<String>()

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    @Test
    fun theTemplateIsAValidPluginWithNoRequirementIds() {
        val valid = assertIs<PluginCheck.Valid>(checkPlugin(template))
        assertEquals("my_null_cipher_check", valid.descriptor.id)
        assertFalse(Regex("""\b(ST|TK|R|DET|ENF|PRD)-\d""").containsMatchIn(template))
    }

    @Test
    fun problemsCarryLineNumbers() {
        val bad = template
            .replace("consumes: [SecurityModeObserved]", "consumes: [NoSuchEvent]")
            .replace("all: [ctx.journal]", "all: [ctx.no_such_capability]")
        val invalid = assertIs<PluginCheck.Invalid>(checkPlugin(bad))
        val lines = bad.lines()
        invalid.problems.forEach { problem ->
            val line = problem.line
            assertTrue(line != null && line in 1..lines.size, "no line for $problem")
        }
        val consumes = lines.indexOfFirst { it.startsWith("consumes:") } + 1
        assertTrue(invalid.problems.any { it.line == consumes }, invalid.problems.toString())
    }

    @Test
    fun unknownCapabilitiesAndKotlinClassesAreRefused() {
        val caps = template.replace("all: [ctx.journal]", "all: [ctx.no_such_capability]")
        val c = assertIs<PluginCheck.Invalid>(checkPlugin(caps))
        assertTrue(c.problems.any { it.path == "requires.all" })
        assertIs<PluginCheck.Invalid>(checkPlugin(""))
        assertIs<PluginCheck.Invalid>(checkPlugin("id: [unclosed"))
        assertIs<PluginCheck.Invalid>(checkPlugin("x".repeat(MAX_PLUGIN_CHARS + 1)))
    }

    @Test
    fun theLineIndexFollowsNestedBlocksAndItems() {
        val yaml = "a: 1\nlist:\n  - key: x\n    raw: HIGH\n  - key: y\n    raw: LOW\nflow: { b: 1 }\n"
        assertEquals(6, lineOf(yaml, "list[1].raw"))
        assertEquals(3, lineOf(yaml, "list[0].key"))
        assertEquals(7, lineOf(yaml, "flow.b"))
        assertEquals(2, lineOf(yaml, "list[9]"))
        assertEquals(4, lineOf("x", "", "bad token at line 4, column 2"))
        assertNull(lineOf("x", "missing"))
    }

    @Test
    fun theFileStoreKeepsFilesAndTheDisabledList() = runTest {
        val dir = File(temp.root, PLUGIN_DIR)
        val store = FilePluginStore({ dir }, Dispatchers.Main)
        store.put("plugin_a", template)
        store.put("plugin_b", template)
        store.setDisabled("plugin_b", true)
        File(dir, "Not An Id.yaml").writeText("x")
        val fresh = FilePluginStore({ dir }, Dispatchers.Main)
        val all = fresh.plugins().first()
        assertEquals(listOf("plugin_a", "plugin_b"), all.map { it.id })
        assertEquals(listOf(false, true), all.map { it.disabled })
        assertTrue(fresh.remove("plugin_b"))
        assertFalse(fresh.remove("plugin_b"))
        assertFalse(fresh.remove("../escape"))
        assertEquals(listOf("plugin_a"), fresh.plugins().first().map { it.id })
    }

    @Test
    fun aValidImportIsStoredRegisteredAndAudited() = runTest {
        val store = MemoryStore()
        val registry = Registry()
        val caps = MutableStateFlow(setOf(CapabilityId("ctx.journal")))
        val vm = vm(store, registry, caps)
        collect(vm)
        vm.startImport { ByteArrayInputStream(template.toByteArray()) }
        val done = assertIs<PluginImport.Done>(vm.uiState.first { it.import is PluginImport.Done }.import)
        assertNull(done.replaced)
        assertEquals(listOf("register:my_null_cipher_check:$LOCAL_PLUGIN_ORIGIN"), registry.calls)
        assertEquals(listOf("import:my_null_cipher_check:ok"), audit)

        val row = vm.uiState.first { it.plugins.isNotEmpty() }.plugins.single()
        assertEquals(PluginAvailability.MISSING_CAPABILITY, row.availability)
        assertEquals(listOf("obs.rrc.security_mode", "obs.nas.security_mode"), row.missing)
        caps.value = setOf(CapabilityId("ctx.journal"), CapabilityId("obs.nas.security_mode"))
        val ok = vm.uiState.first { it.plugins.single().availability == PluginAvailability.AVAILABLE }
        assertTrue(ok.plugins.single().missing.isEmpty())
    }

    @Test
    fun aSameVersionImportIsRefusedAndAHigherOneReplaces() = runTest {
        val store = MemoryStore()
        val vm = vm(store, null, null)
        collect(vm)
        vm.startImport { ByteArrayInputStream(template.toByteArray()) }
        vm.uiState.first { it.import is PluginImport.Done }
        vm.startImport { ByteArrayInputStream(template.toByteArray()) }
        assertIs<PluginImport.NotNewer>(vm.uiState.first { it.import is PluginImport.NotNewer }.import)
        vm.startImport { ByteArrayInputStream(withVersion(2).toByteArray()) }
        val done = assertIs<PluginImport.Done>(vm.uiState.first { it.import is PluginImport.Done }.import)
        assertEquals(1, done.replaced)
        assertEquals(PluginAvailability.UNKNOWN, vm.uiState.value.plugins.single().availability)
        assertFalse(vm.uiState.value.runtimeAvailable)
    }

    @Test
    fun anInvalidImportShowsProblemsAndStoresNothing() = runTest {
        val store = MemoryStore()
        val vm = vm(store, Registry(), null)
        collect(vm)
        vm.startImport { ByteArrayInputStream("id: Bad\n".toByteArray()) }
        val invalid = assertIs<PluginImport.Invalid>(vm.uiState.first { it.import is PluginImport.Invalid }.import)
        assertTrue(invalid.problems.isNotEmpty())
        assertTrue(store.all.value.isEmpty())
        assertEquals(listOf("import:null:refused"), audit)
        vm.startImport { null }
        assertEquals(PluginImport.Failed, vm.uiState.first { it.import == PluginImport.Failed }.import)
    }

    @Test
    fun anImportOverTheSizeLimitIsRefusedAsTooLarge() = runTest {
        val store = MemoryStore()
        val vm = vm(store, Registry(), null)
        collect(vm)
        val oversized = ByteArray(MAX_PLUGIN_CHARS + 1) { 'a'.code.toByte() }
        vm.startImport { ByteArrayInputStream(oversized) }
        assertEquals(PluginImport.TooLarge, vm.uiState.first { it.import == PluginImport.TooLarge }.import)
        assertTrue(store.all.value.isEmpty())
        assertEquals(listOf("import:null:refused"), audit)
    }

    @Test
    fun disableDeleteAndExportWork() = runTest {
        val store = MemoryStore()
        val registry = Registry()
        val vm = vm(store, registry, null)
        collect(vm)
        vm.startImport { ByteArrayInputStream(template.toByteArray()) }
        vm.uiState.first { it.plugins.isNotEmpty() }

        vm.setDisabled("my_null_cipher_check", true)
        assertTrue(vm.uiState.first { it.plugins.single().disabled }.plugins.single().disabled)
        assertEquals("unregister:my_null_cipher_check", registry.calls.last())

        vm.requestExport("my_null_cipher_check")
        val pending = vm.uiState.first { it.pendingWrite != null }.pendingWrite!!
        assertEquals("my_null_cipher_check.yaml", pending.fileName)
        val out = ByteArrayOutputStream()
        vm.writeWith { out }
        assertEquals(PluginNotice.SAVED, vm.uiState.first { it.notice != null }.notice)
        assertEquals(template, out.toString(Charsets.UTF_8.name()))

        vm.delete("my_null_cipher_check")
        assertEquals(PluginNotice.DELETED, vm.uiState.first { it.notice == PluginNotice.DELETED }.notice)
        assertTrue(vm.uiState.value.plugins.isEmpty())
        assertTrue("delete:my_null_cipher_check:ok" in audit)
    }

    private fun vm(store: PluginStore, registry: LocalAnalyzerRegistry?, caps: Flow<Set<CapabilityId>>?) =
        PluginsViewModel(
            store = store,
            documents = null,
            compiler = null,
            registry = registry,
            capabilities = caps?.let { flow -> DeviceCapabilities { flow } },
            audit = ResearchAudit { _, action, target, result -> audit += "$action:$target:$result" },
            io = Dispatchers.Main,
        )

    private fun TestScope.collect(vm: PluginsViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
    }
}
