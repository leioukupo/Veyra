#!/system/bin/sh
# Veyra pen boot fixes (Magisk service.d).
#
# NOTE: service.d is a Magisk feature. This unit has no Magisk (only
# /system/xbin/su), so this script never runs there - the real boot hooks are
# /system/etc/init/veyra.rc (key companion + the mic path oneshot) and
# keyd-loop.sh. Keep this only for units that do run Magisk.
# The rk817 capture path comes back as MIC OFF after every boot -> Main Mic.
[ -x /data/local/tmp/veyra/micpath.sh ] && /data/local/tmp/veyra/micpath.sh
if [ ! -f /system/etc/init/veyra.rc ]; then
  setsid /data/local/tmp/veyra/keyd-loop.sh >/dev/null 2>&1 &
fi
