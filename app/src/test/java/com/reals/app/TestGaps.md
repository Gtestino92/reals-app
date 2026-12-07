Known test gaps (reviewed against the test tree at `83e4ef7`):

- Direct Firebase SDK task execution inside `FirebaseAuthRepository` is not exercised by local JVM tests. Pure
  invalid-user/error-code classification, missing-user paths and root terminal-session routing are covered; real
  Firebase task behavior still requires a Firebase integration or instrumented layer.
- Compose UI rendering remains outside local JVM tests (there is no Robolectric or JVM Compose test setup). Targeted
  instrumented tests (mostly Compose) exist under `app/src/androidTest` for profile photo crop, grid, action progress
  and preprocessing; country selection; profile management parity, inline questions, resume lifecycle and public profile
  presentation; login auth mode; home account and delete-account sections; notification settings; scheduling
  responsive layout; visual-approval actions; and chat audio withdrawal. CI does not run instrumented tests, so they
  need a device or emulator. Broad end-to-end screen rendering remains incomplete, and physical-device large-font
  validation is still required for accessibility-sensitive layouts.

Closed since the previous review:

- `ProfileRepository.addMyProfilePhotoFile` and `replaceMyProfilePhotoFile` are now covered by JVM tests in
  `data/repository/ProfileRepositoryPhotoUploadTest.kt` through the injectable `ProfilePhotoUploadPreprocessor`
  (success, network and auth failure, caller-owned files and cancellation cleanup). The Android `Context`/`Uri`
  decoding behind the real preprocessor is covered only by the instrumented `ProfilePhotoPreprocessorTest`. The
  previously suggested `ProfilePhotoFileReader` extraction is superseded.
