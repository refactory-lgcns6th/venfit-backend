# 중앙 데이터 동기화 (mirror)

중앙 배포 API에서 업체 데이터 묶음을 받아 고객사 DB의 `common_mirror` 18표에 반영하는 작업이다(API 명세 E-11). 한 번 돌고 끝난다. 일정은 `venfit-deploy`의 `apps/mirror/`(CronJob)가 정한다.

## 지금 하는 일

1. `GET /manifest`(C-01)로 받은 주소에서 `manifest.json`을 받아 공개 키로 서명을 확인한다.
2. 적용한 버전과 견주어 필요한 파일만 `GET /files`(C-02)로 받고 sha256을 확인한다. 처음이거나 변경분으로 이을 수 없으면 전체본부터 받는다.
3. 새 내용을 임시 표에 만들어 지금 표와 견주고, 달라진 행만 한 트랜잭션에서 고친다. 실패하면 이전 데이터가 그대로 남는다.
4. 적용 버전은 `venfit.app_config`의 `mirror/applied/aurora`, 실행 결과는 `venfit.task_run`(`MIRROR_SYNC`)에 남긴다.

아래 묶음은 반영하지 않는다.

- 서명, sha256, 서명 키가 다르다
- 이미 적용한 것보다 옛 버전이다
- 표나 열이 고객사 DB와 다르다
- 한 표에 같은 키가 두 번 들어 있다
- 표 하나에서 100행이 넘고 30%가 넘게 지운다. `supply_summary`는 동의 철회로 한꺼번에 빠질 수 있어 보지 않는다. 비율은 `MIRROR_MAX_DELETE_PERCENT`로 바꾸고, 100이면 검사하지 않는다

아직 하지 않는 일: 그래프와 스펙 스키마, 검색 색인(E-11 ④⑤), 동의 통지와 신호 전송(⑥). 중앙이 아직 `graph`, `term_embedding`, `schemas`를 내지 않는다.

## 설정 (환경 변수)

| 이름 | 내용 |
|---|---|
| `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | 고객사 DB |
| `api_url`, `customer_id`, `customer_key` | 중앙 배포 API 주소와 고객사 키(Secret `central`) |
| `MANIFEST_KEY_ID`, `MANIFEST_ALG` | 서명 키와 방식(`bundle-verify`). 방식의 기본값은 `ECDSA_SHA_256` |
| `BUNDLE_PUBLIC_KEY_FILE` | 서명을 확인할 공개 키(PEM) 파일 |
| `MIRROR_MAX_DELETE_PERCENT` | 대량 삭제 기준(%). 기본값 30 |
| `JOB_NAME` | CronJob이 만든 Job 이름. `task_run.event_id`가 되고, 같은 Job의 재시도는 같은 행에 남는다. 손으로 돌리면 비운다 |

DB에는 `common_mirror`와 `venfit` 스키마, `app_config`의 `tenant` 설정이 먼저 있어야 한다.

## 실행과 시험

```
./gradlew test            # Docker 필요(PostgreSQL 컨테이너)
./gradlew bootJar
java -jar build/libs/app.jar
docker build -t venfit-sync .
```

성공하거나 다른 동기화가 돌고 있으면 0, 실패하면 1로 끝난다.
