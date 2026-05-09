import 'package:flutter/material.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_gen/gen_l10n/app_localizations.dart';

import '../features/settings/providers/settings_providers.dart';
import 'router/router.dart';
import 'theme/tiger_theme.dart';

/// Root application widget for Tiger Device Spoofer.
class TigerApp extends ConsumerWidget {
  const TigerApp({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final router = ref.watch(routerProvider);
    final settings = ref.watch(settingsProvider);

    return MaterialApp.router(
      title: 'Tiger',
      debugShowCheckedModeBanner: false,

      // Theme — driven by settings provider
      theme: TigerTheme.light(),
      darkTheme: TigerTheme.dark(),
      themeMode: settings.themeMode,

      // Routing
      routerConfig: router,

      // Localization — driven by settings provider
      locale: settings.language.locale,
      localizationsDelegates: const [
        AppLocalizations.delegate,
        GlobalMaterialLocalizations.delegate,
        GlobalWidgetsLocalizations.delegate,
        GlobalCupertinoLocalizations.delegate,
      ],
      supportedLocales: AppLocalizations.supportedLocales,
    );
  }
}
