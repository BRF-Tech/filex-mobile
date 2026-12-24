#!/usr/bin/env python3
"""The sample files the store screenshots show (scripts/store/screens.mjs).

    python scripts/store/sample-files.py OUT

Writes OUT/en and OUT/tr: the folders a person's own server could hold, with
names in that language, and OUT/camera: two pictures for the phone's camera
folder. Everything is made here: the landscapes are computed, no photograph,
person, place or address in them is real. The same input gives the same files.
Needs Pillow and NumPy.
"""
import sys
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont

W, H = 1600, 1200


def noise(n, octaves, rng, falloff=0.5):
    """A smooth random line of n points in -1..1."""
    out, weight, total = np.zeros(n), 1.0, 0.0
    for o in range(octaves):
        knots = rng.uniform(-1, 1, 3 * 2 ** o + 2)
        at = np.linspace(0, len(knots) - 1.001, n)
        i = at.astype(int)
        t = (1 - np.cos((at - i) * np.pi)) / 2
        out += weight * (knots[i] * (1 - t) + knots[i + 1] * t)
        total += weight
        weight *= falloff
    return out / total


def gradient(stops):
    rows = np.linspace(0, 1, H)
    return np.stack([np.interp(rows, [s[0] for s in stops], [s[1][c] for s in stops]) for c in range(3)], 1)[:, None, :].repeat(W, 1)


def scene(seed, sky, far, near, sun=None, layers=6, horizon=0.45, rough=0.5, water=False, stars=False):
    """Ridges one behind the other under a sky; `water` mirrors them in a lake."""
    rng = np.random.default_rng(seed)
    img = gradient(sky)
    yy, xx = np.mgrid[0:H, 0:W]
    if stars:
        for _ in range(900):
            y, x = int(rng.uniform(0, H * 0.7)), int(rng.uniform(0, W))
            img[y:y + rng.integers(1, 4), x:x + rng.integers(1, 4)] += rng.uniform(40, 190)
        band = np.exp(-(((yy - H * 0.32) + (xx - W * 0.5) * 0.55) / 150.0) ** 2)
        img += band[..., None] * np.array([48, 40, 66]) * (0.7 + 0.3 * noise(W, 7, rng, 0.7)[None, :, None])
    if sun:
        sx, sy, radius, color = sun
        d = np.hypot(xx - sx * W, yy - sy * H)
        img += np.exp(-d / (radius * 5))[..., None] * np.array(color) * 0.55
        disc = np.clip((radius - d) / 3, 0, 1)[..., None]
        img = img * (1 - disc) + np.array([255, 250, 232]) * disc
    far, near = np.array(far, float), np.array(near, float)
    shore = int(H * 0.66)
    for i in range(layers):
        depth = i / (layers - 1)
        base = horizon + (0.62 - horizon if water else 0.86 - horizon) * depth ** 1.2
        ridge = (base + (0.12 - 0.05 * depth) * noise(W, 5 + i // 2, rng, rough)) * H
        inside = np.clip(yy - ridge[None, :], 0, 1)[..., None]
        color = far * (1 - depth) + near * depth
        # Haze gathers in the valley, so each ridge fades towards its foot.
        fade = np.clip((yy - ridge[None, :]) / (H * 0.25), 0, 1)[..., None] * (1 - depth) * 0.45
        img = img * (1 - inside) + (color * (1 - fade) + gradient(sky)[int(H * horizon)] * fade) * inside
    if water:
        mirrored = img[:shore][::-1]
        rows = np.arange(H - shore)
        wave = (np.sin(rows / 5.0 + rows ** 1.3 / 60) * (1 + rows / 60)).astype(int)
        for r in rows:
            img[shore + r] = np.roll(mirrored[min(r, shore - 1)], wave[r], 0) * 0.82 + np.array([6, 14, 24])
    img += rng.normal(0, 2.2, (H, W, 1))
    return Image.fromarray(np.clip(img, 0, 255).astype('uint8'))


SCENES = {
    'sunrise': dict(seed=4, sky=[(0, (74, 110, 168)), (0.3, (244, 178, 140)), (0.5, (255, 220, 170)), (1, (255, 226, 180))], far=(196, 152, 150), near=(38, 44, 66), sun=(0.66, 0.33, 34, (255, 200, 120))),
    'lake': dict(seed=11, sky=[(0, (60, 128, 196)), (0.5, (190, 222, 238)), (1, (214, 234, 242))], far=(140, 172, 196), near=(28, 70, 62), horizon=0.34, layers=5, water=True),
    'dusk': dict(seed=23, sky=[(0, (36, 34, 82)), (0.3, (128, 70, 130)), (0.5, (246, 140, 110)), (1, (250, 170, 120))], far=(132, 84, 130), near=(22, 18, 42), sun=(0.3, 0.42, 26, (255, 140, 90))),
    'forest': dict(seed=31, sky=[(0, (178, 204, 206)), (0.5, (226, 234, 222)), (1, (226, 234, 222))], far=(156, 186, 176), near=(20, 56, 40), layers=8, horizon=0.28, rough=0.62),
    'snow': dict(seed=42, sky=[(0, (42, 98, 170)), (0.45, (158, 200, 232)), (1, (206, 226, 240))], far=(168, 194, 220), near=(246, 249, 253), layers=5, horizon=0.36, rough=0.6),
    'dunes': dict(seed=57, sky=[(0, (92, 160, 206)), (0.45, (230, 224, 200)), (1, (240, 226, 196))], far=(232, 190, 138), near=(172, 96, 48), layers=5, horizon=0.48, rough=0.3),
    'night': dict(seed=63, sky=[(0, (8, 12, 34)), (0.5, (30, 42, 86)), (0.7, (60, 74, 120)), (1, (60, 74, 120))], far=(40, 50, 92), near=(6, 8, 18), layers=4, horizon=0.58, stars=True),
    'coast': dict(seed=78, sky=[(0, (92, 170, 220)), (0.4, (232, 236, 224)), (1, (232, 236, 224))], far=(150, 186, 190), near=(58, 104, 84), layers=4, horizon=0.42, rough=0.42, water=True, sun=(0.78, 0.2, 30, (255, 240, 200))),
}

DOC = {
    'en': dict(
        photos='Photos', docs='Documents', recipes='Recipes', trips='Trips',
        names=dict(sunrise='Sunrise on the ridge', lake='Mountain lake', dusk='Dusk', forest='Morning mist', snow='First snow', dunes='Dunes', night='Clear night', coast='The bay'),
        pdf=('Packing list', ['Two pairs of socks a day', 'Rain jacket', 'Head torch and spare batteries', 'Map of the valley', 'Water filter', 'First aid kit', 'Tea, sugar, dried fruit']),
        plan=('Summer plan', '# Summer plan\n\n- June: the lake\n- July: the ridge walk\n- August: the coast\n'),
        recipe=('Lentil soup', '# Lentil soup\n\n- 1 cup red lentils\n- 1 onion\n- 1 carrot\n- 1 tsp cumin\n'),
        recipe2=('Flatbread', '# Flatbread\n\n- 3 cups flour\n- 1 cup water\n- salt\n'),
        budget=('Budget', 'Month,Food,Travel\nJune,320,140\nJuly,300,420\n')),
    'tr': dict(
        photos='Fotoğraflar', docs='Belgeler', recipes='Tarifler', trips='Geziler',
        names=dict(sunrise='Sırtta gün doğumu', lake='Dağ gölü', dusk='Alacakaranlık', forest='Sabah sisi', snow='İlk kar', dunes='Kumullar', night='Açık gece', coast='Koy'),
        pdf=('Çanta listesi', ['Günlük iki çift çorap', 'Yağmurluk', 'Kafa lambası ve yedek pil', 'Vadinin haritası', 'Su filtresi', 'İlk yardım çantası', 'Çay, şeker, kuru meyve']),
        plan=('Yaz planı', '# Yaz planı\n\n- Haziran: göl\n- Temmuz: sırt yürüyüşü\n- Ağustos: kıyı\n'),
        recipe=('Mercimek çorbası', '# Mercimek çorbası\n\n- 1 su bardağı kırmızı mercimek\n- 1 soğan\n- 1 havuç\n- 1 çay kaşığı kimyon\n'),
        recipe2=('Bazlama', '# Bazlama\n\n- 3 su bardağı un\n- 1 su bardağı su\n- tuz\n'),
        budget=('Bütçe', 'Ay,Gıda,Yol\nHaziran,320,140\nTemmuz,300,420\n')),
}


def page(title, lines):
    """One A4 page with a list on it, for a PDF with something to see in its thumbnail."""
    img = Image.new('RGB', (1240, 1754), 'white')
    draw = ImageDraw.Draw(img)
    draw.rectangle((0, 0, 1240, 150), fill=(47, 108, 235))
    draw.text((100, 38), title, fill='white', font=ImageFont.load_default(64))
    for i, line in enumerate(lines):
        y = 260 + i * 110
        draw.rounded_rectangle((100, y, 144, y + 44), 8, outline=(47, 108, 235), width=5)
        draw.text((180, y - 4), line, fill=(30, 36, 50), font=ImageFont.load_default(40))
    return img


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    out = Path(sys.argv[1])
    pictures = {name: scene(**how) for name, how in SCENES.items()}
    for lang, d in DOC.items():
        root = out / lang
        for folder in ('photos', 'docs', 'recipes', 'trips'):
            (root / d[folder]).mkdir(parents=True, exist_ok=True)
        for name, img in pictures.items():
            img.save(root / d['photos'] / f"{d['names'][name]}.jpg", quality=88)
        page(*d['pdf']).save(root / f"{d['pdf'][0]}.pdf", resolution=150)
        for key, folder, ext in (('plan', '', 'md'), ('recipe', d['recipes'], 'md'), ('recipe2', d['recipes'], 'md'), ('budget', d['docs'], 'csv')):
            (root / folder / f'{d[key][0]}.{ext}').write_text(d[key][1], encoding='utf-8', newline='\n')
        pictures['coast'].save(root / f"{d['names']['coast']}.jpg", quality=88)
        page(*d['pdf']).save(root / d['trips'] / f"{d['pdf'][0]}.pdf", resolution=150)
    camera = out / 'camera'
    camera.mkdir(parents=True, exist_ok=True)
    for i, (seed, like) in enumerate((('91', 'sunrise'), ('92', 'coast')), 1):
        scene(**{**SCENES[like], 'seed': int(seed)}).save(camera / f'IMG_000{i}.jpg', quality=88)
    print('sample files written')


if __name__ == '__main__':
    main()
