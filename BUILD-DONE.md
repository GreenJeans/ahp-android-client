# BUILD-DONE: GitHub sign-out is link-local

Branch `fix/github-signout-scope`, off `main` bc37a01 (PR #103). Not pushed.

**Status: DONE.** `:core-ahp:test` passes (1,794 tests, 0 failures, 0 skipped), and `:app:assembleGithubDebug` builds.

## Root cause

`AppController.signOut()` (`core-ahp/src/main/kotlin/dev/ahpclient/app/AppController.kt`, line 1675 before this fix) always called
`endSignIn(notice = null, offerRevoke = true)`. `endSignIn` (now line 1984) is the full "back to the sign-in screen" teardown:

- line 1992–1994: `allLiveSessions()` → `_connectedHosts = emptyList()` → `stopAndForget()` on **every** live session, direct hosts
  included;
- line 2003: `_state` is replaced with `AppState.SignedOut`, so `AppRoot` swaps the whole app for `SignInScreen`. This is the "app
  died" part. No exception or process kill was involved: it was a deliberate whole-app reset run for a GitHub-only action;
- then `afterSignOut()` → `monitorSettings.setEnabled(false)` turned off background monitoring, which was still watching the direct
  hosts.

The controller already had the right scoped path. `dropSignInKeepingConnection()` (line 2018) drops the token, the vault, and the tunnel
sessions, keeps the direct sessions, and moves the focus to a direct host if a tunnel host was in front. But only the refused-sign-in
paths (`loadHosts` / `launchWatch` on `AuthExpired`) used it. The user's own Sign out never did.

Ruled out: no crash path. The key and cache writes after a vault wipe are caught (`KeystoreSecureBox.seal` recreates the key, and
`HostSession.saveCatalog` catches everything). The direct-host vault uses its own Keystore alias, so `vault.clear()` doesn't touch
direct tokens.

## Fix (10 lines, `AppController.signOut`)

If any live host is a `HostRef.Direct`, `signOut()` now runs `dropSignInKeepingConnection()` and then `safeClearCache()`. The cache is
cleared for the same reason `endSignIn` clears it: no tunnel session titles stay on the phone. Then it returns. It doesn't show the
sign-in screen and doesn't run `afterSignOut`, so monitoring stays on for the direct hosts. With no direct host connected, the behavior
is unchanged: `endSignIn`, the sign-in screen with the revoke offer, then `afterSignOut`. Auth wasn't redesigned. The fix is in shared
`core-ahp`, so iOS gets it too.

Trade-offs worth knowing:
- In the direct-host-kept path, the "revoke on GitHub" offer isn't shown, because that offer lives on the sign-in screen, which no
  longer takes over.
- Clearing the one-host session-list cache also drops a direct host's cached list until that host's list next changes. In production
  the vault wipe has already destroyed the key that blob was sealed with, so this costs nothing beyond what sign-out already cost.

## Regression tests (`core-ahp/src/test/kotlin/dev/ahpclient/app/AppControllerDirectHostsTest.kt`)

These run at the controller seam with scripted connectors (`ScriptedConnector`), not a live direct host.
- line 550, `signing out of github while a direct host is connected leaves that connection and the screen alone`: signed in with
  tunnels listed and the laptop direct host connected and Online, then `signOut()`. Asserts that the state is the same `Connected`
  instance, that no `SignedOut` state was ever emitted, that the session is still Online on its one original socket, that
  `connectedHosts` is still just the laptop, that `hosts.list == NotSignedIn` (tunnel discovery is empty), that the GitHub vault is
  Absent, that the direct token is intact, and that `afterSignOut` ran 0 times.
- line 582, `signing out of github with a tunnel host and a direct host connected ends only the tunnel connection`: tunnel and direct
  both connected, with the tunnel in front. After sign-out the tunnel session is Stopped, the direct session is Online and in front,
  `connectedHosts == [laptop]`, and the list is NotSignedIn.

"No process-level failure" is covered the way `runTest` covers it: an uncaught exception in `backgroundScope` (the controller's scope)
fails the test.

Both tests failed before the fix: the first got `SignedOut(step=Idle, notice=null, offerRevoke=true)`, and the second found the direct
session `Stopped`. Both pass after it. The existing sign-out tests (no direct host connected: sign-in screen, revoke offer,
`afterSignOut` runs) still pass unchanged.

## Totals

- `:core-ahp:test`: **1,794 tests, 0 failures, 0 errors, 0 skipped** (JVM). The 1,766 public baseline was measured at 26db256 (PR
  #100). PRs #101–#103 added tests since then, and this change adds 2. I didn't run a separate count at bc37a01.
- `:app:assembleGithubDebug`: built. I copied `local.properties` (just `sdk.dir`, untracked) into this worktree from a sibling worktree
  so Gradle could find the SDK.

## APK

`app/build/outputs/apk/github/debug/app-github-debug.apk`
sha256 `c330ee31eea5f7322e84154707ef7dc9cf4b361e90734399bd0abc4ba56327ff`

## Not verified

I haven't checked on a device. The in-app repro (pve2, foil, mac-spike, rig) still needs a manual pass with this APK.
