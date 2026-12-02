package com.chenzy.cardatabus.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;
import android.widget.Button;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.chenzy.cardatabus.ICarDataBus;

/**
 * S1 客户端：显式绑定 :core 的 Service，比对 server pid 与 client pid
 * 来证明这次调用确实跨了进程。
 */
public class MainActivity extends AppCompatActivity {

    private static final String TAG = "CarDataBusClient";

    /** S1 固定使用显式组件名，避免隐式 intent 被包可见性拦掉。 */
    private static final ComponentName CORE_SERVICE = new ComponentName(
            "com.chenzy.cardatabus.core",
            "com.chenzy.cardatabus.core.CarDataBusService");

    private Button mBindButton;
    private Button mUnbindButton;
    private TextView mResultView;
    private boolean mBound;
    private ICarDataBus mRemote;

    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            mBound = true;
            mRemote = ICarDataBus.Stub.asInterface(service);
            int clientPid = Process.myPid();
            try {
                int serverPid = mRemote.getServerPid();
                String serverTag = mRemote.getServerTag();
                String verdict = serverPid != clientPid
                        ? getString(R.string.verdict_cross_process)
                        : getString(R.string.verdict_same_process);
                mResultView.setText(getString(R.string.result_format,
                        serverTag, serverPid, clientPid, verdict));
                Log.i(TAG, "connected, serverPid=" + serverPid + ", clientPid=" + clientPid);
            } catch (RemoteException e) {
                Log.e(TAG, "remote call failed", e);
                mResultView.setText(getString(R.string.error_format, e.toString()));
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mBound = false;
            mRemote = null;
            mResultView.setText(R.string.status_disconnected);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        mBindButton = findViewById(R.id.bind_button);
        mUnbindButton = findViewById(R.id.unbind_button);
        mResultView = findViewById(R.id.result_view);

        mResultView.setText(getString(R.string.status_idle, Process.myPid()));
        mBindButton.setOnClickListener(v -> bindToCore());
        mUnbindButton.setOnClickListener(v -> unbindFromCore());
    }

    private void bindToCore() {
        if (mBound) {
            mResultView.setText(R.string.status_already_bound);
            return;
        }
        Intent intent = new Intent().setComponent(CORE_SERVICE);
        boolean ok = bindService(intent, mConnection, Context.BIND_AUTO_CREATE);
        mResultView.setText(ok ? R.string.status_binding : R.string.status_bind_failed);
    }

    private void unbindFromCore() {
        if (!mBound) {
            mResultView.setText(R.string.status_not_bound);
            return;
        }
        unbindService(mConnection);
        mBound = false;
        mRemote = null;
        mResultView.setText(R.string.status_unbound);
    }

    @Override
    protected void onDestroy() {
        if (mBound) {
            unbindService(mConnection);
            mBound = false;
            mRemote = null;
        }
        super.onDestroy();
    }
}