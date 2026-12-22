# Folio 正式桌面的 SurfaceView 对照测试

2026-12-22 在 vivo V2186A（Android 16，1080 × 2400）上测试。120 Hz 下，Edition 打开时的平均呈现帧率从 96.2 提高到 118.6 FPS，5 次打开共出现的长间隔从 48 次降到 2 次。Auto 在本机运行于 60 Hz，仍有偶发的 33 ms 间隔。

[逐次开合记录](folio-surfaceview-vivo.csv)包含每次动作内的全部呈现间隔。下表只统计打开，每行每种模式各 5 次。长间隔指相邻两次桌面更新的呈现时间相差超过 1.5 个刷新周期。

| 刷新率 | 页面 | TextureView FPS | SurfaceView FPS | 长间隔次数，旧 → 新 | 最长间隔 ms，旧 → 新 |
|---|---|---:|---:|---:|---:|
| Auto（60 Hz） | Edition | 55.7 | 58.5 | 8 → 3 | 50.08 → 33.49 |
| Auto（60 Hz） | Index | 58.9 | 59.3 | 2 → 1 | 33.45 → 33.61 |
| 90 Hz | Edition | 85.0 | 88.3 | 9 → 3 | 33.63 → 22.26 |
| 90 Hz | Index | 87.8 | 88.8 | 3 → 2 | 33.46 → 22.37 |
| 120 Hz | Edition | 96.2 | 118.6 | 48 → 2 | 25.07 → 16.70 |
| 120 Hz | Index | 109.1 | 119.1 | 20 → 1 | 25.12 → 16.75 |

## 测试条件

- 基于宿主 `076fce3`，对照包保留原有 TextureView，实验包仅修改 [HomeActivity](../android/app/src/main/kotlin/dev/atelier/launcher/HomeActivity.kt)。两份 arm64 Release 使用开发签名，`libapp.so` 的 SHA-256 一致。正式桌面以显式 Intent 打开，手机默认 Home 保持原设置。
- 使用测试包的动态壁纸并确认跨进程联动。速度 1.25×，前景景深关闭，阴影开启。悬浮按钮可见。先测 TextureView 的 Auto、90、120 Hz，再按相反顺序测 SurfaceView。每组交替打开 Edition、Index 各 5 次，穿插 Today 2 次，每次返回首页。总计 72 次打开和 72 次关闭。
- 结果限定于这台设备和以上条件。没有测量能耗、其他项目或开启景深时的变化。没有调整默认刷新率或动画曲线。

## 统计方法

Perfetto 采集 `android.surfaceflinger.frametimeline` 和 gfx、view、input。在这台设备上，SurfaceView 缺少独立的应用 FrameTimeline 记录。两组均用 SurfaceFlinger 的 `layerDirty` 内容更新找到对应的合成帧，再读取其实际呈现时间。仅统计每组的桌面图层，排除壁纸单独更新和悬浮按钮所在的父窗口。TextureView 三组所得显示帧 token 与直接读取 HomeActivity 应用帧的结果逐一相同。

以下查询用于 SurfaceView。复核 TextureView 时，把图层匹配模式换成 `layerDirty: dev.atelier.launcher%HomeActivity%Content%`。图层名称和跟踪事件取决于系统实现，换机时需要重新核对。

```sql
SELECT DISTINCT d.display_frame_token, d.ts / 1e6 AS start_ms,
       (d.ts + d.dur) / 1e6 AS present_ms
FROM slice s
JOIN ancestor_slice(s.id) a
JOIN actual_frame_timeline_slice d
  ON d.display_frame_token = CAST(substr(a.name, 11) AS INT)
 AND d.layer_name IS NULL
WHERE s.name LIKE 'layerDirty: %SurfaceView%dev.atelier.launcher%HomeActivity%Content%'
  AND a.name GLOB 'composite [0-9]*'
  AND d.dur > 0 AND d.present_type != 'Dropped Frame'
ORDER BY start_ms;
```

按设备输入命令前的 uptime 划分 620 ms 的动作窗口，Edition 打开窗口后移 495 ms 以排除长按等待。按 start_ms 选取帧，对 present_ms 去重后计算相邻间隔。汇总 FPS 为总间隔数除以各次动作的首尾呈现时间差之和，不含两次动作之间的等待。CSV 中的 swaps 为同一窗口内各进程的 eglSwapBuffers 次数。Android 窗口 FrameMetrics 只反映宿主窗口，无法用来推算独立 SurfaceView 的帧率。

## 显示与交互

实机检查了动态壁纸联动、失去联动后的本地场景、Agent 悬浮按钮和面板、系统输入法、Today 添加系统日期小组件、切到其他桌面再返回。vivo 日期组件显示白字，在浅色卡片上的对比度偏低。未验证 Agent 附件截图或其他厂商系统组件。

## 0.2.1 复测

另做一轮对照，两个包均使用 SurfaceView。基线沿用上面的实验包，候选包包含主题 `dd166b7`。先按 60、90、120 Hz 测基线，再按相反顺序测候选包。每组交替打开 Edition 和 Index 各 5 次，穿插 Today 2 次。前 100 ms 从各次动作的首次呈现起算，按长间隔的起点归类，不含输入到首帧的延迟。

| 刷新率 | 页面 | 基线 → 候选 FPS | 长间隔次数 | 其中前 100 ms |
|---|---|---:|---:|---:|
| Auto（60 Hz） | Edition | 58.4 → 58.4 | 3 → 3 | 3 → 3 |
| Auto（60 Hz） | Index | 58.9 → 59.8 | 2 → 0 | 2 → 0 |
| 90 Hz | Edition | 87.8 → 88.3 | 4 → 3 | 2 → 3 |
| 90 Hz | Index | 87.0 → 86.5 | 4 → 5 | 4 → 3 |
| 120 Hz | Edition | 119.5 → 119.1 | 0 → 1 | 0 → 1 |
| 120 Hz | Index | 119.6 → 118.6 | 0 → 2 | 0 → 1 |

Edition 的不透明面板升到约 18% 时已经盖住底部插画。现在遮住后跳过插画合成，反向拖动时及时恢复。固定构图的插画沿用已有绘制结果，Today 改变构图、Index 改变视差或传感器更新时仍会重绘。两个新增测试在改动前均失败，改动后通过。

这些改动减少了重复绘制，但复测没有显示稳定的额外帧率增益。候选包在两页打开时共出现 14 个长间隔，11 个起于前 100 ms。画面开始移动时的负载仍需关注，不能据此把长帧归因于文字淡入。

[轨迹分析工具](../tools/layer_trace.py) 可识别 SurfaceView 和旧版 TextureView。检查拖动时可按实测档位运行 `python tools/layer_trace.py --refresh-hz 90 --startup-ms 100 trace.pftrace`。该命令以触摸按下为起点，对长按打开的 Edition 仍需使用上面的动作窗口。
