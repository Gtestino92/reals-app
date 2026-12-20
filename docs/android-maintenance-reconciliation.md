# Android parity reconciliation and maintenance backlog

> **Maintenance record.** Compares the Android implementation on `refactor/android-ux-maintenance` (stacked on
> `refactor/android-runtime-parity` at `4b3f107`) with the Web-maintained `docs/android-parity-matrix.md` and Web
> behavior at the pinned Web commit `5ffc110`. Evidence labels: CONFIRMED (read in code), INFERRED (follows from
> code, not executed), UNVERIFIED. No physical QA was performed; instrumented Compose tests were compiled, not run.

## Classification

### Completed runtime parity

- Startup bootstrap and session ownership bound to the authentication session (`SessionCoordinator`), including
  post-legal profile entry and FCM registration.
- Home snapshot with status-first polling, remembered boundaries, reconciliation flags and owner validation
  (`HomeCoordinator`, `HomeReconciliation`); one shared engagement gate (R1b/R2b).
- Queue admission and leave with uncertain outcomes reconciled against Home and the queue.
- Profile-management return reusing a verified Home after one status read.
- Scheduling snapshot reads with deduplicated refreshes, mutation priority and screen-instance ownership.
- Deletion reactivation and finalization bound to their authentication session.

### Completed UX parity

- Deletion recovery terminal state, password dialog feedback lifetime, one deletion label, Home retry keeping its
  error, Search label, notification-preferences retry (`runtime-parity-ux-audit.md`).
- Owner profile preview exists on Android (`OwnerProfilePreview*`); the Web matrix still lists it as missing (stale
  Web row; detailed parity UNVERIFIED).

### Intentional platform differences

- Android is the reference for the first chat 2 s poll, push preferences, start/stop audio recording, second chat
  phone links, scheduling slot wheels and the 30-day deletion fallback copy (recorded as exceptions on Web).
- Search location accuracy 1 km on Android vs 5 km on Web: no recorded product decision (owner decision).
- Photo cache key without the URL query string (INFERRED safe: explicit eviction on replacement; UNVERIFIED whether
  the backend ever reuses a photo id for new content).

### Remaining defects (candidates, not fixed)

- **Second chat expired mutual-completion request.** `SecondChatCoordinator.hasPendingCompletionOrInactivityRequest`
  checks only `status == PENDING`, without `expiresAt` against the status `serverTime`; the contract
  (`docs/commons/api.md`) says expired pending requests stop blocking. CONFIRMED in code; user impact INFERRED,
  depends on whether the backend still returns an expired request as `PENDING` with permissive `can*` flags.
- **Home second chat entry cutoff.** The Home card uses absolute expiry only; `entryClosesAt` is mapped but unused on
  Home, so "Entrar" may be offered to a participant who has not joined after the entry cutoff (backend rejects).
  INFERRED; the chat screen itself honors the cutoff.
- **Queue reconciliation lost across an engagement round trip.** `returnHome` builds a new Home with
  `homeReconcile = None` (CONFIRMED). Addressed by the retention proposal.

### Deferred architectural work

- Cross-screen Home retention (`home-retention-proposal.md`, recommended Option A).
- Silent reloads for automatic and notification triggers (`ReloadHome`, `SECOND_CHAT_STARTED`).
- Notification preferences retained per owner (design in `runtime-parity-ux-audit.md`).
- Manual sign-in keeping the login form instead of the full-screen loader.
- Deletion recovery "Consultar estado" read and uncertainty gate (adds a user action: owner decision).
- Profile editor lock while photos reload (needs an activation-specific rule).

### Missing product features (listed only, not proposed)

Phone verification and Telegram, verified-phone matchmaking preference, shared contacts, favorite song and music,
clickable links and YouTube, hold-to-record, Google Calendar.

## Runtime request changes on this branch

**Measured** rows count requests recorded by `FakeRealsApi` (or the fake loader) in deterministic unit tests.
**Estimated** rows are derived from loop intervals and the reads each tick dispatches; they were not measured on a
device or against a backend.

| Flow | Before | After | Basis |
| --- | --- | --- | --- |
| Pending surface, repeated Home installs with the same visual reviews | one visual-profile GET per review on every install (2 reviews, 2 syncs: 4) | one per review per Pending visit (2 reviews, 2 syncs: 2); retried after a failed read or image | Measured: `PendingVisualReviewPhotoPrefetcherTest` |
| Closing a first chat during a silent refresh | the remaining sequential chat reads still sent, result discarded | 0 chat reads after close | Measured: `RealsRootViewModelPollingGuardTest` (first chat; second chat uses the same change, not separately tested) |
| Home near a second chat | regular 5 s poll plus the availability clock poll: about 24 silent polls/min | about 12/min plus one at each availability boundary | Estimated from intervals; the tick planner (when it polls) is unit-tested in `HomeRulesTest` |
| App in background on Home, search, scheduling or chats | periodic polling continued (about 12 Home polls/min; chats every 2 s, each dispatching several reads) | no periodic dispatch while stopped; one read on return (chats: existing ON_RESUME refresh) | Estimated from intervals; dispatch suppression, return read and rapid transitions are unit-tested on the shared helper (`ForegroundPollingTest`); real background behavior needs device QA |
| Manual scheduling read during a failed manual block | read erased the block error | error kept | No request change; `RealsRootViewModelPollingGuardTest` |

Each silent Home poll sends one status GET and a snapshot GET only when the status requires it, so poll counts are an
upper bound on snapshot reads, not a measurement of them.

Examined and kept: scheduling read after a mutation (the mutation response is only an acknowledgment), photo reads on
profile-management open (moderation freshness), countries re-read after Home rebuilds (Web reads more), legal
document reads (only when unsatisfied), push-token PUT per session load (idempotent repair). Chat cadence (2 s on
Android vs 5 s and 2.5 s on Web) is a product decision.

## Next maintenance tasks

| # | Task | Dependencies | Estimate |
| --- | --- | --- | --- |
| 1 | Confirm the backend payload for an expired mutual-completion request; if confirmed, ignore expired requests using `expiresAt` vs status `serverTime`, keeping `can*` flags authoritative. | none | S |
| 2 | Honor `entryClosesAt` on the Home second chat card for participants who have not joined (verify the Home clock source first). | none | S |
| 3 | Implement Home retention Option A (no skeleton, queue reconciliation preserved, no affinity re-reads). | owner approval; runtime-parity branch merged | M |
| 4 | Silent Home reconciliation for automatic and notification triggers, reusing the retained Home. | task 3 | M |
| 5 | Notification preferences retained per owner (advisory cache, revalidate on open, late saves after close). | owner approval | M |
| 6 | Close the UNVERIFIED contract audits: first chat terminal precedence, production photo-minimum copy, filtered blocked-pair pagination. Findings first. | none | M (S each) |
| 7 | Keep the login form busy during manual sign-in; restoration keeps its loader. | runtime-parity session binding | S–M |
| 8 | Device QA pass for this branch and the runtime-parity branch (list in the delivery report). | device access | S |

Web documentation corrections for the Web owner (not edited here): the matrix row stating the Android owner preview
is missing, and the counterpart-audio row, which overstates the Android gap (only targeted audio-URL renewal is
missing).
