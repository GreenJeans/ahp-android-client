# BUILD-DONE: editable saved hosts + ahpd default port 9191

Branch `feat/editable-hosts-and-port`, off public `main` 1870d59. Not pushed.

**Status: DONE.** Both changes are in. `:core-ahp:test` passes, `:app:assembleGithubDebug` succeeds, and the new and affected instrumented UI tests pass on an emulator.

## Commits

| Commit | Step |
|---|---|
| `33dbc12` | Change 1: `HostAddress.DEFAULT_PORT` 9187 -> 9191, comment updated; add-dialog help text and placeholder now use the constant; tests; `docs/details.md` |
| `ca54732` | Change 2 (core): `AppController.editDirectHost` + `EditHostResult`, `directHostHasToken`; controller tests |
| `b017a3a` | Change 2 (UI): Edit action and edit form in Settings and the hosts sheet; UI tests |
| (this file) | BUILD-DONE.md |

## Change 1: default port 9191

- `DEFAULT_PORT = 9191` in `core-ahp/.../direct/HostAddress.kt`, with a KDoc comment saying it is ahpd's standard port and that an explicit port is always kept as written.
- **Correction to the brief:** the brief says HostSheet's help text and placeholder already used the constant. They didn't: both had `9187` typed in directly. Both now use `${HostAddress.DEFAULT_PORT}` and show 9191 (checked by `DirectHostsUiTest.theAddFormSaysAhpdsStandardPort`).
- Explicit ports are unchanged: `192.168.1.20:9187` and `ws://192.168.1.20:9187` still parse to `:9187` (new test in `HostAddressTest`; an edit test also keeps an existing `:9187` entry as it is).
- Not changed on purpose:
  - `DemoAhpHost.URL` (`ws://localhost:9187/demo`) is an internal marker for the offline demo, which the app finds by matching that URL. Changing it would orphan demo entries already saved.
  - Historical verification records in `docs/verification/extensions.md`, `docs/extensions-spec.md` and `docs/spec.md` say ahpd 0.14/0.15 used port 9187. They are dated records, so I left them as written. **Please check:** they say ahpd 0.14.0 *defaulted* to 9187 (Oct 2026). Either ahpd's default changed since then or those records are wrong. The 2026-12-18 field check supports 9191 for the current ahpd.

## Change 2: editing saved hosts in place

**Direct hosts: full edit.**
- `AppController.editDirectHost(id, name, address, token: String?)`:
  - It updates the same entry at the same index in the saved list, so the id stays the same. The consent tier (keyed by id), the last-used mark (`lastId`), the list position and the session-list cache (`cacheKey = id`) all stay.
  - The address goes through `HostAddress.check` and the same duplicate-address check as add, leaving out the host itself. A refused edit changes nothing.
  - Token: `null` or blank keeps the saved one; anything else replaces it. If saving the list fails, the previous token is put back.
- Next connect uses the new address: `connectable()` already looks the host up by id in the saved list, and the token is read from the vault when connecting. So even a stale `HostRef` held by the UI connects with the edited address and token (tested). The app caches no endpoint.
- If the host is connected when its address or token changes, that connection is ended (it was made to the old endpoint). A rename alone updates the name in `state` / `connectedHosts` without reconnecting.
- UI: an Edit (pencil) button sits on each saved direct host's row, in Settings > "Hosts you added" (all saved hosts, including the connected one) and in the hosts sheet's list. It opens the same form as Add (`HostFormDialog`, shared by `AddHostDialog` and `EditHostDialog`), filled in with the current name and address, with a Save button.
- Token in the form: following the app's existing rule that a token is never displayed, the saved token is **not** filled into the field. The form says "A token is set. Type a new one to replace it, or leave this empty to keep it." (or "No token is set."). An empty field keeps the token. Clearing a saved token from the edit form isn't offered; removing and re-adding the host still does that. Say if you want a "clear token" control.

**Tunnel hosts: no rename. The data model has nowhere to keep one.** Tunnel hosts aren't saved entries. `HostList.Loaded` is rebuilt from the Dev Tunnels listing on every load, `TunnelInfo.name` comes straight from discovery, and the only thing stored per tunnel host is the last-host id and consent. There is no per-entry display-name store to override. Adding one would be a new persisted model (an id -> name map) plus discovery-merge logic. That is close to the out-of-scope discovery/tunnel-flow work, so I didn't add one, and the tunnel rows show no editable fields.

## Tests run and results

| Task | Result |
|---|---|
| `./gradlew :core-ahp:test` | **PASS**: 1760 tests, 0 failures, 0 errors |
| `./gradlew :app:assembleGithubDebug` | **SUCCESS** |
| `./gradlew :ios-app:compileKotlinIosSimulatorArm64` | **SUCCESS** (shared UI compiles for iOS) |
| `DirectHostsUiTest` (instrumented) | **PASS** 21/21 |
| `HostSheetTest` (instrumented) | **PASS** (51 tests across both classes ran; the only failure was a test bug in my new placeholder test, fixed, and the class re-ran 21/21) |

New core tests (`AppControllerDirectHostsTest`):
- edit in place: same id, name/address/token saved, same position, last-used kept, tier untouched; the next connect uses the new address and token even through the stale pre-edit reference
- untouched token (null and blank) survives and is what the next connect sends
- refused address, duplicate address and unknown id are rejected; the saved entry and token are unchanged
- editing to its own address isn't flagged as a duplicate; explicit `:9187` is kept
- a failed save changes neither the host nor its token (old token put back)
- connected host: a rename is shown in place with the same session; an address change ends the connection

New UI tests:
- the add form shows 9191
- edit fills in the form and says a token is set
- untouched token sends `null`
- a typed token replaces the saved one
- a refused edit keeps the form open
- no Edit button without a handler
- editing from the sheet updates the row in place without connecting

Emulator note: the shared `emulator-5554` was being restarted and taken over by another session (fleet-fork instrumentation). The UI tests ran on a separate `-read-only` instance of `Medium_Phone_API_36.1` on port 5580, which was shut down afterwards. The worktree needed a `local.properties` (sdk.dir, gitignored, copied from a sibling worktree).

## Not run

- The full instrumented suite (only the two affected classes). `AccessibilityTest` uses `HostSheet` / `SettingsScreen` with the new parameters left at their defaults (no Edit button), so it should be unaffected, but I didn't run it.
