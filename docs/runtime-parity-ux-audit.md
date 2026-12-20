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
  blocking Home load (spinner, disabled actions, search button labeled "Preparando búsqueda..."), and a
  `SECOND_CHAT_STARTED` tap while Ready rebuilds Home with a full loader. Web reloads without visual reset. Changing these
  paths affects notification routing and automatic navigation and needs its own change with routing tests.
- **Retry presentation.** A manual Home retry clears the error card until the read finishes, so the error block jumps.
- **Password dialog error** from a previous attempt reappears when the dialog is reopened, and "Contraseña actualizada."
  has no lifetime other than the next account operation. A fix needs a clear-feedback action plumbed to the dialog.
- **Notification preferences** show a loading state on every visit; Web retains the confirmed model per owner.
- **Account deletion labels** differ between Home account ("Eliminando...") and the deletion section
  ("Programando eliminación...").
- **Deletion recovery** keeps "Reactivar cuenta" enabled after a deletion-finalized error.
- **Manual sign-in** replaces the form with the full-screen session loader, whereas Web keeps the login screen.

## Validation still required

Physical QA on a device: Home with matchmaking unavailable plus a failed refresh, second-chat dismissal from Activity
(success and failure), password change while Home polls, profile and search management reopen after a save, and Google
sign-in labels.
