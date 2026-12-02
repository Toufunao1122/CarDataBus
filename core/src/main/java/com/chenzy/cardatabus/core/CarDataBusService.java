package com.chenzy.cardatabus.core;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.os.Process;
import android.util.Log;

import com.chenzy.cardatabus.ICarDataBus;

/**
 * S1 的最小实现：只把服务端进程的 pid 与 tag 暴露给客户端，
 * 用于验证「真的跨进程」而不是同一进程内的假象。
 */
public class CarDataBusService extends Service {

    private static final String TAG = "CarDataBus";

    /** 匿名 Binder 实现，AIDL 生成的 Stub 已在子线程分发调用。 */
    private final ICarDataBus.Stub mBinder = new ICarDataBus.Stub() {
        @Override
        public int getServerPid() {
            return Process.myPid();
        }

        @Override
        public String getServerTag() {
            return "core@" + Process.myPid();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "service created, pid=" + Process.myPid());
    }

    @Override
    public IBinder onBind(Intent intent) {
        Log.i(TAG, "onBind called, pid=" + Process.myPid());
        return mBinder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Log.i(TAG, "onUnbind called, pid=" + Process.myPid());
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "service destroyed, pid=" + Process.myPid());
        super.onDestroy();
    }
}