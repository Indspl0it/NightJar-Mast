package de.robv.android.xposed;

import java.lang.reflect.Member;
import java.util.Set;

/** Core calls of the Xposed framework. */
public final class XposedBridge {
    public static final String TAG = "Xposed";
    public static int XPOSED_BRIDGE_VERSION;

    private XposedBridge() {
        throw new RuntimeException("Stub!");
    }

    public static int getXposedVersion() {
        throw new RuntimeException("Stub!");
    }

    public static synchronized void log(String text) {
        throw new RuntimeException("Stub!");
    }

    public static synchronized void log(Throwable t) {
        throw new RuntimeException("Stub!");
    }

    public static XC_MethodHook.Unhook hookMethod(Member hookMethod, XC_MethodHook callback) {
        throw new RuntimeException("Stub!");
    }

    public static void unhookMethod(Member hookMethod, XC_MethodHook callback) {
        throw new RuntimeException("Stub!");
    }

    public static Set<XC_MethodHook.Unhook> hookAllMethods(Class<?> hookClass, String methodName, XC_MethodHook callback) {
        throw new RuntimeException("Stub!");
    }

    public static Set<XC_MethodHook.Unhook> hookAllConstructors(Class<?> hookClass, XC_MethodHook callback) {
        throw new RuntimeException("Stub!");
    }

    public static Object invokeOriginalMethod(Member method, Object thisObject, Object[] args)
            throws java.lang.reflect.InvocationTargetException, IllegalAccessException {
        throw new RuntimeException("Stub!");
    }
}
