#!/bin/bash
# 가상 입력만 사용한다. 개발자의 시험용 SQL 경로는 건드리지 않는다.
set -euo pipefail
tmp=$(mktemp -d)
trap 'rm -rf "${tmp:?}"' EXIT
mkdir -p "$tmp/.github/scripts" "$tmp/source/migrations" "$tmp/ci"
cp "$(dirname "$0")/../scripts/db-sql.sh" "$tmp/.github/scripts/"
cd "$tmp"
script=.github/scripts/db-sql.sh
out=src/test/resources/db/migration
reject() {
  if bash "$script" "$@" >/dev/null 2>&1; then echo "잘못된 입력을 허용함" >&2; exit 1; fi
}
for n in 02 03 04; do
  printf -- '-- Venfit DB v6.0\r\nBEGIN;\r\nSELECT %s;\r\nCOMMIT;\r\n' "$n" > "source/${n}_test.sql"
done
increment=V202612300001__quote_snapshot.sql
usage=V202701020001__llm_usage_idempotency.sql
reject source
reject source --pack
printf -- '-- Venfit DB v5.7\n' > "source/migrations/$increment"
reject source
printf -- '-- Venfit DB v6.0\r\nSELECT 05;\r\n' > "source/migrations/$increment"
reject source
printf -- '-- Venfit DB v6.0\nSELECT 08;\n' > "source/migrations/$usage"
bash "$script" source
bash "$script" --check
printf -- '-- Venfit DB v6.0\nSELECT 05;\n' | diff - "$out/$increment"
bash "$script" source --pack | base64 -d | tar -xJ -C ci
diff "source/migrations/$usage" "ci/$usage"
# 시크릿을 바꾸기 전의 설치본(증분 1개, 0개)도 통과하고, 중간 증분만 빠지면 막는다
mv "$out/$increment" saved.sql
reject --check
rm "$out/$usage"
bash "$script" --check
cp saved.sql "$out/$increment"
bash "$script" --check
bash "$script" source
diff -r ci "$out"
echo 'SELECT 06;' >> "source/migrations/$increment"
reject source
diff -r ci "$out"
cp saved.sql "source/migrations/$increment"
echo 'SELECT 07;' >> "source/03_test.sql"
reject source
diff -r ci "$out"
cp "$out/V202612290002__temp_business_v60.sql" source/03_test.sql
printf -- '-- Venfit DB v6.0\nSELECT 03;\n' | diff - "$out/V202612290002__temp_business_v60.sql"
mv source/04_test.sql old.sql
reject source
cp source/02_test.sql source/02_duplicate.sql
mv old.sql source/04_test.sql
reject source
mv source/02_duplicate.sql old.sql
echo '-- Venfit DB v5.7' > source/03_test.sql
reject source
diff -r ci "$out"
cp old.sql "$out/V202612250001__temp_mirror_v56.sql"
reject --check
cp old.sql source/03_test.sql
reject source
test -f "$out/V202612250001__temp_mirror_v56.sql"
reject source --unknown
echo 'DB 설치 파일 시험 통과'
