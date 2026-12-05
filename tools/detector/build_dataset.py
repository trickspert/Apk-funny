#!/usr/bin/env python3
"""
Build a YOLO dataset for the RoyalAdvisor arena detector.

Source: the public Clash-Royale-Detection-Dataset (MIT, github.com/wty-yy/Clash-Royale-Detection-Dataset):
  images/part2/**/NNNNN.jpg + .txt   real arena crops, YOLO labels `cls cx cy w h belong ...`
                                     (cls indexes KataCR's unit_list, see UNIT_LIST below)
  images/segment/<unit>/*.png        RGBA cut-outs of single units, used for synthetic frames
  images/segment/backgrounds/*.jpg   empty arenas (568x896) with towers

Output classes are RoyalAdvisor card keys (cards.json), so the app's labels.txt maps 1:1 to the catalog.
Friend/enemy is NOT a class: the app decides the side from the health-bar colour.

Usage:
  python build_dataset.py --src /path/Clash-Royale-Detection-Dataset --out /path/out --synthetic 8000
Nothing produced here is committed: the images are game screenshots from the dataset author.
"""
import argparse, glob, json, os, random, re
from pathlib import Path
from PIL import Image, ImageEnhance

# KataCR katacr/constants/label_list.py `unit_list` (index = class id in the dataset's .txt files).
UNIT_LIST = """king-tower queen-tower cannoneer-tower dagger-duchess-tower dagger-duchess-tower-bar tower-bar
king-tower-bar bar bar-level clock emote text elixir selected skeleton-king-bar skeleton skeleton-evolution
electro-spirit fire-spirit ice-spirit heal-spirit goblin spear-goblin bomber bat bat-evolution zap giant-snowball
ice-golem barbarian-barrel barbarian barbarian-evolution wall-breaker rage the-log archer arrows knight
knight-evolution minion cannon skeleton-barrel firecracker firecracker-evolution royal-delivery royal-recruit
royal-recruit-evolution tombstone mega-minion dart-goblin earthquake elixir-golem-big elixir-golem-mid
elixir-golem-small goblin-barrel guard clone tornado miner dirt princess ice-wizard royal-ghost bandit fisherman
skeleton-dragon mortar mortar-evolution tesla fireball mini-pekka musketeer goblin-cage goblin-brawler valkyrie
battle-ram battle-ram-evolution bomb-tower bomb flying-machine hog-rider battle-healer furnace zappy baby-dragon
dark-prince freeze poison hunter goblin-drill electro-wizard inferno-dragon phoenix-big phoenix-egg phoenix-small
magic-archer lumberjack night-witch mother-witch hog golden-knight skeleton-king mighty-miner rascal-boy
rascal-girl giant goblin-hut inferno-tower wizard royal-hog witch balloon prince electro-dragon bowler executioner
axe cannon-cart ram-rider graveyard archer-queen monk royal-giant royal-giant-evolution elite-barbarian rocket
barbarian-hut elixir-collector giant-skeleton lightning goblin-giant x-bow sparky pekka electro-giant mega-knight
lava-hound lava-pup golem golemite little-prince royal-guardian archer-evolution ice-spirit-evolution
valkyrie-evolution bomber-evolution wall-breaker-evolution evolution-symbol mirror tesla-evolution goblin-ball
skeleton-king-skill tesla-evolution-shock ice-spirit-evolution-symbol zap-evolution""".split()
assert len(UNIT_LIST) == 155 and UNIT_LIST[71] == 'musketeer' and UNIT_LIST[80] == 'hog-rider'

# Unit name -> card key. Units shared by several cards map to the most common card
# (e.g. goblin -> goblins, skeleton -> skeletons). None = not a card (UI, towers, ambiguous debris).
SPECIAL = {
    'skeleton': 'skeletons', 'skeleton-evolution': 'skeletons', 'goblin': 'goblins', 'spear-goblin': 'spear_goblins',
    'bat': 'bats', 'bat-evolution': 'bats', 'barbarian': 'barbarians', 'barbarian-evolution': 'barbarians',
    'wall-breaker': 'wall_breakers', 'wall-breaker-evolution': 'wall_breakers', 'archer': 'archers',
    'archer-evolution': 'archers', 'minion': 'minions', 'royal-recruit': 'royal_recruits',
    'royal-recruit-evolution': 'royal_recruits', 'elixir-golem-big': 'elixir_golem', 'elixir-golem-mid': 'elixir_golem',
    'elixir-golem-small': 'elixir_golem', 'guard': 'guards', 'skeleton-dragon': 'skeleton_dragons',
    'goblin-brawler': 'goblin_cage', 'zappy': 'zappies', 'phoenix-big': 'phoenix', 'phoenix-egg': 'phoenix',
    'phoenix-small': 'phoenix', 'rascal-boy': 'rascals', 'rascal-girl': 'rascals', 'royal-hog': 'royal_hogs',
    'axe': 'executioner', 'elite-barbarian': 'elite_barbarians', 'lava-pup': 'lava_hound', 'golemite': 'golem',
    'royal-guardian': 'little_prince', 'skeleton-king-skill': 'skeleton_king', 'tesla-evolution': 'tesla',
    'zap-evolution': 'zap', 'tesla-evolution-shock': None, 'evolution-symbol': None, 'ice-spirit-evolution-symbol': None,
    'dirt': None, 'bomb': None, 'hog': None, 'goblin-ball': None, 'mirror': None,
}
NON_CARD = {'king-tower', 'queen-tower', 'cannoneer-tower', 'dagger-duchess-tower', 'dagger-duchess-tower-bar',
            'tower-bar', 'king-tower-bar', 'bar', 'bar-level', 'clock', 'emote', 'text', 'elixir', 'selected',
            'skeleton-king-bar'}
EVO = re.compile(r'-evolution$')


def card_of(unit: str, catalog: set):
    if unit in NON_CARD: return None
    if unit in SPECIAL: return SPECIAL[unit]
    k = EVO.sub('', unit).replace('-', '_')
    return k if k in catalog else None


def letterbox_pad(img: Image.Image, boxes, size=(568, 896)):
    """Resize to the background aspect (width 568 x height 896) so real and synthetic frames match."""
    if img.size == size: return img, boxes
    return img.resize(size, Image.BILINEAR), boxes   # boxes are normalised: unchanged by resize


def real_frames(src: Path, classes, catalog):
    out = []
    for txt in glob.glob(str(src / 'images/part2/**/*.txt'), recursive=True):
        p = Path(txt)
        if not re.fullmatch(r'\d+\.txt', p.name) or 'background' in p.parts: continue
        jpg = p.with_suffix('.jpg')
        if not jpg.exists(): continue
        boxes = []
        for line in open(txt):
            f = line.split()
            if len(f) < 5: continue
            u = int(float(f[0]))
            if not 0 <= u < len(UNIT_LIST): continue
            card = card_of(UNIT_LIST[u], catalog)
            if card is None: continue
            cx, cy, w, h = map(float, f[1:5])
            if w <= 0 or h <= 0: continue
            boxes.append((classes.index(card), cx, cy, w, h))
        out.append((jpg, boxes, p.parts[-3]))   # video folder name, used for the split
    return out


def load_sprites(src: Path, classes, catalog):
    sprites = {}
    for d in sorted((src / 'images/segment').iterdir()):
        card = card_of(d.name, catalog) if d.is_dir() else None
        if card is None: continue
        files = sorted(glob.glob(str(d / '*.png')))
        if files: sprites.setdefault(classes.index(card), []).extend(files)
    return sprites


def synth_frame(rng, bg_files, sprites, extras, bars, counts, spells=frozenset()):
    bg = Image.open(rng.choice(bg_files)).convert('RGB')
    W, H = bg.size
    if rng.random() < 0.5: bg = ImageEnhance.Brightness(bg).enhance(rng.uniform(0.8, 1.15))
    canvas = bg.convert('RGBA')
    # Balanced sampling: prefer classes seen least so far.
    cls_ids = list(sprites)
    n = rng.randint(3, 14)
    picks = []
    for _ in range(n):
        cand = rng.sample(cls_ids, min(6, len(cls_ids)))
        c = min(cand, key=lambda k: counts.get(k, 0))
        counts[c] = counts.get(c, 0) + 1
        picks.append(c)
    items = []
    for c in picks:
        sp = Image.open(rng.choice(sprites[c])).convert('RGBA')
        s = rng.uniform(0.85, 1.15)
        sp = sp.resize((max(4, int(sp.width * s)), max(4, int(sp.height * s))), Image.BILINEAR)
        if rng.random() < 0.5: sp = sp.transpose(Image.FLIP_LEFT_RIGHT)
        x = rng.randint(10, max(11, W - sp.width - 10)); y = rng.randint(60, max(61, H - sp.height - 60))
        items.append((y + sp.height, c, sp, x, y))
    for e in rng.sample(extras, min(len(extras), rng.randint(0, 3))):   # unlabeled distractors
        sp = Image.open(e).convert('RGBA')
        canvas.alpha_composite(sp, (rng.randint(0, max(0, W - sp.width)), rng.randint(0, max(0, H - sp.height))))
    labels = []
    for _, c, sp, x, y in sorted(items, key=lambda t: t[0]):   # paint back to front
        canvas.alpha_composite(sp, (x, y))
        if bars and c not in spells and rng.random() < 0.7:   # a health bar above, as in real play (not a labelled class)
            b = Image.open(rng.choice(bars)).convert('RGBA')
            bx = x + (sp.width - b.width) // 2; by = y - b.height - 2
            if 0 <= bx and bx + b.width <= W and by >= 0: canvas.alpha_composite(b, (bx, by))
        a = sp.getchannel('A').getbbox()
        if not a: continue
        l, t, r, bt = x + a[0], y + a[1], x + a[2], y + a[3]
        labels.append((c, (l + r) / 2 / W, (t + bt) / 2 / H, (r - l) / W, (bt - t) / H))
    return canvas.convert('RGB'), labels


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--src', required=True, type=Path)
    ap.add_argument('--out', required=True, type=Path)
    ap.add_argument('--catalog', type=Path, default=Path(__file__).resolve().parents[2] / 'core/src/main/resources/royaladvisor/cards.json')
    ap.add_argument('--synthetic', type=int, default=8000)
    ap.add_argument('--val-videos', default='WTY_20240309,OYASSU_20230203_episodes')
    ap.add_argument('--seed', type=int, default=0)
    a = ap.parse_args()
    rng = random.Random(a.seed)
    cards = json.load(open(a.catalog))['cards']
    catalog = {c['key'] for c in cards}
    mapped = {card_of(u, catalog) for u in UNIT_LIST} - {None}
    classes = sorted(mapped)
    print(f'{len(classes)} classes; catalog cards without a dataset unit: {sorted(catalog - mapped)}')

    for s in ('train', 'val'):
        (a.out / 'images' / s).mkdir(parents=True, exist_ok=True); (a.out / 'labels' / s).mkdir(parents=True, exist_ok=True)
    val_videos = set(a.val_videos.split(','))

    def save(img, labels, split, name):
        img.save(a.out / 'images' / split / f'{name}.jpg', quality=90)
        with open(a.out / 'labels' / split / f'{name}.txt', 'w') as f:
            for c, cx, cy, w, h in labels: f.write(f'{c} {cx:.6f} {cy:.6f} {w:.6f} {h:.6f}\n')

    n_real = {'train': 0, 'val': 0}
    for i, (jpg, boxes, video) in enumerate(real_frames(a.src, classes, catalog)):
        split = 'val' if video in val_videos else 'train'
        img, boxes = letterbox_pad(Image.open(jpg).convert('RGB'), boxes)
        save(img, boxes, split, f'real_{i:05d}'); n_real[split] += 1

    seg = a.src / 'images/segment'
    sprites = load_sprites(a.src, classes, catalog)
    extras = sorted(glob.glob(str(seg / 'background-items/*.png')) + glob.glob(str(seg / 'emote/*.png')) +
                    glob.glob(str(seg / 'small-text/*.png')) + glob.glob(str(seg / 'elixir/*.png')))
    bars = sorted(glob.glob(str(seg / 'bar/*.png')))
    bg_files = sorted(glob.glob(str(seg / 'backgrounds/background*.jpg')))
    counts = {}
    spells = frozenset(classes.index(c['key']) for c in cards if c.get('type') == 'spell' and c['key'] in classes)
    for i in range(a.synthetic):
        img, labels = synth_frame(rng, bg_files, sprites, extras, bars, counts, spells)
        save(img, labels, 'train', f'syn_{i:05d}')

    (a.out / 'labels.txt').write_text('\n'.join(classes) + '\n')
    (a.out / 'data.yaml').write_text(
        f"path: {a.out}\ntrain: images/train\nval: images/val\nnames:\n" + ''.join(f"  {i}: {c}\n" for i, c in enumerate(classes)))
    print(f'real train {n_real["train"]}, real val {n_real["val"]}, synthetic {a.synthetic}, sprite classes {len(sprites)}')


if __name__ == '__main__':
    main()
