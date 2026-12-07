#!/usr/bin/env python3
"""Exercises ud-agent over its Unix socket (host test harness).
Usage: tools/agent-probe.py <path/to/agent.sock>
Checks: hello, apps (+icons), launch, windows event, global menu of a GTK app, submenu, search,
notifications, tiling, close. Exits non-zero on the first failed check."""
import base64
import json
import socket
import sys
import time

sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
sock.connect(sys.argv[1])
sock.settimeout(0.2)
buf = b''
events = []


def send(**m):
    sock.sendall((json.dumps(m) + '\n').encode())


def pump(seconds):
    global buf
    end = time.time() + seconds
    while time.time() < end:
        try:
            d = sock.recv(1 << 20)
            if not d:
                raise SystemExit('agent closed the connection')
            buf += d
        except socket.timeout:
            pass
        while b'\n' in buf:
            line, buf = buf.split(b'\n', 1)
            events.append(json.loads(line))


def wait_for(pred, seconds, what):
    end = time.time() + seconds
    while time.time() < end:
        for e in events:
            if pred(e):
                events.remove(e)
                return e
        pump(0.2)
    raise SystemExit('FAIL: ' + what)


def ok(msg):
    print('ok  ', msg, flush=True)


send(cmd='hello', rid=1)
h = wait_for(lambda e: e.get('ev') == 'hello', 10, 'hello')
ok('hello version=%s browser=%s screen=%s' % (h['version'], h['browser'], h['screen']))

send(cmd='apps', size=96, rid=2)
a = wait_for(lambda e: e.get('ev') == 'apps', 20, 'apps')['apps']
with_icons = [x for x in a if x['icon']]
ok('apps: %d (%d with icons): %s' % (len(a), len(with_icons), ', '.join(x['name'] for x in a[:12])))
png = base64.b64decode(with_icons[0]['icon'])
assert png[:8] == b'\x89PNG\r\n\x1a\n', 'icon is not a PNG'
ok('icon is a PNG (%d bytes)' % len(png))

send(cmd='icon', name='user-trash-full', size=96, rid=3)
ic = wait_for(lambda e: e.get('ev') == 'icon', 10, 'icon')
ok('named icon user-trash-full: %s' % ('yes' if ic['png'] else 'missing'))

send(cmd='margins', top=24, bottom=70)
send(cmd='prefs', maximize_new=False)
send(cmd='launch', app='org.xfce.mousepad.desktop')
w = wait_for(lambda e: e.get('ev') == 'windows' and any(x['app'] == 'org.xfce.mousepad.desktop' for x in e['list']), 30,
             'mousepad window in windows event')
mp = [x for x in w['list'] if x['app'] == 'org.xfce.mousepad.desktop'][0]
ok('window: xid=%d title=%r app_name=%r geom=%dx%d+%d+%d client_y=%d' % (
    mp['xid'], mp['title'], w['app_name'], mp['w'], mp['h'], mp['x'], mp['y'], mp['cy']))

xid = mp['xid']
time.sleep(1.5)
send(cmd='menu', xid=xid, rid=4)
m = wait_for(lambda e: e.get('ev') == 'menu' and e.get('xid') == xid and e.get('items') and 'parent' not in e, 20,
             'global menu with items')
tops = [i['label'] for i in m['items'] if i['visible']]
ok('global menu: %s' % tops)
first = m['items'][0]
send(cmd='menu_open', xid=xid, item=first['id'], rid=5)
sub = wait_for(lambda e: e.get('ev') == 'menu' and e.get('parent') == first['id'], 10, 'submenu')
ok('%s menu: %s' % (first['label'], ['%s %s' % (i['label'], i['shortcut']) for i in sub['items'] if i['type'] != 'separator'][:8]))

send(cmd='search', q='welc', rid=6)
s = wait_for(lambda e: e.get('ev') == 'search', 10, 'search')
ok('file search "welc": %s' % [f['path'] for f in s['files']])

send(cmd='launch', cmd_line="gdbus call --session --dest org.freedesktop.Notifications "
     "--object-path /org/freedesktop/Notifications --method org.freedesktop.Notifications.Notify "
     "Probe 0 dialog-information 'Hello' 'From the probe' \"['open','Open']\" {} 5000")
n = wait_for(lambda e: e.get('ev') == 'notify', 10, 'notification')
ok('notification: %s / %s / actions=%s icon=%s' % (n['summary'], n['body'], n['actions'], bool(n['icon'])))
send(cmd='notif_action', nid=n['nid'], action='open')
wait_for(lambda e: e.get('ev') == 'notify_closed' and e['nid'] == n['nid'], 5, 'notification closed')
ok('notification action + close')

send(cmd='tile', xid=xid, how='left')
t = wait_for(lambda e: e.get('ev') == 'windows' and any(x['xid'] == xid and x['x'] == 0 and x['y'] <= 30 for x in e['list']),
             10, 'window tiled left')
mp = [x for x in t['list'] if x['xid'] == xid][0]
ok('tile left: %dx%d+%d+%d' % (mp['w'], mp['h'], mp['x'], mp['y']))
send(cmd='tile', xid=xid, how='fill')
t = wait_for(lambda e: e.get('ev') == 'windows' and any(x['xid'] == xid and x['max'] for x in e['list']), 10, 'maximized')
mp = [x for x in t['list'] if x['xid'] == xid][0]
ok('maximized within margins: %dx%d+%d+%d' % (mp['w'], mp['h'], mp['x'], mp['y']))

if len(sys.argv) > 2 and sys.argv[2] == 'keep':
    print('leaving the window open')
    sys.exit(0)
send(cmd='close', xid=xid)
wait_for(lambda e: e.get('ev') == 'windows' and not any(x['xid'] == xid for x in e['list']), 10, 'window closed')
ok('close')
print('ALL OK')
