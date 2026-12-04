package com.chenzy.cardatabus.core;

import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;

import com.chenzy.cardatabus.ICarDataBus;
import com.chenzy.cardatabus.ICarDataBusCallback;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * S2 服务端：在 S1 的 pid/tag 之上加三样东西——洪泛计数、大包回显、反向回调。
 * 三者都服务于同一个目的：把 binder 的边界（缓冲、事务上限、线程模型）暴露出来。
 */
public class CarDataBusService extends Service {

    private static final String TAG = "CarDataBus";

    /** 推送间隔：500ms 够慢，人眼能看清每一次 tick；又够快，十秒内就能看出规律。 */
    private static final long PUSH_INTERVAL_MS = 500;

    /** flood 的累计处理次数。binder 线程池是多线程的，所以用 AtomicInteger 而不是 int。 */
    private final AtomicInteger mFloodCount = new AtomicInteger();

    /**
     * 每次 flood 的模拟耗时。volatile 是必需的：写它的是 setServerDelayMs 所在的 binder 线程，
     * 读它的是 flood 所在的另一条 binder 线程，没有 volatile 就可能读到旧值，
     * 实验组「唯一的变量是消费者速度」这个前提就不成立了。
     */
    private volatile int mServerDelayMs;

    /**
     * 本 Sprint 故意用朴素字段保存回调，不用 RemoteCallbackList（那是 S4 的课题）。
     * 代价很具体：这里只记得「最后一次注册」的那一个客户端；客户端进程死了以后
     * 这个字段仍然握着已经死掉的代理，只能等到下一次推送抛 RemoteException 才发现。
     */
    private ICarDataBusCallback mCallback;

    /**
     * 推送线程。回调不能占用 binder 线程池：binder 线程池容量固定（一般十几条），
     * 一旦有一条被慢回调占住，服务端能同时处理的请求就少一条。
     */
    private HandlerThread mPushThread;
    private Handler mPushHandler;

    /** 已推送的 seq，只有推送线程会读写，所以不需要同步。 */
    private int mCallbackSeq;

    /**
     * 推送任务。每次执行完把自己重新 post 一次，形成「每 500ms 一次」的循环。
     * mCallback 被清空（注销或服务销毁）时不再重投，这条链自然结束。
     */
    private final Runnable mPushTask = new Runnable() {
        @Override
        public void run() {
            ICarDataBusCallback cb = mCallback;
            if (cb == null) {
                return;
            }
            int seq = mCallbackSeq++;
            try {
                cb.onData(seq, "tick-" + seq);
            } catch (RemoteException e) {
                // 回调接口是 oneway，所以调用方（客户端）永远看不到这个异常，
                // 只能由服务端在这里发现客户端已经死了。
                Log.e(TAG, "callback failed, seq=" + seq + ", client may be dead", e);
            }
            Handler handler = mPushHandler;
            if (handler != null) {
                handler.postDelayed(this, PUSH_INTERVAL_MS);
            }
        }
    };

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

        @Override
        public void flood(int seq) {
            // flood 是 oneway，所以这个方法运行在 binder 线程池的某条线程上。
            // 正因为如此，这里的 sleep 只会拖慢服务端自己，不会让客户端卡在一次远端调用里
            // —— 客户端会不会被拖住，取决于 oneway 缓冲还装不装得下，那正是客户端要测的。
            mFloodCount.incrementAndGet();
            int delay = mServerDelayMs;
            if (delay <= 0) {
                return;
            }
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                // 恢复中断标记：吞掉它会丢掉「被要求停下来」这个信号，上层线程就无法及时退出。
                Thread.currentThread().interrupt();
                Log.w(TAG, "flood sleep interrupted", e);
            }
        }

        @Override
        public byte[] echoBytes(byte[] payload) {
            // 原样返回：目的不是处理数据，而是让这 2MB 真的走一次内核里的 binder 事务。
            // 发送端会先在 1MB 的事务上限处失败，所以这里通常根本收不到调用；
            // 就算收到了，回程同样受 1MB 限制，这条链路不可能「完整」走通。
            Log.i(TAG, "echoBytes called, bytes=" + (payload == null ? 0 : payload.length));
            return payload;
        }

        @Override
        public void registerCallback(ICarDataBusCallback cb) {
            mCallback = cb;
            // 每次注册都从 0 开始，界面上能直观看到「这一次注册后推送了多少条」。
            mCallbackSeq = 0;
            ensurePushThread();
            // 先移除旧任务再投新的：重复点「注册」不应该叠出两条推送链（那样就成了每 250ms 一次）。
            mPushHandler.removeCallbacks(mPushTask);
            mPushHandler.postDelayed(mPushTask, PUSH_INTERVAL_MS);
            Log.i(TAG, "callback registered");
        }

        @Override
        public void unregisterCallback(ICarDataBusCallback cb) {
            // 朴素做法：不比对身份，直接把字段清空。RemoteCallbackList 才会按 IBinder 逐个剔除，
            // 这里只支持「一个客户端、一份回调」。
            mCallback = null;
            if (mPushHandler != null) {
                mPushHandler.removeCallbacks(mPushTask);
            }
            Log.i(TAG, "callback unregistered");
        }

        @Override
        public void setServerDelayMs(int ms) {
            mServerDelayMs = ms;
            Log.i(TAG, "server delay set to " + ms + "ms");
        }

        @Override
        public int getProcessedCount() {
            // 累计值，不提供 reset：客户端要算「本次洪泛」处理了多少，自己前后取差值。
            return mFloodCount.get();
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
        // 服务退出时把推送线程一起收掉，否则 HandlerThread 会一直活着并继续往死掉的客户端推送。
        stopPushThread();
        super.onDestroy();
    }

    /** 用到时再起推送线程：只有真的有人注册回调，才付出这条线程的代价。 */
    private void ensurePushThread() {
        if (mPushThread != null) {
            return;
        }
        mPushThread = new HandlerThread("car-callback-push");
        mPushThread.start();
        mPushHandler = new Handler(mPushThread.getLooper());
    }

    private void stopPushThread() {
        mCallback = null;
        if (mPushHandler != null) {
            mPushHandler.removeCallbacks(mPushTask);
            mPushHandler = null;
        }
        if (mPushThread != null) {
            // quitSafely：已经入队的任务跑完再退，避免线程在最后一次回调里被硬切断。
            mPushThread.quitSafely();
            mPushThread = null;
        }
    }
}