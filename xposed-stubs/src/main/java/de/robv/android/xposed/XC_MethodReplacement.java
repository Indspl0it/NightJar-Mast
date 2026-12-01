package de.robv.android.xposed;

/** Callback that replaces a hooked method. */
public abstract class XC_MethodReplacement extends XC_MethodHook {
    public static final XC_MethodReplacement DO_NOTHING = null;

    public XC_MethodReplacement() {
        throw new RuntimeException("Stub!");
    }

    public XC_MethodReplacement(int priority) {
        throw new RuntimeException("Stub!");
    }

    protected abstract Object replaceHookedMethod(MethodHookParam param) throws Throwable;

    @Override
    protected final void beforeHookedMethod(MethodHookParam param) throws Throwable {
        throw new RuntimeException("Stub!");
    }

    @Override
    protected final void afterHookedMethod(MethodHookParam param) throws Throwable {
        throw new RuntimeException("Stub!");
    }

    public static XC_MethodReplacement returnConstant(final Object result) {
        throw new RuntimeException("Stub!");
    }

    public static XC_MethodReplacement returnConstant(int priority, final Object result) {
        throw new RuntimeException("Stub!");
    }
}
