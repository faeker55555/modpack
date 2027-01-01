#!/usr/bin/env bash
# TexelRT live-client harness (s-0446). Runs the REAL dev Minecraft 1.21.1 NeoForge client (gradle runClient, game dir ./run)
# on Artem's X display (:0) with a chosen mod profile, optionally driving it with an autotest script, and collects logs/screens.
#
#   ./mcrun.sh start [profile] [script]  start client in background. profile: rt (texelrt only) | sable (+sable) | create (+create)
#                                        | aero (+create+sable+aeronautics, default) ; script: autotest file (see AutoTest.java)
#   ./mcrun.sh wait [secs]               wait until the run finishes (autotest ends with `quit`) or secs pass (default 300)
#   ./mcrun.sh status                    running? last log lines + autotest result line
#   ./mcrun.sh log [N]                   tail of latest log (default 60)    ./mcrun.sh shots  list screenshots in run/screenshots
#   ./mcrun.sh x NAME                    desktop screenshot of the whole X display -> run_logs/NAME.png (works with any window)
#   ./mcrun.sh stop                      stop ONLY the client this script started (pidfile run_logs/client.pid)
#   ./mcrun.sh report [log]   per-phase table of frame times, fps and spike metrics while moving
#   ./mcrun.sh test [profile] [script]   start + wait + print results (default script: autotest/sable_basic.txt)
# env: MC_DESKTOP=1 (window on Artem's desktop; default: private headless display), DISPLAY_OVERRIDE (any other X display), MC_W/MC_H (1280x720), MC_RD (render distance, 8), MC_JVM (extra JVM args)
set -uo pipefail
cd "$(dirname "$0")"
ROOT=$PWD
export JAVA_HOME="${JAVA_HOME:-$HOME/.gradle/jdks/eclipse_adoptium-21-amd64-linux.2}"
export DISPLAY="${DISPLAY_OVERRIDE:-:0}"
LOGS=$ROOT/run_logs; mkdir -p "$LOGS" run/mods run/config
M=$ROOT/mods_and_pbr_resources
W=${MC_W:-1280}; H=${MC_H:-720}; RD=${MC_RD:-8}

profile_mods() {
  case "$1" in
    rt) echo "";;
    frost) echo "sodium-neoforge-0.8.13+mc1.21.1.jar create-1.21.1-6.0.10.jar sable-neoforge-1.21.1-2.0.6.jar create-aeronautics-bundled-1.21.1-1.3.3.jar Kiwi-1.21.1-NeoForge-15.8.9.jar SnowRealMagic-1.21.1-NeoForge-12.2.11.jar";;
    full) echo "sodium-neoforge-0.8.13+mc1.21.1.jar create-1.21.1-6.0.10.jar sable-neoforge-1.21.1-2.0.6.jar create-aeronautics-bundled-1.21.1-1.3.3.jar";;
    sodium) echo "sodium-neoforge-0.8.13+mc1.21.1.jar";;
    sable) echo "sable-neoforge-1.21.1-2.0.6.jar";;
    create) echo "create-1.21.1-6.0.10.jar";;
    aero|*) echo "create-1.21.1-6.0.10.jar sable-neoforge-1.21.1-2.0.6.jar create-aeronautics-bundled-1.21.1-1.3.3.jar";;
  esac
}
prep() {
  local prof=$1
  find run/mods -maxdepth 1 -type l -delete
  for j in $(profile_mods "$prof"); do ln -sf "$M/$j" "run/mods/$j"; done
  # s-0686: the frost mod as built in ../frost (NOFROST=1 leaves it out)
  [ "${NOFROST:-0}" = 1 ] || { [ -f "$ROOT/../frost/build/libs/faek-frost-0.1.0.jar" ] && ln -sf "$ROOT/../frost/build/libs/faek-frost-0.1.0.jar" run/mods/faek-frost.jar; }
  echo "eula=true" > run/eula.txt
  # options: windowed, small, no pause on focus loss, no tutorial/onboarding, keep the user's other settings if file exists
  touch run/options.txt
  for kv in "fullscreen:false" "overrideWidth:$W" "overrideHeight:$H" "renderDistance:$RD" "simulationDistance:6" "pauseOnLostFocus:false" \
            "tutorialStep:none" "onboardAccessibility:false" "skipMultiplayerWarning:true" "lang:en_us" "maxFps:60" "enableVsync:false" \
            "joinedFirstServer:true" "narrator:0" "soundCategory_master:0.0"; do
    k=${kv%%:*}; if grep -q "^$k:" run/options.txt; then sed -i "s#^$k:.*#$kv#" run/options.txt; else echo "$kv" >> run/options.txt; fi
  done
}
case "${1:-help}" in
  start)
    prof=${2:-aero}; script=${3:-}
    if [ -f "$LOGS/client.pid" ] && kill -0 "$(cat "$LOGS/client.pid")" 2>/dev/null; then echo "already running pid $(cat "$LOGS/client.pid") (./mcrun.sh stop)"; exit 1; fi
    prep "$prof"
    ts=$(date -u +%Y%m%dT%H%M%S); LOG=$LOGS/client_$ts.log; ln -sf "$LOG" "$LOGS/latest.log"
    JVM="-Dtexelrt.debug=true -Dtexelrt.profile=$prof ${MC_JVM:-}"
    if [ -n "$script" ]; then JVM="$JVM -Dtexelrt.autotest=$(readlink -f "$script") -Dtexelrt.autotestOut=$ROOT/run_logs/autotest_$ts"; fi
    export TEXELRT_RUN_JVM="$JVM"
    export TEXELRT_RUN_ARGS="--width $W --height $H"
    echo "profile=$prof script=${script:-none} log=$LOG"
    # s-0538: by default the client runs on an invisible display of its own (gamescope headless, real NVIDIA GL). On Artem's desktop it took the keyboard focus while he was
    # typing, and his window manager resized it in the middle of a measurement. MC_DESKTOP=1 brings the window back; DISPLAY_OVERRIDE picks any other X display.
    RUN="./gradlew --console=plain runClient"
    if [ "${MC_DESKTOP:-0}" != 1 ] && [ -z "${DISPLAY_OVERRIDE:-}" ] && command -v gamescope >/dev/null; then
      RUN="gamescope --backend headless -W $W -H $H -r 240 -- $RUN"
    fi
    setsid nohup $RUN > "$LOG" 2>&1 < /dev/null &
    echo $! > "$LOGS/client.pid"; echo "started gradle pid $(cat "$LOGS/client.pid")";;
  wait)
    t=${2:-300}; pid=$(cat "$LOGS/client.pid" 2>/dev/null || echo 0)
    for ((i=0;i<t;i+=2)); do kill -0 "$pid" 2>/dev/null || { echo "finished after ~${i}s"; exit 0; }; sleep 2; done; echo "still running after ${t}s"; exit 2;;
  status)
    pid=$(cat "$LOGS/client.pid" 2>/dev/null || echo 0)
    if kill -0 "$pid" 2>/dev/null; then echo "RUNNING gradle pid $pid"; else echo "not running"; fi
    grep -hE "AUTOTEST|TexelRT perf" "$LOGS/latest.log" 2>/dev/null | tail -8; tail -5 "$LOGS/latest.log" 2>/dev/null;;
  log) tail -n "${2:-60}" "$LOGS/latest.log";;
  report) python3 "$ROOT/phase_report.py" "${2:-$LOGS/latest.log}";;
  shots) ls -la run/screenshots 2>/dev/null; ls -d run_logs/autotest_* 2>/dev/null | tail -3;;
  x) import -display "$DISPLAY" -window root "$LOGS/${2:-desktop}.png" && echo "$LOGS/${2:-desktop}.png";;
  stop)
    pid=$(cat "$LOGS/client.pid" 2>/dev/null || echo 0)
    if kill -0 "$pid" 2>/dev/null; then pkill -TERM -P "$pid" 2>/dev/null; kill -TERM "$pid" 2>/dev/null; sleep 3
      # the forked client JVM is a child of the gradle worker; only kill JVMs whose cwd is our run dir
      for p in $(pgrep -f "net.neoforged.devlaunch|cpw.mods.bootstraplauncher" 2>/dev/null); do
        [ "$(readlink /proc/$p/cwd 2>/dev/null)" = "$ROOT/run" ] && kill -TERM "$p"; done
      echo stopped; else echo "not running"; fi;;
  test) "$0" start "${2:-aero}" "${3:-autotest/sable_basic.txt}" && "$0" wait "${MC_TIMEOUT:-420}"; "$0" status; ls run_logs | tail -5;;
  *) sed -n 2,16p "$0";;
esac
