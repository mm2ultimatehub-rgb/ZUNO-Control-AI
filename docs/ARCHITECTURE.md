# Architecture

## Components

### Android device
The Android app is the user-visible control point. The user turns on the Accessibility service manually in Android Settings. The service connects outward to the paired host using OkHttp WebSocket; the Android device does not open an inbound listener.

The service handles a deliberately small command protocol:
- get_ui_tree
- tap (fresh node ID)
- tap_at (coordinates within the active app window, requiring a fresh approved screenshot)
- swipe
- type_text
- press_back
- open_app
- wait_for_screen
- screen_read (returns a fresh JPEG observation while user-approved MediaProjection is active)
- set_capture_profile (balanced, responsive, or game capture pacing)
- get_capture_stats (measured FPS, encode time, image size, and dropped-frame counters)

### MCP host
The Node.js process runs the MCP server over stdio and an authenticated WebSocket endpoint for the device. It keeps at most one Android socket open. MCP requests are correlated to Android responses with request IDs and expire after 15 seconds.

The host's open_app tool requires an explicit package allowlist in ZUNO_ALLOWED_PACKAGES. The bridge uses a shared bearer token of at least 32 characters and compares it without a variable-time string comparison.

### Skills
Skills are concise operating policies for AI clients. They explain how to inspect before acting, use stable node IDs, verify results, avoid password fields, and ask the user before sensitive actions.

## Request flow

1. User opens the Android app and enables Accessibility in system settings.
2. User configures the host URL and shared token, then connects.
3. The MCP host starts its stdio server and its private device WebSocket listener.
4. An MCP tool call is validated by the host, sent to the currently connected device, and answered using the matching request ID.
5. The Android service executes the action through the platform Accessibility APIs and returns a compact JSON result.

## Current limitations

- One Android device per MCP host process.
- Screenshot frames are available only while the user has explicitly approved a MediaProjection session. JPEG capture uses reusable bitmap buffers and exposes balanced (166 ms target), responsive (100 ms target), and game (83 ms target) profiles; actual FPS is measured, not guaranteed. This is still request/response JPEG transport, not continuous WebRTC video. The capture surface resizes when Android reports a new captured-content size, and frames older than three seconds are rejected. Accessibility tree inspection still cannot see arbitrary pixels, video, canvas-only content, or some custom-rendered controls.
- The host exposes both local stdio MCP and an authenticated Streamable HTTP endpoint at /mcp. The HTTP endpoint uses a separate static bearer token and is suitable only for clients that accept API-key/Bearer authentication. ChatGPT custom MCP connections require an OAuth 2.1 authorization flow, which is not implemented yet.
- The shared token is entered each time and is not persisted by the Android app.
