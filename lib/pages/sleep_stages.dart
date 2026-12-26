part of 'sleep_page.dart';

const _labels = {
  'wake': '清醒',
  'rem': 'REM',
  'light': '浅睡',
  'deep': '深睡',
  'sleep': '未分期',
  'unknown': '未知',
};

class _StagesPage extends StatefulWidget {
  const _StagesPage(this.night);
  final _Night night;

  @override
  State<_StagesPage> createState() => _StagesPageState();
}

class _StagesPageState extends State<_StagesPage> {
  late final _data = _load();
  int? _selected;

  Future<List<String>> _load() async {
    final night = widget.night;
    final record = await _sleep.invokeMapMethod<String, dynamic>('detail', {
      'id': night.id,
    });
    final all = record?['stages'] as List?;
    final origin = record?['epochStart'] as int?;
    if (all == null || origin == null) return [];
    // Do not count the monitoring time before sleep or after the final awakening.
    final from = (night.onset! - origin) ~/ 30000;
    final to = (night.wake! - origin) ~/ 30000;
    if (from < 0 || from >= to || to > all.length) return [];
    return all.sublist(from, to).cast<String>();
  }

  @override
  Widget build(BuildContext context) => FutureBuilder<List<String>>(
    future: _data,
    builder: (context, snapshot) {
      final epochs = snapshot.data ?? const [];
      final selected = _selected;
      final start = widget.night.onset!;
      final counts = <String, int>{};
      for (final stage in epochs) {
        counts.update(stage, (n) => n + 30, ifAbsent: () => 30);
      }
      return AppPage(
        isRound: true,
        children: [
          const _Caption('分期估计 · 实验'),
          if (snapshot.connectionState != ConnectionState.done)
            const _Caption('读取中…')
          else if (epochs.isEmpty)
            const _Caption('没有可用的分期记录')
          else ...[
            _Panel([
              LayoutBuilder(
                builder: (context, box) => GestureDetector(
                  behavior: HitTestBehavior.opaque,
                  onTapUp: (event) => setState(() {
                    _selected =
                        (event.localPosition.dx / box.maxWidth * epochs.length)
                            .floor()
                            .clamp(0, epochs.length - 1);
                  }),
                  child: CustomPaint(
                    key: const ValueKey('sleep-timeline'),
                    size: Size(box.maxWidth, 62),
                    painter: _Hypnogram(epochs, selected),
                  ),
                ),
              ),
              if (selected == null)
                _Caption('${_time(start)} – ${_time(widget.night.wake!)}')
              else
                _Caption(
                  '${_time(start + selected * 30000)} · ${_labels[epochs[selected]]}',
                ),
            ]),
            for (final entry in _labels.entries)
              if (counts.containsKey(entry.key))
                Padding(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 14,
                    vertical: 3,
                  ),
                  child: Row(
                    children: [
                      Container(
                        width: 8,
                        height: 8,
                        decoration: BoxDecoration(
                          color:
                              _Hypnogram.colors[entry.key] ?? AppColors.outline,
                          shape: BoxShape.circle,
                        ),
                      ),
                      const SizedBox(width: 6),
                      Expanded(
                        child: Text(
                          entry.value,
                          style: const TextStyle(fontSize: 13),
                        ),
                      ),
                      Text(
                        _duration(counts[entry.key]!),
                        style: const TextStyle(fontSize: 13),
                      ),
                    ],
                  ),
                ),
            const _Caption('分期由心率和动作估算，可能漏掉夜醒或深睡。未分期计入睡眠，未知时段不计。'),
          ],
        ],
      );
    },
  );
}

class _Hypnogram extends CustomPainter {
  _Hypnogram(this.epochs, this.selected);
  final List<String> epochs;
  final int? selected;
  static const colors = {
    'wake': AppColors.text,
    'rem': AppColors.timelineLife,
    'light': AppColors.timelineRest,
    'deep': AppColors.timelineWork,
    'sleep': AppColors.faint,
  };

  @override
  void paint(Canvas canvas, Size size) {
    final step = size.width / epochs.length;
    final height = size.height / colors.length;
    final brush = Paint()..color = AppColors.track;
    for (var row = 0; row < colors.length; row++) {
      final y = (row + .5) * height;
      canvas.drawLine(Offset(0, y), Offset(size.width, y), brush);
    }
    final rows = colors.keys.toList();
    for (int i = 0; i < epochs.length;) {
      final stage = epochs[i];
      final row = rows.indexOf(stage);
      var end = i + 1;
      while (end < epochs.length && epochs[end] == stage) {
        end++;
      }
      if (row >= 0) {
        brush.color = colors[stage]!;
        canvas.drawRect(
          Rect.fromLTRB(
            step * i,
            row * height + 1,
            step * end,
            (row + 1) * height - 1,
          ),
          brush,
        );
      }
      i = end;
    }
    if (selected != null) {
      final x = (selected! + .5) * step;
      canvas.drawLine(
        Offset(x, 0),
        Offset(x, size.height),
        brush
          ..color = AppColors.muted
          ..strokeWidth = 1.5,
      );
    }
  }

  @override
  bool shouldRepaint(_Hypnogram oldDelegate) =>
      epochs != oldDelegate.epochs || selected != oldDelegate.selected;
}
