# 源码包与手机 Agent 的默认权限

新建模型默认关闭工具、发送源码、发送日志和图片。选择工具还要满足模型开关、会话授权和工具自己的条件。已保存的默认工具和旧会话继续使用原选择，升级后请检查脚本选项。手机原生面板的默认工具设置跨项目复用。桌面内通过 SDK 发起的会话另受声明限制。

普通项目新会话默认编辑当前项目。内置桌面默认只允许写入用户勾选的源码包。把项目改为只读会关闭这条写入路径。内置 YAML、SDK 和其他内置文件保持只读。普通项目只读时仍可用文件读取、依赖检查、状态和历史查询等已选工具。内置项目的运行工具独立授权，不能用项目只读替代脚本开关。

## 未自定义时的工具预选

| 类别 | 普通项目 | 内置桌面 |
|---|---|---|
| build | `build.cancel`、`build.events`、`build.start`、`build.status` | 无 |
| changes | `changes.checkpoint`、`changes.list`、`changes.restore` | 无 |
| dart | `dart.cancel`、`dart.capture`、`dart.input`、`dart.list`、`dart.media`、`dart.read` | `dart.cancel`、`dart.capture`、`dart.input`、`dart.list`、`dart.media`、`dart.read` |
| diagnostics | `diagnostics.read` | 无 |
| files | `files.applyPatch`、`files.diff`、`files.list`、`files.read`、`files.search` | `files.applyPatch`、`files.list`、`files.read`、`files.search` |
| git | `git.commit`、`git.conflict`、`git.diff`、`git.fetch`、`git.pull`、`git.push`、`git.resolve`、`git.stage`、`git.status`、`git.unstage` | 无 |
| logs | `logs.follow`、`logs.read` | 无 |
| nativeCatalog | `nativeCatalog.check`、`nativeCatalog.inspect`、`nativeCatalog.list` | 无 |
| packages | `packages.add`、`packages.addShared`、`packages.checkout`、`packages.createShared`、`packages.inspect`、`packages.list`、`packages.publishLocal`、`packages.remove`、`packages.resolve`、`packages.shared`、`packages.update`、`packages.usage` | `packages.createShared`、`packages.shared` |
| preview | `preview.capture`、`preview.current`、`preview.display`、`preview.frameStats`、`preview.list`、`preview.reload`、`preview.restart`、`preview.start`、`preview.stop` | 无 |
| reference | `reference.lookup` | `reference.lookup` |
| ui | `ui.control`、`ui.media`、`ui.targets` | `ui.control`、`ui.media`、`ui.targets` |
| web | `web.fetch`、`web.search` | `web.fetch`、`web.search` |
| workspace | `workspace.locations` | 无 |

普通项目共 62 项，内置桌面共 18 项。此次从新会话预选中移除了 `dart.start`、`dart.reload`、`ui.script`。全选、组选择和单项选择加入这些工具时显示风险说明。选择“不再提示”只影响提醒。动态注册的 Dart 工具需另行选择。

## 设备权限与脚本

主应用保存会话、模型配置及正式桌面，通过 IPC 调度开发运行器。模型管理入口限定为主应用 UID。运行器校验主应用身份。Dart 脚本在运行器身份下执行，可通过 dart:io 访问该 UID 的项目、源码包、缓存、网络及已授予的 Android 权限。工作区链接只限制文件工具的可见范围。不要给运行器授予不必要的定位、蓝牙、存储等权限。

脚本不会继承主应用的通讯录或媒体权限。已显示在 Flutter 界面上的信息、宿主主动返回的内容、界面操作触发的主应用行为仍可能涉及这些数据。UI 自动化绑定指定项目的 Flutter 会话。ui.script 需要模型允许工具、源码、日志，并选中 ui.script、ui.control、dart.start、dart.read、dart.cancel。读取脚本文件还需要对应项目的 files.read，媒体操作另外要求 ui.media。ui.control 本身即可读取和操作已授权的界面。正式发布到主应用运行的 AOT 代码属于受信任代码。

电脑端的远程访问开关独立于手机会话。开启后配对电脑可编辑普通项目并运行脚本。内置项目禁止远程访问。手机的脚本提示不控制已配对电脑。

## 源码包流程

在侧栏“源码包管理”创建、复制、编辑文件、导入 UTF-8 源码 ZIP、导出、查看被引用的项目、查看改动及提交本地 Git 历史。ZIP 根目录需包含 pubspec.yaml。Git 仓库留在主应用，源码保存在运行器。删除会清除源码和本地历史。已被引用或链接的包需先解除关联。

在项目依赖中点击包名，选择添加依赖。也可手写 path 为 packages/包名 后重新解析。勾选“允许通过本项目编辑”才会建立链接。两项互不影响。修改共享包的依赖后，请分别重新解析引用项目。构建和导出使用依赖快照，额外链接的脚本不参与编译。复制项目得到依赖快照，不继承编辑授权。升级前自动建立的链接没有可验证的用户授权，首次使用时会移除，按需重新勾选。更改授权后重新打开电脑挂载。

手机和电脑可用 packages.shared 查询、packages.createShared 创建、packages.addShared 添加依赖。创建时 files 是相对路径到文件文本的映射，可一次写入 pubspec.yaml 和 lib 下的完整实现。创建、添加和解析都不授予编辑权。内置桌面只支持查询、创建和手动链接。手机上单独授权 ui.script 后可指定已链接的 .dart 语句文件。dart.start 可执行有 main 的 Dart 入口。
