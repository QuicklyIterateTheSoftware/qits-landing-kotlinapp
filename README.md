# qits-landing-kotlinapp

The qits Android app (epic qits-2397): Kotlin, Jetpack Compose with Material 3, one Gradle module
`app`. For now it shows a placeholder home screen with the app's name, version and the estate it was
built for. The tunnel core (`eu.wohlben.qits:qits-network-access-tunnel`, a gomobile `.aar` from
qits-network-access-tunnel-golib) is on the classpath; binding it to the app's focus, enrollment,
sign-in and the panes follow as their own tasks.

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
