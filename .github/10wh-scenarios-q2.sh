# Who gets in, and what stays locked. "ok" = pick the focused (first) profile.
b() { serve backend 8098 $1 $2; sleep 1; }
ok() { adb shell input keyevent 23; }
derive small_valid two_valid <<< "-e phase profile"
derive small_valid none_e <<< "-e phase remember -e id 1"; restore none_e; expire; save none_e
derive two_valid part_e <<< "-e phase locks -e map 1=false"; restore part_e; expire; save part_e
derive small_valid lk_e <<< "-e phase remember -e id 1
-e phase locks -e map 1=true"; restore lk_e; expire; save lk_e
derive small_valid rv <<< "-e phase remember -e id 1
-e phase locks -e map 1=false"; restore rv; expire; save re
derive two_valid tv <<< "-e phase locks -e map 1=false,2=false"
echo "== PIN this TV has learned"
b off 0; launch pin-refused lk_e 25 0; sleep 1; screen pin-refused a-start; ok; sleep 2; screen pin-refused b-picked
for k in 8 9 10 11; do adb shell input keyevent $k; done; sleep 4; screen pin-refused c-typed; state pin-refused
echo "== Lock states unknown: wait like dev"
launch locks-empty none_e 25 0; screen locks-empty end
launch locks-partial part_e 25 0; screen locks-partial end
echo "== Nothing opens by itself; Home opens after a pick; profile switch goes back to the picker"
launch pick-refused re 25 0; sleep 5; screen pick-refused a-start; ok; sleep 8; screen pick-refused b-picked
adb shell input keyevent 21; sleep 1; for i in 1 2 3 4 5 6 7 8; do adb shell input keyevent 19; done; sleep 1; screen pick-refused c-sidebar; ok; sleep 3; screen pick-refused d-switched
echo "== Login in its last 20%: only an event, no status"
restore rv; soon=$(date -u -d '+10 min' +%Y-%m-%dT%H:%M:%SZ); session "s/(expiresAt[^0-9]*)[0-9]{4}-[0-9T:.-]+Z/\1$soon/"; save soon
launch last20-refused soon 25 0; sleep 1; screen last20-refused end
echo "== Network back while the picker is open; a PIN was set elsewhere meanwhile"
ctl '{"locks": {"1": true}}'; launch netback re 25 0; b ok 100; sleep 16; screen netback a-signedin; state netback; ok; sleep 2; screen netback b-picked
echo "== Login revoked while the picker is open, and after a pick"
ctl '{}'; b off 0; launch revoked-picker re 25 0; b revoked 100; sleep 16; screen revoked-picker end; state revoked-picker
b off 0; launch revoked-home re 25 0; ok; sleep 6; b revoked 100; sleep 16; screen revoked-home end; state revoked-home
b off 0; launch signout-picker re 25 0; content signout; sleep 5; screen signout-picker end; state signout-picker
echo "== Account server lost in the middle of a session"
ctl '{"ttl": 40}'; b ok 50; launch midsession re 25 0; sleep 4; screen midsession a-home; b off 0; sleep 55; screen midsession b-lost; adb logcat -d | grep -iE 'SessionStatus|refresh' | tail -5
ctl '{}'
echo "== Android restores the app with a saved selection"
reopen() { adb shell input keyevent 3; sleep 3; adb shell am kill $PKG; sleep 2; adb shell pidof $PKG && emit "restore|$1|STILL ALIVE"; }
for st in valid expired; do
  b ok 50; launch restore-$st tv 25 0; ok; sleep 9; screen restore-$st a-home; adb shell input keyevent 20; sleep 1; ok; sleep 5; screen restore-$st b-detail
  reopen $st; [ $st = expired ] && { expire; b off 0; }
  T0=$(date +%s%3N); adb shell am start -W -n $ACT > /dev/null; sleep 14; screen restore-$st c-reopened
  [ $st = expired ] && { ok; sleep 8; screen restore-$st d-picked; }
done
