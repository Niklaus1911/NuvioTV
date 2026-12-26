#!/usr/bin/env bash
# args: variant round outdir. Seeds real stores, then cold-starts the real app against mock servers.
ADB=$(type -P adb); V=$1 R=$2 OUT=$3; PKG=com.nuviodebug.com; LF=$OUT/10wh.txt; B=/data/local/tmp/10whbak; : > $LF
RUNNER=$(adb shell pm list instrumentation | tr -d '\r' | grep $PKG | sed -E 's/instrumentation:([^ ]+).*/\1/' | head -1)
ACT=$(adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER $PKG | tr -d '\r' | tail -1); echo "ACT=$ACT"
adb() { timeout 40 $ADB "$@"; }
alive() { [ "$(adb get-state 2>/dev/null)" = device ] || { echo "$V|$R|10WH|EMULATOR_DEAD|$1" | tee -a out/lines.txt; pkill -f 10wh-emu.sh; exit 1; }; }
emit() { echo "$V|$R|10WH|$*" | tee -a out/lines.txt $LF; }
as() { adb shell "cd /data/data/$PKG && sh -c '$1'"; }
serve() { # role port mode latency
  pkill -f "10wh-mock.py $1 " 2>/dev/null; [ "$3" = off ] && return
  python3 .github/10wh-mock.py $1 $2 $3 $4 $OUT/req.log > /dev/null 2>&1 & disown; }
inst() { timeout 240 $ADB shell am instrument -w -r -e class com.nuvio.tv.bench.StartupSeedTest "$@" $RUNNER > $OUT/seed.txt; grep -q '^OK (' $OUT/seed.txt || { emit "seedFail|$*"; tail -30 $OUT/seed.txt; }; adb shell am force-stop $PKG; }
save() { as "rm -rf $B/$1; mkdir -p $B/$1; cp -a files shared_prefs $B/$1/; [ -d databases ] && cp -a databases $B/$1/; true"; emit "state|$1|$(adb shell "grep -rhoE 'access-[a-z]+|expiresAt[^0-9]*[0-9-]+' $B/$1/shared_prefs | tr '\n' ' '" | tr -d '\r')"; }
# The seeding process keeps the session it loaded in memory and writes it back, so expired / signed-out are made by editing the stored session.
session() { adb shell "cd /data/data/$PKG/shared_prefs && f=\$(grep -rl access-valid . | head -1) && sed -E '$1' \$f > /data/local/tmp/x && cat /data/local/tmp/x > \$f"; }
restore() { adb shell am force-stop $PKG; as "rm -rf files shared_prefs databases cache/*; cp -a $B/$1/. ."; }
launch() { # name state watchSec deep(0/1) recoverAfter
  local name=$1 state=$2 watch=$3 deep=$4 recover=${5:-}; restore $state; alive $name
  as "mkdir -p code_cache; touch code_cache/probe_marks; rm -f code_cache/probe_deep"; [ $deep = 1 ] && as "touch code_cache/probe_deep"
  : > $OUT/req.log; adb logcat -c; sleep 1
  local off=$(( $(date +%s%3N) - $(adb shell date +%s%3N | tr -d '\r') ))
  local h0=$(date +%s%3N); T0=$h0; adb shell am start -W -n $ACT > $OUT/start.txt
  [ -n "$recover" ] && { sleep $recover; serve backend 8098 ok 100; }
  local drawn="" t0=$(python3 -I -c "print(($h0-($off))/1000)")
  dump() { adb logcat -d -v epoch | awk -v t=$t0 '$1>=t'; }
  for i in $(seq $((watch * 4))); do drawn=$(adb logcat -d -v epoch -s ActivityTaskManager:I ActivityManager:I | awk -v t=$t0 '$1>=t' | grep 'Fully drawn' | tail -1); [ -n "$drawn" ] && break; dump | grep -q '10WH|mark|picker' && break; sleep 0.25; done
  local ms="none" reqs="$(wc -l < $OUT/req.log)"
  if [ -n "$drawn" ]; then ms=$(python3 -I -c "
import re,sys
m=re.search(r'\+(?:(\d+)s)?(?:(\d+)ms)?',sys.argv[1]); print(int(m[1] or 0)*1000+int(m[2] or 0))" "$drawn")
    local at=$(( $(echo "$drawn" | awk '{print int($1*1000)}') + off )); reqs=$(awk -v t=$at '$1<=t && $4 !~ /\/img/' $OUT/req.log | wc -l)
    echo "--- $name before drawn"; awk -v t=$at -v h=$h0 '$1<=t && $4 !~ /\/img/ {print $1-h, $2, $3, $4}' $OUT/req.log | head -60
  fi
  [ -f $OUT/$name-end.png ] || { sleep 1; adb exec-out screencap -p > $OUT/$name-end.png; }
  [ $deep = 1 ] && sleep 11
  [ -z "$drawn" ] && dump | grep -q '10WH|mark|picker' && ms=picker
  emit "launch|$name|fullyDrawnMs=$ms|requestsBeforeDrawn=$reqs|pickerMs=$(dump | grep -oE 'mark\|picker\|ms=[0-9]+' | head -1 | grep -oE '[0-9]+$')"
  dump > $OUT/$name-$(date +%s).log
  dump | grep -hoE '10WH\|.*' | sed "s/^10WH|/$V|$R|10WH|$name|/" | tee -a out/lines.txt >> $LF
  dump | grep -E 'HomeGate|SessionStatus|AuthManager' | tail -12
}
ctl() { echo "$1" > $OUT/ctl.json; }
content() { adb shell content call --uri content://$PKG.bench.startupprobe --method $1 ${2:+--arg $2} | tr -d '\r'; }
state() { emit "dump|$1|$(content dump | sed -E 's/.*\[\{r=(.*)\}\].*/\1/')"; }
texts() { adb shell rm -f /sdcard/u.xml; adb shell uiautomator dump /sdcard/u.xml > /dev/null 2>&1; adb shell cat /sdcard/u.xml | grep -oE ' text="[^"]+"' | sed -E 's/ text="(.*)"/\1/' | head -40; }
screen() { # name tag: what the user sees right now
  adb exec-out screencap -p > $OUT/$1-$2.png; texts > $OUT/$1-$2.txt; local k=other
  grep -q "to access" $OUT/$1-$2.txt && k=PIN; [ $k = other ] && grep -qi "watching?" $OUT/$1-$2.txt && k=PICKER
  [ $k = other ] && grep -qiE "Sign In With QR|Continue without account" $OUT/$1-$2.txt && k=QR
  [ $k = other ] && grep -qE "Catalog|title [0-9]" $OUT/$1-$2.txt && k=HOME; [ -s $OUT/$1-$2.txt ] || k=LOADING
  adb shell dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity' | grep -q $PKG || k="NOT_IN_APP"
  emit "screen|$1|$2|t=$(( ($(date +%s%3N) - T0) / 1000 ))s|$k|$(head -4 $OUT/$1-$2.txt | tr '\n' ';')"; }
expire() { session 's/access-valid/access-expired/; s/(expiresAt[^0-9]*)20[0-9][0-9]/\12020/'; }
logout_state() { inst -e phase session -e token none; session '/access-valid/d'; }
derive() { # from to then "phase args" lines on stdin
  # adb reads stdin, so everything but the loop itself must not see the list of phases.
  restore $1 < /dev/null; local c=0 l; while read -r l; do [ -n "$l" ] && { inst $l < /dev/null; c=$((c + 1)); }; done
  [ $c -gt 0 ] || emit "seedFail|$2 ran no phase"; { save $2; adb shell am force-stop $PKG; state seeded-$2; adb shell am force-stop $PKG; } < /dev/null; }
adb root; sleep 3; adb wait-for-device; adb shell setenforce 0; adb shell settings put global stay_on_while_plugged_in 3
ctl '{}'; serve addon 8099 ok 150; serve backend 8098 ok 50; sleep 1
for size in $(cat .github/10wh-sizes); do s=${size%%:*}; n=${size##*:}
  adb shell pm clear $PKG; inst -e phase config; inst -e phase data -e n $n
  inst -e phase session -e token valid
  adb shell am start -W -n $ACT; sleep 15; alive warm-$s; adb shell am force-stop $PKG; save ${s}_valid
done
. .github/10wh-scenarios-$(cat .github/10wh-set).sh
exit 0
