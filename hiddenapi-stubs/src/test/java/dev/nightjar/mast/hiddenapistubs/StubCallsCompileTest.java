package dev.nightjar.mast.hiddenapistubs;

import static org.junit.Assert.assertNotNull;

import android.content.Context;
import android.hardware.gnss.visibility_control.IGnssVisibilityControlCallback;
import android.hardware.radio.network.IRadioNetwork;
import android.os.IBinder;
import android.os.Message;
import android.os.RemoteException;
import android.telephony.TelephonyManager;
import com.android.ims.ImsUtInterface;
import com.android.internal.telephony.CallStateException;
import com.android.internal.telephony.GsmCdmaPhone;
import com.android.internal.telephony.Phone;
import com.android.internal.telephony.PhoneFactory;
import com.android.internal.telephony.cat.AppInterface;
import com.android.internal.telephony.cat.CatService;
import com.android.internal.telephony.cat.CommandParams;
import com.android.internal.telephony.emergency.EmergencyNumberTracker;
import com.android.internal.telephony.gsm.GsmMmiCode;
import com.android.internal.telephony.imsphone.ImsPhoneMmiCode;
import com.android.server.location.gnss.GnssVisibilityControl;
import org.junit.Test;

/**
 * Compiling this file proves that a module with the stub project on its compile classpath can call
 * every stubbed member. The calls are never run: the stubs throw when called.
 */
public class StubCallsCompileTest {

    @Test
    public void everyStubbedMemberCompiles() {
        Runnable calls = () -> {
            try {
                useEveryMember(null, null, null, null, null, null, null, null, null, null, null);
            } catch (Exception ignored) {
                // Never reached: the calls are not run.
            }
        };
        assertNotNull(calls);
    }

    @SuppressWarnings("unused")
    private static void useEveryMember(
            GsmCdmaPhone gsmPhone,
            GsmMmiCode gsmMmi,
            ImsPhoneMmiCode imsMmi,
            CatService cat,
            CommandParams params,
            EmergencyNumberTracker tracker,
            ImsUtInterface ut,
            IRadioNetwork radio,
            IGnssVisibilityControlCallback gnss,
            GnssVisibilityControl gnssControl,
            TelephonyManager telephony) throws RemoteException, CallStateException {
        Phone phone = PhoneFactory.getDefaultPhone();
        Phone[] phones = PhoneFactory.getPhones();
        Phone first = PhoneFactory.getPhone(0);
        phone.getPhoneId();
        phone.getSubId();
        Context context = phone.getContext();
        phone.getPhoneType();
        phone.getServiceState();
        phone.isInEcm();
        phone.isInEmergencyCall();
        phone.getEmergencyNumberTracker();
        gsmPhone.isPhoneTypeGsm();
        gsmPhone.isPhoneTypeCdma();
        gsmPhone.isPhoneTypeCdmaLte();
        gsmPhone.handlePinMmi("*#06#");

        gsmMmi.isUssdRequest();
        gsmMmi.isTemporaryModeCLIR();
        gsmMmi.getMessage();
        gsmMmi.processCode();
        imsMmi.isUssdRequest();
        imsMmi.getMessage();
        imsMmi.processCode();

        cat.handleMessage((Message) null);
        cat.dispose();
        AppInterface.CommandType type = params.getCommandType();
        switch (type) {
            case SEND_SS:
            case SEND_USSD:
            case SEND_SMS:
            case SEND_DTMF:
            case SET_UP_CALL:
            case PROVIDE_LOCAL_INFORMATION:
            default:
                break;
        }

        tracker.isEmergencyNumber("112");
        tracker.getEmergencyNumberList();
        ut.queryCallBarring(0, null);
        ut.queryCallForward(0, "001010000000", null);
        ut.queryCallWaiting(null);
        ut.updateCallWaiting(true, 1, null);

        radio.setNullCipherAndIntegrityEnabled(1, false);
        radio.isNullCipherAndIntegrityEnabled(2);
        radio.setCellularIdentifierTransparencyEnabled(3, true);
        radio.setSecurityAlgorithmsUpdatedEnabled(4, true);
        radio.setN1ModeEnabled(5, true);
        IRadioNetwork fromBinder = IRadioNetwork.Stub.asInterface((IBinder) null);
        int version = IRadioNetwork.VERSION;

        IGnssVisibilityControlCallback.NfwNotification note = new IGnssVisibilityControlCallback.NfwNotification();
        gnss.nfwNotifyCb(note);
        gnss.isInEmergencySession();
        int requestor = IGnssVisibilityControlCallback.NfwRequestor.OEM + note.requestor + note.protocolStack + note.responseType;
        gnssControl.onGpsEnabledChanged(true);
        gnssControl.reportNfwNotification("pkg", (byte) 0, null, (byte) 0, null, (byte) 0, false, false);

    }
}
