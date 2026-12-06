#!/bin/bash
# Runs at the start of each XFCE session (autostart): dock defaults, light/dark appearance, dock.
CFG=$HOME/.config
mkdir -p "$CFG"
if [ ! -f "$CFG/ubuntudesk-dconf-v1" ] && [ -f /usr/share/ubuntudesk/plank.dconf ]; then
  dconf load /net/launchpad/plank/docks/ < /usr/share/ubuntudesk/plank.dconf && touch "$CFG/ubuntudesk-dconf-v1"
fi

want=${UD_APPEARANCE:-Light}
case "$want" in Light|Dark) ;; *) want=Light ;; esac
have=$(cat "$CFG/ubuntudesk-appearance" 2>/dev/null || echo Light)
if [ "$want" != "$have" ] && [ -d "/usr/share/themes/WhiteSur-$want" ]; then
  if [ "$want" = Dark ]; then icons=WhiteSur-dark; else icons=WhiteSur; fi
  xfconf-query -c xsettings -p /Net/ThemeName -s "WhiteSur-$want"
  xfconf-query -c xsettings -p /Net/IconThemeName -s "$icons"
  xfconf-query -c xfwm4 -p /general/theme -s "WhiteSur-$want"
  xfconf-query -c xfce4-panel -p /panels/dark-mode -s "$([ "$want" = Dark ] && echo true || echo false)"
  dconf write /net/launchpad/plank/docks/dock1/theme "'WhiteSur-$want'"
  # swap the wallpaper too, unless the user picked their own
  if [ "$want" = Dark ]; then wp=silk-dark.jpg; else wp=silk.jpg; fi
  for prop in $(xfconf-query -c xfce4-desktop -l 2>/dev/null | grep '/last-image$'); do
    cur=$(xfconf-query -c xfce4-desktop -p "$prop")
    case "$cur" in /usr/share/backgrounds/ubuntudesk/silk*|/usr/share/backgrounds/ubuntudesk/default*)
      xfconf-query -c xfce4-desktop -p "$prop" -s "/usr/share/backgrounds/ubuntudesk/$wp" ;; esac
  done
  sed -i "s/^gtk-theme-name=.*/gtk-theme-name=WhiteSur-$want/;s/^gtk-icon-theme-name=.*/gtk-icon-theme-name=$icons/" \
      "$CFG/gtk-3.0/settings.ini" 2>/dev/null
  echo "$want" > "$CFG/ubuntudesk-appearance"
fi

# Spotlight-style search on Super+Space (and Ctrl+Space)
if [ ! -f "$CFG/ubuntudesk-keys-v1" ]; then
  xfconf-query -c xfce4-keyboard-shortcuts -p "/commands/custom/<Super>space" -n -t string -s "xfce4-appfinder --collapsed" &&
  xfconf-query -c xfce4-keyboard-shortcuts -p "/commands/custom/<Primary>space" -n -t string -s "xfce4-appfinder --collapsed" &&
  touch "$CFG/ubuntudesk-keys-v1"
fi

# the dock needs the compositor; give xfwm4 a moment
sleep 2
pgrep -x plank >/dev/null || exec plank
