/*
 * This file is auto-generated.  DO NOT MODIFY.
 * Using: /usr/local/lib/android/sdk/build-tools/36.0.0/aidl -p/usr/local/lib/android/sdk/platforms/android-37.0/framework.aidl -o/home/runner/work/PebbleKitAndroid2/PebbleKitAndroid2/common/build/generated/aidl_source_output_dir/release/out -I/home/runner/work/PebbleKitAndroid2/PebbleKitAndroid2/common/src/main/aidl -I/home/runner/work/PebbleKitAndroid2/PebbleKitAndroid2/common/src/release/aidl -d/tmp/aidl6758371564322987464.d /home/runner/work/PebbleKitAndroid2/PebbleKitAndroid2/common/src/main/aidl/io/rebble/pebblekit2/common/UniversalRequestResponse.aidl
 *
 * DO NOT CHECK THIS FILE INTO A CODE TREE (e.g. git, etc..).
 * ALWAYS GENERATE THIS FILE FROM UPDATED AIDL COMPILER
 * AS A BUILD INTERMEDIATE ONLY. THIS IS NOT SOURCE CODE.
 */
package io.rebble.pebblekit2.common;
public interface UniversalRequestResponse extends android.os.IInterface
{
  /** Default implementation for UniversalRequestResponse. */
  public static class Default implements io.rebble.pebblekit2.common.UniversalRequestResponse
  {
    @Override public void request(android.os.Bundle data, io.rebble.pebblekit2.common.SendDataCallback callback) throws android.os.RemoteException
    {
    }
    @Override
    public android.os.IBinder asBinder() {
      return null;
    }
  }
  /** Local-side IPC implementation stub class. */
  public static abstract class Stub extends android.os.Binder implements io.rebble.pebblekit2.common.UniversalRequestResponse
  {
    /** Construct the stub and attach it to the interface. */
    @SuppressWarnings("this-escape")
    public Stub()
    {
      this.attachInterface(this, DESCRIPTOR);
    }
    /**
     * Cast an IBinder object into an io.rebble.pebblekit2.common.UniversalRequestResponse interface,
     * generating a proxy if needed.
     */
    public static io.rebble.pebblekit2.common.UniversalRequestResponse asInterface(android.os.IBinder obj)
    {
      if ((obj==null)) {
        return null;
      }
      android.os.IInterface iin = obj.queryLocalInterface(DESCRIPTOR);
      if (((iin!=null)&&(iin instanceof io.rebble.pebblekit2.common.UniversalRequestResponse))) {
        return ((io.rebble.pebblekit2.common.UniversalRequestResponse)iin);
      }
      return new io.rebble.pebblekit2.common.UniversalRequestResponse.Stub.Proxy(obj);
    }
    @Override public android.os.IBinder asBinder()
    {
      return this;
    }
    @Override public boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException
    {
      java.lang.String descriptor = DESCRIPTOR;
      if (code >= android.os.IBinder.FIRST_CALL_TRANSACTION && code <= android.os.IBinder.LAST_CALL_TRANSACTION) {
        data.enforceInterface(descriptor);
      }
      if (code == INTERFACE_TRANSACTION) {
        reply.writeString(descriptor);
        return true;
      }
      switch (code)
      {
        case TRANSACTION_request:
        {
          android.os.Bundle _arg0;
          _arg0 = _Parcel.readTypedObject(data, android.os.Bundle.CREATOR);
          io.rebble.pebblekit2.common.SendDataCallback _arg1;
          _arg1 = io.rebble.pebblekit2.common.SendDataCallback.Stub.asInterface(data.readStrongBinder());
          this.request(_arg0, _arg1);
          reply.writeNoException();
          break;
        }
        default:
        {
          return super.onTransact(code, data, reply, flags);
        }
      }
      return true;
    }
    private static class Proxy implements io.rebble.pebblekit2.common.UniversalRequestResponse
    {
      private android.os.IBinder mRemote;
      Proxy(android.os.IBinder remote)
      {
        mRemote = remote;
      }
      @Override public android.os.IBinder asBinder()
      {
        return mRemote;
      }
      public java.lang.String getInterfaceDescriptor()
      {
        return DESCRIPTOR;
      }
      @Override public void request(android.os.Bundle data, io.rebble.pebblekit2.common.SendDataCallback callback) throws android.os.RemoteException
      {
        android.os.Parcel _data = android.os.Parcel.obtain();
        android.os.Parcel _reply = android.os.Parcel.obtain();
        try {
          _data.writeInterfaceToken(DESCRIPTOR);
          _Parcel.writeTypedObject(_data, data, 0);
          _data.writeStrongInterface(callback);
          boolean _status = mRemote.transact(Stub.TRANSACTION_request, _data, _reply, 0);
          _reply.readException();
        }
        finally {
          _reply.recycle();
          _data.recycle();
        }
      }
    }
    static final int TRANSACTION_request = (android.os.IBinder.FIRST_CALL_TRANSACTION + 0);
  }
  /** @hide */
  public static final java.lang.String DESCRIPTOR = "io.rebble.pebblekit2.common.UniversalRequestResponse";
  public void request(android.os.Bundle data, io.rebble.pebblekit2.common.SendDataCallback callback) throws android.os.RemoteException;
  /** @hide */
  static class _Parcel {
    static private <T> T readTypedObject(
        android.os.Parcel parcel,
        android.os.Parcelable.Creator<T> c) {
      if (parcel.readInt() != 0) {
          return c.createFromParcel(parcel);
      } else {
          return null;
      }
    }
    static private <T extends android.os.Parcelable> void writeTypedObject(
        android.os.Parcel parcel, T value, int parcelableFlags) {
      if (value != null) {
        parcel.writeInt(1);
        value.writeToParcel(parcel, parcelableFlags);
      } else {
        parcel.writeInt(0);
      }
    }
  }
}
