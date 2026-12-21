# 双 Surface 桌面底层 SDK 0.1.14

正式桌面、动态壁纸和 Dart 小组件共用宿主提供的采样、时间及数据交换服务。引入 `package:launcher_sdk/launcher_sdk.dart` 即可使用。低频状态、即时事件和请求应答见 [LAYERS.md](LAYERS.md)。项目自行处理手势、可见区域、滤波和绘制。

固定帧录制期间，参与录制的引擎从共同的 CLOCK_BOOTTIME 起点按视频帧推进 `LayerClock.nowNs()`。此时传感器时间戳仍来自真实时钟，不能用两者之差判断样本年龄。录制结束后恢复正常时钟。详见[自动化录制](../../docs/Agent执行环境规范.md)。

## ASTC 主图

导入 `package:launcher_sdk/astc.dart`。桌面与运行器统一配置 Flutter GPU，项目只需在 Flutter assets 中包含预乘 alpha 的 2D ASTC 4×4 LDR 文件。每边长不超过 4096，且为 4 的倍数。加载和绘制只需 Dart，无需 Kotlin 或自定义渲染管线。加载放在绘制循环外。

```dart
import 'dart:ui' as ui;
import 'package:launcher_sdk/astc.dart';

Future<ui.Image> loadLayer(String stem, Future<ui.Image> Function() webp) async {
  try {
    final image = await loadAstcImage('$stem.astc');
    if (image != null) return image;
  } catch (error) {
    // Missing asset, invalid header or failed upload. Retry only this layer.
  }
  return webp();
}
```

不支持 Flutter GPU 或此格式时返回 null。调用方可通过 `Canvas.drawImageRect` 或 `RawImage` 使用返回的图片，在替换或销毁时调用 `image.dispose()`。每个引擎各自拥有图片。此接口只负责加载，WebP 转 ASTC 可在资源制作阶段离线执行。

## 共享传感器

[MotionHub](../../android/app/src/main/kotlin/dev/flutterlauncher/home/MotionHub.kt) 运行在宿主默认进程。每种支持的默认传感器只有一个系统监听，工作线程合并各引擎可见且未暂停的需求。桌面、正式壁纸和使用真实数据的预览经过同一仲裁。模拟预览保持独立。原来的 watch、兼容加速度流和游标接口都在 [MotionSensors](../../android/app/src/main/kotlin/dev/flutterlauncher/home/MotionSensors.kt) 汇合。

在 launcher.json 声明 `sensors.subscribe`。获取目录另声明 `sensors.list`，读取历史另声明 `sensors.events`。状态、调整和关闭只允许使用本引擎已有的句柄。正式壁纸支持这些接口。需要前台窗口的触感和系统操作仍由桌面执行。

```dart
final input = await LauncherSensors.subscribe('android.sensor.gyroscope', hz: 60);
try {
  final status = await input.status();
  if (status['hasSample'] == true) {
    final times = Int64List(64);
    final xyz = Float64List(64 * 3);
    final batch = await input.readInto(times, xyz, stride: 3);
    // 使用 batch.count 条记录，下次传 after: batch.cursor。
  }
  await input.update(hz: 15);
  await input.pause();
  await input.resume();
} finally {
  await input.close();
}
```

- 订阅和状态查询异步完成。connecting 表示正在连接，active 表示已注册，hasSample 表示当前活动阶段收到过数据。用 lastTimestampNs 与 LayerClock.nowNs() 判断年龄，检查 observedHz、periodUs、hardwarePeriodUs、owners 和 reason 区分实收速率、逻辑请求、系统请求及限频原因。模拟源只返回部分字段。
- 每引擎最多 32 个普通句柄，每句柄保留 64 条记录。readInto 复用调用方数组，内部沿用受权限控制的分页路径。watch 暂停释放句柄并在恢复时新建。显式 session.pause 保留游标和历史。订阅方慢时 Binder 只留一个在途样本和最新待发样本。dropped 统计本句柄历史覆盖，硬件未交付及上游合并的样本不进入该计数。
- 系统注册取有效请求中最快的周期，并受硬件、200 Hz 上限、省电与温控约束。省电模式请求约 30 Hz，严重热限制约 15 Hz，实际回调由系统决定。on-change 源按变化交付。屏幕关闭、最后一个需求撤销或客户端死亡时释放相应监听。项目对局部离屏主动 pause。
- 支持设备提供的加速度、线加速度、重力、陀螺仪、磁场、旋转矢量、未校准量、光照、距离、气压、温湿度等。查询 list 的 supported、reportingMode、wakeUp、minDelayUs、maxDelayUs 和 powerMa。不同类型可能共用底层芯片，注册统计以 Android 传感器为单位。

### 视差和倾斜输入

`LauncherSensors.watch('android.sensor.gravity', hz: 30, adaptive: true)` 或 `subscribe` 的同名参数可开启原生静止节流。只有重力和加速度计支持该选项。默认关闭，连续记录、积分和需要完整游标历史的订阅应保持默认。模拟预览按原有脚本产生变化，切回真机时保留订阅策略。

原生层以固定参考向量判断累计变化。重力阈值为 0.015 m/s²，加速度计为 0.04 m/s²。稳定 650 ms 后停止交付样本，静止样本不进入历史，不增加 dropped。低频监听继续探测运动，下一条越过阈值的有效读数会恢复交付。静置时请求至多约 15 Hz，按 15 Hz 估算，首次倾斜可能要等约 67 ms 才被采到，系统实际周期和调度还会影响延迟。不需要倾斜唤醒时仍应 pause 或 close。

同一引擎、同一传感器的活跃订阅全部选择自适应时，MotionHub 在 Binder 前抑制静止样本。混合订阅时，原生引擎端为自适应句柄单独过滤，连续句柄保留原有速率。物理监听按所有引擎的最高有效需求仲裁。调频时先接入新监听再释放旧监听，避免设备重置重力估算。`status()` 中 adaptive 表示订阅策略，reason 可为 idle，hardwarePeriodUs 表示实际请求周期。省电、温控和屏幕状态优先。

## 时钟与端点

LayerIpc.instance.surfaceInfo() 或 LayerBuffer.capabilities() 返回角色、显示器、旋转、刷新率、尺寸、可见性、协议版本和共享内存可用性。正式壁纸与预览的 LiveWallpaper.events 触摸带 uptimeMs、receivedNs 和指针标识。LayerClock.nowNs() 使用 CLOCK_BOOTTIME，与 SensorEvent.timestamp 对齐。LayerClock.calibrate() 返回 uptime 到 BOOTTIME 的 offsetNs 与估算误差，深睡恢复后重新取样。取样跨度在 1 ms 以内时，LayerClock.frameUs(nowUs) 在 Flutter 帧回调阶段将原始帧时间换到开机时钟，供动画插值。固定录制、帧外、时间超前或落后超过 50 ms 时直接使用传入时间。发送时间和包龄始终使用实际时钟。最终合成由 Android 决定，两个独立引擎可能在不同显示帧呈现。

## 定长通道

两个入口使用相同名称、写入角色、长度、容量与传输方式。名称中编码协议版本。下面的字段由项目定义，业务类型无需注册到宿主。

```dart
final buffer = await LayerBuffer.open(
  name: 'myProject.page.v1',
  writer: LayerRole.launcher,
  recordBytes: 8,
  capacity: 16,
  transport: LayerTransport.shared,
);
final values = Float32List(2);
void publish(double position, double speed) {
  values[0] = position;
  values[1] = speed;
  buffer.write(values);
}
void consume() {
  final record = buffer.readInto(values);
  if (record.updated) {
    // 在自己的更新周期内使用 values 和 record.sourceNs。
  }
}
```

桌面调用 publish，壁纸调用 consume。销毁时 await buffer.close()。无对端时写入仍可用。反向传输使用另一个通道，指定 LayerRole.wallpaper。每端最多 32 个通道，名称 1–128 个字符，记录 1–4096 B，容量 1–256 条，单通道载荷最多 256 KiB。通道受 APK、运行组、显示器、角色和项目约束。跨项目要双方通过 peerProject 显式指定对方，传输内容由项目负责。该协议不构成同 UID 原生代码之间的安全边界。

| 操作 | 语义 |
|---|---|
| write(data, sourceNs: ...) | 本地提交完整记录，返回序号。共享映射忙时返回 0。省略时间戳使用本机单调时钟 |
| readInto(target) | 默认读取最新。无记录时保留原数组。after 读取指定游标后的最早可用项，atNs 读取截止时刻之前最新的项，二者互斥 |
| readBatch(bytes, after: ...) | 连续填入记录，返回每项的 epoch、sequence、sourceNs、commitNs、dropped 和 updated。代际变化后从零开始 |
| state 与 connection | offline、online、incompatible、closed。端点断开后清除读侧缓存并解除映射，重连再次协商 |
| changes | 可合并通知。共享模式没有订阅者时无需逐条跨进程通知。写端 notifyHz 可限制通知频率，0 表示无额外限速 |
| setFramePolling(active) | 仅共享读端使用，由一个消费者负责。开启后按帧读取最新值，关闭后恢复通知，写端补发最新记录的可读信号。接收方按序号去重。务必在隐藏、断线、停止采样时关闭 |
| metrics() | 查看 written、deliveries、merged、mergedInDart、inFlight、pending、connected、polling、lastRead 和 shared |

默认 binary 将头与载荷编码到一条二进制记录，发送端合并，接收端确认后再发下一条，历史只包含实际收到的记录。shared 使用 [ASharedMemory](../../android/runner-contract/src/main/cpp/layer_buffer.c) 和 [私有 FFI](lib/src/layer_memory.dart)。建立写映射后限制新映射只读，经 Binder 向匹配端传递描述符。每槽位用原子字和前后版本校验，读取最多两次。Dart 每 isolate 复用一块 4128 B 暂存区，调用方持有独立数组。共享数据不经平台通道逐条转发。选择 shared 前查能力，映射失败或协议不兼容时双方关闭后按相同配置改用 binary。低频状态可继续使用 LayerTopic。

## 验证

跨进程测试应检查采样、降频、时间戳、历史覆盖、同名重开和暂停恢复。以下指标用于跨机型验证。

| 项目 | 建议判据与测法 |
|---|---|
| 共享与停机 | 同一兼容源 1 个系统监听。移除最后需求或熄屏后 250 ms 内注册数归零。所有订阅暂停后观察 60 s，SDK 连续采样、主动帧请求、周期 IPC 均为 0，单列项目自身活动 |
| 双层同步 | 两端绘制同一批次的色条或标记，结合 Perfetto FrameTimeline、SurfaceFlinger 和高速摄像，统计相同变更实际呈现时间差。目标 P95 ≤ 1P，P99 ≤ 2P。引擎回调时间只作定位 |
| 响应与开销 | 交互采样率达到刷新率时，采样到项目读取 P95 ≤ 2P，桌面输入到可见反馈 P95 ≤ 3P。每引擎每帧读取与解码 P95 ≤ 0.5 ms，连续交互超期帧占比 < 1%。低速源另按采样间隔统计 |
| 功耗 | 同机固定亮度和画面，分别测静态、原链路、binary、shared，静置和脚本交互各至少 10 分钟，交替顺序各 3 次，报告中位数与波动。用外部电源计或可用电源轨，辅以 CPU 时间、唤醒、GC、GPU、PSS 和 Binder 次数。静置增量目标落在静态对照重复测量噪声内 |
| 故障与资源 | 模拟慢消费者、断帧、乱序、传感器缺失、温控、拒权、桌面和壁纸分别被杀。100 次显隐与重连后无残留租约、重复动作、持续增长的 fd 或队列。确认旧代际数据不会进入新配置 |
| 覆盖面 | API 26 与 37 回归，ARM64 真机 60 和 120 Hz，覆盖照片与渐变、透明系统壁纸、预览隐藏、系统选择器、锁屏、显示器变化、切换用户与无对端。用模拟源做确定性回放，真机结论单列 |
