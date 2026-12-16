#!/system/bin/sh
# Veyra pen: make the rk817 ADC actually deliver samples.
#
# Control 1 of the rockchip,rk817-codec mixer is "Capture MIC Path" and it comes up as
# MIC OFF at boot; the HAL also clears it whenever an input stream enters standby. With it
# OFF the capture is pure digital zero - for BOTH capture links, because the PDM link
# (card 0 dev 1, the microphone this board actually has) is an rk817 dai as well
# ("ff0a0000.pdm-rk817-hifi"). Framework streams survive anyway since route_set_input_source
# re-asserts Main Mic on stream start; anything capturing ALSA directly (micd, tinycap)
# is dead without this reset.
#
# This is the root-side half of the fix (the app re-asserts the same control before
# every take, see app/src/com/veyra/pen/MicPath.java). It runs from init
# (/system/etc/init/veyra.rc, on property:sys.boot_completed=1) and from
# keyd-loop.sh. NOT from /data/adb/service.d: that directory is a Magisk feature and
# this unit has no Magisk (only /system/xbin/su), so it never ran.
#
#   1 = Control  "Capture MIC Path"      value 1 = "Main Mic"
LOG=/data/local/tmp/veyra/micpath.log
i=0
while [ $i -lt 5 ]; do
  tinymix 1 1 2>/dev/null
  if tinymix 2>/dev/null | grep "Capture MIC" | grep -q "Main Mic"; then
    echo "$(date) micpath: Capture MIC Path = Main Mic" >> "$LOG"
    exit 0
  fi
  i=$((i + 1))
  sleep 2
done
echo "$(date) micpath: STILL not Main Mic (mixer controls: $(tinymix 2>/dev/null | wc -l))" >> "$LOG"
exit 1
