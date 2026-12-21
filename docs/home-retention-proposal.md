# Proposal: retain the confirmed Home across engagement screens

> **Status: Option A implemented in ANDROID-HOME-RETENTION-01** (`refactor/android-home-retention`, based on
> `development` at `bf27b61`); see [As built](#as-built-android-home-retention-01). The analysis below was written on
> `refactor/android-ux-maintenance` (stacked on `refactor/android-runtime-parity` at `4b3f107`) and is kept as the
> decision record. Web reference: pinned Web `5ffc110`. Evidence labels: CONFIRMED (read in code), INFERRED (follows
> from code, not executed), UNVERIFIED.

## Problem

Returning to Home from First Chat, Second Chat, Scheduling or Visual approval shows the Home skeleton instead of the last
confirmed Home (open gap in `runtime-parity-ux-audit.md`).

- CONFIRMED: `FirstChat`, `SecondChat`, `VisualApproval` and `Scheduling` root states carry only the session (plus a
  return surface for Visual approval and Scheduling); the `Ready` state, and with it the Home, is discarded on entry
  (`RealsRootUiState.kt`).
- CONFIRMED: every return goes through `HomeCoordinator.returnHome`, which builds a new `Ready` with an empty
  `HomeUiState(homeLoading = true)`; the screen shows the skeleton while `screenModel == null && homeLoading`
  (`MatchmakingHomeScreen.kt`). Callers: close actions, system Back, expiry, action results, pair-blocked reroute,
  external notification returns.
- CONFIRMED (correctness, not only UX): the new `HomeUiState` starts with `homeReconcile = None` and no local
  `matchmakingBlockedReason`, so an uncertain queue write (`HomeReconcileNeed.Queue`) recorded before opening a chat
  is forgotten after the round trip; the next confirmed Home read unblocks Search without the queue check.
- INFERRED: the new `Ready` also drops `affinityHomeSummary`, so `LaunchedEffect(profile.id)` reloads the affinity
  summary (catalog and answers) on each return: at least three GETs per return, one of them the Home snapshot.

Web (CONFIRMED in `src/home/Home.tsx`, `src/home/useHome.ts`): the Home overview stays mounted but hidden under
engagement screens, keyed by account and profile; a return from chat, scheduling or visual review forces a full read
while the retained model stays visible; status-first reuse is limited to management and affinity returns without
pending actions or next steps; a return read never auto-opens a first chat.

## Option A (recommended): coordinator-owned retained snapshot

`HomeCoordinator` keeps one retained Home, captured when a `Ready` is replaced by an engagement state and refreshed on
every confirmed install (`readyWithHomeSuccess`).

- **Ownership.** Key: `ProvisionedSession.profileOwnerKey()` (authentication session, user, profile). Valid only while
  `isSessionCurrent(session)` holds and the key matches the returning session. Do not rely on
  `SessionCoordinator.isLoadedSessionCurrent` alone: it is permissive for sessions it never saw (INFERRED: copies
  such as `withProfileStatusFrom` are unknown to it), so compare the live `authenticationSessionId()` explicitly.
- **Content.** The Home data group only: `homeState`, `homeStatusVersion`, `homeRefreshBoundary`, `homeReconcile`,
  `matchmakingBlockedReason`, plus `affinityHomeSummary`. Not retained: messages, errors, search phase, loading flags,
  account/notification/profile sub-states. The screen model is rebuilt with the current locally hidden sets so a
  first chat or visual review hidden while away does not reappear.
- **Return.** `returnHome` installs the retained Home with `homeLoading = true` (Search, silent polling and
  management stay blocked by the existing gates) and runs the normal full read (Web parity). Status-first reuse stays
  limited to today's profile-management rule. Profile-status routing still runs only after a confirmed read.
- **Queue reconciliation is kept independently of the display snapshot.** A per-owner "queue reconciliation required"
  marker is recorded whenever a `Ready` with `HomeReconcileNeed.Queue` is replaced, even when no displayable Home
  exists (for example after a failed first load), and is cleared only by a confirmed queue recovery or an owner
  change. `returnHome` consults the marker first and routes the return through `recoverQueueAndHome`; a missing,
  invalid or evicted display snapshot never drops the queue requirement.
- **Routing.** `autoNavigateEngagements = false` is not sufficient: `HomeRouter.resolve` opens a pending first chat
  regardless of it. The retained snapshot is display-only and must never be passed to `routeFromHomeScreenModel` or
  any other routing path; only the confirmed return read may route, through the shared engagement gate (no automatic
  entry while Home or Queue reconciliation remains, after navigation or with a pending cancellation). Whether a
  confirmed return read may still open a pending first chat (Android does today; Web does not during a return read)
  is a product decision to settle before implementation.
- **Lifetime and invalidation.** Cleared on sign-out, terminal authentication failure, account deletion, ban or
  suspension, session replacement and owner change; replaced by every confirmed install; marked `Home` reconcile by a
  failed read (as today). No TTL: every return revalidates. Process death loses it (acceptable: cold start reads).
- **Notifications.** External-notification returns and `SECOND_CHAT_STARTED` use the same `returnHome`, so they get
  the retained Home; the separate `ReloadHome` and pending second-chat paths should call it too (follow-up item
  "foreground loads for automatic triggers").
- **Mutation priority and stale responses.** Unchanged: the return read is a `HomeOperation`; a newer operation, a
  navigation or an owner change supersedes it; the retained snapshot is only a display seed and never overwrites a
  newer install.
- **Expected effect.** No skeleton on any return. Snapshot reads unchanged (one per return, two if unsettled).
  Affinity summary reads drop from two to zero per return (INFERRED). Perceived latency: Home content is immediate;
  only the loading indicator waits for the read.
- **Touch points.** `HomeCoordinator` (`returnHome`, `readyWithHomeSuccess`, the reload paths), the four `open*`
  functions in `RealsRootViewModel` (capture), sign-out and terminal paths (clear). Estimate: M (2–3 days including
  tests).

## Option B: keep `Ready` alive under engagement screens

Store the `Ready` behind each engagement state (or keep a root back stack) and render the engagement on top.

- Closer to Web's mounted-but-hidden structure and would also retain profile, account and notification sub-states.
- Touches every consumer that assumes `Ready` is the foreground state (about 177 references across 14 files): silent
  polling and `HomeOperation.mergedOnto` assume a foreground `Ready`; `cancelForSessionReplacement` fires when the
  state is not `Ready`; legal resume and `RealsApp` routing; hidden sub-handlers would need suspension while covered
  (Web suspends hidden readers).
- Higher race risk (hidden handlers publishing while a chat is in front) and a large migration surface. Estimate: L
  (1–2 weeks with tests). Revisit only if a broader navigation decision (for example Navigation Compose) is taken.

## Recommendation

Implement Option A after the runtime-parity branch is reviewed and merged. It delivers Web's observable behavior (no
skeleton, mandatory revalidation, no auto-entry from the retained model), fixes the forgotten queue reconciliation, and
stays inside `HomeCoordinator` ownership rules that already exist.

## Required regression tests

- Return shows the retained Home with `homeLoading` and the snapshot then replaces it; per-path request counts
  (snapshot 1, affinity 0).
- A failed return read keeps the retained Home and requires `Home` reconciliation.
- `Queue` reconciliation survives a chat round trip and the return runs queue recovery, also when no display snapshot
  was retained.
- The retained snapshot with a pending first chat installs without routing (no `onOpenFirstChat`), whatever
  `autoNavigateEngagements` is.
- A first chat or visual review hidden locally while away is not shown or entered from the retained model; no
  engagement routing from it.
- Owner change, sign-out or re-login while away drops the retained Home; a late return read after another navigation
  does nothing.
- External-notification and `SECOND_CHAT_STARTED` returns use the retained Home.
- A DRAFT transition while away still reroutes after the confirmed read.

## As built (ANDROID-HOME-RETENTION-01)

Option A, with these decisions and refinements (CONFIRMED in code and covered by `HomeRetentionTest` and
`RealsRootViewModelHomeRetentionTest`):

- **Routing decision (owner).** The retained Home never routes. A confirmed return read keeps today's Android routing
  through the shared engagement gate, including opening a pending first chat.
- **Capture.** The public `openFirstChat`, `openSecondChat`, `openVisualApproval`, `openScheduling` and
  `openConnectionPartnerProfile` capture the current Ready. A confirmed read that enters an engagement captures its
  confirmed Ready first. `returnHome` captures a same-owner Ready it replaces (for example, `SECOND_CHAT_STARTED` opened
  on Home). Every confirmed install refreshes the capture, so a return from a screen not entered from Home (activation,
  pending engagement) never shows an older Home.
- **Validity.** Same `ProfileOwnerKey` (authentication session, user, profile), `isSessionCurrent`, and the live
  authentication session id (`SessionCoordinator.liveAuthenticationSessionId`) equal to the session's. A null or
  different live id never reuses it. Since review H2, the live id is also checked directly (not through the permissive
  `isLoadedSessionCurrent`) by: the capture (`retainHomeFrom`, before it records or drops anything), the return
  operation and its queue recovery (every publication after each suspension), loads that consume the retained queue
  requirement, and the recovery of a superseded queue write. An obsolete return publishes nothing and never reads or
  drops the live owner's retained Home or queue requirement; it is rejected before it starts a Home operation, so it
  never supersedes a live owner's read in flight. A queue recovery superseded before its coroutine runs publishes no
  loading state and sends no read.
- **Content.** Home, version and boundary (one value), whether a full read was still required, the local Search blocker
  and an affinity summary that is complete for the owner's profile. An affinity summary is not retained while a
  questionnaire write is in flight; an incomplete one keeps the previous complete summary of the same owner.
- **Queue requirement.** Recorded for the owner when the captured Ready requires queue reconciliation, also without a
  displayable Home. Every `loadHomeForReady` for that owner (returns, engagement `ReloadHome`, pending
  `SECOND_CHAT_STARTED`, notification refreshes, post-legal entry) runs queue recovery instead of a plain read while
  the requirement is recorded or a queue write of that owner is outstanding; nothing is replayed.
- **Queue writes (review H1).** Admission, leave and automatic re-entry writes are tracked per owner (outstanding count
  and the sequence of their last start or completion). A queue recovery settles membership, and clears the requirement,
  only from a sample taken with no write of that owner outstanding and none started or ended during it. Reads that
  overlap a write keep the last confirmed Home with queue reconciliation required (Search and engagement actions
  blocked, error with retry); if the write ended during the reads, one more sample is taken. A write whose operation
  was superseded (navigation or a newer Home operation) records the requirement for its owner when it ends, unless it
  was definitely rejected (4xx other than 408, auth), and only while that owner's authentication is live; an idle
  Home of that owner then recovers queue and Home once. A replaced owner is never marked or recovered.
- **Callers.** `FirstChatActionResult.ReloadHome`, `VisualApprovalFlowResult.ReloadHome` and the pending
  `SECOND_CHAT_STARTED` open use `returnHome`, keeping their message, surface and `autoNavigateEngagements`. The first
  chat reload drops the retained local Search blocker, as before.
- **Invalidation.** Sign-out, terminal authentication failure and account restriction clear it at once; a published
  `Login`, `AccountSuspended`, `PermanentBanAppeal`, `AccountDeletionPending`, `AccountDeletionScheduled` or
  `MissingFirebase` state clears it as well. Process death loses it.
- **Display-only until confirmed (review H3).** Home-origin engagement actions (first and second chat entry, visual
  review, scheduling, partner profile, second chat dismissal) are disabled in the UI and ignored by their root
  handlers while a Home read is in flight or reconciliation is required (`HomeUiState.allowsEngagementActions`),
  including after a failed or unsettled return read. "Reintentar estado" (now also on Activity, with the error),
  Activity and Back navigation, notification entry, confirmed routing and chat safety controls stay available. Search
  was already gated. Leaving the queue (cancel search) stays available as a safe exit: it is reconciled and never
  replayed.
- **Overlaps.** No new deduplication was added: a read started after an event (notification, manual retry) is
  necessary, and the older result is rejected by the Home operation generation. Silent polls stay suppressed while the
  return read is in flight.

## Migration risks

- A stale partner name or engagement card is visible during the read window (same as Web).
- Capturing at every `open*` path must not miss one; a missed path degrades to today's skeleton, not to a wrong Home.
- The retained group must not include sub-states with their own writes (profile, notification preferences), or a late
  write could be resurrected.
