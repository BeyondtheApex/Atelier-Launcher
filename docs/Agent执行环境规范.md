# Agent 执行环境

主 App 负责工具授权、模型调用、控制面板和资源展示。从 App 在自己的 Android UID 下编译和执行 Dart，通过双包协议 69 暴露会话目录和 Binder 句柄。

## Agent 使用流程

1. 在管理聊天中启用相应的 Dart 工具。不选项目时，直接向 `dart.start` 传带 `main` 的 `source`。传入 `path` 时，先授权项目编辑范围，使用相对于项目根的 Dart 路径，例如 `tool/check.dart`。多个已授权项目使用 `targetProject` 选择目标。
2. 默认 `mode: "console"`。传 `arguments` 为程序提供参数，保存返回的 `run`。需要安全重试启动时，复用同一个 `requestId` 和同一组参数。去重有效期与该运行记录的保留时间相同。
3. 用 `dart.read(run, cursor)` 读取状态、输出事件和退出码。持续读取返回的游标直到 `more` 为假。环形缓冲丢弃了请求游标之前的事件时返回 `lost`。控制台进入 `running` 后可用 `dart.input` 发送原始文本和 EOF。stdout、stderr、已接受的 stdin 分流显示。
4. 需要 Flutter 画面时传 `mode: "render"`。首帧就绪后进入 `running`。用 `dart.capture` 获取 720 × 960 PNG，启用模型图片输入的聊天可接收图像。用 `dart.reload` 热重载同一入口，传入新源码，或在使用项目路径启动时省略源码以重新读取该入口。其他源文件和资源使用启动时的快照，更新它们需要开启新会话。渲染会话支持输出，支持截图、保存、录制与热重载。
5. `dart.list` 可重新找到当前调用方在所选范围内的句柄，`dart.cancel` 可停止指定运行。代码要长期留在项目中时，通过项目编辑工具保存，再用 `path` 启动。程序在运行目录创建的文件随该会话清理。

## Flutter 界面自动化

管理聊天与 Launcher Link 提供 `ui.targets`、`ui.control`、`ui.media` 和 `ui.script`。在管理聊天里选择可编辑项目，打开模型的工具和源码权限，并勾选对应工具。使用脚本时还要打开日志权限和 `dart.start`、`dart.read`、`dart.cancel`、`ui.control`。已有会话保留原工具清单。

运行器在构建目录生成入口库。项目原文件、入口 URI 和热重载路径保持独立。更新运行器后重新启动 JIT 或重新构建 AOT。用 `ui.targets` 获取本项目的 session、mode 和 target。连接电脑时仅列出已共享项目的预览。手机管理聊天还能选择已重新构建并运行的自定义正式桌面。预览重启时重新查询，不把旧节点或旧会话用于新实例。

每次 `ui.control` 都传入 `session` 和 `action`。以下操作展示如何测试搜索框。

```json
{"session":"<session>","action":"inspect","role":"textField"}
{"session":"<session>","action":"setText","label":"搜索","text":"天气"}
{"session":"<session>","action":"tap","label":"确认"}
{"session":"<session>","action":"wait","contains":"天气","timeoutMs":5000}
```

- 默认读 Flutter 语义树。按 id、identifier、label、role、value、checked、enabled、selected、focused 筛选，contains 搜索文字、值和提示，supports 匹配动作。within 限制祖先节点。多个条件同时生效。重名时返回 ambiguous 和候选项，检查后用 id 或从 0 开始的 index 指定。start 接上次的 next，limit 最大 100。
- 动作包括 tap、longPress、setText、setSelection、focus、scrollUp、scrollDown、scrollLeft、scrollRight、increase、decrease、expand、collapse、showOnScreen 和 dismiss。以节点 actions 为准。setText 可先聚焦标准输入框。setSelection 传 base 和 extent。back 尝试弹出可返回的 Flutter 路由。dispatched 表示已发送动作，用 wait 或 inspect 检查业务结果。wait 最长 15 秒，absent 为 true 时等待匹配项消失。
- tree 设为 elements 可按 type、key 和文本查找组件，showOnScreen 使已构建的组件进入视口。通过 supports=scrollTo 查找滚动容器，用 scrollTo 与 offset 跳转。懒加载列表需先滚动再查找。节点 ID 在重建或释放后可能失效。密码节点不返回语义值。自绘区域、原生视图内部和未构建的项目可能缺少语义动作。

`ui.script` 的 source 填 Dart 语句，宿主提供 main 和同步的 app 对象。使用返回的 run 调用 dart.read，跟随 cursor 直至终态并读完 more。可以用 dart.cancel 结束。示例代码如下。

```dart
app.enterText('搜索', '天气');
app.tap('确认');
app.wait('加载中', absent: true);
final result = app.call({'action':'wait','contains':'天气'});
print(result['count']);
```

自定义工具用项目的 launcher.json 声明 agent.registerTool 和 agent.unregisterTool，再通过 LauncherAgentTools.register 注册。管理聊天需要勾选对应工具。电脑用 dart.catalog 查询，检查 session、id 和 version，再使用 dart.invoke 或脚本中的 `app.invoke(id, version, arguments)`。脚本只能调用同一项目、同一运行实例的工具。注册工具不要求项目拥有模型调用权限。

脚本通过运行器的控制台子进程运行。ui.script 专用通道占用标准输入，脚本中请用 print 输出验证结果。标准输入输出会进入 dart.read 的运行记录。普通 dart.start 没有界面操作通道。控制代码不会在目标实例中求值脚本源码。运行器进程共享 Android UID，进程隔离不提供独立文件权限。

## 图片和视频导出

在项目菜单打开「渲染与录制」，点缩略图可查看原图或播放录制视频。「保存到系统」会复制原文件，保留项目内的版本。点缩略图或预览页右上角的垃圾桶并确认，即可永久删除项目中的单个文件。已导出到系统的副本会保留。

两种接口都先把文件写进所操作项目的工作目录。PNG 放在 `renders/images/`，MP4 放在 `renders/videos/`。返回值 `file` 是项目相对路径。文件名由可选的 `name` 和随机后缀组成。录制过程中如果工作区被替换，保存会失败。内置只读桌面和无项目脚本使用应用文件目录下各自的子目录，返回绝对路径。只有显式传入 `gallery: true` 才会另存副本，Android 10 及以上写入相册的 LauncherStudio 目录。副本失败时检查 `galleryError`，项目文件仍保留。

- `ui.media` 使用 `ui.targets` 返回的 `session`。手机管理聊天能选择正式桌面和预览，Launcher Link 仅能选择预览。内置桌面的源码只读，已授权的自动化脚本可以操作和采集正在运行的实例。录制时可以用 `events` 在指定帧采集前触发控件动作，需要额外授权 `ui.control`。有事件时默认使用 `clock: 'fixed'`，无事件时默认使用 `clock: 'realtime'`。
- `dart.media` 使用 `dart.start` 在 render 模式返回的 `run`。等待状态为 running。自定义步长 `stepUs` 只在独立渲染进程生效。项目 SDK 调用方可使用 `LauncherDartRun.save`、`record` 和 `recording`，需声明对应的宿主操作。
- `op: "save"` 同步保存整幅 Flutter 画面。可选 `element: {"key":"card"}` 只渲染指定组件，支持组件树的 key、type、id 与从 0 开始的 index。选中组件需已布局并对应 RenderBox。复杂组件建议使用带 ValueKey 的 RepaintBoundary。PNG 保留原有透明度。系统遮罩、原生视图等独立图层不在 Flutter 画面内。scale 范围为 0.1 到 4，默认 1，单帧上限 900 万像素。
- `op: "record"` 返回 job。保持会话运行，用相同 run 或 session 携带 job 和 `op: "status"` 轮询，直到 done、failed 或 cancelled。用 `op: "cancel"` 请求取消。每个实例同时允许一项录制。
- frames 取 2 到 3600，fps 取 1 到 120，默认 30。bitrate 单位为 bit/s，默认 8000000。codec 默认为 hevc，也支持 h264 和 av1。优先尝试系统硬件编码器，初始化失败后按顺序尝试其他可用编码器，包括系统软件编码器。没有兼容编码器会报告失败。MP4 为无声视频，透明区域用 background 指定的 RGB 整数合成，默认黑色。宽高向下取偶数，录制期间请保持尺寸稳定。

整屏截图与录制默认使用 `layer: 'auto'`。正式桌面按项目和显示器匹配，预览按项目和预览组匹配。双层可见时按透明度合成；Launcher 自绘背景时只需 Launcher。录制逐帧检查图层，两个引擎各自推进动画。显式指定 `launcher`、`wallpaper` 或 `composite` 可固定采集范围，缺少指定实例会报错。指定 `element` 或 `key` 时默认只渲染当前实例中的组件，可用单层名称切换实例。事件仍发送到原会话。独立的 Dart 渲染运行器只有自身的组件树。

```dart
print(app.save());
print(app.save(layer: 'wallpaper'));
print(app.save(layer: 'launcher', element: {'key': 'card'}));
print(app.record(frames: 90, fps: 30));
```

在 `ui.script` 中启用 `ui.media` 后，可直接操作和保存当前实例。也可以把完整的参数对象传给 `app.media`，宿主自动绑定 session。

建议用预览录制脚本。固定模式下，参与录制的 Flutter 引擎和 `LayerClock` 使用同一视频时间。第 i 帧先推进到 floor(i × 1000000 / fps) 微秒，再执行事件和采集。实际录制可能更久，期间界面跟着逐帧刷新。结束、失败或取消会恢复正常刷新。旧版目标需要更新 SDK 并重新构建。手动操作可选实时模式，抓图跟不上时，成片里的过渡会缩短。两种模式下系统时间、Timer、传感器和网络都按真实时间运行。等待动画请间隔视频帧，避免在同一帧用 wait 等待动画结束。

从 Folio 首页上滑，在展开动画中反向拖回的示例使用两次独立的单指手势。每个点依次填写相对帧号、横向比例和纵向比例。坐标以目标 Flutter 视图左上角为原点，范围为 0 到 1，与导出尺寸和裁剪无关。首点为第 0 帧按下，之后按递增帧号线性插值，最后一点移动后抬手。中途可加折返点，两次手势不能重叠。直接调用 `ui.media` 时将每次手势写为 `{"frame":5,"drag":[[0,0.5,0.68],[12,0.5,0.51]]}`。拖动只支持固定模式。

```dart
final recording = app.record(frames: 90, fps: 60, clock: 'fixed', events: [
  app.drag(5, [[0, .5, .68], [12, .5, .51]]),
  app.drag(23, [[0, .5, .50], [12, .5, .71]]),
]);
print(recording);
```

```dart
print(app.save(key: 'result', name: 'Before'));
final job = app.record(frames: 48, fps: 24, scale: 0.5, events: [
  {'frame': 4, 'control': {'action': 'tap', 'label': 'Pick', 'index': 1}},
  {'frame': 19, 'control': {'action': 'tap', 'role': 'switch'}},
  {'frame': 34, 'control': {'action': 'tap', 'label': 'Pick', 'index': 0}},
])['job'] as String;
while (true) {
  await Future<void>.delayed(const Duration(milliseconds: 300));
  final status = app.recording(job);
  if (!['queued', 'recording'].contains(status['state'])) {
    print(status);
    break;
  }
}
```

独立渲染时用 `stepUs` 指定每帧推进的微秒数，省略或填 0 时第 i 帧取 floor(i × 1000000 / fps) 微秒。脚本可从新版 launcher_sdk 导入 `LauncherRenderClock`，在 main 内设置 `LauncherRenderClock.callback = (frame, elapsed) { /* 更新动画状态 */ };`。回调从第 0 帧开始，在 Flutter 帧绘制之前执行。请依据 elapsed 更新状态，Timer、网络和 DateTime.now() 仍按真实时间运行。

例如对已就绪的 render 会话 run 执行以下 SDK 调用，播放 2 秒，动画每帧推进 10 毫秒。

```dart
final shot = await run.save(element: {'key': 'card'});
final started = await run.record(
  frames: 60, fps: 30, step: const Duration(milliseconds: 10),
  element: {'key': 'card'}, background: 0xffffff,
);
final status = await run.recording(started['job'] as String);
```

默认竖屏桌面的[录制脚本](examples/folio_recording.dart.txt)使用项目的 FolioHome 和 Motion。对旧版 SDK 项目，将文件内容作为内联 source 传给 `dart.start`，模式为 render。新版 SDK 将脚本里的相对导入改为 `package:launcher_sdk/launcher_sdk.dart`。画面加载后执行 `dart.media`，参数如下，替换 run 为实际句柄。

```json
{"op":"record","run":"RUN_ID","element":{"key":"folio"},"name":"FolioDemo","frames":270,"fps":30,"bitrate":9000000}
```

## 从包运行和容量

- 运行器在启动子进程前登记 UUID、模式、调用方、项目、入口和启动时间。宿主通过签名保护的 IPC 列举所有会话。聊天和项目 SDK 的调用按调用方及项目过滤。
- 无项目内联程序使用随从包发布的依赖。相同从包版本复用同一份缓存，使用中的缓存会保留到会话释放。项目程序使用启动时冻结的项目快照。运行工作目录为从包私有的 `cache/dart-runs/<run>/project`，临时目录位于同一运行树。
- 控制台使用设备编译器生成可执行的 Dart AOT 程序，子进程拥有自己的进程组和标准管道。渲染实验使用增量 Flutter 前端、独立的 Android Service 进程、私有虚拟显示器与 FlutterView。普通预览与实验复用编译器、资源打包和引擎初始化，各自分配进程和调试套接字。
- 全局会话上限默认为 8，允许 1–64。编译排队、编译和运行都占一个名额，调低上限仅影响新启动。初始编译最多两个并行。64 是允许登记的上限，能同时运行多少还取决于系统的内存、进程和显示器配额。每次执行从登记开始最多五分钟。
- 正常结束、主动停止、超时和调用方 Binder 死亡都会触发资源回收。运行器有界保留最近 32 次已结束运行的元数据与输出，按需重新取得句柄。运行器进程异常消失后，下次连接将未完成记录标为 `interrupted`，核对启动标识后清理已登记的残留进程。终态提交前的输出在异常退出时可能丢失。
- 同一从包 UID 下的独立进程、工作目录与句柄提供生命周期和统计归属。Dart I/O 和 FFI 拥有该 UID 的系统权限，同 UID 代码可以访问彼此的文件。进程组终止覆盖仍然属于该组的子进程。

## 管理入口

主 App 的控制面板 → 后台进程显示运行列表和近期历史。点开一项可以看输入输出、发送一行或 EOF、停止会话，或截取渲染画面。右上角菜单 → 进程设置修改上限。从资源管理页可查看活跃会话数量，并逐项查看 PID、PSS 和临时文件占用，再打开该会话。PSS 采样不完整时用 ≥ 标出已测得的下限，全部不可用时显示为 —。共享从包依赖和工具链按从包原有分类计量。
