---
apply: always
---

# Always

- `AGENTS.md` is authoritative. These rules summarize it for JetBrains AI Assistant; when they differ, follow `AGENTS.md`.
- Answer in the user's language.
- Use the current source, tests and `docs/` (index: `docs/README.md`) as the source of truth. `docs/commons/` mirrors the backend contract byte-for-byte; never edit it independently.
- Preserve backend-owned lifecycle and state-machine behavior. Android owns native product/UX behavior.
- Prefer existing Kotlin, Compose, coordinator and repository patterns over new abstractions, and keep changes scoped to the requested Android task.
- Do not introduce behavior listed as deferred in `docs/technical-debt-frontend-mvp.md` or `docs/technical-debt-frontend-prod.md` unless explicitly requested.
- Do not change backend API paths from Android. Do not introduce Navigation Compose unless explicitly requested.
- Create work branches as scoped non-tracking branches: `git switch --no-track -c <prefix>/<task-name> origin/development` (`feature/`, `fix/`, `refactor/`, `chore/`, `docs/`, `test/`); never track or implement on `development`, `main` or `master`.
- Commit or push only when the task explicitly authorizes it. Never merge, open PRs, deploy or change infrastructure without explicit authorization for that action.
