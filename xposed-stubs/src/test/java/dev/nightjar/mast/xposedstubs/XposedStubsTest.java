package dev.nightjar.mast.xposedstubs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XCallback;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

public class XposedStubsTest {
    private static final Class<?>[] STUB_CLASSES = {
        XposedBridge.class,
        XposedHelpers.class,
        XposedHelpers.ClassNotFoundError.class,
        XC_MethodHook.class,
        XC_MethodHook.MethodHookParam.class,
        XC_MethodHook.Unhook.class,
        XC_MethodReplacement.class,
        XC_LoadPackage.class,
        XC_LoadPackage.LoadPackageParam.class,
        XCallback.class,
        XCallback.Param.class,
    };

    @Test
    public void sampleEntryListedInXposedInitImplementsLoadPackageInterface() throws Exception {
        InputStream in = getClass().getClassLoader().getResourceAsStream("assets/xposed_init");
        String line = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).readLine().trim();
        assertTrue(IXposedHookLoadPackage.class.isAssignableFrom(Class.forName(line)));
    }

    @Test
    public void everyStubbedStaticMethodThrowsStub() {
        int checked = 0;
        for (Class<?> type : STUB_CLASSES) {
            for (Method method : type.getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers()) || !Modifier.isPublic(method.getModifiers())) continue;
                assertStub(type + "." + method.getName(), () -> method.invoke(null, defaults(method.getParameterTypes())));
                checked++;
            }
        }
        assertTrue(checked > 20);
    }

    @Test
    public void everyStubbedConstructorThrowsStub() {
        int checked = 0;
        for (Class<?> type : STUB_CLASSES) {
            if (Modifier.isAbstract(type.getModifiers()) || (type.isMemberClass() && !Modifier.isStatic(type.getModifiers()))) continue;
            for (Constructor<?> ctor : type.getDeclaredConstructors()) {
                ctor.setAccessible(true);
                assertStub(type + " constructor", () -> ctor.newInstance(defaults(ctor.getParameterTypes())));
                checked++;
            }
        }
        assertTrue(checked > 3);
    }

    @Test
    public void everyStubbedInstanceMethodThrowsStub() throws Exception {
        Allocator unsafe = unsafe();
        int checked = 0;
        for (Class<?> type : STUB_CLASSES) {
            if (Modifier.isAbstract(type.getModifiers())) continue;
            Object instance = unsafe.allocateInstance(type);
            for (Method method : type.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers()) || method.isSynthetic()) continue;
                method.setAccessible(true);
                assertStub(type + "." + method.getName(), () -> method.invoke(instance, defaults(method.getParameterTypes())));
                checked++;
            }
        }
        assertTrue(checked > 5);
    }

    @Test
    public void abstractClassMethodsThrowStub() throws Exception {
        Allocator unsafe = unsafe();
        Object hook = unsafe.allocateInstance(SampleSubclass.class);
        for (String name : new String[] {"beforeHookedMethod", "afterHookedMethod"}) {
            Method method = XC_MethodHook.class.getDeclaredMethod(name, XC_MethodHook.MethodHookParam.class);
            method.setAccessible(true);
            assertStub(name, () -> method.invoke(hook, new Object[] {null}));
        }
        Method load = XC_LoadPackage.class.getDeclaredMethod("handleLoadPackage", XC_LoadPackage.LoadPackageParam.class);
        Object loader = unsafe.allocateInstance(SampleLoad.class);
        assertStub("handleLoadPackage", () -> load.invoke(loader, new Object[] {null}));
    }

    @Test
    public void priorityConstantsMatchApi() {
        assertEquals(50, XCallback.PRIORITY_DEFAULT);
        assertEquals(10000, XCallback.PRIORITY_HIGHEST);
        assertEquals(-10000, XCallback.PRIORITY_LOWEST);
    }

    private static final class SampleSubclass extends XC_MethodHook {
    }

    private static final class SampleLoad extends XC_LoadPackage {
    }

    private interface Call {
        void run() throws Exception;
    }

    private static void assertStub(String what, Call call) {
        try {
            call.run();
            fail(what + " did not throw");
        } catch (InvocationTargetException e) {
            assertStubException(what, e.getCause());
        } catch (Exception e) {
            assertStubException(what, e);
        }
    }

    private static void assertStubException(String what, Throwable t) {
        assertEquals(what, RuntimeException.class, t.getClass());
        assertEquals(what, "Stub!", t.getMessage());
    }

    private static Object[] defaults(Class<?>[] types) {
        Object[] out = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            Class<?> t = types[i];
            if (t == int.class) out[i] = 0;
            else if (t == long.class) out[i] = 0L;
            else if (t == boolean.class) out[i] = false;
            else if (t.isArray()) out[i] = Array.newInstance(t.getComponentType(), 0);
        }
        return out;
    }

    /** Creates objects without running a constructor. Stub constructors always throw. */
    private static final class Allocator {
        private final Object unsafe;
        private final Method allocate;

        Allocator() throws Exception {
            Class<?> type = Class.forName("sun.misc.Unsafe");
            Field field = type.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            unsafe = field.get(null);
            allocate = type.getMethod("allocateInstance", Class.class);
        }

        Object allocateInstance(Class<?> type) throws Exception {
            return allocate.invoke(unsafe, type);
        }
    }

    private static Allocator unsafe() throws Exception {
        return new Allocator();
    }
}
