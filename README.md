# Atelier Launcher

| 主屏 · Home | 应用目录 · Index | 小组件 · Today |
| --- | --- | --- |
| ![樱花场景与正在播放的音乐](docs/showcase/home.webp) | ![打开应用目录，壁纸同步拉近](docs/showcase/index.webp) | ![展开 Today 查看内置卡片](docs/showcase/today.webp) |

[默认主题仓库 · 上伊那ぼたん、酔へる姿は百合の花](https://github.com/BeyondtheApex/kamiina-botan) · [English](#english)

https://github.com/user-attachments/assets/c9cdd16e-8538-4aa8-aee5-102dc575b114

在 vivo V2186A 上右滑打开应用目录，壁纸跟着手指拉近，人物停在列表旁。上滑展开 Today，树冠退到页顶，给小组件腾出位置。上图是默认主题对这两个手势的处理。

Atelier Launcher 是一个 Android 宿主。它让作者把桌面、动态壁纸和两者之间的交互写在一个 Flutter 项目里，打包分享给其他人。接收者可以在手机上预览、修改，再设为自己的桌面和壁纸。这条流程已经可以使用。另一个主题可以完全重写主屏布局、应用入口、导航手势和壁纸响应方式。

## 安装

从 [GitHub Releases](https://github.com/BeyondtheApex/Atelier-Launcher/releases/latest) 下载同一版本、同一架构的两个 APK。一般手机选 `arm64-v8a`，x86_64 模拟器选 `x86_64`。安装后打开 **Atelier Studio**。

| 应用 | Android 应用 ID | 用途 |
| --- | --- | --- |
| Atelier 桌面 | `dev.atelier.launcher` | 系统桌面、动态壁纸、Atelier Studio |
| Atelier Runner | `dev.atelier.runner` | 端侧编译、调试与预览 |

旧版使用不同的应用 ID，新版会独立安装。需要保留项目时请先在旧版导出，再从新版导入。系统默认桌面、动态壁纸和权限需重新设置。

## 在手机上使用

1. 打开「Atelier Studio」，复制内置项目，或点「＋」从 ZIP 或 Git 仓库导入。项目包含可执行代码，先核对来源和声明的能力。
2. 用 JIT 预览修改 Dart，热重载检查效果。可以只看壁纸，也可以同时打开桌面和壁纸，检查同一次拖动在两层之间是否同步。
3. 构建 AOT 版本，预览后分别设置启动桌面和动态壁纸。首次使用时还需在 Android 系统选择器中启用。管理页可恢复上一版或回到内置桌面。
4. 通过项目 ZIP 或 Git 分享源码和有权分发的资源。个人恢复点用于自己还原配置，分享模板用于交给别人作为起点。

## 宿主提供什么

| 主题要做的事 | 可用的能力 |
| --- | --- |
| 设计自己的桌面 | 查询和启动应用、工作资料、快捷方式、图标包、分层图标、字体和搜索别名。主题自己决定如何排列与交互。 |
| 让壁纸响应桌面 | [桌面与壁纸入口](packages/launcher_sdk/LAYERS.md)可以单独声明或一起提供。两层共享状态，处理预览、可见性和返回桌面时的画面交接。 |
| 放置小组件 | [小组件画布](packages/launcher_widget_canvas/README.md)支持 Flutter 卡片与 Android AppWidget 混排、移动、缩放和分页。 |
| 开发与排查 | 查看编译日志、首帧时间和资源占用，导出截图和录屏。可以通过 [Atelier Link](desktop/launcher-link/README.md) 连接电脑，也可以按项目授权 Agent 读写源码。 |

手机端可编译纯 Dart 和兼容的 Flutter 代码。涉及原生实现的插件需要宿主预先集成。当前主要在竖屏手机上使用。**由于没有平板和折叠屏设备，尚未针对这两类设备主动测试或适配。**

## 写一个主题

在项目根目录的 `launcher.json` 中声明入口和名称。项目画廊用 `themeName` 作标题，下面用小字显示本地项目名 `name`。复制项目时可改名，主题标题随源码保留。旧项目缺少主题名时只显示项目名。

```json
{
  "formatVersion": 1,
  "name": "Spring study",
  "themeName": "Spring Passage",
  "entry": "lib/main.dart",
  "targets": { "launcher": "main", "wallpaper": "wallpaperMain" },
  "hostApi": 1,
  "capabilities": ["apps.list", "apps.launch"]
}
```

非 `main` 的入口需要 `@pragma('vm:entry-point')`。完整的接口、权限和构建步骤见[宿主 API](docs/API.md)、[双 APK 运行模型](docs/双APK运行与权限模型.md)、[权限清单](docs/双APK权限分类清单.md)和[使用与开发指南](docs/guide.zh-CN.md)。

## 从源码构建

主包运行正式桌面，配套的 Runner 负责手机端编译和预览，两包需要相同签名。宿主通过 Git 子模块固定默认主题版本，需要能读取两个仓库。使用 Flutter 3.50.1、Dart 3.14.0、JDK 21、Android SDK 37.0、NDK 28.2.13676358 和 CMake 3.22.1，[预览引擎](android/toolchain/README.md)已随仓库提供。在宿主根目录用 PowerShell 运行下方命令。更新子模块后重新运行准备脚本。Linux 和 macOS 使用 `bash android/gradlew`。

```powershell
git submodule update --init default-project
python tools/prepare_theme.py
flutter pub get
dart analyze lib
.\android\gradlew.bat -p android :app:verifyLauncherApk "-Ptarget-platform=android-x64,android-arm64" "-Ptarget=lib/main.dart"
```

主包和 Runner 分别生成在 `build/app/outputs/apk/release/` 和 `build/runner/outputs/apk/release/`。选择同一架构的两个 APK 一起安装。

[自动构建与签名发布](docs/release.md)

## 许可

宿主原创代码使用 [GNU GPL v3.0 only](LICENSE)。[默认主题](https://github.com/BeyondtheApex/kamiina-botan)独立维护，MIT 仅覆盖其原创代码。截图、录屏、动画角色和美术素材不在两份代码许可范围内。第三方依赖和工具按各自许可证使用。分发组合 APK 时须满足 GPL 对应源码等要求，保留适用声明，并另外取得素材分发许可或更换素材。参见[动画官方壁纸页](https://kamiina-botan.com/special/wallpaper/)。

## English

Atelier Launcher is an Android host for sharing a home screen and a live wallpaper as one Flutter project. In the [default theme](https://github.com/BeyondtheApex/kamiina-botan), opening the app index moves the camera past the branches and leaves the figure beside the list. Expanding Today makes room for widgets. The screenshots and 17-second recording above came from a vivo V2186A.

Each project controls its layout, app navigation, gestures and wallpaper response. You can already share a project, import it on another phone, change the Dart code and run both layers together.

### Installation

Download **both** APKs from the [same release](https://github.com/BeyondtheApex/Atelier-Launcher/releases/latest). Use `arm64-v8a` on most phones or `x86_64` on matching emulators. Install Atelier Launcher (`dev.atelier.launcher`) and Atelier Runner (`dev.atelier.runner`), then open Atelier Studio. Earlier app IDs have separate data. Export projects from the old version before switching, and select the new home screen and wallpaper in Android.

### On the phone

1. Open the project manager. Copy the built-in project or import a ZIP or Git repository. Review the source and requested capabilities before running code.
2. Use JIT preview and hot reload to iterate. Preview the wallpaper alone or run both layers to check how they respond to a drag.
3. Build and preview an AOT version, then activate the launcher and wallpaper. Select them in Android’s system pickers on first use. The manager can restore a previous version or the built-in launcher.
4. Share source and redistributable assets through ZIP or Git. Use a template to share a starting configuration and a personal backup to restore your own setup.

### Building a theme

The [host API](docs/API.md) exposes apps, profiles, shortcuts, icons, fonts, media sessions and more. The [widget canvas](packages/launcher_widget_canvas/README.md) lets Flutter cards and Android widgets share pages. Inspect build logs, first-frame timing and resource use, capture a demo or connect a computer with [Atelier Link](desktop/launcher-link/README.md). Agent access is configurable per project.

In the `launcher.json` example above, `themeName` is the gallery title and `name` is the smaller, editable project label. Copies keep the theme title. Older projects fall back to their project name. Declare one or both [entry points](packages/launcher_sdk/LAYERS.md) and annotate non-main entries with `@pragma('vm:entry-point')`.

On-device compilation supports pure Dart and compatible Flutter code. Native plugins must already be integrated into the host. **Tablets and foldables have not been specifically tested or adapted for because we lack test devices.**

### Building the host

The main APK runs the active home screen. The Runner APK compiles and previews projects. Both require the same signing key. Check out both repositories using the submodule command above, prepare the [toolchain](android/toolchain/README.md) and run the PowerShell commands from the host root. On Linux and macOS, use `bash android/gradlew` instead of the batch file. Repeat `python tools/prepare_theme.py` after updating the submodule. The verified APKs are under `build/app/outputs/apk/release/` and `build/runner/outputs/apk/release/`. Install the pair for the same ABI. The [full guide](docs/guide.zh-CN.md) is in Chinese.

See the [release workflow](docs/release.md) for automated builds and signing.

### Licensing

Original host code is licensed under [GPL-3.0-only](LICENSE). The separate default theme applies MIT to its original code only. Neither code license grants rights to character art, screenshots, recordings or wallpaper assets. Third-party components retain their own terms. When distributing a combined APK, meet the GPL obligations including corresponding source, retain applicable notices and obtain permission for the artwork or replace it. See the [official wallpaper page](https://kamiina-botan.com/special/wallpaper/).
