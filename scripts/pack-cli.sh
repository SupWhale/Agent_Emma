#!/usr/bin/env bash
# 체크아웃된 커밋의 cli/를 npm으로 설치할 수 있는 묶음으로 만들어 web(nginx)이 /cli/로 내보내게 한다.
# pa는 version.json의 build가 자기 build.json과 다르면 pa.tgz를 받아 설치한다 (docs/design/cli-auto-update-design.md)
set -euo pipefail

cd "$(dirname "$0")/.."

OUT="dist/cli"
FILES=(bin src package.json)

# CLI 실행 파일을 마지막으로 바꾼 커밋. 서버만 바뀐 배포에서는 그대로라 PC가 다시 받지 않는다
BUILD="$(git log -1 --format=%H -- "${FILES[@]/#/cli/}")"
[ -n "$BUILD" ] || { echo "[pack-cli] cli/ 커밋을 찾지 못했습니다"; exit 1; }

mkdir -p "$OUT"
TMP="$(mktemp -d dist/.pack-cli.XXXXXX)"
trap 'rm -rf "$TMP"' EXIT

mkdir "$TMP/package"
git archive HEAD:cli "${FILES[@]}" | tar -x -C "$TMP/package"
printf '{ "build": "%s" }\n' "$BUILD" > "$TMP/package/build.json"
tar -czf "$TMP/pa.tgz" -C "$TMP" package
printf '{ "build": "%s" }\n' "$BUILD" > "$TMP/version.json"

# 같은 파일 시스템 안에서 바꿔 끼운다: 받는 중인 PC가 반쯤 쓴 파일을 받지 않고, 새 version.json을 본 PC는 새 묶음을 받는다
mv -f "$TMP/pa.tgz" "$OUT/pa.tgz"
mv -f "$TMP/version.json" "$OUT/version.json"
echo "[pack-cli] ${OUT}/pa.tgz build ${BUILD:0:7}"
