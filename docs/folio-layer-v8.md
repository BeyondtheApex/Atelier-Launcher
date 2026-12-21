# Folio 双引擎同步 v8 实测

## 使用建议

三星 SM-S9480 维持 Auto。vivo V2186A 的 90 Hz 最稳定，120 Hz 的拖动平均帧率更高，仍有间歇性的丢帧。测试结束后两台均恢复 Auto，不强制修改用户的刷新率。

## 两个引擎怎么合作

- 之前每次手指移动都可能唤醒远端，经过 Dart、平台通道、Binder、对端回调和确认。共享内存消除了传输载荷，通知仍然逐次产生。桌面还会重复通知监听者并检查传感器订阅。
- 桌面把最新坐标立即写入共享内存，同一帧合并本地通知，跳过重复的边界位置。松手逻辑直接读取最新模型，最后一次移动即使尚未绘制也有效。同步缓冲区写入复用同一块内存，异步消息保留独立副本。
- v8 将连续输入标记放入通用会话头。第一条记录唤醒壁纸，读端暂停逐条通知，在 Flutter 构建前读取最新记录。连续三个空帧后恢复通知。动画命令、隐藏和断线立即退出采样。重新订阅会补发一次最新信号，序号过滤重复记录。由此允许手指中途停住，静止时无常驻定时器。
- 松手后按相同的曲线与开机时间轴各自求值。启动和重新可见时校准帧时间。固定录制继续使用录制时钟。二进制通道仍依赖事件，不能关掉通知。接入说明见 [launcher_runtime](../packages/launcher_runtime/README.md) 和 [SDK](../packages/launcher_sdk/SCENE_RUNTIME.md)。
- 桌面和壁纸需一起升级。v8 每条记录 200 B，4 个通用头字段加 21 个业务字段。未添加图片缓存、降低分辨率、删减景深或改变动画曲线。

## 测量

C 是[上一轮的布局复用版本](folio-dual-device.md)。D 是本次 arm64 Release，主包 SHA-256 前缀 F676DD478C32，runner 前缀 8778874C502C。两个设备都通过安装包哈希校验。三星使用无线 ADB，vivo 使用 USB。每种配置取两个完整轮次，各有 6 次打开 Today、6 次关闭和 12 次滑动。双角色和景深均开启，使用 165、290、650 ms 三种模拟滑动。D 共 192 次动作，所有轮次各有 6 次 Today、18 次 Home 收尾日志。C 使用已保存的同条件轨迹，每组取两轮，Auto 取 first、warm 两轮。两组采集时间不同，未随机化。

### 拖动窗口

按输入分发到 HomeActivity 的 DOWN 至 UP 切分。桌面按 FrameTimeline 的实际呈现时间去重，排除 Dropped Frame，再按总间隔数除以总间隔时长计算 fps。松手窗口是 UP 后 225 ms。壁纸只能观察缓冲区交付 onFrameAvailable，不能据此确认两层在同一显示帧合成。帧率不能证明每帧的内容不同或输入延迟缩短。

| 设备 | 拖动 fps C → D | 拖动 P95 ms | 拖动间隔 > 24 ms | 松手 fps | 壁纸交付 fps |
|---|---:|---:|---:|---:|---:|
| 三星 Auto | 104.9 → 119.5 | 16.67 → 8.33 | 1/844 → 0/966 | 120.0 → 120.0 | 113.7 → 120.3 |
| vivo Auto | 63.3 → 63.7 | 16.80 → 16.85 | 9/473 → 13/485 | 67.3 → 68.4 | 63.2 → 64.3 |
| vivo 90 Hz | 84.4 → 89.2 | 22.29 → 11.23 | 2/635 → 0/671 | 89.6 → 89.4 | 85.5 → 86.9 |
| vivo 120 Hz | 97.2 → 110.7 | 16.76 → 16.72 | 13/756 → 1/840 | 114.2 → 111.0 | 106.6 → 112.7 |

vivo 120 Hz 拖动期间超过 12.5 ms 的间隔从 161/756 降至 66/840，松手后却从 26/585 增到 43/565，松手 P95 从 8.94 升到 16.64 ms。壁纸在拖动时的交付 P95 从 16.56 降至 11.12 ms，但超过 24 ms 的交付间隔从 4/867 增至 9/914。仍需检查首帧、松手交接及两层提交时差。

### 整个动作窗口和资源

沿用原测法，开合取操作标记后 650 ms，滑动取操作开始至命令结束后 435 ms。表中每个动作只要出现一次超过 24 ms 的桌面呈现间隔就计一次，可能包含动画结束后的静止。vivo 120 Hz 新版最长的 167 ms 位于一次滑动窗口的最后两个呈现时间之间，保留在统计中。

| 设备 | 打开 Today /12 | 关闭 Today /12 | 滑动 /24 | 新版每轮结束三进程 PSS 合计 MiB |
|---|---:|---:|---:|---:|
| 三星 Auto | 1 → 1 | 1 → 0 | 1 → 1 | 1145、1146 |
| vivo Auto | 1 → 4 | 5 → 7 | 8 → 12 | 877、872 |
| vivo 90 Hz | 0 → 0 | 0 → 0 | 2 → 0 | 884、884 |
| vivo 120 Hz | 1 → 0 | 1 → 1 | 12 → 2 | 882、883 |

vivo 120 Hz 每轮三进程 CPU 时间均值从 22.70 增至 23.30 秒，90 Hz 从 20.74 降至 20.50 秒。CPU 时间是各进程用户态和内核态累计时间之和，不能直接换算为耗电量。PSS 包含桌面、壁纸和主进程，非峰值。C 的 vivo 120 Hz 约 885 MiB，三星 Auto 约 1142 MiB。这轮没有显著降低内存。下一步应单独测图片解码、纹理、离屏图层及备用角色的驻留成本。

### 通信复测

另采集 8 秒 Binder 轨迹，四次 650 ms 左滑，均为 312 条 MOVE。三星在同一设备复装 C 后复测，再装回 D。统计两进程间全部事务，包含确认和控制消息。三星桌面到壁纸从 312 到 12，反向从 312 到 20，双向合计减少 94.9%。vivo 120 Hz 新版也是 12 和 20，未补测旧版 Binder。两台 Release 的自定义 Trace 计数器不可见，以上数值由系统 Binder 轨迹统计。

使用安装了 perfetto Python 包和可用 trace_processor 的环境。帧轨迹启用 android.surfaceflinger.frametimeline 和 linux.ftrace 中的 input、gfx、view。通信轨迹单独启用 input 和 binder_driver。在采集期间操作桌面，结束后拉取轨迹。工具识别单指拖动，同一命令提供多条轨迹时合并帧间隔，通信次数按文件输出。

```sh
adb -s SERIAL shell perfetto -o /data/misc/perfetto-traces/layer.pftrace -t 8s -b 48mb binder_driver input
adb -s SERIAL pull /data/misc/perfetto-traces/layer.pftrace
python tools/layer_trace.py layer.pftrace
python tools/layer_trace.py build/folio-ab/vd120.pftrace build/folio-ab/vd120b.pftrace
```

本机轨迹在 build/folio-ab 和 build/layer-review，清理构建目录会删除。三星 D 的帧轨迹为 sdauto、sdwarm，vivo 为 vdauto、vdwarm、vd90、vd90b、vd120、vd120b。Binder 轨迹为 scbinder、sdbinder、vdbinder。
