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
  testWidgets('summary uses Shanghai wake date and excludes unknown windows', (
    tester,
  ) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    final start = DateTime.utc(2026, 11, 8, 15, 50).millisecondsSinceEpoch;
    messenger.setMockMethodCallHandler(channel, (call) async {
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
    await reveal(tester, find.text('睡眠记录'));
    await tester.tap(find.text('睡眠记录'));
    await tester.pumpAndSettle();
    await tester.tap(find.textContaining('未识别'));
    await tester.pumpAndSettle();
    expect(find.text('未识别到连续睡眠'), findsOneWidget);
  });
}
