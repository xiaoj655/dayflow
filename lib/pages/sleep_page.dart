import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../app_colors.dart';
import '../widgets/wear_controls.dart';
import 'app_pages.dart';

const _sleep = MethodChannel('life_assistant/sleep');

String _clock(int minute) =>
    '${(minute ~/ 60).toString().padLeft(2, '0')}:${(minute % 60).toString().padLeft(2, '0')}';

class SleepPage extends StatefulWidget {
  const SleepPage({super.key});

  @override
  State<SleepPage> createState() => _SleepPageState();
}

class _SleepPageState extends State<SleepPage> with WidgetsBindingObserver {
  Map<String, dynamic>? _state;
  String? _error;
  bool _saving = false;
  int _request = 0;
  Timer? _timer;

  bool get _enabled => _state?['enabled'] == true;
  int get _start => _state?['startMinutes'] ?? 1380;
  int get _end => _state?['endMinutes'] ?? 720;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _refresh();
  }

  @override
  void dispose() {
    _timer?.cancel();
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _timer?.cancel();
    if (state == AppLifecycleState.resumed && !_saving) _refresh();
  }

  Future<void> _refresh([Map<String, Object>? settings]) async {
    if (_saving) return;
    final request = ++_request;
    _timer?.cancel();
    if (settings != null) setState(() => _saving = true);
    try {
      final state = await _sleep.invokeMapMethod<String, dynamic>(
        settings == null ? 'status' : 'configure',
        settings,
      );
      if (!mounted || request != _request) return;
      _state = state;
      _error = state?['error'];
    } on PlatformException catch (error) {
      _error = error.message ?? '无法读取睡眠监测状态';
    } on MissingPluginException {
      _error = '当前设备不支持睡眠监测';
    } finally {
      if (mounted && request == _request) {
        setState(() => _saving = false);
        if (_enabled &&
            WidgetsBinding.instance.lifecycleState ==
                AppLifecycleState.resumed) {
          _timer = Timer(const Duration(seconds: 15), () {
            if (ModalRoute.of(context)?.isCurrent == true) _refresh();
          });
        }
      }
    }
  }

  Future<void> _save({bool? enabled, int? start, int? end}) async {
    if ((start ?? _start) == (end ?? _end)) {
      showNotice(context, '开始和结束时间不能相同');
      return;
    }
    await _refresh({
      'enabled': enabled ?? _enabled,
      'startMinutes': start ?? _start,
      'endMinutes': end ?? _end,
    });
  }

  Future<void> _pick(bool start) async {
    final value = await Navigator.push<int>(
      context,
      appRoute<int>(
        context,
        builder: (_) => IntervalPage(
          title: start ? '开始监测' : '最晚结束',
          initial: start ? _start : _end,
          timeOfDay: true,
        ),
      ),
    );
    if (!mounted) return;
    if (value == null) {
      await _refresh();
    } else {
      await _save(start: start ? value : null, end: start ? null : value);
    }
  }

  @override
  Widget build(BuildContext context) {
    final state = _state;
    final running = state?['running'] == true;
    return AppPage(
      isRound: true,
      children: [
        const _Caption('睡眠'),
        if (state != null) ...[
          _Panel([
            Text(
              running
                  ? '正在监测'
                  : !_enabled
                  ? '监测已关闭'
                  : '等待监测',
              textAlign: TextAlign.center,
              style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 17),
            ),
            _Caption(
              '${_clock(_start)} – ${_end < _start ? '次日 ' : ''}${_clock(_end)}',
            ),
            if (_enabled)
              _Caption(state['persistent'] == true ? '静默常驻' : '按时自动启动'),
          ]),
          if (_enabled)
            OutlinedButton(
              onPressed: _saving ? null : () => _save(enabled: false),
              child: const Text('关闭监测'),
            )
          else
            WearEdgeButton(
              label: '开启监测',
              busy: _saving,
              onPressed: () => _save(enabled: true),
            ),
        ],
        if (_error != null && _error!.isNotEmpty) ...[
          _Caption(_error!, color: AppColors.error),
          TextButton(onPressed: () => _refresh(), child: const Text('刷新状态')),
        ] else if (state == null)
          const _Caption('读取中…'),
        if (state != null) ...[
          if (!_enabled) const _Caption('夜间采集动作和心率，原始数据仅在手表保留 7 天。'),
          const _Caption('监测时段 · 上海时间'),
          for (final start in [true, false])
            Padding(
              padding: const EdgeInsets.only(bottom: 5),
              child: OutlinedButton(
                onPressed: _saving ? null : () => _pick(start),
                child: Text(
                  '${start ? '开始' : '最晚结束'}   ${_clock(start ? _start : _end)}',
                  style: const TextStyle(fontSize: 14),
                ),
              ),
            ),
          _Diagnostics(state),
          TextButton(onPressed: () => _refresh(), child: const Text('刷新诊断')),
        ],
      ],
    );
  }
}

class _Panel extends StatelessWidget {
  const _Panel(this.children);
  final List<Widget> children;

  @override
  Widget build(BuildContext context) => Container(
    margin: const EdgeInsets.symmetric(vertical: 5),
    padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 9),
    decoration: BoxDecoration(
      color: AppColors.surface,
      borderRadius: BorderRadius.circular(22),
    ),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: children,
    ),
  );
}

class _Caption extends StatelessWidget {
  const _Caption(this.text, {this.color = AppColors.muted});
  final String text;
  final Color color;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.symmetric(horizontal: 5, vertical: 4),
    child: Text(
      text,
      textAlign: TextAlign.center,
      style: TextStyle(fontSize: 12, color: color),
    ),
  );
}

class _Diagnostics extends StatelessWidget {
  const _Diagnostics(this.state);
  final Map<String, dynamic> state;

  static const labels = {
    'acc': '加速度',
    'hr': '心率',
    'beat': '逐搏信号',
    'offBody': '离腕',
    'spo2': '血氧',
    'skinTemp': '皮温',
  };

  @override
  Widget build(BuildContext context) {
    final sensors = state['sensors'] as Map? ?? {};
    final stats = state['stats'] as Map? ?? {};
    final registered = state['registered'] as Map? ?? {};
    final info = state['sensorInfo'] as Map? ?? {};
    String number(String key) =>
        (stats[key] as num?)?.toStringAsFixed(1) ?? '—';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const _Caption('采集诊断'),
        if (stats['startedAt'] != null)
          _Panel([
            _Caption(state['running'] == true ? '本次监测' : '上次监测'),
            _Caption('动作覆盖 ${number('coveragePct')}%'),
            _Caption('心率覆盖 ${number('hrCoveragePct')}%'),
            _Caption('最长断档 ${number('maxGapSec')} 秒'),
            _Caption('最大延迟 ${number('maxDelaySec')} 秒'),
            _Caption('动作 ${stats['accCount']} · 心率 ${stats['hrCount']}'),
            if ((stats['batteryStart'] ?? -1) >= 0 &&
                (stats['batteryEnd'] ?? -1) >= 0)
              _Caption(
                '电量 ${stats['batteryStart']}% → ${stats['batteryEnd']}%',
              ),
          ]),
        _Panel([
          _Caption('${state['model'] ?? '本机'} · API ${state['sdk'] ?? '—'}'),
          for (final item in labels.entries)
            _Caption(
              '${item.value} · ${registered[item.key] == true
                  ? '监听中'
                  : sensors[item.key] == true
                  ? '已发现'
                  : '未发现'}',
            ),
          for (final detail in info.values.whereType<String>())
            _Caption(detail),
        ]),
      ],
    );
  }
}
