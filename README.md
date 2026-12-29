# qits-landing-kotlinapp

The qits Android app (epic qits-2397): Kotlin, Jetpack Compose with Material 3, one Gradle module
`app`. Until the phone is enrolled it shows the enrollment form, then sign-in; once a person is
signed in it has four tabs: **Work** (the open work by status, an item with its thread, and commenting),
**Release requests** (the open ones, and approving one), **Web** (the web landing app in a proxied
in-app WebView when the device supports `PROXY_OVERRIDE`) and **Phone** (the
version, the tunnel's state, the self-update and sign-out).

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

A phone joins the private network with a **link** of the idp (qits-5480; the server side is qits-5479,
`qits-idp-goservice`): the one "Add device" on the Network access page shows as a QR code, or the one
an invited person was sent.

- **The link.** While not enrolled, the home pane shows `EnrollCard`: a field for the link, "Scan QR
  code" and the device name. The link is `https://qits.public.<domain>[:port]/connect/?k=<key>#t=<token>`,
  or `https://idp.qits.<domain>/idp/join/#t=<token>` from inside the network. The app
  takes these two pages and no other host or path (`enroll/ConnectLink.kt`), only over https and on any
  port, or a made-up link could collect a token or put the phone into another network. A bare token does not say where to connect and is refused, and so
  are the tokens and links of qits-onboarding. The scanner is zxing-android-embedded's
  `CaptureActivity` (camera only, no Google Play Services); it asks for the camera when it opens.
- **Only a person connects the phone.** The app has no app link and no intent filter besides the
  launcher's: neither another app nor a web page can hand it a link, nor take one meant for it. The
  person scans or pastes it, and presses Connect (`JoinTest` holds the manifest to that). The field's
  text is not in the saved instance state: an invitation's link is worth an admin account.
- **The name** defaults to the phone's model as a DNS label (`Pixel 8 Pro` becomes `pixel-8-pro`)
  and must stay one: lower-case letters, digits and inner dashes, at most 63, network-access's rule.
- **The join.** `Enroller` makes an X25519 key pair with the tunnel core's `Tunnel.generateKeyPair()`
  and sends `{token, publicKey, name, client: "qits-app"}` to `<the link's path>/redeem`, anonymously
  (no Authorization header), with the token's download key as the header `Qits-Key`, directly
  (`ApkStore.directClient()`: there is no tunnel yet) and without following a redirect. The 201 is
  `{connection, next}`; the app stores the connection as the tunnel core's JSON
  (`TunnelJson.ofConnection`), exactly what network-access answers for the peer. The app knows two networks,
  `qits-private` and `nodes` ("Two networks"); a connection to another one is not stored: it needs a newer app. The token belongs to the
  first key that asked, so after a lost answer the app asks again with the same key pair: it is
  kept, sealed, in `noBackupFilesDir/joining.json` until the phone is connected, with the token's hash
  (the last 5 links' side by side). A refused token keeps its pair, since the public host refuses every
  token while its page is closed. 403 (used, expired, revoked or unknown) asks for a new link; 409 says whether another
  device used it, the name is taken or the phone was removed; 503 and 429 say when to retry.
- **What is next.** `next.step` is `register` for an invitation: the token is kept, sealed like the
  private key, and the home pane offers "Create account" ("Sign-in"). It is forgotten once somebody is
  signed in. For a link of "Add device" the sign-in is next.
- **Connect again.** An invitation that ended or was revoked disconnects the phone, and so does removing
  its peer. The signed-out card therefore offers "Connect again", which forgets the enrollment and shows
  the link's field. When the idp answers 403 or the page gets no answer over a running tunnel, the card
  says so in a sentence (`SignInState.CutOff`); silence may also be a phone without a network, so only
  the person ends the connection.
- **The client.** The join says `client: "qits-app"`, so the peer is managed `CLIENT`: the app refreshes
  its own config (`TunnelRefresher`), nobody maintains it by hand.
- **Another id ends the session.** When the phone joins with an id that is not the stored one, as after an unreadable file, the old
  session is signed out before the new enrollment is stored: the tokens carry the phone's id.
- **The key.** The private key never leaves the phone and is never logged, nor is the token.
  `EnrollmentStore` seals it with AES-256-GCM under a key in the Android Keystore (alias
  `qits-enrollment-wrap`, non-exportable, no user authentication) and writes one JSON file,
  `noBackupFilesDir/enrollment.json`: peer id, name, tunnel JSON, IV and ciphertext, and an open invitation's. Android
  Keystore cannot hold an X25519 key wireguard-go uses, hence the wrapping.
- **The tunnel.** After the 201 is stored the enroller calls `TunnelController.credentialsChanged()`
  and the tunnel comes up as it does on every `onStart`. On every later start the controller reads
  the stored tunnel JSON and opens the key. A file that cannot be read, or a Keystore key that is
  gone (the app's data cleared), means enrolling again.
- **The tunnel refresh.** Once a person is signed in, the app keeps its own config current (see
  "Keeping the config current").

## Sign-in

After enrollment, with no session, the home pane shows "Sign in" (epic qits-2397, "Sign-in and
enrollment", steps 4-5; the idp side is qits-4184).

- **The WebView, through the tunnel.** `web/WebProxy.kt` is the single process-wide owner of
  `androidx.webkit.ProxyController` (`PROXY_OVERRIDE`). Whenever `TunnelController.state` enters
  `Up(proxyPort)`, it sets `127.0.0.1:<proxyPort>` with implicit bypass rules removed and never
  calls `clearProxyOverride` or `addDirect`: while the tunnel is down, the previous (closed) proxy
  rule stays in force until replaced by the next `Up` port. Neither `SignInScreen` nor `WebAppScreen`
  creates a `WebView` or loads a URL until `webProxy.supported && appliedPort == tunnel.proxyPort`.
  While the tunnel is down the sign-in page stays, hidden, because the register page shows a new
  password once and the person may be putting it into another app. A Custom Tab cannot be used: it
  is the system browser, which does not see an in-app tunnel. A WebView without `PROXY_OVERRIDE`
  says so and never loads the idp directly.
- **The request** (`auth/Pkce.kt`): `GET https://idp.qits.<domain>/idp/authorize?client_id=qits-android
  &response_type=code&redirect_uri=http://127.0.0.1/qits-android/callback&code_challenge=<S256>
  &code_challenge_method=S256&peer_id=<enrolled peerId>&state=<random>`. The verifier and the state
  are 32 random bytes each (43 base64url characters) and live only in memory. The redirect is
  exactly the one the idp admits for this client (no port); the idp binds the code and the refresh
  family to `peer_id`.
- **The registration.** After an invitation "Create account" opens
  `https://idp.qits.<domain>/idp/register?redirect=<that authorize path>#token=<token>` instead: the
  person makes their account there and is signed in, and the page goes on to authorize. The token is
  behind the `#`, so it is in no server's log. The address is the app's own; the `next.url` the join
  answers is not opened.
- **The callback.** Every URL the WebView is about to load goes to `SignIn.onNavigation` first
  (`shouldOverrideUrlLoading`, and `shouldInterceptRequest` and `onPageStarted` as a net): the
  redirect URI is never loaded. Its `state` must be the attempt's (compared in constant time), or
  nothing is exchanged; an `error` is shown; a `code` is exchanged once, even when the WebView
  reports the redirect twice.
- **The exchange and the refresh** (`TokenClient`): `POST https://idp.qits.<domain>/idp/token`,
  form-encoded, `grant_type=authorization_code&client_id=qits-android&code&redirect_uri&code_verifier`
  and `grant_type=refresh_token&client_id=qits-android&refresh_token`, through the proxied client
  (`QitsApp.http`), never directly.
- **The tokens** (`AuthSession`). The access token stays in memory (renewed 30 s before its
  `expires_in`). The rotating refresh token is sealed with AES-256-GCM under a Keystore key of its
  own (alias `qits-session-wrap`, the enrollment key's twin) in `noBackupFilesDir/session.json`
  (`SessionStore`). Renewals are serialized: the idp revokes the whole family when a refresh token
  is reused. Neither token is ever logged.
- **Calls with the bearer.** `QitsApp.authenticated` is `http` plus `BearerInterceptor`: it adds
  `Authorization: Bearer <access>`, and on a 401 renews once and repeats the call. Without a session
  a call fails with `NotSignedInException` before it leaves the phone.
- **The end of a session.** `invalid_grant` on a refresh (spent, expired after the web session's
  720 h idle / 2160 h absolute, or revoked, as the idp does when network-access revokes the peer)
  drops both tokens, and the home pane says the session ended and shows sign-in again. Only
  `invalid_grant` ends it: a refresh the idp cannot answer, or refuses for any other reason, keeps
  the session. The self-update waits for an in-flight token call before it installs, so a rotated
  refresh token is saved first. "Sign out" drops both tokens. A session found without
  an enrollment (bound to a peer that is gone) is dropped at start.

## Keeping the config current

The join says `client: "qits-app"`, so the peer is managed `CLIENT`: nobody updates its config
but the app, as the CLI does for its companion (`qits network-access status`). `TunnelRefresher`
runs, with a session, on every start and every 15 minutes while the app is in front: its loop
(`keepCurrent`) follows `TunnelController.inFront` (true from `onStart` to `onStop`, the tunnel's
own lifecycle) and the session, and stops at `onStop` or sign-out. Each round, with the person's
bearer and through the tunnel:

1. `getPeer` (`GET https://network-access.qits.<domain>/network-access/api/peers/{peerId}`): a
   `status` other than `ACTIVE`, or network-access's own 404 (JSON with a `message`; a 404 from
   anything on the way does not count), means the peer is revoked or gone. Like the CLI, the app
   reads the status here: `getPeerTunnel` still answers 200 for a revoked peer.
2. `getPeerTunnel` (`…/peers/{peerId}/tunnel`): compared with the stored tunnel JSON as JSON (key
   order and whitespace do not matter). A different one is stored and the tunnel restarts on it
   (`credentialsChanged`); the same one changes nothing. Its own 404 is a gone peer too.

**An edge that is silent** (`EdgeWatch`, qits-5026). The edge drops a revoked peer from its
configuration, so on a real phone neither the REVOKED above nor the idp's `invalid_grant` gets
through: both come through the tunnel. When a call fails in front, over a running tunnel whose last
handshake is missing or older than three minutes, the app forgets what the panes read and says "The
platform does not answer this phone", with Try again and Connect again (which gives the enrollment
up). It cannot tell a removed phone from one without a network, so it never drops the enrollment or
the session by itself. The next answered call brings the panes back. Removed while it is in front, a
phone notices at its next call after the three minutes, at the latest with the 15-minute refresh.

A revoked or gone peer drops the enrollment and the session, takes the tunnel down, and the enroll
card says "This phone was removed from the network. Connect it again with a new link." Anything else (a refusal, a 5xx, no
tunnel, an answer for another peer or one that is no tunnel) keeps the current config, and the
next interval tries again.

## Two networks

Phones move from the old VPN (qits-network-access) to the network of the nodes (nodes-control, qits-5348). The
app does it by itself, and nobody signs in again. `NodesMove` decides, `NodesClient` asks the nodes with the
person's bearer.

- **The move.** After each good round of the tunnel refresh the app reads `getDeviceEntrance`. While it is off, or the
  nodes know no devices, that is all, and everything is as before. When it is open the phone registers with
  the id, name and key it has (the sign-in hangs on the id), reads its connection and tries it.
- **The trial** (`HttpsWayTrial`) is a second tunnel beside the one in use. The idp and the nodes each have to answer a real
  HTTPS call within 20 s together. It never sends a token: one that is spent in a dead tunnel ends the sign-in.
  Good: the app waits for a moment without a call and restarts its tunnel on the new way, while no token call is
  under way (`AuthSession.whileIdle`). A download counts as a call until its last byte. Bad, or refused by the nodes: the next try is a day later.
- **Back.** With two ways stored, the app looks once a minute, while it is in front, whether the one in use answers, also
  with nobody signed in. After three minutes of silence it tries the other one, and takes it if that works and the
  first is still silent. Short looks at the app count together. After going back the next move is a day later.
  While the other one does not work either, as without a network, the next trials come after 1, 2, 4 and then every
  5 minutes; when the phone gets a network again, it looks at once.
- **On the nodes** the refresh asks `getDevice` and `getDeviceConnection` instead of network-access. A changed
  connection is taken once it has worked. That trial leads to the same server with the same key, and the server answers only
  the tunnel that called last. So the tunnel in use is down meanwhile, and token calls wait until one is up again: an
  answer to a refresh that is lost ends the sign-in. A changed connection that did not work, while the current one does, is left alone for a day;
  another one is tried at once. The endpoint is a name, so a start without a network fails; it is tried
  again every 10 s.
- **What is taken as a config.** Only a server `public.<node>.nodes.<domain>` or `<domain>`, the domain the app was built for, addresses
  in `100.99.0.0/16` and at most 16 routes, each `/16` or smaller and inside `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16` or `100.64.0.0/10`
  (`TunnelJson.isOfNodes`); one other route refuses the whole config. A route that covers the Wi-Fi the phone is in is left out and logged, the others are
  kept (`besideWifi`); if the DNS server is behind it, the config is not taken there. Elsewhere the next refresh has the route again.
- **What ends the enrollment.** Only a definite word of every network that has the phone. Of the nodes that is a
  `removedAt`, never a 404: that is also the answer when somebody else signed in on the phone. When the old entry is gone, the
  nodes are asked; while they have the phone it goes through them, and without a word of theirs it stays as it is.
  Whether the *sign-in* ends is for the idp to say.
  The app never revokes its own old entry and never deletes its device at the nodes, also not when it goes back: a removal of
  either ends the sign-in, except the clean-up after a move (`MOVED`).
- **The files.** `enrollment.json` keeps the old way unchanged, so an app from before finds its enrollment. The way
  through the nodes and which one is in use are in `nodes.json` beside it, which holds no secret. Once the old entry has ended that file is the only way in, so there is a second
  copy, `nodes-copy.json`, and each file is synced before it replaces the old one (`SafeFiles`). What a full disk does
  not take counts in memory until the app ends. A phone that joined the
  nodes has no old way: its `enrollment.json` has a tunnel that an old app cannot start, for with one
  it would ask network-access, which does not know the phone, and give the enrollment up.

## The panes

`ui/PanesScreen.kt` draws the tabs; `panes/Panes.kt` holds what they show, over `work/WorkClient`
and `releases/ReleaseClient`, which call the same operations as qits-landing-app through
`QitsApp.authenticated` (the tunnel and the person's bearer). What is visible is read when it opens
and on every `onStart` (`TunnelController.foregrounds`); there is no push. A refresh that fails keeps
what is shown and says why. Only the latest read of a pane counts (`panes/Loader.kt`), and the end of
a session forgets everything read. Both panes are about one project, picked by name and remembered.

Everything is named by its readable id (qits-5169): a project by its slug, a work item and a release
request by their qualified ids. A door of a request is
`/release/api/repositories/-/release-requests/<qualified id>/...?project=<slug>`, where `-` is the
request's own repository, as in qits-landing-app. No technical id of an answer is read. The one the app
has is the phone's peer id at network-access, which has no readable one. The phone remembers a slug;
one that names no project gives way to the first project.

- **Work** (qits-4202) is `listProjectWork?active=true`, nested and ordered as qits-landing-app shows
  it on a phone (`work/WorkBoard.kt`): a filter picks the statuses (qits-5024): In progress
  (IMPLEMENTING to VERIFYING, the first start's choice), Ready, Reported (and refined) or All open;
  the choice is remembered. Ancestors the filter does not admit are greyed context. An item shows its texts as written (Markdown is not rendered), its
  needs and its comments; a comment is the signed-in person's.
- **Release requests** (qits-4203, qits-5024) lists every open request with its state and what it does
  or waits for (`now`), those that wait for an approval first and marked. One shows why it
  needs a person, what it carries and the files its fold changes. **Approve** is offered on exactly
  that fold, to someone `approval-eligibility` names, and asks once more before it sends the fold's
  `mergedSha`. A request that moved to another fold in the meantime is refused by qits-release (409);
  the app then reads the new one and approves nothing by itself. Declining stays in the web app.
- **Web** (qits-5870) opens `https://qits.<domain>/` in a hardened in-app `WebView` (`ui/WebAppScreen.kt`)
  sharing the cookies the sign-in WebView received from the idp, with "Open in the web app" deep links
  from native work items (`/projects/<slug>/work/detail/<qualifiedId>`) and release requests
  (`/projects/<slug>/releases/requests/<qualifiedId>`). The tab is lazily created on first visit and
  kept alive above the tab switch while signed in; the bottom navigation bar hides while the soft
  keyboard is visible, and `EdgeSilentScreen` covers it when the edge is silent. All navigation is
  classified by `web/WebAddress.kt`: HTTPS URLs on `<domain>` and its subdomains stay in-app (and
  nothing for platform names goes around the tunnel), other HTTP/HTTPS URLs hand off to an external
  browser (external names load directly outside the tunnel), and non-HTTP(S) schemes (`intent:`,
  `file:`, `content:`, `javascript:`, `blob:`, `data:`) are blocked. `WebAppScreen` calls
  `setNetworkAvailable(false)` when the tunnel stops and `setNetworkAvailable(true)` once the new
  proxy port is active, so reconnecting WebSockets wake immediately after a restart or background
  return.
- **Web session teardown** (`web/WebSession.kt`) runs on every exit from signed-in state (user sign-out,
  `invalid_grant` expiry, `enroller.revoked()`, `enroller.forget()`, `onOtherPeer()`). It persists
  `pending_clear` in `SharedPreferences("web_session")` (leaving `noBackupFilesDir` untouched) so a
  process kill mid-wipe retries on next launch, and `QitsApp.beginSignIn` awaits `webSession.awaitClear()`
  before opening sign-in. When the tunnel is up and cookies exist, it attempts a best-effort
  `POST https://idp.qits.<domain>/idp/api/auth/logout` (3 s timeout, with `Cookie` and `Origin`
  headers); regardless of connectivity or server errors, it always destroys any live `WebView` and
  wipes all WebView browsing data (storage, caches, service workers) and cookies.

## Checks on a device

`AppOnDeviceTest` runs in every release, on the emulator. It builds the app's own graph (`QitsApp`) and
UI (`QitsUi`), and leaves the app with the Home key. It replaced the checks a person had to do by hand
(qits-4206).

When the app is left while the idp still owes the answer to a token call, the tunnel stays for it, up to 3 s and only if this tunnel
had a handshake: the answer to a refresh that is lost ends the sign-in.

| Check | What the test proves | What it does not |
|---|---|---|
| Background | The real tunnel core sends no packet for 16 s after the app is left, and its proxy port is closed; unstopped it would repeat its handshake every 5 s. No call is made either. | Three whole minutes: nothing is left running that could start later, which `TunnelRefresherTest` holds for the 15-minute refresh. An edge that answers: this one is a silent UDP port. |
| Refresh | Within 5 s of the return the visible pane shows what changed meanwhile, over a fake estate. | The time a real handshake and a mobile network take. |
| Removed phone | Told REVOKED, or cut off by the edge: nothing read before is on the screen, and enrolling again leaves no file behind. The real core over an edge that never answers leads to the same screen. | That the real edge drops a revoked peer: qits-network-access-goservice configures ACTIVE peers only. |
| Update | The files and Keystore keys as release 2026.1220.204535 leaves them are read: enrolled, signed in, the key taken by the real core. | Android replacing the package: the step `self-update test` does that ("Instrumented tests"), with the debug key, because the release key is not in the build. The owner saw an update work on a phone on 2026-12-23. |
| Move to the nodes | Over a fake estate whose entrance opens: the phone goes through the nodes, stays enrolled and signed in, and reads its panes there after the old entry is revoked. | The real entrance, two real tunnels side by side, and a mobile network. |
| Updated notice | Over the real UI and the app's preferences, as versionCode 2 after 1: the Phone tab says "Updated to version 2.0." until "OK", also after an earlier start that nobody dismissed it in. A first install says nothing. | A real update and a new process: the versions are claimed by the test's app, in one process. The badge on the tab. |

## Pacts

`PeerTunnelPactTest` (qits-network-access-service, `getPeer` and
`getPeerTunnel` in "a device peer behind a gateway that routes the overlay"), `NodesPactTest`
(nodes-control-goservice, the devices as the person asks for them), `WorkPactTest`
(qits-projects-goservice), `ReleasePactTest` (qits-release-service) and `IdpTokenPactTest`
(`connectDevice` in "an open invitation that connects a device", and `issueToken` in "an authorization code issued to the android app" and "an android app session to
refresh"), all from the providers' golden masters. The idp's provider name is `qits-idp-service`:
qits-idp-goservice verifies every consumer's pact under it. pact-jvm names a file
`<consumer>-<provider>.json`; the test task renames it to `pacts/qits-landing-kotlinapp_<provider>.json`.

`listProjectWork` is asked in "a refinement room named by its work item": of the states with work only
that one names its project's slug. qits-release's states all have the project `contract`.

## Self-update

No Play Store (owner decision 1). Updates come from the apk store on the inside (qits-5197):
qits-artifacts on the private host `registry.qits.<qits.domain>`, through the tunnel, with the
signed-in person's bearer (`QitsApp.authenticated`: the session's access token, renewed once on a
401, as for every other private host). Every time the app comes to the front, and again when the
session is read or changes, `SelfUpdate` reads
`https://registry.qits.<qits.domain>/artifacts/apk/qits-landing-kotlinapp/latest.json`
(`{name, version, versionCode, sha256, sizeBytes, certificateSha256, url}`). Its `url` must be on the
same host (the download carries the bearer); it names `/artifacts/apk/qits-landing-kotlinapp/latest`,
the newest APK, which needs the sign-in too. No token goes in a link.

**Not signed in.** Without a session the app asks the store nothing, and the Phone pane says "Sign
in to get updates." where the update's state shows; so it does when the store answers 401 (the
idp ended the session). It never fails silently. A 403 (a bearer without a role the store admits) is
"The update failed: … HTTP 403".

**The way back in.** A phone whose sign-in an old app broke cannot get the update that fixes it here.
It gets the newest app from a new link of the idp: the page the link opens downloads it with the
link's download key (`https://qits.public.<domain>[:port]/artifacts/public/apk/qits-landing-kotlinapp/latest?k=<key>`),
opened on the phone, installs over the old app (same signing key, so enrollment and files stay);
the person then signs in again, or connects with that link if the phone has to join again. Ask
someone inside for the link ("Add device" on the Network access page).

When `versionCode` is above `BuildConfig.VERSION_CODE` the home pane offers the update; on yes the
app downloads `url`. The newest version can change between the two reads: an `ETag` that is not the
JSON's sha256 stops the download before its bytes ("check again"), and in any case the app keeps the
file only if its size and sha256 are the JSON's. Android itself refuses an APK that is not signed
with the installed app's certificate. Then the app hands it to a
`PackageInstaller` session (`REQUEST_INSTALL_PACKAGES`). Without the "install unknown apps"
permission it opens `Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES` first and continues on return.

**The system's confirmation.** From Android 12 on, Android installs the update without a dialog of its
own, because the app updates itself and holds `UPDATE_PACKAGES_WITHOUT_USER_ACTION` (granted at
install, nobody is asked). The dialog still comes below Android 12, at a second update within 30
seconds, and whenever Android decides so: it gives no guarantee, so `InstallResultReceiver` still opens
it on `STATUS_PENDING_USER_ACTION`. The installed version is the one that installs, so the update to the
first version with the permission still asks. The app's own offer always comes first: an update starts
only on a yes.

**What the app says.** Android closes the app to replace it. Whether it comes back by itself is
Android's choice: on the emulator (Android 17) the release step has found the new version already
open; do not count on it. Before, the home pane says that the app closes, and to open it again if it
does not come back. After, it says "Updated to version X."
(`UpdatedNotice`), with the badge on the Phone tab, until the person dismisses it. The versionCode the
person last knew is kept in the app's preferences and moves up only on that dismissal: Android starts
the new version in the background to deliver the install's result, and that start must not use the
notice up. A first install says nothing.

- applicationId `eu.wohlben.qits.landing`, minSdk 29, compileSdk and targetSdk 37 (the platform
  ci-slot installs, `platforms;android-37.0`).
- Versions live in `gradle/libs.versions.toml`.
- Dependencies: Compose (BOM) and Material 3, OkHttp, kotlinx.serialization, `lifecycle-process`,
  `androidx.webkit`, zxing-android-embedded (the QR scanner), the tunnel `.aar`. Tests: JUnit 5,
  pact-jvm 4.6 consumer (`junit5`) and MockWebServer; on a device Compose's `ui-test-junit4`.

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

## Instrumented tests

`app/src/androidTest` (JUnit 4, `AndroidJUnitRunner`) holds what only a device can show. The
release's `emulator tests` step, the android-app archetype's, runs them on a headless emulator
because `.config/qits/release.yml` requires `kvm`. It fails when no instrumented test ran, and copies
their JUnit XML to `target/surefire-reports/TEST-connectedDebugAndroidTest-<n>.xml`, where the
release's `submit reports` counts them with the unit tests. With a device attached:
`gradle connectedDebugAndroidTest`.

`JoinTest` (JVM) walks a new phone from the link to a signed-in session over the app's own parts, with
stand-ins for the idp (`FakeIdp`), the tunnel core and the WebView.

`PanesOnDeviceTest` (qits-4205) walks through the enrollment entry, the sign-in entry and both panes
against `FakeEstate` (`app/src/sharedTest`, which the JVM's `PanesTest` uses too): the app's own
client with its tunnel controller, but a fake tunnel core whose proxy (`ConnectProxy`) leads every
host to a MockWebServer. It never brings up a tunnel or reaches a real service.

`WebAppOnDeviceTest` (qits-5870) exercises `WebProxy`, `SignInScreen`, `WebAppScreen`, `WebSession`
and `WebAddress` on a real Android WebView over `WebAppTestSite` (`http://*.localhost`, enabled
only in the debug build's `debug_network_security.xml`): sign-in cookie sharing, service worker
proxying and updates, tunnel restart and 20 s background reconnection (including `window` `online`
recovery for `reconnecting-socket`), a proxy-clear control check, scheme-blocking/hardening, and
offline sign-out wipe.

**The self-update** has a release step of its own, `self-update test` in
`.config/qits/release-steps.yml`, because replacing the app kills the test's process. On an emulator it
installs versionCode 1, lets the app install versionCode 2 through `SystemApkInstaller` with nobody
touching the screen, and opens it: a confirmation dialog would keep it at 1 and fail the step. Both APKs
have the debug key, not the release key, and the installer is called directly, so the step covers
neither the download nor the offer. `SelfUpdateOnDeviceTest` is the class it starts; anywhere else,
`connectedDebugAndroidTest` included, that class skips itself.

## Releasing

`.config/qits/release.yml` names the `android-app` archetype and the `apk` artifact
`qits-landing-kotlinapp`. A release request's QA runs `lintDebug testDebugUnitTest assembleDebug`
with `qits.versionName=qa` and `qits.versionCode=1`, then the emulator steps ("Instrumented tests"). The release worktree runs `assembleRelease`
with the release version as `versionName` and, as `versionCode`, the whole minutes from
2026-01-01T00:00Z to the release time. The release build type has no `signingConfig`: Gradle leaves
`app-release-unsigned.apk`, the archetype copies it to `app/build/outputs/apk/release/app-release.apk`,
and the platform's `sign apk` step signs it with the estate's key before it goes to the apk store,
from which `https://registry.qits.<domain>/artifacts/apk/qits-landing-kotlinapp/latest.json` serves
the newest version to a signed-in phone ("Self-update"), and the public prefix
`https://qits.public.<domain>[:port]/artifacts/public/apk/qits-landing-kotlinapp/latest` to a phone that
has a link's key.

Pacts (consumer `qits-landing-kotlinapp`) go to `pacts/` at the repository root and are committed,
then declared under `contracts.pacts` in `release.yml`.
