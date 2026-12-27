#!/bin/bash
# 공개하지 않는 DB 설계 SQL(02~04)을 시험용 Flyway 파일로 넣는다. DB 버전이 바뀌면 아래 이름과 CI 시크릿을 함께 바꾼다.
# 로컬: bash .github/scripts/db-sql.sh <DB 설계 폴더>
# CI:   v=$(bash .github/scripts/db-sql.sh <DB 설계 폴더> --pack) && printf '%s' "$v" | gh secret set TEST_DB_SQL
set -euo pipefail
src=$1 out="$(cd "$(dirname "$0")/../.." && pwd)/src/test/resources/db/migration"
for n in 02 03 04; do # 하나라도 없거나 둘 이상이면 기존 파일을 지우기 전에 멈춘다
  [ "$(find "$src" -maxdepth 1 -name "${n}_*.sql" -size +0 | wc -l)" -eq 1 ] || { echo "${src}: ${n}_*.sql이 하나만 있어야 합니다." >&2; exit 1; }
done
if [ "${2:-}" = --pack ]; then out=$(mktemp -d); trap 'rm -rf "${out:?}"' EXIT; fi
mkdir -p "$out"; rm -f "${out:?}"/*__temp_*.sql
put() { grep -vE '^(BEGIN|COMMIT);[[:space:]]*$' "$src"/"$1"_*.sql > "$out/$2"; } # Flyway가 파일마다 트랜잭션을 연다
put 02 V202612250001__temp_mirror_v56.sql
put 03 V202612250002__temp_business_v56.sql
put 04 V202612250003__temp_login_v56.sql
[ "${2:-}" != --pack ] || COPYFILE_DISABLE=1 tar --no-xattrs -cJ -C "$out" . | base64
