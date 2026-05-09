import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:intl/intl.dart' as intl;

import 'app_localizations_en.dart';
import 'app_localizations_ja.dart';
import 'app_localizations_ko.dart';
import 'app_localizations_zh.dart';

// ignore_for_file: type=lint

/// Callers can lookup localized strings with an instance of AppLocalizations
/// returned by `AppLocalizations.of(context)`.
///
/// Applications need to include `AppLocalizations.delegate()` in their app's
/// `localizationDelegates` list, and the locales they support in the app's
/// `supportedLocales` list. For example:
///
/// ```dart
/// import 'l10n/app_localizations.dart';
///
/// return MaterialApp(
///   localizationsDelegates: AppLocalizations.localizationsDelegates,
///   supportedLocales: AppLocalizations.supportedLocales,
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
/// be consistent with the languages listed in the AppLocalizations.supportedLocales
/// property.
abstract class AppLocalizations {
  AppLocalizations(String locale)
    : localeName = intl.Intl.canonicalizedLocale(locale.toString());

  final String localeName;

  static AppLocalizations of(BuildContext context) {
    return Localizations.of<AppLocalizations>(context, AppLocalizations)!;
  }

  static const LocalizationsDelegate<AppLocalizations> delegate =
      _AppLocalizationsDelegate();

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
    Locale('zh', 'CN'),
    Locale('zh', 'TW'),
    Locale('en'),
    Locale('ja'),
    Locale('ko'),
    Locale('zh'),
  ];

  /// The application title
  ///
  /// In en, this message translates to:
  /// **'Tiger'**
  String get appTitle;

  /// Home navigation label
  ///
  /// In en, this message translates to:
  /// **'Home'**
  String get home;

  /// Profile management page title
  ///
  /// In en, this message translates to:
  /// **'Profiles'**
  String get profiles;

  /// Device spoofing page title
  ///
  /// In en, this message translates to:
  /// **'Device Mask'**
  String get deviceMask;

  /// SIM card spoofing page title
  ///
  /// In en, this message translates to:
  /// **'SIM Mask'**
  String get simMask;

  /// Location spoofing page title
  ///
  /// In en, this message translates to:
  /// **'Location'**
  String get locationMask;

  /// Application hiding page title
  ///
  /// In en, this message translates to:
  /// **'App Hide'**
  String get appHide;

  /// Network proxy page title
  ///
  /// In en, this message translates to:
  /// **'Network'**
  String get netProxy;

  /// WASM plugin management page title
  ///
  /// In en, this message translates to:
  /// **'Plugins'**
  String get plugins;

  /// Automation schedule page title
  ///
  /// In en, this message translates to:
  /// **'Schedule'**
  String get schedule;

  /// Hook call tracer page title
  ///
  /// In en, this message translates to:
  /// **'Hook Tracer'**
  String get hookTracer;

  /// Settings page title
  ///
  /// In en, this message translates to:
  /// **'Settings'**
  String get settings;

  /// System diagnostics page title
  ///
  /// In en, this message translates to:
  /// **'Diagnostics'**
  String get diagnostics;

  /// Label for the currently active profile
  ///
  /// In en, this message translates to:
  /// **'Active Profile'**
  String get activeProfile;

  /// Shown when no profile is activated
  ///
  /// In en, this message translates to:
  /// **'No active profile'**
  String get noActiveProfile;

  /// Button to create a new profile
  ///
  /// In en, this message translates to:
  /// **'Create Profile'**
  String get createProfile;

  /// Button to edit a profile
  ///
  /// In en, this message translates to:
  /// **'Edit Profile'**
  String get editProfile;

  /// Button to delete a profile
  ///
  /// In en, this message translates to:
  /// **'Delete Profile'**
  String get deleteProfile;

  /// Button to duplicate a profile
  ///
  /// In en, this message translates to:
  /// **'Duplicate'**
  String get duplicateProfile;

  /// Button to export a profile
  ///
  /// In en, this message translates to:
  /// **'Export'**
  String get exportProfile;

  /// Button to import a profile
  ///
  /// In en, this message translates to:
  /// **'Import'**
  String get importProfile;

  /// Button to activate a profile
  ///
  /// In en, this message translates to:
  /// **'Activate'**
  String get activate;

  /// Button to deactivate a profile
  ///
  /// In en, this message translates to:
  /// **'Deactivate'**
  String get deactivate;

  /// Button to generate a new device fingerprint
  ///
  /// In en, this message translates to:
  /// **'Generate Fingerprint'**
  String get generateFingerprint;

  /// AI validator naturalness score label
  ///
  /// In en, this message translates to:
  /// **'Natural Score'**
  String get naturalScore;

  /// Root framework detection status
  ///
  /// In en, this message translates to:
  /// **'Root Status'**
  String get rootStatus;

  /// tigerd daemon status label
  ///
  /// In en, this message translates to:
  /// **'Daemon Status'**
  String get tigerdStatus;

  /// Status indicator for running state
  ///
  /// In en, this message translates to:
  /// **'Running'**
  String get running;

  /// Status indicator for stopped state
  ///
  /// In en, this message translates to:
  /// **'Stopped'**
  String get stopped;

  /// Generic error label
  ///
  /// In en, this message translates to:
  /// **'Error'**
  String get error;

  /// Generic success label
  ///
  /// In en, this message translates to:
  /// **'Success'**
  String get success;

  /// Cancel button label
  ///
  /// In en, this message translates to:
  /// **'Cancel'**
  String get cancel;

  /// Confirm button label
  ///
  /// In en, this message translates to:
  /// **'Confirm'**
  String get confirm;

  /// Save button label
  ///
  /// In en, this message translates to:
  /// **'Save'**
  String get save;

  /// International crypto mode label
  ///
  /// In en, this message translates to:
  /// **'International (AES-256-GCM)'**
  String get cryptoModeInternational;

  /// Chinese national crypto mode label
  ///
  /// In en, this message translates to:
  /// **'Chinese (SM4-GCM)'**
  String get cryptoModeChinese;
}

class _AppLocalizationsDelegate
    extends LocalizationsDelegate<AppLocalizations> {
  const _AppLocalizationsDelegate();

  @override
  Future<AppLocalizations> load(Locale locale) {
    return SynchronousFuture<AppLocalizations>(lookupAppLocalizations(locale));
  }

  @override
  bool isSupported(Locale locale) =>
      <String>['en', 'ja', 'ko', 'zh'].contains(locale.languageCode);

  @override
  bool shouldReload(_AppLocalizationsDelegate old) => false;
}

AppLocalizations lookupAppLocalizations(Locale locale) {
  // Lookup logic when language+country codes are specified.
  switch (locale.languageCode) {
    case 'zh':
      {
        switch (locale.countryCode) {
          case 'CN':
            return AppLocalizationsZhCn();
          case 'TW':
            return AppLocalizationsZhTw();
        }
        break;
      }
  }

  // Lookup logic when only language code is specified.
  switch (locale.languageCode) {
    case 'en':
      return AppLocalizationsEn();
    case 'ja':
      return AppLocalizationsJa();
    case 'ko':
      return AppLocalizationsKo();
    case 'zh':
      return AppLocalizationsZh();
  }

  throw FlutterError(
    'AppLocalizations.delegate failed to load unsupported locale "$locale". This is likely '
    'an issue with the localizations generation tool. Please file an issue '
    'on GitHub with a reproducible sample app and the gen-l10n configuration '
    'that was used.',
  );
}
