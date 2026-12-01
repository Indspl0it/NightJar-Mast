package android.hardware.gnss.visibility_control;

import android.os.IInterface;
import android.os.RemoteException;

/** Stub of AOSP IGnssVisibilityControlCallback, in hardware/interfaces/gnss/aidl/android/hardware/gnss/visibility_control. NfwNotification is a parcelable in AIDL. Only the fields are stubbed here. */
public interface IGnssVisibilityControlCallback extends IInterface {
    void nfwNotifyCb(IGnssVisibilityControlCallback.NfwNotification notification) throws RemoteException;
    boolean isInEmergencySession() throws RemoteException;
    @interface NfwProtocolStack {
        int CTRL_PLANE = 0;
        int SUPL = 1;
        int IMS = 10;
        int SIM = 11;
        int OTHER_PROTOCOL_STACK = 100;
    }
    @interface NfwRequestor {
        int CARRIER = 0;
        int OEM = 10;
        int MODEM_CHIPSET_VENDOR = 11;
        int GNSS_CHIPSET_VENDOR = 12;
        int OTHER_CHIPSET_VENDOR = 13;
        int AUTOMOBILE_CLIENT = 20;
        int OTHER_REQUESTOR = 100;
    }
    @interface NfwResponseType {
        int REJECTED = 0;
        int ACCEPTED_NO_LOCATION_PROVIDED = 1;
        int ACCEPTED_LOCATION_PROVIDED = 2;
    }
    class NfwNotification {
        public String proxyAppPackageName;
        public int protocolStack;
        public String otherProtocolStackName;
        public int requestor;
        public String requestorId;
        public int responseType;
        public boolean inEmergencyMode;
        public boolean isCachedLocation;
        public NfwNotification() { throw new RuntimeException("Stub!"); }
    }
}
