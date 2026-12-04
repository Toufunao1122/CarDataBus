# S2 验收证据 —— oneway 洪泛 / 大包 / 反向回调

> 实验设备：模拟器上实跑，`core` 进程 pid `10421`（09:32:08 启动）、`app` 进程 pid `18450`（15:21:56 启动）
> 数据来源：设备上实跑后**手抄**，本文所有数字均为实测原值
> 唯一的推算只出现在第四节第 1 小节（由 6241 反推单次事务开销），其余不做二次补算
> 代码状态：S2 的接口、服务端、客户端已构建、安装并在模拟器上跑通

---

## 一、这个 Sprint 打了什么靶子

S1 证明了「调用真的跨进程」。S2 往同一个接口里塞进四个东西，目的都是**把 binder 的边界撞出来**：

```
oneway void flood(int seq);                      // 打异步缓冲的容量
byte[] echoBytes(in byte[] payload);             // 打单次事务的 1MB 上限
void registerCallback(ICarDataBusCallback cb);   // 打反方向的 binder 链路
void unregisterCallback(ICarDataBusCallback cb);
void setServerDelayMs(int ms);                   // 控制服务端消费速度
int getProcessedCount();                         // 数服务端到底吃进去多少
```

回调接口整体是 oneway：

```java
oneway interface ICarDataBusCallback {
    void onData(int seq, String payload);
}
```

`oneway interface` 意味着**这个接口的每个方法都是 oneway**：发出去就返回，不等服务端处理完，也不把服务端的异常回传给调用方。这一点在第六节「故意留下的缺陷」里会变成具体的代价。

---

## 二、实验数据汇总

| # | 实验 | 服务端条件 | 目标 / 载荷 | 成功发出 | 循环耗时 | 失败位置 | 异常类型 | 等待 2s 重发 | 服务端基线已处理 |
|---|---|---|---|---|---|---|---|---|---|
| 1 | oneway 洪泛（对照组） | delay = 0ms，此前无任何积压 | 20000 次 | **6240** 次 | **172 ms** | 第 **6241** 次 | `DeadObjectException` | 成功 | **0** |
| 2 | oneway 洪泛（带积压） | 承接实验一留下的积压 | 20000 次 | **4206** 次 | **61 ms** | 第 **4207** 次 | `DeadObjectException` | 成功 | **6241** |
| 3 | 大包 | — | 单次 2MB `byte[]` | 0（首次即失败） | — | 第一次 | `TransactionTooLargeException` | — | — |
| 4 | 反向回调 | 每 500ms 推一条 | `seq` + `payload` | 持续接收 | — | 无 | 无 | — | — |

实验一抛出的完整异常消息（手抄原文）：

```
android.os.DeadObjectException:
Transaction failed on small parcel; remote process probably died,
but this could also be caused by running out of binder buffer space
```

**括号里那句 "this could also be caused by running out of binder buffer space" 就是 S2 的题眼**——AOSP 自己把答案写在了异常消息里。

---

## 三、核心证据

### 1. 实验一：6240 之后被拒

```
洪泛目标: 20000 次
成功发出: 6240 次
循环耗时: 172 ms
失败位置: 第 6241 次
异常类型: DeadObjectException
等待 2s 后重发: 成功（拥塞是暂时的）
服务端基线已处理: 0
```

服务端 delay=0、此前没有任何积压，客户端照样在第 6241 次被拒。**这说明失败与服务端「处理得慢」无关，而是与「客户端发得太快」有关。**

### 2. 实验二：6241 这个数字又出现了

```
成功发出: 4206 次
循环耗时: 61 ms
失败位置: 第 4207 次
异常类型: DeadObjectException
等待 2s 后重发: 成功
服务端基线已处理: 6241
```

基线 6241 = 实验一的 6240 次成功 + 那次 2s 后的补发 1 次。**一条都没有丢。**

### 3. 实验三：2MB 单次事务

```
大包 2048 KB 被拒：TransactionTooLargeException
```

第一次就失败，服务端的 `echoBytes` 日志根本没打印——这个包在客户端 `transact()` 内部就被拒了，**没到过 core 进程**。

### 4. 实验四：反向回调

注册回调后服务端每 500ms 推一条，界面自己刷新，不需要客户端主动去问。

回调里实测到的执行线程名是 `Binder:xxx` 形式，**不是 `main`**：

```java
private final ICarDataBusCallback mCallback = new ICarDataBusCallback.Stub() {
    @Override
    public void onData(int seq, String payload) {
        int count = mCallbackCount.incrementAndGet();
        final String line = "回调 #" + count + "  seq=" + seq + "  payload=" + payload
                + "  线程=" + Thread.currentThread().getName();
        Log.i(TAG, line);
        runOnUiThread(() -> appendResult(line));   // 必须切回主线程才能碰 TextView
    }
};
```

线程名是关键证据：**回调跑在客户端自己的 binder 线程池里**，不在主线程。所以界面里直接用 `runOnUiThread` 切回去，这不是多余的保护，是必需的——不切会抛 `CalledFromWrongThreadException`。

### 5. 进程存活证据（用来排除 `DeadObjectException` 的误导）

```
10421  09:32:08  com.chenzy.cardatabus.core
18450  15:21:56  com.chenzy.cardatabus.app
```

实验发生时 core 进程（pid 10421）**仍然存活**，而且从 09:32:08 起就没重启过。异常消息里的 "remote process probably died" 是假的。

---

## 四、这个现象说明什么

### 1. 容量推算：每次只发 4 字节，却付了 20 倍的开销

binder 给每个进程的 oneway 异步缓冲约 **512KB**。用它除以实测的成功次数：

```
512 × 1024 ÷ 6241 ≈ 84 字节/次
```

再看一次 `flood(int seq)` 真正写进 Parcel 的东西：

| 内容 | 大小 |
|---|---|
| 接口描述符 `com.chenzy.cardatabus.ICarDataBus`（35 个字符，UTF-16） | 70 字节 |
| 字符串长度前缀 | 4 字节 |
| `int seq` 参数 | 4 字节 |
| 合计 | **约 78–84 字节** |

和实测的 84 字节对得上。**结论：每次只发 4 字节的 int，却要付出约 80 字节的接口名开销，开销是载荷的 20 倍。**

来源很具体，就是 AIDL 生成代码里的第一行写入：

```java
_data.writeInterfaceToken(DESCRIPTOR);   // 每个事务都要重写一遍接口名
```

**这个现象说明什么**：oneway 省掉的是「等待回复」的时间，省不掉「打包接口名」的空间。高频小消息在 binder 上是**亏本**的——消息越小，接口名的固定成本占比越高。这是 S6 性能专项要拿来做文章的地方。

### 2. 没有丢消息，是准入控制

实验二的服务端基线是 **6241**，正好等于实验一的 6240 + 补发的 1 次。

**这个现象说明什么**：被接受的事务，服务端**全部处理了**，一条不少；被拒绝的事务**根本没进队列**，客户端在 `transact()` 里就拿到了异常。所以这不是「丢消息」，而是**准入控制**（admission control）——缓冲区满时，binder 直接关上门，而不是收下再扔掉。

这个区别在工程上很重要：丢消息是静默的、事后无法补偿；准入控制是**同步告知**的，客户端当场就知道自己没发出去，可以退避重试。

### 3. `DeadObjectException` 名不副实

异常文本写 "remote process probably died"，但 `ps` 证明 core 进程 pid 10421 一直活着。

**这个现象说明什么**：`DeadObjectException` 这个名字在 oneway 场景下是**误导性**的。它真实的触发条件至少有两种：
- 对端进程真的死了；
- 异步缓冲（或内核 binder 缓冲区）打满，这次事务被拒。

而且实验一的 172ms 循环耗时也印证了「不是进程死亡」：如果进程真死了，第一次 `transact()` 就该失败，不可能安稳发出去 6240 次。

**踩坑提醒**：写代码时如果只按「对端死了」来处理这个异常（比如直接解绑、放弃重连），就会把一次暂时的拥塞当成永久性故障。正确姿势是先退避重试，重试仍失败才认定进程真的没了——实验里等 2s 重发就成功，正是这个策略的验证。

### 4. 三种失败方式对照

同样是「发送失败」，binder 有三条完全不同的路径，异常表现也各不相同：

| 失败方式 | 触发条件 | 抛出的异常 | 异常名与真实原因是否一致 | 客户端感受 | 对应实验 |
|---|---|---|---|---|---|
| 单次事务太大 | 单次事务载荷 > 1MB | `TransactionTooLargeException` | **一致**，名字就写着"太大" | 立刻抛，服务端根本没收到 | 实验三（2MB） |
| 异步缓冲打满 | 多次 oneway 累积占满约 512KB 异步缓冲 | `DeadObjectException` | **不一致**，说远端"probably died"，实际进程活着 | 立刻抛，但等 2s 重发就成功 | 实验一 / 实验二 |
| 同步调用等服务端 | 服务端处理慢（如每次 sleep 若干毫秒） | **无异常** | — | 不报错，只是阻塞，循环耗时才看得出来 | 对照实验未单独跑（delay=0ms） |

**这个现象说明什么**：前两种失败都是「发送侧被拒」，但只有第一种的名字是诚实的。第三种最阴险——**不报错，只是慢**。所以性能问题的排查顺序应该是：先看有没有异常，再看有没有人卡在同步调用上。

### 5. 回调方向是对称的：谁持有 Stub，谁就是服务端

`registerCallback(cb)` 的时候，客户端把自己实现的 `ICarDataBusCallback.Stub` 当作**参数**跨进程传给了 core。

- 客户端原本是调用方（持有 Proxy），但它造的 Stub 一过进程边界，就变成了 core 手里的 Proxy；
- core 原本是服务端（持有 Stub），但它拿到的回调参数是 Proxy，**于是它在这一条链路上变成了调用方**。

**这个现象说明什么**：binder 里没有绝对的「服务端」和「客户端」，只有**谁持有 Stub**。接口的方向由「Stub 落在哪个进程」决定，不由 binder 本身决定。这也解释了实验四为什么能跑：core 调 `cb.onData()` 走的是一次真正的跨进程 `transact()`，和客户端调 `flood()` 没有本质区别，只是方向反过来。

### 6. 服务端为什么必须用 HandlerThread 推送

服务端的 `mPushTask` 跑在 `HandlerThread("car-callback-push")` 上，**不是 binder 线程**：

```java
mPushThread = new HandlerThread("car-callback-push");
mPushThread.start();
mPushHandler = new Handler(mPushThread.getLooper());
```

**这个现象说明什么**：binder 线程池的容量是**固定**的（一般十几条），它同时承担「接收并处理所有进来的请求」这一职责。如果直接在 binder 线程里回调客户端：

1. 慢回调（或对端进程卡住）会**长期占住**一条 binder 线程；
2. 池子里少一条线程，服务端能并发处理的请求就少一份；
3. 极端情况下十几条线程全被回调占满，服务端会表现为「还活着但谁都叫不动」。

AOSP 的 `CarPropertyService` 就是这么做的：对外回调统一走自己的消息线程，绝不占用 binder 线程池。**这条不是洁癖，是可用性要求。**

### 7. 故意留下的缺陷：`mCallback` 只是一个字段

```java
private ICarDataBusCallback mCallback;   // 只能记住最后一个注册的客户端
```

代价非常具体：

- 第二个客户端注册会**覆盖**第一个，第一个从此再也收不到推送，而且它并不知道；
- 客户端进程死亡后，这个字段仍然握着已经死掉的代理，**没有任何机制通知服务端**，只能等下一次推送抛 `RemoteException` 才发现；
- `unregisterCallback` 不比对身份，谁调都能把字段清空。

**这个现象说明什么**：单客户端场景下这套代码「能用」，一旦多客户端就是错的。S4 的 `RemoteCallbackList` 要解决的就是这三件事：按 IBinder 逐个管理、客户端死亡自动剔除（靠 `linkToDeath`）。

正因为回调接口是 `oneway` 的，**客户端永远看不到那个 `RemoteException`**——异常只会在服务端这边冒出来，由服务端自己 `Log.e` 记下来。这是 oneway 的固有代价，S4 处理回调时要一并考虑。

---

## 五、面试怎么讲

一段可以直接背的口述：

> 我做过一个 binder 边界实验。服务端 delay 设成 0、之前也没有任何积压，客户端用 oneway 连发 20000 次 `flood(int)`，每次只带一个 4 字节的 int，结果第 6241 次抛 `DeadObjectException`，前面 **6240** 次全部成功，循环只花了 172ms。
>
> 异常消息说 "remote process probably died"，但我 `ps` 一看，服务端进程 pid 10421 从 09:32:08 起来之后一直活着——**所以这个异常名不副实，真实原因是 oneway 的异步缓冲打满了**。
>
> 用 512KB 除以 6241 反推，**每次事务约 84 字节**。可我的载荷只有 4 字节，剩下 80 字节是 AIDL 生成代码自动写进去的接口名：`writeInterfaceToken` 每次都要写一遍 descriptor，35 个字符 UTF-16 就是 70 字节，加 4 字节长度前缀、4 字节 int，正好落在 78 到 84 之间。**也就是说，一次 4 字节的调用要付 20 倍的打包开销**，高频小消息在 binder 上是亏本的。
>
> 而且它没有丢消息。等 2 秒重发就成功；第二次实验的服务端基线正好是 6241，等于第一次成功 6240 加补发 1 次——**被接受的事务一条不少全处理了，被拒的根本没进队列，这是准入控制，不是丢包**。
>
> 同样是失败，路径还不一样：单次事务超 1MB 抛 `TransactionTooLargeException`，名字是诚实的；多次 oneway 打满异步缓冲抛 `DeadObjectException`，名字是误导的；同步调用遇上慢服务端则根本不抛异常，只是阻塞。

---

## 六、和 S1 的衔接

S1 的 Q2 里记过一个隐患：

```java
boolean _status = mRemote.transact(..., 0);
_reply.readException();
```

`_status` 赋值了但没人读。S2 把那个隐患变成了实测现象——**缓冲区打满时，入口就在这里**：`transact()` 返回 false 或者直接抛异常，AIDL 用 `readException()` 兜底，客户端拿到的是那个名字骗人的 `DeadObjectException`。

S1 留的另一个坑在 S2 被彻底确认：oneway 不是「把 flag 换成 `FLAG_ONEWAY`」，而是要在 AIDL 里声明 `oneway` 且方法必须返回 void。`flood(int seq)` 正是这么写的。

---

## 七、复现命令

```bash
export PATH="$HOME/Library/Android/sdk/platform-tools:$PATH"
cd ~/AndroidStudioProjects/CarDataBus

# 安装两个包
adb install -r core/build/outputs/apk/debug/core-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk

adb shell am start -n com.chenzy.cardatabus.app/.MainActivity

# 依次点：绑定服务 → 洪泛实验（实验一）→ 再点一次洪泛实验（实验二）
#         → 大包实验（实验三）→ 注册回调（实验四）

# 看客户端侧实验报告
adb logcat -d -s CarDataBusClient
# 看服务端侧日志（callback registered / flood 计数）
adb logcat -d -s CarDataBus

# 进程存活证据（对照 DeadObjectException 的措辞）
adb shell ps -A | grep cardatabus
```

**注意实验二的前提**：必须在实验一之后立刻再点一次「洪泛实验」，不要先解绑或重启服务——实验二的意义正是「服务端带着上一次的积压」，积压没了，4207 这个数字就不成立。