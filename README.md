# ZUNO Control AI

Native Android screen-control companion with a floating, tap-to-talk ZUNO bot and an MCP host for trusted AI clients.

Current development version: **0.5.6**.

## Current architecture

- Android app pairs to the host using an authenticated WebSocket at `/device`.
- The same host exposes MCP Streamable HTTP at `/mcp` for remote AI clients.
- Both transports share one public listener, so hosted deployments need only one HTTPS/WSS port.
- Separate random keys protect the Android device and remote MCP clients.
- Claude supports a remote custom connector using an API key sent as `Authorization: Bearer`.
- ChatGPT connection setup is documented separately; OAuth and eligible ChatGPT workspace access are required before it can be marked as supported.

## Android app

The Android app includes an animated floating ZUNO bot with a breathing glow, orbiting accent, expressive listening/thinking states, and a rounded animated control panel; tap-to-talk Turkish voice recognition; user-approved screen capture (targeting a 350 ms capture interval); accessibility UI-tree reading; and guarded touch actions. The MCP host adds `device_status`, `screen_read`, and `screen_watch` for connection checks and short, ordered screen-observation bursts. Event-driven `get_recent_screen_activity` and `wait_for_screen_change` tools report navigation, scrolling, and window changes so an AI client can react before requesting the next screenshot. These events contain app package names, event types, and timestamps only; visible text and editable field contents are not sent.

The owner must enable Android Accessibility and approve each screen-capture session. `screen_watch` returns 2–4 timestamped screenshots rather than a continuous video stream. Microphone listening starts only after the owner taps the bot microphone. Normal navigation and search are not blocked by unrelated controls in the same screen container. High-impact controls request a one-shot confirmation on the phone; approval expires after 15 seconds and applies only to the same control. Actions reported with `performed: false` are never treated as success, and completed actions return a fresh post-action UI tree for verification.

## Build and run

See [MCP host setup](mcp-server/README.md) and [AI client connections](docs/CLIENT-CONNECTIONS.md).

For Android, open `android/` in Android Studio or run the repository's GitHub Actions build workflow.
