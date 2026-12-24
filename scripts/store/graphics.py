#!/usr/bin/env python3
"""Google Play's icon and feature graphics.

    python scripts/store/graphics.py FONT.ttf

The icon is the app's own (the iOS AppIcon's 1024 px, made by make-icons.py) at
512 px, square: Google rounds it. The feature graphic is that artwork, the name
and one line in the listing's language on the app's blue, 1024 x 500, no alpha,
with everything away from the edges Google may cut. FONT is Inter's variable
font (SIL Open Font License, https://github.com/rsms/inter). Needs Pillow.
"""
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / 'fastlane/metadata/android'
BLUE = (0x2F, 0x6C, 0xEB)
LINES = {'en-US': 'Your files, on your server', 'tr-TR': 'Dosyalarınız, kendi sunucunuzda'}


def font(path, size, weight):
    f = ImageFont.truetype(path, size)
    f.set_variation_by_axes([min(32, max(14, size)), weight])
    return f


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    icon = Image.open(ROOT / 'ios/App/App/Assets.xcassets/AppIcon.appiconset/AppIcon-512@2x.png').convert('RGB')
    images = OUT / 'en-US/images'
    images.mkdir(parents=True, exist_ok=True)
    icon.resize((512, 512), Image.LANCZOS).convert('RGBA').save(images / 'icon.png', optimize=True)
    for locale, line in LINES.items():
        img = Image.new('RGB', (1024, 500), BLUE)
        px = img.load()
        for y in range(500):
            for x in range(1024):
                # The app's blue, darker towards the lower right.
                k = 1 - 0.28 * (x / 1024 * 0.5 + y / 500 * 0.5) ** 1.4
                px[x, y] = tuple(round(c * k) for c in BLUE)
        # The artwork is white on the flat blue: its coverage is read back, as make-icons.py does.
        mask = icon.getchannel('R').point(lambda v: max(0, min(255, round((v - BLUE[0]) * 255 / (255 - BLUE[0])))))
        mask = mask.crop(mask.point(lambda v: 255 if v > 8 else 0).getbbox())
        height = 150
        mask = mask.resize((round(mask.width * height / mask.height), height), Image.LANCZOS)
        draw = ImageDraw.Draw(img)
        name, words = font(sys.argv[1], 130, 750), font(sys.argv[1], 44, 500)
        gap = 44
        left = round((1024 - mask.width - gap - draw.textlength('filex', name)) / 2)
        img.paste((255, 255, 255), (left, 120), mask)
        draw.text((left + mask.width + gap, 120 + height / 2), 'filex', fill='white', font=name, anchor='lm')
        draw.text((512, 356), line, fill=(232, 240, 255), font=words, anchor='mm')
        (OUT / locale / 'images').mkdir(parents=True, exist_ok=True)
        img.save(OUT / locale / 'images/featureGraphic.png', optimize=True)
    print('graphics written')


if __name__ == '__main__':
    main()
