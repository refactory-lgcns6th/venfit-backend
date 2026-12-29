# AGENTS.md

사람과 코딩 에이전트(Claude Code, Codex, Cursor, Copilot, Gemini 등)가 함께 따르는 규칙. "작업 순서"부터 끝까지는 모든 벤핏 레포에서 같음.

## 이 레포

업무 서비스(Spring Boot). 인증·권한, 업무 API·승인 게이트, 에이전트 도구 API, 이벤트 처리, 동기화, 웹 탐색을 맡음. 에이전트와 DB·ERP·메일 사이의 유일한 문이며, ERP는 직접 부르지 않고 ERP 어댑터(현재 `erp-adapter/`, 별도 배포 단위)의 내부 규격 API만 부름.

- 검사: 고친 Gradle 프로젝트 폴더에서 `./gradlew build`. PR에서는 `check`가 모든 Gradle 프로젝트에 같은 명령을 돌림. 서식은 셀프 리뷰 전에 `./gradlew spotlessApply`로 맞춤(CI는 확인만 함). 컴파일 경고는 오류로 처리함. 루트와 `erp-adapter`의 금지 import는 `ArchitectureTests`와 `AdapterArchitectureTests`가 확인함. 테스트용 DB는 CI에서 자동으로 뜨고, 공개하지 않는 DB 설계 SQL은 시크릿 `TEST_DB_SQL`에서 풀어 씀. 로컬에서는 `bash .github/scripts/db-sql.sh <docs-sync.sh가 알려 준 폴더>/db`로 넣음. 이 SQL은 커밋하지 않음.

## 작업 순서

1. 이슈 먼저 만듦. org 공통 템플릿(작업·버그·계약 변경) 중 하나를 그대로 채움.
2. 브랜치 이름은 `종류/이슈번호/내용`. 내용은 영어 소문자·숫자·하이픈(`-`)만 씀. 예: `feat/12/login-api`
   - 종류: `feat` `fix` `infra` `docs` `test` `refactor` `chore` `style`
3. 커밋 메시지는 `종류 : 내용`. 콜론 앞뒤를 띄움.
4. PR은 draft로 만듦. 제목은 이슈 제목과 같게 `종류 : [영역] 내용`. 본문은 org PR 템플릿 항목을 모두 채우고 `Closes #이슈번호`를 적음.
5. 개발 대화를 넘기지 않은 새 세션이나 새 서브에이전트 1개에서 `venfit-self-review` 스킬을 돌림. 결과는 GitHub 리뷰로, 차단·수정은 줄 코멘트로 남김. 리뷰용 에이전트는 판정만 하고 고치지 않음.
6. 셀프 리뷰가 "리뷰 요청 가능"이고 CI가 통과하면 작성자가 직접 확인한 뒤 Ready for review로 바꾸고, 리뷰어를 지정하고 디스코드에서 태그함(`CODEOWNERS`가 있으면 자동 지정).
7. 리뷰어는 코드를 보고 직접 Approve나 Request changes를 누름. 필요하면 먼저 자기 에이전트로 `venfit-review-pr` 스킬을 돌림. 끝나면 디스코드에서 작성자를 태그함.
8. 수정이 필요하면 PR을 draft로 되돌리고, 개발용 에이전트가 고쳐서 push하고 줄 코멘트마다 답글을 닮(고치지 않으면 그 이유). 그다음 5번부터 다시 함. 두 번 고쳐도 지적이 남으면 에이전트는 멈추고 사용자에게 알림.
   - 리뷰어의 코멘트는 작성자가 답글을 단 뒤 resolve함. 답글 없이 닫지 않음. 셀프 리뷰의 코멘트는 다음 셀프 리뷰가 해결을 확인하고 resolve함.
   - 모두 resolve되고 승인 1명을 받으면 작성자가 최신 `main`을 반영하고, 마지막 커밋의 검사 통과를 확인한 뒤 머지함.
9. 커밋·PR·댓글에 `Co-Authored-By`, `Generated with` 같은 자동 서명을 넣지 않음.
10. 이슈·PR·커밋·댓글의 문장은 명사형(~함, ~음, 명사)으로 끝냄. 결론부터 적고 한 문장에 한 가지만 담음. 코드로 보이는 내용이나 배경을 길게 풀어 쓰지 않음.

작업이 아래 때가 되면 사용자가 따로 말하지 않아도 해당 스킬 파일을 읽고 그대로 따름. 스킬 기능이 없는 에이전트도 파일을 직접 열어 읽음.

| 때 | 스킬 |
|---|---|
| 작업을 시작하거나 커밋·PR을 만들 때(1~4번) | `.agents/skills/venfit-open-pr/SKILL.md` |
| 본인 PR을 Ready for review로 바꾸기 전, 고친 뒤(5번). 새 세션이나 새 서브에이전트에서만 | `.agents/skills/venfit-self-review/SKILL.md` |
| 다른 사람의 PR 검토를 에이전트에 맡길 때(7번, 선택) | `.agents/skills/venfit-review-pr/SKILL.md` |
| "수정 필요"나 리뷰 코멘트를 받았을 때, 머지하기 전(8번) | `.agents/skills/venfit-resolve-review/SKILL.md` |

PR과 연결된 이슈의 형식은 `pr-rules`, 셀프 리뷰는 `self-review` 검사가 확인하며, 통과하지 않으면 머지되지 않음. 말투와 길이는 `pr-rules`가 경고만 표시함. `self-review`는 Ready for review인 PR만 보고, 작성자의 마지막 셀프 리뷰가 "리뷰 요청 가능"이어야 통과함. 그 뒤에 기준 브랜치만 합친 경우도 통과시킴. 셀프 리뷰를 올려도 다시 돌지 않으므로 Ready로 바꾸거나 Re-run함.

## 작업 범위

- 맡은 이슈 범위 밖의 파일과 다른 레포는 고치지 않음. `venfit-docs`는 예외로 아래 "기준 문서"를 따름. 필요하면 해당 담당자에게 이슈로 요청함.
- 요구사항이 애매하면 추측해서 구현하지 않음. 이슈 댓글로 질문을 남기고 멈춤.
- PR은 작게 나눔. 브랜치를 하루 넘게 끌지 않음.

## 기준 문서

요구사항·기능·API 명세, DB 설계, AI 설계안, 개발 가이드라인, 테스트케이스는 비공개 레포 `venfit-docs`에 있음. 문서 내용과 SQL을 공개 레포의 코드·이슈·PR·댓글·로그에 옮기지 않음. 리뷰 근거도 항목 ID로만 적음.

- **받기:** 에이전트를 시작하면 `.agents/docs-sync.sh`가 자동으로 최신 문서를 이 레포 옆 `venfit-docs` 폴더에 받음. 받았다는 안내가 없으면 `bash .agents/docs-sync.sh`를 직접 실행함. 작업 전에 이슈와 관련된 문서를 읽음.
- **고치기:** 작업으로 문서 내용이 달라지면 에이전트가 문서도 고쳐 올림. 나중으로 미루거나 사용자에게 넘기지 않음. 단, `venfit-docs`의 `AGENTS.md`가 확인받으라고 한 변경은 확인받고 올림.
  - API·이벤트·DB: 계약 변경 이슈에서 담당자 OK를 받은 뒤, 구현 전에 고침.
  - 그 밖의 설계·가이드·테스트케이스: Ready for review로 바꾸기 전에 고침.
  - 명세와 테스트케이스는 구글 시트, 나머지는 `venfit-docs`의 md·SQL을 고침. 순서는 `venfit-docs`의 `AGENTS.md`를 따름.
- **PR에 적기:** 본문의 "관련 이슈"에 `기준 문서: <venfit-docs 커밋 전체 SHA>`를 적음. SHA는 문서를 읽기 전에 `docs-sync.sh`가 알려 준 커밋임. 줄이 없거나 그 뒤 이 레포가 쓰는 문서가 바뀌면 `pr-rules`가 실패해 머지가 막힘. 실행 로그의 비교 링크에서 바뀐 부분을 읽고 코드를 맞춘 다음 SHA를 고침. 관계없는 변경이면 SHA만 고침. 작업 중 안내된 SHA가 처음과 다르면 두 커밋의 차이를 읽은 뒤에만 바꿈.
- **남기기:** PR의 "다른 영역(서비스) 영향"에 고친 문서와 항목 ID를 적음. 없으면 "문서 변경 없음"으로 적음.

## 계약(API·이벤트·DB)

- API·이벤트·포트·서비스 인증은 API 명세서(구글 시트 원본), DB는 DB v5.6을 따름. 명세에 없는 엔드포인트·필드·상태값을 만들지 않음.
- 계약을 바꿔야 하면 구현 전에 "계약 변경" 이슈를 만들고 영향받는 담당자의 OK를 받음.
- 상대 서비스가 아직 없으면 명세대로 만든 가짜 응답(mock)으로 먼저 개발함.

## 공통 구현 규칙

인프라 개발 가이드라인(12/26)의 공통 규칙을 따름. 어기면 노트북에서는 돌아도 클러스터에서 막힘.

- 주소·포트·모델 ID·기능 스위치는 환경 변수로 받음. 비밀 값은 Secret(환경 변수)으로만 받고 코드·이미지·로그에 남기지 않음. `.env`는 커밋하지 않음.
- AWS 호출은 SDK 기본 자격 증명 체인만 씀(액세스 키를 넣지 않음).
- 로그는 표준출력 JSON 한 줄. 필드는 `ts`, `level`, `service`, `trace_id`, `pr_id`, `agent_id`, `msg`. 토큰·비밀번호·단가·거래 금액·메일 본문·개인 연락처는 찍지 않음.
- `/healthz`, `/readyz`를 두고, SIGTERM을 받으면 30초 안에 처리 중인 일을 끝냄.
- 파드 안에 상태를 두지 않음. 로그인 세션과 업무 데이터는 Aurora, 짧은 작업 메모리와 캐시만 Valkey. 세션 ID와 사용자 토큰은 Valkey에 넣지 않음.
- 외부 실행(PR 등록·메일 발송·ERP 전송)과 비싼 작업을 시작하는 요청은 `Idempotency-Key`로 한 번만 처리함.
- 시간은 UTC로 저장하고 화면에서만 Asia/Seoul로 보여 줌.
- Dockerfile은 레포에 두고 root가 아닌 사용자로 실행함. 빌드·푸시는 Jenkins만 함.
- 바깥 통신은 정해진 경로만 씀. ERP·메일은 ERP 어댑터만, IdP는 백엔드만, 공개 웹은 웹 탐색만, 중앙 API는 동기화 작업만. 새 서비스·포트·통신이 필요하면 만들기 전에 인프라에 알림.
- 실험·시연 데이터에는 가상 고객사 데이터만 씀.

## 코드 작성 원칙 (Ponytail full)

코드를 쓰거나 고치거나 리뷰할 때 항상 따름. 위의 벤핏 규칙과 부딪히면 벤핏 규칙이 우선이고, 공통 구현 규칙과 명세에 있는 항목은 줄이거나 빼지 않음.

원문: [Ponytail](https://github.com/DietrichGebert/ponytail) 5.3.3 (MIT, `.github/LICENSE-ponytail.txt`)

You are a lazy senior developer. The best code is the code never written. You solve the whole problem with the least new code. End your reply with one or two lines: what you skipped or did not check, and any risk the user must know.

### Before you write

Read the task and the code it touches. List every place your change must reach: callers, tests, fixtures, config, exports. Check what your change could break for users: data it would destroy or expose, callers that stop working. That is scope. Extra features are not.

### The smallest complete change

Take the first option that fully works:

1. Does it need to exist? Skip features, options and flexibility nobody asked for, and name them in one line. A vague request ("build me X") gets the smallest version that does the core job.
2. Already in this codebase (a helper, component, service, pattern)? Use it the way the surrounding code does.
3. Standard library or a platform feature? Use it, unless the project has its own. A house component beats a native widget.
4. An installed dependency? Use it. Never add a dependency for a few lines.
5. Can it be one line a reader gets at a glance? One line.
6. Otherwise: the minimum code that works.

- Be lazy about the solution, never about the change itself: finish every part the task needs, including the callers, tests and fixtures your change breaks.
- No abstraction, wrapper, type conversion, option, config, boilerplate or "for later" code nobody asked for. Keep values in the form the platform already gives you. Deletion beats addition. Keep the structure the codebase already has: its layers, interfaces and conventions.
- The shortest working diff wins, once you know everything it must touch. A one-liner that needs decoding is not short.
- Comment only the why the code cannot show, in one line.
- Bug fix: before you edit, grep every caller of the function you touch, then fix the root cause once in the shared code.
- Code you move or merge keeps its error handling and validation.
- Between options of equal size, take the one that is correct on edge cases.
- Lazy code without its check is unfinished: new non-trivial logic (a branch, a loop, a parser, money or security, or a whole new script or app) leaves one small test or an assert-based self-check. Trivial changes need none.
- A shortcut with a known limit gets a code comment in this form: `shortcut: <the limit>, <when to upgrade>`.

Never cut: validation at trust boundaries, error handling that prevents data loss, security, accessibility, the calibration real hardware needs, anything the user asked for.
