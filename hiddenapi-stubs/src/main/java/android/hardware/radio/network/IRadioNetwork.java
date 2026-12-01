package android.hardware.radio.network;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Stub of AOSP IRadioNetwork, in hardware/interfaces/radio/aidl/android/hardware/radio/network. The generated Java for this AIDL interface is the source of the signatures. The Stub class is the usual hook point. */
public interface IRadioNetwork extends IInterface {
    int VERSION = 3;
    void setNullCipherAndIntegrityEnabled(int serial, boolean enabled) throws RemoteException;
    void isNullCipherAndIntegrityEnabled(int serial) throws RemoteException;
    void setCellularIdentifierTransparencyEnabled(int serial, boolean enabled) throws RemoteException;
    void isCellularIdentifierTransparencyEnabled(int serial) throws RemoteException;
    void setSecurityAlgorithmsUpdatedEnabled(int serial, boolean enabled) throws RemoteException;
    void isSecurityAlgorithmsUpdatedEnabled(int serial) throws RemoteException;
    void setN1ModeEnabled(int serial, boolean enable) throws RemoteException;
    void isN1ModeEnabled(int serial) throws RemoteException;
    abstract class Stub extends Binder implements IRadioNetwork {
        public Stub() { throw new RuntimeException("Stub!"); }
        public static IRadioNetwork asInterface(IBinder obj) { throw new RuntimeException("Stub!"); }
        public IBinder asBinder() { throw new RuntimeException("Stub!"); }
    }
}
