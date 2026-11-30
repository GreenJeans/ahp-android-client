#!/usr/bin/env node
// Measurement only (spec Step 1.10, record D1): background notification-post latency, host emits InputNeeded -> the phone
// posts the "Needs your input" notification. Nothing here runs inside the app or changes what it does; it reads two logs
// that already exist and one clock comparison:
//
//   host side   a probe capture (`:core-ahp:probe --capture <file>`): every inbound frame with the Mac's receive time `t`.
//               A session's entry into INPUT_NEEDED is the first frame whose status has both bits of 24 set after one that
//               did not (seeded from the listSessions reply and root/sessionAdded).
//   device side Android's own event log (`adb logcat -b events -v epoch`): `notification_enqueue` lines for the app's
//               package on the `input_needed` channel, tagged with the session URI (NotificationInputNeededSink posts by tag).
//   clocks      `offset`: the phone's clock minus the Mac's, from adb round trips (the one with the shortest round trip wins,
//               uncertainty is half of it).
//
// Usage:
//   node tools/notification-latency.mjs offset --serial <adb-serial> [--rounds 20]
//   node tools/notification-latency.mjs analyze --host <frames.jsonl> --device <events.log> --offset-ms <phone-minus-mac>
//        [--package com.greenjeans.ahpclient] [--window-ms 30000] [--uncertainty-ms <n>]
//
// Percentiles are nearest-rank over the matched samples; no averages are reported.

import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

export const INPUT_NEEDED = 24;
export const DEFAULT_PACKAGE = "com.greenjeans.ahpclient";
export const INPUT_NEEDED_CHANNEL = "input_needed";

const needsInput = (status) => typeof status === "number" && (status & INPUT_NEEDED) === INPUT_NEEDED;

/** Every JSON-RPC message in one captured frame (a frame may hold one message or a batch). */
function messages(frameText) {
  let parsed;
  try {
    parsed = JSON.parse(frameText);
  } catch {
    return [];
  }
  return Array.isArray(parsed) ? parsed : [parsed];
}

/**
 * Host-side entries into INPUT_NEEDED from a probe capture: [{ session, hostMs }], hostMs on the Mac's clock.
 * Also returns exits, so a notification can be matched only while the session was still waiting.
 */
export function hostTransitions(captureText) {
  const last = new Map();
  const entries = [];
  const exits = [];
  const see = (session, status, ms, seeding) => {
    if (typeof session !== "string" || typeof status !== "number") return;
    const was = last.get(session);
    last.set(session, status);
    if (seeding || was === undefined) return;
    if (!needsInput(was) && needsInput(status)) entries.push({ session, hostMs: ms });
    if (needsInput(was) && !needsInput(status)) exits.push({ session, hostMs: ms });
  };
  for (const line of captureText.split("\n")) {
    if (!line.trim()) continue;
    let record;
    try {
      record = JSON.parse(line);
    } catch {
      continue;
    }
    if (record.dir !== "in" || typeof record.frame !== "string") continue;
    const ms = Date.parse(record.t);
    if (Number.isNaN(ms)) continue;
    for (const msg of messages(record.frame)) {
      if (!msg || typeof msg !== "object") continue;
      const items = msg.result?.items;
      if (Array.isArray(items)) for (const s of items) see(s?.resource, s?.status, ms, true);
      if (msg.method === "root/sessionAdded") see(msg.params?.summary?.resource, msg.params?.summary?.status, ms, false);
      if (msg.method === "root/sessionSummaryChanged") see(msg.params?.session, msg.params?.changes?.status, ms, false);
    }
  }
  return { entries, exits };
}

/**
 * Device-side posts from `adb logcat -b events -v epoch` lines:
 *   <epoch.sss> <uid> <pid> I notification_enqueue: [uid,pid,pkg,id,tag,userId,Notification(channel=<c> ...),status]
 * Returns [{ session, deviceMs, enqueueStatus }] for [pkg] on the input_needed channel, deviceMs on the phone's clock.
 */
export function devicePosts(eventsText, pkg = DEFAULT_PACKAGE) {
  const posts = [];
  for (const line of eventsText.split("\n")) {
    const m = /^\s*(\d+\.\d+)\s.*?notification_enqueue: \[(.*)\]\s*$/.exec(line);
    if (!m) continue;
    const body = m[2];
    const cut = body.indexOf(",Notification(channel=");
    if (cut < 0) continue;
    const head = body.slice(0, cut);
    const fields = head.split(",");
    if (fields.length < 6 || fields[2] !== pkg) continue;
    const tag = fields.slice(4, -1).join(",");
    const channel = /^,Notification\(channel=(\S+)/.exec(body.slice(cut))?.[1];
    if (channel !== INPUT_NEEDED_CHANNEL) continue;
    const enqueueStatus = Number(body.slice(body.lastIndexOf(",") + 1));
    posts.push({ session: tag, deviceMs: Math.round(Number(m[1]) * 1000), enqueueStatus });
  }
  return posts;
}

/** Nearest-rank percentile of an ascending array. */
export function percentile(sorted, p) {
  if (sorted.length === 0) return null;
  const rank = Math.max(1, Math.ceil((p / 100) * sorted.length));
  return sorted[rank - 1];
}

/**
 * Pairs each host entry with the first post for that session at or after it (device time moved onto the Mac's clock with
 * [offsetMs] = phone minus Mac), within [windowMs] and before the session left the state. Entries with no post are kept
 * and counted, never dropped silently: "left before a post" (answered or withdrawn, e.g. inside the app's debounce) and
 * "no post" (still waiting when the window ran out, or the capture ended).
 */
export function pair({ entries, exits }, posts, offsetMs, windowMs = 30_000) {
  const used = new Set();
  const samples = [];
  const leftBeforePost = [];
  const noPost = [];
  for (const entry of [...entries].sort((a, b) => a.hostMs - b.hostMs)) {
    const exit = exits.find((x) => x.session === entry.session && x.hostMs > entry.hostMs);
    const limit = Math.min(entry.hostMs + windowMs, exit ? exit.hostMs : Infinity);
    const idx = posts.findIndex(
      (p, i) => !used.has(i) && p.session === entry.session && p.deviceMs - offsetMs >= entry.hostMs && p.deviceMs - offsetMs <= limit,
    );
    if (idx >= 0) {
      used.add(idx);
      samples.push({ session: entry.session, hostMs: entry.hostMs, postMs: posts[idx].deviceMs - offsetMs, latencyMs: posts[idx].deviceMs - offsetMs - entry.hostMs });
    } else if (exit && exit.hostMs <= entry.hostMs + windowMs) {
      leftBeforePost.push(entry);
    } else {
      noPost.push(entry);
    }
  }
  return { samples, leftBeforePost, noPost };
}

export function summarize(samples) {
  const sorted = samples.map((s) => s.latencyMs).sort((a, b) => a - b);
  return { n: sorted.length, p50: percentile(sorted, 50), p95: percentile(sorted, 95), min: sorted[0] ?? null, max: sorted.at(-1) ?? null };
}

/** Sessions are shown by their last 8 characters only, so a report can be pasted without the full URI. */
const shortSession = (uri) => `…${uri.slice(-8)}`;

export function report(result, { offsetMs, uncertaintyMs, pkg }) {
  const s = summarize(result.samples);
  const lines = [
    `# Background notification-post latency (host emits INPUT_NEEDED -> ${pkg} posts on '${INPUT_NEEDED_CHANNEL}')`,
    "",
    `samples (matched): ${s.n}`,
    `p50: ${s.p50 ?? "n/a"} ms   p95: ${s.p95 ?? "n/a"} ms   (nearest rank; min ${s.min ?? "n/a"}, max ${s.max ?? "n/a"})`,
    `clock offset phone-minus-Mac: ${offsetMs} ms${uncertaintyMs != null ? ` (+/- ${uncertaintyMs} ms)` : ""}`,
    `entries that left INPUT_NEEDED before any post (answered/withdrawn, e.g. inside the 3 s debounce): ${result.leftBeforePost.length}`,
    `entries with no post in the window: ${result.noPost.length}`,
    "",
    "| # | session | latency ms |",
    "|---|---------|-----------:|",
    ...result.samples.map((x, i) => `| ${i + 1} | ${shortSession(x.session)} | ${x.latencyMs} |`),
  ];
  return lines.join("\n") + "\n";
}

/** Phone clock minus Mac clock, from adb round trips; the shortest round trip wins. */
export function measureOffset(serial, rounds = 20, run = (args) => execFileSync("adb", args, { encoding: "utf8" })) {
  let best = null;
  for (let i = 0; i < rounds; i++) {
    const t0 = performance.timeOrigin + performance.now();
    const out = run(["-s", serial, "shell", "date +%s.%N"]);
    const t1 = performance.timeOrigin + performance.now();
    const phoneMs = Number(out.trim()) * 1000;
    if (!Number.isFinite(phoneMs)) throw new Error(`could not read the phone clock: ${out.trim()}`);
    const rtt = t1 - t0;
    if (!best || rtt < best.rttMs) best = { offsetMs: Math.round(phoneMs - (t0 + t1) / 2), rttMs: rtt };
  }
  return { offsetMs: best.offsetMs, uncertaintyMs: Math.ceil(best.rttMs / 2) };
}

function flags(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    if (!argv[i].startsWith("--")) throw new Error(`unexpected argument ${argv[i]}`);
    out[argv[i].slice(2)] = argv[++i];
  }
  return out;
}

function main(argv) {
  const [command, ...rest] = argv;
  const f = flags(rest);
  if (command === "offset") {
    if (!f.serial) throw new Error("offset needs --serial");
    console.log(JSON.stringify(measureOffset(f.serial, Number(f.rounds ?? 20))));
    return;
  }
  if (command === "analyze") {
    if (!f.host || !f.device || f["offset-ms"] === undefined) throw new Error("analyze needs --host, --device and --offset-ms");
    const pkg = f.package ?? DEFAULT_PACKAGE;
    const offsetMs = Number(f["offset-ms"]);
    const result = pair(hostTransitions(readFileSync(f.host, "utf8")), devicePosts(readFileSync(f.device, "utf8"), pkg), offsetMs, Number(f["window-ms"] ?? 30_000));
    process.stdout.write(report(result, { offsetMs, uncertaintyMs: f["uncertainty-ms"] != null ? Number(f["uncertainty-ms"]) : null, pkg }));
    return;
  }
  throw new Error("usage: notification-latency.mjs offset --serial <s> | analyze --host <f> --device <f> --offset-ms <n>");
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  try {
    main(process.argv.slice(2));
  } catch (e) {
    console.error(e.message);
    process.exit(2);
  }
}
