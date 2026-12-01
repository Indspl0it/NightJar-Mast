package com.android.internal.telephony.cat;

/** Stub of AOSP AppInterface, in frameworks/opt/telephony/src/java/com/android/internal/telephony/cat. */
public interface AppInterface {
    enum CommandType {
        DISPLAY_TEXT, GET_INKEY, GET_INPUT, LAUNCH_BROWSER, PLAY_TONE, REFRESH, SELECT_ITEM,
        SEND_SS, SEND_USSD, SEND_SMS, SEND_DTMF, SET_UP_EVENT_LIST, SET_UP_MENU, SET_UP_CALL,
        PROVIDE_LOCAL_INFORMATION, OPEN_CHANNEL, CLOSE_CHANNEL, RECEIVE_DATA, SEND_DATA
    }
}
