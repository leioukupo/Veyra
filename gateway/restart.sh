#!/bin/bash
# dev helper: restart hub + agents (and the fake ASR/TTS/AI services).
# Export FAKE_ASR_TEXT before calling to drive the pen with a fixed transcript.
cd "$(dirname "$0")"
./stop.sh
sleep 1
./start.sh
# supervised: the fakes are what the pen acceptance test talks to, so a crash
# must not silently leave the pen with red status lights
start_sup() {  # $1=script $2=log $3=pidfile
  ( setsid nohup bash -c "while :; do python3 $1 >> $2 2>&1; sleep 2; done" \
      >/dev/null 2>&1 & echo $! > "$3" )
}
start_sup fake_asr.py fake_asr.log fake_asr.pid
start_sup fake_tts.py fake_tts.log fake_tts.pid
start_sup fake_ai.py fake_ai.log fake_ai.pid
sleep 3
PORT=$(sed -n 's/^port=//p' hub.config | head -1); PORT=${PORT:-8765}
echo "--- health ---"
echo "hub:  $(curl -s http://127.0.0.1:$PORT/health)"
echo "asr: $(curl -s http://127.0.0.1:18001/health)"
echo "tts: $(curl -s http://127.0.0.1:18003/health)"
echo "ai:  $(curl -s http://127.0.0.1:18005/health)"
