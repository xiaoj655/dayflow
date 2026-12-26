import 'dart:async';

import 'package:flutter/material.dart';

import 'app_colors.dart';

import 'package:flutter/services.dart';

import 'controllers/app_controller.dart';
import 'data/local_store.dart';
import 'data/mysql_repository.dart';
import 'data/sleep_repository.dart';
import 'pages/app_pages.dart';
import 'platform/focus_engine.dart';
import 'widgets/screen_viewport.dart';
import 'widgets/app_clock.dart';

const deviceChannel = MethodChannel('life_assistant/device');

/// A separate engine runs only while Android has scheduled a connected upload.
@pragma('vm:entry-point')
Future<void> sleepUpload() async {
  WidgetsFlutterBinding.ensureInitialized();
  final sync = SleepSync();
  var success = false;
  try {
    await sync.flush();
    success = true;
  } catch (error) {
    // Keep details out of logs. Android retries unacknowledged nights.
    debugPrint('Sleep sync failed: ${error.runtimeType}');
  } finally {
    await sync.channel.invokeMethod<void>('uploadFinished', {
      'success': success,
    });
  }
}

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  var isRound = false;
  try {
    isRound = await deviceChannel.invokeMethod<bool>('isScreenRound') ?? false;
  } on MissingPluginException {
    /* Native desktop tooling uses rectangular pages. */
  } on PlatformException {
    /* A missing shape hint must not prevent launch. */
  }
  if (isRound) {
    await SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
  }
  final controller = AppController(
    repository: await MySqlTaskRepository.load(),
    store: PreferenceStore(),
    engine: AndroidFocusEngine(),
  );
  runApp(
    MyApp(controller: controller, isRound: isRound, initializeController: true),
  );
}

class MyApp extends StatefulWidget {
  const MyApp({
    super.key,
    required this.controller,
    this.isRound = false,
    this.initializeController = false,
  });
  final AppController controller;
  final bool isRound;
  final bool initializeController;
  @override
  State<MyApp> createState() => _MyAppState();
}

class _MyAppState extends State<MyApp> with WidgetsBindingObserver {
  Timer? _ticker;
  int _seconds = 0;
  late String _today;
  late bool _ready;

  void _background(Future<void> Function() operation) {
    unawaited(
      Future<void>.sync(operation).catchError((Object error, StackTrace stack) {
        // Native state and local records remain available for the next retry.
        // Keep transient background failures out of the application's error zone.
        debugPrint('Background refresh failed: ${error.runtimeType}');
      }),
    );
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _today = widget.controller.today;
    _ready = !widget.initializeController;
    if (_ready) {
      _background(widget.controller.refresh);
      _startTicker();
    } else {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _background(_initialize);
      });
    }
  }

  Future<void> _initialize() async {
    try {
      await widget.controller.initialize();
    } catch (error) {
      debugPrint('Local restore failed: ${error.runtimeType}');
    }
    if (!mounted) return;
    _ready = true;
    if (WidgetsBinding.instance.lifecycleState == AppLifecycleState.resumed) {
      _startTicker();
    }
    _background(widget.controller.refresh);
  }

  void _startTicker() {
    _ticker?.cancel();
    _ticker = Timer.periodic(const Duration(seconds: 1), (_) {
      if (widget.controller.focus?.running == true) {
        _background(widget.controller.refreshFocus);
      }
      final today = widget.controller.today;
      if (today != _today) {
        if (widget.controller.date == _today) {
          _background(
            () => widget.controller.selectDate(DateTime.parse(today)),
          );
        }
        _today = today;
      }
      if (++_seconds % 30 == 0) _background(widget.controller.refresh);
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (!_ready) return;
    if (state == AppLifecycleState.resumed) {
      _startTicker();
      _background(widget.controller.refreshFocus);
      _background(widget.controller.refresh);
    } else {
      _ticker?.cancel();
    }
  }

  @override
  void dispose() {
    _ticker?.cancel();
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => MaterialApp(
    title: 'Dayflow',
    builder: (context, child) => AppClock(
      clock: widget.controller.clock,
      child: ScreenShape(isRound: widget.isRound, child: child!),
    ),
    debugShowCheckedModeBanner: false,
    theme: ThemeData(
      dialogTheme: const DialogThemeData(backgroundColor: AppColors.overlay),
      snackBarTheme: const SnackBarThemeData(
        backgroundColor: AppColors.overlay,
        contentTextStyle: TextStyle(
          fontFamily: 'Roboto',
          color: AppColors.text,
        ),
      ),
      brightness: Brightness.dark,
      scaffoldBackgroundColor: AppColors.background,
      colorScheme: const ColorScheme.dark(
        primary: accent,
        onSurface: AppColors.text,
        onPrimary: AppColors.onPrimary,
        surface: surface,
        surfaceContainer: AppColors.surfaceRaised,
        surfaceContainerHigh: AppColors.overlay,
        outline: AppColors.outline,
        outlineVariant: AppColors.track,
        secondary: AppColors.text,
        secondaryContainer: AppColors.overlay,
        onSecondaryContainer: AppColors.text,
        primaryContainer: AppColors.overlay,
        onPrimaryContainer: AppColors.text,
        surfaceTint: Colors.transparent,
        onSecondary: AppColors.background,
        onSurfaceVariant: AppColors.muted,
        tertiary: AppColors.muted,
        onTertiary: AppColors.background,
        error: AppColors.error,
      ),
      platform: TargetPlatform.android,
      useMaterial3: true,
      visualDensity: VisualDensity.standard,
      materialTapTargetSize: MaterialTapTargetSize.padded,
      iconButtonTheme: IconButtonThemeData(
        style: IconButton.styleFrom(minimumSize: const Size(48, 48)),
      ),
      splashFactory: NoSplash.splashFactory,
      highlightColor: Colors.transparent,
      textTheme: const TextTheme(
        titleLarge: TextStyle(
          fontSize: 22,
          fontWeight: FontWeight.w700,
          letterSpacing: -.5,
        ),
        titleMedium: TextStyle(fontSize: 19, fontWeight: FontWeight.w600),
        bodyMedium: TextStyle(fontSize: 16, height: 1.4),
      ),
      textButtonTheme: TextButtonThemeData(
        style: TextButton.styleFrom(
          minimumSize: const Size(48, 48),
          foregroundColor: AppColors.text,
        ),
      ),
      filledButtonTheme: FilledButtonThemeData(
        style: FilledButton.styleFrom(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
          minimumSize: const Size(48, 48),
          shape: const StadiumBorder(),
          textStyle: const TextStyle(
            fontFamily: 'Roboto',
            fontSize: 16,
            fontWeight: FontWeight.w600,
          ),
        ),
      ),
      outlinedButtonTheme: OutlinedButtonThemeData(
        style: OutlinedButton.styleFrom(
          minimumSize: const Size(48, 48),
          shape: const StadiumBorder(),
          side: BorderSide.none,
          backgroundColor: surface,
          foregroundColor: AppColors.text,
        ),
      ),
      inputDecorationTheme: const InputDecorationTheme(
        border: OutlineInputBorder(
          borderRadius: BorderRadius.all(Radius.circular(16)),
        ),
      ),
    ),
    home: TaskListPage(controller: widget.controller, isRound: widget.isRound),
  );
}
