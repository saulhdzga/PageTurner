# Kotlin core refactor completion

## Objective

Complete the behavior-preserving Kotlin port of the entire `dev.pageturner.core`
module on top of current `master`, while keeping the Java app and existing
Java test harnesses source-compatible.

## Problem

`feat/kotlin-core` contains one old commit, `83bd573`, which ported seven core
classes when the branch was created. Current `master` is 86 commits ahead and
has since added or changed core behavior, including OPDS links, passage
location, re-anchoring, resume location, and UDP authentication.

Rebasing that commit onto `master` produced four modify/delete conflicts:
`KindleClient`, `KindleStatus`, `PageMatcher`, and `Protocol`. The current Java
implementations must be the source of truth; the old Kotlin files cannot simply
win the conflicts.

## Scope

In scope:

- Rebase the existing Kotlin port onto current `master`.
- Port all current core Java classes to Kotlin without behavior changes.
- Preserve Java interoperability: static methods/constants, public fields,
  checked exceptions, nullability, numeric types, and collection semantics.
- Adapt the pure-JVM core test runner only as needed to compile Kotlin and run
  the existing Java harnesses.
- Add focused regression or differential checks where current behavior is not
  already covered.

Out of scope unless separately authorized:

- Rewriting the Android app in Kotlin.
- Product behavior changes or API redesign.
- Merging into `master`, pushing, or opening a PR.
- Remote lab execution without explicit destination/operation authorization.

## Constraints

- Current `master` behavior wins over the stale branch implementation.
- Keep public JVM signatures boring and explicit for Java callers.
- Do not replace exact matching, normalization, overflow, or replay-window
  behavior with generic Kotlin collection/string shortcuts.
- No TDD mode is configured for this repository; use ordinary focused and full
  functional checks.
- Lab verification was explicitly authorized on 2026-11-27: use the existing
  `lab` SSH alias, `/tmp/PageTurner-build`, and `pageturner-build` image for core
  checks and `assembleDebug`, then copy the APK back.

## Specs

- **S1** — User request verbatim: "ok lets rebase it first, then continue working on the kotlin refactor"
- **S2** — User request verbatim: "see the kotlin rewrite to it fully compleeting"
- **S3** — Preserve current `master` behavior and Java interoperability while porting the entire core module to Kotlin; no app rewrite, merge, push, or PR is authorized.

## Tasks

| ID | Task | Route | Evidence |
| --- | --- | --- | --- |
| K1 | Resolve the rebase conflicts by porting current `master` versions of `KindleClient`, `KindleStatus`, `PageMatcher`, and `Protocol`; retain the other four existing Kotlin ports. | delegated writer | `5ad456c`; lab build green; assessment medium/under_budget |
| K2 | Port the remaining current core classes: `OpdsLinks`, `PassageLocator`, `Reanchor`, `Resume`, `ResumeLocator`, and `UdpAuth`. | delegated writer | `09ff111`; lab build green; independent verification PASS; assessment medium/under_budget |
| K3 | Update `tools/test-core.sh` for Kotlin compilation while keeping the five Java harnesses unchanged as interoperability contracts; add missing focused checks. | delegated writer | `b62d9e6`, `82d055d`; six harnesses PASS; rebased reviews approved/burned |
| K4 | Run local core checks when tooling permits; obtain authorization for the lab Android build and run `tools/build.sh assembleDebug`. | fresh verification worker | Six harnesses PASS; rebased `assembleDebug` green in 1m40s; Android 11 emulator smoke PASS |
| K5 | Review the final diff, record exact verification results, and report the next merge/delivery decision. | inline verification | Complete; rebased K3/K3b reviews approved/burned; merge/push authorized |

## Acceptance criteria

- No Java sources remain under `core/src/main/java/dev/pageturner/core`.
- All 13 current core classes have Kotlin replacements.
- The Java app compiles against the Kotlin core without source changes required
  solely for interoperability.
- The five existing core harnesses pass.
- Focused checks cover static access, public fields, checked exceptions, null
  handling, numeric boundaries, and current matching/resume/auth behavior.
- `git diff --check` passes and the final worktree is clean.

## Checks

Resolved mode: none configured for this repository. Validation is ordinary
functional verification, not strict TDD.

- `tools/test-core.sh` after Kotlin runner support is added.
- `tools/build.sh assembleDebug` on the authorized lab.
- `git diff --check`.
- Any focused differential/regression harness added during K3.

## Delivery

Forecast: the full module migration naturally exceeds the advisory 400-line
work-unit heuristic because it replaces 13 classes and preserves behavior.
Default strategy: `ask-on-risk`. Merge and push to `master` were explicitly
authorized on 2026-11-28. PR creation and the separate `master` → `main` rename
are not authorized yet.

## Log

### L1 — user request

ok lets rebase it first, then continue working on the kotlin refactor

### L2 — user request

see the kotlin rewrite to it fully compleeting

### Evidence and decisions

- 2026-11-27: Confirmed `feat/kotlin-core` was one commit, 83bd573, 86 commits
  behind `master` and one commit ahead of the merge base.
- 2026-11-27: Started `git rebase master`; Git stopped on modify/delete conflicts
  in `KindleClient.java`, `KindleStatus.java`, `PageMatcher.java`, and
  `Protocol.java`.
- 2026-11-27: Current core inventory contains 13 Java classes; the old branch
  ported only seven.
- 2026-11-27: Lab verification authorized. The `pageturner-build` image provides
  Java, `javac`, and Gradle, but no standalone `kotlinc` or `kotlin` CLI; K3
  must compile Kotlin through Gradle or another checked-in Gradle task.
- 2026-11-28: K1 source resolution completed and staged. Rebase continued as
  `577618b`; branch was one commit ahead of `master`, with no unmerged entries,
  no conflict markers, and clean `git diff --check` results.
- 2026-11-28: Clean rebuild succeeded after the syntax corrections. Removed the
  remaining Kotlin warnings (`lowercase(Locale.ROOT)`, redundant `!!`, and a
  nullable host address) and amended K1 as `a5bf17b`. Final compile check is
  running for that exact commit.
- 2026-11-28: Final `tools/build.sh assembleDebug` for `a5bf17b` succeeded in
  1m48s with no Kotlin warnings. Native assessment: medium, `review_due=false`,
  reason `under_budget`; review boundary remains pending. K1 complete.
- 2026-11-28: K2 completed as `870dd78`. The parent removed the six
  superseded Java originals; the core module then contained 13 Kotlin files and
  zero Java files. Lab `assembleDebug` passed, and independent verification found
  no CRITICAL issues. Native assessment was medium/`under_budget`.
- 2026-11-28: K3 completed initially as `cb34be8`, adding a Gradle-based remote
  runner and `KotlinCoreInteropCheck`. Native review found a critical shared
  cleanup bug; the correction used branch-local cleanup functions and uniquely
  owned scratch variables, passed all six harnesses plus a hostile-environment
  sentinel probe, and was amended as `b448143`. Review lineage
  `review-78203ed4dc8c6c11` was approved, acknowledged, and burned.
- 2026-11-28: A non-blocking review warning about whole-tree uploads was fixed
  separately as `6a79060` with an explicit Gradle source allowlist. All six
  harnesses passed. Review lineage `review-6fe474576b3bd74b` was approved,
  acknowledged, and burned. Its only advisory warning concerns making
  `gradle.properties` optional; the file exists in this repository and the
  script already enables `pipefail`.
- Risk: item 3 (Java-facing core API and JVM interoperability) and item 6
  (shell-runner behavior). Independent K2 verification and two native K3 review
  transactions completed.
- 2026-11-28: Final `tools/build.sh assembleDebug` for `6a79060` succeeded in
  1m39s. All 13 core classes are Kotlin, all six core harnesses pass, both native
  review authorities are burned, and the feature is complete on
  `feat/kotlin-core`.
- 2026-11-28: Runtime smoke test used the existing lab `android-container`
  (`budtmo/docker-android:emulator_11.0`) and AVD `samsung_galaxy_s10_11.0` on
  Android 11. The APK installed successfully, cold launch completed in 1.642s,
  `MainActivity`, `SettingsActivity`, `LibraryActivity`, and `ReadAlongActivity`
  all resumed, the app process remained alive, and no fatal/crash log entries
  were observed. The emulator was left running on `MainActivity`.
### L3 — user request

ok, lets do it, and once we're ready, i prefer main over master nomenclature so add that to our task list

### Rebase and delivery evidence

- 2026-11-28: Fetched `origin/master` and rebased the six feature commits onto
  `002a026` without conflicts. Rewritten work-unit hashes: K1 `5ad456c`, K2
  `09ff111`, K3 `b62d9e6`, K3b `82d055d`.
- 2026-11-28: Re-ran `tools/test-core.sh` (all six harnesses passed), lab
  `assembleDebug` (green in 1m40s), and the Android 11 emulator smoke test
  (Main, Settings, Library, and Read Along resumed; no current-process fatal
  logs).
- 2026-11-28: Re-assessed the rewritten commits. K1/K2 remained
  medium/`under_budget`. K3 review lineage `review-f8006d7d981e51b9` and K3b
  review lineage `review-3144f8066b5d783a` were both approved, acknowledged,
  and burned.
- 2026-11-28: Added `odd/tasks/main-branch-rename.md` as a separate follow-up;
  the rename itself is not authorized yet.
- 2026-11-28: Fast-forwarded `master` to `009a68f` and pushed
  `origin/master`; local and remote default branches are synchronized.
- Next step: the `master` → `main` rename is tracked in
  `odd/tasks/main-branch-rename.md` and awaits a separate go-ahead.
