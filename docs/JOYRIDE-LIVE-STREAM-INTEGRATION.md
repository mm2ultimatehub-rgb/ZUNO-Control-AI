# Joyride-inspired live streaming integration

Status: incremental implementation on `feature/joyride-inspired-live-stream`; WebRTC media is not yet connected.

This document records the first integration pass after comparing ZUNO Control AI with
`fundotinc/joyride`. It is intentionally additive: the current authenticated MCP
protocol, Android Accessibility actions, user-approved MediaProjection flow, and
current screenshot fallback remain intact.

## Findings

### ZUNO today

- Android captures with `MediaProjection`, `VirtualDisplay`, and `ImageReader`.
- Frames are converted to JPEG, Base64 encoded, and exposed as the latest frame.
- Normal capture is throttled to 250 ms (about 4 frames/s); experimental game mode
  targets 140 ms (about 7 frames/s).
- The Android device maintains an authenticated WebSocket to the MCP host.
- MCP requests and device actions already use request IDs, bounded timeouts, and
  owner-controlled Android permissions.

This is useful for screen inspection, but JPEG/Base64 polling and repeated bitmap
conversion are not a good foundation for smooth interactive video.

### Joyride techniques worth adapting

The MIT-licensed Joyride project demonstrates a different media path:

- Android `MediaProjection` captured through WebRTC's `ScreenCapturerAndroid`.
- Hardware H.264 encoding, with a bounded bitrate and WebRTC congestion adaptation.
- A negotiated WebRTC DataChannel for low-latency control/events.
- Capture-generation and resize fencing so frames from an old screen geometry
  cannot be used to drive actions on a new geometry.
- Frame timestamps carried through the encoder so remote actions can be associated
  with the exact frame that was displayed.
- Dedicated worker/capture threads and explicit peer/session cleanup.

Reference: https://github.com/fundotinc/joyride
License: MIT. Any source code copied or adapted from Joyride must retain its
copyright and license notices. Prefer implementing the same ideas in ZUNO's own
packages and protocol rather than copying the Skydive-specific integration.

## ZUNO integration design

### Keep

- Existing ZUNO app identity, UI, MCP tools, authenticated device pairing, and
  Render deployment.
- Existing AccessibilityService action executor and its stale-node / sensitive
  action safeguards.
- Explicit Android MediaProjection consent and visible foreground notification.
- Existing screenshot inspection as a fallback for unsupported devices and
  WebRTC negotiation failures.

### Add

1. **Live media transport**
   - Add a dedicated Android streaming component around WebRTC.
   - Capture the user-approved projection directly into a WebRTC video source.
   - Prefer hardware H.264; verify encoder availability and fall back cleanly.
   - Start with a conservative 540p/15 fps profile and a bounded bitrate. Increase
     toward 720p/30 fps only when device encoder, thermal state, and network allow.
   - Do not claim 60 FPS remote play; end-to-end model/network latency is separate
     from the phone's capture frame rate.

2. **Authenticated signaling**
   - Add a versioned signaling exchange to the existing authenticated device bridge.
   - Bind every offer, answer, ICE candidate, and stream session to the paired
     device connection and a random session ID.
   - Validate message size, type, session ID, and state transitions.
   - Never expose the device bridge token in SDP, DataChannel messages, logs, or
     client-visible errors.
   - Configure STUN for connectivity checks. TURN is required for reliable
     connections on restrictive NAT/mobile networks; do not silently assume
     direct peer connectivity will always work.

3. **Control/video synchronization**
   - Attach a monotonically increasing frame ID and capture timestamp to each
     frame/event.
   - Include the last-seen frame ID in tap, drag, and multi-touch actions.
   - Reject actions whose frame belongs to a prior stream generation or obsolete
     screen dimensions.
   - Keep the current ZUNO action safety policy: normal gestures can remain
     low-friction, while sensitive/high-impact operations still require the
     owner's configured approval.

4. **Adaptive quality and recovery**
   - Measure encode time, outgoing bitrate, packet loss, RTT, and rendered FPS.
   - Start at a conservative profile; reduce frame rate/resolution/bitrate when
     congestion or thermal pressure rises.
   - Use bounded reconnect attempts with jitter and a clear session timeout.
   - Never replay a tap, text submission, or other non-idempotent action after an
     uncertain disconnect.
   - Stop capture, release the projection, close peer/data channel, and clear
     pending callbacks on every terminal path.

5. **Compatibility fallback**
   - Keep JPEG screen inspection available when WebRTC is unsupported, unavailable,
     or not negotiated.
   - Do not run two full-resolution capture pipelines simultaneously.
   - Switch modes explicitly and release the previous pipeline before starting
     the next one.

## Suggested module boundaries

Android:
- `capture/ScreenCaptureService.kt`: consent, foreground notification, projection
  ownership, lifecycle only.
- `stream/LiveStreamController.kt`: WebRTC peer, encoder, video source, data channel.
- `stream/StreamSignalingClient.kt`: authenticated signaling messages.
- `stream/FrameClock.kt`: frame IDs, timestamps, and generation fencing.
- `control/ZunoAccessibilityService.kt`: retain as the single action executor.

MCP server:
- `device-bridge.ts`: authenticate and route signaling messages to the paired device.
- A versioned stream-session coordinator: validate session state, correlate messages,
  and expire abandoned sessions.
- Existing MCP tools remain the public AI interface; do not expose raw WebRTC
  internals as a replacement for safe high-level actions.

## Implementation sequence

- [x] Phase 0 — baseline inspection: documented the existing 250/140 ms JPEG capture
      path, authenticated WebSocket bridge, Accessibility executor, and build workflow.
- [x] Phase 0.5 — capture pipeline improvement: added balanced/responsive/game
      profiles, reusable source/output bitmaps, capture FPS/encode/size counters, and
      unit tests for profile mapping.
- [ ] Phase 0 validation — run Android unit tests, MCP TypeScript build, and physical
      device capture benchmarks for all three profiles.
- [x] Phase 1 foundation — added a short-lived, one-viewer session registry with
      256-bit random viewer tokens, SHA-256 token storage, constant-time validation,
      bounded session capacity, expiry, and a 64 KiB signaling payload limit. The
      authenticated device bridge now has a dedicated `/stream` WebSocket relay.
- [ ] Phase 1 completion — connect Android offer/ICE messages and the browser answer/
      ICE flow; add end-to-end tests for malformed, stale, and cross-session messages.
- [ ] Phase 2 — Android proof of concept: establish a WebRTC peer and display a
      consented screen stream in a test receiver; no remote control yet.
- [ ] Phase 3 — synchronized controls: frame IDs, resize generations, action
      correlation, and stale-frame rejection.
- [ ] Phase 4 — adaptive transport: bitrate/FPS/size adaptation, network recovery,
      and lifecycle stress tests.
- [ ] Phase 5 — production rollout: feature flag, screenshot fallback, battery/
      thermal testing, Android 12+ device matrix, signed APK, and release notes.

## Acceptance criteria

- Existing MCP tools and screenshot fallback still work when live streaming is off.
- No screen is captured before the Android system permission is granted.
- Stop/revoke/rotate/background/foreground/disconnect all release capture resources.
- A control command cannot execute against a frame from an older stream generation.
- No duplicate non-idempotent action is sent after reconnect.
- Tests cover malformed signaling, session isolation, timeouts, and cleanup.
- Build and unit tests pass before merging; physical-device testing is required before
  calling the live-stream feature release-ready.
