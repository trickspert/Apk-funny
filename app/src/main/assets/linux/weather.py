#!/usr/bin/env python3
"""Fetches current weather for the desktop widget (wttr.in, location from the IP address).
Writes ~/.cache/ubuntudesk/weather: city|temp|condition|high|low|unit. Optional settings in
~/.config/ubuntudesk/weather.conf:  CITY=Berlin   UNITS=F"""
import json, os, sys, time, urllib.parse, urllib.request

home = os.path.expanduser("~")
out = os.path.join(home, ".cache/ubuntudesk/weather")
conf = {}
try:
    for line in open(os.path.join(home, ".config/ubuntudesk/weather.conf")):
        if "=" in line:
            k, v = line.split("=", 1); conf[k.strip().upper()] = v.strip()
except OSError:
    pass
if os.path.exists(out) and time.time() - os.path.getmtime(out) < 1500 and "--force" not in sys.argv:
    sys.exit(0)
city = conf.get("CITY", "")
unit = "F" if conf.get("UNITS", "C").upper().startswith("F") else "C"
url = "https://wttr.in/" + urllib.parse.quote(city) + "?format=j1"
try:
    req = urllib.request.Request(url, headers={"User-Agent": "curl/8"})
    d = json.load(urllib.request.urlopen(req, timeout=15))
    cur = d["current_condition"][0]
    today = d["weather"][0]
    area = d.get("nearest_area", [{}])[0]
    name = city or (area.get("areaName", [{"value": ""}])[0]["value"])
    t = cur["temp_" + unit]
    hi = today["maxtemp" + unit]; lo = today["mintemp" + unit]
    cond = cur["weatherDesc"][0]["value"].strip()
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out + ".tmp", "w") as f:
        f.write("|".join([name, t, cond, hi, lo, unit]))
    os.replace(out + ".tmp", out)
except Exception as e:  # offline: keep the old value, the widget shows "--" when there is none
    print("weather:", e, file=sys.stderr)
