#!/usr/bin/env python3
"""Ubuntu Desk shell for PCs: a Liquid Glass menu bar, Dock, Spotlight, Apps, Mission Control,
Control Center and notifications, drawn with GTK 3 + cairo on X11.

Window, app, menu and notification data come from ud-agent.py (the same agent the Android app
uses) over its Unix socket $UD_SOCK_DIR/agent.sock. Glass:
  UD_GLASS=picom  the compositor (picom) blurs what is behind each shell window
  otherwise       each surface paints a blurred copy of the wallpaper behind it
"""
import calendar
import datetime
import json
import math
import os
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
import warnings

import gi

gi.require_version('Gtk', '3.0')
gi.require_version('Gdk', '3.0')
gi.require_version('GdkPixbuf', '2.0')
gi.require_version('Pango', '1.0')
gi.require_version('PangoCairo', '1.0')
from gi.repository import Gdk, GdkPixbuf, Gio, GLib, Gtk, Pango, PangoCairo  # noqa: E402
import cairo  # noqa: E402

try:
    gi.require_version('GdkX11', '3.0')
    from gi.repository import GdkX11  # noqa: E402
except (ValueError, ImportError):
    GdkX11 = None
try:
    gi.require_version('Keybinder', '3.0')
    from gi.repository import Keybinder  # noqa: E402
except (ValueError, ImportError):
    Keybinder = None

VERSION = '2.1'
SHARE = os.path.dirname(os.path.abspath(__file__))
HOME = os.path.expanduser('~')
CONF_DIR = os.path.join(GLib.get_user_config_dir(), 'ubuntudesk')
PREFS_FILE = os.path.join(CONF_DIR, 'shell.json')
SOCK = os.path.join(os.environ.get('UD_SOCK_DIR', os.path.join(GLib.get_user_runtime_dir(), 'ubuntudesk')), 'agent.sock')
PICOM = os.environ.get('UD_GLASS') == 'picom'
FONT = 'Inter, Cantarell, Ubuntu, Noto Sans, Sans'


def log(*a):
    print('[ud-shell]', *a, file=sys.stderr, flush=True)


# ================================================================ prefs
class Prefs:
    DEFAULTS = {
        'dark': False, 'glass': 0.35, 'autohide': False, 'magnify': True, 'dock_size': 52,
        'pins': None, 'dnd': False, 'wallpaper': '', 'welcomed': False,
    }

    def __init__(self):
        self.d = dict(self.DEFAULTS)
        try:
            self.d.update(json.load(open(PREFS_FILE)))
        except (OSError, ValueError):
            pass

    def __getitem__(self, k):
        return self.d.get(k, self.DEFAULTS.get(k))

    def __setitem__(self, k, v):
        self.d[k] = v
        try:
            os.makedirs(CONF_DIR, exist_ok=True)
            tmp = PREFS_FILE + '.tmp'
            json.dump(self.d, open(tmp, 'w'), indent=1)
            os.replace(tmp, PREFS_FILE)
        except OSError as e:
            log('prefs', e)


# ================================================================ motion
class Spring:
    """Critically-to-under damped spring; step() returns True while moving."""

    def __init__(self, v=0.0, stiffness=420.0, damping=0.86):
        self.v = self.target = float(v)
        self.vel = 0.0
        self.k = stiffness
        self.z = damping

    def to(self, t, snap=False):
        self.target = float(t)
        if snap:
            self.v = self.target
            self.vel = 0.0

    def moving(self):
        return abs(self.v - self.target) > 1e-3 or abs(self.vel) > 1e-3

    def step(self, dt):
        if not self.moving():
            self.v, self.vel = self.target, 0.0
            return False
        c = 2 * self.z * math.sqrt(self.k)
        n = max(1, int(dt / 0.004))
        h = dt / n
        for _ in range(n):
            a = -self.k * (self.v - self.target) - c * self.vel
            self.vel += a * h
            self.v += self.vel * h
        return True


def lerp(a, b, t):
    return a + (b - a) * t


def ease_out(t):
    t = max(0.0, min(1.0, t))
    return 1 - (1 - t) ** 3


# ================================================================ drawing
def rrect(cr, x, y, w, h, r):
    r = max(0.0, min(r, w / 2, h / 2))
    cr.new_sub_path()
    cr.arc(x + w - r, y + r, r, -math.pi / 2, 0)
    cr.arc(x + w - r, y + h - r, r, 0, math.pi / 2)
    cr.arc(x + r, y + h - r, r, math.pi / 2, math.pi)
    cr.arc(x + r, y + r, r, math.pi, 3 * math.pi / 2)
    cr.close_path()


def rounded_region(x, y, w, h, r):
    """A cairo.Region approximating a rounded rectangle (window shapes for the compositor)."""
    x, y, w, h = int(x), int(y), int(math.ceil(w)), int(math.ceil(h))
    r = int(min(r, w / 2, h / 2))
    rects = []
    if w <= 0 or h <= 0:
        return cairo.Region()
    for i in range(r):
        dy = r - i - 0.5
        inset = int(math.ceil(r - math.sqrt(max(0.0, r * r - dy * dy))))
        if w - 2 * inset > 0:
            rects.append(cairo.RectangleInt(x + inset, y + i, w - 2 * inset, 1))
            rects.append(cairo.RectangleInt(x + inset, y + h - 1 - i, w - 2 * inset, 1))
    if h - 2 * r > 0:
        rects.append(cairo.RectangleInt(x, y + r, w, h - 2 * r))
    return cairo.Region(rects)


_layout_cache = {}
_WEIGHTS = (100, 200, 300, 400, 500, 600, 700, 800, 900)  # Pango accepts only its enum values


def text_layout(cr, s, size, weight=400, maxw=None, lines=1):
    lay = PangoCairo.create_layout(cr)
    key = (size, weight)
    fd = _layout_cache.get(key)
    if fd is None:
        fd = Pango.FontDescription.from_string(FONT)
        fd.set_absolute_size(size * Pango.SCALE)
        fd.set_weight(Pango.Weight(min(_WEIGHTS, key=lambda w: abs(w - weight))))
        _layout_cache[key] = fd
    lay.set_font_description(fd)
    lay.set_text(s or '', -1)
    if maxw is not None:
        lay.set_width(int(max(1, maxw) * Pango.SCALE))
        lay.set_ellipsize(Pango.EllipsizeMode.END)
        if lines > 1:
            lay.set_wrap(Pango.WrapMode.WORD_CHAR)
            lay.set_height(-lines)
    return lay


def text_size(cr, s, size, weight=400):
    lay = text_layout(cr, s, size, weight)
    _, log_r = lay.get_pixel_extents()
    return log_r.width, log_r.height


def draw_text(cr, s, x, y, size, color, weight=400, maxw=None, align=0.0, lines=1, alpha=1.0, shadow=None):
    """Draws [s] with its top-left at (x, y) (align 0.5 = centred on x, 1 = right-aligned).
    Returns the drawn (width, height)."""
    lay = text_layout(cr, s, size, weight, maxw, lines)
    _, log_r = lay.get_pixel_extents()
    w = log_r.width
    if maxw is not None:
        w = min(w, maxw)
    tx = x - w * align
    if shadow:
        cr.move_to(tx, y + 1)
        cr.set_source_rgba(0, 0, 0, shadow * alpha)
        PangoCairo.show_layout(cr, lay)
    cr.move_to(tx, y)
    cr.set_source_rgba(color[0], color[1], color[2], (color[3] if len(color) > 3 else 1.0) * alpha)
    PangoCairo.show_layout(cr, lay)
    return w, log_r.height


def pixbuf_from_b64(b64):
    if not b64:
        return None
    try:
        import base64
        data = base64.b64decode(b64)
        loader = GdkPixbuf.PixbufLoader()
        loader.write(data)
        loader.close()
        return loader.get_pixbuf()
    except Exception:
        return None


_surf_cache = {}


def icon_surface(key, pixbuf, size, scale):
    """A cairo surface of [pixbuf] at [size] logical px (cached)."""
    if pixbuf is None:
        return None
    px = max(1, int(round(size * scale)))
    ck = (key, px)
    s = _surf_cache.get(ck)
    if s is None:
        if len(_surf_cache) > 600:
            _surf_cache.clear()
        pb = pixbuf.scale_simple(px, px, GdkPixbuf.InterpType.HYPER)
        s = Gdk.cairo_surface_create_from_pixbuf(pb, scale, None)
        _surf_cache[ck] = s
    return s


def paint_surface(cr, surf, x, y, alpha=1.0):
    if surf is None:
        return
    cr.set_source_surface(surf, x, y)
    cr.paint_with_alpha(alpha)


def theme_icon(name, size=128):
    theme = Gtk.IconTheme.get_default()
    for n in (name if isinstance(name, (list, tuple)) else [name]):
        try:
            pb = theme.load_icon(n, size, Gtk.IconLookupFlags.FORCE_SIZE)
            if pb:
                return pb
        except GLib.Error:
            pass
    return None


# ---------------------------------------------------------------- glyphs (drawn, no icon fonts)
def glyph(cr, name, cx, cy, s, color, alpha=1.0, width=None):
    cr.save()
    cr.new_path()
    cr.set_source_rgba(color[0], color[1], color[2], alpha)
    cr.set_line_width(width or max(1.4, s * 0.11))
    cr.set_line_cap(cairo.LINE_CAP_ROUND)
    cr.set_line_join(cairo.LINE_JOIN_ROUND)
    h = s / 2
    if name == 'logo':  # an orbit around a planet (original mark)
        cr.save()
        cr.translate(cx, cy)
        cr.rotate(-0.45)
        cr.scale(1, 0.42)
        cr.arc(0, 0, h * 1.05, 0, 2 * math.pi)
        cr.restore()
        cr.set_line_width(s * 0.1)
        cr.stroke()
        cr.arc(cx, cy, h * 0.52, 0, 2 * math.pi)
        cr.fill()
    elif name == 'search':
        cr.arc(cx - h * 0.18, cy - h * 0.18, h * 0.55, 0, 2 * math.pi)
        cr.stroke()
        cr.move_to(cx + h * 0.24, cy + h * 0.24)
        cr.line_to(cx + h * 0.8, cy + h * 0.8)
        cr.stroke()
    elif name == 'toggles':  # Control Center
        for i, dy in enumerate((-0.38, 0.38)):
            y = cy + dy * h
            rrect(cr, cx - h * 0.9, y - h * 0.3, h * 1.8, h * 0.6, h * 0.3)
            cr.stroke()
            kx = cx + (0.55 if i == 0 else -0.55) * h
            cr.arc(kx, y, h * 0.17, 0, 2 * math.pi)
            cr.fill()
    elif name == 'wifi':
        for i, r in enumerate((0.95, 0.62, 0.3)):
            cr.arc(cx, cy + h * 0.55, r * h * 1.05, -math.pi * 0.75, -math.pi * 0.25)
            cr.stroke()
        cr.arc(cx, cy + h * 0.55, h * 0.1, 0, 2 * math.pi)
        cr.fill()
    elif name == 'wifi-off':
        glyph(cr, 'wifi', cx, cy, s, color, alpha * 0.35, width)
        cr.move_to(cx - h * 0.8, cy - h * 0.7)
        cr.line_to(cx + h * 0.8, cy + h * 0.8)
        cr.stroke()
    elif name == 'bluetooth':
        cr.move_to(cx - h * 0.45, cy - h * 0.4)
        cr.line_to(cx + h * 0.4, cy + h * 0.38)
        cr.line_to(cx, cy + h * 0.8)
        cr.line_to(cx, cy - h * 0.8)
        cr.line_to(cx + h * 0.4, cy - h * 0.38)
        cr.line_to(cx - h * 0.45, cy + h * 0.4)
        cr.stroke()
    elif name == 'moon':
        cr.arc(cx, cy, h * 0.75, 0, 2 * math.pi)
        cr.fill()
        cr.set_operator(cairo.OPERATOR_CLEAR)
        cr.arc(cx + h * 0.42, cy - h * 0.3, h * 0.62, 0, 2 * math.pi)
        cr.fill()
        cr.set_operator(cairo.OPERATOR_OVER)
    elif name == 'sun':
        cr.arc(cx, cy, h * 0.36, 0, 2 * math.pi)
        cr.fill()
        for i in range(8):
            a = i * math.pi / 4
            cr.move_to(cx + math.cos(a) * h * 0.6, cy + math.sin(a) * h * 0.6)
            cr.line_to(cx + math.cos(a) * h * 0.85, cy + math.sin(a) * h * 0.85)
        cr.stroke()
    elif name == 'speaker':
        cr.move_to(cx - h * 0.8, cy - h * 0.28)
        cr.line_to(cx - h * 0.45, cy - h * 0.28)
        cr.line_to(cx, cy - h * 0.7)
        cr.line_to(cx, cy + h * 0.7)
        cr.line_to(cx - h * 0.45, cy + h * 0.28)
        cr.line_to(cx - h * 0.8, cy + h * 0.28)
        cr.close_path()
        cr.fill()
        cr.arc(cx + h * 0.05, cy, h * 0.45, -0.8, 0.8)
        cr.stroke()
        cr.arc(cx + h * 0.05, cy, h * 0.8, -0.8, 0.8)
        cr.stroke()
    elif name == 'drop':
        cr.move_to(cx, cy - h * 0.85)
        cr.curve_to(cx + h * 0.9, cy + h * 0.1, cx + h * 0.6, cy + h * 0.85, cx, cy + h * 0.85)
        cr.curve_to(cx - h * 0.6, cy + h * 0.85, cx - h * 0.9, cy + h * 0.1, cx, cy - h * 0.85)
        cr.fill()
    elif name == 'power':
        cr.arc(cx, cy + h * 0.08, h * 0.68, -math.pi * 0.32, math.pi * 1.32)
        cr.stroke()
        cr.move_to(cx, cy - h * 0.85)
        cr.line_to(cx, cy - h * 0.05)
        cr.stroke()
    elif name == 'restart':
        cr.arc(cx, cy, h * 0.68, -math.pi * 0.2, math.pi * 1.45)
        cr.stroke()
        ax, ay = cx + math.cos(-math.pi * 0.2) * h * 0.68, cy + math.sin(-math.pi * 0.2) * h * 0.68
        cr.move_to(ax - h * 0.42, ay - h * 0.05)
        cr.line_to(ax + h * 0.02, ay + h * 0.02)
        cr.line_to(ax + h * 0.05, ay - h * 0.45)
        cr.stroke()
    elif name == 'sleep':
        glyph(cr, 'moon', cx, cy, s * 0.9, color, alpha)
    elif name == 'logout':
        cr.move_to(cx - h * 0.1, cy - h * 0.75)
        cr.line_to(cx - h * 0.75, cy - h * 0.75)
        cr.line_to(cx - h * 0.75, cy + h * 0.75)
        cr.line_to(cx - h * 0.1, cy + h * 0.75)
        cr.stroke()
        cr.move_to(cx - h * 0.25, cy)
        cr.line_to(cx + h * 0.8, cy)
        cr.stroke()
        cr.move_to(cx + h * 0.45, cy - h * 0.35)
        cr.line_to(cx + h * 0.8, cy)
        cr.line_to(cx + h * 0.45, cy + h * 0.35)
        cr.stroke()
    elif name == 'camera':
        rrect(cr, cx - h * 0.85, cy - h * 0.5, h * 1.7, h * 1.2, h * 0.2)
        cr.stroke()
        cr.arc(cx, cy + h * 0.1, h * 0.32, 0, 2 * math.pi)
        cr.stroke()
    elif name == 'grid':
        for i in range(3):
            for j in range(3):
                rrect(cr, cx - h * 0.8 + i * h * 0.6, cy - h * 0.8 + j * h * 0.6, h * 0.42, h * 0.42, h * 0.1)
                cr.fill()
    elif name == 'windows':
        rrect(cr, cx - h * 0.85, cy - h * 0.55, h * 0.75, h * 1.1, h * 0.15)
        cr.stroke()
        rrect(cr, cx + h * 0.1, cy - h * 0.55, h * 0.75, h * 1.1, h * 0.15)
        cr.stroke()
    elif name == 'gear':
        cr.arc(cx, cy, h * 0.3, 0, 2 * math.pi)
        cr.stroke()
        for i in range(8):
            a = i * math.pi / 4
            cr.move_to(cx + math.cos(a) * h * 0.55, cy + math.sin(a) * h * 0.55)
            cr.line_to(cx + math.cos(a) * h * 0.85, cy + math.sin(a) * h * 0.85)
        cr.stroke()
    elif name == 'lock':
        rrect(cr, cx - h * 0.6, cy - h * 0.1, h * 1.2, h * 0.9, h * 0.15)
        cr.fill()
        cr.arc(cx, cy - h * 0.15, h * 0.38, math.pi, 2 * math.pi)
        cr.stroke()
    elif name == 'close':
        cr.move_to(cx - h * 0.5, cy - h * 0.5)
        cr.line_to(cx + h * 0.5, cy + h * 0.5)
        cr.move_to(cx + h * 0.5, cy - h * 0.5)
        cr.line_to(cx - h * 0.5, cy + h * 0.5)
        cr.stroke()
    elif name == 'chevron':
        cr.move_to(cx - h * 0.25, cy - h * 0.5)
        cr.line_to(cx + h * 0.25, cy)
        cr.line_to(cx - h * 0.25, cy + h * 0.5)
        cr.stroke()
    elif name == 'check':
        cr.move_to(cx - h * 0.55, cy)
        cr.line_to(cx - h * 0.15, cy + h * 0.45)
        cr.line_to(cx + h * 0.6, cy - h * 0.5)
        cr.stroke()
    elif name == 'calc':
        cr.move_to(cx - h * 0.6, cy - h * 0.3)
        cr.line_to(cx + h * 0.6, cy - h * 0.3)
        cr.move_to(cx - h * 0.6, cy + h * 0.3)
        cr.line_to(cx + h * 0.6, cy + h * 0.3)
        cr.stroke()
    elif name == 'globe':
        cr.arc(cx, cy, h * 0.8, 0, 2 * math.pi)
        cr.stroke()
        cr.save()
        cr.translate(cx, cy)
        cr.scale(0.45, 1)
        cr.arc(0, 0, h * 0.8, 0, 2 * math.pi)
        cr.restore()
        cr.stroke()
        cr.move_to(cx - h * 0.8, cy)
        cr.line_to(cx + h * 0.8, cy)
        cr.stroke()
    elif name == 'battery':
        pass
    cr.restore()


def draw_battery(cr, x, cy, level, charging, color, alpha=1.0):
    w, h = 22, 11
    cr.save()
    cr.set_line_width(1.1)
    cr.set_source_rgba(color[0], color[1], color[2], 0.55 * alpha)
    rrect(cr, x + 0.5, cy - h / 2 + 0.5, w, h, 3)
    cr.stroke()
    rrect(cr, x + w + 1.5, cy - 2, 1.6, 4, 0.8)
    cr.fill()
    fill = max(0.06, min(1.0, level))
    if level < 0.2 and not charging:
        cr.set_source_rgba(1, 0.27, 0.23, alpha)
    elif charging:
        cr.set_source_rgba(0.2, 0.78, 0.35, alpha)
    else:
        cr.set_source_rgba(color[0], color[1], color[2], alpha)
    rrect(cr, x + 2, cy - h / 2 + 2, (w - 3) * fill, h - 3, 1.8)
    cr.fill()
    cr.restore()


# ================================================================ theme + glass
class Theme:
    ACCENT = (0.04, 0.52, 1.0)
    RED = (1.0, 0.27, 0.23)
    GREEN = (0.2, 0.78, 0.35)

    def __init__(self, prefs):
        self.prefs = prefs

    @property
    def dark(self):
        return bool(self.prefs['dark'])

    @property
    def level(self):
        return float(self.prefs['glass'])

    def fg(self, a=1.0):
        return (0.96, 0.96, 0.97, a) if self.dark else (0.11, 0.11, 0.12, a)

    def fg2(self):
        return (0.92, 0.92, 0.96, 0.6) if self.dark else (0.24, 0.24, 0.26, 0.6)


class Glass:
    """Paints Liquid Glass surfaces: backdrop (or compositor blur), tint, sheen and a light rim."""

    TINT = {'panel': 0.50, 'bar': 0.22, 'control': 0.42, 'bubble': 0.62, 'key': 0.7, 'card': 0.55, 'frost': 0.18}

    def __init__(self, shell):
        self.shell = shell
        self.backdrop = None  # blurred wallpaper, small; mapped to the screen by self.k
        self.k = 1.0

    def set_wallpaper(self, pixbuf, sw, sh):
        if pixbuf is None:
            self.backdrop = None
            return
        bw = 192
        bh = max(2, int(bw * sh / max(1, sw)))
        # cover-fit the wallpaper into a small surface, then blur by down/up sampling twice
        surf = cairo.ImageSurface(cairo.FORMAT_ARGB32, bw, bh)
        cr = cairo.Context(surf)
        s = max(bw / pixbuf.get_width(), bh / pixbuf.get_height())
        cr.translate((bw - pixbuf.get_width() * s) / 2, (bh - pixbuf.get_height() * s) / 2)
        cr.scale(s, s)
        Gdk.cairo_set_source_pixbuf(cr, pixbuf, 0, 0)
        cr.get_source().set_filter(cairo.FILTER_GOOD)
        cr.paint()
        for factor in (6, 3):
            small = cairo.ImageSurface(cairo.FORMAT_ARGB32, max(1, bw // factor), max(1, bh // factor))
            c2 = cairo.Context(small)
            c2.scale(small.get_width() / bw, small.get_height() / bh)
            c2.set_source_surface(surf, 0, 0)
            c2.get_source().set_filter(cairo.FILTER_GOOD)
            c2.paint()
            out = cairo.ImageSurface(cairo.FORMAT_ARGB32, bw, bh)
            c3 = cairo.Context(out)
            c3.scale(bw / small.get_width(), bh / small.get_height())
            c3.set_source_surface(small, 0, 0)
            c3.get_source().set_filter(cairo.FILTER_BILINEAR)
            c3.paint()
            surf = out
        self.backdrop = surf
        self.k = sw / bw

    def paint_backdrop(self, cr, win, alpha=1.0):
        """Fills the current clip with the blurred wallpaper as seen at [win]'s screen position."""
        if PICOM or self.backdrop is None:
            return
        cr.save()
        cr.translate(-win.x0, -win.y0)
        cr.scale(self.k, self.k)
        cr.set_source_surface(self.backdrop, 0, 0)
        cr.get_source().set_filter(cairo.FILTER_BILINEAR)
        cr.paint_with_alpha(alpha)
        cr.restore()

    def shadow(self, cr, x, y, w, h, r, alpha=1.0, spread=14, dy=6):
        if PICOM:
            return
        steps = 7
        for i in range(steps):
            t = (i + 1) / steps
            e = spread * t
            cr.set_source_rgba(0, 0, 0, alpha * 0.045 * (1 - t) ** 1.3)
            rrect(cr, x - e, y - e + dy, w + 2 * e, h + 2 * e, r + e)
            cr.fill()

    def draw(self, cr, win, x, y, w, h, r, kind='panel', alpha=1.0, shadow=True, tint=None, highlight=0.0):
        th = self.shell.theme
        dark = th.dark
        if alpha <= 0.002 or w <= 0 or h <= 0:
            return
        cr.save()
        if shadow:
            self.shadow(cr, x, y, w, h, r, alpha)
        rrect(cr, x, y, w, h, r)
        cr.clip()
        self.paint_backdrop(cr, win, alpha)
        base = self.TINT.get(kind, 0.5)
        lvl = th.level
        if dark:
            a = min(0.92, base * 0.9 + 0.08 + lvl * 0.35)
            cr.set_source_rgba(0.11, 0.11, 0.13, a * alpha)
        else:
            a = min(0.94, base + lvl * 0.32)
            cr.set_source_rgba(1, 1, 1, a * alpha)
        cr.paint()
        if tint:
            cr.set_source_rgba(tint[0], tint[1], tint[2], (tint[3] if len(tint) > 3 else 0.85) * alpha)
            cr.paint()
        if highlight > 0:
            cr.set_source_rgba(1, 1, 1, (0.10 if dark else 0.28) * highlight * alpha)
            cr.paint()
        # sheen: light from above
        g = cairo.LinearGradient(0, y, 0, y + h * 0.6)
        g.add_color_stop_rgba(0, 1, 1, 1, (0.10 if dark else 0.34) * alpha)
        g.add_color_stop_rgba(1, 1, 1, 1, 0)
        cr.set_source(g)
        cr.paint()
        # refraction glow along the bottom edge
        g = cairo.LinearGradient(0, y + h * 0.7, 0, y + h)
        g.add_color_stop_rgba(0, 1, 1, 1, 0)
        g.add_color_stop_rgba(1, 1, 1, 1, (0.05 if dark else 0.16) * alpha)
        cr.set_source(g)
        cr.paint()
        cr.restore()
        # rim light
        cr.save()
        rrect(cr, x + 0.5, y + 0.5, w - 1, h - 1, max(0, r - 0.5))
        g = cairo.LinearGradient(0, y, 0, y + h)
        if dark:
            g.add_color_stop_rgba(0, 1, 1, 1, 0.30 * alpha)
            g.add_color_stop_rgba(0.5, 1, 1, 1, 0.07 * alpha)
            g.add_color_stop_rgba(1, 1, 1, 1, 0.18 * alpha)
        else:
            g.add_color_stop_rgba(0, 1, 1, 1, 0.95 * alpha)
            g.add_color_stop_rgba(0.5, 1, 1, 1, 0.35 * alpha)
            g.add_color_stop_rgba(1, 1, 1, 1, 0.70 * alpha)
        cr.set_source(g)
        cr.set_line_width(1.0)
        cr.stroke()
        if not dark:
            rrect(cr, x - 0.5, y - 0.5, w + 1, h + 1, r + 0.5)
            cr.set_source_rgba(0, 0, 0, 0.07 * alpha)
            cr.stroke()
        cr.restore()


# ================================================================ calculator + search
class Calc:
    FUNCS = {'sqrt': math.sqrt, 'sin': math.sin, 'cos': math.cos, 'tan': math.tan, 'ln': math.log,
             'log': math.log10, 'abs': abs, 'exp': math.exp, 'round': round, 'floor': math.floor, 'ceil': math.ceil}

    @classmethod
    def eval(cls, q):
        s = q.strip().rstrip('=').strip().replace('×', '*').replace('÷', '/').replace('−', '-').replace(',', '.')
        if not s or not re.search(r'[-+*/%^()a-z]', s) or re.fullmatch(r'[-+]?\d+(\.\d+)?', s):
            return None
        if not re.fullmatch(r'[\d.\s+\-*/%^()a-z]+', s):
            return None
        p = cls._P(s)
        try:
            v = p.expr()
            p.ws()
            if p.i != len(s):
                return None
            if isinstance(v, complex) or v != v or v in (float('inf'), float('-inf')):
                return None
            return float(v)
        except (ValueError, ZeroDivisionError, OverflowError, IndexError, TypeError):
            return None

    @staticmethod
    def fmt(v):
        if abs(v - round(v)) < 1e-9 and abs(v) < 1e15:
            return '{:,}'.format(int(round(v)))
        return ('%.10g' % v)

    class _P:
        def __init__(self, s):
            self.s = s
            self.i = 0

        def ws(self):
            while self.i < len(self.s) and self.s[self.i] == ' ':
                self.i += 1

        def peek(self):
            self.ws()
            return self.s[self.i] if self.i < len(self.s) else ''

        def expr(self):
            v = self.term()
            while self.peek() in ('+', '-') and self.peek():
                op = self.s[self.i]
                self.i += 1
                r = self.term()
                v = v + r if op == '+' else v - r
            return v

        def term(self):
            v = self.power()
            while self.peek() in ('*', '/', '%') and self.peek():
                op = self.s[self.i]
                self.i += 1
                if op == '%':
                    nxt = self.peek()
                    if nxt and (nxt.isdigit() or nxt in '(.' or nxt.isalpha()):
                        v = math.fmod(v, self.power())
                    else:
                        v = v / 100.0
                    continue
                r = self.power()
                v = v * r if op == '*' else v / r
            return v

        def power(self):
            v = self.unary()
            if self.peek() == '^':
                self.i += 1
                v = v ** self.power()
            return v

        def unary(self):
            c = self.peek()
            if c == '-':
                self.i += 1
                return -self.unary()
            if c == '+':
                self.i += 1
                return self.unary()
            return self.atom()

        def atom(self):
            c = self.peek()
            if c == '(':
                self.i += 1
                v = self.expr()
                if self.peek() != ')':
                    raise ValueError('paren')
                self.i += 1
                return v
            m = re.match(r'\d+\.?\d*|\.\d+', self.s[self.i:])
            if m:
                self.i += len(m.group(0))
                return float(m.group(0))
            m = re.match(r'[a-z]+', self.s[self.i:])
            if m:
                name = m.group(0)
                self.i += len(name)
                if name == 'pi':
                    return math.pi
                if name == 'e':
                    return math.e
                f = Calc.FUNCS.get(name)
                if f is None:
                    raise ValueError(name)
                return float(f(self.atom()))
            raise ValueError('atom')


def score(name, extra, q):
    """Fuzzy match score for search (0 = no match)."""
    n = name.lower()
    q = q.lower().strip()
    if not q:
        return 0
    if n == q:
        return 100
    if n.startswith(q):
        return 90 - min(20, len(n) - len(q)) * 0.3
    words = re.split(r'[\s\-_.]+', n)
    if any(w.startswith(q) for w in words):
        return 75
    initials = ''.join(w[:1] for w in words if w)
    if initials.startswith(q) and len(q) >= 2:
        return 70
    if q in n:
        return 60
    ex = (extra or '').lower()
    if q in ex:
        return 40
    # subsequence
    it = iter(n)
    if len(q) >= 3 and all(ch in it for ch in q):
        return 25
    return 0


# ================================================================ system helpers
def which(*names):
    for n in names:
        p = shutil.which(n)
        if p:
            return p
    return None


def run(cmd, timeout=3):
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
        return r.returncode, r.stdout
    except (OSError, subprocess.TimeoutExpired):
        return -1, ''


def spawn(cmd):
    try:
        subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                         start_new_session=True)
        return True
    except OSError as e:
        log('spawn', cmd, e)
        return False


class System:
    """Wi-Fi, Bluetooth, battery, volume and brightness, polled on a worker thread."""

    def __init__(self, on_change):
        self.on_change = on_change
        self.wifi_on = None
        self.ssid = ''
        self.wifi_signal = 0
        self.wired = False
        self.bt_on = None
        self.battery = None  # (level 0..1, charging)
        self.volume = None  # 0..1
        self.muted = False
        self.brightness = None  # 0..1
        self.networks = []
        self._lock = threading.Lock()
        self.poll()
        GLib.timeout_add_seconds(8, self._tick)

    def _tick(self):
        self.poll()
        return True

    def poll(self):
        threading.Thread(target=self._poll, daemon=True).start()

    def _poll(self):
        with self._lock:
            if which('nmcli'):
                rc, out = run(['nmcli', '-t', '-f', 'WIFI', 'general'])
                self.wifi_on = out.strip() == 'enabled' if rc == 0 else None
                rc, out = run(['nmcli', '-t', '-f', 'TYPE,STATE,CONNECTION', 'device'])
                self.wired = any(l.startswith('ethernet:connected') for l in out.splitlines())
                rc, out = run(['nmcli', '-t', '-f', 'ACTIVE,SSID,SIGNAL', 'device', 'wifi'], timeout=4)
                self.ssid, self.wifi_signal = '', 0
                for line in out.splitlines():
                    parts = line.split(':')
                    if len(parts) >= 3 and parts[0] == 'yes':
                        self.ssid = parts[1].replace('\\:', ':')
                        self.wifi_signal = int(parts[2] or 0)
            if which('bluetoothctl'):
                rc, out = run(['bluetoothctl', 'show'], timeout=2)
                self.bt_on = ('Powered: yes' in out) if rc == 0 and 'Controller' in out else None
            bat = None
            base = '/sys/class/power_supply'
            try:
                for d in sorted(os.listdir(base)):
                    if d.startswith('BAT'):
                        cap = int(open(os.path.join(base, d, 'capacity')).read().strip())
                        st = open(os.path.join(base, d, 'status')).read().strip()
                        bat = (cap / 100.0, st in ('Charging', 'Full'))
                        break
            except (OSError, ValueError):
                pass
            self.battery = bat
            if which('wpctl'):
                rc, out = run(['wpctl', 'get-volume', '@DEFAULT_AUDIO_SINK@'])
                m = re.search(r'Volume:\s*([\d.]+)', out)
                if rc == 0 and m:
                    self.volume = min(1.0, float(m.group(1)))
                    self.muted = 'MUTED' in out
            elif which('pactl'):
                rc, out = run(['pactl', 'get-sink-volume', '@DEFAULT_SINK@'])
                m = re.search(r'(\d+)%', out)
                if rc == 0 and m:
                    self.volume = min(1.0, int(m.group(1)) / 100.0)
            if which('brightnessctl'):
                rc, out = run(['brightnessctl', '-m'])
                m = re.search(r',(\d+)%,', out)
                if rc == 0 and m:
                    self.brightness = int(m.group(1)) / 100.0
        GLib.idle_add(self.on_change)

    def scan_networks(self, done):
        def work():
            rc, out = run(['nmcli', '-t', '-f', 'IN-USE,SSID,SIGNAL,SECURITY', 'device', 'wifi', 'list', '--rescan', 'auto'], timeout=8)
            nets, seen = [], set()
            for line in out.splitlines():
                parts = re.split(r'(?<!\\):', line)
                if len(parts) < 4 or not parts[1] or parts[1] in seen:
                    continue
                seen.add(parts[1])
                nets.append({'ssid': parts[1].replace('\\:', ':'), 'signal': int(parts[2] or 0),
                             'secure': bool(parts[3].strip()), 'active': parts[0] == '*'})
            nets.sort(key=lambda n: (not n['active'], -n['signal']))
            self.networks = nets[:8]
            GLib.idle_add(done)
        threading.Thread(target=work, daemon=True).start()

    def set_wifi(self, on):
        spawn(['nmcli', 'radio', 'wifi', 'on' if on else 'off'])
        self.wifi_on = on
        GLib.timeout_add(1500, lambda: (self.poll(), False)[1])

    def connect_wifi(self, ssid):
        # NetworkManager asks the session's secret agent (nm-applet) for a password when needed
        spawn(['nmcli', 'device', 'wifi', 'connect', ssid])
        GLib.timeout_add(4000, lambda: (self.poll(), False)[1])

    def set_bt(self, on):
        spawn(['bluetoothctl', 'power', 'on' if on else 'off'])
        self.bt_on = on

    def set_volume(self, v):
        self.volume = v
        if which('wpctl'):
            spawn(['wpctl', 'set-volume', '@DEFAULT_AUDIO_SINK@', '%.2f' % v])
        elif which('pactl'):
            spawn(['pactl', 'set-sink-volume', '@DEFAULT_SINK@', '%d%%' % int(v * 100)])

    def set_brightness(self, v):
        self.brightness = v
        spawn(['brightnessctl', 'set', '%d%%' % max(1, int(v * 100))])


# ================================================================ agent link
class AgentLink:
    def __init__(self, shell):
        self.shell = shell
        self.sock = None
        self.buf = b''
        self.watch = None
        self.connected = False
        GLib.timeout_add(200, self._try)

    def _try(self):
        try:
            s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            s.connect(SOCK)
        except OSError:
            return True  # retry
        self.sock = s
        self.buf = b''
        self.connected = True
        self.watch = GLib.io_add_watch(s.fileno(), GLib.PRIORITY_DEFAULT, GLib.IO_IN | GLib.IO_HUP | GLib.IO_ERR, self._read)
        log('agent connected')
        self.shell.on_agent_connected()
        return False

    def _read(self, fd, cond):
        try:
            data = self.sock.recv(1 << 20)
        except OSError:
            data = b''
        if not data:
            self._lost()
            return False
        self.buf += data
        while b'\n' in self.buf:
            line, self.buf = self.buf.split(b'\n', 1)
            if not line.strip():
                continue
            try:
                m = json.loads(line)
            except ValueError:
                continue
            try:
                self.shell.on_event(m)
            except Exception as e:  # a bad event must not kill the shell
                import traceback
                traceback.print_exc()
                log('event error', m.get('ev'), e)
        return True

    def _lost(self):
        log('agent connection lost; reconnecting')
        self.connected = False
        try:
            self.sock.close()
        except OSError:
            pass
        self.sock = None
        GLib.timeout_add(500, self._try)

    def cmd(self, cmd, **kw):
        if not self.sock:
            return
        kw['cmd'] = cmd
        try:
            self.sock.sendall((json.dumps(kw) + '\n').encode())
        except OSError:
            pass


# ================================================================ base window
class ShellWindow(Gtk.Window):
    """A transparent, custom-drawn window. kind: 'dock' (WM-managed, never focused),
    'popup' (override-redirect; grabs input while open) or 'desktop'."""

    def __init__(self, shell, kind):
        super().__init__(type=Gtk.WindowType.POPUP if kind == 'popup' else Gtk.WindowType.TOPLEVEL)
        self.shell = shell
        self.kind = kind
        self.x0 = self.y0 = 0
        self.w0 = self.h0 = 1
        self._tick = None
        self._last = 0.0
        self.grabbed = False
        vis = self.get_screen().get_rgba_visual()
        if vis is not None:
            self.set_visual(vis)
        self.set_app_paintable(True)
        self.set_decorated(False)
        self.set_title('ud-' + type(self).__name__.lower())  # picom rules match these names
        self.set_skip_taskbar_hint(True)
        self.set_skip_pager_hint(True)
        try:
            with warnings.catch_warnings():
                warnings.simplefilter('ignore')
                self.set_wmclass('ud-shell', 'Ud-shell')
        except Exception:
            pass
        if kind == 'dock':
            self.set_type_hint(Gdk.WindowTypeHint.DOCK)
            self.set_keep_above(True)
            self.set_accept_focus(False)
            self.stick()
        elif kind == 'desktop':
            self.set_type_hint(Gdk.WindowTypeHint.DESKTOP)
            self.set_keep_below(True)
            self.set_accept_focus(False)
            self.stick()
        self.add_events(Gdk.EventMask.BUTTON_PRESS_MASK | Gdk.EventMask.BUTTON_RELEASE_MASK |
                        Gdk.EventMask.POINTER_MOTION_MASK | Gdk.EventMask.SCROLL_MASK |
                        Gdk.EventMask.SMOOTH_SCROLL_MASK | Gdk.EventMask.LEAVE_NOTIFY_MASK |
                        Gdk.EventMask.ENTER_NOTIFY_MASK | Gdk.EventMask.KEY_PRESS_MASK |
                        Gdk.EventMask.KEY_RELEASE_MASK)
        self._shape = None
        self._input = None
        self.connect('map-event', self._on_map)
        self.connect('draw', self._on_draw)
        self.connect('button-press-event', lambda w, e: self.on_press(e) or True)
        self.connect('button-release-event', lambda w, e: self.on_release(e) or True)
        self.connect('motion-notify-event', lambda w, e: self.on_motion(e) or True)
        self.connect('leave-notify-event', lambda w, e: self.on_leave(e) or True)
        self.connect('enter-notify-event', lambda w, e: self.on_enter(e) or True)
        self.connect('scroll-event', lambda w, e: self.on_scroll(e) or True)
        self.connect('key-press-event', lambda w, e: self.on_key(e) or True)

    # geometry ------------------------------------------------------------
    def place(self, x, y, w, h):
        x, y, w, h = int(x), int(y), int(max(1, w)), int(max(1, h))
        self.x0, self.y0, self.w0, self.h0 = x, y, w, h
        self.move(x, y)
        self.set_size_request(w, h)
        self.resize(w, h)

    def set_shape(self, region):
        """Window shape for the compositor (blur and shadow follow it). Only with picom.
        Kept and applied again whenever the window is mapped."""
        self._shape = region
        if PICOM and self.get_window() is not None and self.get_mapped():
            try:
                self.shape_combine_region(region)
            except Exception:
                pass

    def set_input(self, region):
        self._input = region
        if self.get_window() is not None and self.get_mapped():
            try:
                self.input_shape_combine_region(region)
            except Exception:
                pass

    def _on_map(self, *_):
        # picom shows a window mapped after it started only once the window gets a shape event,
        # so every shell window sets its shape on map (the whole window when it has none)
        if PICOM:
            r = self._shape if self._shape is not None else cairo.Region(cairo.RectangleInt(0, 0, self.w0, self.h0))
            try:
                self.shape_combine_region(r)
            except Exception:
                pass
        if self._input is not None:
            try:
                self.input_shape_combine_region(self._input)
            except Exception:
                pass
        self.queue_draw()
        return False

    @property
    def scale(self):
        return self.get_scale_factor() or 1

    # animation -----------------------------------------------------------
    def animate(self):
        if self._tick is None:
            self._last = 0.0
            self._tick = self.add_tick_callback(self._on_tick)
        self.queue_draw()

    def _on_tick(self, widget, clock):
        t = clock.get_frame_time() / 1e6
        dt = 1 / 60 if self._last == 0.0 else max(0.0005, min(0.05, t - self._last))
        self._last = t
        moving = self.step(dt)
        self.queue_draw()
        if not moving:
            self._tick = None
            return False
        return True

    def step(self, dt):
        return False

    # grab (popups) ---------------------------------------------------------
    def grab(self, tries=12):
        gw = self.get_window()
        if gw is None or not gw.is_viewable():
            if tries > 0:
                GLib.timeout_add(30, lambda: (self.grab(tries - 1), False)[1])
            return
        seat = Gdk.Display.get_default().get_default_seat()
        try:
            st = seat.grab(gw, Gdk.SeatCapabilities.ALL, True, None, None, None, None)
        except TypeError:
            st = seat.grab(gw, Gdk.SeatCapabilities.ALL, True, None, None, None)
        if st == Gdk.GrabStatus.SUCCESS:
            self.grabbed = True
        elif tries > 0:
            GLib.timeout_add(40, lambda: (self.grab(tries - 1), False)[1])

    def ungrab(self):
        if self.grabbed:
            Gdk.Display.get_default().get_default_seat().ungrab()
            self.grabbed = False

    def outside(self, e):
        return e.x < 0 or e.y < 0 or e.x >= self.w0 or e.y >= self.h0

    # drawing -------------------------------------------------------------
    def _on_draw(self, widget, cr):
        cr.set_operator(cairo.OPERATOR_SOURCE)
        cr.set_source_rgba(0, 0, 0, 0)
        cr.paint()
        cr.set_operator(cairo.OPERATOR_OVER)
        try:
            self.paint(cr)
        except Exception:
            import traceback
            traceback.print_exc()
        return True

    def paint(self, cr):
        pass

    # events (override) -----------------------------------------------------
    def on_press(self, e): pass
    def on_release(self, e): pass
    def on_motion(self, e): pass
    def on_leave(self, e): pass
    def on_enter(self, e): pass
    def on_scroll(self, e): pass
    def on_key(self, e): pass


# ================================================================ text query (Spotlight, Apps search)
class TextQuery:
    """One line of text typed into a popup that holds the keyboard grab (IME-aware)."""

    def __init__(self, win, changed):
        self.text = ''
        self.changed = changed
        self.win = win
        self.im = Gtk.IMMulticontext()
        self.im.connect('commit', self._commit)
        self.caret_t = time.monotonic()

    def focus(self):
        gw = self.win.get_window()
        if gw is not None:
            self.im.set_client_window(gw)
            self.im.focus_in()

    def blur(self):
        self.im.focus_out()
        self.im.reset()

    def _commit(self, im, s):
        self.set(self.text + s)

    def set(self, s):
        self.text = s
        self.caret_t = time.monotonic()
        self.changed()

    def key(self, e):
        """Returns True when the key edited the text."""
        if self.im.filter_keypress(e):
            return True
        k = e.keyval
        ctrl = e.state & Gdk.ModifierType.CONTROL_MASK
        if k == Gdk.KEY_BackSpace:
            if ctrl:
                self.set(re.sub(r'\S*\s*$', '', self.text))
            else:
                self.set(self.text[:-1])
            return True
        if ctrl and k in (Gdk.KEY_v, Gdk.KEY_V):
            cb = Gtk.Clipboard.get(Gdk.SELECTION_CLIPBOARD)
            t = cb.wait_for_text()
            if t:
                self.set(self.text + t.replace('\n', ' '))
            return True
        if ctrl and k in (Gdk.KEY_a, Gdk.KEY_u):
            self.set('')
            return True
        return False

    def caret_on(self):
        return int((time.monotonic() - self.caret_t) / 0.53) % 2 == 0


# ================================================================ popup menu
class MenuItem:
    def __init__(self, label='', action=None, shortcut='', enabled=True, checked=None, submenu=None,
                 separator=False, icon=None, danger=False, header=False, agent_id=None):
        self.label = label
        self.action = action
        self.shortcut = shortcut
        self.enabled = enabled
        self.checked = checked
        self.submenu = submenu  # list or callable returning a list
        self.separator = separator
        self.icon = icon
        self.danger = danger
        self.header = header
        self.agent_id = agent_id


SEP = MenuItem(separator=True)


class Menu(ShellWindow):
    ROW = 24
    PAD = 6

    def __init__(self, shell, items, x, y, parent=None, on_close=None, min_w=200, anchor_up=False):
        super().__init__(shell, 'popup')
        self.items = items
        self.parent = parent
        self.child = None
        self.on_close = on_close
        self.hover = -1
        self.t = Spring(0.0, 520, 0.9)
        self.closing = False
        self.anchor = (x, y, anchor_up)
        self.min_w = min_w
        self._sub_timer = None
        self.layout()
        self.show_all()
        self.t.to(1.0)
        self.animate()
        if parent is None:
            self.grab()

    def layout(self):
        tmp = cairo.ImageSurface(cairo.FORMAT_ARGB32, 1, 1)
        cr = cairo.Context(tmp)
        w = self.min_w
        h = self.PAD * 2
        self.rows = []
        for it in self.items:
            if it.separator:
                self.rows.append((h, 9))
                h += 9
                continue
            lw = text_size(cr, it.label, 13.5, 600 if it.header else 400)[0]
            sw = text_size(cr, it.shortcut, 12.5)[0] if it.shortcut else 0
            w = max(w, 28 + lw + (24 + sw if sw else 0) + (18 if it.submenu else 0) + 18)
            self.rows.append((h, self.ROW))
            h += self.ROW
        w = min(w, 460)
        x, y, up = self.anchor
        mon = self.shell.monitor
        if up:
            y = y - h
        if x + w > mon.x + mon.width - 6:
            x = (self.parent.x0 - w + 6) if self.parent else mon.x + mon.width - w - 6
        y = max(mon.y + 4, min(y, mon.y + mon.height - h - 6))
        m = 24  # room for the shadow
        self.margin = m
        self.mw, self.mh = w, h
        self.place(x - m, y - m, w + 2 * m, h + 2 * m)
        self.set_shape(rounded_region(m, m, w, h, 11))

    def set_items(self, items):
        """New items for an open menu (the app sent fresh ones)."""
        src = self.child.src if self.child is not None else None
        if self.child is not None:
            self.child._close_chain()
            self.child = None
        self.items = items
        self.hover = -1 if self.hover >= len(items) else self.hover
        self.layout()
        self.queue_draw()
        if src is not None and src < len(items) and items[src].submenu:
            self.open_sub(src)

    def step(self, dt):
        moving = self.t.step(dt)
        if self.closing and self.t.v <= 0.02:
            self.destroy()
            return False
        return moving

    def paint(self, cr):
        th = self.shell.theme
        v = max(0.0, min(1.0, self.t.v))
        m = self.margin
        cr.save()
        # unfold from the top
        cr.translate(m + self.mw / 2, m)
        cr.scale(0.97 + 0.03 * v, 0.94 + 0.06 * v)
        cr.translate(-(m + self.mw / 2), -m)
        self.shell.glass.draw(cr, self, m, m, self.mw, self.mh, 11, 'panel', alpha=v)
        for i, it in enumerate(self.items):
            ry, rh = self.rows[i]
            y = m + ry
            if it.separator:
                cr.set_source_rgba(*th.fg(0.12 * v))
                cr.rectangle(m + 12, y + 4, self.mw - 24, 1)
                cr.fill()
                continue
            enabled = it.enabled and (it.action is not None or it.submenu or it.agent_id is not None) and not it.header
            hot = i == self.hover and enabled
            if hot:
                cr.set_source_rgba(*Theme.ACCENT, 0.92 * v)
                rrect(cr, m + 5, y, self.mw - 10, rh, 6)
                cr.fill()
            col = (1, 1, 1) if hot else (Theme.RED if it.danger else th.fg()[:3])
            a = v * (1.0 if enabled or it.header else 0.35)
            if it.header:
                a = v * 0.55
            if it.checked:
                glyph(cr, 'check', m + 15, y + rh / 2, 11, col, a, 1.6)
            x = m + 26
            if it.icon is not None:
                paint_surface(cr, icon_surface(('m', id(it.icon)), it.icon, 16, self.scale), x, y + 4, a)
                x += 22
            draw_text(cr, it.label, x, y + 4, 13.5, col, 600 if it.header else 400,
                      maxw=self.mw - (x - m) - 30 - (text_size(cr, it.shortcut, 12.5)[0] if it.shortcut else 0), alpha=a)
            if it.shortcut:
                draw_text(cr, it.shortcut, m + self.mw - 14, y + 5, 12.5, col, alpha=a * (0.9 if hot else 0.55), align=1.0)
            if it.submenu:
                glyph(cr, 'chevron', m + self.mw - 14, y + rh / 2, 12, col, a, 1.6)
        cr.restore()

    def row_at(self, x, y):
        m = self.margin
        for i, (ry, rh) in enumerate(self.rows):
            if m <= x <= m + self.mw and m + ry <= y < m + ry + rh and not self.items[i].separator:
                return i
        return -1

    def root(self):
        r = self
        while r.parent is not None:
            r = r.parent
        return r

    def deepest(self):
        d = self
        while d.child is not None:
            d = d.child
        return d

    def close_all(self, then=None):
        r = self.root()
        r.ungrab()
        r._close_chain()
        if then:
            GLib.idle_add(lambda: (then(), False)[1])

    def _close_chain(self):
        if self.child:
            self.child._close_chain()
            self.child = None
        if not self.closing:
            self.closing = True
            self.t.to(0.0)
            self.t.k = 900
            self.animate()
            if self.on_close:
                self.on_close()

    def open_sub(self, i):
        it = self.items[i]
        if self.child is not None:
            if self.child.src == i:
                return
            self.child._close_chain()
            self.child = None
        if not it.submenu or not it.enabled:
            return
        items = it.submenu() if callable(it.submenu) else it.submenu
        if not items:
            return
        ry, rh = self.rows[i]
        c = Menu(self.shell, items, self.x0 + self.margin + self.mw - 4, self.y0 + self.margin + ry - Menu.PAD, parent=self)
        c.src = i
        self.child = c

    def activate(self, i):
        if i < 0:
            return
        it = self.items[i]
        if it.separator or not it.enabled or it.header:
            return
        if it.submenu:
            self.open_sub(i)
            return
        act = it.action
        self.close_all(act)

    def on_motion(self, e):
        i = self.row_at(e.x, e.y)
        if i != self.hover:
            self.hover = i
            self.queue_draw()
            if self._sub_timer:
                GLib.source_remove(self._sub_timer)
                self._sub_timer = None
            if i >= 0:
                self._sub_timer = GLib.timeout_add(140, self._hover_sub, i)
        # the menu bar can switch menus while one is open
        r = self.root()
        if r is self:
            self.shell.menubar.menu_motion(e.x_root, e.y_root)

    def _hover_sub(self, i):
        self._sub_timer = None
        if self.hover == i and not self.closing:
            if self.items[i].submenu:
                self.open_sub(i)
            elif self.child is not None:
                self.child._close_chain()
                self.child = None
        return False

    def on_press(self, e):
        if self.parent is None and self.grabbed:
            # clicks outside every menu of the chain close it
            d = self
            inside = False
            while d is not None:
                lx, ly = e.x_root - d.x0, e.y_root - d.y0
                if d.margin <= lx <= d.margin + d.mw and d.margin <= ly <= d.margin + d.mh:
                    inside = True
                    break
                d = d.child
            if not inside:
                if self.shell.menubar.title_at_root(e.x_root, e.y_root) is not None:
                    self.shell.menubar.menu_press(e.x_root, e.y_root)
                else:
                    self.close_all()
                return

    def on_release(self, e):
        # the release goes to the window holding the grab; find the menu under the pointer
        d = self.root()
        while d is not None:
            lx, ly = e.x_root - d.x0, e.y_root - d.y0
            i = d.row_at(lx, ly)
            if i >= 0:
                if e.button in (1, 3):
                    d.activate(i)
                return
            d = d.child

    def on_key(self, e):
        d = self.deepest()
        k = e.keyval
        sel = [i for i, it in enumerate(d.items) if not it.separator and it.enabled and not it.header]
        if k == Gdk.KEY_Escape:
            if d.parent is not None:
                p = d.parent
                d._close_chain()
                p.child = None
            else:
                self.close_all()
        elif k in (Gdk.KEY_Down, Gdk.KEY_Up) and sel:
            if d.hover not in sel:
                d.hover = sel[0] if k == Gdk.KEY_Down else sel[-1]
            else:
                j = sel.index(d.hover) + (1 if k == Gdk.KEY_Down else -1)
                d.hover = sel[j % len(sel)]
            d.queue_draw()
        elif k == Gdk.KEY_Right:
            if d.hover >= 0 and d.items[d.hover].submenu:
                d.open_sub(d.hover)
                if d.child:
                    d.child.hover = next((i for i, it in enumerate(d.child.items) if not it.separator), -1)
            elif d.parent is None:
                self.shell.menubar.menu_step(1)
        elif k == Gdk.KEY_Left:
            if d.parent is not None:
                p = d.parent
                d._close_chain()
                p.child = None
            else:
                self.shell.menubar.menu_step(-1)
        elif k in (Gdk.KEY_Return, Gdk.KEY_KP_Enter, Gdk.KEY_space):
            d.activate(d.hover)
        else:
            # type-to-select
            ch = chr(Gdk.keyval_to_unicode(k)).lower() if Gdk.keyval_to_unicode(k) else ''
            if ch.strip():
                for i in sel:
                    if d.items[i].label.lower().startswith(ch):
                        d.hover = i
                        d.queue_draw()
                        break

    def destroy(self):
        self.ungrab()
        super().destroy()


# ================================================================ desktop (wallpaper)
class Desktop(ShellWindow):
    def __init__(self, shell):
        super().__init__(shell, 'desktop')
        self.pix = None
        self.old = None
        self.fade = Spring(1.0, 200, 1.0)
        mon = shell.monitor
        self.place(mon.x, mon.y, mon.width, mon.height)
        self.show_all()

    def set_wallpaper(self, pixbuf):
        self.old = self.pix
        self.pix = pixbuf
        self.fade.to(0.0, snap=True)
        self.fade.to(1.0)
        self.animate()

    def step(self, dt):
        return self.fade.step(dt)

    def _paint_pix(self, cr, pb, alpha):
        if pb is None:
            return
        w, h = self.w0, self.h0
        s = max(w / pb.get_width(), h / pb.get_height())
        cr.save()
        cr.translate((w - pb.get_width() * s) / 2, (h - pb.get_height() * s) / 2)
        cr.scale(s, s)
        Gdk.cairo_set_source_pixbuf(cr, pb, 0, 0)
        cr.get_source().set_filter(cairo.FILTER_GOOD)
        cr.paint_with_alpha(alpha)
        cr.restore()

    def paint(self, cr):
        cr.set_source_rgb(0.55, 0.54, 0.58)
        cr.paint()
        v = max(0.0, min(1.0, self.fade.v))
        if v < 1.0:
            self._paint_pix(cr, self.old, 1.0)
        self._paint_pix(cr, self.pix, v)

    def on_press(self, e):
        self.shell.close_overlays()
        if e.button == 3:
            self.shell.desktop_menu(e.x_root, e.y_root)


# ================================================================ menu bar
class MenuBar(ShellWindow):
    H = 28

    def __init__(self, shell):
        super().__init__(shell, 'dock')
        mon = shell.monitor
        self.place(mon.x, mon.y, mon.width, self.H)
        self.titles = []  # (x, w, key)
        self.status = []  # (x, w, key)
        self.hot = None
        self.open_key = None
        self.menu = None
        self.show_all()
        GLib.timeout_add_seconds(1, self._clock)
        self.set_shape(cairo.Region(cairo.RectangleInt(0, 0, mon.width, self.H)))

    def _clock(self):
        self.queue_draw()
        return True

    # model -----------------------------------------------------------------
    def menus(self):
        """Top-level menus: [(key, title, items-provider)]."""
        sh = self.shell
        out = [('logo', '', sh.logo_menu_items)]
        app = sh.app_name or 'Desktop'
        out.append(('app', app, sh.app_menu_items))
        tops = [it for it in (sh.menu_items or []) if it.get('visible', True) and it.get('label')]
        names = set()
        for it in tops:
            names.add(it['label'].lower())
            out.append(('m%d' % it['id'], it['label'], (lambda it=it: sh.agent_menu_items(it))))
        if not tops:
            if sh.active_xid == 0:
                out.append(('file', 'File', sh.finder_file_items))
                out.append(('go', 'Go', sh.finder_go_items))
            else:
                out.append(('file', 'File', sh.generic_file_items))
        if 'window' not in names:
            at = next((i for i, m in enumerate(out) if m[1].lower() == 'help'), len(out))
            out.insert(at, ('window', 'Window', sh.window_menu_items))
        if 'help' not in names:
            out.append(('help', 'Help', sh.help_menu_items))
        return out

    def paint(self, cr):
        sh = self.shell
        th = sh.theme
        w = self.w0
        # translucent bar; with picom the compositor blurs what is behind it
        sh.glass.draw(cr, self, 0, 0, w, self.H, 0, 'bar', shadow=False)
        cr.set_source_rgba(*th.fg(0.08))
        cr.rectangle(0, self.H - 1, w, 1)
        cr.fill()
        fg = th.fg()
        self.titles = []
        x = 10
        for key, title, _ in self.menus():
            if key == 'logo':
                tw = 34
            else:
                tw = text_size(cr, title, 13.5, 700 if key == 'app' else 400)[0] + 20
                tw = min(tw, 260)
            if key == self.open_key or (key == self.hot and self.menu is None):
                cr.set_source_rgba(*th.fg(0.13 if key == self.open_key else 0.07))
                rrect(cr, x, 3, tw, self.H - 6, 6)
                cr.fill()
            if key == 'logo':
                glyph(cr, 'logo', x + tw / 2, self.H / 2, 15, fg)
            else:
                draw_text(cr, title, x + 10, 6, 13.5, fg, 700 if key == 'app' else 400, maxw=tw - 20)
            self.titles.append((x, tw, key))
            x += tw
        # status area (right to left)
        self.status = []
        rx = w - 12
        now = datetime.datetime.now()
        clock = now.strftime('%a %b %-d  %-I:%M %p')
        cw = text_size(cr, clock, 13.5)[0]
        self._status_item(cr, rx - cw - 16, cw + 16, 'clock', lambda x0: draw_text(cr, clock, x0 + 8, 6, 13.5, fg))
        rx -= cw + 16
        for key in ('cc', 'search'):
            self._status_item(cr, rx - 32, 32, key, lambda x0, key=key: glyph(
                cr, 'toggles' if key == 'cc' else 'search', x0 + 16, self.H / 2, 15, fg))
            rx -= 32
        syst = sh.system
        if syst.battery is not None:
            lvl, chg = syst.battery
            txt = '%d%%' % round(lvl * 100)
            tw = text_size(cr, txt, 13)[0]
            ww = tw + 44
            self._status_item(cr, rx - ww, ww, 'battery', lambda x0: (
                draw_text(cr, txt, x0 + 8, 6.5, 13, fg), draw_battery(cr, x0 + tw + 14, self.H / 2, lvl, chg, fg)))
            rx -= ww
        if syst.wifi_on is not None or syst.wired:
            name = 'wifi' if (syst.wifi_on and syst.ssid) or syst.wired else 'wifi-off'
            self._status_item(cr, rx - 32, 32, 'wifi', lambda x0: glyph(cr, name, x0 + 16, self.H / 2 - 1, 16, fg))
            rx -= 32

    def _status_item(self, cr, x, w, key, draw):
        th = self.shell.theme
        if key == self.open_key or key == self.hot:
            cr.set_source_rgba(*th.fg(0.13 if key == self.open_key else 0.07))
            rrect(cr, x, 3, w, self.H - 6, 6)
            cr.fill()
        draw(x)
        self.status.append((x, w, key))

    def key_at(self, x, y):
        if y < 0 or y > self.H:
            return None
        for x0, w, key in self.titles + self.status:
            if x0 <= x < x0 + w:
                return key
        return None

    def title_at_root(self, rx, ry):
        if ry - self.y0 > self.H or ry < self.y0:
            return None
        k = self.key_at(rx - self.x0, ry - self.y0)
        return k if k and any(t[2] == k for t in self.titles) else None

    def on_motion(self, e):
        k = self.key_at(e.x, e.y)
        if k != self.hot:
            self.hot = k
            self.queue_draw()

    def on_leave(self, e):
        self.hot = None
        self.queue_draw()

    def on_press(self, e):
        k = self.key_at(e.x, e.y)
        if k is None:
            return
        if k == 'clock':
            self.shell.notification_center.toggle()
        elif k == 'cc':
            self.shell.control_center.toggle()
        elif k == 'search':
            self.shell.spotlight.toggle()
        elif k == 'wifi':
            self.shell.control_center.toggle(wifi=True)
        elif k == 'battery':
            self.shell.control_center.toggle()
        else:
            if self.open_key == k:
                self.close_menu()
            else:
                self.open_menu(k)

    def open_menu(self, key, select_first=False):
        sh = self.shell
        sh.close_overlays(keep_menu=True)
        entry = next(((x0, w) for x0, w, k in self.titles if k == key), None)
        prov = next((p for k, _, p in self.menus() if k == key), None)
        if entry is None or prov is None:
            return
        if self.menu is not None:
            old = self.menu
            self.menu = None
            old.on_close = None
            old.close_all()
        self.open_key = key
        items = prov()
        if not items:
            items = [MenuItem('Loading…', enabled=False)]
        self.menu = Menu(sh, items, self.x0 + entry[0], self.y0 + self.H + 2, on_close=self._menu_closed)
        if select_first:
            self.menu.hover = next((i for i, it in enumerate(items) if not it.separator and it.enabled), -1)
        self.queue_draw()

    def refresh_open_menu(self):
        """The agent delivered menu items: update the open menu in place (no new request, no
        re-animation), and re-open an open submenu with its new items."""
        m = self.menu
        if m is None or m.closing or self.open_key is None:
            return
        prov = next((p for k, _, p in self.menus() if k == self.open_key), None)
        if prov is None:
            return
        self.shell.refreshing = True
        try:
            items = prov() or [MenuItem('Loading…', enabled=False)]
        finally:
            self.shell.refreshing = False
        m.set_items(items)

    def _menu_closed(self):
        self.menu = None
        self.open_key = None
        self.queue_draw()

    def close_menu(self):
        if self.menu is not None:
            self.menu.close_all()

    def menu_motion(self, rx, ry):
        k = self.title_at_root(rx, ry)
        if k is not None and k != self.open_key and self.menu is not None:
            self.open_menu(k)

    def menu_press(self, rx, ry):
        k = self.title_at_root(rx, ry)
        if k == self.open_key:
            self.close_menu()
        elif k is not None:
            self.open_menu(k)

    def menu_step(self, d):
        keys = [k for _, _, k in self.titles]
        if self.open_key in keys:
            self.open_menu(keys[(keys.index(self.open_key) + d) % len(keys)], select_first=True)

    def focus_menus(self):
        keys = [k for _, _, k in self.titles]
        if len(keys) > 1:
            self.open_menu(keys[1], select_first=True)


# ================================================================ dock
class DockItem:
    def __init__(self, kind, key, name, pixbuf=None):
        self.kind = kind  # app | launchpad | folder | trash | sep
        self.key = key
        self.name = name
        self.pixbuf = pixbuf
        self.bounce_t = 0.0
        self.bouncing = False
        self.x = 0.0
        self.size = 0.0


class Dock(ShellWindow):
    MAG = 1.6
    MARGIN = 8

    def __init__(self, shell):
        super().__init__(shell, 'dock')
        self.items = []
        self.mouse_x = None
        self.hover_amt = Spring(0.0, 300, 0.95)
        self.hide = Spring(0.0, 360, 0.95)
        self.hot = -1
        self.press = -1
        self.menu = None
        self.plate = (0, 0, 0, 0)
        self._hide_timer = None
        self._t0 = time.monotonic()
        mon = shell.monitor
        S = self.S
        self.wh = int(S * self.MAG + 10 * 2 + self.MARGIN + 44)
        self.place(mon.x, mon.y + mon.height - self.wh, mon.width, self.wh)
        self.show_all()
        self.connect('realize', lambda *_: self.update_regions())
        GLib.idle_add(self.update_regions)

    @property
    def S(self):
        return int(self.shell.prefs['dock_size'])

    @property
    def plate_h(self):
        return self.S + 20

    def reserve(self):
        """Logical px kept free at the bottom of the screen for maximized windows."""
        return 0 if self.shell.prefs['autohide'] else self.plate_h + self.MARGIN + 4

    # model -----------------------------------------------------------------
    def rebuild(self):
        sh = self.shell
        old = {(i.kind, i.key): i for i in self.items}
        items = []
        seen = set()
        for pid in sh.pins():
            if pid == '@apps':
                items.append(old.get(('launchpad', '@apps')) or DockItem('launchpad', '@apps', 'Apps'))
                continue
            app = sh.app_by_id(pid)
            if app is None:
                continue
            it = old.get(('app', pid)) or DockItem('app', pid, app['name'])
            it.name = app['name']
            it.pixbuf = sh.app_icon(pid)
            items.append(it)
            seen.add(pid)
        for w in sh.windows:
            aid = w.get('app') or ('cls:' + (w.get('cls') or w.get('title') or '?'))
            if aid in seen:
                continue
            seen.add(aid)
            app = sh.app_by_id(aid)
            it = old.get(('app', aid)) or DockItem('app', aid, app['name'] if app else (w.get('cls') or w.get('title') or 'App'))
            it.pixbuf = sh.app_icon(aid) if app else sh.class_icon(w.get('cls'))
            items.append(it)
        items.append(DockItem('sep', 'sep', ''))
        items.append(old.get(('folder', 'downloads')) or DockItem('folder', 'downloads', 'Downloads', theme_icon(['folder-download', 'folder'], 128)))
        trash_full = False
        try:
            trash_full = bool(os.listdir(os.path.join(GLib.get_user_data_dir(), 'Trash', 'files')))
        except OSError:
            pass
        t = old.get(('trash', 'trash')) or DockItem('trash', 'trash', 'Trash')
        t.pixbuf = theme_icon(['user-trash-full' if trash_full else 'user-trash', 'user-trash'], 128)
        items.append(t)
        self.items = items
        self.update_regions()
        self.queue_draw()

    def running(self, it):
        if it.kind != 'app':
            return False
        return any(self.shell.window_app(w) == it.key for w in self.shell.windows)

    # layout ----------------------------------------------------------------
    def compute(self):
        """Positions and sizes of every item (magnified around the mouse)."""
        S = self.S
        gap = 8
        base = []
        for it in self.items:
            base.append(12 if it.kind == 'sep' else S)
        total = sum(base) + gap * (len(base) - 1)
        x = self.w0 / 2 - total / 2
        centers = []
        for b in base:
            centers.append(x + b / 2)
            x += b + gap
        amt = self.hover_amt.v if self.shell.prefs['magnify'] else 0.0
        sizes = []
        for i, it in enumerate(self.items):
            if it.kind == 'sep' or self.mouse_x is None or amt <= 0.001:
                sizes.append(base[i])
                continue
            d = abs(self.mouse_x - centers[i]) / (S * 2.6)
            f = math.cos(min(1.0, d) * math.pi / 2) ** 2 if d < 1 else 0.0
            sizes.append(base[i] * (1 + (self.MAG - 1) * f * amt))
        total2 = sum(sizes) + gap * (len(sizes) - 1)
        # grow outwards from the mouse, like macOS: keep the item under the mouse in place
        x = self.w0 / 2 - total2 / 2
        if self.mouse_x is not None and amt > 0.001:
            shift = 0.0
            # how far the plate grows to each side depends on where the mouse is
            frac = max(0.0, min(1.0, (self.mouse_x - (self.w0 / 2 - total / 2)) / max(1, total)))
            shift = (total2 - total) * (0.5 - frac)
            x += shift
        for i, it in enumerate(self.items):
            it.x = x
            it.size = sizes[i]
            x += sizes[i] + gap
        pw = total2 + 24
        px = self.items[0].x - 12 if self.items else self.w0 / 2
        hide = self.hide.v * (self.plate_h + self.MARGIN + 6)
        py = self.wh - self.MARGIN - self.plate_h + hide
        self.plate = (px, py, pw, self.plate_h)
        return gap

    def update_regions(self):
        if self.get_window() is None:
            return False
        self.compute()
        px, py, pw, ph = self.plate
        if self.hide.target >= 0.5 and not self.hide.moving():
            # hidden: a thin strip at the bottom edge brings it back
            r = cairo.Region(cairo.RectangleInt(int(px), self.wh - 3, int(pw), 3))
            self.set_input(r)
            self.set_shape(cairo.Region(cairo.RectangleInt(int(px), self.wh - 1, int(pw), 1)))
            return False
        top = int(py - (self.S * (self.MAG - 1) + 40 if self.hover_amt.v > 0.01 else 0))
        self.set_input(cairo.Region(cairo.RectangleInt(int(px), max(0, top), int(pw), int(self.wh - max(0, top)))))
        shape = rounded_region(px, py, pw, ph, 20)
        # magnified icons rise above the plate: include them in the window shape
        for it in self.items:
            if it.kind != 'sep' and it.size > self.S + 0.5 or it.bouncing:
                iy = py + ph - 10 - it.size - (self._bounce_off(it) if it.bouncing else 0)
                top_y = int(max(0, iy - 2))
                if py + 4 - top_y > 0:
                    shape.union(cairo.RectangleInt(int(it.x), top_y, int(it.size + 1), int(py + 4 - top_y)))
        if self.hot >= 0 and self.hot < len(self.items) and self.items[self.hot].kind != 'sep':
            it = self.items[self.hot]
            bx, by, bw, bh = self._bubble_rect(it)
            shape.union(rounded_region(bx, by, bw, bh, bh / 2))
        self.set_shape(shape)
        return False

    def _bubble_rect(self, it):
        tmp = cairo.Context(cairo.ImageSurface(cairo.FORMAT_ARGB32, 1, 1))
        tw = text_size(tmp, it.name, 13)[0]
        bw, bh = tw + 22, 26
        px, py, pw, ph = self.plate
        iy = py + ph - 10 - it.size
        return it.x + it.size / 2 - bw / 2, iy - bh - 8, bw, bh

    def _bounce_off(self, it):
        t = time.monotonic() - it.bounce_t
        if t > 8:
            it.bouncing = False
            return 0.0
        return abs(math.sin(t * math.pi * 1.6)) * self.S * 0.42

    def step(self, dt):
        moving = self.hover_amt.step(dt) | self.hide.step(dt)
        if any(i.bouncing for i in self.items):
            moving = True
        self.update_regions()
        return moving

    # paint -----------------------------------------------------------------
    def paint(self, cr):
        sh = self.shell
        th = sh.theme
        gap = self.compute()
        px, py, pw, ph = self.plate
        a = 1.0 - 0.0 * self.hide.v
        sh.glass.draw(cr, self, px, py, pw, ph, 20, 'panel', alpha=a)
        scale = self.scale
        for i, it in enumerate(self.items):
            if it.kind == 'sep':
                cr.set_source_rgba(*th.fg(0.22))
                cr.rectangle(it.x + it.size / 2 - 0.5, py + 12, 1, ph - 24)
                cr.fill()
                continue
            s = it.size
            lift = self._bounce_off(it) if it.bouncing else 0.0
            iy = py + ph - 10 - s - lift
            pressed = 0.88 if i == self.press else 1.0
            cr.save()
            cr.translate(it.x + s / 2, iy + s / 2)
            cr.scale(pressed, pressed)
            if it.kind == 'launchpad':
                self._draw_launchpad_icon(cr, s)
            elif it.pixbuf is not None:
                paint_surface(cr, icon_surface(('d', it.key, id(it.pixbuf)), it.pixbuf, s, scale), -s / 2, -s / 2)
            else:
                cr.set_source_rgba(*th.fg(0.25))
                rrect(cr, -s / 2, -s / 2, s, s, s * 0.22)
                cr.fill()
                draw_text(cr, (it.name or '?')[:1].upper(), 0, -s * 0.3, s * 0.45, (1, 1, 1), 700, align=0.5)
            cr.restore()
            if self.running(it):
                cr.set_source_rgba(*th.fg(0.75))
                cr.arc(it.x + s / 2, py + ph - 4, 2.2, 0, 2 * math.pi)
                cr.fill()
        if 0 <= self.hot < len(self.items) and self.items[self.hot].kind != 'sep' and self.menu is None:
            it = self.items[self.hot]
            bx, by, bw, bh = self._bubble_rect(it)
            sh.glass.draw(cr, self, bx, by, bw, bh, bh / 2, 'bubble', alpha=self.hover_amt.v)
            draw_text(cr, it.name, bx + bw / 2, by + 4, 13, th.fg(), 500, align=0.5, alpha=self.hover_amt.v)

    def _draw_launchpad_icon(self, cr, s):
        rrect(cr, -s / 2, -s / 2, s, s, s * 0.225)
        g = cairo.LinearGradient(0, -s / 2, 0, s / 2)
        g.add_color_stop_rgb(0, 0.95, 0.95, 0.97)
        g.add_color_stop_rgb(1, 0.82, 0.83, 0.87)
        cr.set_source(g)
        cr.fill()
        cols = [(1, .37, .34), (1, .74, .2), (.3, .85, .4), (.27, .7, 1), (.04, .52, 1), (.68, .42, 1),
                (1, .58, .2), (.2, .78, .6), (1, .3, .55)]
        d = s * 0.2
        g0 = s * 0.075
        x0 = -(3 * d + 2 * g0) / 2
        for r in range(3):
            for c in range(3):
                cr.set_source_rgb(*cols[r * 3 + c])
                rrect(cr, x0 + c * (d + g0), x0 + r * (d + g0), d, d, d * 0.3)
                cr.fill()

    # input -----------------------------------------------------------------
    def item_at(self, x, y):
        px, py, pw, ph = self.plate
        if y < py - self.S * (self.MAG - 1) - 6 or x < px or x > px + pw:
            return -1
        for i, it in enumerate(self.items):
            if it.kind != 'sep' and it.x - 4 <= x <= it.x + it.size + 4:
                return i
        return -1

    def on_enter(self, e):
        if self._hide_timer:
            GLib.source_remove(self._hide_timer)
            self._hide_timer = None
        if self.shell.prefs['autohide']:
            self.hide.to(0.0)
            self.animate()

    def on_motion(self, e):
        self.mouse_x = e.x
        px, py, pw, ph = self.plate
        inside = py - self.S * (self.MAG - 1) - 8 <= e.y and px - 10 <= e.x <= px + pw + 10
        self.hover_amt.to(1.0 if inside else 0.0)
        h = self.item_at(e.x, e.y) if inside else -1
        if h != self.hot:
            self.hot = h
        self.animate()

    def on_leave(self, e):
        if self.menu is not None:
            return
        self.hover_amt.to(0.0)
        self.hot = -1
        self.press = -1
        self.animate()
        if self.shell.prefs['autohide']:
            self._hide_timer = GLib.timeout_add(700, self._autohide)

    def _autohide(self):
        self._hide_timer = None
        if self.menu is None and self.shell.prefs['autohide']:
            self.hide.to(1.0)
            self.animate()
        return False

    def autohide_changed(self):
        self.hide.to(1.0 if self.shell.prefs['autohide'] else 0.0)
        self.animate()
        self.shell.send_margins()

    def on_press(self, e):
        i = self.item_at(e.x, e.y)
        if i < 0:
            return
        if e.button == 1:
            self.press = i
            self.queue_draw()
        elif e.button == 3:
            self.context(i)
        elif e.button == 2:
            it = self.items[i]
            if it.kind == 'app':
                self.launch(it)

    def on_release(self, e):
        i = self.item_at(e.x, e.y)
        p = self.press
        self.press = -1
        self.queue_draw()
        if e.button != 1 or i < 0 or i != p:
            return
        it = self.items[i]
        sh = self.shell
        if it.kind == 'launchpad':
            sh.launchpad.toggle()
        elif it.kind == 'folder':
            sh.open_uri(os.path.join(HOME, 'Downloads'))
        elif it.kind == 'trash':
            sh.open_uri('trash:///')
        elif it.kind == 'app':
            wins = sh.windows_of(it.key)
            if not wins:
                self.launch(it)
            else:
                act = [w for w in wins if w.get('active')]
                if act and len(wins) == 1:
                    sh.agent.cmd('activate', xid=act[0]['xid'])
                elif act:
                    # cycle through this app's windows
                    order = sorted(wins, key=lambda w: w.get('z', 0))
                    sh.agent.cmd('activate', xid=order[0]['xid'])
                else:
                    for w in sorted(wins, key=lambda w: w.get('z', 0)):
                        sh.agent.cmd('activate', xid=w['xid'])

    def launch(self, it):
        if it.key.startswith('cls:'):
            return
        self.shell.agent.cmd('launch', app=it.key)
        it.bouncing = True
        it.bounce_t = time.monotonic()
        self.animate()

    def landed(self):
        """Windows changed: stop bouncing icons whose app now has a window."""
        for it in self.items:
            if it.bouncing and self.shell.windows_of(it.key):
                it.bouncing = False
        self.rebuild()

    def context(self, i):
        sh = self.shell
        it = self.items[i]
        items = []
        if it.kind == 'app':
            wins = sh.windows_of(it.key)
            if wins:
                items.append(MenuItem('Windows', header=True))
                for w in wins:
                    items.append(MenuItem(w.get('title') or it.name, (lambda xid=w['xid']: sh.agent.cmd('activate', xid=xid)),
                                          checked=bool(w.get('active'))))
                items.append(SEP)
            if not it.key.startswith('cls:'):
                items.append(MenuItem('New Window', lambda: self.launch(it)))
                pinned = it.key in sh.pins()
                items.append(MenuItem('Remove from Dock' if pinned else 'Keep in Dock', lambda: sh.set_pinned(it.key, not pinned)))
            if wins:
                items.append(SEP)
                items.append(MenuItem('Show All Windows', lambda: sh.mission.open(app=it.key)))
                items.append(MenuItem('Hide', lambda: [sh.agent.cmd('minimize', xid=w['xid']) for w in wins]))
                items.append(MenuItem('Quit', lambda: sh.agent.cmd('quit', app=it.key) if not it.key.startswith('cls:')
                                      else [sh.agent.cmd('close', xid=w['xid']) for w in wins]))
        elif it.kind == 'launchpad':
            items = [MenuItem('Open Apps', sh.launchpad.toggle), SEP,
                     MenuItem('Remove from Dock', lambda: sh.set_pinned('@apps', False))]
        elif it.kind == 'folder':
            items = [MenuItem('Open Downloads', lambda: sh.open_uri(os.path.join(HOME, 'Downloads')))]
        elif it.kind == 'trash':
            items = [MenuItem('Open Trash', lambda: sh.open_uri('trash:///')),
                     MenuItem('Empty Trash', sh.empty_trash)]
        items += [SEP, MenuItem('Dock Settings', header=True),
                  MenuItem('Magnification', lambda: sh.toggle_pref('magnify'), checked=bool(sh.prefs['magnify'])),
                  MenuItem('Automatically Hide Dock', lambda: sh.toggle_pref('autohide'), checked=bool(sh.prefs['autohide']))]
        cx = self.x0 + it.x + it.size / 2 - 110
        top = self.y0 + self.plate[1] - 8
        self.menu = Menu(sh, items, cx, top, on_close=self._menu_closed, min_w=220, anchor_up=True)
        self.hot = -1
        self.queue_draw()

    def _menu_closed(self):
        self.menu = None
        self.hover_amt.to(0.0)
        self.animate()


# ================================================================ overlay base (grabbed, full or partial screen)
class Overlay(ShellWindow):
    def __init__(self, shell, full=False):
        super().__init__(shell, 'popup')
        self.shown = False
        self.t = Spring(0.0, 380, 0.9)
        self.full = full
        if full:
            mon = shell.monitor
            self.place(mon.x, mon.y, mon.width, mon.height)

    def toggle(self, **kw):
        if self.shown:
            self.dismiss()
        else:
            self.open(**kw)

    def open(self, **kw):
        sh = self.shell
        sh.close_overlays(except_=self)
        self.shown = True
        self.prepare(**kw)
        self.show_all()
        self.t.to(1.0)
        self.animate()
        self.grab()
        GLib.idle_add(self.after_map)

    def after_map(self):
        return False

    def prepare(self, **kw):
        pass

    def dismiss(self, then=None):
        if not self.shown:
            return
        self.shown = False
        self.ungrab()
        self.t.to(0.0)
        self._then = then
        self.animate()
        self.on_dismiss()

    def on_dismiss(self):
        pass

    def step(self, dt):
        moving = self.t.step(dt)
        moving |= self.step_more(dt)
        if not self.shown and self.t.v <= 0.01 and not moving:
            self.hide()
            then = getattr(self, '_then', None)
            self._then = None
            if then:
                then()
            return False
        if not self.shown and self.t.v <= 0.01:
            self.hide()
            then = getattr(self, '_then', None)
            self._then = None
            if then:
                then()
            return False
        return moving

    def step_more(self, dt):
        return False

    def on_press(self, e):
        if self.outside_content(e):
            self.dismiss()
            return True
        return False

    def outside_content(self, e):
        return self.outside(e)


# ================================================================ Spotlight
class Spotlight(Overlay):
    W = 680
    BAR = 56
    ROW = 44

    def __init__(self, shell):
        super().__init__(shell)
        self.q = TextQuery(self, self.changed)
        self.results = []
        self.sel = 0
        self.files = []
        self.files_q = ''
        self._search_timer = None
        self.margin = 30
        self.relayout()

    def relayout(self):
        mon = self.shell.monitor
        n = min(8, len(self.results))
        groups = len({r['group'] for r in self.results[:n]})
        self.list_h = (n * self.ROW + groups * 26 + 12) if n else 0
        h = self.BAR + (10 + self.list_h if n else 0)
        m = self.margin
        self.cw, self.ch = self.W, h
        x = mon.x + (mon.width - self.W) / 2 - m
        y = mon.y + max(MenuBar.H + 40, int(mon.height * 0.2)) - m
        self.place(x, y, self.W + 2 * m, h + 2 * m)
        reg = rounded_region(m, m, self.W, self.BAR, self.BAR / 2)
        if n:
            reg.union(rounded_region(m, m + self.BAR + 10, self.W, self.list_h, 18))
        self.set_shape(reg)

    def prepare(self, **kw):
        self.q.text = ''
        self.results = []
        self.sel = 0
        self.relayout()

    def after_map(self):
        self.q.focus()
        GLib.timeout_add(530, self._blink)
        return False

    def _blink(self):
        if not self.shown:
            return False
        self.queue_draw()
        return True

    def on_dismiss(self):
        self.q.blur()

    def changed(self):
        q = self.q.text.strip()
        self.compute()
        if self._search_timer:
            GLib.source_remove(self._search_timer)
            self._search_timer = None
        if len(q) >= 2:
            self._search_timer = GLib.timeout_add(220, self._file_search, q)
        self.queue_draw()

    def _file_search(self, q):
        self._search_timer = None
        self.shell.agent.cmd('search', q=q)
        return False

    def files_arrived(self, q, files):
        if q.strip() != self.q.text.strip():
            return
        self.files = files
        self.files_q = q
        self.compute(keep_sel=True)
        self.queue_draw()

    def compute(self, keep_sel=False):
        sh = self.shell
        q = self.q.text.strip()
        res = []
        if q:
            v = Calc.eval(q)
            if v is not None:
                res.append({'group': 'Calculator', 'title': Calc.fmt(v), 'sub': q + ' =', 'kind': 'calc', 'value': Calc.fmt(v)})
            apps = []
            for a in sh.apps:
                s = score(a['name'], ' '.join([a.get('generic', ''), ' '.join(a.get('kw') or []), a['id']]), q)
                if s > 0:
                    apps.append((s, a))
            apps.sort(key=lambda p: -p[0])
            if apps:
                top = apps[0][1]
                res.append({'group': 'Top Hit', 'title': top['name'], 'sub': 'Application', 'kind': 'app', 'id': top['id']})
                for s, a in apps[1:6]:
                    res.append({'group': 'Applications', 'title': a['name'], 'sub': a.get('generic') or 'Application', 'kind': 'app', 'id': a['id']})
            for title, fn, kw in sh.actions():
                s = score(title, kw, q)
                if s >= 40:
                    res.append({'group': 'Actions', 'title': title, 'sub': 'Action', 'kind': 'action', 'fn': fn, 's': s})
            for path, it in sh.flat_menu_items():
                if score(it.get('label', ''), '', q) >= 60 and it.get('enabled', True):
                    res.append({'group': 'Menu Items', 'title': it['label'], 'sub': ' › '.join(path), 'kind': 'menu', 'id': it['id']})
                    if sum(1 for r in res if r['kind'] == 'menu') >= 4:
                        break
            if self.files and self.files_q and q.lower().startswith(self.files_q.lower()[:2]):
                for f in self.files[:6]:
                    res.append({'group': 'Files', 'title': f['name'], 'sub': f['path'].replace(HOME, '~', 1), 'kind': 'file',
                                'path': f['path'], 'icon': f.get('icon')})
            looks_url = re.fullmatch(r'(https?://)?[\w-]+(\.[\w-]+)+(/\S*)?', q) is not None
            if looks_url:
                res.append({'group': 'Web', 'title': 'Open ' + q, 'sub': 'Website', 'kind': 'url',
                            'url': q if q.startswith('http') else 'https://' + q})
            res.append({'group': 'Web', 'title': 'Search the web for “%s”' % q, 'sub': 'DuckDuckGo', 'kind': 'url',
                        'url': 'https://duckduckgo.com/?q=' + urllib.parse.quote(q)})
        # group order like macOS: Top Hit, then the rest in first-appearance order
        order = ['Calculator', 'Top Hit', 'Applications', 'Actions', 'Menu Items', 'Files', 'Web']
        res.sort(key=lambda r: order.index(r['group']))
        self.results = res[:8]
        if not keep_sel or self.sel >= len(self.results):
            self.sel = 0
        self.relayout()

    def paint(self, cr):
        sh = self.shell
        th = sh.theme
        v = max(0.0, min(1.0, self.t.v))
        m = self.margin
        cr.save()
        cr.translate(m + self.W / 2, m + self.BAR / 2)
        s = 0.94 + 0.06 * v
        cr.scale(s, s)
        cr.translate(-(m + self.W / 2), -(m + self.BAR / 2))
        sh.glass.draw(cr, self, m, m, self.W, self.BAR, self.BAR / 2, 'panel', alpha=v)
        glyph(cr, 'search', m + 30, m + self.BAR / 2, 20, th.fg(), v * 0.7, 2.0)
        tx = m + 54
        if self.q.text:
            w, _ = draw_text(cr, self.q.text, tx, m + 14, 22, th.fg(), maxw=self.W - 90, alpha=v)
        else:
            w = 0
            draw_text(cr, 'Spotlight Search', tx, m + 14, 22, th.fg2(), alpha=v)
        if self.q.caret_on():
            cr.set_source_rgba(*Theme.ACCENT, v)
            cr.rectangle(tx + w + 1, m + 15, 2, 27)
            cr.fill()
        if self.results:
            ly = m + self.BAR + 10
            sh.glass.draw(cr, self, m, ly, self.W, self.list_h, 18, 'panel', alpha=v)
            y = ly + 6
            group = None
            for i, r in enumerate(self.results):
                if r['group'] != group:
                    group = r['group']
                    draw_text(cr, group, m + 18, y + 6, 12, th.fg2(), 600, alpha=v)
                    y += 26
                hot = i == self.sel
                if hot:
                    cr.set_source_rgba(*Theme.ACCENT, 0.95 * v)
                    rrect(cr, m + 8, y, self.W - 16, self.ROW - 2, 10)
                    cr.fill()
                col = (1, 1, 1) if hot else th.fg()[:3]
                self._row_icon(cr, r, m + 20, y + 5, 32, col, v)
                draw_text(cr, r['title'], m + 64, y + 4 if r['kind'] != 'calc' else y + 2, 15 if r['kind'] != 'calc' else 22,
                          col, 600 if r['kind'] == 'calc' else 400, maxw=self.W - 300, alpha=v)
                if r['kind'] != 'calc':
                    draw_text(cr, r['sub'], m + self.W - 20, y + 13, 12.5, col, maxw=230, align=1.0, alpha=v * (0.85 if hot else 0.55))
                else:
                    draw_text(cr, r['sub'], m + self.W - 20, y + 13, 12.5, col, maxw=300, align=1.0, alpha=v * (0.85 if hot else 0.55))
                y += self.ROW
        elif not self.q.text:
            pass
        cr.restore()

    def _row_icon(self, cr, r, x, y, s, col, v):
        sh = self.shell
        k = r['kind']
        if k == 'app':
            pb = sh.app_icon(r['id'])
            if pb is not None:
                paint_surface(cr, icon_surface(('a', r['id'], id(pb)), pb, s, self.scale), x, y, v)
                return
        if k == 'file':
            pb = r.get('_pb')
            if pb is None and r.get('icon'):
                pb = r['_pb'] = pixbuf_from_b64(r['icon'])
            if pb is not None:
                paint_surface(cr, icon_surface(('f', r['path']), pb, s, self.scale), x, y, v)
                return
        name = {'calc': 'calc', 'url': 'globe', 'action': 'gear', 'menu': 'chevron', 'file': 'windows'}.get(k, 'search')
        glyph(cr, name, x + s / 2, y + s / 2, s * 0.62, col, v * 0.8, 1.8)

    def on_motion(self, e):
        i = self.row_at(e.y)
        if i >= 0 and i != self.sel:
            self.sel = i
            self.queue_draw()

    def row_at(self, y):
        m = self.margin
        yy = m + self.BAR + 16
        group = None
        for i, r in enumerate(self.results):
            if r['group'] != group:
                group = r['group']
                yy += 26
            if yy <= y < yy + self.ROW:
                return i
            yy += self.ROW
        return -1

    def outside_content(self, e):
        m = self.margin
        return not (m <= e.x <= m + self.W and m <= e.y <= m + self.ch)

    def on_release(self, e):
        if e.button == 1:
            i = self.row_at(e.y)
            if i >= 0:
                self.sel = i
                self.run_sel()

    def on_key(self, e):
        k = e.keyval
        if k == Gdk.KEY_Escape:
            if self.q.text:
                self.q.set('')
            else:
                self.dismiss()
        elif k in (Gdk.KEY_Down, Gdk.KEY_Tab) and self.results:
            self.sel = (self.sel + 1) % len(self.results)
            self.queue_draw()
        elif k in (Gdk.KEY_Up, Gdk.KEY_ISO_Left_Tab) and self.results:
            self.sel = (self.sel - 1) % len(self.results)
            self.queue_draw()
        elif k in (Gdk.KEY_Return, Gdk.KEY_KP_Enter):
            self.run_sel(reveal=bool(e.state & Gdk.ModifierType.MOD4_MASK or e.state & Gdk.ModifierType.CONTROL_MASK))
        elif k == Gdk.KEY_space and (e.state & (Gdk.ModifierType.MOD4_MASK | Gdk.ModifierType.CONTROL_MASK)):
            self.dismiss()
        else:
            self.q.key(e)

    def run_sel(self, reveal=False):
        if not self.results:
            return
        r = self.results[self.sel]
        sh = self.shell
        k = r['kind']

        def go():
            if k == 'app':
                sh.launch_app(r['id'])
            elif k == 'calc':
                Gtk.Clipboard.get(Gdk.SELECTION_CLIPBOARD).set_text(r['value'].replace(',', ''), -1)
                sh.toast('Copied %s' % r['value'])
            elif k == 'action':
                r['fn']()
            elif k == 'menu':
                sh.agent.cmd('menu_click', xid=sh.menu_xid, item=r['id'])
            elif k == 'file':
                sh.open_uri(os.path.dirname(r['path']) if reveal else r['path'])
            elif k == 'url':
                sh.open_uri(r['url'])
        self.dismiss(then=go)


# ================================================================ Apps (Launchpad)
class Launchpad(Overlay):
    def __init__(self, shell):
        super().__init__(shell, full=True)
        self.q = TextQuery(self, self.changed)
        self.page = 0
        self.page_s = Spring(0.0, 300, 0.92)
        self.hot = None
        self.cells = []
        self.press = None

    def prepare(self, **kw):
        self.q.text = ''
        self.page = 0
        self.page_s.to(0, snap=True)
        self.set_shape(cairo.Region(cairo.RectangleInt(0, 0, self.w0, self.h0)))

    def after_map(self):
        self.q.focus()
        GLib.timeout_add(530, self._blink)
        return False

    def _blink(self):
        if not self.shown:
            return False
        self.queue_draw()
        return True

    def on_dismiss(self):
        self.q.blur()

    def changed(self):
        self.page = 0
        self.page_s.to(0)
        self.animate()

    def filtered(self):
        sh = self.shell
        q = self.q.text.strip()
        if not q:
            return list(sh.apps)
        sc = [(score(a['name'], ' '.join([a.get('generic', ''), ' '.join(a.get('kw') or [])]), q), a) for a in sh.apps]
        return [a for s, a in sorted(sc, key=lambda p: -p[0]) if s > 0]

    def grid(self):
        W, H = self.w0, self.h0
        cols = max(4, min(8, int((W - 160) / 150)))
        top = 150
        bottom = H - 60 - self.shell.dock.reserve()
        cell_h = 130
        rows = max(2, min(5, int((bottom - top) / cell_h)))
        cell_w = min(170, (W - 160) / cols)
        return cols, rows, cell_w, cell_h, top

    def step_more(self, dt):
        return self.page_s.step(dt)

    def paint(self, cr):
        sh = self.shell
        th = sh.theme
        v = max(0.0, min(1.0, self.t.v))
        W, H = self.w0, self.h0
        # frost: picom blurs the screen behind; without it, the blurred wallpaper fades in
        cr.save()
        if not PICOM:
            sh.glass.paint_backdrop(cr, self, v)
        cr.set_source_rgba(0, 0, 0, (0.28 if th.dark else 0.12) * v)
        cr.paint()
        cr.restore()
        fg = (1, 1, 1)
        # search field
        sw, shh = 320, 36
        sx, sy = W / 2 - sw / 2, 52
        sh.glass.draw(cr, self, sx, sy, sw, shh, shh / 2, 'control', alpha=v, shadow=False)
        glyph(cr, 'search', sx + 20, sy + shh / 2, 14, th.fg(), v * 0.6, 1.6)
        if self.q.text:
            w, _ = draw_text(cr, self.q.text, sx + 38, sy + 8, 15, th.fg(), maxw=sw - 50, alpha=v)
        else:
            w = 0
            draw_text(cr, 'Search', sx + 38, sy + 8, 15, th.fg2(), alpha=v)
        if self.q.caret_on() and self.shown:
            cr.set_source_rgba(*Theme.ACCENT, v)
            cr.rectangle(sx + 38 + w + 1, sy + 8, 2, 20)
            cr.fill()
        apps = self.filtered()
        cols, rows, cw, ch, top = self.grid()
        per = cols * rows
        pages = max(1, math.ceil(len(apps) / per))
        self.pages = pages
        gx = W / 2 - cols * cw / 2
        self.cells = []
        pv = self.page_s.v
        scale = self.scale
        icon = 84
        for i, a in enumerate(apps):
            p, k = divmod(i, per)
            r, c = divmod(k, cols)
            x = gx + c * cw + (p - pv) * W
            if x < -cw or x > W:
                continue
            y = top + r * ch
            # staggered entrance: icons settle from slightly larger
            d = min(1.0, max(0.0, v * 1.4 - (r * cols + c) * 0.012))
            e = ease_out(d)
            sc = 1.12 - 0.12 * e
            cx, cy = x + cw / 2, y + icon / 2 + 6
            hot = self.hot == a['id']
            pressed = self.press == a['id']
            cr.save()
            cr.translate(cx, cy)
            cr.scale(sc * (0.9 if pressed else 1.0), sc * (0.9 if pressed else 1.0))
            pb = sh.app_icon(a['id'])
            if pb is not None:
                paint_surface(cr, icon_surface(('a', a['id'], id(pb)), pb, icon, scale), -icon / 2, -icon / 2, e)
            cr.restore()
            draw_text(cr, a['name'], cx, y + icon + 14, 13, fg, 500, maxw=cw - 12, align=0.5, alpha=e, shadow=0.45)
            if hot:
                cr.set_source_rgba(1, 1, 1, 0.12 * e)
                rrect(cr, x + 8, y - 4, cw - 16, ch - 4, 16)
                cr.fill()
            self.cells.append((x, y, cw, ch, a['id']))
        if not apps:
            draw_text(cr, 'No Results' if sh.apps else 'Loading apps…', W / 2, top + 60, 18, fg, 600, align=0.5, alpha=v, shadow=0.4)
        if pages > 1:
            dy = top + rows * ch + 16
            for p in range(pages):
                on = 1.0 - min(1.0, abs(pv - p))
                cr.set_source_rgba(1, 1, 1, (0.35 + 0.6 * on) * v)
                cr.arc(W / 2 + (p - (pages - 1) / 2) * 16, dy, 3.5 + on, 0, 2 * math.pi)
                cr.fill()

    def cell_at(self, x, y):
        for cx, cy, cw, ch, aid in self.cells:
            if cx <= x < cx + cw and cy <= y < cy + ch:
                return aid
        return None

    def on_motion(self, e):
        h = self.cell_at(e.x, e.y)
        if h != self.hot:
            self.hot = h
            self.queue_draw()

    def on_press(self, e):
        if e.button == 1:
            self.press = self.cell_at(e.x, e.y)
            self.queue_draw()
        elif e.button == 3:
            aid = self.cell_at(e.x, e.y)
            if aid:
                sh = self.shell
                pinned = aid in sh.pins()
                Menu(sh, [MenuItem('Open', lambda: self.dismiss(then=lambda: sh.launch_app(aid))),
                          MenuItem('Remove from Dock' if pinned else 'Keep in Dock', lambda: sh.set_pinned(aid, not pinned))],
                     e.x_root, e.y_root)

    def on_release(self, e):
        if e.button != 1:
            return
        aid = self.cell_at(e.x, e.y)
        p = self.press
        self.press = None
        if aid and aid == p:
            sh = self.shell
            self.dismiss(then=lambda: sh.launch_app(aid))
        elif not aid and p is None:
            self.dismiss()
        self.queue_draw()

    def on_scroll(self, e):
        d = 0
        if e.direction == Gdk.ScrollDirection.DOWN or e.direction == Gdk.ScrollDirection.RIGHT:
            d = 1
        elif e.direction == Gdk.ScrollDirection.UP or e.direction == Gdk.ScrollDirection.LEFT:
            d = -1
        elif e.direction == Gdk.ScrollDirection.SMOOTH:
            ok, dx, dy = e.get_scroll_deltas()
            acc = getattr(self, '_acc', 0.0) + (dx if abs(dx) > abs(dy) else dy)
            if abs(acc) >= 1.0:
                d = 1 if acc > 0 else -1
                acc = 0.0
            self._acc = acc
        if d:
            self.go(d)

    def go(self, d):
        self.page = max(0, min(getattr(self, 'pages', 1) - 1, self.page + d))
        self.page_s.to(self.page)
        self.animate()

    def on_key(self, e):
        k = e.keyval
        if k == Gdk.KEY_Escape:
            if self.q.text:
                self.q.set('')
            else:
                self.dismiss()
        elif k in (Gdk.KEY_Right, Gdk.KEY_Page_Down):
            self.go(1)
        elif k in (Gdk.KEY_Left, Gdk.KEY_Page_Up):
            self.go(-1)
        elif k in (Gdk.KEY_Return, Gdk.KEY_KP_Enter):
            apps = self.filtered()
            if apps:
                aid = apps[0]['id']
                self.dismiss(then=lambda: self.shell.launch_app(aid))
        else:
            self.q.key(e)
            self.queue_draw()


# ================================================================ Mission Control
class Mission(Overlay):
    def __init__(self, shell):
        super().__init__(shell, full=True)
        self.cards = []
        self.sel = 0
        self.hot = -1
        self.chosen = None

    def capture(self, w):
        if GdkX11 is None:
            return None
        try:
            disp = Gdk.Display.get_default()
            fw = GdkX11.X11Window.foreign_new_for_display(disp, int(w['xid']))
            if fw is None:
                return None
            ww, hh = fw.get_width(), fw.get_height()
            pb = Gdk.pixbuf_get_from_window(fw, 0, 0, ww, hh)
            if pb is not None and max(pb.get_width(), pb.get_height()) > 900:
                k = 900 / max(pb.get_width(), pb.get_height())
                pb = pb.scale_simple(int(pb.get_width() * k), int(pb.get_height() * k), GdkPixbuf.InterpType.BILINEAR)
            return pb
        except Exception:
            return None

    def prepare(self, app=None, **kw):
        sh = self.shell
        wins = [w for w in sh.windows if not w.get('min')]
        if app:
            wins = [w for w in wins if sh.window_app(w) == app]
        wins.sort(key=lambda w: -w.get('z', 0))
        self.chosen = None
        self.cards = []
        mon = sh.monitor
        for w in wins:
            pb = self.capture(w)
            x, y = w.get('cx', w['x']) - mon.x, w.get('cy', w['y']) - mon.y
            self.cards.append({'w': w, 'pb': pb, 'src': (x, y, max(40, w.get('cw', w['w'])), max(30, w.get('ch', w['h']))),
                               'dst': None, 'surf': None})
        self.layout()
        self.sel = 0
        self.hot = -1
        self.set_shape(cairo.Region(cairo.RectangleInt(0, 0, self.w0, self.h0)))

    def layout(self):
        n = len(self.cards)
        if not n:
            return
        W, H = self.w0, self.h0
        top, bottom, side = 70, 50 + self.shell.dock.reserve(), 60
        aw, ah = W - 2 * side, H - top - bottom
        best = None
        for cols in range(1, n + 1):
            rows = math.ceil(n / cols)
            cw, ch = aw / cols, ah / rows
            sc = min(min(cw / c['src'][2], ch / c['src'][3]) for c in self.cards)
            if best is None or sc > best[0]:
                best = (sc, cols, rows)
        _, cols, rows = best
        cw, ch = aw / cols, ah / rows
        for i, c in enumerate(self.cards):
            r, col = divmod(i, cols)
            in_row = min(cols, n - r * cols)
            ox = side + (aw - in_row * cw) / 2
            sx, sy, sw, shh = c['src']
            k = min(0.92 * cw / sw, 0.84 * ch / shh, 1.0)
            dw, dh = sw * k, shh * k
            c['dst'] = (ox + col * cw + (cw - dw) / 2, top + r * ch + (ch - dh) / 2, dw, dh)

    def rect(self, c, t):
        sx, sy, sw, shh = c['src']
        dx, dy, dw, dh = c['dst'] or c['src']
        if self.chosen is c and not self.shown:
            t = t  # the chosen window flies back to where it was
        return (lerp(sx, dx, t), lerp(sy, dy, t), lerp(sw, dw, t), lerp(shh, dh, t))

    def paint(self, cr):
        sh = self.shell
        th = sh.theme
        v = max(0.0, min(1.0, self.t.v))
        cr.save()
        if not PICOM:
            sh.glass.paint_backdrop(cr, self, 1.0)
        cr.set_source_rgba(0, 0, 0, 0.30 * v + (0.0 if PICOM else 0.05))
        cr.paint()
        cr.restore()
        if not self.cards:
            draw_text(cr, 'No open windows', self.w0 / 2, self.h0 / 2 - 14, 20, (1, 1, 1), 600, align=0.5, alpha=v, shadow=0.4)
            return
        scale = self.scale
        for i, c in enumerate(self.cards[::-1]):
            idx = len(self.cards) - 1 - i
            x, y, w, h = self.rect(c, v)
            hot = idx == self.hot or idx == self.sel and self.hot < 0
            cr.save()
            if not PICOM:
                sh.glass.shadow(cr, x, y, w, h, 10, 1.2 * v + 0.2, 18, 8)
            rrect(cr, x, y, w, h, 10)
            cr.clip()
            if c['pb'] is not None:
                if c['surf'] is None:
                    c['surf'] = Gdk.cairo_surface_create_from_pixbuf(c['pb'], 1, None)
                cr.translate(x, y)
                cr.scale(w / c['pb'].get_width(), h / c['pb'].get_height())
                cr.set_source_surface(c['surf'], 0, 0)
                cr.get_source().set_filter(cairo.FILTER_GOOD)
                cr.paint()
            else:
                cr.set_source_rgba(*th.fg(0.15))
                cr.paint()
            cr.restore()
            if hot and v > 0.5:
                cr.set_source_rgba(*Theme.ACCENT, v)
                cr.set_line_width(3)
                rrect(cr, x - 3, y - 3, w + 6, h + 6, 13)
                cr.stroke()
            # app icon + title under each card
            aid = sh.window_app(c['w'])
            pb = sh.app_icon(aid) if aid else None
            if v > 0.6:
                a = (v - 0.6) / 0.4
                if pb is not None:
                    paint_surface(cr, icon_surface(('a', aid, id(pb)), pb, 36, scale), x + w / 2 - 18, y + h - 22, a)
                if hot:
                    title = c['w'].get('title') or ''
                    tw = min(text_size(cr, title, 13, 500)[0] + 24, w + 40)
                    sh.glass.draw(cr, self, x + w / 2 - tw / 2, y + h + 18, tw, 26, 13, 'bubble', alpha=a)
                    draw_text(cr, title, x + w / 2, y + h + 22, 13, th.fg(), 500, maxw=tw - 20, align=0.5, alpha=a)
                    # close button
                    cr.set_source_rgba(0.15, 0.15, 0.17, 0.85 * a)
                    cr.arc(x + 2, y + 2, 12, 0, 2 * math.pi)
                    cr.fill()
                    glyph(cr, 'close', x + 2, y + 2, 11, (1, 1, 1), a, 1.8)

    def card_at(self, x, y):
        v = self.t.v
        for i, c in enumerate(self.cards):
            cx, cy, cw, ch = self.rect(c, v)
            if cx - 14 <= x <= cx + cw and cy - 14 <= y <= cy + ch:
                return i, (math.hypot(x - cx - 2, y - cy - 2) <= 13)
        return -1, False

    def on_motion(self, e):
        i, _ = self.card_at(e.x, e.y)
        if i != self.hot:
            self.hot = i
            self.queue_draw()

    def on_press(self, e):
        pass

    def on_release(self, e):
        i, on_close = self.card_at(e.x, e.y)
        if i < 0:
            self.dismiss()
            return
        if e.button == 2 or on_close:
            self.close_card(i)
        elif e.button == 1:
            self.choose(i)

    def close_card(self, i):
        c = self.cards.pop(i)
        self.shell.agent.cmd('close', xid=c['w']['xid'])
        self.hot = -1
        if not self.cards:
            self.dismiss()
            return
        old = {id(c): c['dst'] for c in self.cards}
        self.layout()
        self.queue_draw()

    def choose(self, i):
        c = self.cards[i]
        self.chosen = c
        xid = c['w']['xid']
        self.shell.agent.cmd('activate', xid=xid)
        self.dismiss()

    def on_key(self, e):
        k = e.keyval
        n = len(self.cards)
        if k == Gdk.KEY_Escape or (k == Gdk.KEY_Up and e.state & Gdk.ModifierType.MOD4_MASK):
            self.dismiss()
        elif n and k in (Gdk.KEY_Right, Gdk.KEY_Tab, Gdk.KEY_Down):
            self.sel = (self.sel + 1) % n
            self.hot = -1
            self.queue_draw()
        elif n and k in (Gdk.KEY_Left, Gdk.KEY_ISO_Left_Tab, Gdk.KEY_Up):
            self.sel = (self.sel - 1) % n
            self.hot = -1
            self.queue_draw()
        elif n and k in (Gdk.KEY_Return, Gdk.KEY_KP_Enter, Gdk.KEY_space):
            self.choose(self.sel)
        elif n and k in (Gdk.KEY_Delete, Gdk.KEY_w):
            self.close_card(self.sel)
            self.sel = min(self.sel, len(self.cards) - 1)


# ================================================================ Control Center
class ControlCenter(Overlay):
    W = 340

    def __init__(self, shell):
        super().__init__(shell)
        self.hits = []
        self.drag = None
        self.margin = 26
        self.wifi_list = False

    def prepare(self, wifi=False, **kw):
        self.wifi_list = wifi
        sys_ = self.shell.system
        sys_.poll()
        if wifi:
            sys_.scan_networks(self.relayout)
        self.relayout()

    def height(self):
        sys_ = self.shell.system
        pad, gap = 14, 12
        h = pad + 124 + gap
        if self.wifi_list:
            h += 30 + max(1, len(sys_.networks or [])) * 34 + gap
        h += sum(64 + gap for v in (sys_.brightness, sys_.volume) if v is not None)
        h += 64 + gap      # Liquid Glass slider
        h += 74 + gap      # buttons
        h += 80 + gap      # switches
        h += 44 + pad      # power row
        return h

    def relayout(self):
        mon = self.shell.monitor
        m = self.margin
        self.H = self.height()
        x = mon.x + mon.width - self.W - 8 - m
        y = mon.y + MenuBar.H + 6 - m
        self.place(x, y, self.W + 2 * m, self.H + 2 * m)
        self.set_shape(rounded_region(m, m, self.W, self.H, 24))
        self.queue_draw()

    def outside_content(self, e):
        m = self.margin
        return not (m <= e.x <= m + self.W and m <= e.y <= m + self.H)

    def paint(self, cr):
        sh = self.shell
        th = sh.theme
        sys_ = sh.system
        v = max(0.0, min(1.0, self.t.v))
        m = self.margin
        W = self.W
        cr.save()
        cr.translate(m + W, m)
        s = 0.9 + 0.1 * v
        cr.scale(s, s)
        cr.translate(-(m + W), -m)
        sh.glass.draw(cr, self, m, m, W, self.H, 24, 'panel', alpha=v)
        self.hits = []
        fg = th.fg()
        pad, gap = 14, 12
        x0 = m + pad
        y = m + pad
        cw = W - 2 * pad
        half = (cw - gap) / 2

        # --- connectivity module (left) + Dark Mode / Focus (right)
        mod_h = 124
        sh.glass.draw(cr, self, x0, y, half, mod_h, 18, 'control', alpha=v, shadow=False)
        rows = [('wifi', 'Wi-Fi', (sys_.ssid or ('Ethernet' if sys_.wired else 'Not Connected')) if sys_.wifi_on or sys_.wired else 'Off',
                 bool(sys_.wifi_on), sys_.wifi_on is not None),
                ('bluetooth', 'Bluetooth', 'On' if sys_.bt_on else ('Off' if sys_.bt_on is not None else 'Unavailable'),
                 bool(sys_.bt_on), sys_.bt_on is not None)]
        for i, (key, title, sub, on, avail) in enumerate(rows):
            ry = y + 12 + i * 54
            self._circle_toggle(cr, x0 + 12, ry, key, on and avail, v * (1 if avail else 0.4))
            draw_text(cr, title, x0 + 54, ry + 3, 13.5, fg, 600, maxw=half - 62, alpha=v)
            draw_text(cr, sub, x0 + 54, ry + 21, 12, th.fg2(), maxw=half - 62, alpha=v)
            if avail:
                self.hits.append(((x0 + 8, ry - 4, half - 16, 48), key))
        rx = x0 + half + gap
        th_h = (mod_h - gap) / 2
        for i, (key, title, sub, on) in enumerate([
                ('dark', 'Dark Mode', 'On' if th.dark else 'Off', th.dark),
                ('dnd', 'Do Not Disturb', 'On' if sh.prefs['dnd'] else 'Off', bool(sh.prefs['dnd']))]):
            ty = y + i * (th_h + gap)
            sh.glass.draw(cr, self, rx, ty, half, th_h, 18, 'control', alpha=v, shadow=False)
            self._circle_toggle(cr, rx + 10, ty + th_h / 2 - 17, 'moon' if key == 'dnd' else ('moon' if th.dark else 'sun'), on, v, small=True)
            draw_text(cr, title, rx + 50, ty + th_h / 2 - 17, 13, fg, 600, maxw=half - 56, alpha=v)
            draw_text(cr, sub, rx + 50, ty + th_h / 2 + 1, 12, th.fg2(), maxw=half - 56, alpha=v)
            self.hits.append(((rx, ty, half, th_h), key))
        y += mod_h + gap

        # --- Wi-Fi networks
        if self.wifi_list:
            draw_text(cr, 'Networks', x0 + 4, y + 4, 13, th.fg2(), 600, alpha=v)
            ws = 'Wi-Fi Settings…'
            draw_text(cr, ws, x0 + cw - 4, y + 4, 12.5, Theme.ACCENT, 500, align=1.0, alpha=v)
            self.hits.append(((x0 + cw - 110, y, 110, 22), 'wifi-settings'))
            y += 30
            nets = sys_.networks or []
            if not nets:
                draw_text(cr, 'Searching…' if sys_.wifi_on else 'Wi-Fi is off', x0 + 8, y + 8, 13, th.fg2(), alpha=v)
                y += 34
            for n in nets:
                glyph(cr, 'wifi', x0 + 16, y + 17, 15, Theme.ACCENT if n['active'] else fg, v * (0.4 + 0.6 * min(1, n['signal'] / 70)))
                draw_text(cr, n['ssid'], x0 + 36, y + 8, 13.5, fg, 600 if n['active'] else 400, maxw=cw - 80, alpha=v)
                if n['secure']:
                    glyph(cr, 'lock', x0 + cw - 14, y + 17, 11, th.fg2()[:3], v * 0.6)
                self.hits.append(((x0, y, cw, 34), 'net:' + n['ssid']))
                y += 34
            y += gap

        # --- sliders
        sliders = []
        if sys_.brightness is not None:
            sliders.append(('brightness', 'Display', 'sun', sys_.brightness))
        if sys_.volume is not None:
            sliders.append(('volume', 'Sound', 'speaker', 0.0 if sys_.muted else sys_.volume))
        if sys_.brightness is None:
            sliders.insert(0, ('glass2', None, None, None))
        for key, title, icon, val in sliders:
            if key == 'glass2':
                continue
            self._slider(cr, x0, y, cw, key, title, icon, val, v)
            y += 64 + gap
        if sys_.brightness is None:
            pass
        self._slider(cr, x0, y, cw, 'glass', 'Liquid Glass', 'drop', th.level, v, labels=('Clear', 'Tinted'))
        y += 64 + gap

        # --- buttons
        bw = (cw - 3 * 10) / 4
        for i, (key, title, icon) in enumerate([('screenshot', 'Screenshot', 'camera'), ('mission', 'Windows', 'windows'),
                                                ('lock', 'Lock', 'lock'), ('settings', 'Settings', 'gear')]):
            bx = x0 + i * (bw + 10)
            sh.glass.draw(cr, self, bx, y, bw, 74, 18, 'control', alpha=v, shadow=False)
            glyph(cr, icon, bx + bw / 2, y + 28, 22, fg, v, 1.7)
            draw_text(cr, title, bx + bw / 2, y + 48, 11.5, fg, 500, maxw=bw - 6, align=0.5, alpha=v)
            self.hits.append(((bx, y, bw, 74), key))
        y += 74 + gap

        # --- switches
        sh.glass.draw(cr, self, x0, y, cw, 80, 18, 'control', alpha=v, shadow=False)
        for i, (key, title, on) in enumerate([('magnify', 'Dock Magnification', bool(sh.prefs['magnify'])),
                                              ('autohide', 'Automatically Hide Dock', bool(sh.prefs['autohide']))]):
            sy = y + i * 40
            draw_text(cr, title, x0 + 14, sy + 11, 13.5, fg, alpha=v)
            self._switch(cr, x0 + cw - 58, sy + 9, on, v)
            self.hits.append(((x0, sy, cw, 40), key))
            if i == 0:
                cr.set_source_rgba(*th.fg(0.08 * v))
                cr.rectangle(x0 + 14, sy + 40, cw - 28, 1)
                cr.fill()
        y += 80 + gap

        # --- power row
        pw = (cw - 3 * 8) / 4
        for i, (key, title, icon) in enumerate([('sleep', 'Sleep', 'sleep'), ('restart', 'Restart', 'restart'),
                                                ('poweroff', 'Shut Down', 'power'), ('logout', 'Log Out', 'logout')]):
            bx = x0 + i * (pw + 8)
            sh.glass.draw(cr, self, bx, y, pw, 44, 14, 'control', alpha=v, shadow=False)
            col = Theme.RED if key == 'poweroff' else fg[:3]
            glyph(cr, icon, bx + pw / 2, y + 15, 14, col, v, 1.6)
            draw_text(cr, title, bx + pw / 2, y + 26, 10.5, col, 500, maxw=pw - 4, align=0.5, alpha=v)
            self.hits.append(((bx, y, pw, 44), key))
        cr.restore()

    def _circle_toggle(self, cr, x, y, icon, on, a, small=False):
        r = 17
        cx, cy = x + r, y + r
        if on:
            cr.set_source_rgba(*Theme.ACCENT, a)
        else:
            cr.set_source_rgba(*self.shell.theme.fg(0.12 * a))
        cr.arc(cx, cy, r, 0, 2 * math.pi)
        cr.fill()
        glyph(cr, icon, cx, cy, 17, (1, 1, 1) if on else self.shell.theme.fg()[:3], a, 1.7)

    def _switch(self, cr, x, y, on, a):
        w, h = 44, 24
        rrect(cr, x, y, w, h, h / 2)
        if on:
            cr.set_source_rgba(*Theme.GREEN, a)
        else:
            cr.set_source_rgba(*self.shell.theme.fg(0.16 * a))
        cr.fill()
        kx = x + (w - h / 2 - 2 if on else h / 2 + 2) - 0
        cr.set_source_rgba(1, 1, 1, a)
        cr.arc(kx, y + h / 2, h / 2 - 2, 0, 2 * math.pi)
        cr.fill()

    def _slider(self, cr, x, y, w, key, title, icon, val, a, labels=None):
        sh = self.shell
        th = sh.theme
        sh.glass.draw(cr, self, x, y, w, 64, 18, 'control', alpha=a, shadow=False)
        draw_text(cr, title, x + 14, y + 9, 13.5, th.fg(), 600, alpha=a)
        if labels:
            draw_text(cr, labels[1], x + w - 14, y + 10, 12, th.fg2(), align=1.0, alpha=a)
            lw = text_size(cr, labels[1], 12)[0]
            draw_text(cr, labels[0], x + w - 24 - lw, y + 10, 12, th.fg2(), align=1.0, alpha=a)
        tx, ty, tw, thh = x + 12, y + 34, w - 24, 22
        rrect(cr, tx, ty, tw, thh, thh / 2)
        cr.set_source_rgba(*th.fg(0.12 * a))
        cr.fill()
        fw = max(thh, tw * max(0.0, min(1.0, val)))
        rrect(cr, tx, ty, fw, thh, thh / 2)
        cr.set_source_rgba(1, 1, 1, (0.95 if not th.dark else 0.9) * a)
        cr.fill()
        glyph(cr, icon, tx + 12, ty + thh / 2, 12, (0.35, 0.35, 0.38), a, 1.4)
        self.hits.append(((tx, ty - 6, tw, thh + 12), 'slider:' + key))

    def hit_at(self, x, y):
        # undo the open animation's scale (it is 1.0 once open)
        for (hx, hy, hw, hh), key in self.hits:
            if hx <= x <= hx + hw and hy <= y <= hy + hh:
                return key, (hx, hy, hw, hh)
        return None, None

    def on_press(self, e):
        if self.outside_content(e):
            self.dismiss()
            return
        key, r = self.hit_at(e.x, e.y)
        if key and key.startswith('slider:'):
            self.drag = (key[7:], r)
            self._slide(e.x)

    def on_motion(self, e):
        if self.drag:
            self._slide(e.x)

    def _slide(self, x):
        key, (hx, hy, hw, hh) = self.drag
        v = max(0.0, min(1.0, (x - hx) / hw))
        sh = self.shell
        if key == 'glass':
            sh.prefs['glass'] = round(v, 3)
            sh.restyle()
        elif key == 'volume':
            sh.system.set_volume(v)
        elif key == 'brightness':
            sh.system.set_brightness(max(0.02, v))
        self.queue_draw()

    def on_release(self, e):
        if self.drag:
            self.drag = None
            return
        key, _ = self.hit_at(e.x, e.y)
        if not key:
            return
        sh = self.shell
        sys_ = sh.system
        if key == 'wifi':
            if sys_.wifi_on and not self.wifi_list:
                self.wifi_list = True
                sys_.scan_networks(self.relayout)
                self.relayout()
            else:
                sys_.set_wifi(not sys_.wifi_on)
        elif key == 'bluetooth':
            sys_.set_bt(not sys_.bt_on)
        elif key == 'wifi-settings':
            self.dismiss(then=sh.wifi_settings)
        elif key.startswith('net:'):
            sys_.connect_wifi(key[4:])
            sh.toast('Joining “%s”…' % key[4:])
        elif key == 'dark':
            sh.set_dark(not sh.theme.dark)
        elif key == 'dnd':
            sh.toggle_pref('dnd')
        elif key in ('magnify', 'autohide'):
            sh.toggle_pref(key)
        elif key == 'screenshot':
            self.dismiss(then=lambda: GLib.timeout_add(350, lambda: (sh.screenshot(area=False), False)[1]))
        elif key == 'mission':
            self.dismiss(then=sh.mission.open)
        elif key == 'lock':
            self.dismiss(then=sh.lock)
        elif key == 'settings':
            self.dismiss(then=sh.settings)
        elif key in ('sleep', 'restart', 'poweroff', 'logout'):
            self.dismiss(then=lambda: sh.power(key))
        self.queue_draw()

    def on_key(self, e):
        if e.keyval == Gdk.KEY_Escape:
            self.dismiss()


# ================================================================ notifications
class Banners(ShellWindow):
    W = 360

    def __init__(self, shell):
        super().__init__(shell, 'popup')
        self.items = []  # dicts: n, x Spring, y Spring, die_at
        self.hover = None
        self.margin = 22
        mon = shell.monitor
        self.place(mon.x + mon.width - self.W - 10 - self.margin, mon.y + MenuBar.H + 4, self.W + 2 * self.margin, 10)

    def card_h(self, n):
        return 92 if len(re.sub(r'<[^>]+>', '', n.get('body') or '')) > 60 else 76

    def post(self, n):
        sh = self.shell
        if sh.prefs['dnd'] and int(n.get('urgency', 1)) < 2:
            return
        self.items = [b for b in self.items if b['n']['nid'] != n['nid']]
        to = n.get('timeout', -1)
        life = 6.0 if to is None or to < 0 else (to / 1000.0 if to > 0 else 1e9)
        if int(n.get('urgency', 1)) >= 2:
            life = 1e9
        b = {'n': n, 'x': Spring(1.0, 340, 0.88), 'y': Spring(0.0, 380, 0.9), 'die': time.monotonic() + life, 'pb': None}
        b['x'].to(0.0)
        self.items.insert(0, b)
        self.items = self.items[:4]
        self.relayout()
        self.show_all()
        self.animate()
        GLib.timeout_add(500, self._expire)

    def _expire(self):
        now = time.monotonic()
        alive = False
        for b in self.items:
            if b['die'] < now and b is not self.hover and b['x'].target == 0.0:
                b['x'].to(1.1)
            alive = True
        self.animate()
        return alive

    def closed(self, nid):
        for b in self.items:
            if b['n']['nid'] == nid:
                b['x'].to(1.1)
        self.animate()

    def tuck(self):
        for b in self.items:
            b['x'].to(1.1)
        self.animate()

    def relayout(self):
        y = 0
        for b in self.items:
            b['y'].to(y)
            y += self.card_h(b['n']) + 10
        h = max(10, y + 2 * self.margin)
        self.place(self.x0, self.y0, self.w0, h)
        self.update_shape()

    def update_shape(self):
        m = self.margin
        reg = cairo.Region()
        for b in self.items:
            x = m + b['x'].v * (self.W + 40)
            reg.union(rounded_region(x, m + b['y'].v, self.W, self.card_h(b['n']), 18))
        self.set_shape(reg)
        inp = cairo.Region()
        for b in self.items:
            inp.union(cairo.RectangleInt(int(m), int(m + b['y'].v), self.W, self.card_h(b['n'])))
        self.set_input(inp)

    def step(self, dt):
        moving = False
        for b in self.items:
            moving |= b['x'].step(dt)
            moving |= b['y'].step(dt)
        gone = [b for b in self.items if b['x'].target > 1.0 and b['x'].v > 1.0]
        if gone:
            for b in gone:
                self.items.remove(b)
            self.relayout()
            moving = True
        self.update_shape()
        if not self.items:
            self.hide()
            return False
        return moving

    def paint(self, cr):
        m = self.margin
        for b in self.items:
            x = m + b['x'].v * (self.W + 40)
            y = m + b['y'].v
            h = self.card_h(b['n'])
            a = max(0.0, min(1.0, 1.2 - b['x'].v))
            NoticeCard.draw(self.shell, cr, self, b, x, y, self.W, h, a, hover=b is self.hover)

    def at(self, x, y):
        m = self.margin
        for b in self.items:
            if m <= x <= m + self.W and m + b['y'].v <= y <= m + b['y'].v + self.card_h(b['n']):
                return b
        return None

    def on_motion(self, e):
        b = self.at(e.x, e.y)
        if b is not self.hover:
            self.hover = b
            if b:
                b['die'] = max(b['die'], time.monotonic() + 3)
            self.queue_draw()

    def on_leave(self, e):
        self.hover = None
        self.queue_draw()

    def on_release(self, e):
        b = self.at(e.x, e.y)
        if b is None:
            return
        sh = self.shell
        m = self.margin
        act = NoticeCard.hit(b, e.x - m, e.y - m - b['y'].v, self.W, self.card_h(b['n']))
        nid = b['n']['nid']
        if act == '__close':
            sh.agent.cmd('notif_close', nid=nid)
            b['x'].to(1.1)
        elif act:
            sh.agent.cmd('notif_action', nid=nid, action=act)
            b['x'].to(1.1)
        else:
            sh.agent.cmd('notif_action', nid=nid, action='default')
            b['x'].to(1.1)
        self.animate()


class NoticeCard:
    @staticmethod
    def icon(shell, b):
        n = b['n']
        if b.get('pb') is None:
            pb = pixbuf_from_b64(n.get('icon'))
            if pb is None:
                aid = shell.app_id_for_name(n.get('app', ''))
                pb = shell.app_icon(aid) if aid else None
            b['pb'] = pb or False
        return b['pb'] or None

    @staticmethod
    def draw(sh, cr, win, b, x, y, w, h, a, hover=False):
        th = sh.theme
        n = b['n']
        sh.glass.draw(cr, win, x, y, w, h, 18, 'card', alpha=a)
        pb = NoticeCard.icon(sh, b)
        if pb is not None:
            paint_surface(cr, icon_surface(('n', n['nid'], id(pb)), pb, 36, win.scale), x + 14, y + 14, a)
        else:
            cr.set_source_rgba(*Theme.ACCENT, 0.8 * a)
            rrect(cr, x + 14, y + 14, 36, 36, 9)
            cr.fill()
        tx = x + 62
        draw_text(cr, (n.get('app') or 'Notification'), tx, y + 12, 12, th.fg2(), 600, maxw=w - 140, alpha=a)
        when = b.get('when') or datetime.datetime.now().strftime('%-I:%M %p')
        b['when'] = when
        draw_text(cr, when, x + w - 14, y + 12, 11.5, th.fg2(), align=1.0, alpha=a)
        draw_text(cr, n.get('summary') or '', tx, y + 29, 14, th.fg(), 600, maxw=w - 76 - (120 if hover and n.get('actions') else 0), alpha=a)
        body = re.sub(r'<[^>]+>', '', n.get('body') or '')
        room = 120 if hover and any(p[0] != 'default' for p in (n.get('actions') or [])) else 0
        draw_text(cr, body, tx, y + 48, 13, th.fg(), maxw=w - 76 - room, lines=2 if h > 80 else 1, alpha=a * 0.85)
        if hover:
            cr.set_source_rgba(*th.fg(0.75 * a))
            cr.arc(x + 4, y + 4, 10, 0, 2 * math.pi)
            cr.fill()
            glyph(cr, 'close', x + 4, y + 4, 9, (1, 1, 1) if not th.dark else (0.1, 0.1, 0.1), a, 1.6)
            acts = [p for p in (n.get('actions') or []) if p[0] != 'default'][:2]
            by = y + (h - (len(acts) * 30 - 6)) / 2
            b['btns'] = {}
            for key, label in acts:
                bw = min(110, text_size(cr, label, 12.5, 500)[0] + 24)
                bx = x + w - bw - 12
                sh.glass.draw(cr, win, bx, by, bw, 24, 12, 'bubble', alpha=a, shadow=False)
                draw_text(cr, label, bx + bw / 2, by + 4, 12.5, th.fg(), 600, maxw=bw - 10, align=0.5, alpha=a)
                b['btns'][key] = (bx - x, by - y, bw, 24)
                by += 30

    @staticmethod
    def hit(b, lx, ly, w, h):
        if math.hypot(lx - 4, ly - 4) <= 12:
            return '__close'
        for key, (bx, by, bw, bh) in (b.get('btns') or {}).items():
            if bx <= lx <= bx + bw and by <= ly <= by + bh:
                return key
        return None


class NotificationCenter(Overlay):
    W = 360

    def __init__(self, shell):
        super().__init__(shell)
        self.history = []  # newest first: dicts like banner items
        self.scroll = 0.0
        self.margin = 20
        self.hits = []

    def add(self, n):
        self.history = [b for b in self.history if b['n']['nid'] != n['nid']]
        self.history.insert(0, {'n': n, 'when': datetime.datetime.now().strftime('%-I:%M %p'), 'pb': None})
        self.history = self.history[:50]
        if self.shown:
            self.queue_draw()

    def remove(self, nid):
        self.history = [b for b in self.history if b['n']['nid'] != nid]
        if self.shown:
            self.queue_draw()

    def prepare(self, **kw):
        self.shell.banners.tuck()
        mon = self.shell.monitor
        m = self.margin
        self.place(mon.x + mon.width - self.W - 8 - m, mon.y + MenuBar.H + 6 - m, self.W + 2 * m, mon.height - MenuBar.H - 14 + 2 * m)
        self.scroll = 0.0
        self.set_shape(cairo.Region(cairo.RectangleInt(0, 0, self.w0, self.h0)))

    def outside_content(self, e):
        return e.x < self.margin - 4

    def paint(self, cr):
        sh = self.shell
        th = sh.theme
        v = max(0.0, min(1.0, self.t.v))
        m = self.margin
        off = (1 - v) * (self.W + 40)
        # a soft shade so the white headings read over any window
        g = cairo.LinearGradient(0, 0, self.w0, 0)
        g.add_color_stop_rgba(0, 0, 0, 0, 0)
        g.add_color_stop_rgba(1, 0, 0, 0, 0.30 * v)
        cr.set_source(g)
        cr.paint()
        cr.save()
        cr.translate(off, -self.scroll)
        x = m
        y = m + 6
        now = datetime.datetime.now()
        draw_text(cr, now.strftime('%A, %B %-d'), x + 4, y, 28, (1, 1, 1), 650, alpha=v, shadow=0.35)
        y += 50
        # calendar card
        ch = 210
        sh.glass.draw(cr, self, x, y, self.W, ch, 22, 'card', alpha=v)
        draw_text(cr, now.strftime('%B').upper(), x + 18, y + 14, 12.5, Theme.RED, 700, alpha=v)
        cal = calendar.Calendar(firstweekday=6)
        cw = (self.W - 30) / 7
        for i, d in enumerate(['S', 'M', 'T', 'W', 'T', 'F', 'S']):
            draw_text(cr, d, x + 15 + cw * i + cw / 2, y + 38, 11.5, th.fg2(), 600, align=0.5, alpha=v)
        for r, week in enumerate(cal.monthdayscalendar(now.year, now.month)):
            for c, day in enumerate(week):
                if not day:
                    continue
                cx = x + 15 + cw * c + cw / 2
                cy = y + 62 + r * 24
                if day == now.day:
                    cr.set_source_rgba(*Theme.RED, v)
                    cr.arc(cx, cy + 9, 11, 0, 2 * math.pi)
                    cr.fill()
                draw_text(cr, str(day), cx, cy, 13, (1, 1, 1) if day == now.day else th.fg()[:3],
                          600 if day == now.day else 400, align=0.5, alpha=v)
        y += ch + 18
        draw_text(cr, 'Notifications', x + 4, y, 15, (1, 1, 1), 650, alpha=v, shadow=0.35)
        self.hits = []
        if self.history:
            lw = 86
            sh.glass.draw(cr, self, x + self.W - lw, y - 3, lw, 24, 12, 'control', alpha=v, shadow=False)
            draw_text(cr, 'Clear All', x + self.W - lw / 2, y + 1, 12.5, th.fg(), 500, align=0.5, alpha=v)
            self.hits.append(((x + self.W - lw + off, y - 3 - self.scroll, lw, 24), 'clear', None))
        y += 32
        if not self.history:
            draw_text(cr, 'No Notifications', x + self.W / 2, y + 20, 14, (1, 1, 1), 500, align=0.5, alpha=v * 0.8, shadow=0.3)
        for b in self.history:
            h = 92 if len(re.sub(r'<[^>]+>', '', b['n'].get('body') or '')) > 60 else 76
            NoticeCard.draw(sh, cr, self, b, x, y, self.W, h, v, hover=getattr(self, 'hover', None) is b)
            self.hits.append(((x + off, y - self.scroll, self.W, h), 'card', b))
            y += h + 10
        self.content_h = y + self.scroll
        cr.restore()

    def on_motion(self, e):
        hv = None
        for (hx, hy, hw, hh), kind, b in self.hits:
            if kind == 'card' and hx <= e.x <= hx + hw and hy <= e.y <= hy + hh:
                hv = b
        if hv is not getattr(self, 'hover', None):
            self.hover = hv
            self.queue_draw()

    def on_scroll(self, e):
        dy = 0
        if e.direction == Gdk.ScrollDirection.DOWN:
            dy = 60
        elif e.direction == Gdk.ScrollDirection.UP:
            dy = -60
        elif e.direction == Gdk.ScrollDirection.SMOOTH:
            ok, dx, d = e.get_scroll_deltas()
            dy = d * 40
        mx = max(0.0, getattr(self, 'content_h', 0) - self.h0 + 40)
        self.scroll = max(0.0, min(mx, self.scroll + dy))
        self.queue_draw()

    def on_release(self, e):
        sh = self.shell
        for (hx, hy, hw, hh), kind, b in self.hits:
            if hx <= e.x <= hx + hw and hy <= e.y <= hy + hh:
                if kind == 'clear':
                    for x in self.history:
                        sh.agent.cmd('notif_close', nid=x['n']['nid'])
                    self.history = []
                elif kind == 'card':
                    act = NoticeCard.hit(b, e.x - hx, e.y - hy, hw, hh)
                    nid = b['n']['nid']
                    if act == '__close':
                        sh.agent.cmd('notif_close', nid=nid)
                        self.remove(nid)
                    else:
                        sh.agent.cmd('notif_action', nid=nid, action=act or 'default')
                        self.remove(nid)
                        self.dismiss()
                self.queue_draw()
                return

    def on_key(self, e):
        if e.keyval == Gdk.KEY_Escape:
            self.dismiss()


# ================================================================ cards: toast, confirm, welcome
class Card(Overlay):
    """A centred glass card (toast, confirmation, welcome)."""

    def __init__(self, shell, w, h, grab=True):
        super().__init__(shell)
        self.cw, self.ch = w, h
        self.margin = 30
        self.wants_grab = grab
        self.buttons = []

    def prepare(self, **kw):
        mon = self.shell.monitor
        m = self.margin
        self.place(mon.x + (mon.width - self.cw) / 2 - m, mon.y + (mon.height - self.ch) / 2 - m - 40, self.cw + 2 * m, self.ch + 2 * m)
        self.set_shape(rounded_region(m, m, self.cw, self.ch, 26))

    def grab(self, tries=12):
        if self.wants_grab:
            super().grab(tries)

    def frame(self, cr):
        v = max(0.0, min(1.0, self.t.v))
        m = self.margin
        cr.translate(m + self.cw / 2, m + self.ch / 2)
        s = 0.92 + 0.08 * v
        cr.scale(s, s)
        cr.translate(-(m + self.cw / 2), -(m + self.ch / 2))
        self.shell.glass.draw(cr, self, m, m, self.cw, self.ch, 26, 'panel', alpha=v)
        return v, m

    def button(self, cr, x, y, w, label, key, primary=False, danger=False, v=1.0):
        th = self.shell.theme
        if primary:
            rrect(cr, x, y, w, 34, 17)
            cr.set_source_rgba(*(Theme.RED if danger else Theme.ACCENT), v)
            cr.fill()
            draw_text(cr, label, x + w / 2, y + 8, 13.5, (1, 1, 1), 600, align=0.5, alpha=v)
        else:
            self.shell.glass.draw(cr, self, x, y, w, 34, 17, 'control', alpha=v, shadow=False)
            draw_text(cr, label, x + w / 2, y + 8, 13.5, th.fg(), 500, align=0.5, alpha=v)
        self.buttons.append(((x, y, w, 34), key))

    def button_at(self, x, y):
        for (bx, by, bw, bh), key in self.buttons:
            if bx <= x <= bx + bw and by <= y <= by + bh:
                return key
        return None

    def outside_content(self, e):
        m = self.margin
        return not (m <= e.x <= m + self.cw and m <= e.y <= m + self.ch)


class Confirm(Card):
    TEXT = {
        'restart': ('Are you sure you want to restart your computer now?', 'Restart'),
        'poweroff': ('Are you sure you want to shut down your computer now?', 'Shut Down'),
        'logout': ('Are you sure you want to quit all apps and log out now?', 'Log Out'),
    }

    def __init__(self, shell):
        super().__init__(shell, 380, 178)
        self.what = None
        self.deadline = 0

    def prepare(self, what='poweroff', **kw):
        super().prepare()
        self.what = what
        self.deadline = time.monotonic() + 60
        GLib.timeout_add(500, self._tick_count)

    def _tick_count(self):
        if not self.shown:
            return False
        if time.monotonic() >= self.deadline:
            self.dismiss(then=lambda: self.shell.do_power(self.what))
            return False
        self.queue_draw()
        return True

    def paint(self, cr):
        th = self.shell.theme
        self.buttons = []
        cr.save()
        v, m = self.frame(cr)
        q, label = self.TEXT.get(self.what, ('', 'OK'))
        glyph(cr, {'restart': 'restart', 'poweroff': 'power', 'logout': 'logout'}.get(self.what, 'power'),
              m + 34, m + 36, 26, th.fg(), v, 2.0)
        draw_text(cr, q, m + 62, m + 20, 14.5, th.fg(), 600, maxw=self.cw - 80, lines=2, alpha=v)
        left = max(0, int(self.deadline - time.monotonic()))
        draw_text(cr, 'If you do nothing, this happens in %d seconds.' % left, m + 62, m + 64, 12.5, th.fg2(),
                  maxw=self.cw - 80, lines=2, alpha=v)
        bw = 120
        self.button(cr, m + self.cw - 2 * bw - 30, m + self.ch - 52, bw, 'Cancel', 'cancel', v=v)
        self.button(cr, m + self.cw - bw - 18, m + self.ch - 52, bw, label, 'ok', primary=True, danger=self.what == 'poweroff', v=v)
        cr.restore()

    def on_release(self, e):
        k = self.button_at(e.x, e.y)
        if k == 'cancel':
            self.dismiss()
        elif k == 'ok':
            w = self.what
            self.dismiss(then=lambda: self.shell.do_power(w))

    def on_key(self, e):
        if e.keyval == Gdk.KEY_Escape:
            self.dismiss()
        elif e.keyval in (Gdk.KEY_Return, Gdk.KEY_KP_Enter):
            w = self.what
            self.dismiss(then=lambda: self.shell.do_power(w))


SHORTCUTS = [
    ('Super + Space', 'Spotlight: apps, files, actions, maths, web'),
    ('Super + A', 'Apps'),
    ('Super + Up', 'Mission Control (all windows)'),
    ('Super + N', 'Notification Center'),
    ('Super + C', 'Control Center'),
    ('Ctrl + F2', 'Use the menu bar with the keyboard'),
    ('Super + Left / Right', 'Tile the window to a half'),
    ('Super + Down / Ctrl+Super+F', 'Restore / fill the screen'),
    ('Super + Q  ·  Super + W', 'Quit the app  ·  close the window'),
    ('Super + H  ·  Super + M', 'Hide the app  ·  minimise the window'),
    ('Super + D', 'Show the desktop'),
    ('Super + E · T · B', 'Files · Terminal · Browser'),
    ('Super + L', 'Lock the screen'),
    ('Shift + Super + 3 / 4', 'Screenshot: screen / area'),
    ('Shift + Super + D', 'Dark Mode on or off'),
    ('Alt + Tab', 'Switch windows'),
    ('Super + /', 'This list'),
]


class Welcome(Card):
    def __init__(self, shell):
        super().__init__(shell, 560, 120 + 26 * len(SHORTCUTS) + 70)

    def paint(self, cr):
        th = self.shell.theme
        self.buttons = []
        cr.save()
        v, m = self.frame(cr)
        glyph(cr, 'logo', m + 40, m + 42, 30, th.fg(), v)
        draw_text(cr, 'Welcome to Ubuntu Desk', m + 72, m + 22, 22, th.fg(), 700, alpha=v)
        draw_text(cr, 'Your Linux, with a Liquid Glass desktop. Super is the Windows key.', m + 72, m + 52, 13, th.fg2(),
                  maxw=self.cw - 96, alpha=v)
        y = m + 96
        for keys, what in SHORTCUTS:
            draw_text(cr, keys, m + 34, y, 13, th.fg(), 600, maxw=200, alpha=v)
            draw_text(cr, what, m + 246, y, 13, th.fg(), maxw=self.cw - 270, alpha=v * 0.85)
            y += 26
        self.button(cr, m + self.cw - 160, m + self.ch - 54, 136, 'Get Started', 'ok', primary=True, v=v)
        cr.restore()

    def on_release(self, e):
        if self.button_at(e.x, e.y) == 'ok':
            self.shell.prefs['welcomed'] = True
            self.dismiss()

    def on_key(self, e):
        if e.keyval in (Gdk.KEY_Escape, Gdk.KEY_Return, Gdk.KEY_KP_Enter):
            self.shell.prefs['welcomed'] = True
            self.dismiss()


class Toast(ShellWindow):
    def __init__(self, shell):
        super().__init__(shell, 'popup')
        self.msg = ''
        self.t = Spring(0.0, 380, 0.9)
        self.timer = None
        self.margin = 20

    def show_msg(self, msg, secs=2.4):
        self.msg = msg
        tmp = cairo.Context(cairo.ImageSurface(cairo.FORMAT_ARGB32, 1, 1))
        w = min(520, text_size(tmp, msg, 14, 500)[0] + 40)
        mon = self.shell.monitor
        m = self.margin
        self.cw = w
        bottom = self.shell.dock.reserve() + 30
        self.place(mon.x + (mon.width - w) / 2 - m, mon.y + mon.height - bottom - 44 - m, w + 2 * m, 40 + 2 * m)
        self.set_shape(rounded_region(m, m, w, 40, 20))
        self.set_input(cairo.Region())
        self.show_all()
        self.t.to(1.0)
        self.animate()
        if self.timer:
            GLib.source_remove(self.timer)
        self.timer = GLib.timeout_add(int(secs * 1000), self._out)

    def _out(self):
        self.timer = None
        self.t.to(0.0)
        self.animate()
        return False

    def step(self, dt):
        moving = self.t.step(dt)
        if self.t.target == 0.0 and self.t.v < 0.02:
            self.hide()
            return False
        return moving

    def paint(self, cr):
        v = max(0.0, min(1.0, self.t.v))
        m = self.margin
        cr.translate(0, (1 - v) * 16)
        self.shell.glass.draw(cr, self, m, m, self.cw, 40, 20, 'bubble', alpha=v)
        draw_text(cr, self.msg, m + self.cw / 2, m + 11, 14, self.shell.theme.fg(), 500, maxw=self.cw - 24, align=0.5, alpha=v)


# ================================================================ the shell
class Shell:
    DEFAULT_PINS = [
        ['thunar.desktop', 'org.xfce.thunar.desktop', 'org.gnome.Nautilus.desktop', 'nemo.desktop', 'pcmanfm.desktop',
         'org.kde.dolphin.desktop', 'caja.desktop'],
        ['@apps'],
        ['@browser'],
        ['xfce4-terminal.desktop', 'org.gnome.Terminal.desktop', 'org.gnome.Console.desktop', 'org.kde.konsole.desktop',
         'mate-terminal.desktop', 'xterm.desktop'],
        ['org.xfce.mousepad.desktop', 'mousepad.desktop', 'org.gnome.TextEditor.desktop', 'org.gnome.gedit.desktop',
         'pluma.desktop', 'org.kde.kate.desktop'],
        ['org.xfce.ristretto.desktop', 'ristretto.desktop', 'org.gnome.Loupe.desktop', 'org.gnome.eog.desktop', 'eom.desktop'],
        ['galculator.desktop', 'org.gnome.Calculator.desktop', 'gnome-calculator.desktop', 'mate-calc.desktop'],
        ['org.xfce.taskmanager.desktop', 'xfce4-taskmanager.desktop', 'org.gnome.SystemMonitor.desktop',
         'gnome-system-monitor.desktop'],
        ['xfce-settings-manager.desktop', 'org.xfce.settings.manager.desktop', 'gnome-control-center.desktop',
         'org.gnome.Settings.desktop'],
    ]
    BROWSERS = ['firefox.desktop', 'firefox_firefox.desktop', 'org.mozilla.firefox.desktop', 'firefox-esr.desktop',
                'google-chrome.desktop', 'chromium.desktop', 'chromium_chromium.desktop', 'chromium-browser.desktop',
                'brave-browser.desktop', 'microsoft-edge.desktop', 'org.gnome.Epiphany.desktop', 'vivaldi-stable.desktop']

    def __init__(self):
        self.prefs = Prefs()
        self.theme = Theme(self.prefs)
        self.glass = Glass(self)
        disp = Gdk.Display.get_default()
        mon = disp.get_primary_monitor() or disp.get_monitor(0)
        self.monitor = mon.get_geometry()
        self.apps = []
        self.app_map = {}
        self.icons = {}
        self.windows = []
        self.active_xid = 0
        self.app_name = ''
        self.menu_items = []
        self.menu_xid = 0
        self.browser = ''
        self.refreshing = False
        self.system = System(self.status_changed)
        self.agent = AgentLink(self)

        self.desktop = Desktop(self)
        self.menubar = MenuBar(self)
        self.dock = Dock(self)
        self.banners = Banners(self)
        self.spotlight = Spotlight(self)
        self.launchpad = Launchpad(self)
        self.mission = Mission(self)
        self.control_center = ControlCenter(self)
        self.notification_center = NotificationCenter(self)
        self.confirm = Confirm(self)
        self.welcome = Welcome(self)
        self.toaster = Toast(self)
        self.overlays = [self.spotlight, self.launchpad, self.mission, self.control_center, self.notification_center,
                         self.confirm, self.welcome]
        self.load_wallpaper()
        self.dock.rebuild()
        if self.prefs['autohide']:
            self.dock.hide.to(1.0, snap=True)
        self.bind_keys()
        Gdk.Screen.get_default().connect('monitors-changed', lambda *_: self.monitors_changed())
        if not self.prefs['welcomed']:
            GLib.timeout_add(1500, lambda: (self.welcome.open(), False)[1])

    # ---------------------------------------------------------------- wallpaper/theme
    def wallpaper_path(self):
        p = self.prefs['wallpaper']
        if p and os.path.exists(p):
            return p
        name = 'wallpaper-silk-dark.jpg' if self.theme.dark else 'wallpaper-silk.jpg'
        for d in (SHARE, '/usr/share/ubuntudesk-pc', '/usr/share/backgrounds/ubuntudesk'):
            for n in (name, name.replace('wallpaper-', '')):
                f = os.path.join(d, n)
                if os.path.exists(f):
                    return f
        return None

    def load_wallpaper(self):
        p = self.wallpaper_path()
        pb = None
        if p:
            try:
                pb = GdkPixbuf.Pixbuf.new_from_file_at_scale(p, max(1920, self.monitor.width), -1, True)
            except GLib.Error as e:
                log('wallpaper', e)
        self.desktop.set_wallpaper(pb)
        self.glass.set_wallpaper(pb, self.monitor.width, self.monitor.height)
        self.restyle()

    def restyle(self):
        for w in (self.menubar, self.dock, self.banners) + tuple(self.overlays):
            w.queue_draw()

    def set_dark(self, dark):
        self.prefs['dark'] = bool(dark)
        self.agent.cmd('appearance', mode='Dark' if dark else 'Light')
        self.load_wallpaper()
        self.control_center.queue_draw()

    def toggle_pref(self, key):
        self.prefs[key] = not self.prefs[key]
        if key == 'autohide':
            self.dock.autohide_changed()
        self.dock.rebuild()
        self.control_center.queue_draw()

    def monitors_changed(self):
        disp = Gdk.Display.get_default()
        mon = disp.get_primary_monitor() or disp.get_monitor(0)
        self.monitor = mon.get_geometry()
        m = self.monitor
        self.desktop.place(m.x, m.y, m.width, m.height)
        self.menubar.place(m.x, m.y, m.width, MenuBar.H)
        self.dock.place(m.x, m.y + m.height - self.dock.wh, m.width, self.dock.wh)
        for o in (self.launchpad, self.mission):
            o.place(m.x, m.y, m.width, m.height)
        self.load_wallpaper()
        self.dock.update_regions()
        self.send_margins()

    # ---------------------------------------------------------------- agent events
    def on_agent_connected(self):
        self.agent.cmd('hello')
        self.agent.cmd('apps', size=192)
        self.agent.cmd('prefs', maximize_new=False)
        self.send_margins()

    def send_margins(self):
        k = self.menubar.get_scale_factor() or 1
        self.agent.cmd('margins', top=int(MenuBar.H * k), bottom=int(self.dock.reserve() * k))

    def on_event(self, m):
        ev = m.get('ev')
        if ev == 'hello':
            self.browser = m.get('browser') or ''
            self.dock.rebuild()
        elif ev == 'apps':
            self.apps = m.get('apps') or []
            self.app_map = {a['id']: a for a in self.apps}
            self.icons = {}
            _surf_cache.clear()
            self.dock.rebuild()
            self.launchpad.queue_draw()
        elif ev == 'apps_changed':
            self.agent.cmd('apps', size=192)
        elif ev == 'windows':
            self.windows = m.get('list') or []
            prev = self.active_xid
            self.active_xid = int(m.get('active') or 0)
            if not any(w['xid'] == self.active_xid for w in self.windows):
                self.active_xid = 0
            self.app_name = m.get('app_name') or ''
            if self.active_xid != prev:
                self.menu_items = []
                self.menu_xid = self.active_xid
                if self.active_xid:
                    self.agent.cmd('menu', xid=self.active_xid)
            self.dock.landed()
            self.menubar.queue_draw()
        elif ev == 'menu':
            xid = int(m.get('xid') or 0)
            if xid != self.active_xid:
                return
            if m.get('parent') is None:
                self.menu_items = m.get('items') or []
                self.menu_xid = xid
            else:
                self._graft(self.menu_items, int(m['parent']), m.get('items') or [])
            self.menubar.queue_draw()
            self.menubar.refresh_open_menu()
        elif ev == 'menu_changed':
            if int(m.get('xid') or 0) == self.active_xid:
                self.agent.cmd('menu', xid=self.active_xid)
        elif ev == 'notify':
            self.banners.post(m)
            self.notification_center.add(m)
        elif ev == 'notify_closed':
            self.banners.closed(m.get('nid'))
            self.notification_center.remove(m.get('nid'))
        elif ev == 'search':
            self.spotlight.files_arrived(m.get('q', ''), m.get('files') or [])

    def _graft(self, items, parent, kids):
        for it in items:
            if it.get('id') == parent:
                it['children'] = kids
                return True
            if self._graft(it.get('children') or [], parent, kids):
                return True
        return False

    def status_changed(self):
        self.menubar.queue_draw()
        if self.control_center.shown:
            self.control_center.relayout()

    # ---------------------------------------------------------------- apps
    def app_by_id(self, aid):
        return self.app_map.get(aid)

    def app_icon(self, aid):
        if aid in self.icons:
            return self.icons[aid]
        a = self.app_map.get(aid)
        pb = pixbuf_from_b64(a.get('icon')) if a else None
        self.icons[aid] = pb
        return pb

    def class_icon(self, cls):
        if not cls:
            return None
        key = 'cls:' + cls
        if key not in self.icons:
            self.icons[key] = theme_icon([cls.lower(), cls, 'application-x-executable'], 128)
        return self.icons[key]

    def app_id_for_name(self, name):
        n = (name or '').lower()
        for a in self.apps:
            if a['name'].lower() == n or a['id'].lower().startswith(n):
                return a['id']
        return None

    def window_app(self, w):
        return w.get('app') or ('cls:' + (w.get('cls') or w.get('title') or '?'))

    def windows_of(self, aid):
        return [w for w in self.windows if self.window_app(w) == aid]

    def pins(self):
        p = self.prefs['pins']
        if p is not None:
            return p
        out = []
        for cands in self.DEFAULT_PINS:
            if cands == ['@apps']:
                out.append('@apps')
                continue
            if cands == ['@browser']:
                cands = ([self.browser] if self.browser else []) + self.BROWSERS
            for c in cands:
                if c in self.app_map:
                    out.append(c)
                    break
        return out

    def set_pinned(self, aid, pin):
        p = list(self.pins())
        if pin and aid not in p:
            p.append(aid)
        elif not pin and aid in p:
            p.remove(aid)
        self.prefs['pins'] = p
        self.dock.rebuild()

    def launch_app(self, aid):
        self.agent.cmd('launch', app=aid)
        for it in self.dock.items:
            if it.key == aid:
                it.bouncing = True
                it.bounce_t = time.monotonic()
                self.dock.animate()

    def open_uri(self, uri):
        self.agent.cmd('launch', uri=uri)

    # ---------------------------------------------------------------- menus
    def flat_menu_items(self):
        out = []

        def walk(items, path):
            for it in items or []:
                if it.get('type') == 'separator' or not it.get('visible', True):
                    continue
                if it.get('children'):
                    walk(it['children'], path + [it.get('label', '')])
                elif path:
                    out.append((path, it))
        walk(self.menu_items, [])
        return out

    def agent_menu_items(self, top):
        xid = self.menu_xid
        kids = top.get('children') or []
        # ask the app for fresh items (checkmarks, enabled state) when the user opens the menu;
        # the reply updates the open menu in place without asking again
        if top.get('submenu') and not self.refreshing:
            self.agent.cmd('menu_open', xid=xid, item=top['id'])
        if not kids:
            return [MenuItem('Loading…', enabled=False)]
        return self._convert(kids, xid)

    def _convert(self, items, xid):
        out = []
        for it in items:
            if not it.get('visible', True):
                continue
            if it.get('type') == 'separator':
                if out and not out[-1].separator:
                    out.append(SEP)
                continue
            checked = None
            if it.get('toggle') in ('checkmark', 'radio'):
                checked = it.get('state') == 1
            if it.get('submenu') or it.get('children'):
                kids = it.get('children') or []

                def sub(it=it, kids=kids):
                    if not kids:
                        if not self.refreshing:
                            self.agent.cmd('menu_open', xid=xid, item=it['id'])
                        return [MenuItem('Loading…', enabled=False)]
                    return self._convert(kids, xid)
                out.append(MenuItem(it.get('label', ''), submenu=sub, enabled=it.get('enabled', True)))
            else:
                iid = it['id']
                out.append(MenuItem(it.get('label', ''), (lambda iid=iid: self.agent.cmd('menu_click', xid=xid, item=iid)),
                                    shortcut=it.get('shortcut', ''), enabled=it.get('enabled', True), checked=checked,
                                    agent_id=iid))
        while out and out[-1].separator:
            out.pop()
        return out

    def logo_menu_items(self):
        return [
            MenuItem('About This Computer', self.about),
            SEP,
            MenuItem('System Settings…', self.settings, '⌘,'),
            MenuItem('Software…', self.software),
            SEP,
            MenuItem('Force Quit…', lambda: self.launch_first(['org.xfce.taskmanager.desktop', 'xfce4-taskmanager.desktop',
                                                               'org.gnome.SystemMonitor.desktop', 'gnome-system-monitor.desktop'])),
            SEP,
            MenuItem('Sleep', lambda: self.do_power('sleep')),
            MenuItem('Restart…', lambda: self.power('restart')),
            MenuItem('Shut Down…', lambda: self.power('poweroff')),
            SEP,
            MenuItem('Lock Screen', self.lock, 'Super L'),
            MenuItem('Log Out %s…' % self.user_name(), lambda: self.power('logout')),
        ]

    @staticmethod
    def user_name():
        real = GLib.get_real_name()
        return real if real and real != 'Unknown' else GLib.get_user_name()

    def app_menu_items(self):
        name = self.app_name or 'Desktop'
        if not self.active_xid:
            return [MenuItem('About Ubuntu Desk', self.about), SEP,
                    MenuItem('Keyboard Shortcuts', self.welcome.open, 'Super /'),
                    MenuItem('Change Wallpaper…', self.choose_wallpaper),
                    MenuItem('Use Dark Mode', lambda: self.set_dark(not self.theme.dark), checked=self.theme.dark)]
        aw = next((w for w in self.windows if w['xid'] == self.active_xid), None)
        aid = self.window_app(aw) if aw else None
        items = [MenuItem('Hide %s' % name, self.hide_app, 'Super H'),
                 MenuItem('Hide Others', self.hide_others),
                 SEP]
        if aid and not aid.startswith('cls:'):
            pinned = aid in self.pins()
            items.append(MenuItem('Keep in Dock', lambda: self.set_pinned(aid, not pinned), checked=pinned))
            items.append(SEP)
        items.append(MenuItem('Quit %s' % name, self.quit_app, 'Super Q'))
        return items

    def finder_file_items(self):
        return [MenuItem('New Window', lambda: self.open_uri(HOME), 'Super E'),
                MenuItem('New Folder on Desktop', self.new_desktop_folder),
                MenuItem('Open Terminal', lambda: self.launch_first(self.DEFAULT_PINS[3]), 'Super T'),
                SEP,
                MenuItem('Empty Trash…', self.empty_trash)]

    def finder_go_items(self):
        go = []
        for label, rel in (('Home', ''), ('Desktop', 'Desktop'), ('Documents', 'Documents'), ('Downloads', 'Downloads'),
                           ('Pictures', 'Pictures'), ('Music', 'Music'), ('Videos', 'Videos')):
            p = os.path.join(HOME, rel) if rel else HOME
            if os.path.isdir(p):
                go.append(MenuItem(label, (lambda p=p: self.open_uri(p))))
        go += [SEP, MenuItem('Computer', lambda: self.open_uri('/')), MenuItem('Trash', lambda: self.open_uri('trash:///'))]
        return go

    def generic_file_items(self):
        return [MenuItem('New Window', lambda: self.new_window_of_active(), 'Super N'),
                SEP,
                MenuItem('Close Window', self.close_window, 'Super W')]

    def window_menu_items(self):
        has = bool(self.active_xid)
        items = [MenuItem('Minimize', self.minimize, 'Super M', enabled=has),
                 MenuItem('Zoom', lambda: self.tile('fill'), 'Ctrl Super F', enabled=has),
                 SEP,
                 MenuItem('Move Window to Left Side of Screen', lambda: self.tile('left'), 'Super ←', enabled=has),
                 MenuItem('Move Window to Right Side of Screen', lambda: self.tile('right'), 'Super →', enabled=has),
                 MenuItem('Center', lambda: self.tile('center'), 'Super ↓', enabled=has),
                 SEP,
                 MenuItem('Mission Control', self.mission.open, 'Super ↑'),
                 MenuItem('Show Desktop', self.show_desktop, 'Super D')]
        wins = self.windows
        if wins:
            items.append(SEP)
            for w in sorted(wins, key=lambda w: (w.get('title') or '').lower())[:15]:
                items.append(MenuItem(w.get('title') or '?', (lambda xid=w['xid']: self.agent.cmd('activate', xid=xid)),
                                      checked=w['xid'] == self.active_xid))
        return items

    def help_menu_items(self):
        return [MenuItem('Keyboard Shortcuts', self.welcome.open, 'Super /'),
                MenuItem('Search', self.spotlight.open, 'Super Space'),
                SEP,
                MenuItem('About Ubuntu Desk', self.about)]

    def desktop_menu(self, x, y):
        Menu(self, [MenuItem('New Folder', self.new_desktop_folder),
                    MenuItem('Open Terminal Here', lambda: self.launch_first(self.DEFAULT_PINS[3])),
                    SEP,
                    MenuItem('Change Wallpaper…', self.choose_wallpaper),
                    MenuItem('Use Default Wallpaper', self.default_wallpaper),
                    MenuItem('Use Dark Mode', lambda: self.set_dark(not self.theme.dark), checked=self.theme.dark),
                    SEP,
                    MenuItem('Keyboard Shortcuts', self.welcome.open),
                    MenuItem('System Settings…', self.settings)], x, y)

    # ---------------------------------------------------------------- actions
    def actions(self):
        """(title, function, keywords) for Spotlight."""
        return [
            ('Lock Screen', self.lock, 'lock screen'),
            ('Log Out', lambda: self.power('logout'), 'logout sign out quit session'),
            ('Restart', lambda: self.power('restart'), 'reboot'),
            ('Shut Down', lambda: self.power('poweroff'), 'power off turn off'),
            ('Sleep', lambda: self.do_power('sleep'), 'suspend'),
            ('Toggle Dark Mode', lambda: self.set_dark(not self.theme.dark), 'dark light appearance theme'),
            ('Mission Control', self.mission.open, 'windows overview expose'),
            ('Show Desktop', self.show_desktop, 'desktop'),
            ('System Settings', self.settings, 'preferences control panel'),
            ('Take Screenshot', lambda: self.screenshot(False), 'screenshot capture print'),
            ('Take Screenshot of Area', lambda: self.screenshot(True), 'screenshot capture region'),
            ('Empty Trash', self.empty_trash, 'trash bin'),
            ('Change Wallpaper', self.choose_wallpaper, 'background desktop picture'),
            ('Keyboard Shortcuts', self.welcome.open, 'help keys hotkeys'),
            ('Wi-Fi Settings', self.wifi_settings, 'network wireless internet'),
            ('Toggle Do Not Disturb', lambda: self.toggle_pref('dnd'), 'focus notifications silence'),
        ]

    def active_window(self):
        return next((w for w in self.windows if w['xid'] == self.active_xid), None)

    def minimize(self):
        if self.active_xid:
            self.agent.cmd('minimize', xid=self.active_xid)

    def close_window(self):
        if self.active_xid:
            self.agent.cmd('close', xid=self.active_xid)

    def tile(self, how):
        if self.active_xid:
            self.agent.cmd('tile', xid=self.active_xid, how=how)

    def hide_app(self):
        w = self.active_window()
        if w:
            for x in self.windows_of(self.window_app(w)):
                self.agent.cmd('minimize', xid=x['xid'])

    def hide_others(self):
        w = self.active_window()
        aid = self.window_app(w) if w else None
        for x in self.windows:
            if self.window_app(x) != aid and not x.get('min'):
                self.agent.cmd('minimize', xid=x['xid'])

    def quit_app(self):
        w = self.active_window()
        if not w:
            return
        aid = self.window_app(w)
        if aid.startswith('cls:'):
            for x in self.windows_of(aid):
                self.agent.cmd('close', xid=x['xid'])
        else:
            self.agent.cmd('quit', app=aid)

    def new_window_of_active(self):
        w = self.active_window()
        if w and not self.window_app(w).startswith('cls:'):
            self.launch_app(self.window_app(w))

    def show_desktop(self):
        vis = [w for w in self.windows if not w.get('min')]
        for w in vis:
            self.agent.cmd('minimize', xid=w['xid'])

    def launch_first(self, cands):
        for c in cands:
            if c in self.app_map:
                self.launch_app(c)
                return True
        return False

    def settings(self):
        if not self.launch_first(self.DEFAULT_PINS[8]):
            spawn(['xfce4-settings-manager'])

    def software(self):
        if not self.launch_first(['org.gnome.Software.desktop', 'snap-store_snap-store.desktop', 'io.snapcraft.Store.desktop',
                                  'org.kde.discover.desktop', 'mintinstall.desktop', 'synaptic.desktop']):
            self.toast('No software center found: use “sudo apt install …” in Terminal')

    def wifi_settings(self):
        if which('nm-connection-editor'):
            spawn(['nm-connection-editor'])
        elif not self.launch_first(['gnome-wifi-panel.desktop', 'gnome-network-panel.desktop']):
            self.launch_first(self.DEFAULT_PINS[3])

    def about(self):
        info = {}
        try:
            for line in open('/etc/os-release'):
                k, _, v = line.strip().partition('=')
                info[k] = v.strip('"')
        except OSError:
            pass
        mem = ''
        try:
            kb = int(re.search(r'MemTotal:\s+(\d+)', open('/proc/meminfo').read()).group(1))
            mem = '%.0f GB memory' % (kb / 1048576)
        except (OSError, AttributeError):
            pass
        cpu = ''
        try:
            m = re.search(r'model name\s*:\s*(.+)', open('/proc/cpuinfo').read())
            cpu = re.sub(r'\s+', ' ', m.group(1)) if m else ''
        except OSError:
            pass
        self.toast('%s · %s · %s · Ubuntu Desk %s' % (info.get('PRETTY_NAME', 'Linux'), cpu or os.uname().machine, mem, VERSION), 6)

    def lock(self):
        for cmd in (['xfce4-screensaver-command', '-l'], ['light-locker-command', '-l'], ['xflock4'],
                    ['xdg-screensaver', 'lock'], ['loginctl', 'lock-session']):
            if which(cmd[0]):
                spawn(cmd)
                return

    def power(self, what):
        if what == 'sleep':
            self.do_power('sleep')
        else:
            self.confirm.open(what=what)

    def do_power(self, what):
        if what == 'sleep':
            self.lock()
            GLib.timeout_add(800, lambda: (spawn(['systemctl', 'suspend']), False)[1])
        elif what == 'restart':
            spawn(['systemctl', 'reboot'])
        elif what == 'poweroff':
            spawn(['systemctl', 'poweroff'])
        elif what == 'logout':
            log('log out requested')
            Gtk.main_quit()
            self.exit_code = 0

    def screenshot(self, area=False):
        if which('xfce4-screenshooter'):
            spawn(['xfce4-screenshooter', '-r' if area else '-f'])
        elif which('gnome-screenshot'):
            spawn(['gnome-screenshot'] + (['-a'] if area else []))
        elif which('import'):
            d = os.path.join(HOME, 'Pictures')
            os.makedirs(d, exist_ok=True)
            f = os.path.join(d, 'Screenshot %s.png' % datetime.datetime.now().strftime('%Y-%m-%d at %H.%M.%S'))
            spawn(['import'] + ([] if area else ['-window', 'root']) + [f])
            self.toast('Saved to Pictures')

    def empty_trash(self):
        d = os.path.join(GLib.get_user_data_dir(), 'Trash')
        n = 0
        for sub in ('files', 'info'):
            p = os.path.join(d, sub)
            try:
                for name in os.listdir(p):
                    f = os.path.join(p, name)
                    if os.path.isdir(f) and not os.path.islink(f):
                        shutil.rmtree(f, ignore_errors=True)
                    else:
                        os.unlink(f)
                    n += sub == 'files'
            except OSError:
                pass
        self.toast('Trash emptied' if n else 'Trash is empty')
        self.dock.rebuild()

    def new_desktop_folder(self):
        d = os.path.join(HOME, 'Desktop')
        os.makedirs(d, exist_ok=True)
        base = os.path.join(d, 'untitled folder')
        p, i = base, 2
        while os.path.exists(p):
            p = '%s %d' % (base, i)
            i += 1
        os.makedirs(p)
        self.open_uri(d)

    def choose_wallpaper(self):
        dlg = Gtk.FileChooserNative.new('Choose a Wallpaper', None, Gtk.FileChooserAction.OPEN, 'Use', 'Cancel')
        f = Gtk.FileFilter()
        f.set_name('Pictures')
        f.add_mime_type('image/*')
        dlg.add_filter(f)
        pics = os.path.join(HOME, 'Pictures')
        if os.path.isdir(pics):
            dlg.set_current_folder(pics)
        if dlg.run() == Gtk.ResponseType.ACCEPT:
            self.prefs['wallpaper'] = dlg.get_filename()
            self.load_wallpaper()
        dlg.destroy()

    def default_wallpaper(self):
        self.prefs['wallpaper'] = ''
        self.load_wallpaper()

    def toast(self, msg, secs=2.4):
        self.toaster.show_msg(msg, secs)

    def nudge(self, what, d):
        """Volume and brightness keys."""
        sy = self.system
        if what == 'mute':
            if which('wpctl'):
                spawn(['wpctl', 'set-mute', '@DEFAULT_AUDIO_SINK@', 'toggle'])
            elif which('pactl'):
                spawn(['pactl', 'set-sink-mute', '@DEFAULT_SINK@', 'toggle'])
            sy.muted = not sy.muted
            self.toast('Sound off' if sy.muted else 'Sound on', 1.2)
        elif what == 'volume':
            v = max(0.0, min(1.0, (sy.volume or 0.5) + d))
            sy.set_volume(v)
            self.toast('Volume %d%%' % round(v * 100), 1.2)
        elif what == 'brightness':
            if sy.brightness is None:
                return
            v = max(0.02, min(1.0, sy.brightness + d))
            sy.set_brightness(v)
            self.toast('Brightness %d%%' % round(v * 100), 1.2)

    # ---------------------------------------------------------------- overlays
    def close_overlays(self, except_=None, keep_menu=False):
        for o in self.overlays:
            if o is not except_ and o.shown:
                o.dismiss()
        if not keep_menu:
            self.menubar.close_menu()

    # ---------------------------------------------------------------- keyboard shortcuts
    def bind_keys(self):
        if Keybinder is None:
            log('Keybinder (gir1.2-keybinder-3.0) is missing: global shortcuts are off')
            return
        Keybinder.init()
        binds = {
            '<Super>space': self.spotlight.toggle,
            '<Super>a': self.launchpad.toggle,
            '<Super>Up': self.mission.toggle,
            '<Super>n': self.notification_center.toggle,
            '<Super>c': self.control_center.toggle,
            '<Primary>F2': self.menubar.focus_menus,
            '<Super>q': self.quit_app,
            '<Super>w': self.close_window,
            '<Super>m': self.minimize,
            '<Super>h': self.hide_app,
            '<Super>d': self.show_desktop,
            '<Super>Left': lambda: self.tile('left'),
            '<Super>Right': lambda: self.tile('right'),
            '<Super>Down': lambda: self.tile('center'),
            '<Primary><Super>f': lambda: self.tile('fill'),
            '<Super>l': self.lock,
            '<Primary><Super>q': self.lock,
            '<Super>e': lambda: self.launch_first(self.DEFAULT_PINS[0]),
            '<Super>t': lambda: self.launch_first(self.DEFAULT_PINS[3]),
            '<Super>b': lambda: self.launch_first(([self.browser] if self.browser else []) + self.BROWSERS),
            '<Super>comma': self.settings,
            '<Shift><Super>3': lambda: self.screenshot(False),
            '<Shift><Super>4': lambda: self.screenshot(True),
            '<Shift><Super>numbersign': lambda: self.screenshot(False),
            '<Shift><Super>dollar': lambda: self.screenshot(True),
            '<Shift><Super>d': lambda: self.set_dark(not self.theme.dark),
            '<Super>slash': self.welcome.toggle,
            'XF86AudioRaiseVolume': lambda: self.nudge('volume', 0.05),
            'XF86AudioLowerVolume': lambda: self.nudge('volume', -0.05),
            'XF86AudioMute': lambda: self.nudge('mute', 0),
            'XF86MonBrightnessUp': lambda: self.nudge('brightness', 0.08),
            'XF86MonBrightnessDown': lambda: self.nudge('brightness', -0.08),
        }
        failed = []
        for k, fn in binds.items():
            ok = Keybinder.bind(k, (lambda key, fn=fn: GLib.idle_add(lambda: (fn(), False)[1])))
            if not ok:
                failed.append(k)
        if failed:
            log('could not bind (taken by another program):', ' '.join(failed))


def main():
    if '--check' in sys.argv:
        # self-test without a display: calculator and search ranking
        assert Calc.eval('2+2') == 4
        assert Calc.eval('2^10') == 1024
        assert abs(Calc.eval('15%*80') - 12) < 1e-9
        assert Calc.eval('7 % 3') == 1
        assert Calc.eval('42') is None
        assert Calc.eval('sqrt(16)*2') == 8
        assert Calc.eval('(1+2)*3=') == 9
        assert Calc.eval('hello') is None
        assert Calc.fmt(1234567.0) == '1,234,567'
        assert score('Terminal', '', 'term') > score('Text Editor', '', 'term')
        assert score('Firefox Web Browser', '', 'fwb') > 0
        print('ud-shell self-test ok')
        return 0
    Gtk.init(sys.argv)
    shell = Shell()
    shell.exit_code = 1
    Gtk.main()
    return getattr(shell, 'exit_code', 1)


if __name__ == '__main__':
    sys.exit(main())
