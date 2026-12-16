#!/system/bin/sh
# Veyra pen: stream the microphone (RK3326 PDM, card 0 / device 1) straight to the app.
#
# This is only a fallback: the framework path (AudioRecord, config asr_capture=android)
# already records real speech on this board. It exists for the case where the HAL route
# or its effects get in the way, because we then capture ALSA ourselves and hand the PCM
# over a fifo; com.veyra.pen reads it (app/src/com/veyra/pen/MicBridge.java).
#
# Measured 2026-12-16 with the pen's own speaker as the stimulus:
#   dev 1 (PDM)  @16k  peak 6055-9878 while speaking   <- this is the microphone
#   dev 0 (I2S)  @16k  peak 220 idle -> 288 while speaking (unwired, crosstalk only)
# Direct ALSA capture also needs "Capture MIC Path" = Main Mic (tools/micpath.sh); the
# HAL sets that by itself for framework streams, tinycap never would.
#
# Runs as root from init (/system/etc/init/veyra.rc). It only captures while the app
# keeps the marker file alive, so the mic stays dark when the pen is idle.
DIR=/data/local/tmp/veyra
MIC=$DIR/mic
FIFO=$MIC/pcm.fifo
ON=$MIC/mic.on
LOG=$MIC/micd.log

mkdir -p $MIC
chmod 777 $MIC
[ -p $FIFO ] || { mkfifo $FIFO; }
chmod 666 $FIFO

echo "$(date) micd: start (fifo=$FIFO trigger=$ON)" >> "$LOG"

while :; do
  # wait for a capture request
  while [ ! -f "$ON" ]; do sleep 0.2; done
  $DIR/micpath.sh                                    # ADC route: Main Mic
  echo "$(date) micd: capturing card0/dev1 (PDM) 16k stereo" >> "$LOG"
  tinycap "$FIFO" -D 0 -d 1 -c 2 -r 16000 -b 16 >> "$LOG" 2>&1 &
  CAP=$!
  # stop as soon as the app lets go, or if tinycap dies (device busy, xrun, ...)
  while [ -f "$ON" ] && kill -0 $CAP 2>/dev/null; do sleep 0.2; done
  kill $CAP 2>/dev/null
  wait $CAP 2>/dev/null
  rm -f "$ON"
  echo "$(date) micd: capture ended" >> "$LOG"
  sleep 0.3
done
