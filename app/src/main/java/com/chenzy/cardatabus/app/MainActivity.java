package com.chenzy.cardatabus.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Button;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.chenzy.cardatabus.ICarDataBus;
import com.chenzy.cardatabus.ICarDataBusCallback;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * S2 客户端：在 S1 的 pid/tag 之上加三个实验。
 *
 * 1) 洪泛实验：连发 N 次 oneway flood()，测「客户端循环耗时」。
 *    对照组是风平浪静时（服务端不 sleep），实验组是服务端每次 sleep 20ms。
 *    差别只在于服务端消费速度，客户端代码完全一样 —— 这样结论才成立。
 *
 * 2) 大包实验：单次传 2MB，期待 TransactionTooLargeException。
 *
 * 3) 反向回调：注册回调后，服务端每 500ms 主动推一条，界面自己跳。
 */
public class MainActivity extends AppCompatActivity {

    private static final String TAG = "CarDataBusClient";

    private static final ComponentName CORE_SERVICE = new ComponentName(
            "com.chenzy.cardatabus.core",
            "com.chenzy.cardatabus.core.CarDataBusService");

    /** 洪泛次数。两万次足够把 oneway 缓冲堆满，又不会让实验久到令人烦躁。 */
    private static final int FLOOD_COUNT = 20000;

    /** 大包实验的尺寸：2MB，明确越过 binder 的 1MB 事务上限。 */
    private static final int BIG_PAYLOAD_BYTES = 2 * 1024 * 1024;

    private Button mBindButton;
    private Button mUnbindButton;
    private Button mFloodButton;
    private Button mBigButton;
    private Button mCallbackButton;
    private TextView mResultView;

    private boolean mBound;
    private ICarDataBus mRemote;

    /** 回调收到的条数。binder 线程池会并发调用，所以用 Atomic。 */
    private final AtomicInteger mCallbackCount = new AtomicInteger();

    /**
     * 回调实现。注意这个对象的方法运行在 **binder 线程池的线程** 上，
     * 不是主线程 —— 所以任何 UI 更新都必须 post 回主线程。
     * 这里用 runOnUiThread，S4 会换成 RemoteCallbackList 再处理一遍线程问题。
     */
    private final ICarDataBusCallback mCallback = new ICarDataBusCallback.Stub() {
        @Override
        public void onData(int seq, String payload) {
            int count = mCallbackCount.incrementAndGet();
            final String line = "回调 #" + count + "  seq=" + seq + "  payload=" + payload
                    + "  线程=" + Thread.currentThread().getName();
            Log.i(TAG, line);
            runOnUiThread(() -> appendResult(line));
        }
    };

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
        mFloodButton = findViewById(R.id.flood_button);
        mBigButton = findViewById(R.id.big_button);
        mCallbackButton = findViewById(R.id.callback_button);
        mResultView = findViewById(R.id.result_view);

        mResultView.setText(getString(R.string.status_idle, Process.myPid()));
        mBindButton.setOnClickListener(v -> bindToCore());
        mUnbindButton.setOnClickListener(v -> unbindFromCore());
        mFloodButton.setOnClickListener(v -> runFloodExperiment());
        mBigButton.setOnClickListener(v -> runBigPayloadExperiment());
        mCallbackButton.setOnClickListener(v -> toggleCallback());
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
        if (mRemote != null) {
            try {
                mRemote.unregisterCallback(mCallback);
            } catch (RemoteException ignored) {
                // 解绑时回调已经不可达，忽略即可。
            }
        }
        unbindService(mConnection);
        mBound = false;
        mRemote = null;
        mResultView.setText(R.string.status_unbound);
    }

    /**
     * 洪泛实验。
     *
     * 关键：这里测的是「客户端循环发完 N 次 oneway 花了多久」。
     * oneway 的语义是「发出去就不等」，所以如果服务端处理得足够快、缓冲又不溢，
     * 这个循环应该在毫秒级完成；一旦服务端变慢、缓冲堆满，
     * 客户端就会在 transact() 里被阻塞，循环耗时会显著拉长。
     */
    private void runFloodExperiment() {
        if (!mBound || mRemote == null) {
            mResultView.setText(R.string.status_not_bound);
            return;
        }
        // 基线单独 try：缓冲区满的时候，连这个同步读也会抛异常。
        // 不能让它的失败连累整个实验——那正是我们现在要测的现象。
        int before = -1;
        try {
            before = mRemote.getProcessedCount();
        } catch (RemoteException e) {
            Log.w(TAG, "baseline read failed", e);
        }

        // 计数全在本地：sentOk 就是已经发出去的次数。
        // 一旦某次 transact 抛异常，说明前 sentOk 次成功、第 sentOk+1 次失败。
        int sentOk = 0;
        int failAt = -1;
        String failException = "";
        long start = SystemClock.elapsedRealtime();
        for (int i = 0; i < FLOOD_COUNT; i++) {
            try {
                mRemote.flood(i);
                sentOk = i + 1;
            } catch (RemoteException e) {
                failAt = i + 1;
                failException = e.getClass().getSimpleName();
                break;
            }
        }
        long costMs = SystemClock.elapsedRealtime() - start;

        // 失败后等 2 秒再发一次：缓冲是暂时拥塞，还是真的堵死了。
        boolean recovered = false;
        if (sentOk < FLOOD_COUNT) {
            SystemClock.sleep(2000);
            try {
                mRemote.flood(-1);
                recovered = true;
            } catch (RemoteException e) {
                recovered = false;
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("洪泛目标: ").append(FLOOD_COUNT).append(" 次\n");
        sb.append("成功发出: ").append(sentOk).append(" 次\n");
        sb.append("循环耗时: ").append(costMs).append(" ms\n");
        if (failAt > 0) {
            sb.append("失败位置: 第 ").append(failAt).append(" 次\n");
            sb.append("异常类型: ").append(failException).append("\n");
            sb.append("等待 2s 后重发: ").append(recovered ? "成功（拥塞是暂时的）" : "仍失败（堵死）").append("\n");
        } else {
            sb.append("全程无异常\n");
        }
        sb.append("服务端基线已处理: ").append(before < 0 ? "读取失败" : String.valueOf(before));

        String report = sb.toString();
        mResultView.setText(report);
        Log.i(TAG, report);
    }

    /**
     * 大包实验。
     *
     * binder 单次事务有 1MB 上限（跨进程共享的内存池约束）。
     * 传 2MB 应该在 transact() 内部就抛 TransactionTooLargeException，
     * 根本到不了服务端 —— 所以服务端日志里不会出现 echoBytes。
     */
    private void runBigPayloadExperiment() {
        if (!mBound || mRemote == null) {
            mResultView.setText(R.string.status_not_bound);
            return;
        }
        byte[] payload = new byte[BIG_PAYLOAD_BYTES];
        try {
            byte[] echoed = mRemote.echoBytes(payload);
            String report = getString(R.string.big_result_ok,
                    payload.length / 1024, echoed == null ? 0 : echoed.length / 1024);
            mResultView.setText(report);
            Log.i(TAG, report);
        } catch (Exception e) {
            // 这里要抓 Exception 而不是 RemoteException：
            // TransactionTooLargeException 是 RuntimeException 的子类，
            // 只 catch RemoteException 会让它穿过去、把 app 打崩。
            String report = getString(R.string.big_result_fail,
                    payload.length / 1024, e.getClass().getSimpleName());
            mResultView.setText(report);
            Log.e(TAG, "big payload experiment threw", e);
        }
    }

    /** 注册/注销反向回调。 */
    private void toggleCallback() {
        if (!mBound || mRemote == null) {
            mResultView.setText(R.string.status_not_bound);
            return;
        }
        try {
            mCallbackCount.set(0);
            mRemote.registerCallback(mCallback);
            mResultView.setText(R.string.callback_registered);
            Log.i(TAG, "callback registered");
        } catch (RemoteException e) {
            Log.e(TAG, "registerCallback failed", e);
            mResultView.setText(getString(R.string.error_format, e.toString()));
        }
    }

    /** 追加一行而不是覆盖，否则回调刷得太快会只看到最后一条。 */
    private void appendResult(String line) {
        CharSequence old = mResultView.getText();
        String base = old == null ? "" : old.toString();
        // 只留最后 20 行，避免 TextView 无限增长拖慢渲染。
        String[] lines = base.split("\n");
        StringBuilder sb = new StringBuilder();
        int start = Math.max(0, lines.length - 20);
        for (int i = start; i < lines.length; i++) {
            sb.append(lines[i]).append('\n');
        }
        sb.append(line);
        mResultView.setText(sb.toString());
    }

    @Override
    protected void onDestroy() {
        if (mBound) {
            if (mRemote != null) {
                try {
                    mRemote.unregisterCallback(mCallback);
                } catch (RemoteException ignored) {
                }
            }
            unbindService(mConnection);
            mBound = false;
            mRemote = null;
        }
        super.onDestroy();
    }
}