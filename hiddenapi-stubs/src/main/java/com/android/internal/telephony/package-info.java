/**
 * Compile-only stubs. Source in AOSP: frameworks/opt/telephony/src/java/com/android/internal/telephony
 * Hidden members of the public TelephonyManager and SubscriptionManager classes are not stubbed here.
 * Public SDK calls need no stub. Consumer modules reach the hidden members (for example getNetworkType(int),
 * getRadioPowerState, setNullCipherAndIntegrityEnabled and getPhoneId) by reflection or the Xposed API.
 * Signatures follow Android 16. No class here exists in the APK.
 */
package com.android.internal.telephony;
