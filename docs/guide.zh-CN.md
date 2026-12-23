# Android 宿主使用与开发指南

[返回项目首页](../README.md) · [默认主题](https://github.com/BeyondtheApex/kamiina-botan)

[宿主 API](../docs/API.md) · [双 APK 运行模型](../docs/双APK运行与权限模型.md) · [权限清单](../docs/双APK权限分类清单.md) · [Agent 执行环境](../docs/Agent执行环境规范.md)

## 默认主题子模块

宿主通过 `default-project` 固定默认主题版本。使用 `git submodule update --init default-project` 获取对应提交。需要主题仓库的读取权限。

运行 `python tools/prepare_theme.py` 将主题接入根目录。Windows 使用目录联接和文件硬链接。更新子模块或替换清单后再次运行此脚本。遇到现有独立文件时，先核对两边的改动，保留需要的版本并移开根目录副本后重试。

在 `default-project` 内修改、提交主题并同步到主题仓库，再到宿主提交更新的子模块指针。宿主只打包运行文件和 Android 预览资源。发布 APK 或导出默认工程也会分发主题素材。公开发布前请换成有分发授权的主题。

## 构建 Android 桌面

主包提供默认桌面，从包负责编译和预览。两包使用相同签名，配对版本以 [IRunner.aidl](../android/runner-contract/src/main/aidl/dev/flutterlauncher/contract/IRunner.aidl) 为准。从包权限须属于主包的权限集合。

使用 Flutter 3.50.1、Dart 3.14.0、JDK 21、Android SDK Platform 37.0、NDK 28.2.13676358 和 CMake 3.22.1。仓库包含[两种 ABI 的预览引擎](../android/toolchain/README.md)。在项目根目录运行以下命令。

```powershell
python tools/prepare_theme.py
flutter pub get
dart analyze lib
.\android\gradlew.bat -p android :app:verifyLauncherApk "-Ptarget-platform=android-x64,android-arm64" "-Ptarget=lib/main.dart"
adb install -r build/app/outputs/apk/release/app-arm64-v8a-release.apk
adb install -r build/runner/outputs/apk/release/runner-arm64-v8a-release.apk
```

打开应用列表的「Atelier Studio」即可看到当前桌面和全部项目。内置竖屏桌面可从项目菜单复制。自建项目的菜单用于选择 JIT 或 AOT 预览、设置 AOT 启动桌面、管理源码和配置。从侧栏进入「Profile 管理」可新建、复制或导出通用配置。项目源码可以复制或使用 Git 管理。「资源管理」可查看进程内存、项目和会话的磁盘占用，也可清理交互式 JIT 缓存并查看释放量。侧栏底部可选择系统默认桌面或打开系统动态壁纸预览。点击项目列表右上角的「＋」可新建或导入项目。

### 绑定与编辑 Profile

进入项目详情的「桌面配置」，点选 Profile 即可绑定。首次使用时默认以主题名新建。共用一个 Profile 的项目会同步修改应用名称、别名、隐藏项、文件夹、Pins、Dock、图标来源、字体引用、壁纸和配色。需要独立调整时，先在「Profile 管理」中复制，再给项目绑定副本。抽屉从已安装应用生成。内置桌面的最近使用仅保留在内存里。

「外观设置」集中管理壁纸、字体和图标。编辑 Profile 时可以从列表选择已有资源，也可以从选择页添加。导出的 ZIP 中只有 Profile 数据和资源引用。深浅色和调色板随当前 Profile 生效。Android 12 及以上需要同步系统主题色时，可点调色板下的链接前往「外观设置」授权。未授权时仍可用桌面配色。

项目可以在 `launcher.json` 声明 `allowOtherWallpapers: false`，运行期间强制使用配套动态壁纸，Profile 中的选择仍会保留。`standaloneWallpaper: false` 表示不提供单独设置该动态壁纸的入口。两项省略时默认允许。切换项目时，如果动态壁纸和默认桌面都需要设置，两个入口会显示在同一个弹窗里，可以任选顺序。只缺一项时只提示该项。

动态壁纸项目可在 `launcher.json` 中声明 `"wallpaperSupport": {"home": true, "lock": true}`。省略时按支持主屏、未声明锁屏处理。切换 Profile 时，管理器按实际生效的壁纸构建检查系统应用位置。已确认的位置超出声明范围时，可更改壁纸或继续使用。系统未报告锁屏位置时不作推断。

内置项目在收到熄屏广播时回到首页，清除搜索和面板浏览位置。锁屏和首页使用同一幅插画构图。亮屏且系统报告锁屏、或收到 USER_PRESENT 时也会归位。普通切换应用、失去焦点和最近任务不会单独触发这项重置。


项目详情中的「启动预览」按该项目选定的预览方式打开。新开 JIT 会话时，准备页显示当前编译阶段、用时和 Dart 编译器输出。预览结束后，可在项目菜单的「构建与调试 → 诊断与导出」查看阶段记录、首帧时间及源码错误。在「构建与调试 → 编译」中选择 JIT 或 AOT 可单独生成构建产物，点击「历史构建」中的任务可重新打开进度和日志。「收起预览」保留实例和编译器，回到项目列表可继续原预览。「结束预览」释放对应槽位。两份项目可以各自热重载；相同修订重新打开时会尝试使用兼容的完整 Kernel。

管理页从导航中的「Agent 助手」打开会话面板。桌面和预览窗口提供可拖动的 Agent 按钮。「会话列表」可跨页面找回历史或导出 ZIP；在「会话设置」中可移除所有项目和工具用于纯聊天，也可为多个项目分别授权读取或编辑。拖动标题栏移动窗口，拖动右下角的上下文指示器调整宽高，点按可查看上下文用量。每轮会话显示请求次数、当前步骤和等待时间，点开过程可查看模型提供的思考摘要、工具结果和错误。任务完成后保留问题与最终答复。进程中断后，点「继续中断任务」可从检查点继续；工作区修订改变或工具执行结果尚未确认时，Agent 先检查现状。JIT 预览可由 Agent 修改 Dart 文件并热重载。内置桌面提供随 APK 打包的只读源码。在「项目详情 → Agent 设置」中可分别关闭预览和正式桌面的悬浮按钮。Dart 壳通过声明的接口使用同一个 Koog 模型客户端和 Agent 服务。测试 APK 使用本地开发签名。[Dart SDK](../packages/launcher_sdk/lib/launcher_sdk.dart)

在导航的「模型设置」中，按服务商的部署参数填写上下文窗口和最大输出，单位都是 token。默认值分别为 32,768 和 4,096。Agent 为回复预留最大输出，按剩余输入空间安排较早轮次的摘要。本轮工具调用后，估算占用达到输入预算的 80% 时也会整理历史。摘要进入后续模型请求，原对话可在会话记录中查看。Koog 提取消息文本，JTokkit 使用本地词表计数。无法识别的模型 ID 使用 o200k_base 估算，每张图按 1,024 token 预留。服务商的分词、图片用量和协议开销可能不同。Dart 可从 `LauncherModels.capabilities(profile)` 读取 `contextLength` 和 `maxOutputTokens`。

可用的操作和参数见[宿主契约](../android/app/src/main/assets/host-api.json)，桌面与壁纸的入口配置见[图层说明](../packages/launcher_sdk/LAYERS.md)。

## 从文件管理器访问运行器

安装运行器后，打开 Android 系统文件选择器的侧栏，选择「Atelier Runner」。支持 Android 存储访问框架（SAF）的文件管理器也可以通过「添加存储位置」选中整个目录或子目录，点「使用此文件夹」授权。运行器直接提供内部数据目录，支持浏览、读写、新建、改名、移动和删除。系统会按所选范围授权，文件管理器可以申请保留授权。

开发工程位于 `files/projects/<项目 ID>/<工作副本 ID>/`，录制在工程的 `renders/videos/`。共享源码从 `files/shared-dart/` 打开，目录列表跳过符号链接。内置桌面的录制保存在主包。外部修改直接写入磁盘，绕过项目编辑历史。授予根目录写权限也允许修改 `no_backup/` 中的工程版本指针、历史和编译产物。

## 项目画廊与 README

在原生项目管理页左右滑动切换项目。轻点封面展开常用操作，选择“详情”进入完整设置。两处都可以打开项目根目录的 `README.md`。文档中的图片可用项目相对路径，例如 `![桌面](renders/images/cover.png)`。单张文档图片上限为 4 MiB，HTTPS 外部图片需要在阅读器内点按加载。

项目根目录的 `cover/` 可以混放多张图片和视频。支持 PNG、JPG、JPEG、WebP、MP4、WebM 和 M4V，视频解码能力取决于手机。建议按 `01.jpg`、`02.mp4`、`03.webp` 命名。画廊按文件名排序，图片停留 5 秒，视频静音循环播放 10 秒后切换。只有一段视频时持续循环播放。点画框上方的圆点切换封面，左右滑动切换项目。展开操作菜单时暂停轮播。

如果 `cover/` 中没有支持的文件，画廊依次尝试 `renders/videos/cover.mp4`、`renders/images/cover.png` 和两个目录中最近修改的录制或效果图。

从侧边栏底部点「添加快捷设置磁贴」即可添加「Atelier Studio」。也可下拉系统快捷设置，进入编辑模式后手动添加。点击磁贴或应用图标可打开桌面项目。切换启动桌面或退出管理页时，若系统默认桌面或动态壁纸尚未选用本应用，可以按提示打开系统选单。从系统选单返回后，弹窗会更新设置状态。点一次「稍后」即可跳过本次剩余设置，以后仍可从侧边栏底部或系统设置修改。

## 在手机上分享和同步项目

在「Atelier Studio → ＋ → 从 Git 仓库添加」粘贴 HTTPS 地址或 `git@主机:组织/项目.git`。分支留空会使用仓库默认分支。仓库根目录需要有 `launcher.json` 和 `pubspec.yaml`。确认项目权限后，列表会显示 Git 分支图标。本地项目可在详情页「启用版本管理」后提交第一个版本。内置桌面要先复制。

1. Agent 修改完成后打开「查看改动与同步」，在「改动」中按目录或列表查看文件，点文件名查看增删行。勾选文件暂存，或点「全部暂存」。展开底部的「核对提交」，写下说明或沿用建议，点「提交到本机」。提交只包含已暂存的版本，同一文件后来编辑的内容仍会留在「未暂存」。在「历史」中沿分支线查看提交和合并记录，点提交查看差异。
2. 在侧栏「远端同步管理」中生成并命名 SSH 密钥，将公钥复制到托管网站，首次连接时核对网站公布的服务器指纹。也可以使用 GitHub 设备码登录，复制设备码到 GitHub，核对账号和应用后授权。回到管理页即可查看已登录的账号。
3. 在项目的「版本管理 → 设置」中填写仓库地址，为每个远端选择 SSH 密钥或 GitHub 账号并保存。点远端名称切换同步目标。创建 GitHub 仓库时可选填仓库说明和项目主页，默认为私有。创建后单独上传。已有仓库点「查看仓库信息」可查看说明、主页、默认分支和可见性。管理员可编辑或清空说明和主页，点「保存仓库信息」直接更新 GitHub。切换公开或私有需单独确认。
4. 在「同步」点「检查远端」，查看同名分支待接收和待上传的提交数。接收前请提交改动，或在「改动」的更多菜单中选择「贮藏改动」。也可以还原单个文件或全部未暂存改动，这会丢弃对应的未暂存内容，包括新增文件。
5. 双方都有提交时，先查看远端差异。如果有冲突，逐个打开文件对照本机、远端和共同版本，选择一方或编辑合并结果。点「检查并合并」并核对项目权限。确认后生成合并提交，点「上传」同步到远端。需要取回贮藏时打开「贮藏列表」，应用后仍保留原贮藏。

在管理器的 Agent 会话中，选择项目并授予编辑权限，确认已启用模型工具和相应的 Git 工具。模型需要读取差异或冲突内容时，还需允许发送源码。只读项目可用 `git.status`、`git.diff` 和 `git.conflict`。可编辑项目还支持 `git.stage`、`git.unstage`、`git.commit`、`git.fetch`、`git.pull`、`git.resolve` 和 `git.push`。例如可以说「拉取更新，遇到冲突保留双方功能，合并后告诉我改了什么」。推送使用当前远端和已绑定的身份，不支持强推。首次信任 SSH 主机或接收会改变项目权限的更新时，请在「同步」中核对。

发布者可在 [GitHub 开发者设置](https://github.com/settings/developers) 中为 OAuth App 开启 Enable Device Flow。构建时设置环境变量 `LAUNCHER_GITHUB_CLIENT_ID` 或 Gradle 属性 `launcher.githubClientId`，也可直接在管理页填写 Client ID。设备授权只需公开的 Client ID，申请 `repo` 权限。移除本机账号后可通过管理页链接在 GitHub 撤销授权。

Git 历史和密钥留在主包私有目录，分享 ZIP 和复制项目只携带工作副本。删除项目也会删除它的本地 Git 历史。手填的 HTTPS 令牌只保留到关闭版本页。GitHub 授权令牌和 SSH 私钥分别用 Android Keystore 管理的 AES 密钥加密，使用时在内存中解密。提交前请核对文件列表，已跟踪的文件会继续参与版本管理。新项目默认略过离线依赖缓存、SDK 副本、生成的锁文件和部分常见密钥文件。远端项目使用宿主的离线依赖解析规则，暂不支持子模块或符号链接。

## 给手机上的桌面项目添加 Flutter 包

[源码包管理、编辑授权和 Agent 默认工具清单](../docs/源码包与Agent权限.md)

APK 随默认桌面提供 `provider`（状态管理）、`animations`（页面与组件转场）和 `equatable`（按字段比较对象）。复制这一版内置桌面时会带上这些依赖。空白项目或仅含源码的 ZIP 可以在自己的 `pubspec.yaml` 的 `dependencies` 下按需增加，例如：

```yaml
  provider: ^6.1.5+1
```

在手机上编辑已有工作副本后，打开「项目依赖 → 重新解析依赖」，确认并应用，然后在 Dart 文件中 `import 'package:provider/provider.dart';`，重新打开 JIT 预览或构建 AOT。首次导入仅含源码的 ZIP 时会自动解析。项目依赖页的「查看此 APK 的内置能力」列出当前 APK 提供的版本。

要让后续 APK 自带其他纯 Dart 或纯 Flutter 包，在仓库根目录运行 `flutter pub add 包名`，提交更新的 `pubspec.yaml` 和 `pubspec.lock`，按上节命令重建 APK。构建会从解析结果生成离线目录，并把依赖源码和许可证打入默认项目。带额外资源、代码生成或原生实现的包需要单独核对其构建输入。Android 插件的接入流程见[工具链说明](../android/toolchain/README.md#内置原生包与设备调用验证)。

只想给手机上的某个项目添加包时，也可以从「项目依赖 → 导入包 ZIP」导入含 `pubspec.yaml` 和 `lib/` 的包源码，再点包的版本并选「采用此版本」。离线目录缺少的间接依赖也需要导入。

## 本地化与区域

Android 管理界面使用 Android 系统字符串资源。默认主题可在长按时钟后进入 Edition → Language。Notes 控制说明文字，默认中文，可以隐藏。Menus 控制操作菜单、编辑器、系统小组件弹窗和资料标识，默认英文。封面、装饰字和设置主标题保留原版式。已有配置通过 `folio.v1` 的 `notes` 与 `menuLanguage` 读取，语言使用 BCP 47 标签，隐藏注释保存为 `hidden`。

翻译使用 Flutter 官方 `gen-l10n`。以 `lib/l10n/app_en.arb` 为模板添加语言，例如 `app_ja.arb`，设置 `@@locale` 为 `ja`，把 `languageName` 写成该语言的自称，翻译消息并保留占位符。运行 `flutter gen-l10n` 后，两个选择器从 `DesktopStrings.supportedLocales` 自动读取新语言。注释键以 `Hint` 结尾，`lib/l10n/desktop_strings*.dart` 由工具生成。

电脑端可以执行 `flutter gen-l10n`。在手机上，离线包目录提供匹配版本的依赖，JIT 预览和 AOT 构建在私有源码快照中运行同版本的 Flutter 生成器。修改 ARB 或生成选项后重新打开 JIT 预览或重新构建 AOT。已有的 Dart 热重载用于更新当前会话的 Dart 源码。

## 仓库与测试入口

| 目录 | 内容 |
|---|---|
| `lib/`、`packages/launcher_sdk/`、`android/app/` | 默认 Dart 壳、公共 SDK、原生宿主和打包规则 |
| `android/toolchain/` | 设备端编译器、离线 Pub、SQLite、内置插件和[编译输入摘要](../android/toolchain/compiler-inputs.sha256) |
| `desktop/launcher-link/` | [电脑与手机配对开发](../desktop/launcher-link/README.md) |

首次检出后在根目录执行 `flutter pub get`。Flutter 生成本机依赖配置；Gradle Wrapper 已随仓库提交。Android SDK、Flutter SDK 和签名环境按本机路径配置。可用以下命令核验构建。

```powershell
# 核验两种 ABI、签名和工具输入，并运行 release lint
.\android\gradlew.bat -p android :app:verifyLauncherApk :app:lintRelease "-Ptarget-platform=android-x64,android-arm64" "-Ptarget=lib/main.dart"
```

## 项目目标

用户能在手机上选择、编辑和分享独立的桌面项目，修改 Dart 代码后直接看到渲染效果。首页、搜索和应用列表可分别定制。每个项目可以有自己的桌面结构，无需兼容其他项目的布局。运行时要兼顾动画手感、性能和功耗。

手机端动态编译的范围是纯 Dart 代码和兼容的 Flutter 代码。Android 平台能力及含原生代码的依赖需由宿主预先提供。原生管理页负责项目导入、共享包版本和 Profile 绑定。新桌面出首帧后提交，保留上一版本和内置回退入口。默认壳支持图标包、逐应用覆盖、着色与裁切、显示名和搜索别名。

自定义壳可在 `launcher.json` 声明 `icons.layers`，用 `LauncherIconSheet.load` 每批读取 1–12 个组件，指定 Android 用户资料和 16–192 像素的图标尺寸。用 `sheet.sourceRect(tile)` 取对应图块。自适应图标可提供前景、背景和形状蒙版，Android 13 及以上还能读取应用提供的单色层。工作资料角标应最后绘制。只需系统外观时传 `layers: false`，可直接绘制带角标的成品。内置壳在显示新目录前准备好图块，目录、搜索和首页复用已解码图像。[Dart 图标接口](../packages/launcher_sdk/lib/src/icons.dart)

### 字体管理

在「外观设置 → 字体管理」导入或删除 TTF、OTF 文件，每个文件上限 32 MiB。字体库在本机的桌面项目之间共享，相同内容只保存一份。默认主题使用系统 serif 字体。Dart 项目可以使用 LauncherFonts 读取导入字体。

自定义桌面按需声明 `fonts.list` 和 `fonts.read`。用 `LauncherFonts.list()` 获取 ID、显示名和原始字节数，在实际使用时取得字体族。

```dart
final family = await LauncherFonts.family(selectedId);
final style = TextStyle(fontFamily: family, fontSize: 18);
```

`LauncherFonts.family(LauncherFonts.system)` 直接返回 `null`，交给 Flutter 使用平台默认字体。列举字体只读元数据。每个运行的桌面按需注册字体，相同 ID 的并发及后续请求复用同次注册，SDK 不缓存原始字节。Flutter 没有单独注销某个动态字体的公开接口；注册过的字体可保留到该引擎销毁。

资源管理页的「导入字体」显示文件数量、逻辑大小与磁盘实占，临时导入文件也纳入磁盘采样。字体库是宿主共享资源。系统字体文件由 Android 提供；字体加载后的内存随所属进程计入 PSS。

### 自定义矢量图标集

Dart 项目可以指定图标集合。同一个应用包在每套图标集中各有一份画稿。例如「日间」和「夜间」可以给系统设置应用保存两种图标；再次写入「日间」只更新该套。选中集合里没有覆盖的应用会使用该来源的替补，最终回落到系统图标。同包的多个启动入口和工作资料共享画稿，工作资料角标仍由系统提供。

壳在 `launcher.json` 按需声明 `iconSets.list`、`iconSets.entries`、`iconSets.get`、`iconSets.put`、`iconSets.remove` 和 `icons.layers`。例如，下面的代码保存并读取一枚可随主题着色的图标。

```dart
import 'package:launcher_sdk/launcher_sdk.dart';

Future<LauncherIconSheet> useDayIcons(int androidUser) async {
  const diamond = 'M54 29L79 54L54 79L29 54Z';
  await LauncherIconSets.put('日间', 'com.android.settings', {
    'background': [
      {'d': 'M0 0H108V108H0Z', 'fill': '#164B47'},
    ],
    'foreground': [
      {'d': diamond, 'fill': '#F8CD72'},
    ],
    'monochrome': [
      {'d': diamond, 'fill': '#FFFFFFFF'},
    ],
  });
  // 在桌面的图标请求中使用这套画稿。
  final sheet = await LauncherIconSheet.load([
    {'component': 'com.android.settings/.Settings', 'profile': androidUser, 'source': 'set:日间'},
  ], pixels: 96);
  return sheet; // 调用方绘制完成后释放。
}
```

画布为 108 × 108，主要图案放在中心直径 66 的圆形安全区内，背景可铺满画布。每层由按顺序填充的 SVG 路径组成，支持曲线、圆弧和可选的 `evenOdd` 填充规则。颜色写作 `#RRGGBB` 或 `#AARRGGBB`。前景必填，背景和单色层可省略。着色优先取单色层的透明度。当前格式只接受路径和纯色填充。

首次写入会创建集合，删除最后一项会移除集合。桌面在取图时传入所需来源。切换回「系统图标」会保留画稿。桌面显示仍使用 `icons.layers` 或已有的 PNG 接口。需要编辑时才用 `iconSets.get` 读取矢量源。

AI 面板可以委托同名工具。给目标项目编辑权限并启用 `iconSets.put`，即可让 AI 绘制和保存矢量图；读回画稿还需启用 `iconSets.get` 并允许模型读取源内容。从预览内调用时默认写入该预览配置。图标集由宿主集中管理，Profile 导出时只记录来源和替补引用。

修改已有矢量源时，程序和 AI 可把 `get` 返回的修订作为 `put` 的 `expectedRevision`，避免覆盖同时发生的编辑。原生编辑页保存时会校验修订。

原生入口是「外观设置 → 图标管理」，也可以从 Profile 的图标选择列表进入。「系统图标」是稳定的 `system` 来源，第三方 APK 用 `apk:包名`，自建集合用 `set:集合名`。管理页可添加矢量图，预览和修改分层 JSON，复制、移动或删除条目。目标已占用时复制和移动都会保留两端。系统和 APK 的原始素材只读。

在 Profile 中可以选择默认图标来源，并为每个来源选择缺图时的替补。程序与 AI 通过 `iconSets.sources` 查看来源，通过 `iconSets.setFallback` 修改集合之间的替补关系。例如，让某个第三方 APK 缺图时使用「日间」集合。

```dart
await LauncherIconSets.setFallback('apk:com.example.icons', 'set:日间');
```

每个应用的主来源由 Dart 桌面决定。新 Profile 默认使用系统来源。自定义桌面可以采用自己的策略，甚至给同一应用的两次请求传入不同的 `source`。省略来源时使用当前 Profile 的默认图标，旧调用传入的 `pack` 仍然有效。宿主只从本次请求指定的来源开始解析。画稿的复制、移动、删除和替补关系都可通过原生页或授权 AI 工具操作。

## 默认主题工程入口

- `lib/main.dart` 启动桌面和壁纸。应用目录和图标缓存由 `app_directory.dart` 和 `catalog.dart` 提供。Today 使用 [小组件画布](../packages/launcher_widget_canvas/README.md) 选择、预览和混排 Flutter 卡片与 Android 小组件。
- `lib/folio/home.dart` 管理桌面生命周期与配置。`pages.dart`、`edition.dart`、`today.dart` 分别负责主屏与目录搜索、设置、小组件页。`motion.dart` 和 `river.dart` 处理联动与壁纸。
