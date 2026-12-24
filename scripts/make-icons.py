#!/usr/bin/env python3
"""Draw the app's icons from the filex mark, src/mark.svg.

    python scripts/make-icons.py           writes them
    python scripts/make-icons.py --check   fails when one is not the mark's

The page shows the same file (src/icons.ts), so the launcher, the start
screens and the app itself carry one mark. Writes, under
android/app/src/main/res:
  mipmap-*/ic_launcher_foreground.png   108 dp layer, the mark in the inner
                                        72 dp (what the launcher shows), white
                                        on nothing: the blue comes from
                                        @color/ic_launcher_background
  mipmap-*/ic_launcher_monochrome.png   the same, without the folder's faint
                                        fill, for themed icons
  mipmap-*/ic_launcher.png, _round.png  48 dp rounded square and circle
public/logo.png (the README's picture), the iOS AppIcon and the iOS start
screen, light and dark, on Android's @color/splash_background.
Needs Pillow and fontTools.
"""
import math
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

from fontTools.pens.recordingPen import RecordingPen
from fontTools.svgLib.path import parse_path
from PIL import Image, ImageChops, ImageDraw

DENSITIES = {'mdpi': 1, 'hdpi': 1.5, 'xhdpi': 2, 'xxhdpi': 3, 'xxxhdpi': 4}
CORNER = 0.2237  # the rounded square's corner radius, as a share of its side
SIDE = 1024
OVER = 4  # drawn this much larger, then scaled down: smooth edges
SPLASH, SPLASH_MARK = 2732, 400
ROOT = Path(__file__).resolve().parent.parent
RES = ROOT / 'android/app/src/main/res'
IOS = ROOT / 'ios/App/App/Assets.xcassets'
SVG = '{http://www.w3.org/2000/svg}'


def outlines(d, scale):
    """The path's closed outlines as points, its curves in short steps."""
    pen = RecordingPen()
    parse_path(d, pen)
    found, now = [], []
    for name, points in pen.value:
        if name == 'moveTo':
            now = [points[0]]
        elif name == 'lineTo':
            now.append(points[0])
        elif name == 'curveTo':
            a, (b, c, e) = now[-1], points
            for i in range(1, 25):
                t, u = i / 24, 1 - i / 24
                now.append(tuple(u**3 * a[k] + 3 * u * u * t * b[k] + 3 * u * t * t * c[k] + t**3 * e[k] for k in (0, 1)))
        elif name == 'qCurveTo':
            # Only plain quadratic curves: src/mark.svg writes each one out.
            a, (b, e) = now[-1], points
            for i in range(1, 25):
                t, u = i / 24, 1 - i / 24
                now.append(tuple(u * u * a[k] + 2 * u * t * b[k] + t * t * e[k] for k in (0, 1)))
        else:
            found.append([(round(x * scale), round(y * scale)) for x, y in now])
    return found


def mark():
    """The mark's blue, and how much white covers each pixel: with the folder's faint fill and without."""
    svg = ET.parse(ROOT / 'src/mark.svg').getroot()
    part = {el.get('class'): el for el in svg}
    big = SIDE * OVER
    scale = big / float(svg.get('viewBox').split()[2])
    lines = Image.new('L', (big, big), 0)
    body = Image.new('L', (big, big), 0)
    draw = ImageDraw.Draw(lines)
    half = float(part['folder'].get('stroke-width')) * scale / 2
    for points in outlines(part['folder'].get('d'), scale):
        ImageDraw.Draw(body).polygon(points, fill=round(255 * float(part['folder'].get('fill-opacity'))))
        for a, b in zip(points, points[1:] + points[:1]):
            length = math.hypot(b[0] - a[0], b[1] - a[1])
            if length:
                x, y = (b[1] - a[1]) / length * half, (a[0] - b[0]) / length * half
                draw.polygon(((a[0] + x, a[1] + y), (b[0] + x, b[1] + y), (b[0] - x, b[1] - y), (a[0] - x, a[1] - y)), fill=255)
            draw.ellipse((a[0] - half, a[1] - half, a[0] + half, a[1] + half), fill=255)
    for points in outlines(part['fx'].get('d'), scale):
        draw.polygon(points, fill=255)
    blue = tuple(bytes.fromhex(part['tile'].get('fill')[1:]))
    small = [m.resize((SIDE, SIDE), Image.LANCZOS) for m in (ImageChops.lighter(lines, body), lines)]
    return blue, *small


def layer(mask, scale):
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


def splash(tile, values):
    color = re.search(r'name="splash_background">(#\w{6})<', (RES / values / 'colors.xml').read_text(encoding='utf-8')).group(1)
    out = Image.new('RGB', (SPLASH, SPLASH), color)
    small = tile.resize((SPLASH_MARK, SPLASH_MARK), Image.LANCZOS)
    at = (SPLASH - SPLASH_MARK) // 2
    out.paste(small, (at, at), small)
    return out


def images():
    blue, mask, mono = mark()
    src = Image.composite(Image.new('RGB', (SIDE, SIDE), 'white'), Image.new('RGB', (SIDE, SIDE), blue), mask)
    for name, scale in DENSITIES.items():
        folder = RES / f'mipmap-{name}'
        side = round(48 * scale)
        yield folder / 'ic_launcher_foreground.png', layer(mask, scale)
        yield folder / 'ic_launcher_monochrome.png', layer(mono, scale)
        yield folder / 'ic_launcher.png', shaped(src, side, False)
        yield folder / 'ic_launcher_round.png', shaped(src, side, True)
    tile = shaped(src, SIDE, False)
    yield ROOT / 'public/logo.png', tile
    yield IOS / 'AppIcon.appiconset/AppIcon-512@2x.png', src
    yield IOS / 'Splash.imageset/splash.png', splash(tile, 'values')
    yield IOS / 'Splash.imageset/splash-dark.png', splash(tile, 'values-night')


def main():
    if sys.argv[1:] not in ([], ['--check']):
        sys.exit(__doc__)
    wrong = []
    for path, image in images():
        if not sys.argv[1:]:
            image.save(path, optimize=True)
            continue
        there = Image.open(path) if path.exists() else None
        # Another Pillow may round an edge differently: a shade is let through, another drawing is not.
        if there is None or there.size != image.size or max(
            high for _, high in ImageChops.difference(there.convert('RGBA'), image.convert('RGBA')).getextrema()
        ) > 24:
            wrong.append(str(path.relative_to(ROOT)))
    if wrong:
        sys.exit('not drawn from src/mark.svg, run scripts/make-icons.py: ' + ', '.join(wrong))
    print('every icon is the mark' if sys.argv[1:] else 'icons written')


if __name__ == '__main__':
    main()
