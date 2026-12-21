# BUILD-DONE: dual GitHub account support

Branch `feat/dual-github-accounts`, off public `main` add7f6c (#106). Built on the Windows rig. **Not pushed.**

**Status: DONE (Android + core).** All 1,811 existing `:core-ahp:test` tests still pass, none of them changed. 25 new core tests also pass.
`:app:assembleGithubDebug` builds. The 7 new instrumented UI tests **compile but were not run on a device** (see "Instrumented tests").
iOS parity is out of scope (see D7).

## Commits

| Commit | Step |
|---|---|
| `2e9d5ee` | Account store, per-slot tokens, merged discovery, per-host token source, Settings and host-sheet UI, Android wiring, 25 core tests, 7 instrumented tests |
| (this file) | BUILD-DONE.md |

## Test totals (counted from the JUnit XMLs)

The counts come from summing `tests` / `failures` / `errors` / `skipped` over `core-ahp/build/test-results/**/*.xml`.

| Run | XML files | tests | failures | errors | skipped |
|---|---|---|---|---|---|
| Baseline, add7f6c (before any change) | 142 | **1,811** | 0 | 0 | 0 |
| After `2e9d5ee` | 145 | **1,836** | 0 | 0 | 0 |

There are 25 new tests: `AppControllerAccountsTest` 17, `GitHubAccountStoreTest` 6, `SessionListCacheForgetTest` 2. The app module has no JVM unit-test
source set. Its tests are all instrumented (`app/src/androidTest`), so `:core-ahp:test` is the whole JVM suite.

**Mutation check:** I changed the tunnel session's token provider to always use slot #1. Two tests failed: `a tunnel host is connected with its own
account's token…` and `a saved host keeps its account across a restart`. I then restored the code. The no-cross-account rule is pinned by tests.

## APK

`app/build/outputs/apk/github/debug/app-github-debug.apk` (debug, github flavor, built from `2e9d5ee`)
sha256 `52bff64ba64f9bee6a3fbdf99d0264d8ae52581c2327f9734eaf8012672f3ee4`

## Instrumented tests

`GitHubAccountsUiTest` (7 tests) compiles with `:app:compileGithubDebugAndroidTestKotlin`, as do all existing instrumented suites. **None were run on
a device.** This rig has no emulator: `C:\hl\sdk` has no `emulator` package and no system image, and no device was attached (`adb devices` was empty).
An AVD definition (`pixel_test`) exists, but there is nothing installed to boot it. Per the brief, device runs are best-effort, so this is reported
rather than treated as a blocker.

## What was built (per the brief's scope)

1. **Account store.** Slot #1 stays in the existing `TokenVault` (same blob, same AAD), so an existing install needs no token migration.
   Accounts 2..N, slot #1's login, and each saved tunnel host with its owning login go into a new `GitHubAccountStore`.
   `SealedGitHubAccountStore` seals them with its own AAD and, on Android, its own Keystore key and file (`ahp-android-client.github-accounts-key.v1`, `ahp_github_accounts`).
   It has its own key so that signing slot #1 out, which destroys the vault key, cannot take the other accounts with it.
   Each slot (`AccountSlot`) has its own token pair, renewal lock and refused-refresh memory: the old `freshToken()`/`adopt()` logic, once per slot.
2. **Merged discovery.** With one account, the code path is the old one. With more, every signed-in account lists at the same time with its own token.
   `TunnelMerge` merges the results and dedupes them by tunnel id, and each `HostEntry` carries `account` (the owning login).
   An account that gets a 401 is signed out alone: its hosts move to `HostCatalog.signedOutHosts` and the other account's hosts stay listed.
   Any other failure (403, 5xx, network) shows on that account's `GitHubAccountView.problem` only.
   The last signed-in account being refused is exactly the old sign-out.
3. **Per-host identity.** `newSession` binds a tunnel session's token provider to the host's owning slot when the session is created.
   A signed-out owner makes the provider throw `AuthExpired`. It never falls back to another account. With more than one account, `connectable()`
   refuses a host whose owner is not signed in. The owning login is saved, so it survives a restart even when discovery fails.
4. **UI (Android).** With one account, Settings shows the same GitHub row plus an **"Add another GitHub account"** button.
   With two, it shows one row per account, with Sign out, or Sign in and Remove for a signed-out account, each behind a confirmation.
   The add flow reuses the device-flow dialog, with a note: GitHub approves the code as whichever account that browser is signed in to.
   The host sheet adds the owning login to each host's line only when more than one account is signed in.
   It lists a signed-out account's hosts under "Signed out" (not tappable) and shows each account's problem line.

Migration (design §Migration) works like this. The existing sign-in is slot #1. On first discovery its hosts are saved with `owner = null`, which
means slot #1. When the login becomes known, every null-owner host takes that login (see D1).

## Design questions the build answered on its own

These were not settled by the design doc or the brief.

- **D1. When slot #1's login is looked up.** The design says the login is resolved at sign-in with `/user`. An existing test pins that a
  single-account user with hosts never triggers that call (`a list with hosts never asks who the account is`), and the brief says single-account
  behaviour must not change. So slot #1's login is looked up **lazily**: when "Add another account" starts (before the device flow), or when the
  list comes back empty (the existing lookup). Until then, saved hosts carry `owner = null`, meaning "slot #1", and they take the login once it is
  known. If the lookup fails, adding an account stops with "Could not check which GitHub account is signed in now."
- **D2. Which copy wins when two accounts list the same tunnel.** The Dev Tunnels list reply does not name an owner, so "the owner's copy wins"
  cannot be read off the wire. The rule is: the account already recorded as the tunnel's owner wins, so hosts never change hands between
  refreshes; otherwise the earlier slot wins. Each account's listing only returns tunnels it owns, so this case should be rare.
- **D3. A second account's login is required.** A new slot is filed only if `/user` names its login. Without it, duplicates cannot be detected and
  host ownership cannot be keyed. If the device flow signs in an account that is already held, that slot's token is renewed in place and the
  dialog says nothing was added.
- **D4. The slot cap.** The core default is `maxAccounts = 1`. Android passes 2. The store has no limit of its own.
- **D5. Losing the last signed-in account.** When the only token-holding account signs out or is refused, the result is the old full sign-out:
  every remembered account, the saved hosts and the account store are wiped. Signing out of one account while another stays signed in keeps
  it remembered as signed out ("hosts stay listed, honestly degraded").
- **D6. Removing slot #1.** The next account becomes slot #1. The records are rewritten first and its token then moves into the vault, so a crash
  in between leaves it signed out, never mislabelled. At start, a slot #1 with neither a token nor a login gives way to the next account the same way.
- **D7. iOS.** iOS is out of scope, but the iOS shell compiles the shared `commonUi`. It gets the new screens, but `IosAppContainer` is untouched,
  so it runs on the in-memory store with the default `maxAccounts = 1`. The add button never shows there, and iOS behaves exactly as before.
  For later iOS parity: wire `SealedGitHubAccountStore(KeychainSecureBox("ahp-ios-client.github-accounts-key.v1"), …)` and pass `maxAccounts = 2`,
  mirroring `AppContainer`. That is the design doc's open question, and it needs no extra Swift.
  **Not verified:** this Windows rig cannot compile the iOS targets. All changes in shared code use APIs those files already used.
- **D8. Polling cadence.** It is the same as before, per account. Both accounts are listed in parallel on each refresh, with no staggering (the design default).
- **D9. What signing one account out takes with it.** Its connected hosts are disconnected (`stopAndForget`). Their push registrations are taken
  back (`hostRemoved`, for every host known to belong to that account). The session list cache is wiped only if it holds one of that account's
  hosts (new `SessionListCache.clearIfFor`). The tunnel hosts' shared consent switch (`interaction`) is **not** reset while another account stays
  signed in: there is still one consent for all tunnel hosts, as before.
  On Android, signing **slot #1** out destroys the vault key, which the session list cache shares (unchanged wiring). The cached list of the other
  account's host then becomes unreadable and is dropped at its next load. That costs only the cached list, never a sign-in.

## Not done / follow-ups

- Instrumented tests have not been run on a device (see above).
- iOS wiring (D7).
- The pre-existing quirk where a renewal that finishes after a sign-out puts the token back in slot #1 is preserved as it was.
  It is not fixed here, so that single-account behaviour stays identical.
