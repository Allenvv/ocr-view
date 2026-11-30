#!/usr/bin/env python3
"""Run after the JVM digit-row tests, which write the runtime geometry crops to --crops."""
import argparse
import importlib.util
from pathlib import Path
from tempfile import gettempdir

ROOT = Path(__file__).resolve().parent.parent
SPEC = importlib.util.spec_from_file_location('compare_rec', ROOT / 'scripts/compare-rec.py')
rec = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(rec)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--crops', type=Path, default=Path(gettempdir()))
    args = parser.parse_args()
    bundle = rec.load_bundle(ROOT / 'android/app/src/main/assets')
    source = ROOT / 'docs/ocr-field-followup-2026-11-30/images'
    for name in ('dev01-886.png', 'dev02-886.png'):
        before = rec.predict(bundle, source / name)
        after = rec.predict(bundle, args.crops / f'rectified-{name}')
        print(f'{name}: {before[0]} ({before[1]:.2%}) -> {after[0]} ({after[1]:.2%})')
        assert after[0] == '886' and after[1] >= .85, (name, after)


if __name__ == '__main__':
    main()
