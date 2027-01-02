# venfit-backend

사내 벤핏의 업무 서비스(Java 21, Spring Boot 4.2). 개발 규칙은 [`AGENTS.md`](AGENTS.md)에 있다.

## 로컬에서 실행하기

필요한 것은 JDK 21과 Docker뿐이다. Keycloak, Valkey, AWS, Elasticsearch, Neo4j, 메일 서버는 없어도 된다.

아래는 macOS·Linux 기준이다. Windows PowerShell에서는 `./gradlew`를 `.\gradlew.bat`으로, `cp`를 `Copy-Item`으로, `curl`을 `curl.exe`로 바꾼다.

1. **JDK 21**을 설치하고 `java -version`으로 확인한다. 서식 검사 도구가 JDK 21에서만 돌므로 `JAVA_HOME`도 21이어야 한다.
2. **환경 변수**: 예시를 복사한다. `.env`는 커밋하지 않는다.

   ```sh
   cp .env.example .env
   ```

3. **DB 시작**: PostgreSQL 16.16이 뜨고, 개발용 `venfit`과 시험용 `venfit_test` DB가 생긴다.

   ```sh
   docker compose up -d --wait
   docker compose exec postgres psql -U venfit -c "SHOW server_version;"
   ```

4. **시험용 DB v6.0 신규 설치 준비**: 새 로컬 PostgreSQL의 빈 `venfit_test`를 사용한다. 기존 DB에 신규 설치 SQL을 덧씌우거나 이력 파일을 수정하지 않는다. 설치 대상과 포트를 먼저 확인한다.

   ```sh
   bash .github/scripts/db-sql.sh ../venfit-docs/db
   bash .github/scripts/db-sql.sh --check
   ```

   02·03·04로 기존 판본 `202612290001`부터 `202612290003`까지 만들고 비공개 증분 `202612300001`, `202701020001`을 이어서 넣는다. 기존 파일과 내용이 다르면 덮어쓰지 않고 중단한다. 생성한 SQL은 커밋하지 않는다.

   CI는 같은 도구의 `--pack`으로 만든 `TEST_DB_SQL`을 사용한다. 공식 문서 반영 후 시크릿을 새 패키지로 교체한다. `--check`는 전환 중 증분이 빠진 기존 패키지도 통과시킨다. 기존 패키지로 통과한 CI는 증분 적용을 검증하지 않는다.

5. **빌드와 시험**: 시험은 `venfit_test`에 붙으므로 DB가 떠 있어야 한다. `SPRING_DATASOURCE_URL` 환경 변수를 만들어 두었다면 먼저 지운다. 남아 있으면 시험이 그 DB의 데이터를 바꾼다.

   ```sh
   ./gradlew clean build
   ```

   통합 시험은 실행마다 공동 데이터를 초기화한다. 별도 시연이 필요하면 시험 종료 후 새 시험 DB에만 `src/test/resources/seed/common-test.sql`을 적용한다. 앱 기동만으로 시드를 생성하지 않는다.

6. **앱 실행**: 로그인 화면 없이 임시 사용자로 띄운다. DB는 시험과 같은 `venfit_test`이고 8080에 뜬다.

   ```sh
   ./gradlew bootTestRun
   ```

   업무 표가 `src/main`에 들어오면 `./gradlew bootRun`으로 띄운다. `local` 프로필로 개발용 `venfit`에 붙는다.

   API는 `http://localhost:8080/swagger-ui/index.html`에서 보고 바로 부를 수 있다. 오른쪽 위에서 업무 API(`user-api`)와 도구 API(`tool-api`)를 고른다. `bootRun`에서는 먼저 로그인해야 업무 API가 불리고, 도구 API는 8081로만 받으므로 보기만 한다. 배포 이미지에는 들어가지 않는다. API 기준은 API 명세서다.

7. **상태 확인**

   ```sh
   curl -i http://localhost:8080/healthz
   curl -i http://localhost:8080/readyz
   ```

   | 주소 | 뜻 | DB가 끊기면 |
   |---|---|---|
   | `/healthz` | 앱이 살아 있는지 | 200 |
   | `/readyz` | 요청을 받을 수 있는지(DB 포함) | 5초쯤 뒤 503, DB가 돌아오면 다시 200 |

8. **DB 종료**: `docker compose down`. 데이터는 볼륨에 남는다. 데이터까지 지우고 처음부터 시작하려면 `docker compose down -v`.

## 설정

| 어디서 | 설정 파일 | DB 접속 정보 |
|---|---|---|
| 노트북(`bootRun`, 업무 표가 들어온 뒤) | `application.properties` + `application-local.properties` | 레포 루트의 `.env`(`DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD`). Compose와 앱이 같은 파일을 읽으므로 따로 내보낼 필요가 없다. 같은 이름의 환경 변수가 있으면 그 값이 우선이다 |
| 시험, `bootTestRun` | `application.properties` + `src/test/resources/config/application.properties` | `.env`와 같고 DB만 `venfit_test`. `.env`가 없으면 `.env.example` 값. GitHub 검사(`check`)에서는 Gradle이 시험 전에 DB를 띄운다 |
| 배포 | `application.properties` | 환경 변수 `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` |

`.env`의 DB 이름·계정·비밀번호는 볼륨을 처음 만들 때만 쓰인다. 나중에 바꾸면 `docker compose down -v` 뒤 다시 시작한다(로컬 데이터가 지워진다).

## 구매요청 등록 이벤트와 추천 시작

- `PR_EVENTS_QUEUE_URL`에 `pr-events` 큐 URL을 설정하면 구매요청 등록 이벤트를 발행하고 받아 추천 작업을 등록한다. SQS는 AWS SDK 기본 자격 증명 체인과 리전 설정을 사용한다.
- `AGENT_RUNS_ENABLED=true`면 등록된 작업(추천, 메일 초안, 견적 비교, 협상, 법률 검토, 최종 검토)을 에이전트(R-02)에 넘긴다. 큐 URL이 없어도 켤 수 있다. `AGENT_RUN_TASKS`에 작업 이름을 쉼표로 적어 넘길 작업만 고를 수 있고(예: `QUOTE_COMPARE`), 비워 두면 `RECOMMEND_MORE`를 뺀 모두를 넘긴다. 목록에 없는 작업은 `PENDING`으로 남고, 모르는 이름이 있으면 앱이 뜨지 않는다. 에이전트 주소는 `AGENT_API_URL`(`/agent/v1` 없이 주소만), 마운트된 서비스 계정 토큰 경로는 `AGENT_API_TOKEN_FILE`로 넣는다. 에이전트가 R-02를 받기 전에 켜면 작업이 실패로 끝난다. 끝났다는 알림은 도구 API T-34로 받는다.
- `PHOENIX_TRACE_URL`은 Phoenix에서 실행 하나를 여는 주소의 앞부분이다. 업무 실행 상세(U-111)가 뒤에 `trace_id`를 붙여 `traceUrl`로 준다. 비우면 `traceUrl`만 빠진다.
- 품목행별 추천 실행을 DB에 저장한 뒤 큐 메시지를 확인 처리한다. R-02 응답을 잃으면 같은 `taskRunId`로 시작을 다시 요청한다. 400·403·404·409·422는 바로, 그 밖의 실패는 5분 간격으로 5회 시도한 뒤 실행과 추천을 `FAILED`로 끝낸다.
- 큐의 DLQ, 최대 수신 횟수 5회, DLQ 운영 알림은 인프라에서 설정한다. 이 처리기가 담당하지 않는 이벤트는 큐에 남긴다.

## 메일 원문과 첨부

- `DOCUMENTS_BUCKET`에 버킷 이름을 설정하면 S3에 저장하고, 첨부는 5분짜리 서명 URL로 302 응답한다. AWS SDK 기본 자격 증명 체인과 리전 설정을 사용한다.
- 비워 두면 폴더(`venfit.files.dir`, 기본 `/tmp/venfit`)에 저장하고 백엔드가 직접 내려준다. 노트북에서만 쓴다.

## 웹 검색과 페이지 읽기

- T-12는 웹 탐색 서비스([`crawler/`](crawler/README.md))를 불러 페이지를 읽고, 원문과 뽑은 글을 위 "메일 원문과 첨부"와 같은 곳에 저장한다.
- `CRAWLER_URL`에 웹 탐색 서비스 주소를 넣는다. 기본값은 `http://127.0.0.1:8092`이고, 서비스가 없으면 T-11과 T-12만 503으로 답한다.
- T-11은 같은 서비스로 웹을 검색한다. 작업 실행 하나에 `WEB_SEARCH_LIMIT`번(기본 20)까지이고, 실패한 검색도 센다. 횟수는 `task_run.result`의 `webSearchCount`에 둔다.
- T-11의 로그에는 작업 번호, 결과, 건수, 찾은 사이트의 호스트만 남긴다.

## 후보 업체 조회

- T-07은 Elasticsearch에서 상품을 찾고, 업체와 영업 상태는 미러 DB에서 읽는다. 색인이 없거나 답이 온전하지 않으면 T-07만 503으로 답한다.
- 색인의 이름과 칸은 임시이고 `ItemSearch` 한곳에 있다. 색인을 채우는 코드는 아직 없다.
- 요청의 임베딩 모델과 차원이 `TERM_EMBEDDING_MODEL_ID`, `TERM_EMBEDDING_DIMENSION`과 다르면 422 `EMBEDDING_MODEL_MISMATCH`다. 모델을 비워 두면 503으로 답한다.

| 환경 변수 | 값 |
|---|---|
| `ELASTICSEARCH_URL` | 기본값 `http://127.0.0.1:9200` |
| `ELASTICSEARCH_USERNAME`, `ELASTICSEARCH_PASSWORD` | 색인을 읽기만 하는 계정. 비우면 계정 없이 부른다 |
| `VENDOR_SEARCH_SIZE` | 검색어 하나로 품목명과 정의에서 각각 가져올 상품 수. 기본값 100 |

실제 Elasticsearch와 맞는지는 노트북에서만 확인한다(검사 시간이 길어 CI에서는 건너뛴다).

```sh
docker run --rm -d --name venfit-es-test -p 127.0.0.1:19200:9200 -e discovery.type=single-node -e xpack.security.enabled=false -e ES_JAVA_OPTS="-Xms512m -Xmx512m" docker.elastic.co/elasticsearch/elasticsearch:9.6.0
TEST_ELASTICSEARCH_URL=http://127.0.0.1:19200 ./gradlew test --tests '*ItemSearchTests'
docker stop venfit-es-test
```

## 스펙 그래프 조회

- T-25는 업체 추천이 보낸 읽기 Cypher를 Neo4j에서 실행한다. 쓰기 절, `CALL`, `LOAD CSV`, 여러 문장은 422 `GRAPH_QUERY_REJECTED`다.
- 결과는 100행까지만 준다. Neo4j가 멈췄거나 10초를 넘기면 오류 대신 `verification: PENDING`으로 답한다. Neo4j가 없어도 앱은 뜬다.
- 앱 로그에는 작업 번호, 판정, 행 수, 거절 이유만 남긴다. 쿼리와 파라미터에는 요청 규격이 들어 있어 남기지 않는다.

| 환경 변수 | 값 |
|---|---|
| `NEO4J_URI` | 기본값 `bolt://127.0.0.1:7687`. `neo4j://`는 쓰지 않는다 |
| `NEO4J_USER`, `NEO4J_PASSWORD` | 비우면 계정 없이 붙는다 |

실제 Neo4j와 맞는지는 노트북에서만 확인한다(검사 시간이 길어 CI에서는 건너뛴다). 시험이 자료를 넣으므로 빈 Neo4j를 쓴다.

```sh
docker run --rm -d --name venfit-neo4j-test -p 127.0.0.1:17687:7687 -e NEO4J_AUTH=none neo4j:5.26.35-community
TEST_NEO4J_URI=bolt://127.0.0.1:17687 ./gradlew test --tests '*GraphQueryTests'
docker stop venfit-neo4j-test
```

## 법령 검색

- `TERM_EMBEDDING_MODEL_ID`에 Bedrock 임베딩 모델을 설정하면 T-19가 `legal_chunk`를 검색한다. 비워 두면 T-19와 T-07이 503으로 답한다. AWS SDK 기본 자격 증명 체인과 리전 설정을 사용한다.
- `TERM_EMBEDDING_DIMENSION`(기본 1024)은 저장된 벡터와 같아야 하며, 다르면 T-19만 503으로 답한다. 두 값은 `graph-sync`와 같게 둔다.

## 로그인

회사 로그인 서버(시연: Keycloak, `sso` 레포)로 로그인한다. 브라우저에는 세션 쿠키만 주고, 로그인 토큰은 암호화해 `venfit_auth.login_session`에 둔다.

| 주소 | 하는 일 |
|---|---|
| `GET /api/v1/auth/login?returnTo=/화면` | 로그인 화면으로 보낸다. 끝나면 `returnTo`로 돌아온다 |
| `GET /api/v1/auth/callback` | 로그인 서버가 돌려보내는 곳 |
| `POST /api/v1/auth/logout` | 벤핏과 로그인 서버에서 함께 로그아웃한다 |
| `GET /api/v1/me` | 사번, 이름, 역할 |

- 화면은 POST·PUT·PATCH·DELETE마다 쿠키 `XSRF-TOKEN`의 값을 헤더 `X-XSRF-TOKEN`에 넣는다. 없거나 다르면 403이다.
- 30분 동안 쓰지 않거나 로그인한 지 10시간이 지나면 401이다.
- 업무 코드는 로그인한 사용자를 `Access.currentUser()`로 받는다. 
- ERP를 부를 때는 `Access`에서 토큰을 받는다. 부를 때마다 새로 받고 저장하지 않는다.
  - `erpToken(false)`, `erpToken(true)`: 로그인한 직원의 토큰을 연동한 ERP 전용으로 바꾼 것. `true`면 쓰기 권한(`erp.write`)까지 확인하고, 없으면 403 `ERP_FORBIDDEN`이다.
  - `erpReadToken()`: 사람이 없는 조회 작업용 계정의 토큰. 로그인이 만료됐다고 이것으로 바꿔 쓰지 않는다.
  - ERP가 401을 주면 `ErpClient`가 토큰을 새로 받아 한 번만 다시 부른다. 업무 코드에서 따로 처리하지 않는다.

| 환경 변수 | 값 |
|---|---|
| `TENANT_ID` | 고객사 번호(UUID) |
| `OIDC_ISSUER`, `OIDC_CLIENT_ID`, `OIDC_CLIENT_SECRET` | 로그인 서버의 발급자 주소와 클라이언트 |
| `ERP_TYPE` | 연동한 ERP(`VDF`, `DODAM`). 어댑터와 같은 값. 기본값 `VDF` |
| `ERP_SITE_CODE` | 이 설치본이 맡는 사업장 하나. 어댑터와 같은 값이며 VDF는 `Plant`. 없으면 서버가 뜨지 않는다 |
| `SVC_ERP_VDF_READ_CLIENT_SECRET`, `SVC_ERP_DODAM_READ_CLIENT_SECRET` | 조회 전용 계정의 비밀 값. 연동한 ERP의 것이 없으면 서버가 뜨지 않는다 |
| `PUBLIC_BASE_URL` | 브라우저가 보는 벤핏 주소. 예: `https://localhost:8000`. 로그인 서버에 등록된 주소여야 한다 |
| `SESSION_ENCRYPTION_KEY` | `openssl rand -base64 32`로 만든 값. 모든 파드가 같아야 하고, 바꾸면 모두 다시 로그인한다 |
| `ALLOWED_CLIENT_CIDRS` | 업무 API를 쓸 수 있는 사내망 대역. 밖이면 403 |
| `TRUSTED_PROXY_CIDRS` | 앞단 ALB의 대역(VPC). 여기서 온 요청만 `X-Forwarded-For`를 믿는다. 비면 아무것도 믿지 않는다 |

## 채팅

화면의 메시지(U-002)를 에이전트의 R-01로 넘기고, 받은 SSE 이벤트를 그대로 화면에 보낸다. 질문과 답변은 `chat_message`, 실행은 `task_run`(`CHAT_TURN`)에 남긴다.

| 환경 변수 | 값 |
|---|---|
| `AGENT_API_URL` | 에이전트 주소(`/agent/v1` 없이). 없으면 앱은 뜨고 채팅만 503이다. `AGENT_RUNS_ENABLED=true`면 없을 때 앱이 뜨지 않는다 |
| `AGENT_API_TOKEN_FILE` | 마운트된 서비스 계정 토큰 경로. 부를 때마다 다시 읽는다 |
| `AGENT_RUN_TASKS` | `AGENT_RUNS_ENABLED=true`일 때 넘길 작업 이름(쉼표 구분, 예: `QUOTE_COMPARE`). 비우면 `RECOMMEND_MORE`를 뺀 모든 작업을 넘기고, 모르는 이름이 있으면 앱이 뜨지 않는다 |
| `AGENT_RECOMMENDATION_TIMEOUT_MINUTES` | 추천·재추천·근거 보강이 시작된 뒤 종료 알림을 기다리는 시간(분). 기본값은 30이며 양의 정수만 받는다. 에이전트 작업 전달을 꺼도 마감은 계속한다 |

- `bootTestRun`에서는 `AGENT_API_URL`이 없으면 시험 코드의 `MockAgent`가 답한다. 운영 이미지에는 들어가지 않는다.
- 같은 `clientMessageId`를 다시 받으면 저장한 답변을 보낸다. 실패한 실행만 같은 `taskRunId`로 다시 시작한다.
- 마지막 메시지(없으면 대화를 만든 때)에서 90일이 지난 대화는 410 `RETENTION_EXPIRED`다. 이미 받은 답변도 다시 주지 않는다. 구매 담당자의 품목별 대화는 만료하지 않는다.
- 화면이 연결을 끊어도 답변은 끝까지 받아 저장한다. 답변 도중 에이전트가 실패하면 `turn.completed` 없이 끝난다.

## 견적 추출

등록된 `QUOTE_EXTRACT` 작업을 꺼내 PDF를 Markdown으로 변환(R-05)하고 견적 항목을 추출(R-04)한다. 기본값은 꺼짐이다.

| 환경 변수 | 값 |
|---|---|
| `QUOTE_EXTRACT_ENABLED` | `true`면 견적 추출 작업을 실행하고 변환기·추출기를 등록한다. 기본값 `false` |
| `PDF_CONVERTER_URL` | PDF 변환 서비스 기본 주소(`/convert` 없이). `QUOTE_EXTRACT_ENABLED=true`일 때 필요하다 |
| `PDF_CONVERTER_TOKEN_FILE` | PDF 변환 전용 서비스 계정 토큰 경로(`AGENT_API_TOKEN_FILE`과 별도). 호출할 때마다 다시 읽는다 |

## 도구 API

에이전트는 도구 API(`/tools/v1`)를 8081로만 부른다. 8080은 `/tools`를, 8081은 나머지 주소를 모두 막는다.

- 부른 쪽: `Authorization: Bearer`의 토큰을 쿠버네티스 TokenReview로 확인한다. 대상은 `venfit-backend-tools`, 주체는 `venfit-agent`의 서비스 계정 `agent`여야 한다. 확인할 수 없으면 503 `POLICY_UNAVAILABLE`로 막는다.
- 실행: `X-Run-Id`의 실행이 진행 중이고, `X-Pr-Line-Id`가 그 실행의 품목행이고, 실행을 시작한 직원이 지금 로그인한 구매 담당자이며 그 품목행의 담당자여야 한다. 에이전트의 호출은 직원의 로그인을 연장하지 않는다.
- 자동 작업: 실행의 `actor`가 `SYSTEM`이면 직원 권한 대신 그 작업(`task`)에 허용된 도구인지 본다. 백엔드가 이벤트나 예약으로 시작한 실행만 해당한다. 직원이 시작한 실행은 로그인이 끝나도 `SYSTEM`으로 바꾸지 않는다.
- 도구: 새 도구에는 `@ToolCallers`로 부를 수 있는 에이전트(`X-Agent-Id`)를 적는다. 적지 않으면 아무도 부를 수 없다. 자동 작업도 써야 하면 `systemTasks`에 작업 이름을 적는다. 품목행이 없는 구매 담당자 채팅에서도 써야 하면 `lineOptional`을 켠다. 시작한 직원의 사번은 `@RequestAttribute(ToolRun.NAME) ToolRun`으로 받는다.
- 노트북(`bootRun`)에는 쿠버네티스가 없어 `.env`의 `TOOLS_LOCAL_TOKEN`과 같은 토큰만 받는다. 비어 있으면 모두 거절한다. 다른 프로필에서는 이 값을 읽지 않는다. 포트는 `TOOLS_PORT`로 바꾼다.
- `bootTestRun`과 시험은 확인 없이 8080에서도 도구를 부를 수 있다. 실제 확인은 `ToolAccessTests`가 본다.

## DB 스키마

스키마는 Flyway만 바꾼다. 이미 적용된 파일은 고치지 않는다. 고객사 업무 DB의 비공개 증분은 기존 설치 이력보다 높은 번호로 추가한다. 시험용 리소스는 앱 이미지에 포함되지 않으므로 실제 적용 시에는 기존 Flyway 경로에 비공개 증분도 별도로 공급해야 한다. Hibernate는 엔티티와 테이블이 맞는지 확인만 한다(`ddl-auto=validate`).

외부 설치 파일을 쓸 때는 고객사 전용 디렉터리에 기존 3개 판본과 후속 증분만 둔다. `SPRING_FLYWAY_LOCATIONS`에 `classpath:db/migration`과 이 디렉터리의 `filesystem:` 경로를 함께 지정한다. 중앙 DB 파일이 섞인 원본 폴더를 직접 지정하지 않는다.

## 이미지

노트북에서도 Docker만 있으면 만들 수 있다. 시험은 이 안에서 돌지 않는다.

업무 표가 `src/main`에 들어오기 전에는 이미지는 만들어져도 앱이 뜨지 않고 바로 꺼진다. 그 전에는 배포하지 않는다.

```sh
docker build -t venfit-backend .
docker build -t venfit-erp erp-adapter
docker build -t venfit-crawler crawler
docker build -t venfit-sync sync
```

- 실행 이미지에는 셸이 없고 사용자 10001로 돈다. DB 접속 정보는 위 "배포" 줄의 환경 변수로 준다.
- 클러스터에 올리는 이미지는 Jenkins만 만든다(`Jenkinsfile`). Jenkins 전역 환경 변수 `ECR_REGISTRY`, `SBOM_BUCKET`이 있어야 하고, `main`에서만 ECR에 올린다. 작업을 만든 뒤와 전역 환경 변수를 고친 뒤에는 **Build Now**를 한 번 눌러야 그다음부터 새 커밋을 스스로 찾는다.
- Jenkins 작업은 이미지마다 하나씩, 이름을 `backend`, `erp-adapter`, `mirror`(동기화), `crawler`(웹 탐색)로 만들고 넷 다 맨 위 `Jenkinsfile`을 쓴다. 작업 이름이 만들 이미지를 정한다. 새 커밋을 찾아 스스로 돌 때는 그 이미지에 들어가는 파일이 마지막 성공 뒤에 바뀌었을 때만 만든다. 앞 빌드가 성공이 아니었거나 **Build Now**를 누르면 늘 만든다.
- Jenkins 작업은 브랜치를 `*/main` 하나로 두고, 멀티브랜치로 만들지 않는다. ECR 푸시를 막는 조건이 각 브랜치의 `Jenkinsfile`에 있어, 다른 브랜치도 빌드하면 리뷰받지 않은 코드가 푸시 권한을 쓸 수 있다.
- 이미지를 올린 뒤 Jenkins가 `venfit-deploy`에 다이제스트를 바꾸는 PR을 올리고, 사람이 병합한다. Jenkins 자격 증명 `github-deploy`가 있어야 한다. PR 올리기가 실패하면 빌드가 '불안정'으로 끝나며, 빌드 결과의 `digest.txt` 값으로 사람이 PR을 연다. 처음 배포할 때 더 필요한 것은 `venfit-deploy`의 `apps/backend/README.md`에 있다.
