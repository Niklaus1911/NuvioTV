#!/bin/bash
# usage: warm.sh <src> [gradle args]  -- compile main + unit-test sources, retrying on dependency download errors (e.g. HTTP 429).
SRC=$1; shift
cd "$SRC" || exit 1
for i in 1 2 3 4; do
  ./gradlew --console=plain "$@" :app:compileFullDebugUnitTestKotlin > "../warm-$i.log" 2>&1 && { echo "warm ok (attempt $i)"; exit 0; }
  if grep -q -E '429|Could not resolve|Could not GET|Connection reset|timed out' "../warm-$i.log"; then echo "attempt $i: download error, retrying"; sleep $((60 * i)); continue; fi
  tail -60 "../warm-$i.log"; exit 1
done
tail -60 ../warm-4.log; exit 1
