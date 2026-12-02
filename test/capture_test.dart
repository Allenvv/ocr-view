import 'dart:async';

import 'package:drift/native.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:pm25_capture/capture.dart';
import 'package:pm25_capture/domain.dart';
import 'package:pm25_capture/store.dart';

class SlowSource extends DemoSource {
  int calls = 0;
  int concurrent = 0;
  int maxConcurrent = 0;
  @override
  Future<FrameReadings> sample(List<Roi> rois, int budgetMs) async {
    calls++;
    concurrent++;
    if (concurrent > maxConcurrent) maxConcurrent = concurrent;
    await Future<void>.delayed(const Duration(milliseconds: 260));
    concurrent--;
    return super.sample(rois, budgetMs);
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test(
    'shutter uses the active camera session and null restores auto',
    () async {
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      final calls = <MethodCall>[];
      messenger.setMockMethodCallHandler(NativeSource.channel, (call) async {
        calls.add(call);
        if (call.method == 'open') return {'sessionId': 42};
        final requested = call.arguments['exposureNs'];
        return {
          'shutterStepsNs': [5000000, 10000000, 20000000],
          'manualShutterNs': requested,
          'appliedShutterNs': requested == null ? 8300000 : 9980000,
          'focusHeld': true,
        };
      });
      addTearDown(
        () => messenger.setMockMethodCallHandler(NativeSource.channel, null),
      );
      final source = NativeSource();
      await source.open();
      final manual = await source.shutter(10000000);
      expect(calls.last.method, 'shutter');
      expect(calls.last.arguments, {'sessionId': 42, 'exposureNs': 10000000});
      expect(manual.shutterStepsNs, [5000000, 10000000, 20000000]);
      expect(manual.manualShutterNs, 10000000);
      expect(manual.appliedShutterNs, 9980000);
      expect(manual.focusHeld, isTrue);
      final auto = await source.shutter(null);
      expect(calls.last.arguments, {'sessionId': 42, 'exposureNs': null});
      expect(auto.manualShutterNs, isNull);
      expect(auto.appliedShutterNs, 8300000);
      expect(const CameraState({}).shutterStepsNs, isEmpty);
    },
  );

  test(
    'segmented three-digit ROI round-trips without replacing legacy mode',
    () {
      const roi = Roi('DEV01', .1, .2, .4, .5, readMode: RoiReadMode.ledThree);
      expect(roi.toJson()['readMode'], 'ledThree');
      final restored = Roi.fromJson(roi.toJson());
      expect(restored.readMode, RoiReadMode.ledThree);
      expect(restored.usesInner, isTrue);
      expect(restored.screen3, isFalse);
      expect(
        Roi.fromJson(roi.withReadMode(RoiReadMode.fixedThree).toJson()).screen3,
        isTrue,
      );
    },
  );

  test(
    'discarded ROI preview response cannot restore an old green frame',
    () async {
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      final response = Completer<Map<String, Object?>>();
      final source = NativeSource();
      final calls = <MethodCall>[];
      messenger.setMockMethodCallHandler(NativeSource.channel, (call) {
        calls.add(call);
        return response.future;
      });
      addTearDown(
        () => messenger.setMockMethodCallHandler(NativeSource.channel, null),
      );
      const box = Roi('DEV01', .1, .2, .4, .5);
      var current = true;
      final pending = source.prepareRows(
        [box],
        preview: true,
        refresh: true,
        canApply: () => current,
      );
      source.clearInnerRows();
      current = false;
      response.complete({
        'innerRois': [box.toJson()],
        'innerTurns': 0,
        'innerGeometry': 'old',
      });
      await pending;
      expect(calls.single.arguments['preview'], true);
      expect(calls.single.arguments['refresh'], true);
      expect(source.innerRois, isEmpty);
      expect(source.innerGeometry, isNull);
    },
  );

  test('physical OCR direction does not rotate the portrait preview', () {
    for (var turns = 0; turns < 4; turns++) {
      final state = CameraState({
        'width': 1080,
        'height': 1920,
        'turns': 0,
        'ocrTurns': turns,
      });
      expect(state.ocrTurns, turns);
      expect(state.turns, 0);
      expect(state.aspect, 9 / 16);
      expect(state.canonicalAspect, 9 / 16);
    }
  });

  test(
    'unverified camera, periods, and capacity cannot start a batch',
    () async {
      final demo = await DemoSource().state();
      const rois = [Roi('DEV01', .1, .1, .4, .4)];
      expect(demo.allows(rois, 1000), isTrue);
      expect(demo.allows(rois, 4000), isFalse);
      expect(demo.allows(List.filled(6, rois.single), 1000), isTrue);
      final native = CameraState({
        ...demo.data,
        'mode': 'native',
        'modelAvailable': true,
        'roiLimit': 5,
      });
      expect(native.allows(rois, 1000), isTrue);
      expect(
        native.allows(List.filled(6, rois.single), 1000),
        hardwareValidation,
      );
      final unvalidated = CameraState({...demo.data, 'validated': false});
      expect(unvalidated.allows(rois, 1000), isFalse);
    },
  );

  test('bundled model initialization blocks capture until ready', () {
    const rois = [Roi('DEV01', .1, .1, .4, .4)];
    const loading = CameraState({
      'modelLoading': true,
      'modelAvailable': false,
      'validated': true,
      'ready': true,
      'framesReady': true,
      'storageReady': true,
      'periods': [1000],
    });
    expect(loading.blockers(rois, 1000), ['正在加载内置离线识别模型…']);
    final failed = CameraState({
      ...loading.data,
      'modelLoading': false,
      'modelProblem': 'UnsatisfiedLinkError',
    });
    expect(
      failed.blockers(rois, 1000).single,
      contains('UnsatisfiedLinkError'),
    );
    final ready = CameraState({...loading.data, 'modelAvailable': true});
    expect(ready.allows(rois, 1000), isTrue);
  });

  test('production profile is approved for an exact ROI count and period', () {
    final camera = const CameraState({
      'validated': true,
      'ready': true,
      'framesReady': true,
      'modelAvailable': true,
      'storageReady': true,
      'profiles': {'1000:3': 3, '2000:8': 8},
      'periods': [1000, 2000],
    });
    List<Roi> rois(int count) =>
        List.generate(count, (i) => Roi('DEV$i', .1, .1, .4, .4));
    expect(camera.allows(rois(3), 1000), isTrue);
    expect(camera.allows(rois(8), 2000), isTrue);
    expect(camera.allows(rois(8), 1000), hardwareValidation);
    expect(camera.allows(rois(1), 1000), hardwareValidation);
  });

  test(
    'offline demo writes every ROI beyond five to SQLite with demo provenance',
    () async {
      final store = Store(NativeDatabase.memory());
      addTearDown(store.close);
      final rois = List.generate(8, (i) => Roi('DEV$i', .1, .1, .4, .4));
      await store.newBatch('demo-round', 'test', 'tester', '');
      await store.begin('demo-round', rois, {'mode': 'demo'});
      final updated = Completer<void>();
      final loop = CaptureLoop(
        store,
        'demo-round',
        rois,
        const CaptureConfig(),
        DemoSource(),
        () async {
          if (!updated.isCompleted) updated.complete();
        },
        (error) async {
          if (!updated.isCompleted) updated.completeError(StateError(error));
        },
      );
      addTearDown(loop.pause);
      loop.resume();
      await updated.future.timeout(const Duration(seconds: 4));
      await loop.pause();
      final records = await store.exportPage('demo-round', 0);
      expect(
        records.map((r) => r['device']).toSet(),
        rois.map((r) => r.device).toSet(),
      );
      expect((await store.batchById('demo-round'))['config'], contains('demo'));
    },
  );

  test(
    'overdue results are dropped and missed slots are not replayed',
    () async {
      final store = Store(NativeDatabase.memory());
      addTearDown(store.close);
      const rois = [Roi('DEV01', .1, .1, .4, .4)];
      final source = SlowSource();
      final updated = Completer<void>();
      await store.newBatch('test', 'project', 'tester', '');
      await store.begin('test', rois, {'mode': 'demo'});
      final capture = CaptureLoop(
        store,
        'test',
        rois,
        const CaptureConfig(period: 100),
        source,
        () async {
          if (!updated.isCompleted) updated.complete();
        },
        (error) {
          if (!updated.isCompleted) updated.completeError(StateError(error));
        },
      );
      addTearDown(capture.pause);
      capture.resume();
      await updated.future.timeout(const Duration(seconds: 4));
      await capture.pause();
      expect(source.calls, 1);
      expect(source.maxConcurrent, 1);
      final stats = await store.stats('test');
      expect(stats['total'], 0);
      expect(stats['dropped'], greaterThanOrEqualTo(3));
    },
  );
}
