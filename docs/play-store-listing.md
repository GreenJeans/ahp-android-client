# Google Play Console & Release Packaging Guide (`P1`, `P3`, `M4`)

This guide contains the exact copy, questionnaire answers, and build commands needed to publish **Hostline** (`com.greenjeans.ahpclient`) to Google Play Internal / Closed Testing and Production.

---

## 1. Building a Signed Release AAB / APK (`P1`)

[`app/build.gradle.kts`](../app/build.gradle.kts) automatically signs the `release` build type when all four signing credentials are supplied via environment variables or Gradle properties (`-PAHP_KEYSTORE_FILE=...` or `~/.gradle/gradle.properties`), and falls back to an unsigned shrunk build when they are absent (so CI never breaks).

### Create an Upload Keystore (once)
```powershell
keytool -genkeypair -v `
  -keystore "$HOME\.android\ahp-upload-keystore.jks" `
  -storetype JKS `
  -keyalg RSA -keysize 4096 -validity 10000 `
  -alias ahp-upload
```

### Build Signed App Bundle (`.aab` for Google Play) and APK (`.apk`)
```powershell
$env:AHP_KEYSTORE_FILE = "$HOME\.android\ahp-upload-keystore.jks"
$env:AHP_KEYSTORE_PASSWORD = "<keystore-password>"
$env:AHP_KEY_ALIAS = "ahp-upload"
$env:AHP_KEY_PASSWORD = "<key-password>"

.\gradlew.bat :app:bundlePlayRelease :app:assemblePlayRelease
```
- Signed Play Store bundle: `app/build/outputs/bundle/playRelease/app-play-release.aab`
- Signed release APK: `app/build/outputs/apk/play/release/app-play-release.apk`
- R8 mapping file (upload to Play Console for deobfuscated stack traces): `app/build/outputs/mapping/playRelease/mapping.txt`

### Release Notes for `v0.2.0` (`versionCode 3`) — Play Console "What's new" (`<= 500 chars`)
```text
<en-US>
• AHP Client is now Hostline!
• AI quick replies (on-device Gemini Nano & cloud providers) + live #, /, and @ host completions
• File & image attachments in chat
• Reader view, pinned last message bar, jump-to-reply, and instant chat cache
• Hierarchical Chat Switcher for forks, side chats & sub-agents
• Pre-approval risk & file diff previews on tool calls
• MCP server controls, customizations toggles & Host Automations
• Live streaming terminal tails & windowed delivery for huge chats
</en-US>
```
*(496 characters including `<en-US>` tags; 479 characters inside tags. See [`CHANGELOG.md`](../CHANGELOG.md) for the full release changelog.)*

---

## 2. Store Listing Copy

- **App name (<= 30 chars):** `Hostline: AHP Client`
- **Short description (<= 80 chars):**
  `Monitor, review diffs, and steer your coding-agent sessions from your phone.`
- **Full description (<= 4000 chars):**
  ```text
  Your coding agents are running on your machine. Hostline puts them on your phone — watch them work, and with Hostline Pro, chat with them and approve their tool calls.

  Getting connected takes a minute: sign in with GitHub and pick your machine. Hostline reaches it through Microsoft Dev Tunnels (VS Code Remote Tunnel Access) — no VPN to set up, no ports to forward, nothing to paste. Prefer to run your own host? Connect straight to an ahpd WebSocket server over your LAN or Tailscale tailnet instead.

  FREE TIER (READ-ONLY MONITOR)
  • Sign in with GitHub and connect to your VS Code Remote Tunnel — or connect directly to an ahpd host by address
  • Watch live streaming transcripts, tool calls, reasoning steps, and real-time terminal tails
  • Full-screen Reader View, pinned prompt bar, and per-view word-wrap & table-fit controls
  • Inspect per-chat changesets, file diffs, canvases, annotations, and host terminals
  • Search and filter sessions by status, repository, or keyword with instant chat caching
  • No developer servers or telemetry. Direct ahpd connections go straight to your machine; Dev Tunnels connections go through Microsoft's tunnel service.

  PRO UNLOCK (ONE-TIME PURCHASE)
  • Act for me: send and steer prompts with file/image attachments, answer agent questions, and approve or deny tool calls with pre-approval risk & diff previews (protected by your phone's biometric / screen-lock check)
  • AI quick replies & live completions: on-device Gemini Nano or cloud AI quick-reply suggestions plus live host #, /, and @ completions
  • Look after sessions: start new sessions, rename sessions, manage MCP servers & customizations, control host automations, discard changeset edits, and manage forks/side chats
  • Background monitoring & notifications: get an on-device alert when your agent session finishes or needs you, even with the app in the background — and deny a tool call or answer a question straight from the notification (approving is done in the app). While a session is being watched, Android shows an ongoing notification, and it clears when the connection closes.
  • Quick Settings tile to toggle background monitoring from the notification shade
  • Concurrent multi-host connections across multiple machines

  DISCLAIMER
  Hostline is an independent third-party client for the open Agent Host Protocol and is not affiliated with, endorsed by, or sponsored by Microsoft Corporation or GitHub, Inc. Visual Studio Code and GitHub are trademarks of their respective owners. VS Code tunnel connections rely on Microsoft's Visual Studio Tunnel Service and your own GitHub/VS Code account; direct ahpd WebSocket hosts connect independently.
  ```

---

## 3. One-Time In-App Product (`M4`)

In **Play Console -> Monetize with Play -> Products -> In-app products -> Create product**:

- **Product ID:** `ahp_pro_unlock` *(must match [`BillingGateway.PRODUCT_ID`](../core-ahp/src/main/kotlin/dev/ahpclient/app/ProEntitlement.kt))*
- **Name:** `Hostline Pro Unlock`
- **Description:** `One-time unlock for sending prompts, biometric tool approvals, session management, background notifications, and multi-host connections.`
- **Status:** Active
- **Price:** One-time non-consumable (recommended **\$4.99 – \$9.99 USD**).

### License Testing (Free Test Purchases on Your Phone)
In **Play Console -> Settings -> License testing**, add your Google account email address to the License Testers list. Once added, tapping **Purchase Pro** on a release/closed-track build opens the Google Play test purchase sheet (which lets you simulate `Approve`, `Decline`, or `Slow test card — approves after a few minutes` without charging your card).

---

## 4. `FOREGROUND_SERVICE_SPECIAL_USE` Declaration (`P3`)

In **Play Console -> Policy and programs -> App content -> Foreground service permissions**:

- **Declared permission:** `FOREGROUND_SERVICE_SPECIAL_USE`
- **Subtype in `AndroidManifest.xml`:**
  `Live connection to the user's own coding-agent host, to alert when a session needs them`
- **Use-case explanation (copy-paste into Play Console):**
  ```text
  Hostline connects directly to the user's own self-hosted coding-agent workstation (via WebSocket over Microsoft Dev Tunnels or a local/VPN ahpd server) using the Agent Host Protocol. Most such hosts (VS Code Remote Tunnel Access, and ahpd servers without its push plugin @ahpd/push 0.16+) have no way to send a push notification, so for them the app can only detect when a long-running coding agent pauses for user approval/input or finishes its task by keeping the user-initiated WebSocket connection open while the user switches to another app or locks their phone. For a host that does run @ahpd/push, the user can instead turn on push notifications for that host (Firebase Cloud Messaging), which needs no foreground service.

  The foreground service (MonitorService) runs ONLY when the user explicitly turns on the "Monitor in background" switch of a connected host, in the Hosts sheet (or via the app's Quick Settings tile), displays an ongoing notification showing the connected host and status, and stops immediately when the user turns the switch off or disconnects.
  ```
- **Video link requirement:** Record a 20–30 second screen recording showing:
  1. Opening Hostline connected to a host.
  2. Opening the **Hosts** sheet and toggling **Monitor in background** ON, on the connected host's card.
  3. Pulling down the Android notification shade to show the ongoing `"Monitoring <host>"` foreground service notification and an `"Input needed"` or `"Session finished"` alert.
  4. Toggling **Monitor in background** OFF and showing the ongoing notification disappearing immediately.

---

## 5. Data Safety Form Answers (`P3`)

In **Play Console -> Policy and programs -> App content -> Data safety**:

1. **Does your app collect or share any of the required user data types?**
   - Select **Yes** (amended 2026-11-25; published). Exactly one data type is declared:
     - **Messages → Other in-app messages** (the cloud AI quick-reply text): collected + shared, purpose **App functionality** only, **optional**, **processed ephemerally = Yes**, **encrypted in transit = Yes**.
   - **Amendment needed with the push release (Hostline push, design `b86e36a`; not yet entered in the console):** add
     - **Device or other IDs** (the FCM push token, and the Firebase installation ID the Firebase Messaging SDK creates): **collected**, not shared, purpose **App functionality** only, **optional** (only when the user turns on "Notifications from this host"), **processed ephemerally = No** (the Hostline push relay keeps the push token mapped to an opaque relay address and the host's public VAPID key so it can forward notifications), **encrypted in transit = Yes**. The relay runs on Cloudflare Workers as the developer's service provider.
     - Notification content is **not** declared as collected: the user's own host encrypts each notification for the device (RFC 8291) and the relay and FCM forward ciphertext they cannot read. Routing metadata visible to the relay/FCM (timing, size, a per-session `Topic` hash, `Urgency`, the host's public VAPID key) is described in the privacy policy, Section 3.
     - SDK disclosure: **Firebase Cloud Messaging** (`com.google.firebase:firebase-messaging`), auto-init off until the user turns push on; no Firebase Analytics.
   - Follow-ups: account creation = "My app does not allow users to create an account"; external login = **No** (GitHub sign-in is tunnel auth, not an app account); optional deletion question left blank.
   - *Reasoning for everything else staying undeclared:* authentication tokens (`GitHub` OAuth device token, direct host bearer tokens) remain exclusively on the user's device (encrypted in `AndroidKeyStore`), and session data is transmitted only between the user's device and the user's own configured host endpoints — never received by the developer. The one exception is the optional cloud AI quick-reply text, which the user sends to the AI provider they configure; that is what the declared data type covers.
2. **Privacy Policy URL:**
   - Publish [`docs/privacy-policy.md`](privacy-policy.md) to the standalone public [`GreenJeans/ahp-client-legal`](https://github.com/GreenJeans/ahp-client-legal) repo using [`tools/publish-legal-docs.ps1`](../tools/publish-legal-docs.ps1), enable GitHub Pages on `ahp-client-legal`, and paste `https://greenjeans.github.io/ahp-client-legal/privacy-policy` under **Policy and programs -> App content -> Privacy policy**. (The full Privacy Policy and Open-Source Licenses are also built into the app behind the **About** button on the Sign-In and Settings screens.)
3. **App Access Instructions for Play Reviewers:**
   - Under **App content -> App access**, explain that the app connects to a user's self-hosted Agent Host Protocol server (`ahpd`) or VS Code Remote Tunnel, and provide either:
     - Instructions for exploring the sign-in / direct-host setup (`Connect to a host directly`) and Settings UI without an external host, or
     - A read-only demo `wss://` direct host address + bearer token running a sample session during review.
   - Note for reviewers regarding GitHub Sign-In:
     ```text
     Hostline is an independent client for the open Agent Host Protocol (https://github.com/microsoft/agent-host-protocol). Users can either connect directly to an ahpd WebSocket host by address ("Connect to a host directly" — no GitHub account required) or sign in with GitHub via OAuth Device Flow to discover their own VS Code Remote Tunnel Access hosts, which requests authorization for Microsoft's "Visual Studio Tunnel Service" GitHub app used by VS Code Remote Tunnel Access.
     ```
