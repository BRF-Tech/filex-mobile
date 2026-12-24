#!/usr/bin/env python3
"""The store's files from the raw screens of screens.mjs.

    python scripts/store/finish.py RAW

Android's screenshots carry an alpha channel, which Google Play refuses: every
RAW/<locale>/<folder>/*.png is written without it to
fastlane/metadata/android/<locale>/images/<folder>, as PNG, or as JPEG when
the PNG would be over 700 kB (a photo fills the screen). The folder's old
files go first. The picture itself is not changed. Needs Pillow.
"""
import io
import sys
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parents[2] / 'fastlane/metadata/android'
LIMIT = 700_000


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    count = 0
    for folder in sorted(p for p in Path(sys.argv[1]).glob('*/*Screenshots') if p.is_dir()):
        shots = sorted(folder.glob('*.png'))
        if not shots:
            continue
        out = ROOT / folder.parent.name / 'images' / folder.name
        out.mkdir(parents=True, exist_ok=True)
        for old in [*out.glob('*.png'), *out.glob('*.jpg')]:
            old.unlink()
        for shot in shots:
            img = Image.open(shot).convert('RGB')
            png = io.BytesIO()
            img.save(png, 'PNG', optimize=True)
            if png.tell() <= LIMIT:
                (out / shot.name).write_bytes(png.getvalue())
            else:
                img.save(out / f'{shot.stem}.jpg', quality=93, subsampling=0, optimize=True)
            count += 1
    print(f'SCREENSHOTS={count}')


if __name__ == '__main__':
    main()
