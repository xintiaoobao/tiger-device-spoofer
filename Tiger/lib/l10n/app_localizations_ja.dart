// ignore: unused_import
import 'package:intl/intl.dart' as intl;
import 'app_localizations.dart';

// ignore_for_file: type=lint

/// The translations for Japanese (`ja`).
class AppLocalizationsJa extends AppLocalizations {
  AppLocalizationsJa([String locale = 'ja']) : super(locale);

  @override
  String get appTitle => 'Tiger';

  @override
  String get home => 'ホーム';

  @override
  String get profiles => 'プロファイル';

  @override
  String get deviceMask => 'デバイス偽装';

  @override
  String get simMask => 'SIM偽装';

  @override
  String get locationMask => '位置偽装';

  @override
  String get appHide => 'アプリ非表示';

  @override
  String get netProxy => 'ネットワーク';

  @override
  String get plugins => 'プラグイン';

  @override
  String get schedule => 'スケジュール';

  @override
  String get hookTracer => 'Hookトレーサー';

  @override
  String get settings => '設定';

  @override
  String get diagnostics => '診断';

  @override
  String get activeProfile => '有効なプロファイル';

  @override
  String get noActiveProfile => 'プロファイル未選択';

  @override
  String get createProfile => 'プロファイル作成';

  @override
  String get editProfile => 'プロファイル編集';

  @override
  String get deleteProfile => 'プロファイル削除';

  @override
  String get duplicateProfile => '複製';

  @override
  String get exportProfile => 'エクスポート';

  @override
  String get importProfile => 'インポート';

  @override
  String get activate => '有効化';

  @override
  String get deactivate => '無効化';

  @override
  String get generateFingerprint => 'フィンガープリント生成';

  @override
  String get naturalScore => '自然度スコア';

  @override
  String get rootStatus => 'Root状態';

  @override
  String get tigerdStatus => 'デーモン状態';

  @override
  String get running => '実行中';

  @override
  String get stopped => '停止';

  @override
  String get error => 'エラー';

  @override
  String get success => '成功';

  @override
  String get cancel => 'キャンセル';

  @override
  String get confirm => '確認';

  @override
  String get save => '保存';

  @override
  String get cryptoModeInternational => '国際モード (AES-256-GCM)';

  @override
  String get cryptoModeChinese => '中国国密モード (SM4-GCM)';
}
