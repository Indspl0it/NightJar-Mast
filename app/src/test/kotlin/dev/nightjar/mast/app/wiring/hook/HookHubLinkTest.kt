package dev.nightjar.mast.app.wiring.hook

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.R
import dev.nightjar.mast.app.wiring.radioactions.HubHookModePort
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.HookAction
import dev.nightjar.mast.dal.api.provider.extra.HookDecision
import dev.nightjar.mast.dal.api.provider.extra.HookDecisionRequest
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyKind
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyRule
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyTable
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModeStatus
import dev.nightjar.mast.hook.host.HookConfirmRequest
import dev.nightjar.mast.hook.host.HookProcessInfo
import dev.nightjar.mast.hook.host.PolicyPushResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PipelineHealth
import nightjar.contract.v1.PolicySnapshot
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HookHubLinkTest {
    private class FakeHub : HookHubPort {
        val mutableProcesses = MutableStateFlow<List<HookProcessInfo>>(emptyList())
        override val processes: StateFlow<List<HookProcessInfo>> = mutableProcesses
        val snapshots = mutableListOf<PolicySnapshot>()
        var pushResult = PolicyPushResult.ACCEPTED
        var listener: ((HookConfirmRequest) -> Unit)? = null
        val releases = mutableListOf<Triple<Long, Long, Boolean>>()

        override fun pushPolicy(snapshot: PolicySnapshot): PolicyPushResult {
            snapshots += snapshot
            return pushResult
        }

        override fun setConfirmListener(listener: ((HookConfirmRequest) -> Unit)?) {
            this.listener = listener
        }

        override fun release(sessionId: Long, confirmId: Long, allow: Boolean): Boolean {
            releases += Triple(sessionId, confirmId, allow)
            return true
        }
    }

    private val hub = FakeHub()
    private var now = 0L

    private fun TestScope.link(): HookHubLink =
        HookHubLink(hub, backgroundScope, { now }).also { it.start() }

    private fun phone(hookIds: List<String> = listOf("esim_confirm")) =
        HookProcessInfo(1001, "com.android.phone", "com.android.phone", hookIds, 0, 0, 0, 0)

    @Test
    fun aPolicyTableBecomesOneModePerHook() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        hub.mutableProcesses.value = listOf(phone())
        val table = HookPolicyTable(
            version = 7,
            rules = listOf(
                HookPolicyRule(HookPolicyKind.ESIM, "download", HookAction.BLOCK),
                HookPolicyRule(HookPolicyKind.ESIM, "", HookAction.PROMPT),
            ),
            defaultAction = HookAction.ALLOW,
        )

        val result = link.pushPolicy(table, TxnId(1))

        assertThat(result).isEqualTo(ControlResult.Done(HookPolicyTable.encodeAck(7)))
        val modes = hub.snapshots.single().hooks.associate { it.hook_id to it.mode }
        assertThat(modes).containsExactly("esim_confirm", PolicySnapshot.Mode.MODE_CONFIRM)
        assertThat(hub.snapshots.single().version).isEqualTo(7L)
    }

    @Test
    fun aPushWithoutAHookedProcessIsUnsupportedAndBadTablesFail() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        val table = HookPolicyTable(1, emptyList(), HookAction.PROMPT)
        assertThat(link.pushPolicy(table, TxnId(1))).isEqualTo(ControlResult.Unsupported)

        assertThat(link.pushPolicy(table.copy(version = 0), TxnId(2))).isInstanceOf(ControlResult.Failed::class.java)
        hub.pushResult = PolicyPushResult.REJECTED_STALE
        assertThat(link.pushPolicy(table, TxnId(3))).isEqualTo(ControlResult.Failed("stale_version"))
        hub.pushResult = PolicyPushResult.REJECTED_INVALID
        assertThat(link.pushPolicy(table, TxnId(4))).isEqualTo(ControlResult.Failed("invalid_table"))
    }

    @Test
    fun aPromptGoesToTheAppAndTheAnswerGoesBackToTheProcessThatAsked() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        val seen = mutableListOf<HookDecisionRequest>()
        backgroundScope.launch { link.decisionRequests().collect { seen += it } }

        hub.listener!!(HookConfirmRequest(1001, "com.android.phone", 55L, 302, byteArrayOf(), 1L))
        hub.listener!!(HookConfirmRequest(10071, "com.google.android.euicc", 55L, 301, byteArrayOf(), 2L))
        hub.listener!!(HookConfirmRequest(1001, "com.android.phone", 56L, 999, byteArrayOf(), 1L))

        assertThat(seen.map { it.kind }).containsExactly(HookPolicyKind.ESIM, HookPolicyKind.ESIM).inOrder()
        link.answer(seen[1].requestId, HookDecision.BLOCK)
        link.answer(seen[0].requestId, HookDecision.ALLOW)
        link.answer(seen[0].requestId, HookDecision.ALLOW) // A second answer does nothing.
        link.answer(12_345L, HookDecision.ALLOW) // Unknown: nothing.

        assertThat(hub.releases).containsExactly(Triple(2L, 55L, false), Triple(1L, 55L, true)).inOrder()
    }

    @Test
    fun anAnswerAfterTheHookTimeoutDoesNothing() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        val seen = mutableListOf<HookDecisionRequest>()
        backgroundScope.launch { link.decisionRequests().collect { seen += it } }
        hub.listener!!(HookConfirmRequest(1001, "com.android.phone", 1L, 301, byteArrayOf(), 1L))

        now += HookHubLink.CONFIRM_TIMEOUT_MS * 1_000_000L
        link.answer(seen.single().requestId, HookDecision.ALLOW)

        assertThat(hub.releases).isEmpty()
    }

    @Test
    fun theStateFollowsTheRegisteredProcesses() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        assertThat(link.state.value).isEqualTo(HookState.ABSENT)
        hub.mutableProcesses.value = listOf(phone(listOf("aosp_emergency_observe", "esim_confirm")))
        assertThat(link.state.value).isEqualTo(HookState.ACTIVE)
        assertThat(link.hookStatuses.value.keys).containsExactly("aosp_emergency_observe", "esim_confirm")
        hub.mutableProcesses.value = emptyList()
        assertThat(link.state.value).isEqualTo(HookState.ABSENT)
    }

    @Test
    fun aFrameworkThatLoadedTheModuleInTheAppReadsLoadingUntilTheFirstProcessLinks() = runTest(UnconfinedTestDispatcher()) {
        val link = HookHubLink(hub, backgroundScope, { now }, frameworkLoaded = { true }).also { it.start() }
        // App start: nothing linked yet, but the framework runs. Never "absent".
        assertThat(link.state.value).isEqualTo(HookState.LOADING)

        hub.mutableProcesses.value = listOf(process("system_server", "aosp_supl_set_id"))
        assertThat(link.state.value).isEqualTo(HookState.LOADING)

        hub.mutableProcesses.value = listOf(process("system_server", "aosp_supl_set_id"), phone())
        assertThat(link.state.value).isEqualTo(HookState.ACTIVE)

        // The app process was replaced again: every link is gone, the framework still runs.
        hub.mutableProcesses.value = emptyList()
        assertThat(link.state.value).isEqualTo(HookState.LOADING)
    }

    @Test
    fun withoutTheFrameworkFlagNoLinkedProcessReadsAbsent() = runTest(UnconfinedTestDispatcher()) {
        val link = HookHubLink(hub, backgroundScope, { now }, frameworkLoaded = { false }).also { it.start() }
        assertThat(link.state.value).isEqualTo(HookState.ABSENT)

        val throwing = HookHubLink(hub, backgroundScope, { now }, frameworkLoaded = { error("unreadable") }).also { it.start() }
        assertThat(throwing.state.value).isEqualTo(HookState.ABSENT)
    }

    @Test
    fun theStateRuleOfAnEmptyProcessListFollowsTheFrameworkFlag() {
        assertThat(HookHubLink.stateOf(emptyList(), emptyMap(), frameworkLoaded = true)).isEqualTo(HookState.LOADING)
        assertThat(HookHubLink.stateOf(emptyList(), emptyMap(), frameworkLoaded = false)).isEqualTo(HookState.ABSENT)
        assertThat(HookHubLink.stateOf(emptyList(), emptyMap())).isEqualTo(HookState.ABSENT)
    }

    private class RecordingSink : HookPromptSink {
        val shown = mutableListOf<HookPrompt>()
        val dismissed = mutableListOf<Long>()

        override fun show(prompt: HookPrompt) {
            shown += prompt
        }

        override fun dismiss(requestId: Long) {
            dismissed += requestId
        }
    }

    private fun esimDetails(operation: String): ByteArray = NormalizedEvent.ADAPTER.encode(
        NormalizedEvent(
            generic_event = GenericEvent(
                type = "esim_operation_confirm",
                fields = mapOf("operation" to operation, "outcome" to "pending"),
            ),
        ),
    )

    @Test
    fun aPromptReachesTheSinkWithTheOperationAndTheAnswerRemovesIt() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        val sink = RecordingSink()
        link.setPromptSink(sink)

        hub.listener!!(HookConfirmRequest(1001, "com.android.phone", 7L, 301, esimDetails("download"), 1L))

        val prompt = sink.shown.single()
        assertThat(prompt.request.kind).isEqualTo(HookPolicyKind.ESIM)
        assertThat(prompt.request.summary).isEqualTo("download")
        assertThat(prompt.details.operation).isEqualTo("download")
        link.answer(prompt.request.requestId, HookDecision.BLOCK)
        assertThat(hub.releases).containsExactly(Triple(1L, 7L, false))
        assertThat(sink.dismissed).containsExactly(prompt.request.requestId)
    }

    @Test
    fun promptsThatCameBeforeTheSinkAreShownWhenItIsSet() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        hub.listener!!(HookConfirmRequest(1001, "com.android.phone", 1L, 302, byteArrayOf(), 1L))
        hub.listener!!(HookConfirmRequest(1001, "com.android.phone", 2L, 301, esimDetails("download"), 1L))
        val sink = RecordingSink()

        link.setPromptSink(sink)

        assertThat(sink.shown.map { it.request.kind }).containsExactly(HookPolicyKind.ESIM, HookPolicyKind.ESIM).inOrder()
        link.setPromptSink(RecordingSink())
        assertThat(sink.shown).hasSize(2)
    }

    @Test
    fun aPromptEndsWhenTheHookReportsItsOwnTimeOutAndNoTimerRuns() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        val sink = RecordingSink()
        link.setPromptSink(sink)
        hub.listener!!(HookConfirmRequest(1001, "com.android.phone", 9L, 301, esimDetails("switch"), 1L))

        // Time alone does not end the prompt: the app has no timer.
        testScheduler.advanceTimeBy(HookHubLink.CONFIRM_TIMEOUT_MS)
        testScheduler.runCurrent()
        assertThat(hub.releases).isEmpty()
        assertThat(sink.dismissed).isEmpty()

        // The hook reports that it dropped the operation. The prompt goes away.
        link.onHookEvent(generic("esim_operation", -1, "outcome" to "timed_out_dropped", "notify_user" to "true"))

        // No decision goes to the hook. It dropped the operation and told the user.
        assertThat(hub.releases).isEmpty()
        assertThat(sink.dismissed).containsExactly(sink.shown.single().request.requestId)
        // A late answer to the ended prompt does nothing.
        link.answer(sink.shown.single().request.requestId, HookDecision.ALLOW)
        assertThat(hub.releases).isEmpty()
    }

    @Test
    fun aPromptAlsoEndsWhenTheHookReportsThatItAllowedAfterTheTimeOut() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        val sink = RecordingSink()
        link.setPromptSink(sink)
        hub.listener!!(HookConfirmRequest(1001, "com.android.phone", 9L, 301, esimDetails("switch"), 1L))
        link.onHookEvent(generic("esim_operation", -1, "outcome" to "timed_out_allowed", "notify_user" to "false"))

        assertThat(sink.dismissed).containsExactly(sink.shown.single().request.requestId)
    }

    @Test
    fun anAnsweredPromptIsNotEndedByALaterTimeOutReport() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        link.setPromptSink(RecordingSink())
        hub.listener!!(HookConfirmRequest(1001, "com.android.phone", 9L, 301, esimDetails("switch"), 1L))
        link.answer(1L, HookDecision.BLOCK)
        link.onHookEvent(generic("esim_operation", -1, "outcome" to "timed_out_dropped", "notify_user" to "true"))

        assertThat(hub.releases).containsExactly(Triple(1L, 9L, false))
    }

    @Test
    fun theNotifierAllowsAtOnceWhenItCannotShowThePrompt() {
        val answers = mutableListOf<Pair<Long, HookDecision>>()
        val poster = object : HookPromptPoster {
            override fun post(prompt: HookPrompt): Boolean = false

            override fun cancel(requestId: Long) = Unit
        }
        val prompt = HookPrompt(
            HookDecisionRequest(5L, HookPolicyKind.ESIM, "esim_confirm", "download", HookHubLink.CONFIRM_TIMEOUT_MS.milliseconds),
            HookPromptDetails(operation = "download"),
        )

        HookPromptNotifier(poster) { id, decision -> answers += id to decision }.show(prompt)

        assertThat(answers).containsExactly(5L to HookDecision.ALLOW)
    }

    @Test
    fun theNotifierAllowsWhenThePosterThrows() {
        val answers = mutableListOf<Pair<Long, HookDecision>>()
        val poster = object : HookPromptPoster {
            override fun post(prompt: HookPrompt): Boolean = error("no manager")

            override fun cancel(requestId: Long) = error("no manager")
        }
        val prompt = HookPrompt(
            HookDecisionRequest(6L, HookPolicyKind.ESIM, "esim_confirm", "switch", HookHubLink.CONFIRM_TIMEOUT_MS.milliseconds),
            HookPromptDetails(operation = "switch"),
        )
        val notifier = HookPromptNotifier(poster) { id, decision -> answers += id to decision }

        notifier.show(prompt)
        notifier.dismiss(6L)

        assertThat(answers).containsExactly(6L to HookDecision.ALLOW)
    }

    @Test
    fun theDetailsKeepOnlyPlainValues() {
        val parsed = HookPromptDetails.parse(esimDetails("switch"))
        assertThat(parsed.operation).isEqualTo("switch")
        assertThat(parsed.subject(HookPolicyKind.ESIM)).isEqualTo("switch")

        val odd = HookPromptDetails.parse(esimDetails("<script>"))
        assertThat(odd.operation).isNull()
        assertThat(HookPromptDetails.parse(byteArrayOf(1, 2, 3, 4, 5)).operation).isNull()
        assertThat(HookPromptDetails.parse(byteArrayOf())).isEqualTo(HookPromptDetails())
    }

    @Test
    fun theWordsDependOnTheOperation() {
        fun body(kind: HookPolicyKind, details: HookPromptDetails) = HookPromptWording.of(kind, details).bodyRes
        assertThat(body(HookPolicyKind.ESIM, HookPromptDetails(operation = "switch"))).isEqualTo(R.string.hook_prompt_esim_switch)
        assertThat(body(HookPolicyKind.ESIM, HookPromptDetails(operation = "download"))).isEqualTo(R.string.hook_prompt_esim_download)
        assertThat(body(HookPolicyKind.ESIM, HookPromptDetails())).isEqualTo(R.string.hook_prompt_esim_other)
    }

    private fun manifest(process: String, vararg lines: Pair<String, String>) = NormalizedEvent(
        generic_event = GenericEvent(
            type = HookHubLink.MANIFEST_EVENT_TYPE,
            fields = mapOf("process" to process) + lines.associate { "hook.${it.first}" to it.second },
        ),
    )

    private fun process(name: String, vararg ids: String) = HookProcessInfo(1000, name, name, ids.toList(), 0, 0, 0, 0)

    @Test
    fun theModuleIsLoadingUntilThePhoneProcessRegisters() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        hub.mutableProcesses.value = listOf(process("com.oplus.subsys", "oplus_subsys"))
        assertThat(link.state.value).isEqualTo(HookState.LOADING)

        hub.mutableProcesses.value = listOf(process("com.oplus.subsys", "oplus_subsys"), process("com.android.phone", "aosp_emergency_observe"))
        assertThat(link.state.value).isEqualTo(HookState.ACTIVE)
    }

    @Test
    fun aHookThatFoundNoTargetOrDisabledItselfDegradesTheModule() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        hub.mutableProcesses.value = listOf(process("com.android.phone", "aosp_emergency_observe", "esim_confirm", "ims_gate"))
        assertThat(link.hookStatuses.value.values.map { it.state }.toSet()).containsExactly(PipelineHealth.State.STATE_OK)

        link.onHookEvent(
            manifest(
                "com.android.phone",
                "aosp_emergency_observe" to "active;failures=0",
                "esim_confirm" to "unresolved;failures=0",
                "ims_gate" to "disabled;failures=3",
            ),
        )

        val statuses = link.hookStatuses.value
        assertThat(statuses.getValue("aosp_emergency_observe").state).isEqualTo(PipelineHealth.State.STATE_OK)
        assertThat(statuses.getValue("esim_confirm").state).isEqualTo(PipelineHealth.State.STATE_DOWN)
        assertThat(statuses.getValue("esim_confirm").detail_code).isEqualTo("unresolved")
        assertThat(statuses.getValue("ims_gate").state).isEqualTo(PipelineHealth.State.STATE_DOWN)
        assertThat(link.state.value).isEqualTo(HookState.DEGRADED)

        // The statuses feed the mode port: a down hook is not ready.
        assertThat(HubHookModePort.statusOf(link.state.value, statuses["esim_confirm"])).isEqualTo(HookModeStatus.UNRESOLVED)
        assertThat(HubHookModePort.statusOf(link.state.value, statuses["aosp_emergency_observe"])).isEqualTo(HookModeStatus.READY)
    }

    @Test
    fun aHookWhoseTargetIsMissingOnThisFirmwareDoesNotDegradeTheModule() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        hub.mutableProcesses.value = listOf(process("com.android.phone", "aosp_emergency_observe", "esim_confirm"))

        link.onHookEvent(
            manifest("com.android.phone", "aosp_emergency_observe" to "active;failures=0", "esim_confirm" to "unresolved;failures=0"),
        )

        // The hook itself is not ready, but a missing target is a limit of the phone, not a fault.
        assertThat(link.hookStatuses.value.getValue("esim_confirm").state).isEqualTo(PipelineHealth.State.STATE_DOWN)
        assertThat(HubHookModePort.statusOf(link.state.value, link.hookStatuses.value["esim_confirm"]))
            .isEqualTo(HookModeStatus.UNRESOLVED)
        assertThat(link.state.value).isEqualTo(HookState.ACTIVE)
    }

    @Test
    fun aKilledHookIsDisabledNotDegradedAndFailuresDegradeAnActiveHook() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        hub.mutableProcesses.value = listOf(process("com.android.phone", "aosp_emergency_observe", "esim_confirm"))

        link.onHookEvent(manifest("com.android.phone", "aosp_emergency_observe" to "killed;failures=0", "esim_confirm" to "active;failures=0"))
        assertThat(link.hookStatuses.value.getValue("aosp_emergency_observe").state).isEqualTo(PipelineHealth.State.STATE_DISABLED)
        assertThat(link.hookStatuses.value.getValue("aosp_emergency_observe").detail_code).isEqualTo("killed")
        assertThat(link.state.value).isEqualTo(HookState.ACTIVE)

        link.onHookEvent(manifest("com.android.phone", "aosp_emergency_observe" to "active;failures=0", "esim_confirm" to "active;failures=2"))
        assertThat(link.hookStatuses.value.getValue("esim_confirm").state).isEqualTo(PipelineHealth.State.STATE_DEGRADED)
        assertThat(link.state.value).isEqualTo(HookState.DEGRADED)
    }

    @Test
    fun aHookIdInTwoProcessesCountsAsWorkingWhenOneCopyWorks() {
        val processes = listOf(process("a.one", "ims_gate"), process("a.two", "ims_gate"))
        val manifests = mapOf(
            "a.one" to mapOf("ims_gate" to ManifestLine(ManifestState.UNRESOLVED, 0L)),
            "a.two" to mapOf("ims_gate" to ManifestLine(ManifestState.ACTIVE, 0L)),
        )

        assertThat(HookHubLink.statusesOf(processes, manifests).getValue("ims_gate").state).isEqualTo(PipelineHealth.State.STATE_OK)
    }

    @Test
    fun otherEventsAndBadManifestsAreIgnored() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        hub.mutableProcesses.value = listOf(process("com.android.phone", "aosp_emergency_observe"))

        link.onHookEvent(NormalizedEvent())
        link.onHookEvent(NormalizedEvent(generic_event = GenericEvent(type = "other", fields = mapOf("process" to "com.android.phone"))))
        link.onHookEvent(manifest("", "aosp_emergency_observe" to "unresolved;failures=0"))
        link.onHookEvent(manifest("com.android.phone", "aosp_emergency_observe" to "weird;failures=x"))

        assertThat(link.hookStatuses.value.getValue("aosp_emergency_observe").state).isEqualTo(PipelineHealth.State.STATE_OK)
    }

    /** A store in memory, shared by two links as by two app processes. */
    private class MemoryPolicyStore : HookPolicyStore {
        var policy: StoredHookPolicy? = null

        override fun load(): StoredHookPolicy? = policy

        override fun save(policy: StoredHookPolicy): Boolean {
            this.policy = policy
            return true
        }
    }

    @Test
    fun anAcceptedPolicyReadsBackAfterAnAppRestartAndIsPushedAgainWithAHigherVersion() = runTest(UnconfinedTestDispatcher()) {
        val store = MemoryPolicyStore()
        hub.mutableProcesses.value = listOf(phone())
        val first = HookHubLink(hub, backgroundScope, { now }, store).also { it.start() }
        val rule = HookPolicyRule(HookPolicyKind.ESIM, match = "", action = HookAction.PROMPT)
        first.updatePolicy(TxnId(1)) { it.copy(rules = listOf(rule)) }
        first.setHookParams("sample_hook", mapOf("line" to "a\tb"), TxnId(2))
        val written = first.currentPolicy!!
        val pushes = hub.snapshots.size

        // A new app process: the phone process still holds the table.
        val second = HookHubLink(hub, backgroundScope, { now }, store).also { it.start() }

        assertThat(second.currentPolicy?.rules).isEqualTo(written.rules)
        assertThat(hub.snapshots.size).isEqualTo(pushes + 1)
        assertThat(second.currentPolicy!!.version).isGreaterThan(written.version)
        assertThat(store.policy?.params).containsExactly("sample_hook", mapOf("line" to "a\tb"))
    }

    @Test
    fun parametersWithSinceBootTimesAreDroppedAfterAReboot() = runTest(UnconfinedTestDispatcher()) {
        val store = MemoryPolicyStore()
        hub.mutableProcesses.value = listOf(phone())
        var wall = 1_700_000_000_000L
        val first = HookHubLink(hub, backgroundScope, { now }, store, { wall }).also { it.start() }
        first.setHookParams("sample_hook", mapOf("held_until" to "5000000000"), TxnId(1))

        // Same boot: the app process restarted only.
        val sameBoot = HookHubLink(hub, backgroundScope, { now }, store, { wall + 5_000 }).also { it.start() }
        assertThat(sameBoot.hookParamsOf("sample_hook")).isNotNull()

        // The phone rebooted: the since-boot clock is small again and the wall clock moved on.
        val afterReboot = HookHubLink(hub, backgroundScope, { 1_000_000L }, store, { wall + 3_600_000 }).also { it.start() }
        assertThat(afterReboot.hookParamsOf("sample_hook")).isNull()
        assertThat(afterReboot.currentPolicy).isNotNull()
    }

    @Test
    fun theStoredPolicyTextParsesBackToTheSamePolicy() {
        val policy = StoredHookPolicy(
            HookPolicyTable(
                version = 42,
                rules = listOf(
                    HookPolicyRule(HookPolicyKind.ESIM, match = "", action = HookAction.BLOCK),
                    HookPolicyRule(HookPolicyKind.ESIM, match = "download a", action = HookAction.PROMPT),
                ),
                defaultAction = HookAction.ALLOW,
            ),
            mapOf("sample_hook" to mapOf("line" to "x\ny=z")),
        )

        val text = FileHookPolicyStore.format(policy)

        assertThat(FileHookPolicyStore.parse(text.lines())).isEqualTo(policy)
        assertThat(FileHookPolicyStore.parse(listOf("v0"))).isNull()
        assertThat(FileHookPolicyStore.parse(listOf("v1", "rule=STK\tNOPE\t"))).isNull()
    }

    private fun generic(type: String, sim: Int, vararg fields: Pair<String, String>) = NormalizedEvent(
        sim = sim,
        generic_event = GenericEvent(type = type, fields = linkedMapOf(*fields)),
    )

    @Test
    fun aHookOutcomeThatAsksForANoticeGoesToTheOutcomeSink() = runTest(UnconfinedTestDispatcher()) {
        val link = link()
        val notes = ArrayList<HookOutcomeNote>()
        link.setOutcomeSink { notes += it }

        // The call gate is removed: its event type gives no notice any more.
        link.onHookEvent(generic("ims_gate", 0, "outcome" to "rang_unasked", "notify_user" to "true"))
        link.onHookEvent(generic("esim_operation", 1, "outcome" to "denied", "notify_user" to "false"))
        link.onHookEvent(generic("esim_operation", 1, "outcome" to "timed_out_dropped", "notify_user" to "true"))
        link.onHookEvent(generic("esim_operation", 1, "outcome" to "refused_unreachable", "notify_user" to "true"))
        link.onHookEvent(generic("other_type", 1, "outcome" to "blocked", "notify_user" to "true"))

        assertThat(notes).containsExactly(
            HookOutcomeNote(HookOutcomeKind.ESIM, HookOutcomeClass.STOPPED),
            HookOutcomeNote(HookOutcomeKind.ESIM, HookOutcomeClass.REFUSED_UNREACHABLE),
        ).inOrder()
    }

    @Test
    fun aRequestOfAnUnknownKindShowsNoPrompt() = runTest(UnconfinedTestDispatcher()) {
        val sinkLink = link()
        val shown = ArrayList<HookPrompt>()
        sinkLink.setPromptSink(object : HookPromptSink {
            override fun show(prompt: HookPrompt) {
                shown += prompt
            }

            override fun dismiss(requestId: Long) = Unit
        })
        hub.listener?.invoke(HookConfirmRequest(1001, "com.android.phone", 5L, 601, ByteArray(0), 1L))
        assertThat(shown).isEmpty()
    }

    /** A hub whose first push waits until the test lets it go, as a slow hooked process does. */
    private class SlowHub : HookHubPort {
        override val processes: StateFlow<List<HookProcessInfo>> = MutableStateFlow(emptyList())
        val snapshots: MutableList<PolicySnapshot> = java.util.Collections.synchronizedList(mutableListOf())
        val inFirstPush = CountDownLatch(1)
        val releaseFirstPush = CountDownLatch(1)

        override fun pushPolicy(snapshot: PolicySnapshot): PolicyPushResult {
            if (snapshots.isEmpty()) {
                snapshots += snapshot
                inFirstPush.countDown()
                releaseFirstPush.await(LATCH_SECONDS, TimeUnit.SECONDS)
            } else {
                snapshots += snapshot
            }
            return PolicyPushResult.ACCEPTED
        }

        override fun setConfirmListener(listener: ((HookConfirmRequest) -> Unit)?) = Unit

        override fun release(sessionId: Long, confirmId: Long, allow: Boolean): Boolean = true
    }

    /**
     * Three threads: the first push hangs in a slow hooked process; two more changes come on two
     * other threads while it hangs. No lock is held across the slow push: the two changes queue at
     * once and go out together in one push after it, and both keep their content. The old code held
     * the policy lock across each push and sent three pushes, one after another.
     */
    @Test
    fun changesDuringASlowPushQueueWithoutALockAndGoOutInOnePush() {
        val slow = SlowHub()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val link = HookHubLink(slow, scope, { 5_000_000_000L }, io = Dispatchers.IO).also { it.start() }
        try {
            val first = thread { runBlocking { link.updatePolicy(TxnId(1)) { it.copy(defaultAction = HookAction.PROMPT) } } }
            assertThat(slow.inFirstPush.await(LATCH_SECONDS, TimeUnit.SECONDS)).isTrue()

            val queuedBoth = CountDownLatch(2)
            val results = java.util.Collections.synchronizedList(mutableListOf<ControlResult>())
            val second = thread {
                runBlocking {
                    queuedBoth.countDown()
                    results += link.setHookParams("cb_note", mapOf("line" to "a"), TxnId(2))
                }
            }
            val third = thread {
                runBlocking {
                    queuedBoth.countDown()
                    results += link.updatePolicy(TxnId(3)) {
                        it.copy(rules = listOf(HookPolicyRule(HookPolicyKind.ESIM, "", HookAction.BLOCK)))
                    }
                }
            }
            assertThat(queuedBoth.await(LATCH_SECONDS, TimeUnit.SECONDS)).isTrue()
            // Both changes reach the queue while the first push still hangs: no lock holds them.
            // The old code held them at the policy lock until the slow push ended.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LATCH_SECONDS)
            while (link.queuedChanges() < 2 && System.nanoTime() < deadline) Thread.yield()
            assertThat(link.queuedChanges()).isEqualTo(2)
            assertThat(slow.snapshots).hasSize(1)

            slow.releaseFirstPush.countDown()
            listOf(first, second, third).forEach { it.join(LATCH_SECONDS * 1_000) }

            assertThat(results).hasSize(2)
            results.forEach { assertThat(it).isEqualTo(ControlResult.Unsupported) }
            // One more push carries both changes, on top of the first one.
            assertThat(slow.snapshots).hasSize(2)
            val last = slow.snapshots.last()
            val esim = last.hooks.first { it.hook_id == "esim_confirm" }
            assertThat(esim.mode).isEqualTo(PolicySnapshot.Mode.MODE_BLOCK)
            assertThat(last.hooks.map { it.hook_id }).contains("cb_note")
            assertThat(link.currentPolicy?.defaultAction).isEqualTo(HookAction.PROMPT)
            assertThat(link.hookParamsOf("cb_note")).containsExactly("line", "a")
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val LATCH_SECONDS = 10L
    }
}
