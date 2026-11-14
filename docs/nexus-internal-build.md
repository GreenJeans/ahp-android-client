# The internal Nexus build

This branch, `agent/phase-a-phone-decisions`, is an **internal, long-lived build** of Hostline with the Nexus phone tools (the Provide-tools
switch, presence, the decision card, the notifier, the `mobile-context` plugin). It is not a feature branch waiting for a merge.

## Never push it, never release it

- It is **never pushed to the public remote** `origin` (github.com/GreenJeans/ahp-android-client), and **never released**: not to Google Play,
  not to GitHub Releases or Obtainium, not to TestFlight or the App Store.
- Ordinary fixes and features go to `main` (on their own branches) and flow down into this branch by rebase. Nothing from here goes up, except
  by deliberately porting a change to its own branch off `main`.

## What it is on a phone

| | Released Hostline | This build |
|---|---|---|
| Application id | `com.greenjeans.ahpclient` | `com.greenjeans.ahpclient.nexus` |
| Launcher label | Hostline | **Hostline (Nexus)** |
| Quick Settings tile | Hostline | **Hostline (Nexus)** |

It installs beside the released app and never replaces or updates it. The Android Keystore key and the saved settings (the Provide-tools
switch, presence, hosts) belong to the application id, so after installing it **the phone must be paired again** (a new decision key: re-run
the Nexus `phone-pair.mjs` for it) and the settings set up again. Debug builds have Pro unlocked by default.

Build and install a debug build, for example `.\gradlew.bat :app:assemblePlayDebug`, or run the emulator tests with
`.\tools\run-device-tests.ps1 -Serial emulator-5554` (it uses the id above). `InternalBuildInstrumentedTest` fails if the id or a label changes.

## Guardrails

1. **Application id and label**: `app/build.gradle.kts` (`applicationIdSuffix`, and `resValue` for `app_name` and `monitor_tile_name`).
2. **No release artifacts**: `build.gradle.kts` fails any `assemble`, `bundle`, `package` or `link` task of a release build type before any task
   runs. That includes plain `assemble` and `build`; use `check` and the debug tasks. There is no override. If it is ever needed, the guard
   has to be removed in a commit that says why.
3. **No accidental push** (local git config, not in the repository, so set it again in a fresh clone):
   `git config branch.agent/phase-a-phone-decisions.pushRemote no-push-internal`. A plain `git push` from this branch then fails because that
   remote does not exist. An explicit `git push origin <branch>` is not stopped by this, so do not type it.

Not covered: nothing stops an iOS release build from Xcode on a Mac beyond the `link...Release...` check above, which has not been run
there. Do not archive an iOS build from this branch.

## Keeping it in step with main

1. `git fetch origin`, then keep a backup ref: `git update-ref refs/backup/agent-phase-a-phone-decisions-<date> HEAD`.
2. `git rebase origin/main` (or onto the fix branch that is waiting to merge). Never `git stash`.
3. The usual conflicts are in `app/src/commonUi/.../AppRoot.kt` and `MainActivity.kt`, where `main` and this branch each add a trailing
   parameter or argument. Keep both. A change that touches `AppRoot` must not read `BuildConfig` in `commonUi`, which iOS also compiles.
4. Check: `:ios-app:compileKotlinJvm`, `:core-ahp:check` (the coverage gate), `:app:assemblePlayDebug`, `:app:assembleGithubDebug`, the
   androidTest compile, and the emulator classes with `tools/run-device-tests.ps1` (emulators only, by serial).
5. Do not push the result.
