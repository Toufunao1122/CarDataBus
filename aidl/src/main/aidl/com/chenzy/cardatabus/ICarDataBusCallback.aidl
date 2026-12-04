package com.chenzy.cardatabus;

// oneway interface：整个接口的所有方法都是 oneway，
// 意味着调用方发出去就返回，不等服务端处理完，也不把远端的异常回传给调用方。
// 这里用它来说明「服务端反向调用客户端」的那条 binder 链路。
oneway interface ICarDataBusCallback {
    void onData(int seq, String payload);
}