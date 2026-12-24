#!/bin/bash
# pr-rules.yml의 self-review 검사를 임시 저장소에서 시험한다. 실행: bash .github/tests/self-review.sh
set -eu
yml="$(cd "$(dirname "$0")/.." && pwd)/workflows/pr-rules.yml"
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
sed -n '/셀프 리뷰 기록 확인/,$p' "$yml" | sed '1,/run: |/d; s/^          //' > "$tmp/check.sh"
export GIT_CONFIG_GLOBAL=/dev/null GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@example.com GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@example.com
git init -q --bare "$tmp/origin"; git init -q -b main "$tmp/repo"; cd "$tmp/repo"; git remote add origin "$tmp/origin"
save() { git add -A; git commit -qm "$1"; }
expect() { # 기대 종료 코드, 설명, 본문
  code=0; BASE=main BODY="$3" bash -e "$tmp/check.sh" >/dev/null 2>&1 || code=$?
  [ "$code" = "$1" ] || { echo "실패: $2 (종료 코드 $code)"; exit 1; }
}
seq 20 > a; save base; git push -q origin main; git fetch -q origin
git checkout -qb work; sed '3s/.*/work/' a > b; mv b a; save work; reviewed=$(git rev-parse HEAD)
record="- 리뷰한 커밋: $reviewed"

expect 1 "기록 없음" "## 셀프 리뷰"
expect 0 "마지막 커밋을 리뷰함" "$record"
echo x > new; save more; expect 1 "리뷰 뒤 새 커밋" "$record"; git reset -q --hard "$reviewed"

git checkout -q main; sed '18s/.*/main/' a > b; mv b a; save main; git push -q origin main; git checkout -q work
git merge -q --no-edit main; expect 0 "기준 브랜치만 합침" "$record"; git reset -q --hard "$reviewed"

git checkout -q main; sed '3s/.*/main/' a > b; mv b a; save conflict; git push -q origin main; git checkout -q work
git merge -q main >/dev/null 2>&1 || true; seq 20 > a; save resolved; expect 1 "충돌을 풀며 합침" "$record"
echo "5가지 모두 통과"
