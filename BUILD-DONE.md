# BUILD-DONE: host import/export

Branch `feat/host-import-export`, off public `main` 205ccd1 (#107). Built on the Windows rig. **Not pushed.**

**Status: DONE (core, Android, iOS code).** All JVM tests pass, both Android flavors build, and the iOS Kotlin compiles for device and simulator.
**The file flows have not been run on any device**, Android or iOS (see "Not run").

## Commits

| Commit | What |
|---|---|
| `6036617` | Codec, controller methods, Settings UI, Android and iOS file flows, tests, changelog |
| (this file) | BUILD-DONE.md |

## Test totals (summed from `core-ahp/build/test-results/**/*.xml`)

| Run | XML files | tests | failures | errors | skipped |
|---|---|---|---|---|---|
| Baseline, 205ccd1 | 145 | **1,836** | 0 | 0 | 0 |
| With `6036617` | 147 | **1,857** | 0 | 0 | 0 |

21 new tests: `HostExportCodecTest` 9, `AppControllerDirectHostsTest` +9, `ImportSummaryTest` 3. No existing test was changed.

Also green: `:core-ahp:check` (includes the coverage gate), `:app:assembleGithubDebug`, `:app:assemblePlayDebug`,
`:app:compile{Github,Play}DebugAndroidTestKotlin`, `:ios-app:compileKotlinJvm`, `:ios-app:compileKotlinIosArm64`, `:ios-app:compileKotlinIosSimulatorArm64`.
The final run split the test classes over 4 JVMs with a throwaway init script outside the repo; no build file changed.

APK (debug, github flavor): `app/build/outputs/apk/github/debug/app-github-debug.apk`
sha256 `92a88e898c89ca7dfd945573bfb6751ef314a6dbea38e3b6dd8e3c052f17eb95`

## Not run

- **Android instrumented tests**: `HostFilesUiTest` (6 tests) compiles but was not run. A phone was attached over wireless adb; it was left alone,
  because a test run replaces, and can remove, the app installed on it.
- **iOS**: compiled only. There was no Xcode link, simulator or device. The share sheet and document picker need a hand check on iPhone and iPad.
- **By hand on Android, worth doing**: save, share (to Drive or mail), import, and cancel out of each system screen.

## Deviations from the brief

1. **`exportHosts()` and `importHosts()` are `suspend`.** The vault and the store are suspend APIs, so the brief's plain signatures were not possible.
2. **`exportHosts()` throws** (`IOException`, `VaultCryptoException`) when the vault store cannot be read, instead of writing a file that silently lacks tokens.
   Shared UI turns that into a message. If the vault finds its blob undecryptable it discards it (existing behaviour), and hosts then export without tokens.
3. **The driver seam follows `rememberAttachmentPicker`, not `StoreBillingDriver`/`SecureBox`.** `HostFileDriver` is an interface in shared UI, with a
   `rememberHostFileDriver` per platform. That is the app's existing seam for system file screens, and on Android the result survives the activity being recreated.
4. **`ImportSummary` has a count the brief does not list**: `notSaved`, for usable entries this device could not store.

## Design questions I answered myself

- **D1. Save and share on Android are two buttons** in the warning dialog. iOS has Share only, since its share sheet includes Save to Files.
- **D2. A shared file sits unencrypted in the app's private cache on Android**, because the receiving app reads it later. It is replaced by the next share, and
  deleted when the app comes on screen more than an hour later. It is served by a non-exported `FileProvider` limited to that one folder. On iOS the
  temporary file is deleted when the share sheet finishes. "Save to a file" makes no temporary copy.
- **D3. The export text is made only after a destination is chosen** for Save, so tokens never enter Android's saved instance state.
- **D4. An unquoted (non-string) token makes the entry invalid**, instead of adding the host without it. Empty, null or absent means tokenless.
- **D5. Messages never repeat an address or quote the file**, since either may hold a token. Invalid entries are named by host name, or "Entry N".
- **D6. A URL repeated inside one file** counts as already present; the first one wins. An existing host's name and token are never overwritten.
- **D7. Entries past the limit are still checked**, so a duplicate or invalid one is counted as that, not as over the limit.
- **D8. A saved host list that fails to write** undoes the import: nothing added, tokens removed from the vault, all counted as not saved.
- **D9. An import runs to its end once started**, even if the screen goes away, so no token is orphaned in the vault.
- **D10. Limits and leniency**: files over 1 MB or not UTF-8 are not read; a byte order mark is accepted; unknown fields are ignored (that is also what
  keeps permission claims out). At most 20 invalid reasons are shown, then "and N more".
- **D11. "Export hosts" is disabled** when the demo host is the only one, or there are none.
- **D12. Refactor**: the save step of `addDirectHost` moved into `fileDirectHosts`, which import also uses, so the two share one path.

## For the coordinator to decide

- **Privacy text.** `docs/privacy-policy.md` and in-app About → Privacy describe tokens as encrypted on the device. Neither mentions that the person can now export
  them unencrypted. I left both alone as outside the brief; they probably want a sentence before release.
- **Device check before export.** Export is not behind biometrics. The brief asks only for the warning.
- The version was not bumped; the changelog entry is under Unreleased.
