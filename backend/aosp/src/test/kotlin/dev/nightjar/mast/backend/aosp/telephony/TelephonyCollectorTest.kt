package dev.nightjar.mast.backend.aosp.telephony

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TelephonyCollectorTest {

    private val twoSims = SubscriptionsRead.Active(
        listOf(ActiveSubscription(subscriptionId = 3, slot = 0), ActiveSubscription(subscriptionId = 5, slot = 1)),
    )

    private fun TestScope.collector(source: FakeTelephonySource): TelephonyCollector = TelephonyCollector(
        source = source,
        stamper = testStamper(),
        selfInduced = SelfInducedNetTypeWindow(elapsedNanos = { 0L }),
        readDispatcher = UnconfinedTestDispatcher(testScheduler),
        elapsedNanos = { testScheduler.currentTime * 1_000_000L },
    )

    @Test
    fun eachSimCarriesTheSlotOfItsSubscription() = runTest {
        val source = FakeTelephonySource(subscriptions = twoSims)

        collector(source).events().test {
            testScheduler.runCurrent()
            source.send(3, serviceState(operatorNumeric = "00101"))
            val first = awaitItem()
            source.send(5, serviceState(operatorNumeric = "00102"))
            val second = awaitItem()

            assertEquals(0, first.sim)
            assertEquals("01", first.registration_state!!.plmn_mnc)
            assertEquals(1, second.sim)
            assertEquals("02", second.registration_state!!.plmn_mnc)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun eventsOfOneSimKeepTheCallbackOrder() = runTest {
        val source = FakeTelephonySource(subscriptions = twoSims)

        collector(source).events().test {
            testScheduler.runCurrent()
            source.send(5, TelephonyUpdate.Cells(listOf(lteCell())))
            source.send(5, serviceState())
            source.send(5, TelephonyUpdate.Display(FrameworkNetworkType.LTE, FrameworkOverrideType.NR_NSA))

            assertNotNull(awaitItem().cell_observed)
            assertNotNull(awaitItem().registration_state)
            assertNotNull(awaitItem().net_type_changed)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun cancellationUnregistersEveryCallback() = runTest {
        val source = FakeTelephonySource(subscriptions = twoSims)
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()
            assertEquals(1, source.open(3))
            assertEquals(1, source.open(5))
            cancelAndIgnoreRemainingEvents()
        }
        testScheduler.runCurrent()

        assertEquals(0, source.open(3))
        assertEquals(0, source.open(5))
        assertEquals(TelephonyCollector.State.STOPPED, collector.status.value.state)
    }

    @Test
    fun removedSubscriptionIsUnregistered() = runTest {
        val source = FakeTelephonySource(subscriptions = twoSims)

        collector(source).events().test {
            testScheduler.runCurrent()
            source.subscriptions = SubscriptionsRead.Active(listOf(ActiveSubscription(3, 0)))
            source.subscriptionTriggers.tryEmit(Unit)
            testScheduler.runCurrent()

            assertEquals(1, source.open(3))
            assertEquals(0, source.open(5))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun subscriptionMovedToAnotherSlotIsRegisteredAgainWithTheNewSlot() = runTest {
        val source = FakeTelephonySource(subscriptions = SubscriptionsRead.Active(listOf(ActiveSubscription(3, 0))))

        collector(source).events().test {
            testScheduler.runCurrent()
            source.subscriptions = SubscriptionsRead.Active(listOf(ActiveSubscription(3, 1)))
            source.subscriptionTriggers.tryEmit(Unit)
            testScheduler.runCurrent()
            source.send(3, serviceState())

            assertEquals(1, awaitItem().sim)
            assertEquals(2, source.registrationCount[3])
            assertEquals(1, source.open(3))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun slotMoveRemovesTheOldCallbacksBeforeTheNewOnesRegister() = runTest {
        val source = FakeTelephonySource(subscriptions = SubscriptionsRead.Active(listOf(ActiveSubscription(3, 0))))

        collector(source).events().test {
            testScheduler.runCurrent()
            source.send(3, serviceState())
            assertEquals(0, awaitItem().sim)
            source.subscriptions = SubscriptionsRead.Active(listOf(ActiveSubscription(3, 1)))
            source.subscriptionTriggers.tryEmit(Unit)
            testScheduler.runCurrent()
            source.send(3, serviceState(roaming = true))

            assertEquals(1, awaitItem().sim)
            assertEquals(1, source.maxOpen[3], "The old and the new registration were never open together")
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun endedSubscriptionListenerKeepsTheSimsWatchedAndIsDegraded() = runTest {
        val source = FakeTelephonySource(subscriptions = twoSims)
        source.subscriptionChangesFlow = emptyFlow()
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()

            assertEquals(TelephonyCollector.State.DEGRADED, collector.status.value.state)
            assertEquals(1, source.open(3))
            assertEquals(1, source.open(5))
            source.send(5, serviceState())
            assertEquals(1, awaitItem().sim)
            cancelAndIgnoreRemainingEvents()
        }
        testScheduler.runCurrent()

        assertEquals(0, source.open(3))
        assertEquals(TelephonyCollector.State.STOPPED, collector.status.value.state)
    }

    @Test
    fun invalidAndDuplicateSubscriptionsAreIgnored() = runTest {
        val source = FakeTelephonySource(
            subscriptions = SubscriptionsRead.Active(
                listOf(
                    ActiveSubscription(-1, 0),
                    ActiveSubscription(7, -1),
                    ActiveSubscription(8, TelephonyCollector.MAX_SLOTS),
                    ActiveSubscription(9, 1),
                    ActiveSubscription(4, 1),
                    ActiveSubscription(4, 1),
                ),
            ),
        )

        collector(source).events().test {
            testScheduler.runCurrent()

            assertEquals(mapOf(4 to 1), source.registrationCount.toMap())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun missingPhoneStatePermissionIsUnavailableWithoutCrash() = runTest {
        val source = FakeTelephonySource(subscriptions = SubscriptionsRead.PermissionDenied)
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()

            assertEquals(TelephonyCollector.State.UNAVAILABLE, collector.status.value.state)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun permissionLostLaterStopsEverySimAndIsUnavailable() = runTest {
        val source = FakeTelephonySource(subscriptions = twoSims)
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()
            source.subscriptions = SubscriptionsRead.PermissionDenied
            source.subscriptionTriggers.tryEmit(Unit)
            testScheduler.runCurrent()

            assertEquals(0, source.open(3))
            assertEquals(0, source.open(5))
            assertEquals(TelephonyCollector.State.UNAVAILABLE, collector.status.value.state)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun permissionGrantedAgainRestartsTheSims() = runTest {
        val source = FakeTelephonySource(subscriptions = SubscriptionsRead.PermissionDenied)
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()
            source.subscriptions = twoSims
            source.subscriptionTriggers.tryEmit(Unit)
            testScheduler.runCurrent()

            assertEquals(1, source.open(3))
            assertEquals(TelephonyCollector.State.RUNNING, collector.status.value.state)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun subscriptionReadErrorIsUnavailableWithoutCrash() = runTest {
        val source = FakeTelephonySource(subscriptions = twoSims)
        source.subscriptionReadError = IllegalStateException("telephony restarting")
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()

            assertEquals(TelephonyCollector.State.UNAVAILABLE, collector.status.value.state)
            assertEquals(0, source.open(3))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun noTelephonyIsUnavailableAndRegistersNothing() = runTest {
        val source = FakeTelephonySource(
            access = fullAccess(telephony = false),
            subscriptions = twoSims,
        )
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()

            assertEquals(TelephonyCollector.State.UNAVAILABLE, collector.status.value.state)
            assertTrue(source.registrationCount.isEmpty())
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun noActiveSimIsRunning() = runTest {
        val source = FakeTelephonySource(subscriptions = SubscriptionsRead.Active(emptyList()))
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()

            assertEquals(TelephonyCollector.State.RUNNING, collector.status.value.state)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun failedNeededListenerIsDegradedAndNamed() = runTest {
        val source = FakeTelephonySource(subscriptions = twoSims)
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()
            source.send(3, TelephonyUpdate.Listeners(setOf(TelephonyListener.CELL_INFO)))
            source.send(5, TelephonyUpdate.Listeners(emptySet()))
            testScheduler.runCurrent()

            val status = collector.status.value
            assertEquals(TelephonyCollector.State.DEGRADED, status.state)
            assertEquals(mapOf(0 to setOf(TelephonyListener.CELL_INFO)), status.failedListeners)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun missingPhysicalChannelListenerAloneKeepsRunning() = runTest {
        val source = FakeTelephonySource(subscriptions = twoSims)
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()
            source.send(3, TelephonyUpdate.Listeners(setOf(TelephonyListener.PHYSICAL_CHANNELS)))
            testScheduler.runCurrent()

            assertEquals(TelephonyCollector.State.RUNNING, collector.status.value.state)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun everySimWithoutItsNeededListenersIsUnavailable() = runTest {
        val source = FakeTelephonySource(subscriptions = twoSims)
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()
            source.send(3, TelephonyUpdate.Listeners(TelephonyListener.entries.toSet()))
            source.send(5, TelephonyUpdate.Listeners(TelephonyListener.entries.toSet()))
            testScheduler.runCurrent()

            assertEquals(TelephonyCollector.State.UNAVAILABLE, collector.status.value.state)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun frameworkErrorOnOneSimKeepsTheOtherSim() = runTest {
        val source = FakeTelephonySource(subscriptions = twoSims)
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()
            source.fail(3, IllegalStateException("binder died"))
            testScheduler.runCurrent()
            source.send(5, serviceState())

            assertEquals(1, awaitItem().sim)
            assertEquals(TelephonyCollector.State.DEGRADED, collector.status.value.state)
            assertEquals(TelephonyListener.entries.toSet(), collector.status.value.failedListeners[0])
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun secondCollectionWhileActiveFails() = runTest {
        val source = FakeTelephonySource(subscriptions = twoSims)
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()

            assertFailsWith<IllegalStateException> { collector.events().first() }
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun allowedNetworkTypesAreReadBeforeEachServiceStateAndDisplayCallback() = runTest {
        val source = FakeTelephonySource(subscriptions = SubscriptionsRead.Active(listOf(ActiveSubscription(3, 0))))
        val masks = ArrayDeque(listOf(mapOf(0 to 0xFFL), mapOf(0 to 0x0FL)))
        source.allowedNetworkTypes = { masks.removeFirstOrNull() }

        collector(source).events().test {
            testScheduler.runCurrent()
            source.send(3, serviceState())
            awaitItem()
            source.send(3, serviceState(dataNetworkType = FrameworkNetworkType.HSPA))

            val change = awaitItem().net_type_changed!!
            assertEquals(NetTypeChanged.Reason.REASON_USER_POLICY, change.reason)
            assertEquals(2, source.allowedTypesReads)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun allowedNetworkTypesReadErrorLeavesTheReasonUnknown() = runTest {
        val source = FakeTelephonySource(subscriptions = SubscriptionsRead.Active(listOf(ActiveSubscription(3, 0))))
        source.allowedNetworkTypes = { throw SecurityException("privileged permission missing") }

        collector(source).events().test {
            testScheduler.runCurrent()
            source.send(3, serviceState())
            awaitItem()
            source.send(3, serviceState(dataNetworkType = FrameworkNetworkType.HSPA))

            assertEquals(NetTypeChanged.Reason.REASON_UNSPECIFIED, awaitItem().net_type_changed!!.reason)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun probeReportsEveryCapabilityWithAllPermissions() = runTest {
        val probe = collector(FakeTelephonySource()).probe()

        assertEquals(TelephonyCollector.CAPABILITIES, probe.keys)
        for (id in listOf(
            TelephonyCollector.SERVING_CELL,
            TelephonyCollector.SIGNAL,
            TelephonyCollector.NET_TYPE,
            TelephonyCollector.REGISTRATION,
        )) {
            assertEquals(AvailabilityStatus.AVAILABLE, probe.getValue(id).status, id.value)
        }
        // Not seen yet, so not claimed. An empty neighbour list proves nothing before a neighbour was seen.
        assertEquals(AvailabilityStatus.UNVERIFIED, probe.getValue(TelephonyCollector.NEIGHBOUR_CELLS).status)
        assertEquals(AvailabilityStatus.UNVERIFIED, probe.getValue(TelephonyCollector.TIMING_ADVANCE).status)
        assertEquals(AvailabilityStatus.UNVERIFIED, probe.getValue(TelephonyCollector.BANDWIDTH).status)
        // The framework names the satellite cell, but no satellite ID and no timing advance.
        assertEquals(AvailabilityStatus.DEGRADED, probe.getValue(TelephonyCollector.NTN_CELL).status)
    }

    @Test
    fun probeWithoutTheSatelliteFlagHasNoSatelliteCell() = runTest {
        val probe = collector(FakeTelephonySource(access = fullAccess(nonTerrestrialFlag = false))).probe()

        assertEquals(AvailabilityStatus.UNAVAILABLE, probe.getValue(TelephonyCollector.NTN_CELL).status)
    }

    @Test
    fun probeWithoutPhoneStateNeedsThePermissionForTheSatelliteCell() = runTest {
        val probe = collector(FakeTelephonySource(access = fullAccess(phoneState = false))).probe()

        assertEquals(AvailabilityStatus.NEEDS_PERMISSION, probe.getValue(TelephonyCollector.NTN_CELL).status)
    }

    @Test
    fun probeWithoutFineLocationNeedsThePermissionForCells() = runTest {
        val source = FakeTelephonySource(
            access = fullAccess(fineLocation = false),
        )

        val probe = collector(source).probe()

        assertEquals(AvailabilityStatus.NEEDS_PERMISSION, probe.getValue(TelephonyCollector.SERVING_CELL).status)
        assertEquals(AvailabilityStatus.NEEDS_PERMISSION, probe.getValue(TelephonyCollector.TIMING_ADVANCE).status)
        assertEquals(AvailabilityStatus.AVAILABLE, probe.getValue(TelephonyCollector.NET_TYPE).status)
    }

    @Test
    fun probeWithoutPhoneStateNeedsThePermissionForEverything() = runTest {
        val source = FakeTelephonySource(
            access = fullAccess(phoneState = false),
        )

        val probe = collector(source).probe()

        assertTrue(probe.values.all { it.status == AvailabilityStatus.NEEDS_PERMISSION })
    }

    @Test
    fun probeWithoutTelephonyIsUnavailable() = runTest {
        val source = FakeTelephonySource(access = fullAccess(telephony = false))

        assertTrue(collector(source).probe().values.all { it.status == AvailabilityStatus.UNAVAILABLE })
    }

    @Test
    fun timingAdvanceAndBandwidthAreAvailableOnceSeen() = runTest {
        val source = FakeTelephonySource(subscriptions = SubscriptionsRead.Active(listOf(ActiveSubscription(3, 0))))
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()
            source.send(3, TelephonyUpdate.Cells(listOf(lteCell(bandwidthKhz = 20_000))))
            awaitItem()
            cancelAndIgnoreRemainingEvents()
        }

        val probe = collector.probe()
        assertEquals(AvailabilityStatus.AVAILABLE, probe.getValue(TelephonyCollector.TIMING_ADVANCE).status)
        assertEquals(AvailabilityStatus.AVAILABLE, probe.getValue(TelephonyCollector.BANDWIDTH).status)
    }

    private suspend fun ReceiveTurbine<NormalizedEvent>.awaitServingCell(): NormalizedEvent {
        while (true) {
            val event = awaitItem()
            if (event.cell_observed?.serving == true) return event
        }
    }

    private fun lteNeighbour(pci: Int = 202): RawCell.Lte =
        lteCell(registered = false, connection = ConnectionStatus.NONE, pci = pci)

    private fun nrNeighbour(pci: Int = 303): RawCell.Nr =
        nrCell(registered = false, connection = ConnectionStatus.NONE, pci = pci)

    @Test
    fun anNrCellWithoutNeighboursNeverConfirmsTheNeighbourClaim() = runTest {
        val source = FakeTelephonySource(subscriptions = SubscriptionsRead.Active(listOf(ActiveSubscription(3, 0))))
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()
            source.send(3, TelephonyUpdate.Cells(listOf(nrCell())))
            awaitServingCell()

            // The framework gave no neighbour list on NR. That proves nothing, so the claim stays unverified.
            val probe = collector.probe()
            assertEquals(AvailabilityStatus.UNVERIFIED, probe.getValue(TelephonyCollector.NEIGHBOUR_CELLS).status)
            assertEquals(AvailabilityStatus.AVAILABLE, probe.getValue(TelephonyCollector.SERVING_CELL).status)
            assertTrue(collector.neighbourFamiliesSeen().isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theNeighbourClaimFollowsTheNetworkTypeOfTheServingCell() = runTest {
        val source = FakeTelephonySource(subscriptions = SubscriptionsRead.Active(listOf(ActiveSubscription(3, 0))))
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()
            // LTE with a neighbour: confirmed on LTE.
            source.send(3, TelephonyUpdate.Cells(listOf(lteCell(), lteNeighbour())))
            awaitServingCell()
            assertEquals(AvailabilityStatus.AVAILABLE, collector.probe().getValue(TelephonyCollector.NEIGHBOUR_CELLS).status)

            // The phone moves to NR, which never gave a neighbour: not confirmed again.
            source.send(3, TelephonyUpdate.Cells(listOf(nrCell())))
            awaitServingCell()
            assertEquals(AvailabilityStatus.UNVERIFIED, collector.probe().getValue(TelephonyCollector.NEIGHBOUR_CELLS).status)

            // Back on LTE: the earlier proof holds.
            source.send(3, TelephonyUpdate.Cells(listOf(lteCell(ci = 512, pci = 150))))
            awaitServingCell()
            assertEquals(AvailabilityStatus.AVAILABLE, collector.probe().getValue(TelephonyCollector.NEIGHBOUR_CELLS).status)

            // A neighbour on NR confirms NR too.
            source.send(3, TelephonyUpdate.Cells(listOf(nrCell(pci = 700), nrNeighbour())))
            awaitServingCell()
            assertEquals(AvailabilityStatus.AVAILABLE, collector.probe().getValue(TelephonyCollector.NEIGHBOUR_CELLS).status)
            assertEquals(
                setOf(NetType.NET_TYPE_LTE, NetType.NET_TYPE_NR_SA),
                collector.neighbourFamiliesSeen(),
            )
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aSimThatStopsNoLongerConfirmsTheNeighbourClaim() = runTest {
        val source = FakeTelephonySource(subscriptions = SubscriptionsRead.Active(listOf(ActiveSubscription(3, 0))))
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()
            source.send(3, TelephonyUpdate.Cells(listOf(lteCell(), lteNeighbour())))
            awaitServingCell()
            assertEquals(AvailabilityStatus.AVAILABLE, collector.probe().getValue(TelephonyCollector.NEIGHBOUR_CELLS).status)

            source.subscriptions = SubscriptionsRead.Active(emptyList())
            source.subscriptionTriggers.tryEmit(Unit)
            testScheduler.runCurrent()

            assertEquals(AvailabilityStatus.UNVERIFIED, collector.probe().getValue(TelephonyCollector.NEIGHBOUR_CELLS).status)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun neighbourFamilyJoinsNrNonStandaloneAndStandaloneAndSkipsTypesWithoutNeighbourLists() {
        assertEquals(NetType.NET_TYPE_NR_SA, TelephonyCollector.neighbourFamily(NetType.NET_TYPE_NR_NSA))
        assertEquals(NetType.NET_TYPE_NR_SA, TelephonyCollector.neighbourFamily(NetType.NET_TYPE_NR_SA))
        assertEquals(NetType.NET_TYPE_LTE, TelephonyCollector.neighbourFamily(NetType.NET_TYPE_LTE))
        assertEquals(NetType.NET_TYPE_GSM, TelephonyCollector.neighbourFamily(NetType.NET_TYPE_GSM))
        assertNull(TelephonyCollector.neighbourFamily(NetType.NET_TYPE_IWLAN))
        assertNull(TelephonyCollector.neighbourFamily(NetType.NET_TYPE_NONE))
        assertNull(TelephonyCollector.neighbourFamily(NetType.NET_TYPE_UNSPECIFIED))
    }

    @Test
    fun droppedCountComesFromTheSource() = runTest {
        val source = FakeTelephonySource()
        source.droppedCount = 4

        assertEquals(4L, collector(source).dropped)
    }

    // Cell requests

    private val oneSim = SubscriptionsRead.Active(listOf(ActiveSubscription(subscriptionId = 3, slot = 0)))

    @Test
    fun cellRequestGivesTheServingCellWithoutAnyCellCallback() = runTest {
        val source = FakeTelephonySource(subscriptions = oneSim)
        source.cellAnswer = { listOf(nrCell(connection = ConnectionStatus.NONE)) }

        collector(source).events().test {
            testScheduler.runCurrent()

            val event = awaitItem()
            assertEquals(0, event.sim)
            assertTrue(event.cell_observed!!.serving)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun cellsAreRequestedAtOnceAndNeverByTime() = runTest {
        val source = FakeTelephonySource(subscriptions = oneSim)

        collector(source).events().test {
            testScheduler.runCurrent()
            assertEquals(1, source.cellRequests[3])

            testScheduler.advanceTimeBy(24L * 60 * 60 * 1_000)
            testScheduler.runCurrent()

            assertEquals(1, source.cellRequests[3], "No timer asks for cells")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun screenOnAndSignalChangesDoNotRequestCells() = runTest {
        val source = FakeTelephonySource(subscriptions = oneSim)

        collector(source).events().test {
            testScheduler.runCurrent()
            assertEquals(1, source.cellRequests[3])

            source.send(3, TelephonyUpdate.Signals(listOf(RawSignal.Lte(-110, -15, 2, -80, 7))))
            testScheduler.advanceTimeBy(TelephonyCollector.CELL_REQUEST_SETTLE_MS)
            testScheduler.runCurrent()

            assertEquals(1, source.cellRequests[3], "A signal change asks for no cells")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aNewRegisteredCellOnTheSameNetworkTypeRequestsTheCellsAndTheSameCellDoesNot() = runTest {
        val source = FakeTelephonySource(subscriptions = oneSim)

        collector(source).events().test {
            testScheduler.runCurrent()
            source.send(3, serviceState(registeredCell = lteCell(ci = 256)))
            testScheduler.advanceTimeBy(TelephonyCollector.CELL_REQUEST_SETTLE_MS)
            testScheduler.runCurrent()
            val first = source.cellRequests[3] ?: 0

            // The same registered cell again: the service state names the same cell, no request.
            source.send(3, serviceState(registeredCell = lteCell(ci = 256)))
            testScheduler.advanceTimeBy(TelephonyCollector.CELL_REQUEST_SETTLE_MS)
            testScheduler.runCurrent()
            assertEquals(first, source.cellRequests[3], "The same cell asks for no cells")

            // Another cell on the same network type: the serving cell moved, so ask.
            source.send(3, serviceState(registeredCell = lteCell(ci = 257)))
            testScheduler.advanceTimeBy(TelephonyCollector.CELL_REQUEST_SETTLE_MS)
            testScheduler.runCurrent()
            assertEquals(first + 1, source.cellRequests[3])
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun registrationChangeRequestsTheCellsSoon() = runTest {
        val source = FakeTelephonySource(subscriptions = oneSim)

        collector(source).events().test {
            testScheduler.runCurrent()
            source.send(3, serviceState())
            assertNotNull(awaitItem().registration_state)

            testScheduler.advanceTimeBy(TelephonyCollector.CELL_REQUEST_SETTLE_MS)
            testScheduler.runCurrent()

            assertEquals(2, source.cellRequests[3])
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun cellRequestWithoutCellsPublishesNothing() = runTest {
        val source = FakeTelephonySource(subscriptions = oneSim)
        source.cellAnswer = { emptyList() }

        collector(source).events().test {
            testScheduler.runCurrent()

            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun failedCellRequestKeepsTheSimRunning() = runTest {
        val source = FakeTelephonySource(subscriptions = oneSim)
        source.cellAnswer = { throw IllegalStateException("telephony restarting") }
        val collector = collector(source)

        collector.events().test {
            testScheduler.runCurrent()
            source.send(3, serviceState())

            assertNotNull(awaitItem().registration_state)
            assertEquals(TelephonyCollector.State.RUNNING, collector.status.value.state)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun grantedBackgroundLocationRegistersTheCallbacksAgain() = runTest {
        val source = FakeTelephonySource(access = fullAccess(backgroundLocation = false), subscriptions = oneSim)

        collector(source).events().test {
            testScheduler.runCurrent()
            assertEquals(1, source.registrationCount[3])

            source.access = fullAccess()
            source.accessChangeEvents.emit(Unit)
            testScheduler.runCurrent()
            // The settle wait after a cell request ends, then the access is compared again.
            testScheduler.advanceTimeBy(TelephonyCollector.CELL_REQUEST_SETTLE_MS)
            testScheduler.runCurrent()

            assertEquals(2, source.registrationCount[3])
            assertEquals(1, source.open(3))
            assertEquals(1, source.maxOpen[3], "The old and the new registration were never open together")
            source.send(3, serviceState())
            assertEquals(0, awaitItem().sim)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
