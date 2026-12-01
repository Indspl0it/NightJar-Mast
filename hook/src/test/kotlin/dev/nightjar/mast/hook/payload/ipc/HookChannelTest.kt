package dev.nightjar.mast.hook.payload.ipc

import dev.nightjar.mast.hook.core.HookReport
import dev.nightjar.mast.hook.ipc.IHookSink
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import okio.ByteString.Companion.toByteString
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HookChannelTest {
    private val scheduler = ManualScheduler()
    private val binder = FakeSinkBinder()
    private val calls = ImmediateCalls()
    private val reporter = RecordingReporter()
    private var trusted = true
    private var disconnects = 0

    private fun channel(
        capacity: Int = HookIpc.EVENT_BUFFER_CAPACITY,
        maxBufferBytes: Long = HookIpc.MAX_BUFFER_BYTES,
        localBinder: SinkBinder = binder,
        localScheduler: ChannelScheduler = scheduler,
        isPeerTrusted: () -> Boolean = { trusted },
    ) = HookChannel(
        processName = PROCESS,
        binder = localBinder,
        isPeerTrusted = isPeerTrusted,
        scheduler = localScheduler,
        calls = calls,
        reporter = reporter,
        onDisconnected = {
            disconnects++
        },
        capacity = capacity,
        maxBufferBytes = maxBufferBytes,
    )

    /** An event whose encoded form is about [size] bytes. The padding is not decodable. */
    private fun paddedEvent(size: Int): NormalizedEvent =
        hookEvent().copy(unknownFields = ByteArray(size).toByteString())

    /** A channel with one attached plug-in, registered with [endpoint]. */
    private fun connected(
        endpoint: FakeSinkEndpoint = FakeSinkEndpoint(),
        capacity: Int = HookIpc.EVENT_BUFFER_CAPACITY,
    ): HookChannel {
        val channel = channel(capacity)
        assertTrue(channel.attach(PLUGIN))
        scheduler.runPending()
        binder.connect(endpoint)
        scheduler.runPending()
        assertEquals(HookChannel.State.CONNECTED, channel.state)
        return channel
    }

    // The first plug-in starts the bind, and register() carries the process name and the manifest.

    @Test
    fun theFirstPluginBindsAndRegistersWithProcessNameAndManifest() {
        val channel = channel()
        assertTrue(channel.attach(PLUGIN))
        assertEquals(0, binder.binds, "binding runs on the channel thread, not on the caller")
        scheduler.runPending()
        assertEquals(1, binder.binds)
        assertEquals(HookChannel.State.BINDING, channel.state)

        val endpoint = FakeSinkEndpoint()
        binder.connect(endpoint)
        scheduler.runPending()

        assertEquals(listOf(PROCESS to listOf(PLUGIN)), endpoint.registrations)
        assertEquals(HookChannel.State.CONNECTED, channel.state)
        assertNotNull(endpoint.deathCallback, "the channel links to the app's death before it registers")
    }

    @Test
    fun aSecondPluginDoesNotBindAgainButSendsTheCompleteManifest() {
        val endpoint = FakeSinkEndpoint()
        val channel = connected(endpoint)

        assertTrue(channel.attach("hook_watch"))
        assertTrue(channel.attach(PLUGIN), "attaching the same id again is harmless")
        scheduler.runPending()

        assertEquals(1, binder.binds)
        assertEquals(1, endpoint.registrations.size)
        assertEquals(listOf(listOf(PLUGIN, "hook_watch")), endpoint.manifests)
    }

    @Test
    fun invalidHookIdsAreRefusedAndStartNothing() {
        val channel = channel()
        listOf("", "Bad-Id", "9starts_with_digit", "a".repeat(65), "has space").forEach {
            assertFalse(channel.attach(it), it)
        }
        scheduler.runPending()
        assertEquals(0, binder.binds)
        assertEquals(HookChannel.State.IDLE, channel.state)
    }

    @Test
    fun theManifestIsBounded() {
        val channel = channel()
        repeat(HookIpc.MAX_HOOK_IDS) { assertTrue(channel.attach("hook_$it")) }
        assertFalse(channel.attach("one_too_many"))
        assertTrue(channel.attach("hook_0"), "an id already in the manifest still passes")
    }

    @Test
    fun anAppNotSignedLikeTheModuleGetsNoRegistrationAndNoEvents() {
        trusted = false
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()
        val endpoint = FakeSinkEndpoint()
        binder.connect(endpoint)
        scheduler.runPending()

        assertTrue(endpoint.registrations.isEmpty())
        assertNull(endpoint.deathCallback)
        assertTrue(binder.unbinds >= 1)
        assertEquals(HookChannel.State.WAITING, channel.state)

        assertEquals(SendResult.QUEUED, channel.send(hookEvent()))
        scheduler.runPending()
        assertTrue(endpoint.events.isEmpty())
        assertEquals(1, channel.pendingCount)
    }

    @Test
    fun aTrustCheckThatThrowsCountsAsUntrusted() {
        val channel = channel(isPeerTrusted = { error("broken") })
        channel.attach(PLUGIN)
        scheduler.runPending()
        val endpoint = FakeSinkEndpoint()
        binder.connect(endpoint)
        scheduler.runPending()
        assertTrue(endpoint.registrations.isEmpty())
        assertEquals(HookChannel.State.WAITING, channel.state)
    }

    @Test
    fun aRefusedRegistrationWaitsForTheNextEventAndSchedulesNothing() {
        val endpoint = FakeSinkEndpoint(registerAnswer = IHookSink.REGISTER_REJECTED)
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()
        binder.connect(endpoint)
        scheduler.runPending()

        assertEquals(HookChannel.State.WAITING, channel.state)
        assertEquals(1, endpoint.unlinkCount)

        // No clock moves it. An event does.
        scheduler.advance(DAY_MS)
        assertEquals(1, binder.binds)
        binder.announce()
        scheduler.runPending()
        assertEquals(2, binder.binds)
    }

    @Test
    fun anUnknownProtocolVersionOrAFailedRegisterWaitsForTheNextEvent() {
        listOf(HookIpc.PROTOCOL_VERSION + 1, null, 0).forEach { answer ->
            val localScheduler = ManualScheduler()
            val localBinder = FakeSinkBinder()
            val channel = channel(localBinder = localBinder, localScheduler = localScheduler)
            channel.attach(PLUGIN)
            localScheduler.runPending()
            localBinder.connect(FakeSinkEndpoint(registerAnswer = answer))
            localScheduler.runPending()
            assertEquals(HookChannel.State.WAITING, channel.state, "answer $answer")
        }
    }

    @Test
    fun aTimedOutRegisterBindsAgainOnlyWhenAnEventComesAndNeverSchedulesAnything() {
        calls.timeout = true
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()
        repeat(12) {
            binder.connect(FakeSinkEndpoint())
            scheduler.runPending()
            assertEquals(HookChannel.State.WAITING, channel.state)
            // Time alone changes nothing: a day passes and no bind starts.
            val binds = binder.binds
            scheduler.advance(DAY_MS)
            assertEquals(binds, binder.binds)
            binder.announce()
            scheduler.runPending()
            assertEquals(binds + 1, binder.binds)
        }
    }

    @Test
    fun aBindThatCannotStartWaitsForAnEventNotForAClock() {
        binder.bindResult = false
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()
        assertEquals(HookChannel.State.WAITING, channel.state)

        scheduler.advance(DAY_MS)
        assertEquals(1, binder.binds)

        binder.bindResult = true
        binder.announce()
        scheduler.runPending()
        assertEquals(2, binder.binds)
        assertEquals(HookChannel.State.BINDING, channel.state)
    }

    @Test
    fun theUnlockEventLinksAProcessThatStartedLocked() {
        // The locked user: the binder refuses to bind and has told the channel to wait.
        binder.bindResult = false
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()
        assertEquals(HookChannel.State.WAITING, channel.state)

        // Ten minutes pass with no event: no try.
        scheduler.advance(10 * 60_000)
        assertEquals(1, binder.binds)

        // The user unlocks: one bind, one registration.
        binder.bindResult = true
        binder.announce()
        scheduler.runPending()
        val endpoint = FakeSinkEndpoint()
        binder.connect(endpoint)
        scheduler.runPending()
        assertEquals(2, binder.binds)
        assertEquals(HookChannel.State.CONNECTED, channel.state)
        assertEquals(1, endpoint.registrations.size)
    }

    @Test
    fun theAnnounceOfTheAppAfterBinderDeathLinksTheChannelAgain() {
        val first = FakeSinkEndpoint()
        val channel = connected(first)
        first.die()
        scheduler.runPending()
        // The bind stays: the system connects again by itself when the app is back.
        assertEquals(HookChannel.State.BINDING, channel.state)
        assertEquals(1, binder.binds, "binder death does not bind again by itself")

        binder.announce()
        scheduler.runPending()
        val second = FakeSinkEndpoint()
        binder.connect(second)
        scheduler.runPending()

        assertEquals(2, binder.binds)
        assertEquals(HookChannel.State.CONNECTED, channel.state)
        assertEquals(1, second.registrations.size)
    }

    @Test
    fun aBindThatNeverConnectsStaysOpenUntilTheAppAnnouncesThenOneNewBindStarts() {
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()
        scheduler.advance(DAY_MS)
        assertEquals(HookChannel.State.BINDING, channel.state, "no timeout ends it")
        assertEquals(1, binder.binds)

        binder.announce()
        scheduler.runPending()
        assertEquals(1, binder.unbinds, "the bind of the old app ends")
        assertEquals(2, binder.binds)
        assertEquals(HookChannel.State.BINDING, channel.state)
    }

    @Test
    fun aLateCallbackFromAnEndedBindIsIgnored() {
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()
        val oldCallback = binder.connectCallback()
        binder.announce()
        scheduler.runPending()
        assertEquals(2, binder.binds)

        val late = FakeSinkEndpoint()
        oldCallback(late)
        scheduler.runPending()
        assertTrue(late.registrations.isEmpty())
        assertEquals(HookChannel.State.BINDING, channel.state)
    }

    @Test
    fun anEventWhileConnectedChangesNothing() {
        val endpoint = FakeSinkEndpoint()
        val channel = connected(endpoint)

        binder.announce()
        scheduler.runPending()

        assertEquals(1, binder.binds)
        assertEquals(0, binder.unbinds)
        assertEquals(HookChannel.State.CONNECTED, channel.state)
    }

    @Test
    fun anEventBeforeTheFirstPluginBindsNothing() {
        val channel = channel()
        binder.announce()
        scheduler.runPending()

        assertEquals(0, binder.binds)
        assertEquals(HookChannel.State.IDLE, channel.state)
    }

    @Test
    fun aProcessWithoutAContextTriesAgainOncePerPluginActivityAndNeverOnAClock() {
        binder.bindResult = false
        binder.waitsForContext = true
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()
        assertEquals(1, binder.binds)
        scheduler.advance(DAY_MS)
        assertEquals(1, binder.binds)

        // Many sends before the channel thread runs make one try.
        repeat(5) { channel.send(hookEvent(seq = it + 1L)) }
        scheduler.runPending()
        assertEquals(2, binder.binds)

        // With a context the binder stops asking for activity: a send binds nothing.
        binder.waitsForContext = false
        channel.send(hookEvent(seq = 9))
        scheduler.runPending()
        assertEquals(2, binder.binds)
    }

    @Test
    fun aDeadBinderAtLinkTimeIsALostConnection() {
        val endpoint = FakeSinkEndpoint().apply { linkResult = false }
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()
        binder.connect(endpoint)
        scheduler.runPending()
        assertTrue(endpoint.registrations.isEmpty())
        assertEquals(HookChannel.State.WAITING, channel.state)
    }

    // Events wait while the app is away: at most 512, oldest dropped and counted, flushed in order.

    @Test
    fun upTo512EventsWaitWhileDisconnectedAndTheOldestAreDropped() {
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()

        val results = (1L..600L).map { channel.send(hookEvent(seq = it)) }

        assertEquals(List(512) { SendResult.QUEUED }, results.take(512))
        assertEquals(List(88) { SendResult.QUEUED_DROPPED_OLDEST }, results.drop(512))
        assertEquals(512, channel.pendingCount)
        assertEquals(88L, channel.droppedTotal)
    }

    @Test
    fun bufferedEventsAreFlushedInOrderOnConnectAfterTheDropTotal() {
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()
        (1L..600L).forEach { channel.send(hookEvent(seq = it)) }

        val endpoint = FakeSinkEndpoint()
        binder.connect(endpoint)
        scheduler.runPending()

        assertEquals(listOf(88L), endpoint.dropReports)
        assertEquals((89L..600L).toList(), endpoint.eventSeqs())
        assertEquals((89L..600L).toList(), endpoint.channelSeqs())
        assertEquals(0, channel.pendingCount)
    }

    @Test
    fun dropsReachTheHookReportsWhenTheTotalIsAPowerOfTwo() {
        val channel = channel(capacity = 2)
        repeat(10) { channel.send(hookEvent(seq = it.toLong())) }
        val totals = reporter.reports.filterIsInstance<HookReport.BackgroundDropped>().map { it.dropped }
        assertEquals(listOf(1L, 2L, 4L, 8L), totals)
        assertTrue(reporter.reports.all { it.hookId == HookIpc.CHANNEL_REPORT_ID })
    }

    @Test
    fun aFailedSendKeepsTheEventAndTheOrderForTheNextConnection() {
        val first = FakeSinkEndpoint().apply { successfulEventsBeforeFailure = 2 }
        val channel = connected(first)
        (1L..5L).forEach { channel.send(hookEvent(seq = it)) }
        scheduler.runPending()

        assertEquals(listOf(1L, 2L), first.eventSeqs())
        assertEquals(HookChannel.State.WAITING, channel.state)
        assertEquals(3, channel.pendingCount)

        binder.announce()
        scheduler.runPending()
        val second = FakeSinkEndpoint()
        binder.connect(second)
        scheduler.runPending()
        assertEquals(listOf(3L, 4L, 5L), second.eventSeqs())
        assertEquals(listOf(3L, 4L, 5L), second.channelSeqs())
    }

    @Test
    fun appDeathReconnectsRegistersAgainAndFlushesInOrder() {
        val first = FakeSinkEndpoint()
        val channel = connected(first)
        first.die()
        scheduler.runPending()
        // The bind is kept. Unbinding would throw away the reconnect of the system.
        assertEquals(HookChannel.State.BINDING, channel.state)
        assertEquals(0, binder.unbinds)

        (1L..3L).forEach { channel.send(hookEvent(seq = it)) }
        scheduler.runPending()
        assertTrue(first.events.isEmpty())

        // The system connects the same bind again (onServiceConnected). No announce and no new bind.
        assertEquals(1, binder.binds)
        val second = FakeSinkEndpoint()
        binder.connect(second)
        scheduler.runPending()
        assertEquals(listOf(PROCESS to listOf(PLUGIN)), second.registrations)
        assertEquals(listOf(1L, 2L, 3L), second.eventSeqs())
    }

    @Test
    fun aServiceDisconnectIsALostConnection() {
        val channel = connected()
        binder.disconnect()
        scheduler.runPending()
        assertEquals(HookChannel.State.WAITING, channel.state)
    }

    @Test
    fun aFailedDropReportOrManifestCallIsALostConnection() {
        val dropFails = FakeSinkEndpoint().apply { dropResult = false }
        val channel = channel(capacity = 1)
        channel.attach(PLUGIN)
        scheduler.runPending()
        channel.send(hookEvent(seq = 1))
        channel.send(hookEvent(seq = 2))
        binder.connect(dropFails)
        scheduler.runPending()
        assertEquals(HookChannel.State.WAITING, channel.state)
        assertEquals(1, channel.pendingCount, "the event stays for the next connection")

        val manifestFails = FakeSinkEndpoint().apply { manifestResult = false }
        val other = connected(manifestFails)
        other.attach("hook_watch")
        scheduler.runPending()
        assertEquals(HookChannel.State.WAITING, other.state)
    }

    @Test
    fun aLongQueueIsSentInSeveralRunsWithoutLoss() {
        val endpoint = FakeSinkEndpoint()
        val channel = connected(endpoint)
        (1L..300L).forEach { channel.send(hookEvent(seq = it)) }
        scheduler.runPending()
        assertEquals((1L..300L).toList(), endpoint.eventSeqs())
    }

    // Events travel as NormalizedEvent bytes, only from hook sources and hook backends.

    @Test
    fun eventsTravelAsNormalizedEventBytesWithAGrowingChannelSequence() {
        HookEventRules.allowBackend("oem_test")
        val endpoint = FakeSinkEndpoint()
        val channel = connected(endpoint)
        val event = NormalizedEvent(
            seq = 7,
            ts_elapsed_ns = 123,
            sim = 1,
            source = Source.SOURCE_OKL,
            backend = "oem_test",
        )
        val second = hookEvent(seq = 8, source = Source.SOURCE_FW)

        assertEquals(SendResult.QUEUED, channel.send(event))
        assertEquals(SendResult.QUEUED, channel.send(second))
        scheduler.runPending()

        assertEquals(listOf(1L, 2L), endpoint.channelSeqs())
        assertEquals(event, NormalizedEvent.ADAPTER.decode(endpoint.events[0].second))
        assertContentEquals(NormalizedEvent.ADAPTER.encode(second), endpoint.events[1].second)
    }

    @Test
    fun onlyHookSourcesAreAccepted() {
        val channel = channel()
        listOf(Source.SOURCE_OKL, Source.SOURCE_FW, Source.SOURCE_NFW).forEach {
            assertEquals(SendResult.QUEUED, channel.send(hookEvent(source = it)), it.name)
        }
        // The SIM toolkit hook is gone, so its source is refused like every other source.
        assertEquals(SendResult.REJECTED_SOURCE, channel.send(hookEvent(source = Source.SOURCE_STK)))
        Source.entries.filter { it !in HookEventRules.allowedSources }.forEach {
            assertEquals(SendResult.REJECTED_SOURCE, channel.send(hookEvent(source = it)), it.name)
        }
        assertEquals(3, channel.pendingCount)
    }

    @Test
    fun onlyHookBackendsAreAccepted() {
        val channel = channel()
        assertEquals(SendResult.REJECTED_BACKEND, channel.send(hookEvent(backend = "oem_late")))
        HookEventRules.allowBackend("oem_late")
        HookEventRules.allowBackend(" ")
        assertEquals(SendResult.QUEUED, channel.send(hookEvent(backend = "hook")))
        assertEquals(SendResult.QUEUED, channel.send(hookEvent(backend = "oem_late")))
        listOf("", "qualcomm", "app", "suite", "Hook", "oem_late ", " ").forEach {
            assertEquals(SendResult.REJECTED_BACKEND, channel.send(hookEvent(backend = it)), it)
        }
        assertEquals(2, channel.pendingCount)
    }

    @Test
    fun anOversizedEventIsRefused() {
        val channel = channel()
        val padding = ByteArray(HookIpc.MAX_EVENT_BYTES + 1).toByteString()
        val big = hookEvent().copy(unknownFields = padding)
        assertEquals(SendResult.REJECTED_TOO_LARGE, channel.send(big))
        assertEquals(0, channel.pendingCount)
    }

    @Test
    fun sendAndAttachNeverThrowWhenTheChannelThreadStopped() {
        scheduler.stopped = true
        val channel = channel()
        assertTrue(channel.attach(PLUGIN))
        assertEquals(SendResult.QUEUED, channel.send(hookEvent()))
        assertEquals(HookChannel.State.IDLE, channel.state)

        scheduler.stopped = false
        channel.send(hookEvent())
        scheduler.runPending()
        assertEquals(1, binder.binds, "the next call starts the channel once the thread runs again")
    }

    // Fail-open: losing the app calls onDisconnected, which ends the confirm session.

    @Test
    fun appDeathCallsTheDisconnectCallback() {
        val endpoint = FakeSinkEndpoint()
        val channel = connected(endpoint)
        val before = disconnects

        endpoint.die()
        scheduler.runPending()

        assertTrue(disconnects > before)
        assertEquals(HookChannel.State.BINDING, channel.state)
    }

    @Test
    fun aServiceDisconnectCallsTheDisconnectCallback() {
        val channel = connected()
        val before = disconnects
        binder.disconnect()
        scheduler.runPending()
        assertTrue(disconnects > before)
        assertEquals(HookChannel.State.WAITING, channel.state)
    }

    @Test
    fun aFailedEventSendCallsTheDisconnectCallback() {
        val endpoint = FakeSinkEndpoint().apply { successfulEventsBeforeFailure = 0 }
        val channel = connected(endpoint)
        val before = disconnects
        channel.send(hookEvent())
        scheduler.runPending()
        assertTrue(disconnects > before)
        assertEquals(HookChannel.State.WAITING, channel.state)
    }

    @Test
    fun eachRegisterCallsTheDisconnectCallbackFirst() {
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()
        val before = disconnects
        binder.connect(FakeSinkEndpoint())
        scheduler.runPending()
        assertEquals(HookChannel.State.CONNECTED, channel.state)
        assertTrue(disconnects > before)
    }

    @Test
    fun aRejectedTrustCheckAlsoCallsTheDisconnectCallback() {
        trusted = false
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()
        val before = disconnects
        binder.connect(FakeSinkEndpoint())
        scheduler.runPending()
        assertTrue(disconnects > before)
        assertEquals(HookChannel.State.WAITING, channel.state)
    }

    @Test
    fun aThrowingDisconnectCallbackDoesNotStopTheChannel() {
        val channel = HookChannel(
            processName = PROCESS,
            binder = binder,
            isPeerTrusted = { true },
            scheduler = scheduler,
            calls = calls,
            reporter = reporter,
            onDisconnected = { error("broken") },
        )
        channel.attach(PLUGIN)
        scheduler.runPending()
        val endpoint = FakeSinkEndpoint()
        binder.connect(endpoint)
        scheduler.runPending()
        assertEquals(HookChannel.State.CONNECTED, channel.state)

        endpoint.die()
        scheduler.runPending()
        assertEquals(HookChannel.State.BINDING, channel.state)
    }

    @Test
    fun anAnnounceThatComesBeforeTheDeathIsProcessedLinksTheNewApp() {
        val old = FakeSinkEndpoint()
        val channel = connected(old)
        // The old app is gone, but its death is not processed yet: the announce arrives first.
        old.alive = false
        binder.announce()
        scheduler.runPending()

        assertEquals(2, binder.binds)
        val fresh = FakeSinkEndpoint()
        binder.connect(fresh)
        scheduler.runPending()
        assertEquals(HookChannel.State.CONNECTED, channel.state)
        assertEquals(1, fresh.registrations.size)
    }

    @Test
    fun anAnnounceWhileTheAppAnswersChangesNothing() {
        val endpoint = FakeSinkEndpoint()
        val channel = connected(endpoint)
        binder.announce()
        scheduler.runPending()

        assertEquals(1, binder.binds)
        assertEquals(HookChannel.State.CONNECTED, channel.state)
    }

    @Test
    fun aServiceDisconnectKeepsTheBindAndTheNextConnectLinksAgain() {
        val channel = connected()
        binder.suspend()
        scheduler.runPending()

        assertEquals(HookChannel.State.BINDING, channel.state)
        assertEquals(0, binder.unbinds)
        val again = FakeSinkEndpoint()
        binder.connect(again)
        scheduler.runPending()
        assertEquals(HookChannel.State.CONNECTED, channel.state)
        assertEquals(1, binder.binds)
    }

    @Test
    fun theConnectCallbackRunsOnlyAfterRegisterAndCountsSessions() {
        val seen = mutableListOf<String>()
        val endpoint = FakeSinkEndpoint()
        val channel = HookChannel(
            processName = PROCESS,
            binder = binder,
            isPeerTrusted = { true },
            scheduler = scheduler,
            calls = calls,
            reporter = reporter,
            onDisconnected = { seen += "lost" },
            onConnected = {
                assertTrue(it === endpoint)
                seen += "connected ${endpoint.registrations.size}"
            },
        )
        channel.attach(PLUGIN)
        scheduler.runPending()
        binder.connect(endpoint)
        scheduler.runPending()

        // The previous session ends before register(), and the new one opens after it.
        assertEquals(listOf("lost", "connected 1"), seen)
        assertEquals(1L, channel.connections)

        endpoint.die()
        scheduler.runPending()
        assertEquals(listOf("lost", "connected 1", "lost"), seen)
        assertEquals(1L, channel.connections)
    }

    @Test
    fun aRefusedRegisterNeverOpensASession() {
        var opened = 0
        val channel = HookChannel(
            processName = PROCESS,
            binder = binder,
            isPeerTrusted = { true },
            scheduler = scheduler,
            calls = calls,
            reporter = reporter,
            onDisconnected = {},
            onConnected = { opened++ },
        )
        channel.attach(PLUGIN)
        scheduler.runPending()
        binder.connect(FakeSinkEndpoint(registerAnswer = HookIpc.REGISTER_REJECTED))
        scheduler.runPending()

        assertEquals(0, opened)
        assertEquals(0L, channel.connections)
    }

    @Test
    fun aThrowingConnectCallbackDoesNotStopTheChannel() {
        val endpoint = FakeSinkEndpoint()
        val channel = HookChannel(
            processName = PROCESS,
            binder = binder,
            isPeerTrusted = { true },
            scheduler = scheduler,
            calls = calls,
            reporter = reporter,
            onDisconnected = {},
            onConnected = { error("broken") },
        )
        channel.attach(PLUGIN)
        scheduler.runPending()
        binder.connect(endpoint)
        scheduler.runPending()

        assertEquals(HookChannel.State.CONNECTED, channel.state)
        channel.send(hookEvent())
        scheduler.runPending()
        assertEquals(1, endpoint.events.size)
    }

    // The buffer empties after it dropped events: the owner may send what it lost.

    @Test
    fun theOwnerIsToldWhenTheBufferIsEmptyAgainAfterDrops() {
        var drained = 0
        val channel = HookChannel(
            processName = PROCESS,
            binder = binder,
            isPeerTrusted = { true },
            scheduler = scheduler,
            calls = calls,
            reporter = reporter,
            onDisconnected = {},
            onDrained = { drained++ },
            capacity = 2,
        )
        channel.attach(PLUGIN)
        scheduler.runPending()
        // Three events into a buffer of two while no app is linked: one is dropped.
        repeat(3) { channel.send(hookEvent()) }
        scheduler.runPending()
        assertEquals(0, drained)

        binder.connect(FakeSinkEndpoint())
        scheduler.runPending()

        assertEquals(1, drained)
        // Later flushes with no new drop do not tell the owner again.
        channel.send(hookEvent())
        scheduler.runPending()
        assertEquals(1, drained)
    }

    // An unexpected error in a connect step ends the bind. The channel never stays in BINDING.

    @Test
    fun anErrorWhileConnectingEndsTheBindAndWaitsForTheNextEvent() {
        val broken = object : SinkEndpoint {
            override fun linkToDeath(onDeath: () -> Unit): Boolean = error("broken binder")
            override fun unlinkToDeath() = Unit
            override fun register(processName: String, hookIds: List<String>): Int? = null
            override fun onManifestChanged(hookIds: List<String>): Boolean = false
            override fun onEvent(channelSeq: Long, normalizedEvent: ByteArray): Boolean = false
            override fun onEventsDropped(droppedTotal: Long): Boolean = false
            override fun onConfirmRequest(confirmId: Long, kind: Int, details: ByteArray): Boolean = false
        }
        val channel = channel()
        channel.attach(PLUGIN)
        scheduler.runPending()
        binder.connect(broken)
        scheduler.runPending()

        assertEquals(HookChannel.State.WAITING, channel.state)
        assertEquals(1, binder.unbinds)

        binder.announce()
        scheduler.runPending()
        assertEquals(2, binder.binds)
        binder.connect(FakeSinkEndpoint())
        scheduler.runPending()
        assertEquals(HookChannel.State.CONNECTED, channel.state)
    }

    // Byte limits: the buffer keeps at most a total size, and a flush run sends a bounded size.

    @Test
    fun theBufferByteLimitDropsTheOldestEventsAndCountsThem() {
        val channel = channel(maxBufferBytes = 100L * 1024)
        assertEquals(SendResult.QUEUED, channel.send(paddedEvent(40 * 1024)))
        assertEquals(SendResult.QUEUED, channel.send(paddedEvent(40 * 1024)))
        assertEquals(SendResult.QUEUED_DROPPED_OLDEST, channel.send(paddedEvent(40 * 1024)))
        assertEquals(2, channel.pendingCount)
        assertEquals(1L, channel.droppedTotal)

        val endpoint = FakeSinkEndpoint()
        channel.attach(PLUGIN)
        scheduler.runPending()
        binder.connect(endpoint)
        scheduler.runPending()
        assertEquals(listOf(1L), endpoint.dropReports)
        assertEquals(listOf(2L, 3L), endpoint.channelSeqs())
    }

    @Test
    fun oneFlushRunStopsAfterTheByteBudget() {
        val endpoint = FakeSinkEndpoint()
        val channel = connected(endpoint)
        repeat(6) { assertEquals(SendResult.QUEUED, channel.send(paddedEvent(40 * 1024))) }

        // One flush run: 40, 80 and 120 KiB stay below the 128 KiB budget, the fourth event
        // reaches it, and the run stops there.
        assertTrue(scheduler.runOne())
        assertEquals(4, endpoint.events.size)
        assertEquals(2, channel.pendingCount)

        scheduler.runPending()
        assertEquals((1L..6L).toList(), endpoint.channelSeqs())
        assertEquals(0, channel.pendingCount)
    }

    @Test
    fun theNextPowerOfTwoNeverOverflows() {
        assertEquals(1L, HookChannel.nextPowerOfTwoAbove(0))
        assertEquals(2L, HookChannel.nextPowerOfTwoAbove(1))
        assertEquals(4L, HookChannel.nextPowerOfTwoAbove(2))
        assertEquals(8L, HookChannel.nextPowerOfTwoAbove(5))
        assertEquals(Long.MAX_VALUE, HookChannel.nextPowerOfTwoAbove(Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, HookChannel.nextPowerOfTwoAbove(1L shl 62))
    }

    @Test
    fun theProtocolConstantsMatchTheAidl() {
        assertEquals(IHookSink.PROTOCOL_VERSION, HookIpc.PROTOCOL_VERSION)
        assertEquals(IHookSink.REGISTER_REJECTED, HookIpc.REGISTER_REJECTED)
    }

    private companion object {
        const val PROCESS = "com.android.phone"
        const val PLUGIN = "oplus_keylog"
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
