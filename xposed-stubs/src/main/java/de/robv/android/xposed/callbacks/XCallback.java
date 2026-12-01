package de.robv.android.xposed.callbacks;

/** Base class of all Xposed callbacks. */
public abstract class XCallback {
    public static final int PRIORITY_DEFAULT = 50;
    public static final int PRIORITY_LOWEST = -10000;
    public static final int PRIORITY_HIGHEST = 10000;

    public final int priority;

    public XCallback() {
        throw new RuntimeException("Stub!");
    }

    public XCallback(int priority) {
        throw new RuntimeException("Stub!");
    }

    /** Base class of callback parameters. */
    public static abstract class Param {
        public final Object[] callbacks = null;

        protected Param() {
            throw new RuntimeException("Stub!");
        }

        public Object getExtra(String key) {
            throw new RuntimeException("Stub!");
        }

        public void setExtra(String key, Object value) {
            throw new RuntimeException("Stub!");
        }
    }
}
