// ignore: unused_import
import 'package:intl/intl.dart' as intl;

import 'canvas_strings.dart';

// ignore_for_file: type=lint

/// The translations for Chinese (`zh`).
class CanvasStringsZh extends CanvasStrings {
  CanvasStringsZh([String locale = 'zh']) : super(locale);

  @override
  String get add => '添加组件';

  @override
  String get manage => '管理组件';

  @override
  String get search => '搜索组件或应用';

  @override
  String get empty => '没有匹配的组件';

  @override
  String get all => '全部';

  @override
  String get local => '桌面';

  @override
  String get system => '系统';

  @override
  String get align => '对齐和尺寸';

  @override
  String get container => '容器';

  @override
  String get left => '左对齐';

  @override
  String get center => '水平居中';

  @override
  String get right => '右对齐';

  @override
  String get top => '上对齐';

  @override
  String get middle => '垂直居中';

  @override
  String get bottom => '下对齐';

  @override
  String get width => '同宽';

  @override
  String get height => '同高';

  @override
  String get size => '相同尺寸';

  @override
  String get locked => '保持宽高比';

  @override
  String get cancel => '取消';

  @override
  String get save => '保存';

  @override
  String pageLabel(int page) {
    return '第 $page 页';
  }

  @override
  String movePage(int page) {
    return '移到第 $page 页';
  }

  @override
  String get newPage => '移到新页';

  @override
  String get snap => '吸附辅助线';

  @override
  String get optical => '视觉对齐';

  @override
  String get detect => '检测可见边缘';

  @override
  String get noEdges => '无法识别边缘，已使用组件完整范围';

  @override
  String get configure => '配置';

  @override
  String get bind => '重新绑定';

  @override
  String get backward => '下移一层';

  @override
  String get forward => '上移一层';

  @override
  String get remove => '移除组件';

  @override
  String confirm(String name) {
    return '立即移除「$name」？此操作无法撤销。';
  }

  @override
  String get fixed => '等比';

  @override
  String get flexible => '可调整';

  @override
  String get tools => '组件选项';

  @override
  String get hint => '拖动移动 · 拉动四角缩放';

  @override
  String get added => '已添加';

  @override
  String get select => '选择要编辑的组件';

  @override
  String get above => '插到上方';

  @override
  String get below => '插到下方';

  @override
  String get edit => '编辑';

  @override
  String get group => '容器';

  @override
  String get groupDesc => '独立翻页 · 可嵌套';

  @override
  String get grow => '自动扩大并推开下方组件';

  @override
  String get crop => '裁剪超出部分';

  @override
  String get fit => '等比缩放适应';

  @override
  String get lift => '移至上一级容器';

  @override
  String get addInside => '在容器内添加';

  @override
  String get root => '根画布';

  @override
  String get notEmpty => '请先移出内容，再移除容器。';

  @override
  String get rules => '编辑规则';

  @override
  String get gripTitle => '移动与缩放';

  @override
  String get gripHelp => '拖动中间方框，让中心吸附网格和中线。拖动四角缩放，让边缘吸附网格。可在更多选项中关闭吸附。';

  @override
  String get spaceTitle => '边缘与等距';

  @override
  String get spaceHelp => '拖动内框以外的区域可对齐其他组件的边缘或紧贴组件。两处相同标记代表沿水平或垂直方向复用了已有间距。';

  @override
  String get treeTitle => '选择重叠组件';

  @override
  String get treeHelp => '点工具栏标题打开层级树。展开容器后可跨页选择组件，点击容器名称可单独编辑外框。';

  @override
  String get nestTitle => '容器与图层';

  @override
  String get nestHelp =>
      '点加号添加容器。选中容器后点加号可在里面添加。拖到目标容器内停留，阴影填满后移入。组件已在最上层时再上移一次，就会移出一级。';

  @override
  String get overflowTitle => '内容展开';

  @override
  String get overflowHelp => '在容器选项中选择自动扩大、裁剪或缩放。自动扩大会推开下方组件，收起后恢复。编辑时使用收起布局。';

  @override
  String get pageTitle => '局部翻页';

  @override
  String get pageHelp => '拖动到有阴影的边缘停留可跨页。在末页留有其他组件时可继续新建页。默认优先处理内层容器，桌面可自定义手势。';

  @override
  String get saveTitle => '保存与撤销';

  @override
  String get saveHelp => '点勾保存整轮编辑。点叉撤销布局调整和本轮新增的组件。确认移除和外部配置会立即生效。';
}
