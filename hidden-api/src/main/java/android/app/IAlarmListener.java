package android.app;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/**
 * Hidden API stub for IAlarmListener
 */
public interface IAlarmListener extends IInterface {

    void doAlarm(IAlarmCompleteListener callback) throws RemoteException;

    abstract class Stub extends Binder implements IAlarmListener {
        @Override
        public IBinder asBinder() {
            return this;
        }
    }
}
