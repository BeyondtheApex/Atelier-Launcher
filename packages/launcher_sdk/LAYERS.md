# 桌面与动态壁纸

共享采样、跨进程定长通道、时钟和功耗控制见[双 Surface 桌面底层 SDK](SCENE_RUNTIME.md)。

在项目根目录的 `launcher.json` 中配置两个并列的输出。省略整个 `targets` 时，旧项目继续使用桌面 `main`。只需要一个目标时保留对应键，项目必须声明至少一个目标。旧 AOT 构建不会因为工作副本后来新增了壁纸就自动获得壁纸入口。

```json
{
  "formatVersion": 1,
  "name": "我的桌面",
  "entry": "lib/main.dart",
  "targets": {"launcher": "main", "wallpaper": "wallpaperMain"},
  "hostApi": 1,
  "capabilities": []
}
```

```dart
import 'package:flutter/widgets.dart';

void main() => runApp(const SizedBox.expand());

@pragma('vm:entry-point')
void wallpaperMain() => runApp(const ColoredBox(color: Color(0xff283c50)));
```

两个入口都在入口库中定义。对于独立壁纸，可只声明 `{"wallpaper":"main"}`。Dart 编译仍需要有效的 main。自定义入口使用顶层无参函数并加上 `@pragma('vm:entry-point')`。业务代码、组件和协议可以拆到其他文件或共享包。桌面需要保留透明区域才能看到下层内容。

## 运行与调试

- 播放按钮优先预览桌面。双目标项目也可以从「单独预览壁纸」开始。工具标题旁有两个固定标签，实心表示显示，半实心表示隐藏，空心表示未加载。进入空标签即可添加同项目或其他支持该目标的项目。
- 「显示」只改变合成和前后台生命周期，至少显示一个目标。「结束预览」释放当前标签的实例，保留另一实例。只加载桌面时由系统提供背景。隐藏层仍占用内存。
- 两个入口共享源码、依赖和同一版本的构建产物。独立进程中的 Dart 堆、静态变量、调试服务和草稿配置分别管理。JIT 可以重载，AOT 固定到选择的构建。正式桌面和系统动态壁纸分别选择审核过的 AOT 版本。系统选择器中的预览与正式桌面隔离。
- 工具先用 `preview.list` 查项目内的目标、模式、显示状态、previewId 和 session。添加时传 `preview.start` 的 target 和同组 previewId。停止或重启时传 mode 和 session。通过 `preview.display` 设置 session 的 visible。JIT 的 `preview.current` 支持按 target、previewId 或 session 过滤。修改共享文件后，对受影响的每个 JIT session 用各自的 loadedRevision 和同一批新文件摘要调用 `preview.reload`，逐个确认 reassembled。隐藏目标仍需更新。
- 在壁纸入口中使用 `LiveWallpaper.current()` 获取可见性、尺寸和密度，监听 `LiveWallpaper.events` 获取状态与触摸。正式 Android 服务还接收系统发送的 offset、zoom，并可调用 `LiveWallpaper.color(argb)` 更新主题色。运行器模拟预览不更改系统设置。正式壁纸支持授权传感器、配置和键值读写，不提供 Activity 相关的宿主调用。

## Dart 通信

把以下声明放进同项目共享文件，或两个项目共同依赖的 Dart 包。协议名包含版本，值用 StandardMessageCodec 支持的类型编码。

```dart
import 'package:launcher_sdk/launcher_sdk.dart';

final scalar = LayerCodec<double>((x) => x, (value) => (value as num).toDouble());
final glow = LayerTopic<double>('example.glow.v1', scalar);
final scale = LayerMethod<double, double>('example.scale.v1', scalar, scalar);
```

桌面可以调用 `await glow.publish(0.75)`，壁纸用 `glow.watch().listen(...)` 订阅并在销毁时取消。publish 保存最新状态供重连同步，emit 只发即时事件。用 `final unbind = scale.handle((value) => value * 2)` 注册请求处理，另一端 `await scale.invoke(2.0)`，销毁时调用 `unbind()`。单条消息上限 64 KiB，缓存最多 64 个状态主题，同时最多 32 个请求，等待响应超时 10 秒。连续数值优先使用 LayerBuffer。

只有同预览组或正式运行的对端能收发数据。对端可以来自不同项目，请校验输入并避免发布敏感数据。用 `LayerIpc.instance.connection` 监听连接，`current()` 读取当前项目和角色。发送不会启动对端，未连接时事件返回 false。

## Android 动态壁纸配色

在壁纸入口初始化或主题改变时调用 `await LiveWallpaper.palette(0xff548489, 0xffcc8599, 0xffe8dfd2)`。参数依次为主色、次色和第三色，后两个可省略。传入 32 位 ARGB。旧宿主会退回 `LiveWallpaper.color(primary)`。Android 8.1 起由壁纸服务的 `onComputeColors` 返回颜色，仅在颜色改变时通知系统。预览 Runner 接受调用，不修改系统主题。系统是否启用动态配色、模糊采样哪个图层由系统界面决定。

01B 使用 `folio01b.camera.v3` 同步路由、姿态插值段和构图参数（17 个 Float64，含目录与搜索共用的分栏比例）。主图、纸色和裁切由壁纸一次绘制，Launcher 等待壁纸首帧后移除本地绘制。插值只更新需要移动的画面。系统选择器和正式运行使用独立连接组。
