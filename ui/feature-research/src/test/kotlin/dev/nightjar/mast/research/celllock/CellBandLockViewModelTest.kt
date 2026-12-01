package dev.nightjar.mast.research.celllock

import dev.nightjar.mast.research.write.RecordingAudit
import dev.nightjar.mast.research.write.RefusalReason
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import dev.nightjar.mast.research.write.gate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CellBandLockViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val audit = RecordingAudit()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun vm(port: CellBandLockPort?, open: Boolean = true) =
        CellBandLockViewModel(CellLockFlow(gate(open), port, audit, wallMs = { 1L }), port)

    /** Keeps the state subscribed, so [CellBandLockViewModel.uiState] follows every change. */
    private fun TestScope.watch(model: CellBandLockViewModel): CellBandLockViewModel {
        backgroundScope.launch { model.uiState.collect {} }
        runCurrent()
        return model
    }

    private fun CellBandLockViewModel.fill(arfcn: String = "1300", pci: String = "123") {
        setField(LockField.ARFCN, arfcn)
        setField(LockField.PCI, pci)
    }

    @Test
    fun aBuildWithoutAPortIsNotBoundAndSendsNothing() = runTest(dispatcher) {
        val model = watch(vm(port = null))

        model.fill()
        model.lock()
        model.unlock()

        val state = model.uiState.value
        assertFalse(state.bound)
        assertFalse(state.lockAvailable)
        // The flow answers "not available" for both. The control disables the buttons, so this is the last guard.
        assertEquals(ResearchWriteOutcome.NotAvailable, state.last?.outcome)
        assertEquals(listOf("submitted", "not_available"), audit.rows.map { it.result }.takeLast(2))
    }

    @Test
    fun theLockAvailableFlagFollowsThePort() = runTest(dispatcher) {
        val port = ScriptedLockPort(available = false)
        val model = watch(vm(port))
        assertTrue(model.uiState.value.bound)
        assertFalse(model.uiState.value.lockAvailable)

        port.availability.value = true
        assertTrue(model.uiState.value.lockAvailable)

        port.availability.value = false
        assertFalse(model.uiState.value.lockAvailable)
    }

    @Test
    fun anAvailabilityFlowThatFailsLeavesTheLockNotAvailable() = runTest(dispatcher) {
        val port = object : CellBandLockPort {
            override val lockAvailable: Flow<Boolean> = flow {
                emit(true)
                throw IllegalStateException("registry closed")
            }

            override suspend fun lock(request: CellLockRequest) = ResearchWriteOutcome.NotAvailable

            override suspend fun unlock(sim: Int, netType: LockNetType) = ResearchWriteOutcome.NotAvailable
        }

        val model = watch(vm(port))

        assertFalse(model.uiState.value.lockAvailable)
    }

    @Test
    fun editingTheFormUpdatesTheValidityAndTheBadFields() = runTest(dispatcher) {
        val model = watch(vm(ScriptedLockPort()))
        assertFalse(model.uiState.value.canSubmit)
        assertEquals(emptySet(), model.uiState.value.bad)

        model.fill()
        assertTrue(model.uiState.value.canSubmit)

        model.setField(LockField.ARFCN, "999999")
        assertFalse(model.uiState.value.canSubmit)
        assertEquals(setOf(LockField.ARFCN), model.uiState.value.bad)

        // Another network type has larger bounds, so the same number becomes valid.
        model.setNetType(LockNetType.NR)
        assertTrue(model.uiState.value.canSubmit)
        assertEquals(emptySet(), model.uiState.value.bad)
    }

    @Test
    fun theFieldsTakeOnlyDecimalDigits() = runTest(dispatcher) {
        val model = watch(vm(ScriptedLockPort()))

        model.setField(LockField.ARFCN, "12ab 3-4")
        model.setField(LockField.PCI, "1".repeat(40))

        assertEquals("1234", model.uiState.value.form.arfcn)
        assertEquals(CellLockInput.MAX_DIGITS, model.uiState.value.form.pci.length)
    }

    @Test
    fun aSimOutsideTheSlotsIsIgnored() = runTest(dispatcher) {
        val model = watch(vm(ScriptedLockPort()))

        model.setSim(1)
        model.setSim(2)
        model.setSim(-1)

        assertEquals(1, model.uiState.value.form.sim)
    }

    @Test
    fun lockSendsTheRequestOfTheFormAndShowsTheAnswer() = runTest(dispatcher) {
        val port = ScriptedLockPort()
        val model = watch(vm(port))
        model.setSim(1)
        model.setNetType(LockNetType.NR)
        model.fill(arfcn = "632628", pci = "401")
        model.setField(LockField.BAND, "78")
        model.setField(LockField.SCS, "1")
        model.setField(LockField.LOCK_MODE, "2")
        model.setEnforce(true)
        model.setGsm1900(true)

        model.lock()

        assertEquals(
            listOf<PortCall>(
                PortCall.Lock(
                    CellLockRequest(
                        sim = 1,
                        netType = LockNetType.NR,
                        arfcn = 632_628,
                        pci = 401,
                        band = 78,
                        scs = 1,
                        lockMode = 2,
                        enforce = true,
                        enableGsm1900 = true,
                    ),
                ),
            ),
            port.calls,
        )
        val state = model.uiState.value
        assertFalse(state.submitting)
        assertEquals(CellLockAction.LOCK, state.last?.action)
        assertEquals("sim2/nr/arfcn632628/pci401", state.last?.target)
        assertEquals(ResearchWriteOutcome.Applied(LOCK_TXN, readBack = null), state.last?.outcome)
        assertFalse(state.auditMissing)
    }

    @Test
    fun lockDoesNothingWhileAFieldIsNotValid() = runTest(dispatcher) {
        val port = ScriptedLockPort()
        val model = watch(vm(port))

        model.lock()
        model.fill(arfcn = "999999")
        model.lock()

        assertTrue(port.calls.isEmpty())
        assertNull(model.uiState.value.last)
    }

    @Test
    fun unlockSendsTheChosenSimAndNetworkTypeWithoutAValidForm() = runTest(dispatcher) {
        val port = ScriptedLockPort(available = false)
        val model = watch(vm(port))
        model.setSim(1)
        model.setNetType(LockNetType.NR)

        model.unlock()

        assertEquals(listOf<PortCall>(PortCall.Unlock(1, LockNetType.NR)), port.calls)
        assertEquals(CellLockAction.UNLOCK, model.uiState.value.last?.action)
        assertEquals("sim2/nr", model.uiState.value.last?.target)
    }

    @Test
    fun aSecondSendWaitsUntilTheFirstEnds() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val port = ScriptedLockPort(answer = {
            release.await()
            ResearchWriteOutcome.Applied(LOCK_TXN, readBack = null)
        })
        val model = watch(vm(port))
        model.fill()

        model.lock()
        model.lock()
        model.unlock()
        assertTrue(model.uiState.value.submitting)
        model.dismissResult()
        assertEquals(1, port.calls.size)

        release.complete(Unit)

        assertFalse(model.uiState.value.submitting)
        assertEquals(1, port.calls.size)
        assertNotNull(model.uiState.value.last)
    }

    @Test
    fun researchModeOffShowsALockedResultAndSendsNothing() = runTest(dispatcher) {
        val port = ScriptedLockPort()
        val model = watch(vm(port, open = false))
        model.fill()

        model.lock()

        assertTrue(port.calls.isEmpty())
        assertEquals(ResearchWriteOutcome.Refused(RefusalReason.LOCKED, ""), model.uiState.value.last?.outcome)
    }

    @Test
    fun aFailedAuditRowIsShownNextToTheAnswer() = runTest(dispatcher) {
        audit.fail = true
        val model = watch(vm(ScriptedLockPort()))
        model.fill()

        model.lock()

        assertTrue(model.uiState.value.auditMissing)
        assertIs<ResearchWriteOutcome.Applied>(model.uiState.value.last?.outcome)
    }

    @Test
    fun theAnswerCanBeClosedAndANewSendClearsTheOldOne() = runTest(dispatcher) {
        val model = watch(vm(ScriptedLockPort()))
        model.fill()
        model.lock()
        assertNotNull(model.uiState.value.last)

        model.dismissResult()
        assertNull(model.uiState.value.last)

        model.lock()
        assertNotNull(model.uiState.value.last)
        model.unlock()
        assertEquals(CellLockAction.UNLOCK, model.uiState.value.last?.action)
    }
}
