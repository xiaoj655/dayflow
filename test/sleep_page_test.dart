import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:life_assistant/pages/sleep_page.dart';

import 'widget_test.dart' show configure, reveal, rotary, listController;

const channel = MethodChannel('life_assistant/sleep');

void main() {
  for (final diameter in [192.0, 240.0]) {
    testWidgets(
      'sleep is opt-in with Shanghai time and independent controls at $diameter dp',
      (tester) async {
        final state = <Object?, Object?>{
          'sensors': {'hr': true, 'acc': true},
          'stats': {
            'startedAt': 777,
            'coveragePct': 91.25,
            'hrCount': 80,
            'accCount': 100,
          },
        };
        final calls = <String>[];
        final messenger = tester.binding.defaultBinaryMessenger;
        messenger.setMockMethodCallHandler(channel, (call) async {
          calls.add(call.method);
          if (call.method == 'history') return [];
          if (call.method == 'configure') state.addAll(call.arguments as Map);
          return state;
        });
        addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
        final app = await configure(tester, diameter: diameter);
        await app.selectSpace('work');
        await tester.pumpAndSettle();
        expect(find.text('睡眠'), findsNothing);
        await app.selectSpace('life');
        await tester.pumpAndSettle();
        await reveal(tester, find.text('睡眠'));
        await tester.tap(find.text('睡眠'));
        await tester.pumpAndSettle();
        expect(find.byType(SleepPage), findsOneWidget);
        expect(find.text('23:00 – 次日 12:00'), findsOneWidget);
        expect(calls, ['status', 'history']);
        await tester.tap(find.text('开启监测'));
        await tester.pumpAndSettle();
        expect(state['enabled'], isTrue);
        expect(state['startMinutes'], 1380);
        expect(state['endMinutes'], 720);
        await reveal(tester, find.text('开始   23:00'));
        await tester.tap(find.text('开始   23:00'));
        await tester.pumpAndSettle();
        await rotary(tester, 41);
        await tester.pumpAndSettle();
        await tester.tap(find.text('确定'));
        await tester.pumpAndSettle();
        expect(state['startMinutes'], 1385);
        await reveal(tester, find.text('动作覆盖 91.3%'));
        expect(find.text('心率 · 已发现'), findsOneWidget);
        listController(tester).jumpTo(0);
        await tester.pumpAndSettle();
        await reveal(tester, find.text('关闭监测'));
        await tester.tap(find.text('关闭监测'));
        await tester.pumpAndSettle();
        expect(state['enabled'], isFalse);
        expect(app.focus, isNull);
      },
    );
  }
  testWidgets('permission denial leaves monitoring disabled', (tester) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'history') return [];
      if (call.method == 'configure') {
        throw PlatformException(code: 'PERMISSION', message: '请先授予心率权限');
      }
      return {'enabled': false};
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await configure(tester);
    await reveal(tester, find.text('睡眠'));
    await tester.tap(find.text('睡眠'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('开启监测'));
    await tester.pumpAndSettle();
    expect(find.text('监测已关闭'), findsOneWidget);
    expect(find.text('请先授予心率权限'), findsOneWidget);
  });
  testWidgets(
    'recovery feedback is optional, reversible and tied to a single night',
    (tester) async {
      final messenger = tester.binding.defaultBinaryMessenger;
      final flags = <bool>[];
      final wake = DateTime.utc(2026, 11, 9).millisecondsSinceEpoch;
      messenger.setMockMethodCallHandler(channel, (call) async {
        if (call.method == 'history') {
          return [
            // A later failed attempt on the same wake date must not hide the main sleep.
            {
              'id': 'retry',
              'endedAt': wake + 3600000,
              'sleepSeconds': 0,
              'valid': false,
            },
            for (final (i, hours) in [6, 8, 7].indexed)
              {
                'id': 'record-$i',
                'wakeAt': wake - i * 86400000,
                'sleepStart': wake - i * 86400000 - hours * 3600000 - 1200000,
                'sleepSeconds': hours * 3600,
                'awakeSeconds': 1200,
                'nightHr': 61,
                'valid': true,
                'recovery': {
                  'level': 'low',
                  'baselineNights': 14,
                  'flags': ['short', 'high_hr'],
                  'hrDelta': 5,
                  'awakeDeltaSeconds': -60,
                  'sleepDeltaSeconds': -7200,
                  'onsetDeltaMinutes': 54,
                  'rmssdMs': 42.5,
                  'rmssdWindows': 8,
                },
              },
          ];
        }
        if (call.method == 'setMismatch') {
          expect(call.arguments['id'], 'record-0');
          flags.add(call.arguments['mismatch']);
          return null;
        }
        return {'enabled': true};
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      await configure(tester, diameter: 192);
      await reveal(tester, find.text('睡眠'));
      await tester.tap(find.text('睡眠'));
      await tester.pumpAndSettle();
      expect(find.text('恢复偏低'), findsOneWidget);
      expect(find.text('睡眠短 · 心率高'), findsOneWidget);
      expect(flags, isEmpty);
      await reveal(tester, find.textContaining('RMSSD 43 毫秒'));
      await reveal(tester, find.text('心率 高5次/分'));
      await reveal(tester, find.text('感觉与估计不符'));
      await tester.tap(find.text('感觉与估计不符'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('已标记不符 · 撤销'));
      await tester.pumpAndSettle();
      expect(flags, [true, false]);
      await reveal(tester, find.text('睡眠趋势'));
      await tester.tap(find.text('睡眠趋势'));
      await tester.pumpAndSettle();
      expect(find.text('平均 7时00分'), findsOneWidget);
      await reveal(tester, find.text('有效 3 / 7 晚'));
      listController(tester).jumpTo(0);
      await tester.pumpAndSettle();
      await tester.tap(find.text('28 天'));
      await tester.pumpAndSettle();
      expect(find.text('平均 7时00分'), findsOneWidget);
      await reveal(tester, find.text('有效 3 / 28 晚'));
    },
  );

  testWidgets('summary uses Shanghai wake date and excludes unknown windows', (
    tester,
  ) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    final start = DateTime.utc(2026, 11, 8, 15, 50).millisecondsSinceEpoch;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'detail') {
        expect(call.arguments, {'id': 'first'});
        return {
          'epochStart': start - 60 * 60000,
          'stages': [
            ...List.filled(120, 'wake'),
            ...List.filled(160, 'deep'),
            ...List.filled(420, 'light'),
            ...List.filled(240, 'rem'),
            ...List.filled(80, 'wake'),
            ...List.filled(40, 'unknown'),
            ...List.filled(20, 'sleep'),
            ...List.filled(60, 'wake'),
          ],
        };
      }
      if (call.method == 'history') {
        return [
          {
            'id': 'first',
            'sleepStart': start,
            'wakeAt': start + 8 * 3600000,
            'sleepSeconds': 7 * 3600,
            'awakeSeconds': 2400,
            'nightHr': 63.2,
            'valid': false,
          },
          {'id': 'second', 'endedAt': start - 86400000, 'sleepSeconds': 0},
        ];
      }
      return {'enabled': true};
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await configure(tester, diameter: 192);
    await reveal(tester, find.text('睡眠'));
    await tester.tap(find.text('睡眠'));
    await tester.pumpAndSettle();
    expect(find.text('11-09 · 睡眠'), findsOneWidget);
    expect(find.text('7时00分'), findsOneWidget);
    expect(find.text('23:50 – 07:50'), findsOneWidget);
    expect(find.text('夜醒 40分'), findsOneWidget);
    expect(find.text('未知 20分'), findsOneWidget);
    await reveal(tester, find.text('睡眠分期 · 实验'));
    await tester.tap(find.text('睡眠分期 · 实验'));
    await tester.pumpAndSettle();
    expect(find.text('40分'), findsOneWidget);
    await tester.tap(find.byKey(const ValueKey('sleep-timeline')));
    await tester.pumpAndSettle();
    expect(find.text('03:50 · 浅睡'), findsOneWidget);
    await reveal(tester, find.text('1时20分'));
    await reveal(tester, find.text('10分'));
    Navigator.pop(tester.element(find.text('10分')));
    await tester.pumpAndSettle();
    await reveal(tester, find.text('睡眠记录'));
    await tester.tap(find.text('睡眠记录'));
    await tester.pumpAndSettle();
    await tester.tap(find.textContaining('未识别'));
    await tester.pumpAndSettle();
    expect(find.text('未识别到连续睡眠'), findsOneWidget);
  });
}
