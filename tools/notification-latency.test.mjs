import assert from "node:assert/strict";
import { test } from "node:test";
import { devicePosts, hostTransitions, measureOffset, pair, percentile, report, summarize } from "./notification-latency.mjs";

const S1 = "copilotcli:/00000000-0000-0000-0000-000000000001";
const S2 = "copilotcli:/00000000-0000-0000-0000-000000000002";
const iso = (ms) => new Date(ms).toISOString();
const frame = (ms, msg, dir = "in") => JSON.stringify({ t: iso(ms), dir, frame: JSON.stringify(msg) });
const changed = (session, status) => ({ jsonrpc: "2.0", method: "root/sessionSummaryChanged", params: { channel: "ahp-root://", session, changes: { status } } });
const listReply = (...items) => ({ jsonrpc: "2.0", id: 2, result: { items } });
const enqueue = (sec, tag, { pkg = "com.greenjeans.ahpclient", channel = "input_needed", status = 0 } = {}) =>
  `${sec.toFixed(3)}  1000  1234 I notification_enqueue: [10234,5678,${pkg},1,${tag},0,Notification(channel=${channel} shortcut=null contentView=null vibrate=null sound=null defaults=0x0 flags=0x10 color=0x00000000 vis=PRIVATE),${status}]`;

test("an entry into INPUT_NEEDED is the frame that sets both bits of 24 after one that did not", () => {
  const capture = [
    frame(1_000, listReply({ resource: S1, status: 8 }, { resource: S2, status: 24 })),
    frame(2_000, changed(S1, 24)),
    frame(2_500, changed(S1, 24 | 32)), // still waiting, another bit changed: not a new entry
    frame(3_000, changed(S2, 8)),
    frame(4_000, changed(S1, 8)),
    frame(4_100, changed(S1, 16)), // bit 16 alone is not INPUT_NEEDED (24)
  ].join("\n");
  const { entries, exits } = hostTransitions(capture);
  assert.deepEqual(entries, [{ session: S1, hostMs: 2_000 }]);
  assert.deepEqual(exits, [{ session: S2, hostMs: 3_000 }, { session: S1, hostMs: 4_000 }]);
});

test("a session waiting when the list arrives is seeded, not counted; outbound frames are ignored", () => {
  const capture = [frame(1_000, listReply({ resource: S1, status: 24 })), frame(1_500, changed(S2, 24), "out"), frame(2_000, changed(S1, 24))].join("\n");
  assert.deepEqual(hostTransitions(capture).entries, []);
});

test("a session never seen before is not counted on its first update (its previous state is unknown)", () => {
  assert.deepEqual(hostTransitions(frame(2_000, changed(S1, 24))).entries, []);
});

test("device posts: only the app's package on the input_needed channel, with the session tag and epoch ms", () => {
  const log = [
    enqueue(1795990430.236, S1),
    enqueue(1795990431.0, S1, { channel: "finished" }),
    enqueue(1795990432.0, S1, { pkg: "com.other.app" }),
    "         1795990433.000  2155  2155 I notification_cancel: [10234,5678,com.greenjeans.ahpclient,1,x,0,0,0,8,null]",
    enqueue(1795990434.5, "tag,with,commas", { status: 1 }),
  ].join("\n");
  assert.deepEqual(devicePosts(log), [
    { session: S1, deviceMs: 1795990430236, enqueueStatus: 0 },
    { session: "tag,with,commas", deviceMs: 1795990434500, enqueueStatus: 1 },
  ]);
});

test("pairing moves device time onto the Mac clock and counts unmatched entries instead of dropping them", () => {
  const offsetMs = 250; // phone clock 250 ms ahead of the Mac
  const host = {
    entries: [
      { session: S1, hostMs: 10_000 },
      { session: S2, hostMs: 20_000 }, // answered after 1 s, before any post
      { session: S1, hostMs: 40_000 }, // never posted
    ],
    exits: [{ session: S1, hostMs: 15_000 }, { session: S2, hostMs: 21_000 }],
  };
  const posts = [
    { session: S1, deviceMs: 10_000 + 3_400 + offsetMs, enqueueStatus: 0 },
    { session: S2, deviceMs: 24_000 + offsetMs, enqueueStatus: 0 }, // after the exit: not this entry's post
  ];
  const r = pair(host, posts, offsetMs);
  assert.deepEqual(r.samples.map((s) => s.latencyMs), [3_400]);
  assert.equal(r.leftBeforePost.length, 1);
  assert.equal(r.noPost.length, 1);
});

test("a post before the entry (clock-wise) is never matched to it", () => {
  const r = pair({ entries: [{ session: S1, hostMs: 10_000 }], exits: [] }, [{ session: S1, deviceMs: 9_990, enqueueStatus: 0 }], 0);
  assert.equal(r.samples.length, 0);
  assert.equal(r.noPost.length, 1);
});

test("percentiles are nearest rank, not interpolated or averaged", () => {
  const twenty = Array.from({ length: 20 }, (_, i) => (i + 1) * 100);
  assert.equal(percentile(twenty, 50), 1_000);
  assert.equal(percentile(twenty, 95), 1_900);
  assert.equal(percentile([], 50), null);
  assert.deepEqual(summarize([{ latencyMs: 300 }, { latencyMs: 100 }, { latencyMs: 200 }]), { n: 3, p50: 200, p95: 300, min: 100, max: 300 });
});

test("the report names the count and both percentiles and shows only a short session suffix", () => {
  const text = report({ samples: [{ session: S1, latencyMs: 3_400 }], leftBeforePost: [], noPost: [] }, { offsetMs: 12, uncertaintyMs: 3, pkg: "com.greenjeans.ahpclient" });
  assert.match(text, /samples \(matched\): 1/);
  assert.match(text, /p50: 3400 ms {3}p95: 3400 ms/);
  assert.ok(!text.includes(S1));
});

test("the offset comes from the shortest round trip", () => {
  const replies = ["1000.500000000", "1000.100000000"];
  let i = 0;
  const run = () => replies[i++];
  const { offsetMs, uncertaintyMs } = measureOffset("serial", 2, run);
  assert.ok(Number.isFinite(offsetMs));
  assert.ok(uncertaintyMs >= 0);
});
