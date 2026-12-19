# BUILD-DONE: stranger-onboarding friction fixes (F1, F2, F8, F9)

Branch `fix/onboarding-friction`, off public `main` 194402e. Source: GAP-PASS.md (Stranger Onboarding Test gap pass, 2026-12-18). Not pushed.

**Status: DONE.** All four findings are fixed. `:core-ahp:test` passes and `:app:assembleGithubDebug` builds. The new and affected instrumented UI tests pass on an emulator (results below). Six points need a decision: see "Please check".

## Commits

| Commit | Finding |
|---|---|
| `0253177` | F8: `ws://` with no port uses `DEFAULT_PORT`; the add/edit form shows the final address |
| `c3191b3` | F1: the chat says which gate holds back its write controls, in their place |
| `cbbf8d0` | F2: the empty host list names the conditions a tunnel must meet, plus the signed-in login |
| `b3ec953` | F2: the privacy policy names the new GitHub `/user` lookup |
| `6c9e1b6` | F9: a connection that keeps failing shows the address and the last error |
| (this file) | BUILD-DONE.md |

## F1: gated controls say why

- **The reason is the policy's own decision.** `InteractionConsent.withheldBy(): WriteGate?` returns the gate that makes the tier READ. `policy()` is now built on it (`withheldBy() != null -> READ`), so the pointer can never disagree with the tier. Gates, in the order a person would clear them:
  - `UNSUPPORTED`: the phone can't run the device check (Android before 11)
  - `PRO_LOCKED`
  - `CONSENT_OFF`: Act for me is off

  `policy()` behaves exactly as before: with `!supported`, `allowed` was already always false.
- `AppController.writeGate(session): Flow<WriteGate?>` follows that decision for the session's own host (a direct host's consent, or the tunnel hosts' shared one) as Pro and the switch change. It returns null for a session that isn't connected.
- **When the pointer shows** (decided in `OpenChatView`): the chat has no actions, isn't a cached copy, the connection is `Online`, the chat's interactivity is FULL, **and** `WriteGatePointer.shown(gate, session.canInteract)` is non-null. That last check means the live connection really is READ *and* the consent names a gate. It never shows when the controls are there. If the connection is READ but no gate is named (for example, mid-restart just after Act for me was turned on), it says nothing rather than guess.
- **Where it shows:** in place of the message box (`withheld_send`), in place of the approve/deny buttons on a waiting tool call (`withheld_approve`), and under a question's "Answer in VS Code." note (`withheld_answer`). Copy lives in `WriteGatePointer`:
  - Act for me off: "Sending is off for this host. Turn on Act for me in Settings › Permissions." (also "Approve and deny are off…", "Answering is off…")
  - Pro locked: "Sending needs Pro. Unlock it in Settings." / "Approve and deny need Pro. …"
  - Unsupported phone: "…isn't available on this phone: it can't run the device check that acting needs."
- **Small addition beyond the brief's wording:** the brief names the composer and approve/deny. I also added the pointer for answering a question, because it is the same gate and the same missing-control problem. It is one line, and easy to drop if you'd rather not have it.
- Tests:
  - core: `InteractionConsentTest` (each gate, gate order, and that the policy matches), `WriteGatePointerTest` (copy for each gate; nothing when the connection can act; nothing when no gate is named), `AppControllerDirectHostsTest` (CONSENT_OFF while read-only, null after Act for me is turned on and the connection is remade; null for a session that isn't connected)
  - instrumented: `WithheldControlsUiTest` (Act for me off; Pro locked; nothing when the controls are present; nothing when no gate is named)

## F2: the discovery empty state names the conditions

- It diagnoses nothing. The copy lives in `EmptyDiscovery`: "No VS Code hosts found. A host is listed here only when all of these are true:"
  1. "This app is signed in with the GitHub account that owns the tunnel." plus " You're signed in as <login>." when the login is known
  2. "The tunnel was made by VS Code's Remote Tunnel Access, or by an agent host."
  3. "VS Code or the agent host is running on that machine, with the tunnel on."
- **The login:** the app didn't know it anywhere, so this adds one call. `GitHubDeviceAuth.login(token)` calls `GET https://api.github.com/user` (`Bearer`, `User-Agent: Hostline`) and reads only `login`.
  - `AppController` asks only when the tunnel list comes back empty, once per sign-in. It keeps the login in memory only (`HostCatalog.signedInAs`) and clears it on every sign-in and sign-out.
  - A failure, a non-2xx reply, or anything that isn't a valid GitHub login (by regex) shows no login. The load never fails because of it.
  - It is injected as `AppController(accountLogin = …)` (default: asks nothing) and wired to `auth::login` in both the Android and iOS containers, so no existing test makes the call.
- Tests:
  - core: `EmptyDiscoveryTest`; `GitHubDeviceAuthTest` (request shape, null on 401, no login, or non-JSON); `AppControllerTest` (empty list → login is set and asked with the saved token, sign-out clears it; a list with hosts never asks; a lookup failure or an odd login → none)
  - instrumented: `HostSheetTest` (the conditions render; no login when unknown; "You're signed in as octocat." when known)

## F8: address entry shows the final address

- `HostAddress.check`: a scheme with no port, `ws://192.168.1.20` (and `http://`, which becomes `ws://`), now resolves to host + `DEFAULT_PORT` (`ws://192.168.1.20:9191`), the same as a bare host. It no longer falls through to port 80. `DEFAULT_PORT` is unchanged.
- `HostAddress.finalAddress(input)` returns what will be saved when it differs from what was typed. The add/edit form shows "Will connect to ws://192.168.1.20:9191" under the address field (`add_host_final_address`) before saving. Nothing shows when the address is refused or already written exactly as it will be used.
- `docs/details.md` updated.
- Tests:
  - core: `HostAddressTest` (`ws://` and `http://` with no port → `:9191`, the same as a bare host; `wss://` keeps 443; `finalAddress` cases)
  - instrumented: `DirectHostsUiTest.theAddFormShowsTheFinalAddressWithTheDefaultPortBeforeSaving`

## F9: the reconnect loop surfaces the cause

- `ConnectionTrouble.of(connection, address)`: from the 3rd failed attempt in a row (`AFTER_ATTEMPTS = 3`), `ConnState.Reconnecting` also gets "Can't reach <address>. Last error: <plain words>". Before that, and in every other state, it returns null.
- **Address:** for a direct host, the address as it is actually connected to (the checked URL, with its port). For a tunnel host, `the tunnel “name”`, because a tunnel has no address the person would recognise.
- **Error:** fixed words chosen by the error's type, searching the cause chain so OkHttp's "Failed to connect" wrapper gives way to the inner "Connection refused". Covered: refused, timed out, unknown host, no route, unreachable, TLS/certificate, HTTP upgrade refusal, socket closed, AHP timeout/protocol/RPC error, Dev Tunnels HTTP. Anything else reads "couldn't connect (ExceptionType)". **A raw exception message never reaches the screen.**
- **Where it shows:** under the reconnecting line in the host sheet's connected card, and under "Loading sessions…" in the session list, which is where a person who typed the wrong port is left waiting. `ConnectionLine` takes an optional `address`. Callers that don't pass one (chat, session, terminal and diff screens) are unchanged.
- **Retrying is unchanged:** no edit to `HostSession`.
- Tests:
  - core: `ConnectionTroubleTest` (nothing at attempts 1–2; address and error from attempt 3; other states; each error kind; an unknown error never shows its message; the direct-host address includes the default port)
  - instrumented: `HostSheetTest` (attempt 3 shows `ws://192.168.1.30:9191` and "connection refused"; attempt 2 shows nothing)

## Please check

1. **F8, `wss://` with no port keeps 443.** The brief's example is `ws://`; it doesn't say what `wss://` should do. I applied `DEFAULT_PORT` to `ws://`/`http://` only. `ws://` is accepted only for this phone or a private address, which is ahpd listening directly. `wss://` with no port is most likely a TLS reverse proxy on 443. Say if `wss://` should also get 9191.
2. **F8 changes already-saved hosts.** A saved `ws://host` with no port used to connect to port 80. The stored URL is re-checked on load and on every connect, so it will now connect to `:9191`. I can't see a real ahpd setup on port 80 behind plain `ws://`, but it is a silent behavior change for any such entry.
3. **F2, the "host connected" condition.** The tunnel listing doesn't filter by online status: a qualifying tunnel that is offline is still listed, marked offline. So "connected" is not literally a condition for appearing. I worded it as "VS Code or the agent host is running on that machine, with the tunnel on". That is true as a setup step (the tunnel and its labels exist once the host has run) without claiming offline tunnels are hidden. Please confirm the wording.
4. **F2 adds a network call** to `api.github.com/user`, made only when the list is empty. I added it to `docs/privacy-policy.md` §3 but **did not bump its Effective Date**; that is yours to set when the policy is published. The store listings don't list endpoints, so they're unchanged.
5. **F1 copy names "Settings › Permissions".** That is where the Act for me switch lives (the Permissions section applies to the connected host). The brief's example said "host settings"; I used the real location.
6. **iOS:** `IosAppContainer` now passes `accountLogin = auth::login` (the iOS compile passes). iOS always passes `supported = true`, so the `UNSUPPORTED` gate never appears there.

## Tests run

| Task | Result |
|---|---|
| `./gradlew :core-ahp:test` | **PASS**: 1786 tests, 0 failures |
| `./gradlew :app:assembleGithubDebug` | **SUCCESS** |
| `./gradlew :app:compilePlayReleaseKotlin` | **SUCCESS** |
| `./gradlew :ios-app:compileKotlinIosSimulatorArm64` | **SUCCESS** (shared UI and `IosAppContainer` compile for iOS) |
| `WithheldControlsUiTest` (instrumented, new) | **PASS** 4/4 |
| `HostSheetTest` (instrumented) | **PASS** 34/34 |
| `DirectHostsUiTest` (instrumented) | **PASS** 22/22 |
| `ChatScreenTest` (instrumented) | **PASS** 86/86 |
| `AccessibilityTest` (instrumented) | **PASS** 26/26 |
| `HomeDrawerTest` (instrumented) | **PASS** 41/41 on re-run; see note |

Notes:
- Three `AppControllerTest` cases (`signing out takes the permission back`, `a watched terminal is subscribed…`, `a session switched to while the app is out of sight…`) failed once in a filtered run while the emulator was booting on the same machine (a `HostList.Failed` → `Loaded` cast). They passed when re-run alone and in the full run above. They look load-sensitive and aren't touched by this change.
- `HomeDrawerTest`'s first run stopped after 10 tests with 1 failure. That run's report was overwritten by the next class before I read it, so I can't say which test failed or why. The class re-ran alone and passed 41/41. Treat the first run as an unexplained one-off.
- Not run: the rest of the instrumented suite (only the classes covering changed screens ran).
- The instrumented tests ran on `emulator-5554` (`Medium_Phone_API_36.1`, started headless for this run), pinned with `ANDROID_SERIAL`. A physical phone was also attached; nothing was installed on it.
- The worktree needs `ANDROID_HOME` (or a gitignored `local.properties`) for the app tasks.
