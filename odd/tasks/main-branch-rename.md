# Rename the default branch from master to main

## Objective

Rename the repository's default branch from `master` to `main` after the Kotlin
core refactor is merged and pushed, while preserving local/remote history and
updating every repository-owned reference.

## Specs

- **S1** — User request verbatim: "once we're ready, i prefer main over master nomenclature so add that to our task list"
- **S2** — Execution was authorized by the user's reply "continue" on
  2026-11-29. The rename must preserve history; no force-push or rewrite is
  authorized. GitHub's branch-rename API may remove the obsolete remote ref as
  part of the approved rename.

## Tasks

| ID | Task | Route | Status |
| --- | --- | --- | --- |
| R1 | Audit repository docs, scripts, CI, OpenCode config, and worktree instructions for `master` references. | inline | Complete; only `band/README.md` required an active-reference update |
| R2 | Create local `main` at the merged `master` tip and set its upstream to `origin/main`. | inline | Complete; local `main` tracks `origin/main` |
| R3 | Rename the GitHub default branch and remote branch from `master` to `main`. | inline | Complete; GitHub default is `main`; remote `master` ref removed by rename |
| R4 | Update repository-owned references and verify clone/worktree behavior. | inline | Complete; README/read-along references updated; fresh clone and active worktrees verified |
| R5 | Confirm `main` is the default locally and on GitHub; remove the obsolete local branch only with explicit confirmation. | inline | Complete; local/remote default is `main`; old refs absent |

## Acceptance criteria

- GitHub default branch is `main`.
- `origin/main` points at the former `master` tip.
- Local `main` tracks `origin/main`.
- Repository docs, scripts, CI, and configuration no longer require `master`.
- Existing worktrees and branches remain usable.
- No history is rewritten and no branch is deleted without explicit approval.

## Checks

- `git branch -vv`
- `git remote show origin`
- `gh repo view saulhdzga/PageTurner --json defaultBranchRef`
- `git grep -n '\bmaster\b'` reviewed for intentional historical references.
- Clone or fresh-worktree smoke check after the rename.

## Log

### L1 — user request

once we're ready, i prefer main over master nomenclature so add that to our task list

### L2 — user request

continue

### Status

- 2026-11-29: User authorized execution. Risk: item 5 (delivery/environment
  and remote default-branch state).
- 2026-11-29: Renamed local `master` to `main`; local `main` tracks
  `origin/main` at `93315ff`.
- 2026-11-29: GitHub's branch-rename API renamed remote `master` to `main`.
  GitHub confirms `main` is the default branch and the old remote `master` ref
  is absent. No history was rewritten.
- 2026-11-29: Active-reference audit updated `band/README.md` and, after
  independent verification, `odd/tasks/readalong-upgrades.md`. Remaining
  `master` mentions are historical logs or unrelated prose.
- 2026-11-29: Documentation commit `89013ca` was assessed passive and pushed.
  Fresh clone defaults to `main`; local `main` tracks `origin/main`;
  `origin/HEAD` resolves to `origin/main`; active worktrees are clean.
- 2026-11-29: Independent delivery-risk verification found the two stale
  read-along references; both were corrected. The limited blocker recheck
  passed with no new blockers. The rename is complete. Two pre-existing stale
  worktree registrations were subsequently pruned; their merged branches were
  retained.
