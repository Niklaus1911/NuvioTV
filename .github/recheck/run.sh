#!/bin/bash
# usage: run.sh <src> <out json> <scope file|full> [extra gradle args]  -- one unit-test run (fresh results), summarised by collect.py
SRC=$1; OUT=$2; SCOPE=$3; shift 3
H=$(cd "$(dirname "$0")" && pwd)
TR=$SRC/app/build/test-results/testFullDebugUnitTest
ARGS=()
if [ "$SCOPE" != full ]; then while read -r c; do [ -n "$c" ] && ARGS+=(--tests "$c"); done < "$SCOPE"; fi
cd "$SRC"; rm -rf "$TR"; t0=$(date +%s)
timeout "${RUN_TIMEOUT:-900}" ./gradlew --console=plain "$@" :app:testFullDebugUnitTest --rerun --continue "${ARGS[@]}" > "$OUT.log" 2>&1; rc=$?
python3 "$H/collect.py" "$TR" "$OUT" "$rc" "$(( $(date +%s)-t0 ))" "$OUT.log"
if [ -n "${KEEP_XML:-}" ]; then tar czf "$OUT.xml.tgz" -C "$TR" . 2>/dev/null || true; fi
