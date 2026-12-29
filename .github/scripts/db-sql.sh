#!/bin/bash
# 공개하지 않는 DB 설계 SQL(02~04)을 시험용 Flyway 파일로 넣는다. DB 버전이 바뀌면 아래 이름과 CI 시크릿을 함께 바꾼다.
# 로컬: bash .github/scripts/db-sql.sh <DB 설계 폴더>
# CI:   v=$(bash .github/scripts/db-sql.sh <DB 설계 폴더> --pack) && printf '%s' "$v" | gh secret set TEST_DB_SQL
set -euo pipefail
if [ "$#" -lt 1 ] || [ "$#" -gt 2 ] || { [ "$#" = 2 ] && [ "$2" != --pack ]; }; then
  echo "사용법: db-sql.sh <폴더> [--pack] 또는 db-sql.sh --check" >&2
  exit 1
fi
src=$1 out="$(cd "$(dirname "$0")/../.." && pwd)/src/test/resources/db/migration"
files=(V202612290001__temp_mirror_v60.sql V202612290002__temp_business_v60.sql V202612290003__temp_login_v60.sql)
check_version() {
  head -n 1 "$1" | grep -qE '^-- Venfit DB v6\.0([[:space:]]|$)' || { echo "DB v6.0 파일을 확인하세요." >&2; exit 1; }
}
if [ "$src" = --check ]; then
  [ "$#" = 1 ] || exit 1
  sql=("$out"/*.sql)
  [ "${#sql[@]}" = 3 ] || { echo "시험용 SQL은 3개여야 합니다." >&2; exit 1; }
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
if [ "${2:-}" = --pack ]; then out=$(mktemp -d); trap 'rm -rf "${out:?}"' EXIT; fi
mkdir -p "$out"
if [ "${2:-}" != --pack ] && compgen -G "$out/*.sql" >/dev/null; then
  bash "$0" --check || { echo "기존 파일을 보존했습니다. 새 작업 폴더에서 실행하세요." >&2; exit 1; }
fi
for i in "${!files[@]}"; do
  # Flyway가 파일마다 트랜잭션을 연다. 로컬과 CI의 줄바꿈을 통일한다.
  sed -E 's/\r$//; /^(BEGIN|COMMIT);[[:space:]]*$/d' "${inputs[i]}" > "$out/${files[i]}"
done
[ "${2:-}" != --pack ] || COPYFILE_DISABLE=1 tar --no-xattrs -cJ -C "$out" . | base64
