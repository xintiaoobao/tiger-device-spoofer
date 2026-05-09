// ignore: unused_import
import 'package:intl/intl.dart' as intl;
import 'app_localizations.dart';

// ignore_for_file: type=lint

/// The translations for Korean (`ko`).
class AppLocalizationsKo extends AppLocalizations {
  AppLocalizationsKo([String locale = 'ko']) : super(locale);

  @override
  String get appTitle => 'Tiger';

  @override
  String get home => '홈';

  @override
  String get profiles => '프로필';

  @override
  String get deviceMask => '기기 위장';

  @override
  String get simMask => 'SIM 위장';

  @override
  String get locationMask => '위치 위장';

  @override
  String get appHide => '앱 숨기기';

  @override
  String get netProxy => '네트워크';

  @override
  String get plugins => '플러그인';

  @override
  String get schedule => '스케줄';

  @override
  String get hookTracer => 'Hook 추적기';

  @override
  String get settings => '설정';

  @override
  String get diagnostics => '진단';

  @override
  String get activeProfile => '활성 프로필';

  @override
  String get noActiveProfile => '활성 프로필 없음';

  @override
  String get createProfile => '프로필 생성';

  @override
  String get editProfile => '프로필 편집';

  @override
  String get deleteProfile => '프로필 삭제';

  @override
  String get duplicateProfile => '복제';

  @override
  String get exportProfile => '내보내기';

  @override
  String get importProfile => '가져오기';

  @override
  String get activate => '활성화';

  @override
  String get deactivate => '비활성화';

  @override
  String get generateFingerprint => '지문 생성';

  @override
  String get naturalScore => '자연도 점수';

  @override
  String get rootStatus => 'Root 상태';

  @override
  String get tigerdStatus => '데몬 상태';

  @override
  String get running => '실행 중';

  @override
  String get stopped => '중지됨';

  @override
  String get error => '오류';

  @override
  String get success => '성공';

  @override
  String get cancel => '취소';

  @override
  String get confirm => '확인';

  @override
  String get save => '저장';

  @override
  String get cryptoModeInternational => '국제 모드 (AES-256-GCM)';

  @override
  String get cryptoModeChinese => '중국 국가암호 모드 (SM4-GCM)';
}
