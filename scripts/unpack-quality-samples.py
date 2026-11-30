#!/usr/bin/env python3
"""Extract explicit on-device PM2.5 quality samples for compare-rec.py."""
import argparse
import base64
import csv
import json
import re
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path, help='Directory with exported JSON samples')
    parser.add_argument('output', type=Path, help='New directory for PNG crops and samples.csv')
    args = parser.parse_args()
    samples = []
    for path in sorted(args.source.glob('PM25-sample-*.json')):
        data = json.loads(path.read_text(encoding='utf-8-sig'))
        truth = data.get('truth')
        if (data.get('format') != 'pm25-quality-sample-v1' or not isinstance(truth, str) or
                not re.fullmatch(r'(?:[0-9]+(?:\.[0-9]+)?|\.[0-9]+)', truth)):
            parser.error(f'Invalid sample or truth: {path}')
        png = base64.b64decode(data['imagePngBase64'], validate=True)
        if not png.startswith(b'\x89PNG\r\n\x1a\n'):
            parser.error(f'Not a PNG: {path}')
        ocr = data['ocr']
        frame = ocr['frame']
        band = ocr.get('bandBalance') or {}
        samples.append((f'roi-{len(samples) + 1:06}.png', png, [
            truth, path.name, data.get('conditions'), data['roi']['deviceId'], ocr.get('text'),
            ocr.get('confidence'), ocr.get('error'), ocr.get('timestampMs'),
            frame.get('exposureNs'), frame.get('iso'), frame.get('antiBanding'),
            data.get('lowThreshold'), data.get('highThreshold'),
            ocr.get('elapsedUs'), band.get('text'), band.get('confidence'), band.get('error'),
            band.get('elapsedUs'), ocr.get('workerCpuMs'), band.get('workerCpuMs'),
            ocr.get('modelInitializationMs'), ocr.get('modelSha256')]))
    if not samples:
        parser.error('No exported PM25-sample-*.json files')
    args.output.mkdir(parents=True, exist_ok=False)
    with (args.output / 'samples.csv').open('w', encoding='utf-8', newline='') as output:
        writer = csv.writer(output)
        writer.writerow(['image', 'truth', 'sample', 'conditions', 'device_id', 'on_device_text',
                         'confidence', 'error', 'timestamp_ms', 'exposure_ns', 'iso', 'antibanding',
                         'low_threshold', 'high_threshold', 'raw_elapsed_us', 'band_text', 'band_confidence',
                         'band_error', 'band_elapsed_us', 'raw_worker_cpu_ms', 'band_worker_cpu_ms',
                         'model_initialization_ms', 'model_sha256'])
        for name, payload, row in samples:
            (args.output / name).write_bytes(payload)
            writer.writerow([name, *row])


if __name__ == '__main__':
    main()
