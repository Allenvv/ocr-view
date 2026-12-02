#!/usr/bin/env python3
"""Check case 5 REC results with the bundled model on crops from test-field-case5.kt."""
import argparse
import importlib.util
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('crops', type=Path, help='Kotlin replay output directory')
    parser.add_argument('--bundle', type=Path, default=Path('android/app/src/main/assets'))
    args = parser.parse_args()
    spec = importlib.util.spec_from_file_location('compare_rec', Path(__file__).with_name('compare-rec.py'))
    rec = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(rec)
    bundle = rec.load_bundle(args.bundle)
    expected = {
        '1796121903324-roi-1': ('661', '59', '659'),
        '1796122066324-roi-1': ('328',) * 3,
        '1796122066324-roi-2': ('257',) * 3,
    }
    for roi, texts in expected.items():
        for i, wanted in enumerate(texts):
            name = f'{roi}-frame-{i}.png'
            text, confidence = rec.predict(bundle, args.crops / name)
            print(f'{name}: {text} ({confidence:.4f})')
            if text != wanted or confidence < .6:
                raise SystemExit(f'{name}: expected {wanted!r} with confidence >=0.60')


if __name__ == '__main__':
    main()
