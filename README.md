# ZUNO Control AI

Native Android control for phones and tablets, with an MCP bridge for AI clients.

## What is built

- Android Kotlin + Jetpack Compose app with a responsive phone/tablet setup screen.
- User-controlled Accessibility permission flow.
- Android-initiated, authenticated WebSocket connection to the host computer.
- Node.js/TypeScript MCP server over stdio and authenticated Streamable HTTP.
- MCP tools for accessibility tree reading, visible-node taps, normalized swipes, ordinary text entry, Back navigation, short waits, and allowlisted app launching.
- Skill files for safe inspection, task planning, touch control, tablet layouts, and recovery.
- GitHub Actions checks for the Android debug build and MCP TypeScript compile.

## Not ready yet

Screenshot streaming via MediaProjection, ChatGPT-compatible OAuth 2.1, encrypted token storage, per-action confirmation for destructive tasks, and signed release APK delivery are not implemented yet. A bearer-authenticated Streamable HTTP endpoint is available for clients that support API-key/Bearer authentication. This is an early development build, not a finished unattended-control product.

The accessibility tree is not a screenshot. It cannot reliably read canvas/video content or custom views that do not expose accessibility nodes. The screenshot tool currently returns a clear not-ready error.

## Repository layout

- android/ — native Android app.
- mcp-server/ — Node.js MCP host and authenticated device WebSocket bridge.
- skills/ — AI client operating instructions.
- docs/ — architecture, security, and roadmap.

## Build

Open the android/ directory in Android Studio with JDK 17 and Android SDK 35. The Android workflow also assembles the debug APK on GitHub Actions.

For local MCP setup, remote HTTP setup, and device pairing, read mcp-server/README.md.

## Safety

Enable Accessibility only on a device you own or administer. Use a long random token and a trusted private network. Plain ws:// does not encrypt traffic; for remote access use VPN or wss:// behind a TLS proxy. Restrict ZUNO_ALLOWED_PACKAGES. Never send passwords or one-time codes. Require direct owner confirmation before purchases, transfers, deletion, messages, publishing, or account-security changes.

See docs/SECURITY.md and docs/ARCHITECTURE.md.
