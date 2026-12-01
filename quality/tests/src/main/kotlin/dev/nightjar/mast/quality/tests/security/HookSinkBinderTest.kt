package dev.nightjar.mast.quality.tests.security

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nightjar.mast.quality.levels.DeviceSmoke
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app service that receives hook data must refuse a caller that fails its UID and certificate
 * check. The test APK is such a caller: it is not the hooked system process, and the host script
 * can re-sign it with a throw-away key. The refusal is a SecurityException when the test binds or
 * when it calls register, or a register answer with no session binder (null). A session binder
 * for this caller is the failure.
 *
 * Read-only: register is called with no control binder and an empty hook list, and a correct
 * service refuses it before it reads them.
 */
@DeviceSmoke
@RunWith(AndroidJUnit4::class)
class HookSinkBinderTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().context

    @Test
    fun aCallerThatFailsTheCheckGetsSecurityException() {
        assertSinkServiceExists()
        val events = LinkedBlockingQueue<BindEvent>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                events.offer(if (service == null) BindEvent.NullBinding else BindEvent.Connected(service))
            }

            override fun onServiceDisconnected(name: ComponentName?) = Unit

            override fun onNullBinding(name: ComponentName?) {
                events.offer(BindEvent.NullBinding)
            }

            override fun onBindingDied(name: ComponentName?) {
                events.offer(BindEvent.Died)
            }
        }
        val intent = Intent(SINK_ACTION).setPackage(APP_PACKAGE)
        val bound = try {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (_: SecurityException) {
            return // Refused at bind time: the expected result.
        }
        try {
            if (!bound) {
                fail(
                    "bindService returned false although the service exists. The test APK may not see " +
                        "$APP_PACKAGE (package visibility), so the refusal cannot be proven.",
                )
            }
            when (val event = events.poll(BIND_TIMEOUT_S, TimeUnit.SECONDS)) {
                null -> fail("no bind result within $BIND_TIMEOUT_S s")
                BindEvent.NullBinding -> fail("the service gave no binder. The rule asks for a SecurityException.")
                BindEvent.Died -> fail("the binding died before a result")
                is BindEvent.Connected -> expectRegisterRefused(event.binder)
            }
        } finally {
            // The platform asks for unbindService even when bindService returned false.
            context.unbindService(connection)
        }
    }

    private sealed interface BindEvent {
        data class Connected(val binder: IBinder) : BindEvent
        data object NullBinding : BindEvent
        data object Died : BindEvent
    }

    /** The service must exist, or a refusal proves nothing. The shell UID can see every package. */
    private fun assertSinkServiceExists() {
        // --components prints one "package/class" line per matching service.
        val listing = DeviceShell.run("cmd package query-services --components -a $SINK_ACTION -p $APP_PACKAGE")
        if (listing.lineSequence().none { it.trim().startsWith("$APP_PACKAGE/") }) {
            fail("no $SINK_ACTION service in $APP_PACKAGE. Install the app build under test first.")
        }
    }

    /**
     * Calls register(control = null, processName, hookManifest = empty) by its raw transaction, as
     * the generated proxy does. The refusal may come from the binder layer or in the reply.
     */
    private fun expectRegisterRefused(binder: IBinder) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SINK_DESCRIPTOR)
            data.writeStrongBinder(null)
            data.writeString(PROCESS_NAME)
            data.writeStringArray(arrayOf())
            val outcome = transactRegister(binder, data, reply)
            if (outcome != null) {
                outcome.message?.let { fail(it) }
                return
            }
            // register returns the session binder of the caller. A null binder is the refusal.
            if (reply.readStrongBinder() != null) fail("register gave a session binder to a caller that fails the check")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /** Null when register returned normally. Otherwise the result: refused (no message) or wrong. */
    private fun transactRegister(binder: IBinder, data: Parcel, reply: Parcel): Refusal? {
        val delivered = try {
            binder.transact(REGISTER_TRANSACTION, data, reply, 0)
        } catch (_: SecurityException) {
            return Refusal(null)
        } catch (error: RemoteException) {
            return Refusal("register failed with ${error.javaClass.simpleName}, not SecurityException")
        }
        if (!delivered) return Refusal("the service does not know the register transaction")
        return try {
            reply.readException()
            null
        } catch (_: SecurityException) {
            Refusal(null)
        } catch (error: RuntimeException) {
            Refusal("register threw ${error.javaClass.simpleName}, not SecurityException")
        }
    }

    /** message is null for the expected SecurityException, else it says what went wrong. */
    private data class Refusal(val message: String?)

    private companion object {
        const val APP_PACKAGE = "dev.nightjar.mast"
        const val SINK_ACTION = "dev.nightjar.mast.HOOK_SINK"
        const val SINK_DESCRIPTOR = "dev.nightjar.mast.hook.ipc.IHookSink"

        // register is the first method of the sink interface.
        const val REGISTER_TRANSACTION = IBinder.FIRST_CALL_TRANSACTION
        const val PROCESS_NAME = "quality-security-test"
        const val BIND_TIMEOUT_S = 10L
    }
}
