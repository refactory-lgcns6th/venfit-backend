# 중앙 데이터 동기화 (mirror)

중앙 배포 API에서 업체 데이터 묶음을 받아 고객사 DB의 `common_mirror`에 반영하는 작업이다(API 명세 E-11). 한 번 돌고 끝난다. 일정은 `venfit-deploy`의 `apps/mirror/`(CronJob)가 정한다.

## 지금 하는 일

1. `GET /manifest`(C-01)로 받은 주소에서 `manifest.json`을 받아 공개 키로 서명을 확인한다.
2. 적용한 버전과 견주어 필요한 파일만 `GET /files`(C-02)로 받고 sha256을 확인한다. 처음이거나 변경분으로 이을 수 없으면 전체본부터 받는다.
3. 새 내용을 임시 표에 만들어 지금 표와 견주고, 달라진 행만 한 트랜잭션에서 고친다. 실패하면 이전 데이터가 그대로 남는다.
4. 적용 버전은 `venfit.app_config`의 `mirror/applied/aurora`, 실행 결과는 `venfit.task_run`(`MIRROR_SYNC`)에 남긴다.

### 업체 전체본 전환

고객사 DB v6.0에서 기존 18표와 신규 19표 전체본을 받는다. 기존 형식에는 게시 품목의 근거 두 열과 인증 기간 두 열이 없어 해당 열을 NULL로 둔다. 신규 형식에서는 네 열과 `metadata_fact.parquet`가 모두 필요하다. 추가 정보가 0건이어도 파일은 필요하다.

적용 기록에 기준 전체본의 버전·SHA-256과 신규 형식 여부를 함께 저장한다. 기준 정보가 없는 예전 기록은 전체본부터 한 번 다시 확인한다. 변경분은 같은 기준 전체본과 열 구성을 따라야 한다. 19표를 적용한 뒤에는 18표로 돌아가지 않는다. 복구할 때는 철회·삭제 대상을 확인한 뒤 더 높은 판본의 19표 전체본을 사용한다.

아래 묶음은 반영하지 않는다.

- 서명, sha256, 서명 키가 다르다
- 이미 적용한 것보다 옛 버전이다. 받는 사이 다른 실행이 먼저 반영했어도 그만둔다
- 배포 목록에 업체 데이터(`vendor`)가 없다
- 필수 파일이 빠졌거나 두 형식의 열이나 파일이 섞였다
- 전체본이나 `upsert` 파일 하나에 같은 키가 두 번 들어 있다
- 표 하나를 모두 지우거나, 100행이 넘고 30%가 넘게 지운다

중복과 삭제는 받은 파일마다 검사한다. 삭제는 변경분이면 바로 앞 버전과, 전체본이면 지금 고객사 DB와 견준다. 뒤 변경분이 되돌려 놓아도 앞 변경분이 틀리면 거부한다. 삭제 검사에서 `supply_summary`는 뺀다(동의 철회로 한꺼번에 빠질 수 있다).

삭제 비율은 `MIRROR_MAX_DELETE_PERCENT`로 바꾼다. 0이어도 표가 비지 않으면 100행까지는 지우고, 100이면 모두 지우는 것까지 검사하지 않는다. 정말 비워야 하는 묶음은 100으로 한 번 돌린 뒤 되돌린다.

아직 하지 않는 일: 그래프와 스펙 스키마, 검색 색인(E-11 ④⑤), 동의 통지와 신호 전송(⑥), 완료 이벤트 `mirror.sync.completed`(E-12). 중앙이 아직 `graph`, `term_embedding`, `schemas`를 내지 않는다.

## 설정 (환경 변수)

| 이름 | 내용 |
|---|---|
| `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | 고객사 DB |
| `api_url`, `customer_id`, `customer_key` | 중앙 배포 API 주소와 고객사 키(Secret `central`) |
| `MANIFEST_KEY_ID`, `MANIFEST_ALG` | 서명 키와 방식(`bundle-verify`). 방식의 기본값은 `ECDSA_SHA_256` |
| `BUNDLE_PUBLIC_KEY_FILE` | 서명을 확인할 공개 키(PEM) 파일 |
| `MIRROR_MAX_DELETE_PERCENT` | 대량 삭제 기준(%). 기본값 30 |
| `JOB_NAME` | 정기 실행을 새로 등록할 때 쓰는 Job 이름. 같은 Job의 재시도는 같은 행에 남는다. 손으로 돌리면 비운다 |
| `MIRROR_PENDING_ONLY` | 기본값 `false`. 수동 요청을 자주 확인하는 CronJob에만 `true`로 준다. 대기 요청이 없으면 중앙에 접속하거나 실행을 등록하지 않고 종료한다 |

두 일정 모두 같은 잠금을 잡고 중단된 실행을 실패로 정리한 뒤 U-102로 등록한 고객사의 `MIRROR_SYNC` 대기 요청을 한 건 처리한다. 요청의 실행 ID, 요청자, 멱등성 키는 유지한다.
정기 Job이 수동 요청을 처리하면 `task_run.payload.jobName`에 Job 이름을 남긴다. 같은 정기 Job의 재시도는 새 요청보다 기존 행을 우선하고, 이미 성공했으면 종료한다.
잠금을 얻지 못한 실행은 대기 요청을 그대로 둔다. 기본 일정은 대기 요청이 없으면 기존처럼 정기 동기화를 실행한다.

DB에는 `common_mirror`와 `venfit` 스키마, `app_config`의 `tenant` 설정이 먼저 있어야 한다.

## 실행과 시험

```
./gradlew test            # Docker 필요(PostgreSQL 컨테이너)
./gradlew bootJar
java -jar build/libs/app.jar
docker build -t venfit-sync .   # jar도 이 안에서 만든다
```

성공하거나 다른 동기화가 돌고 있으면 0, 실패하면 1로 끝난다.
