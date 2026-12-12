#!/bin/bash
# usage: revert.sh <src> <outdir> <commit>  -- at <commit>: run the test classes it adds/changes (expect PASS), then reverse
# only its production changes and run them again (expect failures).
SRC=$1; O=$2; C=$3; H=$(cd "$(dirname "$0")" && pwd); mkdir -p "$O"
git -C "$SRC" checkout -q --detach "$C"
git -C "$SRC" diff --name-only "$C^" "$C" -- app/src/test | grep -E 'Test\.kt$' | sed -E 's|app/src/test/java/||; s|\.kt$||; s|/|.|g' > "$O/scope.txt"
echo "scope:"; cat "$O/scope.txt"
echo -n "with fix: "; RUN_TIMEOUT=2400 bash "$H/run.sh" "$SRC" "$O/with.json" "$O/scope.txt"
if git -C "$SRC" diff --quiet "$C^" "$C" -- app/src/main; then echo "test-only commit" | tee "$O/reverted.txt"; exit 0; fi
git -C "$SRC" diff "$C^" "$C" -- app/src/main | git -C "$SRC" apply -R && echo "production change reverted" | tee "$O/reverted.txt"
echo -n "without fix: "; RUN_TIMEOUT=2400 bash "$H/run.sh" "$SRC" "$O/without.json" "$O/scope.txt"
