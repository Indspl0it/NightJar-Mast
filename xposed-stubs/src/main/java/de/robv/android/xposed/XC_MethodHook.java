package de.robv.android.xposed;

import de.robv.android.xposed.callbacks.XCallback;
import java.lang.reflect.Member;

/** Callback that runs before and after a hooked method. */
public abstract class XC_MethodHook extends XCallback {
    public XC_MethodHook() {
        throw new RuntimeException("Stub!");
    }

    public XC_MethodHook(int priority) {
        throw new RuntimeException("Stub!");
    }

    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
        throw new RuntimeException("Stub!");
    }

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
        throw new RuntimeException("Stub!");
    }

    /** Data about one call of a hooked method. */
    public static final class MethodHookParam extends XCallback.Param {
        public Member method;
        public Object thisObject;
        public Object[] args;

        public MethodHookParam() {
            throw new RuntimeException("Stub!");
        }

        public Object getResult() {
            throw new RuntimeException("Stub!");
        }

        public void setResult(Object result) {
            throw new RuntimeException("Stub!");
        }

        public Throwable getThrowable() {
            throw new RuntimeException("Stub!");
        }

        public boolean hasThrowable() {
            throw new RuntimeException("Stub!");
        }

        public void setThrowable(Throwable throwable) {
            throw new RuntimeException("Stub!");
        }

        public Object getResultOrThrowable() throws Throwable {
            throw new RuntimeException("Stub!");
        }
    }

    /** Handle that removes a hook. */
    public class Unhook {
        public Unhook() {
            throw new RuntimeException("Stub!");
        }

        public Member getHookedMethod() {
            throw new RuntimeException("Stub!");
        }

        public XC_MethodHook getCallback() {
            throw new RuntimeException("Stub!");
        }

        public void unhook() {
            throw new RuntimeException("Stub!");
        }
    }
}
