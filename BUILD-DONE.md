# BUILD-DONE: Needs-you age from the standing request's episode

Branch `feat/needs-you-episode-age`, off the baseline commit `65c8f40` (public `main` 36cc24e). Built on the Windows rig. **Not pushed.**
(This replaces the BUILD-DONE.md of the previous build, host import/export, which was in the baseline.)

**Status: DONE.** A "Needs you" row's age counts from when this client first saw the oldest request still pending. All tests pass. It has not been run on a device.

## Read first: where the brief and the code differ

1. **`GlanceOrder.kt` does not exist in this tree**, and neither does any "age-in-state" or the "entered input_needed at" comment the brief quotes from it and `SessionListModel.kt`.
   They are probably in the fork. Here the only displayed age is `SessionRow.whenText`, built in `SessionListModel.row` and shown by both the sessions list and the inbox cards. That is what changed.
   The fork port must also give its own `GlanceOrder` the episode start.
2. **`InboxItem.stamp` was deliberately left as `modifiedAt`.** The brief asked for the episode start there, but the stamp is never shown: `InboxReader` uses it to decide when to re-read what a session waits for.
   With an episode start in it, a replaced request would not be re-read, the card could keep the old request's words and buttons, and the tracker would not learn of the new request. A test pins this.
3. **The session list does not name the pending request.** `SessionSummary` has only a status; the ids are in `SessionState.inputNeeded`, which arrives only for sessions the app has subscribed to. See "Known limit".

## Identity keys (`WaitingEpisodes.keyOf`)

Tracking is per request; the fingerprint fallback was not needed. The age uses the oldest standing request.

| Request | Key |
|---|---|
| Tool confirmation | chat URI + `toolCallId` |
| Confirmation of a tool's result | the same, under a different prefix: approving a call and approving its result share a `toolCallId` but are two requests |
| Chat input | chat URI + `ChatInputRequest.id` ("stable request identifier" in the generated type, so no text hash) |
| Tool sign-in | chat URI + `toolCallId` |
| Tool confirmation in a state this client does not know | the `inputNeeded` entry's `id` |
| Unknown request kind | the raw `id`, or the whole payload if it has none |
| Client tool execution | ignored: the protocol does not count it as input needed |

## Where the tracker hooks in

`WaitingEpisodes` (new, `core-ahp` state; clock injectable, default `instantNow`) is owned by `HostSession` and fed by the two existing stores. No new host subscription, read or polling.

- `RootStore.mutate` → `onSessions`: starts an episode when the list first says a session waits, and drops it when it stops waiting or is gone. A list restored from the phone's cache starts nothing.
- `SessionStore.seed` / `apply` → `onRequests`: names the requests. The first naming inherits the start the list gave; after that a new id starts now, and a cleared one is dropped.
- Output: `HostSession.episodes.since` → `HostSessionEntry.waitingSince` (set in `AppRoot`) → `SessionListModel.row`. With no stamp the row falls back to `modifiedAt`.
- `WaitingEpisodesByHost`, held by the Android and iOS containers, keeps a host's clocks when the user leaves it and connects again. In memory only.

Rows ordered by "Created" still show the creation date, waiting or not. Sort order, finished rows, RecentFolders, counts and notifications are unchanged.

## Known limit

If a request is replaced while the session is not subscribed **and** the list never shows it leaving "needs input" (for example during a dropped connection), the row keeps the earlier start until the session is next read: by opening it, by the inbox, or by the background notifier.
Fixing that would need extra reads, which the brief rules out, or the upstream `requestedAt`.

## Tests (summed from the JUnit XMLs)

| Module | XML files | tests | failures | errors | skipped |
|---|---|---|---|---|---|
| `:core-ahp:test` | 148 | **1,872** | 0 | 0 | 0 |
| `:app:test` | 0 | 0 | 0 | 0 | 0 |

- 1,872 = the brief's baseline of 1,857 + 15 new, all in `WaitingEpisodesTest`. The baseline was not re-run here. No existing test was changed.
- `:app:test` passes but is empty: the app module has no unit test sources (Gradle reports NO-SOURCE), only instrumented tests.
- The run used 4 test JVMs through an init script outside the repo.

| Required test | In `WaitingEpisodesTest` |
|---|---|
| 1. Age from first appearance | `a waiting row counts from the request's first appearance, not from modifiedAt` |
| 2. Unrelated change does not reset | `an unrelated change while the same request stands does not reset the clock` |
| 3. Replaced request | `a request replaced by a different one starts a new episode` |
| 4. Cleared, then new | `a cleared request removes the stamp and a later one starts fresh` |
| Oldest wins | `the oldest standing request is the one that counts` |

Also compiled: `:app:compile{Github,Play}DebugAndroidTestKotlin` and `:ios-app:compileKotlinIosSimulatorArm64`.
**Not run:** the Android instrumented tests, and the app itself on Android or iOS. The wiring in `AppRoot`, `SessionsDrawer` and the two containers is compiled only.

## PORT-MANIFEST (every file changed vs the baseline)

| File | Change |
|---|---|
| `core-ahp/src/main/kotlin/dev/ahpclient/state/WaitingEpisodes.kt` | **new**: tracker, keys, per-host holder |
| `core-ahp/src/main/kotlin/dev/ahpclient/state/RootStore.kt` | feeds the list to the tracker |
| `core-ahp/src/main/kotlin/dev/ahpclient/state/SessionStore.kt` | feeds `inputNeeded` to the tracker |
| `core-ahp/src/main/kotlin/dev/ahpclient/state/HostSession.kt` | `episodes` parameter (before `note`), passed to both stores |
| `core-ahp/src/main/kotlin/dev/ahpclient/state/SessionFilter.kt` | `HostSessionEntry.waitingSince` |
| `core-ahp/src/main/kotlin/dev/ahpclient/state/SessionListModel.kt` | `whenText` of a waiting row |
| `core-ahp/src/main/kotlin/dev/ahpclient/state/Inbox.kt` | passes `waitingSince` to the row; `stamp` doc |
| `core-ahp/src/main/kotlin/dev/ahpclient/state/RelativeTime.kt` | `format` overload taking an `Instant` |
| `core-ahp/src/test/kotlin/dev/ahpclient/state/WaitingEpisodesTest.kt` | **new**: 15 tests |
| `app/src/commonUi/kotlin/dev/ahpclient/ui/AppRoot.kt` | collects `episodes.since`, stamps the entries |
| `app/src/commonUi/kotlin/dev/ahpclient/ui/SessionsDrawer.kt` | `waitingSince` parameter, for the "Waiting on you" filter and the single-host list |
| `app/src/main/kotlin/dev/ahpclient/AppContainer.kt` | one tracker per host |
| `ios-app/src/iosMain/kotlin/dev/ahpclient/IosAppContainer.kt` | the same |
| `CHANGELOG.md` | Unreleased entry |
| `BUILD-DONE.md` | this file |
