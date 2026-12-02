import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';
import 'package:file_picker/file_picker.dart';
import 'package:uuid/uuid.dart';
import 'package:flutter/material.dart';
import 'package:flutter/foundation.dart' show listEquals;
import 'package:flutter/services.dart' show DeviceOrientation, SystemChrome;
import 'capture.dart';
import 'domain.dart';
import 'store.dart';
import 'visuals.dart';
import 'lab_style.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(CaptureApp(Store()));
}

class CaptureApp extends StatelessWidget {
  final Store store;
  const CaptureApp(this.store, {super.key});
  @override
  Widget build(BuildContext context) => MaterialApp(
    title: 'PM2.5 视觉采集记录仪',
    debugShowCheckedModeBanner: false,
    theme: LabStyle.theme(),
    home: Home(store),
  );
}

void notice(BuildContext context, String message) => ScaffoldMessenger.of(
  context,
).showSnackBar(SnackBar(content: Text(message)));
String batchTitle(DataRowMap row) {
  final project = (row['project'] as String? ?? '').trim();
  return project.isEmpty ? '${row['id']}' : project;
}

String statusLabel(Object? status) => switch (status) {
  'normal' => '正常',
  'review' => '待复核',
  'failed' => '识别失败',
  _ => '暂无',
};
Widget field(TextEditingController c, String title, {bool numeric = false}) =>
    Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: TextField(
        controller: c,
        keyboardType: numeric
            ? const TextInputType.numberWithOptions(decimal: true)
            : null,
        decoration: InputDecoration(labelText: title),
      ),
    );
Future<List<String>?> form(
  BuildContext context,
  String title,
  List<String> labels,
  List<String> values, {
  Set<int> numeric = const {},
  String? Function(List<String>)? validate,
}) async {
  final controllers = values
      .map((v) => TextEditingController(text: v))
      .toList();
  String? error;
  final result = await showDialog<List<String>>(
    context: context,
    builder: (context) => StatefulBuilder(
      builder: (context, update) => AlertDialog(
        title: Text(title),
        content: SizedBox(
          width: 430,
          child: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (error != null)
                  Text(
                    error!,
                    style: TextStyle(
                      color: Theme.of(context).colorScheme.error,
                    ),
                  ),
                for (var i = 0; i < labels.length; i++)
                  field(
                    controllers[i],
                    labels[i],
                    numeric: numeric.contains(i),
                  ),
              ],
            ),
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () {
              final input = controllers.map((c) => c.text.trim()).toList();
              final problem = validate?.call(input);
              if (problem != null) {
                update(() => error = problem);
                return;
              }
              Navigator.pop(context, input);
            },
            child: const Text('保存'),
          ),
        ],
      ),
    ),
  );
  // Await the dialog's reverse transition before releasing its controllers.
  unawaited(
    Future<void>.delayed(const Duration(milliseconds: 350), () {
      for (final c in controllers) {
        c.dispose();
      }
    }),
  );
  return result;
}

Future<bool> confirm(BuildContext context, String title, String text) async =>
    await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(title),
        content: Text(text),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: const Text('确认'),
          ),
        ],
      ),
    ) ??
    false;

class Home extends StatefulWidget {
  final Store store;
  const Home(this.store, {super.key});
  @override
  State<Home> createState() => _HomeState();
}

class _HomeState extends State<Home> {
  Store get store => widget.store;
  late Future<List<DataRowMap>> load;
  @override
  void initState() {
    super.initState();
    load = _init();
  }

  Future<List<DataRowMap>> _init() async {
    await store.recover();
    return store.batches();
  }

  void refresh() {
    final next = store.batches();
    setState(() {
      load = next;
    });
  }

  Future<void> open(DataRowMap row) async {
    await Navigator.of(
      context,
    ).push(MaterialPageRoute<void>(builder: (_) => BatchPage(store, row)));
    if (mounted) refresh();
  }

  Future<void> add() async {
    final ids = (await store.batches())
        .map((row) => row['id'] as String)
        .toSet();
    if (!mounted) return;
    final v = await form(
      context,
      '新建批次',
      ['批次编号'],
      [nextBatchNumber(DateTime.now(), ids)],
      validate: (input) => input.single.isEmpty
          ? '批次编号不能为空'
          : ids.contains(input.first)
          ? '批次编号已存在，请更换'
          : null,
    );
    if (!mounted || v == null) return;
    try {
      await store.newBatch(v.single);
      final row = await store.batchById(v[0]);
      if (mounted) await open(row);
    } catch (e) {
      if (mounted) notice(context, '无法创建批次：$e');
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(
      title: const Row(
        children: [
          Icon(Icons.air_rounded, color: LabStyle.primary, size: 23),
          SizedBox(width: 8),
          Flexible(
            child: Text(
              'AIR LAB',
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(letterSpacing: 1.5),
            ),
          ),
        ],
      ),
      actions: [
        IconButton(
          tooltip: 'ROI 模板',
          onPressed: () => Navigator.push(
            context,
            MaterialPageRoute<void>(builder: (_) => TemplatePage(store)),
          ),
          icon: const Icon(Icons.crop_free),
        ),
        IconButton(
          tooltip: '本地日志',
          onPressed: () => showLogs(context, store, null),
          icon: const Icon(Icons.receipt_long),
        ),
        IconButton(
          tooltip: '系统配置',
          onPressed: () => editSettings(context, store),
          icon: const Icon(Icons.settings_outlined),
        ),
      ],
    ),
    floatingActionButtonLocation: FloatingActionButtonLocation.centerFloat,
    floatingActionButton: FilledButton.icon(
      onPressed: add,
      icon: const Icon(Icons.add_rounded),
      label: const Text('建立测试'),
      style: FilledButton.styleFrom(
        minimumSize: const Size(204, 48),
        backgroundColor: LabStyle.primary.withValues(alpha: .92),
      ),
    ),
    body: FutureBuilder(
      future: load,
      builder: (context, s) {
        if (s.hasError) return Center(child: Text('数据库打开失败：${s.error}'));
        if (!s.hasData) return const Center(child: CircularProgressIndicator());
        final rows = s.data!;
        return Align(
          alignment: Alignment.topCenter,
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 1100),
            child: ListView(
              padding: EdgeInsets.fromLTRB(
                20,
                12,
                20,
                84 + MediaQuery.paddingOf(context).bottom,
              ),
              children: [
                const Text('AIR QUALITY WORKSPACE', style: LabStyle.eyebrow),
                const SizedBox(height: 6),
                Text(
                  '空气质量实验室',
                  style: Theme.of(context).textTheme.headlineLarge,
                ),
                const SizedBox(height: 6),
                Text(
                  'PM2.5 视觉采集与数据复核',
                  style: Theme.of(
                    context,
                  ).textTheme.bodyMedium?.copyWith(color: LabStyle.secondary),
                ),
                const SizedBox(height: 22),
                const LabOverview(),
                const SizedBox(height: 24),
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        '测试批次',
                        style: Theme.of(context).textTheme.titleLarge,
                      ),
                    ),
                    LabBadge('${rows.length} 个批次'),
                  ],
                ),
                const SizedBox(height: 10),
                if (rows.isEmpty)
                  const Card(
                    child: Padding(
                      padding: EdgeInsets.all(24),
                      child: Text('暂无批次。新建批次后，可在取景画面框选仪器屏幕。'),
                    ),
                  ),
                for (final row in rows)
                  Card(
                    clipBehavior: Clip.antiAlias,
                    child: ListTile(
                      contentPadding: const EdgeInsets.only(left: 14, right: 6),
                      onTap: () => open(row),
                      leading: Container(
                        width: 40,
                        height: 40,
                        decoration: BoxDecoration(
                          color: LabStyle.primaryWash,
                          borderRadius: BorderRadius.circular(12),
                        ),
                        child: Icon(
                          row['status'] == 2
                              ? Icons.history_rounded
                              : Icons.layers_outlined,
                          color: LabStyle.primary,
                          size: 21,
                        ),
                      ),
                      title: Text(
                        batchTitle(row),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: Theme.of(context).textTheme.titleMedium,
                      ),
                      subtitle: Padding(
                        padding: const EdgeInsets.only(top: 5, bottom: 5),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            LabBadge(
                              ['未开始', '采集中', '已停止'][row['status'] as int],
                              color: row['status'] == 1
                                  ? LabStyle.green
                                  : LabStyle.secondary,
                              background: row['status'] == 1
                                  ? LabStyle.greenWash
                                  : LabStyle.canvas,
                            ),
                            const SizedBox(height: 5),
                            Text(
                              [
                                dateLabel(
                                  (row['started'] ?? row['created']) as int?,
                                ),
                                if ((row['tester'] as String? ?? '')
                                    .trim()
                                    .isNotEmpty)
                                  row['tester'],
                              ].join(' · '),
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: Theme.of(context).textTheme.bodySmall,
                            ),
                          ],
                        ),
                      ),
                      trailing: IconButton(
                        tooltip: '删除批次',
                        icon: const Icon(
                          Icons.delete_outline_rounded,
                          size: 20,
                        ),
                        onPressed: () async {
                          if (await confirm(
                                context,
                                '删除批次？',
                                '会删除该批次及其全部记录和关联日志。',
                              ) &&
                              mounted) {
                            final frozen =
                                jsonDecode(row['config'] as String) as Map;
                            if (frozen['fieldEvidenceKey']
                                case final String key) {
                              if (Platform.isAndroid) {
                                await NativeSource.channel.invokeMethod<bool>(
                                  'evidenceDelete',
                                  key,
                                );
                              }
                            }
                            await store.deleteBatch(row['id'] as String);
                            if (mounted) refresh();
                          }
                        },
                      ),
                    ),
                  ),
              ],
            ),
          ),
        );
      },
    ),
  );
}

class LabOverview extends StatelessWidget {
  const LabOverview({super.key});
  @override
  Widget build(BuildContext context) => DecoratedBox(
    decoration: const BoxDecoration(
      border: Border(left: BorderSide(color: LabStyle.line, width: 2)),
    ),
    child: Padding(
      padding: const EdgeInsets.symmetric(
        horizontal: LabStyle.gap,
        vertical: 4,
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text('关于本地采集', style: Theme.of(context).textTheme.titleMedium),
          const SizedBox(height: 4),
          Text(
            '框选仪器屏幕，查看与复核读数。数据仅保存在本机，可导出 CSV。',
            style: Theme.of(context).textTheme.bodySmall,
          ),
        ],
      ),
    ),
  );
}

class BatchPage extends StatefulWidget {
  final Store store;
  final DataRowMap initial;
  const BatchPage(this.store, this.initial, {super.key});
  @override
  State<BatchPage> createState() => _BatchPageState();
}

class _BatchPageState extends State<BatchPage> with WidgetsBindingObserver {
  Store get store => widget.store;
  late DataRowMap batch;
  String get id => batch['id'] as String;
  int get status => batch['status'] as int;
  late List<Roi> rois;
  CaptureSource? source;
  CameraState? camera;
  CaptureLoop? loop;
  Timer? cameraPoll, rowPreviewTimer;
  Future<void>? rowPreviewInFlight;
  int rowPreviewRevision = 0;
  String? rowPreviewMessage;
  bool polling = false;
  CaptureConfig config = const CaptureConfig();
  List<DataRowMap> records = [], trend = [], latest = [];
  DataRowMap stats = {};
  int selected = -1, page = 0, from = 0, to = 1, zoom = 1, back = 0;
  String filter = 'all';
  bool busy = false, table = false, leaving = false, trendFullscreen = false;
  List<DeviceOrientation> orientationPolicy = const [];
  bool adjusting = false, sendingExposure = false, sendingZoom = false;
  double? pinchBase, wantedZoom;
  int? wantedExposure;
  int? wantedShutterStep;
  final Map<String, List<Roi>> lensDrafts = {};
  bool lensReview = false;
  bool traceField = hardwareValidation;
  String roiModeLabel(RoiReadMode mode) => switch (mode) {
    RoiReadMode.autoInteger => '自动整数 · 位数可变',
    RoiReadMode.ledThree => '数码管三位 · 保留前导零',
    RoiReadMode.fixedThree => '固定三位整数屏 · 缺位不入库',
    RoiReadMode.outerOnly => '通用外框 · 允许小数',
  };
  List<Roi> get activeInner => switch (source) {
    NativeSource native
        when native.innerTurns == camera?.ocrTurns &&
            native.innerGeometry == camera?.data['analysisGeometry'] =>
      native.innerRois,
    _ => const [],
  };
  Offset? focusPoint;
  bool? focusSuccess;
  Offset? get heldFocusPoint {
    final state = camera;
    if (state?.focusHeld != true) return null;
    final x = state!.data['focusHoldX'];
    final y = state.data['focusHoldY'];
    return x is num && y is num ? Offset(x.toDouble(), y.toDouble()) : null;
  }

  int? get exposureIndex =>
      wantedExposure ?? camera?.data['exposureIndex'] as int?;

  bool get demo =>
      source?.demo == true ||
      (jsonDecode(batch['config'] as String) as Map)['mode'] == 'demo';
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    batch = widget.initial;
    updateOrientationPolicy();
    rois = Store.decodeRois(batch['rois']);
    unawaited(
      run(() async {
        config = status == 0
            ? await store.loadConfig()
            : CaptureConfig.fromJson(
                jsonDecode(batch['config'] as String) as Map,
              );
        if (status == 0) {
          await useCamera();
        } else {
          await reload();
        }
      }),
    );
  }

  Future<void> run(Future<void> Function() operation) async {
    if (busy) return;
    setState(() => busy = true);
    try {
      await operation();
    } catch (e) {
      if (mounted) notice(context, '操作失败：$e');
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> useCamera() async {
    cameraPoll?.cancel();
    await source?.close();
    final current = NativeSource()..config = config;
    source = current;
    adjusting = false;
    wantedExposure = null;
    wantedShutterStep = null;
    focusPoint = null;
    focusSuccess = null;
    final previousLens = camera?.data['lensId'];
    camera = await current.open();
    final newLens = camera?.data['lensId'];
    if (newLens != null && previousLens != null && newLens != previousLens) {
      lensDrafts[previousLens as String] = List.of(rois);
      rois = List.of(lensDrafts[newLens] ?? []);
      selected = -1;
      lensReview = rois.isNotEmpty;
    }
    if (!mounted) {
      await current.close();
      return;
    }
    {
      cameraPoll = Timer.periodic(const Duration(milliseconds: 250), (_) async {
        if (!mounted ||
            polling ||
            busy ||
            sendingExposure ||
            sendingZoom ||
            status == 2 ||
            source != current) {
          return;
        }
        polling = true;
        try {
          final next = await current.state();
          if (mounted &&
              source == current &&
              status != 2 &&
              !busy &&
              !sendingExposure &&
              !sendingZoom &&
              (next.previewDescription != camera?.previewDescription ||
                  next.data['aeState'] != camera?.data['aeState'] ||
                  next.focusHeld != camera?.focusHeld ||
                  next.manualShutterNs != camera?.manualShutterNs ||
                  (adjusting &&
                      next.appliedShutterNs != camera?.appliedShutterNs) ||
                  next.shutterStepsNs.length != camera?.shutterStepsNs.length ||
                  next.data['zoomRatio'] != camera?.data['zoomRatio'] ||
                  next.data['fixed30Reported'] !=
                      camera?.data['fixed30Reported'] ||
                  next.data['adjustSupported'] !=
                      camera?.data['adjustSupported'] ||
                  next.aspect != camera?.aspect ||
                  next.turns != camera?.turns ||
                  next.ocrTurns != camera?.ocrTurns ||
                  next.data['analysisGeometry'] !=
                      camera?.data['analysisGeometry'] ||
                  next.bufferTurns != camera?.bufferTurns ||
                  !listEquals(next.crop, camera?.crop) ||
                  next.description != camera?.description ||
                  next.texture != camera?.texture ||
                  next.probeSupported != camera?.probeSupported ||
                  next.tuneSupported != camera?.tuneSupported ||
                  !listEquals(
                    next.blockers(rois, config.period),
                    camera?.blockers(rois, config.period),
                  ))) {
            final changedGeometry =
                next.data['analysisGeometry'] !=
                camera?.data['analysisGeometry'];
            setState(() => camera = next);
            if (changedGeometry &&
                status == 0 &&
                !adjusting &&
                next.data['newFrameConfirmed'] == true &&
                rois.any((r) => r.usesInner)) {
              queueRowPreview();
            }
          }
        } catch (_) {
          /* Reconnect is available from the editor. */
        } finally {
          polling = false;
        }
      });
    }
    if (mounted) setState(() {});
  }

  Future<void> reload() async {
    final current = DateTime.now().millisecondsSinceEpoch;
    final start = (batch['started'] as int? ?? current) - config.period;
    final stop = batch['stopped'] as int? ?? current;
    final span = (stop - start).clamp(config.period, 1 << 50);
    final window = status == 2
        ? (span ~/ zoom).clamp(config.period, span)
        : config.window * 1000;
    final end = status == 2
        ? (stop - back * (window ~/ 2)).clamp(start + window, stop)
        : stop;
    final begin = end - window;
    final newTrend = await store.trend(id, begin, end);
    final newRecords = await store.records(id, filter, page * 50);
    final newStats = await store.stats(id);
    final newLatest = await store.latest(id, rois);
    if (mounted) {
      setState(() {
        trend = newTrend;
        records = newRecords;
        stats = newStats;
        latest = newLatest;
        from = begin;
        to = end;
      });
    }
  }

  void queueRowPreview({bool refresh = false}) {
    rowPreviewTimer?.cancel();
    final input = source;
    if (!Platform.isAndroid || status != 0 || input is! NativeSource) return;
    final revision = ++rowPreviewRevision;
    input.clearInnerRows();
    final draft = List<Roi>.of(rois.where((r) => r.usesInner && r.valid));
    setState(() => rowPreviewMessage = draft.isEmpty ? null : '等待确认数字行…');
    if (draft.isEmpty) return;
    rowPreviewTimer = Timer(const Duration(milliseconds: 280), () async {
      await rowPreviewInFlight;
      if (!mounted ||
          revision != rowPreviewRevision ||
          status != 0 ||
          source != input) {
        return;
      }
      if (busy || adjusting || camera?.texture == null) {
        setState(() => rowPreviewMessage = '请在相机就绪后重新确认裁切');
        return;
      }
      final geometry = camera?.data['analysisGeometry'];
      bool current() =>
          mounted &&
          !leaving &&
          status == 0 &&
          source == input &&
          revision == rowPreviewRevision &&
          geometry == camera?.data['analysisGeometry'];
      Future<void> check() async {
        try {
          await input.prepareRows(
            draft,
            preview: true,
            refresh: refresh,
            canApply: current,
          );
          if (!current()) return;
          final missing = draft.where(
            (r) => !activeInner.any((x) => x.device == r.device),
          );
          setState(
            () => rowPreviewMessage = missing.isEmpty
                ? '请核对绿色裁切框是否包含整行数字'
                : '未定位：${missing.map((r) => r.device).join('、')}，请调整外框后重试',
          );
        } catch (_) {
          if (current()) {
            setState(() => rowPreviewMessage = '未能确认裁切，请保持相机稳定后重试');
          }
        }
      }

      final request = check();
      rowPreviewInFlight = request;
      await request;
      if (rowPreviewInFlight == request) rowPreviewInFlight = null;
    });
  }

  Future<void> start() async {
    rowPreviewTimer?.cancel();
    rowPreviewRevision++;
    await rowPreviewInFlight;
    if (!mounted || leaving) return;
    final input = source;
    if (input == null || !validRois(rois)) {
      throw StateError('请至少配置一个合法且设备编号不重复的 ROI');
    }
    if (lensReview &&
        !await confirm(context, '确认当前镜头的 ROI', '请确认每个框都与当前镜头中的仪器数字对齐。')) {
      return;
    }
    if (!mounted) return;
    lensReview = false;
    var state = await input.state();
    if (canTuneToStart(state)) {
      final roi = rois[selected >= 0 && selected < rois.length ? selected : 0];
      state = await input.tune(roi);
      await store.log('action', state.description, id);
    }
    camera = state;
    if (!config.valid || !state.allows(rois, config.period)) {
      throw StateError(
        [
          state.description,
          ...state.blockers(rois, config.period),
          if (!config.valid) '系统采样设置无效。',
        ].join(' '),
      );
    }
    if (!mounted || leaving) return;
    if (Platform.isAndroid && input is NativeSource) {
      await input.prepareRows(rois);
      if (!mounted || leaving) return;
      final missing = rois
          .where(
            (roi) =>
                roi.usesInner &&
                !input.innerRois.any((r) => r.device == roi.device),
          )
          .toList();
      if (rois.any((roi) => roi.usesInner)) {
        final found = rois.where(
          (roi) => roi.usesInner && !missing.contains(roi),
        );
        setState(
          () => rowPreviewMessage = missing.isEmpty
              ? '请核对绿色裁切框是否包含整行数字'
              : '未定位：${missing.map((r) => r.device).join('、')}',
        );
        final ok = await confirm(
          context,
          '确认数字行裁切',
          [
            if (found.isNotEmpty)
              '${found.map((r) => r.device).join('、')}：请核对绿色框是否包住完整数字。',
            if (missing.isNotEmpty)
              '${missing.map((r) => r.device).join('、')} 尚未定位。可返回调整外框，或继续采集并自动重试未定位项。',
          ].join('\n'),
        );
        if (!ok || !mounted || leaving) return;
        state = await input.state();
        if (!mounted || leaving) return;
        camera = state;
        if (input.innerGeometry != state.data['analysisGeometry'] ||
            !state.allows(rois, config.period)) {
          throw StateError('确认期间相机坐标或锁定发生变化，请重新确认裁切');
        }
      }
      if (traceField) {
        final key = const Uuid().v4().replaceAll('-', '');
        await NativeSource.channel.invokeMethod<String>('evidenceDir', key);
        input.evidenceKey = key;
      }
    }
    if (!mounted || leaving) return;
    await store.begin(id, rois, {
      ...state.snapshot,
      ...config.toJson(),
      'mode': 'native',
      'fieldEvidenceEnabled': traceField && input is NativeSource,
      'hardwareValidation': hardwareValidation,
      if (input is NativeSource && input.evidenceKey != null)
        'fieldEvidenceKey': input.evidenceKey,
    });
    batch = await store.batchById(id);
    loop = CaptureLoop(
      store,
      id,
      List.unmodifiable(rois),
      config,
      input,
      reload,
      (message) async {
        final current = await store.batchById(id);
        await source?.close();
        if (mounted) {
          setState(() => batch = current);
          notice(context, message);
          await reload();
        }
      },
    );
    updateOrientationPolicy();
    loop!.resume();
    if (mounted) {
      notice(
        context,
        fieldEvidenceKey != null ? '已开启逐 ROI 现场证据' : '本批未开启逐 ROI 现场证据',
      );
    }
    await reload();
  }

  Future<void> stop([String reason = '停止采集']) async {
    await loop?.pause();
    if (status != 1) return;
    await store.stop(id, reason);
    batch = await store.batchById(id);
    await source?.close();
    if (mounted) await reload();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (!demo &&
        status == 1 &&
        (state == AppLifecycleState.hidden ||
            state == AppLifecycleState.paused ||
            state == AppLifecycleState.detached)) {
      unawaited(
        stop('应用离开前台，已停止采集').catchError((Object e) {
          if (mounted) notice(context, '停止失败：$e');
        }),
      );
    }
  }

  void updateOrientationPolicy({bool reset = false}) {
    final List<DeviceOrientation> next = reset
        ? const []
        : Platform.isAndroid && status == 1 && !demo
        ? const [DeviceOrientation.portraitUp]
        : trendFullscreen
        ? const [
            DeviceOrientation.landscapeLeft,
            DeviceOrientation.landscapeRight,
          ]
        : status == 0
        ? const [DeviceOrientation.portraitUp]
        : const [];
    if (listEquals(orientationPolicy, next)) return;
    orientationPolicy = next;
    // Desktop and OS configurations that ignore orientation requests still
    // receive a responsive layout; no artificial rotation of system insets.
    if (Platform.isAndroid || Platform.isIOS) {
      unawaited(SystemChrome.setPreferredOrientations(next));
    }
  }

  void showTrendFullscreen(bool show) {
    setState(() => trendFullscreen = show);
    updateOrientationPolicy();
  }

  @override
  void dispose() {
    updateOrientationPolicy(reset: true);
    cameraPoll?.cancel();
    rowPreviewTimer?.cancel();
    WidgetsBinding.instance.removeObserver(this);
    final current = loop;
    if (current != null) {
      unawaited(current.pause().whenComplete(() => source?.close()));
    } else {
      unawaited(source?.close());
    }
    super.dispose();
  }

  Future<void> exit() async {
    if (busy || leaving) return;
    if (status == 1 &&
        !await confirm(context, '退出采集？', '离开将停止当前批次，已保存的数据可以回放。')) {
      return;
    }
    if (!mounted) return;
    try {
      if (status == 1) await stop('离开监控页，已停止采集');
      if (mounted) {
        setState(() => leaving = true);
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted) Navigator.pop(context);
        });
      }
    } catch (e) {
      if (mounted) notice(context, '退出失败：$e');
    }
  }

  Future<void> saveTemplate() async {
    if (!validRois(rois) || camera?.texture == null) {
      throw StateError('请在真实取景中绘制合法 ROI');
    }
    final result = await form(context, '保存 ROI 模板', ['模板名称'], ['']);
    if (result != null) {
      await store.saveTemplate(
        result.single,
        rois,
        viewportVersion: camera?.data['viewportSchemaVersion'] as int? ?? 1,
      );
    }
    if (mounted && result != null) notice(context, '模板已保存');
  }

  Future<void> loadTemplate() async {
    final templates = await store.templates();
    if (!mounted) return;
    final row = await showDialog<DataRowMap>(
      context: context,
      builder: (c) => SimpleDialog(
        title: const Text('加载 ROI 模板'),
        children: [
          if (templates.isEmpty)
            const Padding(padding: EdgeInsets.all(20), child: Text('没有已保存的模板')),
          for (final row in templates)
            SimpleDialogOption(
              onPressed: () => Navigator.pop(c, row),
              child: Text('${row['name']}'),
            ),
        ],
      ),
    );
    if (row != null && mounted) {
      if (camera?.texture == null) throw StateError('请先连接真实相机，再加载和核对模板');
      final next = Store.decodeRois(row['rois']);
      if (!validRois(next)) throw StateError('模板无效：每批最多 8 个 ROI，坐标须合法且编号不得重复');
      if (!await confirm(
        context,
        '在当前镜头核对模板',
        '模板不保证与当前镜头、焦段或摆位一致。加载后请在真实取景核对每个框；如不对齐请重画。',
      )) {
        return;
      }
      if (!mounted) return;
      setState(() {
        rois = next;
        selected = -1;
        lensReview = true;
      });
      queueRowPreview();
    }
  }

  Future<void> editRecord(DataRowMap row) async {
    final v = await form(
      context,
      '${row['device']} · ${dateLabel(row['timestamp'] as int)}',
      ['人工 PM2.5（留空仅修改备注）', '备注'],
      ['', '${row['remark']}'],
      numeric: {0},
    );
    if (v == null) return;
    final value = double.tryParse(v[0]);
    if (v[0].isNotEmpty && (value == null || !value.isFinite || value < 0)) {
      throw ArgumentError('请输入非负数值');
    }
    await store.correct(row['id'] as int, id, value, v[1]);
    await reload();
  }

  Future<void> export({bool failures = false, File? destination}) async {
    final safe = id.replaceAll(RegExp(r'[^a-zA-Z0-9_.-]'), '_');
    final name =
        '${demo ? 'DEMO_' : ''}${safe.isEmpty ? 'batch' : safe}${failures ? '_ocr_failures' : ''}.csv';
    final sink = destination?.openWrite();
    final out = StringBuffer();
    void emit(String value) {
      if (sink == null) {
        out.write(value);
      } else {
        sink.write(value);
      }
    }

    emit('\uFEFF');
    emit(
      csvLine(
        failures
            ? ['timestamp_ms', 'time_str', 'batch_id', 'content', 'type']
            : [
                'timestamp_ms',
                'scheduled_at_ms',
                'actual_interval_ms',
                'time_str',
                'batch_id',
                'device_id',
                'pm25_value',
                'confidence',
                'is_manual_modify',
                'remark',
                'status',
                'raw_pm25_value',
                'corrected_pm25_value',
                'model_version',
                'model_sha256',
                'cycle_ms',
                'roi_index',
                'raw_text',
              ],
      ),
    );
    final frozen = jsonDecode(batch['config'] as String) as Map;
    final roiIndexes = {
      for (var i = 0; i < rois.length; i++) rois[i].device: i + 1,
    };
    var after = 0;
    while (true) {
      final rows = failures
          ? await store.ocrLogs(id, after)
          : await store.exportPage(id, after);
      for (final row in rows) {
        emit(
          csvLine(
            failures
                ? [
                    row['time'],
                    dateLabel(row['time'] as int),
                    id,
                    row['content'],
                    row['type'],
                  ]
                : [
                    row['timestamp'],
                    row['scheduled'],
                    row['interval'],
                    dateLabel(row['timestamp'] as int),
                    id,
                    row['device'],
                    row['value'],
                    row['confidence'],
                    row['manual'] == 1,
                    row['remark'],
                    row['status'],
                    row['original_value'],
                    row['manual'] == 1 ? row['value'] : null,
                    frozen['modelVersion'],
                    frozen['modelSha256'],
                    frozen['period'],
                    roiIndexes[row['device']],
                    row['raw_text'],
                  ],
          ),
        );
      }
      await sink?.flush();
      if (rows.length < 1000) break;
      after = rows.last['id'] as int;
    }
    if (sink != null) {
      await sink.close();
      return;
    }
    final bytes = Uint8List.fromList(utf8.encode(out.toString()));
    final path = await FilePicker.platform.saveFile(
      dialogTitle: '导出 CSV',
      fileName: name,
      type: FileType.custom,
      allowedExtensions: ['csv'],
      bytes: Platform.isAndroid ? bytes : null,
    );
    if (path == null) return;
    if (!Platform.isAndroid) await File(path).writeAsBytes(bytes, flush: true);
    await store.log('action', '导出 $name', id);
    if (mounted) notice(context, '已导出 $name');
  }

  String? get fieldEvidenceKey =>
      (jsonDecode(batch['config'] as String) as Map)['fieldEvidenceKey']
          as String?;

  Future<void> exportEvidence() async {
    final key = fieldEvidenceKey;
    if (!Platform.isAndroid || key == null || status != 2) return;
    final path = await NativeSource.channel.invokeMethod<String>(
      'evidenceDir',
      key,
    );
    if (path == null) throw StateError('诊断目录不可用');
    await export(destination: File('$path/readings.csv'));
    final jsonl = File('$path/candidates.jsonl').openWrite();
    final csv = File('$path/scheduled.csv').openWrite();
    csv.write(
      csvLine([
        'batch',
        'scheduled_at_ms',
        'device_id',
        'status',
        'value',
        'raw_text',
        'error',
      ]),
    );
    try {
      var after = 0;
      while (true) {
        final rows = await store.evidencePage(id, after);
        for (final row in rows) {
          final content = row['content'] as String;
          final data = jsonDecode(content) as Map;
          jsonl.writeln(content);
          csv.write(
            csvLine([
              id,
              data['scheduledAtMs'],
              data['device'],
              data['status'],
              data['value'],
              data['text'],
              data['error'],
            ]),
          );
        }
        await jsonl.flush();
        await csv.flush();
        if (rows.length < 1000) break;
        after = rows.last['id'] as int;
      }
    } finally {
      await jsonl.close();
      await csv.close();
    }
    final safe = id.replaceAll(RegExp(r'[^a-zA-Z0-9_.-]'), '_');
    final saved = await NativeSource.channel.invokeMethod<bool>(
      'evidenceExport',
      {'key': key, 'name': '$safe-field-evidence.zip'},
    );
    if (saved == true && mounted) notice(context, '已导出逐帧诊断包');
  }

  List<String> get startBlockers => [
    ...?camera?.blockers(rois, config.period),
    if (camera == null) '正在连接采集源，请稍候。',
    if (!validRois(rois)) '请先画出至少一个有效 ROI，且设备编号不能重复。',
    if (!config.valid) '请在首页的系统配置中检查采样设置。',
  ];

  Future<void> showCaptureStatus() => showDialog<void>(
    context: context,
    builder: (c) => AlertDialog(
      title: Text(demo ? '离线演示状态' : '真实采集状态'),
      content: SingleChildScrollView(
        child: ListBody(
          children: [
            Text(camera?.description ?? '正在连接采集源'),
            if (camera?.previewDescription case final details?) Text(details),
            if (camera?.data.containsKey('fixed30Requested') == true)
              Text(
                camera?.data['fixed30Reported'] == true
                    ? '相机请求：固定 30 FPS'
                    : camera?.data['fixed30Requested'] == true
                    ? '已请求固定 30 FPS，等待相机确认'
                    : '设备未提供固定 30 FPS；显示实测帧率',
              ),
            if (camera?.data['antiBanding'] case final int mode)
              Text('防条带：${antiBandingName(mode)}（相机回报）'),
            if (camera?.focusHeld == true) const Text('已锁定手选对焦点'),
            if ((camera?.data['lockedExposureNs'], camera?.data['lockedIso'])
                case (final int shutter, final int iso))
              Text(
                '已锁快门 ${(shutter / 1000000).toStringAsFixed(2)} ms · ISO $iso',
              ),
            const SizedBox(height: 12),
            if (startBlockers.isEmpty)
              const Text('已就绪，可以开始。')
            else
              ...startBlockers.map(
                (reason) => Padding(
                  padding: const EdgeInsets.only(bottom: 6),
                  child: Text('• $reason'),
                ),
              ),
            if (!demo &&
                !hardwareValidation &&
                camera?.data['validated'] != true)
              const Padding(
                padding: EdgeInsets.only(top: 8),
                child: Text(
                  '模型随安装包提供。正式采集还需在目标手机上通过识别、采样档位与 AF/AE 锁定验收；模型加载故障见上方提示。',
                ),
              ),
          ],
        ),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.pop(c), child: const Text('关闭')),
      ],
    ),
  );

  Future<void> exportQualitySample(Roi roi) async {
    final input = source;
    if (input is! NativeSource || !Platform.isAndroid) return;
    final sample = await input.qualitySample(roi);
    if (!mounted || source != input) return;
    Future<void> audit(String phase) async {
      if (input != source) return;
      final before = sample['viewportBefore'] as Map;
      var report = await input.state();
      final wait = Stopwatch()..start();
      Future<void> waitForFrame() async {
        while (mounted &&
            input == source &&
            report.data['sessionId'] == before['sessionId'] &&
            report.data['newFrameConfirmed'] != true &&
            wait.elapsedMilliseconds < 1800) {
          await Future<void>.delayed(const Duration(milliseconds: 60));
          report = await input.state();
        }
      }

      await waitForFrame();
      final expected = (before['zoomRatio'] as num?)?.toDouble();
      final current = (report.data['zoomRatio'] as num?)?.toDouble();
      Object? recoveryError;
      if (mounted &&
          input == source &&
          expected != null &&
          current != null &&
          report.data['sessionId'] == before['sessionId'] &&
          report.data['lensId'] == before['lensId'] &&
          (expected - current).abs() > .005) {
        try {
          report = await input.zoom(expected);
          wait.reset();
          await waitForFrame();
        } catch (error) {
          recoveryError = error.toString();
        }
      }
      final data = report.data;
      if (mounted && input == source) setState(() => camera = report);
      await store.log(
        'camera',
        jsonEncode({
          'operation': 'qualitySample',
          'phase': phase,
          'restoreError': ?recoveryError,
          'before': sample['viewportBefore'],
          'after': {
            for (final k in [
              'sessionId',
              'lensId',
              'zoomRatio',
              'viewportVersion',
              'newFrameConfirmed',
              'displayTurns',
              'ocrTurns',
            ])
              k: data[k],
          },
        }),
        id,
      );
      if (mounted &&
          (recoveryError != null ||
              data['sessionId'] != before['sessionId'] ||
              data['lensId'] != before['lensId'])) {
        notice(context, '相机会话或倍率未能恢复，请重新确认取景与 ROI');
      }
    }

    await store.log(
      'camera',
      jsonEncode({
        'operation': 'qualitySample',
        'phase': 'frame',
        'before': sample['viewportBefore'],
        'after': sample['viewportAfter'],
      }),
      id,
    );
    if (!mounted) return;
    final image = sample.remove('image') as Uint8List;
    final text = sample['text']?.toString() ?? '';
    final truth = await showDialog<List<String>>(
      context: context,
      builder: (context) => _QualityTruthDialog(image: image),
    );
    await audit('truthDialogClosed');
    if (!mounted || truth == null) return;
    final name = 'PM25-sample-${sample['timestampMs']}.json';
    final payload = <String, Object?>{
      'format': 'pm25-quality-sample-v1',
      'truth': truth[0],
      'conditions': truth[1],
      'roi': roi.toJson(),
      'ocr': sample,
      'lowThreshold': config.low,
      'highThreshold': config.high,
      'imagePngBase64': base64Encode(image),
    };
    final path = await FilePicker.platform.saveFile(
      dialogTitle: '保存真机诊断样本',
      fileName: name,
      bytes: Uint8List.fromList(utf8.encode(jsonEncode(payload))),
    );
    await audit('filePickerClosed');
    if (path == null) return;
    await store.log('camera', '保存真机样本 $name（${roi.device}，模型原文 "$text"）', id);
    if (mounted) notice(context, '已保存真机样本');
  }

  Future<void> showRois() async {
    final i = await showModalBottomSheet<int>(
      context: context,
      useSafeArea: true,
      isScrollControlled: true,
      showDragHandle: true,
      builder: (c) => FractionallySizedBox(
        heightFactor: .75,
        child: SafeArea(
          top: false,
          child: Column(
            children: [
              Text(
                'ROI 列表 · ${rois.length}',
                style: Theme.of(context).textTheme.titleLarge,
              ),
              if (rois.isEmpty)
                const Padding(
                  padding: EdgeInsets.all(20),
                  child: Text('回到取景画面后，拖动空白处添加 ROI。'),
                ),
              Expanded(
                child: ListView.builder(
                  itemCount: rois.length,
                  itemBuilder: (c, i) => ListTile(
                    leading: const Icon(Icons.crop_free),
                    title: Text(rois[i].device),
                    subtitle: Platform.isAndroid
                        ? Text(roiModeLabel(rois[i].readMode))
                        : null,
                    selected: i == selected,
                    onTap: () => Navigator.pop(c, i),
                    trailing: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        if (Platform.isAndroid &&
                            !demo &&
                            camera?.probeSupported == true)
                          IconButton(
                            tooltip: '导出识别诊断样本',
                            icon: const Icon(Icons.fact_check_outlined),
                            onPressed: () =>
                                Navigator.pop(c, rois.length * 2 + i),
                          ),
                        if (Platform.isAndroid)
                          IconButton(
                            tooltip: '选择读数模式',
                            icon: const Icon(Icons.pin_outlined),
                            onPressed: () =>
                                Navigator.pop(c, rois.length * 3 + i),
                          ),
                        IconButton(
                          tooltip: '编辑设备编号',
                          icon: const Icon(Icons.edit_outlined),
                          onPressed: () => Navigator.pop(c, -i - 1),
                        ),
                        IconButton(
                          tooltip: '删除 ROI',
                          icon: const Icon(Icons.close),
                          onPressed: () => Navigator.pop(c, rois.length + i),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
            ],
          ),
        ),
      ),
    );
    if (i == null || !mounted) return;
    if (i >= rois.length * 3) {
      final n = i - rois.length * 3;
      final mode = await showDialog<RoiReadMode>(
        context: context,
        builder: (c) => SimpleDialog(
          title: Text('${rois[n].device} · 读数模式'),
          children: [
            for (final mode in [
              RoiReadMode.autoInteger,
              RoiReadMode.ledThree,
              RoiReadMode.fixedThree,
              RoiReadMode.outerOnly,
            ])
              SimpleDialogOption(
                onPressed: () => Navigator.pop(c, mode),
                child: Text(roiModeLabel(mode)),
              ),
          ],
        ),
      );
      if (mode != null && mounted) {
        setState(() => rois = [...rois]..[n] = rois[n].withReadMode(mode));
        queueRowPreview();
      }
      return;
    }
    if (i >= rois.length * 2) {
      await run(() => exportQualitySample(rois[i - rois.length * 2]));
      return;
    }
    if (i < 0) {
      final n = -i - 1;
      await run(() async {
        final v = await form(context, '编辑 ROI', ['设备编号'], [rois[n].device]);
        if (v == null || !mounted) return;
        final next = [...rois]..[n] = rois[n].rename(v.single.trim());
        if (!validRois(next)) throw ArgumentError('设备编号无效或重复');
        setState(() {
          rois = next;
          selected = n;
        });
        queueRowPreview();
      });
    } else if (i >= rois.length) {
      setState(() {
        rois = [...rois]..removeAt(i - rois.length);
        selected = -1;
      });
      queueRowPreview();
    } else {
      setState(() => selected = i);
    }
  }

  bool canTuneToStart(CameraState? state) =>
      config.valid &&
      validRois(rois) &&
      state?.tuneSupported == true &&
      state?.data['ready'] != true &&
      state!.withReady.allows(rois, config.period);

  Widget liveCameraCard({bool fullscreen = false}) {
    final current = loop;
    final labels = <String, String>{};
    for (final roi in rois) {
      final row = current?.latestRound[roi.device];
      final value = row?['value'] as num?;
      labels[roi.device] = current == null || !current.active
          ? '已暂停'
          : current.droppedLatest
          ? '本轮丢拍'
          : row?['status'] == 'review' && value == null
          ? '待复核（未入值）'
          : (row?['diagnostics'] as Map?)?['locationState'] == 'unlocated'
          ? '未定位数字行'
          : row?['status'] == 'failed'
          ? '识别失败'
          : value == null
          ? '等待采样'
          : '${row?['text'] ?? value}${row?['status'] == 'review' ? '（待复核）' : ''}';
    }
    final view = camera?.texture == null
        ? const Center(child: Text('暂未收到相机画面'))
        : RoiCanvas(
            rois: rois,
            selected: -1,
            texture: camera?.texture,
            aspect: camera?.aspect ?? 9 / 16,
            turns: camera?.turns ?? 0,
            bufferTurns: camera?.bufferTurns ?? 0,
            crop: camera?.crop,
            demo: false,
            onSelect: (_) {},
            liveLabels: labels,
            innerRois: activeInner,
          );
    return Card(
      margin: fullscreen ? EdgeInsets.zero : null,
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text('实时相机', style: Theme.of(context).textTheme.titleLarge),
            if (!fullscreen)
              if (camera?.previewDescription case final details?) Text(details),
            const SizedBox(height: 8),
            if (fullscreen)
              Expanded(child: view)
            else
              ConstrainedBox(
                constraints: const BoxConstraints(maxHeight: 420),
                child: view,
              ),
          ],
        ),
      ),
    );
  }

  Future<void> focusPreview(Offset point) async {
    final input = source;
    if (input is! NativeSource ||
        !adjusting ||
        busy ||
        sendingExposure ||
        sendingZoom) {
      return;
    }
    await run(() async {
      focusPoint = point;
      focusSuccess = null;
      try {
        camera = await input.focusAt(point.dx, point.dy);
        focusSuccess = camera?.focusHeld == true ? true : null;
      } catch (_) {
        focusSuccess = false;
        rethrow;
      }
    });
  }

  Future<void> changeExposure(int index) async {
    final input = source;
    if (input is! NativeSource || !adjusting || busy || sendingZoom) return;
    setState(() => wantedExposure = index);
    if (sendingExposure) return;
    setState(() => sendingExposure = true);
    try {
      while (mounted && source == input && wantedExposure != null) {
        final next = wantedExposure!;
        final state = await input.exposure(next);
        if (!mounted || source != input) break;
        setState(() {
          camera = state;
          if (wantedExposure == next) wantedExposure = null;
        });
      }
    } catch (e) {
      if (mounted && source == input) notice(context, '曝光调整失败：$e');
    } finally {
      if (mounted) {
        setState(() {
          wantedExposure = null;
          sendingExposure = false;
        });
      }
    }
  }

  Future<void> changeShutter(int step, List<int> steps) async {
    final input = source;
    if (input is! NativeSource ||
        !adjusting ||
        busy ||
        sendingZoom ||
        (sendingExposure && wantedShutterStep == null)) {
      return;
    }
    setState(() => wantedShutterStep = step);
    if (sendingExposure) return;
    setState(() => sendingExposure = true);
    try {
      while (mounted && source == input && wantedShutterStep != null) {
        final next = wantedShutterStep!;
        final exposure = next == 0 ? null : steps[next - 1];
        final state = camera?.manualShutterNs == exposure
            ? camera
            : await input.shutter(exposure);
        if (!mounted || source != input) return;
        setState(() {
          camera = state;
          if (wantedShutterStep == next) wantedShutterStep = null;
        });
      }
    } catch (e) {
      if (mounted && source == input) notice(context, '快门调整失败：$e');
    } finally {
      if (mounted) {
        setState(() {
          wantedShutterStep = null;
          sendingExposure = false;
        });
      }
    }
  }

  double? get cameraZoom => (camera?.data['zoomRatio'] as num?)?.toDouble();
  bool get canZoom {
    final min = camera?.data['minZoom'] as num?;
    final max = camera?.data['maxZoom'] as num?;
    return min != null && max != null && max > min;
  }

  Future<void> zoomPreview(double scale) async {
    final input = source;
    final base = pinchBase;
    if (!mounted ||
        input is! NativeSource ||
        !adjusting ||
        busy ||
        sendingExposure ||
        base == null ||
        !canZoom) {
      return;
    }
    final min = camera!.data['minZoom'] as num;
    final max = camera!.data['maxZoom'] as num;
    wantedZoom = (base * scale).clamp(min, max).toDouble();
    if (sendingZoom) return;
    setState(() => sendingZoom = true);
    var applied = cameraZoom ?? base;
    try {
      while (mounted && source == input && wantedZoom != null) {
        final target = wantedZoom!;
        wantedZoom = null;
        if ((target - applied).abs() < .015) continue;
        final report = await input.zoom(target);
        applied = (report.data['zoomRatio'] as num?)?.toDouble() ?? target;
        if (!mounted || source != input) break;
        // Keep the texture attached while CameraX supplies the first post-zoom frame.
        setState(() {
          if (report.texture != null) camera = report;
          lensReview = rois.isNotEmpty;
          focusPoint = null;
          focusSuccess = null;
        });
      }
    } catch (e) {
      await store.log('camera', '相机变焦失败：$e', id);
      if (mounted && source == input) notice(context, '变焦没有完成：$e');
    } finally {
      if (mounted) {
        setState(() {
          wantedZoom = null;
          sendingZoom = false;
        });
      }
    }
  }

  Future<void> selectLens(String key) async {
    final input = source;
    final previous = camera?.data['lensId'];
    if (input is! NativeSource ||
        !adjusting ||
        busy ||
        sendingExposure ||
        sendingZoom ||
        key == previous) {
      return;
    }
    await run(() async {
      final current = await input.switchLens(key);
      if (!mounted || source != input) return;
      final actual = current.data['lensId'];
      setState(() {
        camera = current;
        focusPoint = null;
        focusSuccess = null;
        if (actual != null && actual != previous) {
          if (previous is String) lensDrafts[previous] = List.of(rois);
          rois = List.of(lensDrafts[actual] ?? []);
          selected = -1;
          lensReview = rois.isNotEmpty;
        }
      });
      await store.log(
        'camera',
        '镜头 $previous → $key；实际 $actual：${current.description}',
        id,
      );
      if (!mounted) return;
      if (actual != key) {
        notice(context, current.description);
      } else {
        notice(context, '光学镜头已切换，请重新核对或框选 ROI');
      }
    });
  }

  Widget lensSelector() {
    final options = (camera?.data['lenses'] as List? ?? const [])
        .whereType<Map>()
        .toList();
    if (options.length < 2) {
      return const Text('无其他可用光学焦段', style: TextStyle(fontSize: 11));
    }
    final active = camera?.data['lensId'];
    return DropdownButton<String>(
      value: options.any((x) => x['id'] == active) ? active as String : null,
      hint: const Text('光学焦段'),
      underline: const SizedBox.shrink(),
      isDense: true,
      items: [
        for (final option in options)
          DropdownMenuItem(
            value: option['id'] as String,
            child: Text(
              option['mm'] is num && (option['mm'] as num) > 0
                  ? '${(option['mm'] as num).round()} mm 等效'
                  : '标准镜头',
              style: const TextStyle(fontSize: 12),
            ),
          ),
      ],
      onChanged: busy || sendingExposure || sendingZoom
          ? null
          : (key) {
              if (key != null) unawaited(selectLens(key));
            },
    );
  }

  String antiBandingName(int mode) => switch (mode) {
    0 => '关闭',
    1 => '50 Hz',
    2 => '60 Hz',
    3 => '自动',
    _ => '未知',
  };

  Widget antiBandingSelector() {
    final modes =
        (camera?.data['antiBandingModes'] as List?)
            ?.whereType<int>()
            .toSet()
            .toList() ??
        const <int>[];
    if (modes.isEmpty) return const SizedBox.shrink();
    final requested = camera?.data['requestedAntiBanding'] as int?;
    final actual = camera?.data['antiBanding'] as int?;
    final selected = modes.contains(requested)
        ? requested
        : (modes.contains(actual) ? actual : null);
    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        const Text('防条带', style: TextStyle(fontSize: 11)),
        DropdownButton<int>(
          isDense: true,
          value: selected,
          hint: const Text('相机默认'),
          items: [
            for (final mode in modes)
              DropdownMenuItem(value: mode, child: Text(antiBandingName(mode))),
          ],
          onChanged:
              busy || sendingExposure || sendingZoom || source is! NativeSource
              ? null
              : (mode) async {
                  final input = source;
                  if (mode == null || input is! NativeSource) return;
                  setState(() => sendingExposure = true);
                  try {
                    final state = await input.antiBanding(mode);
                    if (mounted && identical(source, input)) {
                      setState(() => camera = state);
                    }
                  } catch (e) {
                    if (mounted && identical(source, input)) {
                      notice(context, '防条带调整失败：$e');
                    }
                  } finally {
                    if (mounted) setState(() => sendingExposure = false);
                  }
                },
        ),
      ],
    );
  }

  Widget shutterSlider() {
    final steps = camera?.shutterStepsNs ?? const <int>[];
    final manual = camera?.manualShutterNs;
    final applied = camera?.appliedShutterNs;
    String ms(int ns) => '${(ns / 1000000).toStringAsFixed(2)} ms';
    final label = manual == null
        ? (applied == null ? '自动快门' : '自动快门 · ${ms(applied)}')
        : (applied == null ? '手动快门 · 等待回报' : '手动快门 · ${ms(applied)}');
    if (steps.isEmpty) {
      return Text('$label（不支持手动）', style: const TextStyle(fontSize: 11));
    }
    final step = (wantedShutterStep ?? steps.indexOf(manual ?? -1) + 1).clamp(
      0,
      steps.length,
    );
    String stepLabel(int i) => i == 0 ? '自动' : ms(steps[i - 1]);
    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(label, style: const TextStyle(fontSize: 12)),
        if (wantedShutterStep != null)
          Text('应用 ${stepLabel(step)}…', style: const TextStyle(fontSize: 11)),
        Slider(
          value: step.toDouble(),
          max: steps.length.toDouble(),
          divisions: steps.length,
          label: stepLabel(step),
          semanticFormatterCallback: (v) => '快门 ${stepLabel(v.round())}',
          onChanged:
              busy ||
                  sendingZoom ||
                  applied == null ||
                  (sendingExposure && wantedShutterStep == null)
              ? null
              : (v) => unawaited(changeShutter(v.round(), steps)),
        ),
        const Text('左端自动 · 向右延长快门', style: TextStyle(fontSize: 11)),
      ],
    );
  }

  Widget exposureSlider() {
    final min = camera?.data['exposureMin'] as int?;
    final max = camera?.data['exposureMax'] as int?;
    final index = exposureIndex ?? 0;
    final step = camera?.data['exposureStep'] as num? ?? 0;
    final ev = index * step;
    final label = '曝光补偿 ${ev >= 0 ? '+' : ''}${ev.toStringAsFixed(2)} EV';
    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(
          min != null && max != null && max > min ? label : '不支持曝光补偿',
          style: const TextStyle(fontSize: 11),
        ),
        if (min != null && max != null && max > min)
          RotatedBox(
            quarterTurns: 3,
            child: SizedBox(
              width: 128,
              height: 44,
              child: Slider(
                value: index.clamp(min, max).toDouble(),
                min: min.toDouble(),
                max: max.toDouble(),
                divisions: max - min,
                label: label,
                semanticFormatterCallback: (v) =>
                    '${(v * step).toStringAsFixed(2)} EV',
                onChanged: busy || (sendingExposure && wantedExposure == null)
                    ? null
                    : (v) => unawaited(changeExposure(v.round())),
              ),
            ),
          ),
        Text(
          camera?.data['aeLockSupported'] != true
              ? '不支持 AE 锁定'
              : camera?.data['aeState'] == 3
              ? 'AE 已锁定'
              : 'AE 未锁定',
          style: const TextStyle(fontSize: 11),
        ),
      ],
    );
  }

  Widget editor() => LayoutBuilder(
    builder: (context, box) {
      final wide = box.maxWidth >= 600 && box.maxWidth > box.maxHeight;
      final blockers = startBlockers;
      final available = blockers.isEmpty;
      final needsTune = canTuneToStart(camera);
      final shortStatus = demo
          ? '离线演示 · 合成读数'
          : camera == null
          ? '正在连接相机…'
          : available
          ? '真实采集已就绪'
          : needsTune
          ? '开始时将锁定对焦和曝光'
          : !hardwareValidation && camera?.data['validated'] != true
          ? '真实采集未就绪 · 缺少验收'
          : '真实采集未就绪 · 查看原因';
      final hint = adjusting
          ? (canZoom ? '双指变焦 · 点按锁焦 · 侧边调快门' : '点按锁焦 · 侧边调快门')
          : '只框目标数字和小数点；有条纹或反光时微调拍摄角度';
      Widget panel(Widget child) => Material(
        color: const Color(0xeefafcfc),
        borderRadius: BorderRadius.circular(16),
        child: child,
      );
      final statusButton = TextButton.icon(
        onPressed: showCaptureStatus,
        icon: Icon(
          demo ? Icons.science_outlined : Icons.info_outline,
          size: 18,
        ),
        label: Text(shortStatus, maxLines: 1, overflow: TextOverflow.ellipsis),
        style: TextButton.styleFrom(
          foregroundColor: demo ? LabStyle.amber : LabStyle.ink,
        ),
      );
      final toolbar = Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (Platform.isAndroid && !demo)
            IconButton(
              tooltip: traceField ? '关闭测试证据记录' : '开启测试证据记录',
              isSelected: traceField,
              icon: const Icon(Icons.photo_camera_outlined),
              selectedIcon: const Icon(Icons.photo_camera),
              onPressed: busy
                  ? null
                  : () {
                      setState(() => traceField = !traceField);
                      notice(
                        context,
                        traceField ? '本批将逐帧记录 ROI 测试证据' : '已关闭测试证据记录',
                      );
                    },
            ),
          if (!demo)
            IconButton(
              tooltip: '重连相机',
              color: LabStyle.ink,
              icon: const Icon(Icons.refresh),
              onPressed: busy || sendingZoom
                  ? null
                  : () => run(() => useCamera()),
            ),
          IconButton(
            tooltip: '加载模板',
            color: LabStyle.ink,
            icon: const Icon(Icons.folder_open_rounded),
            onPressed: busy ? null : () => run(loadTemplate),
          ),
          IconButton(
            tooltip: '保存模板',
            color: LabStyle.ink,
            icon: const Icon(Icons.save_outlined),
            onPressed: busy || !validRois(rois)
                ? null
                : () => run(saveTemplate),
          ),
          TextButton.icon(
            onPressed: busy ? null : showRois,
            icon: const Icon(Icons.crop_free, size: 19),
            style: TextButton.styleFrom(foregroundColor: LabStyle.ink),
            label: Text('ROI ${rois.length}'),
          ),
        ],
      );
      final startButton = FilledButton.icon(
        onPressed: busy
            ? null
            : available || needsTune
            ? () => run(start)
            : showCaptureStatus,
        style: FilledButton.styleFrom(
          disabledForegroundColor: LabStyle.secondary,
          disabledBackgroundColor: LabStyle.canvas,
        ),
        icon: Icon(
          available || needsTune
              ? Icons.play_arrow_rounded
              : Icons.info_outline,
          size: 19,
        ),
        label: Text(available || needsTune ? '开始采集' : '查看启动条件'),
      );
      return ColoredBox(
        color: LabStyle.canvas,
        child: Stack(
          fit: StackFit.expand,
          children: [
            RoiCanvas(
              rois: rois,
              selected: selected,
              texture: camera?.texture,
              aspect: demo || camera?.texture == null
                  ? box.maxWidth / box.maxHeight
                  : camera!.canonicalAspect,
              cover: true,
              guideTurns: demo ? 0 : -(camera?.turns ?? 0),
              innerRois: activeInner,
              bufferTurns: camera?.bufferTurns ?? 0,
              crop: camera?.crop,
              demo: demo,
              onSelect: (i) => setState(() => selected = i),
              onFocus: adjusting
                  ? (point) => unawaited(focusPreview(point))
                  : null,
              onZoomStart: () => pinchBase = cameraZoom,
              onZoom: adjusting && !busy && canZoom
                  ? (scale) => unawaited(zoomPreview(scale))
                  : null,
              focusPoint: adjusting
                  ? heldFocusPoint ?? (focusSuccess == true ? null : focusPoint)
                  : null,
              focusSuccess: heldFocusPoint != null ? true : focusSuccess,
              onChange: busy || adjusting || (!demo && camera?.texture == null)
                  ? null
                  : (i, r) {
                      if (i < 0 && rois.length >= maxRois) {
                        notice(context, '每批最多 8 个 ROI');
                        return;
                      }
                      setState(() {
                        rois = [...rois];
                        if (i < 0) {
                          rois.add(
                            Platform.isAndroid
                                ? r.withReadMode(RoiReadMode.autoInteger)
                                : r,
                          );
                          selected = rois.length - 1;
                        } else {
                          rois[i] = r.withReadMode(rois[i].readMode);
                        }
                      });
                      queueRowPreview();
                    },
            ),
            if (adjusting)
              Align(
                alignment: Alignment.centerRight,
                child: SafeArea(
                  child: SizedBox(
                    width: Platform.isAndroid
                        ? (box.maxWidth * .48).clamp(148.0, 232.0)
                        : null,
                    child: panel(
                      ConstrainedBox(
                        constraints: BoxConstraints(
                          maxHeight: box.maxHeight * .66,
                        ),
                        child: SingleChildScrollView(
                          padding: const EdgeInsets.all(6),
                          child: Column(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              lensSelector(),
                              if (cameraZoom case final ratio?)
                                Text(
                                  '倍率 ${ratio.toStringAsFixed(2)}×',
                                  style: const TextStyle(fontSize: 11),
                                ),
                              if (Platform.isAndroid) ...[
                                Text(
                                  camera?.focusHeld == true
                                      ? '对焦已锁定'
                                      : '点按画面锁定对焦',
                                  style: const TextStyle(fontSize: 11),
                                ),
                                shutterSlider(),
                              ],
                              if (camera?.manualShutterNs == null) ...[
                                const SizedBox(height: 6),
                                antiBandingSelector(),
                                exposureSlider(),
                              ] else
                                const Text(
                                  '自动曝光补偿 / 防条带已停用',
                                  style: TextStyle(fontSize: 11),
                                ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
              ),
            SafeArea(
              child: Padding(
                padding: const EdgeInsets.all(8),
                child: Column(
                  children: [
                    Row(
                      children: [
                        panel(BackButton(onPressed: exit)),
                        const SizedBox(width: 6),
                        Flexible(child: panel(statusButton)),
                        if (wide) ...[const Spacer(), panel(toolbar)],
                      ],
                    ),
                    if (!wide)
                      Align(
                        alignment: Alignment.centerRight,
                        child: SingleChildScrollView(
                          scrollDirection: Axis.horizontal,
                          reverse: true,
                          child: panel(toolbar),
                        ),
                      ),
                    if (busy) const LinearProgressIndicator(),
                    if (!adjusting && rowPreviewMessage != null)
                      IgnorePointer(
                        child: panel(
                          Padding(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 8,
                              vertical: 3,
                            ),
                            child: Text(
                              rowPreviewMessage!,
                              style: const TextStyle(fontSize: 12),
                            ),
                          ),
                        ),
                      ),
                    const Spacer(),
                    Align(
                      alignment: Alignment.bottomCenter,
                      child: panel(
                        Padding(
                          padding: const EdgeInsets.symmetric(horizontal: 6),
                          child: Wrap(
                            alignment: WrapAlignment.center,
                            crossAxisAlignment: WrapCrossAlignment.center,
                            spacing: 4,
                            children: [
                              if (wide)
                                Padding(
                                  padding: const EdgeInsets.symmetric(
                                    horizontal: 8,
                                  ),
                                  child: Text(
                                    hint,
                                    style: const TextStyle(
                                      color: LabStyle.secondary,
                                      fontSize: 12,
                                    ),
                                  ),
                                ),
                              if (camera?.data['adjustSupported'] == true ||
                                  adjusting)
                                TextButton.icon(
                                  onPressed:
                                      busy || sendingExposure || sendingZoom
                                      ? null
                                      : () => setState(() {
                                          adjusting = !adjusting;
                                          focusPoint = null;
                                          focusSuccess = null;
                                        }),
                                  icon: const Icon(Icons.tune),
                                  label: Text(adjusting ? '完成调整' : '调整'),
                                ),
                              if (Platform.isAndroid &&
                                  !adjusting &&
                                  camera?.texture != null &&
                                  rois.any((r) => r.usesInner))
                                TextButton.icon(
                                  onPressed: busy
                                      ? null
                                      : () => queueRowPreview(refresh: true),
                                  icon: const Icon(Icons.crop_rotate, size: 19),
                                  label: const Text('确认裁切'),
                                ),
                              if (!adjusting) startButton,
                            ],
                          ),
                        ),
                      ),
                    ),
                    if (!wide)
                      Padding(
                        padding: const EdgeInsets.only(top: 6),
                        child: IgnorePointer(
                          child: panel(
                            Padding(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 10,
                                vertical: 5,
                              ),
                              child: Text(
                                hint,
                                style: const TextStyle(
                                  color: LabStyle.secondary,
                                  fontSize: 12,
                                ),
                              ),
                            ),
                          ),
                        ),
                      ),
                  ],
                ),
              ),
            ),
          ],
        ),
      );
    },
  );

  Future<void> inspectGap(DataRowMap record) async {
    final device = record['device'];
    final slot = (record['scheduled'] ?? record['timestamp']) as int;
    final reviews = {
      for (final r in trend)
        if (r['device'] == device &&
            r['status'] == 'review' &&
            r['value'] == null)
          (r['scheduled'] ?? r['timestamp']) as int: r,
    };
    var first = slot, last = slot;
    while (reviews.containsKey(first - config.period)) {
      first -= config.period;
    }
    while (reviews.containsKey(last + config.period)) {
      last += config.period;
    }
    final key = fieldEvidenceKey;
    final root = key == null
        ? null
        : await NativeSource.channel.invokeMethod<String>('evidenceDir', key);
    var selectedSlot = slot;
    Future<Map?> load(int at) async {
      for (final log in await store.slotEvidence(id, at)) {
        final item = jsonDecode(log['content'] as String) as Map;
        if (item['device'] == device) return item;
      }
      return null;
    }

    var evidence = load(slot);
    if (!mounted) return;
    final chosen = await showDialog<DataRowMap>(
      context: context,
      builder: (context) => StatefulBuilder(
        builder: (context, setDialogState) {
          final row = reviews[selectedSlot] ?? record;
          return AlertDialog(
            title: Text('$device · 待核验缺口'),
            content: SizedBox(
              width: 560,
              child: SingleChildScrollView(
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      '当前窗口：${dateLabel(first)} ～ ${dateLabel(last)}（${(last - first + config.period) / 1000} 秒）',
                    ),
                    Row(
                      children: [
                        IconButton(
                          tooltip: '上一采样点',
                          onPressed: selectedSlot == first
                              ? null
                              : () => setDialogState(() {
                                  selectedSlot -= config.period;
                                  evidence = load(selectedSlot);
                                }),
                          icon: const Icon(Icons.chevron_left),
                        ),
                        Expanded(child: Text(dateLabel(selectedSlot))),
                        IconButton(
                          tooltip: '下一采样点',
                          onPressed: selectedSlot == last
                              ? null
                              : () => setDialogState(() {
                                  selectedSlot += config.period;
                                  evidence = load(selectedSlot);
                                }),
                          icon: const Icon(Icons.chevron_right),
                        ),
                      ],
                    ),
                    Text('原始文本：${row['raw_text'] ?? '无'}（未作为正式读数）'),
                    FutureBuilder<Map?>(
                      future: evidence,
                      builder: (context, snapshot) {
                        if (snapshot.connectionState != ConnectionState.done) {
                          return const LinearProgressIndicator();
                        }
                        final data = snapshot.data;
                        if (data == null) {
                          return const Text('无逐帧证据索引（本批未开启证据或为旧版数据）');
                        }
                        final diagnostics = data['diagnostics'] as Map?;
                        return Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            if (data['error'] != null) Text('${data['error']}'),
                            for (final c
                                in diagnostics?['candidates'] as List? ??
                                    const []) ...[
                              Text(
                                '候选 ${c['index']} · ${c['text']} · 置信度 ${c['confidence']} · ${c['stage'] ?? ''}',
                              ),
                              if (c['imageMissingReason'] != null)
                                Text('${c['imageMissingReason']}'),
                              for (final (field, label) in [
                                ('outerImage', '原始外框'),
                                ('rectifiedImage', '矫正后数字行'),
                                ('modelImage', '实际推理输入'),
                              ])
                                if (root != null &&
                                    c[field] is String &&
                                    RegExp(
                                      r'^frames/\d+/roi-\d+/frame-\d+-(outer|rectified|model)\.png$',
                                    ).hasMatch(c[field] as String)) ...[
                                  Text(label),
                                  Image.file(
                                    File('$root/${c[field]}'),
                                    height: 96,
                                    fit: BoxFit.contain,
                                    errorBuilder: (context, error, stack) =>
                                        const Text('证据图片缺失或尚未落盘'),
                                  ),
                                ],
                            ],
                          ],
                        );
                      },
                    ),
                  ],
                ),
              ),
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(context),
                child: const Text('关闭'),
              ),
              TextButton(
                onPressed: () => Navigator.pop(context, row),
                child: const Text('人工核验回填'),
              ),
            ],
          );
        },
      ),
    );
    if (chosen != null && mounted) await editRecord(chosen);
  }

  Widget trendPlot({bool fullscreen = false}) => RepaintBoundary(
    child: TrendChart(
      data: trend,
      devices: rois.map((r) => r.device).toList(),
      from: from,
      to: to,
      expand: fullscreen,
      plotHeight: MediaQuery.orientationOf(context) == Orientation.landscape
          ? 180
          : 220,
      period: config.period,
      onRow: (row) =>
          run(() => row['value'] == null ? inspectGap(row) : editRecord(row)),
    ),
  );

  Widget fullscreenTrend() => SafeArea(
    // Use the real window's insets (including taskbars and cutouts).
    minimum: const EdgeInsets.symmetric(horizontal: 8),
    child: Column(
      children: [
        SizedBox(
          height: 48,
          child: Row(
            children: [
              const SizedBox(width: LabStyle.gap),
              Expanded(
                child: Text(
                  'PM2.5 浓度趋势 · µg/m³',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: Theme.of(context).textTheme.titleLarge,
                ),
              ),
              IconButton(
                tooltip: '退出全屏',
                icon: const Icon(Icons.close_rounded),
                onPressed: () => showTrendFullscreen(false),
              ),
            ],
          ),
        ),
        Expanded(
          child: Padding(
            padding: const EdgeInsets.all(LabStyle.gap),
            child: LayoutBuilder(
              builder: (context, box) {
                final chart = Card(
                  margin: EdgeInsets.zero,
                  child: Padding(
                    padding: const EdgeInsets.all(LabStyle.gap),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        if (demo)
                          const Align(
                            alignment: Alignment.centerLeft,
                            child: LabBadge(
                              '离线演示 · 合成读数',
                              color: LabStyle.amber,
                              background: LabStyle.amberWash,
                              icon: Icons.science_outlined,
                            ),
                          ),
                        Expanded(child: trendPlot(fullscreen: true)),
                      ],
                    ),
                  ),
                );
                if (status != 1 || demo) return chart;
                final landscape =
                    MediaQuery.orientationOf(context) == Orientation.landscape;
                return Flex(
                  direction: landscape ? Axis.horizontal : Axis.vertical,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Expanded(child: chart),
                    const SizedBox(width: LabStyle.gap, height: LabStyle.gap),
                    Expanded(child: liveCameraCard(fullscreen: true)),
                  ],
                );
              },
            ),
          ),
        ),
      ],
    ),
  );

  Widget batchMenu() => MenuAnchor(
    menuChildren: [
      if (Platform.isAndroid && fieldEvidenceKey != null)
        MenuItemButton(
          onPressed: busy || status != 2 ? null : () => run(exportEvidence),
          leadingIcon: const Icon(Icons.folder_zip_outlined),
          child: const Text('导出逐帧诊断包（结束后）'),
        ),
      MenuItemButton(
        onPressed: busy ? null : () => run(() => export()),
        leadingIcon: const Icon(Icons.ios_share_rounded),
        child: const Text('导出 CSV'),
      ),
      MenuItemButton(
        onPressed: busy ? null : () => run(() => export(failures: true)),
        leadingIcon: const Icon(Icons.file_download_outlined),
        child: const Text('导出失败日志'),
      ),
      MenuItemButton(
        onPressed: () => showLogs(context, store, id),
        leadingIcon: const Icon(Icons.receipt_long),
        child: const Text('日志'),
      ),
    ],
    builder: (_, controller, child) => IconButton(
      onPressed: () =>
          controller.isOpen ? controller.close() : controller.open(),
      icon: const Icon(Icons.more_horiz_rounded),
      tooltip: '更多',
    ),
  );

  Widget trendCard() => Card(
    child: Padding(
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  '浓度趋势',
                  style: Theme.of(context).textTheme.titleLarge,
                ),
              ),
              IconButton(
                tooltip: '全屏查看趋势',
                onPressed: () => showTrendFullscreen(true),
                icon: const Icon(Icons.fullscreen_rounded),
              ),
            ],
          ),
          const SizedBox(height: 3),
          Text(
            'PM2.5 浓度 · µg/m³',
            style: Theme.of(context).textTheme.bodySmall,
          ),
          const SizedBox(height: 12),
          if (status == 2)
            Wrap(
              spacing: 8,
              children: [
                IconButton(
                  tooltip: '较早',
                  onPressed: busy || zoom == 1
                      ? null
                      : () => run(() async {
                          back++;
                          await reload();
                        }),
                  icon: const Icon(Icons.arrow_back),
                ),
                IconButton(
                  tooltip: '较晚',
                  onPressed: busy || back == 0
                      ? null
                      : () => run(() async {
                          back--;
                          await reload();
                        }),
                  icon: const Icon(Icons.arrow_forward),
                ),
                IconButton(
                  tooltip: '放大',
                  onPressed: busy || zoom >= 32
                      ? null
                      : () => run(() async {
                          zoom *= 2;
                          back *= 2;
                          await reload();
                        }),
                  icon: const Icon(Icons.zoom_in),
                ),
                IconButton(
                  tooltip: '缩小',
                  onPressed: busy || zoom <= 1
                      ? null
                      : () => run(() async {
                          zoom ~/= 2;
                          back ~/= 2;
                          await reload();
                        }),
                  icon: const Icon(Icons.zoom_out),
                ),
              ],
            ),
          trendPlot(),
        ],
      ),
    ),
  );

  Widget monitor() {
    final active = loop?.active ?? false;
    final viewSelector = Align(
      alignment: Alignment.centerLeft,
      child: SegmentedButton<bool>(
        segments: const [
          ButtonSegment(
            value: false,
            label: Text('趋势图'),
            icon: Icon(Icons.show_chart_rounded),
          ),
          ButtonSegment(
            value: true,
            label: Text('记录表'),
            icon: Icon(Icons.table_rows_outlined),
          ),
        ],
        selected: {table},
        showSelectedIcon: false,
        onSelectionChanged: (value) => setState(() => table = value.single),
        style: ButtonStyle(
          side: const WidgetStatePropertyAll(BorderSide(color: LabStyle.line)),
          backgroundColor: WidgetStateProperty.resolveWith(
            (states) => states.contains(WidgetState.selected)
                ? LabStyle.primaryWash
                : LabStyle.surface,
          ),
          foregroundColor: WidgetStateProperty.resolveWith(
            (states) => states.contains(WidgetState.selected)
                ? LabStyle.primary
                : LabStyle.secondary,
          ),
        ),
      ),
    );
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const Text('PM2.5 / SESSION', style: LabStyle.eyebrow),
        const SizedBox(height: 6),
        Text(
          status == 1 ? '实时监控' : '历史回放',
          style: Theme.of(context).textTheme.headlineLarge,
        ),
        const SizedBox(height: 10),
        Wrap(
          spacing: 8,
          runSpacing: 6,
          children: [
            LabBadge(
              status == 1 ? (active ? '采集中' : '已暂停') : '已停止',
              color: active ? LabStyle.green : LabStyle.secondary,
              background: active ? LabStyle.greenWash : LabStyle.primaryWash,
            ),
            LabBadge(
              '${config.period} ms / 次',
              color: LabStyle.accentBlue,
              background: LabStyle.accentBlueWash,
            ),
            if (jsonDecode(batch['config'] as String)['hardwareValidation'] ==
                    true &&
                !demo)
              const LabBadge(
                '真机验证构建 · 非正式交付',
                color: LabStyle.amber,
                background: LabStyle.amberWash,
              ),
            if (demo)
              const LabBadge(
                '离线演示 · 合成读数',
                color: LabStyle.amber,
                background: LabStyle.amberWash,
                icon: Icons.science_outlined,
              ),
          ],
        ),
        const SizedBox(height: 8),
        Text(
          '${dateLabel(batch['started'] as int?)} ～ ${dateLabel(batch['stopped'] as int?)}',
          style: Theme.of(context).textTheme.bodySmall,
        ),
        const SizedBox(height: 16),
        if (status == 2) ...[viewSelector, const SizedBox(height: 12)],
        if (status == 1 &&
            !demo &&
            loop != null &&
            MediaQuery.orientationOf(context) == Orientation.landscape)
          Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Expanded(child: trendCard()),
              const SizedBox(width: LabStyle.gap),
              Expanded(child: liveCameraCard()),
            ],
          )
        else ...[
          if (status == 1 || !table) trendCard(),
          if (status == 1 && !demo && loop != null) liveCameraCard(),
        ],
        const SizedBox(height: 18),
        LayoutBuilder(
          builder: (context, box) {
            final count = box.maxWidth >= 520 ? 4 : 2;
            final width = (box.maxWidth - (count - 1) * 8) / count;
            return Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                for (final (label, value, color) in [
                  ('采集记录', '${stats['total'] ?? 0}', LabStyle.primary),
                  ('识别失败', '${stats['failed'] ?? 0}', LabStyle.amber),
                  ('丢帧', '${stats['dropped'] ?? 0}', LabStyle.secondary),
                  (
                    'P95 耗时',
                    '${percentile95(loop?.durations ?? []) ?? '—'} ms',
                    LabStyle.accentBlue,
                  ),
                ])
                  SizedBox(
                    width: width,
                    child: DecoratedBox(
                      decoration: BoxDecoration(
                        color: LabStyle.surface,
                        borderRadius: BorderRadius.circular(16),
                      ),
                      child: Padding(
                        padding: const EdgeInsets.all(12),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              label,
                              style: Theme.of(context).textTheme.bodySmall,
                            ),
                            Text(
                              value,
                              style: LabStyle.number.copyWith(
                                fontSize: 23,
                                fontWeight: FontWeight.w700,
                                color: color,
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
              ],
            );
          },
        ),
        if (loop?.warning != null)
          Text(
            loop!.warning!,
            style: TextStyle(color: Theme.of(context).colorScheme.error),
          ),
        const SizedBox(height: 8),
        Wrap(
          spacing: 8,
          runSpacing: 6,
          alignment: WrapAlignment.center,
          crossAxisAlignment: WrapCrossAlignment.center,
          children: [
            if (status == 1) ...[
              OutlinedButton.icon(
                onPressed: busy
                    ? null
                    : () => run(() async {
                        if (active) {
                          await loop?.pause();
                          await store.log('action', '暂停采集', id);
                        } else {
                          final current = await source!.state();
                          if (!current.allows(rois, config.period)) {
                            throw StateError(
                              current.blockers(rois, config.period).join(' '),
                            );
                          }
                          loop?.resume();
                          await store.log('action', '恢复采集', id);
                        }
                      }),
                icon: Icon(active ? Icons.pause : Icons.play_arrow),
                label: Text(active ? '暂停' : '继续'),
              ),
              FilledButton(
                onPressed: busy ? null : () => run(() => stop()),
                child: const Text('停止批次'),
              ),
            ],
          ],
        ),
        if (status == 1)
          Wrap(spacing: 8, children: [for (final roi in rois) deviceCard(roi)]),
        const SizedBox(height: 8),
        if (status == 1)
          Align(
            alignment: Alignment.centerLeft,
            child: TextButton.icon(
              onPressed: () => setState(() => table = !table),
              icon: Icon(table ? Icons.expand_less : Icons.expand_more),
              label: Text(table ? '收起记录表' : '展开记录表'),
            ),
          ),
        const SizedBox(height: 8),
        if (table) ...[
          Wrap(
            spacing: 10,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              const Text('筛选'),
              DropdownButton<String>(
                value: filter,
                items: [
                  for (final v in ['all', ...statuses, 'manual'])
                    DropdownMenuItem(
                      value: v,
                      child: Text(
                        v == 'all'
                            ? '所有记录'
                            : v == 'manual'
                            ? '人工修改'
                            : statusLabel(v),
                      ),
                    ),
                ],
                onChanged: busy
                    ? null
                    : (v) => run(() async {
                        filter = v ?? 'all';
                        page = 0;
                        await reload();
                      }),
              ),
              IconButton(
                tooltip: '上一页',
                onPressed: busy || page == 0
                    ? null
                    : () => run(() async {
                        page--;
                        await reload();
                      }),
                icon: const Icon(Icons.chevron_left),
              ),
              Text('第 ${page + 1} 页'),
              IconButton(
                tooltip: '下一页',
                onPressed: busy || records.length < 50
                    ? null
                    : () => run(() async {
                        page++;
                        await reload();
                      }),
                icon: const Icon(Icons.chevron_right),
              ),
            ],
          ),
          for (final row in records)
            Card(
              child: ListTile(
                onTap: busy ? null : () => run(() => editRecord(row)),
                title: Text(
                  '${row['device']} · ${row['value'] ?? '—'} · ${statusLabel(row['status'])}${row['manual'] == 1 ? ' · 人工' : ''}',
                ),
                subtitle: Text(
                  '${dateLabel(row['timestamp'] as int)}  置信度 ${row['confidence']}\n${row['remark']}',
                ),
                trailing: const Icon(Icons.edit_outlined),
              ),
            ),
          if (records.isEmpty)
            const Padding(padding: EdgeInsets.all(16), child: Text('没有匹配记录')),
        ],
      ],
    );
  }

  Widget deviceCard(Roi roi) {
    final row = latest.where((r) => r['device'] == roi.device).firstOrNull;
    final value = row?['value'] as num?;
    final alarm =
        value != null &&
        ((config.alarmMax != null && value > config.alarmMax!) ||
            (config.alarmMin != null && value < config.alarmMin!));
    final status = row?['status'];
    return SizedBox(
      width: 152,
      child: Card(
        color: alarm
            ? LabStyle.redWash
            : status == 'review'
            ? LabStyle.amberWash
            : null,
        child: InkWell(
          onTap: row == null || busy ? null : () => run(() => editRecord(row)),
          child: Padding(
            padding: const EdgeInsets.all(12),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(roi.device),
                Text(
                  value?.toString() ?? '—',
                  style: Theme.of(context).textTheme.headlineSmall,
                ),
                Text(
                  '${alarm ? '告警 · ' : ''}${statusLabel(status)}${row?['manual'] == 1 ? ' · 人工' : ''}',
                ),
                Text(
                  '置信度 ${(row?['confidence'] as num?)?.toStringAsFixed(2) ?? '—'}',
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) => PopScope(
    canPop: leaving,
    onPopInvokedWithResult: (done, _) {
      if (done) return;
      if (trendFullscreen) {
        showTrendFullscreen(false);
      } else {
        unawaited(exit());
      }
    },
    child: Scaffold(
      appBar: trendFullscreen || status == 0
          ? null
          : AppBar(
              leading: BackButton(onPressed: exit),
              title: Text(
                '${batchTitle(batch)} · ${status == 0
                    ? 'ROI 编辑'
                    : status == 1
                    ? '实时监控'
                    : '回放'}',
              ),
              actions: [batchMenu()],
            ),
      body: trendFullscreen
          ? fullscreenTrend()
          : status == 0
          ? editor()
          : Align(
              alignment: Alignment.topCenter,
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 1150),
                child: ListView(
                  padding: const EdgeInsets.fromLTRB(20, 12, 20, 20),
                  children: [
                    if (busy) const LinearProgressIndicator(),
                    monitor(),
                  ],
                ),
              ),
            ),
    ),
  );
}

class _QualityTruthDialog extends StatefulWidget {
  final Uint8List image;
  const _QualityTruthDialog({required this.image});
  @override
  State<_QualityTruthDialog> createState() => _QualityTruthDialogState();
}

class _QualityTruthDialogState extends State<_QualityTruthDialog> {
  String truth = '', conditions = '';
  @override
  Widget build(BuildContext context) => AlertDialog(
    title: const Text('实拍 ROI · 核对仪表真值'),
    content: SingleChildScrollView(
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          Image.memory(widget.image, height: 110, fit: BoxFit.contain),
          const Text('请读实物仪表，不要猜测残缺数字；真值须对应这张图的采集时刻，保留前导零。'),
          TextField(
            keyboardType: const TextInputType.numberWithOptions(decimal: true),
            decoration: const InputDecoration(labelText: '仪表真值（如 003）'),
            onChanged: (value) => setState(() => truth = value.trim()),
          ),
          TextField(
            decoration: const InputDecoration(labelText: '工况备注（仪表型号、条纹、光照等）'),
            onChanged: (value) => conditions = value.trim(),
          ),
        ],
      ),
    ),
    actions: [
      TextButton(
        onPressed: () => Navigator.pop(context),
        child: const Text('取消'),
      ),
      FilledButton(
        onPressed: RegExp(r'^(?:[0-9]+(?:\.[0-9]+)?|\.[0-9]+)$').hasMatch(truth)
            ? () => Navigator.pop(context, [truth, conditions])
            : null,
        child: const Text('保存样本'),
      ),
    ],
  );
}

class TemplatePage extends StatefulWidget {
  final Store store;
  const TemplatePage(this.store, {super.key});
  @override
  State<TemplatePage> createState() => _TemplatePageState();
}

class _TemplatePageState extends State<TemplatePage> {
  late Future<List<DataRowMap>> data = widget.store.templates();
  void refresh() {
    final next = widget.store.templates();
    setState(() {
      data = next;
    });
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(title: const Text('ROI 模板')),
    body: FutureBuilder(
      future: data,
      builder: (context, s) {
        if (s.hasError) return Center(child: Text('${s.error}'));
        if (!s.hasData) return const Center(child: CircularProgressIndicator());
        return ListView(
          padding: const EdgeInsets.fromLTRB(20, 12, 20, 20),
          children: [
            Text('模板库', style: Theme.of(context).textTheme.headlineLarge),
            const SizedBox(height: 8),
            Text(
              '在批次取景页保存或加载 ROI 模板。',
              style: Theme.of(context).textTheme.bodySmall,
            ),
            const SizedBox(height: 20),
            if (s.data!.isEmpty)
              const Card(
                child: Padding(
                  padding: EdgeInsets.all(20),
                  child: Text('暂无 ROI 模板'),
                ),
              ),
            for (final row in s.data!)
              Card(
                child: ListTile(
                  title: Text('${row['name']}'),
                  subtitle: Text(
                    '${Store.decodeRois(row['rois']).length} 个 ROI · ${dateLabel(row['saved'] as int)}',
                  ),
                  trailing: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      IconButton(
                        tooltip: '重命名',
                        icon: const Icon(Icons.edit_outlined),
                        onPressed: () async {
                          final result = await form(
                            context,
                            '重命名模板',
                            ['名称'],
                            ['${row['name']}'],
                          );
                          if (!mounted ||
                              result == null ||
                              result.single.isEmpty) {
                            return;
                          }
                          try {
                            await widget.store.renameTemplate(
                              row['id'] as int,
                              result.single,
                            );
                            if (mounted) refresh();
                          } catch (e) {
                            if (context.mounted) notice(context, '无法重命名：$e');
                          }
                        },
                      ),
                      IconButton(
                        tooltip: '删除模板',
                        icon: const Icon(Icons.delete_outline),
                        onPressed: () async {
                          if (await confirm(context, '删除模板？', '不影响已开始的批次。') &&
                              mounted) {
                            await widget.store.deleteTemplate(row['id'] as int);
                            if (mounted) refresh();
                          }
                        },
                      ),
                    ],
                  ),
                ),
              ),
          ],
        );
      },
    ),
  );
}

Future<void> editSettings(BuildContext context, Store store) async {
  final config = await store.loadConfig();
  if (!context.mounted) return;
  final v = await form(
    context,
    '系统设置 · 上传关闭',
    [
      '周期（1000/2000/5000 ms，真实相机仅允许已验证配置）',
      '高置信阈值（0.75–0.95）',
      '低置信阈值（0.40–0.70）',
      '告警下限（可空）',
      '告警上限（可空）',
      '曲线窗口（60–1800 秒）',
      '失败快照（0 关闭 / 1 保存）',
      '相机调优超时（1000–5000 ms）',
    ],
    [
      '${config.period}',
      '${config.high}',
      '${config.low}',
      config.alarmMin?.toString() ?? '',
      config.alarmMax?.toString() ?? '',
      '${config.window}',
      config.saveSnapshot ? '1' : '0',
      '${config.tuneTimeoutMs}',
    ],
    numeric: {0, 1, 2, 3, 4, 5, 6, 7},
    validate: (v) => const {'0', '1'}.contains(v[6]) ? null : '失败快照仅可填写 0 或 1',
  );
  if (v == null) return;
  try {
    await store.saveConfig(
      CaptureConfig(
        period: int.parse(v[0]),
        high: double.parse(v[1]),
        low: double.parse(v[2]),
        alarmMin: v[3].isEmpty ? null : double.parse(v[3]),
        alarmMax: v[4].isEmpty ? null : double.parse(v[4]),
        window: int.parse(v[5]),
        saveSnapshot: v[6] == '1',
        tuneTimeoutMs: int.parse(v[7]),
      ),
    );
    if (context.mounted) notice(context, '配置已保存，仅对之后启动的批次生效');
  } catch (e) {
    if (context.mounted) notice(context, '无效的设置：$e');
  }
}

Future<void> showLogs(BuildContext context, Store store, String? id) async {
  await Navigator.push(
    context,
    MaterialPageRoute<void>(
      builder: (context) => Scaffold(
        appBar: AppBar(
          title: const Text('最近 300 条本地日志'),
          actions: [
            if (id == null)
              IconButton(
                tooltip: '清空日志',
                icon: const Icon(Icons.delete_sweep_outlined),
                onPressed: () async {
                  if (await confirm(
                        context,
                        '清空全部日志？',
                        '此操作不可撤销，批次及读数不会被删除。',
                      ) &&
                      context.mounted) {
                    await store.clearLogs();
                    if (context.mounted) Navigator.pop(context);
                  }
                },
              ),
          ],
        ),
        body: FutureBuilder(
          future: store.logs(id),
          builder: (context, s) {
            if (s.hasError) return Center(child: Text('${s.error}'));
            if (!s.hasData) {
              return const Center(child: CircularProgressIndicator());
            }
            final rows = s.data!;
            if (rows.isEmpty) return const Center(child: Text('暂无日志'));
            return ListView.builder(
              itemCount: rows.length,
              itemBuilder: (context, i) {
                final r = rows[i];
                return ListTile(
                  title: Text('${r['type']} · ${dateLabel(r['time'] as int)}'),
                  subtitle: SelectableText(logSummary(r)),
                );
              },
            );
          },
        ),
      ),
    ),
  );
}
