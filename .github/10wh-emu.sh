#!/usr/bin/env bash
# Default driver. If the branch has .github/10wh-drive.sh it is run instead (args: variant round outdir).
. .github/10wh.env; mkdir -p out; RC=0; PKG=com.nuviodebug.com
adb logcat -G 16M
for r in $(seq "$ROUNDS"); do for v in $VARIANTS; do
  adb uninstall $PKG >/dev/null 2>&1; adb uninstall $PKG.test >/dev/null 2>&1
  adb install -g apk/$v.apk; adb install apk/$v-test.apk; adb logcat -c
  d=out/$v-$r; mkdir -p $d
  if [ -f .github/10wh-drive.sh ]; then bash .github/10wh-drive.sh $v $r $d || RC=1
  else
    RUNNER=$(adb shell pm list instrumentation | tr -d '\r' | grep $PKG | sed -E 's/instrumentation:([^ ]+).*/\1/' | head -1)
    adb shell am instrument -w -r -e class "$TEST_CLASS" $RUNNER | tee $d/instrument.txt | tail -30
    grep -q '^OK (' $d/instrument.txt || RC=1
  fi
  adb logcat -d > $d/logcat.txt
  grep -hoE '10WH\|.*' $d/logcat.txt | sed "s/^/$v|$r|/" | tee -a out/lines.txt
done; done
exit $RC
