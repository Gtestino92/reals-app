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

### Remaining defects

- **Home second chat entry cutoff.** Fixed in ANDROID-HOME-RETENTION-01 (C).
- **Queue reconciliation lost across an engagement round trip.** Fixed in ANDROID-HOME-RETENTION-01 (A).

### Deferred architectural work

- Cross-screen Home retention: done (ANDROID-HOME-RETENTION-01 A).
- Reloads for automatic and notification triggers (`ReloadHome`, `SECOND_CHAT_STARTED`): done without visual reset
  (ANDROID-HOME-RETENTION-01 B); they remain authoritative foreground reads with actions disabled until confirmed.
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

## ANDROID-CHAT-PARITY-01 (`fix/android-chat-runtime-parity`)

Based on `development` at `cd9e0f0`; backend reference `cf91fad`, Web reference `5ffc110`.

| Component | Status |
| --- | --- |
| A. Second Chat lifecycle (B1) | Implemented: an expired `PENDING` mutual-completion request no longer blocks; writes (sends, reactions, failed-text retries) pause on due claims and inactivity (review C1). First Chat ordinary exit and Home after termination verified, unchanged. |
| B. Second Chat read efficiency | Implemented: validated status `chatMetadata` replaces the chat-detail read; one bounded detail read otherwise. Intervals unchanged. |
| C. Targeted audio URL renewal | Implemented, with generation-bound publication (review C2) and a receipt-based `429` embargo (review C3); see [security.md](security.md#participant-chat-audio). |
| D. UX parity | Implemented: server-authoritative remaining-audio notice (singular and plural; zero keeps the limit copy) and a final-ten-minute countdown. Refresh stability of header, composer, draft, scroll, selection and error, plus IME and landscape, inspected in code with no confirmed gap; device QA outstanding. |

| Flow | Before | After | Basis |
| --- | --- | --- | --- |
| Second Chat silent poll, joined and active | 3 GETs (status, chat detail, messages) | 2 GETs (status, messages) | Measured: `SecondChatCoordinatorTest` |
| Second Chat text send | send + status + chat detail + messages (4) | send + status + messages (3) | Measured: `SecondChatCoordinatorTest` |
| Second Chat audio send | same detail read after the post-send status | same change | INFERRED: same code path, not separately measured |
| Status without valid metadata (absent, inconsistent, entry, mutation responses) | one chat-detail GET | one chat-detail GET | Measured: `SecondChatCoordinatorTest` |
| Foreground Second Chat at the 2 s cadence | about 90 GETs/min | about 60 GETs/min | Estimated from the measured poll and the interval |
| Audio playback recovery | one full history GET (payload grows with history) | one audio-URL GET, no history read | Measured: `ChatHistoryOwnerAudioRenewalTest`, `RealsRootViewModelMediaAccessTest` |
| Concurrent recovery of one audio | one full history GET per caller | one shared audio-URL GET | Measured: `ChatHistoryOwnerAudioRenewalTest` |
| Recovery storm (many audios) | unbounded | at most 6 per rolling 60 s; none until `Retry-After` after `429`, counted from receipt | Measured: `ChatHistoryOwnerAudioRenewalTest` |

## ANDROID-HOME-RETENTION-01 (`refactor/android-home-retention`)

Based on `development` at `bf27b61`; Ops policy `0598252`, backend reference `cf91fad`, Web reference `5ffc110`.
Evidence labels as above.

| Component | Status |
| --- | --- |
| A. Home retention (Option A) | Implemented; see [as built](home-retention-proposal.md#as-built-android-home-retention-01). The retained Home is display-only, owner- and live-authentication-bound, shown with actions disabled until a confirmed snapshot read, and never routed from. The queue requirement is kept per owner independently of it. Review corrections H1–H3 below. |
| B. Home reconciliation paths | Ordinary returns, external-notification returns, `SECOND_CHAT_STARTED` (on Home, from engagements and pending after legal or session load), first chat and visual approval `ReloadHome` all go through `returnHome`, keeping caller message, surface and auto-entry intent. Mutation priority, operation generations, foreground polling gates, FCM handling, domain expiry and the status-first management return are unchanged. |
| C. Second Chat entry cutoff | Implemented (CONFIRMED against backend `cf91fad` `docs/commons/api.md`): unjoined (`PENDING`, `NO_SHOW`) participants lose entry when `serverTime >= entryClosesAt`, equality included; joined participants keep the conversation; read-only history is unaffected. Since review H4 the comparison uses the backend clock of the Home snapshot that produced the card (`statusBefore.serverTime`, stamped with the monotonic receipt time and carried with the Home data, including the retained Home), advanced by elapsed realtime; device wall-clock changes do not affect it. For an unjoined participant, a missing or malformed cutoff or clock never authorizes entry (the card stays visible with entry disabled); a missing or unknown attendance keeps the absolute-expiry behavior. For a known unjoined participant with a backend clock, the same estimated backend time also gates `availableAt` and the absolute expiry, so a fast or slow device clock neither opens entry early nor keeps it past expiry. Joined, unknown-attendance and clockless items and read-only windows keep the device clock (no broader clock change); the availability tick that refreshes the card still targets `availableAt` on the device clock, so a fast device re-evaluates at the regular tick or Home poll. |
| D1. Production photo-minimum copy | Audited, no defect: no hardcoded minimum; the maximum shown (9) matches backend. |
| D2. Filtered blocked-pair pagination | Audited, no defect (INFERRED from code and contract; not executed against a backend). |
| D3. Manual login loading and action state | Audited, no localized defect: every login action is disabled while a sign-in, sign-up, Google or reset request is busy (coordinator guard and UI), and the primary button shows progress. Keeping the form instead of the full-screen loader during backend bootstrap changes the session state machine; deferred (task 6). |

| Flow | Before | After | Basis |
| --- | --- | --- | --- |
| Return from first chat, second chat, scheduling or visual approval (retained ACTIVE Home) | skeleton; 1 snapshot GET + 2 affinity GETs (catalog, answers) when the Home screen re-entered | retained Home at once; 1 snapshot GET, 0 affinity GETs | Measured: `RealsRootViewModelHomeRetentionTest` (the affinity load is invoked as the Home screen effect does; the effect itself is INFERRED) |
| Return without a retained Home (cold, other owner, cleared) | skeleton; 1 snapshot + 2 affinity | unchanged | Measured: `RealsRootViewModelHomeRetentionTest` |
| `SECOND_CHAT_STARTED` opened on Home | full loader; 1 snapshot + 2 affinity | current Home stays; 1 snapshot, 0 affinity | Measured: `RealsRootViewModelHomeRetentionTest` |
| Return with an uncertain queue write recorded | 1 snapshot GET; requirement lost | 1 snapshot + 1 queue GET until confirmed; 1 snapshot afterwards | Measured: `HomeRetentionTest` (necessary reconciliation, not a regression) |
| Unsettled return read | 2 snapshot GETs | unchanged; retained Home kept, reconciliation required | Measured: `HomeRetentionTest` |
| Notification or retry during a return read | 2 snapshot GETs, older result discarded | unchanged (both reads necessary) | Measured: `HomeRetentionTest` |
| Silent poll during a return read | 0 | unchanged | Measured: `HomeRetentionTest` |

| Return while a queue write of the owner is outstanding (review H1) | 1 snapshot GET; the write's result discarded and membership settled on pre-write reads | 1 snapshot + 1 queue GET, kept unsettled (retry shown); when the write ends (unless definitely rejected) 1 snapshot + 1 queue GET recover it | Measured: `HomeRetentionTest` (race path only) |
| A queue write ends during the recovery reads | n/a | 2 snapshot + 2 queue GETs (one bounded follow-up sample) | Measured: `HomeRetentionTest` |
| Late definite rejection of a superseded write | n/a | 0 extra; the explicit retry reads 1 snapshot + 1 queue | Measured: `HomeRetentionTest` |
| Notification refresh on Home while an admission is outstanding | 1 snapshot GET; admission result discarded | 1 snapshot + 1 queue GET, then recovery when the POST ends | Measured: `HomeRetentionTest` |
| Old owner's write ending after a same-UID replacement | n/a | 0 extra for the new owner | Measured: `HomeRetentionTest` |

Polling intervals and normal-path requests are unchanged; requests were added only on queue-write race paths. The
entry cutoff clock adds no request (it reuses the snapshot's `statusBefore.serverTime`).

### Review corrections (H1–H4, independent review of `389a897`)

- **H1 queue writes.** Uncertainty is cleared only by a sample that follows every write of the owner, with no write
  started or ended during it; superseded writes record their own uncertainty when they end. See
  [as built](home-retention-proposal.md#as-built-android-home-retention-01).
- **H2 live authentication.** Return, capture, retained-queue recovery and superseded-write recovery check the live
  authentication session id directly; an obsolete invocation publishes nothing and leaves the live owner's retained
  state alone. Re-review of `4853574`: an obsolete return is rejected before it advances the shared operation
  generation (it can no longer stall a live owner's held read), and a queue recovery checks ownership before it
  publishes its loading state or reads.
- **H3 display-only Home.** Home-origin engagement actions are disabled in the UI and ignored by their handlers until a
  confirmed read, including after failed or unsettled reads; retry, navigation, notifications and confirmed routing
  are unchanged.
- **H4 entry cutoff clock.** Backend snapshot clock plus monotonic elapsed time (row C); since the re-review also for
  the `availableAt` and absolute-expiry gates of a known unjoined participant.
- **Test fixtures.** The shared root ViewModel test auth fake now reports the `TestDomain` session as the live
  authentication (as after a real load); before, it reported an unrelated id that the new direct check correctly
  treats as obsolete.

Remaining limitations: the retained Home can show a stale partner name or card during the read window (as on Web),
with engagement actions disabled; process death loses it (cold start reads); the entry-cutoff clock is the snapshot's
backend time plus elapsed realtime, so it is as old as the last confirmed read plus local elapsed time (it is not
resynchronized by status polls, and a device reboot cannot occur without process death); a known unjoined
participant's whole active window follows it, while joined and legacy items keep the device clock; an unjoined card with a
missing cutoff shows entry disabled until a Home with a cutoff arrives; Compose-level enabling of the cards is covered
by code review, not by UI tests (handlers are unit-tested). Physical QA was not performed.

## Next maintenance tasks

| # | Task | Dependencies | Estimate |
| --- | --- | --- | --- |
| 1 | Honor `entryClosesAt` on the Home second chat card for participants who have not joined (verify the Home clock source first). | done (ANDROID-HOME-RETENTION-01) | S |
| 2 | Implement Home retention Option A (no skeleton, queue reconciliation preserved, no affinity re-reads). | done (ANDROID-HOME-RETENTION-01) | M |
| 3 | Silent Home reconciliation for automatic and notification triggers, reusing the retained Home. | done (ANDROID-HOME-RETENTION-01) | M |
| 4 | Notification preferences retained per owner (advisory cache, revalidate on open, late saves after close). | owner approval | M |
| 5 | Close the UNVERIFIED contract audits: production photo-minimum copy, filtered blocked-pair pagination (first chat terminal precedence was verified in ANDROID-CHAT-PARITY-01). Findings first. | done, no defect (ANDROID-HOME-RETENTION-01 D) | M (S each) |
| 6 | Keep the login form busy during manual sign-in; restoration keeps its loader. Action state audited without defect; the remaining change is the session-loader transition. | runtime-parity session binding | S–M |
| 7 | Device QA pass for this branch, the runtime-parity branch and ANDROID-HOME-RETENTION-01 (list in the delivery report). | device access | S |

Web documentation corrections for the Web owner (not edited here): the matrix row stating the Android owner preview
is missing, and the counterpart-audio row, which overstates the Android gap (targeted audio-URL renewal is now
implemented on `fix/android-chat-runtime-parity`).
