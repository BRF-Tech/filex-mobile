#!/usr/bin/env python3
"""Make the app's icons from the filex icon.

    python scripts/make-icons.py PATH/TO/icon.png

The source is filex's own 1024 px icon (desktop/build/icon.png in the filex
repository): white folder and "fx" on flat product blue #2F6CEB, edge to edge.
The white artwork's coverage is read back from the red channel (each pixel is
white over the blue), so the adaptive icon's foreground is the same artwork on
a transparent layer and the blue comes from @color/ic_launcher_background.

Writes, under android/app/src/main/res:
  mipmap-*/ic_launcher_foreground.png   108 dp layer, the icon's 1024 px in the
                                        inner 72 dp (what the launcher shows)
  mipmap-*/ic_launcher_monochrome.png   the same, without the folder's faint
                                        fill, for themed icons
  mipmap-*/ic_launcher.png, _round.png  48 dp rounded square and circle
and public/logo.png (the Connect screen's mark) and the iOS AppIcon.
Needs Pillow.
"""
import sys
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw

BLUE = (0x2F, 0x6C, 0xEB)
FILL = 0.14  # the folder body's white fill-opacity in the filex icon
DENSITIES = {'mdpi': 1, 'hdpi': 1.5, 'xhdpi': 2, 'xxhdpi': 3, 'xxxhdpi': 4}
CORNER = 0.2237  # the rounded square's corner radius, as a share of its side
ROOT = Path(__file__).resolve().parent.parent
RES = ROOT / 'android/app/src/main/res'


def coverage(src):
    red = src.getchannel('R')
    return red.point(lambda v: max(0, min(255, round((v - BLUE[0]) * 255 / (255 - BLUE[0])))))


def layer(mask, dp, scale):
    side = round(108 * scale)
    inner = round(72 * scale)
    out = Image.new('RGBA', (side, side), (255, 255, 255, 0))
    alpha = Image.new('L', (side, side), 0)
    alpha.paste(mask.resize((inner, inner), Image.LANCZOS), ((side - inner) // 2, (side - inner) // 2))
    out.putalpha(alpha)
    return out


def shaped(src, side, round_shape):
    big = side * 4
    shape = Image.new('L', (big, big), 0)
    draw = ImageDraw.Draw(shape)
    if round_shape:
        draw.ellipse((0, 0, big - 1, big - 1), fill=255)
    else:
        draw.rounded_rectangle((0, 0, big - 1, big - 1), radius=round(big * CORNER), fill=255)
    out = src.convert('RGBA').resize((side, side), Image.LANCZOS)
    out.putalpha(shape.resize((side, side), Image.LANCZOS))
    return out


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    src = Image.open(sys.argv[1]).convert('RGB')
    if src.size != (1024, 1024) or src.getpixel((0, 0)) != BLUE:
        sys.exit('expected the 1024 px filex icon on #2F6CEB')
    mask = coverage(src)
    mono = mask.point(lambda v: max(0, min(255, round((v / 255 - FILL) / (1 - FILL) * 255))))
    for name, scale in DENSITIES.items():
        folder = RES / f'mipmap-{name}'
        folder.mkdir(parents=True, exist_ok=True)
        layer(mask, 108, scale).save(folder / 'ic_launcher_foreground.png', optimize=True)
        layer(mono, 108, scale).save(folder / 'ic_launcher_monochrome.png', optimize=True)
        side = round(48 * scale)
        shaped(src, side, False).save(folder / 'ic_launcher.png', optimize=True)
        shaped(src, side, True).save(folder / 'ic_launcher_round.png', optimize=True)
    shaped(src, 1024, False).save(ROOT / 'public/logo.png', optimize=True)
    src.save(ROOT / 'ios/App/App/Assets.xcassets/AppIcon.appiconset/AppIcon-512@2x.png', optimize=True)
    print('icons written')


if __name__ == '__main__':
    main()
