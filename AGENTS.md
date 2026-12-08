# AGENTS.md

Kotlin JetBrains plugin; see `docs/DESIGN.md` (decisions) and `docs/PLAN.md` (status).

* Build use `./gradlew`, never a global Gradle.
* Package `com.mythic.localreview`: `core` (no IDE imports — keep it unit-testable), `git`, `ui`.
* A review group = one git repo shared by all its stores through one `GitCommitter` (never create a second committer for a group dir; get it from `ReviewGroups.committer`). File writes go through `GitCommitter.exclusive`.
* Persisted state is user data: every write goes through `ReviewStore` (atomic temp+rename). Never delete review
  files; use tombstones (`deletedAt`). Persisted formats are versioned (`schemaVersion`); readers ignore unknown keys.
* Ephemeral diff annotations (`ui/DiffNotes*`, `ui/diff/DiffNotesController`) are memory-only by design: never persist
  them or route them through the store.
* Do not depend on `com.intellij.collaboration.*` (review UI kit is deprecated/unstable; see docs/DESIGN.md). Use stable platform APIs.
* Smoke the UI with `./gradlew runIde -PdemoProject=<repo>`; headless diff-viewer behaviour is covered by `DiffIntegrationTest`. The local compile target Rebased strips the facet service the platform test fixture needs, so `DiffIntegrationTest`/`ReviewNotesTest` cannot run against it; run them against a full IntelliJ-platform IDE (override `ideLocalPath`) before release.
* Verify IDE API shapes against the installed distribution/sources, not memory (the local target Rebased is build 263; the minimum supported build is 262, and most docs are older than both).
* Update `docs/PLAN.md` status and commit at the end of each phase.
* Marketplace listing text lives in `docs/marketplace/` and `CHANGELOG.md` (both are build inputs); release steps in `docs/PUBLISHING.md`. Run `gradlew verifyPlugin` before releases and keep it free of deprecated/experimental API usage.
* The plugin name is "Local Diff Review" (the Marketplace name "Local Review" is taken); the plugin ID `com.mythic.localreview` is permanent once published.
