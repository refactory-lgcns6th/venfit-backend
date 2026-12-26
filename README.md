# venfit-backend

사내 벤핏의 업무 서비스(Java 21, Spring Boot 4.2). 개발 규칙은 [`AGENTS.md`](AGENTS.md)에 있다.

## 로컬에서 실행하기

필요한 것은 JDK 21과 Docker뿐이다. Keycloak, Valkey, AWS, Elasticsearch, Neo4j, 메일 서버는 없어도 된다.

아래는 macOS·Linux 기준이다. Windows PowerShell에서는 `./gradlew`를 `.\gradlew.bat`으로, `cp`를 `Copy-Item`으로, `curl`을 `curl.exe`로 바꾼다.

1. **JDK 21**을 설치하고 `java -version`으로 확인한다. `JAVA_HOME`이 다른 버전이어도 17 이상이면 Gradle이 설치된 JDK 21을 찾아서 쓴다. 찾은 목록은 `./gradlew -q javaToolchains`로 본다.
2. **환경 변수**: 예시를 복사한다. `.env`는 커밋하지 않는다.

   ```sh
   cp .env.example .env
   ```

3. **DB 시작**: PostgreSQL 16.16이 뜨고, 개발용 `venfit`과 시험용 `venfit_test` DB가 생긴다.

   ```sh
   docker compose up -d --wait
   docker compose exec postgres psql -U venfit -c "SHOW server_version;"
   ```

4. **빌드와 시험**: 시험은 `venfit_test`에 붙으므로 DB가 떠 있어야 한다.

   ```sh
   ./gradlew clean build
   ```

5. **앱 실행**: `local` 프로필로 8080에 뜬다. IDE에서 바로 실행할 때는 프로필을 `local`로, 작업 폴더를 레포 루트로 정한다.

   ```sh
   ./gradlew bootRun
   ```

6. **상태 확인**

   ```sh
   curl -i http://localhost:8080/healthz
   curl -i http://localhost:8080/readyz
   ```

   | 주소 | 뜻 | DB가 끊기면 |
   |---|---|---|
   | `/healthz` | 앱이 살아 있는지 | 200 |
   | `/readyz` | 요청을 받을 수 있는지(DB 포함) | 5초쯤 뒤 503, DB가 돌아오면 다시 200 |

7. **DB 종료**: `docker compose down`. 데이터는 볼륨에 남는다. 데이터까지 지우고 처음부터 시작하려면 `docker compose down -v`.

## 설정

| 어디서 | 설정 파일 | DB 접속 정보 |
|---|---|---|
| 노트북(`bootRun`) | `application.properties` + `application-local.properties` | 레포 루트의 `.env`(`DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD`). Compose와 앱이 같은 파일을 읽으므로 따로 내보낼 필요가 없다. 같은 이름의 환경 변수가 있으면 그 값이 우선이다 |
| 시험 | `application.properties` + `src/test/resources/config/application.properties` | `.env`와 같고 DB만 `venfit_test`. `.env`가 없으면 `.env.example` 값. GitHub 검사(`check`)에서는 Gradle이 시험 전에 DB를 띄운다 |
| 배포 | `application.properties` | 환경 변수 `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` |

`.env`의 DB 이름·계정·비밀번호는 볼륨을 처음 만들 때만 쓰인다. 나중에 바꾸면 `docker compose down -v` 뒤 다시 시작한다(로컬 데이터가 지워진다).

## DB 스키마

스키마는 Flyway만 바꾼다. `src/main/resources/db/migration/`에 `V2__내용.sql`처럼 번호를 이어 새 파일을 더하면 앱이 뜰 때 한 번 적용된다. 이미 병합된 파일은 고치지 않는다(내용이 달라지면 앱이 뜨지 않는다). Hibernate는 엔티티와 테이블이 맞는지 확인만 한다(`ddl-auto=validate`).

## 이미지

노트북에서도 Docker만 있으면 만들 수 있다. 시험은 이 안에서 돌지 않는다.

```sh
docker build -t venfit-backend .
```

- 실행 이미지에는 셸이 없고 사용자 10001로 돈다. DB 접속 정보는 위 "배포" 줄의 환경 변수로 준다.
- 클러스터에 올리는 이미지는 Jenkins만 만든다(`Jenkinsfile`). Jenkins 전역 환경 변수 `ECR_REGISTRY`, `SBOM_BUCKET`이 있어야 하고, `main`에서만 ECR에 올린다. 작업을 만든 뒤와 전역 환경 변수를 고친 뒤에는 **Build Now**를 한 번 눌러야 그다음부터 새 커밋을 스스로 찾는다.
- 배포할 이미지는 빌드 결과의 `digest.txt` 값으로 정한다. 처음 배포할 때 더 필요한 것은 `venfit-deploy`의 `apps/backend/README.md`에 있다.
