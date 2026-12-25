# venfit-erp

VDF·도담 ERP의 품목, 구매요청, 거래처, 거래 실적, 견적 전송·접수 조회와 메일 연동을 제공하는 ERP 어댑터입니다.
백엔드와 별도로 배포합니다. 아래 명령은 모두 이 폴더(`erp-adapter/`)에서 실행합니다.
업무 호출에는 백엔드에서 받은 `X-ERP-Access-Token`을 전달합니다.

| 환경 변수 | 기본값 | 용도 |
| --- | --- | --- |
| `ERP_TYPE` | `VDF` | 연동 ERP (`VDF` 또는 `DODAM`) |
| `ERP_BASE_URL` | `http://127.0.0.1:8101` (VDF) / 미설정 (`DODAM`일 때 필수) | ERP gateway 주소 |
| `ERP_SITE_CODE` | 미설정 (`DODAM`일 때 필수) | 도담 기본 사업장 코드 (`[A-Za-z0-9_-]+`) |
| `ERP_TIME_ZONE` | `Asia/Seoul` | 도담의 시간대 없는 시각을 UTC로 변환할 때 쓰는 기준 시간대 |
| `MAIL_ADDRESS` | 미설정 (`DODAM`일 때 필수) | 도담 메일 발송·회신 수신 주소 |
| `MAILPIT_BASE_URL` | 미설정 (`DODAM`일 때 필수) | 도담 메일 조회용 Mailpit HTTP 주소 |
| `SPRING_MAIL_HOST` | `127.0.0.1` | 도담 메일 발송용 SMTP 호스트 (`spring.mail.host`) |
| `SPRING_MAIL_PORT` | `1025` | 도담 메일 발송용 SMTP 포트 (`spring.mail.port`) |
| `PORT` | `8090` | 어댑터 포트 |
| `VDF_URL` | 미설정 | 실제 VDF 통합 시험 실행 및 gateway 주소 |
| `VDF_TEST_HELPER_URL` | `http://127.0.0.1:8189` | VDF 통합 시험용 토큰 발급 및 승인 도우미 |
| `VDF_MAILPIT_URL` | `http://127.0.0.1:8025` | 통합 시험용 Mailpit 주소 |
| `VDF_TEST_FIXTURE_DIR` | 미설정 | VDF 메일·견적 통합 시험에 필수. 가상 공급사 회신 JSON |
| `VDF_EXAMPLE_DIR` | 미설정 | VDF 메일·견적 통합 시험의 실제 응답 예시를 저장할 폴더 |
| `DODAM_URL` | 미설정 | 실제 도담 통합 시험 실행 및 gateway 주소 |
| `DODAM_SITE_CODE` | `IC` | 실제 도담 통합 시험 사업장 |
| `DODAM_TEST_HELPER_URL` | `http://127.0.0.1:8289` | 도담 통합 시험용 토큰 발급 및 승인 도우미 |
| `DODAM_MAILPIT_URL` | `http://127.0.0.1:8025` | 도담 통합 시험용 Mailpit HTTP 주소 |
| `DODAM_SMTP_HOST`·`DODAM_SMTP_PORT` | `127.0.0.1`·`1025` | 도담 통합 시험용 SMTP 주소 |
| `DODAM_MAIL_ADDRESS` | `procurement@dodam.example` | 도담 통합 시험용 메일 주소 |

Java 21과 Gradle 래퍼를 사용합니다.

```sh
./gradlew build
java -jar build/libs/app.jar
curl -fsS http://127.0.0.1:8090/readyz
```

실제 VDF 시험은 가상 데이터 환경에 구매요청 1건을 생성하고 승인합니다.

```sh
VDF_URL=http://127.0.0.1:8101 ./gradlew test --tests '*VdfLiveTests'
docker build -t venfit-erp .   # build 뒤에 이 폴더에서 실행
docker run --rm --read-only --tmpfs /tmp --user 10001 -p 8090:8090 venfit-erp
```

메일·견적 통합 시험은 로컬 VDF와 Mailpit을 사용합니다. 구매요청을 승인한 뒤 가상 공급사 세 곳에
견적요청 메일을 보내고, VDF 시험 수신함(8113)에 가상 회신을 넣어 발송 결과, MIME 원문, 견적 접수 기록을 확인합니다.

```sh
VDF_URL=http://127.0.0.1:8101 VDF_TEST_FIXTURE_DIR=<시험데이터 폴더> ./gradlew test --tests '*VdfMailQuoteLiveTests'
```

실제 도담 통합 시험은 도담 gateway(8201)와 Mailpit(SMTP 1025, HTTP 8025)을 대상으로 품목·거래처·실적, 구매요청 등록·승인, 견적·수정 견적 전송·재조회, 메일 발송·회신·원문을 확인합니다.

```sh
DODAM_URL=http://127.0.0.1:8201 ./gradlew test --tests '*DodamLiveTests'
```
