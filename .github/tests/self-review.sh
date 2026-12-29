#!/bin/bash
# pr-rules.yml의 self-review 검사를 임시 저장소에서 시험한다. 실행: bash .github/tests/self-review.sh
set -eu
yml="$(cd "$(dirname "$0")/.." && pwd)/workflows/pr-rules.yml"
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
sed -n '/셀프 리뷰 기록 확인/,$p' "$yml" | sed '1,/run: |/d; s/^          //' > "$tmp/check.sh"
export GIT_CONFIG_GLOBAL=/dev/null GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@example.com GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@example.com
git init -q --bare "$tmp/origin"; git init -q -b main "$tmp/repo"; cd "$tmp/repo"; git remote add origin "$tmp/origin"
save() { git add -A; git commit -qm "$1"; }
mkdir "$tmp/bin"; printf '#!/bin/sh\n[ -z "$GH_FAIL" ] && printf "%%s" "$REVIEWS"\n' > "$tmp/bin/gh"; chmod +x "$tmp/bin/gh"
review() { jq -nc --arg u "$1" --arg c "$2" --arg b "$3" '{user:{login:$u},commit_id:$c,body:$b}'; } # 작성자, 커밋, 본문
expect() { # 기대 종료 코드, 설명, GitHub가 돌려주는 리뷰 목록
  code=0; PATH="$tmp/bin:$PATH" GH_FAIL="${GH_FAIL:-}" REPO=o/r PR=1 AUTHOR=me BASE=main REVIEWS="$3" bash -e "$tmp/check.sh" >/dev/null 2>&1 || code=$?
  [ "$code" = "$1" ] || { echo "실패: $2 (종료 코드 $code)"; exit 1; }
}
seq 20 > a; save base; git push -q origin main; git fetch -q origin
git checkout -qb work; sed '3s/.*/work/' a > b; mv b a; save work; reviewed=$(git rev-parse HEAD)
pass=$(review me "$reviewed" $'## 셀프 리뷰 : 리뷰 요청 가능\r\n차단 0 | 수정 0 | 참고 1')
fail=$(review me "$reviewed" $'## 셀프 리뷰 : 수정 필요\n차단 1 | 수정 0 | 참고 0')
other=$(review you "$reviewed" '## 셀프 리뷰 : 리뷰 요청 가능')
plain=$(review me "$reviewed" '답글을 남김')
record="[$pass]"

expect 1 "셀프 리뷰 없음" "[$plain]"
expect 1 "다른 사람이 쓴 셀프 리뷰" "[$other]"
expect 1 "수정 필요" "[$fail]"
expect 1 "통과 뒤 다시 수정 필요" "[$pass,$fail]"
expect 0 "수정 필요 뒤 통과" "[$fail,$pass,$plain]"
expect 0 "두 쪽으로 나뉜 목록" "[$fail][$pass]"
GH_FAIL=1 expect 1 "리뷰 조회 실패" "$record"
echo x > new; save more; expect 1 "리뷰 뒤 새 커밋" "$record"; git reset -q --hard "$reviewed"

git checkout -q main; sed '18s/.*/main/' a > b; mv b a; save main; git push -q origin main; git checkout -q work
git merge -q --no-edit main; expect 0 "기준 브랜치만 합침" "$record"; git reset -q --hard "$reviewed"

git checkout -q main; sed '3s/.*/main/' a > b; mv b a; save conflict; git push -q origin main; git checkout -q work
git merge -q main >/dev/null 2>&1 || true; seq 20 > a; save resolved; expect 1 "충돌을 풀며 합침" "$record"
echo "10가지 모두 통과"
