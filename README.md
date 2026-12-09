# Hostline (ahp-android-client)

[![Release](https://img.shields.io/github/v/release/GreenJeans/ahp-android-client)](https://github.com/GreenJeans/ahp-android-client/releases)
[![License: MIT](https://img.shields.io/badge/license-MIT-green.svg)](LICENSE)

Hostline is a native client for VS Code agent sessions on Android and iOS, built on the open
[Agent Host Protocol](https://github.com/microsoft/agent-host-protocol) (AHP) and the same Dev Tunnel
that backs **Remote Tunnel Access** (the blue **A** in VS Code) and `vscode.dev/agents`.

Hostline is listed on Microsoft's official
[Agent Host Protocol implementations page](https://github.com/microsoft/agent-host-protocol)
as the first mobile client.

<p>
  <img src="store-assets/app-store/iphone-6.9/01-live-agent-chat.png" width="250" alt="A live agent chat in Hostline">
</p>

The approval and diff views are in the [look and feel doc](docs/look-and-feel.md#screenshots).

## What it does

- Watch VS Code agent sessions from your phone: live transcripts, tool calls, and each session's changed files, down to a line-by-line diff.
- Get pinged when a session needs your input or finishes.
- Act, when you choose to: send a message, answer the agent's questions, approve or deny a tool call, stop the agent. Off by default and behind a switch; approvals also sit behind your phone's own unlock.
- Look after sessions: mark read, archive, start a new chat or session. A second switch, also off by default.
- Connect to VS Code hosts over Dev Tunnels, or to a host added by address, such as `ahpd`.

## Install

- **App Store** (iOS, live): [Hostline: AHP Client](https://apps.apple.com/us/app/hostline-ahp-client/id6833331117). Pro is a one-time $4.99 unlock in the app.
- **Google Play** (closed testing for now): join the [test group](https://groups.google.com/g/ahp-client-testers), then [opt in](https://play.google.com/apps/testing/com.greenjeans.ahpclient) and install from the Play Store. Pro is a one-time $4.99 unlock in the app.
- **GitHub** (Android, no Play account needed): install with [Obtainium](https://github.com/ImranR98/Obtainium) — Add App, paste `https://github.com/GreenJeans/ahp-android-client` — or download the APK from [Releases](https://github.com/GreenJeans/ahp-android-client/releases). The GitHub build includes Pro free; it is signed with our own key, so it cannot update over a Play install (uninstall first if you switch channels). Details: [`docs/github-distribution.md`](docs/github-distribution.md).

## Look and feel

Material 3 with the system's dynamic colour on Android 12+ (a fixed scheme below that). The
side menu is the home page; a session opens over it with a tab for each chat. A chat reads
like a messaging app: what you said on the right, each thing the agent wrote across the
width, and each run of its steps folded to one line that opens. Details live in bottom
sheets, and the changes a session made sit in the bar, one tap from a line-by-line diff.

The full screen-by-screen detail is in [`docs/look-and-feel.md`](docs/look-and-feel.md).

## More

- [docs/spec.md](docs/spec.md): the plan, acceptance criteria, and progress log
- [docs/look-and-feel.md](docs/look-and-feel.md): more screenshots and the full screen-by-screen detail
- [docs/details.md](docs/details.md): module map, hosts added by address, build and device tests, the live probe, pinned versions, and the full security model
- [Releases](https://github.com/GreenJeans/ahp-android-client/releases)
- [ahp-devtunnel-cli](https://github.com/GreenJeans/ahp-devtunnel-cli): a command-line client for the same protocol. A sibling to Hostline, not a part of it: same protocol, different job.
- More from the same author: [capngreenjeans.com](https://capngreenjeans.com) · [Sponsor on GitHub](https://github.com/sponsors/GreenJeans)

License: MIT (see `LICENSE`).
