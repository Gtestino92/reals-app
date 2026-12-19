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
| Targeted chat audio renewal (`GET /api/chats/{chatId}/messages/{messageId}/audio-url`) | Not implemented: Android renews audio by re-reading history. Android does read `X-Reals-Counterpart-Audio-Access` on history (see [security.md](security.md#participant-chat-audio)). |
| Scheduling snapshot (`GET /api/connections/{connectionId}/scheduling-snapshot`, one transaction with `serverTime`) | Implemented (ANDROID-RUNTIME-PARITY-01 D): every scheduling refresh (open, silent refresh and post-mutation reconciliation) is one snapshot read instead of negotiation, proposals and availability reads. A failed snapshot installs nothing. `serverTime` drives the scheduling screen clock; see [scheduling authoritative clock](technical-debt-frontend-prod.md#14-scheduling-authoritative-clock). |
| Startup bootstrap (`GET /api/me/bootstrap`) | Implemented (ANDROID-RUNTIME-PARITY-01 B): session startup reads bootstrap instead of `GET /api/me`; its legal sample replaces the first legal status/document reads only; a null profile skips the owner profile read. Android still reads `GET /api/me/profile` when a profile exists because the session carries the full owner profile. Provisioning after `403 ACCESS_DENIED`, reactivation and the deletion-recovery `GET /api/me` path are unchanged. |
| Home snapshot (`GET /api/me/home/snapshot`) | Implemented (ANDROID-RUNTIME-PARITY-01 C): every full Home read uses the snapshot. The installed version is `statusBefore.version`, installed together with the Home; one follow-up snapshot is read when `reconciled = false` or the projected `nextRefreshAt` is due at the baseline `serverTime`. The earliest future boundary is remembered with the Home and compared with later status `serverTime`. The owner `profile` summary is not mapped (Android uses `home.profileStatus`). |
| Second-chat lifecycle B1 (expired mutual-completion requests are non-blocking, derived writability, Home reconciliation after terminal transitions) | INFERRED not adopted: `hasPendingCompletionOrInactivityRequest()` treats any `PENDING` request as active without comparing `expiresAt` with `serverTime`. The backend section is written as Web follow-ups; Android parity was not audited. |
| First-chat terminal precedence (ordinary exit actions return `CHAT_ABANDONED`/`CHAT_EXPIRED` once due) | UNVERIFIED: error codes are already mapped; no behavior audit was done. |
| Production photo minimum (prod defaults to 4 required photos, maximum stays 9) | UNVERIFIED: Android renders backend activation results; no audit of hardcoded copy. |
| Blocked-pair audio filtering in history and `409 USER_PAIR_BLOCKED` on stale pages | Partially implemented: `USER_PAIR_BLOCKED` and the audio-access header are handled; filtered pagination was not re-audited. |
| Phone verification (`/api/me/phone-verification/**`, Firebase and DEV Telegram attempts) and the required `phoneVerified` boolean on owner profile, bootstrap profile, first-chat partner, Home partner summaries and visual profile | Not implemented (out of scope for runtime parity). Android ignores unknown JSON keys (`AppContainer` `ignoreUnknownKeys = true`), so the new required field is tolerated without a DTO change. |
| Optional matchmaking preferences (`GET`/`PUT /api/me/matchmaking-preferences`, verified-phone ranking preference) | Not implemented. |
| Profile favorite song (`/api/me/profile/favorite-song`, `/search`, `/resolve`), `favoriteSong` on visual profile and First Chat | Not implemented: no endpoints or DTO fields; the fields are omitted/ignored. |

Implementing any of these is product/engineering work for a separate task with its own parity and mutation review.
