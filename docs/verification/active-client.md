# Phase 0: does the host route a tool call to a client that is not VS Code?

Date: 2026-11-08 · Branch: `agent/phase0-active-client-spike` · Spec: nexus `docs/proposals/2026-11-08-hostline-nexus-integration-spec.md`, section 6.1

**Result: yes.** The host accepts this app's probe as an active client, offers its tool to the agent, tags the agent's call to the client, and passes the client's answer back. When the client drops mid-call, the host fails the call after about 30 seconds and the turn carries on.

## What was run

`:core-ahp:probe --spike-active-client <folder> --spike-variant both --spike-claim set --spike-model claude-sonnet-5.5`, with the production connector and a new internal `CapabilityPolicy.SPIKE_ACTIVE_CLIENT` tier. `READ`, `INTERACT` and `MANAGE` still refuse `session/activeClientSet` (`CapabilityPolicyTest`, "the Phase 0 spike tier allows only the active-client calls…").

| | |
|---|---|
| Host | VS Code (stable) agent host on this machine, reached through its dev tunnel `re1lw1zrrff4`, the way the phone reaches it |
| Agent | `copilotcli`. `claude` and `codex` were offered and not run |
| Model | `claude-sonnet-5.5` (1,000,000-token context) |
| Session | A new throwaway session in a folder outside any git repository. Each run created one and disposed it; nothing was left behind |
| Methods that left the device | `initialize`, `createSession`, `subscribe`, `dispatchAction`, `disposeSession` |
| Capture | `captures/phase0-both2.jsonl` (gitignored; holds only the throwaway chats) |

Order of the final run: the probe makes a session, sends `session/activeClientSet` with one tool (`phone_echo`, one string argument `text`), starts a turn asking the agent to call it once with `phase0-ping` and repeat the result, and either answers the call (echo) or closes the socket (hang).

## Echo

| Step | Seen |
|---|---|
| `session/activeClientSet` | Echoed by the host with the probe's origin. `activeClients` listed `Hostline Phase 0 spike` with `tools=[phone_echo]`. Accepted while the session was still `creating` |
| Host log | `Active client <id> now contributes to chat <chat>` |
| Agent calls the tool | `chat/toolCallStart`, then `chat/toolCallReady`. Every state of the call carries `contributor: { kind: "client", clientId: <probe's id> }` |
| Confirmation | Status `pending-confirmation`; the session also gained an `inputNeeded` entry. The probe sent `chat/toolCallConfirmed` for its own call and the host accepted it; status went to `running` |
| The probe answers | `chat/toolCallComplete` with one text block `echo:phase0-ping` |
| Outcome | Status `completed`; the agent's reply was `echo:phase0-ping`; `chat/turnComplete` |

## Hang (client drops mid-call)

| Time | Seen |
|---|---|
| 17:35:27.5 | The probe confirms its own call; status `running`. The probe closes the socket at once and waits 20 s |
| 17:35:48.5 | A second connection reads the session. The host **still lists the dropped client** and the call is still `running`; the turn is still active |
| 17:35:57.7 | The host fails the call itself: `success: false`, `Client <id> disconnected before completing phone_echo`, code `failure`. It then dispatches `session/activeClientRemoved` for the dropped client |
| 17:36:01.6 | The agent gets the failure as the tool result and finishes: `chat/turnComplete` |

So the host reaped the client about 30 seconds after the drop (one run; the drop time is the confirm frame, so it is an estimate to within a second or two).

## Earlier runs that did not reach the tool

Two runs sent the prompt and ended with `No response was returned. Send your message again to retry.` The host log for both has `compaction_static_context_blocked`: "Static system messages and tool definitions exceed the model's usable context budget". A new session loads every configured MCP server, and the tool list was too large for the default model (the host's `auto`, which advertises no context size). The probe sent no model on those two runs. Hostline's own live check (`docs/verification/protocol-completion.md`) recorded the same error on a plain first message and left the cause unconfirmed, so this may be that cause; not confirmed, and `ModelOptions.inUse` means the app names the host's first listed model (here `auto`, the one with no advertised context). Naming a model with a large context removed the error for the probe. Whether `spawn-session` and the app's new-session flow are affected was not tested.

## Not tested

| Not tested | Why it matters |
|---|---|
| VS Code attached to the same session (tools merged or replaced) | Decides whether the phone and VS Code can both contribute tools |
| A reconnect inside the 30 s | Decides whether a brief network drop loses the call |
| Autopilot or allow-all permission levels | May skip the host's confirmation, so the model calls a phone tool with no human step |
| One client setting or removing another client's entry | Behind the spec's T16. The probe's removal from a second connection was accepted, but the entry was already gone, so it shows nothing |
| `createSession { activeClient }` (the `--spike-claim create` path) | The other way to take the role; built and unit-tested, not run live |
| `claude` and `codex` agents, VS Code Insiders, `ahpd` | Only `copilotcli` on stable VS Code was run |
| A client-published plugin (`customizations` on the active client) | Whether the agent loads a client's skill, for the spec's presence plugin |

## Cost

Four prompts were sent over the day: two ended in the context error before any tool call, two (echo, hang) completed. Whether the host bills a turn that ends in that error was not checked.
