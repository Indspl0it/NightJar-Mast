package com.android.internal.telephony;

import android.content.Context;
import android.telephony.ServiceState;
import com.android.internal.telephony.emergency.EmergencyNumberTracker;

/** Stub of AOSP Phone, in frameworks/opt/telephony/src/java/com/android/internal/telephony. */
public abstract class Phone {
    public Phone() { throw new RuntimeException("Stub!"); }
    public int getPhoneId() { throw new RuntimeException("Stub!"); }
    public int getSubId() { throw new RuntimeException("Stub!"); }
    public Context getContext() { throw new RuntimeException("Stub!"); }
    public int getPhoneType() { throw new RuntimeException("Stub!"); }
    public ServiceState getServiceState() { throw new RuntimeException("Stub!"); }
    public boolean isInEcm() { throw new RuntimeException("Stub!"); }
    public boolean isInEmergencyCall() { throw new RuntimeException("Stub!"); }
    public EmergencyNumberTracker getEmergencyNumberTracker() { throw new RuntimeException("Stub!"); }
}
