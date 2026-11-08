# Plan: read-along upgrades

Accepted proposals, in execution order. One worktree per feature, one work-unit
commit per task, merged to `master` only after its checks pass.

| # | Feature | Area | Depends on |
|---|---|---|---|
| 1 | [pronunciation-normalisation](pronunciation-normalisation.md) | pipeline | — |
| 2 | [render-qa-gate](render-qa-gate.md) | pipeline | 1 (shares text handling) |
| 3 | [auto-reanchor](auto-reanchor.md) | app + plugin | — |
| 4 | [resume-from-position](resume-from-position.md) | app | 3 |
| 5 | [sentence-report](sentence-report.md) | app + plugin | 2 |
| 6 | [kindle-heartbeat](kindle-heartbeat.md) | plugin + app | — |
| 7 | [render-manifest](render-manifest.md) | publish + app | 2 |
| 8 | [render-orchestration](render-orchestration.md) | pipeline | chapters branch verified |
| 9 | [udp-auth](udp-auth.md) | plugin + app | 3, 6 (same packet paths) |
| 10 | [selection-start-here](selection-start-here.md) | plugin + app | resume-locate fix, 9 (signs the push) |

## Why this order

1 and 2 decide what the *next* 19-hour render produces and whether we can tell
good from bad without listening to it. 3 is the friction users actually feel.
4–7 are small and each removes a manual step. 8 needs `--chapters` merged first.
9 is last because it touches every packet 3 and 6 introduce.

## Working agreement for all of them

- Worktree per feature, branch `feat/<name>`, base `master`.
- Android changes build with `tools/build.sh`; UI verified on the lab emulator
  (noVNC) before the phone.
- Python changes test with `cd ops/audiobook && ./run.sh test`.
- No new third-party dependencies in the app.
- Generated artifacts stay English; user-facing reply stays in the user's language.
- Engram mirror per feature: `odd/<name>/tasks` (writes currently fail with
  "could not confirm session registration"; recorded here so it isn't assumed).
