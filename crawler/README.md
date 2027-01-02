# venfit-crawler

공개 웹 페이지를 읽고 Tavily로 공개 웹을 검색하는 서비스. 백엔드만 부르며 백엔드와 별도로 배포한다. AWS 권한과 DB는 없으며 Tavily 키는 Secret으로 주입한다.
아래 명령은 이 폴더(`crawler/`)에서 실행한다.

| 환경 변수 | 기본값 | 용도 |
| --- | --- | --- |
| `PORT` | `8092` | 서비스 포트 |
| `TAVILY_URL` | `https://api.tavily.com` | 검색 서비스 기본 주소 |
| `TAVILY_API_KEY` | 빈 값 | Tavily 인증 키. 없으면 검색만 503으로 응답 |
| `TAVILY_COUNTRY` | `south korea` | 검색 결과를 우선할 국가. 비우면 국가를 지정하지 않음 |

바깥 통신 대상은 페이지 읽기의 공개 웹(80·443)과 검색의 `api.tavily.com:443`이다.

## 페이지 읽기

```sh
./gradlew bootRun
curl -X POST localhost:8092/crawler/v1/fetch -H 'Content-Type: application/json' -d '{"url":"https://example.com/"}'
```

- 답: `{data: {url, content, text, fetchedAt}}`. `url`은 넘어간 뒤의 주소, `content`는 원문(Base64), `text`는 뽑은 글이다.
- 읽는 것: `http`·`https`의 80·443 포트, 공개 주소로만 풀리는 이름, HTML과 일반 텍스트.
- 상한: 압축을 푼 원문 5MB, 요청 접수부터 읽기 결과까지 20초, 넘어가기 5번. 작업과 응답 전송이 모두 끝날 때까지 읽기와 검색을 합쳐 동시에 8개를 처리하며 초과하면 503으로 답한다.
- 메모리: 컨테이너 512MB 기준. 글 뽑기는 한 번에 하나씩 하고, 기다리는 시간도 20초에 든다. HTML의 요소와 속성이 합쳐 50만 개를 넘으면 5MB보다 작아도 422로 답한다.
- 이름이 주소 여러 개로 풀리면 모두 확인한 뒤 앞의 3개로만 연결한다.
- 확인한 주소로 그대로 연결하고, 넘어갈 때마다 다시 확인한다. 쿠키와 인증 헤더는 쓰지 않는다.
- 오류: 읽을 수 없는 주소·형식·크기는 422 `VALIDATION_FAILED`, 없는 페이지는 404 `NOT_FOUND`, 그 밖의 실패는 503 `POLICY_UNAVAILABLE`.
- 로그에는 호스트와 결과만 남긴다. `robots.txt`는 확인하지 않는다.

## 웹 검색

`POST /crawler/v1/search`에 `{"query":"볼 밸브","domainHints":["example.com"]}`을 보낸다. `domainHints`는 선택 값이며 지정한 도메인과 하위 도메인의 결과만 돌려준다.

- 답은 `{data: {results: [{url, title?, snippet}]}}`이다. 결과가 없으면 200과 빈 배열을 돌려준다.
- Tavily에 최대 10건을 요청한다. 압축을 푼 응답은 1MiB, 요청 접수부터 검색 결과까지 20초로 제한한다. 리다이렉트 추적과 자동 재시도는 하지 않는다.
- 잘못된 입력은 422 `VALIDATION_FAILED`, Tavily 오류·시간 초과·키 미설정은 503 `POLICY_UNAVAILABLE`로 답한다.
- 검색 로그에는 처리 결과와 건수만 남긴다. 고객사 내부 정보는 검색어에 넣지 않는다.

상태 확인은 `/healthz`, `/readyz`. SIGTERM을 받으면 25초 안에 처리 중인 요청을 끝낸다. 실행 이미지는 사용자 10001로 돌고 `/tmp`에만 쓴다.
