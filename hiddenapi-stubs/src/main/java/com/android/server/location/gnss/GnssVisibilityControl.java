package com.android.server.location.gnss;

/** Stub of AOSP GnssVisibilityControl, in frameworks/base/services/core/java/com/android/server/location/gnss. This class runs in the system server. The platform has no public type for it. */
public class GnssVisibilityControl {
    GnssVisibilityControl() { throw new RuntimeException("Stub!"); }
    public void onGpsEnabledChanged(boolean isEnabled) { throw new RuntimeException("Stub!"); }
    /**
     * The native layer calls this to report a non-framework location access. It is private in AOSP, so
     * hook it by name through the Xposed API. The name and parameters follow Android 16.
     */
    public void reportNfwNotification(String proxyAppPackageName, byte protocolStack,
            String otherProtocolStackName, byte requestor, String requestorId, byte responseType,
            boolean inEmergencyMode, boolean isCachedLocation) { throw new RuntimeException("Stub!"); }
}
