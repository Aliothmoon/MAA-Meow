package android.app;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/**
 * Hidden API stub for IAlarmCompleteListener
 */
public interface IAlarmCompleteListener extends IInterface {

    void alarmComplete(IBinder who) throws RemoteException;

    abstract class Stub extends Binder implements IAlarmCompleteListener {
        public static IAlarmCompleteListener asInterface(IBinder obj) {
            throw new UnsupportedOperationException();
        }
    }
}
