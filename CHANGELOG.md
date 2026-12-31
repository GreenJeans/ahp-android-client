# Changelog

## Unreleased

### 0.2.7 (Android `versionCode 10`)
- Settings is regrouped so related choices sit together, and hints name the sections by their new names.
- The new-session screen lists recent sessions, search finds sessions outside the current filters, and a "Now" line marks the running turn in a chat.
- Notifications are three channels (Needs you, Verdict, Finished); Finished is silent, grouped, and off until chosen.
- A stall in reading host responses on the device is fixed.

### Search covers every session
- Searching the sessions list also finds sessions that the filters or the Archived toggle keep out of it (older than the recent window, started elsewhere, archived, on another chosen facet). They are listed under **"Outside your filters"**, below the matches in the list, and the filters stay as they are. "No sessions match" is now said only when no listed session does.

### Where "now" is in a chat
- While a turn runs, a line marked **"Now"** separates it from everything already finished. Its place is the host's own: between the chat's finished turns and its running one. No clock is involved. When nothing is running there is no line, and none when the running turn is the whole chat.
- While the host is not being heard from (offline, reconnecting, or a kept copy is shown) the line says "Running when last seen" instead.

### Three classes of notification (Android)
- Session notifications are now three channels in the phone's settings: **Needs you**, **Verdict** and **Finished**. "Sessions that need input" is now Needs you and "Finished sessions" is now Finished; what you set for either on the phone is kept.
- **Finished is silent, and several are grouped into one line.** If you changed that channel's settings on the phone, Android keeps yours, sound included.
- **Finished is off until you choose it, for pushes too.** A host with "Notifications from this host" on used to push every finished or failed session; now it does only with "Alert when any session finishes" on for the host, or "Alert when done" for the session. Those alerts no longer need Monitor in background when the host's push is on.
- **Needs you** names the kind of ask and the host ("Needs you: approval on dev-box").
- **The lock screen shows the class and the host only**, never a title, a question or the status of a reply.
- **A notification clears itself when its subject is resolved elsewhere**, one that came by push included: as soon as the app is connected to the host and sees it. An ask that comes both by push and from monitoring buzzes once.
- **Verdict** is ready for hosts that push one; none does yet.

### Recent setups on the New session page
- Under the choices, New session lists the agent and folder pairs used most recently on the connected hosts, naming the host when there is more than one. Picking one fills in the choices above; it starts nothing. They come from the session lists the app already has, so nothing more is asked of a host, and with none the page says so. The rest of the page is unchanged.

### Fixed
- **An account with no tunnels no longer breaks the Hosts list.** The Dev Tunnels service answers an empty estate with an empty object (no tunnel list at all); discovery read that as a malformed response and showed the raw error under "Other hosts". A missing tunnel list now reads as no tunnels.
- **HTTP answers are read where they arrive.** A call used to hand the open response back to whoever asked, so reading the body could land on Android's main thread. The body is now read and closed on the HTTP client's own thread, and only the finished result crosses over — a transport call is safe from any thread, as the interface now states.

### Settings grouped by task; notification switches on the host
- Settings is now five groups: **Notifications, Accounts, Appearance, Interaction, About, legal and Pro**. Each setting is in one place only.
- **"Notifications from this host", "Monitor in background" and "Alert when any session finishes" moved to the host**: they are on each connected host's card in the Hosts sheet, and no longer in Settings. Settings → Notifications lists the hosts with what each is set to, and leads there.
- **Monitoring and finished alerts are now each host's own choice.** They were one switch for the whole app. What you had on stays on for every host until you turn a host off; on a new install every host starts off. Stop on the monitoring notification turns off the host it names. With several hosts connected only the one shown is monitored, as before, and the switch on the others now says so.
- **The push switch says when a push last arrived** from that host, or that none has been recorded, so a switch that is on over a dead path shows. Only the time is kept, on the phone, and it goes when the switch is turned off or the host is removed. Not recorded on iOS yet, and the switch says that.
- Hints that pointed to "Settings › Permissions" now say "Settings › Interaction".

### 0.2.6 (Android `versionCode 9`)
- Quick replies say what they fill in: every suggestion button is named for the message it puts in the box, and Settings says a tap fills the box rather than sending. (Closed-test feedback, December 28.)
- A short "New to this?" note on the sign-in screen and the empty host list explains what a host is.
- Waiting cards in the inbox carry the same parts in the same order, and the needs-you counts use the sessions' own words.

### Quick replies say what they fill in
- Quick-reply buttons whose name did not match the message they put in the box are renamed: "Yes, go ahead" is "Use your recommendation", "Check edge cases" is "Any untested edge cases?", "Run tests" is "Run unit tests", "Let's adjust…" is "Do this instead…", and "Change approach…" now shows that its message is one to finish. The messages themselves are unchanged.
- Settings says that tapping a suggestion fills the message box rather than sending, and that On demand is a sparkle button.
- AI providers are told that each button's name must describe its own message.

### What a host is
- The sign-in screen and the empty host list have a short "New to this?" note: what a host is, that Hostline is the phone client for it, and how to get one. Nothing else on either screen changed.

### Waiting cards in the inbox
- **Each waiting card has the same parts in the same order**: the ask in one line, where it comes from, how long it has waited, what it blocks, the request itself, and the choices. AHP does not record what a request blocks, so that line reads **"Blocks: not recorded"**; it is never left out and never guessed. Cards are ordered by longest waiting, and the list says so.
- **Nothing is decided on text that was cut.** A request that does not fit the card has "Read to decide" in place of the buttons; tapping it shows the request whole, with the buttons under it. Requests with file changes, too many or too long choices, several at once, or more text than can be shown are decided in the session. A request this app cannot handle says "Needs the desk", and why.
- **Buttons say what they do** ("Approve Run in Terminal"), or use the host's own words, never shortened.
- **The live request is checked before anything is sent**, and again after the device check. If it was decided, changed or withdrawn elsewhere, nothing is sent and the card says what happened. The card then shows "Sending…" and "The host accepted it", or why not, and leaves the list only when the host's list says so. While a host cannot be reached its buttons are off, with the reason.
- **Notifications no longer have an Approve button** (Android and iOS). The protocol does not say whether what a tool call does can be undone, so it is treated as something that cannot, and approving is done in the app. Deny stays, in the host's words if it offers its own refusal, and so does answering a single text question, unless the request was too long to show whole. The Android lock-screen version, which hides the request, has no buttons.

### Session gates, counted and named honestly
- Labels that count the sessions waiting on you, or head a list of them, now say "N session gates": the line at the head of the sessions list, its filter chip, the time group, the inbox button (spoken), the inbox heading, the monitoring notification and the Quick Settings tile. "All caught up" and "Nothing needs you" became "No session gates", since the app knows only about sessions on connected hosts. A single session's state is still "Needs you".
- An empty inbox says "Session gates not known yet" until every connected host is online and has sent its list.
- The Quick Settings tile and the monitoring notification count an archived session that waits on you, as the inbox and the alerts already did, so their count matches the cards. The tile names the host it counts.

### How long a session has waited on you
- The age on a "Needs you" session, in the sessions list and the inbox, counts from when this app first saw the request that is pending, not from the session's last change. A rename or other activity no longer resets it, and a new request starts over. With several pending, the oldest counts.
- The protocol puts no time on a request, so one that was already pending when the app first connected counts from then.

### Export and import hosts
- **Settings → Hosts you added → "Export hosts" / "Import hosts"**: the hosts added by address, as one JSON file (`hostline-hosts`, version 1) that can be edited by hand and restores them on another install or device. Android saves it through the system file screen or shares it; iOS uses the share sheet (which has Save to Files) and the document picker.
- **The file holds the hosts' connection tokens, unencrypted**, and the export says so before a file is made. GitHub accounts, their tunnel hosts, permissions and the built-in demo are never in it.
- An import adds what it can and says what it did: added, already present, invalid (with the reason) and over the 20-host limit. Imported hosts get new ids and start with no permission to act, whatever the file says. A file of another format or version is refused whole.

### Needs-you line in the sessions list (0.2.5, Android `versionCode 8`, iOS build 8)
- The head of the sessions list says how many of the connected host's sessions wait on you ("2 sessions waiting on you on <host>"), counted from the same session list and the same test the input-needed notifications use, so the line and the notification shade agree. A session counts once however many requests it has stacked up.
- Shown only while the host is online and its own session list has arrived; while connecting, reconnecting, offline or before the list arrives there is no line at all, never a false zero. With nobody waiting it is a quiet, non-tappable "All caught up".
- Tapping the line lists only the waiting sessions, live: an answered session leaves the list at once. A "Waiting on you" chip clears it. The filter is not saved with the session filter, and the saved facets do not hide waiting sessions while it is on.
- The words live in one place (`NeedsYouCopy`) for review.

### Push notifications from ahpd hosts (Android; design `b86e36a`)
- **"Notifications from this host"** (Settings → Background): a per-host switch, off by default and Pro-gated, for hosts running `ahpd` 0.16+ with `@ahpd/push`. When on, the host tells this phone when one of your sessions needs you, finishes or fails, even with the app closed — no foreground service needed. Disabled with the reason on older hosts ("Needs ahpd 0.16+ with push"), while notifications are blocked, or on a phone without Google Play services (which is pointed to "Monitor in background").
- **End-to-end encrypted**: each host gets its own P-256 key pair and auth secret on the phone (sealed with Android Keystore). The host seals every notification for this phone (Web Push, RFC 8291); the Hostline push relay and Firebase Cloud Messaging forward it and cannot read it. A message that cannot be opened shows a fixed "Hostline: a session needs you", never its contents. Tapping a notification opens the session only if the host whose key opened it lists that session (connecting to that host first on a cold start), otherwise that host's inbox.
- **Policy**: Notifications are a consent of their own, not a tier. The two `@ahpd/push` methods (`x-ahpd/push/put`, `x-ahpd/push/remove`) are admitted only with it, and a new method-level check (`CapabilityPolicy.checkParams`) holds them to this install's own id, a `webpush` record for `android` at the Hostline relay, and nothing else; `resourceRead` of a `push:` address is refused unless it is `push://vapid` with the consent on.
- Registration is re-asserted on every connection (and re-put if the host dropped it); turning the switch off, removing the host, or Pro lapsing takes the device back. A host that does not allow the relay shows the `"relayHosts": ["hostline-push-relay.greenjeans.workers.dev"]` line to copy for its operator; a host whose roles refuse it says so. If the phone's push token changes while a host is offline, that host's alerts pause until the app next connects to it (the relay has no update-token call).
- Privacy policy, in-app About → Privacy, Play Data Safety notes and the FGS justification are updated for the relay and Firebase Messaging.

### Push notifications from ahpd hosts (iOS / iPadOS; design `b86e36a`)
- The same per-host **"Notifications from this host"** switch on iOS: off by default, Pro-gated, `platform: ios` records through the same relay `/subscribe` call, re-asserted on every connection. Turning it on asks for notification permission first; while notifications are blocked in iOS Settings the switch is disabled with that reason. No APNs token is requested until a host's Notifications are turned on; turning the last one off (or Pro lapsing) unregisters from APNs.
- **Keys**: each host's P-256 key and auth secret are a Keychain item (`AfterFirstUnlockThisDeviceOnly`, never synced or backed up) in a shared access group read by the new **HostlinePush Notification Service Extension**. The app's own group stays first, so the existing vault keys keep their place and stay unreadable to the extension.
- **Decryption in the extension** (CryptoKit, no Kotlin): strict RFC 8188 bounds as on Android, RFC 8291 Appendix A and ahpd vectors in `iosApp/HostlinePushTests` (`cd iosApp && swift test`). A message no host's key opens and reads is shown as the fixed "Hostline: a session needs you". Tapping one that opened connects to the host whose key opened it and opens the session only if that host lists it, else its inbox.
- Privacy policy, in-app About → Privacy, `PrivacyInfo.xcprivacy` (APNs token → Device ID, App Functionality, not linked) and the App Store listing notes are updated. iOS marketing version 0.2.4 (build 5), in step with Android.
- Fixed the iOS build, broken since the GitHub flavor read Android's `BuildConfig` from shared UI.

### Protocol negotiation
- **Negotiates up to AHP 1.1.0**: `initialize` now offers `1.1.0`, `1.0.0`, `0.9.0` (library vendored at 1.1.0, whose own `SUPPORTED_PROTOCOL_VERSIONS` omits 1.1.0, so earlier builds offered only `1.0.0`/`0.9.0` and every host settled on 1.0.0).
- **1.1.0 features gated on the negotiated version**: `chat/configChanged` (the chat's mode and approvals) and windowed delivery (`flowControl` on `subscribe`, `channel/credit`) are sent only when the host negotiates 1.1.0, as the spec requires. At 1.0.0 the chat's mode and approvals show read-only and chats load without windowed delivery. `root/configChanged` (the automations switch) is a 0.1.0 action and is unaffected. Receiving is unchanged.
- **Automations master switch** (#83).
- **Quick replies: prompt-injection guard** (#85): agent text is delimited in the quick-reply prompt and a data-not-instructions guard is always appended.
- **Policy reconcile** (#87, #88): the capability policy and its docs in `docs/spec.md` were reconciled (e.g. `root/configChanged` is MANAGE-admitted).
- Restored the separate "Look after sessions" consent: "Act for me" (INTERACT) and "Look after sessions" (MANAGE) are independent switches again, as documented. Users who had the combined switch on keep both consents; no re-grant needed.

## v0.2.4 (`versionCode 7`) — 2026-11-27

### Protocol 1.1.0
- **Vendored AHP sources updated from protocol 1.0.0 to 1.1.0** (upstream `clients/kotlin` at v1.1.0): windowed delivery for large chats, unknown-members round-tripping (forward-compatible with hosts already speaking newer protocol versions), and current channel shapes. Hostline negotiates 1.1.0 with current VS Code and ahpd hosts; older hosts still negotiate down cleanly.
- **Session config changes apply as typed actions**: `chat/configChanged` is now decoded by the protocol library instead of read from the raw envelope, so model/effort/approval changes made on the host show up reliably. One visible edge: an off-spec string `"true"` for `replace` now coerces to boolean true (the old raw path ignored it).

## v0.2.3 (`versionCode 6`) — 2026-11-19

### Model picker
- **Model, effort and context read as separate choices**: the picker no longer runs models and every setting value together as one long radio list. Models sit in a short list that opens at the one in use; under it, always in view, each setting (effort, context size) is one row of chips.
- **Effort shows once**: the VS Code host lists `reasoningEffort` (and `autoTier`) as copies of `thinkingLevel` (and `tier`) for older clients; the copy is now left out.
- **The context a message runs with is never hidden**: "Default" used to stand in for the host's default, which can be the small context (the host sets it from VS Code's own setting). The default value is now named and marked "(default)" in the picker, and the model button always shows the effort and context that will be sent, e.g. "Claude Sonnet 5.5 · High · 200K".

### Settings
- **Send feedback row**: Settings now has a feedback row that opens a mail to the beta feedback address.

## v0.2.2 (`versionCode 5`) — 2026-11-17

### New session
- **New session is a page shaped like the chat it starts**: the long dialog of radio lists is gone. Where the agent works sits at the top as chips (host when several are connected, folder, agent harness, then the host's own settings such as isolation (folder or worktree) and starting branch), each opening a short sheet. The message box at the bottom holds the task, Add context (files), the custom agent, mode and approvals (Allow all in the warning colour), and the model with its settings such as effort. One send starts the session after the device check and hands the task to its chat, so a new session is never left half started. The page opens on the host's first agent and most recent folder, so a task can go with no extra taps.

## v0.2.1 (`versionCode 4`) — 2026-11-12

### GitHub distribution
- **GitHub flavor with Pro included during the beta**: a new `github` product flavor alongside `play` (see `docs/github-distribution.md`). The GitHub build is distributed from GitHub Releases and installable via Obtainium; Google Play Billing does not work in a sideloaded APK, so Pro is included free in this flavor for the beta period. The Play flavor is unchanged. A tag-triggered workflow (`.github/workflows/release-apk.yml`) builds the signed GitHub APK and publishes it to Releases.
- **Build task names changed**: adding flavors renames the release tasks — Play is now `:app:assemblePlayRelease` / `:app:bundlePlayRelease`, GitHub is `:app:assembleGithubRelease`.

## v0.2.0 (`versionCode 3`) — 2026-11-06

### Rebrand
- **AHP Client is now Hostline** (`U9`): Updated launcher name, Quick Settings tile, in-app headings, biometric prompts, and Play Store listing (`Hostline: AHP Client`) while preserving the `com.greenjeans.ahpclient` application ID so existing installs and Pro purchases carry over seamlessly.

### New Features
- **AI & On-Device Quick Replies (`#25`, `#26`, `#27`, `U3`, `U8`)**:
  - Generate context-aware quick-reply suggestions on-device with **Gemini Nano** or via configurable cloud AI providers (Google AI, OpenAI-compatible, Anthropic) with live model discovery.
  - Inline sparkle **Suggest** button inside the message field (`U3`) and persistent dismissal state per chat (`#60`).
- **File & Image Attachments (`N3a`, `#37`)**:
  - Attach up to 5 files or images (`<= 5 MB` each, `<= 8 MB` total) from the Android system document picker when sending, editing, or retrying messages, with model vision support checks.
- **Slash Commands, Mentions & Live Host Completions (`#24`, `N2`, `N3b`, `#43`)**:
  - Local `/` slash-command and `@` agent autocomplete plus live host-backed `completions` for `#` file references, `/` command arguments, and `@` mentions that attach host-resolved context chips.
  - Dynamic autocomplete (`sessionConfigCompletions`) for `enumDynamic` fields when starting a new session (`N2`).
- **Long-Chat Navigation & Full-Screen Reader View (`U1`, `U2`, `#41`, `#60`)**:
  - **In-memory chat cache (`U1`)**: Returning to recently viewed chats is instant and preserves your exact scroll position when the live snapshot arrives.
  - **Pinned last-message bar & reply jump (`U2`)**: Keep your most recent prompt pinned at the top while scrolling long agent turns, and jump straight to the first line of the agent's latest reply with one tap.
  - **Reader View (`U2`)**: Tap **Read** on any completed turn to open a clean, distraction-free full-screen view with the final answer at the top and intermediate progress notes neatly folded underneath.
  - **Steady scroll under touch (`#60`)**: Touching the transcript holds the list steady while a turn streams instead of pulling rows out from under your finger.
- **Hierarchical Chat Switcher & Sub-Chat Navigation (`U5`, `#45`, `#53`, `#60`)**:
  - Replaced the flat multi-chat tab bar with a **Main chat** chip and an **N other chats** bottom sheet grouped into *Waiting on you*, *Forks*, *Side chats*, *Started by you*, *Other chats*, *Chats the agent uses* (collapsed by default), and *Hidden chats* (behind a toggle).
  - Added inline turn provenance links on turns that spawned forks or side chats, plus collapsible sub-chats and a condensed view toggle in the sessions drawer (`#60`).
- **Pre-Approval Risk Assessment & Diff Preview (`P1`, `#33`, `#34`)**:
  - Pending tool confirmation cards now display the host's safety/risk assessment, MCP server contributor attribution, and a preview of proposed file diffs before you tap **Approve** or **Deny**.
- **Environment Customizations & MCP Server Controls (`#24`, `#30`, `P2`)**:
  - Inspect session plugins, MCP servers, skills, instructions, prompts, agents, hooks, and server tools.
  - Start, stop, or background MCP servers and toggle session-scoped customizations on or off (`session/customizationToggled`).
- **Host Automations (`P7`, `#56`, `#58`)**:
  - Browse the host's scheduled and event-triggered automations from the navigation drawer, inspect recent runs and open their sessions, toggle automations on or off (with confirmation before changing scheduled/event automations), and cancel running executions.
- **Live Terminal Streaming & Host Terminals (`U7`, `P8`, `#47`, `#49`, `#57`)**:
  - Running shell/terminal tool calls in chat now stream a live 12-line terminal tail as output arrives (`U7`).
  - Browse and open root-level host terminals (`RootState.terminals`, including VS Code `agenthost-terminal:/<id>` channels) in read-only mode from the drawer (`P8`).
  - Structured terminal command headers showing working directory (`cwd`) and exit code badges (`P3`).
- **Per-Chat Changesets, Diff Operations & Session Management (`#29`, `P3`, `P5`, `#48`, `#59`)**:
  - Inspect per-chat changesets (`Branch`, `Uncommitted`, `Session`, `Working Set`) and perform resource-scoped changeset actions (such as discarding changes) on individual files or full changesets.
  - Rename sessions in place and manage session working directories (`P5`), with automatic filtering of temporary, scratch, and deleted worktree folders from recent folders (`#59`).
- **Canvases, Annotations & Token Telemetry (`#30`, `P4`, `#60`)**:
  - View per-turn and per-chat token usage and cost telemetry (ignoring unitless Copilot premium-request credits unless currency-qualified).
  - Open live interactive **Canvas** channels and inspect/add/remove **Annotations** comment threads from the session details sheet (`P4`).
- **Windowed Delivery for Large Chats (`P9`, `#54`, `#55`)**:
  - Flow-controlled windowed delivery (`channel/snapshot`, `channel/frame`, `channel/credit` over a 4 MiB window / 1 MiB frames) so very long chat transcripts load smoothly without hitting single-message WebSocket limits.
- **Word Wrap & Table Fit Controls (`U6`, `#46`, `#53`)**:
  - Per-view word-wrap toggles remembered across restarts for code blocks, tool output, file viewer, terminal, and file diffs, plus a **Fit columns to width** toggle on wide Markdown tables.

### Bug Fixes & Hardening
- **Model numeric settings & default model selection (`#36`, `#48`)**: Support numeric model configuration options (such as `contextSize` for long-context tiers) and automatically select the host's first listed model with its defaults when none is reported.
- **Multi-host & sign-in improvements (`#29`, `#52`, `#58`)**: Sign in to GitHub in place while connected to a direct host; tap any connected host card in the host sheet to bring it to the front without reconnecting; preserve "Act for me" setting across Pro entitlement round-trips.
- **Read state & accessibility (`#42`, `#50`, `#60`)**: Automatically mark chats and sessions as read when viewing the latest message; clip rows cleanly below the pinned message bar so screen readers never focus 1px slivers; verified UI controls at 200% font scale.

---

## v0.1.0 (`versionCode 2`) — 2026-10-31
- Upgraded Google Play Billing Library to `8.0.0`.
- Initial closed testing release (`com.greenjeans.ahpclient`) with VS Code Remote Tunnel & direct `ahpd` connectivity, live session transcripts, biometric-gated tool approvals, checkpoints/forks/inline turn editing, background monitoring service, and in-app legal/privacy disclosures.
