# venfit-crawler

공개 웹 페이지를 대신 읽어 주는 웹 탐색 서비스. 백엔드만 부르며 백엔드와 별도로 배포한다. AWS 권한, DB, 비밀 값이 없다.
아래 명령은 이 폴더(`crawler/`)에서 실행한다.

| 환경 변수 | 기본값 | 용도 |
| --- | --- | --- |
| `PORT` | `8092` | 서비스 포트 |

```sh
./gradlew bootRun
curl -X POST localhost:8092/crawler/v1/fetch -H 'Content-Type: application/json' -d '{"url":"https://example.com/"}'
```

- 답: `{data: {url, content, text, fetchedAt}}`. `url`은 넘어간 뒤의 주소, `content`는 원문(Base64), `text`는 뽑은 글이다.
- 읽는 것: `http`·`https`의 80·443 포트, 공개 주소로만 풀리는 이름, HTML과 일반 텍스트.
- 상한: 압축을 푼 원문 5MB, DNS 조회부터 본문 추출까지 20초, 넘어가기 5번. 요청 접수부터 응답 전송까지 동시에 8개를 처리하며 초과하면 503으로 답한다.
- 읽기 작업은 별도 JVM에서 실행한다. 20초가 지나면 JVM을 종료하고 임시 파일을 지운다.
- 확인한 주소로 그대로 연결하고, 넘어갈 때마다 다시 확인한다. 쿠키와 인증 헤더는 쓰지 않는다.
- 오류: 읽을 수 없는 주소·형식·크기는 422 `VALIDATION_FAILED`, 없는 페이지는 404 `NOT_FOUND`, 그 밖의 실패는 503 `POLICY_UNAVAILABLE`.
- 로그에는 호스트와 결과만 남긴다. `robots.txt`는 확인하지 않는다.
- 상태 확인은 `/healthz`, `/readyz`. SIGTERM을 받으면 25초 안에 읽던 것을 끝낸다. 실행 이미지는 사용자 10001로 돌고 `/tmp`에만 쓴다.
