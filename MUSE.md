# Hostline — agent guide

Native client for VS Code coding-agent sessions over Microsoft's
Agent Host Protocol (AHP). Package `com.greenjeans.ahpclient`.

## Modules

- `app` — Android app (Compose). Flavors: `play` (store build,
  Pro via IAP `ahp_pro_unlock`) and `github` (Pro included free).
- `core-ahp` — Kotlin Multiplatform core: protocol client, state
  stores, capability policy. Shared by Android + iOS.
- `ios-app` — Gradle KMP module for the iOS app; built by the Xcode
  project `iosApp/AhpClient.xcodeproj`.

## Build & test (JDK 21 + Android SDK; builds run on the Mac)

- Core tests: `./gradlew :core-ahp:test`
- Compile check: `./gradlew :app:compilePlayReleaseKotlin`
- Play bundle: `./gradlew :app:bundlePlayRelease`
- GitHub APK: `./gradlew :app:assembleGithubRelease`
- iOS: simulator target via `iosApp/AhpClient.xcodeproj` (it builds
  the `:ios-app` Gradle module).

## Hard rules

- **Vendored protocol sources are generated — never edit:**
  `core-ahp/src/ahpProtocol/kotlin/com/microsoft/agenthostprotocol/`
  (`Ahp.kt`, `Reducers.kt`, `generated/*.generated.kt`). They are
  re-vendored wholesale from upstream `clients/kotlin` at a spec
  tag; local adaptations live outside them (KMP time helper,
  `kotlin.jvm.JvmInline` imports are re-applied at vendor time).
- **Capability policy is the security boundary.** Every action the
  client can dispatch is gated in `CapabilityPolicy` by tier
  (READ / INTERACT / MANAGE) with content checks. New write paths
  add a policy entry + tests; never bypass it.
- **Releases:** bump `versionCode`/`versionName` in
  `app/build.gradle.kts` + a `CHANGELOG.md` entry in the same PR.
  The `v*` tag must equal `versionName` or the release workflow
  fails. Signed Play AABs are built by the maintainer only.
- **iOS versioning:** bump `iosApp/Configuration/Signing.xcconfig`
  (`MARKETING_VERSION` + build number) with each release that ships
  on iOS. It is independent of the Android version (iOS 0.2.0/build 4
  vs Android 0.2.4/7 at time of writing).
- **Store copy lives in `docs/`** (`play-store-listing.md`,
  `app-store-listing.md`) — change copy there first, then push to
  the consoles. Never claim "first/only" AHP client.

## Working conventions

- One named branch per change; PRs against `main`.
- Council-built changes (design in shared-knowledge): the PR body
  cites the pinned design SHA; stop and flag on anything the
  build brief doesn't settle instead of guessing.
- Tests accompany every new code path; invariant-style tests
  (a test that fails without the change) are the standard.
