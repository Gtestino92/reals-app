# Backend Contract Notes (Android-owned)

`docs/commons/` is a byte-for-byte mirror of `reals-backend/docs/commons` and must not be edited in this repository.
This file holds Android-owned notes about that contract: Android product guidance that previously lived only in the
Android copy of the shared docs, and the list of backend contract changes Android has not adopted yet.

Snapshot: backend `cf91fadf9a6ad52bda0e43e7cd396a38e28fbd44`, Android `ede7e793fb09a2fd5205fe6554406897ae32a5d7`
(mirror refreshed by ANDROID-RUNTIME-PARITY-01; the historical sections below still cite `b7c359d` where relevant).
Refresh this file whenever the mirror is updated.

## Android-only material moved out of the shared docs

The previous Android copies of `docs/commons/*` were compared against backend `b7c359d`. Almost every difference was an
older backend contract version (the backend has since reworded or replaced it). The exceptions below were written by
Android commit `dc7bfef` (profile management parity with Web) and never existed in the backend docs. The original
text is preserved at
[docs/commons/user-flow.md@83e4ef7](https://github.com/Gtestino92/reals-app/blob/83e4ef7fdf9a3cbe8ad38ed56b321b00047923d1/docs/commons/user-flow.md)
and
[docs/commons/api.md@83e4ef7](https://github.com/Gtestino92/reals-app/blob/83e4ef7fdf9a3cbe8ad38ed56b321b00047923d1/docs/commons/api.md).

### Profile management, owner preview and public location (client behavior)

These rules describe the current Android (and Web) client behavior. They are not backend contract.

- Profile management shows answered questions and the ordered public selection together. Existing answers are edited
  inside their question cards; canceling an edit discards only that local draft and does not write. Unanswered
  questions have a separate screen. Public selection changes require an explicit save.
- Owners of `ACTIVE` and `DRAFT` profiles can open a read-only preview from the end of profile management. It shows
  confirmed public details, approved photos and up to three current selected public answers in saved order. Unsaved
  edits, private affinity answers, search preferences and personal match messages are excluded. Previewing a draft
  does not activate it. Returning preserves the owner's forms.
- Public profiles display declared city and a Spanish country name below identity when available. This is not
  verified residence, search location or exact distance.

### Visual-profile location fields (superseded wording)

Android's copy described `city`/`countryCode` on `GET /api/matches/{matchId}/visual-profile` as additive fields that
clients tolerate when absent. Backend `b7c359d` documents them as required in the response. Android still maps them
as nullable (`VisualReviewDto`) for compatibility with older responses; that tolerance is Android client policy, not
contract.

## Contract changes not yet implemented in Android

Status as of the snapshot above, from a read-only comparison of the backend docs with `RealsApi.kt` and related
source. Nothing below was implemented, and Retrofit endpoints were not changed. Items marked INFERRED were not traced
through every call site.

| Backend change | Android status |
| --- | --- |
| Administrative authentication (`/api/admin-auth/status`, `verify`, `revoke`; Google + TOTP grants, `X-Reals-Admin-Grant`, Web App Check) | Not applicable: Android exposes no admin surface. |
| Voluntary shared contacts (`/api/me/shared-contacts/**`, `X-Contact-Revision`, `sharedContactRange` on first-chat detail) | Not implemented: no endpoints or DTO field. |
| Targeted chat audio renewal (`GET /api/chats/{chatId}/messages/{messageId}/audio-url`) | Implemented (ANDROID-CHAT-PARITY-01 C): playback recovery renews one displayed row through `ChatHistoryOwner` and never re-reads history. Bounds, identity checks and access rules are in [security.md](security.md#participant-chat-audio). |
| Second-chat status `chatMetadata` | Implemented (ANDROID-CHAT-PARITY-01 B): a status read whose `chatMetadata` matches the installed chat (identity, match, connection, type, status, deadlines; no end fields while open) replaces the chat-detail read. Missing or inconsistent metadata, entry and mutation responses (which carry none) keep exactly one `GET /api/chats/{chatId}`. |
| Scheduling snapshot (`GET /api/connections/{connectionId}/scheduling-snapshot`, one transaction with `serverTime`) | Implemented (ANDROID-RUNTIME-PARITY-01 D, corrected for review R4/R5): every scheduling read (open, silent and manual refresh, post-mutation reconciliation) is one snapshot read. Negotiation, proposals, availability and the server clock are installed together only after the snapshot is validated for the open screen: same connection and match, caller is a participant, parseable `serverTime` equal to the availability clock, `SCHEDULING_PENDING` with null negotiation/availability and no proposals, and later states (including closed) with a negotiation of this connection and proposals of this connection from the current or earlier rounds. A failed read keeps the previous tuple unchanged; an invalid snapshot also keeps it and marks the screen as requiring reconciliation. Submit/accept/reject responses are only acknowledgments: the screen shows the following validated snapshot; if that read fails, the previous tuple stays, the acknowledgment is reported without claiming the new state, and scheduling actions stay disabled until a snapshot read succeeds. Writes are never retried. Reads and writes are bound to the open screen, connection and authenticated owner; a mutation supersedes earlier reads. While the initial read of a screen is in flight, a manual or silent refresh sends no second read (the initial read is that refresh), so the two cannot install out of order. See [scheduling authoritative clock](technical-debt-frontend-prod.md#14-scheduling-authoritative-clock). |
| Startup bootstrap (`GET /api/me/bootstrap`) | Implemented (ANDROID-RUNTIME-PARITY-01 B, corrected for review R6): session startup reads bootstrap instead of `GET /api/me`; its legal sample replaces the first legal status/document reads only; a null profile skips the owner profile read. Android still reads `GET /api/me/profile` when a profile exists because the session carries the full owner profile. The bootstrap profile summary must belong to the returned account and have the same id as the full owner profile (a status change or deletion between the two reads is accepted as a transition); otherwise startup fails with a retryable error and does not sign out. The whole load is bound to the authentication session that started it (a same-UID fresh login is a new session): obsolete results, including terminal auth failures, pending deletion and legal reads, are dropped without changing or signing out the newer session, and an obsolete identity is never provisioned. The binding continues through post-legal profile entry (DRAFT Home and photo reads, their pending state, the deletion route), the preloaded or loaded Home and its routing, and the asynchronous FCM token registration, which registers nothing once the session's authentication was replaced. Provisioning after `403 ACCESS_DENIED`, reactivation and the deletion-recovery `GET /api/me` path are otherwise unchanged. |
| Home snapshot (`GET /api/me/home/snapshot`) | Implemented (ANDROID-RUNTIME-PARITY-01 C, corrected for review R1–R3): every full Home read uses the snapshot, with at most two attempts. A snapshot is accepted only when it is reconciled and its baseline `nextRefreshAt` is not already due; a second unsettled snapshot is a failed read, not a confirmed Home. The owner `profile` summary is validated against the session (user, profile id and the Home `profileStatus`; no profile only when the session has none); a mismatch is a failed read without retry. The installed version is `statusBefore.version`, installed together with the Home, and the earliest future boundary is remembered with it. A failed read keeps the last confirmed Home of the same owner and requires reconciliation; Search and automatic engagement navigation stay blocked until a confirmed Home is installed. Status polling only decides whether to read the snapshot; it never confirms Home by itself, and an unknown installed version forces a snapshot read. When a status sample required the snapshot and it failed or did not settle, Home is marked as requiring reconciliation and the advertised boundary is kept, so a later clean status (for example, after another client consumed the marker) still reads the snapshot. A follow-up snapshot read is sent only while the caller still owns the result. A Home result is installed onto the latest same-owner state (newer navigation and unrelated state kept) and never enters an engagement (a pending first chat included) while Home or queue reconciliation remains, after the user navigated during the read (foreground or silent) or while a cancellation is pending; a cancellation belongs to its admission and has no effect once a newer Home operation started. Queue admission or leave results that are not a definite rejection (network, 5xx, 408) are uncertain and are reconciled with the snapshot and `GET /api/matchmaking/queue`; Home and queue must agree before installation, and nothing is replayed automatically. An in-flight admission is never cancelled: a cancel tap is applied after the write resolves, by leaving and reconciling. |
| Second-chat lifecycle B1 (expired mutual-completion requests are non-blocking, derived writability, Home reconciliation after terminal transitions) | Implemented (ANDROID-CHAT-PARITY-01 A): a `PENDING` mutual-completion request with `expiresAt <= serverTime` at receipt neither blocks nor is actionable; the `can*` flags and cooldown stay authoritative. Ordinary writes (text and audio sends, reactions, failed-text retries) and resolution actions pause (status polling continues) while a pending inactivity or no-show claim has elapsed or automatic inactivity is due, deadline equality included, until the backend persists the outcome. A lifecycle `409` on a write reconciles through the guarded silent status refresh. Terminal 200 responses install the returned status. Home after termination is unchanged (local absolute expiry returns Home, matching Web). |
| First-chat terminal precedence (ordinary exit actions return `CHAT_ABANDONED`/`CHAT_EXPIRED` once due) | Verified, no change (ANDROID-CHAT-PARITY-01 A): the `409` is not replayed; the chat routes Home and hides that match. |
| Production photo minimum (prod defaults to 4 required photos, maximum stays 9) | Audited, no change (ANDROID-HOME-RETENTION-01 D): no user-visible copy hardcodes a minimum; activation errors (`PROFILE_PHOTOS_REQUIRED`, person and full-body requirements) use count-free copy, and the only count shown is the maximum ("N de 9 fotos"), which matches backend `cf91fad`. |
| Blocked-pair audio filtering in history and `409 USER_PAIR_BLOCKED` on stale pages | Implemented; pagination audited, no change (ANDROID-HOME-RETENTION-01 D): incremental reads use the last local message as cursor, which the contract keeps valid when that message is now hidden; pages are merged by id (`appendUnique`), so filtered gaps are tolerated; one page is read per refresh and the next refresh continues from the new cursor. A stale-page `409` restricts counterpart audio and schedules the normal guarded history refresh. |
| Home second-chat entry cutoff (`secondChat.entryClosesAt`, `myAttendanceStatus`) | Implemented (ANDROID-HOME-RETENTION-01 C, corrected for review H4): for a `PENDING` or `NO_SHOW` attendance, Home stops offering entry when `serverTime >= entryClosesAt` (equality closes) and shows the card as expired, as backend `SECOND_CHAT_EXPIRED` would. `serverTime` is the snapshot's `statusBefore.serverTime`, stamped with the monotonic receipt time and advanced by elapsed realtime; no request is added. For such an attendance, a missing or malformed `entryClosesAt` or server time never authorizes entry (entry disabled, card kept). Joined participants (`ON_TIME`, `LATE`) keep the conversation until the absolute expiry; a missing or unknown attendance keeps the absolute-expiry behavior. The chat screen and the backend still enforce the cutoff. |
| Phone verification (`/api/me/phone-verification/**`, Firebase and DEV Telegram attempts) and the required `phoneVerified` boolean on owner profile, bootstrap profile, first-chat partner, Home partner summaries and visual profile | Not implemented (out of scope for runtime parity). Android ignores unknown JSON keys (`AppContainer` `ignoreUnknownKeys = true`), so the new required field is tolerated without a DTO change. |
| Optional matchmaking preferences (`GET`/`PUT /api/me/matchmaking-preferences`, verified-phone ranking preference) | Not implemented. |
| Profile favorite song (`/api/me/profile/favorite-song`, `/search`, `/resolve`), `favoriteSong` on visual profile and First Chat | Not implemented: no endpoints or DTO fields; the fields are omitted/ignored. |

Implementing any of these is product/engineering work for a separate task with its own parity and mutation review.
