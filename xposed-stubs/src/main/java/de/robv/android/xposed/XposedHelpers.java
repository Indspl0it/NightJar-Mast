package de.robv.android.xposed;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Reflection helpers for Xposed modules. */
public final class XposedHelpers {
    private XposedHelpers() {
        throw new RuntimeException("Stub!");
    }

    public static Class<?> findClass(String className, ClassLoader classLoader) {
        throw new RuntimeException("Stub!");
    }

    public static Class<?> findClassIfExists(String className, ClassLoader classLoader) {
        throw new RuntimeException("Stub!");
    }

    public static Field findField(Class<?> clazz, String fieldName) {
        throw new RuntimeException("Stub!");
    }

    public static Field findFieldIfExists(Class<?> clazz, String fieldName) {
        throw new RuntimeException("Stub!");
    }

    public static Method findMethodExact(Class<?> clazz, String methodName, Object... parameterTypes) {
        throw new RuntimeException("Stub!");
    }

    public static Method findMethodExact(String className, ClassLoader classLoader, String methodName, Object... parameterTypes) {
        throw new RuntimeException("Stub!");
    }

    public static Method findMethodExactIfExists(Class<?> clazz, String methodName, Object... parameterTypes) {
        throw new RuntimeException("Stub!");
    }

    public static Method[] findMethodsByExactParameters(Class<?> clazz, Class<?> returnType, Class<?>... parameterTypes) {
        throw new RuntimeException("Stub!");
    }

    public static Constructor<?> findConstructorExact(Class<?> clazz, Object... parameterTypes) {
        throw new RuntimeException("Stub!");
    }

    public static Constructor<?> findConstructorExact(String className, ClassLoader classLoader, Object... parameterTypes) {
        throw new RuntimeException("Stub!");
    }

    public static XC_MethodHook.Unhook findAndHookMethod(Class<?> clazz, String methodName, Object... parameterTypesAndCallback) {
        throw new RuntimeException("Stub!");
    }

    public static XC_MethodHook.Unhook findAndHookMethod(String className, ClassLoader classLoader, String methodName, Object... parameterTypesAndCallback) {
        throw new RuntimeException("Stub!");
    }

    public static XC_MethodHook.Unhook findAndHookConstructor(Class<?> clazz, Object... parameterTypesAndCallback) {
        throw new RuntimeException("Stub!");
    }

    public static XC_MethodHook.Unhook findAndHookConstructor(String className, ClassLoader classLoader, Object... parameterTypesAndCallback) {
        throw new RuntimeException("Stub!");
    }

    public static Object newInstance(Class<?> clazz, Object... args) {
        throw new RuntimeException("Stub!");
    }

    public static Object callMethod(Object obj, String methodName, Object... args) {
        throw new RuntimeException("Stub!");
    }

    public static Object callMethod(Object obj, String methodName, Class<?>[] parameterTypes, Object... args) {
        throw new RuntimeException("Stub!");
    }

    public static Object callStaticMethod(Class<?> clazz, String methodName, Object... args) {
        throw new RuntimeException("Stub!");
    }

    public static Object getObjectField(Object obj, String fieldName) {
        throw new RuntimeException("Stub!");
    }

    public static void setObjectField(Object obj, String fieldName, Object value) {
        throw new RuntimeException("Stub!");
    }

    public static int getIntField(Object obj, String fieldName) {
        throw new RuntimeException("Stub!");
    }

    public static void setIntField(Object obj, String fieldName, int value) {
        throw new RuntimeException("Stub!");
    }

    public static long getLongField(Object obj, String fieldName) {
        throw new RuntimeException("Stub!");
    }

    public static void setLongField(Object obj, String fieldName, long value) {
        throw new RuntimeException("Stub!");
    }

    public static boolean getBooleanField(Object obj, String fieldName) {
        throw new RuntimeException("Stub!");
    }

    public static void setBooleanField(Object obj, String fieldName, boolean value) {
        throw new RuntimeException("Stub!");
    }

    public static Object getStaticObjectField(Class<?> clazz, String fieldName) {
        throw new RuntimeException("Stub!");
    }

    public static void setStaticObjectField(Class<?> clazz, String fieldName, Object value) {
        throw new RuntimeException("Stub!");
    }

    public static Object getAdditionalInstanceField(Object obj, String key) {
        throw new RuntimeException("Stub!");
    }

    public static Object setAdditionalInstanceField(Object obj, String key, Object value) {
        throw new RuntimeException("Stub!");
    }

    public static Object removeAdditionalInstanceField(Object obj, String key) {
        throw new RuntimeException("Stub!");
    }

    /** Thrown when a class is not found. */
    public static final class ClassNotFoundError extends Error {
        public ClassNotFoundError(Throwable cause) {
            throw new RuntimeException("Stub!");
        }

        public ClassNotFoundError(String detailMessage, Throwable cause) {
            throw new RuntimeException("Stub!");
        }
    }
}
