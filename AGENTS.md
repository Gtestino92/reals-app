# Reals Android agent instructions

This file is the authoritative entry point for coding agents in this repository. `CLAUDE.md` only imports it, and `.aiassistant/rules/` summarizes it for JetBrains AI Assistant.

## Shared Reals workflow

This repository's AGENTS.md is the entry point for local rules and shared workflow. The canonical shared policy is maintained separately in the private Reals Ops repository.

- Before implementing, reviewing or publishing changes, resolve the shared policy revision supplied by the coordinator. Read `../reals-ops/workflow/policy.md` and, for implementation (including manual changes), `../reals-ops/workflow/implementation.md`, relative to this repository's root. Use the exact authorized revision, not an assumed current local checkout. If no revision was supplied, obtain the canonical revision from the coordinator.
- An authorized remote coordinator may resolve those files through the GitHub connector at the same revision. If the sibling checkout is missing or stale, ask the owner to update it using the authorized personal Windows tooling, or obtain a bounded task-specific extract of the applicable rules at the expected revision from the coordinator. Do not fetch private context with native WSL work credentials or switch credentials to obtain access.
- If required shared instructions or authorization cannot be established, stop before editing, committing, pushing or taking operational actions; report the blocker. Read-only analysis may continue where safe. Do not bypass the shared policy or infer missing rules from memory.
- The shared policy applies together with the repository-specific rules below and any more specific applicable local instructions. Surface conflicts rather than silently overriding either. Keep shared workflow in Ops and repository-specific contracts, architecture, validation and QA here. Do not copy private Ops content into tracked public files.
- No direct writes to protected base branches, automatic merge, deployment or infrastructure/credential changes. Use authorized work branches only; never publish Reals with native WSL Git/GitHub CLI. Resolve the full identity and authorization policy before any publication.

## Reals Android rules

### Scope and Architecture Discipline

- Prefer small, mechanical, controlled changes.
- Avoid broad architecture, navigation, contract, persistence, or visual redesigns unless required.
- Do not introduce Navigation Compose without an explicit architectural decision.
- Avoid changing global navigation or `HomeCoordinator` unless the task genuinely requires it.
- Preserve existing backend contracts unless the task explicitly changes them.
- Do not perform opportunistic unrelated refactors.

### Mandatory Invariant and Mutation Audit

Before changing stateful, concurrent, lifecycle, timing, caching, or derived-data code, identify the affected invariants and every production path that constructs, copies, replaces, persists, or derives behavior from the affected state.

Required workflow:
1. State the affected invariants.
2. Find every assignment, `copy`, mapper, constructor, repository update, and API-response installation involving the state.
3. Build a compact mutation matrix.
4. Verify every row after implementation.
5. Treat coupled fields as one atomic conceptual value.
6. Never rely on eventual polling or refresh to repair a temporary inconsistent state unless that is an explicit product rule.

Examples of coupled state:
- value plus local receipt timestamp;
- entity plus denormalized latest-item fields;
- status plus terminal timestamps/reason;
- optimistic item plus delivery state;
- backend page/cursor plus accumulated list.

### Compose State And Resource Cleanup

- For `rememberSaveable` or otherwise restorable UI state that references owned files, sockets, listeners, or cache entries, do not clean the resource from a generic `DisposableEffect` merely because the composable leaves composition.
- Treat composition disposal, configuration change, navigation, process death, and terminal business state as distinct events; cleanup must be tied to an explicit terminal transition or a restore path that proves the state is orphaned.
- When adding optimistic UI backed by local resources, test same-process save/restore and process-death restore behavior before relying on cleanup effects.
- If a cleanup operation is required, centralize it behind one state transition helper that first removes the UI reference and returns the resource to clean exactly once.

### Adversarial Review Checklist

Explicitly review for:
- stale UI state;
- overlapping requests;
- out-of-order responses;
- local time advancing between responses;
- backend and local lifecycle transitions racing;
- retries and idempotency;
- null, missing, malformed, or legacy fields;
- one-shot events being consumed before completion;
- action responses returning fresher state than polling;
- state updates occurring through secondary paths rather than the main load path.

### Testing Rules

- Tests must cover materially different mutation paths, not only the main acceptance scenario.
- Add focused regression coverage for every fixed defect.
- Prefer pure unit tests and focused module/flavor tests.
- Run the smallest relevant Gradle task or exact test class.
- Do not run the complete test suite or every Gradle task locally; CI runs the complete regression.
- If a full suite appears necessary, stop and explain why instead of running it.
- Report exact commands and results.

### Android Gradle Validation

- Use the Gradle Wrapper from the existing checkout.
- The repository default is a 3 GiB Gradle heap with `org.gradle.workers.max=2`.
- Run only one Gradle invocation at a time.
- Do not use `clean`, `--no-daemon`, `--no-configuration-cache`, or `--offline` for routine validation.
- Do not run `gradlew --stop` or kill Java processes as a routine first response.
- Use focused flavor/task validation rather than every variant or the complete test suite.
- Normal focused compile:
  `.\gradlew.bat --daemon --configuration-cache --build-cache --console=plain :app:compileLocalDebugKotlin`
- If the Kotlin compiler daemon is demonstrably stalled in the current Windows environment, retry once with:
  `.\gradlew.bat --daemon --configuration-cache --build-cache --console=plain -Pkotlin.compiler.execution.strategy=in-process :app:compileLocalDebugKotlin`
- Treat `in-process` as an environment fallback, not a project-wide default.
- Reuse one focused unit-test invocation with multiple `--tests` filters where practical.
- Never start another Gradle command while an earlier one remains active.
- Before terminating a stuck build, record the active process command line and inspect the Gradle daemon log; terminate only processes proven to belong to the current build.

### Documentation Rules

- Update canonical product documentation only when behavior or contract changes.
- Do not add implementation-only details to shared API/domain documentation.
- Keep agent workflow instructions in `AGENTS.md`.
- `docs/commons/` mirrors `reals-backend/docs/commons/` byte-for-byte. Never edit it independently: resynchronize all six files from a named backend commit and record that commit in `docs/README.md`. Keep Android-specific contract notes in Android-owned docs.
- Avoid duplicating the same rule in several files.

### Android Delivery Report

- In addition to the common report, include root cause, invariants, mutation matrix summary, remaining risks, `git diff --stat` and a concise final diff summary.
- Do not modify backend resources or contracts from Android tasks.
