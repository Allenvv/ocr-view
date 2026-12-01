import 'dart:math' as math;
import 'package:flutter/material.dart';
import 'package:flutter/gestures.dart';
import 'domain.dart';
import 'lab_style.dart';

class RoiCanvas extends StatelessWidget {
  final List<Roi> rois, innerRois;
  final int selected;
  final int? texture;
  final double aspect;
  final int turns, bufferTurns;
  final bool cover;
  final int guideTurns;
  final List<num>? crop;
  final bool demo;
  final ValueChanged<int> onSelect;
  final Map<String, String>? liveLabels;
  final ValueChanged<Offset>? onFocus;
  final VoidCallback? onZoomStart;
  final ValueChanged<double>? onZoom;
  final Offset? focusPoint;
  final bool? focusSuccess;
  final void Function(int, Roi)? onChange;
  const RoiCanvas({
    super.key,
    required this.rois,
    this.innerRois = const [],
    required this.selected,
    required this.texture,
    required this.aspect,
    this.turns = 0,
    this.cover = false,
    this.guideTurns = 0,
    this.bufferTurns = 0,
    this.crop,
    required this.demo,
    required this.onSelect,
    this.onChange,
    this.liveLabels,
    this.onFocus,
    this.onZoomStart,
    this.onZoom,
    this.focusPoint,
    this.focusSuccess,
  });
  @override
  Widget build(BuildContext context) {
    final content = LayoutBuilder(
      builder: (context, box) {
        Offset normalized(Offset p) => Offset(
          (p.dx / box.maxWidth).clamp(0, 1),
          (p.dy / box.maxHeight).clamp(0, 1),
        );
        String nextId() {
          for (var i = 1; ; i++) {
            final id = 'DEV${i.toString().padLeft(2, '0')}';
            if (rois.every((r) => r.device.toUpperCase() != id)) return id;
          }
        }

        Offset rotatePoint(Offset p, int count) => switch (count % 4) {
          1 => Offset(1 - p.dy, p.dx),
          2 => Offset(1 - p.dx, 1 - p.dy),
          3 => Offset(p.dy, 1 - p.dx),
          _ => p,
        };
        return _InteractiveCanvas(
          key: ValueKey((
            turns,
            bufferTurns,
            box.maxWidth,
            box.maxHeight,
            texture,
            crop?.join(','),
            demo,
          )),
          rois: [for (final r in rois) rotateRoi(r, turns)],
          innerRois: [for (final r in innerRois) rotateRoi(r, turns)],
          selected: selected,
          boxSize: Size(box.maxWidth, box.maxHeight),
          textureTurns: turns + bufferTurns,
          guideTurns: guideTurns,
          crop: crop,
          texture: texture,
          demo: demo,
          onSelect: onSelect,
          liveLabels: liveLabels,
          onZoomStart: onZoomStart,
          onZoom: onZoom,
          onFocus: onFocus == null
              ? null
              : (p) => onFocus!(rotatePoint(p, -turns)),
          focusPoint: focusPoint == null
              ? null
              : rotatePoint(focusPoint!, turns),
          focusSuccess: focusSuccess,
          project: normalized,
          onChange: onChange == null
              ? null
              : (i, r) => onChange!(i, rotateRoi(r, -turns)),
          nextId: nextId,
        );
      },
    );
    if (!cover) {
      return Center(
        child: AspectRatio(aspectRatio: aspect, child: content),
      );
    }
    return LayoutBuilder(
      builder: (context, bounds) {
        // Texture, touch and overlay share the same cover rectangle. Only the
        // visible part is editable; persisted coordinates are in the full frame.
        final width = bounds.maxWidth < bounds.maxHeight * aspect
            ? bounds.maxHeight * aspect
            : bounds.maxWidth;
        final height = width / aspect;
        return ClipRect(
          child: OverflowBox(
            minWidth: width,
            maxWidth: width,
            minHeight: height,
            maxHeight: height,
            child: content,
          ),
        );
      },
    );
  }
}

class _InteractiveCanvas extends StatefulWidget {
  final List<Roi> rois, innerRois;
  final int selected;
  final int? texture;
  final bool demo;
  final Size boxSize;
  final int textureTurns, guideTurns;
  final List<num>? crop;
  final ValueChanged<int> onSelect;
  final void Function(int, Roi)? onChange;
  final Map<String, String>? liveLabels;
  final ValueChanged<Offset>? onFocus;
  final VoidCallback? onZoomStart;
  final ValueChanged<double>? onZoom;
  final Offset? focusPoint;
  final bool? focusSuccess;
  final Offset Function(Offset) project;
  final String Function() nextId;
  const _InteractiveCanvas({
    super.key,
    required this.boxSize,
    required this.textureTurns,
    required this.guideTurns,
    required this.crop,
    required this.rois,
    required this.innerRois,
    required this.selected,
    required this.texture,
    required this.demo,
    required this.onSelect,
    required this.onChange,
    required this.project,
    required this.nextId,
    required this.liveLabels,
    required this.onFocus,
    required this.onZoomStart,
    required this.onZoom,
    required this.focusPoint,
    required this.focusSuccess,
  });
  @override
  State<_InteractiveCanvas> createState() => _InteractiveCanvasState();
}

class _InteractiveCanvasState extends State<_InteractiveCanvas> {
  Offset? start;
  Roi? original, draft;
  int index = -1, corner = -1;
  Rect bounds(Roi r) => Rect.fromLTRB(r.l, r.t, r.r, r.b);
  Offset pixels(Offset p) =>
      Offset(p.dx * widget.boxSize.width, p.dy * widget.boxSize.height);
  List<Offset> cornersOf(Roi r) => [
    Offset(r.l, r.t),
    Offset(r.r, r.t),
    Offset(r.r, r.b),
    Offset(r.l, r.b),
  ];
  int hitCorner(Roi r, Offset p) {
    final corners = cornersOf(r);
    var nearest = -1;
    var best = 16.0;
    for (var i = 0; i < corners.length; i++) {
      final d = pixels(p - corners[i]).distance;
      if (d < best) {
        best = d;
        nearest = i;
      }
    }
    return nearest;
  }

  int hit(Offset p) {
    final active = widget.selected;
    if (active >= 0 &&
        active < widget.rois.length &&
        hitCorner(widget.rois[active], p) >= 0) {
      return active;
    }
    return widget.rois.lastIndexWhere((r) => bounds(r).contains(p));
  }

  void begin(Offset p) {
    start = p;
    index = hit(p);
    corner = -1;
    original = index < 0 ? null : widget.rois[index];
    final r = original;
    if (r != null) {
      corner = hitCorner(r, p);
      widget.onSelect(index);
    }
  }

  void move(Offset p) {
    final a = start;
    if (a == null) return;
    final r = original;
    Rect rect;
    if (r == null) {
      rect = Rect.fromPoints(a, p);
    } else if (corner >= 0) {
      final opposite = [
        Offset(r.r, r.b),
        Offset(r.l, r.b),
        Offset(r.l, r.t),
        Offset(r.r, r.t),
      ][corner];
      final handle = cornersOf(r)[corner] + p - a;
      rect = Rect.fromPoints(
        opposite,
        Offset(handle.dx.clamp(0, 1), handle.dy.clamp(0, 1)),
      );
    } else {
      final d = p - a;
      rect = bounds(
        r,
      ).shift(Offset(d.dx.clamp(-r.l, 1 - r.r), d.dy.clamp(-r.t, 1 - r.b)));
    }
    setState(
      () => draft = Roi(
        r?.device ?? widget.nextId(),
        rect.left,
        rect.top,
        rect.right,
        rect.bottom,
      ),
    );
  }

  void end() {
    final r = draft;
    if (r != null && r.valid) widget.onChange?.call(index, r);
    setState(() {
      draft = null;
      start = null;
    });
  }

  @override
  Widget build(BuildContext context) => ClipRRect(
    borderRadius: BorderRadius.zero,
    child: GestureDetector(
      behavior: HitTestBehavior.opaque,
      dragStartBehavior: DragStartBehavior.down,
      onTapUp: widget.onFocus == null
          ? null
          : (d) => widget.onFocus!(widget.project(d.localPosition)),
      onTapDown: widget.onFocus != null || widget.liveLabels != null
          ? null
          : (d) {
              final i = hit(widget.project(d.localPosition));
              if (i >= 0) widget.onSelect(i);
            },
      onScaleStart: widget.onZoom == null
          ? null
          : (_) => widget.onZoomStart?.call(),
      onScaleUpdate: widget.onZoom == null
          ? null
          : (details) {
              if (details.pointerCount >= 2) widget.onZoom?.call(details.scale);
            },
      onPanStart: (widget.onChange == null || widget.onZoom != null)
          ? null
          : (d) => begin(widget.project(d.localPosition)),
      onPanUpdate: (widget.onChange == null || widget.onZoom != null)
          ? null
          : (d) => move(widget.project(d.localPosition)),
      onPanEnd: (widget.onChange == null || widget.onZoom != null)
          ? null
          : (_) => end(),
      onPanCancel: widget.onChange == null || widget.onZoom != null
          ? null
          : () {
              setState(() {
                draft = null;
                start = null;
              });
            },
      child: Stack(
        fit: StackFit.expand,
        children: [
          if (widget.texture != null)
            RotatedBox(
              quarterTurns: widget.textureTurns,
              child: LayoutBuilder(
                builder: (context, box) {
                  final c = widget.crop;
                  if (c == null) return Texture(textureId: widget.texture!);
                  final w = box.maxWidth / c[2];
                  final h = box.maxHeight / c[3];
                  return Stack(
                    clipBehavior: Clip.hardEdge,
                    children: [
                      Positioned(
                        left: -c[0] * w,
                        top: -c[1] * h,
                        width: w,
                        height: h,
                        child: Texture(textureId: widget.texture!),
                      ),
                    ],
                  );
                },
              ),
            )
          else if (widget.demo)
            CustomPaint(
              painter: _DemoPreview(
                Theme.of(context).textTheme.bodyMedium?.fontFamily,
              ),
            )
          else
            ColoredBox(
              color: LabStyle.primaryWash,
              child: Center(
                child: Text(
                  '等待相机预览',
                  style: const TextStyle(color: LabStyle.secondary),
                ),
              ),
            ),
          CustomPaint(
            painter: _RoiPaint(
              widget.rois,
              widget.selected,
              draft,
              index,
              Theme.of(context).textTheme.bodyMedium?.fontFamily,
              widget.liveLabels != null,
              widget.guideTurns,
              widget.innerRois,
            ),
          ),
          if (widget.liveLabels case final labels?)
            for (final roi in widget.rois)
              Positioned(
                left: (roi.l * widget.boxSize.width).clamp(
                  0.0,
                  (widget.boxSize.width - 108).clamp(0.0, widget.boxSize.width),
                ),
                top: (roi.t * widget.boxSize.height - 22).clamp(
                  0.0,
                  widget.boxSize.height,
                ),
                child: IgnorePointer(
                  child: DecoratedBox(
                    decoration: BoxDecoration(
                      color: labels[roi.device] == '识别失败'
                          ? LabStyle.amber
                          : LabStyle.primary,
                      borderRadius: BorderRadius.circular(4),
                    ),
                    child: Padding(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 4,
                        vertical: 2,
                      ),
                      child: Text(
                        '${roi.device} · ${labels[roi.device] ?? '等待采样'}',
                        style: const TextStyle(
                          color: Colors.white,
                          fontSize: 11,
                        ),
                        overflow: TextOverflow.ellipsis,
                        maxLines: 1,
                      ),
                    ),
                  ),
                ),
              ),
          if (widget.focusPoint case final point?)
            Positioned(
              left: pixels(point).dx - 16,
              top: pixels(point).dy - 16,
              child: IgnorePointer(
                child: Icon(
                  Icons.center_focus_weak,
                  size: 32,
                  color: widget.focusSuccess == false
                      ? Colors.redAccent
                      : Colors.amberAccent,
                ),
              ),
            ),
        ],
      ),
    ),
  );
}

/// Neutral instrument mockup, never presented as a live camera frame.
class _DemoPreview extends CustomPainter {
  final String? fontFamily;
  const _DemoPreview(this.fontFamily);
  @override
  void paint(Canvas canvas, Size size) {
    final region = Offset.zero & size;
    canvas.drawRect(
      region,
      Paint()
        ..shader = const LinearGradient(
          begin: Alignment.topLeft,
          end: Alignment.bottomRight,
          colors: [Color(0xffe6efff), Color(0xfff4f0fb)],
        ).createShader(region),
    );
    final grid = Paint()..color = const Color(0x244a65ac);
    for (var x = 0.0; x < size.width; x += 28) {
      canvas.drawLine(Offset(x, 0), Offset(x, size.height), grid);
    }
    for (var y = 0.0; y < size.height; y += 28) {
      canvas.drawLine(Offset(0, y), Offset(size.width, y), grid);
    }
    for (final (center, value) in [(0.24, '24.0'), (0.71, '38.7')]) {
      final w = size.width;
      final h = size.height;
      final rect = Rect.fromLTWH(w * (center - .15), h * .25, w * .30, h * .44);
      canvas.drawRRect(
        RRect.fromRectAndRadius(rect, const Radius.circular(13)),
        Paint()..color = const Color(0xfffbfcff),
      );
      final screen = Rect.fromLTWH(
        w * (center - .13),
        h * .28,
        w * .26,
        h * .30,
      );
      canvas.drawRRect(
        RRect.fromRectAndRadius(screen, const Radius.circular(6)),
        Paint()..color = const Color(0xffe6edfd),
      );
      void text(String value, double y, double fontSize, Color color) {
        final painter = TextPainter(
          text: TextSpan(
            text: value,
            style: TextStyle(
              color: color,
              fontSize: fontSize,
              fontFamily: fontFamily,
              fontWeight: FontWeight.w600,
            ),
          ),
          textDirection: TextDirection.ltr,
        )..layout();
        painter.paint(
          canvas,
          Offset(w * center - painter.width / 2, h * y - painter.height / 2),
        );
        painter.dispose();
      }

      text('PM2.5', .365, 12, LabStyle.secondary);
      text(value, .465, (w * .065).clamp(13, 34), LabStyle.ink);
      canvas.drawCircle(
        Offset(w * center, h * .63),
        4,
        Paint()..color = LabStyle.accentBlue,
      );
    }
  }

  @override
  bool shouldRepaint(_DemoPreview oldDelegate) =>
      oldDelegate.fontFamily != fontFamily;
}

/// Place the complete set in preview coordinates, after measuring each label.
@visibleForTesting
List<Rect> layoutRoiLabels(Size viewport, List<Rect> rois, List<Size> labels) {
  const gap = 4.0;
  final bounds = Offset.zero & viewport;
  final placed = <Rect>[];
  for (var i = 0; i < rois.length; i++) {
    final roi = rois[i];
    final Size(width: w, height: h) = labels[i];
    final x = (roi.center.dx - w / 2).clamp(0.0, viewport.width - w);
    final y = (roi.center.dy - h / 2).clamp(0.0, viewport.height - h);
    final options = [
      Rect.fromLTWH(x, roi.top - h - gap, w, h),
      Rect.fromLTWH(x, roi.bottom + gap, w, h),
      Rect.fromLTWH(roi.right + gap, y, w, h),
      Rect.fromLTWH(roi.left - w - gap, y, w, h),
    ];
    final fit = options.where(
      (candidate) =>
          candidate.left >= 0 &&
          candidate.top >= 0 &&
          candidate.right <= bounds.right &&
          candidate.bottom <= bounds.bottom &&
          !rois.any(candidate.overlaps) &&
          !placed.any((other) => candidate.overlaps(other.inflate(2))),
    );
    if (fit.isEmpty) break;
    placed.add(fit.first);
  }
  if (placed.length == rois.length) return placed;

  // No local layout: use the less occupied edge and sort by the anchors' Y
  // positions so the leader lines stay distinguishable.
  final order = List<int>.generate(rois.length, (i) => i)
    ..sort((a, b) => rois[a].center.dy.compareTo(rois[b].center.dy));
  final left =
      rois.fold(0.0, (sum, roi) => sum + roi.center.dx) >=
      viewport.width * rois.length / 2;
  final rail = List<Rect>.filled(rois.length, Rect.zero);
  final heights = labels.fold(0.0, (sum, label) => sum + label.height);
  final spacing = ((viewport.height - heights) / (labels.length + 1)).clamp(
    0.0,
    gap,
  );
  var y = spacing;
  for (final i in order) {
    final label = labels[i];
    rail[i] = Rect.fromLTWH(
      left ? 0 : viewport.width - label.width,
      y,
      label.width,
      label.height,
    );
    y += label.height + spacing;
  }
  return rail;
}

class _RoiPaint extends CustomPainter {
  final List<Roi> list, innerRois;
  final int selected;
  final Roi? draft;
  final int index;
  final String? fontFamily;
  final bool hideLabels;
  final int guideTurns;
  _RoiPaint(
    this.list,
    this.selected,
    this.draft,
    this.index,
    this.fontFamily,
    this.hideLabels,
    this.guideTurns,
    this.innerRois,
  );
  @override
  void paint(Canvas canvas, Size size) {
    final labels = <(Roi, Rect, Color)>[];
    void draw(Roi roi, bool active) {
      final rect = Rect.fromLTRB(
        roi.l * size.width,
        roi.t * size.height,
        roi.r * size.width,
        roi.b * size.height,
      );
      final color = active ? LabStyle.primary : LabStyle.accentBlue;
      canvas.drawRect(rect, Paint()..color = color.withValues(alpha: .09));
      canvas.drawRect(
        rect,
        Paint()
          ..color = color
          ..style = PaintingStyle.stroke
          ..strokeWidth = active ? 2.5 : 1.5,
      );
      if (active) {
        for (final v in [
          rect.topLeft,
          rect.topRight,
          rect.bottomLeft,
          rect.bottomRight,
        ]) {
          canvas.drawCircle(v, 4, Paint()..color = color);
        }
      }
      if (!hideLabels) labels.add((roi, rect, color));
    }

    for (var i = 0; i < list.length; i++) {
      if (draft == null || index != i) draw(list[i], i == selected);
    }
    if (draft != null) draw(draft!, true);
    for (final roi in innerRois) {
      final paint = Paint()
        ..color = Colors.lightGreenAccent
        ..style = PaintingStyle.stroke
        ..strokeWidth = 2;
      if (roi.quad.length == 4) {
        canvas.drawPath(
          Path()..addPolygon([
            for (final (x, y) in roi.quad)
              Offset(x * size.width, y * size.height),
          ], true),
          paint,
        );
      } else {
        canvas.drawRect(
          Rect.fromLTRB(
            roi.l * size.width,
            roi.t * size.height,
            roi.r * size.width,
            roi.b * size.height,
          ),
          paint,
        );
      }
    }
    if (labels.isEmpty || size.isEmpty) return;
    final turn = guideTurns % 4;
    // Fit even the side rail in cramped previews, without moving any ROI.
    final available = Size(size.width, size.height / labels.length);
    final limit = turn.isEven
        ? available
        : Size(available.height, available.width);
    final scale = math.min(1.0, limit.height / 20);
    final padding = 3 * scale;
    final texts = [
      for (final (roi, _, _) in labels)
        TextPainter(
          text: TextSpan(
            text: roi.device,
            style: TextStyle(
              color: Colors.white,
              fontSize: 12 * scale,
              fontFamily: fontFamily,
            ),
          ),
          textDirection: TextDirection.ltr,
          maxLines: 1,
          ellipsis: '…',
        )..layout(maxWidth: math.max(0, limit.width - 2 * padding)),
    ];
    final boxes = layoutRoiLabels(
      size,
      [for (final (_, rect, _) in labels) rect],
      [
        for (final tp in texts)
          if (turn.isEven)
            Size(
              math.min(limit.width, tp.width + 2 * padding),
              math.min(limit.height, tp.height + 2 * padding),
            )
          else
            Size(
              math.min(limit.height, tp.height + 2 * padding),
              math.min(limit.width, tp.width + 2 * padding),
            ),
      ],
    );
    canvas.save();
    canvas.clipRect(Offset.zero & size);
    Offset near(Rect rect, Offset point) => Offset(
      point.dx.clamp(rect.left, rect.right),
      point.dy.clamp(rect.top, rect.bottom),
    );
    for (var i = 0; i < boxes.length; i++) {
      final (_, roi, color) = labels[i];
      final to = near(roi, boxes[i].center);
      canvas.drawLine(
        to,
        near(boxes[i], to),
        Paint()
          ..color = color
          ..strokeWidth = 1.5,
      );
    }
    for (var i = 0; i < boxes.length; i++) {
      final tp = texts[i];
      final box = boxes[i];
      canvas.drawRect(box, Paint()..color = labels[i].$3);
      canvas.save();
      canvas.clipRect(box);
      canvas.translate(box.center.dx, box.center.dy);
      canvas.rotate(turn * math.pi / 2);
      tp.paint(canvas, Offset(-tp.width / 2, -tp.height / 2));
      canvas.restore();
      tp.dispose();
    }
    canvas.restore();
  }

  @override
  bool shouldRepaint(_RoiPaint old) =>
      list != old.list ||
      selected != old.selected ||
      draft != old.draft ||
      index != old.index ||
      fontFamily != old.fontFamily ||
      hideLabels != old.hideLabels ||
      guideTurns != old.guideTurns ||
      innerRois != old.innerRois;
}

class TrendChart extends StatelessWidget {
  final List<DataRowMap> data;
  final List<String> devices;
  final int from, to, period;
  final ValueChanged<DataRowMap> onRow;
  final bool expand;
  final double plotHeight;
  const TrendChart({
    super.key,
    required this.data,
    required this.devices,
    required this.from,
    required this.to,
    required this.onRow,
    required this.period,
    this.expand = false,
    this.plotHeight = 220,
  });
  @override
  Widget build(BuildContext context) {
    final hasValues = data.isNotEmpty;
    final plot = hasValues
        ? LayoutBuilder(
            builder: (context, box) {
              final painter = _TrendPainter(
                data,
                devices,
                from,
                to,
                period,
                Theme.of(context).textTheme.bodySmall?.fontFamily,
              );
              return GestureDetector(
                behavior: HitTestBehavior.opaque,
                onTapUp: (e) {
                  final size = Size(box.maxWidth, box.maxHeight);
                  if (size.width <= 54 || size.height <= 39) return;
                  DataRowMap? pick;
                  var distance = 22.0;
                  for (final row in data) {
                    if (row['value'] == null && row['status'] != 'review') {
                      continue;
                    }
                    final d =
                        (painter.point(row, size) - e.localPosition).distance;
                    if (d < distance) {
                      distance = d;
                      pick = row;
                    }
                  }
                  if (pick != null) onRow(pick);
                },
                child: CustomPaint(painter: painter, size: Size.infinite),
              );
            },
          )
        : const Center(
            child: Text(
              '当前时段暂无有效读数',
              style: TextStyle(color: LabStyle.secondary),
            ),
          );
    return Column(
      children: [
        Align(
          alignment: Alignment.centerLeft,
          child: SizedBox(
            height: 30,
            child: ListView.separated(
              scrollDirection: Axis.horizontal,
              itemCount: devices.length,
              separatorBuilder: (_, _) => const SizedBox(width: 8),
              itemBuilder: (context, i) => DecoratedBox(
                decoration: BoxDecoration(
                  color: LabStyle.canvas,
                  borderRadius: BorderRadius.circular(8),
                ),
                child: Padding(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 8,
                    vertical: 4,
                  ),
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Icon(
                        Icons.circle,
                        size: 8,
                        color: LabStyle
                            .chartSeries[i % LabStyle.chartSeries.length],
                      ),
                      const SizedBox(width: 6),
                      Text(
                        devices[i],
                        style: Theme.of(context).textTheme.bodySmall,
                      ),
                    ],
                  ),
                ),
              ),
            ),
          ),
        ),
        const SizedBox(height: 12),
        if (expand)
          Expanded(child: plot)
        else
          SizedBox(height: plotHeight, child: plot),
      ],
    );
  }
}

class _TrendPainter extends CustomPainter {
  final List<DataRowMap> data;
  final List<String> devices;
  final int from, to, period;
  late final double maxY = data.fold<double>(10, (m, r) {
    final v = (r['value'] as num?)?.toDouble() ?? 0;
    return v > m ? v : m;
  });
  late final double axisMax = ((maxY / 4 / 5).ceil() * 20).toDouble();
  final String? fontFamily;
  _TrendPainter(
    this.data,
    this.devices,
    this.from,
    this.to,
    this.period,
    this.fontFamily,
  );
  Offset point(DataRowMap r, Size s) => Offset(
    44 +
        ((r['timestamp'] as int) - from) /
            (to - from).clamp(1, 1 << 62) *
            (s.width - 54),
    r['value'] == null
        ? s.height - 30 - devices.indexOf(r['device'] as String) * 3
        : 12 + (1 - (r['value'] as num) / axisMax) * (s.height - 39),
  );
  @override
  void paint(Canvas canvas, Size s) {
    if (s.width <= 54 || s.height <= 39) return;
    final p = Paint()
      ..color = LabStyle.line
      ..strokeWidth = 1;
    void text(String value, Offset position, {bool end = false}) {
      final tp = TextPainter(
        text: TextSpan(
          text: value,
          style: LabStyle.number.copyWith(
            color: LabStyle.secondary,
            fontSize: 11,
            fontFamily: fontFamily,
          ),
        ),
        textDirection: TextDirection.ltr,
      )..layout(maxWidth: s.width);
      tp.paint(canvas, end ? position.translate(-tp.width, 0) : position);
      tp.dispose();
    }

    for (var i = 0; i <= 4; i++) {
      final y = 12 + (s.height - 39) * i / 4;
      canvas.drawLine(Offset(44, y), Offset(s.width - 10, y), p);
      text(
        (axisMax * (1 - i / 4)).toStringAsFixed(0),
        Offset(34, y - 7),
        end: true,
      );
    }
    String time(int ms) => DateTime.fromMillisecondsSinceEpoch(
      ms,
    ).toLocal().toString().substring(11, 19);
    text(time(from), Offset(44, s.height - 19));
    text(time(to), Offset(s.width - 10, s.height - 19), end: true);
    if (s.width >= 290 && to - from >= 2000) {
      text(
        time((from + to) ~/ 2),
        Offset((s.width + 34) / 2 + 23, s.height - 19),
        end: true,
      );
    }
    final byDevice = <Object?, List<DataRowMap>>{};
    for (final row in data) {
      (byDevice[row['device']] ??= []).add(row);
    }
    canvas.save();
    canvas.clipRect(Rect.fromLTRB(42, 8, s.width - 7, s.height - 24));
    for (var i = 0; i < devices.length; i++) {
      final line = Paint()
        ..color = LabStyle.chartSeries[i % LabStyle.chartSeries.length]
        ..strokeWidth = 2.25
        ..strokeCap = StrokeCap.round;
      Offset? last, previousGap;
      int? lastSlot, previousGapSlot;
      for (final row in byDevice[devices[i]] ?? const <DataRowMap>[]) {
        final slot = (row['scheduled'] ?? row['timestamp']) as int;
        if (row['value'] == null) {
          last = null;
          if (row['status'] == 'review') {
            final gap = point(row, s);
            if (previousGap != null && slot - previousGapSlot! == period) {
              canvas.drawLine(previousGap, gap, line);
            }
            canvas.drawCircle(gap, 2, line);
            previousGap = gap;
            previousGapSlot = slot;
          } else {
            previousGap = null;
          }
          continue;
        }
        previousGap = null;
        final current = point(row, s);
        if (last != null && slot - lastSlot! == period) {
          canvas.drawLine(last, current, line);
        }
        canvas.drawCircle(current, row['manual'] == 1 ? 3 : 1.5, line);
        last = current;
        lastSlot = slot;
      }
    }
    canvas.restore();
  }

  @override
  bool shouldRepaint(_TrendPainter old) =>
      old.data != data ||
      old.devices != devices ||
      old.from != from ||
      old.to != to ||
      old.period != period ||
      old.fontFamily != fontFamily;
}
