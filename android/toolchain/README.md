# 设备编译输入

宿主的 Flutter SDK 与编译器绑定在引擎提交 `4d35714800b9266b6693a58e1225ecd7e9e45ed7`。APK 构建时使用与该修订匹配的两种 ABI 的定制预览引擎，平时打开桌面只加载 Release 引擎。更换 Flutter 版本时需成套更新前端、patched SDK、目标生成器和引擎。工具链的 APK 组装规则见[编译器构建脚本](../app/compiler-tools.gradle)。

- Android arm64 的原生 QEMU 依赖、Linux x64 前端和 patched SDK来自[运行时输入](runtime/)。编译器不会下载运行依赖。
- 模拟器使用 Android x86_64 版 QEMU 执行同一前端。预打包的库来自 Termux，锁文件记录每个 Debian 包的版本、原始下载地址、SHA-256 和 ELF 成员到 APK 库名的映射。[输入锁文件](qemu-x64.lock.json)
- 模拟器的 AOT 生成器来自对应 Flutter 提交的官方 Linux x64 工具包。存档包含许可证，SHA-256 为 `c8749fc9e2cb1e23e9b07105ff2b18cbd7840c1e9e35210fa5e72938bd97899d`。[Flutter 工具包](https://storage.googleapis.com/flutter_infra_release/flutter/4d35714800b9266b6693a58e1225ecd7e9e45ed7/android-x64-release/linux-x64.zip)

## JIT 预览缓存

运行器在保存新版本时清理旧安装的缓存，每个项目的每个预览槽位最多保留两个版本。所有项目的内核和资源包缓存合计上限为 512 MiB，超出时优先淘汰最近最少使用的版本。运行中的预览使用独立副本。最近一次源文件快照单独缓存，上限为 64 MiB。

## 准备预览引擎和 ARM64 快照

使用与宿主引擎和 Dart SDK 修订匹配的预览引擎。仓库的 [preview-engines](preview-engines/) 已包含 `arm64-v8a` 和 `x86_64` 版本。对应补丁见 [vm-service-unix.patch](vm-service-unix.patch)。每个目录都需要 `libflutter_preview.so` 和 `build.json`。也可以用 Gradle 属性 `-PpreviewEngineDir=<绝对路径>` 指向两个子目录的父目录。

ARM64 的 JIT 和 AOT 前端共用 Android 原生 `dartaotruntime` 和 `frontend_server_aot.dart.snapshot`。它们来自 Termux 的 `dart_3.14.0_aarch64.deb`，包的 SHA-256 为 `73c3f3dd2363674efbb265e4e187803391f5444b5399bb75ea9c7d1caa5cba47`，SDK 修订为 `fa8c1270c374c1346931583a17c3b7f278d3822d`。Gradle 核验 `android-arm64-frontend.zip`，将两个 ELF 安装到运行器的原生库目录，并将 SDK 许可证打入 APK。离线 Pub 和翻译生成器仍沿用各自的工具链。[上游构建记录](https://github.com/termux/termux-packages/actions/runs/43026949065)

ARM64 AOT 快照使用原生 `android-arm64-snapshot.zip`，应用启动时不加载生成器。重建时使用与预览引擎一致的源码和 GN 输出，读取 `gen_snapshot_product` 的 Android ARM64 构建规则，保留压缩指针设置。替换归档前用真实项目生成 AOT 并加载首帧，然后更新 compiler-tools.gradle 的摘要。不能用默认关闭压缩指针的独立 Dart SDK 生成器。通过 `adb logcat -s RunnerCompiler` 可查看各阶段工具及毫秒数。vivo V2186A 上内置项目副本的无缓存构建耗时由 672 秒降至 39 秒，其中翻译 1.21 秒，前端 20.73 秒，快照 11.99 秒。

宿主构建使用 JDK 21 和 Android SDK 的 CMake 3.22.1。编译器输入由 Gradle 的 verifyCompilerInputs 核对摘要及两个 ABI 的 24 个库名。ARM64 直接从已交接 APK 取对应成员，构建不需要运行实验工程。APK 内 assets/compiler-notices.zip 含两个 ABI 的来源、版本、包摘要和许可文本，以及 Dart、gen_snapshot、glibc 的声明。[输入摘要](compiler-inputs.sha256) · [声明归档生成脚本](package_notices.py)

在 Windows 上同时运行 R8 和模拟器时应留意系统可用提交内存。用 Gradle wrapper 直接构建时，令 JAVA_HOME 指向 JDK 21，设置本机的 GRADLE_USER_HOME，在项目根运行 `android\gradlew.bat -p android :app:assembleRelease -Ptarget-platform=android-x64,android-arm64 -Ptarget=lib/main.dart`。已安装依赖可使用 `--offline`。

## 离线 Pub

设备使用 Dart 3.14.0 官方 Pub CLI 在本地求解直接和传递依赖。宿主首次执行包解析时才安装该工具。要重建随 APK 分发的资源，在项目根目录执行 `python android/toolchain/package_pub.py dart-sdk-linux-x64.zip android/toolchain/offline-pub.zip`。资源包含 SDK 许可证及归属说明，ZIP 的 SHA-256 为 `70df53ed18937f9df791efcb553e46f6b1d30a8e1d21030ae0bc360f6c627274`。[对应引擎的官方 SDK](https://storage.googleapis.com/flutter_infra_release/flutter/4d35714800b9266b6693a58e1225ecd7e9e45ed7/dart-sdk-linux-x64.zip)

## 核验开发签名与外部候选签名

在项目根运行 `android\gradlew.bat -p android :app:verifyLauncherApk --offline -Ptarget-platform=android-x64,android-arm64 -Ptarget=lib/main.dart`。Release 默认输出 `build/app/outputs/apk/release/app-arm64-v8a-release.apk` 与 `app-x86_64-release.apk`，Runner 对应输出到 `build/runner/outputs/apk/release/runner-arm64-v8a-release.apk` 与 `runner-x86_64-release.apk`，不生成通用 APK。默认使用开发签名。签发候选时增加 `-PlauncherSigning=production`，在构建进程环境中提供 `LAUNCHER_KEYSTORE`（密钥库绝对路径）、`LAUNCHER_STORE_PASSWORD`、`LAUNCHER_KEY_ALIAS` 和 `LAUNCHER_KEY_PASSWORD`。缺少任一项时生产模式会终止构建。

核验任务从最终 APK 枚举两个 ABI 的原生库，检查 ELF 机器号、各 PT_LOAD 的最小 16 KiB 对齐与文件偏移、编译器和许可归档，以及实际签名证书。记录位于 `build/app/reports/launcher/release.json`，含 APK、证书、源码指纹、每份源码摘要、引擎修订和库对齐结果。正式签发时将记录中的证书摘要与发布方保存的指纹核对，并用同一 APK 进行迁移和离线构建冒烟。

## 内置原生包与设备调用验证

增加内置插件时按以下顺序操作。[注册清单](plugins/registry.json) · [构建规则](../app/linked-plugins.gradle)

1. 固定上游版本与来源，将 Dart lib、pubspec、LICENSE 及 Android Java 源置于 `plugins/<包名>/`。当前自动打包覆盖 `lib/**`、`pubspec.yaml`、`LICENSE`、`launcher.json`，原生源码目录为 `android/src/main/java`。带额外 Dart 资产、平台接口依赖、Kotlin、资源、Manifest 组件、Gradle 依赖或 JNI 的插件需先接入相应构建输入及离线依赖，再验证两个 ABI。
2. 在 `launcher.json` 列包所需操作。为上游通道提供适配器，转给当前引擎的 ShellGateway；真实平台操作复用上游实现。在 host-api.json 定义新增操作的参数、结果、前台／系统权限与声明要求；为需要系统授权的能力接好 Manifest 和授权引导。适配器负责解绑及释放资源。
3. 在注册清单增加包名、版本、入口、Android 实现、适配器、系统权限、上游方法映射和规范化包摘要。摘要计算为按相对路径排序的文件流，每个文件依次写入 4 字节大端路径长度、UTF-8 路径、8 字节大端内容长度及原始内容，再取 SHA-256。已发布包的内容发生变化时另发新版本。构建会检查上游 pubspec、入口、许可证、能力声明及操作归属。
4. 运行 `:app:verifyLauncherApk :app:lintRelease`。在干净用户中打开“本地包库”和“查看此 APK 的内置能力”，从仅有源码的项目离线导入，JIT 和 AOT 各调用一次上游方法和对应的宿主入口。复验已有项目锁版、无声明拒绝、版本或摘要不匹配的间接依赖、前后台切换和引擎销毁。插件移除后，核对目录和 APK 内 ZIP 同步移除。

`flutter_displaymode` 0.7.0 的 Dart 与 Android Java 取自 [pub.dev 发行归档](https://pub.dev/api/archives/flutter_displaymode-0.7.0.tar.gz)，归档 SHA-256 为 `ecd44b1e902b0073b42ff5b55bf283f38e088270724cdbb7f7065ccf54aa60a8`。上游许可保存在 [LICENSE](plugins/flutter_displaymode/LICENSE)。宿主补充四个显示模式声明，设备离线使用的包包含原版 lib、pubspec、LICENSE 与宿主声明；其不可变内容摘要为 `96ab5de23280e1f38071c03a1a2563c4360b07822e8a5acdcaaa1d5e8dcb0af3`。Gradle 候选核验从成品 APK 的内嵌 ZIP 重新计算同一摘要。Android 类随宿主构建，Home 与预览 Activity 在各自引擎上注册、移除；壳通过上游通道或宿主 SDK 均会检查当前壳声明。SQLite 自有模块的说明随 APK 放在 assets/sqlite-notice.txt。

## 传感器订阅

[launcher_sdk 0.1.14](../../packages/launcher_sdk/SCENE_RUNTIME.md) 提供 `LauncherSensors.list()`、`watch(type, hz: ...)` 和显式的 `subscribe(type, hz: ...)`。壳声明 `sensors.subscribe` 即可使用实时流，声明 `sensors.list` 可查询设备。需要分页读取的工具另声明 `sensors.events`。订阅对象的 `read(after:, limit:)` 返回最新状态、样本列表、下次游标和本次已错过的条数。`close()` 释放句柄。同一引擎最多打开 32 个通用订阅，每个保留最近 64 个样本。原有壳的 `sensors.accelerometer` 三轴流继续可用。[Dart SDK](../../packages/launcher_sdk/lib/src/sensors.dart) · [宿主](../app/src/main/kotlin/dev/atelier/launcher/MotionSensors.kt)

采样使用对应类型的系统默认传感器。目录中可查看各硬件的最短／最长周期、报告模式、分辨率、最大量程、额定功耗和是否默认。通用接口开放运动、方向、光照、温湿度、气压及距离类型；设备列出的其他类型可查看支持状态。连续模式按客户端目标频率分发，同类型的硬件监听采用可见客户端中最快的周期。按变化报告的类型在短时间内多次变化时给慢客户端保留最终值。返回的 `periodUs` 是协商周期，可用单调时间戳 `timestampNs` 测量实际间隔。Activity 暂停移除本端需求，所有端都暂停时注销，此时显式句柄仍可查询 `paused` 状态。

## 按会话检查性能和连接外部 DevTools

编译单独计时，首帧以 Activity 创建至首次 Flutter UI displayed 计时，热返回以返回入口至新 Android 窗口帧完成计时。SDK 0.1.11 支持自定义壳初始化自己的 Flutter binding 后调用 `LauncherMetrics.startFrameTimings()`。已初始化采集的壳返回 Flutter build/raster/total 数据；旧壳可读取 Android 窗口帧，Flutter 样本数为零。系统窗口和 Flutter 的样本分别报告。出后台停止窗口采集，JIT 接受新修订时清空该引擎的帧分布。

用「预览工具 → 调试连接」打开当前 JIT 会话的调试入口。默认地址是 `127.0.0.1`。通过 USB 连接时，执行面板中的 adb forward 命令，再把 WebSocket 链接粘贴到电脑上的 Flutter DevTools。通过局域网连接时，在下拉框中选择电脑能访问的手机 IPv4 地址，复制对应链接。此时调试入口监听 `0.0.0.0`。选回 `127.0.0.1` 即恢复仅本机监听。切换监听范围后，可用更新的链接重新连接 DevTools。

「完成」收起面板，已连接的客户端可以继续调试。结束预览会关闭调试入口。Dart SDK 的 `closeDebugConnection` 也能撤销外部调试入口，再次开启时会生成新令牌。内置热重载始终使用引擎自身的回环服务。使用 USB 调试结束后，用 `adb forward --remove tcp:<本地端口>` 清理电脑上的转发。

## Agent 参考库

默认打包 `android/toolchain/reference/` 中的预置库。本机重新索引时，用 `-PagentReferenceToolchain=<工具链 JSON>` 指定配置，并用 `-PagentReferenceScripts=<外部 code_reference 目录>` 指定生成脚本。默认从工具链 JSON 所在目录下的 `code_reference` 读取脚本。
