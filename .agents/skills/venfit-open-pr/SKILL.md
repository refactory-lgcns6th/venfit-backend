---
name: venfit-open-pr
description: Take Venfit work from issue to draft PR following the team rules (issue, branch, commit, PR title and body). Use when starting a task, committing, opening a PR, or editing a PR title or body, e.g. "작업 시작해 줘", "커밋해 줘", "PR 올려 줘".
---

# From issue to draft PR

The formats are defined in steps 1–4 of "작업 순서" in the root `AGENTS.md`. Exceptions under "이 레포" win.

**Language:** write everything people read (issues, commit messages, PR titles and bodies, replies to the user) in Korean. Keep code, identifiers, commands and error text as they are. End every sentence of an issue, commit, PR or comment in noun form (명사형: ~함, ~음 or a noun), never ~합니다, ~해요 or ~다. Lead with the conclusion, one point per sentence; leave out background and anything the diff already shows.

Do only what was asked: "작업 시작해 줘" covers step 1 and creating the branch, "커밋해 줘" covers step 2. Go on to steps 3–4 and push only when a PR was requested.

## 1. Check the issue

- No issue number: draft one from the matching org template (작업, 버그, 계약 변경), show it, and create it only after the user approves.
- Read the task and its completion criteria (완료 조건). If something is ambiguous, ask instead of guessing.
- If the work changes an API, event or DB schema, confirm that a contract-change issue (계약 변경) exists and the affected owners approved it. If not, stop before implementing and tell the user.

## 2. Branch and commit

- Create the `종류/이슈번호/내용` branch from the latest base branch.
- Before committing, read `git status` and the diff. Commit only changes that belong to this issue. Leave changes you did not make alone and tell the user about them.
- Never commit `.env`, keys, tokens or real customer data.

## 3. Write the PR body

Run `git fetch origin`, then read the whole `git diff origin/<base>...HEAD`, not just the last commit. Fill in every section of the org template:
`gh api repos/refactory-lgcns6th/.github/contents/.github/pull_request_template.md -H "Accept: application/vnd.github.raw"`

- **변경 내용:** what behaves differently and why, not a file list. Say where the reviewer should start if that is not obvious.
- **다른 영역(서비스) 영향:** changed APIs, events, DB or shared config and who is affected. Otherwise "없음".
- **확인 방법:** only commands you actually ran, with their results. Mark anything you did not run as "확인 못 함".
- **체크리스트:** tick only what was really done. Leave the self-review line unticked; it has not happened yet.

## 4. Open it as a draft

1. Push with `git push -u origin HEAD`. Write the body to a temporary file, then run `gh pr create --draft --base <base> --title '<same as the issue title>' --body-file <file>`. If the branch already has a PR, update that one.
2. Wait for CI with `gh pr checks <PR> --watch`. `no checks reported` right after a push is not a failure; wait a few seconds and retry. On failure, read the log, fix the cause and push again. Never disable or skip a check. The `self-review` check is skipped on a draft; on a Ready PR it fails after a push until the self-review is run again.
3. Do not self-review a change you wrote. Hand `venfit-self-review` to one new subagent that gets only the repository path and the PR number, or ask the user to run it in a new session. If the verdict is `수정 필요`, continue with `venfit-resolve-review`. If it is `리뷰 요청 가능`, tick the self-review line in the PR body.

Finish by reporting the PR link, the CI result, the self-review verdict and anything you could not verify. Leave marking the PR Ready to the user.
