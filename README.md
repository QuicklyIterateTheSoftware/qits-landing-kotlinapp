# qits-landing-kotlinapp

The qits Android app (epic qits-2397): Kotlin, Jetpack Compose with Material 3, one Gradle module
`app`. For now it shows a placeholder home screen with the app's name, version and the estate it was
built for, and the tunnel's state. Enrollment, sign-in and the panes follow as their own tasks.

## The tunnel, bound to focus

The tunnel core (`eu.wohlben.qits:qits-network-access-tunnel`, a gomobile `.aar` from
qits-network-access-tunnel-golib) sits behind `tunnel/TunnelCore.kt`, so the JVM unit tests use a
fake. `TunnelController` observes `ProcessLifecycleOwner`: `onStart` brings the tunnel up off the
main thread, `onStop` takes it down; no foreground service, no VpnService. Its `state` says whether
it is up and on which proxy port; `foregrounds` bumps on every `onStart`, and the visible pane
refreshes on it. It reads the tunnel JSON and private key from a `TunnelCredentialsSource` on each
start: until enrollment supplies one, `TunnelCredentialsSource.NONE` keeps the tunnel down.

`TunnelHttp.client(controller)` is the one OkHttp client for the estate (`QitsApp.http`): every
call and websocket goes through `Proxy(HTTP, 127.0.0.1:<proxyPort>)`, read per route, and waits up
to 10 s for the tunnel before it fails with `TunnelUnavailableException`. It never resolves a name
or connects outside the tunnel.

## Self-update

No Play Store (owner decision 1). On every start `SelfUpdate` reads
`https://public.qits.<qits.domain>/artifacts/public/apk/qits-landing-kotlinapp/latest.json`
directly, with a client that uses no proxy (`ApkStore.directClient()`), never through the tunnel.
When its `versionCode` is above `BuildConfig.VERSION_CODE` the home pane offers the update; on
yes the app downloads `url`, keeps it only if its size and sha256 are the JSON's, and hands it to a
`PackageInstaller` session (`REQUEST_INSTALL_PACKAGES`). Without the "install unknown apps"
permission it opens `Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES` first and continues on return.

- applicationId `eu.wohlben.qits.landing`, minSdk 29, compileSdk and targetSdk 37 (the platform
  ci-slot installs, `platforms;android-37.0`).
- Versions live in `gradle/libs.versions.toml`.
- Dependencies: Compose (BOM) and Material 3, OkHttp, kotlinx.serialization, `lifecycle-process`,
  `androidx.webkit`, the tunnel `.aar`. Tests: JUnit 5 and pact-jvm 4.6 consumer (`junit5`).

## Building

There is no Gradle wrapper: the platform runs the Gradle of its ci-slot image (9.9.4) on JDK 21,
never `./gradlew`, and so should you.

    JAVA_HOME=/opt/jdk-21 gradle --no-daemon -Pqits.domain=<domain> \
      lintDebug testDebugUnitTest assembleDebug

The build reads three Gradle properties and nothing else of the platform:

| Property | Meaning | Default |
|---|---|---|
| `qits.domain` | the estate's domain, `BuildConfig.QITS_DOMAIN` | `localhost` |
| `qits.versionName` | `versionName`, the release version | `dev` |
| `qits.versionCode` | `versionCode`, a positive whole number | `1` |

**Repositories.** In a release step the platform's init script (`gradle -I "$QITS_GRADLE_INIT"`)
replaces every repository with the platform's Maven repository and its mirrors of Google Maven and
Maven Central, and refuses a project that declares its own. `settings.gradle.kts` declares
repositories only for a build without that script: Google Maven, Maven Central and, when
`-Pqits.domain` is given, `https://registry.qits.<domain>/artifacts/maven/maven` for the tunnel
`.aar`, read with the credentials in `QITS_MAVEN_AUTH_USR` and `QITS_MAVEN_AUTH_PSW` (a platform
token as the password). Never add a `repositories {}` block to a module.

The APK is at `app/build/outputs/apk/debug/app-debug.apk`; the JUnit XML at
`app/build/test-results/testDebugUnitTest/`.

## Releasing

`.config/qits/release.yml` names the `android-app` archetype and the `apk` artifact
`qits-landing-kotlinapp`. A release request's QA runs `lintDebug testDebugUnitTest assembleDebug`
with `qits.versionName=qa` and `qits.versionCode=1`. The release worktree runs `assembleRelease`
with the release version as `versionName` and, as `versionCode`, the whole minutes from
2026-01-01T00:00Z to the release time. The release build type has no `signingConfig`: Gradle leaves
`app-release-unsigned.apk`, the archetype copies it to `app/build/outputs/apk/release/app-release.apk`,
and the platform's `sign apk` step signs it with the estate's key before it goes to the apk store,
from which `https://public.qits.<domain>/artifacts/public/apk/qits-landing-kotlinapp/latest.json`
serves the newest version.

Pacts (consumer `qits-landing-kotlinapp`) go to `pacts/` at the repository root and are committed,
then declared under `contracts.pacts` in `release.yml`.
