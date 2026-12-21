import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:intl/intl.dart' as intl;

import 'canvas_strings_en.dart';
import 'canvas_strings_zh.dart';

// ignore_for_file: type=lint

/// Callers can lookup localized strings with an instance of CanvasStrings
/// returned by `CanvasStrings.of(context)`.
///
/// Applications need to include `CanvasStrings.delegate()` in their app's
/// `localizationDelegates` list, and the locales they support in the app's
/// `supportedLocales` list. For example:
///
/// ```dart
/// import 'l10n/canvas_strings.dart';
///
/// return MaterialApp(
///   localizationsDelegates: CanvasStrings.localizationsDelegates,
///   supportedLocales: CanvasStrings.supportedLocales,
///   home: MyApplicationHome(),
/// );
/// ```
///
/// ## Update pubspec.yaml
///
/// Please make sure to update your pubspec.yaml to include the following
/// packages:
///
/// ```yaml
/// dependencies:
///   # Internationalization support.
///   flutter_localizations:
///     sdk: flutter
///   intl: any # Use the pinned version from flutter_localizations
///
///   # Rest of dependencies
/// ```
///
/// ## iOS Applications
///
/// iOS applications define key application metadata, including supported
/// locales, in an Info.plist file that is built into the application bundle.
/// To configure the locales supported by your app, you’ll need to edit this
/// file.
///
/// First, open your project’s ios/Runner.xcworkspace Xcode workspace file.
/// Then, in the Project Navigator, open the Info.plist file under the Runner
/// project’s Runner folder.
///
/// Next, select the Information Property List item, select Add Item from the
/// Editor menu, then select Localizations from the pop-up menu.
///
/// Select and expand the newly-created Localizations item then, for each
/// locale your application supports, add a new item and select the locale
/// you wish to add from the pop-up menu in the Value field. This list should
/// be consistent with the languages listed in the CanvasStrings.supportedLocales
/// property.
abstract class CanvasStrings {
  CanvasStrings(String locale)
    : localeName = intl.Intl.canonicalizedLocale(locale.toString());

  final String localeName;

  static CanvasStrings of(BuildContext context) {
    return Localizations.of<CanvasStrings>(context, CanvasStrings)!;
  }

  static const LocalizationsDelegate<CanvasStrings> delegate =
      _CanvasStringsDelegate();

  /// A list of this localizations delegate along with the default localizations
  /// delegates.
  ///
  /// Returns a list of localizations delegates containing this delegate along with
  /// GlobalMaterialLocalizations.delegate, GlobalCupertinoLocalizations.delegate,
  /// and GlobalWidgetsLocalizations.delegate.
  ///
  /// Additional delegates can be added by appending to this list in
  /// MaterialApp. This list does not have to be used at all if a custom list
  /// of delegates is preferred or required.
  static const List<LocalizationsDelegate<dynamic>> localizationsDelegates =
      <LocalizationsDelegate<dynamic>>[
        delegate,
        GlobalMaterialLocalizations.delegate,
        GlobalCupertinoLocalizations.delegate,
        GlobalWidgetsLocalizations.delegate,
      ];

  /// A list of this localizations delegate's supported locales.
  static const List<Locale> supportedLocales = <Locale>[
    Locale('en'),
    Locale('zh'),
  ];

  /// No description provided for @add.
  ///
  /// In en, this message translates to:
  /// **'Add widget'**
  String get add;

  /// No description provided for @manage.
  ///
  /// In en, this message translates to:
  /// **'Manage widgets'**
  String get manage;

  /// No description provided for @search.
  ///
  /// In en, this message translates to:
  /// **'Search widgets or apps'**
  String get search;

  /// No description provided for @empty.
  ///
  /// In en, this message translates to:
  /// **'No matching widgets'**
  String get empty;

  /// No description provided for @all.
  ///
  /// In en, this message translates to:
  /// **'All'**
  String get all;

  /// No description provided for @local.
  ///
  /// In en, this message translates to:
  /// **'Desktop'**
  String get local;

  /// No description provided for @system.
  ///
  /// In en, this message translates to:
  /// **'System'**
  String get system;

  /// No description provided for @align.
  ///
  /// In en, this message translates to:
  /// **'Align and resize'**
  String get align;

  /// No description provided for @container.
  ///
  /// In en, this message translates to:
  /// **'Canvas'**
  String get container;

  /// No description provided for @left.
  ///
  /// In en, this message translates to:
  /// **'Left'**
  String get left;

  /// No description provided for @center.
  ///
  /// In en, this message translates to:
  /// **'Center'**
  String get center;

  /// No description provided for @right.
  ///
  /// In en, this message translates to:
  /// **'Right'**
  String get right;

  /// No description provided for @top.
  ///
  /// In en, this message translates to:
  /// **'Top'**
  String get top;

  /// No description provided for @middle.
  ///
  /// In en, this message translates to:
  /// **'Middle'**
  String get middle;

  /// No description provided for @bottom.
  ///
  /// In en, this message translates to:
  /// **'Bottom'**
  String get bottom;

  /// No description provided for @width.
  ///
  /// In en, this message translates to:
  /// **'Width'**
  String get width;

  /// No description provided for @height.
  ///
  /// In en, this message translates to:
  /// **'Height'**
  String get height;

  /// No description provided for @size.
  ///
  /// In en, this message translates to:
  /// **'Both'**
  String get size;

  /// No description provided for @locked.
  ///
  /// In en, this message translates to:
  /// **'Aspect ratio locked'**
  String get locked;

  /// No description provided for @cancel.
  ///
  /// In en, this message translates to:
  /// **'Cancel'**
  String get cancel;

  /// No description provided for @save.
  ///
  /// In en, this message translates to:
  /// **'Save'**
  String get save;

  /// No description provided for @pageLabel.
  ///
  /// In en, this message translates to:
  /// **'Page {page}'**
  String pageLabel(int page);

  /// No description provided for @movePage.
  ///
  /// In en, this message translates to:
  /// **'Move to page {page}'**
  String movePage(int page);

  /// No description provided for @newPage.
  ///
  /// In en, this message translates to:
  /// **'Move to new page'**
  String get newPage;

  /// No description provided for @snap.
  ///
  /// In en, this message translates to:
  /// **'Snap to guides'**
  String get snap;

  /// No description provided for @optical.
  ///
  /// In en, this message translates to:
  /// **'Visual alignment'**
  String get optical;

  /// No description provided for @detect.
  ///
  /// In en, this message translates to:
  /// **'Detect visible edges'**
  String get detect;

  /// No description provided for @noEdges.
  ///
  /// In en, this message translates to:
  /// **'Could not detect edges. Using the full widget.'**
  String get noEdges;

  /// No description provided for @configure.
  ///
  /// In en, this message translates to:
  /// **'Configure'**
  String get configure;

  /// No description provided for @bind.
  ///
  /// In en, this message translates to:
  /// **'Bind again'**
  String get bind;

  /// No description provided for @backward.
  ///
  /// In en, this message translates to:
  /// **'Send backward'**
  String get backward;

  /// No description provided for @forward.
  ///
  /// In en, this message translates to:
  /// **'Bring forward'**
  String get forward;

  /// No description provided for @remove.
  ///
  /// In en, this message translates to:
  /// **'Remove widget'**
  String get remove;

  /// No description provided for @confirm.
  ///
  /// In en, this message translates to:
  /// **'Remove {name} now? This cannot be undone.'**
  String confirm(String name);

  /// No description provided for @fixed.
  ///
  /// In en, this message translates to:
  /// **'Fixed ratio'**
  String get fixed;

  /// No description provided for @flexible.
  ///
  /// In en, this message translates to:
  /// **'Resizable'**
  String get flexible;

  /// No description provided for @tools.
  ///
  /// In en, this message translates to:
  /// **'Widget options'**
  String get tools;

  /// No description provided for @hint.
  ///
  /// In en, this message translates to:
  /// **'Drag to move · Pull corners to resize'**
  String get hint;

  /// No description provided for @added.
  ///
  /// In en, this message translates to:
  /// **'Already added'**
  String get added;

  /// No description provided for @select.
  ///
  /// In en, this message translates to:
  /// **'Select a widget to edit'**
  String get select;

  /// No description provided for @above.
  ///
  /// In en, this message translates to:
  /// **'Insert above'**
  String get above;

  /// No description provided for @below.
  ///
  /// In en, this message translates to:
  /// **'Insert below'**
  String get below;

  /// No description provided for @edit.
  ///
  /// In en, this message translates to:
  /// **'Edit'**
  String get edit;

  /// No description provided for @group.
  ///
  /// In en, this message translates to:
  /// **'Container'**
  String get group;

  /// No description provided for @groupDesc.
  ///
  /// In en, this message translates to:
  /// **'Independent pages · Nest widgets'**
  String get groupDesc;

  /// No description provided for @grow.
  ///
  /// In en, this message translates to:
  /// **'Expand and move items below'**
  String get grow;

  /// No description provided for @crop.
  ///
  /// In en, this message translates to:
  /// **'Clip overflow'**
  String get crop;

  /// No description provided for @fit.
  ///
  /// In en, this message translates to:
  /// **'Scale to fit'**
  String get fit;

  /// No description provided for @lift.
  ///
  /// In en, this message translates to:
  /// **'Move to parent container'**
  String get lift;

  /// No description provided for @addInside.
  ///
  /// In en, this message translates to:
  /// **'Add inside'**
  String get addInside;

  /// No description provided for @root.
  ///
  /// In en, this message translates to:
  /// **'Canvas'**
  String get root;

  /// No description provided for @notEmpty.
  ///
  /// In en, this message translates to:
  /// **'Move the contents out before removing this container.'**
  String get notEmpty;

  /// No description provided for @rules.
  ///
  /// In en, this message translates to:
  /// **'Editing guide'**
  String get rules;

  /// No description provided for @gripTitle.
  ///
  /// In en, this message translates to:
  /// **'Move and resize'**
  String get gripTitle;

  /// No description provided for @gripHelp.
  ///
  /// In en, this message translates to:
  /// **'Drag the inner box to snap the center to guides. Pull a corner to resize against the grid. Turn off snapping in widget options for free movement.'**
  String get gripHelp;

  /// No description provided for @spaceTitle.
  ///
  /// In en, this message translates to:
  /// **'Edges and equal spacing'**
  String get spaceTitle;

  /// No description provided for @spaceHelp.
  ///
  /// In en, this message translates to:
  /// **'Drag outside the inner box to line up nearby edges or touch the next widget. Matching marks show the original gap and the new equal gap, horizontally or vertically.'**
  String get spaceHelp;

  /// No description provided for @treeTitle.
  ///
  /// In en, this message translates to:
  /// **'Select overlapping items'**
  String get treeTitle;

  /// No description provided for @treeHelp.
  ///
  /// In en, this message translates to:
  /// **'Tap the toolbar title to open the tree. Expand a container and choose any page or widget. Tap the container name to edit its frame.'**
  String get treeHelp;

  /// No description provided for @nestTitle.
  ///
  /// In en, this message translates to:
  /// **'Containers and layers'**
  String get nestTitle;

  /// No description provided for @nestHelp.
  ///
  /// In en, this message translates to:
  /// **'Add a container with +. Select it and tap + again to add inside. Hold a widget over a container until the shade fills to move it in. Bring a topmost item forward again to move it out one level.'**
  String get nestHelp;

  /// No description provided for @overflowTitle.
  ///
  /// In en, this message translates to:
  /// **'When content expands'**
  String get overflowTitle;

  /// No description provided for @overflowHelp.
  ///
  /// In en, this message translates to:
  /// **'Choose expand, clip or scale in the container options. Expansion pushes the items below it down. Editing uses the collapsed layout.'**
  String get overflowHelp;

  /// No description provided for @pageTitle.
  ///
  /// In en, this message translates to:
  /// **'Local pages'**
  String get pageTitle;

  /// No description provided for @pageHelp.
  ///
  /// In en, this message translates to:
  /// **'Hold at a shaded edge to move between pages. At the last page, leave another item behind to create a page. Inner containers take priority unless the desktop overrides gestures.'**
  String get pageHelp;

  /// No description provided for @saveTitle.
  ///
  /// In en, this message translates to:
  /// **'Save and cancel'**
  String get saveTitle;

  /// No description provided for @saveHelp.
  ///
  /// In en, this message translates to:
  /// **'The check saves all edits. The cross discards layout changes and new widgets. Confirmed removals and external configuration are immediate.'**
  String get saveHelp;
}

class _CanvasStringsDelegate extends LocalizationsDelegate<CanvasStrings> {
  const _CanvasStringsDelegate();

  @override
  Future<CanvasStrings> load(Locale locale) {
    return SynchronousFuture<CanvasStrings>(lookupCanvasStrings(locale));
  }

  @override
  bool isSupported(Locale locale) =>
      <String>['en', 'zh'].contains(locale.languageCode);

  @override
  bool shouldReload(_CanvasStringsDelegate old) => false;
}

CanvasStrings lookupCanvasStrings(Locale locale) {
  // Lookup logic when only language code is specified.
  switch (locale.languageCode) {
    case 'en':
      return CanvasStringsEn();
    case 'zh':
      return CanvasStringsZh();
  }

  throw FlutterError(
    'CanvasStrings.delegate failed to load unsupported locale "$locale". This is likely '
    'an issue with the localizations generation tool. Please file an issue '
    'on GitHub with a reproducible sample app and the gen-l10n configuration '
    'that was used.',
  );
}
