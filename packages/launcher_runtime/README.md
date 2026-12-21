# launcher_runtime

这个可选的纯 Dart 包处理 Launcher 宿主接口之间的调用顺序和状态。运行时无外部依赖。项目通过函数和流传入 [launcher_sdk](../launcher_sdk/lib/launcher_sdk.dart) 的接口。SDK 负责宿主通信，项目负责 Flutter 生命周期接入、业务状态、交互和资源管理。

判断是否适合加入本包，可以先问一个问题。去掉 Launcher 宿主，普通 Flutter 应用还会遇到同样的问题吗？如果会，例如解码图片、播放音频、加载模型或优化列表布局，就由应用或现有生态包解决。如果错误来自漏掉宿主调用、重复事件、时序或协议降级，先把最小事件序列写成[测试](test/desktop_test.dart)。

## 接入

默认工程通过 `packages/launcher_runtime` 路径引用本包。其他项目可将本包的 pubspec.yaml 和 lib 放到自己的 packages/launcher_runtime，并在 dependencies 下添加相应的 path 依赖。以下代码假设已导入 `package:launcher_runtime/launcher_runtime.dart` 和 `package:launcher_sdk/launcher_sdk.dart`。

```dart
final home = HomeCoordinator(commit: showHome);
final session = DesktopSession(onVisibility: home.setVisible);
if (LauncherHost.available) {
  session.bindDesktop(
    listen: LauncherHost.listenToDesktop,
    stop: LauncherHost.stopListening,
    onHome: home.request,
    onConfiguration: reloadConfiguration,
  );
}
```

每个桌面引擎绑定一次。将 Flutter 的 resumed、inactive、其余不可见状态分别转发给 session.resume()、session.inactive()、session.hide()。销毁时调用 session.dispose() 和 home.cancel()。项目决定是否在应用启动成功后也调用 home.request()。若提供 animate 回调，动画完成时调用该轮的 finish。手势接管时调用 cancel 并停止动画。隐藏期间 commit 必须能同步提交终态。

## 壁纸和显示模式

壁纸引擎使用 DesktopSession.wallpaper。传入 LiveWallpaper.events 中 state 事件的 arguments 流和 LiveWallpaper.current 查询方法。会话先订阅，再查询，实时事件优先。WallpaperGate 合并可见性、表面首帧和项目内容绘制状态。项目实际绘制后调用 artworkPainted()。可见性、表面或内容变化时调用 update，返回 null 时跳过发送。重连时传 reconnect: true，确保 false 也能送达。旧宿主缺少 frameReady 时按表面可见性降级。没有表面代号时无法识别所有跨代表面的乱序事件。

DisplayPreferences 接收 LauncherDisplay 的 activeMode、supportedModes 和 setPreferredMode 三个方法。项目声明对应的 display 能力并保存 Hz。request 每次按当前分辨率选择模式，0 恢复自动。实际刷新率由系统决定。

## 双引擎通信与断线重连

LayerSession 处理单写入方的定长 Float64List 快照。先用 SessionClock(LayerClock.nowNs) 固定本引擎的时间基准，应用动画统一取 nowUs。两端使用相同的字段数、通道版本和写入角色。传入 LayerIpc.instance.connection 和 openBuffer，然后调用 start，传入当前 connected 和宿主支持的 preferShared。LayerPort 将 SDK 的缓冲区转成读写回调，示例见 [Motion._openBuffer](../../default-project/lib/folio/motion.dart)。

- 写端传 snapshot 和 LayerTopic.emit，状态变化时调用 send。重连重新读取当前快照。共享内存打开失败时尝试二进制缓冲区，缓冲区离线、写入失败或争用时通过普通消息发送。不要给同一快照另开一条无序号的发布路径。
- 读端传 messages、receive 和可选的 valid。每条记录在业务字段前增加四个 Float64，依次为写入方代号、序号、共同时间戳（微秒）和连续输入标志（0 或 1）。单条最多 508 个业务字段。同代重复或过期消息、旧代、非有限数值以及超过 maxAge 的包会被丢弃。默认时限 10 秒。同一设备有共同时间时默认以开机微秒为代号，缺失时使用系统时间。调用方也可注入严格递增的 epoch。
- 没有共同时间时 receive 的第二个参数为 false。此时只比较代号与序号，应用按收到的进度更新。配对状态由项目根据可见性和就绪通知决定。用 onDisconnect 撤销配对，onReconnect 重报就绪，结束时 close。快照适合覆盖状态，单次动作请另走事件通道。

### 连续输入与动画

每个 LayerSession 只承载最新状态。写端传入 `continuous`，在拖动期间返回 true。写端用 FramePump.wake() 合并本地刷新，每次移动立即更新模型并调用 send()，这样松手可以直接取最后的坐标。松手、取消、隐藏和接管时先 stop()，再写入动画段或终态。LayerPort.write 必须同步消费记录，测试或适配器需要保存内容时自行复制。普通异步消息持有独立副本。

读端传入 `frames`，由 Flutter 的 scheduleFrameCallback 和 cancelFrameCallbackWithId 组成。只有共享内存的读端提供 `LayerPort.setPolling`，接到 true 时暂停逐条通知，接到 false 时恢复通知并补发最新序号。读端在首条连续输入到达后逐帧读取，连续三个空帧、终态或断线时停止。在可见性回调调用 setVisible，隐藏时保留控制消息。未提供帧调度器或使用二进制通道时继续按通知读取。固定录制时写端应标记为非连续。

用 metrics() 查看写入次数、普通消息回退次数、通知次数、读取次数、接受次数、采样启动次数、当前采样状态和最近一次接受时的包龄。包龄只表示送达时间，不能代替合成显示时间。

## 传感器采样权与工作资料

SensorLease 接收 LauncherSensors.watch 和 onSample。可见性、配对、采样率变化时调用 update。配对时壁纸让出采样权，断联时可见的壁纸恢复本地订阅。隐藏或频率为零时停采，失败按 sources 顺序降级。项目自行处理滤波和 onReset，销毁调用 close。

ProfileCatalog 通过 start(LauncherHost.appChanges) 监听应用变化。load 加载目录后，profiles 复查工作资料是否已锁定或暂停。查询时资料变化会让旧结果失效并重新加载。hide 仅保留当前用户条目，resume 重新验证，dispose 释放监听。只有旧宿主已过滤不可见资料时才可让 profiles 返回 null。接入见 [app_directory.dart](../../default-project/lib/app_directory.dart)。

在本目录运行 `dart pub get`、`dart test` 和 `dart analyze lib test`。
