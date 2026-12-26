part of 'sleep_page.dart';

const _levels = {'stable': '恢复平稳', 'watch': '留意恢复', 'low': '恢复偏低'};
const _flags = {'short': '睡眠短', 'high_hr': '心率高', 'awake': '夜醒久'};

class _RecoveryDetails extends StatelessWidget {
  const _RecoveryDetails(this.info);
  final Map info;

  String _change(num value, String up, String down, String unit) {
    if (value == 0) return '持平';
    final amount = value.abs();
    final text = amount < 1 ? '不足1' : amount.round().toString();
    return '${value > 0 ? up : down}$text$unit';
  }

  @override
  Widget build(BuildContext context) => _Panel([
    _Caption('与此前 ${info['baselineNights']} 晚中位数相比'),
    _Caption('睡眠 ${_change(info['sleepDeltaSeconds'] / 60, '多', '少', '分钟')}'),
    _Caption('心率 ${_change(info['hrDelta'], '高', '低', '次/分')}'),
    _Caption('夜醒 ${_change(info['awakeDeltaSeconds'] / 60, '多', '少', '分钟')}'),
    _Caption('入睡 ${_change(info['onsetDeltaMinutes'], '晚', '早', '分钟')}'),
    const _Caption('恢复仅为相对个人基线的估计。'),
  ]);
}

Map<String, _Night> _mainNights(List<_Night> nights) {
  final byDate = <String, _Night>{};
  for (final night in nights.reversed) {
    if (!night.valid || night.wake == null) continue;
    final date = night.day;
    if (night.duration > (byDate[date]?.duration ?? 0)) byDate[date] = night;
  }
  return byDate;
}

class _TrendPage extends StatefulWidget {
  const _TrendPage(this.nights);
  final List<_Night> nights;

  @override
  State<_TrendPage> createState() => _TrendPageState();
}

class _TrendPageState extends State<_TrendPage> {
  int _days = 7;
  int? _selected;

  @override
  Widget build(BuildContext context) {
    final today = chinaNow(AppClock.now(context));
    final dates = List.generate(
      _days,
      (i) => dayKey(today.subtract(Duration(days: _days - i - 1))),
    );
    final byDate = _mainNights(widget.nights);
    final nights = dates.map((date) => byDate[date]).toList();
    final valid = nights.whereType<_Night>().toList();
    final selected = _selected;
    final mean = valid.isEmpty
        ? 0
        : (valid.fold<int>(0, (total, n) => total + n.duration) / valid.length)
              .round();
    final max = valid.fold<int>(1, (m, n) => n.duration > m ? n.duration : m);
    final rates = valid.map((n) => n.heartRate).whereType<num>().toList();
    final awake = valid.fold<int>(
      0,
      (total, n) => total + (n.data['awakeSeconds'] as int),
    );
    return AppPage(
      isRound: true,
      children: [
        const _Caption('睡眠趋势'),
        Row(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            for (final days in [7, 28])
              TextButton(
                style: TextButton.styleFrom(
                  backgroundColor: days == _days
                      ? AppColors.text
                      : AppColors.surface,
                  foregroundColor: days == _days
                      ? AppColors.background
                      : AppColors.muted,
                  minimumSize: const Size(55, 34),
                  tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                ),
                onPressed: () => setState(() {
                  _days = days;
                  _selected = null;
                }),
                child: Text('$days 天'),
              ),
          ],
        ),
        if (valid.isEmpty)
          const _Caption('暂无有效睡眠记录')
        else ...[
          _Panel([
            Text(
              '平均 ${_duration(mean)}',
              textAlign: TextAlign.center,
              style: const TextStyle(fontSize: 17, fontWeight: FontWeight.w600),
            ),
            const SizedBox(height: 8),
            LayoutBuilder(
              builder: (context, box) => GestureDetector(
                behavior: HitTestBehavior.opaque,
                onTapUp: (e) => setState(
                  () => _selected = (e.localPosition.dx / box.maxWidth * _days)
                      .floor()
                      .clamp(0, _days - 1),
                ),
                child: SizedBox(
                  height: 46,
                  child: Row(
                    crossAxisAlignment: CrossAxisAlignment.end,
                    children: [
                      for (final (i, night) in nights.indexed)
                        Expanded(
                          child: Center(
                            heightFactor: 1,
                            child: Container(
                              key: ValueKey('night-${dates[i]}'),
                              width: (box.maxWidth / _days * .7).clamp(1, 14),
                              height: night == null
                                  ? 2
                                  : 46 * night.duration / max,
                              decoration: BoxDecoration(
                                borderRadius: BorderRadius.circular(4),
                                color: i == selected
                                    ? AppColors.primary
                                    : night == null
                                    ? AppColors.outline
                                    : AppColors.muted,
                              ),
                            ),
                          ),
                        ),
                    ],
                  ),
                ),
              ),
            ),
            _Caption(
              selected == null
                  ? '${dates.first.substring(5)} – ${dates.last.substring(5)}'
                  : '${dates[selected].substring(5)} · ${nights[selected]?.label ?? '缺记录'}',
            ),
          ]),
          _Caption('有效 ${valid.length} / $_days 晚'),
          _Caption('平均夜醒 ${_duration((awake / valid.length).round())}'),
          if (rates.isNotEmpty)
            _Caption(
              '平均心率 ${(rates.reduce((a, b) => a + b) / rates.length).round()} 次/分',
            ),
          const _Caption('按醒来日期统计，每天只取最长的有效睡眠。'),
        ],
      ],
    );
  }
}
