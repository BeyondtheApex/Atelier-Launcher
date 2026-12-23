# 宿主 API

下表用 `模块.操作` 命名。每个操作以同一个版本化契约描述参数、结果、错误、所需声明和作用范围。Dart SDK 把一次性操作映射为 Future，把事件映射为可取消的 Stream；Agent 适配器将同一契约转成模型可调用的工具，持续事件支持按游标分段读取。工具按当前任务提供，完整目录可查询。各版本支持的操作和参数以[宿主契约](../android/app/src/main/assets/host-api.json)为准。

## 动态壁纸与系统事件

宿主按来源转发事件，不合成“已解锁”通知。没有轮询或延时推断。进程未运行时不会补发，两个引擎之间也没有统一的送达顺序。

| Dart 接口 | 来源与适用范围 |
| --- | --- |
| `LiveWallpaper.currentState()`、`LiveWallpaper.states` | 壁纸引擎的当前快照与状态回调，含可见性、渲染表面和应用位置。原有 `current()`、`events` 仍可用。 |
| `LiveWallpaper.screenEvents` | 正式桌面和动态壁纸各自接收 `SCREEN_ON`、`SCREEN_OFF`、`USER_PRESENT` 广播。桌面还收到自己的 `desktopResume`、`desktopPause`、`desktopFocus`、`desktopBlur`。 |
| `LiveWallpaper.commands` | 壁纸端的 `Engine.onCommand`，含原始 action、x/y/z、preview、resultRequested 与 extras。Dart 只观察命令。extras 保留字符串、布尔、数字和矩形（左、上、右、下整数列表），忽略其他对象。 |

`keyguardLocked` 是读取快照或收到屏幕事件时的系统查询值，锁屏被遮盖、正在退出时仍可能为真。可见性没有变化时，锁屏变化也不一定触发 `states`。`isHomeWallpaper` 和 `isLockWallpaper` 从 Android 14 起标记引擎应用位置，可以同时为真。预览或无法判断的字段为 `null`。订阅后再取初始快照，若期间收到新状态，应忽略迟到的快照。

屏幕事件和命令中的 `elapsedNs` 是宿主收到事件时的 Android 单调时钟时间，可用于比较两个进程的时序。命令名可由系统、桌面或厂商定义。下例仅在系统发出锁屏退出命令时移除装饰。各系统不保证发送该命令或在桌面首帧之前发送。项目应自行管理订阅生命周期，不要用这些信号判断身份验证结果。

```dart
final subscription = LiveWallpaper.commands.listen((command) {
  if (!command.preview &&
      command.action == 'android.wallpaper.keyguardgoingaway') {
    hideLockDecoration();
  }
});
```

## 宿主、项目与共享包

| 宿主 API | 输入、结果与用途 |
| --- | --- |
| `host.info`、`host.capabilities`、`host.describe` | 查询宿主、SDK、ABI、引擎版本；按操作查询支持情况、声明要求和参数。旧壳可以识别能力缺失。 |
| `home.status`、`home.requestRole`、`manager.open` | 查询默认桌面状态，打开系统桌面选择流程，或从任意壳进入管理页的指定项目。系统选择由用户完成。 |
| `projects.list`、`projects.describe`、`projects.create`、`projects.clone`、`projects.remove` | 管理项目 ID、名称、入口、来源、工作副本与版本。跨项目操作在用户选定的管理范围内执行。 |
| `projects.inspectArchive`、`projects.import`、`projects.export`、`projects.replace` | 导入前展示清单、依赖和能力差异。替换时暂存并验证新版本；同名项目按 ID 区分。导入和导出支持系统文件选择器。 |
| `config.get`、`config.set`、`config.watch` | 由宿主定位当前配置及可选的组件实例，读写设置并发布修订变更；普通设置保存在项目或组件实例中，通用字段由绑定的 Profile 提供。 |
| `files.list`、`files.search`、`files.read`、`files.applyPatch`、`files.diff` | 在选中工作副本列目录、查找、读取、增删改文件和查看差异。搜索命中返回 path、line、excerpt 和与该摘录来自同一次读取的整文件 revision。Dart 与 Agent 均可把它作为 expectedRevision，未开启源码分享时模型只能收到路径、行号和修订等元数据。可省略 checkpoint 自动建点，也可把说明传给 changes.checkpoint 的 label，再将返回的 id 传给 files.applyPatch。对自拟检查点名称返回 invalid_argument，对本项目中不存在的有效格式 ID 返回 checkpoint_missing；Agent 收到重新建点的提示。局部编辑可用 `operation: replace` 传 `oldText` 与 `newText`；原文须唯一匹配，匹配失败返回 `text_mismatch`，并发变化返回 `revision_conflict`。整批共用一个检查点，Dart SDK 0.1.12 的 `SourceEdit.replace` 和 Agent 共用宿主实现。 |
| `changes.checkpoint`、`changes.list`、`changes.restore` | 保存一次 Agent 或人工修改的起点，按修订恢复。恢复前检查后续编辑，避免覆盖用户的新改动。 |
| `packages.list`、`packages.inspect`、`packages.import`、`packages.publishLocal` | 枚举和检查本地包；导入归档，或把可编辑包发布为带内容摘要的本地版本。 |
| `packages.checkout` | 把指定名称和版本的源码复制到当前项目的新目录，供 Dart 壳、Agent 或用户编辑、修改版本和重新发布。 |
| `packages.add`、`packages.remove`、`packages.resolve`、`packages.update`、`packages.usage` | 修改指定工作副本的依赖，解析及锁定版本，返回冲突、传递依赖和能力变化；查询哪些项目引用某个包。 |

批量编辑和撤销的成功回执含 `revisions`，键是本次实际写入的相对路径，值是提交后的文件摘要；删除为 `absent`。重复撤销返回空映射。Dart 可用 `LauncherHost.invoke` 取得完整回执，旧的 `LauncherWorkspace.applyPatch` 继续返回检查点 ID。Agent 在允许分享项目源码时收到同一映射。对仍存在的 Dart 文件，可将新摘要交给 `preview.reload` 的 `sources`，并使用 `preview.current` 返回的会话和已加载修订。

## 编译、运行与诊断

| 宿主 API | 输入、结果与用途 |
| --- | --- |
| `build.start`、`build.status`、`build.events`、`build.cancel` | 输入项目修订、入口和 JIT／AOT 模式；返回任务 ID、进度、诊断、产物 ID。中止或失败保留当前可用产物。 |
| `preview.start`、`preview.current`、`preview.reload`、`preview.restart`、`preview.stop` | 打开工作副本，查询 JIT 会话及加载修订，按实际文件 URI 提交增量，需要时重启。壳和获准 Agent 可发起启动、重启和停止；需用户操作的请求可从管理页继续。 |
| `preview.capture`、`preview.frameStats` | 读取指定预览表面的画面、尺寸、帧时间及对应修订。截图留在本地；交给远端视觉模型时适用模型数据发送设置。 |
| `runtime.current`、`runtime.activate`、`runtime.rollback`、`runtime.lifecycle` | 查询运行版本、激活兼容 AOT 产物、恢复上个版本、订阅可见性及首帧。用户可选定是否采用预览结果。 |
| `diagnostics.read`、`logs.read`、`logs.follow`、`logs.export` | 按项目、会话、任务和游标取编译错误、文件与行列、运行异常、堆栈及工具记录；支持导出。 |
| `metrics.frames`、`metrics.startup`、`metrics.apiCalls`、`metrics.subscriptions` | 查询指定会话的帧耗时、Home／冷启动延迟、宿主调用计数/耗时和活跃订阅。用于判断卡顿与后台持续工作。 |
| `debug.connection`、`debug.close`、`workspace.locations`、`workspace.export` | 按需开启 JIT 预览的临时本机调试连接，返回 VM Service URI、端口及 adb 转发说明；公布项目与日志位置，并支持将可读源码导出至用户选择的目录。开发者可用外部编辑器或 Flutter DevTools。 |

## Android 平台与小组件

| 宿主 API | Android 对接与权限说明 |
| --- | --- |
| `apps.list`、`apps.watch`、`apps.launch`、`apps.icon` | 获取可启动 Activity、本地化标签、标识和图标，订阅安装／更新／卸载事件并启动选定应用。按桌面所需范围处理包可见性。 |
| `apps.setNames` | 按 Android 用户序列号与 Activity 组件设置绑定 Profile 的显示名和多个搜索别名。空显示名采用系统名称，空别名列表清除别名。`apps.list` 返回生效的 `label`、系统的 `systemLabel`，以及已设置的 `displayName` 和 `aliases`。 |
| `icons.listPacks`、`icons.resolve` | 查找兼容图标包并解析单应用图标；显示名、搜索别名、图标覆盖、着色和裁切设置保存在绑定的 Profile。 |
| `sensors.list`、`sensors.subscribe`、`sensors.configure`、`sensors.status`、`sensors.events`、`sensors.unsubscribe` | 查询设备传感器及宿主支持情况。[跨引擎共享采样](../packages/launcher_sdk/SCENE_RUNTIME.md)，支持按句柄暂停、调频与查询首样本。按 Android 类型字符串和频率打开订阅，返回引擎内句柄、协商周期及状态。重力和加速度计可在订阅时设置 `adaptive: true`，原生层会跳过静止样本，默认关闭。订阅可通过 Dart 流或按游标分页读取。取消可重复调用，释放本引擎句柄无需额外授权。 |
| `calendar.listCalendars`、`calendar.readEvents`、`calendar.watch` | 枚举可见日历的名称、ID 和项目专属来源标识。按日历、时间区间和字段范围查询事件，可为全天项指定 UTC 日期边界。可见卡片可订阅系统变更后重新查询。读取与监听各自检查声明及 Android 日历权限。 |
| `contacts.pick`、`contacts.describeSelected`、`contacts.openSelected` | 系统选择器返回项目专属引用。describeSelected 可读取选择时系统提供的显示名，openSelected 打开对应的系统联系人详情。以上操作无需通讯录搜索权限。 |
| `contacts.search` | 需要联系人搜索时单独声明，检查 Android 联系人读取权限，按查询和所需字段返回结果。 |
| `widgets.providers`、`widgets.list`、`widgets.bind`、`widgets.configure`、`widgets.attachView`、`widgets.release` | 列出提供方及当前配置的放置实例，发起系统绑定、打开提供方配置、挂接原生视图和回收 ID。Dart 通过 `SystemWidgetView` 呈现交互式 RemoteViews。系统小组件布局由项目管理。 |
| `widgets.move`、`widgets.resize`、`widgets.watch` | 按当前配置移动实例顺序、调整提供方支持的高度、订阅布局变化。`widgets.list` 返回用于展示或工具查询的最新快照。 |
| `access.declarations`、`access.status`、`access.request`、`access.openSettings`、`access.history` | 展示壳和依赖声明的来源、当前系统授权及实际调用记录。需要运行时授权时发起系统流程，系统要求时才跳设置页。查询和打开界面的接口均不能替用户授予权限。 |

## 模型与 Agent 也提供给 Dart 壳

| 宿主 API | 输入、结果与用途 |
| --- | --- |
| `ai.profiles`、`ai.capabilities`、`ai.openSettings` | 查询模型配置 ID、名称、流式／工具／视觉能力，以及以 token 计的上下文窗口 `contextLength` 和最大输出 `maxOutputTokens`。可打开宿主设置页调整配置。宿主代发模型请求。 |
| `ai.generate`、`ai.stream`、`ai.events`、`ai.cancel` | 壳传入配置 ID、请求 ID、消息和可选项目附件。宿主提交后按请求 ID 和游标读取增量、终态和用量；Dart SDK 将其封装成一次性回复或 Stream。取消作用于当前项目的请求。 |
| `agent.openPanel`、`agent.start`、`agent.send`、`agent.events`、`agent.cancel`、`agent.history` | 壳可打开宿主管理界面，也可在自己的项目范围内发起或继续带工具的会话，传入任务、可用工具和修订。返回文本、工具调用、诊断、差异、完成状态与用量（模型服务提供时）。 |
| `tools.list`、`tools.describe`、`tools.invoke` | 枚举、说明或调用已注册操作。Dart 可用类型化 SDK 或通用入口；Agent 调度相同的宿主实现。通用调用与类型化调用执行相同检查。 |

**典型调用。** 壳里的“帮我改桌面”按钮通过 `agent.openPanel` 打开当前项目的管理页，用户选择模型、工具并提交任务。自定义壳可直接用 `agent.start` 提交同类任务。内置桌面引导用户先复制源码。Agent 依次调用 `files.read`、`changes.checkpoint`、`files.applyPatch`、`preview.reload`、`diagnostics.read`，需要时再取 `preview.capture`。同一个壳也能直接用 Dart 调用这些操作做自己的编辑界面。只想生成文本的组件可直接用 `ai.stream`。

## 配置、持久化、壁纸与原生扩展

Dart SDK 的 `BoundProfile` 使用项目绑定的通用配置，预览使用独立草稿。`BoundProfile.library.read()` 和 `watch()` 读取和订阅应用整理数据。`update()` 按字段写入，传入 `expectedRevision` 可以检查并发修改。Pins、Dock、隐藏项和文件夹成员均为有序 ID 列表。文件夹对象包含 `id`（以 `folder:` 开头）、`name`、可选 `group` 和 `members`。项目应保留无法显示的条目。不要持久化整个应用抽屉。

`BoundProfile.setTheme(mode: 'dark', seed: '436899', style: 'TONAL_SPOT')` 设置深浅色、RGB 种子色和系统风格。模式可用 `system`、`light` 或 `dark`，颜色可用 `auto`。字体引用使用 `setFonts(body: ..., title: ..., numbers: ...)`。应用名称、别名、单应用图标和替补来源通过 `setAppNames()`、`setFallback()` 写入。仍需声明对应的存储、应用或图标 API 能力。


这些操作沿用同一份 Dart／Agent 契约。涉及系统选择器的调用返回完成、取消或待用户操作的状态。大文件、图像和数据库用范围受限的句柄传递，避免把字节经模型工具或 Flutter 通道反复复制。

| 宿主 API | 输入、结果与用途 |
| --- | --- |
| `profiles.list`、`profiles.create`、`profiles.clone`、`profiles.select`、`profiles.remove` | 列出通用 Profile，当前绑定排在首位。项目可复制当前绑定或自己创建的 Profile，删除自己创建且未绑定的 Profile。切换请求由用户在管理页确认。 |
| `storage.read`、`storage.writeBatch`、`storage.delete`、`storage.watch` | 读写当前配置或组件实例的键值，批量写入支持事务与预期修订。上层 config 接口复用此存储。 |
| `storage.openDatabase`、`storage.query`、`storage.transaction`、`storage.closeDatabase` | 以逻辑名称打开配置或实例的库，执行参数化查询、分页和事务。批次可携带 expectedVersion/newVersion，冲突或写失败整批回滚。`launcher.json` 的 `dataFormatVersion` 单独指定壳能读取的配置格式，默认 1。 |
| `assets.import`、`assets.list`、`assets.open`、`assets.remove`、`storage.usage`、`storage.clearCache` | 系统选择器导入图片或文件，返回资产 ID 和元数据；查询用量，分别清理可重建缓存与用户资产。工作副本源码继续走 files API。 |
| `wallpaper.get`、`wallpaper.setMode`、`wallpaper.setLocal`、`wallpaper.watch` | 返回当前配置的模式、资产及裁切参数；切换跟随系统或独立壁纸；通知活动桌面和预览刷新。选择独立壁纸写入当前 Profile。项目强制使用配套壁纸时保留原值。 |
| `wallpaper.colors`、`wallpaper.openSystemPicker`、`wallpaper.applyToSystem` | 读取系统可提供的配色或本地资产配色；打开系统壁纸界面；由用户将选定静态图发布到设备支持的主屏／锁屏目标。全局效果、目标和权限单列。 |
| `nativeCatalog.list`、`nativeCatalog.inspect`、`nativeCatalog.check` | 查询此 APK 中已集成的原生能力、支持的 Dart 接口版本、ABI、运行模式及权限；用项目锁文件进行编译前兼容性检查，返回缺失项和依赖链。 |
| `display.activeMode`、`display.preferredMode`、`display.supportedModes`、`display.setPreferredMode` | 查询当前、首选及可用显示模式，在支持的窗口选择首选模式。 |
| `sensors.accelerometer` | 加速度计兼容入口。支持的传感器与采样能力可从传感器目录查询。 |
| `apps.profiles`、`apps.details` | 查询系统允许当前桌面访问的 Android 用户资料，按资料和启动组件打开应用详情。 |
| `shortcuts.list`、`shortcuts.launch` | SDK 0.1.6。按资料序列号和发布 Activity 查询静态、动态和已固定项目，启动时按 ID 重新检查是否存在并启用。两项分别声明，记录操作结果。 |
| `shortcuts.watch` | SDK 0.1.6。订阅前台变化通知；事件不含名称或条目，壳通过已声明的 `shortcuts.list` 读取当前列表。 |
| `shortcuts.handlePin` | SDK 0.1.7。加入当前 Android 发布方的固定请求，由宿主显示名称、发布方和目标配置。用户确认后返回放置句柄；无待处理请求返回 `no_request`，取消返回 `cancelled`。 |
| `shortcuts.placements`、`shortcuts.placementIcon` | 列出本配置的位置、可用状态和实时名称；按句柄读取带用户资料徽章的 PNG 图标。名称和图像分别声明和审计。 |
| `shortcuts.openPlacement`、`shortcuts.removePlacement` | 按本配置句柄重新核验并启动，或移除该位置。其他位置、其他正式配置和预览仍在使用时，宿主保留系统固定引用。 |
| `apps.requestUninstall` | 接收 Android 用户资料序列号和启动组件，检查当前可见的应用，打开系统卸载确认页并返回结果。Dart SDK、通用工具入口共用声明检查。应用目录通过系统回调刷新。 |
