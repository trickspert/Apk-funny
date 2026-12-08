#!/usr/bin/env python3
"""Ubuntu Desk agent: connects the Android shell (menu bar, dock, Spotlight, Control Center,
notifications) with the X session.

Protocol: one JSON object per line over the Unix socket $UD_SOCK_DIR/agent.sock.
Requests carry "cmd" and an optional "rid"; replies echo "rid". Events carry "ev".

Requests                                   Replies / effects
  hello                                      {ev:hello, version, browser, screen}
  apps {size}                                {ev:apps, apps:[{id,name,generic,cat,kw,icon}]}
  icon {name, size}                          {ev:icon, name, png}
  launch {app} | {cmd} | {uri}               starts it
  activate|close|minimize|maximize {xid}     window actions
  tile {xid, how: left|right|fill|center}    window placement
  quit {app}                                 closes every window of an app
  menu {xid}                                 {ev:menu, xid, items}
  menu_open {xid, item}                      {ev:menu, xid, parent, items} (submenu refreshed)
  menu_click {xid, item}                     activates a menu item
  search {q}                                 {ev:search, files:[{path,name,icon}]}
  margins {top, bottom}                      window manager keeps that much space free
  prefs {maximize_new}                       behaviour switches
  appearance {mode: Light|Dark}              theme, icons, wallpaper
  notif_action {nid, action} | notif_close {nid}
Events
  windows {active, app_name, list:[{xid,title,app,cls,x,y,w,h,cx,cy,cw,ch,min,max,active,z}]}
  menu_changed {xid}, apps_changed, notify {...}, notify_closed {nid}
"""
import base64
import json
import os
import socket
import subprocess
import sys
import time

import gi

gi.require_version('Gtk', '3.0')
gi.require_version('Gdk', '3.0')
gi.require_version('GdkX11', '3.0')
gi.require_version('Wnck', '3.0')
from gi.repository import Gdk, GdkPixbuf, GdkX11, Gio, GLib, Gtk, Wnck  # noqa: E402

VERSION = 1
SOCK_DIR = os.environ.get('UD_SOCK_DIR', '/tmp/.ud')
SOCK = os.path.join(SOCK_DIR, 'agent.sock')
ASSETS = os.environ.get('UD_ASSETS', '/usr/share/ubuntudesk')
PC = os.environ.get('UD_PC') == '1'  # the PC session: its own settings, wallpaper drawn by ud-shell
HOME = os.path.expanduser('~')


def log(*a):
    print('[agent]', *a, file=sys.stderr, flush=True)


def now_ts():
    try:
        return GdkX11.x11_get_server_time(Gdk.get_default_root_window())
    except Exception:
        return 0


def strip_mnemonic(s):
    out, i = [], 0
    while i < len(s):
        c = s[i]
        if c == '_':
            if i + 1 < len(s) and s[i + 1] == '_':
                out.append('_')
                i += 2
                continue
            i += 1
            continue
        out.append(c)
        i += 1
    return ''.join(out)


def png_b64(pixbuf):
    ok, buf = pixbuf.save_to_bufferv('png', [], [])
    return base64.b64encode(buf).decode('ascii') if ok else None


# ---------------------------------------------------------------- icons
class Icons:
    def __init__(self):
        self.theme = Gtk.IconTheme.get_default()
        self.cache = {}
        self.theme.connect('changed', lambda *_: self.cache.clear())

    def by_gicon(self, gicon, size):
        if gicon is None:
            return self.by_name('application-x-executable', size)
        key = (gicon.to_string(), size)
        if key in self.cache:
            return self.cache[key]
        png = None
        try:
            if isinstance(gicon, Gio.FileIcon):
                pb = GdkPixbuf.Pixbuf.new_from_file_at_scale(gicon.get_file().get_path(), size, size, True)
                png = png_b64(pb)
            else:
                info = self.theme.lookup_by_gicon(gicon, size, Gtk.IconLookupFlags.FORCE_SIZE)
                if info is not None:
                    png = png_b64(info.load_icon())
        except Exception as e:
            log('icon', key, e)
        if png is None and key[0] != 'application-x-executable':
            png = self.by_name('application-x-executable', size)
        self.cache[key] = png
        return png

    def by_name(self, name, size):
        if not name:
            return None
        if name.startswith('/'):
            return self.by_gicon(Gio.FileIcon.new(Gio.File.new_for_path(name)), size)
        key = (name, size)
        if key in self.cache:
            return self.cache[key]
        png = None
        try:
            info = self.theme.lookup_icon(name, size, Gtk.IconLookupFlags.FORCE_SIZE)
            if info is not None:
                png = png_b64(info.load_icon())
        except Exception as e:
            log('icon', name, e)
        self.cache[key] = png
        return png


# ---------------------------------------------------------------- applications
class Apps:
    def __init__(self, agent):
        self.agent = agent
        self.index = {}
        self.infos = {}
        self.rebuild()
        self.monitor = Gio.AppInfoMonitor.get()
        self.monitor.connect('changed', self._changed)

    def _changed(self, *_):
        self.rebuild()
        self.agent.broadcast({'ev': 'apps_changed'})

    def rebuild(self):
        """Window class -> app id. Several apps can claim a key (mousepad vs. its settings
        dialog); the best claim wins: StartupWMClass, then the id itself, then the executable,
        then the name; shown apps before hidden ones, shorter ids before longer ones."""
        self.index, self.infos = {}, {}
        best = {}
        for ai in Gio.AppInfo.get_all():
            if not isinstance(ai, Gio.DesktopAppInfo):
                continue
            aid = ai.get_id()
            if not aid:
                continue
            self.infos[aid] = ai
            stem = aid[:-8] if aid.endswith('.desktop') else aid
            claims = [(ai.get_startup_wm_class(), 0), (stem, 1), (stem.split('.')[-1], 1),
                      (os.path.basename(ai.get_executable() or ''), 2), (ai.get_name(), 3)]
            hidden = 0 if ai.should_show() else 10
            for key, prio in claims:
                key = (key or '').lower().strip()
                if not key:
                    continue
                rank = (prio + hidden, len(aid))
                if key not in best or rank < best[key][0]:
                    best[key] = (rank, aid)
        self.index = {k: v[1] for k, v in best.items()}

    def match_window(self, w):
        for k in (w.get_class_instance_name(), w.get_class_group_name(),
                  (w.get_application().get_name() if w.get_application() else None)):
            if k:
                aid = self.index.get(k.lower())
                if aid:
                    return aid
        return ''

    def listing(self, size):
        out = []
        for aid, ai in self.infos.items():
            if not ai.should_show():
                continue
            out.append({
                'id': aid,
                'name': ai.get_display_name() or ai.get_name() or aid,
                'generic': ai.get_generic_name() or '',
                'cat': ai.get_categories() or '',
                'kw': list(ai.get_keywords() or []),
                'icon': self.agent.icons.by_gicon(ai.get_icon(), size),
            })
        out.sort(key=lambda a: a['name'].lower())
        return out

    def name_of(self, aid):
        ai = self.infos.get(aid)
        return (ai.get_display_name() or ai.get_name()) if ai else ''

    def launch(self, aid, uris=None):
        ai = self.infos.get(aid) or (Gio.DesktopAppInfo.new(aid) if aid else None)
        if ai is None:
            log('unknown app', aid)
            return False
        ctx = Gdk.Display.get_default().get_app_launch_context()
        ctx.set_timestamp(now_ts())
        try:
            if uris:
                return ai.launch_uris(uris, ctx)
            return ai.launch([], ctx)
        except GLib.Error as e:
            log('launch', aid, e)
            return False


# ---------------------------------------------------------------- windows
class Windows:
    TYPES = (Wnck.WindowType.NORMAL, Wnck.WindowType.DIALOG, Wnck.WindowType.UTILITY)
    NO_AUTO_MAX = ('galculator.desktop', 'xfce4-taskmanager.desktop')

    def __init__(self, agent):
        self.agent = agent
        self.maximize_new = False
        self.pending = False
        Wnck.set_client_type(Wnck.ClientType.PAGER)
        self.screen = Wnck.Screen.get_default()
        self.screen.force_update()
        self.screen.connect('window-opened', self._opened)
        self.screen.connect('window-closed', lambda *_: self.changed())
        self.screen.connect('active-window-changed', self._active_changed)
        self.screen.connect('window-stacking-changed', lambda *_: self.changed())
        for w in self.screen.get_windows():
            self._watch(w)
        self.last_active = None

    def _watch(self, w):
        for sig in ('name-changed', 'state-changed', 'geometry-changed', 'class-changed'):
            w.connect(sig, lambda *_: self.changed())

    def _opened(self, screen, w):
        self._watch(w)
        if (self.maximize_new and w.get_window_type() == Wnck.WindowType.NORMAL
                and not w.is_skip_tasklist() and w.get_transient() is None
                and self.agent.apps.match_window(w) not in self.NO_AUTO_MAX):
            def go():
                if w.get_actions() & Wnck.WindowActions.MAXIMIZE and not w.is_maximized():
                    w.maximize()
                return False
            GLib.timeout_add(120, go)
        self.changed()

    def _active_changed(self, *_):
        self.changed()
        w = self.screen.get_active_window()
        xid = w.get_xid() if w else 0
        if xid != self.last_active:
            self.last_active = xid
            self.agent.menus.send_menu(xid)

    def changed(self):
        if not self.pending:
            self.pending = True
            GLib.timeout_add(60, self._flush)

    def _flush(self):
        self.pending = False
        snap = self.snapshot()
        self.agent.menus.forget({w['xid'] for w in snap['list']})
        self.agent.broadcast(snap)
        return False

    def visible(self, w):
        return not w.is_skip_tasklist() and w.get_window_type() in self.TYPES

    def snapshot(self):
        active = self.screen.get_active_window()
        lst = []
        stacked = self.screen.get_windows_stacked() or []
        for z, w in enumerate(stacked):
            if not self.visible(w):
                continue
            x, y, ww, hh = w.get_geometry()
            cx, cy, cw, ch = w.get_client_window_geometry()
            lst.append({
                'xid': w.get_xid(), 'title': w.get_name() or '', 'app': self.agent.apps.match_window(w),
                'cls': w.get_class_group_name() or '', 'x': x, 'y': y, 'w': ww, 'h': hh,
                'cx': cx, 'cy': cy, 'cw': cw, 'ch': ch, 'min': w.is_minimized(), 'max': w.is_maximized(),
                'active': active is not None and w.get_xid() == active.get_xid(), 'z': z,
            })
        app_name = ''
        if active is not None and self.visible(active):
            aid = self.agent.apps.match_window(active)
            app_name = self.agent.apps.name_of(aid) or (active.get_class_group_name() or active.get_name() or '')
        return {'ev': 'windows', 'active': active.get_xid() if active else 0, 'app_name': app_name, 'list': lst}

    def find(self, xid):
        for w in self.screen.get_windows():
            if w.get_xid() == xid:
                return w
        return None

    def activate(self, xid):
        w = self.find(xid)
        if w is None:
            return
        ts = now_ts()
        if w.is_minimized():
            w.unminimize(ts)
        w.activate(ts)

    def close(self, xid):
        w = self.find(xid)
        if w:
            w.close(now_ts())

    def minimize(self, xid):
        w = self.find(xid)
        if w:
            w.minimize()

    def maximize(self, xid):
        w = self.find(xid)
        if w:
            w.unmaximize() if w.is_maximized() else w.maximize()

    def tile(self, xid, how):
        w = self.find(xid)
        if w is None:
            return
        sw, sh = self.screen.get_width(), self.screen.get_height()
        top, bottom = self.agent.margins
        area_y, area_h = top, max(200, sh - top - bottom)
        if how == 'fill':
            if not w.is_maximized():
                w.maximize()
            return
        if w.is_maximized():
            w.unmaximize()
        # client geometry excludes the title bar; Wnck sets frame geometry with STATIC gravity off
        if how == 'left':
            g = (0, area_y, sw // 2, area_h)
        elif how == 'right':
            g = (sw - sw // 2, area_y, sw // 2, area_h)
        else:  # center
            gw, gh = int(sw * 0.7), int(area_h * 0.8)
            g = ((sw - gw) // 2, area_y + (area_h - gh) // 2, gw, gh)
        # libwnck adds the frame extents to x/y and xfwm4 applies them again: pre-subtract once
        fx, fy, _, _ = w.get_geometry()
        cx, cy, _, _ = w.get_client_window_geometry()
        g = (g[0] - (cx - fx), g[1] - (cy - fy), g[2], g[3])
        mask = (Wnck.WindowMoveResizeMask.X | Wnck.WindowMoveResizeMask.Y |
                Wnck.WindowMoveResizeMask.WIDTH | Wnck.WindowMoveResizeMask.HEIGHT)
        w.set_geometry(Wnck.WindowGravity.NORTHWEST, mask, *g)
        self.activate(xid)

    def quit_app(self, aid):
        for w in list(self.screen.get_windows()):
            if self.visible(w) and self.agent.apps.match_window(w) == aid:
                w.close(now_ts())


# ---------------------------------------------------------------- global menus (AppMenu + dbusmenu)
REGISTRAR_XML = '''<node><interface name="com.canonical.AppMenu.Registrar">
 <method name="RegisterWindow"><arg type="u" direction="in"/><arg type="o" direction="in"/></method>
 <method name="UnregisterWindow"><arg type="u" direction="in"/></method>
 <method name="GetMenuForWindow"><arg type="u" direction="in"/><arg type="s" direction="out"/><arg type="o" direction="out"/></method>
 <method name="GetMenus"><arg type="a(uso)" direction="out"/></method>
 <signal name="WindowRegistered"><arg type="u"/><arg type="s"/><arg type="o"/></signal>
 <signal name="WindowUnregistered"><arg type="u"/></signal>
</interface></node>'''
DBUSMENU = 'com.canonical.dbusmenu'
SHORTCUT_KEYS = {'Control': '⌃', 'Alt': '⌥', 'Shift': '⇧', 'Super': '⌘'}


def fmt_shortcut(sc):
    try:
        if not sc:
            return ''
        keys = sc[0]
        out = ''
        for k in keys:
            if k in SHORTCUT_KEYS:
                out += SHORTCUT_KEYS[k]
            else:
                out += k.upper() if len(k) == 1 else k
        return out
    except Exception:
        return ''


def menu_node(node):
    mid, props, children = node
    item = {
        'id': mid,
        'label': strip_mnemonic(props.get('label', '') or ''),
        'enabled': bool(props.get('enabled', True)),
        'visible': bool(props.get('visible', True)),
        'type': props.get('type', 'standard') or 'standard',
        'toggle': props.get('toggle-type', '') or '',
        'state': int(props.get('toggle-state', -1)) if props.get('toggle-state') is not None else -1,
        'submenu': props.get('children-display', '') == 'submenu' or bool(children),
        'shortcut': fmt_shortcut(props.get('shortcut')),
        'children': [menu_node(c) for c in children if isinstance(c, tuple) and len(c) == 3],
    }
    return item


def fmt_accel(accel):
    """GTK accelerator ("<Primary><Shift>s") -> "⌃⇧S"."""
    if not accel:
        return ''
    mods = {'primary': '⌃', 'control': '⌃', 'ctrl': '⌃', 'shift': '⇧', 'alt': '⌥', 'mod1': '⌥',
            'super': '⌘', 'meta': '⌘'}
    out, rest = '', accel
    while rest.startswith('<') and '>' in rest:
        m, rest = rest[1:rest.index('>')], rest[rest.index('>') + 1:]
        out += mods.get(m.lower(), '')
    if len(rest) == 1:
        rest = rest.upper()
    return out + {'Return': '↩', 'Delete': '⌦', 'BackSpace': '⌫', 'Escape': '⎋', 'Tab': '⇥',
                  'plus': '+', 'minus': '-', 'equal': '=', 'comma': ',', 'period': '.', 'slash': '/'}.get(rest, rest)


def window_gtk_props(xid):
    names = ['_GTK_UNIQUE_BUS_NAME', '_GTK_MENUBAR_OBJECT_PATH', '_GTK_APPLICATION_OBJECT_PATH',
             '_GTK_WINDOW_OBJECT_PATH', '_UNITY_OBJECT_PATH']
    try:
        r = subprocess.run(['xprop', '-id', str(xid)] + names, capture_output=True, text=True, timeout=2)
    except Exception:
        return {}
    props = {}
    for line in r.stdout.splitlines():
        if ' = ' in line and '(' in line:
            key = line.split('(', 1)[0]
            props[key] = line.split(' = ', 1)[1].strip().strip('"')
    return props


class GMenuSource:
    """A window's menu bar exported with GTK's org.gtk.Menus / org.gtk.Actions (GtkApplication
    menubars, and GtkMenuBar widgets exported by appmenu-gtk-module)."""

    def __init__(self, menus, xid, props):
        self.menus, self.xid = menus, xid
        bus, name = menus.bus, props['_GTK_UNIQUE_BUS_NAME']
        self.model = Gio.DBusMenuModel.get(bus, name, props['_GTK_MENUBAR_OBJECT_PATH'])
        self.groups = {}
        for prefix, key in (('app', '_GTK_APPLICATION_OBJECT_PATH'), ('win', '_GTK_WINDOW_OBJECT_PATH'),
                            ('unity', '_UNITY_OBJECT_PATH')):
            path = props.get(key) or (props['_GTK_MENUBAR_OBJECT_PATH'] if prefix == 'unity' else None)
            if path:
                g = Gio.DBusActionGroup.get(bus, name, path)
                for sig in ('action-added', 'action-removed', 'action-enabled-changed', 'action-state-changed'):
                    g.connect(sig, lambda *_: self.menus.changed(self.xid))
                g.list_actions()  # starts loading the action descriptions
                self.groups[prefix] = g
        self.watched = []
        self.actions = {}

    def _watch(self, model):
        if not any(m is model for m in self.watched):
            self.watched.append(model)
            model.connect('items-changed', lambda *_: self.menus.changed(self.xid))

    def _action(self, full):
        if not full or '.' not in full:
            return None, None
        prefix, name = full.split('.', 1)
        return self.groups.get(prefix), name

    def build(self):
        self.actions = {}
        self.counter = 1
        return self._walk(self.model, 0)

    def _walk(self, model, depth):
        self._watch(model)
        out = []
        for i in range(model.get_n_items()):
            section = model.get_item_link(i, 'section')
            if section is not None:
                sub = self._walk(section, depth)
                if sub:
                    out.append({'id': 0, 'type': 'separator', 'label': '', 'visible': True, 'enabled': True,
                                'toggle': '', 'state': -1, 'submenu': False, 'shortcut': '', 'children': []})
                    out += sub
                continue

            def attr(name, vtype):
                v = model.get_item_attribute_value(i, name, GLib.VariantType(vtype) if vtype else None)
                return v
            label = attr('label', 's')
            action = attr('action', 's')
            target = attr('target', None)
            accel = attr('accel', 's')
            hidden_when = attr('hidden-when', 's')
            action = action.get_string() if action else ''
            group, aname = self._action(action)
            present = group is not None and group.has_action(aname)
            enabled = True
            toggle, state = '', -1
            if present:
                enabled = group.get_action_enabled(aname)
                st = group.get_action_state(aname)
                if st is not None:
                    if st.get_type_string() == 'b' and target is None:
                        toggle, state = 'checkmark', 1 if st.get_boolean() else 0
                    elif target is not None:
                        toggle, state = 'radio', 1 if st.equal(target) else 0
            elif action:
                enabled = False
            hw = hidden_when.get_string() if hidden_when else ''
            if (hw == 'action-missing' and not present) or (hw == 'action-disabled' and not enabled):
                continue
            iid = self.counter
            self.counter += 1
            submenu = model.get_item_link(i, 'submenu')
            children = self._walk(submenu, depth + 1) if submenu is not None and depth < 6 else []
            if action:
                self.actions[iid] = (group, aname, target)
            out.append({'id': iid, 'label': strip_mnemonic(label.get_string() if label else ''),
                        'enabled': bool(enabled) or submenu is not None, 'visible': True, 'type': 'standard',
                        'toggle': toggle, 'state': state, 'submenu': submenu is not None,
                        'shortcut': fmt_accel(accel.get_string() if accel else ''), 'children': children})
        # no separators at the edges or twice in a row
        clean = []
        for it in out:
            if it['type'] == 'separator' and (not clean or clean[-1]['type'] == 'separator'):
                continue
            clean.append(it)
        while clean and clean[-1]['type'] == 'separator':
            clean.pop()
        return clean

    def activate(self, iid):
        group, name, target = self.actions.get(iid, (None, None, None))
        if group is not None:
            group.activate_action(name, target)


class Menus:
    def __init__(self, agent, bus):
        self.agent = agent
        self.bus = bus
        self.windows = {}       # xid -> (sender, path)
        self.watches = {}       # sender -> watch id
        self.subs = []          # signal subscriptions for the active menu
        self.active = 0
        self.refresh_pending = False
        self.gsources = {}      # xid -> GMenuSource
        self.gpending = set()
        node = Gio.DBusNodeInfo.new_for_xml(REGISTRAR_XML)
        bus.register_object('/com/canonical/AppMenu/Registrar', node.interfaces[0], self._call, None, None)
        Gio.bus_own_name_on_connection(bus, 'com.canonical.AppMenu.Registrar',
                                       Gio.BusNameOwnerFlags.REPLACE, None,
                                       lambda *_: log('could not own the AppMenu registrar name'))

    # registrar
    def _call(self, conn, sender, path, iface, method, params, inv):
        try:
            if method == 'RegisterWindow':
                xid, mpath = params.unpack()
                self.windows[xid] = (sender, mpath)
                if sender not in self.watches:
                    self.watches[sender] = Gio.bus_watch_name_on_connection(
                        conn, sender, Gio.BusNameWatcherFlags.NONE, None, self._vanished)
                conn.emit_signal(None, path, iface, 'WindowRegistered', GLib.Variant('(uso)', (xid, sender, mpath)))
                inv.return_value(None)
                if xid == self.active:
                    self.send_menu(xid)
            elif method == 'UnregisterWindow':
                (xid,) = params.unpack()
                self.windows.pop(xid, None)
                conn.emit_signal(None, path, iface, 'WindowUnregistered', GLib.Variant('(u)', (xid,)))
                inv.return_value(None)
            elif method == 'GetMenuForWindow':
                (xid,) = params.unpack()
                s, p = self.windows.get(xid, ('', '/'))
                inv.return_value(GLib.Variant('(so)', (s, p)))
            elif method == 'GetMenus':
                inv.return_value(GLib.Variant('(a(uso))', ([(x, s, p) for x, (s, p) in self.windows.items()],)))
            else:
                inv.return_dbus_error('org.freedesktop.DBus.Error.UnknownMethod', method)
        except Exception as e:
            log('registrar', method, e)
            inv.return_dbus_error('org.freedesktop.DBus.Error.Failed', str(e))

    def _vanished(self, conn, name):
        for xid in [x for x, (s, _) in self.windows.items() if s == name]:
            del self.windows[xid]
        wid = self.watches.pop(name, None)
        if wid:
            Gio.bus_unwatch_name(wid)

    # dbusmenu client
    def _watch_active(self, xid):
        for sid in self.subs:
            self.bus.signal_unsubscribe(sid)
        self.subs = []
        target = self.windows.get(xid)
        if not target:
            return
        sender, path = target
        for sig in ('LayoutUpdated', 'ItemsPropertiesUpdated'):
            self.subs.append(self.bus.signal_subscribe(sender, DBUSMENU, sig, path, None,
                                                       Gio.DBusSignalFlags.NONE, self._menu_signal))

    def _menu_signal(self, *_):
        if not self.refresh_pending:
            self.refresh_pending = True

            def go():
                self.refresh_pending = False
                self.send_menu(self.active, watch=False)
                return False
            GLib.timeout_add(150, go)

    def changed(self, xid):
        """GTK menu models load lazily and change with app state: resend shortly after."""
        if xid != self.active or xid in self.gpending:
            return
        self.gpending.add(xid)

        def go():
            self.gpending.discard(xid)
            if xid == self.active:
                self.send_menu(xid, watch=False)
            return False
        GLib.timeout_add(150, go)

    def forget(self, live_xids):
        for xid in [x for x in self.gsources if x not in live_xids]:
            del self.gsources[xid]

    def gsource(self, xid):
        src = self.gsources.get(xid)
        if src is None and xid:
            props = window_gtk_props(xid)
            if props.get('_GTK_UNIQUE_BUS_NAME') and props.get('_GTK_MENUBAR_OBJECT_PATH'):
                try:
                    src = GMenuSource(self, xid, props)
                except Exception as e:
                    log('gmenu', xid, e)
                    src = None
            self.gsources[xid] = src
        return src

    def send_menu(self, xid, rid=None, watch=True):
        if watch or xid != self.active:
            self.active = xid
            self._watch_active(xid)
        target = self.windows.get(xid)
        if not target:
            src = self.gsource(xid)
            items = []
            if src is not None:
                try:
                    items = src.build()
                except Exception as e:
                    log('gmenu build', e)
            self.agent.broadcast({'ev': 'menu', 'xid': xid, 'items': items, 'rid': rid})
            return
        sender, path = target

        def done(conn, res):
            try:
                rev, layout = conn.call_finish(res).unpack()
                items = menu_node(layout)['children']
            except Exception as e:
                log('GetLayout', e)
                items = []
            self.agent.broadcast({'ev': 'menu', 'xid': xid, 'items': items, 'rid': rid})
        self.bus.call(sender, path, DBUSMENU, 'GetLayout', GLib.Variant('(iias)', (0, -1, [])),
                      GLib.VariantType('(u(ia{sv}av))'), Gio.DBusCallFlags.NONE, 3000, None, done)

    def open_item(self, xid, item, rid=None):
        target = self.windows.get(xid)
        if not target:
            src = self.gsources.get(xid)
            if src is not None:
                def find(items):
                    for it in items:
                        if it['id'] == item:
                            return it['children']
                        r = find(it['children'])
                        if r is not None:
                            return r
                    return None
                kids = find(src.build()) or []
                self.agent.broadcast({'ev': 'menu', 'xid': xid, 'parent': item, 'items': kids, 'rid': rid})
            return
        sender, path = target
        self._event(sender, path, item, 'opened')

        def layout(conn, res):
            try:
                rev, node = conn.call_finish(res).unpack()
                items = menu_node(node)['children']
            except Exception as e:
                log('GetLayout(sub)', e)
                items = []
            self.agent.broadcast({'ev': 'menu', 'xid': xid, 'parent': item, 'items': items, 'rid': rid})

        def about(conn, res):
            try:
                conn.call_finish(res)
            except Exception:
                pass
            self.bus.call(sender, path, DBUSMENU, 'GetLayout', GLib.Variant('(iias)', (item, -1, [])),
                          GLib.VariantType('(u(ia{sv}av))'), Gio.DBusCallFlags.NONE, 3000, None, layout)
        self.bus.call(sender, path, DBUSMENU, 'AboutToShow', GLib.Variant('(i)', (item,)),
                      None, Gio.DBusCallFlags.NONE, 2000, None, about)

    def click(self, xid, item):
        target = self.windows.get(xid)
        if target:
            self._event(target[0], target[1], item, 'clicked')
        elif self.gsources.get(xid) is not None:
            self.gsources[xid].activate(item)

    def _event(self, sender, path, item, kind):
        self.bus.call(sender, path, DBUSMENU, 'Event',
                      GLib.Variant('(isvu)', (item, kind, GLib.Variant('i', 0), now_ts())),
                      None, Gio.DBusCallFlags.NONE, 2000, None, None)


# ---------------------------------------------------------------- notifications server
NOTIFY_XML = '''<node><interface name="org.freedesktop.Notifications">
 <method name="GetCapabilities"><arg type="as" direction="out"/></method>
 <method name="Notify"><arg type="s" direction="in"/><arg type="u" direction="in"/><arg type="s" direction="in"/>
  <arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="as" direction="in"/>
  <arg type="a{sv}" direction="in"/><arg type="i" direction="in"/><arg type="u" direction="out"/></method>
 <method name="CloseNotification"><arg type="u" direction="in"/></method>
 <method name="GetServerInformation"><arg type="s" direction="out"/><arg type="s" direction="out"/>
  <arg type="s" direction="out"/><arg type="s" direction="out"/></method>
 <signal name="NotificationClosed"><arg type="u"/><arg type="u"/></signal>
 <signal name="ActionInvoked"><arg type="u"/><arg type="s"/></signal>
</interface></node>'''
NOTIFY_PATH = '/org/freedesktop/Notifications'
NOTIFY_IFACE = 'org.freedesktop.Notifications'


class Notifications:
    def __init__(self, agent, bus):
        self.agent = agent
        self.bus = bus
        self.next_id = 1
        self.live = set()
        node = Gio.DBusNodeInfo.new_for_xml(NOTIFY_XML)
        bus.register_object(NOTIFY_PATH, node.interfaces[0], self._call, None, None)
        Gio.bus_own_name_on_connection(bus, NOTIFY_IFACE, Gio.BusNameOwnerFlags.REPLACE, None,
                                       lambda *_: log('could not own the notifications name'))

    def _image(self, app_icon, hints):
        try:
            data = hints.get('image-data') or hints.get('image_data') or hints.get('icon_data')
            if data:
                w, h, stride, alpha, bits, ch, pixels = data
                pb = GdkPixbuf.Pixbuf.new_from_bytes(GLib.Bytes.new(bytes(pixels)), GdkPixbuf.Colorspace.RGB,
                                                     alpha, bits, w, h, stride)
                pb = pb.scale_simple(96, 96 * h // max(1, w), GdkPixbuf.InterpType.BILINEAR)
                return png_b64(pb)
            path = hints.get('image-path') or hints.get('image_path') or app_icon
            if path:
                if path.startswith('file://'):
                    path = Gio.File.new_for_uri(path).get_path()
                return self.agent.icons.by_name(path, 96)
        except Exception as e:
            log('notification image', e)
        return None

    def _call(self, conn, sender, path, iface, method, params, inv):
        try:
            if method == 'GetCapabilities':
                inv.return_value(GLib.Variant('(as)', (['body', 'actions', 'icon-static', 'persistence'],)))
            elif method == 'GetServerInformation':
                inv.return_value(GLib.Variant('(ssss)', ('Ubuntu Desk', 'ubuntudesk', str(VERSION), '1.2')))
            elif method == 'Notify':
                app, replaces, icon, summary, body, actions, hints, timeout = params.unpack()
                nid = replaces if replaces else self.next_id
                if not replaces:
                    self.next_id += 1
                self.live.add(nid)
                pairs = [[actions[i], actions[i + 1]] for i in range(0, len(actions) - 1, 2)]
                inv.return_value(GLib.Variant('(u)', (nid,)))
                self.agent.broadcast({'ev': 'notify', 'nid': nid, 'app': app, 'summary': summary, 'body': body,
                                      'icon': self._image(icon, hints), 'actions': pairs, 'timeout': timeout,
                                      'urgency': int(hints.get('urgency', 1))})
            elif method == 'CloseNotification':
                (nid,) = params.unpack()
                inv.return_value(None)
                self.closed(nid, 3)
            else:
                inv.return_dbus_error('org.freedesktop.DBus.Error.UnknownMethod', method)
        except Exception as e:
            log('notify', method, e)
            inv.return_dbus_error('org.freedesktop.DBus.Error.Failed', str(e))

    def closed(self, nid, reason):
        if nid in self.live:
            self.live.discard(nid)
            self.bus.emit_signal(None, NOTIFY_PATH, NOTIFY_IFACE, 'NotificationClosed', GLib.Variant('(uu)', (nid, reason)))
            self.agent.broadcast({'ev': 'notify_closed', 'nid': nid})

    def action(self, nid, key):
        self.bus.emit_signal(None, NOTIFY_PATH, NOTIFY_IFACE, 'ActionInvoked', GLib.Variant('(us)', (nid, key)))
        self.closed(nid, 2)


# ---------------------------------------------------------------- settings helpers
def xfconf(channel, prop, value, typ):
    sval = ('true' if value else 'false') if typ == 'bool' else str(value)
    r = subprocess.run(['xfconf-query', '-c', channel, '-p', prop, '-s', sval], capture_output=True)
    if r.returncode != 0:
        subprocess.run(['xfconf-query', '-c', channel, '-p', prop, '-n', '-t', typ, '-s', sval], capture_output=True)


def apply_appearance(mode):
    mode = 'Dark' if mode == 'Dark' else 'Light'
    cfg = os.path.join(HOME, '.config')
    marker = os.environ.get('UD_APPEARANCE_FILE') or os.path.join(cfg, 'ubuntudesk-appearance')
    try:
        have = open(marker).read().strip()
    except OSError:
        have = 'Light'
    if have == mode or not os.path.isdir('/usr/share/themes/WhiteSur-' + mode):
        return
    icons = 'WhiteSur-dark' if mode == 'Dark' else 'WhiteSur'
    xfconf('xsettings', '/Net/ThemeName', 'WhiteSur-' + mode, 'string')
    xfconf('xsettings', '/Net/IconThemeName', icons, 'string')
    xfconf('xfwm4', '/general/theme', 'WhiteSur-' + mode, 'string')
    if PC:
        # the PC session keeps its theme in its own xfconf store; the user's other desktops are untouched
        os.makedirs(os.path.dirname(marker), exist_ok=True)
        open(marker, 'w').write(mode)
        return
    wp = 'silk-dark.jpg' if mode == 'Dark' else 'silk.jpg'
    r = subprocess.run(['xfconf-query', '-c', 'xfce4-desktop', '-l'], capture_output=True, text=True)
    for prop in r.stdout.split():
        if prop.endswith('/last-image'):
            cur = subprocess.run(['xfconf-query', '-c', 'xfce4-desktop', '-p', prop], capture_output=True, text=True).stdout.strip()
            if cur.startswith('/usr/share/backgrounds/ubuntudesk/silk') or cur.startswith('/usr/share/backgrounds/ubuntudesk/default'):
                xfconf('xfce4-desktop', prop, '/usr/share/backgrounds/ubuntudesk/' + wp, 'string')
    ini = os.path.join(cfg, 'gtk-3.0', 'settings.ini')
    try:
        lines = open(ini).read().splitlines()
        lines = ['gtk-theme-name=WhiteSur-' + mode if l.startswith('gtk-theme-name=') else
                 'gtk-icon-theme-name=' + icons if l.startswith('gtk-icon-theme-name=') else l for l in lines]
        open(ini, 'w').write('\n'.join(lines) + '\n')
    except OSError:
        pass
    os.makedirs(cfg, exist_ok=True)
    open(marker, 'w').write(mode)


def search_files(q, limit=20):
    q = q.lower().strip()
    if len(q) < 2:
        return []
    roots = [os.path.join(HOME, d) for d in ('Desktop', 'Documents', 'Downloads', 'Pictures', 'Music', 'Videos')]
    roots.append(HOME)
    seen, out, deadline = set(), [], time.monotonic() + 0.8
    for root in roots:
        depth0 = root.rstrip('/').count('/')
        for dirpath, dirs, files in os.walk(root):
            dirs[:] = [d for d in dirs if not d.startswith('.') and d != 'Phone']
            if root == HOME or dirpath.count('/') - depth0 >= 4:
                dirs[:] = []
            for name in dirs + files:
                if q in name.lower():
                    p = os.path.join(dirpath, name)
                    if p not in seen:
                        seen.add(p)
                        out.append(p)
            if len(out) >= limit or time.monotonic() > deadline:
                break
        if len(out) >= limit or time.monotonic() > deadline:
            break
    res = []
    for p in out[:limit]:
        try:
            ctype = 'inode/directory' if os.path.isdir(p) else Gio.content_type_guess(p, None)[0]
            icon = Gio.content_type_get_icon(ctype)
        except Exception:
            icon = None
        res.append({'path': p, 'name': os.path.basename(p), 'icon': agent_ref.icons.by_gicon(icon, 64)})
    return res


# ---------------------------------------------------------------- socket server
class Client:
    def __init__(self, agent, sock):
        self.agent = agent
        self.sock = sock
        self.inbuf = b''
        self.out = bytearray()
        self.out_watch = 0
        sock.setblocking(False)
        self.in_watch = GLib.io_add_watch(sock.fileno(), GLib.PRIORITY_DEFAULT,
                                          GLib.IO_IN | GLib.IO_HUP | GLib.IO_ERR, self._readable)

    def _readable(self, fd, cond):
        try:
            data = self.sock.recv(65536)
        except BlockingIOError:
            return True
        except OSError:
            data = b''
        if not data:
            self.close()
            return False
        self.inbuf += data
        if len(self.inbuf) > 4 * 1024 * 1024:
            self.close()
            return False
        while b'\n' in self.inbuf:
            line, self.inbuf = self.inbuf.split(b'\n', 1)
            if line.strip():
                try:
                    msg = json.loads(line)
                except ValueError:
                    continue
                try:
                    self.agent.handle(self, msg)
                except Exception as e:
                    log('handle', msg.get('cmd'), repr(e))
        return True

    def send(self, obj):
        if self.sock is None:
            return
        self.out += (json.dumps(obj, separators=(',', ':')) + '\n').encode()
        self._flush()

    def _flush(self, *_):
        try:
            while self.out:
                n = self.sock.send(self.out)
                del self.out[:n]
        except BlockingIOError:
            pass
        except OSError:
            self.close()
            return False
        if self.out and not self.out_watch:
            self.out_watch = GLib.io_add_watch(self.sock.fileno(), GLib.PRIORITY_DEFAULT, GLib.IO_OUT, self._writable)
        return False

    def _writable(self, *_):
        self.out_watch = 0
        self._flush()
        return False

    def close(self):
        if self.sock is None:
            return
        for w in (self.in_watch, self.out_watch):
            if w:
                GLib.source_remove(w)
        self.in_watch = self.out_watch = 0
        try:
            self.sock.close()
        except OSError:
            pass
        self.sock = None
        self.agent.clients.discard(self)


class Agent:
    def __init__(self):
        self.clients = set()
        self.margins = (24, 0)
        self.icons = Icons()
        self.bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        self.apps = Apps(self)
        self.menus = Menus(self, self.bus)
        self.notifications = Notifications(self, self.bus)
        self.windows = Windows(self)
        apply_appearance(os.environ.get('UD_APPEARANCE', 'Light'))
        os.makedirs(SOCK_DIR, mode=0o700, exist_ok=True)
        try:
            os.unlink(SOCK)
        except OSError:
            pass
        self.server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.server.bind(SOCK)
        os.chmod(SOCK, 0o600)
        self.server.listen(4)
        self.server.setblocking(False)
        GLib.io_add_watch(self.server.fileno(), GLib.PRIORITY_DEFAULT, GLib.IO_IN, self._accept)
        log('listening on', SOCK)

    def _accept(self, *_):
        try:
            conn, _ = self.server.accept()
        except OSError:
            return True
        self.clients.add(Client(self, conn))
        return True

    def broadcast(self, obj):
        for c in list(self.clients):
            c.send(obj)

    def browser(self):
        try:
            return open(os.path.join(ASSETS, 'browser')).read().strip()
        except OSError:
            return ''

    def handle(self, client, m):
        cmd = m.get('cmd')
        rid = m.get('rid')

        def reply(obj):
            if rid is not None:
                obj['rid'] = rid
            client.send(obj)

        if cmd == 'hello':
            scr = self.windows.screen
            reply({'ev': 'hello', 'version': VERSION, 'browser': self.browser(),
                   'screen': [scr.get_width(), scr.get_height()]})
            client.send(self.windows.snapshot())
            w = scr.get_active_window()
            if w:
                self.menus.send_menu(w.get_xid())
        elif cmd == 'apps':
            reply({'ev': 'apps', 'apps': self.apps.listing(int(m.get('size', 96)))})
        elif cmd == 'icon':
            reply({'ev': 'icon', 'name': m.get('name', ''), 'png': self.icons.by_name(m.get('name', ''), int(m.get('size', 96)))})
        elif cmd == 'launch':
            if m.get('app'):
                self.apps.launch(m['app'], m.get('uris'))
            elif m.get('uri'):
                try:
                    ctx = Gdk.Display.get_default().get_app_launch_context()
                    uri = m['uri'] if '://' in m['uri'] else Gio.File.new_for_path(m['uri']).get_uri()
                    Gio.AppInfo.launch_default_for_uri(uri, ctx)
                except GLib.Error as e:
                    log('open', m['uri'], e)
            elif m.get('cmd_line'):
                GLib.spawn_command_line_async(m['cmd_line'])
        elif cmd == 'activate':
            self.windows.activate(int(m['xid']))
        elif cmd == 'close':
            self.windows.close(int(m['xid']))
        elif cmd == 'minimize':
            self.windows.minimize(int(m['xid']))
        elif cmd == 'maximize':
            self.windows.maximize(int(m['xid']))
        elif cmd == 'tile':
            self.windows.tile(int(m['xid']), m.get('how', 'fill'))
        elif cmd == 'quit':
            self.windows.quit_app(m.get('app', ''))
        elif cmd == 'menu':
            self.menus.send_menu(int(m.get('xid', self.menus.active)), rid)
        elif cmd == 'menu_open':
            self.menus.open_item(int(m['xid']), int(m['item']), rid)
        elif cmd == 'menu_click':
            self.menus.click(int(m['xid']), int(m['item']))
        elif cmd == 'search':
            reply({'ev': 'search', 'q': m.get('q', ''), 'files': search_files(m.get('q', ''))})
        elif cmd == 'margins':
            top, bottom = max(0, int(m.get('top', 24))), max(0, int(m.get('bottom', 0)))
            if (top, bottom) != self.margins:
                self.margins = (top, bottom)
                xfconf('xfwm4', '/general/margin_top', top, 'int')
                xfconf('xfwm4', '/general/margin_bottom', bottom, 'int')
        elif cmd == 'prefs':
            if 'maximize_new' in m:
                self.windows.maximize_new = bool(m['maximize_new'])
        elif cmd == 'appearance':
            apply_appearance(m.get('mode', 'Light'))
        elif cmd == 'notif_action':
            self.notifications.action(int(m['nid']), m.get('action', 'default'))
        elif cmd == 'notif_close':
            self.notifications.closed(int(m['nid']), 2)
        elif cmd == 'open_url':
            # a link opened inside Linux: shown in the phone's own browser (Android app)
            url = str(m.get('url', ''))
            if url:
                for c in list(self.clients):
                    if c is not client:
                        c.send({'ev': 'open_url', 'url': url})
        elif cmd == 'ping':
            reply({'ev': 'pong'})


agent_ref = None


def open_url(urls):
    """`ud-agent.py --open-url URL`: hands links to the running agent (the default link handler)."""
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        s.connect(SOCK)
        for u in urls:
            if u and '://' not in u and os.path.exists(u):
                u = 'file://' + os.path.abspath(u)
            s.sendall((json.dumps({'cmd': 'open_url', 'url': u}) + '\n').encode())
        s.close()
        return 0
    except OSError as e:
        sys.stderr.write('ud-agent: cannot reach the agent: %s\n' % e)
        return 1


def main():
    global agent_ref
    if len(sys.argv) > 1 and sys.argv[1] == '--open-url':
        sys.exit(open_url(sys.argv[2:]))
    Gtk.init(sys.argv)
    agent_ref = Agent()
    Gtk.main()


if __name__ == '__main__':
    main()
