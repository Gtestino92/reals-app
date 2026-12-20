# Android runtime-parity UX audit (review R7)

> **Audit record.** Scoped UX audit for ANDROID-RUNTIME-PARITY-01, review finding R7, on branch
> `refactor/android-runtime-parity` after `9f08f4c`. Expected behavior was compared with the pinned Web
> `docs/android-parity-matrix.md` and `docs/resume-glitch.md` at Web `5ffc110`. Only concrete, bounded defects were
> fixed; everything else is recorded as retained behavior or an open gap. Physical QA was not performed.

## Changes

| Surface | Finding | Change | Evidence |
| --- | --- | --- | --- |
| Home overview | While matchmaking is unavailable (interaction or visual-advancement limit), Home read errors, the retry action and local notices were not rendered at all. | They are rendered below the unavailable card. | Compile only (Compose UI, no UI test). |
| Activity | Dismissing a second chat from Activity showed neither its success notice nor its error there; the success notice appeared later on the overview. | Activity renders Home errors and notices; a local notice is retired when the Home surface changes. Errors stay, because they describe Home state that still needs recovery. | `HomeCoordinatorSnapshotTest` (surface change retires notice, keeps error). |
| Account | Password change and failed account deletion published the Ready state captured before the operation suspended, reverting Home updates installed meanwhile and able to reinstate a signed-out session. | The result is applied only to the latest Ready of the same owner, changing only account fields. | `RealsRootViewModelPasswordResetTest` (Home kept; signed-out session not resurrected). |
| Profile management | "Perfil actualizado." / "Filtros actualizados." and other profile feedback stayed on every later visit. | Reopening profile or search management clears profile feedback. | `RealsRootViewModelProfileRoutingTest`. |
| Login | Google sign-in showed two progress labels (primary button "Ingresando..." or "Creando cuenta..." and the Google button). | The primary button keeps its idle label while Google reports progress. | Compile only. |

### UX maintenance follow-up (`refactor/android-ux-maintenance`)

Compared with the same pinned Web `5ffc110` (`src/auth/AccountDeletionRecovery.tsx`, `src/auth/session.ts`,
`src/home/AccountSection.tsx`, `src/home/Home.tsx`).

| Surface | Finding | Change | Evidence |
| --- | --- | --- | --- |
| Deletion recovery | "Reactivar cuenta" and "Eliminar definitivamente ahora" stayed enabled after an `ACCOUNT_DELETION_FINALIZED` response; a late finalization result could sign out or restore recovery over a newer session. | Both writes are disabled and refused once the deletion is final ("Mantener eliminación" stays); finalization is bound to its authentication session, like reactivation. | `AccountDeletionRecoveryScreenTest`, `RealsRootViewModelPasswordResetTest`. |
| Account | The password dialog showed the previous attempt's error on reopening; "Contraseña actualizada." stayed until the next account operation. | Opening the dialog retires both (Web clears them on open); ignored while a change runs. | `RealsRootViewModelPasswordResetTest`. |
| Account | The recoverable deletion request was labeled "Eliminando..." on Home and legal requirements and "Programando eliminación..." on profile screens. | One label, "Programando eliminación...", on every surface. | `UiLabelsTest`. |
| Home | "Reintentar estado" cleared the error card when the retry started, so the block disappeared and reappeared on failure; the Search button read "Preparando búsqueda..." during any Home read. | The error and its disabled "Actualizando..." action stay until the retry resolves (also for queue recovery, and for a failed first load with no Home yet: the skeleton is only for a first load without an error); Search keeps "Buscar chat" (disabled) as on Web. | `HomeOwnershipReconciliationTest`, `HomeRulesTest`. |
| Notifications | Retrying a failed preferences load swapped the error for the loading skeleton and back. | The error stays with its retry disabled ("Actualizando...") until the retry resolves. | `NotificationPreferencesCoordinatorTest`, `NotificationSettingsPresentationTest`. |

## Retained behavior

- **Activity Back while Home loads.** The Activity Back buttons stay disabled during a foreground Home load. Since the
  R1a follow-up, a delayed Home result no longer reverts a surface switch, the system Back gesture or a profile
  management open/close: it installs only Home data onto the latest state, keeps newer same-owner changes and does not
  enter an engagement after the user navigated (covered by `HomeOwnershipReconciliationTest`).
- **Profile editor lock while photos reload.** The shared busy state includes photo loading because profile activation
  depends on photo metadata; separating the gates needs an activation-specific rule (open gap).
- **Home management lock while returning to Home.** Intentional: profile management is locked while the Home status
  check or reload decides whether the retained Home is current.
- **Two Back actions** on profile management and Activity (header and bottom button). Changing it is a visual
  redesign, outside this task.
- **Silent Home polling** never shows loading. A failed status read changes nothing; when the status proved Home stale
  and the snapshot then fails or does not settle, the confirmed Home stays visible with its error and "Reintentar
  estado", and Search stays blocked until a later read confirms Home. Returning from profile management reuses a
  verified Home after one status read.
- **Suspension retry, ban-appeal refresh and password-reset messages** keep their current presentation.

## Open gaps

- **Home return skeleton.** Returning to Home from chats, Scheduling or Visual approval rebuilds Ready with a loading
  Home. Fixing it needs a cross-screen Home retention decision.
- **Foreground loads used for automatic triggers.** The visual-advancement boundary and some notification opens use the
  blocking Home load (spinner and disabled actions), and a
  `SECOND_CHAT_STARTED` tap while Ready rebuilds Home with a full loader. Web reloads without visual reset. Changing these
  paths affects notification routing and automatic navigation and needs its own change with routing tests.
- **Notification preferences** show a loading state on every visit; Web retains the confirmed model per owner. See the
  design below; not implemented because it needs owner-bound state outside the screen.
- **Deletion recovery without a status read.** Web also blocks recovery writes after any uncertain write until the user
  runs "Consultar estado de la cuenta"; Android has no such read action, so only the terminal case is blocked.
- **Manual sign-in** replaces the form with the full-screen session loader, whereas Web keeps the login screen.

## Design: notification preferences retained per owner (not implemented)

Today `NotificationPreferencesCoordinator.close()` resets the state, so every visit starts with a loading skeleton and a
`GET /api/me/notification-preferences`. Retaining the confirmed model is a state-ownership change, not a screen fix:

- **Owner binding.** Keep the last confirmed `NotificationPreferences` in the coordinator (not in the screen state),
  keyed by `ProvisionedSession.authenticationSessionId` plus user id; drop it on sign-out, session replacement and
  account deletion. A mismatching key is a miss.
- **Display.** On open, a hit shows the retained model immediately with toggles disabled and revalidates with one GET
  (no skeleton); the GET result replaces it. A miss keeps today's loading path. Writes stay disabled until the
  revalidation confirms, so a toggle never builds on an unconfirmed model.
- **Writes after close.** A save that resolves after the screen closed must update the retained model on success and
  invalidate it on failure or uncertainty (network, 5xx, 408), instead of today's request-id drop. Reopening while a save
  is in flight keeps waiting for it before the GET (existing behavior).
- **Invalidation.** Retained data is advisory: every open still reads. No TTL is needed while every open revalidates.
- **Cost.** Same request count per visit; removes the skeleton. Tests: owner change drops the model, late save success
  and failure after close, reopen during a save, revalidation failure keeps the retained model with an error and toggles
  disabled.

## Validation still required

Physical QA on a device: Home with matchmaking unavailable plus a failed refresh, second-chat dismissal from Activity
(success and failure), password change while Home polls, profile and search management reopen after a save, and Google
sign-in labels. For the UX maintenance follow-up: a finalized-deletion response on the recovery screen, reopening the
password dialog after an error and after a success, the deletion label on Home, legal and profile screens, a failing
then succeeding Home retry, and a notification-preferences retry with a slow network.
