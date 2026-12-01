# R8 rules that apps using the :bridge library get.
#
# The launcher finds the binaries by file name in nativeLibraryDir and starts them as processes.
# No code is reached through reflection or JNI, and the BuildConfig sha256 values are compile-time
# constants that R8 inlines. So no rule is needed for the code to work.
#
# The only rule keeps the BuildConfig class name readable in crash reports from the launcher.
-keepnames class dev.nightjar.mast.bridge.BuildConfig
