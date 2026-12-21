// ignore: unused_import
import 'package:intl/intl.dart' as intl;

import 'canvas_strings.dart';

// ignore_for_file: type=lint

/// The translations for English (`en`).
class CanvasStringsEn extends CanvasStrings {
  CanvasStringsEn([String locale = 'en']) : super(locale);

  @override
  String get add => 'Add widget';

  @override
  String get manage => 'Manage widgets';

  @override
  String get search => 'Search widgets or apps';

  @override
  String get empty => 'No matching widgets';

  @override
  String get all => 'All';

  @override
  String get local => 'Desktop';

  @override
  String get system => 'System';

  @override
  String get align => 'Align and resize';

  @override
  String get container => 'Canvas';

  @override
  String get left => 'Left';

  @override
  String get center => 'Center';

  @override
  String get right => 'Right';

  @override
  String get top => 'Top';

  @override
  String get middle => 'Middle';

  @override
  String get bottom => 'Bottom';

  @override
  String get width => 'Width';

  @override
  String get height => 'Height';

  @override
  String get size => 'Both';

  @override
  String get locked => 'Aspect ratio locked';

  @override
  String get cancel => 'Cancel';

  @override
  String get save => 'Save';

  @override
  String pageLabel(int page) {
    return 'Page $page';
  }

  @override
  String movePage(int page) {
    return 'Move to page $page';
  }

  @override
  String get newPage => 'Move to new page';

  @override
  String get snap => 'Snap to guides';

  @override
  String get optical => 'Visual alignment';

  @override
  String get detect => 'Detect visible edges';

  @override
  String get noEdges => 'Could not detect edges. Using the full widget.';

  @override
  String get configure => 'Configure';

  @override
  String get bind => 'Bind again';

  @override
  String get backward => 'Send backward';

  @override
  String get forward => 'Bring forward';

  @override
  String get remove => 'Remove widget';

  @override
  String confirm(String name) {
    return 'Remove $name now? This cannot be undone.';
  }

  @override
  String get fixed => 'Fixed ratio';

  @override
  String get flexible => 'Resizable';

  @override
  String get tools => 'Widget options';

  @override
  String get hint => 'Drag to move · Pull corners to resize';

  @override
  String get added => 'Already added';

  @override
  String get select => 'Select a widget to edit';

  @override
  String get above => 'Insert above';

  @override
  String get below => 'Insert below';

  @override
  String get edit => 'Edit';

  @override
  String get group => 'Container';

  @override
  String get groupDesc => 'Independent pages · Nest widgets';

  @override
  String get grow => 'Expand and move items below';

  @override
  String get crop => 'Clip overflow';

  @override
  String get fit => 'Scale to fit';

  @override
  String get lift => 'Move to parent container';

  @override
  String get addInside => 'Add inside';

  @override
  String get root => 'Canvas';

  @override
  String get notEmpty =>
      'Move the contents out before removing this container.';

  @override
  String get rules => 'Editing guide';

  @override
  String get gripTitle => 'Move and resize';

  @override
  String get gripHelp =>
      'Drag the inner box to snap the center to guides. Pull a corner to resize against the grid. Turn off snapping in widget options for free movement.';

  @override
  String get spaceTitle => 'Edges and equal spacing';

  @override
  String get spaceHelp =>
      'Drag outside the inner box to line up nearby edges or touch the next widget. Matching marks show the original gap and the new equal gap, horizontally or vertically.';

  @override
  String get treeTitle => 'Select overlapping items';

  @override
  String get treeHelp =>
      'Tap the toolbar title to open the tree. Expand a container and choose any page or widget. Tap the container name to edit its frame.';

  @override
  String get nestTitle => 'Containers and layers';

  @override
  String get nestHelp =>
      'Add a container with +. Select it and tap + again to add inside. Hold a widget over a container until the shade fills to move it in. Bring a topmost item forward again to move it out one level.';

  @override
  String get overflowTitle => 'When content expands';

  @override
  String get overflowHelp =>
      'Choose expand, clip or scale in the container options. Expansion pushes the items below it down. Editing uses the collapsed layout.';

  @override
  String get pageTitle => 'Local pages';

  @override
  String get pageHelp =>
      'Hold at a shaded edge to move between pages. At the last page, leave another item behind to create a page. Inner containers take priority unless the desktop overrides gestures.';

  @override
  String get saveTitle => 'Save and cancel';

  @override
  String get saveHelp =>
      'The check saves all edits. The cross discards layout changes and new widgets. Confirmed removals and external configuration are immediate.';
}
