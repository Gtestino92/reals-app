# Frontend Infrastructure

## What This Repo Builds

This repository is the Android frontend. It does not run as a long-lived Docker service in production. The deployable artifact is an APK/AAB produced by Gradle and later distributed through an Android channel.

The Docker image in this repo is a reproducible build environment. It builds the local debug APK and stores it inside the image at:

```text
/workspace/app/build/outputs/apk/local/debug/
```

## Build Variants

The app has one flavor dimension, `environment`:

| Flavor | Application ID | App label | API URL | Cleartext HTTP |
| --- | --- | --- | --- | --- |
| `local` | `com.reals.app.local` | `Reals Local` | Defaults to `http://127.0.0.1:8080/`. | Only local hosts allowed. |
| `dev` | `com.reals.app.dev` | `Reals Dev` | No usable default (placeholder rejected); must be configured to a real HTTPS host. | no |
| `prod` | `com.reals.app` | `Reals` | Defaults to `https://reals-api.duckdns.org/`. | no |

The Android namespace remains `com.reals.app`; do not rename Kotlin packages to match flavor application IDs.

The URL is compiled into `BuildConfig.REALS_BASE_URL`. Override defaults with Gradle properties or environment variables:

| Flavor | Gradle property | Environment variable |
| --- | --- | --- |
| `local` | `realsLocalBaseUrl` | `REALS_LOCAL_BASE_URL` |
| `dev` | `realsDevBaseUrl` | `REALS_DEV_BASE_URL` |
| `prod` | `realsProdBaseUrl` | `REALS_PROD_BASE_URL` |

The Gradle property wins over the environment variable, which wins over the default. The current shared DEV backend is
the Railway deployment `https://reals-backend-dev.up.railway.app`; it is not committed to Gradle and must be supplied
with a trailing `/`. `.example.*` hosts are rejected by build-time validation, so do not use them in commands. Full URL
rules are in [local-development.md](local-development.md#flavors).

Example:

```bash
./gradlew :app:assembleDevDebug -PrealsDevBaseUrl=https://reals-backend-dev.up.railway.app/
```

## Local Build

```bash
./gradlew --daemon --configuration-cache --build-cache --console=plain :app:compileLocalDebugKotlin
./gradlew --daemon --configuration-cache --build-cache --console=plain :app:assembleLocalDebug
```

On Windows PowerShell:

```powershell
.\gradlew.bat --daemon --configuration-cache --build-cache --console=plain :app:compileLocalDebugKotlin
.\gradlew.bat --daemon --configuration-cache --build-cache --console=plain :app:assembleLocalDebug
```

Routine validation flags and focused task selection are defined in `AGENTS.md` and [testing.md](testing.md).

## Docker Build

```bash
docker build -t reals-app:local .
```

To extract the APK:

```bash
id="$(docker create reals-app:local)"
mkdir -p docker-artifacts
docker cp "$id:/workspace/app/build/outputs/apk/local/debug/." docker-artifacts/
docker rm "$id"
```

The compose file is only a convenience wrapper for the build image:

```bash
docker compose --profile build build app-build
```

## GitHub Actions

`.github/workflows/ci.yml` runs on pull requests and pushes to `development`, `main`, and `master`.

Current checks are:

- Environment-isolation, App Check dependency, release-hardening and release-signing configuration validation.
- The complete local debug JVM unit-test suite (`testLocalDebugUnitTest`), local debug lint and local debug APK assembly.
- Local release lint and optimized local release APK assembly with inspection (`verifyLocalReleaseArtifacts`) of
  application ID, label, debuggable state, manifest content, signing status and non-empty R8 mapping output.
- On pushes to `development` only: dev debug APK assembly when `GOOGLE_SERVICES_DEV_JSON_BASE64` and
  `REALS_DEV_BASE_URL` are configured, plus dev release assembly when all four release signing secrets are also present.
- On `main`/`master` pushes and pull requests targeting them: prod release assembly when production Firebase config and
  all four release signing secrets are configured. `REALS_PROD_BASE_URL` is optional because Gradle has a prod default.
- Docker builder image build, always for `main`/`master` refs and otherwise only when Docker/Gradle/workflow files
  changed, with a Trivy scan (CRITICAL on other refs, HIGH and CRITICAL for `main`/`master`).
- Local debug APK, local release APK, local release R8 mapping, and local release inspection-report artifact upload.
- Dependency review on pull requests.

CI does not run instrumented (`androidTest`) tests.

## Versioning

Gradle sets:

- `versionCode` from `realsVersionCode`, `REALS_VERSION_CODE`, then `GITHUB_RUN_NUMBER`, falling back to `1`.
- `versionName` from `realsVersionName`, `REALS_VERSION_NAME`, then `0.1.0-<short-sha>` in CI, falling back to `0.1.0-local`.

Examples:

```bash
./gradlew :app:assembleDevDebug -PrealsVersionCode=42 -PrealsVersionName=0.2.0-dev.42
```

## Secrets

Do not commit Firebase or signing secrets:

- `app/google-services.json`
- `app/src/local/google-services.json`
- `app/src/dev/google-services.json`
- `app/src/prod/google-services.json`
- `google-services.json`
- `*.jks`
- `*.keystore`
- `secrets/`

Preferred Firebase client config locations:

- `app/src/local/google-services.json`
- `app/src/dev/google-services.json`
- `app/src/prod/google-services.json`

Each file must contain an Android client for the final application ID:

- `local`: `com.reals.app.local`
- `dev`: `com.reals.app.dev`
- `prod`: `com.reals.app`

`app/google-services.json` is legacy production-only compatibility. Move real production config to
`app/src/prod/google-services.json` before enabling full prod validation.

CI injects Firebase config from base64-encoded secrets when present:

- `GOOGLE_SERVICES_LOCAL_JSON_BASE64`
- `GOOGLE_SERVICES_DEV_JSON_BASE64`
- `GOOGLE_SERVICES_PROD_JSON_BASE64`

Dev build validation also requires:

- `REALS_DEV_BASE_URL`

Prod builds default to `https://reals-api.duckdns.org/`; set `REALS_PROD_BASE_URL` only when overriding that default.

Gradle does not require signing for `assembleProdRelease`, but CI only builds `prodRelease` when all four signing
secrets are present. When real signing is required, use the existing
`REALS_RELEASE_KEYSTORE_BASE64`, `REALS_RELEASE_STORE_PASSWORD`, `REALS_RELEASE_KEY_ALIAS`, and
`REALS_RELEASE_KEY_PASSWORD` secrets.

## Firebase App Check Operations

App Check provider by flavor:

| Flavor | Provider | Operational setup |
| --- | --- | --- |
| `localDebug`, `localRelease` | Disabled | Do not register a debug secret; local backend requests omit `X-Firebase-AppCheck` while Firebase Auth and Messaging remain enabled. |
| `devDebug` | Debug provider | Register each developer/device debug secret in Firebase Console for the dev Firebase Android app. Never commit the secret. |
| `devRelease` | Play Integrity | Register the dev Firebase Android app for App Check and add the dev release signing SHA-256. |
| `prodDebug` | Debug provider | Register each developer/device debug secret in Firebase Console for the production Firebase Android app. Never commit the secret. |
| `prodRelease` | Play Integrity | Register the production Firebase Android app for App Check and add the production signing SHA-256. |

Deployment checklist:

1. Add the correct flavor-specific `google-services.json` outside source control.
2. Register the Android app for App Check in the matching Firebase project for enabled environments.
3. Register SHA-256 signing certificates for `devRelease` and `prodRelease`.
4. Validate App Check-enabled Android builds against the backend while backend App Check mode is `MONITOR`.
5. Distribute the App Check-enabled Android build to the target environment.
6. Switch backend rollout from `DISABLED` to `MONITOR` to `ENFORCED` only after compatible clients are available.
7. Revoke any exposed enabled-environment debug token and register a replacement.

Compatibility notes:

- Local backend requests omit `X-Firebase-AppCheck`; enabled environments keep sending it.
- Older backends should ignore the additional `X-Firebase-AppCheck` header when present.
- Do not switch backend enforcement to `ENFORCED` before this Android version is available in the target environment.
- Validate `dev` first while the backend is in `MONITOR`.
- Production enforcement should occur only after the production Firebase Android app is registered and the distributed
  app uses Play Integrity App Check.
- The Play Integrity verdict policy is a Firebase Console setting, not Android source code.

## Release Optimization

Release build types enable AGP 9.2 R8 optimization with:

```kotlin
release {
    isDebuggable = false
    isMinifyEnabled = true
    isShrinkResources = true
    optimization {
        enable = true
    }
}
```

`android.r8.gradual.support=true` is set because AGP 9.2 requires that flag when `optimization.enable=true` is used.
Debug variants remain unminified.

Project-specific rules live in `app/src/main/keepRules/rules.keep`. The current file intentionally contains no
app-specific keep directives: Retrofit, OkHttp, Kotlin Serialization, Firebase, Compose, AndroidX and AGP-generated
manifest/resource rules provide the required baseline rules. Add app rules only for a demonstrated optimized-build or
optimized-APK runtime failure, and keep each rule as narrow as possible.

Useful release-like commands:

```bash
./gradlew :app:verifyReleaseBuildHardening --no-daemon --console=plain
./gradlew :app:compileLocalReleaseKotlin --no-daemon --console=plain
./gradlew :app:lintLocalRelease --no-daemon --console=plain
./gradlew :app:assembleLocalRelease --no-daemon --console=plain
./gradlew :app:verifyLocalReleaseArtifacts --no-daemon --console=plain
```

Current AGP output locations for `localRelease` are:

- APK: `app/build/outputs/apk/local/release/`.
- R8 mapping: `app/build/outputs/mapping/localRelease/mapping.txt`.
- R8 diagnostics when generated: `app/build/outputs/mapping/localRelease/`.
- APK inspection report: `app/build/reports/release/localRelease-apk-inspection.txt`.

`mapping.txt` is build-specific. Retain it with the exact APK/AAB that produced an obfuscated crash; do not commit it.
Retrace with the Android SDK tool and that exact mapping:

```bash
retrace app/build/outputs/mapping/localRelease/mapping.txt obfuscated-stacktrace.txt
```

## Release Signing

Release signing material stays outside the repository. Release signing is optional for local release-like assembly when
no signing inputs are present, so AGP may produce an unsigned release APK. Partial signing input is rejected during
Gradle configuration.

Provide exactly one keystore source:

- `realsReleaseKeystorePath` Gradle property pointing to a local keystore file.
- `REALS_RELEASE_KEYSTORE_BASE64` containing the base64-encoded keystore.

And always provide:

- `REALS_RELEASE_STORE_PASSWORD`
- `REALS_RELEASE_KEY_ALIAS`
- `REALS_RELEASE_KEY_PASSWORD`

Do not use the Android debug key for prod. Do not commit keystores, passwords, base64 keystores, or generated
production signing material.

For an installable local smoke-test APK, create an ignored non-production test keystore under `secrets/` and supply the
same release signing inputs only for that local build:

```bash
keytool -genkeypair -v -keystore secrets/local-release-test.keystore -alias local-release-test \
  -keyalg RSA -keysize 4096 -validity 30 -storepass "$REALS_RELEASE_STORE_PASSWORD" \
  -keypass "$REALS_RELEASE_KEY_PASSWORD" -dname "CN=Reals Local Release Test"
./gradlew :app:assembleLocalRelease :app:verifyLocalReleaseArtifacts --no-daemon --console=plain \
  -PrealsReleaseKeystorePath=secrets/local-release-test.keystore
```

Example production command once real production Firebase, URL, and signing prerequisites exist:

```bash
./gradlew :app:assembleProdRelease --no-daemon --console=plain
```

## Frontend And Backend During Development

The frontend and backend should stay as separate GitHub repositories and separate deployables.

Recommended local setup:

1. Run `reals-backend` with its Docker Compose stack. That starts backend dependencies such as Postgres and MinIO, and exposes the API on `localhost:8080`.
2. Run the Android app from Android Studio or with Gradle install tasks.
3. Configure ADB reverse with `.\tools\setup-android-local.ps1` from this repository.
4. The Android emulator or physical device reaches the host backend through `http://127.0.0.1:8080/`, which is the default `local` flavor `REALS_BASE_URL` when ADB reverse is active.

Recommended remote environments:

- Backend deploys independently as a containerized API service.
- Android builds independently as APK/AAB artifacts.
- The frontend points each build variant/flavor to the correct backend base URL.
- Contract changes are coordinated through `docs/commons/openapi.yaml` and `docs/commons/api.md`; the frontend should update after backend contract changes land.

Do not put both repos into one production Docker Compose as the primary deployment model. Compose is useful for local backend dependencies and build reproducibility, but the Android app is not a server process.
