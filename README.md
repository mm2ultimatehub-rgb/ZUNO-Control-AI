# ZUNO Control AI

Native Android companion and authenticated MCP host for research, app navigation, downloads, file opening, and owner-approved device actions.

Current development version: **0.9.2**.

## Architecture

- Android app ↔ authenticated WebSocket at `/device`.
- AI client ↔ authenticated MCP Streamable HTTP at `/mcp`.
- Separate random secrets protect the device bridge and remote MCP client.
- Screen capture is user-approved through Android MediaProjection.
- Accessibility actions use fresh screen state, stale-node protection, and one-shot approval for high-impact controls.

## Capabilities

- Inspect the current screen and accessibility UI tree together in one device round trip; collect 2–4 fresh frames in one background request for short screen watches.
- Detect navigation and scrolling events without forwarding visible text in event metadata.
- Search the public web without a paid API key, then open Google search URLs or source pages in the Android browser.
- Discover installed launcher apps and open an app by its exact package name.
- Download HTTPS files to Android Downloads using the system DownloadManager; check progress and open completed files.
- Start the Android system installer for a completed APK. Unknown-source permission and final installation confirmation remain explicit Android user actions.
- Run up to four pre-planned Android actions in one device round trip with `batch_actions`; execution stops safely at the first failed step. Routine clicks no longer request a redundant screen-tree snapshot after Android has already confirmed them.
- Normal screen capture updates every 250 ms; game mode updates every 120 ms using smaller frames and supports paired simultaneous touches for movement plus aim/attack controls.

## Owner permissions and safety

The owner must enable Android Accessibility and approve each screen-capture session. Microphone listening is tap-to-talk. ZUNO does not read password fields or editable values from the UI tree. It cannot silently grant Android permissions, bypass the package installer, or approve an installation. Game interaction is experimental. Game mode reduces screenshot size and capture interval and can send two simultaneous touch paths, but it is not 60 FPS remote play; model/network latency and game anti-cheat still limit reaction speed.

## Build and run

See [MCP host setup](mcp-server/README.md) and [AI client connections](docs/CLIENT-CONNECTIONS.md).

For Android, open `android/` in Android Studio or run the repository's GitHub Actions build workflow.
