#!/usr/bin/env python3
"""Starts the apps in ~/.config/autostart and /etc/xdg/autostart that belong in an XFCE-like
session, except other desktops' panels, docks and helpers the Ubuntu Desk session runs itself."""
import os
import time

import gi
from gi.repository import Gio, GLib

SKIP = ('panel', 'plank', 'xfdesktop', 'notifyd', 'notification-daemon', 'dunst', 'tint2', 'docky', 'cairo-dock',
        'latte', 'nm-applet', 'polkit', 'screensaver', 'light-locker', 'xscreensaver', 'conky', 'picom', 'compton',
        'xfce4-session', 'xfsettingsd', 'xfwm4', 'ubuntudesk')


def wanted(path, info):
    base = os.path.basename(path).lower()
    if any(s in base for s in SKIP):
        return False
    kf = GLib.KeyFile()
    try:
        kf.load_from_file(path, GLib.KeyFileFlags.NONE)
    except GLib.Error:
        return False
    def boolean(key, default):
        try:
            return kf.get_boolean('Desktop Entry', key)
        except GLib.Error:
            return default
    if boolean('Hidden', False) or not boolean('X-GNOME-Autostart-enabled', True):
        return False
    if boolean('X-XFCE-Autostart-Override', False):
        return True
    return info.get_show_in('XFCE')


def main():
    time.sleep(2)
    seen = set()
    dirs = [os.path.join(GLib.get_user_config_dir(), 'autostart')] + [os.path.join(d, 'autostart') for d in GLib.get_system_config_dirs()]
    for d in dirs:
        try:
            names = sorted(os.listdir(d))
        except OSError:
            continue
        for n in names:
            if not n.endswith('.desktop') or n in seen:
                continue
            seen.add(n)  # a user entry overrides the system one with the same name
            p = os.path.join(d, n)
            try:
                info = Gio.DesktopAppInfo.new_from_filename(p)
            except TypeError:
                info = None
            if info is None or not wanted(p, info):
                continue
            try:
                info.launch([], None)
                print('[autostart]', n, flush=True)
            except GLib.Error as e:
                print('[autostart]', n, e, flush=True)


if __name__ == '__main__':
    main()
