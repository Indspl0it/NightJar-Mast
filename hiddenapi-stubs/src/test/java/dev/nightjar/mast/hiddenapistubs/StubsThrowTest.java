package dev.nightjar.mast.hiddenapistubs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import android.hardware.radio.network.IRadioNetwork;
import com.android.internal.telephony.Phone;
import org.junit.Test;

/** Every concrete stub constructor and method must throw RuntimeException("Stub!") when called by mistake. */
public class StubsThrowTest {

    private static final String[] CLASSES = {
        "com.android.internal.telephony.CallStateException",
        "com.android.internal.telephony.Phone",
        "com.android.internal.telephony.PhoneFactory",
        "com.android.internal.telephony.GsmCdmaPhone",
        "com.android.internal.telephony.gsm.GsmMmiCode",
        "com.android.internal.telephony.imsphone.ImsPhoneMmiCode",
        "com.android.internal.telephony.cat.CommandParams",
        "com.android.internal.telephony.cat.CatService",
        "com.android.internal.telephony.emergency.EmergencyNumberTracker",
        "android.hardware.radio.network.IRadioNetwork$Stub",
        "android.hardware.gnss.visibility_control.IGnssVisibilityControlCallback$NfwNotification",
        "com.android.server.location.gnss.GnssVisibilityControl",
    };

    @Test
    public void everyConstructorAndMethodThrowsStub() throws Exception {
        int checked = 0;
        for (String name : CLASSES) {
            Class<?> type = Class.forName(name);
            for (Constructor<?> constructor : type.getDeclaredConstructors()) {
                if (Modifier.isAbstract(type.getModifiers())) {
                    continue;
                }
                constructor.setAccessible(true);
                Object[] args = defaults(constructor.getParameterTypes());
                assertStub(name + " constructor", () -> constructor.newInstance(args));
                checked++;
            }
            Object instance = allocate(type);
            for (Method method : type.getDeclaredMethods()) {
                if (Modifier.isAbstract(method.getModifiers()) || method.isSynthetic()) {
                    continue;
                }
                method.setAccessible(true);
                Object target = Modifier.isStatic(method.getModifiers()) ? null : instance;
                Object[] args = defaults(method.getParameterTypes());
                assertStub(name + "." + method.getName(), () -> method.invoke(target, args));
                checked++;
            }
        }
        assertTrue("no stub members found", checked > 0);
    }

    private interface Call {
        Object run() throws Exception;
    }

    private static void assertStub(String label, Call call) throws Exception {
        try {
            call.run();
            fail(label + " did not throw");
        } catch (InvocationTargetException e) {
            assertStubCause(label, e.getCause());
        }
    }

    private static void assertStubCause(String label, Throwable cause) {
        assertTrue(label + " threw " + cause, cause instanceof RuntimeException);
        assertEquals(label, "Stub!", cause.getMessage());
    }

    private static Object[] defaults(Class<?>[] types) {
        Object[] values = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            Class<?> t = types[i];
            if (t == boolean.class) {
                values[i] = false;
            } else if (t == int.class) {
                values[i] = 0;
            } else if (t == long.class) {
                values[i] = 0L;
            } else if (t == byte.class) {
                values[i] = (byte) 0;
            } else if (t == short.class) {
                values[i] = (short) 0;
            } else if (t == char.class) {
                values[i] = (char) 0;
            } else if (t == float.class) {
                values[i] = 0f;
            } else if (t == double.class) {
                values[i] = 0d;
            }
            // Reference parameters stay null. Reflection refuses null only for primitives, which
            // is why every primitive type needs its own zero value here.
        }
        return values;
    }

    /** Creates an instance without running a constructor, because stub constructors throw. */
    private static Object allocate(Class<?> type) throws Exception {
        Class<?> concrete = type;
        if (type == Phone.class) {
            concrete = ConcretePhone.class;
        } else if (type == IRadioNetwork.Stub.class) {
            concrete = ConcreteRadioStub.class;
        }
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field field = unsafeClass.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        Object unsafe = field.get(null);
        return unsafeClass.getMethod("allocateInstance", Class.class).invoke(unsafe, concrete);
    }

    /** Concrete stand-ins, allocated without a constructor, so abstract stub methods can be called. */
    private static final class ConcretePhone extends Phone {}

    private static final class ConcreteRadioStub extends IRadioNetwork.Stub {
        @Override public void setNullCipherAndIntegrityEnabled(int serial, boolean enabled) {}
        @Override public void isNullCipherAndIntegrityEnabled(int serial) {}
        @Override public void setCellularIdentifierTransparencyEnabled(int serial, boolean enabled) {}
        @Override public void isCellularIdentifierTransparencyEnabled(int serial) {}
        @Override public void setSecurityAlgorithmsUpdatedEnabled(int serial, boolean enabled) {}
        @Override public void isSecurityAlgorithmsUpdatedEnabled(int serial) {}
        @Override public void setN1ModeEnabled(int serial, boolean enable) {}
        @Override public void isN1ModeEnabled(int serial) {}
    }
}
