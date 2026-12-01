package de.robv.android.xposed;

/** Entry point called once in the zygote process. */
public interface IXposedHookZygoteInit extends IXposedMod {
    void initZygote(StartupParam startupParam) throws Throwable;

    /** Data about the module and the zygote start. */
    final class StartupParam {
        public String modulePath;
        public boolean startsSystemServer;

        StartupParam() {
            throw new RuntimeException("Stub!");
        }
    }
}
