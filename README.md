# ZUNO Control AI

Native Android companion and authenticated MCP host for research, app navigation, downloads, file opening, and owner-approved device actions.

Current development version: **0.9.6**.

## Architecture

- Android app ↔ authenticated WebSocket at `/device`.
- AI client ↔ authenticated MCP Streamable HTTP at `/mcp`.
- Separate random secrets protect the device bridge and remote MCP client.
- Screen capture is user-approved through Android MediaProjection.
- Accessibility actions use fresh screen state, stale-node protection, and one-shot approval for high-impact controls.

## Capabilities

- Read screen images and redacted UI trees together in one `inspect_screen` request; `screen_read` waits for a fresh frame without blocking Android's UI thread; collect 2–4 fresh screen frames in one background device round trip for fast-changing screens.
- Detect navigation and scrolling events without forwarding visible text in event metadata.
- Search the public web without a paid API key, then open Google search URLs or source pages in the Android browser.
- Discover installed launcher apps and open an app by its exact package name.
- Download HTTPS files to Android Downloads using the system DownloadManager; check progress and open completed files.
- Start the Android system installer for a completed APK. Unknown-source permission and final installation confirmation remain explicit Android user actions.
- Run up to four pre-planned Android actions in one `batch_actions` request; execution stops at the first failure while retaining Android safety checks. Routine gestures still return without a second verification round trip.
- Three screen-capture profiles: balanced (166 ms target), responsive (100 ms target), and game (83 ms target); actual FPS is device-dependent and can be checked with `get_capture_stats`.
- Capture reuses source/output bitmaps and the JPEG output buffer between frames to reduce large per-frame allocations and garbage collection pressure.
- `get_capture_stats` reports measured FPS, average frame-encode time, output size, throttled frames, oversized frames, and encode failures.
- Game mode captures smaller frames and supports paired simultaneous touches for movement plus aim/attack controls.
- `start_live_stream` opens a one-time browser viewer and requests Android's system screen-sharing approval before starting a WebRTC video session. The Android publisher uses `ScreenCapturerAndroid` and a hardware H.264 encoder factory, initially targeting 540p/15 fps.
- `stop_live_stream` closes the peer and invalidates the viewer token. WebRTC is video preview only; existing Accessibility actions remain a separate control channel.

## Owner permissions and safety

The owner must enable Android Accessibility and approve each screen-capture session. Microphone listening is tap-to-talk. ZUNO does not read password fields or editable values from the UI tree. It cannot silently grant Android permissions, bypass the package installer, or approve an installation. Game interaction is experimental. Capture intervals are targets, not guaranteed FPS. JPEG inspection remains available as a fallback. WebRTC signaling uses a short-lived, single-viewer token and the authenticated Android bridge. STUN is configured; some carrier networks and restrictive NATs need TURN and may not connect until it is configured. Physical-device/network testing is still required. This is not a 60 FPS remote-play guarantee; model/network latency and game anti-cheat still limit reaction speed.

## Build and run

See [MCP host setup](mcp-server/README.md) and [AI client connections](docs/CLIENT-CONNECTIONS.md).

For Android, open `android/` in Android Studio or run the repository's GitHub Actions build workflow.
