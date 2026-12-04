package com.chenzy.cardatabus;

import com.chenzy.cardatabus.ICarDataBusCallback;

interface ICarDataBus {
    int getServerPid();
    String getServerTag();

    // 洪泛实验：oneway 必须返回 void，这是 AIDL 的硬性语法
    oneway void flood(int seq);

    // 大包实验：撞 1MB 事务上限
    byte[] echoBytes(in byte[] payload);

    // 反向回调
    void registerCallback(ICarDataBusCallback cb);
    void unregisterCallback(ICarDataBusCallback cb);

    // 慢消费者模拟：服务端每次处理 flood 时有意 sleep 若干毫秒
    void setServerDelayMs(int ms);

    // 统计：已处理的 flood 次数，用于验证服务端真的收到了
    int getProcessedCount();
}