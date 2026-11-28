# Rename the default branch from master to main

## Objective

Rename the repository's default branch from `master` to `main` after the Kotlin
core refactor is merged and pushed, while preserving local/remote history and
updating every repository-owned reference.

## Specs

- **S1** — User request verbatim: "once we're ready, i prefer main over master nomenclature so add that to our task list"
- **S2** — The rename is a tracked follow-up only. No branch rename, remote
  default-branch change, deletion, or force-push is authorized by this task
  document.

## Tasks

| ID | Task | Route | Status |
| --- | --- | --- | --- |
| R1 | Audit repository docs, scripts, CI, OpenCode config, and worktree instructions for `master` references. | inline | Pending |
| R2 | Create local `main` at the merged `master` tip and set its upstream to `origin/main`. | inline | Pending |
| R3 | Rename the GitHub default branch and remote branch from `master` to `main`. | inline | Pending |
| R4 | Update repository-owned references and verify clone/worktree behavior. | inline | Pending |
| R5 | Confirm `main` is the default locally and on GitHub; remove the obsolete local branch only with explicit confirmation. | inline | Pending |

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

### Status

Task created on 2026-11-28. The Kotlin core refactor was merged and pushed at
`009a68f`; this rename task is ready for a separate go-ahead. No rename has been
performed.
