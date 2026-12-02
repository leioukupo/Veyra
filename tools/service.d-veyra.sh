#!/system/bin/sh
# Veyra pen boot fixes (Magisk service.d, runs as root late in boot).
# The rk817 capture path comes back as MIC OFF after every boot -> Main Mic.
# The key companion normally lives in init (/system/etc/init/veyra.rc); the
# fallback start below only runs if that file is missing.
tinymix 1 1 2>/dev/null
if [ ! -f /system/etc/init/veyra.rc ]; then
  setsid /data/local/tmp/veyra/keyd-loop.sh >/dev/null 2>&1 &
fi
