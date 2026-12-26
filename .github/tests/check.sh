#!/bin/bash
# check.yml의 빌드 실행 스크립트를 가짜 프로젝트로 시험한다. 실행: bash .github/tests/check.sh
set -eu
yml="$(cd "$(dirname "$0")/.." && pwd)/workflows/check.yml"
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
sed -n '/name: 모든 Gradle 프로젝트/,$p' "$yml" | sed '1,/run: |/d; s/^          //' > "$tmp/check.sh"
expect() { # 기대 종료 코드, 실행돼야 할 프로젝트 수, 폴더:gradlew 종료 코드(없으면 -)...
  want=$1 runs=$2; shift 2; rm -rf "$tmp/repo"; git init -q "$tmp/repo"; cd "$tmp/repo"
  for p in "$@"; do
    mkdir -p "${p%:*}"; [ "${p%:*}" = nosettings ] || touch "${p%:*}/settings.gradle"
    [ "${p#*:}" = - ] || { printf '#!/bin/bash\necho ran\nexit %s\n' "${p#*:}" > "${p%:*}/gradlew"; chmod +x "${p%:*}/gradlew"; }
  done
  git add -A; code=0; out=$(bash -e "$tmp/check.sh" 2>&1) || code=$?
  [ "$code" = "$want" ] && [ "$(echo "$out" | grep -c '^ran$' || true)" = "$runs" ] || { echo "실패: $* (종료 코드 $code)"; echo "$out"; exit 1; }
}
expect 0 0
expect 0 2 .:0 a:0
expect 1 3 .:0 a:1 b:0
expect 1 1 a:- b:0
expect 1 2 a:0 nosettings:1
echo "5가지 모두 통과"
