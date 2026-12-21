# Folio 主图、双引擎和帧调度实测

## 日用版

正式路径使用双进程、独立 FlutterEngine、v8 同步、ASTC 源纹理和完全遮挡停绘。保留现有 Canvas、景深、阴影和 WebP 回退。已移除同组、双组、透明网格、硬件缓冲试验以及相应构建开关。日用版没有网格裁剪，与下表 K 版存在差异。下面保留不同实验阶段的历史对照。

## vivo 日用版跟进

三星已用日用版完成安装、配对、两角色 ASTC 加载和 Today 开关检查。本节数值只取 vivo V2186A，双进程，OpenGL ES，120 Hz、双角色、景深开启。各版本保持 Kotlin、Flutter 引擎、Manifest、ASTC 资产相同，使用单独的 Dart 入口构建实验包。每版两轮各 24 个动作。测试顺序固定，无法排除缓存、温度及系统调度影响。

| 构建及 arm64 SHA-256 前缀 | Today 打开 P95 ms | 关闭 P95 ms | 关闭超过 24 ms 的动作 | 拖动 fps | PSS 两轮 MiB |
|---|---:|---:|---:|---:|---|
| 日用版 0E6DE82D050E | 8.85 | 8.46 | 0/12 | 111.3 | 698, 698 |
| 面板底色淡出 4B26CF48412E | 8.53 | 8.53 | 2/12 | 109.5 | 680, 685 |
| 返回时被遮挡则跳过通知 1CA9480429EA | 8.49 | 8.47 | 1/12 | 112.3 | 703, 704 |

- 日用版沿用 Today 整组透明度。实验将透明度换为不透明纸色背景上方的同色遮罩，完全遮住时 Offstage。出现 2 次超过 24 ms 的间隔，都在系统 Home 返回时。没有证明稳定收益，未合入。
- 返回时保留壁纸 ticker，在完全遮挡段跳过部分监听通知。返回的 650 ms 内壁纸缓冲可用次数中位数仍为 53 次左右，没有明显减少。未合入。
- 日用版 24 次角色拖动里有 4 次出现超过 24 ms 的间隔，全部发生在 DOWN 后前 150 ms 内选取的第一、第二个桌面呈现帧之间，3 次为 165 ms 快甩。松手后前 225 ms 未发现超过 24 ms 的间隔。起手窗口内，4 次长帧手势的壁纸侧 Fence 或 SwapBuffers 等待峰值中位数 43.71 ms，其余 20 次 19.07 ms。这是相关性，不能据此归因给某个着色器或定性为 GPU 饱和。
- 额外对 12 层预乘图像做离线压缩回解。ASTC 8×8 将源纹理从 41.8 MiB 降到 10.4 MiB，最差单通道 RMS 从 1.69 升到 6.05。Ibuki 第 3 层任一通道绝对误差超过 8/255 的像素从 1.92% 增到 12.30%。保留 4×4。没有用 8×8 做真机测试。

本地轨迹在 build/folio-ab，前缀分别为 vdaily、vfade、vwake，第二轮加 2。PSS 取动作结束时三进程读数之和。安装包与实验目录均在忽略的 build 下。

## vivo 起手调度和桌面小图

与上节日用版相同的双进程和设备设置。每个版本采集两轮，每轮 6 次打开 Today、3 次点击关闭、3 次系统 Home 返回、12 次角色切换，横滑时长为 165、290、650 ms。桌面计 HomeActivity 实际呈现，壁纸计缓冲可用，二者不能直接等同。表中长间隔只计手指按下到松开之间超过 24 ms 的相邻帧。PSS 与 Graphics 均为动作结束后取值，两者不能相加。CPU 秒为三进程合计。

| 版本 | 拖动 fps | 桌面 P95 ms | 长间隔 桌面 / 壁纸 | Today 打开 / 关闭 P95 ms | PSS MiB | Graphics MiB | CPU 秒 |
|---|---:|---:|---:|---:|---:|---:|---:|
| 日用版 | 111.3 | 16.70 | 4 / 9 | 8.85 / 8.46 | 698 / 698 | 235 | 21.70 / 21.30 |
| 按下提前启动两侧采样 | 111.6 | 16.70 | 4 / 9 | 8.58 / 8.46 | 707 / 710 | 235 | 21.38 / 21.92 |
| 备用场景移到屏幕外，禁用 Offstage | 111.6 | 16.70 | 4 / 9 | 8.47 / 8.54 | 697 / 696 | 233 | 21.23 / 21.68 |
| 桌面小图 640，打开 Today 切回实时模糊 | 118.3 | 8.43 | 0 / 1 | 8.56 / 8.43 | 688 / 691 | 225 | 20.19 / 19.33 |
| 小图 960，贯穿 Today | 118.4 | 8.43 | 0 / 0 | 8.82 / 8.58 | 706 / 713 | 261 | 19.27 / 19.50 |
| 小图 640，贯穿 Today | 118.2 | 8.43 | 1 / 0 | 8.48 / 8.48 | 695 / 698 | 236 | 20.32 / 19.91 |
| 小图 640，调整模糊半径，正式入口 | 117.9 | 8.44 | 0 / 1 | 8.64 / 8.43 | 698 / 698 | 235 | 19.93 / 20.03 |

正式入口 APK 前缀 DAA0654F41DF。拖动时桌面超过 12.5 ms 的间隔从 56/855 降到 13/921，超过 24 ms 的从 4/855 降为 0/921。壁纸缓冲超过 24 ms 的从 9/916 降为 1/961。按下后前 150 ms 窗口内的桌面 P95 从 16.75 降到 8.50 ms。松手后前 225 ms 的桌面 P95 从 16.72 降到 8.64 ms。两个窗口以外仍可能有间隔，包括一次 290 ms 滑动动作统计窗口最后的 125.69 ms，无法仅凭这个间隔区分动画停下或实际卡顿。

使用 vivo 静止截图，对比同角色实时模糊。未校正的 640 方案中，Botan 的 Today 上方区域（全宽，纵向 92 至 1136 像素，不含下界）任一 RGB 通道绝对差超过 8/255 的像素占 50.1%。离屏模糊半径乘以 1.75 后降到 3.04%，Ibuki 为 0.47%。桌面左下区域分别为 1.79%、0.23%。该系数为实测选取，不能保证其他设备上画面完全一致。

正式入口第 1 轮首次打开 Today 时出现 150.55 ms 的呈现间隔，同时桌面 Wait 3D Fence 约 149.5 ms，eglSwapBuffers 约 143.8 ms，存在重叠，不能相加或认定具体着色器是原因。覆盖安装相同包再测 6 次开关（vtunedfirst，不计入主表），首次打开最长间隔 16.61 ms，第二次 25.01 ms，其余均低于 17 ms，未复现同等幅度的停顿。下一步适合针对首次打开单独重复冷启动采样，区分 GPU 队列和首次绘制开销。

提前采样使用原有 FramePump。DOWN 后壁纸第一次缓冲可用的中位时间从 28.9 ms 提前到 15.1 ms，但首个缓冲可能仍是静止画面，不能当作手指到显示的延迟。两侧起手长间隔都没减少，Today 还有 3 次动作出现长间隔。让备用角色常驻屏幕外也没改善起手，未保留这两项。

左下小图与 Today 顶图共用同一个 River(detail: true)。原来每次栅格化都要对 Ibuki 的一层或 Botan 的三层执行模糊。将模糊从最终绘制移到静态图像缓存，保持前景、透视、位移、亮度和主图不变。主图和小图共用原来的缓存生命周期，近焦关闭 3 秒回收，内存压力下立即回收。每张小图模糊层为 640×640 RGBA8，两角色 4 层约 6.25 MiB，实际进程占用还受临时渲染目标和驱动缓存影响。

测量用同一工作区，包含尚未暂存的面板和小组件代码。日用版是三星已安装的版本，本组新结果仅来自 vivo。没有验证移动中的传感器输入、三星 GPU 或省电状态，不能外推。仅在开启景深时生效。

```powershell
python tools/layer_trace.py --startup-ms 150 build/folio-ab/vtuned.pftrace build/folio-ab/vtuned2.pftrace
```

轨迹依次为 vdaily、vlead、vretain、vdetail、vsteady、vcompact、vtuned，第二轮加 2。前五个候选使用独立 Dart 入口，最后一版为正式入口。轨迹和 APK 只保留在本机 build 下。

## 历史选型

- 优先保留 ASTC 和遮挡停绘。G 到 H 的 Graphics 在三星降低约 175 MiB，vivo 降低约 188 MiB。H 到 J 打开 Today 时壁纸提交减少约六成。裁剪保留独立开关，不把提交减少归给裁剪。
- 三星选 K。与 J 相比，拖动相同，关闭 Today 超过 12.5 ms 的帧间隔由 35/611 降到 17/629。总代价约多 50 MiB PSS。L 在关闭时也表现较好，样本有限。K 保留进程隔离，后续高风险 GPU 实验仍应在运行器做。
- vivo 选 J。与 K 相比，PSS 少约 88 MiB，拖动超过 12.5 ms 的间隔从 55/863 降到 30/897。代价是关闭 Today 从 14/615 增至 32/605。L 没有取得相同的拖动收益。vivo 仍未锁住 120 fps。此选择优先滑动与内存，若只关心关闭 Today，K 更快。
- 同进程双组 L 是对照实验。FlutterEngineGroup 不提供只共享图形上下文、再为每个引擎指定独立光栅线程的 Android 公共选项。下一步应优先降低关闭时两层同时渲染的负载，重点测量 Today 小图的逐帧模糊、封面透明过渡和主图重新显露重叠的阶段。

## 两机结果

| 手机 | 构建 | PSS 两轮 MiB | Graphics 两轮 MiB | CPU 两轮 s | 打开壁纸帧 | 打开 / 关闭 P95 ms | 拖动 fps / P95 ms | 松手 fps |
|---|---|---|---|---|---|---|---|---|
| 三星 | D | 1145, 1146 | 928, 931 | 12.37, 13.42 | 54 | 8.33 / 8.33 | 119.5 / 8.33 | 120.0 |
| 三星 | G | 1088, 1085 | 906, 906 | 12.24, 12.29 | 52 | 8.33 / 12.50 | 119.1 / 8.33 | 120.0 |
| 三星 | H | 1132, 908 | 730, 731 | 11.53, 12.62 | 57.5 | 8.33 / 12.50 | 119.9 / 8.33 | 120.0 |
| 三星 | J | 919, 924 | 736, 740 | 11.99, 11.95 | 21 | 8.33 / 16.67 | 119.9 / 8.33 | 120.0 |
| 三星 | K | 969, 973 | 750, 754 | 12.59, 13.17 | 21 | 8.33 / 8.33 | 119.9 / 8.33 | 120.0 |
| 三星 | L* | 1155, 949 | 727, 727 | 13.66, 11.97 | 21 | 8.33 / 8.33 | 120.0 / 8.33 | 120.0 |
| vivo | D | 882, 883 | 423, 422 | 23.18, 23.42 | 53 | 8.47 / 8.47 | 110.7 / 16.72 | 111.0 |
| vivo | G | 785, 785 | 390, 390 | 20.08, 19.34 | 53 | 16.67 / 8.87 | 114.7 / 8.64 | 117.7 |
| vivo | H | 595, 596 | 202, 202 | 20.09, 18.88 | 53 | 8.51 / 16.72 | 113.5 / 16.68 | 117.9 |
| vivo | J | 599, 599 | 200, 200 | 17.85, 18.00 | 21 | 8.74 / 16.66 | 115.7 / 8.54 | 117.4 |
| vivo | K | 683, 690 | 227, 227 | 21.75, 20.79 | 20 | 8.70 / 8.45 | 111.6 / 16.71 | 112.7 |
| vivo | L | 644, 653 | 211, 220 | 19.57, 19.16 | 21 | 16.71 / 16.72 | 113.3 / 15.63 | 107.2 |

D 是已带 v8 同步的双进程 WebP 对照。G 只改为同进程同组，H 在 G 上改用 ASTC。J 在 H 上增加透明裁剪与停绘。K 与 L 保持 J 的画面和调度，分别改回独立进程、改用同进程两个组。打开壁纸帧一列为触发 Today 后 650 ms 内壁纸缓冲可用次数的中位数。

三星 L 的第二轮轨迹覆盖了约 2.5 MB 数据，进程映射缺失。表中该行只使用第一轮的帧指标，PSS 与 CPU 来自独立采样，保留两轮。CSV 排除该轮。三星 L 第一轮 12 次拖动期间没有超过 24 ms 的间隔，计入松手后 435 ms 时有 7 次动作出现长间隔。不能把短窗口的 120 fps 理解成全程无卡顿。

## 线程与帧预算

[Android 端 FlutterEngineGroup](https://github.com/flutter/flutter/blob/main/engine/src/flutter/shell/platform/android/io/flutter/embedding/engine/FlutterEngineGroup.java#L143-L166) 在已有存活引擎时调用 spawn。[AndroidShellHolder](https://github.com/flutter/flutter/blob/main/engine/src/flutter/shell/platform/android/android_shell_holder.cc#L204-L261) 复用 AndroidContext 和 thread_host。[Shell::Spawn](https://github.com/flutter/flutter/blob/main/engine/src/flutter/shell/common/shell.cc#L646-L669) 将已有 task_runners_ 传给新 Shell。各引擎有自己的场景和 Rasterizer，但相应的光栅任务排在同一条线程上。Android 主线程、光栅线程和 GPU 之间仍然可以流水执行。

L 的两个组各自新建一个 FlutterEngine。这样可以固定入口、插件注册和 Surface 接入方式，单独比较共享 spawn 路径与独立初始化路径。两个空组不会共享彼此的渲染上下文。只运行一个桌面和一个壁纸时可以直接用两个独立的 FlutterEngine，组本身不提供额外节省。同进程的第二个引擎会复用 [Dart VM](https://api.flutter.dev/javadoc/io/flutter/embedding/engine/FlutterEngine.html)，仍有自己的 isolate。此对照同时改变了线程和图形资源复用，无法只归因于线程。

对两路 dequeueBuffer 事件按 PID 和 TID 分组，忽略 Android 最终的 VRI 合成。用以下命令核查实际提交线程。

```powershell
python tools/layer_trace.py --threads build/folio-ab/sjmatch.pftrace build/folio-ab/sk120.pftrace build/folio-ab/sl120.pftrace
```

| 首轮 | Home PID/TID | 壁纸 PID/TID |
|---|---|---|
| 三星 J | 28861/28889 | 28861/28889 |
| 三星 K | 591/672 | 768/786 |
| 三星 L | 6973/7095 | 6973/7159 |
| vivo J | 5973/6043 | 5973/6043 |
| vivo K | 9689/9824 | 9820/10386 |
| vivo L | 13501/13554 | 13501/13736 |

三星 J 第一次 Home 键关闭 Today 的轨迹里，命令后约 221.68 ms 开始桌面取缓冲，223.53 ms 进入 QueuePresentKHR，占用 3.88 ms。227.46 ms 才轮到壁纸取缓冲，227.67 ms 进入 QueuePresentKHR，占用 4.17 ms。下一次桌面取缓冲在 231.90 ms。这一段在同一条线程上历时 10.22 ms，超过 120 Hz 的 8.33 ms 间隔。这是一次排队实例，其中包含等待时间，不能当成 GPU 执行时间，也不能证明所有长帧都由共享线程引起。

## 测量口径

- Samsung SM-S9480 走 Impeller Vulkan，vivo V2186A 走 Impeller OpenGL ES。三星桌面 Auto、暂时关闭系统省电，vivo 桌面请求 120 Hz，打开景深和左滑切换。两机的分辨率、系统策略和图形驱动不同，只做同机对照。
- 一行合并两轮 Release，每轮从 Ibuki 开始，依次打开 Today 6 次、触控关闭 3 次、Home 键关闭 3 次、角色左滑 12 次，拖动 165、290、650 ms 各 4 次。J 还用 Botan 起步补测两轮，单列在 CSV。J 的 Ibuki 轮次已经预热，未做随机交错冷启动。不同轮次的后台工作、缓存和设备状态会影响结果。
- 帧间隔来自 SurfaceFlinger FrameTimeline，按 HomeActivity 实际呈现时间去重，剔除 Dropped Frame 记录。Today 按输入命令起始后 650 ms 窗口合并帧间隔。拖动按 DOWN 至 UP，松手取前 225 ms。壁纸统计 onFrameAvailable，代表缓冲可用，不能证明两层在同一个 vsync 呈现。长间隔可能包含动画已结束后的静止时间。CPU 为相关进程一轮累计运行秒数，无法直接换算为功耗。
- 内存按动作结束时 dumpsys meminfo 汇总主进程、桌面及独立壁纸进程，单位 MiB。Graphics 已包含在 PSS 内。三星第一轮有时 PSS 短暂升高，J 的 Botan 两轮为 1166 和 923 MiB，Graphics 都约 740 MiB。读数不代表峰值或长期驻留。
- [逐轮数据](folio-gpu-live.csv) 中 close 为触控，key 为 Home 键，swipe 包含松手后 435 ms。本地临时轨迹在 build/folio-ab，设备前缀为 s、v。D 的标签为 sdauto/sdwarm、vd120/vd120b，G 为 sgfast/sgfastb、vg120/vg120b，H 为 h120/h120b，J 为 jmatch/jmatchb 和 j120/j120b，K 为 k120/k120b，L 为 l120/l120b。

## 图形处理

主图的 12 个源文件在打包时先转预乘 alpha，再用 [ASTC](https://github.com/ARM-software/astc-encoder) 4×4 LDR 编码。相同分辨率下，单套原始纹理数据由 RGBA8 的 167.1 MiB 降到 41.8 MiB。编码后逐层回解，最差单通道 RMS 为 1.69/255。有损压缩仍可能影响细线和透明边缘。保留原图后，arm64 APK 从 37.64 MB 增至约 45.66 MB。

`gpu_art.dart` 检查 [Flutter GPU 像素格式](https://github.com/flutter/flutter/blob/main/engine/src/flutter/lib/gpu/lib/src/formats.dart)、ASTC 文件头、尺寸与长度，上传只读采样纹理，通过 `asImage()` 交给原有 Impeller 绘制。格式不支持、加载异常时回退到 WebP。960 像素的小图、动态光影与已有焦外缓存沿用原路径。

压缩后按 alpha 构建 16×16 占用表，四周留 4 像素。按行合并相邻块，一层一次 drawVertices。只对没有模糊和阴影中间图的源图生效。蒙版缺失会走整幅绘制。透明裁剪和停绘一起测试，无法单独归因裁剪的收益。

Today 和搜索遮挡系数达到 1 时，已配对的壁纸停止向外过渡和姿态刷新，桌面继续提供终态或反向信息。反向立即恢复 ticker。未配对、本地降级、角色切换和抽屉不触发这条逻辑。

自定义高斯模糊管线曾在 vivo 运行，在三星启动时出现 SIGSEGV，栈包含 InternalFlutterGpu_CommandBuffer_Submit。系统曾替换主屏壁纸，已重新应用 Folio。无法单凭堆栈归因引擎或驱动。已从交付代码及包中移除自定义渲染提交，不依赖 Dart 异常捕获处理原生崩溃。

## 构建日用版

按仓库 README 执行普通 Flutter 和 Android 构建。预编码的 .astc 文件与 WebP 源图同在 default-project/assets/folio，已由项目的 flutter.assets 目录声明打包。更新源图时，在宿主仓库根目录重新生成并一并更新资源。普通构建无需 Python 编码器。

```powershell
python -m pip install Pillow astc-encoder-py==0.1.12
python tools/folio_textures.py --threads 6
```

加载方式见 [Dart SDK 的 ASTC 说明](../packages/launcher_sdk/SCENE_RUNTIME.md#astc-主图)。手机日志中 FOLIO ASTC loaded 表示该角色第 0 层已取得 ui.Image，fallback 记录具体失败的图层。WebP 也用于 960 像素的局部图。

## 资源边界

[FlutterEngineGroup](https://docs.flutter.dev/add-to-app/multiple-flutters) 的同组路径仅用于上面的历史实验。同一组的两个引擎无法通过公开接口指定各自独立的光栅线程。独立进程保留各自 Dart VM、图像与 Surface。

[HardwareBuffer](https://developer.android.com/ndk/reference/group/a-hardware-buffer) 可以跨进程共享源缓冲。曾编译过的原型仍需各引擎建立 SurfaceProducer 并额外绘制，未接入 Folio，也未做真机共享测试。
