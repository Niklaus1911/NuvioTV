# The account changes on another device while this TV works offline; then the login recovers.
b() { serve backend 8098 $1 $2; sleep 1; }
derive small_valid rv <<< "-e phase remember -e id 1
-e phase locks -e map 1=false"
ctl '{"locks": {"1": false}}'
echo '{"addons": [{"url": "http://10.0.2.2:8099/bench", "sort_order": 0, "enabled": true}], "creds": {}, "library": {}, "progress": {}, "profiles": [[1, "One"]]}' > $OUT/state.json
b ok 100; launch seed rv 30 0; sleep 12; content edit old; sleep 8; state seed
adb shell am force-stop $PKG; save ed_rv; cp $OUT/state.json $OUT/state-old.json; restore ed_rv; expire; save ed_re
server() { emit "server|$1|$(python3 -I -c "
import json,sys; s=json.load(open(sys.argv[1])); L=lambda d: sorted(k for k in d if 'tt77' in k or 'tt88' in k)
print('profiles=',[n for i,n in s['profiles']],'addons=',[a['url'].rsplit('/',1)[1] for a in s['addons']],'library=',L(s['library']),'key=',s['creds'].get('debrid:torbox'),'lang=',((s.get('settings') or {}).get('features',{}).get('tmdb_settings',{}).get('tmdb_language')))" $OUT/state.json)"; }
other_device() { python3 -I -c "
import json,sys; p=sys.argv[1]; s=json.load(open(p))
s['creds']['debrid:torbox']={'api_key':'key-remote'}
s['addons'].append({'url':'http://10.0.2.2:8099/remote','sort_order':9,'enabled':True})
s['profiles']=[[1,'One renamed'],[2,'Remote']]
t=s['settings']['features']['tmdb_settings']; t['tmdb_language']['value']='fr'
json.dump(s,open(p,'w'))" $OUT/state.json; }
runs="valid-token:ed_rv"; [ $V = after ] && runs="$runs expired-login:ed_re"
for r in $runs; do n=${r%%:*}; st=${r##*:}
  cp $OUT/state-old.json $OUT/state.json; b off 0; launch $n $st 40 0; [ $st = ed_re ] && { sleep 1; adb shell input keyevent 23; sleep 6; }
  screen $n 1offline; content edit new; content addprofile Offline; sleep 6; state $n-1offline
  other_device; server $n-1offline
  : > $OUT/req.log; b ok 100; sleep 16; [ $V = after ] && emit "early|$n|$(grep -oE '(POST|GET) .*(push|seed|pull)_[a-z_]+' $OUT/req.log | sed -E 's/.*rpc.//' | head -40 | tr '\n' ' ')"
  adb shell input keyevent 3; sleep 4; adb shell am start -W -n $ACT > /dev/null; sleep 25; state $n-2netback; server $n-2netback
  adb shell am force-stop $PKG; adb shell am start -W -n $ACT > /dev/null; sleep 20; state $n-3relaunch; server $n-3relaunch
done
rm -f $OUT/state.json
