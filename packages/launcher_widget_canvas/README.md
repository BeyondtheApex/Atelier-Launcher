# launcher_widget_canvas

在使用 launcher_sdk 的 Flutter 桌面中混排项目自己的 Flutter 卡片与 Android 系统小组件。包提供选择器、真实 Android 预览、多实例布局、拖动、缩放、吸附、分页和布局存储。宿主负责系统绑定确认和提供方配置。默认项目的接入示例在 default-project/lib/folio/today.dart。

## 接入

把包放到项目的 packages/launcher_widget_canvas，和 packages/launcher_sdk 同级。在 pubspec.yaml 的 dependencies 下加入以下依赖。

```yaml
  launcher_widget_canvas:
    path: packages/launcher_widget_canvas
```

在 launcher.json 的 capabilities 中声明 widgets.providers、widgets.list、widgets.watch、widgets.bind、widgets.configure、widgets.attachView、widgets.release、storage.read 和 storage.writeBatch。项目需要 material_ui 的 MaterialApp、Scaffold 和弹窗所用的 Navigator。图标使用 Material Icons。

```dart
import 'package:launcher_widget_canvas/launcher_widget_canvas.dart';

// 在 State 上保存 key。外部添加按钮调用 canvas.currentState?.choose()。
final canvas = GlobalKey<SystemWidgetCanvasState>();
bool monthOpen = false; // 在项目的 setState 中切换

Widget buildCanvas() => LayoutBuilder(
  builder: (_, constraints) => SystemWidgetCanvas(
    key: canvas,
    area: Size(constraints.maxWidth, 350),
    growVertically: true,
    widgets: [
      CanvasWidget(
        id: 'agenda',
        label: '日程',
        icon: Icons.calendar_month_outlined,
        size: const Size(350, 100),
        initiallyVisible: true,
        expandable: true,
        builder: (context, index, editing) => SizedBox(
          height: editing || !monthOpen ? 100 : 268,
          child: Text('第 ${index + 1} 张卡片'),
        ),
      ),
    ],
    allowPageSwipe: true,
    allowEdgePaging: true,
    allowAutoScroll: true,
    storageKey: 'today.widgets.v1',
  ),
);
```

父组件提供有限的画布尺寸，单位为 Flutter 逻辑像素。每个配置同时挂载一个画布。外部已有添加按钮时可设 showEmpty 为 false。onEdit 可用于展开父面板。

### 面板和分页的生命周期

常用面板在桌面树中保留固定位置，只切换可见性。面板外层使用下面的宿主，避免用 `if (shown)` 移除整棵子树。

```dart
LauncherPanelHost(
  visible: shown,
  child: SystemWidgetCanvas(area: const Size(350, 350)),
)
```

- 初始隐藏时，宿主在首帧后挂载子树，准备布局和原生视图。隐藏时停止绘制、命中测试和动画，保留内存中的实例。收到系统内存压力通知时释放隐藏面板，下次显示时重建。Android 绑定继续保留。原生组件离开屏幕时会连同纹理外层一起隐藏，在距屏幕边缘 24 个逻辑像素内恢复。
- 单独设置 `SystemWidgetCanvas.visible` 为 false 也会隐藏并保留画布。推迟首次挂载和内存回收由外层 `LauncherPanelHost` 处理。
- 默认 PageView 保留已构建的页面。自定义叠放用 `pages.stack` 预先挂载全部页面，按从后到前的顺序传入可见页。常驻页越多，内存占用越高。
- 本地卡片可用 `PanelListenableBuilder` 在隐藏时解除对数据源的监听，重新显示时读取当前值。`TickerMode` 不会自动取消 Dart 定时器或订阅。数据源应同时检查应用前后台状态和可见监听者数量，最后一个监听者离开时停止刷新。
- 隐藏期间的布局刷新会合并，恢复显示时再读一次。桌面进入后台或最后一个原生小组件离开可见范围时，桌面会暂停 `AppWidgetHost` 监听并保留绑定。第三方提供方仍可独立执行自己的后台任务。

## 项目卡片与语言

- 在 `widgets` 注册可添加的卡片，每个稳定的 `id` 对应一个实例。需要同款多实例时分别注册不同 ID。标签和 builder 可以随宿主状态更新。首次读取旧版布局时，纵向画布把 `initiallyVisible` 卡片按注册顺序排在原第一页上方，其他手动页保持独立。之后以保存的布局为准。
- 固定卡片按 `size` 给定的宽高构建，默认锁定宽高比。允许自由拉伸时设置 `lockAspect: false`。可展开卡片使用设计宽度和自然高度，`size.height` 填收起时的高度。将 `growVertically` 和 `expandable` 同时打开，并把画布放在纵向滚动容器内。避免在无界纵向使用 Expanded。builder 收到当前页内项目卡片的序号（从 0 开始）和编辑状态，编辑时应返回收起内容。
- 高度变化只推开同页、水平范围相交且原本在下方的组件。跨列组件继承最大的位移，原本重叠的图层保留重叠。展开量不会写入配置。仅需项目卡片的桌面可设置 `systemWidgets: false`，在 Android 桌面宿主上仍需 storage 权限。
- 外部入口调用 `canvas.currentState?.choose()` 和 `canvas.currentState?.manage()`。管理面板可跨页选择，也可点编辑栏中的组件名称打开。首次挂载时需直接展示管理面板可传 `manageOnOpen: true`。宿主恢复默认时先等待 `SystemWidgetCanvas.resetWidgets(storageKey: 'today.widgets.v1')` 完成，再调用 `canvas.currentState?.refresh()` 重排常驻画布，保留 Android 绑定。
- 在宿主 MaterialApp 添加以下参数。已有项目把 `CanvasStrings.delegate` 加到自己的委托列表即可，语言由宿主的 locale 决定。当前支持中文和英文，未注册委托时回退英文。修改包内 `lib/l10n/canvas_*.arb` 后在包目录执行 `flutter gen-l10n`，生成源码随包提供。

```dart
MaterialApp(
  locale: const Locale('zh'),
  supportedLocales: CanvasStrings.supportedLocales,
  localizationsDelegates: [
    CanvasStrings.delegate,
    ...GlobalMaterialLocalizations.delegates,
  ],
  home: const Scaffold(),
)
```

## 容器与局部翻页

在添加面板选“容器”，可继续在其中添加桌面卡片、系统组件或另一个容器。空容器中央可以直接点按。编辑时点标题打开层级树，展开页与容器，点名称选择外框或内部组件。树底部的加号始终添加到根画布。信息按钮打开包自带的中英文编辑规则，沿用 `CanvasStrings.delegate`。

- 容器的更多菜单有三种内容展开策略。默认自动扩大并逐层推动下方元素。裁剪只显示边界内的内容。等比缩放会将内容整体缩小到容器内。容器各页按最高内容共享视口，切换时避免外层布局跳动。编辑时显示收起布局。
- 拖动到目标容器内部，阴影显示 550 毫秒后移入，重叠时优先选择更深、更小的目标。组件过大时先等比缩小。图层操作以本容器当前页为单位，到最上层再向前即回到父级。移空并保存后即可删除容器。
- 在当前容器的翻页边缘停留 550 毫秒可以移到另一页，阴影大小跟随容器。默认左右边缘，设置 pageAxis 可改为上下，reversePages 可反向。也可从更多菜单指定已有页或移到新页。
- 拖动内框时中心吸附网格，拖动外围时边缘可以对齐、相接或复用本页的水平和垂直间距。等距命中时两处会同时显示等号。拖动角点保持原有缩放逻辑。
- 所有层共用一个编辑事务和 Android 绑定集合。容器内坐标以父页左上角为原点，保存时记录 parent 和 overflow，旧版记录仍在根画布。

## 由调用项目实现翻页

同一个 `pagerBuilder` 在每个有多页的区域调用。通过 `pages.scope.id`、`depth` 和 `size` 判断位置。根画布 ID 是空字符串，深度为 0。宿主可以按层控制哪些区域参与手势竞争。默认同向手势由嵌套的内层识别器先处理，禁用内层识别器会让父层接收手势。自定义翻页组件必须遵守 `pages.enabled`，每次只调用所在区域的 `pages.select`。

```dart
SystemWidgetCanvas(
  key: canvas,
  area: const Size(350, 350),
  growVertically: true,
  gesturePolicy: (scope, gesture) => switch (gesture) {
    CanvasGesture.swipe => scope.depth > 0, // 只在子容器中滑动
    CanvasGesture.edge => true,             // 各层允许边缘停留
    CanvasGesture.enter => true,            // 允许拖入容器
  },
  pagerBuilder: (_, pages) => TodayWidgetDeck(pages: pages, paper: paper),
  onScopePageChanged: (scope, index) => debugPrint('${scope.id} → $index'),
)
```

`canvas.currentState?.showPage(index, container: id)` 控制指定容器，省略 container 控制根画布。index 是从零开始的显示序号。`pageOf(id)` 返回内部页 ID，删除空页后不保证连续。`parentOf(handle)` 返回所属容器 ID，根层返回 null。原来的 `onPageChanged` 仅报告根画布翻页。

Today 的实际入口在 [today.dart](../../default-project/lib/folio/today.dart)，手势、绘制和松手判定都在项目内的 [today_widget_deck.dart](../../default-project/lib/folio/today_widget_deck.dart)。其他项目可以直接写自己的 Widget，包内不需要登记效果名称。

```dart
SystemWidgetCanvas(
  area: const Size(350, 350),
  growVertically: true,
  allowPageSwipe: expanded,
  pagerBuilder: (_, pages) => TodayWidgetDeck(pages: pages, paper: paper),
)
```

### 只改默认翻页的视觉效果

保留 PageView 的拖动、惯性和停靠，在调用处用 pageTransitionBuilder 包住页面。distance 为相对视口中心的有符号页数，当前页居中时为 0，下一页尚未进入时为 1。下面让页面纵向移动并随手指淡入淡出。要反向翻页可加 reversePages: true。

```dart
SystemWidgetCanvas(
  area: const Size(350, 350),
  pageAxis: Axis.vertical,
  pageTransitionBuilder: (_, distance, child) => Opacity(
    opacity: 1 - distance.abs().clamp(0.0, 1.0),
    child: child,
  ),
)
```

### 接管手势、叠放和换页时机

传入 pagerBuilder 后，包跳过整个 PageView。调用项目可用 pages.stack 保留页面，用 pages.select(index) 提交换页。直接使用 pages.buildPage(index) 时，调用方负责保持页面挂载。下例仅在双击时切到下一页，横竖拖动都留给父级。

```dart
SystemWidgetCanvas(
  area: const Size(350, 350),
  pagerBuilder: (context, pages) => GestureDetector(
    behavior: HitTestBehavior.opaque,
    onDoubleTap: pages.enabled
        ? () => pages.select((pages.index + 1) % pages.count)
        : null,
    child: pages.stack(
      visible: [pages.index],
      wrap: (_, page) => page,
    ),
  ),
)
```

- pages.index 和 pages.count 代表当前序号与总页数。序号从 0 开始，按显示顺序连续排列。pages.size 是这轮布局的实际画布尺寸。
- 自定义手势应遵守 pages.enabled。编辑期间和只有一页时，画布直接展示内容，不调用 pagerBuilder。画布负责长按编辑，接入方可以在编辑时用 onEditingChanged 暂停外层手势。
- 同一页最多挂载一次。叠放时给每页稳定的 Key，使用 IgnorePointer 隔离下层点击。动画应只改变外层变换，避免逐帧改变原生视图大小。
- Today 用横向拖动保留纵向滚动，拖动时两张卡逐渐缩小。松手时根据绘制所用的矩形判断重叠，分离后提交下一页，将旧页从下层移回。仍有重叠、反向拖回或手势取消均回弹。只需修改调用方的手势和矩形计算即可替换这一行为。

## 宿主与手势

- allowPageSwipe 控制浏览时的左右翻页。设为 false 时，父级可以接收横向拖动，通过 canvas.currentState?.showPage(index) 切换到指定页。index 从 0 开始。onPageChanged 返回浏览时选中的页序号。
- allowEdgePaging 控制编辑时拖至边缘翻页。allowAutoScroll 控制拖到上下边缘时的滚动和添加后的自动定位。外层有自己的翻页与滚动逻辑时可以分别关闭。编辑模式下，用户仍能在空白处上下滚动。
- onEditingChanged 在进入和结束编辑时分别传入 true 和 false，父级可据此暂停自己的面板切换手势。Today 在展开后启用画布横滑，编辑时阻止外层切页。进入与退出 Today 的动画期间保持原生组件挂载。
- 浏览时预加载相邻页，所有页面共用最高一页的滚动范围。这样横向滑动时，外层列表的纵向位置保持不变，内容较少的页面下方会有留白。

## 布局与操作

- Today 在纵向滚动容器中启用 growVertically。area.height 用来换算保存的坐标，内容高度随最下方组件增长。新组件优先填入当前页的空位，空间不足时往下接。旧版自动分页的布局会按页顺序纵向拼接，首次保存后使用新的分页记录。固定区域项目可以保留默认的有限高度和溢出分页。
- 点击 Today 的添加入口或长按画布空白处选择组件。平时只显示组件。长按组件进入编辑，保持按住可直接移动。拖动四角缩放，拖到视口上边或下边可滚动。编辑中点按其他组件即可切换，也可以直接拖动另一个组件。点编辑栏的加号或长按画布空白处可以继续添加。对齐面板可指定同页的参照组件，按外边、中心线或尺寸对齐，固定比例组件保留原始比例。空白处上下滑动可滚动画布。
- 画布占屏幕宽度至少 75% 时显示 16 列，至少 37.5% 时显示 8 列，更窄时显示 4 列。横纵共用方格边长。编辑时自动测量实际显示宽度，父级有已知变换时可显式传入逻辑像素 `displayWidth`。保存设计尺寸，有限高度按整体等比适配并在顶部居中，纵向画布按宽度等比缩放。
- 内框移动吸附中心，外围移动吸附边缘和间距，缩放吸附活动边角。容器中线、网格与同页组件使用同一套坐标，红线显示吸附结果。对齐菜单默认以容器为参照，纵向容器以本页内容和最小设计高度的较大值计算中线，排除编辑时的额外滚动空间。选择另一组件作为参照后，可在纵向画布使用“插到上方 / 插到下方”腾出一整行。自由拖动允许叠放。
- 选中系统组件后，在更多面板勾选“视觉对齐”。Android 在本机对同一视图的缩小副本进行透明度和背景颜色分析，预览引擎读取已渲染的画面。只回传归一化边界。检测到的区域同时用于选框、拖动、缩放和菜单，缩放期间使用当前内容比例，松手后按新布局复测。异步响应按视图和请求版本隔离。透明阴影、同色背景及动态内容可能影响识别，无法识别时可使用完整边框。未开启的组件不采样。
- 将手指拖到画布左、右边缘停留 550 毫秒可跨页。最后一页还有其他组件时，拖到右边缘可新建页。顶部更多菜单也能指定目标页、新建页或关闭吸附。空页自动消失。保存后在画布上左右滑动浏览已有页。
- 点勾一次保存本轮所有组件的位置和尺寸，点叉撤销本轮所有布局调整并释放本次新增的绑定。图层顺序和视觉对齐随布局保存或撤销。外部配置和确认移除立即生效。画布按实例 handle 保存相对坐标与页码。可调整的组件松手后按支持范围重新布局，固定组件锁定比例并缩放原生画面。第三方组件内部的排版与内容由提供方控制。

如需自定义编辑界面，可单独使用 pickSystemWidget、CanvasGeometry、WidgetSelection 和 widgetHostSize。运行 flutter test 验证选区几何与嵌套滚动手势。
