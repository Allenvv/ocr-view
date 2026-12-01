import 'package:drift/native.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:pm25_capture/domain.dart';
import 'package:pm25_capture/store.dart';

void main() {
  const settings = CaptureConfig();
  const roi = Roi('DEV01', .1, .1, .5, .5);
  test('minute batch numbers use the first unused suffix', () {
    final time = DateTime(2026, 11, 27, 9, 3);
    expect(nextBatchNumber(time, []), '20261127_0903');
    expect(
      nextBatchNumber(time, ['20261127_0903', '20261127_0903-2']),
      '20261127_0903-3',
    );
  });
  test('ROI limits, normalization and unique device IDs', () {
    expect(validRois([]), false);
    expect(validRois([roi]), true);
    expect(validRois([roi, roi.rename('dev01')]), false);
    expect(validRois([const Roi('a', 0, 0, .01, .5)]), false);
    expect(validRois(List.generate(8, (i) => roi.rename('$i'))), true);
    expect(validRois(List.generate(9, (i) => roi.rename('$i'))), false);
  });
  test('a batch only requires an identifier', () async {
    final store = Store(NativeDatabase.memory());
    addTearDown(store.close);
    await store.newBatch('  B-001  ');
    final row = await store.batchById('B-001');
    expect(row['project'], '');
    expect(row['tester'], '');
    await expectLater(store.newBatch('  '), throwsArgumentError);
    await expectLater(store.newBatch('B-001'), throwsA(anything));
  });
  test('templates round trip more than five ROIs', () async {
    final store = Store(NativeDatabase.memory());
    addTearDown(store.close);
    final many = List.generate(8, (i) => roi.rename('D$i'));
    await store.saveTemplate('many', many);
    final row = (await store.templates()).single;
    expect(
      Store.decodeRois(row['rois']).map((r) => r.toJson()),
      many.map((r) => r.toJson()),
    );
  });
  test(
    'old templates survive the v1 migration and require confirmation',
    () async {
      final executor = NativeDatabase.memory(
        setup: (db) {
          for (final sql in Store.schema) {
            db.execute(
              sql
                  .replaceFirst(', viewport_version INTEGER', '')
                  .replaceFirst(' raw_text TEXT,', ''),
            );
          }
          db.execute('PRAGMA user_version=1');
          db.execute(
            "INSERT INTO templates(name,rois,saved) VALUES('old','[]',1)",
          );
        },
      );
      final store = Store(executor);
      addTearDown(store.close);
      final old = (await store.templates()).single;
      expect(old['name'], 'old');
      expect(old['viewport_version'], isNull);
      await expectLater(
        store.saveTemplate(
          'overflow',
          List.generate(9, (i) => roi.rename('$i')),
        ),
        throwsArgumentError,
      );
      await store.saveTemplate('new', [roi]);
      expect(
        (await store.templates()).firstWhere(
          (r) => r['name'] == 'new',
        )['viewport_version'],
        1,
      );
    },
  );
  test('snapshots are persisted only on failure when explicitly enabled', () {
    const reading = Reading('A', '12', .5, null, 'abc');
    expect(
      reading.classify(const CaptureConfig()).containsKey('snapshotPgmBase64'),
      false,
    );
    expect(
      reading.classify(
        const CaptureConfig(saveSnapshot: true),
      )['snapshotPgmBase64'],
      'abc',
    );
  });
  test('threshold boundaries and invalid numeric text', () {
    expect(
      const Reading('a', '19.2', .85).classify(settings)['status'],
      'normal',
    );
    expect(
      const Reading('a', '19.2', .60).classify(settings)['status'],
      'review',
    );
    expect(const Reading('a', '19.2', .59).classify(settings)['value'], null);
    for (final value in ['a19', '1..2', '-3', '3e2', 'NaN', '1 2']) {
      expect(Reading('a', value, .99).classify(settings)['status'], 'failed');
    }
  });
  test(
    'field hold is review without a numeric value; strict raw keeps leading zero',
    () async {
      final db = Store(NativeDatabase.memory());
      addTearDown(db.close);
      final second = roi.rename('DEV02');
      await db.newBatch('field');
      await db.begin('field', [roi, second], {'mode': 'native'});
      final held = const Reading('DEV02', '0.13', .91, '笔画不完整', null, {
        'holdForReview': true,
      }).classify(settings);
      expect(held['status'], 'review');
      expect(held['value'], isNull);
      final accepted = const Reading('DEV01', '013', .94, null, null, {
        'candidates': [
          {'text': '013', 'adopted': true},
        ],
      }).classify(settings);
      await db.writeRound('field', 1001, 1000, 1000, [
        accepted,
        held,
      ], trace: true);
      await db.evidence('field', 2000, {
        'device': 'DEV01',
        'status': 'missing',
        'error': '超时',
      });
      expect(
        (await db.records('field', 'normal', 0)).single['raw_text'],
        '013',
      );
      final log = await db.evidencePage('field', 0);
      expect(log, hasLength(3));
      expect(log.first['content'], contains('"adopted":true'));
      expect(log.last['content'], contains('"status":"missing"'));
    },
  );

  test('screen format survives JSON and canonical rotation', () {
    final auto = roi.withReadMode(RoiReadMode.autoInteger);
    expect(Roi.fromJson(auto.toJson()).readMode, RoiReadMode.autoInteger);
    expect(Roi.fromJson(roi.toJson()).readMode, RoiReadMode.fixedThree);
    expect(rotateRoi(auto, 3).readMode, RoiReadMode.autoInteger);
    expect(auto.rename('changed').readMode, RoiReadMode.autoInteger);
    expect(auto.usesInner, isTrue);
    final generic = roi.withScreen3(false);
    expect(Roi.fromJson(generic.toJson()).screen3, isFalse);
    expect(rotateRoi(generic, 1).screen3, isFalse);
    expect(generic.rename('changed').screen3, isFalse);
  });

  test('CSV escapes text and neutralizes formulas', () {
    expect(
      csvLine(['a,b', 'a"b', '=2+2', null, 3]),
      '"a,b","a""b","\'=2+2","","3"\r\n',
    );
  });
  test(
    'SQLite persists record provenance, timing, recovery and cascade',
    () async {
      final store = Store(NativeDatabase.memory());
      addTearDown(store.close);
      await store.newBatch('demo', 'test', 'person', '');
      await store.begin('demo', [roi], {'mode': 'demo', 'period': 2000});
      await store.writeRound('demo', 1500, 1600, 2000, [
        const Reading('DEV01', '21.3', .8).classify(settings),
      ]);
      final row = (await store.records('demo', 'review', 0)).single;
      expect(row['scheduled'], 1600);
      expect(row['interval'], 2000);
      await store.correct(row['id'] as int, 'demo', 23, 'verified');
      final edit = (await store.records('demo', 'manual', 0)).single;
      expect(edit['original_value'], 21.3);
      expect(edit['value'], 23);
      expect(edit['status'], 'review');
      expect((await store.trend('demo', 1000, 2000)).single['value'], 23);
      await store.recover();
      expect((await store.batchById('demo'))['status'], 2);
      await store.deleteBatch('demo');
      expect(await store.exportPage('demo', 0), isEmpty);
    },
  );
  test(
    'retains every slot of a 48-second gap and audits manual backfill',
    () async {
      final store = Store(NativeDatabase.memory());
      addTearDown(store.close);
      await store.newBatch('field', 'test', 'person', '');
      await store.begin('field', [roi], {'mode': 'native', 'period': 1000});
      for (var i = 0; i < 48; i++) {
        final slot = (i + 1) * 1000;
        await store.writeRound('field', slot, slot, 1000, [
          {
            'device': roi.device,
            'text': '95',
            'confidence': .96,
            'value': null,
            'status': 'review',
            'diagnostics': {
              'candidates': [
                {
                  'index': 0,
                  'outerImage': 'frames/$slot/roi-1/frame-0-outer.png',
                },
              ],
            },
          },
        ], trace: true);
      }
      final points = await store.trend('field', 0, 60000);
      expect(points.length, 48);
      expect(
        points.every((r) => r['value'] == null && r['raw_text'] == '95'),
        isTrue,
      );
      final target = points[20];
      final evidence = (await store.slotEvidence('field', 21000)).single;
      expect(
        evidence['content'],
        contains('frames/21000/roi-1/frame-0-outer.png'),
      );
      await store.correct(
        target['id'] as int,
        'field',
        92,
        'verified from frame',
      );
      final after = (await store.trend('field', 0, 60000))[20];
      expect(after['value'], 92);
      expect(after['original_value'], isNull);
      expect(after['raw_text'], '95');
      expect(
        (await store.logs('field')).first['content'],
        contains('"previousValue":null'),
      );
    },
  );
}
