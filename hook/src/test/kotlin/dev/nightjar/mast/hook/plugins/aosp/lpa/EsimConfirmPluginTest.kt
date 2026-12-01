package dev.nightjar.mast.hook.plugins.aosp.lpa

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.Harness
import dev.nightjar.mast.hook.core.HookReport
import dev.nightjar.mast.hook.payload.confirm.ConfirmOutcome
import dev.nightjar.mast.hook.payload.confirm.ConfirmResult
import dev.nightjar.mast.hook.payload.confirm.TimeoutDefault
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Stands in for the resolution bundle. */
class FakeBundle(val consent: Boolean)

/** Stands in for the caller's PendingIntent. */
class FakePendingIntent

/** Stands in for EuiccController. */
class FakeEuiccController {
    val calls = CopyOnWriteArrayList<String>()

    fun downloadSubscription(
        cardId: Int,
        subscription: Any?,
        switchAfterDownload: Boolean,
        callingPackage: String?,
        resolvedBundle: FakeBundle?,
        callback: FakePendingIntent?,
    ) {
        calls += "public download:$callingPackage"
    }

    fun downloadSubscription(
        cardId: Int,
        portIndex: Int,
        subscription: Any?,
        switchAfterDownload: Boolean,
        callingPackage: String?,
        forceDeactivateSim: Boolean,
        resolvedBundle: FakeBundle?,
        callback: FakePendingIntent?,
    ) {
        calls += "download:$callingPackage"
    }

    fun switchToSubscription(cardId: Int, subscriptionId: Int, callingPackage: String?, callback: FakePendingIntent?) {
        calls += "switch:$subscriptionId"
    }

    fun switchToSubscriptionWithPort(
        cardId: Int,
        subscriptionId: Int,
        portIndex: Int,
        callingPackage: String?,
        callback: FakePendingIntent?,
    ) {
        calls += "switch port:$subscriptionId"
    }

    /** No callback argument: not a target. */
    fun getEid(cardId: Int, callingPackage: String?): String? = null
}

/** Stands in for EuiccController of Android 16 builds: both public switch forms call an internal form. */
class FakeInternalSwitchController {
    val calls = CopyOnWriteArrayList<String>()

    fun switchToSubscription(cardId: Int, subscriptionId: Int, callingPackage: String?, callback: FakePendingIntent?) {
        switchToSubscription(cardId, subscriptionId, 0, false, callingPackage, callback, false)
    }

    fun switchToSubscriptionWithPort(
        cardId: Int,
        subscriptionId: Int,
        portIndex: Int,
        callingPackage: String?,
        callback: FakePendingIntent?,
    ) {
        switchToSubscription(cardId, subscriptionId, portIndex, false, callingPackage, callback, true)
    }

    fun switchToSubscription(
        cardId: Int,
        subscriptionId: Int,
        portIndex: Int,
        forceDeactivateSim: Boolean,
        callingPackage: String?,
        callback: FakePendingIntent?,
        usePortIndex: Boolean,
    ) {
        calls += "switch:$subscriptionId:$forceDeactivateSim"
    }

    fun downloadSubscription(
        cardId: Int,
        portIndex: Int,
        subscription: Any?,
        switchAfterDownload: Boolean,
        callingPackage: String?,
        forceDeactivateSim: Boolean,
        resolvedBundle: FakeBundle?,
        callback: FakePendingIntent?,
    ) {
        calls += "download:$callingPackage"
    }
}

class EsimConfirmPluginTest {
    private val h = Harness()
    private val events = LinkedBlockingQueue<NormalizedEvent>()
    private val attached = CopyOnWriteArrayList<String>()
    private val controller = FakeEuiccController()
    private val host = FakeHost()
    private val requests = CopyOnWriteArrayList<Triple<Int, ByteArray, TimeoutDefault>>()
    private var resume: ((ConfirmOutcome) -> Unit)? = null

    @Volatile
    private var confirmOn = true

    @Volatile
    private var answer: ConfirmResult = ConfirmResult.Held(1)

    @Volatile
    private var duringRequest: () -> Unit = {}

    private fun plugin(targetClass: String = FakeEuiccController::class.java.name) = EsimConfirmPlugin(
        targetClass = targetClass,
        host = host,
        confirmOn = { confirmOn },
        requester = { kind, details, default, onResume ->
            requests += Triple(kind, details, default)
            resume = onResume
            duringRequest()
            answer
        },
        attach = { attached += it },
        send = { events += it },
        elapsedNanos = { 5L },
        wallMillis = { 6L },
    )

    private val download: Method = FakeEuiccController::class.java.declaredMethods
        .single { it.name == "downloadSubscription" && it.parameterTypes.size == 8 }
    private val switch: Method =
        FakeEuiccController::class.java.declaredMethods.single { it.name == "switchToSubscription" }
    private val switchPort: Method =
        FakeEuiccController::class.java.declaredMethods.single { it.name == "switchToSubscriptionWithPort" }

    private val callback = FakePendingIntent()

    private fun download(callingPackage: String?, bundle: FakeBundle? = null): Any? {
        val args: Array<Any?> = arrayOf(0, 0, "profile", true, callingPackage, false, bundle, callback)
        return h.backend.invoke(download, controller, args) { a ->
            controller.downloadSubscription(
                a[0] as Int, a[1] as Int, a[2], a[3] as Boolean, a[4] as String?, a[5] as Boolean,
                a[6] as FakeBundle?, a[7] as FakePendingIntent?,
            )
        }
    }

    private fun switchTo(subscriptionId: Int, callingPackage: String?): Any? =
        h.backend.invoke(switch, controller, arrayOf(0, subscriptionId, callingPackage, callback)) { a ->
            controller.switchToSubscription(a[0] as Int, a[1] as Int, a[2] as String?, a[3] as FakePendingIntent?)
        }

    private fun nextFields(): Map<String, String> = events.poll(2, TimeUnit.SECONDS)!!.generic_event!!.fields

    @Test
    fun hooksTheLongDownloadFormAndBothSwitches() {
        h.start(plugin())
        assertThat(h.backend.installed.map { it.first }).containsExactly(download, switch, switchPort)
        assertThat(attached).containsExactly(EsimConfirmPlugin.ID)
    }

    @Test
    fun confirmationOffOnlyReports() {
        confirmOn = false
        h.start(plugin())
        download(CARRIER_APP)
        assertThat(controller.calls).containsExactly("download:$CARRIER_APP")
        assertThat(requests).isEmpty()
        val fields = nextFields()
        assertThat(fields["outcome"]).isEqualTo("observed")
        assertThat(fields["user_started"]).isEqualTo("false")
        assertThat(fields["operation"]).isEqualTo("download")
    }

    @Test
    fun confirmationOffChecksTheForegroundOffTheHookedThread() {
        confirmOn = false
        host.foreground = true
        h.start(plugin())

        download("com.google.android.euicc")

        val fields = nextFields()
        assertThat(fields["user_started"]).isEqualTo("true")
        assertThat(fields["outcome"]).isEqualTo("user_started")
        assertThat(host.foregroundThreads.single()).isNotEqualTo(Thread.currentThread())
    }

    @Test
    fun confirmationOnChecksTheForegroundForALpaCallerAtOnce() {
        host.foreground = false
        h.start(plugin())

        download("com.google.android.euicc")

        assertThat(host.foregroundThreads.single()).isEqualTo(Thread.currentThread())
    }

    @Test
    fun carrierDownloadIsHeldAndRunsWithTheCallerIdentityWhenAllowed() {
        h.start(plugin())
        download(CARRIER_APP)
        assertThat(controller.calls).isEmpty()
        val (kind, details, default) = requests.single()
        assertThat(kind).isEqualTo(EsimConfirm.KIND_PROFILE_DOWNLOAD)
        assertThat(default).isEqualTo(TimeoutDefault.DROP)
        val shown = NormalizedEvent.ADAPTER.decode(details).generic_event!!
        assertThat(shown.type).isEqualTo(EsimConfirm.DETAILS_TYPE)
        assertThat(shown.fields["caller_package"]).isEqualTo(CARRIER_APP)

        resume!!(ConfirmOutcome.ALLOWED)
        assertThat(controller.calls).containsExactly("download:$CARRIER_APP")
        assertThat(host.ranAs).containsExactly(FakeHost.CALLER_TOKEN)
        assertThat(nextFields()["outcome"]).isEqualTo("allowed")
    }

    @Test
    fun refusedDownloadNeverRunsAndTheCallerGetsTheError() {
        h.start(plugin())
        download(CARRIER_APP)
        resume!!(ConfirmOutcome.DENIED)
        assertThat(controller.calls).isEmpty()
        assertThat(host.errors).containsExactly(callback)
        val fields = nextFields()
        assertThat(fields["outcome"]).isEqualTo("denied")
        assertThat(fields["notify_user"]).isEqualTo("false")
    }

    @Test
    fun timeoutStopsTheDownloadAndAsksTheAppToTellTheUser() {
        h.start(plugin())
        download(CARRIER_APP)
        resume!!(ConfirmOutcome.TIMED_OUT_DROPPED)
        assertThat(controller.calls).isEmpty()
        assertThat(host.errors).containsExactly(callback)
        val fields = nextFields()
        assertThat(fields["outcome"]).isEqualTo("timed_out_dropped")
        assertThat(fields["notify_user"]).isEqualTo("true")
    }

    @Test
    fun appUnreachableRefusesTheDownloadAndTellsTheUser() {
        answer = ConfirmResult.Refused(ConfirmOutcome.REFUSED_UNREACHABLE)
        h.start(plugin())
        download(CARRIER_APP)
        assertThat(controller.calls).isEmpty()
        assertThat(host.errors).containsExactly(callback)
        val fields = nextFields()
        assertThat(fields["outcome"]).isEqualTo("refused_unreachable")
        assertThat(fields["notify_user"]).isEqualTo("true")
    }

    @Test
    fun aBrokerFaultLetsTheDownloadRunNow() {
        answer = ConfirmResult.Passed(ConfirmOutcome.PASSED_ERROR)
        h.start(plugin())
        download(CARRIER_APP)
        assertThat(controller.calls).containsExactly("download:$CARRIER_APP")
        assertThat(nextFields()["outcome"]).isEqualTo("passed_error")
    }

    @Test
    fun allowedWithoutCallerIdentityDoesNotRunWithThePhoneRights() {
        host.token = null
        h.start(plugin())
        download(CARRIER_APP)
        resume!!(ConfirmOutcome.ALLOWED)
        assertThat(controller.calls).isEmpty()
        assertThat(host.errors).containsExactly(callback)
        assertThat(nextFields()["notify_user"]).isEqualTo("true")
    }

    @Test
    fun userStartedRequestsRunAtOnce() {
        h.start(plugin())
        download(EsimConfirm.SETTINGS_PACKAGE)
        download(CARRIER_APP, FakeBundle(consent = true))
        host.foreground = true
        download("com.google.android.euicc")
        assertThat(requests).isEmpty()
        assertThat(controller.calls).hasSize(3)
        repeat(3) { assertThat(nextFields()["outcome"]).isEqualTo("user_started") }
    }

    @Test
    fun lpaInTheBackgroundOrUnknownIsHeld() {
        h.start(plugin())
        host.foreground = false
        download("com.google.android.euicc")
        host.foreground = null
        download("com.google.android.euicc")
        assertThat(requests).hasSize(2)
        assertThat(controller.calls).isEmpty()
    }

    @Test
    fun switchIsHeldAndDisableIsNot() {
        h.start(plugin())
        switchTo(7, CARRIER_APP)
        assertThat(requests.single().first).isEqualTo(EsimConfirm.KIND_PROFILE_SWITCH)
        assertThat(controller.calls).isEmpty()
        switchTo(-1, CARRIER_APP)
        assertThat(controller.calls).containsExactly("switch:-1")
        assertThat(requests).hasSize(1)
    }

    @Test
    fun skipThatDidNotApplyIsNeverRunTwice() {
        // The hook is switched off while the request is sent: the wrapper drops the skip.
        duringRequest = { h.runtime.switches.setOffIds(listOf(EsimConfirmPlugin.ID)) }
        h.start(plugin())
        download(CARRIER_APP)
        assertThat(controller.calls).containsExactly("download:$CARRIER_APP")
        resume!!(ConfirmOutcome.ALLOWED)
        assertThat(controller.calls).hasSize(1)
        assertThat(host.errors).isEmpty()
        // The hook is still switched off: it does no background work, so it sends no event.
        assertThat(events.poll(300, TimeUnit.MILLISECONDS)).isNull()
    }

    @Test
    fun skipThatDidNotApplyReportsRanAsStockWhenTheHookIsOnAgain() {
        duringRequest = { h.runtime.switches.setOffIds(listOf(EsimConfirmPlugin.ID)) }
        h.start(plugin())
        download(CARRIER_APP)
        h.runtime.switches.setOffIds(emptyList())
        resume!!(ConfirmOutcome.ALLOWED)
        assertThat(controller.calls).containsExactly("download:$CARRIER_APP")
        assertThat(host.errors).isEmpty()
        assertThat(nextFields()["outcome"]).isEqualTo("ran_as_stock")
        assertThat(controller.calls).hasSize(1)
    }

    @Test
    fun anAnswerThatComesBeforeTheSkipSettlesRunsTheStockCallOnce() {
        // The app answers while request() still runs, before the wrapper commits the skip.
        duringRequest = { resume!!(ConfirmOutcome.ALLOWED) }
        h.start(plugin())

        download(CARRIER_APP)

        assertThat(controller.calls).containsExactly("download:$CARRIER_APP")
        assertThat(host.ranAs).containsExactly(FakeHost.CALLER_TOKEN)
        assertThat(nextFields()["outcome"]).isEqualTo("allowed")
        assertThat(events).isEmpty()
    }

    @Test
    fun aRefusalThatComesBeforeTheSkipSettlesSendsTheErrorOnce() {
        duringRequest = { resume!!(ConfirmOutcome.DENIED) }
        h.start(plugin())

        download(CARRIER_APP)

        assertThat(controller.calls).isEmpty()
        assertThat(host.errors).containsExactly(callback)
        assertThat(nextFields()["outcome"]).isEqualTo("denied")
        assertThat(events).isEmpty()
    }

    @Test
    fun anAppThatCannotBeAskedRefusesTheSwitchAndTellsTheUserOnce() {
        answer = ConfirmResult.Refused(ConfirmOutcome.REFUSED_UNREACHABLE)
        h.start(plugin())

        switchTo(7, CARRIER_APP)

        assertThat(controller.calls).isEmpty()
        assertThat(host.errors).containsExactly(callback)
        val fields = nextFields()
        assertThat(fields["outcome"]).isEqualTo("refused_unreachable")
        assertThat(fields["notify_user"]).isEqualTo("true")
        assertThat(events).isEmpty()
    }

    @Test
    fun theEndOfTheHoldAfterTheCallEndedAllowsOnceWithTheCallerIdentity() {
        h.start(plugin())
        switchTo(7, CARRIER_APP)

        resume!!(ConfirmOutcome.ALLOWED)
        resume!!(ConfirmOutcome.ALLOWED)

        assertThat(controller.calls).containsExactly("switch:7")
        assertThat(host.ranAs).containsExactly(FakeHost.CALLER_TOKEN)
    }

    @Test
    fun withAnInternalSwitchFormOnlyItIsHooked() {
        h.start(plugin(FakeInternalSwitchController::class.java.name))
        val internal = FakeInternalSwitchController::class.java.declaredMethods
            .single { it.name == "switchToSubscription" && it.parameterTypes.size == 7 }
        val internalDownload = FakeInternalSwitchController::class.java.declaredMethods
            .single { it.name == "downloadSubscription" }
        assertThat(h.backend.installed.map { it.first }).containsExactly(internalDownload, internal)
    }

    @Test
    fun anAppSwitchOnTheInternalFormIsHeld() {
        val other = FakeInternalSwitchController()
        val internal = FakeInternalSwitchController::class.java.declaredMethods
            .single { it.name == "switchToSubscription" && it.parameterTypes.size == 7 }
        h.start(plugin(FakeInternalSwitchController::class.java.name))
        val args: Array<Any?> = arrayOf(0, 7, 0, false, CARRIER_APP, callback, false)
        h.backend.invoke(internal, other, args) { a ->
            other.switchToSubscription(
                a[0] as Int, a[1] as Int, a[2] as Int, a[3] as Boolean, a[4] as String?,
                a[5] as FakePendingIntent?, a[6] as Boolean,
            )
        }
        assertThat(requests).hasSize(1)
        assertThat(other.calls).isEmpty()
    }

    @Test
    fun resumeAfterTheLpaConsentDialogRunsAtOnce() {
        val other = FakeInternalSwitchController()
        val methods = FakeInternalSwitchController::class.java.declaredMethods
        val internal = methods.single { it.name == "switchToSubscription" && it.parameterTypes.size == 7 }
        val internalDownload = methods.single { it.name == "downloadSubscription" }
        h.start(plugin(FakeInternalSwitchController::class.java.name))

        h.backend.invoke(internal, other, arrayOf(0, 7, 0, true, CARRIER_APP, callback, false)) { a ->
            other.switchToSubscription(
                a[0] as Int, a[1] as Int, a[2] as Int, a[3] as Boolean, a[4] as String?,
                a[5] as FakePendingIntent?, a[6] as Boolean,
            )
        }
        h.backend.invoke(internalDownload, other, arrayOf(0, 0, "profile", false, CARRIER_APP, true, null, callback)) { a ->
            other.downloadSubscription(
                a[0] as Int, a[1] as Int, a[2], a[3] as Boolean, a[4] as String?, a[5] as Boolean,
                a[6] as FakeBundle?, a[7] as FakePendingIntent?,
            )
        }

        assertThat(requests).isEmpty()
        assertThat(other.calls).containsExactly("switch:7:true", "download:$CARRIER_APP").inOrder()
        repeat(2) { assertThat(nextFields()["outcome"]).isEqualTo("user_started") }
    }

    @Test
    fun switchAfterDownloadAloneIsNotConsent() {
        h.start(plugin())
        val args: Array<Any?> = arrayOf(0, 0, "profile", true, CARRIER_APP, false, null, callback)
        h.backend.invoke(download, controller, args) { a ->
            controller.downloadSubscription(
                a[0] as Int, a[1] as Int, a[2], a[3] as Boolean, a[4] as String?, a[5] as Boolean,
                a[6] as FakeBundle?, a[7] as FakePendingIntent?,
            )
        }
        assertThat(requests).hasSize(1)
    }

    @Test
    fun missingClassIsUnresolved() {
        h.start(plugin("com.example.NoSuchController"))
        assertThat(h.reporter.of<HookReport.Unresolved>().map { it.target }).contains("com.example.NoSuchController")
        assertThat(attached).isEmpty()
    }

    private class FakeHost : EsimHost {
        override val bundleClass: String = FakeBundle::class.java.name
        override val pendingIntentClass: String = FakePendingIntent::class.java.name

        @Volatile
        var foreground: Boolean? = null

        @Volatile
        var token: Long? = CALLER_TOKEN
        val ranAs = CopyOnWriteArrayList<Long>()
        val errors = CopyOnWriteArrayList<Any?>()

        override fun hasConsent(bundle: Any?): Boolean = (bundle as? FakeBundle)?.consent == true

        val foregroundThreads = CopyOnWriteArrayList<Thread>()

        override fun lpaInForeground(): Boolean? {
            foregroundThreads += Thread.currentThread()
            return foreground
        }

        override fun callerToken(): Long? = token

        override fun runAsCaller(token: Long?, block: () -> Unit): Boolean {
            token ?: return false
            ranAs += token
            return try {
                block()
                true
            } catch (_: Exception) {
                false
            }
        }

        override fun invokeOriginal(method: Member, thisObject: Any?, args: Array<Any?>) {
            (method as Method).invoke(thisObject, *args)
        }

        override fun sendError(callback: Any?): Boolean {
            errors += callback
            return true
        }

        companion object {
            const val CALLER_TOKEN: Long = 77L
        }
    }

    private companion object {
        const val CARRIER_APP = "com.example.carrier"
    }
}
