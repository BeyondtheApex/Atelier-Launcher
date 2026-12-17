# launcher_scene

共享 Dart 包，依赖 Flutter 和宿主已有的 material_ui。可按项目引用或作为设备共享包引入。主屏自由布局。SceneActions 支持按角色启动、打开抽屉和搜索。上滑浏览，下滑聚焦搜索，取消拖动回弹。保留系统资料身份，缺失目标时回到搜索。

以下接入片段用于已存在 AppDirectory 的桌面。scene 来自获准版本的 scene.json。bindings 是用户在本机选择的角色到 Entry.id 的映射，和艺术资产分开保存。submit 接受 Entry 并复用桌面原有的启动和错误处理。buildHome 根据当前场景绘制主屏并调用 actions.launch('chat') 等动作。

```dart
final entries = AppDirectory.of(context);
final apps = {
  for (final entry in entries)
    entry.id: SceneApp(entry.id, entry.launcherLabel(context.strings),
        () => submit(entry), aliases: entry.aliases),
};
return SceneShell(
  apps: apps.values.toList(),
  bindings: bindings,
  drawer: DrawerSpec.fromJson(scene['drawer'] as Map<String, dynamic>),
  find: (text) => [for (final entry in lookup(entries, text)) apps[entry.id]!],
  home: buildHome,
);
```

应用标签可以直接用文字、带语义的图片或任意 Widget。抽屉支持列数、提示语、空结果文字和 tile 构建器。竖向手势由外层识别，局部横向滑块和轻触交给主屏。background 接受自绘场景，独立 wallpaperMain 运行时留空。onReveal 提供 0 到 1 的转场进度，跨入口时通过已有 LayerTopic 传递节流后的值。自定义着色器与真实场景的传感器更新在用户确定效果后实现。

在本包目录运行 flutter analyze 和 flutter test。
