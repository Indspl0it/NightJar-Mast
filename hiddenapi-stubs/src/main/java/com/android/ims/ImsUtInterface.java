package com.android.ims;

import android.os.Message;

/** Stub of AOSP ImsUtInterface, in frameworks/opt/net/ims/src/java/com/android/ims. */
public interface ImsUtInterface {
    void queryCallBarring(int cbType, Message result);
    void queryCallForward(int condition, String number, Message result);
    void queryCallWaiting(Message result);
    void updateCallWaiting(boolean enable, int serviceClass, Message result);
}
