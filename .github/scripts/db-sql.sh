#!/bin/bash
# 고객사 설치본(02~04)과 후속 증분을 시험용 Flyway 파일로 넣는다. 중앙 DB 파일은 제외한다.
# 로컬: bash .github/scripts/db-sql.sh <DB 설계 폴더>
# CI:   v=$(bash .github/scripts/db-sql.sh <DB 설계 폴더> --pack) && printf '%s' "$v" | gh secret set TEST_DB_SQL
set -euo pipefail
if [ "$#" -lt 1 ] || [ "$#" -gt 2 ] || { [ "$#" = 2 ] && [ "$2" != --pack ]; }; then
  echo "사용법: db-sql.sh <폴더> [--pack] 또는 db-sql.sh --check" >&2
  exit 1
fi
src=$1 out="$(cd "$(dirname "$0")/../.." && pwd)/src/test/resources/db/migration"
files=(V202612290001__temp_mirror_v60.sql V202612290002__temp_business_v60.sql V202612290003__temp_login_v60.sql)
increments=(V202612300001__quote_snapshot.sql V202701020001__llm_usage_idempotency.sql)
check_version() {
  head -n 1 "$1" | grep -qE '^-- Venfit DB v6\.0([[:space:]]|$)' || { echo "DB v6.0 파일을 확인하세요." >&2; exit 1; }
}
if [ "$src" = --check ]; then
  [ "$#" = 1 ] || exit 1
  sql=("$out"/*.sql)
  # 기존 설치본과 증분 적용본을 구분한다. 공식 문서 반영 후 CI 시크릿도 교체한다.
  for increment in "${increments[@]}"; do
    [ -f "$out/$increment" ] || { echo "$increment 적용 전 v6.0 설치본입니다." >&2; break; }
    files+=("$increment")
  done
  [ "${#sql[@]}" = "${#files[@]}" ] || { echo "시험용 SQL 판본을 확인하세요." >&2; exit 1; }
  for name in "${files[@]}"; do check_version "$out/$name"; done
  exit 0
fi
inputs=()
for n in 02 03 04; do
  matches=("$src"/"${n}"_*.sql)
  [ "${#matches[@]}" = 1 ] && [ -s "${matches[0]}" ] || { echo "${n}_*.sql이 하나만 있어야 합니다." >&2; exit 1; }
  check_version "${matches[0]}"
  inputs+=("${matches[0]}")
done
for increment in "${increments[@]}"; do
  check_version "$src/migrations/$increment"
  inputs+=("$src/migrations/$increment")
  files+=("$increment")
done
stage=$(mktemp -d)
trap 'rm -rf "${stage:?}"' EXIT
if [ "${2:-}" = --pack ]; then out=$stage; fi
mkdir -p "$out"
if [ "${2:-}" != --pack ] && compgen -G "$out/*.sql" >/dev/null; then
  bash "$0" --check || { echo "기존 파일을 보존했습니다. 새 작업 폴더에서 실행하세요." >&2; exit 1; }
fi
for i in "${!files[@]}"; do
  # Flyway가 파일마다 트랜잭션을 연다. 로컬과 CI의 줄바꿈을 통일한다.
  name=${files[i]}
  sed -E 's/\r$//; /^(BEGIN|COMMIT);[[:space:]]*$/d' "${inputs[i]}" > "$stage/$name"
  if [ "$out" != "$stage" ] && [ -e "$out/$name" ] && ! cmp -s "$out/$name" "$stage/$name"; then
    echo "기존 이력과 다른 파일입니다. 새 작업 폴더에서 확인하세요." >&2
    exit 1
  fi
done
if [ "${2:-}" = --pack ]; then
  COPYFILE_DISABLE=1 tar --no-xattrs -cJ -C "$stage" . | base64
else
  for name in "${files[@]}"; do
    [ -e "$out/$name" ] || cp "$stage/$name" "$out/$name"
  done
fi
