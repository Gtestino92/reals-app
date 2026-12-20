# Proposal: retain the confirmed Home across engagement screens

> **Status: proposal, not implemented.** Needs owner approval before implementation. Written on
> `refactor/android-ux-maintenance` (stacked on `refactor/android-runtime-parity` at `4b3f107`). Web reference: pinned
> Web `5ffc110`. Evidence labels: CONFIRMED (read in code), INFERRED (follows from code, not executed), UNVERIFIED.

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

## Migration risks

- A stale partner name or engagement card is visible during the read window (same as Web).
- Capturing at every `open*` path must not miss one; a missed path degrades to today's skeleton, not to a wrong Home.
- The retained group must not include sub-states with their own writes (profile, notification preferences), or a late
  write could be resurrected.
