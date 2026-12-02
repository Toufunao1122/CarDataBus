# S1 验收证据 —— 双模块骨架 + 进程隔离 + AIDL 首次打通

> 采集时间：2026-12-01 18:56–18:57（CST）
> 设备：`emulator-5554`（`Automotive_1408p_landscape`，API 34 / `android-34-ext9` / arm64-v8a）
> 构建：`BUILD SUCCESSFUL`，AGP 8.13.0 / Gradle 8.13 / JDK 21.0.8 / compileSdk 36 / minSdk 29

---

## 一、验收结论

六条硬指标全部通过。

| # | 验收项 | 结果 |
|---|---|---|
| 1 | 构建通过，两个 APK 产出 | ✅ |
| 2 | 两个包都装上 | ✅ |
| 3 | 双进程隔离 | ✅ app=`10354` / core=`10421` |
| 4 | IPC 打通，pid 不相等 | ✅ |
| 5 | 服务端日志与界面一致 | ✅ `onBind called, pid=10421` |
| 6 | 证据归档 | ✅ 本文件 |

---

## 二、核心证据

### 1. 界面实际输出（UI dump 提取）

```
server tag: core@10421
server pid: 10421
client pid: 10354
✅ 真跨进程
```

**这是 S1 最重要的一行证据**：服务端登录的 pid 与客户端自身 pid 不同，说明这次调用真的走了 Binder，而不是同进程的方法调用。

### 2. 包安装

```
package:com.chenzy.cardatabus.core
package:com.chenzy.cardatabus.app
```

### 3. 双进程

```
10354 com.chenzy.cardatabus.app
10421 com.chenzy.cardatabus.core
```

两个不同 pid，各自独立进程。**注意：进程隔离是包边界给的，不是靠 `android:process` 写出来的。**

### 4. ConnectionRecord（跨包绑定证据）

```
ConnectionRecord{795c907 u10 CR com.chenzy.cardatabus.core/.CarDataBusService:@2286346 flags=0x1}
```

这条来自 `dumpsys activity processes`，挂在 app 进程下。它证明 app 进程确实跨包绑定了 core 进程的服务，而不是同进程内的假象。

`flags=0x1` = `BIND_AUTO_CREATE`。

### 5. 服务端 logcat

```
12-01 18:57:23.690 10421 10421 I CarDataBus: service created, pid=10421
12-01 18:57:23.691 10421 10421 I CarDataBus: onBind called, pid=10421
```

行首第二个字段 `10421` 是**打印日志的进程 pid**，与界面显示的服务端 pid 完全一致。这条日志由 core 进程自己打印，是服务端视角的独立佐证。

### 6. 冷启动耗时（顺带采集，S6 会用）

```
LaunchState: COLD
TotalTime: 1089
```

冷启动 1089ms。这是 S1 阶段的基线值，S6 性能专项会拿它做对比。

---

## 三、期间踩过的坑（真实记录，不是编的）

| 坑 | 现象 | 解法 |
|---|---|---|
| `aidl` 模块与 `core`/`app` 资源引用 | core 模块没有 `res/`，用 `@string/app_name` 会 AAPT 链接失败 | label 用字面量 `"CarDataBus Core"` |
| 首次冷启动查不到 ConnectionRecord | `dumpsys` 第 5 项为空 | 冷启动时尚未绑定，必须先点「绑定服务」再查 |
| `adb` 不在 PATH | `zsh: command not found: adb` | `export PATH="$HOME/Library/Android/sdk/platform-tools:$PATH"` |
| `~/.zshrc` 属主是 root | `permission denied` | 改写入 `~/.zprofile`（属主是 chenzy，登录 shell 会读） |

---

## 四、S1 技术自测（四道题，订正版）

### Q1. `Stub` 继承了谁？为什么它返回给框架就能跨进程调用？

`Stub extends android.os.Binder implements ICarDataBus`。

关键在于：**Stub 对象从未离开 `:core` 进程**。跨进程传的不是对象，是内核 binder 驱动分配的引用（handle）。客户端拿到的是一个 `BinderProxy`，里面只存一个 int 句柄。所以 Proxy 是客户端自己 new 出来的壳，不是服务端对象的副本。

链路：

```
Service.onBind() 返回 Stub 实例
  → AMS 存入 ServiceRecord
  → 客户端 bindService 时经 ApplicationThread 递送
  → 客户端拿到 BinderProxy(handle)
  → asInterface() 包装成 Stub.Proxy
```

### Q2. `mRemote.transact()` 四个参数？第四个换成 `FLAG_ONEWAY` 会怎样？

```java
mRemote.transact(Stub.TRANSACTION_getServerPid, _data, _reply, 0);
```

四个参数：`code`（事务码）、`data`（入参 Parcel）、`reply`（回参 Parcel）、`flags`（同步 / oneway）。

**注意一个认知陷阱**：不能简单"把 0 换成 FLAG_ONEWAY"。AIDL 里声明 `oneway` 后，方法**必须返回 void**；生成代码里 oneway 的第三个参数传 **`null`** 而不是 `_reply`。所以 oneway 是改接口定义，不是换 flag。

行为差异：oneway 时客户端发完包立即返回，不阻塞等回复。这正是 S2 要打的靶子。

**另外，生成代码里有个隐患**：

```java
boolean _status = mRemote.transact(..., 0);
_reply.readException();
```

`_status` 赋值了但没人读。传 `false` 表示服务端未处理（进程已死等）。AIDL 靠 `readException()` 兜底。S2 打满 binder 缓冲时会抛 `TransactionTooLargeException` —— 入口就是这里。

### Q3. `asInterface()` 里 `instanceof` 在防什么？

```java
android.os.IInterface iin = obj.queryLocalInterface(DESCRIPTOR);
if ((iin != null) && (iin instanceof ICarDataBus)) return (ICarDataBus) iin;
return new Stub.Proxy(obj);
```

同进程调用时，`queryLocalInterface` 返回非 null，直接返回对象本身，**不走 Binder**。`instanceof` 防的是 descriptor 撞车（两个不同接口同名）或拿到冒充的本地对象。

### Q4. `onTransact()` 第一行 `enforceInterface()` 删掉会怎样？为什么它外面还有一层 `if`？

`enforceInterface` 做两件事：校验 interface token（确认这个包发给了正确的接口）、推进 Parcel 读指针到业务数据位置（Parcel 顺序读，不推进就读到错位数据）。

但注意它外面包着一层判断：

```java
if (code >= IBinder.FIRST_CALL_TRANSACTION && code <= IBinder.LAST_CALL_TRANSACTION) {
    data.enforceInterface(descriptor);
}
```

`FIRST_CALL_TRANSACTION = 0x00000001`，`LAST = 0x00ffffff`。而框架自己的事务码以 `0x5f`（`_`）开头：`INTERFACE_TRANSACTION = 0x5f4e5446`、`DUMP_TRANSACTION = 0x5f444d50`、`PING_TRANSACTION = 0x5f504e47`。

这些框架事务**不携带 interface token**，必须先排除，否则一调 `dump()` 就抛异常。

**这条对 S5 直接有用**：自己写的 `Service.dump()` 走的正是 `DUMP_TRANSACTION`。

---

## 五、生成的接口文件位置（S2 对读要用）

```
aidl/build/generated/aidl_source_output_dir/debug/out/com/chenzy/cardatabus/ICarDataBus.java
```

---

## 六、复现命令

```bash
export PATH="$HOME/Library/Android/sdk/platform-tools:$PATH"
cd ~/AndroidStudioProjects/CarDataBus

./gradlew assembleDebug installDebug

# 启动 app
adb shell am start -n com.chenzy.cardatabus.app/.MainActivity

# 点「绑定服务」按钮（坐标以实际界面为准）
adb shell input tap 363 225

# 取结果
adb shell uiautomator dump /sdcard/ui.xml && adb shell cat /sdcard/ui.xml | grep result_view
adb shell dumpsys activity processes | grep -i -A2 cardatabus
adb logcat -d -s CarDataBus
```