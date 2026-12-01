package de.robv.android.xposed.callbacks;

import android.content.pm.ApplicationInfo;
import de.robv.android.xposed.IXposedHookLoadPackage;

/** Callback for the load of an app package. */
public abstract class XC_LoadPackage extends XCallback implements IXposedHookLoadPackage {
    public XC_LoadPackage() {
        throw new RuntimeException("Stub!");
    }

    public XC_LoadPackage(int priority) {
        throw new RuntimeException("Stub!");
    }

    @Override
    public void handleLoadPackage(LoadPackageParam lpparam) throws Throwable {
        throw new RuntimeException("Stub!");
    }

    /** Data about the package that loads. */
    public static final class LoadPackageParam extends XCallback.Param {
        public String packageName;
        public String processName;
        public ClassLoader classLoader;
        public ApplicationInfo appInfo;
        public boolean isFirstApplication;

        public LoadPackageParam() {
            throw new RuntimeException("Stub!");
        }
    }
}
