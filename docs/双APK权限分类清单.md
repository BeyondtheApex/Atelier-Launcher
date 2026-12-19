# 双 APK 权限分类清单

主包为 `dev.flutterlauncher.home`，从包为 `dev.flutterlauncher.runner`，各自使用独立 UID。适用范围为 API 26 起、target SDK 37。A 按预装插件的实际依赖登记，B 按 Launcher SDK 契约登记，C 按运行器基础环境登记。同一 Android 权限可服务多条路径，最终 APK 按权限名去重。

最终权限以合并后的 APK 为准。使用[权限检查脚本](../android/runner/permissions.gradle)核对从包权限子集、版本上限和独立 UID 配置。[运行模型](双APK运行与权限模型.md)

## A 类 · 预装 Pub 插件

项目的 `pubspec.yaml` 选择插件，`pubspec.lock` 固定版本。从包提供离线 Dart 包、编译与预览环境，两包分别注册 Android 实现。草稿可以按需声明依赖。插件直接调用使用所在 APK 的 UID；危险权限需要该包单独取得运行时授权。以下权限使用 Android 常量短名，完整前缀为 `android.permission.`。[根依赖](../pubspec.yaml) · [锁文件](../pubspec.lock) · [原生注册与版本检查](../android/app/linked-plugins.gradle)

| 预装包 | Android 能力 | 权限来源和范围 |
|---|---|---|
| `camera` 0.12.2、原有 `mobile_scanner` 7.5.0 | 拍摄、录像、扫码 | 两个实现均声明 `CAMERA`。CameraX 实现另声明 `RECORD_AUDIO` 和截至 API 28 的 `WRITE_EXTERNAL_STORAGE`，两包将合并器关联的 `READ_EXTERNAL_STORAGE` 同样限定到 API 28。 |
| `record` 7.2.0 | 前台录音 | Android 实现声明 `RECORD_AUDIO`。 |
| `geolocator` 14.0.1 | 前台粗略或精确定位 | 两包为插件补声明 `ACCESS_COARSE_LOCATION`、`ACCESS_FINE_LOCATION`。当前范围为前台定位。 |
| `flutter_blue_plus` 1.34.5 | BLE 中心设备扫描与连接 | 两包补声明 API 31 起使用的 `BLUETOOTH_SCAN`、`BLUETOOTH_CONNECT`；旧系统使用截至 API 30 的 `BLUETOOTH` 和 `BLUETOOTH_ADMIN`，并按系统要求取得定位授权。 |
| `nfc_manager` 4.4.0 | NFC 标签会话 | 两包补声明 `NFC`。实际读标签需要设备支持并开启 NFC。 |
| `image_picker` 1.2.4、原有 `file_picker` 13.4.1 | 用户选择照片、视频或文件 | 插件通过所在 Activity 发起选择；系统按所选内容授权。项目导入导出、资产和备份的 Launcher SDK 入口仍由主包持有 URI 并执行读写。插件直调的实际 UID 需独立验收。 |
| `flutter_local_notifications` 23.0.4 | 发布本地通知 | 插件声明 `POST_NOTIFICATIONS` 和 `VIBRATE`。API 33 起发送普通通知需用户授权。 |
| `local_auth` 3.0.2 | 调用系统生物识别或设备认证 | Android 实现声明 `USE_BIOMETRIC`，AndroidX Biometric 另带入旧版 `USE_FINGERPRINT`，认证窗口由前台 Activity 承载。 |

原有网络依赖 `transport-backend-cct` 仍贡献 `INTERNET` 和 `ACCESS_NETWORK_STATE`，后者也来自 `transport-runtime`；两项同时列入 C。源码内置插件 `flutter_displaymode` 继续走独立注册表，当前无权限声明。[内置模块](../android/linked-plugins/build.gradle) · [插件注册表](../android/toolchain/plugins/registry.json)

后台定位、运动识别、健康传感器、蓝牙广播、附近 Wi-Fi、全媒体库读取、精确闹钟和持续前台服务按具体后续功能另行接入。

## B 类 · 主包托管的能力与声明

下表按主包用途列出声明。震动和局域网也属于两包的 C 类基础权限。Launcher SDK 预览请求、主包调试面板和插件直接访问分别使用各自的执行身份。

| 完整权限名 | 来源及用途 | 谁执行、怎样授权 |
|---|---|---|
| `android.permission.READ_CONTACTS` | 主包声明，供 `contacts.search` 查询真实通讯录 | 主包取得运行时授权并按项目策略执行。选择单个联系人另走系统选择器。 |
| `android.permission.READ_CALENDAR` | 主包声明，供 `calendar.listCalendars`、`calendar.watch`、`calendar.readEvents` | 主包取得运行时授权后读取或订阅。模拟数据由主包生成。 |
| `android.permission.VIBRATE` | 主包声明，契约关联 `haptics.play`、`haptics.playPredefined`、`haptics.cancel` | 普通权限。当前预览调用自有 SDK 时，由主包处理真实或模拟震动。 |
| `android.permission.SET_WALLPAPER` | 主包声明，系统壁纸应用及相关 SDK 流程 | 普通权限。主包操作系统壁纸，打开系统壁纸选择器由系统 UI 处理。 |
| `android.permission.REQUEST_DELETE_PACKAGES` | 主包声明，供 `apps.requestUninstall` 发起卸载请求 | 主包发起，系统展示确认界面，用户可取消。 |
| `android.permission.ACCESS_HIDDEN_PROFILES` | 主包声明，涉及 Launcher 查询私密空间等隐藏配置文件 | Android 按系统版本、Home 角色及配置文件状态决定可见性。 |
| `android.permission.BIND_APPWIDGET` | 主包以小组件宿主身份声明，供 `widgets.bind` 等流程使用 | 系统保护权限。普通安装走 Android 的小组件绑定确认，主包持有绑定记录。 |
| `android.permission.ACCESS_LOCAL_NETWORK` | 主包声明，用于调试面板开放局域网连接 | 主包在 API 37 及以上选择非回环调试地址时检查并按需请求运行时授权。 |
| `dev.flutterlauncher.home.permission.BIND_RUNNER` | 主包定义并请求的签名权限，保护从包导出的运行服务和预览窗口 | Android 检查启动或绑定组件的调用方。方向为主包进入从包。从包组件的 `android:permission` 指定来访条件。 |
| `dev.flutterlauncher.home.permission.STORAGE_EVENTS` | 主包定义并请求的签名权限，用于配置、存储和壁纸变更广播 | 主包内部广播按包和签名权限限制收发。 |
| `dev.flutterlauncher.home.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | AndroidX Core 1.18.0 带入的主包签名权限，用于动态接收器兼容实现 | Android 按签名处理。从包 Manifest 显式移除了从包同名后缀的定义和请求。 |

来源与实现见[主包 Manifest](../android/app/src/main/AndroidManifest.xml)、[从包 Manifest](../android/runner/src/main/AndroidManifest.xml)、[SDK 操作契约](../android/app/src/main/assets/host-api.json)、[局域网调试](../android/app/src/main/kotlin/dev/flutterlauncher/home/PreviewDebugPanel.kt)和[存储事件](../android/app/src/main/kotlin/dev/flutterlauncher/home/StorageEvents.kt)。

### 通过系统角色、选择器或项目记录授权的能力

| 能力 | 授权范围与数据归属 |
|---|---|
| 默认 Home、应用目录、快捷方式和固定请求 | 主包申请 Home 角色，用户通过系统选择。主包使用 Launcher API，系统按角色、包可见性和用户配置文件决定结果。固定请求由主包处理确认。Manifest 中的 `<queries>` 声明可见范围。 |
| 项目、依赖、资产、字体、日志和备份的外部文档 | 主包发起系统选择器，使用对具体 URI 的授权实际读取或写入。开发材料经受限流跨包。 |
| 运行器向系统公开本包文档 | 从包 Manifest 的 `RunnerDocumentsProvider` 使用 `android.permission.MANAGE_DOCUMENTS` 保护入口，无新增 uses-permission。用户在系统选择器授权单个文档或目录树（可选整个运行器数据目录），外部应用按 URI 授权读写，可申请持久授权。文件操作在从包 UID 下执行。主包不参与。 |
| 单个联系人、小组件配置、打开外部应用或系统页面 | 主包在系统 UI 中处理选择或确认，按返回结果和具体授权继续。联系人选择句柄的作用域与整库查询权限分别维护。 |
| 用户字体库、图标、配置和预览数据来源 | 正式数据由主包管理。预览 SDK 按操作和所选数据来源返回真实或模拟结果。项目自带的字体、图标作为项目资产打包。 |
| Agent 与发布信任 | 主包持有模型密钥、项目授权、正式副本和发布确认记录。Agent 的编辑、Dart 执行和重载工具由从包处理，正式版本激活由用户在主包确认。 |

SDK 每个操作的项目作用域、数据类别、委托属性和显式 Android 权限字段见[机器可读契约](../android/app/src/main/assets/host-api.json)。协议 65 有 183 个操作，其中 8 个显式填写了 Android 权限字段。其余操作仍可能受角色、选择器、组件、项目或会话授权约束。

### B 类 SDK 能力对照与后续参考

“已有”按当前 SDK 契约的操作名登记。预览托管入口经 IPC 到主包，正式 AOT 使用主包本地适配器。Android 已声明权限、插件自身可以执行、SDK 提供项目级授权与调用入口，分别核对。下表中的缺项仅记录产品选择；本次未新增 B 类权限或 SDK。

| 领域 | 已有 SDK 或主包能力 | 尚无对应 SDK 能力 |
|---|---|---|
| 联系人与账户 | `contacts.pick`、`contacts.openSelected`、`contacts.describeSelected` 和整库搜索 `contacts.search`。单项选择由系统授权，真实整库搜索需要 `READ_CONTACTS`。 | 新建、修改、删除联系人；账户枚举（`GET_ACCOUNTS`）。 |
| 日历 | `calendar.listCalendars`、`calendar.readEvents`、`calendar.watch`，真实访问使用 `READ_CALENDAR`。 | 新建、修改、删除日程（`WRITE_CALENDAR`）。 |
| 电话、短信与彩信 | 当前契约没有此类系统数据操作。 | 电话状态、本机号码、直接拨号、接听；通话记录读写；短信发送、读取和接收、彩信及 WAP Push 接收。设计时另核系统角色与受限权限。 |
| 定位、运动和健康 | `sensors.list`、`sensors.subscribe`、`sensors.events`、`sensors.unsubscribe` 提供受支持的运动和环境传感器。前台定位由 A 类插件提供。 | 主包托管的粗略、精确和后台位置；活动识别、计步、心率等身体传感器和后台健康数据。 |
| 用户媒体与外部文档 | `assets.import`、`projects.import`、`projects.export` 及备份等入口操作用户选中的文档或主包已持有的资源。 | 按媒体库查询图片、视频、音频，管理部分媒体库访问，以及读取原始媒体位置。 |
| 应用目录、私密空间、用量与桌面数据 | `home.status`、`home.requestRole`、`apps.list`、`apps.profiles`、`apps.watch`、`apps.launch` 及快捷方式系列。主包声明 `ACCESS_HIDDEN_PROFILES`，实际可见性由系统角色、用户及资料状态决定。 | 广泛枚举所有安装包（`QUERY_ALL_PACKAGES`）、查询使用统计（`PACKAGE_USAGE_STATS`）、向其他应用开放受 `ACCESS_LAUNCHER_DATA` 保护的布局提供方。 |
| 通知 | A 类插件可发送本包通知。 | 主包 SDK 读取其他应用通知；若纳入产品，需要通知监听服务和用户开启通知使用权。 |
| 本项目继续由 B 托管的能力 | `haptics.play`、`haptics.cancel`、`wallpaper.applyToSystem`、`wallpaper.openSystemPicker`、`widgets.bind`、`widgets.configure`、`apps.requestUninstall`；外部 DevTools 接入继续由主包管理。 | C 类声明震动和局域网权限后，现有 SDK 的真实/模拟路由和主包授权仍按操作生效。 |

## C 类 · 运行器基础权限

以下七项由两包显式声明，移除或升级 Pub 插件也会保留。Android 的安装与运行时授权分别按 UID 生效。[主包 Manifest](../android/app/src/main/AndroidManifest.xml) · [从包 Manifest](../android/runner/src/main/AndroidManifest.xml)

| 完整权限名 | 运行器用途及授权 |
|---|---|
| `android.permission.INTERNET` | Dart 或插件发起网络连接。普通权限。 |
| `android.permission.ACCESS_NETWORK_STATE` | 查询网络可用状态。普通权限。 |
| `android.permission.ACCESS_WIFI_STATE` | 查询系统允许公开的 Wi-Fi 状态。普通权限。 |
| `android.permission.CHANGE_WIFI_MULTICAST_STATE` | 插件可申请 Wi-Fi 多播锁，例如用于局域网服务发现。普通权限。 |
| `android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 用户点按后台运行时请求系统确认运行器的电池优化豁免。主包同步声明，授权对象为运行器。 |
| `android.permission.WAKE_LOCK` | 需要时由运行代码限时持有并释放 CPU 唤醒锁。普通权限。 |
| `android.permission.VIBRATE` | 允许所在包直接振动；Launcher 的 `haptics.*` 仍支持主包托管和模拟。普通权限。 |
| `android.permission.ACCESS_LOCAL_NETWORK` | API 37 的局域网运行时权限。运行器直接访问局域网时需获得自身授权；主包调试面板申请的权限属于主包。 |

## 变更时如何更新

1. 新增、升级或删除 Flutter 插件、Android 库、SDK 系统操作或运行器权限时，在同一变更更新对应行。登记完整权限名、声明来源、主从包、实际执行 UID、授权方式和关联功能。对角色或 URI 授权登记其作用域和系统确认方式。
2. 在项目根运行下列命令，复核 Release 配对和最终权限。每个变体的合并来源可在 `build/{app,runner}/outputs/logs/manifest-merger-<variant>-report.txt` 查到。

   ```powershell
   .\android\gradlew.bat -p android :app:verifyLauncherApk '-Ptarget-platform=android-x64,android-arm64' '-Ptarget=lib/main.dart'
   ```

3. 各变体构建会检查 C 类七项基础声明；配对检查另核对独立 UID 配置、权限范围和 SDK 版本限制。从包必须满足主包权限子集。当前硬性禁止从包请求的项目为小组件绑定、联系人读写、日历读写、设置壁纸和两项主包自定义签名权限。其他仅在主包出现的行记录当前打包结果。新增主包专属限制时，同步更新检查脚本。[禁止项和子集算法](../android/runner/permissions.gradle)
4. 根据插件文档核对其要求宿主补充的声明，特别是源码内置插件。两包同时漏声明的权限需要通过插件需求核对及对应功能用例发现。涉及运行时权限或系统选择的变更，记录实际弹窗所属 APP、拒绝或撤权结果及相应候选回执。
