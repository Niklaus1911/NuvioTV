#!/bin/bash
# usage: mloop.sh <src> <outdir> <shard> <nshards>  -- baseline, every mutant of the shard, baseline; one JSON per run.
SRC=$1; O=$2; SHARD=$3; N=$4
H=$(cd "$(dirname "$0")" && pwd); mkdir -p "$O"
G=(--init-script "$H/forks.gradle")
revert(){ git -C "$SRC" checkout -q -- . && git -C "$SRC" clean -fdq -- app/src; }
RUN_TIMEOUT=1200 bash "$H/run.sh" "$SRC" "$O/base_start.json" "$H/scope.txt" "${G[@]}"
i=0
while read -r kind id; do
  [ -z "$kind" ] && continue
  if [ $((i % N)) -eq "$SHARD" ]; then
    revert
    if [ "$kind" = corpus ]; then python3 "$H/mut.py" apply "$id" "$SRC" > "$O/$id.apply" 2>&1; ok=$?
    else git -C "$SRC" apply "$H/astra/$id.diff" > "$O/$id.apply" 2>&1; ok=$?; fi
    if [ $ok -ne 0 ]; then echo "{\"status\": \"APPLY_FAIL\", \"fails\": []}" > "$O/$id.json"; echo "$id APPLY_FAIL"
    else echo -n "$id "; bash "$H/run.sh" "$SRC" "$O/$id.json" "$H/scope.txt" "${G[@]}"; fi
    git -C "$SRC" diff --quiet -- app/src/test || echo "WARN $id touched tests" >> "$O/warnings.txt"
  fi
  i=$((i+1))
done < "$H/mutants.txt"
revert
git -C "$SRC" diff --quiet && git -C "$SRC" diff --cached --quiet || echo "WARN tree dirty at end" >> "$O/warnings.txt"
RUN_TIMEOUT=1200 bash "$H/run.sh" "$SRC" "$O/base_end.json" "$H/scope.txt" "${G[@]}"
