#!/usr/bin/env python3
"""Replay four fixed crop variants on the three field fixtures with the bundled REC."""
import argparse
import csv
import importlib.util
from pathlib import Path
from tempfile import TemporaryDirectory

from PIL import Image

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
SPEC = importlib.util.spec_from_file_location('compare_rec', HERE / 'compare-rec.py')
rec = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(rec)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--output', required=True, type=Path)
    args = ap.parse_args()
    imgs = ROOT / 'docs/ocr-field-diagnostics-2026-11-30/images'
    bundle = rec.load_bundle(ROOT / 'android/app/src/main/assets')
    # Frozen expert crops of these exact images, not a claim of runtime detector performance.
    fixtures = [
        ('roi-1405.png', '014', None, (43, 87), (41, 44, 140, 85)),
        ('roi-1426.png', '013', None, (17, 114), (0, 19, 165, 109)),
        ('panel-015.jpg', '015', (180, 430, 1030, 1115), (183, 460), (195, 192, 667, 455)),
    ]
    with TemporaryDirectory() as temp, args.output.open('w', encoding='utf-8', newline='') as output:
        writer = csv.writer(output)
        writer.writerow(['fixture', 'truth', 'variant', 'raw_text', 'confidence'])
        png = Path(temp) / 'crop.png'
        for name, truth, outer, (no_label, no_rule), inner in fixtures:
            with Image.open(imgs / name) as src:
                image = src.convert('RGB')
            if outer:
                image = image.crop(outer)
            for label, box in [('outer', (0, 0, image.width, image.height)),
                               ('no_label', (0, no_label, image.width, image.height)),
                               ('no_rule', (0, 0, image.width, no_rule)), ('digit_band', inner)]:
                image.crop(box).save(png)
                text, confidence = rec.predict(bundle, png)
                writer.writerow([name, truth, label, text, f'{confidence:.6f}'])


if __name__ == '__main__':
    main()
