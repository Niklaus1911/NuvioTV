#!/bin/bash
# usage: commits.sh <src> <outdir> <chunk> <nchunks>  -- compile main + unit-test sources at each commit of the chunk.
SRC=$1; O=$2; K=$3; N=$4; mkdir -p "$O"; i=0
while read -r sha; do
  [ -z "$sha" ] && continue
  if [ $((i % N)) -eq "$K" ]; then
    git -C "$SRC" checkout -q --detach "$sha"
    ( cd "$SRC" && ./gradlew --console=plain :app:compileFullDebugKotlin :app:compileFullDebugUnitTestKotlin > "$O/$sha.log" 2>&1 ); rc=$?
    echo "$sha rc=$rc tree=$(git -C "$SRC" rev-parse "$sha^{tree}")" | tee -a "$O/commits.txt"
  fi
  i=$((i+1))
done < "$(dirname "$0")/commits.txt"
