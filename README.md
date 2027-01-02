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
- Run up to eight pre-planned Android actions in one `batch_actions` request; execution stops at the first failure while retaining Android safety checks.
- Find and tap a unique visible button by its accessible label with `tap_by_label`; ambiguous matches are rejected rather than guessed.
- Wait for a visible phrase or control using event-friendly `wait_for_text` polling; editable and password values remain redacted.
- Assist with ads using `assist_ad`: wait for an explicit, enabled Skip ad / Close ad control and optionally tap it. Sponsor links, ad creative, generic close icons, and ad-view requirements are never bypassed. Image-only ad layouts may require visual inspection.
- Game mode captures smaller frames every 140 ms and supports paired simultaneous touches for movement plus aim/attack controls.

## Owner permissions and safety

The owner must enable Android Accessibility and approve each screen-capture session. Microphone listening is tap-to-talk. ZUNO does not read password fields or editable values from the UI tree. It cannot silently grant Android permissions, bypass the package installer, or approve an installation. Game interaction is experimental. Normal capture now targets 250 ms with a reusable compression buffer; game mode targets 140 ms and reduces screenshot size and can send two simultaneous touch paths, but it is not 60 FPS remote play; model/network latency and game anti-cheat still limit reaction speed.

## Build and run

See [MCP host setup](mcp-server/README.md) and [AI client connections](docs/CLIENT-CONNECTIONS.md).

For Android, open `android/` in Android Studio or run the repository's GitHub Actions build workflow.
