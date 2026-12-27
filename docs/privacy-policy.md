# Privacy Policy — Hostline (`com.greenjeans.ahpclient`)

**Effective Date:** December 8, 2026 (adds optional push notifications on iOS / iPadOS; Android push added December 3, 2026; previous version November 11, 2026)

Hostline ("the App", formerly "AHP Client") is an Android, iPhone and iPad client for the [Agent Host Protocol (AHP)](https://github.com/microsoft/agent-host-protocol). It lets you monitor and interact with coding-agent sessions running on your own computers via Microsoft Dev Tunnels or a direct `ahpd` WebSocket connection.

This policy covers the App on both Android (Google Play) and iOS / iPadOS (Apple App Store). Where the two differ, each platform is described separately.

## 1. Summary: Zero Developer Data Collection

- **One optional developer service, the push relay:** The developer operates no backend for your sessions, accounts or data. The one service the developer runs is the **Hostline push relay** (`hostline-push-relay.greenjeans.workers.dev`), used only if you turn on **Notifications from this host** (Android and iOS, off by default; see Section 3). It forwards notifications that are end-to-end encrypted for your device, which it cannot read.
- **No analytics, telemetry, or ads:** The App contains no analytics SDKs, no crash-reporting SDKs, no tracking identifiers, and no advertising networks. On Android the App includes **Firebase Cloud Messaging** only to receive push notifications you turn on; Firebase Analytics is not included and data collection by it is turned off. On iOS the App receives push notifications you turn on through Apple Push Notification service (APNs), part of iOS, with no third-party SDK, and does not track you as defined by Apple's App Tracking Transparency framework.
- **Your data stays between your device and your hosts:** Prompts, code diffs, terminal output, file contents, and session transcripts travel directly between your device and the agent host(s) you configure. The developer never sees, receives, or stores any of them. A push notification's words (a session's title and whether it needs you or finished) are encrypted by your host for your device before they leave the host.

## 2. Information Stored on Your Device

To function, the App stores the following data locally on your device only:

1. **Authentication Credentials and API Keys:**
   - **GitHub OAuth Device-Flow Tokens** (when you sign in with GitHub to discover your Microsoft Dev Tunnels), **Direct Host Bearer Tokens** (when you add an `ahpd` host by address), and, if you set up AI quick replies, the **API key for the AI provider you choose** (see Section 3).
   - **Android:** encrypted at rest using **AES-256-GCM** with non-exportable keys held in the **Android Keystore (`AndroidKeyStore`)**.
   - **iOS / iPadOS:** encrypted at rest with authenticated encryption under a random 256-bit key held in the **iOS Keychain** with `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, so the key never leaves the device and is never synced to iCloud Keychain or included in backups.
2. **Cached Session List:**
   - To display your recent sessions immediately on launch before a network connection settles, the App caches session titles, URIs, status values, and timestamps locally.
   - This cache is encrypted the same way as your credentials (Android Keystore / iOS Keychain key) and is erased immediately when you sign out.
3. **Push Notification Keys (only if you turn on Notifications for a host):**
   - For each host you turn Notifications on for, the App makes its own encryption key pair and secret (Web Push, RFC 8291) and an install ID for that host. They are deleted when you turn Notifications off, remove the host, or (for VS Code tunnel hosts) sign out.
   - **Android:** the App also keeps the time a push last arrived from that host, to show it on the host's card: the time only, nothing of the message. It is kept with the App's preferences (item 4), is never sent anywhere, and is deleted at the same moments as the keys.
   - **Android:** the keys, and the relay address and push token they were registered with, are encrypted at rest with an Android Keystore key the same way as your credentials and kept in a folder excluded from backups.
   - **iOS / iPadOS:** the keys, and the relay address and push token they were registered with, are kept in one **iOS Keychain** item per host with `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` (never synced to iCloud Keychain or included in backups), in a Keychain group shared only with the App's own notification extension, which reads them to decrypt a notification on the device. Your other credentials stay in the App's own Keychain group, which the extension cannot read.
4. **App Preferences & Pro Entitlement State:**
   - Local settings (theme, font size, selected host ID, per-host interaction/management switches, background monitoring and notification toggles, quick-reply provider settings, and local Pro unlock state) are stored in the App's private sandbox — DataStore/SharedPreferences on Android and `UserDefaults` on iOS.
5. **No Cloud Backup of Secrets:**
   - **Android:** Auto Backup and device-to-device transfer are disabled (`android:allowBackup="false"`).
   - **iOS / iPadOS:** encrypted credential and cache files are stored in a folder marked excluded from iCloud and device backups, and the Keychain key that decrypts them is device-only.

## 3. Direct Network Connections

Depending on how you use the App, your device communicates directly with:

- **GitHub (`https://github.com/login/device/...`, `https://github.com/login/oauth/access_token`):** Used only when you start GitHub Device Flow sign-in to obtain and refresh tokens for Microsoft Dev Tunnels. When signed in and no VS Code host is found, the App also asks GitHub's API (`https://api.github.com/user`) for your GitHub username, to show which account it looked in; only the username is read, it is kept in memory and is never sent anywhere else. Governed by the [GitHub Privacy Statement](https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement).
- **Microsoft Dev Tunnels (`https://global.rel.tunnels.api.visualstudio.com`, `wss://*.devtunnels.ms`):** Used to list and connect to your own VS Code / AHP remote tunnels over TLS (`wss://`). Governed by the [Microsoft Privacy Statement](https://privacy.microsoft.com/privacystatement).
- **Direct `ahpd` Hosts (`ws://` or `wss://`):** Connects directly to the IP address or hostname you enter (such as over your local network or a VPN/Tailscale tailnet). On iOS, the system may ask your permission for local network access the first time.
- **AI quick-reply provider (optional, off until you set it up):** If you configure quick replies with your own provider — Google Gemini (`https://generativelanguage.googleapis.com`), Anthropic (`https://api.anthropic.com`), or any OpenAI-compatible endpoint you enter, including a model running on your own network — the App sends that provider a short excerpt of the latest turn of the chat you are viewing so it can suggest replies, authenticated with your own API key. That request goes directly from your device to the provider under your own account with them and is governed by that provider's privacy policy; the developer never receives it. On Android, quick replies can instead run fully on-device with Gemini Nano, in which case nothing leaves the device.
- **Push notifications (optional, off until you turn on "Notifications from this host" for a host):** For a host running `ahpd` 0.16 or later with its push plugin, the App can register this phone so the host can tell you a session needs you, finished or failed while the App is closed. When you turn it on for a host, your device:
  - gets a push token: on **Android** from **Google Firebase Cloud Messaging (FCM)** (Firebase does not register your device at all until then) — governed by the [Google Privacy Policy](https://policies.google.com/privacy) and [Firebase's privacy information](https://firebase.google.com/support/privacy); on **iOS / iPadOS** from **Apple Push Notification service (APNs)** (the App does not register with APNs until then) — governed by the [Apple Privacy Policy](https://www.apple.com/legal/privacy/);
  - sends that push token, the platform (`android` or `ios`) and your host's public VAPID key to the developer's **Hostline push relay** (`https://hostline-push-relay.greenjeans.workers.dev`, run on Cloudflare Workers), which answers with an opaque relay address for this device; and
  - registers that relay address and this device's public encryption keys with **your own host**.

  When a session changes, your host encrypts the notification for your device, sends it to the relay, the relay forwards it unchanged through FCM (Android) or APNs (iOS), and only your device can decrypt it (on iOS, the App's notification extension decrypts it on the device; one it cannot decrypt is shown only as "Hostline: a session needs you"). **The relay, FCM and APNs cannot read the notification.** They do see delivery metadata: when a notification is sent and its size, the `Topic` value (a hash identifying the session, not its name), the `Urgency` (whether a session needs you or finished), your host's public VAPID key, and the push token the relay keeps to reach your device. The relay keeps only the mapping from the opaque relay address to the push token and host key, and deletes nothing else because it stores nothing else. Turning Notifications off (or removing the host) removes this device from your host; the relay mapping stops being used. Without Google Play services (some `github`-build installs), push is unavailable and the App suggests **Monitor in background** instead.
- **Purchases:** When you buy or restore the optional one-time **Hostline Pro** unlock (`ahp_pro_unlock`), the transaction is processed entirely by the platform store — **Google Play Billing** on Android ([Google Privacy Policy](https://policies.google.com/privacy)) or the **Apple App Store / StoreKit** on iOS ([Apple Privacy Policy](https://www.apple.com/legal/privacy/)). The developer receives no payment details and no information that identifies you.

## 4. Device Permissions

### Android
- **`INTERNET` and `ACCESS_NETWORK_STATE`:** Required to connect to your agent hosts and detect network transitions for automatic reconnection.
- **`USE_BIOMETRIC`:** Used locally via Android's `BiometricPrompt` to verify your fingerprint, face, or screen lock before approving a tool call when you enable "Act for me". Biometric authentication is handled entirely by the Android operating system; the App only receives a pass/fail result.
- **`POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, and `FOREGROUND_SERVICE_SPECIAL_USE`:** Used when you turn on **Monitor in background** so the App can keep a live WebSocket connection to your host and post local notifications when a coding-agent session needs input or finishes. Turning off **Monitor in background** or disconnecting stops the service immediately. `POST_NOTIFICATIONS` is also used to show push notifications from a host you turned **Notifications** on for (Section 3); those need no foreground service.

### iOS / iPadOS
- **Face ID / Touch ID (or device passcode):** Used via Apple's `LocalAuthentication` framework to confirm it is you before approving a tool call or managing sessions. Your biometric data is handled entirely by iOS; the App only receives a pass/fail result.
- **Local Network:** Requested only when you connect to a host or AI endpoint on your local network.
- **Notifications:** If you allow them, the App posts **local** notifications when a session needs input or finishes while it is connected; iOS only lets the App keep its connection briefly after you leave it, so these alerts are best-effort. If you also turn on **Notifications from this host** for a host (Section 3), that host can reach you through the Hostline push relay and APNs while the App is closed, end-to-end encrypted as described above. The App asks for notification permission when you first turn either on.

## 5. Data Deletion

You can delete all stored credentials, API keys, cached session metadata, and preferences at any time by:
- Tapping **Sign out** in the App's Settings, which immediately destroys the Keystore / Keychain keys and deletes the encrypted token vault and session cache; or
- Turning off **Notifications from this host**, or removing the host, which removes this device from that host and deletes the push keys kept for it; or
- **Android:** clearing storage or uninstalling the App in System Settings.
- **iOS / iPadOS:** deleting the App from your device.

## 6. Children

The App is a developer tool, is not directed at children, and collects no personal information from anyone.

## 7. Trademarks & Non-Affiliation Notice

Hostline is an independent third-party client for the open [Agent Host Protocol (AHP)](https://github.com/microsoft/agent-host-protocol) and is not affiliated with, endorsed by, or sponsored by Microsoft Corporation or GitHub, Inc. Visual Studio Code and GitHub are trademarks of their respective owners. When you sign in with GitHub to connect to a VS Code Remote Tunnel, GitHub Device Flow requests authorization for Microsoft's "Visual Studio Tunnel Service" app so that your device can query and connect directly to your own Dev Tunnels.

## 8. Changes to This Policy

If this Privacy Policy is updated, the revised version and effective date will be posted on this page and summarized in the App's **About → Privacy** sheet.

## 9. Contact

For questions about this Privacy Policy or Hostline, please open an issue in the [ahp-client-legal](https://github.com/GreenJeans/ahp-client-legal) repository or contact the developer via the support email address listed on the Google Play or App Store page.
