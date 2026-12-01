package com.android.internal.telephony.cat;

import android.os.Handler;
import android.os.Message;

/** Stub of AOSP CatService, in frameworks/opt/telephony/src/java/com/android/internal/telephony/cat. The proactive command handler (handleCommand with CommandParams) is private in AOSP. Hook it by name through the Xposed API. */
public class CatService extends Handler implements AppInterface {
    CatService() { throw new RuntimeException("Stub!"); }
    public void handleMessage(Message msg) { throw new RuntimeException("Stub!"); }
    public void dispose() { throw new RuntimeException("Stub!"); }
}
