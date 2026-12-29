---
name: venfit-review-pr
description: Review or re-review a teammate's Venfit PR for whether it is safe to merge into main, then post the verdict as a GitHub review with one line comment per problem. Never approves. Use when asked to review someone else's PR, e.g. "PR 60 리뷰해 줘", "PR 검토해 줘", "재검토해 줘". For the user's own PR use venfit-self-review.
---

# PR review

Question to answer: is it safe to merge this into `main`? The reader is the reviewer, who decides whether to approve after reading your review.

Read `.agents/skills/venfit-self-review/SKILL.md` first. Its rules on language, judging only, fresh context, pinning the range (step 1), earlier findings (step 2), verifying (step 4) and posting (step 5) apply here too, with the differences below. If the PR's author is `gh api user -q .login`, use that skill instead.

## 1. Earlier findings

Yours are the threads whose first comment belongs to a review by you that starts with `## PR 검토 :`. The author resolves them after replying, so check the resolved ones too, against the current code and not the reply.

- Solved, or the rebuttal holds: resolve it if it is still open.
- Not solved: reply with what is still wrong, reopen it if it was resolved, and count it in the new verdict.

```bash
gh api graphql -f query='mutation($i:ID!){unresolveReviewThread(input:{threadId:$i}){thread{isResolved}}}' -f i=<thread id>
```

## 2. Look

First work out from the code, not from the PR description, what changes after the merge and who is affected. If the two disagree, that is a finding. Then check these five items, with `docs/code-review-criteria.md` if the repository has it.

- **다른 서비스:** APIs, events and DB match the spec and the other service's code.
- **기존 코드:** open the callers and callees of every changed function. Nothing that uses them breaks, deleted code did not take a needed check with it, and the feature does not already exist elsewhere.
- **운영 상황:** duplicate and concurrent requests, partial failure and retry, swallowed errors, large data, and whether a DB change can be rolled back.
- **보안:** authorization and data scope (can another user, department or customer's data leak?), input validation, injection and secret exposure.
- **셀프 리뷰:** the author's last self-review passed, its reasons for leaving 참고 hold, and what it could not verify is not a risk.

Do not repeat the self-review's own items, but report any problem that should block the merge.

## 3. Post the review

The verdict is `승인 가능` when 차단 and 수정 are both 0, counting your threads that are still open. Otherwise it is `수정 필요`.

```markdown
## PR 검토 : 수정 필요
차단 0 | 수정 1 | 참고 1
**한 줄 결론:** <왜 이 판정인지>

### 1. 머지하면 바뀌는 것
- <새로 생기거나 바뀌는 동작>
- 영향받는 곳: <화면, 서비스, 테이블>

### 2. 지적 사항
- **[수정]** `파일:줄` <문제와 결과>
  - 수정안: <고치는 방법>
- **[참고]** `파일:줄` <지금 고치지 않는 것과 이유>

### 3. 위험 점검
| 항목 | 결과 | 확인한 내용 |
|---|---|---|
| 다른 서비스 | 통과 | <대조한 것> |
| 기존 코드 | 통과 | <확인한 호출부> |
| 운영 상황 | 수정 필요 | <확인한 상황> |
| 보안 | 통과 | <확인한 권한과 범위> |
| 셀프 리뷰 | 통과 | <확인한 이유> |

### 4. 리뷰어가 직접 볼 곳
- `파일:줄` <사람이 판단해야 하는 부분과 이유>
- 확인 못 함: <확인하지 못한 것과 이유>

### 5. 리뷰한 커밋 내역 (4개)
- `3f9a1c2` feat : 견적 저장 API 추가
```

- On a re-review, start earlier findings in 지적 사항 with `**[해결됨]**`, `**[남음]**` or `**[철회]**`.
- If an item in 위험 점검 does not apply, write "해당 없음" and why.
- Always post with `"event": "COMMENT"`. Approve and Request changes are the reviewer's own clicks.

## 4. Report

Give the user the review link, the verdict, 리뷰어가 직접 볼 곳 and what you could not verify. Remind them to approve or request changes themselves and then tag the author on Discord.
