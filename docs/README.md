# Reals Android Documentation

This directory is the canonical documentation set for the Android frontend. Agent workflow rules live in the root
`AGENTS.md`; `.aiassistant/rules/` contains JetBrains AI Assistant rules derived from it.

## Current documentation

- [architecture.md](architecture.md): source layout, root state and coordinators, session validity, App Check,
  contract-change steps and lifecycle UX rules.
- [local-development.md](local-development.md): flavors, backend URL rules, Firebase and App Check setup, local email
  verification, useful commands and the optimized `localRelease` smoke checklist.
- [local-android-networking.md](local-android-networking.md): ADB reverse workflow for the local backend and MinIO.
- [logging-and-logcat.md](logging-and-logcat.md): logging policy and Android Studio/ADB Logcat filters.
- [testing.md](testing.md): test locations, focused validation and what CI owns.
- [security.md](security.md): user-content rendering, App Check, network boundaries, participant chat audio, R8 and
  backup.
- [infra.md](infra.md): build variants, CI, versioning, secrets, release optimization and signing.
- [photo-management-decisions.md](photo-management-decisions.md): profile photo UX and upload preprocessing.
- [backend-contract-notes.md](backend-contract-notes.md): Android-owned contract notes and backend contract changes not
  yet implemented in Android.
- [Known test gaps](../app/src/test/java/com/reals/app/TestGaps.md).

## Technical debt

- [technical-debt-frontend-mvp.md](technical-debt-frontend-mvp.md): MVP decisions, shortcuts and deferred work.
- [technical-debt-frontend-prod.md](technical-debt-frontend-prod.md): production hardening and longer-term work.

## Historical validation reports

These record what was validated at a specific revision. They are not descriptions of current behavior; their
unresolved items remain open until a later report closes them.

- [profile-web-parity-validation.md](profile-web-parity-validation.md): profile management, owner preview and public
  location parity with Web (commit `dc7bfef`).
- [profile-session-revalidation-validation.md](profile-session-revalidation-validation.md): profile ownership and
  silent revalidation across session renewal (commit `370b965`, in Spanish).
- [runtime-parity-ux-audit.md](runtime-parity-ux-audit.md): scoped Home, Activity, account, profile management and
  login UX audit for ANDROID-RUNTIME-PARITY-01 review R7: fixes, retained behavior and open gaps.
- [home-retention-proposal.md](home-retention-proposal.md): decision record for retaining the confirmed Home across
  engagement screens (Option A implemented in ANDROID-HOME-RETENTION-01).
- [android-maintenance-reconciliation.md](android-maintenance-reconciliation.md): parity classification against the
  Web matrix, request-count changes and the prioritized maintenance backlog.

## Shared backend contract docs

Shared contracts in docs/commons/ are mirrored byte-for-byte from reals-backend docs/commons at cf91fadf9a6ad52bda0e43e7cd396a38e28fbd44 — do not edit here.

- [commons/api.md](commons/api.md): endpoint summary.
- [commons/openapi.yaml](commons/openapi.yaml): formal OpenAPI contract for client DTOs and API paths.
- [commons/domain.md](commons/domain.md): entities, enums and invariants.
- [commons/state-machine.md](commons/state-machine.md): state transitions.
- [commons/user-flow.md](commons/user-flow.md): end-to-end product/backend flow.
- [commons/development.md](commons/development.md): shared development conventions.

The mirror can be ahead of the Android implementation. See
[backend-contract-notes.md](backend-contract-notes.md#contract-changes-not-yet-implemented-in-android) for contract
changes Android has not adopted.
