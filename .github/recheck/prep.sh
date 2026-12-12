#!/bin/bash
# usage: prep.sh <head|dev|merge|full> <dir>  -- fetch the target tree into <dir> and prepare the build like pr-full-debug-build.yml.
#   head  = PR head (depth 1)   dev = upstream dev SHA (depth 1)
#   merge = PR head merged into dev (blobless full history)   full = PR head with blobless full history (for per-commit compiles)
set -euo pipefail
T=$1; D=$2
mkdir -p "$D"; cd "$D"
git init -q; git config advice.detachedHead false
git remote add fork "https://github.com/$FORK.git"; git remote add up "$UPSTREAM"
case "$T" in
  head) git fetch -q --no-tags --depth=1 fork "$HEAD_SHA"; git checkout -q --detach "$HEAD_SHA" ;;
  dev)  git fetch -q --no-tags --depth=1 up "$DEV_SHA";   git checkout -q --detach "$DEV_SHA" ;;
  full) git fetch -q --no-tags --filter=blob:none fork "$HEAD_SHA"; git checkout -q --detach "$HEAD_SHA" ;;
  merge)
    git fetch -q --no-tags --filter=blob:none fork "$HEAD_SHA"
    git fetch -q --no-tags --filter=blob:none up "$DEV_SHA"
    git checkout -q --detach "$HEAD_SHA"
    git -c user.name=ci -c user.email=ci@example.invalid merge -q --no-ff --no-edit "$DEV_SHA"
    ;;
  *) echo "bad target $T"; exit 2 ;;
esac
{
  echo "target=$T"; echo "head=$(git rev-parse HEAD)"; echo "tree=$(git rev-parse 'HEAD^{tree}')"
  echo "parents=$(git log -1 --format=%P)"
} | tee "$GITHUB_WORKSPACE/meta-$T.txt"
touch local.properties local.dev.properties
keytool -genkeypair -keystore "$RUNNER_TEMP/ci-debug.jks" -storepass android -alias androiddebugkey -keypass android \
  -dname "CN=Android Debug,O=Android,C=US" -keyalg RSA -keysize 2048 -validity 10000 >/dev/null 2>&1
echo "NUVIO_RELEASE_STORE_FILE=$RUNNER_TEMP/ci-debug.jks" >> "$GITHUB_ENV"
if [ -f native/usenet/scripts/fetch_prebuilts.py ]; then
  python3 native/usenet/scripts/fetch_prebuilts.py
  python3 native/usenet/scripts/check_prebuilts.py
fi
