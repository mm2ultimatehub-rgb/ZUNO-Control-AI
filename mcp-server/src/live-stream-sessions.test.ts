import test from "node:test";
import assert from "node:assert/strict";
import type { WebSocket } from "ws";
import { LiveStreamSessions } from "./live-stream-sessions.js";

function fakeSocket(): WebSocket {
  return {
    readyState: 1,
    send: () => undefined,
    close: () => undefined
  } as unknown as WebSocket;
}

test("viewer token is one-time and bound to its session", () => {
  const sessions = new LiveStreamSessions();
  const created = sessions.create();
  const viewer = fakeSocket();
  assert.equal(sessions.attachViewer(created.sessionId, "wrong-token".padEnd(32, "x"), viewer), false);
  assert.equal(sessions.attachViewer(created.sessionId, created.viewerToken, viewer), true);
  assert.equal(sessions.attachViewer(created.sessionId, created.viewerToken, fakeSocket()), false);
  sessions.detachViewer(created.sessionId, viewer);
  assert.equal(sessions.attachViewer(created.sessionId, created.viewerToken, fakeSocket()), false);
  assert.equal(sessions.size, 1);
});

test("expired sessions are pruned", () => {
  let now = 10_000;
  const sessions = new LiveStreamSessions(1_000, 2, () => now);
  const created = sessions.create();
  assert.equal(sessions.hasSession(created.sessionId), true);
  now += 1_001;
  assert.equal(sessions.hasSession(created.sessionId), false);
  assert.equal(sessions.size, 0);
});


test("active viewer session outlives the one-time join token window", () => {
  let now = 1_000;
  const sessions = new LiveStreamSessions(1_000, 1, () => now, 30_000);
  const created = sessions.create();
  assert.equal(sessions.attachViewer(created.sessionId, created.viewerToken, fakeSocket()), true);
  now += 1_001;
  assert.equal(sessions.hasSession(created.sessionId), true);
  now += 30_000;
  assert.equal(sessions.hasSession(created.sessionId), false);
});

test("session capacity is bounded", () => {
  const sessions = new LiveStreamSessions(60_000, 1);
  sessions.create();
  assert.throws(() => sessions.create(), /LIVE_STREAM_CAPACITY_REACHED/);
});


test("offer and ICE messages are buffered until the browser viewer joins", () => {
  const sessions = new LiveStreamSessions();
  const created = sessions.create();
  assert.equal(sessions.relayToViewer(created.sessionId, { type: "offer", sdp: "offer-sdp" }), true);
  assert.equal(sessions.relayToViewer(created.sessionId, { type: "ice", candidate: "candidate" }), true);
  const viewer = fakeSocket();
  const sent: string[] = [];
  viewer.send = ((value: string) => { sent.push(value); }) as WebSocket["send"];
  assert.equal(sessions.attachViewer(created.sessionId, created.viewerToken, viewer), true);
  assert.equal(sent.length, 2);
  assert.match(sent[0] ?? "", /offer-sdp/);
  assert.match(sent[1] ?? "", /candidate/);
});

test("relay rejects oversized payloads and sends bounded messages", () => {
  const sessions = new LiveStreamSessions();
  const created = sessions.create();
  const viewer = fakeSocket();
  let sent = "";
  viewer.send = ((value: string) => { sent = value; }) as WebSocket["send"];
  sessions.attachViewer(created.sessionId, created.viewerToken, viewer);
  assert.equal(sessions.relayToViewer(created.sessionId, { type: "answer", sdp: "ok" }), true);
  assert.match(sent, /answer/);
  assert.equal(sessions.relayToViewer(created.sessionId, { sdp: "x".repeat(70_000) }), false);
});
