# qits-landing-kotlinapp

The qits Android app (epic qits-2397): Kotlin, Jetpack Compose with Material 3, one Gradle module
`app`. For now it shows a placeholder home screen with the app's name, version and the estate it was
built for, the tunnel's state and, until the phone is enrolled, the enrollment form. Sign-in and the
panes follow as their own tasks.

## The tunnel, bound to focus

The tunnel core (`eu.wohlben.qits:qits-network-access-tunnel`, a gomobile `.aar` from
qits-network-access-tunnel-golib) sits behind `tunnel/TunnelCore.kt`, so the JVM unit tests use a
fake. `TunnelController` observes `ProcessLifecycleOwner`: `onStart` brings the tunnel up off the
main thread, `onStop` takes it down; no foreground service, no VpnService. Its `state` says whether
it is up and on which proxy port; `foregrounds` bumps on every `onStart`, and the visible pane
refreshes on it. It reads the tunnel JSON and private key from a `TunnelCredentialsSource` on each
start: the app's is the `EnrollmentStore` (below), which answers nothing until the phone is
enrolled, and the tunnel stays down (`NotEnrolled`).

`TunnelHttp.client(controller)` is the one OkHttp client for the estate (`QitsApp.http`): every
call and websocket goes through `Proxy(HTTP, 127.0.0.1:<proxyPort>)`, read per route, and waits up
to 10 s for the tunnel before it fails with `TunnelUnavailableException`. It never resolves a name
or connects outside the tunnel.

## Enrollment

A phone joins the private network with a qits-onboarding **device token** (epic qits-2397, "Sign-in
and enrollment", steps 1-3; the server side is qits-2749). Someone already inside mints it on the
onboarding page, which shows it as a QR code of the redeem page's link.

- **The token.** While not enrolled, the home pane shows `EnrollCard`: a field for the token, "Scan
  QR code" and the device name. The field takes the link
  `https://public.qits.<domain>/onboarding/#t=<token>` (the token is the fragment's `t`) or a bare
  `qits_onb_d_<43 base64url characters>`. Only a device token (`_d_`) enrolls; a person,
  workstation or target token is refused on the phone with its kind, before anything is sent
  (`enroll/EnrollmentToken.kt`). The scanner is zxing-android-embedded's `CaptureActivity`
  (camera only, no Google Play Services); it asks for the camera when it opens.
- **The name** defaults to the phone's model as a DNS label (`Pixel 8 Pro` becomes `pixel-8-pro`)
  and must stay one: lower-case letters, digits and inner dashes, at most 63, network-access's rule.
- **The redeem.** `Enroller` makes an X25519 key pair with the tunnel core's
  `Tunnel.generateKeyPair()` and sends `{token, publicKey, name, client: "qits-app"}` to
  `POST https://public.qits.<domain>/onboarding/redeem`, anonymously (no Authorization header)
  and directly (`ApkStore.directClient()`): there is no tunnel yet. A 201 is the tunnel answer
  (`{peerId, tunnelIp, edge}`) plus `kind` and `next`; the app keeps the tunnel part. 403
  (token-refused: used, expired, revoked or unknown) asks for a fresh token, 409 for another name,
  503 says when to retry (`Retry-After`), and 400 shows the server's `detail`.
- **The client.** The redeem says `client: "qits-app"`, so the peer is managed `CLIENT`: the app refreshes
  its own config (`TunnelRefresher`), nobody maintains it by hand.
- **The key.** The private key never leaves the phone and is never logged, nor is the token.
  `EnrollmentStore` seals it with AES-256-GCM under a key in the Android Keystore (alias
  `qits-enrollment-wrap`, non-exportable, no user authentication) and writes one JSON file,
  `noBackupFilesDir/enrollment.json`: peer id, name, tunnel JSON, IV and ciphertext. Android
  Keystore cannot hold an X25519 key wireguard-go uses, hence the wrapping.
- **The tunnel.** After the 201 is stored the enroller calls `TunnelController.credentialsChanged()`
  and the tunnel comes up as it does on every `onStart`. On every later start the controller reads
  the stored tunnel JSON and opens the key. A file that cannot be read, or a Keystore key that is
  gone (the app's data cleared), means enrolling again.
- **The tunnel refresh.** `TunnelRefresher` asks qits-network-access's `getPeerTunnel`
  (`GET https://network-access.qits.<domain>/network-access/api/peers/{peerId}/tunnel`, through the
  tunnel) on every start, stores a changed answer and restarts the tunnel with it. That call needs
  the signed-in person's bearer, which sign-in (qits-4201) brings: until then `BearerSource.NONE`
  answers nothing and the refresher calls nothing.

The pacts: `RedeemPactTest` (qits-onboarding-goservice, `redeemToken` in the state "an active
device token to redeem") and `PeerTunnelPactTest` (qits-network-access-service, `getPeerTunnel` in
"a device peer behind a gateway that routes the overlay"), both from the providers' golden masters.
pact-jvm names a file `<consumer>-<provider>.json`; the test task renames it to
`pacts/qits-landing-kotlinapp_<provider>.json`.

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
  `androidx.webkit`, zxing-android-embedded (the QR scanner), the tunnel `.aar`. Tests: JUnit 5 and pact-jvm 4.6 consumer (`junit5`).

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
